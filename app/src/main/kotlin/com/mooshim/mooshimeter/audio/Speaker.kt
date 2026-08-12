package com.mooshim.mooshimeter.audio

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Speaks readings aloud.
 *
 * Ported from legacy-app common/Util.java:70-85,:450-454.
 *
 * Two things are done differently. The engine is created lazily on first use rather than for
 * every process at startup — a TTS engine binds a service and holds it, which is not free for
 * users who never turn speech on. And [isSpeaking] is tracked from the utterance callbacks
 * rather than by asking the engine: `TextToSpeech.isSpeaking()` reports false in the gap between
 * `speak()` returning and synthesis actually starting, so polling it lets a second utterance in
 * and the two stutter over each other. That was the bug fixed in commit e0237e2, and asking the
 * engine is precisely the check that let it happen.
 */
class Speaker(private val context: Context) {

    private var engine: TextToSpeech? = null
    private val ready = AtomicBoolean(false)
    private val speaking = AtomicBoolean(false)

    val isSpeaking: Boolean get() = speaking.get()

    /**
     * Whether the engine has finished binding.
     *
     * Callers must gate on this rather than calling [speak] hopefully: binding takes a second or
     * two, and a reading dropped during that window is a reading the throttle has already
     * counted as spoken, so the user waits out a full cooldown in silence.
     */
    val isReady: Boolean get() = ready.get()

    /** Builds the engine if needed. Idempotent. */
    fun prepare() {
        if (engine != null) return
        engine = TextToSpeech(context) { status ->
            if (status != TextToSpeech.SUCCESS) {
                // Worth a loud log: a failure here is silent by nature, and the usual cause is
                // a missing <queries> entry rather than a missing engine.
                MeterAudioLog.w("No text-to-speech engine available (status $status)")
                return@TextToSpeech
            }
            try {
                engine?.language = Locale.US
            } catch (e: IllegalArgumentException) {
                // Some engines throw here for a locale they nonetheless handle. The Java hit
                // this on a Galaxy S6 and swallowed it; the default language is fine.
                MeterAudioLog.w("TTS rejected en-US, using the engine default: ${e.message}")
            }
            engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { speaking.set(true) }
                override fun onDone(utteranceId: String?) { speaking.set(false) }

                @Deprecated("Required by the abstract base", ReplaceWith(""))
                override fun onError(utteranceId: String?) { speaking.set(false) }

                override fun onError(utteranceId: String?, errorCode: Int) { speaking.set(false) }
            })
            ready.set(true)
        }
    }

    /** Speaks [text], interrupting anything already queued. No-op until the engine is ready. */
    fun speak(text: String) {
        if (!ready.get()) return
        speaking.set(true)
        engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
    }

    fun stop() {
        engine?.stop()
        speaking.set(false)
    }

    fun release() {
        engine?.stop()
        engine?.shutdown()
        engine = null
        ready.set(false)
        speaking.set(false)
    }

    private companion object {
        const val UTTERANCE_ID = "reading"
    }
}

/** Small seam so the audio classes can log without each taking a tag constant. */
internal object MeterAudioLog {
    private const val TAG = "MeterAudio"
    fun w(message: String) = android.util.Log.w(TAG, message)
}
