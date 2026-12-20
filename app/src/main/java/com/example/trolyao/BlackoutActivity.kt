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
import android.view.WindowManager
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
        const val EXTRA_DURATION_MS = "extra_duration_ms"

        @Volatile
        var isResumedOnScreen: Boolean = false
            private set
    }

    private var timer: CountDownTimer? = null
    private lateinit var timerView: TextView
    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CLOSE_BLACKOUT) {
                finish()
            }
        }
    }

    private fun startOrResetCountdown(durationMs: Long) {
        timer?.cancel()
        timer = object : CountDownTimer(durationMs.coerceAtLeast(1000L), 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val totalSec = millisUntilFinished / 1000
                val min = totalSec / 60
                val sec = totalSec % 60
                timerView.text = String.format("NEURO-RESET  %02d:%02d", min, sec)
            }

            override fun onFinish() {
                AssistantService.notifyBlackoutTimerFinished()
                finish()
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val bgColor = Color.parseColor("#040B12")
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(bgColor))
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
            }
        }

        val wakeOnStart = intent.getBooleanExtra("EXTRA_WAKE_ON_START", false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(wakeOnStart)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN,
                R.anim.blackout_fade_in,
                R.anim.blackout_hold
            )
            overrideActivityTransition(
                OVERRIDE_TRANSITION_CLOSE,
                R.anim.blackout_hold,
                R.anim.blackout_fade_out
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.blackout_fade_in, R.anim.blackout_hold)
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // Block back button and edge-back gesture during blackout
                }
            }
        )

        val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 600_000L)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bgColor)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val density = resources.displayMetrics.density
        val contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            alpha = 0f
            translationY = 24f * density
            scaleX = 0.96f
            scaleY = 0.96f
        }

        val statusPill = TextView(this).apply {
            text = "PROTOCOL BLACKOUT // LOCKED"
            textSize = 11f
            setTextColor(Color.parseColor("#4DD0E1"))
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.2f
            gravity = Gravity.CENTER
            setPadding(
                (16 * density).toInt(),
                (6 * density).toInt(),
                (16 * density).toInt(),
                (6 * density).toInt()
            )
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#0A1926"))
                cornerRadius = 999f * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#3339FF14"))
            }
        }

        val titleView = TextView(this).apply {
            text = "PNM"
            textSize = 92f
            setTextColor(Color.parseColor("#39FF14"))
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.25f
            gravity = Gravity.CENTER
            setPadding(0, (24 * density).toInt(), 0, (12 * density).toInt())
            setShadowLayer(32f, 0f, 0f, Color.parseColor("#6639FF14"))
        }

        val dividerView = android.view.View(this).apply {
            setBackgroundColor(Color.parseColor("#4439FF14"))
            layoutParams = LinearLayout.LayoutParams(
                (120 * density).toInt(),
                (2 * density).toInt().coerceAtLeast(1)
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (20 * density).toInt()
            }
        }

        timerView = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.parseColor("#E0F2F1"))
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.18f
            gravity = Gravity.CENTER
        }

        val subtitleView = TextView(this).apply {
            text = "ACCESS RESTRICTED"
            textSize = 11f
            setTextColor(Color.parseColor("#607D8B"))
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.22f
            gravity = Gravity.CENTER
            setPadding(0, (14 * density).toInt(), 0, 0)
        }

        contentContainer.addView(statusPill)
        contentContainer.addView(titleView)
        contentContainer.addView(dividerView)
        contentContainer.addView(timerView)
        contentContainer.addView(subtitleView)
        root.addView(contentContainer)
        setContentView(root)

        val hideBars = {
            androidx.core.view.WindowInsetsControllerCompat(window, root).apply {
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        hideBars()

        contentContainer.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(420L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .start()

        val pulseAnimator = android.animation.ObjectAnimator.ofFloat(
            titleView,
            android.view.View.ALPHA,
            1.0f,
            0.72f,
            1.0f
        ).apply {
            duration = 2800L
            repeatCount = android.animation.ValueAnimator.INFINITE
        }

        val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                hideBars()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setTurnScreenOn(false)
                }
            }
            // Không snap-back từ onWindowFocusChanged vì SystemUI/Lockscreen trên ColorOS
            // thường lấy focus thoáng qua dù BlackoutActivity vẫn đang ở trên cùng.
        }

        root.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) {
                pulseAnimator.start()
                v.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
            }

            override fun onViewDetachedFromWindow(v: android.view.View) {
                pulseAnimator.cancel()
                if (v.viewTreeObserver.isAlive) {
                    v.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
                }
            }
        })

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

        startOrResetCountdown(durationMs)

        ContextCompat.registerReceiver(
            this,
            closeReceiver,
            IntentFilter(ACTION_CLOSE_BLACKOUT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 600_000L)
        startOrResetCountdown(durationMs)
    }

    override fun onResume() {
        super.onResume()
        isResumedOnScreen = true
    }

    override fun onPause() {
        isResumedOnScreen = false
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        val powerManager = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (!isFinishing && !isDestroyed && powerManager.isInteractive && AssistantService.isBlackoutCurrentlyLocked()) {
            AssistantService.requestBlackoutSnapBack(delayMs = 220L)
        }
    }

    override fun onDestroy() {
        isResumedOnScreen = false
        timer?.cancel()
        try {
            unregisterReceiver(closeReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
