package com.gupzy.app.nativeui

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdLoader
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.VideoOptions
import com.google.android.gms.ads.nativead.AdChoicesView
import com.google.android.gms.ads.nativead.MediaView
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdOptions
import com.google.android.gms.ads.nativead.NativeAdView
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.gupzy.app.R

/**
 * ALL AdMob ads of the native screens (Home, Player, Channel/Profile) live here.
 * Real native views inside the screens themselves -> they scroll, clip and rotate exactly like the content around them
 * (no more overlay on top of a WebView).
 *
 *  - feed cards   : Ads.take()        -> NativeAd for a video-card style ad row (VideoAdapter)
 *  - pre-roll     : Ads.takePreroll() -> NativeAd shown inside the player before the video (PlayerActivity)
 *  - banner       : Ads.newBanner()   -> AdView for the profile page
 *  - rewarded     : Ads.showRewarded()-> full screen rewarded ad (ready for the native Reels phase)
 *
 * Debug builds (Android Studio "Run") automatically use Google's TEST units, release builds use the real ones.
 * Logcat tag: ATAds
 */
object Ads {
    private const val TAG = "ATAds"

    // ---- real units (same as the website's WebView app) ----
    private const val NATIVE_UNIT = "ca-app-pub-7406732684304613/8248251526"
    private const val BANNER_UNIT = "ca-app-pub-7406732684304613/2157778449"
    private const val REWARDED_UNIT = "ca-app-pub-7406732684304613/5957479156"
    // ---- Google test units ----
    private const val TEST_NATIVE = "ca-app-pub-3940256099942544/2247696110"
    private const val TEST_BANNER = "ca-app-pub-3940256099942544/6300978111"
    private const val TEST_REWARDED = "ca-app-pub-3940256099942544/5224354917"

    private const val POOL_TARGET = 4
    private const val MAX_AGE_MS = 50 * 60_000L   // AdMob native ads expire after ~1 hour

    private val main = Handler(Looper.getMainLooper())
    private var started = false
    private lateinit var app: Context

    private fun debug() = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private fun unit(real: String, test: String) = if (debug()) test else real

