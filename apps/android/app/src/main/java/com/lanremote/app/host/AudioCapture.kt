package com.lanremote.app.host

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import androidx.core.content.ContextCompat
import com.lanremote.app.proto.AudioCodec
import com.lanremote.app.proto.RcMessage
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures internal playback audio via AudioPlaybackCaptureConfiguration (Android 10+ / API 29+)
 * when MediaProjection and RECORD_AUDIO permission are active. Gracefully no-ops otherwise.
 */
class AudioCapture(
    private val context: Context,
    private val mediaProjection: MediaProjection?,
    private val onAudioFrame: (RcMessage.AudioFrame) -> Unit
) : Closeable {
    companion object {
        private const val TAG = "RC_APP"
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        private const val FRAME_BYTES = (SAMPLE_RATE / 50) * CHANNELS * 2 // 20ms PCM_S16LE
    }

    private val running = AtomicBoolean(false)
    @Volatile
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null

    fun start() {
        val proj = mediaProjection ?: return
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Log.i(TAG, "AudioPlaybackCapture skipped: RECORD_AUDIO permission not granted")
            return
        }
        if (!running.compareAndSet(false, true)) return

        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 2)

            val rec = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                running.set(false)
                return
            }

            recorder = rec
            rec.startRecording()
            thread = Thread({ runLoop(rec) }, "rc-host-audio").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "RC_APP: HOST_AUDIO_CAPTURE_STARTED ${SAMPLE_RATE}Hz stereo")
        } catch (t: Throwable) {
            Log.w(TAG, "AudioPlaybackCapture unavailable: ${t.message}")
            running.set(false)
        }
    }

    private fun runLoop(rec: AudioRecord) {
        val buf = ByteArray(FRAME_BYTES)
        val startNs = System.nanoTime()
        while (running.get()) {
            val read = try {
                rec.read(buf, 0, buf.size)
            } catch (_: Throwable) {
                break
            }
            if (read > 0) {
                val ptsUs = (System.nanoTime() - startNs) / 1000L
                onAudioFrame(
                    RcMessage.AudioFrame(
                        codec = AudioCodec.PCM_S16LE,
                        sampleRate = SAMPLE_RATE,
                        channels = CHANNELS,
                        ptsUs = ptsUs,
                        data = buf.copyOf(read)
                    )
                )
            } else if (read < 0) {
                break
            }
        }
    }

    override fun close() {
        if (!running.getAndSet(false)) return
        thread?.interrupt()
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
    }
}
