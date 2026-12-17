package com.example.trolyao

interface VoiceEngine {
    interface Listener {
        fun onEngineReady()
        fun onEngineError(message: String)
        fun onIntentDetected(intent: String, transcript: String)
    }

    var isPaused: Boolean
    fun start()
    fun stop()
}
