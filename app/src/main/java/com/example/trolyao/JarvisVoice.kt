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
    private var engTts: TextToSpeech? = null
    private var vieTts: TextToSpeech? = null

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    private var isVieReady: Boolean = false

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
        if (engTts?.isSpeaking == true || vieTts?.isSpeaking == true || activeUtterances.isNotEmpty()) {
            return true
        }
        return System.currentTimeMillis() - lastSpeakEndMs < cooldownMs
    }

    fun statusSummary(): String {
        if (!isReady) return if (isInitializing) "INIT..." else "OFF"
        val en = if (engVoice != null) "EN" else "EN?"
        val vi = if (isVieReady && vieVoice != null) "VI" else "VI?"
        return "READY ($en+$vi)"
    }

    private fun createProgressListener() = object : UtteranceProgressListener() {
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
    }

    @Synchronized
    fun init(context: Context, onResult: (Boolean) -> Unit) {
        if (isReady && engTts != null) {
            onResult(true)
            return
        }
        pendingInitCallbacks.add(onResult)
        if (isInitializing) return

        isInitializing = true
        val appContext = context.applicationContext

        engTts = TextToSpeech(appContext) { status ->
            val callbacks: List<(Boolean) -> Unit>
            synchronized(this@JarvisVoice) {
                isInitializing = false
                if (status == TextToSpeech.SUCCESS) {
                    setupEngTts()
                    isReady = true
                } else {
                    isReady = false
                    engTts = null
                }
                callbacks = pendingInitCallbacks.toList()
                pendingInitCallbacks.clear()
            }
            val ok = isReady
            callbacks.forEach { cb -> handler.post { cb(ok) } }
        }

        vieTts = TextToSpeech(appContext) { status ->
            synchronized(this@JarvisVoice) {
                if (status == TextToSpeech.SUCCESS) {
                    setupVieTts()
                    isVieReady = true
                } else {
                    isVieReady = false
                    vieTts = null
                }
            }
        }
    }

    private fun setupEngTts() {
        engTts?.apply {
            engVoice = voices?.find { it.name == "en-gb-x-gba-local" }
                ?: voices?.firstOrNull { it.locale.language == "en" && !it.isNetworkConnectionRequired }
                ?: voices?.firstOrNull { it.locale.language == "en" }

            if (engVoice != null) {
                voice = engVoice
            } else {
                language = Locale.UK
            }
            setSpeechRate(1.0f)
            setOnUtteranceProgressListener(createProgressListener())
            Log.i("JARVIS", "EN TTS ready: voice=${engVoice?.name} net=${engVoice?.isNetworkConnectionRequired}")
        }
    }

    private fun setupVieTts() {
        vieTts?.apply {
            vieVoice = voices?.find { it.name == "vi-vn-x-vic-local" }
                ?: voices?.firstOrNull { it.locale.language == "vi" && !it.isNetworkConnectionRequired }
                ?: voices?.firstOrNull { it.locale.language == "vi" }

            if (vieVoice != null) {
                voice = vieVoice
            } else {
                language = Locale.forLanguageTag("vi-VN")
            }
            setSpeechRate(1.07f)
            setOnUtteranceProgressListener(createProgressListener())
            Log.i("JARVIS", "VI TTS ready: voice=${vieVoice?.name} net=${vieVoice?.isNetworkConnectionRequired}")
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
        val engine = engTts ?: return

        if (isInterrupt) {
            try {
                vieTts?.stop()
            } catch (_: Exception) {
            }
            ttsCallbacks.clear()
            activeUtterances.clear()
        }

        val utteranceId = "ENG_${utteranceSeq.incrementAndGet()}"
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
    private fun speakVietnamese(text: String, onComplete: (() -> Unit)? = null) {
        if (text.isBlank()) {
            onComplete?.invoke()
            return
        }
        val engine = if (isVieReady && vieTts != null) vieTts!! else engTts ?: return
        val utteranceId = "VIE_${utteranceSeq.incrementAndGet()}"
        activeUtterances.add(utteranceId)
        onComplete?.let { ttsCallbacks[utteranceId] = it }

        val rc = engine.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId)
        if (rc != TextToSpeech.SUCCESS) {
            activeUtterances.remove(utteranceId)
            ttsCallbacks.remove(utteranceId)
        }
    }

    @Synchronized
    fun speakHybrid(englishPart: String, vietnamesePart: String, onComplete: (() -> Unit)? = null) {
        if (!isReady) return

        when {
            englishPart.isBlank() && vietnamesePart.isBlank() -> onComplete?.invoke()
            vietnamesePart.isBlank() -> speak(englishPart, isInterrupt = false, onComplete = onComplete)
            englishPart.isBlank() -> speakVietnamese(vietnamesePart, onComplete = onComplete)
            else -> {
                speak(englishPart, isInterrupt = false) {
                    speakVietnamese(vietnamesePart, onComplete = onComplete)
                }
            }
        }
    }

    @Synchronized
    fun shutdown() {
        for (engine in listOf(engTts, vieTts)) {
            try {
                engine?.stop()
                engine?.shutdown()
            } catch (e: Exception) {
                Log.e("JARVIS", "Lỗi dọn dẹp TTS: ${e.message}")
            }
        }
        engTts = null
        vieTts = null
        isReady = false
        isVieReady = false
        isInitializing = false
        pendingInitCallbacks.clear()
        ttsCallbacks.clear()
        activeUtterances.clear()
    }
}
