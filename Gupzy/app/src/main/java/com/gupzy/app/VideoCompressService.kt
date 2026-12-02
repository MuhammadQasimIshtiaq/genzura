package com.gupzy.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.WebView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Shared state between the web page (through the AndroidCompress bridge in MainActivity) and VideoCompressService.
 * The page hands over a video it picked (name + size), the service compresses it with the phone's hardware encoder
 * and the page then downloads the result from https://<site>/__/gz-native/<id>.mp4 (served by MainActivity.shouldInterceptRequest).
 */
object VideoCompressHub {
    class Job(val id: String, val uri: Uri, val w: Int, val h: Int, val videoBps: Int)

    /** "displayName|size" -> content Uri, filled every time the file picker returns */
    val picked = ConcurrentHashMap<String, Uri>()
    val queue = ConcurrentLinkedQueue<Job>()
    val results = ConcurrentHashMap<String, File>()
    val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile var busy = false
    @Volatile var webView: WeakReference<WebView>? = null

    fun rememberPicked(ctx: Context, uris: Array<Uri>?) {
        if (uris == null) return
        if (picked.size > 60) picked.clear()
        for (u in uris) {
            try {
                ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getString(0) ?: ""
                        val s = if (c.isNull(1)) -1L else c.getLong(1)
                        if (n.isNotEmpty() && s > 0) picked["$n|$s"] = u
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    fun emit(id: String, type: String, value: String) {
        val wv = webView?.get() ?: return
        val js = "window.gzNativeEvt&&window.gzNativeEvt(${JSONObject.quote(id)},${JSONObject.quote(type)},${JSONObject.quote(value)})"
        wv.post { try { wv.evaluateJavascript(js, null) } catch (_: Throwable) {} }
    }

    fun release(id: String) {
        results.remove(id)?.let { try { it.delete() } catch (_: Throwable) {} }
    }
}

/**
 * Foreground service that compresses videos one after another (hardware H.264/AAC through Media3 Transformer).
 * Because it is a foreground service (notification "Compressing video"), Android keeps the app process alive
 * when the user presses Home / locks the screen, so compression and the page's upload keep running.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class VideoCompressService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var transformer: Transformer? = null
    private var current: VideoCompressHub.Job? = null
    private var outFile: File? = null
    private var lastPct = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val n = buildNotif("Preparing video…", 0, true)
        try {
            if (Build.VERSION.SDK_INT >= 29) ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTIF_ID, n)
        } catch (e: Throwable) {
            Log.w(TAG, "cannot start foreground: ${e.message}")
            failQueued("Could not start background compression")
            stopSelf()
            return START_NOT_STICKY
        }
        VideoCompressHub.busy = true
        cleanOld()
        next()
        return START_NOT_STICKY
    }

    private fun next() {
        if (current != null) return
        val job = VideoCompressHub.queue.poll()
        if (job == null) { finish(); return }
        if (VideoCompressHub.cancelled.remove(job.id)) { next(); return }
        run(job)
    }

    private fun run(job: VideoCompressHub.Job) {
        current = job; lastPct = -1
        try {
            val dir = File(cacheDir, "gz_native"); dir.mkdirs()
            val f = File(dir, job.id + ".mp4"); if (f.exists()) f.delete()
            outFile = f
            val enc = DefaultEncoderFactory.Builder(this)
                .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(job.videoBps).build())
                .build()
            val t = Transformer.Builder(this)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(enc)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) { done(job, f) }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        fail(job, exportException.message ?: "compression failed")
                    }
                })
                .build()
            transformer = t
            val effects = Effects(emptyList(), listOf(Presentation.createForWidthAndHeight(job.w, job.h, Presentation.LAYOUT_SCALE_TO_FIT)))
            val item = EditedMediaItem.Builder(MediaItem.fromUri(job.uri)).setEffects(effects).build()
            t.start(item, f.absolutePath)
            main.postDelayed(poll, 500)
        } catch (e: Throwable) {
            fail(job, e.message ?: "compression failed")
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            val t = transformer ?: return
            val j = current ?: return
            if (VideoCompressHub.cancelled.remove(j.id)) { try { t.cancel() } catch (_: Throwable) {}; fail(j, "cancelled"); return }
            val h = ProgressHolder()
            if (t.getProgress(h) == Transformer.PROGRESS_STATE_AVAILABLE && h.progress != lastPct) {
                lastPct = h.progress
                VideoCompressHub.emit(j.id, "progress", lastPct.toString())
                try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif("Compressing video… $lastPct%", lastPct, false)) } catch (_: Throwable) {}
            }
            main.postDelayed(this, 500)
        }
    }

    private fun done(job: VideoCompressHub.Job, f: File) {
        main.removeCallbacks(poll)
        VideoCompressHub.results[job.id] = f
        VideoCompressHub.emit(job.id, "done", f.length().toString())
        transformer = null; current = null
        next()
    }

    private fun fail(job: VideoCompressHub.Job, msg: String) {
        main.removeCallbacks(poll)
        try { outFile?.delete() } catch (_: Throwable) {}
        VideoCompressHub.emit(job.id, "error", msg)
        transformer = null; current = null
        next()
    }

    private fun failQueued(msg: String) {
        while (true) { val j = VideoCompressHub.queue.poll() ?: break; VideoCompressHub.emit(j.id, "error", msg) }
        VideoCompressHub.busy = false
    }

    private fun finish() {
        VideoCompressHub.busy = false
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(poll)
        try { transformer?.cancel() } catch (_: Throwable) {}
        current?.let { VideoCompressHub.emit(it.id, "error", "stopped") }
        failQueued("stopped")
        VideoCompressHub.busy = false
        super.onDestroy()
    }

    /** outputs nobody picked up (page closed) are removed after 12 hours */
    private fun cleanOld() {
        try {
            File(cacheDir, "gz_native").listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 12 * 3600_000L) it.delete() }
        } catch (_: Throwable) {}
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                val ch = NotificationChannel(CHANNEL, "Video compression", NotificationManager.IMPORTANCE_LOW)
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotif(text: String, pct: Int, indeterminate: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_genzura)
            .setContentTitle("Gupzy")
            .setContentText(text)
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "GzCompress"
        private const val CHANNEL = "gz_compress"
        private const val NOTIF_ID = 7421
    }
}
