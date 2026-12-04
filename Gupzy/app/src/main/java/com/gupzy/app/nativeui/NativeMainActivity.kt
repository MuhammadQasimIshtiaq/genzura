package com.gupzy.app.nativeui

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.gupzy.app.MainActivity
import com.gupzy.app.PushService
import com.gupzy.app.R
import kotlinx.coroutines.launch

/**
 * The app's new front door (launcher). Phase 1 native screens: Login, Home, Video player, Profile.
 * Reels and Activity are native too; every other screen still runs in the existing WebView app (MainActivity) until they are converted.
 */
class NativeMainActivity : AppCompatActivity() {

    private lateinit var root: FrameLayout
    private var home: HomeScreen? = null
    private var profile: ChannelView? = null
    private var reels: ReelsScreen? = null
    private var activityScreen: ActivityScreen? = null
    private var unread = 0
    private var pendingTab = -1   // set by a tapped push notification (2 = Activity)
    private var tab = 0
    private var content: FrameLayout? = null
    private val navItems = ArrayList<TextView>()
    private var shownUid: String? = "__none__"
    private var signingIn = false

    private val authListener = FirebaseAuth.AuthStateListener { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = C.BG
        window.navigationBarColor = C.SURFACE
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false
        }
        Ads.init(this)   // AdMob for all native screens (feed cards, pre-roll, banner)
        root = FrameLayout(this).apply { setBackgroundColor(C.BG) }
        setContentView(root)
        pendingTab = intent?.getIntExtra("open_tab", -1) ?: -1
        FirebaseAuth.getInstance().addAuthStateListener(authListener)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val t = intent.getIntExtra("open_tab", -1)
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        if (t in 0..3 && uid != null && content != null) select(t, uid) else if (t in 0..3) pendingTab = t
    }

    override fun onDestroy() {
        FirebaseAuth.getInstance().removeAuthStateListener(authListener)
        home?.destroy(); profile?.destroy(); reels?.destroy(); activityScreen?.destroy()
        super.onDestroy()
    }

    override fun onResume() { super.onResume(); PushService.appInForeground = true; if (tab == 1) reels?.onShow(); if (tab == 2) activityScreen?.onShow() }
    override fun onPause() { PushService.appInForeground = false; reels?.onHide(); activityScreen?.onHide(); super.onPause() }

    // ------------------------------------------------------------------ routing
    private fun render() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        if (uid == shownUid) return
        shownUid = uid
        root.removeAllViews()
        home?.destroy(); profile?.destroy(); reels?.destroy(); activityScreen?.destroy()
        home = null; profile = null; reels = null; activityScreen = null; unread = 0; tab = 0; content = null; navItems.clear()
        root.addView(if (uid == null) buildLogin() else buildMain(uid), FrameLayout.LayoutParams(MP, MP))
    }

    fun openPlayer(v: VideoItem) {
        if (v.status == "pending") { Toast.makeText(this, "This video is still under review.", Toast.LENGTH_SHORT).show(); return }
        PlayerActivity.start(this, v)
    }

    /** Opens the existing web app on one of its tabs (shortsView = Reels, notifView = Activity, profileView, ...). */
    fun openWeb(tab: String?) {
        val i = Intent(this, MainActivity::class.java)
        if (tab != null) i.putExtra("native_tab", tab)
        Session.freshToken(this)?.let { i.putExtra("native_gid", it) }
        startActivity(i)
    }

    // ------------------------------------------------------------------ main (logged in)
    private fun buildMain(uid: String): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }
        val body = FrameLayout(this)
        content = body
        col.addView(body, LinearLayout.LayoutParams(MP, 0, 1f))

        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(C.SURFACE) }
        val tabs = listOf("⌂" to "Home", "▶" to "Reels", "♡" to "Activity", "☺" to "Profile")
        tabs.forEachIndexed { idx, (glyph, label) ->
            val t = TextView(this).apply {
                text = "$glyph\n$label"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(C.DIM)
                typeface = Typeface.DEFAULT_BOLD
                setOnClickListener { select(idx, uid) }
            }
            navItems.add(t)
            nav.addView(t, LinearLayout.LayoutParams(0, MP, 1f))
        }
        col.addView(nav, LinearLayout.LayoutParams(MP, dp(60)))
        select(if (pendingTab in 0..3) pendingTab else 0, uid)
        pendingTab = -1
        return col
    }

    private fun select(tab: Int, uid: String) {
        val body = content ?: return
        if (home == null) { home = HomeScreen(this).also { body.addView(it.view, FrameLayout.LayoutParams(MP, MP)) } }
        this.tab = tab
        if (tab == 1 && reels == null) { reels = ReelsScreen(this).also { body.addView(it.view, FrameLayout.LayoutParams(MP, MP)) } }
        if (activityScreen == null) {   // created at once so the unread dot works from the first second
            activityScreen = ActivityScreen(this) { n -> unread = n; updateNav() }
                .also { body.addView(it.view, FrameLayout.LayoutParams(MP, MP)) }
        }
        if (tab == 3 && profile == null) {
            profile = ChannelView(this, uid, true, { v -> openPlayer(v) }, { logout() }, { openWeb("profileView") })
                .also { body.addView(it.view, FrameLayout.LayoutParams(MP, MP)) }
        }
        home?.view?.visibility = if (tab == 0) View.VISIBLE else View.GONE
        profile?.view?.visibility = if (tab == 3) View.VISIBLE else View.GONE
        reels?.view?.visibility = if (tab == 1) View.VISIBLE else View.GONE
        activityScreen?.view?.visibility = if (tab == 2) View.VISIBLE else View.GONE
        if (tab == 1) reels?.onShow() else reels?.onHide()
        if (tab == 2) activityScreen?.onShow() else activityScreen?.onHide()
        updateNav()
    }

    private fun updateNav() {
        navItems.forEachIndexed { i, t ->
            t.setTextColor(if (i == tab) C.ACCENT else C.DIM)
            if (i == 2) t.text = if (unread > 0 && tab != 2) "♡\nActivity ●" else "♡\nActivity"
        }
    }

    private fun logout() {
        Session.clearToken(this)
        Session.markWebSignOut(this)   // the WebView app signs out the next time it opens
        lifecycleScope.launch {
            try { CredentialManager.create(this@NativeMainActivity).clearCredentialState(ClearCredentialStateRequest()) } catch (_: Exception) { }
        }
        FirebaseAuth.getInstance().signOut()
    }

    // ------------------------------------------------------------------ login
    private fun buildLogin(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(C.BG); setPadding(dp(32), 0, dp(32), 0)
        }
        col.addView(ImageView(this).apply { setImageResource(R.drawable.boot_logo); adjustViewBounds = true },
            LinearLayout.LayoutParams(dp(120), dp(120)))
        col.addView(TextView(this).apply {
            text = "Gupzy"; textSize = 30f; typeface = Typeface.DEFAULT_BOLD; setTextColor(C.TEXT)
            gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(6))
        })
        col.addView(TextView(this).apply {
            text = "Watch, create and chat."; textSize = 15f; setTextColor(C.DIM); gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(36))
        })
        val err = TextView(this).apply { setTextColor(0xFFFF6B6B.toInt()); textSize = 13f; gravity = Gravity.CENTER; setPadding(0, dp(14), 0, 0) }
        val btn = TextView(this).apply {
            text = "Continue with Google"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setTextColor(0xFF1F1F1F.toInt())
            background = roundBg(0xFFFFFFFF.toInt(), dp(26).toFloat())
            setPadding(dp(24), dp(14), dp(24), dp(14))
        }
        btn.setOnClickListener { signIn(btn, err) }
        col.addView(btn, LinearLayout.LayoutParams(MP, WC))
        col.addView(err, LinearLayout.LayoutParams(MP, WC))
        return col
    }

    private fun signIn(btn: TextView, err: TextView) {
        if (signingIn) return
        signingIn = true; err.text = ""; btn.alpha = 0.5f
        fun done(msg: String?) { signingIn = false; btn.alpha = 1f; if (msg != null) err.text = msg }
        val option = GetSignInWithGoogleOption.Builder(getString(R.string.google_web_client_id)).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        lifecycleScope.launch {
            try {
                val result = CredentialManager.create(this@NativeMainActivity).getCredential(this@NativeMainActivity, request)
                val cred = result.credential
                if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                    Session.saveToken(this@NativeMainActivity, token)
                    FirebaseAuth.getInstance().signInWithCredential(GoogleAuthProvider.getCredential(token, null))
                        .addOnCompleteListener { t -> done(if (t.isSuccessful) null else "Sign-in failed: ${t.exception?.message}") }
                } else {
                    done("Sign-in failed (unexpected credential).")
                }
            } catch (e: GetCredentialCancellationException) {
                done("Sign-in cancelled.")
            } catch (e: NoCredentialException) {
                done("No Google account found on this phone.")
            } catch (e: GetCredentialException) {
                done("Sign-in failed: ${e.message}")
            } catch (e: Exception) {
                done("Sign-in failed: ${e.message}")
            }
        }
    }
}
