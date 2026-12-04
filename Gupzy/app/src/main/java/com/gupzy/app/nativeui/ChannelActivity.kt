package com.gupzy.app.nativeui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.google.firebase.auth.FirebaseAuth

/** Someone's channel page (opened from the player). */
class ChannelActivity : AppCompatActivity() {
    companion object {
        fun start(ctx: Context, uid: String) {
            ctx.startActivity(Intent(ctx, ChannelActivity::class.java).putExtra("uid", uid))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uid = intent.getStringExtra("uid")
        if (uid.isNullOrEmpty()) { finish(); return }
        window.statusBarColor = C.BG
        window.navigationBarColor = C.BG
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false
        }
        val me = FirebaseAuth.getInstance().currentUser?.uid == uid
        Ads.init(this)
        val cv = ChannelView(this, uid, me, { v -> PlayerActivity.start(this, v) })
        channelView = cv
        setContentView(cv.view)
    }

    private var channelView: ChannelView? = null

    override fun onDestroy() { channelView?.destroy(); channelView = null; super.onDestroy() }
}
