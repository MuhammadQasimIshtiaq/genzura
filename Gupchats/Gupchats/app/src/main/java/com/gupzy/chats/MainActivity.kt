package com.gupzy.chats

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import org.json.JSONObject

/**
 * Gupchats = a thin Android shell around the Gupchats screen hosted at BuildConfig.GUPCHATS_URL.
 * The shell provides: the WebView, native Google sign-in (JS bridge "AndroidAuth"), the back button,
 * push notifications (JS bridge "AndroidPush"), the microphone (voice messages) and the photo picker.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var googleClient: GoogleSignInClient
    private val baseHost: String by lazy { Uri.parse(BuildConfig.GUPCHATS_URL).host ?: "" }

    @Volatile
    private var pageHost: String = ""

    /** open_uid from a tapped notification: the page opens that chat once it is ready */
    private var pendingOpenUid: String? = null

    // ---- photo picker (<input type=file>) ----
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
            fileCallback = null
        }

    // ---- microphone (voice messages) + camera (video calls) for getUserMedia inside the page ----
    private var pendingMediaRequest: PermissionRequest? = null
    private val mediaPermsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            val r = pendingMediaRequest
            pendingMediaRequest = null
            if (r != null) {
                val mic = r.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                val cam = r.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                val micOk = !mic || granted(Manifest.permission.RECORD_AUDIO)
                val camOk = !cam || granted(Manifest.permission.CAMERA)
                if (micOk && camOk) grantMedia(r, mic, cam) else r.deny()
            }
        }

    private fun grantMedia(r: PermissionRequest, mic: Boolean, cam: Boolean) {
        val l = ArrayList<String>()
        if (mic) l.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (cam) l.add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        r.grant(l.toTypedArray())
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var loadRetries = 0
    private var lastLoadFailed = false
    private var showingStub = false
    private var reusing = false
    private var pageOk = false
    @Volatile private var pendingDeclineAt = 0L
    @Volatile private var declineFromNotif = false
    @Volatile private var pendingAnswerAt = 0L
    /** true after "Answer" was tapped on the notification: once the call is connected the app goes back to the background */
    @Volatile private var answeredFromNotif = false

    // ---- notifications permission (Android 13+) ----
    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            fetchPushToken()
            runJs("window.__permChanged && window.__permChanged()")
        }

    /** very first launch with no internet and nothing saved yet: open the copy of the page that is inside the app (same web address, so login/storage stay the same) */
    private fun loadBundled(view: WebView, base: String): Boolean = try {
        val html = assets.open("offline/index.html").bufferedReader().use { it.readText() }
        view.loadDataWithBaseURL(base, html, "text/html", "utf-8", null); true
    } catch (e: Throwable) { false }

    private fun isOnline(): Boolean = try {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val c = cm.getNetworkCapabilities(cm.activeNetwork)
        c != null && c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (e: Exception) { true }

    /** No internet: open the page from the phone's saved copy so Gupchats still starts */
    private fun applyCacheMode() {
        try { webView.settings.cacheMode = if (isOnline()) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK } catch (_: Throwable) { }
    }

    private val signInLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            try {
                val account = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                    .getResult(ApiException::class.java)
                val token = account.idToken
                if (token.isNullOrEmpty()) {
                    failJs("error", "No ID token. Check web_client_id in strings.xml")
                } else {
                    runJs("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onToken(" + JSONObject.quote(token) + ")")
                }
            } catch (e: ApiException) {
                failJs(
                    if (e.statusCode == 12501) "cancelled" else "error",
                    "Google sign-in failed (code " + e.statusCode + ")"
                )
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(getString(R.string.web_client_id))
            .requestEmail()
            .build()
        googleClient = GoogleSignIn.getClient(this, gso)

        // A call was running when the app was swiped away: take the live WebView back (call keeps going)
        val held = heldWebView
        reusing = held != null
        heldWebView = null
        // opened by tapping Answer / the call page: no logo cover, go straight to the call screen
        val callLaunch = reusing || intent?.getBooleanExtra("answer_call", false) == true || intent?.getBooleanExtra("incoming_call", false) == true
        if (held != null) {
            webView = held
            (held.context as? android.content.MutableContextWrapper)?.baseContext = this
        } else {
            webView = WebView(android.content.MutableContextWrapper(this))
        }
        webView.setBackgroundColor(0xFF07050F.toInt())
        val root = android.widget.FrameLayout(this)
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        root.addView(webView, android.widget.FrameLayout.LayoutParams(-1, -1))
        if (!callLaunch) {
            // plain dark cover: the website's weave animation plays under it, the page calls bootDone() when it starts
            splashView = android.widget.ImageView(this).apply {
                setBackgroundColor(0xFF07050F.toInt())
                isClickable = true
            }
            splashBars(true)
            root.addView(splashView, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(root)
        splashView?.postDelayed({ hideSplash() }, 2600)   // never block the screen forever

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // needed for IndexedDB (encryption keys) + localStorage
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportZoom(false)
            mediaPlaybackRequiresUserGesture = false   // story videos play on open
        }
        // Xiaomi, Oppo, Realme, OnePlus, Vivo, Huawei, Samsung, Infinix... : calls need Autostart + battery + notification permission (guide shown max 3 times)
        OemHelper.promptLater(this)
        webView.addJavascriptInterface(Bridge(), "AndroidAuth")
        webView.addJavascriptInterface(PushBridge(), "AndroidPush")
        webView.addJavascriptInterface(CallBridge(), "AndroidCall")
        applyCacheMode()

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    fileLauncher.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val host = request.origin?.host ?: ""
                    val wantsMic = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    val wantsCam = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    val onlyMedia = request.resources.all {
                        it == PermissionRequest.RESOURCE_AUDIO_CAPTURE || it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                    }
                    // only our own page may use the microphone / camera (voice messages, voice + video calls)
                    if (host != baseHost || !(wantsMic || wantsCam) || !onlyMedia) { request.deny(); return@runOnUiThread }
                    val need = ArrayList<String>()
                    if (wantsMic && !granted(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO)
                    if (wantsCam && !granted(Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA)
                    if (need.isEmpty()) {
                        grantMedia(request, wantsMic, wantsCam)
                    } else {
                        pendingMediaRequest?.deny()
                        pendingMediaRequest = request
                        mediaPermsLauncher.launch(need.toTypedArray())
                    }
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                pageHost = Uri.parse(url ?: "").host ?: ""
                lastLoadFailed = false
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (showingStub) { showingStub = false; return }   // our own "Connecting…" page: keep waiting
                if (lastLoadFailed) return                          // a failed attempt: the retry is already scheduled
                loadRetries = 0; pageOk = true
                hideSplash()
                deliverOpen()
            }

            // Firebase scripts are bundled in the app (assets/offline) so the page can start even on the very first launch without internet
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                val u = request.url
                if (u.host == "www.gstatic.com" && (u.path ?: "").startsWith("/firebasejs/10.12.2/")) {
                    val name = u.lastPathSegment ?: return null
                    try {
                        return android.webkit.WebResourceResponse("application/javascript", "utf-8", 200, "OK",
                            mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=86400"), assets.open("offline/" + name))
                    } catch (_: Throwable) { return null }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == baseHost) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, u))
                } catch (e: Exception) {
                    // no app can open it
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                if (!isOnline() && view.settings.cacheMode != WebSettings.LOAD_CACHE_ELSE_NETWORK) {
                    applyCacheMode(); view.loadUrl(BuildConfig.GUPCHATS_URL); return
                }
                if (!isOnline() && loadBundled(view, BuildConfig.GUPCHATS_URL)) return
                lastLoadFailed = true; pageOk = false
                // Slow internet is NOT "no internet": retry quietly (showing "Connecting…") up to 6 times before giving up
                if (loadRetries < 6 && isOnline()) {
                    loadRetries++
                    showingStub = true
                    view.loadDataWithBaseURL(BuildConfig.GUPCHATS_URL, CONNECTING_HTML, "text/html", "utf-8", null)
                    mainHandler.postDelayed({ if (!pageOk) view.loadUrl(BuildConfig.GUPCHATS_URL) }, 1500L * loadRetries)
                } else {
                    hideSplash()
                    view.loadDataWithBaseURL(
                        BuildConfig.GUPCHATS_URL,
                        OFFLINE_HTML.replace("__URL__", BuildConfig.GUPCHATS_URL),
                        "text/html", "utf-8", null
                    )
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (CallService.active) { moveTaskToBack(true); return }
                webView.evaluateJavascript("(window.__gcBack && window.__gcBack()) ? '1' : '0'") { r ->
                    if (r != "\"1\"") moveTaskToBack(true)
                }
            }
        })

        pendingOpenUid = intent?.getStringExtra("open_uid")?.takeIf { it.isNotEmpty() }
        handleCallIntent(intent)
        pushTokenListener = { t -> runJs("window.__nativePushToken && window.__nativePushToken(" + JSONObject.quote(t) + ")") }

        if (reusing) {
            pageOk = true; pageHost = baseHost
            runJs("window.__gcVis && window.__gcVis(true)")
        } else if (savedInstanceState == null) {
            webView.loadUrl(BuildConfig.GUPCHATS_URL)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingOpenUid = intent.getStringExtra("open_uid")?.takeIf { it.isNotEmpty() }
        handleCallIntent(intent)
        deliverOpen()
    }

    override fun onResume() {
        super.onResume()
        FreezeGuard.refreshAsync(this)
        applyCacheMode()
        PushService.appInForeground = true
        if (!PushService.callRinging && !CallService.active) {
            try { NotificationManagerCompat.from(this).cancelAll() } catch (e: Exception) { }
        }
        runJs("window.__gcVis && window.__gcVis(true)")
        if (granted(Manifest.permission.POST_NOTIFICATIONS) || Build.VERSION.SDK_INT < 33) fetchPushToken()
    }

    override fun onPause() {
        PushService.appInForeground = false
        runJs("window.__gcVis && window.__gcVis(false)")   // online dot goes off when the app is in the background
        super.onPause()
    }

    private var splashView: android.widget.ImageView? = null

    // ---- splash bars: dark while the weave splash plays, then back to the normal colours ----
    private var barsSaved = false; private var oStatus = 0; private var oNav = 0; private var oLightS = false; private var oLightN = false
    private fun splashBars(on: Boolean) {
        try {
            val ic = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            if (on) {
                oStatus = window.statusBarColor; oNav = window.navigationBarColor
                oLightS = ic.isAppearanceLightStatusBars; oLightN = ic.isAppearanceLightNavigationBars; barsSaved = true
                window.statusBarColor = 0xFF07050F.toInt(); window.navigationBarColor = 0xFF07050F.toInt()
                ic.isAppearanceLightStatusBars = false; ic.isAppearanceLightNavigationBars = false
            } else if (barsSaved) {
                window.statusBarColor = oStatus; window.navigationBarColor = oNav
                ic.isAppearanceLightStatusBars = oLightS; ic.isAppearanceLightNavigationBars = oLightN
            }
        } catch (_: Throwable) {}
    }

    private fun hideSplash() {
        val s = splashView ?: return
        splashView = null
        splashBars(false)
        webView.setBackgroundColor(android.graphics.Color.WHITE)
        s.animate().alpha(0f).setDuration(220).withEndAction { (s.parent as? android.view.ViewGroup)?.removeView(s) }.start()
    }

    private fun granted(perm: String) =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun deliverOpen() {
        val uid = pendingOpenUid ?: return
        pendingOpenUid = null
        runJs("window.__gcOpen && window.__gcOpen(" + JSONObject.quote(uid) + ")")
    }

    /** Gets the FCM token (only works when app/google-services.json is present) and hands it to the page. */
    private fun fetchPushToken() {
        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token.addOnSuccessListener { t ->
                if (!t.isNullOrEmpty()) {
                    PushService.saveToken(this, t)
                    runJs("window.__nativePushToken && window.__nativePushToken(" + JSONObject.quote(t) + ")")
                }
            }
        } catch (e: Throwable) {
            android.util.Log.w("GCPush", "Firebase not configured (add app/google-services.json): " + e.message)
        }
    }

    override fun onDestroy() {
        pushTokenListener = null
        if (CallService.active && !isChangingConfigurations) {
            // app swiped from recents during a call: keep the page (and the call) alive in the foreground service's process
            try {
                (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                (webView.context as? android.content.MutableContextWrapper)?.baseContext = applicationContext
                webView.onResume(); webView.resumeTimers()
                heldWebView = webView
            } catch (e: Throwable) { try { webView.destroy() } catch (_: Throwable) { } }
        } else {
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun runJs(js: String) {
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun failJs(code: String, message: String) {
        runJs(
            "window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed(" +
                JSONObject.quote(code) + "," + JSONObject.quote(message) + ")"
        )
    }

    /** Only pages from our own host may use the native bridge. */
    private fun trusted(): Boolean = pageHost == baseHost

    inner class Bridge {
        /** The website calls this when its weave splash starts: fade the dark cover away. */
        @JavascriptInterface
        fun bootDone() { runOnUiThread { hideSplash() } }

        /** Opens the installed Gupmesh (offline WiFi/Bluetooth chat) app. false = not installed. */
        @JavascriptInterface
        fun openMeshApp(): Boolean {
            if (!trusted()) return false
            return try {
                val i = packageManager.getLaunchIntentForPackage("com.gupzy.mesh") ?: return false
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i); true
            } catch (e: Exception) { false }
        }

        @JavascriptInterface
        fun signIn() {
            if (!trusted()) return
            runOnUiThread {
                // sign out first so the account picker always shows
                googleClient.signOut().addOnCompleteListener {
                    signInLauncher.launch(googleClient.signInIntent)
                }
            }
        }

        @JavascriptInterface
        fun openExternal(url: String) {
            if (!trusted()) return
            val u = Uri.parse(url)
            if (u.scheme != "https" && u.scheme != "http") return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, u))
                } catch (e: Exception) {
                    // ignore
                }
            }
        }
    }

    /** JS bridge "AndroidPush": notification permission + FCM token for the page. */
    inner class PushBridge {
        /** The page can call AndroidPush.backgroundSetup() to open the Xiaomi settings guide. */
        @JavascriptInterface fun backgroundSetup() { if (!trusted()) return; runOnUiThread { OemHelper.showGuide(this@MainActivity, true) } }
        @JavascriptInterface fun isXiaomi(): Boolean = OemHelper.isXiaomi()
        @JavascriptInterface fun needsBackgroundSetup(): Boolean = OemHelper.needsSetup()
        @JavascriptInterface
        fun getToken(): String = if (trusted()) PushService.savedToken(this@MainActivity) else ""

        @JavascriptInterface
        fun request(kind: String) {
            if (!trusted()) return
            runOnUiThread {
                if (kind != "notif") return@runOnUiThread
                if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                    val sp = getSharedPreferences("push", MODE_PRIVATE)
                    val asked = sp.getBoolean("asked_notif", false)
                    // refused before and Android will not show the dialog again -> send the person to app settings
                    if (asked && !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)) {
                        openAppSettings()
                    } else {
                        sp.edit().putBoolean("asked_notif", true).apply()
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                } else {
                    fetchPushToken()
                }
            }
        }
    }

    /** true while the phone is locked (lock screen / swipe screen showing). */
    private fun isLocked(): Boolean = try {
        (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
    } catch (e: Exception) { false }

    /** Lets the app show over the lock screen ONLY for an incoming call. */
    @Suppress("DEPRECATION")
    private fun allowOverLock(on: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(on); setTurnScreenOn(on)
            } else {
                val f = android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                if (on) window.addFlags(f) else window.clearFlags(f)
            }
        } catch (e: Exception) { }
    }

    private fun handleCallIntent(i: Intent?) {
        if (i == null) return
        // full-screen incoming-call screen: only now the app may appear over the lock screen
        if (i.getBooleanExtra("incoming_call", false)) {
            i.removeExtra("incoming_call")
            allowOverLock(true)
            return
        }
        if (isLocked() && (i.getBooleanExtra("answer_call", false) || i.getBooleanExtra("decline_call", false))) allowOverLock(true)
        if (i.getBooleanExtra("answer_call", false)) {
            i.removeExtra("answer_call")
            PushService.cancelCallNotification(this)     // stops the ringing sound right away
            pendingAnswerAt = System.currentTimeMillis()
            answeredFromNotif = true
            mainHandler.postDelayed({ answeredFromNotif = false }, 15_000)
            runJs("window.__answerIncomingCall && window.__answerIncomingCall()")
            return
        }
        if (i.getBooleanExtra("end_call", false)) {
            i.removeExtra("end_call")
            runJs("window.__endCurrentCall && window.__endCurrentCall()")
            mainHandler.postDelayed({ CallService.stop(this); moveTaskToBack(true) }, 1500)
            return
        }
        if (!i.getBooleanExtra("decline_call", false)) return
        i.removeExtra("decline_call")
        PushService.cancelCallNotification(this)
        pendingDeclineAt = System.currentTimeMillis()
        declineFromNotif = true
        runJs("window.__declineIncomingCall && window.__declineIncomingCall()")
        // safety net: never leave the app stuck in front
        mainHandler.postDelayed({ if (declineFromNotif) { declineFromNotif = false; moveTaskToBack(true) } }, 10_000)
    }

    /** JS bridge "AndroidCall": native side of voice/video calls (ringing notification, background service, speaker, lock screen). */
    inner class CallBridge {
        private fun am() = getSystemService(AUDIO_SERVICE) as android.media.AudioManager

        @JavascriptInterface fun cancelCallNotification() { if (trusted()) PushService.cancelCallNotification(this@MainActivity) }

        @JavascriptInterface fun isNativeRinging(): Boolean = trusted() && PushService.callRinging

        @JavascriptInterface fun callStarted(video: Boolean, name: String) {
            if (!trusted()) return
            runOnUiThread {
                val micOk = granted(Manifest.permission.RECORD_AUDIO)
                if (micOk) CallService.start(this@MainActivity, video, name)
                else CallService.lastError = "microphone permission not granted to the app"
                answeredFromNotif = false   // stay on the call page after connecting (no auto-minimise)
            }
        }

        @JavascriptInterface fun callServiceStatus(): String =
            if (CallService.active) "ok" else "off: " + CallService.lastError

        @JavascriptInterface fun hasPendingAnswer(): Boolean = trusted() && System.currentTimeMillis() - pendingAnswerAt < 20_000

        @JavascriptInterface fun consumePendingAnswer(): Boolean {
            if (!trusted()) return false
            val fresh = System.currentTimeMillis() - pendingAnswerAt < 20_000
            pendingAnswerAt = 0
            return fresh
        }

        @JavascriptInterface fun consumePendingDecline(): Boolean {
            if (!trusted()) return false
            val fresh = System.currentTimeMillis() - pendingDeclineAt < 30_000
            pendingDeclineAt = 0
            return fresh
        }

        @JavascriptInterface fun isDeviceLocked(): Boolean = trusted() && isLocked()

        @JavascriptInterface fun callUiClosed() {
            if (!trusted()) return
            runOnUiThread {
                val wasLocked = isLocked()
                allowOverLock(false)
                if (wasLocked) moveTaskToBack(true)
            }
        }

        @JavascriptInterface fun declineDone() {
            if (!trusted()) return
            runOnUiThread { if (declineFromNotif) { declineFromNotif = false; moveTaskToBack(true) } }
        }

        @Suppress("DEPRECATION")
        @JavascriptInterface fun setSpeaker(on: Boolean): String {
            if (!trusted()) return "untrusted"
            return try {
                val am = am()
                am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                // the in-call volume is a separate stream and is often very low -> make sure it is audible
                try {
                    val mx = am.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL)
                    val cu = am.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL)
                    if (cu < (mx * 0.6).toInt()) am.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, (mx * 0.7).toInt().coerceAtLeast(1), 0)
                } catch (e: Exception) { }
                if (Build.VERSION.SDK_INT >= 31) {
                    val devs = am.availableCommunicationDevices
                    val pref = if (on) listOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                    else listOf(
                        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                        android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    )
                    var chosen: android.media.AudioDeviceInfo? = null
                    for (t in pref) { chosen = devs.firstOrNull { it.type == t }; if (chosen != null) break }
                    if (chosen != null) "ok:" + am.setCommunicationDevice(chosen) else "nodevice"
                } else {
                    am.isSpeakerphoneOn = on
                    "ok"
                }
            } catch (e: Exception) { "err:" + e.message }
        }

        @Suppress("DEPRECATION")
        @JavascriptInterface fun release() {
            if (!trusted()) return
            CallService.stop(this@MainActivity)
            try {
                val am = am()
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
                am.isSpeakerphoneOn = false
                am.mode = android.media.AudioManager.MODE_NORMAL
            } catch (e: Exception) { }
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            // ignore
        }
    }

    companion object {
        @Volatile
        var pushTokenListener: ((String) -> Unit)? = null

        /** the live WebView of a running call while no activity exists (app swiped from recents) */
        @Volatile var heldWebView: WebView? = null

        private const val CONNECTING_HTML =
            "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>" +
                "<body style='background:#07050f;color:#fff;font-family:sans-serif;text-align:center;padding:40vh 24px 0'>" +
                "<p style='font-size:16px;opacity:.85'>Connecting…</p></body></html>"

        private const val OFFLINE_HTML =
            "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>" +
                "<body style='font-family:sans-serif;text-align:center;padding:90px 24px;color:#050505'>" +
                "<h2 style='color:#0866ff'>gupchats</h2><p>No internet connection.</p>" +
                "<button onclick=\"location.replace('__URL__')\" " +
                "style='border:0;background:#0866ff;color:#fff;padding:12px 26px;border-radius:22px;font-size:16px'>Try again</button>" +
                "</body></html>"
    }
}
