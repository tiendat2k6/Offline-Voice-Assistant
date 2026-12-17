package com.example.trolyao

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class BlackoutActivity : AppCompatActivity() {

    companion object {
        const val ACTION_CLOSE_BLACKOUT = "com.example.trolyao.ACTION_CLOSE_BLACKOUT"
        const val ACTION_ABORT_BLACKOUT_TEST = "com.example.trolyao.ACTION_ABORT_BLACKOUT_TEST"
        const val EXTRA_DURATION_MS = "extra_duration_ms"
    }

    private var timer: CountDownTimer? = null
    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CLOSE_BLACKOUT) {
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }

        val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 600_000L)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#040B12"))
        }

        val titleView = TextView(this).apply {
            text = "PNM"
            textSize = 96f
            setTextColor(Color.parseColor("#39FF14"))
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.25f
            gravity = Gravity.CENTER
            setShadowLayer(35f, 0f, 0f, Color.parseColor("#39FF14"))
        }

        val timerView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.parseColor("#80CBC4"))
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.15f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 0)
        }

        // Temporary exit button for testing voice lockdown without waiting 10 minutes
        val btnTestExit = Button(this).apply {
            text = "THOÁT BLACKOUT (TEST)"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 14f
            setPadding(48, 28, 48, 28)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#240B0B"))
                setStroke(3, Color.parseColor("#FF5252"))
                cornerRadius = 16f
            }
            setOnClickListener {
                sendBroadcast(Intent(ACTION_ABORT_BLACKOUT_TEST).setPackage(packageName))
                finish()
            }
        }
        val exitParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 64, 0, 0) }

        root.addView(titleView)
        root.addView(timerView)
        root.addView(btnTestExit, exitParams)
        setContentView(root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, root).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        supportActionBar?.hide()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Intentionally blocked during neuro-reset lockdown
            }
        })

        timer = object : CountDownTimer(durationMs, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val totalSec = millisUntilFinished / 1000
                val min = totalSec / 60
                val sec = totalSec % 60
                timerView.text = String.format("NEURO-RESET  %02d:%02d", min, sec)
            }

            override fun onFinish() {
                finish()
            }
        }.start()

        ContextCompat.registerReceiver(
            this,
            closeReceiver,
            IntentFilter(ACTION_CLOSE_BLACKOUT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onDestroy() {
        timer?.cancel()
        try {
            unregisterReceiver(closeReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
