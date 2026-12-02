package com.gupzy.chats

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Receives FCM data messages sent by the Gupzy push server (kind "gcmessage") and shows a normal Android notification.
 * The text is generic ("sent you a message") on purpose: messages are end-to-end encrypted, the server never sees them.
 */
class PushService : FirebaseMessagingService() {

    companion object {
        const val CH_MESSAGES = "gc_messages"
        const val CH_CALLS = "gc_calls"
        const val RING_ACK_URL = "https://arain-api.muhammadqasimishtiaq0604.workers.dev/ring-ack"
        @Volatile var appInForeground = false
        @Volatile var callRinging = false     // true while the incoming-call notification is ringing (looping)

        fun ensureCallChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH_CALLS) == null) {
                nm.createNotificationChannel(NotificationChannel(CH_CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Voice and video calls"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 600, 400, 600, 400, 600)
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                    )
                })
            }
        }

        /** Stops the ringing call notification (its channel ringtone loops until the notification is gone). */
        fun cancelCallNotification(ctx: Context) {
            callRinging = false
            try { NotificationManagerCompat.from(ctx).cancel("n_call", 1) } catch (e: Exception) { }
        }

        fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH_MESSAGES) == null) {
                nm.createNotificationChannel(NotificationChannel(CH_MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "New Gupchats messages"
                    enableVibration(true)
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                    )
                })
            }
        }

        fun saveToken(ctx: Context, token: String) {
            ctx.getSharedPreferences("push", Context.MODE_PRIVATE).edit().putString("token", token).apply()
        }

        fun savedToken(ctx: Context): String =
            ctx.getSharedPreferences("push", Context.MODE_PRIVATE).getString("token", "") ?: ""
    }

    override fun onNewToken(token: String) {
        saveToken(this, token)
        MainActivity.pushTokenListener?.invoke(token)   // tell the page (if open) so it stores the token for the signed-in user
    }

    /** Tells the server "this phone got the call" so the caller sees Ringing (works even when the app is closed). */
    private fun ackRinging(callId: String) {
        val token = savedToken(this)
        if (callId.length < 10 && token.length < 20) return
        Thread {
            try {
                val c = java.net.URL(RING_ACK_URL).openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 6000; c.readTimeout = 6000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write("{\"callId\":\"$callId\",\"token\":\"$token\"}".toByteArray()) }
                c.responseCode
                c.disconnect()
            } catch (e: Exception) { }
        }.start()
    }

    private fun showIncomingCall(d: Map<String, String>) {
        // the open app already rings by itself (page listener)
        if (appInForeground) return
        ackRinging((d["callId"] ?: "").filter { it.isLetterOrDigit() })
        val title = d["title"] ?: "Gupchats"
        val body = d["body"] ?: "is calling you"
        ensureCallChannel(this)
        val fl = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        val imm = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 20, Intent(this, IncomingCallActivity::class.java).apply { putExtra("title", title); putExtra("body", body); this.flags = fl }, imm)
        val decline = PendingIntent.getBroadcast(this, 21, Intent(this, CallActionReceiver::class.java), imm)   // background decline, opens nothing
        val answer = PendingIntent.getActivity(this, 22, Intent(this, MainActivity::class.java).apply { putExtra("answer_call", true); this.flags = fl or Intent.FLAG_ACTIVITY_NO_ANIMATION }, imm)
        val fsi = PendingIntent.getActivity(this, 23, Intent(this, IncomingCallActivity::class.java).apply { putExtra("title", title); putExtra("body", body); this.flags = fl }, imm)
        val caller = androidx.core.app.Person.Builder().setName(title).setImportant(true).build()
        val b = NotificationCompat.Builder(this, CH_CALLS)
            .setSmallIcon(R.drawable.ic_stat_gc)
            .setColor(0xFF0866FF.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(fsi, true)
            .setTimeoutAfter(45_000)
            .setOngoing(true)
            .setOnlyAlertOnce(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer))
        try {
            val n = b.build()
            // FLAG_INSISTENT = ringtone + vibration LOOP until the notification is answered / declined / removed
            n.flags = n.flags or android.app.Notification.FLAG_INSISTENT
            callRinging = true
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ callRinging = false }, 46_000)
            NotificationManagerCompat.from(this).notify("n_call", 1, n)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted
        }
    }

    override fun onMessageReceived(msg: RemoteMessage) {
        val d = msg.data
        // FREEZE SWITCH: while the admin has frozen the app, no notification and no call ring is shown at all
        if (FreezeGuard.blocked(this)) {
            try { NotificationManagerCompat.from(this).cancelAll() } catch (e: Throwable) { }
            callRinging = false
            return
        }
        // incoming call (kind "call"): ring like a phone call
        if ((d["tag"] ?: "") == "n_call") { showIncomingCall(d); return }
        // Gupchats shows Gupchats pushes AND chat messages sent from Gupzy (tag "c_<chatId>"): when Gupchats is installed, Gupzy stays silent for chats.
        // Other Gupzy alerts (likes, follows, calls...) are never shown here.
        if ((d["app"] ?: "gc") != "gc" && !(d["tag"] ?: "").startsWith("c_")) return
        // the open app already shows new messages live
        if (appInForeground) return

        val title = d["title"] ?: "Gupchats"
        val body = d["body"] ?: "sent you a message"
        val tag = d["tag"] ?: "gc_misc"
        val fromUid = d["fromUid"] ?: ""
        // group chat: the push carries the group id ("gid") -> tapping it opens that group, not a 1-to-1 chat with the sender
        val gid = (d["gid"] ?: "").filter { it.isLetterOrDigit() || it == '-' }
        val openId = if (gid.isNotEmpty()) "g:" + gid else fromUid

        ensureChannel(this)
        val open = Intent(this, MainActivity::class.java).apply {
            putExtra("open_uid", openId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            this, tag.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_gc)
            .setColor(0xFF0866FF.toInt())
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(tag, 1, n)   // one notification per chat (a new message replaces the old one)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted
        }
    }
}
