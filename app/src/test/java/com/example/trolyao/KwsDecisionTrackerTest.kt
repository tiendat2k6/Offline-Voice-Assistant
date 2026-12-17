package com.example.trolyao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KwsDecisionTrackerTest {

    private val sampleJson = """
        {
          "labels": ["background", "lockdown", "lock_screen", "time"],
          "thresholds": {
            "lockdown": 0.94,
            "lock_screen": 0.88,
            "time": 0.82
          },
          "min_similarities": {
            "lockdown": 0.42,
            "lock_screen": 0.38,
            "time": 0.35
          },
          "consecutive_hits": {
            "lockdown": 3,
            "lock_screen": 2,
            "time": 1
          }
        }
    """.trimIndent()

    @Test
    fun lockdownRequiresConsecutiveHitsOodSimilarityAndCooldown() {
        val tracker = KwsDecisionTracker(KwsConfig.fromJson(sampleJson), cooldownMs = 1500L)
        val highProbs = floatArrayOf(0.01f, 0.96f, 0.02f, 0.01f)
        val goodSims = floatArrayOf(0.0f, 0.62f, 0.1f, 0.05f)
        val oodWindSims = floatArrayOf(0.0f, -0.05f, 0.0f, 0.0f)

        // OOD wind/noise spike with high softmax probability must be blocked by similarity gate
        assertNull(tracker.update(highProbs, nowMs = 900L, similarities = oodWindSims, audioRms = 0.04f).triggeredIntent)

        // Ultra-quiet electronic floor below minAudioRms must not trigger
        assertNull(tracker.update(highProbs, nowMs = 950L, similarities = goodSims, audioRms = 0.0005f).triggeredIntent)

        // 1st and 2nd hit < 3 must not trigger yet
        assertNull(tracker.update(highProbs, nowMs = 1000L, similarities = goodSims, audioRms = 0.04f).triggeredIntent)
        assertNull(tracker.update(highProbs, nowMs = 1080L, similarities = goodSims, audioRms = 0.04f).triggeredIntent)

        // 3rd consecutive valid frame triggers lockdown
        val d3 = tracker.update(highProbs, nowMs = 1160L, similarities = goodSims, audioRms = 0.04f)
        assertEquals("lockdown", d3.triggeredIntent)

        // Immediate follow-up frames inside cooldown are suppressed
        assertNull(tracker.update(highProbs, nowMs = 1300L, similarities = goodSims, audioRms = 0.04f).triggeredIntent)
        assertNull(tracker.update(highProbs, nowMs = 1380L, similarities = goodSims, audioRms = 0.04f).triggeredIntent)
        assertNull(tracker.update(highProbs, nowMs = 1460L, similarities = goodSims, audioRms = 0.04f).triggeredIntent)
    }

    @Test
    fun rejectsBorderlineLowMarginAndTriggersFastLightCommand() {
        val tracker = KwsDecisionTracker(KwsConfig.fromJson(sampleJson), minMarginOverBackground = 0.35f)
        val goodSims = floatArrayOf(0.0f, 0.1f, 0.1f, 0.55f)

        val borderline = tracker.update(floatArrayOf(0.55f, 0.01f, 0.01f, 0.83f), nowMs = 500L, similarities = goodSims)
        assertNull(borderline.triggeredIntent)

        val clearTime = tracker.update(floatArrayOf(0.05f, 0.02f, 0.03f, 0.90f), nowMs = 600L, similarities = goodSims)
        assertEquals("time", clearTime.triggeredIntent)
    }
}
