package com.lanremote.app.host

import android.graphics.Color
import android.graphics.Paint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.VideoCodec
import com.lanremote.app.proto.VideoFlags
import java.io.Closeable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware/software MediaCodec H.264 Annex-B encoder for Android Host mode.
 * Streams real screen content via MediaProjection VirtualDisplay when consented,
 * or renders a live dynamic telemetry surface canvas in headless/fallback mode.
 */
class ScreenEncoder(
    rawWidth: Int,
    rawHeight: Int,
    private val densityDpi: Int,
    fps: Int,
    bitrateKbps: Int,
    private val mediaProjection: MediaProjection?,
    private val statusLabel: () -> String,
    private val onFrame: (RcMessage.VideoFrame) -> Unit,
    private val onProjectionStopped: (() -> Unit)? = null
) : Closeable {
    companion object {
        private const val TAG = "RC_APP"
        private const val MIME_AVC = "video/avc"

        fun align16(v: Int): Int = ((v / 16) * 16).coerceAtLeast(16)
    }

    @Volatile
    var width: Int = align16(rawWidth.coerceIn(320, 1920))
        private set

    @Volatile
    var height: Int = align16(rawHeight.coerceIn(320, 1920))
        private set

    @Volatile
    var fps: Int = fps.coerceIn(10, 60)
        private set

    @Volatile
    var bitrateKbps: Int = bitrateKbps.coerceIn(500, 12_000)
        private set

    val usesMediaProjection: Boolean
        get() = mediaProjection != null

    val isRunning: Boolean
        get() = running.get() && codec != null

    private val running = AtomicBoolean(false)
    private val keyframeRequested = AtomicBoolean(true)
    private val framesEncoded = AtomicLong(0)
    private val codecLock = Any()

    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var inputSurface: Surface? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null
    @Volatile
    private var cachedSpsPps: ByteArray? = null
    @Volatile
    private var cachedLastKeyframe: ByteArray? = null

    private var drainThread: Thread? = null
    private var canvasThread: Thread? = null

    private fun createAndStartCodec(w: Int, h: Int, targetFps: Int, targetBitrateKbps: Int): Pair<MediaCodec, Surface> {
        val encoder = MediaCodec.createEncoderByType(MIME_AVC)
        try {
            val format = MediaFormat.createVideoFormat(MIME_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateKbps.coerceIn(500, 12_000) * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps.coerceIn(10, 60))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()
            return Pair(encoder, surface)
        } catch (t: Throwable) {
            runCatching { encoder.release() }
            throw t
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val (encoder, surface) = try {
            createAndStartCodec(width, height, fps, bitrateKbps)
        } catch (t: Throwable) {
            running.set(false)
            throw t
        }

        codec = encoder
        inputSurface = surface

        if (mediaProjection != null) {
            // Android 14+ (API 34+) requires registering a MediaProjection.Callback BEFORE createVirtualDisplay.
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "RC_APP: MediaProjection stopped by system")
                    close()
                    onProjectionStopped?.invoke()
                }
            }
            projectionCallback = cb
            try {
                mediaProjection.registerCallback(cb, Handler(Looper.getMainLooper()))
                virtualDisplay = mediaProjection.createVirtualDisplay(
                    "LanRemoteHost",
                    width,
                    height,
                    densityDpi.coerceAtLeast(160),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    null
                )
            } catch (t: Throwable) {
                // Clean up codec/surface/callback cleanly on failure so no resources leak
                projectionCallback = null
                runCatching { mediaProjection?.unregisterCallback(cb) }
                codec = null
                inputSurface = null
                runCatching { encoder.stop() }
                runCatching { encoder.release() }
                runCatching { surface.release() }
                running.set(false)
                throw t
            }
            Log.i(TAG, "RC_APP: HOST_ENCODER_STARTED mode=mediaProjection ${width}x${height}@${fps}fps ${bitrateKbps}kbps")
        } else {
            Log.i(TAG, "RC_APP: HOST_ENCODER_STARTED mode=fallbackCanvas ${width}x${height}@${fps}fps ${bitrateKbps}kbps")
            canvasThread = Thread({ runFallbackCanvasLoop(surface) }, "rc-host-canvas").apply {
                isDaemon = true
                start()
            }
        }

        drainThread = Thread({ runDrainLoop(encoder) }, "rc-host-encoder-drain").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Reconfigures MediaCodec resolution/fps/bitrate in-place while reusing the existing
     * MediaProjection VirtualDisplay via resize() + setSurface().
     * This is required on Android 14-17+ where calling createVirtualDisplay() twice on the
     * same MediaProjection throws SecurityException and revokes the projection token.
     */
    fun reconfigure(rawWidth: Int, rawHeight: Int, newFps: Int, newBitrateKbps: Int): Boolean {
        val nextW = align16(rawWidth.coerceIn(320, 1920))
        val nextH = align16(rawHeight.coerceIn(320, 1920))
        val nextFps = newFps.coerceIn(10, 60)
        val nextBitrate = newBitrateKbps.coerceIn(500, 12_000)

        synchronized(codecLock) {
            if (!running.get()) return false
            if (nextW == width && nextH == height && nextFps == fps && nextBitrate == bitrateKbps) {
                requestKeyFrame()
                return true
            }
            val vd = virtualDisplay ?: return false

            val (newEncoder, newSurface) = try {
                createAndStartCodec(nextW, nextH, nextFps, nextBitrate)
            } catch (t: Throwable) {
                Log.e(TAG, "ScreenEncoder reconfigure MediaCodec failed: ${t.message}", t)
                return false
            }

            val oldCodec = codec
            val oldSurface = inputSurface
            val oldDrain = drainThread

            try {
                vd.resize(nextW, nextH, densityDpi.coerceAtLeast(160))
                vd.setSurface(newSurface)
            } catch (t: Throwable) {
                Log.e(TAG, "ScreenEncoder VirtualDisplay resize/setSurface failed: ${t.message}", t)
                runCatching { newEncoder.stop() }
                runCatching { newEncoder.release() }
                runCatching { newSurface.release() }
                return false
            }

            width = nextW
            height = nextH
            fps = nextFps
            bitrateKbps = nextBitrate
            cachedSpsPps = null
            cachedLastKeyframe = null
            keyframeRequested.set(true)
            codec = newEncoder
            inputSurface = newSurface

            oldDrain?.interrupt()
            runCatching { oldCodec?.stop() }
            runCatching { oldCodec?.release() }
            runCatching { oldSurface?.release() }

            drainThread = Thread({ runDrainLoop(newEncoder) }, "rc-host-encoder-drain").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "RC_APP: HOST_ENCODER_RECONFIGURED mode=mediaProjection ${width}x${height}@${fps}fps ${bitrateKbps}kbps")
            return true
        }
    }

    fun getCachedCodecConfig(): RcMessage.VideoFrame? {
        val csd = cachedSpsPps ?: return null
        if (csd.isEmpty()) return null
        return RcMessage.VideoFrame(
            codec = VideoCodec.H264,
            frameFlags = VideoFlags.CODEC_CONFIG,
            ptsUs = 0L,
            width = width,
            height = height,
            rotation = 0,
            data = csd
        )
    }

    fun getCachedLastKeyframe(): RcMessage.VideoFrame? {
        val idr = cachedLastKeyframe ?: return null
        if (idr.isEmpty()) return null
        return RcMessage.VideoFrame(
            codec = VideoCodec.H264,
            frameFlags = VideoFlags.KEYFRAME,
            ptsUs = System.nanoTime() / 1000L,
            width = width,
            height = height,
            rotation = 0,
            data = idr
        )
    }

    fun requestKeyFrame() {
        keyframeRequested.set(true)
        val enc = codec ?: return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            enc.setParameters(params)
        }
    }

    private fun runFallbackCanvasLoop(surface: Surface) {
        val bgPaint = Paint().apply { color = Color.rgb(15, 23, 42) }
        val gridPaint = Paint().apply {
            color = Color.rgb(30, 41, 59)
            strokeWidth = 2f
        }
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(56, 189, 248)
            style = Paint.Style.FILL
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (width * 0.055f).coerceIn(24f, 48f)
            isFakeBoldText = true
        }
        val infoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(148, 163, 184)
            textSize = (width * 0.036f).coerceIn(18f, 34f)
        }
        val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(34, 197, 94)
            textSize = (width * 0.065f).coerceIn(28f, 56f)
            isFakeBoldText = true
        }
        val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        val frameDelayMs = (1000L / fps.coerceIn(10, 30)).coerceAtLeast(33L)
        var tick = 0

        while (running.get()) {
            try {
                val canvas = surface.lockCanvas(null)
                try {
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
                    var gx = 0f
                    while (gx < width) {
                        canvas.drawLine(gx, 0f, gx, height.toFloat(), gridPaint)
                        gx += 64f
                    }
                    var gy = 0f
                    while (gy < height) {
                        canvas.drawLine(0f, gy, width.toFloat(), gy, gridPaint)
                        gy += 64f
                    }
                    // Moving indicator bar proving live H.264 video frames
                    val barY = ((tick * 12) % height).toFloat()
                    canvas.drawRect(0f, barY, width.toFloat(), barY + 12f, accentPaint)

                    val pad = width * 0.08f
                    canvas.drawText("LAN Remote Android Host", pad, height * 0.28f, titlePaint)
                    canvas.drawText(timeFmt.format(Date()), pad, height * 0.38f, clockPaint)
                    canvas.drawText("Frame #$tick  (${width}x${height} H.264)", pad, height * 0.46f, infoPaint)
                    canvas.drawText(statusLabel(), pad, height * 0.54f, infoPaint)
                    canvas.drawText("Live Fallback Stream (Grant MediaProjection for full screen)", pad, height * 0.62f, infoPaint)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
                tick++
                Thread.sleep(frameDelayMs)
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                if (!running.get()) break
                Log.w(TAG, "Fallback canvas draw error: ${t.message}")
                runCatching { Thread.sleep(100) }
            }
        }
    }

    private fun runDrainLoop(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val startNs = System.nanoTime()
        while (running.get() && codec === encoder) {
            if (keyframeRequested.getAndSet(false)) {
                runCatching {
                    val b = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    encoder.setParameters(b)
                }
            }
            val outIdx = try {
                encoder.dequeueOutputBuffer(info, 25_000L)
            } catch (_: IllegalStateException) {
                break
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                runCatching {
                    val csd = extractCsdFromFormat(encoder.outputFormat)
                    if (csd != null && csd.isNotEmpty()) {
                        cachedSpsPps = csd
                        onFrame(
                            RcMessage.VideoFrame(
                                codec = VideoCodec.H264,
                                frameFlags = VideoFlags.CODEC_CONFIG,
                                ptsUs = 0L,
                                width = width,
                                height = height,
                                rotation = 0,
                                data = csd
                            )
                        )
                    }
                }
            } else if (outIdx >= 0) {
                try {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val ptsUs = if (info.presentationTimeUs > 0) {
                            info.presentationTimeUs
                        } else {
                            (System.nanoTime() - startNs) / 1000L
                        }

                        if (isConfig) {
                            cachedSpsPps = bytes
                            onFrame(
                                RcMessage.VideoFrame(
                                    codec = VideoCodec.H264,
                                    frameFlags = VideoFlags.CODEC_CONFIG,
                                    ptsUs = ptsUs,
                                    width = width,
                                    height = height,
                                    rotation = 0,
                                    data = bytes
                                )
                            )
                        } else {
                            val csd = cachedSpsPps
                            val payload = if (isKey && csd != null && !containsSps(bytes)) {
                                csd + bytes
                            } else {
                                bytes
                            }
                            if (isKey) {
                                cachedLastKeyframe = payload
                            }
                            val flags = if (isKey) VideoFlags.KEYFRAME else 0
                            onFrame(
                                RcMessage.VideoFrame(
                                    codec = VideoCodec.H264,
                                    frameFlags = flags,
                                    ptsUs = ptsUs,
                                    width = width,
                                    height = height,
                                    rotation = 0,
                                    data = payload
                                )
                            )
                            val count = framesEncoded.incrementAndGet()
                            if (count == 1L || count % 120L == 0L) {
                                Log.i(TAG, "RC_APP: HOST_VIDEO_FRAME_ENCODED count=$count bytes=${payload.size} key=$isKey")
                            }
                        }
                    }
                } finally {
                    runCatching { encoder.releaseOutputBuffer(outIdx, false) }
                }
            }
        }
    }

    private fun extractCsdFromFormat(fmt: MediaFormat?): ByteArray? {
        if (fmt == null) return null
        val out = java.io.ByteArrayOutputStream()
        for (i in 0..2) {
            val key = "csd-$i"
            if (fmt.containsKey(key)) {
                val bb = fmt.getByteBuffer(key) ?: continue
                val dup = bb.duplicate()
                dup.rewind()
                val arr = ByteArray(dup.remaining())
                dup.get(arr)
                out.write(arr)
            }
        }
        return if (out.size() > 0) out.toByteArray() else null
    }

    private fun containsSps(annexB: ByteArray): Boolean {
        for (i in 0 until annexB.size - 4) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0) {
                val nalIdx = when {
                    annexB[i + 2].toInt() == 1 -> i + 3
                    annexB[i + 2].toInt() == 0 && i + 4 < annexB.size && annexB[i + 3].toInt() == 1 -> i + 4
                    else -> -1
                }
                if (nalIdx in annexB.indices) {
                    val nalType = annexB[nalIdx].toInt() and 0x1F
                    if (nalType == 7) return true
                }
            }
        }
        return false
    }

    override fun close() {
        if (!running.getAndSet(false)) return
        synchronized(codecLock) {
            canvasThread?.interrupt()
            drainThread?.interrupt()
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            projectionCallback?.let { cb ->
                runCatching { mediaProjection?.unregisterCallback(cb) }
            }
            projectionCallback = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            runCatching { inputSurface?.release() }
            inputSurface = null
        }
    }
}
