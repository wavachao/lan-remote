package com.lanremote.app.controller

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.lanremote.app.proto.AudioCodec
import com.lanremote.app.proto.RcMessage
import java.io.Closeable

/**
 * Low-latency AudioTrack player for incoming PCM_S16LE AudioFrames.
 */
class AudioPlayer : Closeable {
    companion object {
        private const val TAG = "RC_APP"
    }

    private val lock = Any()
    private var track: AudioTrack? = null
    private var sampleRate: Int = 0
    private var channels: Int = 0
    private var muted: Boolean = false
    private var closed: Boolean = false

    fun setMuted(isMuted: Boolean) {
        synchronized(lock) {
            muted = isMuted
        }
    }

    fun play(frame: RcMessage.AudioFrame) {
        if (frame.codec != AudioCodec.PCM_S16LE || frame.data.isEmpty()) return
        synchronized(lock) {
            if (closed || muted) return
            val sr = frame.sampleRate.coerceIn(8_000, 96_000)
            val ch = frame.channels.coerceIn(1, 2)
            if (track == null || sampleRate != sr || channels != ch) {
                configureLocked(sr, ch)
            }
            val t = track ?: return
            runCatching {
                t.write(frame.data, 0, frame.data.size, AudioTrack.WRITE_NON_BLOCKING)
            }
        }
    }

    private fun configureLocked(sr: Int, ch: Int) {
        releaseTrackLocked()
        val channelMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sr, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(4096)
        try {
            val at = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            at.play()
            track = at
            sampleRate = sr
            channels = ch
        } catch (t: Throwable) {
            Log.w(TAG, "AudioTrack init failed: ${t.message}")
            releaseTrackLocked()
        }
    }

    private fun releaseTrackLocked() {
        val t = track ?: return
        track = null
        runCatching { t.pause() }
        runCatching { t.flush() }
        runCatching { t.release() }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            releaseTrackLocked()
        }
    }
}
