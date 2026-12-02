package com.gupzy.chats

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Native full-screen incoming-call page (like WhatsApp): opens straight over the lock screen / any app,
 * WITHOUT opening the web app. Answer -> opens the app already answering; Decline -> declines the call.
 * Launched by the ringing notification's full-screen intent (PushService.showIncomingCall).
 */
class IncomingCallActivity : Activity() {

    private val h = Handler(Looper.getMainLooper())
    private var done = false
    private val watch = object : Runnable {
        override fun run() {
            // the ringing notification is gone (answered elsewhere / caller hung up / timeout) -> close this page
            if (!PushService.callRinging) { finish(); return }
            h.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (FreezeGuard.cached(this)) { PushService.callRinging = false; finish(); return }   // frozen by the admin
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)   // no animation
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try { (getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).requestDismissKeyguard(this, null) } catch (e: Throwable) { }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.parseColor("#0B0B12")

        val title = intent.getStringExtra("title").orEmpty().ifBlank { "Gupchats" }
        val body = intent.getStringExtra("body").orEmpty().ifBlank { "is calling you" }
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = FrameLayout(this)
        root.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#1b1b2f"), Color.parseColor("#0B0B12")))

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(px(24), px(96), px(24), px(24)) }
        col.addView(TextView(this).apply { text = "Gupchats \u2022 Incoming call"; setTextColor(Color.parseColor("#b8bccf")); textSize = 14f })
        val av = TextView(this).apply {
            text = title.trim().take(1).uppercase(); setTextColor(Color.WHITE); textSize = 56f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#0866FF")) }
        }
        col.addView(av, LinearLayout.LayoutParams(px(140), px(140)).apply { topMargin = px(48) })
        col.addView(TextView(this).apply { text = title; setTextColor(Color.WHITE); textSize = 30f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(28) })
        col.addView(TextView(this).apply { text = body; setTextColor(Color.parseColor("#b8bccf")); textSize = 16f; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(8) })
        root.addView(col, FrameLayout.LayoutParams(-1, -1))

        fun circle(label: String, caption: String, color: String, onClick: () -> Unit): LinearLayout {
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
            box.addView(TextView(this).apply {
                text = label; textSize = 30f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor(color)) }
                isClickable = true; setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(px(76), px(76)))
            box.addView(TextView(this).apply { text = caption; setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(8) })
            return box
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        bar.addView(circle("\u2715", "Decline", "#E5484D") { act("decline_call") }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(circle("\u260E", "Answer", "#2BB673") { act("answer_call") }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(px(24), 0, px(24), px(72)) })
        setContentView(root)

        PushService.callRinging = true
        h.postDelayed(watch, 1500)
        h.postDelayed({ finish() }, 46_000)
    }

    private fun act(extra: String) {
        if (done) return
        done = true
        if (extra == "decline_call") {
            // WhatsApp style: decline in the background, no app / page opens
            sendBroadcast(Intent(this, CallActionReceiver::class.java))
            finish()
            return
        }
        PushService.cancelCallNotification(this)   // stops the ringtone right away
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra(extra, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        })
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        finish()
    }

    override fun finish() { super.finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { /* back must not silently drop a ringing call */ }

    override fun onDestroy() { h.removeCallbacksAndMessages(null); super.onDestroy() }
}
