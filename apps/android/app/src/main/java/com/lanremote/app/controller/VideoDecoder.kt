package com.lanremote.app.controller

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.VideoCodec
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware-accelerated MediaCodec H.264 / H.265 decoder outputting directly onto a SurfaceView Surface.
 * Handles SPS/PPS codec config caching, IDR sync on attach, and dynamic resolution changes.
 */
class VideoDecoder(
    private val onRenderedFrame: (count: Long, width: Int, height: Int) -> Unit,
    private val onRequestKeyframe: () -> Unit
) : Closeable {
    companion object {
        private const val TAG = "RC_APP"
    }

    private val lock = Any()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var configuredCodec: VideoCodec? = null
    private var configuredWidth: Int = 0
    private var configuredHeight: Int = 0
    private var cachedConfig: ByteArray? = null
    private var waitingForKeyframe: Boolean = true
    private var closed: Boolean = false
    private val renderedCount = AtomicLong(0)

    fun attachSurface(newSurface: Surface?) {
        synchronized(lock) {
            if (closed) return
            if (surface === newSurface) return
            releaseCodecLocked()
            surface = newSurface
            waitingForKeyframe = true
            if (newSurface != null && newSurface.isValid) {
                onRequestKeyframe()
            }
        }
    }

    fun decode(frame: RcMessage.VideoFrame) {
        synchronized(lock) {
            if (closed) return
            val targetSurface = surface
            val isPureCodecConfig = frame.isCodecConfig && !frame.isKeyframe
            if (isPureCodecConfig) {
                cachedConfig = frame.data
                if (targetSurface != null && targetSurface.isValid && codec != null) {
                    queueInputLocked(frame.data, frame.ptsUs, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                }
                return
            }

            if (targetSurface == null || !targetSurface.isValid) {
                return
            }

            val needReconfigure = codec == null ||
                configuredCodec != frame.codec ||
                (frame.width > 0 && frame.height > 0 &&
                    (frame.width != configuredWidth || frame.height != configuredHeight))

            if (needReconfigure) {
                val w = if (frame.width > 0) frame.width else 1280
                val h = if (frame.height > 0) frame.height else 720
                if (!configureLocked(frame.codec, w, h, targetSurface)) {
                    return
                }
                waitingForKeyframe = true
                if (!frame.isCodecConfig) {
                    cachedConfig?.let { cfg ->
                        queueInputLocked(cfg, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    }
                }
            }

            if (waitingForKeyframe) {
                val hasKey = frame.isKeyframe || containsIdrOrSps(frame.data, frame.codec)
                if (!hasKey) {
                    return
                }
                waitingForKeyframe = false
            }

            val flags = if (frame.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            queueInputLocked(frame.data, frame.ptsUs, flags)
            drainOutputLocked()
        }
    }

    private fun configureLocked(
        videoCodec: VideoCodec,
        width: Int,
        height: Int,
        targetSurface: Surface
    ): Boolean {
        releaseCodecLocked()
        val mime = when (videoCodec) {
            VideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            VideoCodec.H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
        }
        return try {
            val dec = MediaCodec.createDecoderByType(mime)
            val format = MediaFormat.createVideoFormat(mime, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            dec.configure(format, targetSurface, null, 0)
            dec.start()
            codec = dec
            configuredCodec = videoCodec
            configuredWidth = width
            configuredHeight = height
            Log.i(TAG, "RC_APP: VIDEO_DECODER_CONFIGURED mime=$mime ${width}x${height}")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to configure MediaCodec decoder ($mime ${width}x${height}): ${t.message}", t)
            releaseCodecLocked()
            false
        }
    }

    private fun queueInputLocked(data: ByteArray, ptsUs: Long, flags: Int) {
        val dec = codec ?: return
        try {
            val inIdx = dec.dequeueInputBuffer(10_000L)
            if (inIdx >= 0) {
                val buf = dec.getInputBuffer(inIdx)
                if (buf != null) {
                    buf.clear()
                    val len = data.size.coerceAtMost(buf.remaining())
                    buf.put(data, 0, len)
                    dec.queueInputBuffer(inIdx, 0, len, ptsUs, flags)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Decoder queueInput error: ${t.message}")
            releaseCodecLocked()
            waitingForKeyframe = true
            onRequestKeyframe()
        }
    }

    private fun drainOutputLocked() {
        val dec = codec ?: return
        val info = MediaCodec.BufferInfo()
        try {
            var waitUs = if (renderedCount.get() == 0L) 15_000L else 2_000L
            while (true) {
                val outIdx = dec.dequeueOutputBuffer(info, waitUs)
                waitUs = 0L
                when {
                    outIdx >= 0 -> {
                        val render = info.size > 0
                        dec.releaseOutputBuffer(outIdx, render)
                        if (render) {
                            val count = renderedCount.incrementAndGet()
                            onRenderedFrame(count, configuredWidth, configuredHeight)
                            if (count == 1L || count == 10L || count == 30L || count % 60L == 0L) {
                                Log.i(
                                    TAG,
                                    "RC_APP: VIDEO_FRAME_RENDERED count=$count width=$configuredWidth height=$configuredHeight"
                                )
                            }
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = dec.outputFormat
                        val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        if (w > 0 && h > 0) {
                            configuredWidth = w
                            configuredHeight = h
                        }
                    }
                    else -> break
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Decoder drainOutput error: ${t.message}")
            releaseCodecLocked()
            waitingForKeyframe = true
            onRequestKeyframe()
        }
    }

    private fun containsIdrOrSps(annexB: ByteArray, codecType: VideoCodec): Boolean {
        for (i in 0 until annexB.size - 4) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0) {
                val nalIdx = when {
                    annexB[i + 2].toInt() == 1 -> i + 3
                    annexB[i + 2].toInt() == 0 && i + 4 < annexB.size && annexB[i + 3].toInt() == 1 -> i + 4
                    else -> -1
                }
                if (nalIdx in annexB.indices) {
                    val b = annexB[nalIdx].toInt() and 0xFF
                    if (codecType == VideoCodec.H264) {
                        val nalType = b and 0x1F
                        if (nalType == 5 || nalType == 7) return true
                    } else {
                        val nalType = (b ushr 1) and 0x3F
                        if (nalType in 19..21 || nalType == 32 || nalType == 33) return true
                    }
                }
            }
        }
        return false
    }

    private fun releaseCodecLocked() {
        val dec = codec ?: return
        codec = null
        runCatching { dec.stop() }
        runCatching { dec.release() }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            releaseCodecLocked()
            surface = null
        }
    }
}
