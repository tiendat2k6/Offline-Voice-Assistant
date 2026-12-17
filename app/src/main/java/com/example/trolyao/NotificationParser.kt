package com.example.trolyao

import java.text.Normalizer

/**
 * Pure Kotlin helper for notification title cleanup, compact summary tagging,
 * duplicate update suppression, and per-sender cooldown tracking.
 */
object NotificationParser {

    enum class SummaryType {
        REACTION,
        MISSED_CALL,
        MEDIA,
        URGENT_OR_OTP,
        MESSAGE
    }

    data class ParsedNotification(
        val cleanSender: String,
        val isVietnamese: Boolean,
        val summaryType: SummaryType,
        val dedupeKey: String
    )

    private val TRAILING_COUNT_REGEX = Regex(
        """\s*\(\s*\d+\s*(tin nhắn(\s*mới)?|messages?|unread)\s*\)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val COLON_COUNT_REGEX = Regex(
        """\s*:\s*\d+\s*(tin nhắn(\s*mới)?|messages?)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val REACTION_KEYWORDS = listOf(
        "bày tỏ cảm xúc",
        "đã thả tim",
        "đã tim",
        "reacted to",
        "liked a message",
        "loved a message"
    )

    private val MISSED_CALL_KEYWORDS = listOf(
        "cuộc gọi nhỡ",
        "missed call",
        "missed audio call",
        "missed video call"
    )

    private val MEDIA_KEYWORDS = listOf(
        "đã gửi một ảnh",
        "đã gửi ảnh",
        "sent a photo",
        "sent an image",
        "đã gửi video",
        "sent a video",
        "tin nhắn thoại",
        "voice message",
        "audio message",
        "nhãn dán",
        "sticker",
        "đã gửi tệp",
        "sent a file",
        "sent an attachment"
    )

    private val URGENT_OR_OTP_KEYWORDS = listOf(
        "otp",
        "mã xác nhận",
        "mã xác thực",
        "verification code",
        "security code",
        "khẩn cấp",
        "urgent",
        "biến động số dư"
    )

    private val SYSTEM_NOISE_KEYWORDS = listOf(
        "đang kiểm tra tin nhắn",
        "checking for new messages",
        "chat heads active",
        "bong bóng chat đang hoạt động",
        "đang kết nối",
        "connecting...",
        "tin nhắn đang chờ"
    )

    fun cleanTitle(rawTitle: String?): String {
        val base = rawTitle?.trim().orEmpty()
        if (base.isEmpty()) return "Someone"
        val stripped = TRAILING_COUNT_REGEX.replace(base, "")
            .let { COLON_COUNT_REGEX.replace(it, "") }
            .let { MULTI_SPACE_REGEX.replace(it, " ") }
            .trim()
        return stripped.ifEmpty { "Someone" }
    }

    fun hasVietnameseDiacritics(text: String): Boolean {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        return text.length != decomposed.length || text.contains("đ", ignoreCase = true)
    }

    fun isSystemNoiseText(rawText: String): Boolean {
        val lower = rawText.trim().lowercase()
        if (lower.isEmpty()) return false
        return SYSTEM_NOISE_KEYWORDS.any { lower.contains(it) }
    }

    fun classifyText(rawText: String): SummaryType {
        val lower = rawText.lowercase()
        return when {
            REACTION_KEYWORDS.any { lower.contains(it) } -> SummaryType.REACTION
            MISSED_CALL_KEYWORDS.any { lower.contains(it) } -> SummaryType.MISSED_CALL
            MEDIA_KEYWORDS.any { lower.contains(it) } -> SummaryType.MEDIA
            URGENT_OR_OTP_KEYWORDS.any { lower.contains(it) } -> SummaryType.URGENT_OR_OTP
            else -> SummaryType.MESSAGE
        }
    }

    fun parse(
        packageName: String,
        rawTitle: String?,
        rawText: String,
        relationshipMap: Map<String, String>
    ): ParsedNotification {
        val cleaned = cleanTitle(rawTitle)
        val matchedKey = relationshipMap.keys.find { cleaned.contains(it, ignoreCase = true) }

        val (finalSender, isVietnamese) = if (matchedKey != null) {
            (relationshipMap[matchedKey] ?: cleaned) to false
        } else {
            cleaned to hasVietnameseDiacritics(cleaned)
        }

        val summaryType = classifyText(rawText)
        val dedupeKey = "${packageName.lowercase()}|${finalSender.lowercase()}"
        return ParsedNotification(
            cleanSender = finalSender,
            isVietnamese = isVietnamese,
            summaryType = summaryType,
            dedupeKey = dedupeKey
        )
    }
}

class NotificationDecisionTracker(
    private val messageCooldownMs: Long = 60_000L,
    private val reactionCooldownMs: Long = 60_000L
) {
    private val lastMessageMs = mutableMapOf<String, Long>()
    private val lastReactionMs = mutableMapOf<String, Long>()
    private val lastSignatureByNotifKey = mutableMapOf<String, String>()

    fun shouldAnnounce(
        notifKey: String,
        rawTitle: String,
        rawText: String,
        parsed: NotificationParser.ParsedNotification,
        nowMs: Long
    ): Boolean {
        val signature = "${rawTitle.trim()}|${rawText.trim()}"
        if (lastSignatureByNotifKey[notifKey] == signature) {
            return false
        }
        if (lastSignatureByNotifKey.size > 64) {
            lastSignatureByNotifKey.clear()
        }
        lastSignatureByNotifKey[notifKey] = signature

        val targetMap = if (parsed.summaryType == NotificationParser.SummaryType.REACTION) {
            lastReactionMs
        } else {
            lastMessageMs
        }
        val cooldown = if (parsed.summaryType == NotificationParser.SummaryType.REACTION) {
            reactionCooldownMs
        } else {
            messageCooldownMs
        }

        // Urgent/OTP alerts bypass normal message cooldown once per unique signature
        val lastTime = targetMap[parsed.dedupeKey]
        if (parsed.summaryType != NotificationParser.SummaryType.URGENT_OR_OTP &&
            lastTime != null &&
            (nowMs - lastTime) < cooldown
        ) {
            return false
        }

        if (targetMap.size > 40) {
            targetMap.clear()
        }
        targetMap[parsed.dedupeKey] = nowMs
        return true
    }
}

object NotificationMuteManager {
    @Volatile
    private var muteUntilMs: Long = 0L

    fun muteFor(durationMs: Long = 600_000L, nowMs: Long = System.currentTimeMillis()) {
        muteUntilMs = nowMs + durationMs.coerceAtLeast(0L)
    }

    fun unmute() {
        muteUntilMs = 0L
    }

    fun isMuted(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < muteUntilMs
    }

    fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Long {
        if (nowMs >= muteUntilMs) return 0L
        return (muteUntilMs - nowMs + 999L) / 1000L
    }
}
