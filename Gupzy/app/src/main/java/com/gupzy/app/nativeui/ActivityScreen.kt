package com.gupzy.app.nativeui

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import coil.load
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdView
import com.google.firebase.firestore.ListenerRegistration
import com.gupzy.app.R

/**
 * Native Activity tab (was the website's notifView inside the WebView).
 * Same Firestore data as the website (collection `notifications`), grouped New / This week / Earlier.
 * Ads are real native AdMob rows inside the list (Ads.take()), no WebView overlay.
 */
class ActivityScreen(private val act: NativeMainActivity, private val onUnread: (Int) -> Unit) {
    val view: View

    private sealed class Row {
        class Header(val title: String) : Row()
        class Item(val n: Repo.Notif) : Row()
        class Ad(val ord: Int) : Row()
    }

    private val rows = ArrayList<Row>()
    private var notifs: List<Repo.Notif> = emptyList()
    private var following: MutableSet<String> = HashSet()
    private var reg: ListenerRegistration? = null
    private var visible = false
    private val list = RecyclerView(act)
    private val swipe = SwipeRefreshLayout(act)
    private val msg = TextView(act)
    private val adapter = A()

    // ad ordinal -> the ad shown in that row (stays the same while scrolling back and forth)
    private val assigned = HashMap<Int, NativeAd>()
    private val waiting = HashSet<Int>()
    private val fillListener: () -> Unit = { retryWaiting() }

    private val TXT = mapOf(
        "like" to "liked your post.", "comment" to "commented:", "follow" to "started following you.",
        "reelLike" to "liked your reel.", "reelComment" to "commented on your reel:", "mention" to "mentioned you:",
        "tag" to "tagged you in a post.", "reply" to "replied to your comment:", "commentLike" to "liked your comment:"
    )

