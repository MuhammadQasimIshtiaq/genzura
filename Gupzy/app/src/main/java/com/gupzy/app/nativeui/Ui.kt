package com.gupzy.app.nativeui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.ViewGroup
import android.widget.FrameLayout
import java.util.Locale

const val MP = ViewGroup.LayoutParams.MATCH_PARENT
const val WC = ViewGroup.LayoutParams.WRAP_CONTENT

/** Gupzy native colours (dark theme, same purple as the web app accent). */
object C {
    const val BG = 0xFF07050F.toInt()
    const val SURFACE = 0xFF171226.toInt()
    const val TEXT = 0xFFFFFFFF.toInt()
    const val DIM = 0xFF9A93AD.toInt()
    const val ACCENT = 0xFF7B3FF2.toInt()
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun roundBg(color: Int, radiusPx: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radiusPx }
fun circleBg(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

fun fmtCount(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0).replace(".0M", "M")
    n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0).replace(".0K", "K")
    else -> n.toString()
}

fun fmtDur(sec: Long): String {
    if (sec <= 0) return ""
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

fun timeAgo(ms: Long): String {
    if (ms <= 0) return ""
    val s = (System.currentTimeMillis() - ms) / 1000
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86400 -> "${s / 3600} hr ago"
        s < 86400L * 30 -> "${s / 86400} days ago"
        s < 86400L * 365 -> "${s / (86400L * 30)} months ago"
        else -> "${s / (86400L * 365)} years ago"
    }
}

/** A FrameLayout that is always 16:9 (thumbnails, video player). Turn [ratioOn] off for fullscreen. */
class AspectFrame(ctx: Context, private val ratio: Float = 16f / 9f) : FrameLayout(ctx) {
    var ratioOn = true
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (!ratioOn) { super.onMeasure(widthSpec, heightSpec); return }
        val w = MeasureSpec.getSize(widthSpec)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((w / ratio).toInt(), MeasureSpec.EXACTLY)
        )
    }
}
