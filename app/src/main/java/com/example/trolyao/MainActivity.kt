package com.example.trolyao

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.provider.Settings
import android.widget.Button
import android.widget.Toast
import android.widget.LinearLayout
import android.view.Gravity
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

import android.os.PowerManager
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private val uiHandler = Handler(Looper.getMainLooper())
    private val statusPollRunnable = object : Runnable {
        override fun run() {
            val d = SherpaVoiceEngine.DebugState
            val vadText = if (d.vadActive) "SPEECH" else "SILENCE"
            val notifyOn = isNotificationListenerEnabled()
            val muteRemaining = NotificationMuteManager.remainingSeconds()
            val notifyStatus = when {
                !notifyOn -> "OFF"
                muteRemaining > 0 -> "MUTED (${muteRemaining / 60}m${"%02d".format(muteRemaining % 60)}s)"
                else -> "ON"
            }
            txtStatus.text = buildString {
                append("ENGINE: ${d.engineStatus}\n")
                append("NOTIFY: $notifyStatus | TTS: ${JarvisVoice.statusSummary()}\n")
                append("MIC RMS: ${"%.4f".format(d.rms)} | GAIN: ${"%.1fx".format(d.gain)} | VAD: $vadText\n")
                append("HEARD: \"${d.lastTranscript}\" -> ${d.lastOutcome}")
            }
            uiHandler.postDelayed(this, 150)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // đổi màu nền thanh pin, wifi,... thành đen
        window.statusBarColor = Color.parseColor("#000000")

        // 1. Root layout - nền đen sâu
        val mainLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#000000"))
            setPadding(60, 60, 60, 60)
        }

        // Header - Logo/tên hệ thống
        val txtTitle = TextView(this).apply {
            text = "JARVIS SYSTEM CORE"
            setTextColor(Color.parseColor("#00FFFF"))
            textSize = 24f
            typeface = Typeface.create("sans-serif-thin", Typeface.BOLD)
            gravity = Gravity.CENTER
            letterSpacing = 0.2f
        }

        txtStatus = TextView(this).apply {
            text = "STATUS: WAITING FOR SERVICE..."
            setTextColor(Color.parseColor("#80DEEA"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 60)
            typeface = Typeface.MONOSPACE
        }

        // Nút bấm
        val btnSetup = createCyberButton("INITIALIZE PERMISSIONS", "#00FFFF")
        val btnStop = createCyberButton("ACCESSIBILITY INTERFACE", "#00FFFF")
        val btnNotify = createCyberButton("NOTIFICATION ACCESS", "#00FFFF")
        val btnRecorder = createCyberButton("VOICE DATASET RECORDER", "#FFB300")

        // khoảng trắng giữa các nút
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, // rộng hết màn hình
            LinearLayout.LayoutParams.WRAP_CONTENT // chiều cao sẽ được thay đổi theo nội dung
        ).apply { setMargins(0, 32, 0, 32) }


        // Logic xử lý
        btnSetup.setOnClickListener { checkAllPermissions() }

        btnStop.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                val serviceName = ComponentName(packageName, AssistantService::class.java.name).flattenToString()
                putExtra("android.provider.extra.SERVICE_COMPONENT_NAME", serviceName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }

        btnNotify.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        btnRecorder.setOnClickListener {
            startActivity(Intent(this, VoiceSampleRecorderActivity::class.java))
        }


        // Add views
        mainLayout.addView(txtTitle)
        mainLayout.addView(txtStatus)
        mainLayout.addView(btnSetup, params)
        mainLayout.addView(btnStop, params)
        mainLayout.addView(btnNotify, params)
        mainLayout.addView(btnRecorder, params)

        setContentView(mainLayout)

        // Code ẩn thanh trạng thái an toàn:
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, mainLayout).let { controller ->
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        // Ẩn Action Bar cho giao diện tràn viền
        supportActionBar?.hide()

        checkAllPermissions()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(statusPollRunnable)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(statusPollRunnable)
    }


    // Hàm tạo nút bấm phong cách công nghệ cao
    private fun createCyberButton(label: String, colorHex: String): Button {
        return Button(this).apply {
            text = label
//            textSize = 20
            setTextColor(Color.parseColor(colorHex))
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            isAllCaps = true
            letterSpacing = 0.1f

            // tạo background dạng viền (outline)
            val gd = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(4, Color.parseColor(colorHex)) // viền mỏng
                cornerRadius = 10f // bo góc nhẹ
            }
            background = gd

            // cài đặt padding
            setPadding(40, 40, 40, 40)
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val target = ComponentName(this, NotificationService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(target, ignoreCase = true) }
    }

    private fun checkAllPermissions() {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Cấp quyền hiển thị trên ứng dụng khác", Toast.LENGTH_SHORT).show()
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
            return
        }

        Toast.makeText(this, "ĐÃ ĐỦ QUYỀN! HÃY BẬT SERVICE.", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                checkAllPermissions()
            } else {
                Toast.makeText(this, "Cần cấp đủ quyền Micro/Thông báo để Jarvis hoạt động.", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
