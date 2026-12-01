package com.uniqbrowser.media

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import java.util.Locale

/**
 * Voice search (v1.4, workstream B).
 *
 * Wraps [SpeechRecognizer] (free-form speech to text) and reports the best
 * transcript through [onResult]. The RECORD_AUDIO permission is already in
 * the manifest; the caller must still hold the runtime grant (Android 6+)
 * before calling [startListening] — [isAvailable] only reports whether a
 * recognizer exists on the device, not the permission state.
 *
 * Graceful fallback: when no recognizer is present ([isAvailable] false),
 * when creation throws, or when recognition errors, [onUnavailable] is
 * invoked with a human-readable reason and the caller should fall back to
 * typed input (the address bar). Nothing here ever shows a system dialog.
 *
 * Wiring (see INTEGRATION_B.md): call [startListening] from the address
 * bar's microphone affordance; on result, feed the transcript into the
 * existing search/navigate path exactly as if it had been typed.
 */
object VoiceSearch {

    /** True when this device has any speech recognizer at all. */
    @JvmStatic
    fun isAvailable(context: Context): Boolean =
        try {
            SpeechRecognizer.isRecognitionAvailable(context)
        } catch (_: Throwable) {
            false
        }

    /**
     * Starts one recognition session. Exactly one of [onResult] /
     * [onUnavailable] fires. [onResult] receives the best transcript (never
     * blank); [language] defaults to the device locale. The recognizer is
     * created, used once, and destroyed by this helper — the caller keeps no
     * reference and must not reuse it. Call [stopListening] only if you kept
     * the returned recognizer; normally the single-shot session ends itself.
     */
    @JvmStatic
    fun startListening(
        context: Context,
        language: Locale = Locale.getDefault(),
        onResult: (String) -> Unit,
        onUnavailable: (String) -> Unit
    ): SpeechRecognizer? {
        if (!isAvailable(context)) {
            onUnavailable("Voice search is not available on this device")
            return null
        }
        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (_: Throwable) {
            onUnavailable("Voice search could not start on this device")
            return null
        }
        var finished = false
        fun finishOnce(action: () -> Unit) {
            if (finished) return
            finished = true
            try {
                recognizer.destroy()
            } catch (_: Throwable) {
            }
            action()
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}

            override fun onError(error: Int) {
                val reason = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that — try typing instead"
                    SpeechRecognizer.ERROR_AUDIO -> "Microphone error — try typing instead"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice search needs a connection — try typing instead"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "Microphone permission is needed for voice search"
                    else -> "Voice search is unavailable — try typing instead"
                }
                finishOnce { onUnavailable(reason) }
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(
                    SpeechRecognizer.RESULTS_RECOGNITION
                ).orEmpty()
                val best = matches.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (best.isBlank()) {
                    finishOnce { onUnavailable("Didn't catch that — try typing instead") }
                } else {
                    finishOnce { onResult(best) }
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        try {
            recognizer.startListening(intent)
        } catch (_: Throwable) {
            finishOnce { onUnavailable("Voice search could not start on this device") }
            return null
        }
        return recognizer
    }

    /** Cancels an in-flight session started by [startListening]. */
    @JvmStatic
    fun stopListening(recognizer: SpeechRecognizer?) {
        if (recognizer == null) return
        try {
            recognizer.stopListening()
        } catch (_: Throwable) {
        }
        try {
            recognizer.destroy()
        } catch (_: Throwable) {
        }
    }

    /**
     * Convenience entry for the address-bar mic button: checks availability,
     * toasts the fallback reason when unavailable, and otherwise starts
     * listening. Returns the recognizer (or null).
     */
    @JvmStatic
    fun startFromMicButton(
        context: Context,
        onResult: (String) -> Unit
    ): SpeechRecognizer? = startListening(
        context,
        onResult = onResult,
        onUnavailable = { reason ->
            Toast.makeText(context, reason, Toast.LENGTH_SHORT).show()
        }
    )
}
