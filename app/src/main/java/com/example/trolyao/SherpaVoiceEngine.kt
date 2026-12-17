package com.example.trolyao

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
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
        private const val TARGET_SEGMENT_RMS = 0.12f
        private const val MIN_SEGMENT_RMS = 0.0012f
        private const val MIN_SEGMENT_SAMPLES = SAMPLE_RATE / 5 // 200ms
        private const val PRE_ROLL_SAMPLES = (SAMPLE_RATE * 6) / 10 // 600ms real audio pre-roll
        private const val POST_ROLL_SAMPLES = (SAMPLE_RATE * 15) / 100 // 150ms tail margin
        private const val RING_BUFFER_CAPACITY = SAMPLE_RATE * 10 // 10s circular clean PCM history
        private const val LEADING_SILENCE_SAMPLES = SAMPLE_RATE / 8 // 125ms silence pad
        private const val ZERO_MIC_FALLBACK_FRAMES = 20 // ~640ms zero frames triggers fallback to MIC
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
    private var noiseSuppressor: NoiseSuppressor? = null
    private var currentSourceLabel: String = "NONE"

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
        releaseNoiseSuppressor()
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
            threshold = 0.25f,
            minSilenceDuration = 0.50f,
            minSpeechDuration = 0.08f,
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
            numThreads = 2,
            debug = false,
            provider = "cpu"
        )
        val recognizerConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
            modelConfig = modelConfig,
            decodingMethod = "modified_beam_search",
            maxActivePaths = 4,
            hotwordsFile = "$ASR_DIR/hotwords.txt",
            hotwordsScore = 1.5f
        )
        recognizer = OfflineRecognizer(assetManager, recognizerConfig)
        Log.d(TAG, "Silero VAD & Zipformer-VI 30M (hotwords=1.5) initialized successfully.")
    }

    private fun releaseNoiseSuppressor() {
        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }
        noiseSuppressor = null
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(preferMicFallback: Boolean = false): AudioRecord {
        val minBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(WINDOW_SIZE * 2)
        val bufferBytes = maxOf(minBytes * 4, SAMPLE_RATE * 2) // >= 1s ring buffer to avoid drops

        // Prefer VOICE_RECOGNITION first (clean flat response, disables ColorOS camcorder AGC hiss),
        // with automatic fallback to MIC if an OEM returns dead silence on VOICE_RECOGNITION.
        val sources = if (preferMicFallback) {
            listOf(MediaRecorder.AudioSource.MIC to "MIC")
        } else {
            listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
        }
        for ((source, label) in sources) {
            val candidate = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
            if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                releaseNoiseSuppressor()
                var nsActive = false
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(candidate.audioSessionId)?.apply {
                        enabled = true
                        nsActive = enabled
                    }
                }
                currentSourceLabel = label
                DebugState.engineStatus = "READY ($label${if (nsActive) "+NS" else ""})"
                Log.d(TAG, "AudioRecord initialized source=$label, ns=$nsActive, bufferBytes=$bufferBytes")
                return candidate
            }
            candidate.release()
        }
        throw IllegalStateException("Unable to initialize AudioRecord with VOICE_RECOGNITION or MIC")
    }

    private fun startAudioLoop() {
        var recorder = createAudioRecord()
        audioRecord = recorder

        audioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val pcmBuffer = ShortArray(WINDOW_SIZE)
            val cleanFrame = FloatArray(WINDOW_SIZE)
            val vadFrame = FloatArray(WINDOW_SIZE)
            val silentFrame = FloatArray(WINDOW_SIZE)
            val cleanRing = FloatArray(RING_BUFFER_CAPACITY)
            var totalVadSamples = 0L
            var wasMutedByTts = false
            var zeroFrameStreak = 0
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
                        val activeVad = vad
                        if (activeVad != null) {
                            repeat(20) {
                                writeToRing(cleanRing, totalVadSamples, silentFrame)
                                activeVad.acceptWaveform(silentFrame)
                                totalVadSamples += WINDOW_SIZE
                            }
                            activeVad.clear()
                        }
                        segmentQueue.clear()
                        wasMutedByTts = true
                    }
                    continue
                }
                wasMutedByTts = false

                val rawPeak = preprocessFrame(pcmBuffer, cleanFrame, vadFrame)
                if (currentSourceLabel == "VOICE_RECOGNITION") {
                    if (rawPeak < 1e-6f) {
                        zeroFrameStreak++
                        if (zeroFrameStreak >= ZERO_MIC_FALLBACK_FRAMES) {
                            Log.w(TAG, "VOICE_RECOGNITION returned silence; switching to MIC")
                            releaseNoiseSuppressor()
                            try {
                                recorder.stop()
                            } catch (_: Exception) {
                            }
                            recorder.release()
                            recorder = createAudioRecord(preferMicFallback = true)
                            audioRecord = recorder
                            recorder.startRecording()
                            zeroFrameStreak = 0
                            continue
                        }
                    } else {
                        zeroFrameStreak = 0
                    }
                }

                writeToRing(cleanRing, totalVadSamples, cleanFrame)
                val activeVad = vad ?: break
                activeVad.acceptWaveform(vadFrame)
                totalVadSamples += WINDOW_SIZE

                DebugState.vadActive = activeVad.isSpeechDetected()

                while (!activeVad.empty()) {
                    val segment = activeVad.front()
                    activeVad.pop()
                    val segStart = segment.start.toLong()
                    val segEnd = segStart + segment.samples.size
                    val extractStart = maxOf(0L, segStart - PRE_ROLL_SAMPLES)
                    val extractEnd = minOf(totalVadSamples, segEnd + POST_ROLL_SAMPLES)
                    val oldestAvailable = maxOf(0L, totalVadSamples - RING_BUFFER_CAPACITY)

                    val cleanSamples = if (
                        segStart >= 0 &&
                        segEnd <= totalVadSamples &&
                        extractStart >= oldestAvailable &&
                        extractEnd > extractStart
                    ) {
                        sliceFromRing(cleanRing, extractStart, extractEnd)
                    } else {
                        segment.samples
                    }

                    Log.d(
                        TAG,
                        "VAD seg start=$segStart len=${segment.samples.size} (${segment.samples.size * 1000 / SAMPLE_RATE}ms) -> cleanWithPreRoll=${cleanSamples.size} (${cleanSamples.size * 1000 / SAMPLE_RATE}ms)"
                    )
                    if (cleanSamples.size >= MIN_SEGMENT_SAMPLES && !segmentQueue.offer(cleanSamples)) {
                        segmentQueue.poll()
                        segmentQueue.offer(cleanSamples)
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

                val normalized = normalizeUtterance(samples)
                if (normalized.isEmpty()) {
                    Log.d(TAG, "Segment skipped (too quiet < MIN_SEGMENT_RMS)")
                    continue
                }
                val transcript = decodeSamples(normalized)
                Log.d(TAG, "Transcript: \"$transcript\"")
                if (transcript.isNotBlank()) {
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
     * Produces un-distorted DC-removed PCM for the recognizer ring buffer and a fixed-gain copy
     * strictly for Silero VAD so per-frame gain pumping never corrupts speech recognition.
     */
    private fun preprocessFrame(pcm: ShortArray, cleanOut: FloatArray, vadOut: FloatArray): Float {
        var sum = 0.0f
        for (i in pcm.indices) {
            val v = pcm[i] / 32768.0f
            cleanOut[i] = v
            sum += v
        }
        val mean = sum / pcm.size

        var sqSum = 0.0f
        var peak = 0.0f
        for (i in cleanOut.indices) {
            val centered = (cleanOut[i] - mean).coerceIn(-1.0f, 1.0f)
            cleanOut[i] = centered
            sqSum += centered * centered
            val absVal = kotlin.math.abs(centered)
            if (absVal > peak) peak = absVal
            vadOut[i] = (centered * VAD_FIXED_GAIN).coerceIn(-1.0f, 1.0f)
        }
        val rms = sqrt(sqSum / cleanOut.size)

        DebugState.rms = rms
        DebugState.gain = VAD_FIXED_GAIN
        return peak
    }

    private fun writeToRing(ring: FloatArray, startSampleIndex: Long, frame: FloatArray) {
        val cap = ring.size
        var idx = (startSampleIndex % cap).toInt()
        for (s in frame) {
            ring[idx] = s
            idx++
            if (idx == cap) idx = 0
        }
    }

    private fun sliceFromRing(ring: FloatArray, startSampleIndex: Long, endSampleIndex: Long): FloatArray {
        val count = (endSampleIndex - startSampleIndex).toInt()
        if (count <= 0) return FloatArray(0)
        val out = FloatArray(count)
        val cap = ring.size
        var idx = (startSampleIndex % cap).toInt()
        for (i in 0 until count) {
            out[i] = ring[idx]
            idx++
            if (idx == cap) idx = 0
        }
        return out
    }

    /**
     * Scales the whole utterance uniformly once so Zipformer sees consistent speech level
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

        val scale = minOf(TARGET_SEGMENT_RMS / rms, 0.80f / peak, 12.0f)
        DebugState.gain = scale
        Log.d(TAG, "Normalizing segment rms=${"%.5f".format(rms)} peak=${"%.4f".format(peak)} scale=${"%.2f".format(scale)}")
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
