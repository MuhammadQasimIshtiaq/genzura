package com.gupzy.admin

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Gupzy Admin (private app, only for the owner).
 * The whole admin panel is bundled INSIDE this app (assets/web/index.html); it is NOT on the public website.
 * The app opens https://gupzy.com/ but every file under that address that exists in assets/web is served from the app,
 * so Firebase / Google sign-in see the normal Gupzy origin. Only the admin account can use it (the page signs everyone else out;
 * the real protection is firestore.rules + the worker, which check the admin UID on the server).
 */
class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private var signInRunning = false
    private val isDebugBuild: Boolean get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        webView.setBackgroundColor(0xFF07050F.toInt())

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = userAgentString + " GupzyAdminApp"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        WebView.setWebContentsDebuggingEnabled(isDebugBuild)
        webView.addJavascriptInterface(AuthBridge(), "AndroidAuth")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.host != "gupzy.com" || request.method != "GET") return null
                var path = u.path ?: "/"
                if (path == "/" || path.isEmpty()) path = "/index.html"
                val name = "web" + path
                return try {
                    val stream = assets.open(name)
                    val mime = when {
                        name.endsWith(".html") -> "text/html"
                        name.endsWith(".js") -> "application/javascript"
                        name.endsWith(".json") -> "application/json"
                        name.endsWith(".png") -> "image/png"
                        else -> "application/octet-stream"
                    }
                    WebResourceResponse(mime, "utf-8", stream)
                } catch (e: Exception) { null } // not bundled: let it load from the network
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val h = request.url.host ?: ""
                if (h == "gupzy.com" || h.endsWith("google.com") || h.endsWith("firebaseapp.com")) return false
                openExternalUrl(request.url.toString()); return true
            }
        }
        webView.loadUrl("https://gupzy.com/")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // close the open detail screen first; otherwise send the app to the background
        webView.evaluateJavascript(
            "(function(){var d=document.getElementById('adminDetailOverlay');if(d&&!d.classList.contains('hidden')){d.classList.add('hidden');return 'closed';}return 'none';})()"
        ) { r -> if (r == null || !r.contains("closed")) moveTaskToBack(true) }
    }

    private fun jsCall(code: String) { runOnUiThread { if (::webView.isInitialized) webView.evaluateJavascript(code, null) } }

    private fun openExternalUrl(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
    }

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
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('cancelled', ${JSONObject.quote("Sign-in cancelled | " + (e.message ?: "") + " | SHA1 " + AuthBridge().sigSha1())})")
            } catch (e: NoCredentialException) {
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('no_account', ${JSONObject.quote((e.message ?: "No Google account found") + " | SHA1 " + AuthBridge().sigSha1())})")
            } catch (e: GetCredentialException) {
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('error', ${JSONObject.quote((e.message ?: "Sign-in failed") + " [" + e.type + "] SHA1 " + AuthBridge().sigSha1())})")
            } catch (e: Exception) {
                jsCall("window.__nativeGoogleSignIn && window.__nativeGoogleSignIn.onFailed('error', ${JSONObject.quote(e.message ?: "Sign-in failed")})")
            } finally { signInRunning = false }
        }
    }

    /** Same contract as the Gupzy app's window.AndroidAuth; the methods that make no sense here just answer "no". */
    inner class AuthBridge {
        @JavascriptInterface fun signIn() { runOnUiThread { startNativeGoogleSignIn() } }
        @JavascriptInterface fun clearAccount() {
            runOnUiThread {
                lifecycleScope.launch {
                    try { CredentialManager.create(this@MainActivity).clearCredentialState(ClearCredentialStateRequest()) } catch (e: Exception) { }
                }
            }
        }
        @JavascriptInterface fun sigSha1(): String {
            return try {
                @Suppress("DEPRECATION")
                val sigs = if (Build.VERSION.SDK_INT >= 28) {
                    packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
                } else { packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures }
                val bytes = sigs?.firstOrNull()?.toByteArray() ?: return "unknown"
                java.security.MessageDigest.getInstance("SHA-1").digest(bytes).joinToString(":") { "%02X".format(it) }
            } catch (e: Exception) { "error: " + e.message }
        }
        @JavascriptInterface fun bootDone() { }
        @JavascriptInterface fun openExternal(url: String) { runOnUiThread { openExternalUrl(url) } }
        @JavascriptInterface fun isVpnActive(): Boolean = false
        @JavascriptInterface fun consumeInstallReferrer(): String = ""
        @JavascriptInterface fun isChatsAppInstalled(): Boolean = false
        @JavascriptInterface fun openChatsApp(): Boolean = false
        @JavascriptInterface fun openChatsWith(uid: String): Boolean = false
        @JavascriptInterface fun installChatsApp() { }
        @JavascriptInterface fun openMeshApp(): Boolean = false
        @JavascriptInterface fun openPayApp(): Boolean = false
        @JavascriptInterface fun openStudioApp(): Boolean = false
        @JavascriptInterface fun getAppIcon(): String = ""
        @JavascriptInterface fun setAppIcon(name: String) { }
    }
}
