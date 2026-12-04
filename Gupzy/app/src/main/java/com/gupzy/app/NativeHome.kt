package com.gupzy.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdLoader
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdOptions
import com.google.android.gms.ads.nativead.NativeAdView
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.Executors

/** The Home video list drawn natively over the WebView. The website still decides WHAT is shown (it sends the list)
 *  and still opens the player; Android only draws and scrolls it, so ads are real list rows and cannot drift. */
class NativeHome(
    private val activity: AppCompatActivity,
    private val parent: FrameLayout,
    private val adUnit: String,
    private val bindAd: (NativeAd) -> NativeAdView,
    private val js: (String) -> Unit
) {
    private data class Video(val id: String, val title: String, val sub: String, val thumb: String, val logo: String, val dur: String)
    private data class Row(val video: Video?, val adSlot: Int)

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private var rows: List<Row> = emptyList()
    private var dark = false
    private val ads = HashMap<Int, NativeAd>()
    private val adViews = HashMap<Int, NativeAdView>()
    private val loading = HashSet<Int>()
    private val failedAt = HashMap<Int, Long>()
    private var destroyed = false
    private var askedMoreAt = 0

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(4)
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    private val adapter = Adapter()
    private val list = RecyclerView(activity).apply {
        layoutManager = LinearLayoutManager(activity)
        itemAnimator = null
        visibility = View.INVISIBLE
        setPadding(0, 0, 0, dp(16))
        clipToPadding = false
    }

    init {
        list.adapter = adapter
        parent.addView(list, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 0))
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val last = (rv.layoutManager as LinearLayoutManager).findLastVisibleItemPosition()
                if (dy > 0 && rows.size >= 4 && last >= rows.size - 4 && askedMoreAt != rows.size) {
                    askedMoreAt = rows.size
                    js("window.__gzHomeMore && window.__gzHomeMore()")
                }
            }
        })
    }

    fun setItems(json: String) {
        val o = JSONObject(json)
        val arr = o.getJSONArray("items")
        val showAds = o.optBoolean("ads")
        val newDark = o.optBoolean("dark")
        val next = ArrayList<Row>()
        var adNo = 0
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            next.add(Row(Video(v.getString("id"), v.optString("title"), v.optString("sub"), v.optString("thumb"), v.optString("logo"), v.optString("dur")), -1))
            if (showAds && (i + 1) % 3 == 0) next.add(Row(null, (adNo++) % 12))
        }
        val old = rows
        val themeChanged = newDark != dark
        dark = newDark
        list.setBackgroundColor(if (dark) Color.parseColor("#07050F") else Color.WHITE)
        if (!themeChanged && next == old) return
        rows = next
        if (!themeChanged && old.isNotEmpty() && next.size > old.size && next.subList(0, old.size) == old) {
            adapter.notifyItemRangeInserted(old.size, next.size - old.size)
        } else {
            askedMoreAt = 0
            adapter.notifyDataSetChanged()
        }
    }

    /** top / bottom are CSS px of the page area between the web header and the bottom bar. */
    fun setArea(top: Int, bottom: Int, visible: Boolean) {
        if (visible && bottom > top) {
            val lp = list.layoutParams as FrameLayout.LayoutParams
            val t = (top * density).toInt()
            val h = ((bottom - top) * density).toInt()
            if (lp.topMargin != t || lp.height != h) { lp.topMargin = t; lp.height = h; list.layoutParams = lp }
            list.visibility = View.VISIBLE
        } else {
            list.stopScroll()
            list.visibility = View.INVISIBLE
        }
    }

    fun destroy() {
        destroyed = true
        ads.values.forEach { it.destroy() }
        ads.clear(); adViews.clear()
        pool.shutdownNow()
        parent.removeView(list)
    }

    private fun loadAd(slot: Int) {
        if (ads.containsKey(slot) || loading.contains(slot)) return
        if (System.currentTimeMillis() - (failedAt[slot] ?: 0L) < 60_000) return
        loading.add(slot)
        AdLoader.Builder(activity, adUnit)
            .forNativeAd { ad ->
                loading.remove(slot)
                if (destroyed) { ad.destroy(); return@forNativeAd }
                ads[slot] = ad
                adViews[slot] = bindAd(ad)
                // posted: a cached ad can arrive while the list is still laying out
                list.post { rows.forEachIndexed { i, r -> if (r.adSlot == slot) adapter.notifyItemChanged(i) } }
            }
            .withAdListener(object : AdListener() {
                override fun onAdFailedToLoad(error: LoadAdError) { loading.remove(slot); failedAt[slot] = System.currentTimeMillis() }
            })
            .withNativeAdOptions(NativeAdOptions.Builder().setMediaAspectRatio(NativeAdOptions.NATIVE_MEDIA_ASPECT_RATIO_LANDSCAPE).build())
            .build()
            .loadAd(AdRequest.Builder().build())
    }

    private fun image(view: ImageView, url: String) {
        view.tag = url
        view.setImageDrawable(null)
        if (!url.startsWith("https://")) return
        cache.get(url)?.let { view.setImageBitmap(it); return }
        pool.execute {
            try {
                val bytes = URL(url).openConnection().apply { connectTimeout = 10_000; readTimeout = 15_000 }.getInputStream().use { it.readBytes() }
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
                var sample = 1
                while (size.outWidth / (sample * 2) >= activity.resources.displayMetrics.widthPixels) sample *= 2
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return@execute
                cache.put(url, bmp)
                main.post { if (view.tag == url) view.setImageBitmap(bmp) }
            } catch (e: Exception) { /* thumbnail stays as the placeholder colour */ }
        }
    }

    private inner class VideoHolder(root: LinearLayout) : RecyclerView.ViewHolder(root) {
        val thumb = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val noThumb = TextView(activity).apply { gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 18f; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        val dur = TextView(activity).apply {
            setTextColor(Color.WHITE); textSize = 12f; setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply { setColor(Color.parseColor("#CC000000")); cornerRadius = dp(5).toFloat() }
        }
        val letter = TextView(activity).apply { gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 15f }
        val logo = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val title = TextView(activity).apply { textSize = 15f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        val sub = TextView(activity).apply { textSize = 12.5f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val media = object : FrameLayout(activity) {
            override fun onMeasure(w: Int, h: Int) =
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(View.MeasureSpec.getSize(w) * 9 / 16, View.MeasureSpec.EXACTLY))
        }

        init {
            val fill = FrameLayout.LayoutParams.MATCH_PARENT
            media.addView(noThumb, FrameLayout.LayoutParams(fill, fill))
            media.addView(thumb, FrameLayout.LayoutParams(fill, fill))
            media.addView(dur, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
            val avatar = FrameLayout(activity).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#555566")) }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
                }
                clipToOutline = true
                addView(letter, FrameLayout.LayoutParams(fill, fill))
                addView(logo, FrameLayout.LayoutParams(fill, fill))
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(sub) }
            val info = LinearLayout(activity).apply {
                setPadding(dp(12), dp(10), dp(12), dp(18))
                addView(avatar, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(10) })
                addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            }
            root.addView(media, LinearLayout.LayoutParams(-1, -2))
            root.addView(info, LinearLayout.LayoutParams(-1, -2))
        }

        fun bind(v: Video) {
            title.text = v.title
            sub.text = v.sub
            title.setTextColor(if (dark) Color.WHITE else Color.parseColor("#14121F"))
            sub.setTextColor(Color.parseColor("#8A8896"))
            noThumb.text = v.title
            noThumb.background = ColorDrawable(Color.parseColor("#3B2A8C"))
            thumb.visibility = if (v.thumb.isEmpty()) View.GONE else View.VISIBLE
            image(thumb, v.thumb)
            dur.text = v.dur
            dur.visibility = if (v.dur.isEmpty()) View.GONE else View.VISIBLE
            letter.text = v.sub.take(1).uppercase()
            image(logo, v.logo)
            itemView.setOnClickListener {
                list.stopScroll()
                list.visibility = View.INVISIBLE // the page shows it again if the player did not open
                js("window.__gzHomeOpen && window.__gzHomeOpen(${JSONObject.quote(v.id)})")
            }
        }
    }

    private inner class AdHolder(val box: FrameLayout) : RecyclerView.ViewHolder(box) {
        fun bind(slot: Int) {
            box.removeAllViews()
            val view = adViews[slot]
            val lp = box.layoutParams as RecyclerView.LayoutParams
            if (view == null) {
                lp.height = 0; lp.bottomMargin = 0 // no empty box: the row appears when the ad has arrived
                loadAd(slot)
            } else {
                lp.height = activity.resources.displayMetrics.widthPixels * 9 / 16 + dp(64)
                lp.bottomMargin = dp(18)
                (view.parent as? ViewGroup)?.removeView(view)
                box.addView(view, FrameLayout.LayoutParams(-1, -1))
            }
            box.layoutParams = lp
        }
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position].video != null) 0 else 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == 0) VideoHolder(LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; layoutParams = RecyclerView.LayoutParams(-1, -2) })
            else AdHolder(FrameLayout(activity).apply { layoutParams = RecyclerView.LayoutParams(-1, 0) })
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val r = rows[position]
            if (holder is VideoHolder) holder.bind(r.video!!) else (holder as AdHolder).bind(r.adSlot)
        }
    }
}
