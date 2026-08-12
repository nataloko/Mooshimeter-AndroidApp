package com.mooshim.mooshimeter.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.mooshim.meter.model.ToneWaveform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The continuity buzzer: a continuous 800 Hz tone for as long as the leads are shorted.
 *
 * Ported from legacy-app common/Alerter.java:51-150, with the refill mechanism replaced.
 *
 * The Java refilled the track from `AudioTrack.OnPlaybackPositionUpdateListener`, which fires on
 * a framework thread and silently stops delivering if the track underruns — the tone would cut
 * out and not come back. Here a coroutine writes the body buffer in a loop; `AudioTrack.write`
 * blocks until the buffer has room, so the loop paces itself against the hardware and cannot
 * run ahead or fall behind.
 */
class ContinuityTone(private val scope: CoroutineScope) {

    private var track: AudioTrack? = null
    private var writer: Job? = null

    @Volatile
    private var sounding = false

    /** Starts the tone if it is not already sounding. Safe to call on every sample. */
    fun start() {
        if (sounding) return
        sounding = true

        val track = track ?: createTrack().also { track = it }
        writer?.cancel()
        writer = scope.launch(Dispatchers.IO) {
            track.play()
            // The ramp, then body buffers for as long as the short persists.
            track.write(ToneWaveform.leadIn, 0, ToneWaveform.leadIn.size)
            while (isActive && sounding) {
                track.write(ToneWaveform.body, 0, ToneWaveform.body.size)
            }
            // Ramp down, then let the queued audio drain rather than truncating it.
            track.write(ToneWaveform.leadOut, 0, ToneWaveform.leadOut.size)
            track.stop()
        }
    }

    /** Stops the tone after its lead-out, so it ends without a click. */
    fun stop() {
        sounding = false
    }

    fun release() {
        sounding = false
        writer?.cancel()
        writer = null
        track?.release()
        track = null
    }

    private fun createTrack(): AudioTrack {
        ToneWaveform.assertPeriodAligned()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(ToneWaveform.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minBytes = AudioTrack.getMinBufferSize(
            ToneWaveform.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // Two body buffers of headroom, so a scheduling hiccup cannot underrun the track.
        val bytes = maxOf(minBytes, 2 * BYTES_PER_SAMPLE * ToneWaveform.body.size)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // The Java used the deprecated STREAM_RING. Sonification is what this
                    // actually is, and unlike a media usage it is not ducked by other audio.
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(format)
            .setBufferSizeInBytes(bytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private companion object {
        const val BYTES_PER_SAMPLE = 2
    }
}
