package com.gupzy.app.nativeui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.load
import com.google.android.gms.ads.VideoController
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdView
import com.google.firebase.auth.FirebaseAuth
import com.gupzy.app.PushService
import com.gupzy.app.R
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.TimeZone

/** Native video player (Media3 ExoPlayer) + title, channel row, description. Counts the view through the same Worker as the website. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : AppCompatActivity() {
    companion object {
        private const val VIEWS_BASE = "https://arain-api.muhammadqasimishtiaq0604.workers.dev"
        fun start(ctx: Context, v: VideoItem) {
            if (v.status == "pending" || v.videoUrl.isEmpty()) return
            ctx.startActivity(v.putInto(Intent(ctx, PlayerActivity::class.java)))
        }
    }

    private var exo: ExoPlayer? = null
    private lateinit var box: AspectFrame
    private lateinit var details: View
    private var fullscreen = false
    private val handler = Handler(Looper.getMainLooper())
    private var preAd: NativeAd? = null      // pre-roll currently playing
    private var cardAd: NativeAd? = null     // ad card under the description
    private var cardFill: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val v = VideoItem.from(intent) ?: run { finish(); return }
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = C.BG
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false
        }

        Ads.init(this)
        // YouTube style: a skippable ad plays inside the player first (only if one is ready), the video buffers meanwhile
        val prerollAd = Ads.takePreroll()
        val exoPlayer = ExoPlayer.Builder(this).build().also { p ->
            p.setMediaItem(MediaItem.fromUri(v.videoUrl))
            p.prepare()
            p.playWhenReady = prerollAd == null
        }
        exo = exoPlayer

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }

        box = AspectFrame(this)
        val pv = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            this.player = exoPlayer
            setShowNextButton(false)
            setShowPreviousButton(false)
            controllerShowTimeoutMs = 3000
            setFullscreenButtonClickListener { setFullscreen(!fullscreen) }
        }
        box.addView(pv, android.widget.FrameLayout.LayoutParams(MP, MP))
        val errTv = TextView(this).apply {
            setTextColor(C.TEXT); textSize = 14f; gravity = android.view.Gravity.CENTER
            text = "This video can't be played right now."; visibility = View.GONE
        }
        box.addView(errTv, android.widget.FrameLayout.LayoutParams(MP, MP))
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { errTv.visibility = View.VISIBLE }
        })
        root.addView(box, LinearLayout.LayoutParams(MP, WC))
        if (prerollAd != null) startPreroll(prerollAd, exoPlayer)

        // ---- details ----
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(24)) }
        col.addView(TextView(this).apply { text = v.title; setTextColor(C.TEXT); textSize = 18f; typeface = Typeface.DEFAULT_BOLD })
        col.addView(TextView(this).apply {
            text = listOf("${fmtCount(v.views)} views", timeAgo(v.createdMs)).filter { it.isNotEmpty() }.joinToString(" · ")
            setTextColor(C.DIM); textSize = 13f; setPadding(0, dp(4), 0, dp(14))
        })
        val chRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            setOnClickListener { if (v.channelId.isNotEmpty()) ChannelActivity.start(this@PlayerActivity, v.channelId) }
        }
        val av = ImageView(this).apply { background = circleBg(C.SURFACE); clipToOutline = true; scaleType = ImageView.ScaleType.CENTER_CROP }
        if (v.channelLogo.isNotEmpty()) av.load(v.channelLogo)
        chRow.addView(av, LinearLayout.LayoutParams(dp(42), dp(42)))
        val chCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        chCol.addView(TextView(this).apply { text = v.channelName; setTextColor(C.TEXT); textSize = 15f; typeface = Typeface.DEFAULT_BOLD })
        val subsTv = TextView(this).apply { setTextColor(C.DIM); textSize = 12.5f }
        chCol.addView(subsTv)
        chRow.addView(chCol)
        col.addView(chRow)
        if (v.desc.isNotBlank()) {
            col.addView(TextView(this).apply {
                text = v.desc; setTextColor(C.TEXT); textSize = 14f; setPadding(0, dp(16), 0, 0)
            })
        }
        col.addView(TextView(this).apply {
            text = "Report video"; setTextColor(C.DIM); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(18), 0, 0)
            setOnClickListener { ReportDialog.show(this@PlayerActivity, "video", v.id, v.channelId, v.channelName, v.title, v.thumb) }
        })
        addCardAd(col)
        if (v.channelId.isNotEmpty()) Repo.loadChannel(v.channelId) { ch -> if (ch != null) subsTv.text = "${fmtCount(ch.subs)} subscribers" }
        val scroll = ScrollView(this).apply { addView(col) }
        details = scroll
        root.addView(scroll, LinearLayout.LayoutParams(MP, 0, 1f))
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (fullscreen) setFullscreen(false) else finish() }
        })

        registerView(v.id)
    }

    /** Pre-roll inside the player area: media + "Ad" badge + CTA + Skip (5 s countdown). Ends when the ad video ends, after 8 s for an image ad, or 90 s at most. */
    private fun startPreroll(ad: NativeAd, player: ExoPlayer) {
        preAd = ad
        val adView = LayoutInflater.from(this).inflate(R.layout.native_ad_preroll_layout, box, false) as NativeAdView
        Ads.bind(adView, ad)
        box.addView(adView, FrameLayout.LayoutParams(MP, MP))
        val skip = adView.findViewById<TextView>(R.id.ad_skip)
        var finished = false
        fun end() {
            if (finished) return
            finished = true
            try { box.removeView(adView) } catch (_: Throwable) { }
            try { ad.destroy() } catch (_: Throwable) { }
            preAd = null
            if (!isDestroyed && exo === player) player.playWhenReady = true
        }
        if (ad.mediaContent?.hasVideoContent() == true) {
            ad.mediaContent?.videoController?.videoLifecycleCallbacks = object : VideoController.VideoLifecycleCallbacks() {
                override fun onVideoEnd() { end() }
            }
        } else handler.postDelayed({ end() }, 8_000)
        handler.postDelayed({ end() }, 90_000)   // never keep the viewer waiting forever
        var left = 5
        skip.isEnabled = false
        val tick = object : Runnable {
            override fun run() {
                if (finished) return
                if (left > 0) { skip.text = "Skip in $left"; left--; handler.postDelayed(this, 1000) }
                else { skip.text = "Skip ad  \u23ED"; skip.isEnabled = true; skip.setOnClickListener { end() } }
            }
        }
        tick.run()
    }

    /** One video-card style ad under the description (the website puts one under the video as well). Appears as soon as an ad is ready. */
    private fun addCardAd(col: LinearLayout) {
        val slot = AdCardFrame(this)
        slot.collapsed = true
        val av = LayoutInflater.from(this).inflate(R.layout.native_ad_card_layout, slot, false) as NativeAdView
        slot.addView(av, FrameLayout.LayoutParams(MP, MP))
        col.addView(slot, LinearLayout.LayoutParams(MP, WC).apply { topMargin = dp(20) })
        val fill: () -> Unit = {
            if (cardAd == null) {
                val a = Ads.take()
                if (a != null) {
                    cardAd = a
                    Ads.bind(av, a)
                    slot.collapsed = false
                    cardFill?.let { Ads.removeFillListener(it) }
                    cardFill = null
                }
            }
        }
        cardFill = fill
        Ads.addFillListener(fill)
        fill()
    }

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val ctl = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            ctl.hide(WindowInsetsCompat.Type.systemBars())
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            ctl.show(WindowInsetsCompat.Type.systemBars())
        }
        details.visibility = if (on) View.GONE else View.VISIBLE
        box.ratioOn = !on
        box.layoutParams = LinearLayout.LayoutParams(MP, if (on) MP else WC)
    }

    private fun isVpn(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
    } catch (e: Exception) { false }

    /** Same call the website makes (registerView): the Worker saves the view and adds the country. Failures are silent. */
    private fun registerView(videoId: String) {
        val user = FirebaseAuth.getInstance().currentUser ?: return
        val vpn = isVpn()
        val off = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        user.getIdToken(false).addOnSuccessListener { res ->
            val token = res.token ?: return@addOnSuccessListener
            Thread {
                try {
                    val body = JSONObject().put("videoId", videoId).put("source", "app").put("vpn", vpn).put("off", off)
                    val c = URL("$VIEWS_BASE/view").openConnection() as HttpURLConnection
                    c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10_000; c.readTimeout = 10_000
                    c.setRequestProperty("Content-Type", "application/json")
                    c.setRequestProperty("Authorization", "Bearer $token")
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                    c.responseCode
                    c.disconnect()
                } catch (_: Exception) { }
            }.start()
        }
    }

    override fun onResume() { super.onResume(); PushService.appInForeground = true }
    override fun onPause() { PushService.appInForeground = false; super.onPause() }
    override fun onStop() { exo?.pause(); super.onStop() }
    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        cardFill?.let { Ads.removeFillListener(it) }; cardFill = null
        try { preAd?.destroy() } catch (_: Throwable) { }; preAd = null
        try { cardAd?.destroy() } catch (_: Throwable) { }; cardAd = null
        exo?.release(); exo = null
        super.onDestroy()
    }
}
