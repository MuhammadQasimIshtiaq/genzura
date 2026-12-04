package com.gupzy.app

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.pm.ApplicationInfo
import android.content.Context
import android.os.Bundle
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import android.view.LayoutInflater
import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import org.json.JSONObject
import android.os.Build
import android.content.Intent
import android.webkit.PermissionRequest
import androidx.core.content.ContextCompat
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.launch
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.VideoController
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.gms.ads.AdLoader
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.VideoOptions
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdOptions
import com.google.android.gms.ads.nativead.NativeAdView

class MainActivity : AppCompatActivity() {

    companion object {
        /** set while the activity exists; PushService calls it when FCM issues a new token */
        @Volatile var pushTokenListener: ((String) -> Unit)? = null
        /** the live WebView of a running call while no activity exists (app swiped from recents) */
        @Volatile var heldWebView: WebView? = null
    }
    private var reusing = false

    // ---- REQUIRED: put your real AdMob "Native advanced" ad unit ID here ----
    // Native advanced ad unit (new AdMob account, publisher 7406732684304613)
    private val AD_UNIT_ID = "ca-app-pub-7406732684304613/8248251526"

    // Google's official TEST native ad unit — always fills. Debug builds (Android Studio "Run") use this
    // so you can confirm the whole pipeline works. Release/signed APK uses the real AD_UNIT_ID above.
    private val TEST_AD_UNIT_ID = "ca-app-pub-3940256099942544/2247696110"
    private val USE_TEST_ADS_IN_DEBUG = true
    private val isDebugBuild: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val adUnitId: String
        get() = if (USE_TEST_ADS_IN_DEBUG && isDebugBuild) TEST_AD_UNIT_ID else AD_UNIT_ID
    private val TAG = "ATAds" // Logcat filter: tag:ATAds
    // TEMPORARY while finding out why real ads do not fill: shows the AdMob error code once per app launch in release builds too.
    // Set to false once ads show properly.
    private val SHOW_AD_ERRORS = true
    private var adErrorShown = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pageLoadRetries = 0
    private var lastRequestedUrl: String? = null   // the link we were asked to open (e.g. ?v=VIDEO_ID) — retries must reopen THIS, not the home page
    private val wantedSlots = HashSet<String>()      // slots the web page still wants an ad for
    private val retryCount = HashMap<String, Int>()
    private class SlotRect(val x: Int, val y: Int, val w: Int, val h: Int, val visible: Boolean, val clipTop: Int, val clipBottom: Int)
    private val lastRects = HashMap<String, SlotRect>() // last position JS reported, applied when the ad finishes loading

