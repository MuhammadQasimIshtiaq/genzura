package com.gupzy.app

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

/** Receives FCM data messages sent by the Netlify `push` function and shows a real Android notification. */
class PushService : FirebaseMessagingService() {

    companion object {
        const val RING_ACK_URL = "https://arain-api.muhammadqasimishtiaq0604.workers.dev/ring-ack"   // Cloudflare worker (same one as push)
        const val CH_MESSAGES = "at_messages_v2"   // new id: channel sound cannot be changed once created
        const val CH_CALLS = "at_calls_v3"   // new id: old channel settings (sound/importance) cannot be changed once created
        @Volatile var callRinging = false     // true while the incoming-call notification is ringing (looping)
        @Volatile var appInForeground = false

        fun ensureChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH_MESSAGES) == null) {
                nm.createNotificationChannel(NotificationChannel(CH_MESSAGES, "Messages & activity", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Messages, likes, comments, follows, tags"
                    enableVibration(true)
                    setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                })
            }
            for (old in listOf("at_calls", "at_calls_v2", "at_messages")) { try { nm.deleteNotificationChannel(old) } catch (e: Exception) { } }
            if (nm.getNotificationChannel(CH_CALLS) == null) {
                val ring = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                nm.createNotificationChannel(NotificationChannel(CH_CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Voice and video calls"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 600, 400, 600, 400, 600)
                    setSound(ring, AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                })
            }
        }

        /** Stops the ringing call notification (its channel ringtone loops until the notification is gone). */
        fun cancelCallNotification(ctx: Context) {
            callRinging = false
            try { NotificationManagerCompat.from(ctx).cancel("n_call", 1) } catch (e: Exception) { }
        }

        /** true while the Gupchats app is installed on this phone (checked live every time, so uninstalling Gupchats brings Gupzy chat notifications back by itself) */
        fun chatsAppInstalled(ctx: Context): Boolean = try {
            ctx.packageManager.getPackageInfo("com.gupzy.chats", 0); true
        } catch (e: Exception) { false }

        fun saveToken(ctx: Context, token: String) {
            ctx.getSharedPreferences("push", Context.MODE_PRIVATE).edit().putString("token", token).apply()
        }
        fun savedToken(ctx: Context): String =
            ctx.getSharedPreferences("push", Context.MODE_PRIVATE).getString("token", "") ?: ""
    }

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

    override fun onNewToken(token: String) {
        saveToken(this, token)
        // tell the page (if it is open) so it can store the token for the logged-in user
        MainActivity.pushTokenListener?.invoke(token)
    }

    override fun onMessageReceived(msg: RemoteMessage) {
        val d = msg.data
        // FREEZE SWITCH: while the admin has frozen the app, no notification and no call ring is shown at all
        if (FreezeGuard.blocked(this)) {
            try { NotificationManagerCompat.from(this).cancelAll() } catch (e: Throwable) { }
            callRinging = false
            return
        }
        // the name saved in THIS phone's contacts wins over the profile name (calls & messages only); synced by the page into gz_local_names
        val localName = (d["fromUid"] ?: "").takeIf { it.isNotEmpty() }
            ?.let { getSharedPreferences("gz_local_names", MODE_PRIVATE).getString(it, null) }
        val title = localName?.takeIf { it.isNotBlank() } ?: d["title"] ?: msg.notification?.title ?: "Gupzy"
        val body = d["body"] ?: msg.notification?.body ?: ""
        val tag = d["tag"] ?: "n_misc"
        val isCall = tag == "n_call"
        // Gupchats is installed -> chat messages are shown by the Gupchats app only (no double notification). Calls and other Gupzy alerts stay here.
        if (tag.startsWith("c_") && chatsAppInstalled(this)) return
        // the open app already shows messages/calls itself (and rings from the page)
        if (appInForeground) return

        // tell the server "this phone is online and the call reached it" -> caller sees Ringing (works even when the app is closed)
        if (isCall) ackRinging((d["callId"] ?: "").filter { it.isLetterOrDigit() })   // token-based, works even without callId

        ensureChannels(this)
        // Activity-type alerts (like / comment / follow / reel / mention / tag / reply) open the NATIVE Activity tab;
        // calls, chats, anonymous inbox and Gupzy Time stay in the web app.
        val nativeTags = setOf("n_like", "n_comment", "n_follow", "n_reelLike", "n_reelComment", "n_mention", "n_tag", "n_reply", "n_commentLike")
        val open = if (tag in nativeTags)
            Intent(this, com.gupzy.app.nativeui.NativeMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("open_tab", 2)
            }
        else Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(this, tag.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))

        val b = NotificationCompat.Builder(this, if (isCall) CH_CALLS else CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_genzura)
            .setColor(0xFF7B3FF2.toInt())
            .setLargeIcon(android.graphics.BitmapFactory.decodeResource(resources, R.drawable.notif_large))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(if (isCall) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_MESSAGE)
        if (isCall) {
            // Decline opens the app for a moment so the page can mark the call "declined" in Firestore, then it goes back to background.
            // Decline = background broadcast: declines the call, opens NOTHING (like WhatsApp)
            val decline = PendingIntent.getBroadcast(this, 7, Intent(this, CallActionReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
            // Answer answers the call straight away (page accepts it), instead of just opening the app to a second "Accept" screen.
            val answerIntent = Intent(this, MainActivity::class.java).apply {
                putExtra("answer_call", true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION
            }
            val answer = PendingIntent.getActivity(this, 8, answerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
            val fsiIntent = Intent(this, IncomingCallActivity::class.java).apply {
                putExtra("title", title); putExtra("body", body)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val fsi = PendingIntent.getActivity(this, 9, fsiIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
            val caller = androidx.core.app.Person.Builder().setName(title).setImportant(true).build()
            b.setContentIntent(fsi)
                .setFullScreenIntent(fsi, true)
                .setTimeoutAfter(45_000)
                .setOngoing(true)
                .setOnlyAlertOnce(false)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer))
        }
        try {
            val n = b.build()
            if (isCall) {
                // FLAG_INSISTENT = the ringtone + vibration LOOP until the notification is answered/declined/removed (otherwise it plays only once)
                n.flags = n.flags or android.app.Notification.FLAG_INSISTENT
                callRinging = true
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ callRinging = false }, 46_000)
            }
            NotificationManagerCompat.from(this).notify(tag, 1, n)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted
        }
    }
}
