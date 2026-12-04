package com.gupzy.app.nativeui

import android.content.Context
import android.content.Intent
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query

data class VideoItem(
    val id: String,
    val title: String,
    val desc: String,
    val channelId: String,
    val channelName: String,
    val channelLogo: String,
    val thumb: String,
    val videoUrl: String,
    val views: Long,
    val durSec: Long,
    val createdMs: Long,
    val kind: String,
    val status: String,
    val likes: Long = 0L,
    val comments: Long = 0L
) {
    fun putInto(i: Intent): Intent = i.apply {
        putExtra("v_id", id); putExtra("v_title", title); putExtra("v_desc", desc)
        putExtra("v_cid", channelId); putExtra("v_cname", channelName); putExtra("v_clogo", channelLogo)
        putExtra("v_thumb", thumb); putExtra("v_url", videoUrl); putExtra("v_views", views)
        putExtra("v_dur", durSec); putExtra("v_created", createdMs); putExtra("v_kind", kind); putExtra("v_status", status)
    }

    companion object {
        fun from(i: Intent): VideoItem? {
            val id = i.getStringExtra("v_id") ?: return null
            val url = i.getStringExtra("v_url") ?: return null
            return VideoItem(
                id, i.getStringExtra("v_title") ?: "", i.getStringExtra("v_desc") ?: "",
                i.getStringExtra("v_cid") ?: "", i.getStringExtra("v_cname") ?: "", i.getStringExtra("v_clogo") ?: "",
                i.getStringExtra("v_thumb") ?: "", url, i.getLongExtra("v_views", 0), i.getLongExtra("v_dur", 0),
                i.getLongExtra("v_created", 0), i.getStringExtra("v_kind") ?: "long", i.getStringExtra("v_status") ?: ""
            )
        }
    }
}

data class ChannelInfo(val uid: String, val name: String, val logo: String, val subs: Long, val about: String)

/** Reads the SAME Firestore data the website uses (collections `videos` and `channels`). Read-only in Phase 1. */
object Repo {
    private fun db() = FirebaseFirestore.getInstance()

    /** Same visibility rule as the website: pending / rejected / suspended videos are never shown to other people. */
    private fun toVideo(d: DocumentSnapshot, includePending: Boolean): VideoItem? {
        val status = d.getString("status") ?: ""
        val hidden = status == "pending" || status == "rejected" || status == "suspended"
        if (hidden && !(includePending && status == "pending")) return null
        val url = d.getString("videoURL") ?: ""
        if (url.isEmpty() && status != "pending") return null
        return VideoItem(
            id = d.id,
            title = d.getString("title") ?: "",
            desc = d.getString("desc") ?: "",
            channelId = d.getString("channelId") ?: "",
            channelName = d.getString("channelName") ?: "",
            channelLogo = d.getString("channelLogo") ?: "",
            thumb = d.getString("thumbURL") ?: "",
            videoUrl = url,
            views = (d.get("views") as? Number)?.toLong() ?: 0L,
            durSec = (d.get("dur") as? Number)?.toLong() ?: 0L,
            createdMs = d.getTimestamp("createdAt")?.toDate()?.time ?: 0L,
            kind = d.getString("kind") ?: "long",
            status = status,
            likes = (d.get("likesCount") as? Number)?.toLong() ?: 0L,
            comments = (d.get("commentsCount") as? Number)?.toLong() ?: 0L
        )
    }

    /** Home feed: long videos (same query as the website). Falls back to an unordered query if the index is missing. */
    fun loadLongFeed(onOk: (List<VideoItem>) -> Unit, onErr: (String) -> Unit) {
        val col = db().collection("videos")
        col.whereEqualTo("kind", "long").orderBy("createdAt", Query.Direction.DESCENDING).limit(60).get()
            .addOnSuccessListener { s -> onOk(s.documents.mapNotNull { toVideo(it, false) }) }
            .addOnFailureListener {
                col.whereEqualTo("kind", "long").limit(200).get()
                    .addOnSuccessListener { s -> onOk(s.documents.mapNotNull { toVideo(it, false) }.sortedByDescending { it.createdMs }) }
                    .addOnFailureListener { e -> onErr(e.message ?: "error") }
            }
    }

