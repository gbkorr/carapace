package io.github.gbkorr.carapace

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * `window.carapaceAndroid` on the admin page: the Android-only actions. Every method first checks
 * that the WebView is showing the admin page (MainActivity only ever navigates there, but the
 * check keeps the bridge dead for anything else). Methods are called on a WebView thread;
 * anything touching the UI goes to the main thread.
 */
class AdminBridge(private val activity: MainActivity) {
    private fun allowed() = MainActivity.isAdminUrl(activity.pageUrl)

    private fun ui(block: () -> Unit) { if (allowed()) activity.runOnUiThread(block) }

    /** Opens an https link (the sign-in URL) in the browser. */
    @JavascriptInterface
    fun openUrl(url: String) {
        if (!url.startsWith("https://")) return
        ui { activity.openExternal(url) }
    }

    /** Android's share sheet with [text] (the pairing link). */
    @JavascriptInterface
    fun share(text: String) = ui {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        activity.startActivity(Intent.createChooser(send, "Pairing link"))
    }

    @JavascriptInterface
    fun copy(text: String) = ui {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(BuildConfig.APP_NAME, text))
    }

    @JavascriptInterface fun startServer() = ui { activity.startServer() }
    @JavascriptInterface fun stopServer() = ui { activity.stopServer() }

    @JavascriptInterface
    fun openBatterySettings() = ui {
        val pkg = Uri.parse("package:${activity.packageName}")
        tryStart(@Suppress("BatteryLife") Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    @JavascriptInterface
    fun openNotificationSettings() = ui {
        tryStart(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
    }

    /** Developer options (for "Disable child process restrictions"), or About phone if they're off. */
    @JavascriptInterface
    fun openDeveloperOptions() = ui {
        tryStart(Intent(if (developerOptionsOn()) Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS else Settings.ACTION_DEVICE_INFO_SETTINGS))
    }

    /** The setup checklist's Android side, as JSON (the page adds signed-in and rootfs from the API). */
    @JavascriptInterface
    fun checklist(): String {
        if (!allowed()) return "{}"
        val nm = activity.getSystemService(NotificationManager::class.java)
        val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        return JSONObject()
            .put("sdk", Build.VERSION.SDK_INT)
            .put("release", Build.VERSION.RELEASE)
            .put("notifications", nm.areNotificationsEnabled())
            .put("batteryUnrestricted", pm.isIgnoringBatteryOptimizations(activity.packageName))
            .put("developerOptions", developerOptionsOn())
            .put("childProcessLimit", childProcessLimit() ?: JSONObject.NULL)
            .toString()
    }

    private fun developerOptionsOn() =
        Settings.Global.getInt(activity.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    /**
     * Android 12+'s limit on child ("phantom") processes is on: true, false, or null if Android
     * doesn't let an app tell. Android 14's developer option "Disable child process restrictions"
     * stores its override in the system property
     * persist.sys.fflag.override.settings_enable_monitor_phantom_procs, older builds in
     * Settings.Global (as Ratbox reads it).
     */
    private fun childProcessLimit(): Boolean? {
        if (Build.VERSION.SDK_INT < 31) return false
        val flag = getprop("persist.sys.fflag.override.settings_enable_monitor_phantom_procs").ifEmpty { null }
            ?: try { Settings.Global.getString(activity.contentResolver, "settings_enable_monitor_phantom_procs") } catch (e: Exception) { null }
        return when (flag) {
            "false" -> false
            "true" -> true
            else -> if (Build.VERSION.SDK_INT >= 34) true else null
        }
    }

    private fun getprop(name: String): String = try {
        val p = ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
    } catch (e: Exception) { "" }

    private fun tryStart(vararg intents: Intent) {
        for (i in intents) {
            try { activity.startActivity(i); return } catch (e: Exception) { /* next */ }
        }
    }
}
