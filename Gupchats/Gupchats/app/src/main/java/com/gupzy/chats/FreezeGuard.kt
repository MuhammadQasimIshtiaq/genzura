package com.gupzy.chats

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * FREEZE SWITCH (Admin Panel -> Freeze on the web). Reads the public Firestore doc settings/appFreeze.
 * While it is ON this app shows NO notifications and rings NO calls. The last known state is cached on the phone.
 * If the check fails (no internet) the last known state is used, and if there is none the app works normally.
 */
object FreezeGuard {
    private const val DOC = "https://firestore.googleapis.com/v1/projects/arain-tube-672a1/databases/(default)/documents/settings/appFreeze?key=AIzaSyATkLM81knrj_enQUsg1L9XRXt9_jdvL0w"
    private const val PREF = "gz_freeze"
    private const val FRESH_MS = 20_000L

    private fun p(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** last known state (instant, no network) */
    fun cached(ctx: Context): Boolean = p(ctx).getBoolean("on", false)

    /** asks Firestore (blocking, call from a background thread). Returns the state and stores it. */
    fun fetch(ctx: Context): Boolean {
        try {
            val c = URL(DOC).openConnection() as HttpURLConnection
            c.connectTimeout = 3000; c.readTimeout = 3000; c.requestMethod = "GET"
            val code = c.responseCode
            if (code == 404) { save(ctx, false); c.disconnect(); return false }   // doc not created yet = not frozen
            if (code in 200..299) {
                val txt = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                val on = JSONObject(txt).optJSONObject("fields")?.optJSONObject("on")?.optBoolean("booleanValue", false) ?: false
                save(ctx, on)
                return on
            }
            c.disconnect()
        } catch (e: Throwable) { }
        return cached(ctx)
    }

    private fun save(ctx: Context, on: Boolean) {
        p(ctx).edit().putBoolean("on", on).putLong("at", System.currentTimeMillis()).apply()
    }

    /** true = the app is frozen right now (use before showing a notification / ringing a call). Background thread only. */
    fun blocked(ctx: Context): Boolean {
        val age = System.currentTimeMillis() - p(ctx).getLong("at", 0L)
        return if (age < FRESH_MS) cached(ctx) else fetch(ctx)
    }

    /** refresh the cache in the background (call from onResume etc.) */
    fun refreshAsync(ctx: Context) {
        val app = ctx.applicationContext
        Thread { fetch(app) }.start()
    }
}
