package com.lanremote.app.host

import android.os.Build
import android.os.Environment
import com.lanremote.app.net.PathSanitizer
import com.lanremote.app.net.PriorityConnection
import com.lanremote.app.proto.FileDirection
import com.lanremote.app.proto.FileEntry
import com.lanremote.app.proto.FileOpType
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.RcProtoConstants
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles bidirectional file listing, mkdir/delete, upload (Controller -> Host),
 * and download (Host -> Controller) scoped under [externalRoot] (when All-Files access
 * is granted) or [rootDir] (app shared directory fallback).
 */
class HostFileHandler(
    private val rootDir: File,
    private val externalRoot: File? = null
) : Closeable {

    private data class IncomingTransfer(
        val targetFile: File,
        val raf: RandomAccessFile,
        val digest: MessageDigest,
        val expectedSha256: ByteArray
    )

    private val incoming = ConcurrentHashMap<Long, IncomingTransfer>()

    init {
        rootDir.mkdirs()
    }

    private fun hasExternalAccess(): Boolean {
        val ext = externalRoot ?: return false
        if (!ext.isDirectory) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ext.canRead() && ext.listFiles() != null
        }
    }

    private fun resolveTarget(rawPath: String): File {
        val normalized = rawPath.trim().replace('\\', '/')
        val ext = externalRoot
        val explicitSdcard = normalized == "/sdcard" ||
            normalized.startsWith("/sdcard/") ||
            normalized == "/storage/emulated/0" ||
            normalized.startsWith("/storage/emulated/0/")

        if (explicitSdcard) {
            if (ext == null || !hasExternalAccess()) {
                throw IllegalStateException(
                    "All-Files permission (MANAGE_EXTERNAL_STORAGE) is required to browse /sdcard; grant it on phone Host Mode or connect via Resident Agent (:29878)"
                )
            }
            val rel = when {
                normalized == "/sdcard" || normalized == "/storage/emulated/0" -> ""
                normalized.startsWith("/sdcard/") -> normalized.removePrefix("/sdcard/")
                else -> normalized.removePrefix("/storage/emulated/0/")
            }
            return PathSanitizer.sanitize(ext, rel)
        }

        val activeRoot = if (ext != null && hasExternalAccess()) ext else rootDir
        return PathSanitizer.sanitize(activeRoot, normalized)
    }

    private fun isProtectedRoot(target: File): Boolean {
        if (target == rootDir.canonicalFile) return true
        if (externalRoot != null && target == externalRoot.canonicalFile) return true
        return false
    }

    fun handleListReq(conn: PriorityConnection, req: RcMessage.FileListReq) {
        try {
            val target = resolveTarget(req.path)
            if (!target.exists() || !target.isDirectory) {
                conn.send(RcMessage.FileListResp(req.reqId, false, "Directory not found: ${req.path}", emptyList()))
                return
            }
            val children = target.listFiles()
            if (children == null) {
                conn.send(
                    RcMessage.FileListResp(
                        req.reqId,
                        false,
                        "Permission denied for directory: ${target.path}",
                        emptyList()
                    )
                )
                return
            }
            val list = children.sortedWith(
                compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }
            ).map { f ->
                FileEntry(
                    name = f.name,
                    isDir = f.isDirectory,
                    size = if (f.isDirectory) 0L else f.length(),
                    modifiedMs = f.lastModified()
                )
            }
            conn.send(RcMessage.FileListResp(req.reqId, true, "", list))
        } catch (t: Throwable) {
            conn.send(RcMessage.FileListResp(req.reqId, false, t.message ?: "error", emptyList()))
        }
    }

    fun handleFileOp(conn: PriorityConnection, req: RcMessage.FileOpReq) {
        try {
            val target = resolveTarget(req.path)
            when (req.op) {
                FileOpType.MK_DIR -> {
                    val ok = target.exists() || target.mkdirs()
                    conn.send(RcMessage.FileOpResp(req.reqId, ok, if (ok) "" else "Failed to create directory"))
                }
                FileOpType.DELETE -> {
                    if (isProtectedRoot(target)) {
                        conn.send(RcMessage.FileOpResp(req.reqId, false, "Cannot delete root directory"))
                    } else {
                        val ok = target.deleteRecursively()
                        conn.send(RcMessage.FileOpResp(req.reqId, ok, if (ok) "" else "Delete failed"))
                    }
                }
                FileOpType.INSTALL_APK -> {
                    conn.send(
                        RcMessage.FileOpResp(
                            req.reqId,
                            false,
                            "Silent APK install requires ADB Privileged Agent"
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            conn.send(RcMessage.FileOpResp(req.reqId, false, t.message ?: "error"))
        }
    }

    fun handleTransferInit(conn: PriorityConnection, init: RcMessage.FileTransferInit) {
        try {
            val target = resolveTarget(init.remotePath)
            when (init.direction) {
                FileDirection.UPLOAD, FileDirection.APK_INSTALL -> {
                    target.parentFile?.mkdirs()
                    val raf = RandomAccessFile(target, "rw")
                    raf.setLength(0L)
                    incoming[init.transferId] = IncomingTransfer(
                        targetFile = target,
                        raf = raf,
                        digest = MessageDigest.getInstance("SHA-256"),
                        expectedSha256 = init.sha256
                    )
                    conn.send(RcMessage.FileTransferAck(init.transferId, true, 0L, ""))
                }
                FileDirection.DOWNLOAD -> {
                    if (!target.isFile) {
                        conn.send(RcMessage.FileTransferAck(init.transferId, false, 0L, "File not found"))
                        return
                    }
                    conn.send(RcMessage.FileTransferAck(init.transferId, true, init.offset, ""))
                    Thread({ streamFileDownload(conn, init.transferId, target, init.offset) }, "rc-host-dl").apply {
                        isDaemon = true
                        start()
                    }
                }
            }
        } catch (t: Throwable) {
            conn.send(RcMessage.FileTransferAck(init.transferId, false, 0L, t.message ?: "error"))
        }
    }

    fun handleTransferChunk(conn: PriorityConnection, chunk: RcMessage.FileTransferChunk) {
        val active = incoming[chunk.transferId] ?: return
        try {
            active.raf.seek(chunk.offset)
            active.raf.write(chunk.data)
            active.digest.update(chunk.data)
            if (chunk.isLast) {
                incoming.remove(chunk.transferId)
                active.raf.close()
                val actualHash = active.digest.digest()
                val allZeroExpected = active.expectedSha256.all { it.toInt() == 0 }
                val ok = allZeroExpected || actualHash.contentEquals(active.expectedSha256)
                conn.send(
                    RcMessage.FileTransferDone(
                        transferId = chunk.transferId,
                        ok = ok,
                        sha256 = actualHash,
                        error = if (ok) "" else "SHA-256 mismatch"
                    )
                )
            }
        } catch (t: Throwable) {
            incoming.remove(chunk.transferId)
            runCatching { active.raf.close() }
            conn.send(
                RcMessage.FileTransferDone(
                    transferId = chunk.transferId,
                    ok = false,
                    sha256 = ByteArray(32),
                    error = t.message ?: "write failed"
                )
            )
        }
    }

    private fun streamFileDownload(conn: PriorityConnection, transferId: Long, file: File, startOffset: Long) {
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val total = file.length()
            FileInputStream(file).use { fis ->
                if (startOffset > 0) {
                    fis.skip(startOffset)
                }
                val buf = ByteArray(RcProtoConstants.FILE_CHUNK_SIZE)
                var offset = startOffset
                while (!conn.isClosed) {
                    val read = fis.read(buf)
                    if (read < 0) {
                        if (offset == startOffset) {
                            conn.send(RcMessage.FileTransferChunk(transferId, offset, true, ByteArray(0)))
                        }
                        break
                    }
                    val slice = buf.copyOf(read)
                    digest.update(slice)
                    val nextOffset = offset + read
                    val isLast = nextOffset >= total
                    conn.send(RcMessage.FileTransferChunk(transferId, offset, isLast, slice))
                    offset = nextOffset
                    if (isLast) break
                }
            }
            conn.send(RcMessage.FileTransferDone(transferId, true, digest.digest(), ""))
        } catch (t: Throwable) {
            runCatching {
                conn.send(RcMessage.FileTransferDone(transferId, false, ByteArray(32), t.message ?: "read failed"))
            }
        }
    }

    override fun close() {
        for ((_, active) in incoming) {
            runCatching { active.raf.close() }
        }
        incoming.clear()
    }
}
