package com.gupzy.app.nativeui

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.gms.ads.AdView

/**
 * Channel page: avatar, name, subscribers + the channel's videos.
 * Used for the Profile tab (isMe = true, with Log out) and for other people's channels (ChannelActivity).
 */
class ChannelView(
    private val act: Activity,
    private val uid: String,
    private val isMe: Boolean,
    private val onVideo: (VideoItem) -> Unit,
    private val onLogout: (() -> Unit)? = null,
    private val onManageOnWeb: (() -> Unit)? = null
) {
    val view: View

    private val avatar = ImageView(act)
    private val nameTv = TextView(act)
    private val statsTv = TextView(act)
    private val emptyTv = TextView(act)
    private val items = ArrayList<VideoItem>()
    private var banner: AdView? = null
    private var adapterRef: VideoAdapter? = null

    /** Screen is going away: free the ads. */
    fun destroy() { banner?.destroy(); banner = null; adapterRef?.destroy() }

    private fun button(label: String, filled: Boolean, click: () -> Unit) = TextView(act).apply {
        text = label; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setTextColor(C.TEXT)
        background = roundBg(if (filled) C.ACCENT else C.SURFACE, act.dp(22).toFloat())
        setPadding(act.dp(18), act.dp(10), act.dp(18), act.dp(10))
        setOnClickListener { click() }
    }

    init {
        val header = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(act.dp(16), act.dp(24), act.dp(16), act.dp(16))
        }
        avatar.apply { background = circleBg(C.SURFACE); clipToOutline = true; scaleType = ImageView.ScaleType.CENTER_CROP }
        header.addView(avatar, LinearLayout.LayoutParams(act.dp(88), act.dp(88)))
        nameTv.apply { setTextColor(C.TEXT); textSize = 20f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(0, act.dp(12), 0, 0) }
        header.addView(nameTv)
        statsTv.apply { setTextColor(C.DIM); textSize = 13f; gravity = Gravity.CENTER; setPadding(0, act.dp(4), 0, act.dp(12)) }
        header.addView(statsTv)
        if (isMe) {
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            onManageOnWeb?.let { go ->
                row.addView(button("Edit channel", true) { go() })
            }
            onLogout?.let { out ->
                row.addView(button("Log out", false) { out() }, LinearLayout.LayoutParams(WC, WC).apply { leftMargin = act.dp(10) })
            }
            header.addView(row)
            // Profile page: banner between the buttons and the videos (same place as on the website)
            banner = Ads.newBanner(act).also { header.addView(it, LinearLayout.LayoutParams(WC, WC).apply { topMargin = act.dp(14) }) }
        }
        emptyTv.apply { setTextColor(C.DIM); textSize = 14f; gravity = Gravity.CENTER; setPadding(0, act.dp(24), 0, act.dp(24)); visibility = View.GONE }
        header.addView(emptyTv)

        val rv = RecyclerView(act).apply {
            layoutManager = LinearLayoutManager(act)
            itemAnimator = null
        }
        // someone else's channel: native ad card after every 3rd video; own profile: banner above instead
        val adapter = VideoAdapter(act, items, header, adEvery = if (isMe) 0 else 3) { onVideo(it) }
        adapterRef = adapter
        rv.adapter = adapter
        val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }
        root.addView(rv, LinearLayout.LayoutParams(MP, MP))
        view = root

        nameTv.text = "…"
        Repo.loadChannel(uid) { ch ->
            if (ch == null) {
                nameTv.text = if (isMe) "No channel yet" else "Channel not found"
                statsTv.text = ""
                if (isMe) { emptyTv.text = "Finish setting up your channel to upload videos."; emptyTv.visibility = View.VISIBLE }
            } else {
                nameTv.text = ch.name
                statsTv.text = "${fmtCount(ch.subs)} subscribers"
                if (ch.logo.isNotEmpty()) avatar.load(ch.logo)
            }
        }
        Repo.loadChannelVideos(uid, isMe, { vids ->
            items.clear(); items.addAll(vids); adapter.notifyDataSetChanged()
            if (vids.isNotEmpty()) emptyTv.visibility = View.GONE
            else if (emptyTv.visibility != View.VISIBLE) { emptyTv.text = "No videos yet."; emptyTv.visibility = View.VISIBLE }
        }, {
            emptyTv.text = "Couldn't load videos."; emptyTv.visibility = View.VISIBLE
        })
    }
}
