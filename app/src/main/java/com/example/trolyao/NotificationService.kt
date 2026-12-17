package com.example.trolyao

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.example.trolyao.JarvisVoice.speak
import com.example.trolyao.JarvisVoice.speakHybrid

class NotificationService : NotificationListenerService() {

    private val decisionTracker = NotificationDecisionTracker(
        messageCooldownMs = 60_000L,
        reactionCooldownMs = 60_000L
    )

    // Chỉ đọc nếu là Zalo, Messenger, Gmail
    private val targetApps = setOf("com.zing.zalo", "com.facebook.orca", "com.google.android.gm")

    private val relationshipMap = mapOf(
        "Gia đình mình" to "your family group",
        "Ông cháu thành" to "your family group"
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        JarvisVoice.init(applicationContext) {}
        Log.d("JARVIS_DEBUG", "NotificationService connected.")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        if (sbn.isOngoing) return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (sbn.packageName !in targetApps) return

        // Bỏ qua các thông báo tiến trình / cuộc gọi / dịch vụ ngầm
        when (notification.category) {
            Notification.CATEGORY_CALL,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_SYSTEM -> return
        }
        @Suppress("DEPRECATION")
        if (notification.priority < Notification.PRIORITY_DEFAULT) return

        if (shouldSuppressForCallOrSilent()) return

        val extras = notification.extras ?: return
        val rawTitle = extractBestTitle(extras)
        val rawText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

        if (NotificationParser.isSystemNoiseText(rawText)) return

        val parsed = NotificationParser.parse(
            packageName = sbn.packageName,
            rawTitle = rawTitle,
            rawText = rawText,
            relationshipMap = relationshipMap
        )

        val nowMs = System.currentTimeMillis()
        if (!decisionTracker.shouldAnnounce(sbn.key, rawTitle, rawText, parsed, nowMs)) {
            return
        }

        announceParsed(parsed)
    }

    private fun extractBestTitle(extras: android.os.Bundle): String {
        val directTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim().orEmpty()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (!messages.isNullOrEmpty()) {
                val lastBundle = messages.lastOrNull() as? android.os.Bundle
                val senderPerson = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    @Suppress("DEPRECATION")
                    lastBundle?.getParcelable<android.app.Person>("sender_person")?.name?.toString()?.trim().orEmpty()
                } else {
                    ""
                }
                val sender = senderPerson.ifEmpty {
                    lastBundle?.getCharSequence("sender")?.toString()?.trim().orEmpty()
                }
                if (sender.isNotEmpty() && !sender.equals("Bạn", ignoreCase = true) && !sender.equals("You", ignoreCase = true)) {
                    return if (conversationTitle.isNotEmpty() && conversationTitle != sender) {
                        "$sender in $conversationTitle"
                    } else {
                        sender
                    }
                }
            }
        }
        return directTitle.ifEmpty { conversationTitle.ifEmpty { "Someone" } }
    }

    private fun shouldSuppressForCallOrSilent(): Boolean {
        if (NotificationMuteManager.isMuted()) {
            Log.d("JARVIS_DEBUG", "Chặn đọc thông báo vì đang trong chế độ Im lặng 10 phút.")
            return true
        }
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null) {
            val mode = audioManager.mode
            if (mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_RINGTONE
            ) {
                Log.d("JARVIS_DEBUG", "Chặn đọc thông báo vì đang có cuộc gọi (mode=$mode).")
                return true
            }
            if (audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                Log.d("JARVIS_DEBUG", "Chặn đọc thông báo vì máy đang ở chế độ Im lặng/Rung.")
                return true
            }
        }

        val notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (notifManager != null && notifManager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
            Log.d("JARVIS_DEBUG", "Chặn đọc thông báo vì máy đang bật Không làm phiền (DND).")
            return true
        }
        return false
    }

    private fun announceParsed(parsed: NotificationParser.ParsedNotification) {
        val sender = parsed.cleanSender
        when (parsed.summaryType) {
            NotificationParser.SummaryType.REACTION -> {
                speak("Just a reaction, Sir.")
            }
            NotificationParser.SummaryType.MISSED_CALL -> {
                if (!parsed.isVietnamese) {
                    speak("Missed call from $sender, Sir.")
                } else {
                    speakHybrid("Sir, missed call from ", sender)
                }
            }
            NotificationParser.SummaryType.MEDIA -> {
                if (!parsed.isVietnamese) {
                    speak("$sender sent media, Sir.")
                } else {
                    speakHybrid("Sir, media message from ", sender)
                }
            }
            NotificationParser.SummaryType.URGENT_OR_OTP -> {
                if (!parsed.isVietnamese) {
                    speak("Important alert from $sender, Sir.")
                } else {
                    speakHybrid("Sir, important alert from ", sender)
                }
            }
            NotificationParser.SummaryType.MESSAGE -> {
                if (!parsed.isVietnamese) {
                    speak("You have a new message from $sender, Sir.")
                } else {
                    speakHybrid("Sir, you have a new message from ", sender)
                }
            }
        }
    }
}
