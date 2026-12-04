package com.gupzy.app.nativeui

import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.auth.FirebaseAuth

/** "Report this reel / video / comment" - same reasons and same `reports` document as the website. */
object ReportDialog {
    private val REASONS = arrayOf(
        "Spam or scam", "Nudity or sexual content", "Violence or dangerous content", "Harassment or bullying",
        "Hate speech", "Copyright or stolen content", "Child safety (under 18)", "Fake account or impersonation", "Something else"
    )

    /** type = reel | video | vcomment. For a comment id = "videoId.commentId" and [text] is the comment text. */
    fun show(act: AppCompatActivity, type: String, id: String, ownerUid: String, name: String,
             title: String = "", thumb: String = "", text: String = "") {
        val me = FirebaseAuth.getInstance().currentUser?.uid
        if (me == null) { Toast.makeText(act, "Please sign in first", Toast.LENGTH_SHORT).show(); return }
        if (ownerUid.isNotEmpty() && ownerUid == me) { Toast.makeText(act, "You can't report your own content", Toast.LENGTH_SHORT).show(); return }
        val what = if (type == "vcomment") "comment" else type
        var picked = 0
        val details = EditText(act).apply { hint = "Add details (optional)"; maxLines = 3; filters = arrayOf(android.text.InputFilter.LengthFilter(200)) }
        val box = LinearLayout(act).apply { setPadding(act.dp(20), act.dp(4), act.dp(20), 0); addView(details, LinearLayout.LayoutParams(MP, WC)) }
        val d = AlertDialog.Builder(act)
            .setTitle("Report this $what")
            .setSingleChoiceItems(REASONS, 0) { _, which -> picked = which }
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Send report", null)
            .create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { b ->
                b.isEnabled = false
                Repo.report(type, id, ownerUid, name, title, thumb, text, REASONS[picked], details.text.toString().trim()) { r ->
                    when (r) {
                        "ok" -> Toast.makeText(act, "Reported. Thank you, our team will review it", Toast.LENGTH_LONG).show()
                        "dup" -> Toast.makeText(act, "You already reported this", Toast.LENGTH_SHORT).show()
                        else -> { Toast.makeText(act, "Could not send report. Try again.", Toast.LENGTH_SHORT).show(); b.isEnabled = true; return@report }
                    }
                    d.dismiss()
                }
            }
        }
        d.show()
    }
}
