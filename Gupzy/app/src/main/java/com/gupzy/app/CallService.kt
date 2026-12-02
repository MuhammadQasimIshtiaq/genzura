package com.gupzy.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps a voice/video call alive while the app is in the background (like WhatsApp).
 * Without a foreground service Android silences the microphone / freezes the app as soon as the user leaves it.
 * = foreground service (microphone [+ camera]) + CPU wake lock + "Ongoing call" notification (tap = back to call, End call button).
 * Started by the page (AndroidCall.callStarted) when a call starts/is answered, stopped when the call ends (AndroidCall.release).
 */
class CallService : Service() {

    companion object {
        private const val TAG = "CallService"
        private const val CHANNEL_ID = "at_call_ongoing"
        private const val NOTIF_ID = 4201
        private const val EXTRA_VIDEO = "video"
        private const val EXTRA_NAME = "name"

        /** true while a call is running in the foreground service (used for Back = minimise instead of closing the app) */
        @Volatile var active = false
        /** why the background-call service is not running (shown to the user by the page for diagnosis) */
        @Volatile var lastError = "not started"

        fun start(ctx: Context, video: Boolean, name: String) {
            val i = Intent(ctx, CallService::class.java).putExtra(EXTRA_VIDEO, video).putExtra(EXTRA_NAME, name)
            try { ContextCompat.startForegroundService(ctx, i) } catch (e: Throwable) { Log.w(TAG, "start failed: " + e.message) }
        }

        fun stop(ctx: Context) {
            active = false
            try { ctx.stopService(Intent(ctx, CallService::class.java)) } catch (e: Throwable) { }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val video = intent?.getBooleanExtra(EXTRA_VIDEO, false) ?: false
        val name = intent?.getStringExtra(EXTRA_NAME).orEmpty()
        val camGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        try {
            val n = buildNotification(video, name)
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (video && camGranted) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                ServiceCompat.startForeground(this, NOTIF_ID, n, type)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "startForeground failed: " + e.message)
            lastError = "startForeground: " + (e.message ?: e.javaClass.simpleName)
            active = false
            stopSelf()
            return START_NOT_STICKY
        }
        active = true
        lastError = ""
        acquireWakeLock()
        acquireWifiLock()
        return START_NOT_STICKY
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "araintube:call").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)   // safety timeout: 6 h
            }
        } catch (e: Throwable) { }
    }

    /** Keeps Wi-Fi awake while the screen is off / app in background, otherwise many phones drop the call's connection. */
    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        try {
            if (wifiLock?.isHeld == true) return
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "araintube:call").apply { setReferenceCounted(false); acquire() }
        } catch (e: Throwable) { }
    }

    override fun onDestroy() {
        active = false
        // call over while the app was swiped away: free the kept WebView
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try { MainActivity.heldWebView?.destroy() } catch (e: Throwable) { }
            MainActivity.heldWebView = null
        }
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (e: Throwable) { }
        wifiLock = null
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (e: Throwable) { }
        wakeLock = null
        super.onDestroy()
    }

    private fun buildNotification(video: Boolean, name: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Ongoing call", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while a call is running"
                setSound(null, null)
                enableVibration(false)
            })
        }
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(this, 11,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }, immutable or PendingIntent.FLAG_UPDATE_CURRENT)
        val end = PendingIntent.getActivity(this, 12,
            Intent(this, MainActivity::class.java).apply {
                putExtra("end_call", true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }, immutable or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_genzura)
            .setColor(0xFFEC2B8E.toInt())
            .setContentTitle(if (name.isNotBlank()) name else "Gupzy call")
            .setContentText(if (video) "Ongoing video call - tap to return" else "Ongoing voice call - tap to return")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis())
            .setContentIntent(open)
            .addAction(0, "End call", end)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
