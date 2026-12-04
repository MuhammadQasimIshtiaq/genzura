package com.gupzy.app.nativeui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.RelativeSizeSpan
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdView
import com.google.firebase.auth.FirebaseAuth
import com.gupzy.app.R

/**
 * Native Reels: one full-screen page per reel (vertical swipe, auto-play, loop), a native AdMob ad page after every 3 reels
 * (real views inside the pager - they swipe exactly like a reel), like (button or double tap), share, mute, views.
 * The ad page is only inserted when an ad is really ready, so there is never an empty black page.
 * One shared ExoPlayer is moved to whichever page is on screen.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ReelsScreen(private val act: NativeMainActivity) {
    val view: View

    private companion object { const val AD_EVERY = 3 }

    private val list = RecyclerView(act)
    private val snap = PagerSnapHelper()
    private val msg = TextView(act)
    private val pages = ArrayList<Any>()            // VideoItem (a reel) or NativeAd (an ad page)
    private var base: List<VideoItem> = emptyList()
    private var sinceAd = 0                          // reels since the last ad page
    private var owed = 0                             // ad pages we could not fill yet (no ad ready) - inserted ahead of the viewer later
    private val adapter = PageAdapter()

    private var exo: ExoPlayer? = null
    private var curHolder: ReelVH? = null
    private var curPos = -1
    private var visible = false
    private var muted = false
    private var loading = false
    private var adding = false
    private var likeBusy = false
    private val viewed = HashSet<String>()
    private val liked = HashMap<String, Boolean>()
    private val counts = HashMap<String, Long>()
    private val asked = HashSet<String>()
    private val following = HashMap<String, Boolean>()   // channelId -> I follow it
    private val followAsked = HashSet<String>()
    private var followBusy = false
    private val cmCounts = HashMap<String, Long>()
    private val myUid get() = FirebaseAuth.getInstance().currentUser?.uid ?: ""

    private val fillListener: () -> Unit = { insertOwedAd() }

    private class ReelVH(
        val root: FrameLayout, val thumb: ImageView, val pv: PlayerView, val pauseIcon: TextView,
        val avatar: ImageView, val chName: TextView, val title: TextView,
        val likeBtn: TextView, val cmBtn: TextView, val shareBtn: TextView, val muteBtn: TextView, val followBtn: TextView
    ) : RecyclerView.ViewHolder(root) { var video: VideoItem? = null }

    private class AdVH(val root: FrameLayout, val adView: NativeAdView) : RecyclerView.ViewHolder(root)

    init {
        Ads.init(act)
        Ads.addReelFillListener(fillListener)
        list.layoutManager = LinearLayoutManager(act, LinearLayoutManager.VERTICAL, false)
        list.adapter = adapter
        list.itemAnimator = null
        list.setBackgroundColor(Color.BLACK)
        list.setHasFixedSize(true)
        snap.attachToRecyclerView(list)
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state != RecyclerView.SCROLL_STATE_IDLE) return
                val sv = snap.findSnapView(rv.layoutManager) ?: return
                val pos = rv.getChildAdapterPosition(sv)
                if (pos != RecyclerView.NO_POSITION && pos != curPos) settle(pos)
                if (pos >= pages.size - 4 && !adding) { adding = true; rv.post { addRound(); adding = false } }
            }
        })
        msg.apply { setTextColor(C.DIM); textSize = 15f; gravity = Gravity.CENTER; visibility = View.GONE; setPadding(act.dp(32), 0, act.dp(32), 0) }
        val frame = FrameLayout(act).apply { setBackgroundColor(Color.BLACK) }
        frame.addView(list, FrameLayout.LayoutParams(MP, MP))
        frame.addView(msg, FrameLayout.LayoutParams(MP, MP))
        view = frame
        load()
    }

    // ------------------------------------------------------------------ data
    fun load() {
        if (loading) return
        loading = true
        msg.text = "Loading reels…"; msg.visibility = View.VISIBLE
        Repo.loadShortFeed({ vids ->
            loading = false
            base = vids
            pages.forEach { (it as? NativeAd)?.destroy() }
            pages.clear(); sinceAd = 0; owed = 0; curPos = -1; curHolder = null
            if (vids.isEmpty()) { msg.text = "No reels yet."; adapter.notifyDataSetChanged() }
            else {
                msg.visibility = View.GONE
                appendRound(vids)
                adapter.notifyDataSetChanged()
                list.post { settle(0) }
            }
        }, {
            loading = false
            if (pages.isEmpty()) { msg.text = "Couldn't load reels."; msg.visibility = View.VISIBLE }
        })
    }

    /** Adds one round of reels (+ an ad page after every AD_EVERY reels when an ad is ready). */
    private fun appendRound(round: List<VideoItem>) {
        for (v in round) {
            pages.add(v)
            sinceAd++
            if (sinceAd >= AD_EVERY) {
                sinceAd = 0
                val ad = Ads.takeReel()
                if (ad != null) pages.add(ad) else owed++
            }
        }
    }

    private fun addRound() {
        if (base.size < 2) return
        val start = pages.size
        appendRound(base.shuffled())
        adapter.notifyItemRangeInserted(start, pages.size - start)
    }

    /** A reel ad just became ready: put it a few pages ahead of the viewer (never next to another ad, never under their finger). */
    private fun insertOwedAd() {
        if (owed <= 0 || pages.isEmpty()) return
        val ad = Ads.takeReel() ?: return
        var idx = (maxOf(curPos, 0) + 3).coerceAtMost(pages.size)
        while (idx < pages.size && (pages[idx] is NativeAd || (idx > 0 && pages[idx - 1] is NativeAd))) idx++
        pages.add(idx, ad)
        adapter.notifyItemInserted(idx)
        owed--
    }

    // ------------------------------------------------------------------ playback
    private fun ensurePlayer(): ExoPlayer {
        exo?.let { return it }
        return ExoPlayer.Builder(act).build().also { p ->
            p.repeatMode = Player.REPEAT_MODE_ONE
            p.volume = if (muted) 0f else 1f
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() { curHolder?.thumb?.visibility = View.GONE }
            })
            exo = p
        }
    }

    /** The page [pos] is now the one on screen. */
    private fun settle(pos: Int, tries: Int = 0) {
        curHolder?.let { it.pv.player = null; it.thumb.visibility = View.VISIBLE; it.pauseIcon.visibility = View.GONE }
        curHolder = null
        curPos = pos
        val vh = list.findViewHolderForAdapterPosition(pos)
        if (vh == null) {   // page not laid out yet (first start): try again in a moment
            if (tries < 10) list.postDelayed({ if (curPos == pos && curHolder == null) settle(pos, tries + 1) }, 150)
            return
        }
        if (vh !is ReelVH) { exo?.pause(); return }      // an ad page: the ad plays its own video, the reel player rests
        val v = pages.getOrNull(pos) as? VideoItem ?: return
        curHolder = vh
        val p = ensurePlayer()
        vh.pv.player = p
        p.setMediaItem(MediaItem.fromUri(v.videoUrl))
        p.prepare()
        p.playWhenReady = visible
        if (viewed.add(v.id)) Repo.registerView(v.id)
        if (v.channelId.isNotEmpty() && v.channelId != myUid && followAsked.add(v.channelId))
            Repo.isFollowing(v.channelId) { yes -> following[v.channelId] = yes; if (vh.video?.channelId == v.channelId) bindFollow(vh) }
        if (asked.add(v.id)) Repo.isLiked(v.id) { yes -> liked[v.id] = yes; if (vh.video?.id == v.id) bindLike(vh) }
    }

    /** The Reels tab is on screen / left. */
    fun onShow() { visible = true; if (curHolder != null) exo?.playWhenReady = true }
    fun onHide() { visible = false; exo?.playWhenReady = false }

    fun destroy() {
        Ads.removeReelFillListener(fillListener)
        curHolder?.pv?.player = null
        exo?.release(); exo = null
        pages.forEach { (it as? NativeAd)?.destroy() }
        pages.clear()
    }

    // ------------------------------------------------------------------ actions
    private fun bindLike(h: ReelVH) {
        val v = h.video ?: return
        val isLiked = liked[v.id] == true
        val cnt = counts[v.id] ?: v.likes
        val sb = SpannableStringBuilder(if (isLiked) "♥" else "♡")
        val start = sb.length
        sb.append("\n").append(fmtCount(cnt))
        sb.setSpan(RelativeSizeSpan(0.5f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        h.likeBtn.text = sb
        h.likeBtn.setTextColor(if (isLiked) 0xFFFF3B5C.toInt() else Color.WHITE)
    }

    private fun bindFollow(h: ReelVH) {
        val v = h.video ?: return
        if (v.channelId.isEmpty() || v.channelId == myUid) { h.followBtn.visibility = View.GONE; return }
        val f = following[v.channelId] == true
        h.followBtn.visibility = View.VISIBLE
        h.followBtn.text = if (f) "Following" else "Follow"
        h.followBtn.background = roundBg(if (f) 0x33FFFFFF else C.ACCENT, act.dp(14).toFloat())
    }

    private fun toggleFollow(h: ReelVH) {
        val v = h.video ?: return
        if (followBusy || v.channelId.isEmpty() || v.channelId == myUid) return
        followBusy = true
        val was = following[v.channelId] == true
        following[v.channelId] = !was; bindFollow(h)           // instant feedback
        Repo.toggleFollow(v.channelId, v.channelName, v.channelLogo) { now ->
            followBusy = false
            if (now == null) {
                following[v.channelId] = was
                if (h.video?.channelId == v.channelId) bindFollow(h)
                Toast.makeText(act, "Couldn't update follow, try again.", Toast.LENGTH_SHORT).show()
            } else following[v.channelId] = now
        }
    }

    private fun bindComments(h: ReelVH) {
        val v = h.video ?: return
        val sb = SpannableStringBuilder("\uD83D\uDCAC")
        val start = sb.length
        sb.append("\n").append(fmtCount(cmCounts[v.id] ?: v.comments))
        sb.setSpan(RelativeSizeSpan(0.5f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        h.cmBtn.text = sb
    }

    private fun openComments(h: ReelVH) {
        val v = h.video ?: return
        CommentsSheet(act, v, onDeleted = {
            cmCounts[v.id] = maxOf(0L, (cmCounts[v.id] ?: v.comments) - 1)
            if (h.video?.id == v.id) bindComments(h)
        }) {
            cmCounts[v.id] = (cmCounts[v.id] ?: v.comments) + 1
            if (h.video?.id == v.id) bindComments(h)
        }.show()
    }

    private fun setLike(h: ReelVH, want: Boolean) {
        val v = h.video ?: return
        if (likeBusy || (liked[v.id] == true) == want) return
        likeBusy = true
        val old = counts[v.id] ?: v.likes
        liked[v.id] = want
        counts[v.id] = maxOf(0L, old + if (want) 1 else -1)
        bindLike(h)
        Repo.setLike(v.id, want) { ok ->
            likeBusy = false
            if (!ok) {
                liked[v.id] = !want; counts[v.id] = old
                if (h.video?.id == v.id) bindLike(h)
                Toast.makeText(act, "Like failed, try again.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun share(v: VideoItem) {
        val link = Uri.parse(act.getString(R.string.site_url)).buildUpon().appendQueryParameter("v", v.id).build().toString()
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Watch \"${v.title}\" on Gupzy\n$link")
        act.startActivity(Intent.createChooser(i, null))
    }

    private fun togglePause(h: ReelVH) {
        val p = exo ?: return
        if (h !== curHolder) return
        val play = !p.playWhenReady
        p.playWhenReady = play
        h.pauseIcon.visibility = if (play) View.GONE else View.VISIBLE
    }

    private fun toggleMute(h: ReelVH) {
        muted = !muted
        exo?.volume = if (muted) 0f else 1f
        h.muteBtn.text = if (muted) "\uD83D\uDD07" else "\uD83D\uDD0A"
    }

    // ------------------------------------------------------------------ pages
    private inner class PageAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = pages.size
        override fun getItemViewType(position: Int) = if (pages[position] is NativeAd) 2 else 1

        private fun sideBtn(text: String) = TextView(act).apply {
            this.text = text; textSize = 26f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding(act.dp(8), act.dp(10), act.dp(8), act.dp(10)); setShadowLayer(6f, 0f, 2f, Color.BLACK)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 2) {
                val root = FrameLayout(act).apply { setBackgroundColor(Color.BLACK); layoutParams = RecyclerView.LayoutParams(MP, MP) }
                val av = LayoutInflater.from(act).inflate(R.layout.native_ad_layout, root, false) as NativeAdView
                root.addView(av, FrameLayout.LayoutParams(MP, MP))
                root.addView(TextView(act).apply {
                    text = "Sponsored"; setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
                    background = roundBg(0x73000000, act.dp(6).toFloat()); setPadding(act.dp(10), act.dp(4), act.dp(10), act.dp(4))
                }, FrameLayout.LayoutParams(WC, WC, Gravity.TOP or Gravity.START).apply { setMargins(act.dp(14), act.dp(14), 0, 0) })
                return AdVH(root, av)
            }
            val root = FrameLayout(act).apply { setBackgroundColor(Color.BLACK); layoutParams = RecyclerView.LayoutParams(MP, MP) }
            val thumb = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            root.addView(thumb, FrameLayout.LayoutParams(MP, MP))
            val pv = PlayerView(act).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShutterBackgroundColor(Color.TRANSPARENT)
            }
            root.addView(pv, FrameLayout.LayoutParams(MP, MP))
            // dark gradient at the bottom so the text stays readable
            root.addView(View(act).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xB3000000.toInt()))
            }, FrameLayout.LayoutParams(MP, act.dp(240), Gravity.BOTTOM))
            val pauseIcon = TextView(act).apply { text = "▶"; textSize = 56f; setTextColor(0xCCFFFFFF.toInt()); gravity = Gravity.CENTER; visibility = View.GONE }
            root.addView(pauseIcon, FrameLayout.LayoutParams(WC, WC, Gravity.CENTER))

            // bottom-left: channel + title
            val info = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            val chRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val avatar = ImageView(act).apply { background = circleBg(C.SURFACE); clipToOutline = true; scaleType = ImageView.ScaleType.CENTER_CROP }
            chRow.addView(avatar, LinearLayout.LayoutParams(act.dp(36), act.dp(36)))
            val chName = TextView(act).apply {
                setTextColor(Color.WHITE); textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setPadding(act.dp(10), 0, 0, 0)
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setShadowLayer(6f, 0f, 2f, Color.BLACK)
            }
            chRow.addView(chName)
            val followBtn = TextView(act).apply {
                setTextColor(Color.WHITE); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
                setPadding(act.dp(12), act.dp(5), act.dp(12), act.dp(5)); visibility = View.GONE
            }
            chRow.addView(followBtn, LinearLayout.LayoutParams(WC, WC).apply { leftMargin = act.dp(10) })
            info.addView(chRow)
            val title = TextView(act).apply {
                setTextColor(Color.WHITE); textSize = 14f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                setPadding(0, act.dp(8), 0, 0); setShadowLayer(6f, 0f, 2f, Color.BLACK)
            }
            info.addView(title)
            root.addView(info, FrameLayout.LayoutParams(MP, WC, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(act.dp(14), 0, act.dp(86), act.dp(24))
            })

            // right column: like / share / mute
            val side = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            val likeBtn = sideBtn("♡"); val cmBtn = sideBtn("\uD83D\uDCAC"); val shareBtn = sideBtn("➦"); val muteBtn = sideBtn("\uD83D\uDD0A")
            val moreBtn = sideBtn("⋮")
            side.addView(likeBtn); side.addView(cmBtn); side.addView(shareBtn); side.addView(muteBtn); side.addView(moreBtn)
            root.addView(side, FrameLayout.LayoutParams(WC, WC, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, act.dp(8), act.dp(24)) })

            val h = ReelVH(root, thumb, pv, pauseIcon, avatar, chName, title, likeBtn, cmBtn, shareBtn, muteBtn, followBtn)
            likeBtn.setOnClickListener { setLike(h, liked[h.video?.id ?: ""] != true) }
            cmBtn.setOnClickListener { openComments(h) }
            followBtn.setOnClickListener { toggleFollow(h) }
            shareBtn.setOnClickListener { h.video?.let { share(it) } }
            muteBtn.setOnClickListener { toggleMute(h) }
            moreBtn.setOnClickListener {
                val v = h.video ?: return@setOnClickListener
                ReportDialog.show(act, "reel", v.id, v.channelId, v.channelName, v.title, v.thumb)
            }
            chRow.setOnClickListener { h.video?.channelId?.takeIf { it.isNotEmpty() }?.let { ChannelActivity.start(act, it) } }
            // single tap = pause / play, double tap = like. The pager still scrolls (the page takes the touch, the pager steals it on a swipe).
            val gd = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean { togglePause(h); return true }
                override fun onDoubleTap(e: MotionEvent): Boolean { setLike(h, true); return true }
            })
            root.isClickable = true
            root.setOnTouchListener { _, ev -> gd.onTouchEvent(ev); false }
            return h
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = pages[position]
            if (holder is AdVH && item is NativeAd) { Ads.bind(holder.adView, item); return }
            if (holder !is ReelVH || item !is VideoItem) return
            holder.video = item
            holder.pv.player = null
            holder.pauseIcon.visibility = View.GONE
            holder.thumb.visibility = View.VISIBLE
            if (item.thumb.isNotEmpty()) holder.thumb.load(item.thumb) else holder.thumb.setImageDrawable(null)
            if (item.channelLogo.isNotEmpty()) holder.avatar.load(item.channelLogo) else holder.avatar.setImageDrawable(null)
            holder.chName.text = item.channelName
            holder.title.text = item.title
            holder.muteBtn.text = if (muted) "\uD83D\uDD07" else "\uD83D\uDD0A"
            bindLike(holder)
            bindComments(holder)
            bindFollow(holder)
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is ReelVH) {
                if (holder === curHolder) { curHolder = null; exo?.pause() }
                holder.pv.player = null
            }
        }
    }
}