    init {
        Ads.init(act)
        Ads.addFillListener(fillListener)
        val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }
        root.addView(TextView(act).apply {
            text = "Activity"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(C.TEXT)
            setPadding(act.dp(16), act.dp(12), act.dp(16), act.dp(10))
        })
        list.layoutManager = LinearLayoutManager(act)
        list.adapter = adapter
        list.itemAnimator = null
        swipe.addView(list)
        swipe.setColorSchemeColors(C.ACCENT)
        swipe.setProgressBackgroundColorSchemeColor(C.SURFACE)
        swipe.setOnRefreshListener { start(); swipe.postDelayed({ swipe.isRefreshing = false }, 600) }
        msg.apply {
            setTextColor(C.DIM); textSize = 15f; gravity = Gravity.CENTER; visibility = View.GONE
            setPadding(act.dp(32), 0, act.dp(32), 0)
            text = "No activity yet.\nLikes, comments and new followers will show up here."
        }
        val frame = FrameLayout(act)
        frame.addView(swipe, FrameLayout.LayoutParams(MP, MP))
        frame.addView(msg, FrameLayout.LayoutParams(MP, MP))
        root.addView(frame, LinearLayout.LayoutParams(MP, 0, 1f))
        view = root
        start()
    }

    private fun start() {
        reg?.remove()
        Repo.loadMyFollowing { set -> following = set.toMutableSet(); adapter.notifyDataSetChanged() }
        reg = Repo.listenNotifs { l ->
            notifs = l
            onUnread(l.count { !it.read })
            rebuild()
            if (visible) markRead()
        }
    }

    fun onShow() { visible = true; markRead() }
    fun onHide() { visible = false }

    fun destroy() {
        reg?.remove(); reg = null
        Ads.removeFillListener(fillListener)
        assigned.values.forEach { try { it.destroy() } catch (_: Throwable) { } }
        assigned.clear(); waiting.clear()
    }

    private fun markRead() {
        val un = notifs.filter { !it.read }.map { it.id }
        if (un.isNotEmpty()) Repo.markNotifsRead(un)
    }

    private fun retryWaiting() {
        if (waiting.isEmpty()) return
        val copy = waiting.toList(); waiting.clear()
        for (ord in copy) {
            val p = rows.indexOfFirst { it is Row.Ad && it.ord == ord }
            if (p >= 0) adapter.notifyItemChanged(p)
        }
    }

    /** New / This week / Earlier, with one ad row after every 5 activity rows (max 8), like the website's list ad rule. */
    private fun rebuild() {
        rows.clear()
        val day = 86_400_000L
        val now = System.currentTimeMillis()
        val groups = listOf(
            "New" to notifs.filter { !it.read },
            "This week" to notifs.filter { it.read && now - it.createdMs < 7 * day },
            "Earlier" to notifs.filter { it.read && now - it.createdMs >= 7 * day }
        )
        var count = 0
        var ord = 0
        for ((title, items) in groups) {
            if (items.isEmpty()) continue
            rows.add(Row.Header(title))
            for (n in items) {
                rows.add(Row.Item(n))
                count++
                if (count % 5 == 0 && ord < 8) rows.add(Row.Ad(ord++))
            }
        }
        msg.visibility = if (notifs.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    // ------------------------------------------------------------------ clicks
    private fun open(n: Repo.Notif) {
        if (n.videoId.isNotEmpty()) {
            Repo.loadVideo(n.videoId) { v ->
                if (v != null) act.openPlayer(v) else if (n.fromUid.isNotEmpty()) ChannelActivity.start(act, n.fromUid)
            }
        } else if (n.postId.isNotEmpty()) {
            act.openWeb("notifView")       // posts still live in the website screens
        } else if (n.fromUid.isNotEmpty()) {
            ChannelActivity.start(act, n.fromUid)
        }
    }

    private fun followBack(n: Repo.Notif, btn: TextView) {
        btn.alpha = 0.5f
        Repo.toggleFollow(n.fromUid, n.fromName, n.fromLogo) { state ->
            btn.alpha = 1f
            if (state == null) return@toggleFollow
            if (state) { following.add(n.fromUid); Repo.notify(n.fromUid, "follow") } else following.remove(n.fromUid)
            adapter.notifyDataSetChanged()
        }
    }

    // ------------------------------------------------------------------ adapter
    private class HeaderVH(val t: TextView) : RecyclerView.ViewHolder(t)
    private class AdVH(val frame: AdCardFrame, val adView: NativeAdView) : RecyclerView.ViewHolder(frame)
    private class ItemVH(
        root: View, val avatar: ImageView, val text: TextView, val action: TextView, val thumb: ImageView
    ) : RecyclerView.ViewHolder(root)

    private inner class A : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Row.Header -> 0; is Row.Item -> 1; is Row.Ad -> 2
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx: Context = act
            if (viewType == 0) {
                return HeaderVH(TextView(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(MP, WC)
                    textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setTextColor(C.TEXT)
                    setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(6))
                })
            }
            if (viewType == 2) {
                val frame = AdCardFrame(ctx, 12)
                frame.layoutParams = RecyclerView.LayoutParams(MP, WC)
                val av = LayoutInflater.from(ctx).inflate(R.layout.native_ad_card_layout, frame, false) as NativeAdView
                frame.addView(av, FrameLayout.LayoutParams(MP, MP))
                return AdVH(frame, av)
            }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(MP, WC)
                setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            }
            val avatar = ImageView(ctx).apply {
                background = circleBg(C.SURFACE); clipToOutline = true; scaleType = ImageView.ScaleType.CENTER_CROP
            }
            row.addView(avatar, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)))
            val text = TextView(ctx).apply {
                setTextColor(C.TEXT); textSize = 14f; maxLines = 3; ellipsize = TextUtils.TruncateAt.END
                setPadding(ctx.dp(12), 0, ctx.dp(8), 0)
            }
            row.addView(text, LinearLayout.LayoutParams(0, WC, 1f))
            val action = TextView(ctx).apply {
                textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
            }
            row.addView(action, LinearLayout.LayoutParams(WC, WC))
            val thumb = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = roundBg(C.SURFACE, ctx.dp(6).toFloat()); clipToOutline = true }
            row.addView(thumb, LinearLayout.LayoutParams(ctx.dp(44), ctx.dp(44)))
            return ItemVH(row, avatar, text, action, thumb)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val r = rows[position]) {
                is Row.Header -> (holder as HeaderVH).t.text = r.title
                is Row.Ad -> {
                    holder as AdVH
                    var ad = assigned[r.ord]
                    if (ad == null) { ad = Ads.take(); if (ad != null) assigned[r.ord] = ad }
                    if (ad == null) { holder.frame.collapsed = true; waiting.add(r.ord); return }
                    holder.frame.collapsed = false
                    Ads.bind(holder.adView, ad)
                }
                is Row.Item -> bindItem(holder as ItemVH, r.n)
            }
        }

        private fun bindItem(h: ItemVH, n: Repo.Notif) {
            val ctx: Context = act
            h.itemView.setBackgroundColor(if (n.read) 0x00000000 else 0x1A7B3FF2)
            if (n.fromLogo.isNotEmpty()) h.avatar.load(n.fromLogo) else h.avatar.setImageDrawable(null)
            val sb = SpannableStringBuilder()
            sb.append(n.fromName)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(" ").append(TXT[n.type] ?: "sent you a notification.")
            if (n.text.isNotEmpty()) sb.append(" ").append(n.text)
            val s = sb.length
            sb.append("  ").append(timeAgo(n.createdMs))
            sb.setSpan(ForegroundColorSpan(C.DIM), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            h.text.text = sb

            h.action.visibility = View.GONE; h.thumb.visibility = View.GONE
            if (n.type == "follow") {
                val joined = following.contains(n.fromUid)
                h.action.visibility = View.VISIBLE
                h.action.text = if (joined) "Following" else "Follow back"
                h.action.setTextColor(if (joined) C.TEXT else 0xFFFFFFFF.toInt())
                h.action.background = roundBg(if (joined) C.SURFACE else C.ACCENT, ctx.dp(8).toFloat())
                h.action.setOnClickListener { followBack(n, h.action) }
            } else if (n.thumb.isNotEmpty()) {
                h.thumb.visibility = View.VISIBLE
                h.thumb.load(n.thumb)
            }
            h.itemView.setOnClickListener { open(n) }
        }
    }
}
