package com.example.trolyao

import org.json.JSONObject

data class KwsConfig(
    val labels: List<String>,
    val thresholds: Map<String, Float>,
    val consecutiveHits: Map<String, Int>,
    val minSimilarities: Map<String, Float> = emptyMap()
) {
    companion object {
        fun fromJson(jsonString: String): KwsConfig {
            val obj = JSONObject(jsonString)
            val labelsArr = obj.getJSONArray("labels")
            val labels = List(labelsArr.length()) { i -> labelsArr.getString(i) }

            val thresholds = mutableMapOf<String, Float>()
            val thrObj = obj.optJSONObject("thresholds")
            if (thrObj != null) {
                for (key in thrObj.keys()) {
                    thresholds[key] = thrObj.getDouble(key).toFloat()
                }
            }

            val hits = mutableMapOf<String, Int>()
            val hitsObj = obj.optJSONObject("consecutive_hits")
            if (hitsObj != null) {
                for (key in hitsObj.keys()) {
                    hits[key] = hitsObj.getInt(key).coerceAtLeast(1)
                }
            }

            val minSims = mutableMapOf<String, Float>()
            val simsObj = obj.optJSONObject("min_similarities")
            if (simsObj != null) {
                for (key in simsObj.keys()) {
                    minSims[key] = simsObj.getDouble(key).toFloat()
                }
            }

            return KwsConfig(labels, thresholds, hits, minSims)
        }
    }
}

/**
 * Smooths streaming probability frames from `commands_head.onnx` with per-command confidence
 * thresholds, centered-cosine OOD gating, background margin, consecutive-frame confirmation,
 * minimum RMS gate, and post-trigger cooldown.
 */
class KwsDecisionTracker(
    private val config: KwsConfig,
    private val minMarginOverBackground: Float = 0.35f,
    private val cooldownMs: Long = 2800L,
    private val minAudioRms: Float = 0.0025f
) {
    data class Decision(
        val topLabel: String,
        val topScore: Float,
        val topSimilarity: Float,
        val triggeredIntent: String?
    )

    private var streakLabel: String? = null
    private var streakCount: Int = 0
    private var lastTriggerTimeMs: Long = Long.MIN_VALUE

    fun reset() {
        streakLabel = null
        streakCount = 0
    }

    fun update(
        probabilities: FloatArray,
        nowMs: Long,
        similarities: FloatArray? = null,
        audioRms: Float = 1.0f
    ): Decision {
        if (probabilities.isEmpty() || probabilities.size != config.labels.size) {
            reset()
            return Decision("background", 0f, 0f, null)
        }

        var topIdx = 0
        var topScore = probabilities[0]
        for (i in 1 until probabilities.size) {
            if (probabilities[i] > topScore) {
                topScore = probabilities[i]
                topIdx = i
            }
        }

        val bgIndex = config.labels.indexOf("background").takeIf { it >= 0 } ?: 0
        val bgScore = probabilities[bgIndex]
        val topLabel = config.labels[topIdx]
        val topSim = if (similarities != null && similarities.size == probabilities.size) {
            similarities[topIdx]
        } else {
            1.0f
        }

        if (topIdx == bgIndex || audioRms < minAudioRms) {
            reset()
            return Decision(topLabel, topScore, topSim, null)
        }

        val requiredThreshold = config.thresholds[topLabel] ?: when (topLabel) {
            "lockdown" -> 0.94f
            "lock_screen" -> 0.88f
            else -> 0.84f
        }
        val requiredHits = config.consecutiveHits[topLabel] ?: when (topLabel) {
            "lockdown", "lock_screen" -> 3
            else -> 2
        }
        val requiredSim = config.minSimilarities[topLabel] ?: 0.36f

        if (topScore < requiredThreshold ||
            (topScore - bgScore) < minMarginOverBackground ||
            (similarities != null && topSim < requiredSim)
        ) {
            reset()
            return Decision(topLabel, topScore, topSim, null)
        }

        if (streakLabel == topLabel) {
            streakCount++
        } else {
            streakLabel = topLabel
            streakCount = 1
        }

        if (streakCount < requiredHits) {
            return Decision(topLabel, topScore, topSim, null)
        }

        if (lastTriggerTimeMs != Long.MIN_VALUE && (nowMs - lastTriggerTimeMs) < cooldownMs) {
            return Decision(topLabel, topScore, topSim, null)
        }

        lastTriggerTimeMs = nowMs
        reset()
        return Decision(topLabel, topScore, topSim, topLabel)
    }
}