    // ---- File picker for <input type="file"> (Create Reel, thumbnail, logo/banner) ----
    // A WebView does nothing for file inputs unless the app implements onShowFileChooser.
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            VideoCompressHub.rememberPicked(applicationContext, uris)   // lets the page ask for native background compression of this video
            filePathCallback?.onReceiveValue(uris)
            filePathCallback = null
        }

    // ---- Camera / microphone for Go Live (getUserMedia) ----
    // Needs BOTH the Android runtime permission and the WebView's onPermissionRequest to be granted.
    private var pendingWebPermission: PermissionRequest? = null
    private val mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val req = pendingWebPermission
            pendingWebPermission = null
            if (req != null) {
                val allowed = req.resources.filter { res ->
                    when (res) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> results[Manifest.permission.CAMERA] == true
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> results[Manifest.permission.RECORD_AUDIO] == true
                        else -> false
                    }
                }.toTypedArray()
                if (allowed.isNotEmpty()) req.grant(allowed) else {
                    Toast.makeText(this, "Camera/microphone permission is needed to go live. Enable it in Settings > Apps > Gupzy > Permissions.", Toast.LENGTH_LONG).show()
                    req.deny()
                }
            }
        }

    // ---- Screen Cast (native capture + WebRTC in ScreenCastService; signaling stays in the website) ----
    private val screenCastProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                ScreenCastHub.projectionData = data
                try {
                    ContextCompat.startForegroundService(this, Intent(this, ScreenCastService::class.java))
                } catch (e: Exception) {
                    jsCall("window.__nativeLive && window.__nativeLive.onFailed(${JSONObject.quote("Could not start service: " + e.message)})")
                }
            } else {
                jsCall("window.__nativeLive && window.__nativeLive.onFailed('Screen capture permission was not given')")
            }
        }
    private val screenCastPrePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            // mic / notification are optional — continue even if the user said no
            launchProjectionDialog()
        }

    private fun granted(perm: String) =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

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

    /** No internet: open the page from the phone's saved copy so Gupzy still starts */
    private fun applyCacheMode() {
        try { webView.settings.cacheMode = if (isOnline()) android.webkit.WebSettings.LOAD_DEFAULT else android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK } catch (_: Throwable) { }
    }

    @Volatile private var pageHost: String = ""
    private val baseHost: String by lazy { Uri.parse(getString(R.string.site_url)).host ?: "" }
    private fun trusted(): Boolean = pageHost == baseHost

    private fun beginScreenCast() {
        val need = ArrayList<String>()
        if (!granted(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isEmpty()) launchProjectionDialog() else screenCastPrePermLauncher.launch(need.toTypedArray())
    }

    private fun launchProjectionDialog() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Android 14+: the dialog defaults to "share ONE app" — the capture then goes blank as soon as the user
        // opens their game. Force "entire screen" so the game is actually captured.
        val intent = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        screenCastProjectionLauncher.launch(intent)
    }

    // ---- Hand-off from the native screens (NativeMainActivity): open a web tab, sync the login, sync log out ----
    private var handoffJs: String? = null

    private fun buildHandoff(i: Intent?): String? {
        if (i == null) return null
        val tab = i.getStringExtra("native_tab")?.takeIf { Regex("^[A-Za-z]{1,24}$").matches(it) }
        val gid = i.getStringExtra("native_gid")
        val signOut = com.gupzy.app.nativeui.Session.consumeWebSignOut(this)
        i.removeExtra("native_tab"); i.removeExtra("native_gid")
        if (tab == null && gid == null && !signOut) return null
        val sb = StringBuilder("(function(){")
        if (gid != null || signOut) {
            sb.append("function si(a){try{a.signInWithCredential(firebase.auth.GoogleAuthProvider.credential(")
                .append(JSONObject.quote(gid ?: "")).append(")).catch(function(){})}catch(e){}}")
            sb.append("function au(n){try{if(window.firebase&&firebase.apps&&firebase.apps.length){var a=firebase.auth();var un=a.onAuthStateChanged(function(u){if(un)un();")
            if (signOut) sb.append("if(u){a.signOut().then(function(){").append(if (gid != null) "si(a)" else "").append("})}else{").append(if (gid != null) "si(a)" else "").append("}")
            else sb.append("if(!u){si(a)}")
            sb.append("});return}}catch(e){}if(n>0)setTimeout(function(){au(n-1)},400)}au(40);")
        }
        if (tab != null) {
            sb.append("function go(n){try{if(window.goTab&&document.querySelector('.nav-btn[data-view=\"").append(tab)
                .append("\"]')){goTab('").append(tab).append("');return}}catch(e){}if(n>0)setTimeout(function(){go(n-1)},300)}go(40);")
        }
        sb.append("})();")
        return sb.toString()
    }

    private fun jsCall(code: String) {
        runOnUiThread { if (::webView.isInitialized) webView.evaluateJavascript(code, null) }
    }

    // ---- Permissions + push, exposed to the website as window.AndroidPush ----
    private val bridgePermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            jsCall("window.__permChanged && window.__permChanged()")
            fetchPushToken()
        }
    private val firstLaunchPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            fetchPushToken()
            jsCall("window.__permChanged && window.__permChanged()")
            // contacts answered together with the other permissions -> the page syncs by itself (no manual sync)
            jsCall("window.__contactsPerm && window.__contactsPerm(${if (granted(Manifest.permission.READ_CONTACTS)) "true" else "false"})")
        }

    private fun permState(perm: String): String =
        if (granted(perm)) "granted"
        else if (getSharedPreferences("push", MODE_PRIVATE).getBoolean("asked_$perm", false)) "denied" else "prompt"

    private fun notifState(): String {
        if (Build.VERSION.SDK_INT >= 33) return permState(Manifest.permission.POST_NOTIFICATIONS)
        return if (androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()) "granted" else "denied"
    }

    private fun markAsked(perms: Collection<String>) {
        val e = getSharedPreferences("push", MODE_PRIVATE).edit()
        perms.forEach { e.putBoolean("asked_$it", true) }
        e.apply()
    }

    /** Gets the FCM token (if Firebase is configured) and hands it to the page. */
    private fun fetchPushToken() {
        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token.addOnSuccessListener { t ->
                if (!t.isNullOrEmpty()) {
                    PushService.saveToken(this, t)
                    jsCall("window.__nativePushToken && window.__nativePushToken(${JSONObject.quote(t)})")
                }
            }
        } catch (e: Throwable) {
            Log.w("ATPush", "Firebase not configured (add app/google-services.json): ${e.message}")
        }
    }

    // ---- Near Me: website calls navigator.geolocation; WebView needs the Android permission AND this callback ----
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: android.webkit.GeolocationPermissions.Callback? = null
    private val geoPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val ok = results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_FINE_LOCATION] == true
            pendingGeoCallback?.invoke(pendingGeoOrigin, ok, false)
            pendingGeoCallback = null; pendingGeoOrigin = null
            if (!ok) Toast.makeText(this, "Location permission is needed for Near Me. Enable it in Settings > Apps > Gupzy > Permissions.", Toast.LENGTH_LONG).show()
        }

    // ---- Contacts (website calls window.AndroidContacts): only SHA-256 hashes of numbers leave the phone ----
    private val contactsPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            jsCall("window.__contactsPerm && window.__contactsPerm(${if (ok) "true" else "false"})")
        }

    // ---- No-internet SIM call from inside Gupzy: one tap places the call (CALL_PHONE); without the permission it falls back to the dialer ----
    private var pendingSimNumber: String? = null
    private val callPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            val n = pendingSimNumber; pendingSimNumber = null
            if (n != null) placeSimCall(n, ok)
        }
    private fun placeSimCall(number: String, allowed: Boolean) {
        try {
            startActivity(Intent(if (allowed) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Log.w("GzSimCall", "call failed: ${e.message}") }
    }

    /** Native background video compression (Media3 hardware encoder in a foreground service). Used by gz-ffmpeg.js. */
    inner class CompressBridge {
        @JavascriptInterface fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 24
        /** returns false when this video was not picked through the app's file picker (the page then uses FFmpeg.wasm instead) */
        @JavascriptInterface fun start(id: String, name: String, size: Long, w: Int, h: Int, videoBps: Int): Boolean {
            val uri = VideoCompressHub.picked["$name|$size"] ?: return false
            if (w < 2 || h < 2 || videoBps < 100_000) return false
            VideoCompressHub.queue.add(VideoCompressHub.Job(id, uri, w - (w % 2), h - (h % 2), videoBps))
            VideoCompressHub.busy = true
            runOnUiThread {
                try { androidx.core.content.ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, VideoCompressService::class.java)) }
                catch (e: Throwable) { Log.w(TAG, "compress service: ${e.message}"); VideoCompressHub.emit(id, "error", "service") }
            }
            return true
        }
        @JavascriptInterface fun cancel(id: String) { VideoCompressHub.cancelled.add(id) }
        @JavascriptInterface fun release(id: String) { VideoCompressHub.release(id) }
    }

    inner class ContactsBridge {
        @JavascriptInterface fun hasPermission(): Boolean = granted(Manifest.permission.READ_CONTACTS)

        // ---- phone-book names: stay on this phone, used only to label chats / calls / notifications ----
        private fun simRegion(): String {
            val tm = getSystemService(TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            return (tm?.simCountryIso?.takeIf { it.isNotBlank() } ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
                ?: java.util.Locale.getDefault().country).uppercase()
        }
        private fun toE164(raw: String, region: String): String? {
            var n: String? = android.telephony.PhoneNumberUtils.formatNumberToE164(raw, region)
            if (n == null) {
                val d = raw.filter { it.isDigit() }
                if (raw.trim().startsWith("+") && d.length in 8..15) n = "+$d"
            }
            return n
        }
        private fun sha256Hex(s: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        /** JSON object { sha256(number or "mailto:e-mail") -> display name saved in the phone book }. Same hashes as getHashes(); never uploaded. */
        @JavascriptInterface fun getNameMap(): String {
            val out = JSONObject()
            if (!granted(Manifest.permission.READ_CONTACTS)) return out.toString()
            val region = simRegion()
            try {
                val ph = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                contentResolver.query(ph, arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME), null, null, null)?.use { c ->
                    var rows = 0
                    while (c.moveToNext() && rows++ < 20000) {
                        val raw = c.getString(0) ?: continue
                        val name = c.getString(1)?.trim().orEmpty(); if (name.isEmpty()) continue
                        val n = toE164(raw, region) ?: continue
                        val h = sha256Hex(n); if (!out.has(h)) out.put(h, name)
                    }
                }
                val em = android.provider.ContactsContract.CommonDataKinds.Email.CONTENT_URI
                contentResolver.query(em, arrayOf(android.provider.ContactsContract.CommonDataKinds.Email.ADDRESS,
                    android.provider.ContactsContract.CommonDataKinds.Email.DISPLAY_NAME), null, null, null)?.use { c ->
                    var rows = 0
                    while (c.moveToNext() && rows++ < 20000) {
                        val m = (c.getString(0) ?: continue).trim().lowercase(); if (!m.contains("@")) continue
                        val name = c.getString(1)?.trim().orEmpty(); if (name.isEmpty()) continue
                        val h = sha256Hex("mailto:$m"); if (!out.has(h)) out.put(h, name)
                    }
                }
            } catch (e: Throwable) { Log.w("ATContacts", "name map failed: ${e.message}") }
            return out.toString()
        }

        /** The page hands over { gupzyUserId -> phone-book name } so push notifications / incoming-call alerts can show the saved name even when the app is closed. */
        @JavascriptInterface fun saveNames(json: String) {
            try {
                val o = JSONObject(json)
                val ed = getSharedPreferences("gz_local_names", MODE_PRIVATE).edit().clear()
                val keys = o.keys()
                while (keys.hasNext()) { val k = keys.next(); ed.putString(k, o.optString(k)) }
                ed.apply()
            } catch (e: Throwable) { Log.w("GzNames", "save failed: ${e.message}") }
        }

        /** Shows the Android permission dialog; the page is told the result via window.__contactsPerm(bool). */
        @JavascriptInterface fun requestPermission() {
            runOnUiThread {
                if (granted(Manifest.permission.READ_CONTACTS)) jsCall("window.__contactsPerm && window.__contactsPerm(true)")
                else contactsPermLauncher.launch(Manifest.permission.READ_CONTACTS)
            }
        }

        /** JSON array of SHA-256(E.164 number) for every phone number in the address book (names are NOT part of this list and never leave the phone). */
        @JavascriptInterface fun getHashes(): String {
            val out = org.json.JSONArray()
            if (!granted(Manifest.permission.READ_CONTACTS)) return out.toString()
            val tm = getSystemService(TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            val region = (tm?.simCountryIso?.takeIf { it.isNotBlank() } ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
                ?: java.util.Locale.getDefault().country).uppercase()
            val seen = HashSet<String>()
            try {
                contentResolver.query(
                    android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null
                )?.use { c ->
                    while (c.moveToNext() && seen.size < 5000) {
                        val raw = c.getString(0) ?: continue
                        var n: String? = android.telephony.PhoneNumberUtils.formatNumberToE164(raw, region)
                        if (n == null) {
                            val d = raw.filter { it.isDigit() }
                            if (raw.trim().startsWith("+") && d.length in 8..15) n = "+$d"
                        }
                        if (n == null || !seen.add(n)) continue
                        val h = java.security.MessageDigest.getInstance("SHA-256").digest(n.toByteArray())
                        out.put(h.joinToString("") { "%02x".format(it) })
                    }
                }
                // e-mails saved in contacts (matched against users' verified Google e-mail)
                contentResolver.query(
                    android.provider.ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                    arrayOf(android.provider.ContactsContract.CommonDataKinds.Email.ADDRESS), null, null, null
                )?.use { c ->
                    while (c.moveToNext() && seen.size < 5000) {
                        val m = (c.getString(0) ?: continue).trim().lowercase()
                        if (!m.contains("@") || !seen.add("mailto:$m")) continue
                        val h = java.security.MessageDigest.getInstance("SHA-256").digest("mailto:$m".toByteArray())
                        out.put(h.joinToString("") { "%02x".format(it) })
                    }
                }
            } catch (e: Throwable) { Log.w("ATContacts", "read failed: ${e.message}") }
            return out.toString()
        }
    }

    /** Keeps the numbers typed for the no-internet SIM fallback encrypted with a hardware-backed Android Keystore key (AES-256-GCM).
     *  The key can never leave the Keystore, so a backup or copied app data only contains unreadable ciphertext. */
    inner class SimVaultBridge {
        private val alias = "gupzy_sim_vault"
        private fun vaultKey(): javax.crypto.SecretKey {
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(alias, null) as? javax.crypto.SecretKey)?.let { return it }
            val kg = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            kg.init(android.security.keystore.KeyGenParameterSpec.Builder(alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            return kg.generateKey()
        }
        private fun prefs() = getSharedPreferences("gz_sim_vault", MODE_PRIVATE)
        @JavascriptInterface fun put(id: String, value: String): Boolean = try {
            val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, vaultKey())
            val blob = c.iv + c.doFinal(value.toByteArray(Charsets.UTF_8))
            prefs().edit().putString(id, android.util.Base64.encodeToString(blob, android.util.Base64.NO_WRAP)).apply()
            true
        } catch (e: Throwable) { Log.w("GzSimVault", "put failed: ${e.message}"); false }
        @JavascriptInterface fun get(id: String): String = try {
            val raw = prefs().getString(id, null)
            if (raw == null) "" else {
                val blob = android.util.Base64.decode(raw, android.util.Base64.NO_WRAP)
                val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                c.init(javax.crypto.Cipher.DECRYPT_MODE, vaultKey(), javax.crypto.spec.GCMParameterSpec(128, blob.copyOfRange(0, 12)))
                String(c.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8)
            }
        } catch (e: Throwable) { Log.w("GzSimVault", "get failed: ${e.message}"); "" }
        @JavascriptInterface fun remove(id: String) { prefs().edit().remove(id).apply() }
        /** Places a normal SIM call straight from the app (only digits and a leading + are accepted). */
        @JavascriptInterface fun call(number: String) {
            val n = number.trim()
            if (!Regex("^\\+?\\d{7,15}$").matches(n)) return
            runOnUiThread {
                if (granted(Manifest.permission.CALL_PHONE)) placeSimCall(n, true)
                else { pendingSimNumber = n; callPermLauncher.launch(Manifest.permission.CALL_PHONE) }
            }
        }
    }

    inner class PushBridge {
        @JavascriptInterface fun getToken(): String = PushService.savedToken(this@MainActivity)
        @JavascriptInterface fun permStatus(): String {
            val o = JSONObject()
            o.put("camera", permState(Manifest.permission.CAMERA))
            o.put("microphone", permState(Manifest.permission.RECORD_AUDIO))
            o.put("notif", notifState())
            return o.toString()
        }
        @JavascriptInterface fun request(kind: String) {
            runOnUiThread {
                val perm = when (kind) {
                    "camera" -> Manifest.permission.CAMERA
                    "microphone" -> Manifest.permission.RECORD_AUDIO
                    "notif" -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null
                    else -> null
                }
                if (perm == null) { openAppSettings(); return@runOnUiThread }
                if (granted(perm)) { jsCall("window.__permChanged && window.__permChanged()"); fetchPushToken(); return@runOnUiThread }
                // already refused twice -> Android will not show the dialog again, send the user to Settings
                val asked = getSharedPreferences("push", MODE_PRIVATE).getBoolean("asked_$perm", false)
                if (asked && !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(this@MainActivity, perm)) {
                    openAppSettings(); return@runOnUiThread
                }
                markAsked(listOf(perm))
                bridgePermLauncher.launch(arrayOf(perm))
            }
        }
        @JavascriptInterface fun openSettings() { runOnUiThread { openAppSettings() } }
        /** The page can call AndroidPush.backgroundSetup() (e.g. from a "Calls not ringing?" button) to open the Xiaomi settings guide. */
        @JavascriptInterface fun backgroundSetup() { runOnUiThread { OemHelper.showGuide(this@MainActivity, true) } }
        @JavascriptInterface fun isXiaomi(): Boolean = OemHelper.isXiaomi()
        @JavascriptInterface fun needsBackgroundSetup(): Boolean = OemHelper.needsSetup()
    }

    private fun openAppSettings() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (e: Exception) { Toast.makeText(this, "Open Settings > Apps > Gupzy > Permissions", Toast.LENGTH_LONG).show() }
    }

    /** First launch: ask for notifications + microphone + camera up front so calls / voice messages just work. */
    private fun askPermissionsOnFirstLaunch() {
        val sp = getSharedPreferences("push", MODE_PRIVATE)
        val firstDone = sp.getBoolean("firstAsked", false)
        if (firstDone && sp.getBoolean("contactsAsked", false)) return   // people who installed before this update are asked for contacts once, too
        sp.edit().putBoolean("firstAsked", true).putBoolean("contactsAsked", true).apply()
        val need = ArrayList<String>()
        if (!firstDone) {
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) need.add(Manifest.permission.POST_NOTIFICATIONS)
            if (!granted(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO)
            if (!granted(Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA)
        }
        fun go(withContacts: Boolean) {
            val list = ArrayList(need)
            if (withContacts) list.add(Manifest.permission.READ_CONTACTS)   // asked together with the others; friends are then synced automatically
            if (list.isEmpty()) return
            markAsked(list)
            firstLaunchPermLauncher.launch(list.toTypedArray())
        }
        if (granted(Manifest.permission.READ_CONTACTS)) { go(false); return }
        // Play "prominent disclosure": say what is collected BEFORE the system contacts dialog
        try {
            android.app.AlertDialog.Builder(this)
                .setTitle("Find your friends on Gupzy")
                .setMessage("Gupzy can find friends from your contacts who are already on Gupzy, so you can chat and call them without following.\n\n" +
                    "To do this it reads the phone numbers and e-mail addresses in your contacts, turns each into a one-way hash and sends only those hashes to Gupzy. " +
                    "Names and raw numbers are never uploaded. The names saved in your contacts are used only on your phone, to label your chats and calls.\n\n" +
                    "You can stop and delete this any time from Contacts.")
                .setCancelable(false)
                .setPositiveButton("Continue") { _, _ -> go(true) }
                .setNegativeButton("Not now") { _, _ -> go(false) }
                .show()
        } catch (e: Exception) { go(false) }
    }

    // ---- Native Google Sign-In: shows every Google account on the phone (account picker) ----
    // The website calls window.AndroidAuth.signIn(); we answer through window.__nativeGoogleSignIn.onToken(idToken)
    // or window.__nativeGoogleSignIn.onFailed(code, message)   (code: "cancelled" | "no_account" | "error")
    private var signInRunning = false

    private fun startNativeGoogleSignIn() {
        if (signInRunning) return
        signInRunning = true
        val option = GetSignInWithGoogleOption.Builder(getString(R.string.google_web_client_id)).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        lifecycleScope.launch {
            try {
                val result = CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, request)
                val cred = result.credential
                if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val google = GoogleIdTokenCredential.createFrom(cred.data)
                    jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onToken(${JSONObject.quote(google.idToken)})")
                } else {
                    jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('error', 'Unexpected credential type')")
                }
            } catch (e: GetCredentialCancellationException) {
                Log.e("ATAuth", "Google sign-in cancelled: ${e.type} ${e.message}")
                // Show the real reason + the SHA-1 this APK is signed with, so a wrong-key problem is visible on screen.
                val detail = "Sign-in cancelled | " + (e.message ?: "no detail") + " | SHA1 " + AuthBridge().sigSha1()
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('cancelled', ${JSONObject.quote(detail)})")
            } catch (e: NoCredentialException) {
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('no_account', ${JSONObject.quote(e.message ?: "No Google account found")})")
            } catch (e: GetCredentialException) {
                Log.e("ATAuth", "Google sign-in failed: ${e.type} ${e.message}")
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('error', ${JSONObject.quote((e.message ?: "Sign-in failed") + " [" + e.type + "]")})")
            } catch (e: Exception) {
                Log.e("ATAuth", "Google sign-in failed: ${e.message}")
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('error', ${JSONObject.quote(e.message ?: "Sign-in failed")})")
            } finally {
                signInRunning = false
            }
        }
    }

    /** The launcher alias that is enabled right now (the manifest default is Classic). */
    private fun currentAppIcon(): String {
        val map = linkedMapOf("classic" to "IconClassic", "gold" to "IconGold", "dark" to "IconDark", "rainbow" to "IconRainbow")
        for ((id, cls) in map) {
            val st = packageManager.getComponentEnabledSetting(ComponentName(packageName, "$packageName.$cls"))
            val on = if (st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) id == "classic" else st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            if (on) return id
        }
        return "classic"
    }

    inner class AuthBridge {
        @JavascriptInterface fun signIn() { runOnUiThread { startNativeGoogleSignIn() } }

        /** Referral from the Play Store install link. Returns the referring channel id once, then clears it ("" if none). */
        @JavascriptInterface fun consumeInstallReferrer(): String {
            val sp = getSharedPreferences("gz_referral", MODE_PRIVATE)
            val ref = sp.getString("ref", "") ?: ""
            if (ref.isNotEmpty()) sp.edit().remove("ref").apply()
            return ref
        }

        /**
         * Gupzy Premium: changes the home-screen (launcher) icon. id = classic | gold | dark | rainbow.
         * Enables exactly one launcher alias and disables the others (DONT_KILL_APP: the app keeps running; the launcher refreshes the icon in a few seconds).
         * Returns true if the icon is now [id] (or already was).
         */
        @JavascriptInterface fun setAppIcon(id: String): Boolean {
            val map = mapOf("classic" to "IconClassic", "gold" to "IconGold", "dark" to "IconDark", "rainbow" to "IconRainbow")
            val target = map[id] ?: return false
            return try {
                val pm = packageManager
                val cur = currentAppIcon()
                if (cur == id) return true
                // enable the new one first, then disable the others, so the app is never without a launcher icon
                pm.setComponentEnabledSetting(ComponentName(packageName, "$packageName.$target"), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                map.values.filter { it != target }.forEach {
                    pm.setComponentEnabledSetting(ComponentName(packageName, "$packageName.$it"), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                }
                true
            } catch (e: Exception) { false }
        }
        /** Which launcher icon is active now: classic | gold | dark | rainbow. */
        @JavascriptInterface fun getAppIcon(): String = currentAppIcon()

        /** Website is ready (or shows login / an error): fade the native splash out. */
        @JavascriptInterface fun bootDone() { runOnUiThread { hideSplash() } }

        /** True while the phone's traffic goes through a VPN. The page sends this with every view so the server keeps VPN views out of the high-paying country pools. */
        @JavascriptInterface fun isVpnActive(): Boolean {
            return try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) ||
                    !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            } catch (e: Exception) { false }
        }

        /** Opens the installed Gupzy Studio app (optionally on a tab). Returns false if it is not installed -> the page shows "Download Gupzy Studio". */
        @JavascriptInterface fun openStudioApp(tab: String): Boolean {
            return try {
                val i = packageManager.getLaunchIntentForPackage("com.gupzy.studio") ?: return false
                if (tab.isNotEmpty()) i.putExtra("tab", tab)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i); true
            } catch (e: Exception) { false }
        }
        /** Opens the installed Gupchats app. Returns false if it is not installed -> the page shows the Gupchats download / "coming soon" message. */
        @JavascriptInterface fun openChatsApp(): Boolean = launchChatsApp("")
        /** Opens the installed Gupmesh (offline WiFi/Bluetooth chat) app. false = not installed. */
        @JavascriptInterface fun openMeshApp(): Boolean = try {
            val i = packageManager.getLaunchIntentForPackage("com.gupzy.mesh")
            if (i == null) false else { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); true }
        } catch (e: Exception) { false }
        /** true when Gupchats is installed (asked every time: after the user uninstalls Gupchats, chats work inside Gupzy again). */
        @JavascriptInterface fun isChatsAppInstalled(): Boolean = PushService.chatsAppInstalled(this@MainActivity)
        /** Opens Gupchats straight on the chat with [uid] (empty = just open the app). Returns false if Gupchats is not installed. */
        @JavascriptInterface fun openChatsWith(uid: String): Boolean = launchChatsApp(uid)
        /** Gupchats not installed: opens its Google Play page; when the install finishes Gupzy opens Gupchats by itself. */
        @JavascriptInterface fun installChatsApp(): Boolean { runOnUiThread { openChatsStore() }; return true }
        /** Opens a link in the phone's browser (used for the Gupzy Studio download). */
        @JavascriptInterface fun openExternal(url: String) {
            runOnUiThread {
                try {
                    // No-internet SIM fallback: sms: opens the SMS app with the text filled in, tel: opens the dialer (user taps send / call; no SMS permission needed)
                    val action = when {
                        url.startsWith("sms:", true) || url.startsWith("smsto:", true) -> Intent.ACTION_SENDTO
                        url.startsWith("tel:", true) -> Intent.ACTION_DIAL
                        else -> Intent.ACTION_VIEW
                    }
                    startActivity(Intent(action, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) { }
            }
        }
        /** Creator tip jar: opens the EasyPaisa / JazzCash app (only these two are allowed). Returns false when the app is not installed. */
        @JavascriptInterface fun openPayApp(which: String): Boolean {
            val pkg = when (which) {
                "easypaisa" -> "pk.com.telenor.phoenix"
                "jazzcash" -> "com.techlogix.mobilinkcustomer"
                else -> return false
            }
            return try {
                val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runOnUiThread { try { startActivity(i) } catch (e: Exception) { } }
                true
            } catch (e: Exception) { false }
        }
        // Shows which key THIS installed APK is really signed with (for login debugging).
        @JavascriptInterface fun sigSha1(): String {
            return try {
                @Suppress("DEPRECATION")
                val sigs = if (Build.VERSION.SDK_INT >= 28) {
                    val pi = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    pi.signingInfo?.apkContentsSigners
                } else {
                    packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
                }
                val bytes = sigs?.firstOrNull()?.toByteArray() ?: return "unknown"
                java.security.MessageDigest.getInstance("SHA-1").digest(bytes)
                    .joinToString(":") { "%02X".format(it) } + (if (isDebugBuild) "  [debuggable build]" else "  [release build]")
            } catch (e: Exception) { "error: " + e.message }
        }
    }

    @Volatile private var pendingDeclineAt = 0L
    @Volatile private var declineFromNotif = false

    @Volatile private var pendingAnswerAt = 0L
    /** true after "Answer" was tapped on the notification: once the call is connected the app goes back to the background (call keeps running in CallService). */
    @Volatile private var answeredFromNotif = false

    /** true while the phone is locked (lock screen / swipe screen showing). */
    private fun isLocked(): Boolean = try {
        (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
    } catch (e: Exception) { false }

    /** Lets the app show over the lock screen ONLY for an incoming call; normal use never shows the app on a locked phone. */
    @Suppress("DEPRECATION")
    private fun allowOverLock(on: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(on); setTurnScreenOn(on) }
            else {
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
            PushService.cancelCallNotification(this)     // stops the ringing notification sound right away
            pendingAnswerAt = System.currentTimeMillis()
            answeredFromNotif = true
            mainHandler.postDelayed({ answeredFromNotif = false }, 15_000)   // if the call never started, stay in the app so the user sees the error
            jsCall("window.__answerIncomingCall && window.__answerIncomingCall()")
            return
        }
        if (i.getBooleanExtra("end_call", false)) {
            i.removeExtra("end_call")
            jsCall("window.__endCurrentCall && window.__endCurrentCall()")
            // the page ends the call; make sure the service is gone either way, then go back to where the user was
            mainHandler.postDelayed({ CallService.stop(this); moveTaskToBack(true) }, 1500)
            return
        }
        if (!i.getBooleanExtra("decline_call", false)) return
        i.removeExtra("decline_call")
        PushService.cancelCallNotification(this)
        pendingDeclineAt = System.currentTimeMillis()
        declineFromNotif = true
        jsCall("window.__declineIncomingCall && window.__declineIncomingCall()")
        // safety net: never leave the app stuck in front
        mainHandler.postDelayed({ if (declineFromNotif) { declineFromNotif = false; moveTaskToBack(true) } }, 10_000)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent); setIntent(intent); handleCallIntent(intent)
        buildHandoff(intent)?.let { jsCall(it) }
        if (intent?.getBooleanExtra("open_chats_app", false) == true) { intent?.removeExtra("open_chats_app"); tryChatsHandoff(true) }
        intent?.data?.let { d -> if (d.scheme == "https" && d.host == Uri.parse(getString(R.string.site_url)).host) { lastRequestedUrl = d.toString(); pageLoadRetries = 0; webView.loadUrl(d.toString()) } }
    }


    // ---- Gupchats hand-off: open it, install it from Google Play, and jump into it right after the install ----
    private val CHATS_PKG = "com.gupzy.chats"
    private val handoffPrefs get() = getSharedPreferences("gz_chats_handoff", MODE_PRIVATE)
    private var chatsInstallReceiver: android.content.BroadcastReceiver? = null

    private fun launchChatsApp(uid: String): Boolean = try {
        val i = packageManager.getLaunchIntentForPackage(CHATS_PKG) ?: return false
        if (uid.isNotEmpty()) i.putExtra("open_uid", uid)   // Gupchats opens this person's chat
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i); true
    } catch (e: Exception) { false }

    private fun openChatsStore() {
        handoffPrefs.edit().putLong("waitingAt", System.currentTimeMillis()).remove("readyAt").apply()
        registerChatsInstallReceiver()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$CHATS_PKG")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$CHATS_PKG")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e2: Exception) { }
        }
    }

    /** Listens (only while Gupzy is alive and the user is installing Gupchats) for the moment Gupchats appears on the phone. */
    private fun registerChatsInstallReceiver() {
        if (chatsInstallReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.data?.schemeSpecificPart != CHATS_PKG) return
                onChatsInstalled()
            }
        }
        val f = android.content.IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED) else registerReceiver(r, f)
            chatsInstallReceiver = r
        } catch (e: Exception) { }
    }
    private fun unregisterChatsInstallReceiver() {
        try { chatsInstallReceiver?.let { unregisterReceiver(it) } } catch (e: Exception) { }
        chatsInstallReceiver = null
    }

    private fun onChatsInstalled() {
        if (handoffPrefs.getLong("waitingAt", 0L) == 0L) return
        unregisterChatsInstallReceiver()
        if (PushService.appInForeground) {
            handoffPrefs.edit().remove("waitingAt").apply()
            launchChatsApp("")
        } else {
            // Android 10+ does not let an app open another app from the background, so: remember it (Gupzy jumps to Gupchats the moment the user is back)
            // and show a tap-to-open notification.
            handoffPrefs.edit().remove("waitingAt").putLong("readyAt", System.currentTimeMillis()).apply()
            try {
                PushService.ensureChannels(this)
                val tap = Intent(this, MainActivity::class.java).apply {
                    putExtra("open_chats_app", true)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                val pi = android.app.PendingIntent.getActivity(this, 21, tap,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                val n = androidx.core.app.NotificationCompat.Builder(this, PushService.CH_MESSAGES)
                    .setSmallIcon(R.drawable.ic_stat_genzura)
                    .setContentTitle("Gupchats is ready")
                    .setContentText("Tap to open Gupchats")
                    .setAutoCancel(true).setContentIntent(pi)
                    .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH).build()
                androidx.core.app.NotificationManagerCompat.from(this).notify("gc_ready", 1, n)
            } catch (e: Exception) { }
        }
    }

    /** Called when Gupzy comes to the front: if the user just installed Gupchats from here, go straight into it. */
    private fun tryChatsHandoff(fromNotification: Boolean = false) {
        if (!PushService.chatsAppInstalled(this)) return
        val now = System.currentTimeMillis()
        val readyAt = handoffPrefs.getLong("readyAt", 0L)
        val waitingAt = handoffPrefs.getLong("waitingAt", 0L)
        val ready = readyAt > 0L && now - readyAt < 120_000L
        val waiting = waitingAt > 0L && now - waitingAt < 15 * 60_000L   // covers the case where Gupzy was closed while the store was open
        if (fromNotification || ready || waiting) {
            handoffPrefs.edit().remove("readyAt").remove("waitingAt").apply()
            unregisterChatsInstallReceiver()
            try { androidx.core.app.NotificationManagerCompat.from(this).cancel("gc_ready", 1) } catch (e: Exception) { }
            launchChatsApp("")
        }
    }

    inner class CallBridge {
        private fun am() = getSystemService(AUDIO_SERVICE) as android.media.AudioManager

        /** Page calls this when a call is answered / declined / cancelled so the ringing notification (and its looping ringtone) stops. */
        @JavascriptInterface fun cancelCallNotification() { PushService.cancelCallNotification(this@MainActivity) }

        /** True while the native (notification) ringtone is looping, so the page does not add its own beeps on top. */
        @JavascriptInterface fun isNativeRinging(): Boolean = PushService.callRinging

        /** Page calls this when a call starts / is answered: keeps the call alive in the background (foreground service). */
        @JavascriptInterface fun callStarted(video: Boolean, name: String) {
            runOnUiThread {
                val micOk = androidx.core.content.ContextCompat.checkSelfPermission(this@MainActivity, android.Manifest.permission.RECORD_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                if (micOk) CallService.start(this@MainActivity, video, name)
                else CallService.lastError = "microphone permission not granted to the app"
                answeredFromNotif = false   // stay on the call page after connecting (no auto-minimise)
            }
        }

        /** "ok" while the background-call service runs, otherwise the reason it is not running. */
        @JavascriptInterface fun callServiceStatus(): String =
            if (CallService.active) "ok" else "off: " + CallService.lastError

        /** True (once) if the user just tapped "Answer" on the call notification; the page then answers the ringing call itself. */
        @JavascriptInterface fun hasPendingAnswer(): Boolean = System.currentTimeMillis() - pendingAnswerAt < 20_000

        @JavascriptInterface fun consumePendingAnswer(): Boolean {
            val fresh = System.currentTimeMillis() - pendingAnswerAt < 20_000
            pendingAnswerAt = 0
            return fresh
        }

        /** True (once) if the user just tapped "Decline" on the call notification; the page then declines the ringing call. */
        @JavascriptInterface fun consumePendingDecline(): Boolean {
            val fresh = System.currentTimeMillis() - pendingDeclineAt < 30_000
            pendingDeclineAt = 0
            return fresh
        }

        /** True while the phone is locked: the page then shows ONLY the call screen (nothing else of the app). */
        @JavascriptInterface fun isDeviceLocked(): Boolean = isLocked()

        /** Call ended / declined / missed while the phone was locked: stop showing over the lock screen and go back to it. */
        @JavascriptInterface fun callUiClosed() {
            runOnUiThread {
                val wasLocked = isLocked()
                allowOverLock(false)
                if (wasLocked) moveTaskToBack(true)
            }
        }

        /** Page finished declining: send the app back to the background. */
        @JavascriptInterface fun declineDone() { runOnUiThread { if (declineFromNotif) { declineFromNotif = false; moveTaskToBack(true) } } }

        @Suppress("DEPRECATION")
        @JavascriptInterface fun setSpeaker(on: Boolean): String {
            return try {
                val am = am()
                am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                // the in-call volume is a separate stream and is often very low / zero -> the call "has no sound". Make sure it is audible.
                try {
                    val mx = am.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL)
                    val cu = am.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL)
                    if (cu < (mx * 0.6).toInt()) am.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, (mx * 0.7).toInt().coerceAtLeast(1), 0)
                } catch (e: Exception) { }
                if (android.os.Build.VERSION.SDK_INT >= 31) {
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
            CallService.stop(this@MainActivity)
            try {
                val am = am()
                if (android.os.Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
                am.isSpeakerphoneOn = false
                am.mode = android.media.AudioManager.MODE_NORMAL
            } catch (e: Exception) { }
        }
    }

    inner class LiveBridge {
        @JavascriptInterface fun setIceServers(json: String) { ScreenCastHub.iceJson = json }
        @JavascriptInterface fun isScreenCastSupported(): Boolean = true
        @JavascriptInterface fun startScreenCast() { runOnUiThread { beginScreenCast() } }
        @JavascriptInterface fun stopScreenCast() { ScreenCastHub.service?.stopFromApp() }
        @JavascriptInterface fun onViewerOffer(uid: String, sdp: String) { ScreenCastHub.service?.onViewerOffer(uid, sdp) }
        @JavascriptInterface fun onViewerCandidate(uid: String, json: String) { ScreenCastHub.service?.onViewerCandidate(uid, json) }
        @JavascriptInterface fun onViewerLeft(uid: String) { ScreenCastHub.service?.onViewerLeft(uid) }
    }

    // ---- App-open splash: plain dark screen only. The website's weave animation (neon threads + logo pop) plays under it;
    //      the website calls bootDone() the moment that animation starts, then this overlay fades away. ----
    private var splashHidden = false
    private var splashStart = 0L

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

    private fun startSplash() {
        splashStart = android.os.SystemClock.uptimeMillis()
        splashBars(true)
        webView.setBackgroundColor(0xFF07050F.toInt())
        findViewById<android.view.View>(R.id.splashLogo)?.visibility = android.view.View.GONE
        mainHandler.postDelayed({ hideSplash(true) }, 2_600) // splash never stays longer than 2.6 s
    }

    private fun hideSplash(force: Boolean = false) {
        if (splashHidden) return
        splashHidden = true
        val overlay = findViewById<android.view.View>(R.id.splashOverlay) ?: return
        splashBars(false)
        webView.setBackgroundColor(0xFFFFFFFF.toInt())
        overlay.animate().alpha(0f).setDuration(220).withEndAction { overlay.visibility = android.view.View.GONE }.start()
    }

    private lateinit var webView: WebView
    private lateinit var adOverlay: FrameLayout

    // one native ad + its view per active reel ad-slot, keyed by the id the JS side assigns
    private val nativeAds = HashMap<String, NativeAd>()
    private val adViews = HashMap<String, SwipeFrame>()
    private val bannerViews = HashMap<String, AdView>()      // in-feed banner (300x250) ads for the posts feed
    private val feedSlots = HashSet<String>()                  // ad slots that live in the posts feed (a vertical swipe over them scrolls that feed)
    private val loadingSlots = HashSet<String>()
    private val longSlots = HashSet<String>()                  // slots that are a long-video-card style native ad (16:9) inside the video lists

    @SuppressLint("SetJavaScriptEnabled")
    // ---- Referral: the Play Store link carries  referrer=ref=<channelId>; read it once after install ----
    private fun fetchInstallReferrer() {
        val sp = getSharedPreferences("gz_referral", MODE_PRIVATE)
        if (sp.getBoolean("checked", false)) return
        try {
            val client = com.android.installreferrer.api.InstallReferrerClient.newBuilder(this).build()
            client.startConnection(object : com.android.installreferrer.api.InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(code: Int) {
                    try {
                        if (code == com.android.installreferrer.api.InstallReferrerClient.InstallReferrerResponse.OK) {
                            val raw = client.installReferrer.installReferrer ?: ""
                            // raw looks like "ref=CHANNELID" (or "utm_source=google-play&utm_medium=organic")
                            val ref = android.net.Uri.parse("https://x.invalid/?" + raw).getQueryParameter("ref") ?: ""
                            if (ref.isNotBlank()) sp.edit().putString("ref", ref.take(64)).apply()
                            sp.edit().putBoolean("checked", true).apply()
                        } else if (code == com.android.installreferrer.api.InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED) {
                            sp.edit().putBoolean("checked", true).apply()
                        } // SERVICE_UNAVAILABLE / DEVELOPER_ERROR: try again next launch
                    } catch (e: Exception) { Log.e(TAG, "referrer read failed: " + e.message) }
                    try { client.endConnection() } catch (e: Exception) {}
                }
                override fun onInstallReferrerServiceDisconnected() {}
            })
        } catch (e: Exception) { Log.e(TAG, "referrer client failed: " + e.message) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        handoffJs = buildHandoff(intent)
        fetchInstallReferrer()

        // Android 14+: full-screen incoming-call screen needs this special permission; ask once.
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                val prefs = getSharedPreferences("push", MODE_PRIVATE)
                if (!nm.canUseFullScreenIntent() && !prefs.getBoolean("fsiAsked", false)) {
                    prefs.edit().putBoolean("fsiAsked", true).apply()
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        android.net.Uri.parse("package:$packageName")))
                }
            }
        } catch (e: Exception) { }

        // Xiaomi, Oppo, Realme, OnePlus, Vivo, Huawei, Samsung, Infinix... : calls need Autostart + battery + notification permission (guide shown max 3 times)
        OemHelper.promptLater(this)

        // SPEED: AdMob start-up is heavy; running it on the main thread froze the app (taps/scroll) right after launch. Google recommends a background thread.
        Thread {
            MobileAds.initialize(this) { status ->
                Log.d(TAG, "MobileAds initialized: " + status.adapterStatusMap.mapValues { it.value.initializationState })
                runOnUiThread { loadRewarded(); loadPreroll() }
            }
        }.start()
        Log.d(TAG, "Using ad unit: $adUnitId (debugBuild=$isDebugBuild)")

        // The WebView is created with a swappable context so a running call can survive the app being swiped from recents
        run {
            val inflated = findViewById<WebView>(R.id.webView)
            val parent = inflated.parent as android.view.ViewGroup
            val idx = parent.indexOfChild(inflated)
            val lp = inflated.layoutParams
            val held = heldWebView
            heldWebView = null
            reusing = held != null
            val wv = held ?: WebView(android.content.MutableContextWrapper(this))
            (wv.context as? android.content.MutableContextWrapper)?.baseContext = this
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            parent.removeView(inflated)
            try { inflated.destroy() } catch (e: Throwable) { }
            wv.id = R.id.webView
            parent.addView(wv, idx, lp)
            webView = wv
        }
        adOverlay = findViewById(R.id.adOverlayContainer)
        // opened by tapping Answer: no logo cover, straight to the call screen
        if (reusing || intent?.getBooleanExtra("answer_call", false) == true || intent?.getBooleanExtra("incoming_call", false) == true) {
            splashHidden = true
            findViewById<android.view.View>(R.id.splashOverlay)?.visibility = android.view.View.GONE
            webView.setBackgroundColor(0xFF0B1220.toInt())
        } else startSplash()

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.loadWithOverviewMode = true
        webView.settings.useWideViewPort = true
        webView.settings.setSupportZoom(false)
        webView.settings.builtInZoomControls = false
        webView.settings.textZoom = 100 // keep JS px == device px math correct — do not let system font scale skew it
        webView.settings.javaScriptCanOpenWindowsAutomatically = true
        webView.settings.setSupportMultipleWindows(true)

        webView.webViewClient = object : WebViewClient() {
            // Slow / broken internet: retry the main page up to 3 times, then show a simple Retry page
            override fun onReceivedError(view: WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) {
                if (!request.isForMainFrame) return
                // no internet: retry once from the phone's saved copy so the app (and offline mode) still opens
                if (!isOnline() && view.settings.cacheMode != android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK) {
                    applyCacheMode(); view.loadUrl(request.url?.toString() ?: (lastRequestedUrl ?: getString(R.string.site_url))); return
                }
                if (!isOnline() && loadBundled(view, getString(R.string.site_url))) return
                val siteHost = Uri.parse(getString(R.string.site_url)).host
                val failed = request.url
                val retryUrl = if (failed != null && failed.scheme == "https" && failed.host == siteHost) failed.toString()
                               else (lastRequestedUrl ?: getString(R.string.site_url))
                if (pageLoadRetries < 6 && isOnline()) {
                    pageLoadRetries++
                    view.loadDataWithBaseURL(null, CONNECTING_HTML, "text/html", "utf-8", null)
                    mainHandler.postDelayed({ view.loadUrl(retryUrl) }, 2000L * pageLoadRetries)
                } else {
                    hideSplash(true)
                    val url = retryUrl
                    view.loadDataWithBaseURL(null,
                        "<html><body style='background:#fff;color:#14121f;font-family:sans-serif;text-align:center;padding-top:30vh'>" +
                        "<p style='font-size:16px'>No connection or internet is too slow.</p>" +
                        "<a href='$url' style='display:inline-block;margin-top:14px;padding:12px 28px;border-radius:24px;background:#ec2b8e;color:#fff;text-decoration:none;font-weight:bold'>Retry</a>" +
                        "</body></html>", "text/html", "utf-8", null)
                }
            }
            // Firebase scripts are bundled in the app (assets/offline) so the page can start even on the very first launch without internet
            override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? {
                val u = request.url
                if (u.host == baseHost && (u.path ?: "").startsWith("/__/gz-native/")) {
                    val id = (u.lastPathSegment ?: "").removeSuffix(".mp4")
                    val f = VideoCompressHub.results[id]
                    if (f == null || !f.exists()) return android.webkit.WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                    return try {
                        android.webkit.WebResourceResponse("video/mp4", null, 200, "OK",
                            mapOf("Access-Control-Allow-Origin" to "*", "Content-Length" to f.length().toString(), "Cache-Control" to "no-store"), java.io.FileInputStream(f))
                    } catch (_: Throwable) { null }
                }
                if (u.host == "www.gstatic.com" && (u.path ?: "").startsWith("/firebasejs/10.12.2/")) {
                    val name = u.lastPathSegment ?: return null
                    try {
                        return android.webkit.WebResourceResponse("application/javascript", "utf-8", 200, "OK",
                            mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=86400"), assets.open("offline/" + name))
                    } catch (_: Throwable) { return null }
                }
                return null
            }

            // The page's renderer was killed (low memory / MIUI battery killer): do not crash the whole app, reload cleanly.
            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                android.util.Log.w("Gupzy", "render process gone, crash=" + detail?.didCrash())
                CallService.stop(this@MainActivity)
                runOnUiThread { recreate() }
                return true
            }
            override fun onPageFinished(view: WebView, url: String?) {
                pageHost = Uri.parse(url ?: "").host ?: ""
                handoffJs?.let { js -> handoffJs = null; jsCall(js) }
                if (url != null && url.startsWith(getString(R.string.site_url))) pageLoadRetries = 0
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    // only our own site may use camera/mic
                    val siteHost = Uri.parse(getString(R.string.site_url)).host
                    if (request.origin?.host != siteHost) { request.deny(); return@runOnUiThread }

                    val needed = ArrayList<String>()
                    for (res in request.resources) {
                        if (res == PermissionRequest.RESOURCE_VIDEO_CAPTURE) needed.add(Manifest.permission.CAMERA)
                        if (res == PermissionRequest.RESOURCE_AUDIO_CAPTURE) needed.add(Manifest.permission.RECORD_AUDIO)
                    }
                    val missing = needed.filter {
                        ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED
                    }
                    if (missing.isEmpty()) {
                        request.grant(request.resources)
                    } else {
                        pendingWebPermission?.deny()
                        pendingWebPermission = request
                        mediaPermissionLauncher.launch(missing.toTypedArray())
                    }
                }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: android.webkit.GeolocationPermissions.Callback?) {
                if (callback == null) return
                runOnUiThread {
                    // only our own site may read the location
                    val siteHost = Uri.parse(getString(R.string.site_url)).host
                    if (Uri.parse(origin ?: "").host != siteHost) { callback.invoke(origin, false, false); return@runOnUiThread }
                    if (granted(Manifest.permission.ACCESS_COARSE_LOCATION) || granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                        callback.invoke(origin, true, false)
                    } else {
                        pendingGeoCallback?.invoke(pendingGeoOrigin, false, false)
                        pendingGeoOrigin = origin; pendingGeoCallback = callback
                        geoPermLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (pendingWebPermission == request) pendingWebPermission = null
            }

            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                // a previous chooser still waiting must be answered, or the input stops working
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = params?.createIntent() ?: return false
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "File chooser failed: ${e.message}")
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                    false
                }
            }

            // Surface the site's JS console (console.log/warn/error) in Logcat under tag
            // "ATWebConsole" so JS-side failures (e.g. Firebase auth errors) are visible —
            // filter Logcat with: tag:ATWebConsole
            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                if (msg != null) {
                    android.util.Log.d(
                        "ATWebConsole",
                        "${msg.message()} [${msg.sourceId()}:${msg.lineNumber()}]"
                    )
                }
                return true
            }

            // Google Sign-In (Firebase signInWithPopup) opens auth in a new JS window.
            // A plain WebChromeClient ignores that call, which silently fails and leaves
            // the main WebView blank. Give it a real popup WebView inside a dialog so the
            // login flow actually opens and completes.
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                val popupWebView = WebView(this@MainActivity)
                popupWebView.settings.javaScriptEnabled = true
                popupWebView.settings.domStorageEnabled = true
                popupWebView.settings.setSupportMultipleWindows(true)
                // Google blocks sign-in for the default WebView user agent ("disallowed_useragent").
                // Presenting as a normal mobile Chrome browser lets the login flow proceed.
                popupWebView.settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

                val dialog = Dialog(this@MainActivity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                dialog.setContentView(popupWebView)
                dialog.setOnCancelListener { popupWebView.destroy() }

                popupWebView.webViewClient = WebViewClient()
                // The Firebase auth-handler page calls window.close() itself once the Google
                // login round-trip finishes — that's the only reliable "done" signal, not the URL.
                popupWebView.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView?) {
                        dialog.dismiss()
                        popupWebView.destroy()
                    }
                }

                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = popupWebView
                resultMsg?.sendToTarget()

                dialog.show()
                return true
            }
        }

        webView.addJavascriptInterface(AdBridge(), "AndroidAdBridge")
        webView.addJavascriptInterface(HomeBridge(), "AndroidHome")
        webView.addJavascriptInterface(LiveBridge(), "AndroidLive")
        webView.addJavascriptInterface(PushBridge(), "AndroidPush")
        webView.addJavascriptInterface(AuthBridge(), "AndroidAuth")
        webView.addJavascriptInterface(CallBridge(), "AndroidCall")
        webView.addJavascriptInterface(ContactsBridge(), "AndroidContacts")
        webView.addJavascriptInterface(SimVaultBridge(), "AndroidSimVault")
        webView.addJavascriptInterface(CompressBridge(), "AndroidCompress")
        VideoCompressHub.webView = java.lang.ref.WeakReference(webView)
        applyCacheMode()
        PushService.ensureChannels(this)
        pushTokenListener = { t -> jsCall("window.__nativePushToken && window.__nativePushToken(${JSONObject.quote(t)})") }
        askPermissionsOnFirstLaunch()
        fetchPushToken()

        // keep the page's JS (live signaling) running at full priority while the user is in a game
        if (Build.VERSION.SDK_INT >= 26) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }

        ScreenCastHub.listener = object : ScreenCastHub.Listener {
            override fun onStarted() = jsCall("window.__nativeLive && window.__nativeLive.onStarted()")
            override fun onFailed(msg: String) =
                jsCall("window.__nativeLive && window.__nativeLive.onFailed(${JSONObject.quote(msg)})")
            override fun onStopped() = jsCall("window.__nativeLive && window.__nativeLive.onStopped()")
            override fun onAnswer(uid: String, sdp: String) =
                jsCall("window.__nativeLive && window.__nativeLive.onAnswer(${JSONObject.quote(uid)}, ${JSONObject.quote(sdp)})")
            override fun onCandidate(uid: String, sdpMid: String?, sdpMLineIndex: Int, candidate: String) =
                jsCall("window.__nativeLive && window.__nativeLive.onCandidate(${JSONObject.quote(uid)}, " +
                        "{candidate: ${JSONObject.quote(candidate)}, sdpMid: ${JSONObject.quote(sdpMid ?: "0")}, sdpMLineIndex: $sdpMLineIndex})")
        }

        val startUrl = intent?.data?.takeIf { it.scheme == "https" && it.host == Uri.parse(getString(R.string.site_url)).host }?.toString() ?: getString(R.string.site_url)
        lastRequestedUrl = startUrl
        if (!reusing) webView.loadUrl(startUrl) else jsCall("window.__permChanged && window.__permChanged()")
        handleCallIntent(intent)
    }

    override fun onBackPressed() {
        // While screen-casting, Back must NOT close the app (that would destroy the page and end the live).
        // Send the app to the background instead, so the user can open their game.
        // Same during a call: Back minimises the app and the call keeps running (CallService), like WhatsApp.
        if (CallService.active || ScreenCastHub.service != null) { moveTaskToBack(true); return }
        // Ask the page first: __gzBack closes the top-most open screen (chat/inbox/overlay), then goes to Home.
        // It returns true when it handled the press. Only when nothing is left to close (we are on Home) does Back leave the app.
        webView.evaluateJavascript("(function(){try{return !!(window.__gzBack && window.__gzBack());}catch(e){return false;}})()") { res ->
            if (res == "true") return@evaluateJavascript
            if (webView.canGoBack()) webView.goBack() else finish()
        }
    }

    override fun onResume() { super.onResume(); FreezeGuard.refreshAsync(this); if (!isLocked()) allowOverLock(false); PushService.appInForeground = true; if (!PushService.callRinging) PushService.cancelCallNotification(this); jsCall("window.__permChanged && window.__permChanged()"); tryChatsHandoff()
        if (::webView.isInitialized) {
            applyCacheMode()
        }
    }
    override fun onPause() {
        PushService.appInForeground = false
        if ((CallService.active || VideoCompressHub.busy) && ::webView.isInitialized) webView.resumeTimers()
        super.onPause()
    }
    override fun onStop() {
        super.onStop()
        if ((CallService.active || VideoCompressHub.busy) && ::webView.isInitialized) webView.resumeTimers()   // never freeze the page during a call
    }

    // ---- Native Home feed, exposed to the website as window.AndroidHome ----
    private var nativeHome: NativeHome? = null
    private fun home(): NativeHome = nativeHome
        ?: NativeHome(this, adOverlay, adUnitId, { inflateAndBind(it, true) }, { jsCall(it) }).also { nativeHome = it }

    inner class HomeBridge {
        @JavascriptInterface fun setItems(json: String) {
            runOnUiThread { try { home().setItems(json) } catch (e: Exception) { Log.e(TAG, "native home: ${e.message}") } }
        }
        @JavascriptInterface fun setArea(top: Int, bottom: Int, visible: Boolean) { runOnUiThread { home().setArea(top, bottom, visible) } }
    }

    override fun onDestroy() {
        nativeHome?.destroy(); nativeHome = null
        if (CallService.active && !isChangingConfigurations && ::webView.isInitialized) {
            // app swiped from recents during a call: keep the page (and the call) alive in the foreground service's process
            try {
                (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                (webView.context as? android.content.MutableContextWrapper)?.baseContext = applicationContext
                webView.onResume(); webView.resumeTimers()
                heldWebView = webView
            } catch (e: Throwable) { try { webView.destroy() } catch (_: Throwable) { }; CallService.stop(this) }
        } else {
            CallService.stop(this)
        }
        pushTokenListener = null
        unregisterChatsInstallReceiver()
        ScreenCastHub.listener = null
        ScreenCastHub.service?.stopFromApp()
        nativeAds.values.forEach { it.destroy() }
        nativeAds.clear()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // density used to convert the CSS/DIP pixels the WebView JS reports into real device pixels,
    // since the overlay FrameLayout's LayoutParams need raw pixels, not dp
    private val density: Float get() = resources.displayMetrics.density

    // ---- Banner on the call screen (the empty area between the name and the control panel) ----
    // Create a "Banner" ad unit in AdMob and paste its ID below. While it is empty, release builds show no banner.
    private val BANNER_AD_UNIT_ID = "ca-app-pub-7406732684304613/2157778449"
    private val TEST_BANNER_AD_UNIT_ID = "ca-app-pub-3940256099942544/6300978111" // Google test unit, debug builds
    private val bannerUnitId: String
        get() = if (USE_TEST_ADS_IN_DEBUG && isDebugBuild) TEST_BANNER_AD_UNIT_ID else BANNER_AD_UNIT_ID
    private var callBanner: AdView? = null

    private fun updateCallBannerNow(xCss: Int, yCss: Int, wCss: Int, hCss: Int, visible: Boolean) {
        val unit = bannerUnitId
        if (unit.isBlank()) return
        val size = AdSize.LARGE_BANNER // 320x100
        val bw = size.getWidthInPixels(this)
        val bh = size.getHeightInPixels(this)
        val areaW = (wCss * density).toInt()
        val areaH = (hCss * density).toInt()
        if (!visible || areaW < bw || areaH < bh) { callBanner?.visibility = android.view.View.INVISIBLE; return }
        var b = callBanner
        if (b == null) {
            b = AdView(this)
            b.setAdSize(size)
            b.adUnitId = unit
            b.visibility = android.view.View.INVISIBLE
            b.adListener = object : AdListener() {
                override fun onAdLoaded() { Log.d(TAG, "Call banner loaded"); jsCall("window.__bannerStatus && window.__bannerStatus('loaded','')") }
                override fun onAdFailedToLoad(error: LoadAdError) {
                    Log.d(TAG, "Call banner failed: ${error.code} ${error.message}")
                    jsCall("window.__bannerStatus && window.__bannerStatus('failed', ${JSONObject.quote(error.code.toString() + ": " + error.message)})")
                    mainHandler.postDelayed({ callBanner?.loadAd(AdRequest.Builder().build()) }, 30_000) // retry in 30s while the call is on
                }
            }
            adOverlay.addView(b, FrameLayout.LayoutParams(bw, bh))
            b.loadAd(AdRequest.Builder().build())
            callBanner = b
        }
        val lp = b.layoutParams as FrameLayout.LayoutParams
        lp.width = bw; lp.height = bh
        lp.leftMargin = (xCss * density).toInt() + (areaW - bw) / 2   // centred in the empty area
        lp.topMargin = (yCss * density).toInt() + (areaH - bh) / 2
        b.layoutParams = lp
        b.visibility = android.view.View.VISIBLE
    }

    private fun hideCallBannerNow() {
        callBanner?.let { adOverlay.removeView(it); it.destroy() }
        callBanner = null
    }

    // ---- Rewarded ad: "watch an ad -> 30 minutes without ads" ----
    private val REWARDED_AD_UNIT_ID = "ca-app-pub-7406732684304613/5957479156"
    private val TEST_REWARDED_AD_UNIT_ID = "ca-app-pub-3940256099942544/5224354917" // Google test unit, debug builds
    private val rewardedUnitId: String
        get() = if (USE_TEST_ADS_IN_DEBUG && isDebugBuild) TEST_REWARDED_AD_UNIT_ID else REWARDED_AD_UNIT_ID
    private var rewardedAd: RewardedAd? = null
    private var rewardedLoading = false

    private fun loadRewarded() {
        if (rewardedAd != null || rewardedLoading) return
        rewardedLoading = true
        RewardedAd.load(this, rewardedUnitId, AdRequest.Builder().build(), object : RewardedAdLoadCallback() {
            override fun onAdLoaded(ad: RewardedAd) { rewardedLoading = false; rewardedAd = ad; Log.d(TAG, "Rewarded loaded") }
            override fun onAdFailedToLoad(err: LoadAdError) {
                rewardedLoading = false; rewardedAd = null
                Log.d(TAG, "Rewarded failed: ${err.code} ${err.message}")
                mainHandler.postDelayed({ loadRewarded() }, 60_000) // retry in a minute
            }
        })
    }

    private fun rewardedResult(status: String) {
        jsCall("window.__rewardedResult && window.__rewardedResult('$status')")
    }

    private fun showRewardedNow() {
        val ad = rewardedAd
        if (ad == null) { loadRewarded(); rewardedResult("notready"); return }
        var earned = false
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() { rewardedAd = null; loadRewarded(); rewardedResult(if (earned) "earned" else "closed") }
            override fun onAdFailedToShowFullScreenContent(e: AdError) { rewardedAd = null; loadRewarded(); rewardedResult("failed") }
        }
        ad.show(this) { earned = true }
    }

    /** Called from JS (see AndroidAdBridge usage in index.html) */
    inner class AdBridge {

        @JavascriptInterface fun updateCallBanner(x: Int, y: Int, w: Int, h: Int, visible: Boolean) { runOnUiThread { updateCallBannerNow(x, y, w, h, visible) } }
        @JavascriptInterface fun hideCallBanner() { runOnUiThread { hideCallBannerNow() } }
        @JavascriptInterface fun showRewarded() { runOnUiThread { showRewardedNow() } }
        @JavascriptInterface fun rewardedReady(): Boolean = rewardedAd != null

        /** Native share sheet (like WhatsApp). Called from the website: AndroidAdBridge.shareText(text) */
        @JavascriptInterface fun shareText(text: String) {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
                    startActivity(Intent.createChooser(i, "Share"))
                } catch (e: Exception) { Log.e(TAG, "share failed: " + e.message) }
            }
        }

        /** Native ad styled like a normal long-video card (16:9 media + info row) for the video lists (search results, related videos). */
        @JavascriptInterface
        fun registerLongSlot(id: String) {
            runOnUiThread { longSlots.add(id); wantedSlots.add(id); loadNativeAdFor(id) }
        }

        /** true when a pre-roll ad is loaded and showPreroll will really show something */
        @JavascriptInterface fun prerollReady(): Boolean = prerollIsReady()

        /** Shows the pre-roll INSIDE the player area (x,y,w,h in CSS px). When it ends / is skipped / fails the page gets window.__prerollDone(token). */
        @JavascriptInterface fun showPreroll(token: String, x: Int, y: Int, w: Int, h: Int) { runOnUiThread { showPrerollNow(token, x, y, w, h) } }

        /** The player was closed while the pre-roll was showing. */
        @JavascriptInterface fun cancelPreroll() { runOnUiThread { prerollFinisher?.invoke() } }

        @JavascriptInterface
        fun registerAdSlot(id: String) {
            runOnUiThread { wantedSlots.add(id); loadNativeAdFor(id) }
        }

        /** Marks a slot as living in the posts feed (not in the reels): swipes over it scroll the feed. Call BEFORE registerAdSlot / registerBannerSlot. */
        @JavascriptInterface
        fun markFeedSlot(id: String) { runOnUiThread { feedSlots.add(id) } }

        /** In-feed banner (medium rectangle) for the posts feed. Position it with updateAdRectClipped like a native slot. */
        @JavascriptInterface
        fun registerBannerSlot(id: String) {
            runOnUiThread { wantedSlots.add(id); loadBannerFor(id) }
        }

        @JavascriptInterface
        fun unregisterAdSlot(id: String) {
            runOnUiThread {
                adViews.remove(id)?.let { adOverlay.removeView(it) }
                nativeAds.remove(id)?.destroy()
                bannerViews.remove(id)?.destroy()
                feedSlots.remove(id)
                longSlots.remove(id)
                loadingSlots.remove(id)
                wantedSlots.remove(id)
                retryCount.remove(id)
                lastRects.remove(id)
            }
        }

        @JavascriptInterface
        fun updateAdRect(id: String, xCss: Int, yCss: Int, wCss: Int, hCss: Int, visible: Boolean) {
            runOnUiThread {
                lastRects[id] = SlotRect(xCss, yCss, wCss, hCss, visible, Int.MIN_VALUE, Int.MAX_VALUE)
                applyRect(id)
            }
        }

        /** Same as updateAdRect, plus the vertical bounds (CSS px) of the reels area: the ad is clipped to it,
         *  so it never draws over the header / bottom navigation while scrolling. */
        @JavascriptInterface
        fun updateAdRectClipped(id: String, xCss: Int, yCss: Int, wCss: Int, hCss: Int, visible: Boolean, clipTopCss: Int, clipBottomCss: Int) {
            runOnUiThread {
                lastRects[id] = SlotRect(xCss, yCss, wCss, hCss, visible, clipTopCss, clipBottomCss)
                applyRect(id)
            }
        }
    }

    /** Positions the native ad view over the slot. Also called right after an ad finishes loading, because the
     *  JS side only reports a position when it changes — an ad that loads while the user is already sitting on
     *  its slide would otherwise stay invisible forever. */
    private fun applyRect(id: String) {
        val view = adViews[id] ?: return
        val r = lastRects[id] ?: return
        if (!r.visible || r.w <= 0 || r.h <= 0) {
            view.visibility = android.view.View.INVISIBLE
            return
        }
        view.visibility = android.view.View.VISIBLE
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(0, 0)
        val newW = (r.w * density).toInt()
        val newH = (r.h * density).toInt()
        // Position with translation (no re-layout, so it follows the scroll smoothly);
        // only a real size change (rare) goes through layoutParams.
        if (lp.width != newW || lp.height != newH || lp.leftMargin != 0 || lp.topMargin != 0) {
            lp.width = newW
            lp.height = newH
            lp.leftMargin = 0
            lp.topMargin = 0
            view.layoutParams = lp
        }
        view.translationX = r.x * density
        view.translationY = r.y * density
        // clip to the reels area (relative to the ad view's own top-left)
        val top = (r.y * density).toInt()
        val clipTop = if (r.clipTop == Int.MIN_VALUE) 0 else maxOf(0, (r.clipTop * density).toInt() - top)
        val clipBottom = if (r.clipBottom == Int.MAX_VALUE) lp.height else minOf(lp.height, (r.clipBottom * density).toInt() - top)
        if (clipBottom <= clipTop) {
            view.visibility = android.view.View.INVISIBLE
        } else {
            view.clipBounds = android.graphics.Rect(0, clipTop, lp.width, clipBottom)
        }
    }

    // ---- Pre-roll: a native video ad shown INSIDE the video player area (not full screen) before a long video ----
    // Uses the same native ad unit as the reels. Skip button appears after 5 s; the video starts when the ad ends or is skipped.
    @Volatile private var prerollNative: NativeAd? = null
    @Volatile private var prerollLoadedAt = 0L
    private var prerollLoading = false
    private var prerollFinisher: (() -> Unit)? = null

    private fun prerollIsReady(): Boolean = prerollNative != null && System.currentTimeMillis() - prerollLoadedAt < 50 * 60_000L

    private fun loadPreroll() {
        if (prerollLoading || isFinishing || isDestroyed) return
        if (prerollIsReady()) return
        prerollNative?.destroy(); prerollNative = null
        prerollLoading = true
        AdLoader.Builder(this, adUnitId)
            .forNativeAd { ad ->
                prerollLoading = false
                if (isDestroyed) { ad.destroy(); return@forNativeAd }
                prerollNative = ad; prerollLoadedAt = System.currentTimeMillis(); Log.d(TAG, "Preroll (native) loaded")
            }
            .withAdListener(object : AdListener() {
                override fun onAdFailedToLoad(error: LoadAdError) {
                    prerollLoading = false
                    Log.e(TAG, "Preroll failed: code=${error.code} msg=${error.message}")
                    mainHandler.postDelayed({ loadPreroll() }, 30_000)
                }
            })
            .withNativeAdOptions(
                NativeAdOptions.Builder()
                    .setMediaAspectRatio(NativeAdOptions.NATIVE_MEDIA_ASPECT_RATIO_LANDSCAPE)
                    .setVideoOptions(VideoOptions.Builder().setStartMuted(false).build())
                    .build()
            )
            .build()
            .loadAd(AdRequest.Builder().build())
    }

    /** x/y/w/h = the player's video area in CSS px. The ad is drawn exactly there. */
    private fun showPrerollNow(token: String, x: Int, y: Int, w: Int, h: Int) {
        val ad = prerollNative
        val doneJs = "window.__prerollDone && window.__prerollDone(${JSONObject.quote(token)})"
        if (ad == null || !prerollIsReady() || prerollFinisher != null || w <= 0 || h <= 0) { loadPreroll(); jsCall(doneJs); return }
        prerollNative = null
        val adView = inflateAndBind(ad, R.layout.native_ad_preroll_layout)
        val wrapper = FrameLayout(this)
        wrapper.addView(adView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        wrapper.layoutParams = FrameLayout.LayoutParams((w * density).toInt(), (h * density).toInt())
        wrapper.translationX = x * density
        wrapper.translationY = y * density
        adOverlay.addView(wrapper)

        val skip = adView.findViewById<android.widget.TextView>(R.id.ad_skip)
        var finished = false
        fun endPreroll() {
            if (finished) return
            finished = true
            prerollFinisher = null
            try { adOverlay.removeView(wrapper) } catch (e: Throwable) {}
            ad.destroy()
            loadPreroll()
            jsCall(doneJs)
        }
        prerollFinisher = { endPreroll() }
        // video ad finished -> start the video; image ad -> 8 s
        val hasVideo = ad.mediaContent?.hasVideoContent() == true
        if (hasVideo) {
            ad.mediaContent?.videoController?.videoLifecycleCallbacks = object : VideoController.VideoLifecycleCallbacks() {
                override fun onVideoEnd() { endPreroll() }
            }
        } else mainHandler.postDelayed({ endPreroll() }, 8_000)
        mainHandler.postDelayed({ endPreroll() }, 90_000) // safety: never keep the viewer waiting forever
        // skip button: countdown 5..1, then "Skip ad"
        var left = 5
        skip.isEnabled = false
        val tick = object : Runnable {
            override fun run() {
                if (finished) return
                if (left > 0) { skip.text = "Skip in $left"; left--; mainHandler.postDelayed(this, 1000) }
                else { skip.text = "Skip ad  \u23ED"; skip.isEnabled = true; skip.setOnClickListener { endPreroll() } }
            }
        }
        tick.run()
    }

    private fun loadBannerFor(slotId: String) {
        if (bannerViews.containsKey(slotId)) return
        val unit = bannerUnitId
        if (unit.isBlank()) { jsCall("window.__adSlotFailed && window.__adSlotFailed('$slotId', 1)"); return }
        val size = AdSize.MEDIUM_RECTANGLE // 300x250, looks like a normal post in the feed
        val av = AdView(this)
        av.setAdSize(size)
        av.adUnitId = unit
        val wrapper = SwipeFrame(this)
        wrapper.addView(av, FrameLayout.LayoutParams(size.getWidthInPixels(this), size.getHeightInPixels(this), android.view.Gravity.CENTER))
        wrapper.target = webView   // a swipe that starts on the ad scrolls the page like any other swipe
        wrapper.layoutParams = FrameLayout.LayoutParams(0, 0)
        wrapper.visibility = android.view.View.INVISIBLE
        av.adListener = object : AdListener() {
            override fun onAdLoaded() { Log.d(TAG, "Feed banner loaded for $slotId"); jsCall("window.__adSlotLoaded && window.__adSlotLoaded('$slotId')") }
            override fun onAdFailedToLoad(error: LoadAdError) {
                Log.e(TAG, "Feed banner failed for $slotId: code=${error.code} msg=${error.message}")
                jsCall("window.__adSlotFailed && window.__adSlotFailed('$slotId', ${error.code})")
                val n = retryCount[slotId] ?: 0
                if (n < 3 && wantedSlots.contains(slotId)) {
                    retryCount[slotId] = n + 1
                    val delayMs = longArrayOf(15_000L, 45_000L, 120_000L)[n]
                    mainHandler.postDelayed({ if (wantedSlots.contains(slotId)) bannerViews[slotId]?.loadAd(AdRequest.Builder().build()) }, delayMs)
                }
            }
        }
        adOverlay.addView(wrapper)
        adViews[slotId] = wrapper
        bannerViews[slotId] = av
        av.loadAd(AdRequest.Builder().build())
        applyRect(slotId)
    }

    private fun loadNativeAdFor(slotId: String) {
        if (loadingSlots.contains(slotId) || nativeAds.containsKey(slotId)) return
        loadingSlots.add(slotId)
        Log.d(TAG, "Loading native ad for $slotId")

        val adLoader = AdLoader.Builder(this, adUnitId)
            .forNativeAd { nativeAd ->
                loadingSlots.remove(slotId)
                if (!wantedSlots.contains(slotId)) { nativeAd.destroy(); return@forNativeAd }
                Log.d(TAG, "Native ad loaded for $slotId")
                jsCall("window.__adSlotLoaded && window.__adSlotLoaded('$slotId')")
                nativeAds[slotId] = nativeAd
                val adView = inflateAndBind(nativeAd, longSlots.contains(slotId))
                // wrapper lets a vertical swipe over the ad move the reel feed (the native ad view would otherwise eat the touch)
                val wrapper = SwipeFrame(this)
                wrapper.addView(adView, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                wrapper.target = webView   // a swipe that starts on the ad scrolls the page like any other swipe
                // start invisible until the slot position is known
                wrapper.layoutParams = FrameLayout.LayoutParams(0, 0)
                wrapper.visibility = android.view.View.INVISIBLE
                adOverlay.addView(wrapper)
                adViews[slotId] = wrapper
                applyRect(slotId) // position immediately using the last rect JS sent
            }
            .withAdListener(object : AdListener() {
                override fun onAdFailedToLoad(error: LoadAdError) {
                    loadingSlots.remove(slotId)
                    // error.code 3 = NO_FILL (account/unit still warming up, or no demand), 2 = network, 0 = internal, 1 = invalid request
                    Log.e(TAG, "Ad failed for $slotId: code=${error.code} msg=${error.message} domain=${error.domain}")
                    jsCall("window.__adSlotFailed && window.__adSlotFailed('$slotId', ${error.code})") // hide the empty Sponsored slide
                    // (no on-screen "Ad failed" toast any more — error is only written to the log)
                    // retry a few times with growing delay — the web page only asks once per slot
                    val n = retryCount[slotId] ?: 0
                    if (n < 3 && wantedSlots.contains(slotId)) {
                        retryCount[slotId] = n + 1
                        val delayMs = longArrayOf(15_000L, 45_000L, 120_000L)[n]
                        mainHandler.postDelayed({
                            if (wantedSlots.contains(slotId) && !nativeAds.containsKey(slotId)) loadNativeAdFor(slotId)
                        }, delayMs)
                    }
                }
            })
            .withNativeAdOptions(
                NativeAdOptions.Builder()
                    .setMediaAspectRatio(if (longSlots.contains(slotId)) NativeAdOptions.NATIVE_MEDIA_ASPECT_RATIO_LANDSCAPE else NativeAdOptions.NATIVE_MEDIA_ASPECT_RATIO_PORTRAIT)
                    .setVideoOptions(VideoOptions.Builder().setStartMuted(true).build())
                    .build()
            )
            .build()

        adLoader.loadAd(AdRequest.Builder().build())
    }

    private fun inflateAndBind(nativeAd: NativeAd, card: Boolean = false): NativeAdView =
        inflateAndBind(nativeAd, if (card) R.layout.native_ad_card_layout else R.layout.native_ad_layout)

    private fun inflateAndBind(nativeAd: NativeAd, layoutRes: Int): NativeAdView {
        val adView = LayoutInflater.from(this).inflate(layoutRes, null) as NativeAdView

        val mediaView = adView.findViewById<com.google.android.gms.ads.nativead.MediaView>(R.id.ad_media)
        val headlineView = adView.findViewById<android.widget.TextView>(R.id.ad_headline)
        val bodyView = adView.findViewById<android.widget.TextView>(R.id.ad_body)
        val ctaView = adView.findViewById<android.widget.Button>(R.id.ad_call_to_action)
        val iconView = adView.findViewById<android.widget.ImageView>(R.id.ad_app_icon)
        val adChoicesContainer = adView.findViewById<com.google.android.gms.ads.nativead.AdChoicesView>(R.id.ad_choices_container)

        adView.mediaView = mediaView
        adView.headlineView = headlineView
        adView.bodyView = bodyView
        adView.callToActionView = ctaView
        adView.iconView = iconView
        adView.adChoicesView = adChoicesContainer

        headlineView.text = nativeAd.headline
        bodyView.text = nativeAd.body
        bodyView.visibility = if (nativeAd.body.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        ctaView.text = nativeAd.callToAction
        ctaView.visibility = if (nativeAd.callToAction.isNullOrEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        nativeAd.icon?.let {
            iconView.setImageDrawable(it.drawable)
            iconView.visibility = android.view.View.VISIBLE
        } ?: run { iconView.visibility = android.view.View.GONE }

        nativeAd.mediaContent?.let { mediaView.mediaContent = it }

        adView.setNativeAd(nativeAd)
        return adView
    }
}


/** Sits around an ad. Taps go to the ad. As soon as the finger moves, the whole gesture is handed to the WebView,
 *  so the page (feed, reels, profile, upload page) follows the finger and flings exactly as it does outside the ad. */
class SwipeFrame(context: Context) : FrameLayout(context) {
    var target: android.view.View? = null
    private var down: MotionEvent? = null
    private var forwarding = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val cb = clipBounds
            if (cb != null && !cb.contains(ev.x.toInt(), ev.y.toInt())) return false // let it fall through to the web page
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        track(ev)
        return forwarding
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) return true
        if (forwarding) {
            forward(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) forwarding = false
        } else {
            track(ev)
        }
        return true
    }

    /** Watches a gesture until it becomes a swipe. Screen (raw) coordinates are used because this view moves while the page scrolls. */
    private fun track(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { forwarding = false; down?.recycle(); down = MotionEvent.obtain(ev) }
            MotionEvent.ACTION_MOVE -> {
                val d = down ?: return
                if (!forwarding && (Math.abs(ev.rawX - d.rawX) > slop || Math.abs(ev.rawY - d.rawY) > slop)) {
                    forwarding = true
                    forward(d)
                    forward(ev)
                }
            }
        }
    }

    private fun forward(ev: MotionEvent) {
        val t = target ?: return
        val loc = IntArray(2)
        t.getLocationOnScreen(loc)
        val copy = MotionEvent.obtain(ev)
        copy.setLocation(ev.rawX - loc[0], ev.rawY - loc[1])
        t.dispatchTouchEvent(copy)
        copy.recycle()
    }
}

// shown while the app quietly retries a page that did not load (instead of the browser's "Web page not available" screen)
private const val CONNECTING_HTML =
    "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>" +
        "<body style='background:#fff;color:#14121f;font-family:sans-serif;text-align:center;padding:40vh 24px 0'>" +
        "<p style='font-size:16px;opacity:.7'>Connecting\u2026</p></body></html>"
