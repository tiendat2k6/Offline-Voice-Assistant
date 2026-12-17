package com.example.trolyao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationParserTest {

    @Test
    fun stripsUnreadCountersAndSharesCooldownForSameSender() {
        val tracker = NotificationDecisionTracker(messageCooldownMs = 60_000L, reactionCooldownMs = 60_000L)
        val map = mapOf("Gia đình mình" to "your family group")

        val p1 = NotificationParser.parse("com.facebook.orca", "Nguyễn Văn Minh", "Alo", map)
        assertEquals("Nguyễn Văn Minh", p1.cleanSender)
        assertTrue(p1.isVietnamese)
        assertTrue(tracker.shouldAnnounce("k1", "Nguyễn Văn Minh", "Alo", p1, nowMs = 1_000L))

        // Messenger appends "(2 tin nhắn)" 10 seconds later: must still hit cooldown
        val p2 = NotificationParser.parse("com.facebook.orca", "Nguyễn Văn Minh (2 tin nhắn)", "Đâu rồi", map)
        assertEquals("Nguyễn Văn Minh", p2.cleanSender)
        assertFalse(tracker.shouldAnnounce("k1", "Nguyễn Văn Minh (2 tin nhắn)", "Đâu rồi", p2, nowMs = 11_000L))

        // Same title + text reposted later after cooldown must be suppressed by signature dedupe
        assertFalse(tracker.shouldAnnounce("k1", "Nguyễn Văn Minh (2 tin nhắn)", "Đâu rồi", p2, nowMs = 100_000L))
    }

    @Test
    fun throttlesReactionsAndSummarizesMediaCallsAndOtp() {
        val tracker = NotificationDecisionTracker(messageCooldownMs = 60_000L, reactionCooldownMs = 60_000L)
        val map = emptyMap<String, String>()

        val react1 = NotificationParser.parse("com.facebook.orca", "Lan", "Lan đã thả tim tin nhắn của bạn", map)
        assertEquals(NotificationParser.SummaryType.REACTION, react1.summaryType)
        assertTrue(tracker.shouldAnnounce("k2", "Lan", "Lan đã thả tim tin nhắn của bạn", react1, nowMs = 1_000L))

        // Second reaction within 60s must be suppressed
        val react2 = NotificationParser.parse("com.facebook.orca", "Lan", "Lan đã bày tỏ cảm xúc về tin nhắn", map)
        assertFalse(tracker.shouldAnnounce("k2", "Lan", "Lan đã bày tỏ cảm xúc về tin nhắn", react2, nowMs = 10_000L))

        // Media, missed call, and OTP summaries
        val photo = NotificationParser.parse("com.zing.zalo", "Nam", "Nam đã gửi một ảnh", map)
        assertEquals(NotificationParser.SummaryType.MEDIA, photo.summaryType)

        val missed = NotificationParser.parse("com.zing.zalo", "Nam", "Cuộc gọi nhỡ từ Nam", map)
        assertEquals(NotificationParser.SummaryType.MISSED_CALL, missed.summaryType)

        val otp = NotificationParser.parse("com.google.android.gm", "Google", "Your verification code is 123456", map)
        assertEquals(NotificationParser.SummaryType.URGENT_OR_OTP, otp.summaryType)
        assertTrue(tracker.shouldAnnounce("k3", "Google", "Your verification code is 123456", otp, nowMs = 15_000L))
    }

    @Test
    fun muteManagerSuppressesForTenMinutesAndUnmutes() {
        NotificationMuteManager.muteFor(600_000L, nowMs = 1_000L)
        assertTrue(NotificationMuteManager.isMuted(nowMs = 300_000L))
        assertEquals(301L, NotificationMuteManager.remainingSeconds(nowMs = 300_000L))
        assertFalse(NotificationMuteManager.isMuted(nowMs = 601_000L))

        NotificationMuteManager.muteFor(600_000L, nowMs = 2_000L)
        NotificationMuteManager.unmute()
        assertFalse(NotificationMuteManager.isMuted(nowMs = 3_000L))
    }
}
