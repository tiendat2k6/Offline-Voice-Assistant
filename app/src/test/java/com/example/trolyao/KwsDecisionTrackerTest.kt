package com.example.trolyao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KwsDecisionTrackerTest {

    private val sampleJson = """
        {
          "labels": ["background", "lockdown", "lock_screen", "time"],
          "thresholds": {
            "lockdown": 0.92,
            "lock_screen": 0.86,
            "time": 0.82
          },
          "consecutive_hits": {
            "lockdown": 2,
            "lock_screen": 2,
            "time": 1
          }
        }
    """.trimIndent()

    @Test
    fun lockdownRequiresConsecutiveHighConfidenceFramesAndCooldown() {
        val tracker = KwsDecisionTracker(KwsConfig.fromJson(sampleJson), cooldownMs = 1500L)

        // Single frame >= 0.92 must not trigger lockdown yet
        val d1 = tracker.update(floatArrayOf(0.02f, 0.95f, 0.02f, 0.01f), nowMs = 1000L)
        assertNull(d1.triggeredIntent)

        // Second consecutive frame triggers lockdown
        val d2 = tracker.update(floatArrayOf(0.01f, 0.96f, 0.02f, 0.01f), nowMs = 1080L)
        assertEquals("lockdown", d2.triggeredIntent)

        // Immediate follow-up frames inside cooldown are suppressed
        val d3 = tracker.update(floatArrayOf(0.01f, 0.97f, 0.01f, 0.01f), nowMs = 1200L)
        val d4 = tracker.update(floatArrayOf(0.01f, 0.97f, 0.01f, 0.01f), nowMs = 1280L)
        assertNull(d3.triggeredIntent)
        assertNull(d4.triggeredIntent)
    }

    @Test
    fun rejectsBorderlineLowMarginAndTriggersFastLightCommand() {
        val tracker = KwsDecisionTracker(KwsConfig.fromJson(sampleJson), minMarginOverBackground = 0.35f)

        // Borderline confidence against background resets streak
        val borderline = tracker.update(floatArrayOf(0.55f, 0.01f, 0.01f, 0.83f), nowMs = 500L)
        assertNull(borderline.triggeredIntent)

        // Clear single-hit command fires immediately
        val clearTime = tracker.update(floatArrayOf(0.05f, 0.02f, 0.03f, 0.90f), nowMs = 600L)
        assertEquals("time", clearTime.triggeredIntent)
    }
}
