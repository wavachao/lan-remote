package com.lanremote.agent;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Surface;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Captures the Android screen and encodes live Annex-B H.264 (or H.265) VideoFrames via MediaCodec.
 *
 * Dual Capture Strategy for Android 11-15 reliability:
 * 1. Primary path: Mirrors the display onto MediaCodec's input Surface using Android 14/15
 *    DisplayManager.createVirtualDisplay(...) or Android 11-13 SurfaceControl.createDisplay(...).
 * 2. Automatic seamless fallback: If display mirroring is unavailable or produces no encoded frames
 *    within 1500ms (e.g. restricted Android 15 emulator/OEM builds), cleanly recreates MediaCodec
 *    and streams live frames via fast raw `screencap` (with `screencap -p` PNG fallback) drawn
 *    onto the MediaCodec input Surface via Canvas.
 */
public final class ScreenStreamer {
    public interface FrameCallback {
        void onVideoFrame(RcProto.VideoFrameMsg frame);
    }

    public static final class DisplayInfo {
        public final int width;
        public final int height;
        public final int rotationDeg; // 0, 90, 180, 270
        public final int layerStack;

        public DisplayInfo(int width, int height, int rotationDeg, int layerStack) {
            this.width = width;
            this.height = height;
            this.rotationDeg = rotationDeg;
            this.layerStack = layerStack;
        }
    }

    private static final long PRIMARY_TIMEOUT_MS = 1500L;

    private final FrameCallback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong encodedPictureFrames = new AtomicLong(0);
    private final Object codecLock = new Object();
    private final Object fallbackWakeLock = new Object();

    private volatile MediaCodec activeCodec;
    private volatile Surface activeInputSurface;
    private volatile VirtualDisplay virtualDisplay;
    private volatile IBinder surfaceControlDisplay;
    private volatile boolean fallbackMode = false;
    private volatile boolean keyframeRequested = false;

    private Thread controllerThread;
    private Thread drainThread;

    public ScreenStreamer(FrameCallback callback) {
        this.callback = callback;
    }

    public static DisplayInfo queryDisplayInfo() {
        // 1. Try DisplayManagerGlobal.getInstance().getDisplayInfo(0)
        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgClass.getMethod("getInstance").invoke(null);
            if (dmg != null) {
                Object info = dmgClass.getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
                if (info != null) {
                    int w = info.getClass().getField("logicalWidth").getInt(info);
                    int h = info.getClass().getField("logicalHeight").getInt(info);
                    int rot = info.getClass().getField("rotation").getInt(info);
                    int layerStack = 0;
                    try {
                        layerStack = info.getClass().getField("layerStack").getInt(info);
                    } catch (Throwable ignored) {
                    }
                    if (w > 0 && h > 0) {
                        return new DisplayInfo(w, h, (rot & 3) * 90, layerStack);
                    }
                }
            }
        } catch (Throwable t) {
            AgentMain.log("DisplayManagerGlobal.getDisplayInfo failed: " + t.getMessage());
        }

