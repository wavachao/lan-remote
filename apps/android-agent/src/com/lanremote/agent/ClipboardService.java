package com.lanremote.agent;

import android.content.AttributionSource;
import android.content.ClipData;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Privileged Android clipboard bridge using hidden IClipboard binder service.
 * Supports Android 11-15 AIDL method signature variations and suppresses echo loops
 * using originId + SHA-256 content hashes.
 */
public final class ClipboardService {
    public interface Listener {
        void onLocalClipboardChanged(RcProto.ClipboardSyncMsg msg);
    }

    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final long POLL_INTERVAL_MS = 500L;

    private final String originId;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object stateLock = new Object();

    private Object clipboardService;
    private final List<Method> getPrimaryClipMethods = new ArrayList<>();
    private final List<Method> setPrimaryClipMethods = new ArrayList<>();
    private byte[] lastHash = new byte[32];
    private Thread pollThread;

    public ClipboardService(String originId, Listener listener) {
        this.originId = originId;
        this.listener = listener;
        initBinder();
    }

    private void initBinder() {
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "clipboard");
            if (binder == null) {
                AgentMain.log("ClipboardService: clipboard binder unavailable");
                return;
            }
            Class<?> stubClass = Class.forName("android.content.IClipboard$Stub");
            clipboardService = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (clipboardService == null) {
                AgentMain.log("ClipboardService: IClipboard$Stub.asInterface returned null");
                return;
            }

