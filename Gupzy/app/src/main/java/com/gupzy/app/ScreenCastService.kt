package com.gupzy.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * Bridge between the foreground service and MainActivity (which forwards to the website's JavaScript).
 * Signaling (Firestore) stays in the website; this service only owns the screen capture + WebRTC peers.
 */
object ScreenCastHub {
    interface Listener {
        fun onStarted()
        fun onFailed(msg: String)
        fun onStopped()
        fun onAnswer(uid: String, sdp: String)
        fun onCandidate(uid: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String)
    }

    @Volatile var listener: Listener? = null
    @Volatile var service: ScreenCastService? = null
    @Volatile var projectionData: Intent? = null
    /** TURN/STUN list from the website (JSON array of {urls, username, credential}), set via AndroidLive.setIceServers */
    @Volatile var iceJson: String? = null
}

class ScreenCastService : Service() {

    companion object {
        const val ACTION_STOP = "com.gupzy.app.STOP_SCREENCAST"
        private const val CHANNEL_ID = "screencast"
        private const val NOTIF_ID = 4242
        private const val TAG = "ATScreenCast"
        private const val FPS = 30
        private const val MAX_LONG_SIDE = 1280
    }

    private val handler = Handler(Looper.getMainLooper())

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null

    private val peers = HashMap<String, PeerConnection>()
    private val remoteReady = HashSet<String>()
    private val pendingCandidates = HashMap<String, MutableList<IceCandidate>>()

    private var wakeLock: PowerManager.WakeLock? = null
    private var stopping = false
    private var started = false
    private var lastW = 0
    private var lastH = 0
    private var displayListener: DisplayManager.DisplayListener? = null

    private val rtcConfig: PeerConnection.RTCConfiguration by lazy {
        val list = ArrayList<PeerConnection.IceServer>()
        list.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        list.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer())
        try {
            val arr = org.json.JSONArray(ScreenCastHub.iceJson ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val urls = ArrayList<String>()
                val u = o.opt("urls")
                if (u is org.json.JSONArray) { for (j in 0 until u.length()) urls.add(u.getString(j)) }
                else if (u is String) urls.add(u)
                if (urls.isEmpty()) continue
                val b = PeerConnection.IceServer.builder(urls)
                if (o.has("username")) b.setUsername(o.getString("username"))
                if (o.has("credential")) b.setPassword(o.getString("credential"))
                list.add(b.createIceServer())
            }
            Log.d("ATScreenCast", "ICE servers: ${list.size} (TURN from website: ${ScreenCastHub.iceJson != null})")
        } catch (e: Exception) { Log.e("ATScreenCast", "bad ICE json: ${e.message}") }
        PeerConnection.RTCConfiguration(list).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ScreenCastHub.service = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ScreenCastHub.listener?.onStopped()
            shutdown()
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        started = true

        val micGranted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

        // Must be foreground (with the mediaProjection type) BEFORE the projection is created — Android 10+/14 rule.
        try {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (micGranted && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (e: Exception) {
            fail("Could not start screen cast service: ${e.message}")
            return START_NOT_STICKY
        }

        val data = ScreenCastHub.projectionData
        if (data == null) {
            fail("Screen capture permission missing")
            return START_NOT_STICKY
        }

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "araintube:screencast").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (e: Throwable) { Log.e(TAG, "wakelock failed: ${e.message}") }

        try {
            startCapture(data, micGranted)
            started = true
            ScreenCastHub.listener?.onStarted()
        } catch (e: Throwable) {
            Log.e(TAG, "startCapture failed", e)
            fail("Screen capture failed: ${e.message}")
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ capture

    private fun captureSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val dmgr = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dmgr.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        val w0 = dm.widthPixels
        val h0 = dm.heightPixels
        val scale = minOf(1f, MAX_LONG_SIDE.toFloat() / maxOf(w0, h0).toFloat())
        val w = ((w0 * scale).toInt() / 2) * 2
        val h = ((h0 * scale).toInt() / 2) * 2
        return Pair(w, h)
    }

    private fun startCapture(projectionIntent: Intent, withMic: Boolean) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
        )
        val egl = EglBase.create()
        eglBase = egl
        val f = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        factory = f

        val src = f.createVideoSource(true) // true = screencast
        videoSource = src
        val th = SurfaceTextureHelper.create("ScreenCaptureThread", egl.eglBaseContext)
        helper = th

        val cap = ScreenCapturerAndroid(projectionIntent, object : MediaProjection.Callback() {
            override fun onStop() {
                // user stopped sharing from the system UI
                if (!stopping) handler.post { ScreenCastHub.listener?.onStopped(); shutdown() }
            }
        })
        capturer = cap
        cap.initialize(th, applicationContext, src.capturerObserver)
        val (w, h) = captureSize()
        lastW = w; lastH = h
        cap.startCapture(w, h, FPS)

        videoTrack = f.createVideoTrack("arain_screen_v", src)
        if (withMic) {
            val asrc = f.createAudioSource(MediaConstraints())
            audioSource = asrc
            audioTrack = f.createAudioTrack("arain_screen_a", asrc)
        }

        // phone rotated (e.g. a landscape game) -> resize the capture so the picture isn't letterboxed
        val dmgr = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val l = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY || stopping) return
                val (nw, nh) = captureSize()
                if (nw != lastW || nh != lastH) {
                    lastW = nw; lastH = nh
                    try { capturer?.changeCaptureFormat(nw, nh, FPS) } catch (e: Throwable) { Log.e(TAG, "resize failed", e) }
                }
            }
        }
        displayListener = l
        dmgr.registerDisplayListener(l, handler)
    }

    // ------------------------------------------------------------------ viewers (called from the JS bridge)

    fun onViewerOffer(uid: String, sdp: String) {
        handler.post {
            val f = factory ?: return@post
            val vt = videoTrack ?: return@post
            peers.remove(uid)?.close()
            remoteReady.remove(uid)
            pendingCandidates.remove(uid)

            val pc = f.createPeerConnection(rtcConfig, PcObserver(uid))
            if (pc == null) { Log.e(TAG, "createPeerConnection returned null"); return@post }
            peers[uid] = pc
            pc.addTrack(vt, listOf("arain_screen"))
            audioTrack?.let { pc.addTrack(it, listOf("arain_screen")) }

            pc.setRemoteDescription(object : SimpleSdp() {
                override fun onSetSuccess() {
                    handler.post {
                        remoteReady.add(uid)
                        pendingCandidates.remove(uid)?.forEach { pc.addIceCandidate(it) }
                    }
                    pc.createAnswer(object : SimpleSdp() {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) return
                            pc.setLocalDescription(object : SimpleSdp() {
                                override fun onSetSuccess() {
                                    ScreenCastHub.listener?.onAnswer(uid, desc.description)
                                }
                                override fun onSetFailure(p0: String?) { Log.e(TAG, "setLocal failed: $p0") }
                            }, desc)
                        }
                        override fun onCreateFailure(p0: String?) { Log.e(TAG, "createAnswer failed: $p0") }
                    }, MediaConstraints())
                }
                override fun onSetFailure(p0: String?) { Log.e(TAG, "setRemote failed: $p0") }
            }, SessionDescription(SessionDescription.Type.OFFER, sdp))
        }
    }

    fun onViewerCandidate(uid: String, json: String) {
        handler.post {
            try {
                val o = JSONObject(json)
                val c = IceCandidate(o.optString("sdpMid", "0"), o.optInt("sdpMLineIndex", 0), o.getString("candidate"))
                val pc = peers[uid] ?: return@post
                if (remoteReady.contains(uid)) pc.addIceCandidate(c)
                else pendingCandidates.getOrPut(uid) { ArrayList() }.add(c)
            } catch (e: Exception) {
                Log.e(TAG, "bad candidate: ${e.message}")
            }
        }
    }

    fun onViewerLeft(uid: String) {
        handler.post {
            peers.remove(uid)?.close()
            remoteReady.remove(uid)
            pendingCandidates.remove(uid)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    fun stopFromApp() { handler.post { shutdown() } }

    private fun fail(msg: String) {
        Log.e(TAG, msg)
        ScreenCastHub.listener?.onFailed(msg)
        shutdown()
    }

    private fun shutdown() {
        if (stopping) return
        stopping = true
        try {
            displayListener?.let { (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it) }
        } catch (e: Throwable) {}
        peers.values.forEach { try { it.close() } catch (e: Throwable) {} }
        peers.clear(); remoteReady.clear(); pendingCandidates.clear()
        try { capturer?.stopCapture() } catch (e: Throwable) {}
        try { capturer?.dispose() } catch (e: Throwable) {}
        try { helper?.dispose() } catch (e: Throwable) {}
        try { videoTrack?.dispose() } catch (e: Throwable) {}
        try { videoSource?.dispose() } catch (e: Throwable) {}
        try { audioTrack?.dispose() } catch (e: Throwable) {}
        try { audioSource?.dispose() } catch (e: Throwable) {}
        try { factory?.dispose() } catch (e: Throwable) {}
        try { eglBase?.release() } catch (e: Throwable) {}
        capturer = null; helper = null; videoTrack = null; videoSource = null
        audioTrack = null; audioSource = null; factory = null; eglBase = null
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (e: Throwable) {}
        wakeLock = null
        ScreenCastHub.projectionData = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!stopping) shutdown()
        if (ScreenCastHub.service === this) ScreenCastHub.service = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Screen cast", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, immutable or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ScreenCastService::class.java).setAction(ACTION_STOP),
            immutable or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_genzura)
            .setContentTitle("Gupzy is live")
            .setContentText("Your screen is being shared. Tap Stop to end the live.")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    // ------------------------------------------------------------------ helpers

    private open class SimpleSdp : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    private inner class PcObserver(private val uid: String) : PeerConnection.Observer {
        override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {
            Log.d(TAG, "viewer $uid ice: $p0")
        }
        override fun onIceConnectionReceivingChange(p0: Boolean) {}
        override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidate(c: IceCandidate?) {
            if (c != null) ScreenCastHub.listener?.onCandidate(uid, c.sdpMid, c.sdpMLineIndex, c.sdp)
        }
        override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
        override fun onAddStream(p0: MediaStream?) {}
        override fun onRemoveStream(p0: MediaStream?) {}
        override fun onDataChannel(p0: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
    }
}