    /** Reels feed: short videos (same query as the website), shuffled so every reel appears once per round. */
    fun loadShortFeed(onOk: (List<VideoItem>) -> Unit, onErr: (String) -> Unit) {
        val col = db().collection("videos")
        fun done(l: List<VideoItem>) = onOk(l.shuffled())
        col.whereEqualTo("kind", "short").orderBy("createdAt", Query.Direction.DESCENDING).limit(80).get()
            .addOnSuccessListener { s -> done(s.documents.mapNotNull { toVideo(it, false) }) }
            .addOnFailureListener {
                col.whereEqualTo("kind", "short").limit(120).get()
                    .addOnSuccessListener { s -> done(s.documents.mapNotNull { toVideo(it, false) }) }
                    .addOnFailureListener { e -> onErr(e.message ?: "error") }
            }
    }

    /** Did I like this video? (doc likes/{uid}_{videoId}, same as the website) */
    fun isLiked(videoId: String, cb: (Boolean) -> Unit) {
        val uid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return cb(false)
        db().collection("likes").document("${uid}_$videoId").get()
            .addOnSuccessListener { cb(it.exists()) }
            .addOnFailureListener { cb(false) }
    }

    /** Like / unlike with the same transaction the website uses (like doc + likesCount +-1). cb(true) = saved. */
    fun setLike(videoId: String, want: Boolean, cb: (Boolean) -> Unit) {
        val uid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return cb(false)
        val videoRef = db().collection("videos").document(videoId)
        val likeRef = db().collection("likes").document("${uid}_$videoId")
        db().runTransaction { tx ->
            val exists = tx.get(likeRef).exists()
            if (want && !exists) {
                tx.set(likeRef, hashMapOf("uid" to uid, "videoId" to videoId, "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
                tx.update(videoRef, "likesCount", com.google.firebase.firestore.FieldValue.increment(1))
            } else if (!want && exists) {
                tx.delete(likeRef)
                tx.update(videoRef, "likesCount", com.google.firebase.firestore.FieldValue.increment(-1))
            }
            null
        }.addOnSuccessListener { cb(true) }.addOnFailureListener { cb(false) }
    }

    /** Counts a view through the same Worker as the website (country + VPN check happen there). Silent on failure. */
    fun registerView(videoId: String) {
        val user = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser ?: return
        val off = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        user.getIdToken(false).addOnSuccessListener { res ->
            val token = res.token ?: return@addOnSuccessListener
            Thread {
                try {
                    val body = org.json.JSONObject().put("videoId", videoId).put("source", "app").put("vpn", false).put("off", off)
                    val c = java.net.URL("https://arain-api.muhammadqasimishtiaq0604.workers.dev/view").openConnection() as java.net.HttpURLConnection
                    c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10_000; c.readTimeout = 10_000
                    c.setRequestProperty("Content-Type", "application/json")
                    c.setRequestProperty("Authorization", "Bearer $token")
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                    c.responseCode; c.disconnect()
                } catch (_: Exception) { }
            }.start()
        }
    }

    // ---------------------------------------------------------------- follow (collection subscriptions, doc {me}_{channelId})
    fun isFollowing(channelId: String, cb: (Boolean) -> Unit) {
        val uid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return cb(false)
        db().collection("subscriptions").document("${uid}_$channelId").get()
            .addOnSuccessListener { cb(it.exists()) }
            .addOnFailureListener { cb(false) }
    }

    /** Same transaction as the website's toggleSubscribe (subscription doc + channel subscriberCount +-1). cb(newState or null on error). */
    fun toggleFollow(channelId: String, channelName: String, channelLogo: String, cb: (Boolean?) -> Unit) {
        val uid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return cb(null)
        if (channelId.isEmpty() || channelId == uid) return cb(null)
        val ref = db().collection("subscriptions").document("${uid}_$channelId")
        val chRef = db().collection("channels").document(channelId)
        db().runTransaction { tx ->
            if (tx.get(ref).exists()) {
                tx.delete(ref)
                tx.update(chRef, "subscriberCount", com.google.firebase.firestore.FieldValue.increment(-1))
                false
            } else {
                tx.set(ref, hashMapOf(
                    "subscriberId" to uid, "channelId" to channelId, "channelName" to channelName,
                    "channelLogo" to channelLogo, "joinedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
                tx.update(chRef, "subscriberCount", com.google.firebase.firestore.FieldValue.increment(1))
                true
            }
        }.addOnSuccessListener { cb(it) }.addOnFailureListener { cb(null) }
    }

    // ---------------------------------------------------------------- comments (videos/{id}/comments, same fields as the website)
    data class Comment(val id: String, val authorId: String, val authorName: String, val authorLogo: String,
                       val text: String, val createdMs: Long, val creatorHeart: Boolean)

    /** Live comments of one video (oldest first). Call remove() on the returned registration when the sheet closes. */
    fun listenComments(videoId: String, onData: (List<Comment>) -> Unit): com.google.firebase.firestore.ListenerRegistration =
        db().collection("videos").document(videoId).collection("comments").limit(300)
            .addSnapshotListener { s, _ ->
                if (s == null) return@addSnapshotListener
                onData(s.documents.map { d ->
                    Comment(d.id, d.getString("authorId") ?: "", d.getString("authorName") ?: "", d.getString("authorLogo") ?: "",
                        d.getString("text") ?: "", d.getTimestamp("createdAt")?.toDate()?.time ?: 0L, d.getBoolean("creatorHeart") == true)
                }.sortedBy { it.createdMs })
            }

    /** Posts a comment as my channel and bumps commentsCount, like the website. cb(true) = saved. */
    fun postComment(videoId: String, text: String, cb: (Boolean) -> Unit) {
        val uid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return cb(false)
        loadChannel(uid) { ch ->
            val data = hashMapOf<String, Any?>(
                "text" to text, "authorId" to uid,
                "authorName" to (ch?.name ?: "Gupzy user"),
                "authorLogo" to (ch?.logo?.takeIf { it.isNotEmpty() }),
                "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp())
            val vref = db().collection("videos").document(videoId)
            vref.collection("comments").add(data)
                .addOnSuccessListener {
                    vref.update("commentsCount", com.google.firebase.firestore.FieldValue.increment(1))
                    cb(true)
                }
                .addOnFailureListener { cb(false) }
        }
    }

    // ---------------------------------------------------------------- activity (collection notifications, same fields as the website)
    data class Notif(val id: String, val type: String, val fromUid: String, val fromName: String, val fromLogo: String,
                     val text: String, val thumb: String, val videoId: String, val postId: String,
                     val read: Boolean, val createdMs: Long)

    /** Live activity list of the signed-in user (newest first, max 100) - same query as the website. */
    fun listenNotifs(onData: (List<Notif>) -> Unit): com.google.firebase.firestore.ListenerRegistration? {
        val uid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return null
        return db().collection("notifications").whereEqualTo("toUid", uid).limit(100)
            .addSnapshotListener { s, _ ->
                if (s == null) return@addSnapshotListener
                onData(s.documents.map { d ->
                    Notif(d.id, d.getString("type") ?: "", d.getString("fromUid") ?: "", d.getString("fromName") ?: "Someone",
                        d.getString("fromLogo") ?: "", d.getString("text") ?: "", d.getString("thumb") ?: "",
                        d.getString("videoId") ?: "", d.getString("postId") ?: "",
                        d.getBoolean("read") == true, d.getTimestamp("createdAt")?.toDate()?.time ?: 0L)
                }.sortedByDescending { it.createdMs })
            }
    }

    fun markNotifsRead(ids: List<String>) {
        if (ids.isEmpty()) return
        val b = db().batch()
        ids.take(400).forEach { b.update(db().collection("notifications").document(it), "read", true) }
        b.commit()
    }

    /** Which channels I follow (docs subscriptions where subscriberId == me). */
    fun loadMyFollowing(cb: (Set<String>) -> Unit) {
        val uid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return cb(emptySet())
        db().collection("subscriptions").whereEqualTo("subscriberId", uid).get()
            .addOnSuccessListener { s -> cb(s.documents.mapNotNull { it.getString("channelId") }.toSet()) }
            .addOnFailureListener { cb(emptySet()) }
    }

    /** Tells the other person (same doc id and fields as the website's notify()). Silent on failure. */
    fun notify(toUid: String, type: String, extra: Map<String, Any?> = emptyMap(), cb: () -> Unit = {}) {
        val me = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return
        if (toUid.isEmpty() || toUid == me) return
        loadChannel(me) { ch ->
            val data = hashMapOf<String, Any?>(
                "toUid" to toUid, "fromUid" to me, "fromName" to (ch?.name ?: "Someone"),
                "fromLogo" to (ch?.logo?.takeIf { it.isNotEmpty() }), "type" to type, "read" to false,
                "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp())
            data.putAll(extra)
            val id = "${type}_${me}_${extra["videoId"] ?: extra["postId"] ?: toUid}"
            db().collection("notifications").document(id).set(data).addOnCompleteListener { cb() }
        }
    }

    fun loadVideo(id: String, cb: (VideoItem?) -> Unit) {
        db().collection("videos").document(id).get()
            .addOnSuccessListener { d -> cb(if (d.exists()) toVideo(d, false) else null) }
            .addOnFailureListener { cb(null) }
    }

    // ---------------------------------------------------------------- delete comment / report (same docs and fields as the website)
    /** Deletes one video comment (allowed for its author or the video owner by the Firestore rules) and lowers commentsCount. */
    fun deleteComment(videoId: String, commentId: String, cb: (Boolean) -> Unit) {
        val vref = db().collection("videos").document(videoId)
        vref.collection("comments").document(commentId).delete()
            .addOnSuccessListener {
                vref.update("commentsCount", com.google.firebase.firestore.FieldValue.increment(-1))
                cb(true)
            }
            .addOnFailureListener { cb(false) }
    }

    /**
     * Same report doc as the website's gzReport(): reports/{target}_{me}.
     * type = reel | video | vcomment, id = video id (or "videoId.commentId" for a comment).
     * cb: "ok" | "dup" | "fail"
     */
    fun report(type: String, id: String, ownerUid: String, name: String, title: String, thumb: String,
               text: String, reason: String, details: String, cb: (String) -> Unit) {
        val me = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return cb("fail")
        val isVid = type == "reel" || type == "video"
        val rid = ((if (isVid) id else "$type-$id").replace(Regex("[^A-Za-z0-9_\\-:.]"), "")).take(140) + "_" + me
        val ref = db().collection("reports").document(rid)
        ref.get().addOnSuccessListener { ex ->
            if (ex.exists()) { cb("dup"); return@addOnSuccessListener }
            loadChannel(me) { ch ->
                val what = when (type) { "vcomment" -> "comment"; else -> type }
                val d = hashMapOf<String, Any?>(
                    "videoId" to (if (isVid) id else "$type:$id"),
                    "videoTitle" to (title.ifEmpty { "[$what] $name" }).take(120),
                    "videoThumb" to (if (thumb.startsWith("https://")) thumb.take(500) else ""),
                    "channelId" to ownerUid, "channelName" to name.take(60),
                    "reporterId" to me, "reporterName" to (ch?.name ?: "Someone").take(60),
                    "reason" to reason, "details" to details.take(200),
                    "targetType" to type, "targetId" to id, "status" to "pending",
                    "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp())
                if (type == "vcomment") { d["reportedText"] = text.take(300); d["chatId"] = "" }
                ref.set(d).addOnSuccessListener { cb("ok") }.addOnFailureListener { cb("fail") }
            }
        }.addOnFailureListener { cb("fail") }
    }

    fun loadChannel(uid: String, cb: (ChannelInfo?) -> Unit) {
        db().collection("channels").document(uid).get()
            .addOnSuccessListener { d ->
                if (!d.exists()) { cb(null); return@addOnSuccessListener }
                cb(ChannelInfo(uid, d.getString("name") ?: "", d.getString("logoURL") ?: "",
                    (d.get("subscriberCount") as? Number)?.toLong() ?: 0L,
                    d.getString("description") ?: d.getString("about") ?: ""))
            }
            .addOnFailureListener { cb(null) }
    }

    /** Videos of one channel, newest first. [isMe] also returns your own videos that are still under review. */
    fun loadChannelVideos(uid: String, isMe: Boolean, onOk: (List<VideoItem>) -> Unit, onErr: (String) -> Unit) {
        db().collection("videos").whereEqualTo("channelId", uid).limit(150).get()
            .addOnSuccessListener { s ->
                onOk(s.documents.mapNotNull { toVideo(it, isMe) }.filter { it.kind != "short" }.sortedByDescending { it.createdMs })
            }
            .addOnFailureListener { e -> onErr(e.message ?: "error") }
    }
}

/** Small native<->web session helper. The WebView has its OWN Firebase login, so the Google token is handed over once. */
object Session {
    private const val P = "gz_native_session"
    fun saveToken(c: Context, t: String) {
        c.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putString("gid", t).putLong("gat", System.currentTimeMillis()).apply()
    }
    /** Google ID token, only while it is still valid (about 1 hour). */
    fun freshToken(c: Context): String? {
        val p = c.getSharedPreferences(P, Context.MODE_PRIVATE)
        val t = p.getString("gid", null) ?: return null
        return if (System.currentTimeMillis() - p.getLong("gat", 0) < 50 * 60_000L) t else null
    }
    fun clearToken(c: Context) { c.getSharedPreferences(P, Context.MODE_PRIVATE).edit().remove("gid").remove("gat").apply() }
    fun markWebSignOut(c: Context) { c.getSharedPreferences(P, Context.MODE_PRIVATE).edit().putBoolean("web_signout", true).apply() }
    fun consumeWebSignOut(c: Context): Boolean {
        val p = c.getSharedPreferences(P, Context.MODE_PRIVATE)
        val v = p.getBoolean("web_signout", false)
        if (v) p.edit().remove("web_signout").apply()
        return v
    }
}
