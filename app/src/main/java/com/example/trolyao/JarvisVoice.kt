package com.example.trolyao

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object JarvisVoice {
    private var tts: TextToSpeech? = null
    @Volatile
    var isReady: Boolean = false
        private set

    private var isInitializing: Boolean = false
    private val pendingInitCallbacks = mutableListOf<(Boolean) -> Unit>()
    private val ttsCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val activeUtterances = ConcurrentHashMap.newKeySet<String>()
    private val utteranceSeq = AtomicLong(0L)
    private val handler = Handler(Looper.getMainLooper())

    private var engVoice: Voice? = null
    private var vieVoice: Voice? = null
    @Volatile
    private var lastSpeakEndMs: Long = 0L

    fun isSpeakingOrCoolingDown(cooldownMs: Long = 200L): Boolean {
        if (tts?.isSpeaking == true || activeUtterances.isNotEmpty()) return true
        return System.currentTimeMillis() - lastSpeakEndMs < cooldownMs
    }

    fun statusSummary(): String {
        if (!isReady) return if (isInitializing) "INIT..." else "OFF"
        val en = if (engVoice != null) "EN" else "EN?"
        val vi = if (vieVoice != null) "VI" else "VI?"
        return "READY ($en+$vi)"
    }

    @Synchronized
    fun init(context: Context, onResult: (Boolean) -> Unit) {
        if (isReady && tts != null) {
            onResult(true)
            return
        }
        pendingInitCallbacks.add(onResult)
        if (isInitializing) return

        isInitializing = true
        val appContext = context.applicationContext
        tts = TextToSpeech(appContext) { status ->
            val callbacks: List<(Boolean) -> Unit>
            synchronized(this@JarvisVoice) {
                isInitializing = false
                if (status == TextToSpeech.SUCCESS) {
                    setupTTS()
                    isReady = true
                } else {
                    isReady = false
                    tts = null
                }
                callbacks = pendingInitCallbacks.toList()
                pendingInitCallbacks.clear()
            }
            val ok = isReady
            callbacks.forEach { cb -> handler.post { cb(ok) } }
        }
    }

    private fun setupTTS() {
        tts?.apply {
            engVoice = voices?.find { it.name == "en-gb-x-gba-local" }
                ?: voices?.firstOrNull { it.locale.language == "en" && !it.isNetworkConnectionRequired }
                ?: voices?.firstOrNull { it.locale.language == "en" }

            vieVoice = voices?.find { it.name == "vi-vn-x-vic-local" }
                ?: voices?.firstOrNull { it.locale.language == "vi" && !it.isNetworkConnectionRequired }
                ?: voices?.firstOrNull { it.locale.language == "vi" }

            if (engVoice != null) {
                voice = engVoice
            } else {
                language = Locale.UK
            }

            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onError(utteranceId: String?) {
                    handleUtteranceFinished(utteranceId, runCallback = false)
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    handleUtteranceFinished(utteranceId, runCallback = false)
                }

                override fun onDone(utteranceId: String?) {
                    handleUtteranceFinished(utteranceId, runCallback = true)
                }
            })
        }
    }

    private fun handleUtteranceFinished(utteranceId: String?, runCallback: Boolean) {
        if (utteranceId != null) {
            activeUtterances.remove(utteranceId)
        }
        if (activeUtterances.isEmpty()) {
            lastSpeakEndMs = System.currentTimeMillis()
        }
        val action = if (utteranceId != null) ttsCallbacks.remove(utteranceId) else null
        if (runCallback && action != null) {
            handler.post { action.invoke() }
        }
    }

    @Synchronized
    fun speak(text: String, isInterrupt: Boolean = false, onComplete: (() -> Unit)? = null) {
        if (!isReady || text.isBlank()) return
        val engine = tts ?: return

        if (isInterrupt) {
            ttsCallbacks.clear()
            activeUtterances.clear()
        }

        if (engVoice != null) {
            engine.voice = engVoice
        } else {
            engine.language = Locale.UK
        }
        engine.setSpeechRate(1.0f)

        val utteranceId = "JARVIS_${utteranceSeq.incrementAndGet()}"
        activeUtterances.add(utteranceId)
        onComplete?.let { ttsCallbacks[utteranceId] = it }

        val mode = if (isInterrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val rc = engine.speak(text, mode, null, utteranceId)
        if (rc != TextToSpeech.SUCCESS) {
            activeUtterances.remove(utteranceId)
            ttsCallbacks.remove(utteranceId)
        }
    }

    @Synchronized
    fun speakHybrid(englishPart: String, vietnamesePart: String, onComplete: (() -> Unit)? = null) {
        if (!isReady) return
        val engine = tts ?: return

        if (englishPart.isNotBlank()) {
            if (engVoice != null) engine.voice = engVoice else engine.language = Locale.UK
            engine.setSpeechRate(1.0f)
            val enId = "JARVIS_${utteranceSeq.incrementAndGet()}"
            activeUtterances.add(enId)
            val rc = engine.speak(englishPart, TextToSpeech.QUEUE_ADD, null, enId)
            if (rc != TextToSpeech.SUCCESS) {
                activeUtterances.remove(enId)
            }
        }

        if (vietnamesePart.isNotBlank()) {
            if (vieVoice != null) engine.voice = vieVoice else engine.language = Locale.forLanguageTag("vi-VN")
            engine.setSpeechRate(1.07f)
            val viId = "JARVIS_${utteranceSeq.incrementAndGet()}"
            activeUtterances.add(viId)
            onComplete?.let { ttsCallbacks[viId] = it }
            val rc = engine.speak(vietnamesePart, TextToSpeech.QUEUE_ADD, null, viId)
            if (rc != TextToSpeech.SUCCESS) {
                activeUtterances.remove(viId)
                ttsCallbacks.remove(viId)
            }
        }

        // Restore English default right after enqueuing the Vietnamese segment
        if (engVoice != null) engine.voice = engVoice else engine.language = Locale.UK
        engine.setSpeechRate(1.0f)
    }

    @Synchronized
    fun shutdown() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
            Log.e("JARVIS", "Lỗi dọn dẹp TTS: ${e.message}")
        } finally {
            tts = null
            isReady = false
            isInitializing = false
            pendingInitCallbacks.clear()
            ttsCallbacks.clear()
            activeUtterances.clear()
        }
    }
}
