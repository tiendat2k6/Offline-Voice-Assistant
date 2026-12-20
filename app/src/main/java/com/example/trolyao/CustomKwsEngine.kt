package com.example.trolyao

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Streaming personalized KWS engine backed by ONNX Runtime:
 * 16kHz AudioRecord (1280-sample step + 480 overlap) -> melspectrogram.onnx ->
 * Google Speech embedding_model.onnx ([1, 76, 32, 1]) -> custom commands_head.onnx ([1, 16, 96]).
 */
class CustomKwsEngine(
    private val assetManager: AssetManager,
    private val listener: VoiceEngine.Listener,
    private val eventLogFile: java.io.File? = null,
    private val debugAudioDir: java.io.File? = null
) : VoiceEngine {

    companion object {
        private const val TAG = "JARVIS_CUSTOM_KWS"
        private const val KWS_ASSET_DIR = "kws"
        private const val SAMPLE_RATE = 16000
        private const val STEP_SAMPLES = 1280
        private const val MEL_OVERLAP_SAMPLES = 480
        private const val MEL_INPUT_SAMPLES = STEP_SAMPLES + MEL_OVERLAP_SAMPLES // 1760
        private const val MEL_STEP_FRAMES = 8
        private const val MEL_BINS = 32
        private const val MEL_CONTEXT_FRAMES = 76
        private const val EMB_SEQ_LEN = 16
        private const val EMB_DIM = 96
        private const val ZERO_MIC_FALLBACK_FRAMES = 12
        private const val DEBUG_RING_SAMPLES = STEP_SAMPLES * 32 // 2.56s @ 16kHz (~80KB)
        private const val MAX_DEBUG_WAV_FILES = 5

        fun hasTrainedModel(assetManager: AssetManager): Boolean {
            val files = assetManager.list(KWS_ASSET_DIR)?.toSet() ?: return false
            return files.containsAll(
                listOf("melspectrogram.onnx", "embedding_model.onnx", "commands_head.onnx", "labels.json")
            )
        }

        internal fun snapshotPcmRing(ring: ShortArray, writePos: Int, filled: Int): ShortArray {
            val count = minOf(filled, ring.size)
            if (count <= 0) return ShortArray(0)
            val out = ShortArray(count)
            val start = (writePos - count + ring.size) % ring.size
            val firstPart = minOf(count, ring.size - start)
            System.arraycopy(ring, start, out, 0, firstPart)
            if (firstPart < count) {
                System.arraycopy(ring, 0, out, firstPart, count - firstPart)
            }
            return out
        }

        internal fun encodePcm16MonoWav(samples: ShortArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
            val dataBytes = samples.size * 2
            val buf = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataBytes)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16) // PCM chunk size
            buf.putShort(1) // PCM format
            buf.putShort(1) // mono
            buf.putInt(sampleRate)
            buf.putInt(sampleRate * 2)
            buf.putShort(2) // block align
            buf.putShort(16) // bits per sample
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataBytes)
            for (s in samples) {
                buf.putShort(s)
            }
            return buf.array()
        }

        internal fun writeRotatedDebugWav(
            dir: java.io.File,
            samples: ShortArray,
            intent: String,
            nowMs: Long = System.currentTimeMillis(),
            maxFiles: Int = MAX_DEBUG_WAV_FILES
        ): java.io.File? {
            if (samples.isEmpty()) return null
            if (!dir.exists() && !dir.mkdirs()) return null
            val safeIntent = intent.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "unknown" }
            val outFile = java.io.File(dir, "kws_${nowMs}_${safeIntent}.wav")
            outFile.writeBytes(encodePcm16MonoWav(samples))

            val wavs = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }
                ?.sortedBy { it.lastModified() }
                ?: return outFile
            val excess = wavs.size - maxFiles
            for (i in 0 until excess.coerceAtLeast(0)) {
                wavs[i].delete()
            }
            return outFile
        }
    }

    private var ortEnv: OrtEnvironment? = null
    private var melSession: OrtSession? = null
    private var embSession: OrtSession? = null
    private var headSession: OrtSession? = null
    private var melInputName: String = "input"
    private var embInputName: String = "input_1"
    private var headInputName: String = "embeddings"

    private lateinit var decisionTracker: KwsDecisionTracker
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioThread: Thread? = null
    private var currentSourceLabel = "NONE"

    @Volatile
    private var isRunning = false

    @Volatile
    override var isPaused = false

    override fun start() {
        if (isRunning) return
        SherpaVoiceEngine.DebugState.engineStatus = "LOADING CUSTOM KWS..."
        Thread({
            try {
                initModels()
                isRunning = true
                startStreamingLoop()
                listener.onEngineReady()
            } catch (e: Exception) {
                SherpaVoiceEngine.DebugState.engineStatus = "CUSTOM KWS ERR: ${e.message}"
                Log.e(TAG, "Failed to initialize CustomKwsEngine", e)
                listener.onEngineError(e.message ?: "Unknown KWS initialization error")
            }
        }, "Jarvis-KwsInit").start()
    }

    override fun stop() {
        isRunning = false
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioThread?.join(500)
        } catch (_: InterruptedException) {
        }
        releaseNoiseSuppressor()
        audioRecord?.release()
        audioRecord = null
        closeSession(headSession)
        closeSession(embSession)
        closeSession(melSession)
        headSession = null
        embSession = null
        melSession = null
    }

    private fun appendEventLog(message: String) {
        val file = eventLogFile ?: return
        try {
            val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            file.appendText("$ts $message\n")
            if (file.length() > 24_000L) {
                val tail = file.readLines().takeLast(120)
                file.writeText(tail.joinToString("\n", postfix = "\n"))
            }
        } catch (_: Exception) {
        }
    }

    private fun saveTriggerWavAsync(samples: ShortArray, intent: String) {
        val dir = debugAudioDir ?: return
        if (samples.isEmpty()) return
        val nowMs = System.currentTimeMillis()
        Thread({
            try {
                val saved = writeRotatedDebugWav(dir, samples, intent, nowMs)
                if (saved != null) {
                    Log.d(TAG, "Saved trigger debug WAV: ${saved.name} (${samples.size} samples)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write trigger debug WAV", e)
            }
        }, "Jarvis-DebugWav").start()
    }

    private fun closeSession(session: OrtSession?) {
        try {
            session?.close()
        } catch (_: Exception) {
        }
    }

    private fun initModels() {
        val env = OrtEnvironment.getEnvironment().also { ortEnv = it }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
        }

        melSession = env.createSession(readAssetBytes("$KWS_ASSET_DIR/melspectrogram.onnx"), opts).also {
            melInputName = it.inputNames.first()
        }
        embSession = env.createSession(readAssetBytes("$KWS_ASSET_DIR/embedding_model.onnx"), opts).also {
            embInputName = it.inputNames.first()
        }
        headSession = env.createSession(readAssetBytes("$KWS_ASSET_DIR/commands_head.onnx"), opts).also {
            headInputName = it.inputNames.first()
        }

        val labelsJson = assetManager.open("$KWS_ASSET_DIR/labels.json").bufferedReader().use { it.readText() }
        val config = KwsConfig.fromJson(labelsJson)
        decisionTracker = KwsDecisionTracker(config)
        Log.d(TAG, "Custom KWS initialized with classes: ${config.labels}")
    }

    private fun readAssetBytes(path: String): ByteArray {
        return assetManager.open(path).use { it.readBytes() }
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
        ).coerceAtLeast(STEP_SAMPLES * 2)
        val bufferBytes = maxOf(minBytes * 4, SAMPLE_RATE * 2)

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
                SherpaVoiceEngine.DebugState.engineStatus = "CUSTOM KWS ($label${if (nsActive) "+NS" else ""})"
                SherpaVoiceEngine.DebugState.gain = 1.0f
                return candidate
            }
            candidate.release()
        }
        throw IllegalStateException("Unable to initialize AudioRecord for CustomKwsEngine")
    }

    private fun startStreamingLoop() {
        var recorder = createAudioRecord()
        audioRecord = recorder

        audioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val pcmStep = ShortArray(STEP_SAMPLES)
            val overlapTail = FloatArray(MEL_OVERLAP_SAMPLES)
            val melInputSamples = FloatArray(MEL_INPUT_SAMPLES)

            val melRing = FloatArray(MEL_CONTEXT_FRAMES * MEL_BINS)
            var melFilledFrames = 0

            val embRing = FloatArray(EMB_SEQ_LEN * EMB_DIM)
            var embFilledSteps = 0

            val pcmRing = ShortArray(DEBUG_RING_SAMPLES)
            var pcmRingWritePos = 0
            var pcmRingFilled = 0
            val recentStepRms = FloatArray(20) // ~1.6s window RMS history so trailing quiet frames keep speech energy
            var rmsWritePos = 0

            var zeroFrameStreak = 0
            var wasMuted = false
            recorder.startRecording()

            while (isRunning) {
                val read = recorder.read(pcmStep, 0, STEP_SAMPLES)
                if (read < 0) {
                    SherpaVoiceEngine.DebugState.engineStatus = "MIC READ ERR: $read"
                    Thread.sleep(50)
                    continue
                }
                if (read != STEP_SAMPLES) continue

                if (isPaused || JarvisVoice.isSpeakingOrCoolingDown(450L)) {
                    if (!wasMuted) {
                        overlapTail.fill(0f)
                        melRing.fill(0f)
                        embRing.fill(0f)
                        pcmRing.fill(0)
                        recentStepRms.fill(0f)
                        melFilledFrames = 0
                        embFilledSteps = 0
                        pcmRingWritePos = 0
                        pcmRingFilled = 0
                        rmsWritePos = 0
                        decisionTracker.reset()
                        wasMuted = true
                    }
                    continue
                }
                wasMuted = false

                // Check silence fallback & compute DC-centered int16-range floats
                var mean = 0f
                var peak = 0f
                for (i in 0 until STEP_SAMPLES) {
                    val v = pcmStep[i].toFloat()
                    mean += v
                    val absV = kotlin.math.abs(v)
                    if (absV > peak) peak = absV
                }
                mean /= STEP_SAMPLES

                if (currentSourceLabel == "VOICE_RECOGNITION") {
                    if (peak < 1e-3f) {
                        zeroFrameStreak++
                        if (zeroFrameStreak >= ZERO_MIC_FALLBACK_FRAMES) {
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

                var sqSum = 0f
                val firstCopy = minOf(STEP_SAMPLES, DEBUG_RING_SAMPLES - pcmRingWritePos)
                System.arraycopy(pcmStep, 0, pcmRing, pcmRingWritePos, firstCopy)
                if (firstCopy < STEP_SAMPLES) {
                    System.arraycopy(pcmStep, firstCopy, pcmRing, 0, STEP_SAMPLES - firstCopy)
                }
                pcmRingWritePos = (pcmRingWritePos + STEP_SAMPLES) % DEBUG_RING_SAMPLES
                pcmRingFilled = minOf(DEBUG_RING_SAMPLES, pcmRingFilled + STEP_SAMPLES)

                System.arraycopy(overlapTail, 0, melInputSamples, 0, MEL_OVERLAP_SAMPLES)
                for (i in 0 until STEP_SAMPLES) {
                    val centered = pcmStep[i] - mean
                    melInputSamples[MEL_OVERLAP_SAMPLES + i] = centered
                    val norm = centered / 32768.0f
                    sqSum += norm * norm
                }
                System.arraycopy(melInputSamples, STEP_SAMPLES, overlapTail, 0, MEL_OVERLAP_SAMPLES)
                val stepRms = sqrt(sqSum / STEP_SAMPLES)
                SherpaVoiceEngine.DebugState.rms = stepRms
                recentStepRms[rmsWritePos] = stepRms
                rmsWritePos = (rmsWritePos + 1) % recentStepRms.size
                var windowPeakRms = stepRms
                for (r in recentStepRms) {
                    if (r > windowPeakRms) windowPeakRms = r
                }

                val newMelFrames = runMelSpectrogram(melInputSamples) // 8 * 32 floats
                appendMelFrames(melRing, newMelFrames)
                melFilledFrames = minOf(MEL_CONTEXT_FRAMES, melFilledFrames + MEL_STEP_FRAMES)
                if (melFilledFrames < MEL_CONTEXT_FRAMES) continue

                val embedding = runEmbeddingModel(melRing) // 96 floats
                appendEmbedding(embRing, embedding)
                embFilledSteps = minOf(EMB_SEQ_LEN, embFilledSteps + 1)
                if (embFilledSteps < EMB_SEQ_LEN) continue

                val (probs, sims) = runClassifierHead(embRing)
                val decision = decisionTracker.update(probs, System.currentTimeMillis(), sims, windowPeakRms)
                SherpaVoiceEngine.DebugState.vadActive = decision.topLabel != "background"
                SherpaVoiceEngine.DebugState.lastTranscript =
                    "${decision.topLabel} (${"%.2f".format(decision.topScore)} | s=${"%.2f".format(decision.topSimilarity)})"

                if (decision.topLabel != "background" && decision.topScore >= 0.40f) {
                    Log.d(
                        TAG,
                        "Candidate ${decision.topLabel} score=${"%.3f".format(decision.topScore)} sim=${"%.3f".format(decision.topSimilarity)} rms=${"%.4f".format(stepRms)}"
                    )
                    if (decision.topScore >= 0.65f) {
                        appendEventLog(
                            "CANDIDATE label=${decision.topLabel} score=${"%.3f".format(decision.topScore)} sim=${"%.3f".format(decision.topSimilarity)} rms=${"%.4f".format(stepRms)} src=$currentSourceLabel"
                        )
                    }
                }

                val intent = decision.triggeredIntent
                if (intent != null) {
                    SherpaVoiceEngine.DebugState.lastOutcome = "KWS: $intent (${"%.2f".format(decision.topScore)})"
                    Log.i(
                        TAG,
                        "Triggered custom command=$intent score=${"%.3f".format(decision.topScore)} sim=${"%.3f".format(decision.topSimilarity)}"
                    )
                    appendEventLog(
                        "TRIGGERED intent=$intent score=${"%.3f".format(decision.topScore)} sim=${"%.3f".format(decision.topSimilarity)} rms=${"%.4f".format(stepRms)} src=$currentSourceLabel"
                    )
                    saveTriggerWavAsync(snapshotPcmRing(pcmRing, pcmRingWritePos, pcmRingFilled), intent)
                    listener.onIntentDetected(intent, decision.topLabel)
                }
            }
        }, "Jarvis-CustomKws").apply { start() }
    }

    private fun appendMelFrames(ring: FloatArray, newFrames: FloatArray) {
        val shift = MEL_STEP_FRAMES * MEL_BINS
        System.arraycopy(ring, shift, ring, 0, ring.size - shift)
        System.arraycopy(newFrames, 0, ring, ring.size - shift, shift)
    }

    private fun appendEmbedding(ring: FloatArray, emb: FloatArray) {
        System.arraycopy(ring, EMB_DIM, ring, 0, ring.size - EMB_DIM)
        System.arraycopy(emb, 0, ring, ring.size - EMB_DIM, EMB_DIM)
    }

    private fun runMelSpectrogram(audio1760: FloatArray): FloatArray {
        val env = ortEnv!!
        val sess = melSession!!
        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(audio1760),
            longArrayOf(1L, MEL_INPUT_SAMPLES.toLong())
        ).use { tensor ->
            sess.run(mapOf(melInputName to tensor)).use { results ->
                val raw = flattenFloatOutput(results[0].value)
                val expected = MEL_STEP_FRAMES * MEL_BINS
                val out = FloatArray(expected)
                val offset = maxOf(0, raw.size - expected)
                val count = minOf(expected, raw.size)
                for (i in 0 until count) {
                    out[i] = raw[offset + i] / 10.0f + 2.0f
                }
                return out
            }
        }
    }

    private fun runEmbeddingModel(melWindow76x32: FloatArray): FloatArray {
        val env = ortEnv!!
        val sess = embSession!!
        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(melWindow76x32),
            longArrayOf(1L, MEL_CONTEXT_FRAMES.toLong(), MEL_BINS.toLong(), 1L)
        ).use { tensor ->
            sess.run(mapOf(embInputName to tensor)).use { results ->
                return flattenFloatOutput(results[0].value)
            }
        }
    }

    private fun runClassifierHead(embWindow16x96: FloatArray): Pair<FloatArray, FloatArray?> {
        val env = ortEnv!!
        val sess = headSession!!
        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(embWindow16x96),
            longArrayOf(1L, EMB_SEQ_LEN.toLong(), EMB_DIM.toLong())
        ).use { tensor ->
            sess.run(mapOf(headInputName to tensor)).use { results ->
                val probs = flattenFloatOutput(results[0].value)
                val sims = if (results.size() > 1) flattenFloatOutput(results[1].value) else null
                return probs to sims
            }
        }
    }

    private fun flattenFloatOutput(value: Any?): FloatArray {
        return when (value) {
            is FloatArray -> value
            is Array<*> -> {
                val collected = mutableListOf<Float>()
                fun collect(item: Any?) {
                    when (item) {
                        is FloatArray -> for (v in item) collected.add(v)
                        is Array<*> -> for (sub in item) collect(sub)
                    }
                }
                collect(value)
                collected.toFloatArray()
            }
            else -> FloatArray(0)
        }
    }
}
