package com.gupzy.chats

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * Many phone brands (Xiaomi, Oppo, Realme, OnePlus, Vivo, Huawei, Honor, Samsung, Infinix, Tecno, itel, Asus,
 * Lenovo, Meizu, Nokia) kill background apps, so call / message notifications do not arrive while the app is closed.
 * Only the user can allow it (autostart + battery + notifications). This helper explains it once and opens the
 * exact settings screen of that brand (falls back to the app's own settings page).
 */
object OemHelper {

    private fun brand(): String = ((Build.MANUFACTURER ?: "") + " " + (Build.BRAND ?: "")).lowercase()
    private fun has(vararg k: String): Boolean { val b = brand(); return k.any { b.contains(it) } }

    fun isXiaomi() = has("xiaomi", "redmi", "poco")
    private fun isOppoFamily() = has("oppo", "realme", "oneplus", "oplus")
    private fun isVivo() = has("vivo", "iqoo")
    private fun isHuawei() = has("huawei", "honor")
    private fun isSamsung() = has("samsung")
    private fun isTranssion() = has("infinix", "tecno", "itel", "transsion")
    private fun isAsus() = has("asus")
    private fun isLenovo() = has("lenovo")
    private fun isMeizu() = has("meizu")
    private fun isNokia() = has("nokia", "hmd")

    /** true on every brand that is known to block background push (stock-like phones such as Pixel / Motorola are not asked). */
    fun needsSetup() = isXiaomi() || isOppoFamily() || isVivo() || isHuawei() || isSamsung() ||
        isTranssion() || isAsus() || isLenovo() || isMeizu() || isNokia()

    private fun comp(pkg: String, cls: String) = Intent().setComponent(ComponentName(pkg, cls))

    private fun tryStart(ctx: Context, i: Intent): Boolean = try {
        if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i); true
    } catch (e: Throwable) { false }

    private fun startFirst(ctx: Context, list: List<Intent>): Boolean {
        for (i in list) if (tryStart(ctx, i)) return true
        return false
    }

    private fun appDetails(ctx: Context) {
        tryStart(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)))
    }

    /** 1) Autostart / startup / background run: lets the app wake up for a push while it is closed. */
    fun openAutostart(ctx: Context) {
        val l = ArrayList<Intent>()
        val pkg = ctx.packageName
        when {
            isXiaomi() -> {
                l.add(comp("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
                l.add(Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT))
            }
            isOppoFamily() -> {
                l.add(comp("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"))
                l.add(comp("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"))
                l.add(comp("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"))
                l.add(comp("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"))
                l.add(comp("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"))
            }
            isVivo() -> {
                l.add(comp("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"))
                l.add(comp("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"))
                l.add(comp("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"))
                l.add(comp("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.PurviewTabActivity"))
            }
            isHuawei() -> {
                l.add(comp("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"))
                l.add(comp("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"))
                l.add(comp("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"))
            }
            isSamsung() -> {   // Samsung has no autostart page: "Never sleeping apps" is in the battery screen
                l.addAll(samsungBattery())
            }
            isTranssion() -> {
                l.add(comp("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"))
                l.add(comp("com.itel.autostart", "com.itel.autostart.AutoStartActivity"))
            }
            isAsus() -> l.add(comp("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"))
            isLenovo() -> l.add(comp("com.lenovo.security", "com.lenovo.security.purebackground.PureBackgroundActivity"))
            isMeizu() -> l.add(Intent("com.meizu.safe.security.SHOW_APPSEC").addCategory(Intent.CATEGORY_DEFAULT).putExtra("packageName", pkg))
            isNokia() -> l.add(comp("com.evenwell.powersaving.g3", "com.evenwell.powersaving.g3.exception.PowerSaverExceptionActivity"))
        }
        if (!startFirst(ctx, l)) appDetails(ctx)
    }

    private fun samsungBattery() = listOf(
        comp("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.usage.CheckableAppListActivity"),
        comp("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
        comp("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.battery.BatteryActivity"),
        comp("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity")
    )

    /** 2) Battery: "No restrictions" / "Unrestricted" / "Don't optimize" for this app. */
    fun openBattery(ctx: Context) {
        val l = ArrayList<Intent>()
        val label = try { ctx.applicationInfo.loadLabel(ctx.packageManager).toString() } catch (e: Throwable) { "" }
        when {
            isXiaomi() -> l.add(comp("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                .putExtra("package_name", ctx.packageName).putExtra("package_label", label))
            isSamsung() -> l.addAll(samsungBattery())
            isHuawei() -> l.add(comp("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"))
        }
        l.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        if (!startFirst(ctx, l)) appDetails(ctx)
    }

    /** 3) Notifications (+ pop-up windows and lock screen on Xiaomi). */
    fun openPermissions(ctx: Context) {
        val l = ArrayList<Intent>()
        if (isXiaomi()) {
            l.add(Intent("miui.intent.action.APP_PERM_EDITOR").setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                .putExtra("extra_pkgname", ctx.packageName))
            l.add(Intent("miui.intent.action.APP_PERM_EDITOR").setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity")
                .putExtra("extra_pkgname", ctx.packageName))
        } else if (Build.VERSION.SDK_INT >= 26) {
            l.add(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
        }
        if (!startFirst(ctx, l)) appDetails(ctx)
    }

    /** Shows the 3-step guide. */
    fun showGuide(act: Activity, force: Boolean = true) {
        if (!force && !needsSetup()) return
        if (act.isFinishing) return
        val sp = act.getSharedPreferences("oem", Context.MODE_PRIVATE)
        val third = if (isXiaomi()) "3. Other permissions  ->  Pop-up windows + Lock screen  ->  Allow"
                    else "3. Notifications  ->  Allow all, show on lock screen"
        val first = if (isSamsung()) "1. Battery  ->  Never sleeping apps  ->  add this app"
                    else "1. Autostart / Startup  ->  turn ON for this app"
        try {
            android.app.AlertDialog.Builder(act)
                .setTitle("Allow calls & notifications")
                .setMessage("On your phone calls and messages do not arrive when the app is closed unless you allow 3 settings. Tap each one and allow it:")
                .setItems(arrayOf(first, "2. Battery  ->  No restrictions / Don't optimize", third)) { _, which ->
                    when (which) { 0 -> openAutostart(act); 1 -> openBattery(act); else -> openPermissions(act) }
                }
                .setPositiveButton("Done") { d, _ -> sp.edit().putBoolean("done", true).apply(); d.dismiss() }
                .setNegativeButton("Later", null)
                .show()
        } catch (e: Throwable) { }
    }

    /** Auto-shown on phones that need it, at most 3 times, until the user taps "Done". */
    fun maybePrompt(act: Activity) {
        if (!needsSetup()) return
        val sp = act.getSharedPreferences("oem", Context.MODE_PRIVATE)
        val n = sp.getInt("count", 0)
        if (sp.getBoolean("done", false) || n >= 3) return
        sp.edit().putInt("count", n + 1).apply()
        showGuide(act, true)
    }

    fun promptLater(act: Activity, delayMs: Long = 7000) {
        if (!needsSetup()) return
        Handler(Looper.getMainLooper()).postDelayed({ if (!act.isFinishing) maybePrompt(act) }, delayMs)
    }
}
