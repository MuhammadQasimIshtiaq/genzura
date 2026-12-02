package com.gupzy.chats

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Decline button (notification + call page): declines the call in the background. NO app / page is opened (like WhatsApp). */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PushService.cancelCallNotification(context)
        val token = PushService.savedToken(context)
        val pending = goAsync()
        Thread {
            try {
                val c = java.net.URL(PushService.RING_ACK_URL).openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 6000; c.readTimeout = 6000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write("{\"token\":\"$token\",\"decline\":true}".toByteArray()) }
                c.responseCode
                c.disconnect()
            } catch (e: Exception) { }
            try { pending.finish() } catch (e: Exception) { }
        }.start()
    }
}
