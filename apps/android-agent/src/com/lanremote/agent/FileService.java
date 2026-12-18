package com.lanremote.agent;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sandboxed file browsing, chunked 64 KiB upload/download with SHA-256 verification,
 * and silent APK installation (`pm install -r -g`) for privileged Android agent.
 *
 * Strictly sandboxed to /sdcard (/storage/emulated/0) and /data/local/tmp;
 * rejects null bytes, `..` traversal, and symlink escapes.
 */
public final class FileService {
    public interface Sender {
        void sendFileMessage(RcProto.Message msg);
    }

    private static final String DEFAULT_ROOT = "/sdcard";
    private static final String[] RAW_ALLOWED_ROOTS = new String[] {
        "/sdcard",
        "/storage/emulated/0",
        "/data/local/tmp"
    };

    private static final class UploadSession {
        final long transferId;
        final int direction;
        final File targetFile;
        final File partFile;
        final OutputStream out;
        final MessageDigest sha256;
        final byte[] expectedSha256;
        long bytesWritten;

        UploadSession(
                long transferId,
                int direction,
                File targetFile,
                File partFile,
                OutputStream out,
                MessageDigest sha256,
                byte[] expectedSha256) {
            this.transferId = transferId;
            this.direction = direction;
            this.targetFile = targetFile;
            this.partFile = partFile;
            this.out = out;
            this.sha256 = sha256;
            this.expectedSha256 = expectedSha256;
        }
    }

