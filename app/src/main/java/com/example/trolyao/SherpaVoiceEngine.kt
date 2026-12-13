package com.example.trolyao

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.sqrt

/**
 * Offline voice trigger and command engine backed by Silero VAD + Moonshine Tiny (via sherpa-onnx),
 * with adaptive software pre-amplification tailored for soft speech and whispers.
 */
class SherpaVoiceEngine(
    private val assetManager: AssetManager,
    private val listener: Listener
) {

    interface Listener {
        fun onEngineReady()
        fun onEngineError(message: String)
        fun onIntentDetected(intent: String, transcript: String)
    }

    companion object {
        private const val TAG = "JARVIS_SHERPA"
        private const val SAMPLE_RATE = 16000
        private const val WINDOW_SIZE = 512
        private const val SILERO_VAD_MODEL = "silero_vad.onnx"
        private const val ASR_DIR = "sherpa-onnx-zipformer-vi-30M-int8-2026-02-09"

        private const val VAD_FIXED_GAIN = 2.5f
        private const val TARGET_SEGMENT_RMS = 0.09f
        private const val MIN_SEGMENT_RMS = 0.0040f
        private const val MIN_SEGMENT_SAMPLES = SAMPLE_RATE / 5 // 200ms
        private const val LEADING_SILENCE_SAMPLES = SAMPLE_RATE / 8 // 125ms silence pad for Moonshine encoder
    }

    object DebugState {
        @Volatile var engineStatus: String = "IDLE"
        @Volatile var rms: Float = 0f
        @Volatile var gain: Float = 1f
        @Volatile var vadActive: Boolean = false
        @Volatile var lastTranscript: String = "-"
        @Volatile var lastOutcome: String = "-"
    }

    private var vad: Vad? = null
    private var recognizer: OfflineRecognizer? = null
    private var audioRecord: AudioRecord? = null

    private var audioThread: Thread? = null
    private var decoderThread: Thread? = null
    private val segmentQueue = ArrayBlockingQueue<FloatArray>(4)

    @Volatile
    private var isRunning = false

    @Volatile
    var isPaused = false

    fun start() {
        if (isRunning) return
        DebugState.engineStatus = "LOADING MODELS..."
        Thread({
            try {
                initModels()
                isRunning = true
                startDecoderLoop()
                startAudioLoop()
                listener.onEngineReady()
            } catch (e: Exception) {
                DebugState.engineStatus = "ERROR: ${e.message}"
                Log.e(TAG, "Failed to initialize SherpaVoiceEngine", e)
                listener.onEngineError(e.message ?: "Unknown initialization error")
            }
        }, "Jarvis-Init").start()
    }

    fun setCommandMode(enabled: Boolean) {
        // Direct multi-word mode does not require a separate command window; keep reset helper if needed.
        if (enabled) {
            segmentQueue.clear()
            vad?.reset()
        }
    }

    fun stop() {
        isRunning = false
        segmentQueue.clear()
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioThread?.join(500)
            decoderThread?.join(500)
        } catch (_: InterruptedException) {
        }
        audioRecord?.release()
        audioRecord = null
        vad?.release()
        vad = null
        recognizer?.release()
        recognizer = null
    }

    private fun initModels() {
        val sileroConfig = SileroVadModelConfig(
            model = SILERO_VAD_MODEL,
            threshold = 0.28f,
            minSilenceDuration = 0.32f,
            minSpeechDuration = 0.22f,
            windowSize = WINDOW_SIZE,
            maxSpeechDuration = 6.0f
        )
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = sileroConfig,
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false
        )
        vad = Vad(assetManager, vadConfig)

        val transducerConfig = OfflineTransducerModelConfig(
            encoder = "$ASR_DIR/encoder.int8.onnx",
            decoder = "$ASR_DIR/decoder.onnx",
            joiner = "$ASR_DIR/joiner.int8.onnx"
        )
        val modelConfig = OfflineModelConfig(
            transducer = transducerConfig,
            tokens = "$ASR_DIR/tokens.txt",
            modelingUnit = "bpe",
            bpeVocab = "$ASR_DIR/bpe.vocab",
            modelType = "transducer",
            numThreads = 4,
            debug = false,
            provider = "cpu"
        )
        val recognizerConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
            modelConfig = modelConfig,
            decodingMethod = "modified_beam_search",
            maxActivePaths = 4,
            hotwordsFile = "$ASR_DIR/hotwords.txt",
            hotwordsScore = 2.2f
        )
        recognizer = OfflineRecognizer(assetManager, recognizerConfig)
        Log.d(TAG, "Silero VAD & Zipformer-VI 30M (hotwords) initialized successfully.")
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord {
        val minBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(WINDOW_SIZE * 2)
        val bufferBytes = maxOf(minBytes * 4, SAMPLE_RATE * 2) // >= 1s ring buffer to avoid drops

        // Prefer MIC so OPPO/ColorOS hardware pre-amp stays active (UNPROCESSED is often near-silent).
        val sources = listOf(
            MediaRecorder.AudioSource.MIC to "MIC",
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION"
        )
        for ((source, label) in sources) {
            val candidate = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
            if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                DebugState.engineStatus = "READY ($label)"
                Log.d(TAG, "AudioRecord initialized with source=$label, bufferBytes=$bufferBytes")
                return candidate
            }
            candidate.release()
        }
        throw IllegalStateException("Unable to initialize AudioRecord with MIC or VOICE_RECOGNITION")
    }

    private fun startAudioLoop() {
        val recorder = createAudioRecord()
        audioRecord = recorder

        audioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val pcmBuffer = ShortArray(WINDOW_SIZE)
            val floatFrame = FloatArray(WINDOW_SIZE)
            var wasMutedByTts = false
            recorder.startRecording()

            while (isRunning) {
                // Keep draining AudioRecord even while muted so TTS audio never sits in the ring buffer.
                val read = recorder.read(pcmBuffer, 0, WINDOW_SIZE)
                if (read < 0) {
                    DebugState.engineStatus = "MIC READ ERR: $read"
                    Thread.sleep(50)
                    continue
                }
                if (read != WINDOW_SIZE) continue

                if (isPaused || JarvisVoice.isSpeakingOrCoolingDown(450L)) {
                    if (!wasMutedByTts) {
                        vad?.reset()
                        segmentQueue.clear()
                        wasMutedByTts = true
                    }
                    continue
                }
                wasMutedByTts = false

                preprocessFrame(pcmBuffer, floatFrame)

                val activeVad = vad ?: break
                activeVad.acceptWaveform(floatFrame)
                DebugState.vadActive = activeVad.isSpeechDetected()

                while (!activeVad.empty()) {
                    val segment = activeVad.front()
                    activeVad.pop()
                    if (segment.samples.size >= MIN_SEGMENT_SAMPLES && !segmentQueue.offer(segment.samples)) {
                        segmentQueue.poll()
                        segmentQueue.offer(segment.samples)
                    }
                }
            }
        }, "Jarvis-AudioVad").apply { start() }
    }

    private fun startDecoderLoop() {
        decoderThread = Thread({
            while (isRunning) {
                val samples = try {
                    segmentQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (!isRunning || isPaused) continue

                val transcript = decodeSamples(normalizeUtterance(samples))
                if (transcript.isNotBlank()) {
                    Log.d(TAG, "Transcript: \"$transcript\"")
                    handleTranscript(transcript)
                }
            }
        }, "Jarvis-Moonshine").apply { start() }
    }

    private fun decodeSamples(samples: FloatArray): String {
        if (samples.isEmpty()) return ""
        val activeRecognizer = recognizer ?: return ""
        val stream = activeRecognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            activeRecognizer.decode(stream)
            activeRecognizer.getResult(stream).text.trim()
        } catch (e: Exception) {
            Log.e(TAG, "Decode error: ${e.message}")
            ""
        } finally {
            stream.release()
        }
    }

    /**
     * Removes DC bias and applies a constant, peak-safe gain (no per-frame AGC pumping)
     * so whispers trigger Silero VAD without distorting syllable onsets.
     */
    private fun preprocessFrame(pcm: ShortArray, out: FloatArray) {
        var sum = 0.0f
        for (i in pcm.indices) {
            val v = pcm[i] / 32768.0f
            out[i] = v
            sum += v
        }
        val mean = sum / pcm.size

        var sqSum = 0.0f
        var peak = 0.0f
        for (i in out.indices) {
            val centered = out[i] - mean
            out[i] = centered
            sqSum += centered * centered
            val absVal = kotlin.math.abs(centered)
            if (absVal > peak) peak = absVal
        }
        val rms = sqrt(sqSum / out.size)
        val safeGain = if (peak > 1e-4f) minOf(VAD_FIXED_GAIN, 0.85f / peak) else VAD_FIXED_GAIN

        DebugState.rms = rms
        DebugState.gain = safeGain

        for (i in out.indices) {
            out[i] = out[i] * safeGain
        }
    }

    /**
     * Scales the whole utterance uniformly once so Moonshine sees consistent speech level
     * without intra-word distortion, and drops near-silent noise bursts before decoding.
     */
    private fun normalizeUtterance(samples: FloatArray): FloatArray {
        var sqSum = 0.0f
        var peak = 0.0f
        for (s in samples) {
            sqSum += s * s
            val absVal = kotlin.math.abs(s)
            if (absVal > peak) peak = absVal
        }
        val rms = sqrt(sqSum / samples.size)
        if (rms < MIN_SEGMENT_RMS || peak < 1e-4f) return FloatArray(0)

        val scale = minOf(TARGET_SEGMENT_RMS / rms, 0.75f / peak, 6.0f)
        // Pad brief leading silence so Moonshine encoder doesn't clip word-initial phonemes.
        val out = FloatArray(LEADING_SILENCE_SAMPLES + samples.size)
        for (i in samples.indices) {
            out[LEADING_SILENCE_SAMPLES + i] = (samples[i] * scale).coerceIn(-0.95f, 0.95f)
        }
        return out
    }

    private fun handleTranscript(rawTranscript: String) {
        DebugState.lastTranscript = rawTranscript
        when (val parsed = VoiceCommandParser.parse(rawTranscript)) {
            is VoiceCommandParser.Result.IntentMatched -> {
                DebugState.lastOutcome = "INTENT: ${parsed.intent}"
                listener.onIntentDetected(parsed.intent, rawTranscript)
            }
            is VoiceCommandParser.Result.Ignored -> {
                DebugState.lastOutcome = "IGNORED"
            }
        }
    }
}
