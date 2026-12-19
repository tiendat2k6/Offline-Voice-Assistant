package com.example.trolyao

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Calendar

import android.view.KeyEvent

import com.example.trolyao.JarvisVoice.speak


class AssistantService : AccessibilityService() {

    companion object {
        @Volatile
        private var activeInstance: AssistantService? = null

        fun requestBlackoutSnapBack() {
            activeInstance?.snapBackBlackoutIfNeeded()
        }
    }

    init {
        activeInstance = this
    }

    private var blackoutLockPhaseUntilMs = 0L
    private var lastBlackoutSnapMs = 0L
    private var isScreenOnReceiverRegistered = false

    private val blackoutLaunchRunnable = Runnable {
        if (!isLocked) return@Runnable
        val remaining = (blackoutEndMs - System.currentTimeMillis()).coerceAtLeast(1000L)
        launchBlackoutActivity(remainingMs = remaining, wakeScreen = true, animated = true)
    }

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_ON && isLocked) {
                val now = System.currentTimeMillis()
                if (now >= blackoutLockPhaseUntilMs) {
                    val remaining = (blackoutEndMs - now).coerceAtLeast(1000L)
                    launchBlackoutActivity(remainingMs = remaining, wakeScreen = false, animated = true)
                }
            }
        }
    }

    private fun isScreenInteractive(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isInteractive
    }

    private fun launchBlackoutActivity(remainingMs: Long, wakeScreen: Boolean, animated: Boolean) {
        if (wakeScreen) {
            @Suppress("DEPRECATION")
            val screenWake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Jarvis::BlackoutWake"
            )
            screenWake.acquire(2000L)
        }

        val intent = Intent(this, BlackoutActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            if (!animated) {
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            putExtra(BlackoutActivity.EXTRA_DURATION_MS, remainingMs)
            putExtra("EXTRA_WAKE_ON_START", wakeScreen)
        }

        val options = if (animated) {
            ActivityOptions.makeCustomAnimation(this, R.anim.blackout_fade_in, R.anim.blackout_hold)
        } else {
            ActivityOptions.makeCustomAnimation(this, 0, 0)
        }
        startActivity(intent, options.toBundle())
    }

    private fun snapBackBlackoutIfNeeded() {
        if (!isLocked) return
        val now = System.currentTimeMillis()
        if (now < blackoutLockPhaseUntilMs) return
        if (!isScreenInteractive()) return
        if (now - lastBlackoutSnapMs < 120L) return
        lastBlackoutSnapMs = now

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        }
        val remaining = (blackoutEndMs - now).coerceAtLeast(1000L)
        launchBlackoutActivity(remainingMs = remaining, wakeScreen = false, animated = false)
    }

    private fun unregisterScreenOnReceiverSafe() {
        if (!isScreenOnReceiverRegistered) return
        try {
            unregisterReceiver(screenOnReceiver)
        } catch (_: Exception) {
        } finally {
            isScreenOnReceiverRegistered = false
        }
    }

    private val CHANNEL_ID = "Jarvis_Channel"
    private val NOTIFICATION_ID = 123

    private var voiceEngine: VoiceEngine? = null
    private var cameraManager: CameraManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var isPaused = false
    private var isFlashOn = false

    private val handler = Handler(Looper.getMainLooper())
    private val systemTaskHandler = Handler(Looper.getMainLooper())

    private val flashHandler = Handler(Looper.getMainLooper())

    private val PC_COMMAND_URL = BuildConfig.PC_COMMAND_URL
    private val AUTH_TOKEN = BuildConfig.AUTH_TOKEN

    private var isLocked = false
    private var blackoutEndMs = 0L

    // Biến trạng thái kiểm tra blackout_node.py
    private var isBlackoutRunning = false
    private val blackoutEndRunnable = Runnable {
        speak("Your mind is now optimized, sir.")
        isBlackoutRunning = false
        triggerPhoneBlackout(false)
    }

    // --- 1. TÍNH NĂNG ĐIỀU KHIỂN QUA THÔNG BÁO ---
    private val notificationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "ACTION_TOGGLE_JARVIS" -> {
                    isPaused = !isPaused
                    voiceEngine?.isPaused = isPaused
                    updateNotification()
                    if (isPaused) {
                        speak("Entering hibernate mode.")
                        Log.d("JARVIS_DEBUG", "Hệ thống tạm dừng (Sleep)")
                    } else {
                        val report = "<speak>" +
                                "Neural link established. " +
                                "<prosody rate='1.2'>How can I help you, Sir?</prosody> " +
                            "</speak>"

                        speak(report)
                        Log.d("JARVIS_DEBUG", "Hệ thống hoạt động trở lại")
                    }
                }
                FrontLightActivity.ACTION_FRONT_LIGHT_CLOSED -> {
                    isFlashOn = false
                    flashHandler.removeCallbacksAndMessages(null)
                    Log.d("JARVIS_DEBUG", "Front Light đã đóng thủ công, đồng bộ isFlashOn = false")
                }
                VoiceSampleRecorderActivity.ACTION_RECORDER_STATE -> {
                    val recording = intent.getBooleanExtra(VoiceSampleRecorderActivity.EXTRA_RECORDING, false)
                    if (recording) {
                        voiceEngine?.stop()
                        voiceEngine = null
                        SherpaVoiceEngine.DebugState.engineStatus = "PAUSED (RECORDER)"
                        Log.d("JARVIS_DEBUG", "Tạm dừng voiceEngine để nhường mic cho VoiceSampleRecorder.")
                    } else {
                        val hasMic = ContextCompat.checkSelfPermission(
                            this@AssistantService,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (hasMic) {
                            initVoiceEngine()
                            Log.d("JARVIS_DEBUG", "Khởi động lại voiceEngine sau khi đóng VoiceSampleRecorder.")
                        }
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        JarvisVoice.init(applicationContext) { success ->
            if (success) {
                startupGreeting() // chào khi tts đã sẵn sàng
            }
        }

        // 1. PHẢI GỌI HÀM NÀY ĐẦU TIÊN ĐỂ MỞ CỔNG THÔNG BÁO
        createNotificationChannel()

        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        // 2. Android 14-16 yêu cầu quyền RECORD_AUDIO đã được cấp trước khi startForeground(microphone)
        if (hasMicPerm) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            initVoiceEngine() // Jarvis sẽ bắt đầu nghe ngay khi Silero VAD + Zipformer-VI load xong
        } else {
            SherpaVoiceEngine.DebugState.engineStatus = "WAITING MIC PERMISSION"
            Log.w("JARVIS_DEBUG", "Chưa có quyền RECORD_AUDIO, bỏ qua startForeground(microphone).")
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis::WakeLock")
        wakeLock?.acquire()

        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        val filter = IntentFilter().apply {
            addAction("ACTION_TOGGLE_JARVIS")
            addAction(FrontLightActivity.ACTION_FRONT_LIGHT_CLOSED)
            addAction(VoiceSampleRecorderActivity.ACTION_RECORDER_STATE)
        }

        ContextCompat.registerReceiver(
            this,
            notificationReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        Log.d("JARVIS_DEBUG", "Đang khởi tạo TTS và Sherpa-ONNX (VAD + Moonshine) song song...")
    }

    // Hàm chào hỏi lúc mới bật Service
    private fun startupGreeting() {
        val report = "<speak>" +
                "<prosody pitch='-10%'>All <emphasis level='strong'>systems</emphasis> active.</prosody> " +
                "<break time='400ms'/>" +
                "<prosody rate='1.25'> <emphasis level='moderate'>Welcome</emphasis> <emphasis level='reduced'>back</emphasis>, </prosody>" + // Dấu phẩy tạo độ nghỉ tự nhiên cho "back"
                "<prosody pitch='-15%'>sir.</prosody>" + // Hạ thấp tone ở cuối để nghe "Jarvis" hơn
                "</speak>"

        speak(report)
    }


    private fun initVoiceEngine() {
        voiceEngine?.stop()
        val engineListener = object : VoiceEngine.Listener {
            override fun onEngineReady() {
                Log.d("JARVIS_DEBUG", "Voice engine ready.")
            }

            override fun onEngineError(message: String) {
                Log.e("JARVIS_DEBUG", "Lỗi khởi tạo VoiceEngine: $message")
            }

            override fun onIntentDetected(intent: String, transcript: String) {
                handler.post {
                    executeIntent(intent)
                }
            }
        }
        voiceEngine = if (CustomKwsEngine.hasTrainedModel(applicationContext.assets)) {
            Log.i("JARVIS_DEBUG", "Phát hiện model tự train tại assets/kws -> khởi động CustomKwsEngine.")
            CustomKwsEngine(
                applicationContext.assets,
                engineListener,
                java.io.File(applicationContext.filesDir, "kws_events.log"),
                java.io.File(applicationContext.filesDir, "kws_debug_wavs")
            )
        } else {
            Log.i("JARVIS_DEBUG", "Chưa có model tự train tại assets/kws -> dùng SherpaVoiceEngine fallback.")
            SherpaVoiceEngine(applicationContext.assets, engineListener)
        }.also {
            it.isPaused = isPaused
            it.start()
        }
    }

    private fun executeIntent(intent: String) {
        Log.i("JARVIS_DEBUG", "Nhận diện Intent: $intent")

        when (intent) {
            "time" -> readCurrentTimePro()

            "light" -> {
                val targetState = !isFlashOn
                toggleFrontLight(targetState)

                val response = if (targetState) {
                    "Engaging optical matrix, Sir." // Đang kích hoạt ma trận quang học
                } else {
                    "Primary array offline."       // Mảng sơ cấp đã ngoại tuyến
                }

                speak(response)
            }

            "lock_screen" -> performLock()

            "trigger_relax" -> startRelaxTimer()

            "override" -> startOverrideMode()

            "lockdown" -> triggerPcBlackout()

            "mute_notifications" -> {
                NotificationMuteManager.muteFor(600_000L)
                speak("Notifications muted for ten minutes, Sir.")
            }

            "unmute_notifications" -> {
                NotificationMuteManager.unmute()
                speak("Notifications enabled, Sir.")
            }

            "trigger_assistant" -> {
                speak("Invoking core.")
                handler.postDelayed({
                    openGoogleAssistant()
                }, 1000)
            }
        }
    }

    // --- Black Out trên điện thoại: tắt màn/khóa Keyguard trước rồi mới hiện BlackoutActivity mượt mà ---
    fun triggerPhoneBlackout(enable: Boolean) {
        isLocked = enable
        handler.removeCallbacks(blackoutLaunchRunnable)
        if (enable) {
            val durationMs = 600_000L
            blackoutEndMs = System.currentTimeMillis() + durationMs
            blackoutLockPhaseUntilMs = System.currentTimeMillis() + 950L
            lastBlackoutSnapMs = 0L

            if (!isScreenOnReceiverRegistered) {
                ContextCompat.registerReceiver(
                    this,
                    screenOnReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_ON),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                isScreenOnReceiverRegistered = true
            }

            // 1. Tắt màn hình và khóa thiết bị trước để cắt ngang mọi app đang mở
            performLock()

            // 2. Sau khi ColorOS khóa xong màn hình, đánh thức nhẹ và fade-in BlackoutActivity lên trên Lockscreen
            handler.postDelayed(blackoutLaunchRunnable, 550L)
        } else {
            blackoutEndMs = 0L
            blackoutLockPhaseUntilMs = 0L
            unregisterScreenOnReceiverSafe()
            sendBroadcast(Intent(BlackoutActivity.ACTION_CLOSE_BLACKOUT).setPackage(packageName))
            performLock() // KHÓA MÁY: Ép Android quay về Lockscreen
        }
    }

    // chặn home, back, recent. Nhưng vẫn cho phép sử dụng âm lượng
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (isLocked) {
            // Nếu là phím tăng/giảm âm lượng thì cho phép hệ thống xử lý
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                return false // Trả về false để Android tự chỉnh volume
            }

            // Còn lại (Back, Recent, v.v.) thì nuốt sạch
            return true
        }
        return super.onKeyEvent(event)
    }

    private fun triggerPcBlackout() {
        if (isBlackoutRunning == true) {
            speak("Blackout sequence is currently active. All external access remains restricted, Sir.")
            return
        }

        isBlackoutRunning = true

        // Thông báo trạng thái qua TTS
        // speak("Protocol Blackout initiated... Target neutralized, sir.")

        val report = "<speak>" +
                "Dopamine receptors stabilizing. <break time=\"800ms\"/> Neuro-reset is now in progress, Sir" +
                "</speak>"

        speak(report)

        // Kích hoạt màn hình xanh trên điện thoại ngay lập tức

        triggerPhoneBlackout(true)

        // --- HẸN GIỜ 10 PHÚT (600.000 ms) ---
        handler.removeCallbacks(blackoutEndRunnable)
        handler.postDelayed(blackoutEndRunnable, 600000L)


        if (PC_COMMAND_URL.contains("da-an-roi-nha")) {
            Log.i("JARVIS_DEBUG", "PC_COMMAND_URL chưa cấu hình, bỏ qua lệnh khóa PC từ xa.")
            return
        }

        // Chạy trong luồng phụ để tránh treo app
        Thread {
            try {
                val url = java.net.URL(PC_COMMAND_URL)
                val connection = url.openConnection() as java.net.HttpURLConnection
                connection.requestMethod = "GET"

                // Gắn token bảo mật để tránh bot quấy phá
                connection.setRequestProperty("x-token", AUTH_TOKEN)

                // DÒNG QUAN TRỌNG: Bỏ qua trang cảnh báo của Ngrok để lệnh chạy thẳng
                connection.setRequestProperty("ngrok-skip-browser-warning", "true")

                connection.connectTimeout = 5000

                val code = connection.responseCode
                if (code == 200) {
                    Log.d("JARVIS_DEBUG", "Lệnh đã được thực thi tại Vinhomes Grand Park.")
                } else {
                    handler.post { speak("Access denied. Link error $code.") }
                }
                connection.disconnect()
            } catch (e: Exception) {
                Log.e("JARVIS_DEBUG", "Lỗi: ${e.message}")
                handler.post { speak("Target unreachable. Check your network, sir.") }
            }
        }.start()
    }

    // --- 4. TÍNH NĂNG OVERRIDE (Luôn học trong 5 phút) ---
    private fun startOverrideMode() {
        systemTaskHandler.removeCallbacksAndMessages(null)

        // Câu lệnh bắt đầu: Thể hiện sự nghiêm túc
        val report = "<speak>" +
                "Manual override engaged. <break time='400ms'/>" +
                "<prosody rate='0.9' pitch='-10%'> <emphasis level='moderate'>accelerate</emphasis> execution to <emphasis level='moderate'>maximum</emphasis>,</prosody> " +
                "<break time='200ms'/>Sir." +
                "</speak>"

        speak(report)

        // Hẹn giờ 5 phút (300,000 ms)
        systemTaskHandler.postDelayed({
            Log.d("Assistant", "Hết 5 phút Override!")

            // Thông báo sau 5 phút
            speak("Momentum detected. Shall we maintain this flow, Sir?")
//            speak("The boredom barrier has been breached. Resistance levels have stabilized.") {
//                // đợi 1 giây sau khi nói xong câu trên
//                handler.postDelayed({
//                    speak("Momentum detected. Shall we maintain this flow, Sir?")
//                }, 800)
//            }
        }, 300000)
    }

    // --- 5. TÍNH NĂNG RELAX (HẸN GIỜ 10 PHÚT) ---
    private fun startRelaxTimer() {
        systemTaskHandler.removeCallbacksAndMessages(null)
        speak("Relaxation protocol initiated... Enjoy your downtime, Sir.")

        // Hẹn giờ 10 phút (600,000 ms)
        systemTaskHandler.postDelayed({
            Log.d("Assistant", "Hết 10 phút Relax!")

            val report = "<speak>" + "Synaptic noise eliminated." +
                    "<break time='700ms'/>Your cognitive engine is now ready, Sir." + "</speak>"
            speak(report)

        }, 600000)
    }

    // --- 6. ĐỌC GIỜ KIỂU "SANG CHẢNH" ---
    private fun readCurrentTimePro() {
        val time = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        val day = SimpleDateFormat("EEEE", Locale.US).format(Date())
        speak("Current time is $time, on $day, Sir.")
    }

    private fun openGoogleAssistant() {
        try {
            val intent = Intent(Intent.ACTION_VOICE_COMMAND)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            startActivity(intent)
        } catch (e: Exception) {}
    }

    private fun performLock() {
        Log.d("JARVIS_DEBUG", "Locking screen via Terminator/Lock")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        else performGlobalAction(GLOBAL_ACTION_BACK)
    }

    // --- QUẢN LÝ NOTIFICATION ---
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Jarvis", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent("ACTION_TOGGLE_JARVIS").apply {
            // Thêm dòng này để chỉ đích danh app mình nhận, tăng tính bảo mật
            setPackage(packageName)
        }

        val toggleIntent = PendingIntent.getBroadcast(
            this,
            0,
            intent,
            // FLAG_IMMUTABLE là bắt buộc trên Android hiện đại
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = if (isPaused) "Jarvis is sleeping" else "Jarvis is listening..."

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Jarvis Assistant")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(android.R.drawable.ic_media_pause, if (isPaused) "WAKE UP" else "SLEEP", toggleIntent)
            .setOngoing(true).build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun toggleFrontLight(status: Boolean) {
        if (status) {
            if (isFlashOn) return
            isFlashOn = true

            // Đảm bảo màn hình bật sáng nếu lệnh được gọi lúc máy đang tắt màn hình
            @Suppress("DEPRECATION")
            val screenWake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Jarvis::FrontLightWake"
            )
            screenWake.acquire(3000L)

            val intent = Intent(this, FrontLightActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
            Log.d("JARVIS_DEBUG", "Front Light Activity Activated at Max Brightness")

            flashHandler.removeCallbacksAndMessages(null)
            flashHandler.postDelayed({
                if (isFlashOn) {
                    JarvisVoice.speak("Safety timeout reached. Disengaging lighting systems.") {
                        toggleFrontLight(false)
                    }
                }
            }, 60000L)
        } else {
            isFlashOn = false
            Log.d("JARVIS_DEBUG", "Front Light Deactivating (Fading out...)")
            flashHandler.removeCallbacksAndMessages(null)
            sendBroadcast(Intent(FrontLightActivity.ACTION_CLOSE_FRONT_LIGHT).setPackage(packageName))
            flashHandler.postDelayed({ performLock() }, 2000L)
        }
    }

    // chào lần cuối trước khi bị android giết
    override fun onUnbind(intent: Intent?): Boolean {
        voiceEngine?.stop()
        voiceEngine = null
        val goodbyeReport = "<speak>" +
                "<prosody pitch='-10%' rate='0.95'><emphasis level='strong'>Jarvis</emphasis> offline.</prosody>" +
                "<break time='500ms'/>" +
                "<prosody pitch='-20%' rate='1.1'><emphasis level='strong'>Good</emphasis> bye, master.</prosody>" +
                "</speak>"

        speak(goodbyeReport) {
            JarvisVoice.shutdown() // QUAN TRỌNG: Giết sạch "bóng ma" TTS
        }
        return false // Rất quan trọng: Báo cho Android không dùng lại instance này
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        handler.removeCallbacksAndMessages(null)
        unregisterScreenOnReceiverSafe()
        unregisterReceiver(notificationReceiver)
        wakeLock?.release()
        voiceEngine?.stop()
        voiceEngine = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isLocked || event == null) return
        val now = System.currentTimeMillis()
        if (now < blackoutLockPhaseUntilMs) return
        if (!isScreenInteractive()) return

        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }

        val eventPkg = event.packageName?.toString()
        val activePkg = rootInActiveWindow?.packageName?.toString()

        val windowChangedAway =
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                eventPkg != null &&
                eventPkg != packageName

        val activeRootChangedAway =
            activePkg != null &&
                activePkg != packageName

        if (windowChangedAway || activeRootChangedAway) {
            Log.d(
                "JARVIS_BLACKOUT",
                "Blocking escape: type=$eventType eventPkg=$eventPkg activePkg=$activePkg"
            )
            snapBackBlackoutIfNeeded()
        }
    }
    override fun onInterrupt() {}
}