            for (Method m : clipboardService.getClass().getMethods()) {
                if ("getPrimaryClip".equals(m.getName())) {
                    getPrimaryClipMethods.add(m);
                } else if ("setPrimaryClip".equals(m.getName())) {
                    setPrimaryClipMethods.add(m);
                }
            }
            AgentMain.log(
                    "ClipboardService initialized (get="
                            + describeOverloads(getPrimaryClipMethods)
                            + ", set="
                            + describeOverloads(setPrimaryClipMethods)
                            + ")");
        } catch (Throwable t) {
            AgentMain.log("ClipboardService init failed: " + t.getMessage());
        }
    }

    public synchronized void start() {
        if (running.getAndSet(true)) {
            return;
        }
        // Snapshot initial clipboard hash so we don't spuriously broadcast stale content on connect
        String initial = getClipboardText();
        if (initial != null && !initial.isEmpty()) {
            synchronized (stateLock) {
                lastHash = RcProto.sha256(initial.getBytes(StandardCharsets.UTF_8));
            }
        }
        pollThread = new Thread(this::pollLoop, "clipboard-poll");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    public synchronized void stop() {
        running.set(false);
        if (pollThread != null) {
            pollThread.interrupt();
            try {
                pollThread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            pollThread = null;
        }
    }

    public void handleRemoteSync(RcProto.ClipboardSyncMsg msg) {
        if (msg == null || msg.text == null) {
            return;
        }
        if (originId.equals(msg.originId)) {
            return;
        }
        byte[] computedHash = RcProto.sha256(msg.text.getBytes(StandardCharsets.UTF_8));
        synchronized (stateLock) {
            if (Arrays.equals(lastHash, computedHash) || Arrays.equals(lastHash, msg.contentHash)) {
                return;
            }
            lastHash = computedHash;
        }
        setClipboardTextInternal(msg.text);
    }

    /**
     * Programmatically sets the Android system clipboard (e.g. for Unicode TextInput paste)
     * without echoing a ClipboardSync back to the controller.
     */
    public boolean setLocalClipboardSilent(String text) {
        if (text == null) {
            return false;
        }
        byte[] hash = RcProto.sha256(text.getBytes(StandardCharsets.UTF_8));
        synchronized (stateLock) {
            lastHash = hash;
        }
        return setClipboardTextInternal(text);
    }

    public String getClipboardText() {
        if (clipboardService == null || getPrimaryClipMethods.isEmpty()) {
            return null;
        }
        for (Method m : getPrimaryClipMethods) {
            try {
                Object[] args = buildGetArgs(m.getParameterTypes());
                if (args == null) {
                    continue;
                }
                ClipData clip = (ClipData) m.invoke(clipboardService, args);
                if (clip == null || clip.getItemCount() == 0) {
                    return null;
                }
                CharSequence cs = clip.getItemAt(0).getText();
                return (cs != null) ? cs.toString() : null;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private boolean setClipboardTextInternal(String text) {
        if (clipboardService == null || setPrimaryClipMethods.isEmpty()) {
            return false;
        }
        Throwable lastErr = null;
        ClipData clip = ClipData.newPlainText("lanremote", text);
        for (Method m : setPrimaryClipMethods) {
            try {
                Object[] args = buildSetArgs(m.getParameterTypes(), clip);
                if (args == null) {
                    continue;
                }
                m.invoke(clipboardService, args);
                return true;
            } catch (Throwable t) {
                lastErr = (t.getCause() != null) ? t.getCause() : t;
            }
        }
        if (lastErr != null) {
            AgentMain.log(
                    "ClipboardService setPrimaryClip failed: "
                            + lastErr.getClass().getSimpleName()
                            + ": "
                            + lastErr.getMessage());
        }
        return false;
    }

    private static String describeOverloads(List<Method> methods) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < methods.size(); i++) {
            if (i > 0) sb.append(", ");
            Class<?>[] pts = methods.get(i).getParameterTypes();
            sb.append('(');
            for (int j = 0; j < pts.length; j++) {
                if (j > 0) sb.append(',');
                sb.append(pts[j].getSimpleName());
            }
            sb.append(')');
        }
        sb.append(']');
        return sb.toString();
    }

    private static Object createShellAttributionSource() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new AttributionSource.Builder(Process.myUid())
                    .setPackageName(SHELL_PACKAGE)
                    .build();
        }
        return null;
    }

    private static Object[] buildGetArgs(Class<?>[] paramTypes) {
        // Supports Android 11-17+ AIDL signatures including AttributionSource, deviceId, userId, flags
        Object[] args = new Object[paramTypes.length];
        int stringCount = 0;
        for (int i = 0; i < paramTypes.length; i++) {
            Class<?> pt = paramTypes[i];
            if (pt == String.class) {
                args[i] = (stringCount == 0) ? SHELL_PACKAGE : null;
                stringCount++;
            } else if (pt == int.class || pt == Integer.class) {
                args[i] = 0; // userId = 0, deviceId = 0 (DEVICE_ID_DEFAULT)
            } else if (pt == long.class || pt == Long.class) {
                args[i] = 0L;
            } else if (pt == boolean.class || pt == Boolean.class) {
                args[i] = false;
            } else if (Build.VERSION.SDK_INT >= 31 && pt == AttributionSource.class) {
                args[i] = createShellAttributionSource();
            } else {
                return null;
            }
        }
        return args;
    }

    private static Object[] buildSetArgs(Class<?>[] paramTypes, ClipData clip) {
        // Supports Android 11-17+ AIDL signatures including AttributionSource, deviceId, userId, flags
        Object[] args = new Object[paramTypes.length];
        int stringCount = 0;
        for (int i = 0; i < paramTypes.length; i++) {
            Class<?> pt = paramTypes[i];
            if (pt == ClipData.class) {
                args[i] = clip;
            } else if (pt == String.class) {
                args[i] = (stringCount == 0) ? SHELL_PACKAGE : null;
                stringCount++;
            } else if (pt == int.class || pt == Integer.class) {
                args[i] = 0; // userId = 0, deviceId = 0
            } else if (pt == long.class || pt == Long.class) {
                args[i] = 0L;
            } else if (pt == boolean.class || pt == Boolean.class) {
                args[i] = true;
            } else if (Build.VERSION.SDK_INT >= 31 && pt == AttributionSource.class) {
                args[i] = createShellAttributionSource();
            } else {
                return null;
            }
        }
        return args;
    }

    private void pollLoop() {
        while (running.get()) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                break;
            }
            if (!running.get()) {
                break;
            }
            String text = getClipboardText();
            if (text == null || text.isEmpty()) {
                continue;
            }
            byte[] hash = RcProto.sha256(text.getBytes(StandardCharsets.UTF_8));
            boolean changed;
            synchronized (stateLock) {
                changed = !Arrays.equals(lastHash, hash);
                if (changed) {
                    lastHash = hash;
                }
            }
            if (changed && listener != null) {
                listener.onLocalClipboardChanged(new RcProto.ClipboardSyncMsg(originId, hash, text));
            }
        }
    }
}
