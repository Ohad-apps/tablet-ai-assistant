package com.ohadapps.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import com.ohadapps.assistant.safety.FeatureFlags
import java.util.Locale

// Pure: strip markdown / symbols so TTS reads clean Hebrew.
fun cleanForSpeech(text: String): String = text
    .replace(Regex("```[\\s\\S]*?```"), " קוד. ")
    .replace(Regex("[#*_`>|]"), " ")
    .replace(Regex("https?://\\S+"), " קישור ")
    .replace(Regex("\\s+"), " ")
    .trim()
    .take(3500)

// Hebrew text-to-speech for assistant replies. Robotic is fine.
// Never speaks unless the הקראה flag is on; AgentRunner.stop() stops it.
object Tts {
    private var engine: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var pending: String? = null

    @Synchronized
    private fun ensure(ctx: Context) {
        if (engine != null) return
        val app = ctx.applicationContext
        engine = TextToSpeech(app) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                val he = Locale("he", "IL")
                val r = engine?.setLanguage(he)
                if (r == TextToSpeech.LANG_MISSING_DATA ||
                    r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine?.setLanguage(Locale("he"))
                }
                pending?.let { speakNow(it) }
                pending = null
            }
        }
    }

    private fun speakNow(text: String) {
        engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "assistant-reply")
    }

    fun speak(ctx: Context, text: String) {
        if (!FeatureFlags.tts(ctx)) return
        val clean = cleanForSpeech(text)
        if (clean.isBlank()) return
        ensure(ctx)
        if (ready) speakNow(clean) else pending = clean
    }

    fun stop() {
        pending = null
        runCatching { engine?.stop() }
    }

    fun isSpeaking(): Boolean = runCatching { engine?.isSpeaking == true }
        .getOrDefault(false)
}

// Hebrew speech recognition (he-IL) for chat + Dynamic Island.
// Caller must hold RECORD_AUDIO (chat requests it; island checks it).
// Recognized text goes through the normal send path — SafetyGate untouched.
object SpeechInput {
    private var recognizer: SpeechRecognizer? = null
    private val main = Handler(Looper.getMainLooper())

    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun isAvailable(ctx: Context): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(ctx) }
            .getOrDefault(false)

    fun listen(ctx: Context, onResult: (String) -> Unit, onError: (String) -> Unit) {
        if (!FeatureFlags.voiceIn(ctx)) { onError("קול נכנס כבוי בהגדרות"); return }
        if (!hasPermission(ctx)) { onError("חסרה הרשאת מיקרופון"); return }
        main.post {
            cancel()
            if (!isAvailable(ctx)) { onError("זיהוי דיבור לא זמין במכשיר"); return@post }
            val rec = SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
            recognizer = rec
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    destroy()
                    if (text.isBlank()) onError("לא שמעתי כלום, נסה שוב")
                    else onResult(text)
                }
                override fun onError(error: Int) {
                    destroy()
                    onError(when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "לא שמעתי כלום, נסה שוב"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            "חסרה הרשאת מיקרופון"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "זיהוי הדיבור צריך רשת"
                        else -> "שגיאת זיהוי דיבור ($error)"
                    })
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "he-IL")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "he-IL")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            runCatching { rec.startListening(intent) }
                .onFailure { destroy(); onError("אי אפשר להתחיל הקלטה") }
        }
    }

    fun cancel() {
        main.post { destroy() }
    }

    private fun destroy() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }
}
