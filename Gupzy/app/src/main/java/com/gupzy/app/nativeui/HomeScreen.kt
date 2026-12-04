package com.gupzy.app.nativeui

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlin.random.Random

/** Native Home: the same long-video feed as the website, shuffled, endless (a fresh shuffle is appended at the end). */
class HomeScreen(private val act: NativeMainActivity) {
    val view: View

    private val swipe = SwipeRefreshLayout(act)
    private val list = RecyclerView(act)
    private val msg = TextView(act)
    private val shown = ArrayList<VideoItem>()
    private var base: List<VideoItem> = emptyList()
    private var loading = false
    private var adding = false
    private val adapter = VideoAdapter(act, shown, null) { act.openPlayer(it) }

    init {
        Ads.init(act)
        val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }
        root.addView(TextView(act).apply {
            text = "Gupzy"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(C.TEXT)
            setPadding(act.dp(16), act.dp(12), act.dp(16), act.dp(10))
        })
        list.layoutManager = LinearLayoutManager(act)
        list.adapter = adapter
        list.itemAnimator = null
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || base.size < 4 || adding) return
                val last = (rv.layoutManager as LinearLayoutManager).findLastVisibleItemPosition()
                if (last >= shown.size - 4) { adding = true; rv.post { addRound(); adding = false } }
            }
        })
        swipe.addView(list)
        swipe.setColorSchemeColors(C.ACCENT)
        swipe.setProgressBackgroundColorSchemeColor(C.SURFACE)
        swipe.setOnRefreshListener { load() }

        msg.apply { setTextColor(C.DIM); textSize = 15f; gravity = Gravity.CENTER; visibility = View.GONE; setPadding(act.dp(32), 0, act.dp(32), 0) }
        val frame = FrameLayout(act)
        frame.addView(swipe, FrameLayout.LayoutParams(MP, MP))
        frame.addView(msg, FrameLayout.LayoutParams(MP, MP))
        root.addView(frame, LinearLayout.LayoutParams(MP, 0, 1f))
        view = root
        load()
    }

    private fun addRound() {
        if (base.isEmpty()) return
        val start = shown.size
        val round = base.shuffled(Random(System.nanoTime()))
        shown.addAll(round)
        adapter.appended(start)   // ad cards are interleaved, so the adapter works out the row positions
    }

    /** Screen is going away: free the ads this list holds. */
    fun destroy() { adapter.destroy() }

    private fun showMsg(t: String) { msg.text = t; msg.visibility = View.VISIBLE }

    fun load() {
        if (loading) return
        loading = true
        swipe.isRefreshing = true
        Repo.loadLongFeed({ vids ->
            loading = false; swipe.isRefreshing = false
            base = vids
            shown.clear(); adapter.notifyDataSetChanged()
            if (vids.isEmpty()) showMsg("No videos yet.") else { msg.visibility = View.GONE; addRound() }
        }, {
            loading = false; swipe.isRefreshing = false
            if (shown.isEmpty()) showMsg("Couldn't load videos.\nPull down to try again.")
        })
    }
}
