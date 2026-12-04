package com.gupzy.app.nativeui

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import coil.load
import com.google.firebase.firestore.ListenerRegistration

/** Bottom sheet with the comments of one video (live) + a box to write one. Same data as the website. */
class CommentsSheet(
    private val act: AppCompatActivity, private val v: VideoItem,
    private val onDeleted: () -> Unit = {}, private val onPosted: () -> Unit
) {
    private val dialog = Dialog(act)
    private var reg: ListenerRegistration? = null
    private val listCol = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(act)
    private val title = TextView(act)

    fun show() {
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(C.SURFACE); cornerRadii = floatArrayOf(act.dp(18).toFloat(), act.dp(18).toFloat(), act.dp(18).toFloat(), act.dp(18).toFloat(), 0f, 0f, 0f, 0f)
            }
        }
        title.apply { text = "Comments"; setTextColor(C.TEXT); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(0, act.dp(14), 0, act.dp(12)) }
        root.addView(title, LinearLayout.LayoutParams(MP, WC))
        listCol.setPadding(act.dp(14), 0, act.dp(14), act.dp(8))
        scroll.addView(listCol)
        root.addView(scroll, LinearLayout.LayoutParams(MP, 0, 1f))

        val input = EditText(act).apply {
            hint = "Add a comment…"; setHintTextColor(C.DIM); setTextColor(C.TEXT); textSize = 15f
            background = roundBg(C.BG, act.dp(20).toFloat()); setPadding(act.dp(14), act.dp(10), act.dp(14), act.dp(10))
            maxLines = 4; imeOptions = EditorInfo.IME_ACTION_SEND
        }
        val send = TextView(act).apply {
            text = "Send"; setTextColor(C.ACCENT); textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setPadding(act.dp(14), act.dp(10), act.dp(6), act.dp(10))
        }
        fun post() {
            val t = input.text.toString().trim()
            if (t.length < 2) return
            input.setText(""); send.alpha = 0.5f
            Repo.postComment(v.id, t) { ok ->
                send.alpha = 1f
                if (ok) onPosted() else Toast.makeText(act, "Comment failed, try again.", Toast.LENGTH_SHORT).show()
            }
        }
        send.setOnClickListener { post() }
        input.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { post(); true } else false }
        val bar = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(act.dp(12), act.dp(8), act.dp(8), act.dp(8)) }
        bar.addView(input, LinearLayout.LayoutParams(0, WC, 1f))
        bar.addView(send)
        root.addView(bar, LinearLayout.LayoutParams(MP, WC))

        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, (act.resources.displayMetrics.heightPixels * 0.72f).toInt())
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setDimAmount(0.5f)
        }
        dialog.setOnDismissListener { reg?.remove(); reg = null }
        dialog.show()

        listCol.addView(TextView(act).apply { text = "Loading…"; setTextColor(C.DIM); gravity = Gravity.CENTER; setPadding(0, act.dp(30), 0, act.dp(30)) })
        reg = Repo.listenComments(v.id) { list -> render(list) }
    }

    private fun confirmDelete(c: Repo.Comment) {
        androidx.appcompat.app.AlertDialog.Builder(act)
            .setMessage("Delete this comment?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                Repo.deleteComment(v.id, c.id) { ok ->
                    if (ok) onDeleted() else Toast.makeText(act, "Couldn't delete, try again.", Toast.LENGTH_SHORT).show()
                }
            }.show()
    }

    private fun render(list: List<Repo.Comment>) {
        listCol.removeAllViews()
        title.text = if (list.isEmpty()) "Comments" else "Comments · ${list.size}"
        if (list.isEmpty()) {
            listCol.addView(TextView(act).apply { text = "No comments yet. Be the first!"; setTextColor(C.DIM); gravity = Gravity.CENTER; setPadding(0, act.dp(30), 0, act.dp(30)) })
            return
        }
        for (c in list) {
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, act.dp(8), 0, act.dp(8)) }
            val av = ImageView(act).apply { background = circleBg(C.BG); clipToOutline = true; scaleType = ImageView.ScaleType.CENTER_CROP }
            if (c.authorLogo.isNotEmpty()) av.load(c.authorLogo)
            row.addView(av, LinearLayout.LayoutParams(act.dp(34), act.dp(34)))
            val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(act.dp(10), 0, 0, 0) }
            col.addView(TextView(act).apply {
                text = c.authorName + (if (c.creatorHeart) "  \u2764\uFE0F" else "") + (if (c.createdMs > 0) "  ·  " + timeAgo(c.createdMs) else "")
                setTextColor(C.DIM); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
            })
            col.addView(TextView(act).apply { text = c.text; setTextColor(C.TEXT); textSize = 14.5f; setPadding(0, act.dp(2), 0, 0) })
            // Delete: my own comment, or any comment on my video (same rule as the website's Firestore rules). Report: other people's comments.
            val me = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
            if (me != null) {
                val mine = c.authorId == me
                val canDelete = mine || v.channelId == me
                val actions = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
                fun link(label: String, onTap: () -> Unit) = TextView(act).apply {
                    text = label; setTextColor(C.DIM); textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD
                    setPadding(0, act.dp(6), act.dp(18), act.dp(2)); setOnClickListener { onTap() }
                }
                if (canDelete) actions.addView(link("Delete") { confirmDelete(c) })
                if (!mine) actions.addView(link("Report") {
                    ReportDialog.show(act, "vcomment", v.id + "." + c.id, "", c.authorName, "[Comment] " + c.text.take(80), "", c.text)
                })
                if (actions.childCount > 0) col.addView(actions)
            }
            row.addView(col, LinearLayout.LayoutParams(0, WC, 1f))
            listCol.addView(row, LinearLayout.LayoutParams(MP, WC))
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
}
