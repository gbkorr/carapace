package io.github.gbkorr.carapace

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import io.github.gbkorr.carapace.core.AuthState
import io.github.gbkorr.carapace.core.StaticAssets
import io.github.gbkorr.carapace.core.LinuxStateFile
import io.github.gbkorr.carapace.core.LinuxUpdater
import io.github.gbkorr.carapace.core.SettingsStore
import io.github.gbkorr.carapace.core.StatsStore
import io.github.gbkorr.carapace.core.TokenFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

/**
 * The host screen: always a WebView on the admin page (assets/web/admin/) at
 * http://127.0.0.1:8642/admin/, with the admin token as an HttpOnly cookie in the WebView's own
 * cookie store, and a JS bridge for Android-only actions (AdminBridge). No native
 * Start screen and no autostart; the server starts stopped and is started from the page.
 *
 * The page's static files come straight from the APK ([shouldInterceptRequest]), so it loads
 * whether the server runs or not. While it's stopped, the admin API is answered here too:
 * `GET /api/admin/status` with what the app knows without the server ([offlineStatus],
 * `"server": "stopped"`), every other call 503 `server_stopped`; the page greys out what needs
 * the server. Once the server runs, API calls go to it (same origin, so the cookie applies).
 */
class MainActivity : Activity() {
    private lateinit var root: FrameLayout
    private var web: WebView? = null
    private val handler = Handler(Looper.getMainLooper())
    /** The URL the WebView shows, kept for the bridge's origin check (read off the UI thread). */
    @Volatile var pageUrl: String? = null
        private set
    private val static by lazy {
        val installed = try {
            @Suppress("DEPRECATION") packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        } catch (e: Exception) { 0L }
        StaticAssets({ assets.open("web/$it") }, "${BuildConfig.VERSION_NAME}-$installed", Backends.webBrand)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        setContentView(root)
        createWebView()
        // No autostart: the server starts stopped; Start is on the page.
        if (savedInstanceState != null) web?.restoreState(savedInstanceState)
        if (web?.url == null) web?.let { loadAdmin(it) }
        startForTests(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startForTests(intent)
    }

    /** Debug builds only: `am start -n …/.MainActivity --ez start_server true` starts the server (the scripts in tests/device). */
    private fun startForTests(i: Intent?) {
        if (BuildConfig.DEBUG && i?.getBooleanExtra(EXTRA_START_SERVER, false) == true && !ServerService.running) startServer()
    }

    private fun createWebView() {
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        val w = WebView(this)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = true
        }
        if (Build.VERSION.SDK_INT >= 29) {
            @Suppress("DEPRECATION")
            w.settings.forceDark = WebSettings.FORCE_DARK_AUTO
        }
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (isAdminUrl(url)) return false
                // Anything else (links on the page) opens outside, never in this WebView.
                openExternal(url)
                return true
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                intercept(request)
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                pageUrl = url
            }
            override fun onPageFinished(view: WebView, url: String) {
                pageUrl = url
            }
            // Android's low-memory killer may kill the WebView's renderer (its own process, adj
            // ~200 with the app in the background). Unhandled, WebView then kills the whole app,
            // server and sessions included (seen on the BLU under memory pressure: "Render
            // process … kill (OOM or update) wasn't handled by all associated webviews, killing
            // application"). Drop the dead WebView instead; a new one loads when shown.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === web) dropWebView()
                else view.destroy()
                if (started) createWebView().also { web?.let { loadAdmin(it) } }
                return true
            }
        }
        // The page asks with its own in-page dialogs (js/dialog.js), never
        // alert/confirm, so no onJsAlert/onJsConfirm handling is needed (a stray one would show
        // the default client's native dialog).
        w.webChromeClient = WebChromeClient()
        w.addJavascriptInterface(AdminBridge(this), "carapaceAndroid")
        root.addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        web = w
    }

    /**
     * Requests to the app's own origin: static files from the APK (always); the admin API answered
     * here while the server is stopped. Anything else (and the API while it runs): the network.
     * Called on a WebView thread.
     */
    private fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val u = request.url
        if (u.scheme != "http" || u.host != "127.0.0.1" || u.port != ServerService.PORT) return null
        val path = u.path ?: "/"
        if (path.startsWith("/api/")) {
            if (ServerService.running || !path.startsWith("/api/admin/")) return null
            if (request.method == "GET") offlineRead(path, u)?.let { return json(200, it) }
            return json(503, JSONObject().put("error", "The server is stopped.").put("code", "server_stopped"))
        }
        if (path == "/admin") return null // the server redirects; the page is always loaded as /admin/
        val asset = static.lookup(path) ?: return null
        val type = asset.contentType.substringBefore(';').trim()
        val charset = if (asset.contentType.contains("charset=")) "utf-8" else null
        return WebResourceResponse(type, charset, 200, "OK", mapOf(
            "Content-Security-Policy" to StaticAssets.CSP, "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "no-referrer", "Cache-Control" to "no-cache",
        ), ByteArrayInputStream(asset.bytes))
    }

    private fun json(status: Int, o: JSONObject) = WebResourceResponse("application/json", "utf-8", status,
        if (status == 200) "OK" else "Service Unavailable", mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(o.toString().toByteArray()))

    /**
     * The admin API's reads the app answers by itself while the server is stopped: the status, and
     * the statistics (the monthly files, read as the server reads them), the
     * settings (read-only on the page) and the sessions (none live). Null: not one of them.
     */
    private fun offlineRead(path: String, u: Uri): JSONObject? = when (path) {
        "/api/admin/status" -> offlineStatus()
        "/api/admin/stats" -> {
            val since = u.getQueryParameter("since")?.toLongOrNull() ?: 0
            offlineStats().read(since).put("now", System.currentTimeMillis())
        }
        "/api/admin/settings" -> SettingsStore(Paths(this).settings).get().toJson()
        "/api/admin/sessions" -> JSONObject().put("sessions", JSONArray())
        else -> null
    }

    /** The statistics files, as ServerService's store (same months kept), for [offlineRead]. */
    private fun offlineStats(): StatsStore {
        val paths = Paths(this)
        val settings = SettingsStore(paths.settings)
        return StatsStore(paths.stats, keepMonths = { settings.get().statsKeepMonths })
    }

    /** The admin status without the server: what the page needs to show the setup checklist and the header. */
    private fun offlineStatus(): JSONObject {
        val paths = Paths(this)
        val rootfs = File(paths.rootfs, "usr/bin").isDirectory
        val claude = Backends.current.installed(paths)
        val auth = try { AuthState(File(paths.host, "auth.json"), paths.oauthToken).toJson() } catch (e: Exception) { JSONObject().put("rejected", false) }
        val idle = JSONObject().put("phase", "idle").put("running", false)
        return JSONObject().put("server", "stopped").put("version", BuildConfig.VERSION_NAME).put("debug", BuildConfig.DEBUG)
            .put("lanUrl", JSONObject.NULL).put("rootfsPresent", rootfs).put("claudeInstalled", claude)
            .put("signedIn", paths.oauthToken.isFile && paths.oauthToken.length() > 0).put("auth", auth)
            .put("stats", try { offlineStats().files() } catch (e: Exception) { JSONObject.NULL })
            .put("system", JSONObject()
                .put("rootfs", JSONObject().put("present", rootfs).put("info", SystemSetup.readInfo(paths.rootfs) ?: JSONObject.NULL)
                    .put("job", idle)
                    .put("update", LinuxStateFile(File(paths.host, "linux.json")).get(LinuxUpdater.SECTION) ?: JSONObject()))
                .put("claude", JSONObject().put("installed", claude).put("job", idle).put("auto", JSONObject.NULL)
                    .put("version", Backends.current.storedVersion(paths) ?: JSONObject.NULL)))
    }

    override fun onResume() {
        super.onResume()
        // Coming back from Settings: the checklist re-reads the state.
        web?.evaluateJavascript("window.carapaceAdmin && window.carapaceAdmin.onResume()", null)
    }

    private var started = false
    /**
     * The WebView's renderer is a process of its own (~140 MB RSS on the BLU, plus ~50 MB of
     * graphics in the app): after [RELEASE_WEBVIEW_MS] in the background it's let go, so the
     * sessions get that memory, and a new one loads when the app is opened again.
     */
    private val releaseWeb = Runnable { if (!started) dropWebView() }

    override fun onStart() {
        super.onStart()
        started = true
        handler.removeCallbacks(releaseWeb)
        if (web == null && ::root.isInitialized) { createWebView(); web?.let { loadAdmin(it) } }
    }

    override fun onStop() {
        started = false
        handler.postDelayed(releaseWeb, RELEASE_WEBVIEW_MS)
        super.onStop()
    }

    private fun dropWebView() {
        val w = web ?: return
        web = null
        root.removeView(w)
        w.removeJavascriptInterface("carapaceAndroid")
        w.destroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web?.saveState(outState)
    }

    override fun onDestroy() {
        handler.removeCallbacks(releaseWeb)
        web?.let { it.removeJavascriptInterface("carapaceAndroid"); it.destroy() }
        web = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun loadAdmin(w: WebView) {
        val token = TokenFile(Paths(this).adminToken).get()
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setCookie(ORIGIN, "$ADMIN_COOKIE=$token; Path=/; HttpOnly; SameSite=Strict")
        cm.flush()
        w.loadUrl(ADMIN_URL)
    }

    fun startServer() {
        startForegroundService(Intent(this, ServerService::class.java))
    }

    fun stopServer() {
        startService(Intent(this, ServerService::class.java).setAction(ServerService.ACTION_STOP))
    }

    fun openExternal(url: String) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https" && uri.scheme != "http") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: Exception) { /* no browser */ }
    }

    companion object {
        const val ORIGIN = "http://127.0.0.1:${ServerService.PORT}"
        const val ADMIN_URL = "$ORIGIN/admin/"
        const val EXTRA_START_SERVER = "start_server"
        /** How long the app is in the background before the admin page's WebView is let go. */
        const val RELEASE_WEBVIEW_MS = 2 * 60_000L

        fun isAdminUrl(url: String?): Boolean = url != null && url.startsWith(ADMIN_URL)
    }
}