    /** Call once, as early as possible (NativeMainActivity.onCreate). Safe to call again. */
    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        try { MobileAds.initialize(app) { Log.d(TAG, "MobileAds ready") } } catch (e: Throwable) { Log.e(TAG, "MobileAds init failed: ${e.message}") }
        refill()
        loadPreroll()
    }

    // ------------------------------------------------------------------ ad pools (feed cards = landscape, reels = portrait)
    private class Slot(val ad: NativeAd, val at: Long)

    private class Pool(private val ratio: Int, private val tag: String) {
        private val items = ArrayList<Slot>()
        private var loading = false
        private var failures = 0
        val listeners = ArrayList<() -> Unit>()

        fun take(): NativeAd? {
            if (!started) return null
            val now = System.currentTimeMillis()
            val it = items.iterator()
            while (it.hasNext()) { val s = it.next(); if (now - s.at > MAX_AGE_MS) { s.ad.destroy(); it.remove() } }
            val s = if (items.isEmpty()) null else items.removeAt(0)
            refill()
            return s?.ad
        }

        fun refill() {
            if (!started || loading || items.size >= POOL_TARGET) return
            loading = true
            AdLoader.Builder(app, unit(NATIVE_UNIT, TEST_NATIVE))
                .forNativeAd { ad ->
                    loading = false; failures = 0
                    items.add(Slot(ad, System.currentTimeMillis()))
                    Log.d(TAG, "$tag ad loaded (pool=${items.size})")
                    for (l in ArrayList(listeners)) l()
                    refill()
                }
                .withAdListener(object : AdListener() {
                    override fun onAdFailedToLoad(error: LoadAdError) {
                        loading = false; failures++
                        Log.e(TAG, "$tag ad failed: code=${error.code} msg=${error.message}")   // code 3 = NO_FILL
                        main.postDelayed({ refill() }, minOf(120_000L, 15_000L * failures))
                    }
                })
                .withNativeAdOptions(
                    NativeAdOptions.Builder()
                        .setMediaAspectRatio(ratio)
                        .setVideoOptions(VideoOptions.Builder().setStartMuted(true).build())
                        .build()
                )
                .build()
                .loadAd(AdRequest.Builder().build())
        }
    }

    private val feedPool = Pool(NativeAdOptions.NATIVE_MEDIA_ASPECT_RATIO_LANDSCAPE, "Feed")
    private val reelPool = Pool(NativeAdOptions.NATIVE_MEDIA_ASPECT_RATIO_PORTRAIT, "Reel")

    private fun refill() { feedPool.refill(); reelPool.refill() }

    /** Feed-card ads (landscape). Listener runs on the main thread each time a new ad lands, so rows without an ad can try again. */
    fun addFillListener(l: () -> Unit) { feedPool.listeners.add(l) }
    fun removeFillListener(l: () -> Unit) { feedPool.listeners.remove(l) }
    /** One ready native ad (or null if none is ready yet). The caller owns it and must destroy() it when done. */
    fun take(): NativeAd? = feedPool.take()

    /** Full-screen reel ads (portrait media). */
    fun addReelFillListener(l: () -> Unit) { reelPool.listeners.add(l) }
    fun removeReelFillListener(l: () -> Unit) { reelPool.listeners.remove(l) }
    fun takeReel(): NativeAd? = reelPool.take()

    // ------------------------------------------------------------------ pre-roll
    private var preroll: NativeAd? = null
    private var prerollAt = 0L
    private var prerollLoading = false

    fun prerollReady() = preroll != null && System.currentTimeMillis() - prerollAt < MAX_AGE_MS

    /** The ready pre-roll ad, or null (then the video simply starts at once). The caller must destroy() it. */
    fun takePreroll(): NativeAd? {
        if (!started) return null
        val a = if (prerollReady()) preroll else { preroll?.destroy(); null }
        preroll = null
        loadPreroll()
        return a
    }

    private fun loadPreroll() {
        if (!started || prerollLoading || prerollReady()) return
        prerollLoading = true
        AdLoader.Builder(app, unit(NATIVE_UNIT, TEST_NATIVE))
            .forNativeAd { ad ->
                prerollLoading = false
                preroll?.destroy()
                preroll = ad; prerollAt = System.currentTimeMillis()
                Log.d(TAG, "Preroll loaded")
            }
            .withAdListener(object : AdListener() {
                override fun onAdFailedToLoad(error: LoadAdError) {
                    prerollLoading = false
                    Log.e(TAG, "Preroll failed: code=${error.code} msg=${error.message}")
                    main.postDelayed({ loadPreroll() }, 30_000)
                }
            })
            .withNativeAdOptions(
                NativeAdOptions.Builder()
                    .setMediaAspectRatio(NativeAdOptions.NATIVE_MEDIA_ASPECT_RATIO_LANDSCAPE)
                    .setVideoOptions(VideoOptions.Builder().setStartMuted(false).build())
                    .build()
            )
            .build()
            .loadAd(AdRequest.Builder().build())
    }

    // ------------------------------------------------------------------ banner (profile)
    fun newBanner(ctx: Context): AdView {
        init(ctx)
        return AdView(ctx).apply {
            setAdSize(AdSize.LARGE_BANNER)   // 320x100
            adUnitId = unit(BANNER_UNIT, TEST_BANNER)
            adListener = object : AdListener() {
                override fun onAdFailedToLoad(error: LoadAdError) { Log.e(TAG, "Banner failed: code=${error.code} msg=${error.message}") }
            }
            loadAd(AdRequest.Builder().build())
        }
    }

    // ------------------------------------------------------------------ rewarded
    private var rewarded: RewardedAd? = null
    private var rewardedLoading = false

    fun loadRewarded(ctx: Context) {
        init(ctx)
        if (rewarded != null || rewardedLoading) return
        rewardedLoading = true
        RewardedAd.load(app, unit(REWARDED_UNIT, TEST_REWARDED), AdRequest.Builder().build(), object : RewardedAdLoadCallback() {
            override fun onAdLoaded(ad: RewardedAd) { rewardedLoading = false; rewarded = ad }
            override fun onAdFailedToLoad(err: LoadAdError) {
                rewardedLoading = false
                Log.e(TAG, "Rewarded failed: code=${err.code} msg=${err.message}")
                main.postDelayed({ loadRewarded(app) }, 45_000)
            }
        })
    }

    fun rewardedReady() = rewarded != null

    /** result = "earned" | "closed" | "failed" */
    fun showRewarded(act: Activity, result: (String) -> Unit) {
        val ad = rewarded
        if (ad == null) { loadRewarded(act); result("failed"); return }
        rewarded = null
        var earned = false
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() { loadRewarded(act); result(if (earned) "earned" else "closed") }
            override fun onAdFailedToShowFullScreenContent(e: AdError) { loadRewarded(act); result("failed") }
        }
        ad.show(act) { earned = true }
    }

    // ------------------------------------------------------------------ binding
    /** Fills an inflated native_ad_*_layout with a NativeAd. The same view can be bound again to another ad later. */
    fun bind(adView: NativeAdView, nativeAd: NativeAd) {
        val media = adView.findViewById<MediaView>(R.id.ad_media)
        val headline = adView.findViewById<TextView>(R.id.ad_headline)
        val body = adView.findViewById<TextView>(R.id.ad_body)
        val cta = adView.findViewById<Button>(R.id.ad_call_to_action)
        val icon = adView.findViewById<ImageView>(R.id.ad_app_icon)
        val choices = adView.findViewById<AdChoicesView>(R.id.ad_choices_container)

        adView.mediaView = media
        adView.headlineView = headline
        adView.bodyView = body
        adView.callToActionView = cta
        adView.iconView = icon
        adView.adChoicesView = choices

        headline.text = nativeAd.headline
        body.text = nativeAd.body
        body.visibility = if (nativeAd.body.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        cta.text = nativeAd.callToAction
        cta.visibility = if (nativeAd.callToAction.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        val ic = nativeAd.icon
        if (ic != null) { icon.setImageDrawable(ic.drawable); icon.visibility = android.view.View.VISIBLE }
        else icon.visibility = android.view.View.GONE
        nativeAd.mediaContent?.let { media.mediaContent = it }
        adView.setNativeAd(nativeAd)
    }
}

/** Frame for a video-card style ad: height = width * 9/16 (media) + 64dp (icon / headline / button row), like a normal video card.
 *  [collapsed] = no ad yet -> the row takes no space at all. */
class AdCardFrame(ctx: Context, private val bottomPadDp: Int = 0) : FrameLayout(ctx) {
    var collapsed = false
        set(v) { if (field != v) { field = v; requestLayout() } }

    init { setPadding(0, 0, 0, ctx.dp(bottomPadDp)) }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = if (collapsed) 0 else (w * 9f / 16f).toInt() + context.dp(64) + context.dp(bottomPadDp)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
    }
}
