package com.gupzy.app.nativeui

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdView
import com.gupzy.app.R

/**
 * One video card per row (thumbnail 16:9, duration, channel avatar, title, "channel · views · time"). Optional header row on top.
 * A native ad card is inserted after every [adEvery]-th video (0 = no ads), at most [maxAds] per list - same rule as the website's long-video lists.
 */
class VideoAdapter(
    private val ctx: Context,
    private val items: List<VideoItem>,
    private val header: View?,
    private val adEvery: Int = 3,
    private val maxAds: Int = 30,
    private val onClick: (VideoItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private class VH(
        root: View, val thumb: ImageView, val dur: TextView, val avatar: ImageView,
        val title: TextView, val sub: TextView
    ) : RecyclerView.ViewHolder(root)

    private class AdVH(val frame: AdCardFrame, val adView: NativeAdView) : RecyclerView.ViewHolder(frame)

    private val off get() = if (header != null) 1 else 0

    // ---- row <-> video mapping (header offset already removed: p = position - off) ----
    private fun adsFor(n: Int) = if (adEvery <= 0 || n <= 0) 0 else minOf((n - 1) / adEvery, maxAds)
    private fun isAdPos(p: Int) = adEvery > 0 && (p + 1) % (adEvery + 1) == 0 && (p + 1) / (adEvery + 1) <= maxAds
    private fun videoIdx(p: Int) = if (adEvery <= 0) p else p - minOf(p / (adEvery + 1), maxAds)
    private fun adOrdinal(p: Int) = (p + 1) / (adEvery + 1) - 1
    private fun posOfAd(ord: Int) = off + (ord + 1) * (adEvery + 1) - 1

    override fun getItemCount() = off + items.size + adsFor(items.size)
    override fun getItemViewType(position: Int): Int {
        if (header != null && position == 0) return 0
        return if (isAdPos(position - off)) 2 else 1
    }

    /** Call after videos were added at the END of the list (old size = [oldVideoCount]). */
    fun appended(oldVideoCount: Int) {
        val oldRows = off + oldVideoCount + adsFor(oldVideoCount)
        val newRows = itemCount
        if (newRows > oldRows) notifyItemRangeInserted(oldRows, newRows - oldRows) else notifyDataSetChanged()
    }

    // ---- ads ----
    private val assigned = HashMap<Int, NativeAd>()   // ad ordinal -> the ad shown there (stays the same while scrolling back and forth)
    private val waiting = HashSet<Int>()              // ordinals whose row is collapsed because no ad was ready yet
    private val fillListener: () -> Unit = { retryWaiting() }

    init { Ads.addFillListener(fillListener) }

    private fun retryWaiting() {
        if (waiting.isEmpty()) return
        val copy = waiting.toList(); waiting.clear()
        for (ord in copy) { val p = posOfAd(ord); if (p < itemCount) notifyItemChanged(p) }
    }

    /** Call from the screen's onDestroy. */
    fun destroy() {
        Ads.removeFillListener(fillListener)
        assigned.values.forEach { try { it.destroy() } catch (_: Throwable) { } }
        assigned.clear(); waiting.clear()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == 0) {
            val h = header!!
            (h.parent as? ViewGroup)?.removeView(h)
            h.layoutParams = RecyclerView.LayoutParams(MP, WC)
            return object : RecyclerView.ViewHolder(h) {}
        }
        if (viewType == 2) {
            val frame = AdCardFrame(ctx, 18)
            frame.layoutParams = RecyclerView.LayoutParams(MP, WC)
            val av = LayoutInflater.from(ctx).inflate(R.layout.native_ad_card_layout, frame, false) as NativeAdView
            frame.addView(av, FrameLayout.LayoutParams(MP, MP))
            return AdVH(frame, av)
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(MP, WC)
            setPadding(0, 0, 0, ctx.dp(18))
        }
        val frame = AspectFrame(ctx)
        val thumb = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(C.SURFACE) }
        frame.addView(thumb, FrameLayout.LayoutParams(MP, MP))
        val dur = TextView(ctx).apply {
            setTextColor(C.TEXT); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            background = roundBg(0xCC000000.toInt(), ctx.dp(4).toFloat())
            setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
        }
        frame.addView(dur, FrameLayout.LayoutParams(WC, WC, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, ctx.dp(8), ctx.dp(8))
        })
        card.addView(frame, LinearLayout.LayoutParams(MP, WC))

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), 0)
        }
        val avatar = ImageView(ctx).apply {
            background = circleBg(C.SURFACE); clipToOutline = true; scaleType = ImageView.ScaleType.CENTER_CROP
        }
        row.addView(avatar, LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38)))
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(ctx.dp(12), 0, 0, 0) }
        val title = TextView(ctx).apply {
            setTextColor(C.TEXT); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(ctx).apply {
            setTextColor(C.DIM); textSize = 12.5f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(0, ctx.dp(3), 0, 0)
        }
        col.addView(title); col.addView(sub)
        row.addView(col, LinearLayout.LayoutParams(0, WC, 1f))
        card.addView(row, LinearLayout.LayoutParams(MP, WC))
        return VH(card, thumb, dur, avatar, title, sub)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is AdVH) {
            val ord = adOrdinal(position - off)
            var ad = assigned[ord]
            if (ad == null) { ad = Ads.take(); if (ad != null) assigned[ord] = ad }
            if (ad == null) { holder.frame.collapsed = true; waiting.add(ord); return }   // no ad yet: no empty gap, retried when one arrives
            holder.frame.collapsed = false
            Ads.bind(holder.adView, ad)
            return
        }
        if (holder !is VH) return
        val v = items[videoIdx(position - off)]
        if (v.thumb.isNotEmpty()) holder.thumb.load(v.thumb) { crossfade(true) } else holder.thumb.setImageDrawable(null)
        if (v.channelLogo.isNotEmpty()) holder.avatar.load(v.channelLogo) else holder.avatar.setImageDrawable(null)
        val d = fmtDur(v.durSec)
        holder.dur.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
        holder.dur.text = d
        holder.title.text = v.title
        holder.sub.text = if (v.status == "pending") "In review - not public yet"
        else listOf(v.channelName, "${fmtCount(v.views)} views", timeAgo(v.createdMs)).filter { it.isNotEmpty() }.joinToString(" · ")
        holder.itemView.setOnClickListener { onClick(v) }
    }
}