        // 2. Fallback: parse `wm size`
        try {
            Process p = Runtime.getRuntime().exec(new String[] {"wm", "size"});
            int w = 0;
            int h = 0;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    int colon = line.indexOf(':');
                    if (colon >= 0) {
                        String rhs = line.substring(colon + 1).trim();
                        int x = rhs.indexOf('x');
                        if (x > 0) {
                            w = Integer.parseInt(rhs.substring(0, x).trim());
                            h = Integer.parseInt(rhs.substring(x + 1).trim());
                        }
                    }
                }
            }
            p.waitFor();
            if (w > 0 && h > 0) {
                return new DisplayInfo(w, h, 0, 0);
            }
        } catch (Throwable ignored) {
        }

        return new DisplayInfo(1080, 2340, 0, 0);
    }

    public synchronized void start(RcProto.StreamConfigMsg config) {
        stop();
        running.set(true);
        encodedPictureFrames.set(0);
        fallbackMode = false;
        controllerThread = new Thread(() -> runPipeline(config), "screen-streamer");
        controllerThread.setDaemon(true);
        controllerThread.start();
    }

    public void requestKeyframe() {
        keyframeRequested = true;
        synchronized (codecLock) {
            MediaCodec c = activeCodec;
            if (c != null) {
                try {
                    Bundle params = new Bundle();
                    params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    c.setParameters(params);
                } catch (Throwable t) {
                    AgentMain.log("requestKeyframe setParameters failed: " + t.getMessage());
                }
            }
        }
        synchronized (fallbackWakeLock) {
            fallbackWakeLock.notifyAll();
        }
    }

    public synchronized void stop() {
        running.set(false);
        synchronized (fallbackWakeLock) {
            fallbackWakeLock.notifyAll();
        }
        releaseMirroringAndCodec();
        if (controllerThread != null) {
            controllerThread.interrupt();
            try {
                controllerThread.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            controllerThread = null;
        }
    }

    private void runPipeline(RcProto.StreamConfigMsg config) {
        DisplayInfo display = queryDisplayInfo();
        int targetW = display.width;
        int targetH = display.height;

        // Preserve display aspect ratio and match box orientation to actual display orientation
        // so requesting 1920x1080 on a portrait phone yields full 1920 long-edge instead of 1080.
        if (config.width > 0 && config.height > 0) {
            boolean displayPortrait = display.height > display.width;
            boolean configPortrait = config.height > config.width;
            int boxW = (displayPortrait != configPortrait) ? config.height : config.width;
            int boxH = (displayPortrait != configPortrait) ? config.width : config.height;
            double scale = Math.min(
                    (double) boxW / display.width,
                    (double) boxH / display.height);
            if (scale < 1.0) {
                targetW = (int) Math.round(display.width * scale);
                targetH = (int) Math.round(display.height * scale);
            } else {
                targetW = display.width;
                targetH = display.height;
            }
        }
        // Align to even dimensions for H.264/H.265 encoder compatibility
        targetW = Math.max(160, targetW & ~1);
        targetH = Math.max(160, targetH & ~1);

        int fps = (config.fps > 0) ? Math.max(5, Math.min(60, config.fps)) : 60;
        int bitrateBps = (config.bitrateKbps > 0)
                ? Math.max(300_000, Math.min(20_000_000, config.bitrateKbps * 1000))
                : 12_000_000;
        int requestedCodec = config.codec;

        AgentMain.log(
                "ScreenStreamer starting: display="
                        + display.width
                        + "x"
                        + display.height
                        + " rot="
                        + display.rotationDeg
                        + " encode="
                        + targetW
                        + "x"
                        + targetH
                        + " fps="
                        + fps
                        + " bitrate="
                        + (bitrateBps / 1000)
                        + "kbps codec="
                        + requestedCodec);

        // === Phase 1: Primary display mirroring path ===
        int actualCodec = startEncoder(requestedCodec, targetW, targetH, fps, bitrateBps, display.rotationDeg);
        if (actualCodec < 0) {
            AgentMain.log("ScreenStreamer failed to initialize MediaCodec");
            return;
        }

        boolean mirrorStarted = false;
        Surface surf = activeInputSurface;
        if (surf != null) {
            mirrorStarted = tryStartDisplayMirroring(display, targetW, targetH, surf);
        }

        if (mirrorStarted) {
            long deadline = System.currentTimeMillis() + PRIMARY_TIMEOUT_MS;
            while (running.get() && System.currentTimeMillis() < deadline) {
                if (encodedPictureFrames.get() > 0) {
                    break;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }

            if (encodedPictureFrames.get() > 0) {
                AgentMain.log("ScreenStreamer primary display mirroring active (frames=" + encodedPictureFrames.get() + ")");
                // Keep running until stop() is called
                while (running.get()) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                releaseMirroringAndCodec();
                return;
            }
            AgentMain.log("ScreenStreamer primary mirroring produced 0 frames in " + PRIMARY_TIMEOUT_MS + "ms; switching to fallback");
        } else {
            AgentMain.log("ScreenStreamer primary mirroring unavailable; switching to screencap fallback");
        }

        // === Phase 2: Clean MediaCodec re-init + screencap -> Canvas -> Surface fallback ===
        releaseMirroringAndCodec();
        if (!running.get()) {
            return;
        }

        fallbackMode = true;
        encodedPictureFrames.set(0);
        int fallbackCodec = startEncoder(requestedCodec, targetW, targetH, fps, bitrateBps, display.rotationDeg);
        if (fallbackCodec < 0) {
            AgentMain.log("ScreenStreamer fallback failed to initialize MediaCodec");
            return;
        }

        runScreencapFallbackLoop(targetW, targetH, fps);
        releaseMirroringAndCodec();
    }

    private int startEncoder(
            int requestedCodec, int width, int height, int fps, int bitrateBps, int rotationDeg) {
        int actualCodec = requestedCodec;
        String mime = (requestedCodec == RcProto.VIDEO_CODEC_H265)
                ? MediaFormat.MIMETYPE_VIDEO_HEVC
                : MediaFormat.MIMETYPE_VIDEO_AVC;

        MediaCodec codec = tryCreateAndStartCodec(mime, width, height, fps, bitrateBps);
        if (codec == null && requestedCodec == RcProto.VIDEO_CODEC_H265) {
            AgentMain.log("H.265 encoder unavailable, falling back to H.264");
            actualCodec = RcProto.VIDEO_CODEC_H264;
            codec = tryCreateAndStartCodec(MediaFormat.MIMETYPE_VIDEO_AVC, width, height, fps, bitrateBps);
        }
        if (codec == null) {
            return -1;
        }

        final MediaCodec finalCodec = codec;
        final int finalActualCodec = actualCodec;
        drainThread = new Thread(
                () -> drainEncoderLoop(finalCodec, finalActualCodec, width, height, rotationDeg),
                "video-drain");
        drainThread.setDaemon(true);
        drainThread.start();
        return actualCodec;
    }

    private MediaCodec tryCreateAndStartCodec(
            String mime, int width, int height, int fps, int bitrateBps) {
        MediaCodec codec = null;
        Surface surface = null;
        try {
            codec = MediaCodec.createEncoderByType(mime);
            MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            synchronized (codecLock) {
                activeCodec = codec;
                activeInputSurface = surface;
            }
            return codec;
        } catch (Throwable t) {
            AgentMain.log("MediaCodec init failed for " + mime + " " + width + "x" + height + ": " + t);
            if (surface != null) {
                try {
                    surface.release();
                } catch (Throwable ignored) {
                }
            }
            if (codec != null) {
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private void drainEncoderLoop(
            MediaCodec codec, int codecId, int width, int height, int rotationDeg) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] formatCsd = null;
        boolean emittedCodecConfig = false;

        while (running.get()) {
            synchronized (codecLock) {
                if (activeCodec != codec) {
                    break;
                }
            }
            try {
                int outIdx = codec.dequeueOutputBuffer(info, 50_000L);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    formatCsd = extractCsdFromFormat(outFmt);
                    if (formatCsd != null && formatCsd.length > 0 && !emittedCodecConfig) {
                        emittedCodecConfig = true;
                        callback.onVideoFrame(
                                new RcProto.VideoFrameMsg(
                                        codecId,
                                        RcProto.VIDEO_FLAG_CODEC_CONFIG,
                                        0L,
                                        width,
                                        height,
                                        rotationDeg,
                                        formatCsd));
                    }
                } else if (outIdx >= 0) {
                    try {
                        ByteBuffer buf = codec.getOutputBuffer(outIdx);
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            byte[] data = new byte[info.size];
                            buf.get(data);

                            boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            int frameFlags = 0;
                            if (isConfig) {
                                frameFlags |= RcProto.VIDEO_FLAG_CODEC_CONFIG;
                                formatCsd = data;
                                emittedCodecConfig = true;
                            }
                            if (isKey) {
                                frameFlags |= RcProto.VIDEO_FLAG_KEYFRAME;
                                // Always prepend/emit SPS+PPS (or VPS+SPS+PPS) before every keyframe if missing,
                                // so tab-switching or fresh WebCodecs decoders can configure immediately on IDR.
                                if (formatCsd != null
                                        && formatCsd.length > 0
                                        && !containsParameterSet(data, codecId)) {
                                    byte[] merged = new byte[formatCsd.length + data.length];
                                    System.arraycopy(formatCsd, 0, merged, 0, formatCsd.length);
                                    System.arraycopy(data, 0, merged, formatCsd.length, data.length);
                                    data = merged;
                                    emittedCodecConfig = true;
                                }
                            }

                            if (!isConfig) {
                                encodedPictureFrames.incrementAndGet();
                            }

                            callback.onVideoFrame(
                                    new RcProto.VideoFrameMsg(
                                            codecId,
                                            frameFlags,
                                            info.presentationTimeUs,
                                            width,
                                            height,
                                            rotationDeg,
                                            data));
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                }
            } catch (IllegalStateException e) {
                break;
            } catch (Throwable t) {
                AgentMain.log("Video drain error: " + t.getMessage());
                break;
            }
        }
    }

    private static boolean containsParameterSet(byte[] annexB, int codecId) {
        if (annexB == null || annexB.length < 5) {
            return false;
        }
        for (int i = 0; i < annexB.length - 4; i++) {
            if (annexB[i] == 0 && annexB[i + 1] == 0) {
                int nalIdx = -1;
                if (annexB[i + 2] == 1) {
                    nalIdx = i + 3;
                } else if (annexB[i + 2] == 0 && annexB[i + 3] == 1) {
                    nalIdx = i + 4;
                }
                if (nalIdx >= 0 && nalIdx < annexB.length) {
                    int first = annexB[nalIdx] & 0xFF;
                    if (codecId == RcProto.VIDEO_CODEC_H265) {
                        int nalType = (first >> 1) & 0x3F;
                        if (nalType == 32 || nalType == 33) {
                            return true;
                        }
                    } else {
                        int nalType = first & 0x1F;
                        if (nalType == 7) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static byte[] extractCsdFromFormat(MediaFormat fmt) {
        if (fmt == null) return null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (int i = 0; i <= 2; i++) {
            String key = "csd-" + i;
            if (fmt.containsKey(key)) {
                ByteBuffer bb = fmt.getByteBuffer(key);
                if (bb != null) {
                    ByteBuffer dup = bb.duplicate();
                    dup.rewind();
                    byte[] arr = new byte[dup.remaining()];
                    dup.get(arr);
                    baos.write(arr, 0, arr.length);
                }
            }
        }
        return baos.size() > 0 ? baos.toByteArray() : null;
    }

    private boolean tryStartDisplayMirroring(
            DisplayInfo display, int width, int height, Surface surface) {
        // Method 1: Android 14/15 static DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface)
        try {
            Method createVd = DisplayManager.class.getMethod(
                    "createVirtualDisplay",
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    Surface.class);
            if (Modifier.isStatic(createVd.getModifiers())) {
                VirtualDisplay vd = (VirtualDisplay) createVd.invoke(
                        null, "lanremote", width, height, 0, surface);
                if (vd != null) {
                    virtualDisplay = vd;
                    AgentMain.log("Primary capture: DisplayManager.createVirtualDisplay succeeded");
                    return true;
                }
            }
        } catch (Throwable t) {
            AgentMain.log("DisplayManager.createVirtualDisplay unavailable: " + t.getMessage());
        }

        // Method 2: Android 11-13 SurfaceControl.createDisplay
        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            Method createDisplay = scClass.getMethod("createDisplay", String.class, boolean.class);
            boolean secure = Build.VERSION.SDK_INT < 30;
            IBinder token = (IBinder) createDisplay.invoke(null, "lanremote", secure);
            if (token != null) {
                Method openTx = scClass.getMethod("openTransaction");
                Method closeTx = scClass.getMethod("closeTransaction");
                Method setSurface = scClass.getMethod("setDisplaySurface", IBinder.class, Surface.class);
                Method setProj = scClass.getMethod(
                        "setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class);
                Method setLayerStack = scClass.getMethod("setDisplayLayerStack", IBinder.class, int.class);

                openTx.invoke(null);
                try {
                    setSurface.invoke(null, token, surface);
                    setProj.invoke(
                            null,
                            token,
                            0,
                            new Rect(0, 0, display.width, display.height),
                            new Rect(0, 0, width, height));
                    setLayerStack.invoke(null, token, display.layerStack);
                } finally {
                    closeTx.invoke(null);
                }
                surfaceControlDisplay = token;
                AgentMain.log("Primary capture: SurfaceControl.createDisplay succeeded");
                return true;
            }
        } catch (Throwable t) {
            AgentMain.log("SurfaceControl.createDisplay unavailable: " + t.getMessage());
        }

        return false;
    }

    private void runScreencapFallbackLoop(int encW, int encH, int fps) {
        AgentMain.log("ScreenStreamer fallback loop started (" + encW + "x" + encH + " @" + fps + "fps)");
        long frameIntervalMs = Math.max(33L, 1000L / Math.min(fps, 30));
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        Rect dstRect = new Rect(0, 0, encW, encH);
        Rect srcRect = new Rect();
        boolean usePngFallback = false;

        while (running.get()) {
            long startMs = System.currentTimeMillis();
            Surface surf;
            synchronized (codecLock) {
                surf = activeInputSurface;
            }
            if (surf == null || !surf.isValid()) {
                break;
            }

            Bitmap bmp = null;
            try {
                if (!usePngFallback) {
                    bmp = captureViaScreencapRaw();
                    if (bmp == null) {
                        AgentMain.log("Raw screencap unavailable, switching to screencap -p PNG");
                        usePngFallback = true;
                    }
                }
                if (bmp == null && usePngFallback) {
                    bmp = captureViaScreencapPng();
                }

                if (bmp != null) {
                    srcRect.set(0, 0, bmp.getWidth(), bmp.getHeight());
                    Canvas canvas = null;
                    try {
                        canvas = surf.lockCanvas(null);
                        if (canvas != null) {
                            canvas.drawBitmap(bmp, srcRect, dstRect, paint);
                        }
                    } finally {
                        if (canvas != null) {
                            surf.unlockCanvasAndPost(canvas);
                        }
                    }
                    bmp.recycle();
                    bmp = null;
                }
            } catch (Throwable t) {
                AgentMain.log("Fallback capture frame error: " + t.getMessage());
                if (bmp != null) {
                    bmp.recycle();
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    break;
                }
            }

            if (keyframeRequested) {
                keyframeRequested = false;
                continue;
            }

            long elapsed = System.currentTimeMillis() - startMs;
            long sleepMs = frameIntervalMs - elapsed;
            if (sleepMs > 0) {
                synchronized (fallbackWakeLock) {
                    try {
                        fallbackWakeLock.wait(sleepMs);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }
    }

    private static Bitmap captureViaScreencapRaw() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[] {"screencap"});
            byte[] raw = readAllBytes(p.getInputStream());
            int exit = p.waitFor();
            if (exit != 0 || raw.length < 16) {
                return null;
            }
            ByteBuffer hdr = ByteBuffer.wrap(raw, 0, 16).order(ByteOrder.LITTLE_ENDIAN);
            int w = hdr.getInt();
            int h = hdr.getInt();
            int format = hdr.getInt();
            // RGBA_8888 is pixel format 1
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || format != 1) {
                return null;
            }
            long expectedPixelsLong = (long) w * (long) h * 4L;
            if (expectedPixelsLong > Integer.MAX_VALUE) {
                return null;
            }
            int expectedPixels = (int) expectedPixelsLong;
            int headerLen;
            if (raw.length == 16 + expectedPixels) {
                headerLen = 16;
            } else if (raw.length == 12 + expectedPixels) {
                headerLen = 12;
            } else {
                return null;
            }
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw, headerLen, expectedPixels));
            return bmp;
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private static Bitmap captureViaScreencapPng() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[] {"screencap", "-p"});
            byte[] png = readAllBytes(p.getInputStream());
            int exit = p.waitFor();
            if (exit != 0 || png.length < 32) {
                return null;
            }
            return BitmapFactory.decodeByteArray(png, 0, png.length);
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256 * 1024);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }

    private void releaseMirroringAndCodec() {
        VirtualDisplay vd = virtualDisplay;
        virtualDisplay = null;
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignored) {
            }
        }

        IBinder scToken = surfaceControlDisplay;
        surfaceControlDisplay = null;
        if (scToken != null) {
            try {
                Class<?> scClass = Class.forName("android.view.SurfaceControl");
                scClass.getMethod("destroyDisplay", IBinder.class).invoke(null, scToken);
            } catch (Throwable ignored) {
            }
        }

        MediaCodec codecToRelease;
        Surface surfaceToRelease;
        synchronized (codecLock) {
            codecToRelease = activeCodec;
            activeCodec = null;
            surfaceToRelease = activeInputSurface;
            activeInputSurface = null;
        }

        if (drainThread != null && drainThread != Thread.currentThread()) {
            drainThread.interrupt();
            try {
                drainThread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            drainThread = null;
        }

        if (codecToRelease != null) {
            try {
                codecToRelease.stop();
            } catch (Throwable ignored) {
            }
            try {
                codecToRelease.release();
            } catch (Throwable ignored) {
            }
        }

        if (surfaceToRelease != null) {
            try {
                surfaceToRelease.release();
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isFallbackMode() {
        return fallbackMode;
    }
}
