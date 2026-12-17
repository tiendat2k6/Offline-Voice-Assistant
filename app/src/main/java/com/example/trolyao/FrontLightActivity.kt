package com.example.trolyao

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class FrontLightActivity : AppCompatActivity() {

    companion object {
        const val ACTION_CLOSE_FRONT_LIGHT = "com.example.trolyao.ACTION_CLOSE_FRONT_LIGHT"
        const val ACTION_FRONT_LIGHT_CLOSED = "com.example.trolyao.ACTION_FRONT_LIGHT_CLOSED"
    }

    private lateinit var lightView: View
    private var isClosing = false
    private var closedByService = false

    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CLOSE_FRONT_LIGHT) {
                closedByService = true
                fadeOutAndFinish()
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
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        applyMaxBrightness()

        lightView = View(this).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0f
        }
        setContentView(lightView)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, lightView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        supportActionBar?.hide()

        lightView.animate().alpha(1f).setDuration(500).start()

        ContextCompat.registerReceiver(
            this,
            closeReceiver,
            IntentFilter(ACTION_CLOSE_FRONT_LIGHT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onResume() {
        super.onResume()
        applyMaxBrightness()
    }

    private fun applyMaxBrightness() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
        }
    }

    private fun fadeOutAndFinish() {
        if (isClosing) return
        isClosing = true
        lightView.animate()
            .alpha(0f)
            .setDuration(1000)
            .withEndAction { finish() }
            .start()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(closeReceiver)
        } catch (_: Exception) {
        }
        if (!closedByService && isFinishing) {
            sendBroadcast(Intent(ACTION_FRONT_LIGHT_CLOSED).setPackage(packageName))
        }
        super.onDestroy()
    }
}
