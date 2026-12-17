package com.example.trolyao

import org.json.JSONObject

data class KwsConfig(
    val labels: List<String>,
    val thresholds: Map<String, Float>,
    val consecutiveHits: Map<String, Int>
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

            return KwsConfig(labels, thresholds, hits)
        }
    }
}

/**
 * Smooths streaming probability frames from `commands_head.onnx` with per-command confidence
 * thresholds, background margin gating, consecutive-frame confirmation, and post-trigger cooldown.
 */
class KwsDecisionTracker(
    private val config: KwsConfig,
    private val minMarginOverBackground: Float = 0.35f,
    private val cooldownMs: Long = 1800L
) {
    data class Decision(
        val topLabel: String,
        val topScore: Float,
        val triggeredIntent: String?
    )

    private var streakLabel: String? = null
    private var streakCount: Int = 0
    private var lastTriggerTimeMs: Long = Long.MIN_VALUE

    fun reset() {
        streakLabel = null
        streakCount = 0
    }

    fun update(probabilities: FloatArray, nowMs: Long): Decision {
        if (probabilities.isEmpty() || probabilities.size != config.labels.size) {
            reset()
            return Decision("background", 0f, null)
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

        if (topIdx == bgIndex) {
            reset()
            return Decision(topLabel, topScore, null)
        }

        val requiredThreshold = config.thresholds[topLabel] ?: when (topLabel) {
            "lockdown" -> 0.92f
            "lock_screen" -> 0.86f
            else -> 0.82f
        }
        val requiredHits = config.consecutiveHits[topLabel] ?: when (topLabel) {
            "lockdown", "lock_screen" -> 2
            else -> 1
        }

        if (topScore < requiredThreshold || (topScore - bgScore) < minMarginOverBackground) {
            reset()
            return Decision(topLabel, topScore, null)
        }

        if (streakLabel == topLabel) {
            streakCount++
        } else {
            streakLabel = topLabel
            streakCount = 1
        }

        if (streakCount < requiredHits) {
            return Decision(topLabel, topScore, null)
        }

        if (lastTriggerTimeMs != Long.MIN_VALUE && (nowMs - lastTriggerTimeMs) < cooldownMs) {
            return Decision(topLabel, topScore, null)
        }

        lastTriggerTimeMs = nowMs
        reset()
        return Decision(topLabel, topScore, topLabel)
    }
}