    private final Sender sender;
    private final Set<String> canonicalRoots = new HashSet<>();
    private final Map<Long, UploadSession> activeUploads = new ConcurrentHashMap<>();
    private final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "file-download");
        t.setDaemon(true);
        return t;
    });

    public FileService(Sender sender) {
        this.sender = sender;
        for (String root : RAW_ALLOWED_ROOTS) {
            canonicalRoots.add(root);
            try {
                canonicalRoots.add(new File(root).getCanonicalPath());
            } catch (IOException ignored) {
            }
        }
    }

    public File resolveSafePath(String remotePath) throws IOException {
        if (remotePath == null) {
            throw new IOException("Null path");
        }
        if (remotePath.indexOf('\0') >= 0) {
            throw new IOException("Null byte rejected in path");
        }
        String normalized = remotePath.trim().replace('\\', '/');
        if (normalized.isEmpty() || "/".equals(normalized)) {
            return verifyInsideSandbox(new File(DEFAULT_ROOT));
        }

        // Reject any ".." segment explicitly
        String[] segments = normalized.split("/");
        for (String seg : segments) {
            if ("..".equals(seg)) {
                throw new IOException("Path traversal '..' rejected: " + remotePath);
            }
        }

        File candidate;
        if (matchesAllowedPrefix(normalized)) {
            candidate = new File(normalized);
        } else if (normalized.startsWith("/")) {
            // Treat leading slash as relative to /sdcard unless explicitly an allowed root
            String rel = normalized.replaceFirst("^/+", "");
            candidate = rel.isEmpty() ? new File(DEFAULT_ROOT) : new File(DEFAULT_ROOT, rel);
        } else {
            candidate = new File(DEFAULT_ROOT, normalized);
        }

        return verifyInsideSandbox(candidate);
    }

    private static boolean matchesAllowedPrefix(String p) {
        for (String root : RAW_ALLOWED_ROOTS) {
            if (p.equals(root) || p.startsWith(root + "/")) {
                return true;
            }
        }
        return false;
    }

    private File verifyInsideSandbox(File file) throws IOException {
        String canonical = file.getCanonicalPath();
        for (String root : canonicalRoots) {
            if (canonical.equals(root) || canonical.startsWith(root + "/")) {
                return new File(canonical);
            }
        }
        throw new IOException("Path escapes sandbox: " + canonical);
    }

    private boolean isSandboxRoot(File canonicalFile) {
        String p = canonicalFile.getPath();
        return canonicalRoots.contains(p);
    }

    public void handleFileListReq(RcProto.FileListReqMsg req) {
        try {
            File dir = resolveSafePath(req.path);
            if (!dir.exists() || !dir.isDirectory()) {
                sender.sendFileMessage(
                        new RcProto.FileListRespMsg(
                                req.reqId, false, "Not a directory: " + dir.getPath(), Collections.emptyList()));
                return;
            }
            File[] children = dir.listFiles();
            if (children == null && "/sdcard".equals(req.path != null ? req.path.trim() : "")) {
                File emulated = new File("/storage/emulated/0");
                if (emulated.isDirectory()) {
                    children = emulated.listFiles();
                }
            }
            if (children == null) {
                sender.sendFileMessage(
                        new RcProto.FileListRespMsg(
                                req.reqId,
                                false,
                                "Permission denied or storage unavailable: " + dir.getPath(),
                                Collections.emptyList()));
                return;
            }
            List<RcProto.FileEntry> entries = new ArrayList<>(children.length);
            Arrays.sort(children, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    if (a.isDirectory() != b.isDirectory()) {
                        return a.isDirectory() ? -1 : 1;
                    }
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File child : children) {
                entries.add(
                        new RcProto.FileEntry(
                                child.getName(),
                                child.isDirectory(),
                                child.isDirectory() ? 0L : child.length(),
                                child.lastModified()));
            }
            sender.sendFileMessage(new RcProto.FileListRespMsg(req.reqId, true, "", entries));
        } catch (Throwable t) {
            sender.sendFileMessage(
                    new RcProto.FileListRespMsg(
                            req.reqId, false, safeMsg(t), Collections.emptyList()));
        }
    }

    public void handleFileOpReq(RcProto.FileOpReqMsg req) {
        try {
            File target = resolveSafePath(req.path);
            switch (req.op) {
                case RcProto.FILE_OP_MKDIR: {
                    if (target.exists() && target.isDirectory()) {
                        sender.sendFileMessage(new RcProto.FileOpRespMsg(req.reqId, true, ""));
                    } else if (target.mkdirs()) {
                        sender.sendFileMessage(new RcProto.FileOpRespMsg(req.reqId, true, ""));
                    } else {
                        sender.sendFileMessage(
                                new RcProto.FileOpRespMsg(req.reqId, false, "Failed to create directory"));
                    }
                    break;
                }
                case RcProto.FILE_OP_DELETE: {
                    if (isSandboxRoot(target)) {
                        sender.sendFileMessage(
                                new RcProto.FileOpRespMsg(req.reqId, false, "Cannot delete sandbox root"));
                        return;
                    }
                    if (!target.exists()) {
                        sender.sendFileMessage(
                                new RcProto.FileOpRespMsg(req.reqId, false, "Path does not exist"));
                        return;
                    }
                    boolean deleted = deleteRecursive(target);
                    sender.sendFileMessage(
                            new RcProto.FileOpRespMsg(
                                    req.reqId, deleted, deleted ? "" : "Delete failed"));
                    break;
                }
                case RcProto.FILE_OP_INSTALL_APK: {
                    if (!target.exists() || !target.isFile()) {
                        sender.sendFileMessage(
                                new RcProto.FileOpRespMsg(req.reqId, false, "APK file not found: " + target.getPath()));
                        return;
                    }
                    String err = installApk(target);
                    sender.sendFileMessage(
                            new RcProto.FileOpRespMsg(req.reqId, err == null, err == null ? "" : err));
                    break;
                }
                default:
                    sender.sendFileMessage(
                            new RcProto.FileOpRespMsg(req.reqId, false, "Unsupported file op: " + req.op));
                    break;
            }
        } catch (Throwable t) {
            sender.sendFileMessage(new RcProto.FileOpRespMsg(req.reqId, false, safeMsg(t)));
        }
    }

    public void handleFileTransferInit(RcProto.FileTransferInitMsg init) {
        if (init.direction == RcProto.FILE_DIR_UPLOAD || init.direction == RcProto.FILE_DIR_APK_INSTALL) {
            startUpload(init);
        } else if (init.direction == RcProto.FILE_DIR_DOWNLOAD) {
            startDownload(init);
        } else {
            sender.sendFileMessage(
                    new RcProto.FileTransferAckMsg(
                            init.transferId, false, 0L, "Unknown transfer direction: " + init.direction));
        }
    }

    private void startUpload(RcProto.FileTransferInitMsg init) {
        try {
            String pathToUse = init.remotePath;
            if (init.direction == RcProto.FILE_DIR_APK_INSTALL
                    && (pathToUse == null || pathToUse.trim().isEmpty())) {
                pathToUse = "/data/local/tmp/lanremote_install_" + init.transferId + ".apk";
            }
            File target = resolveSafePath(pathToUse);
            if (isSandboxRoot(target)) {
                throw new IOException("Cannot overwrite sandbox root");
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Failed to create parent directory: " + parent.getPath());
            }
            File part = new File(parent, target.getName() + ".part." + init.transferId);
            OutputStream out = new BufferedOutputStream(new FileOutputStream(part), RcProto.FILE_CHUNK_SIZE);
            MessageDigest md = MessageDigest.getInstance("SHA-256");

            UploadSession prev = activeUploads.put(
                    init.transferId,
                    new UploadSession(
                            init.transferId,
                            init.direction,
                            target,
                            part,
                            out,
                            md,
                            init.sha256));
            if (prev != null) {
                abortUploadSession(prev);
            }
            sender.sendFileMessage(new RcProto.FileTransferAckMsg(init.transferId, true, 0L, ""));
        } catch (Throwable t) {
            sender.sendFileMessage(
                    new RcProto.FileTransferAckMsg(init.transferId, false, 0L, safeMsg(t)));
        }
    }

    public void handleFileTransferChunk(RcProto.FileTransferChunkMsg chunk) {
        UploadSession session = activeUploads.get(chunk.transferId);
        if (session == null) {
            sender.sendFileMessage(
                    new RcProto.FileTransferDoneMsg(
                            chunk.transferId, false, new byte[32], "Unknown transfer_id"));
            return;
        }
        try {
            if (chunk.data.length > 0) {
                session.out.write(chunk.data);
                session.sha256.update(chunk.data);
                session.bytesWritten += chunk.data.length;
            }
            if (chunk.isLast) {
                activeUploads.remove(chunk.transferId);
                session.out.flush();
                session.out.close();

                byte[] actualSha = session.sha256.digest();
                if (!RcProto.isAllZero(session.expectedSha256)
                        && !Arrays.equals(actualSha, session.expectedSha256)) {
                    session.partFile.delete();
                    sender.sendFileMessage(
                            new RcProto.FileTransferDoneMsg(
                                    chunk.transferId, false, actualSha, "SHA-256 verification failed"));
                    return;
                }

                // Atomic move into final target path
                if (session.targetFile.exists() && !session.targetFile.delete()) {
                    session.partFile.delete();
                    sender.sendFileMessage(
                            new RcProto.FileTransferDoneMsg(
                                    chunk.transferId, false, actualSha, "Failed to replace existing file"));
                    return;
                }
                if (!session.partFile.renameTo(session.targetFile)) {
                    session.partFile.delete();
                    sender.sendFileMessage(
                            new RcProto.FileTransferDoneMsg(
                                    chunk.transferId, false, actualSha, "Atomic rename failed"));
                    return;
                }

                if (session.direction == RcProto.FILE_DIR_APK_INSTALL) {
                    String err = installApk(session.targetFile);
                    if (err != null) {
                        sender.sendFileMessage(
                                new RcProto.FileTransferDoneMsg(
                                        chunk.transferId, false, actualSha, "APK install failed: " + err));
                        return;
                    }
                }

                sender.sendFileMessage(
                        new RcProto.FileTransferDoneMsg(chunk.transferId, true, actualSha, ""));
            }
        } catch (Throwable t) {
            activeUploads.remove(chunk.transferId);
            abortUploadSession(session);
            sender.sendFileMessage(
                    new RcProto.FileTransferDoneMsg(
                            chunk.transferId, false, new byte[32], safeMsg(t)));
        }
    }

    private void startDownload(RcProto.FileTransferInitMsg init) {
        try {
            File target = resolveSafePath(init.remotePath);
            if (!target.exists() || !target.isFile()) {
                sender.sendFileMessage(
                        new RcProto.FileTransferAckMsg(
                                init.transferId, false, 0L, "File not found: " + target.getPath()));
                return;
            }
            long fileLen = target.length();
            long resumeOffset = Math.max(0L, Math.min(init.offset, fileLen));
            sender.sendFileMessage(
                    new RcProto.FileTransferAckMsg(init.transferId, true, resumeOffset, ""));

            downloadExecutor.submit(() -> streamDownload(init.transferId, target, resumeOffset, fileLen));
        } catch (Throwable t) {
            sender.sendFileMessage(
                    new RcProto.FileTransferAckMsg(init.transferId, false, 0L, safeMsg(t)));
        }
    }

    private void streamDownload(long transferId, File file, long startOffset, long fileLen) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            // Hash full file bytes up to startOffset if resuming so final digest matches whole file
            if (startOffset > 0) {
                try (FileInputStream fis = new FileInputStream(file)) {
                    byte[] skipBuf = new byte[RcProto.FILE_CHUNK_SIZE];
                    long remaining = startOffset;
                    while (remaining > 0) {
                        int n = fis.read(skipBuf, 0, (int) Math.min(skipBuf.length, remaining));
                        if (n <= 0) break;
                        md.update(skipBuf, 0, n);
                        remaining -= n;
                    }
                }
            }

            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                raf.seek(startOffset);
                long offset = startOffset;
                byte[] buf = new byte[RcProto.FILE_CHUNK_SIZE];
                if (fileLen == startOffset) {
                    sender.sendFileMessage(
                            new RcProto.FileTransferChunkMsg(transferId, offset, true, new byte[0]));
                } else {
                    while (offset < fileLen) {
                        int toRead = (int) Math.min(buf.length, fileLen - offset);
                        int n = raf.read(buf, 0, toRead);
                        if (n <= 0) {
                            break;
                        }
                        md.update(buf, 0, n);
                        byte[] chunkBytes = (n == buf.length) ? buf.clone() : Arrays.copyOf(buf, n);
                        boolean isLast = (offset + n) >= fileLen;
                        sender.sendFileMessage(
                                new RcProto.FileTransferChunkMsg(transferId, offset, isLast, chunkBytes));
                        offset += n;
                    }
                }
            }
            sender.sendFileMessage(
                    new RcProto.FileTransferDoneMsg(transferId, true, md.digest(), ""));
        } catch (Throwable t) {
            sender.sendFileMessage(
                    new RcProto.FileTransferDoneMsg(transferId, false, new byte[32], safeMsg(t)));
        }
    }

    private static String installApk(File apkFile) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[] {"pm", "install", "-r", "-g", apkFile.getPath()});
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            int exit = p.waitFor();
            String output = out.toString().trim();
            if (exit == 0 && (output.contains("Success") || output.isEmpty())) {
                AgentMain.log("APK installed successfully: " + apkFile.getPath());
                return null;
            }
            return "exit=" + exit + " " + output;
        } catch (Throwable t) {
            return safeMsg(t);
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursive(child)) {
                        return false;
                    }
                }
            }
        }
        return f.delete();
    }

    private static void abortUploadSession(UploadSession s) {
        try {
            s.out.close();
        } catch (Throwable ignored) {
        }
        s.partFile.delete();
    }

    public void close() {
        for (UploadSession s : activeUploads.values()) {
            abortUploadSession(s);
        }
        activeUploads.clear();
        downloadExecutor.shutdownNow();
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        return (m != null && !m.isEmpty()) ? m : t.getClass().getSimpleName();
    }
}
