package com.lanremote.agent;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Process;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional internal audio capture streamer (48kHz stereo PCM_S16LE).
 * Attempts REMOTE_SUBMIX -> UNPROCESSED -> MIC and cleanly no-ops with a warning
 * if audio hardware is unavailable (e.g. emulator running with -no-audio).
 */
public final class AudioStreamer {
    public interface FrameCallback {
        void onAudioFrame(RcProto.AudioFrameMsg frame);
    }

    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_STEREO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    // 20 ms of 48kHz 16-bit stereo PCM = 48000 * 2 * 2 / 50 = 3840 bytes
    private static final int CHUNK_BYTES = 3840;

    private final FrameCallback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread captureThread;

    public AudioStreamer(FrameCallback callback) {
        this.callback = callback;
    }

    public synchronized void start() {
        stop();
        running.set(true);
        captureThread = new Thread(this::captureLoop, "audio-streamer");
        captureThread.setDaemon(true);
        captureThread.start();
    }

    public synchronized void stop() {
        running.set(false);
        if (captureThread != null) {
            captureThread.interrupt();
            try {
                captureThread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            captureThread = null;
        }
    }

    private static volatile Context cachedSystemContext;

    /**
     * Initializes ActivityThread.systemMain().getSystemContext() on the main Looper thread
     * so AudioRecord.Builder.setContext() has a valid base Context on Android 12-17+.
     */
    public static void initSystemContextOnMainThread() {
        if (cachedSystemContext != null) {
            return;
        }
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getMethod("currentActivityThread").invoke(null);
            if (at == null) {
                at = atClass.getMethod("systemMain").invoke(null);
            }
            if (at != null) {
                Object ctx = atClass.getMethod("getSystemContext").invoke(at);
                if (ctx instanceof Context) {
                    cachedSystemContext = (Context) ctx;
                }
            }
        } catch (Throwable t) {
            Throwable root = (t.getCause() != null) ? t.getCause() : t;
            AgentMain.log("AudioStreamer: initSystemContext unavailable: " + root.getMessage());
        }
    }

    private static Context resolveSystemContext() {
        return cachedSystemContext;
    }

    private static Context createShellContext() {
        Context base = resolveSystemContext();
        return new ContextWrapper(base) {
            @Override
            public String getPackageName() {
                return SHELL_PACKAGE;
            }

            @Override
            public String getOpPackageName() {
                return SHELL_PACKAGE;
            }

            @Override
            public String getAttributionTag() {
                return null;
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public int getDeviceId() {
                return 0;
            }

            @Override
            public AttributionSource getAttributionSource() {
                if (Build.VERSION.SDK_INT >= 31) {
                    return new AttributionSource.Builder(Process.myUid())
                            .setPackageName(SHELL_PACKAGE)
                            .build();
                }
                return null;
            }
        };
    }

    private static AudioRecord buildAudioRecord(int source, int bufSize) {
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .build();

        // Android 12-17+ requires a non-null Context/AttributionSource in standalone app_process
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                AudioRecord.Builder builder = new AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(bufSize);
                Context shellCtx = createShellContext();
                try {
                    Method setContext = AudioRecord.Builder.class.getMethod("setContext", Context.class);
                    setContext.invoke(builder, shellCtx);
                } catch (Throwable ignored) {
                }
                return builder.build();
            } catch (Throwable t) {
                Throwable root = (t.getCause() != null) ? t.getCause() : t;
                AgentMain.log("AudioStreamer: Builder.setContext fallback (" + root.getMessage() + ")");
            }
        }

        return new AudioRecord(source, SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufSize);
    }

    private void captureLoop() {
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        if (minBuf <= 0) {
            AgentMain.log("AudioStreamer: invalid minBufferSize=" + minBuf + "; audio capture disabled");
            return;
        }
        int bufSize = Math.max(minBuf * 2, CHUNK_BYTES * 4);

        int[] sources = new int[] {
            MediaRecorder.AudioSource.REMOTE_SUBMIX,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.MIC
        };
        String[] sourceNames = new String[] {"REMOTE_SUBMIX", "UNPROCESSED", "MIC"};

        AudioRecord recorder = null;
        String chosenSource = null;
        for (int i = 0; i < sources.length; i++) {
            AudioRecord candidate = null;
            try {
                candidate = buildAudioRecord(sources[i], bufSize);
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                    candidate.startRecording();
                    if (candidate.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder = candidate;
                        chosenSource = sourceNames[i];
                        break;
                    }
                }
            } catch (Throwable t) {
                Throwable root = (t.getCause() != null) ? t.getCause() : t;
                AgentMain.log("AudioStreamer: source " + sourceNames[i] + " failed: " + root.getMessage());
            }
            if (candidate != null) {
                try {
                    candidate.release();
                } catch (Throwable ignored) {
                }
            }
        }

        if (recorder == null) {
            AgentMain.log("AudioStreamer: no audio capture source available (emulator -no-audio or permission denied); continuing without audio");
            return;
        }

        AgentMain.log("AudioStreamer active using source=" + chosenSource + " 48kHz stereo PCM_S16LE");
        byte[] buf = new byte[CHUNK_BYTES];
        long startNs = System.nanoTime();
        int consecutiveErrors = 0;

        try {
            while (running.get()) {
                int n = recorder.read(buf, 0, buf.length);
                if (n > 0) {
                    consecutiveErrors = 0;
                    long ptsUs = (System.nanoTime() - startNs) / 1000L;
                    byte[] payload = (n == buf.length) ? buf.clone() : Arrays.copyOf(buf, n);
                    callback.onAudioFrame(
                            new RcProto.AudioFrameMsg(
                                    RcProto.AUDIO_CODEC_PCM_S16LE,
                                    SAMPLE_RATE,
                                    CHANNELS,
                                    ptsUs,
                                    payload));
                } else if (n < 0) {
                    consecutiveErrors++;
                    if (consecutiveErrors >= 10) {
                        AgentMain.log("AudioStreamer read failed repeatedly (code=" + n + "); stopping audio");
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            AgentMain.log("AudioStreamer loop ended: " + t.getMessage());
        } finally {
            try {
                recorder.stop();
            } catch (Throwable ignored) {
            }
            try {
                recorder.release();
            } catch (Throwable ignored) {
            }
        }
    }
}
