package io.github.gbkorr.carapace

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.github.gbkorr.carapace.core.AuthState
import io.github.gbkorr.carapace.core.LoginFlow
import io.github.gbkorr.carapace.core.TokenCheck
import io.github.gbkorr.carapace.core.SessionManager
import io.github.gbkorr.carapace.core.ModelCatalogStore
import io.github.gbkorr.carapace.core.SettingsStore
import io.github.gbkorr.carapace.core.SlotGate
import io.github.gbkorr.carapace.core.StatsStore
import io.github.gbkorr.carapace.core.TokenFile
import io.github.gbkorr.carapace.core.Peer
import io.github.gbkorr.carapace.core.TlsFront
import io.github.gbkorr.carapace.core.TlsIdentity
import io.github.gbkorr.carapace.core.UsageReading
import io.github.gbkorr.carapace.core.UsageTracker
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * Keeps the LAN server running: a foreground service (its notification is what keeps Android
 * from killing the app) holding a CPU and a Wi-Fi wake lock while it serves.
 */
class ServerService : Service() {
    private var server: EmbeddedServer<*, *>? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var scope: CoroutineScope? = null
    private var manager: SessionManager? = null
    private var login: LoginFlow? = null
    private var concurrency: Concurrency? = null
    private var front: TlsFront? = null
    /** The site port's front (static sites; null if the port couldn't be bound). */
    private var siteFront: TlsFront? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification())
        if (server == null) start()
        return START_STICKY
    }

    private fun start() {
        val paths = Paths(this)
        val tokens = TokenFile(paths.apiToken)
        tokens.get()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope = it }
        val settings = SettingsStore(paths.settings)
        val stats = StatsStore(paths.stats, keepMonths = { settings.get().statsKeepMonths })
        // The flavor's agent (Backends.kt): Claude Code, or the other flavor's.
        val backend = Backends.current
        backend.removeScratchSessions(paths) // left by a crash mid-sign-in or mid-discovery
        SystemSetup.removeCheckSessions(paths)
        val catalog = ModelCatalogStore(File(paths.host, "models.json"), discover = { backend.discoverModels(paths) },
            log = { Log.i(TAG, it) }, listModels = { backend.listModels(paths) }, builtin = backend.builtinCatalog,
            view = { s, c -> backend.catalogFor(s, c) }, refuse = backend::refuseModel)
        // The sign-in: Claude's OAuth token, or the backend's credential.
        val credential = backend.credentialFile(paths)
        val auth = AuthState(File(paths.host, "auth.json"), credential, log = { Log.i(TAG, it) })
        // The backend's own part of the server (routes, status; OpenCarapace's OpenRouter sign-in).
        val part = backend.server(ServerDeps(paths, credential, auth, recycleIdle = { manager?.recycleIdle() ?: 0 }, log = { Log.i(TAG, it) }))
        val checkToken = { TokenCheck.run(auth, backend::credentialVerdict) { backend.checkCredential(paths) } }
        val concurrency = Concurrency(paths, settings::get).also { concurrency = it }
        // Plan usage and the browsers' shares (core/Usage.kt): the reading and rate from usage.json,
        // the last 5 hours of turns from the stats.
        // A backend without plan windows (OpenCarapace: token counts only) has no tracker.
        val usage = if (!backend.planUsage) null else UsageTracker(File(paths.host, "usage.json"), settings::get, log = { Log.i(TAG, it) }, record = { stats.appendUsage(it) })
        try { usage?.load(stats.read(System.currentTimeMillis() - 6 * 3_600_000L).getJSONArray("turns")) } catch (e: Exception) { Log.w(TAG, "usage: $e") }
        val probeUsage: () -> Unit = {
            val (code, headers) = backend.probeUsage(paths)
            val r = UsageReading.fromHeaders(headers, System.currentTimeMillis())
            if (r != null) usage?.noteReading(r)
            Log.i(TAG, "usage probe: HTTP $code, ${r?.let { "5h ${it.fiveHour?.percent} %, 7d ${it.sevenDay?.percent} %" } ?: "no reading"}")
        }
        val gate = SlotGate(
            maxConcurrent = { settings.get().turnsLimit(concurrency.phone) },
            minFreeMb = { settings.get().minFreeMemMb },
            memAvailableMb = { SlotGate.memAvailableMb() },
        )
        val manager = SessionManager(
            paths.sessions, settings::get, backend.launcher(paths, freezable = { settings.get().memoryGuard }), gate, stats, scope,
            command = backend.command,
            hooks = concurrency,
            log = { Log.i(TAG, it) },
            models = { catalog.policy(settings.get()) },
            onClaudeVersion = { catalog.noteClaudeVersion(it) },
            auth = auth,
            onModelRefused = { m, why -> Thread({ catalog.markRefused(m, why) }, "carapace-models-refused").apply { isDaemon = true }.start() },
            phone = { concurrency.phone },
            usage = usage,
            unavailable = { backend.unavailable },
            agentName = backend.agentName,
        ).also { manager = it }
        manager.load()
        concurrency.manager = manager
        concurrency.start()
        // Is the saved sign-in still accepted? (Free: lists models with it; core/AuthState.kt.)
        if (credential.isFile) scope.launch { val v = checkToken(); Log.i(TAG, "token check: ${v.javaClass.simpleName}") }
        // No list from Claude Code yet, or no older versions from the API: ask (free) in the background.
        val noOlder = catalog.catalog.older == null && paths.oauthToken.isFile
        if ((!catalog.hasFile || noOlder || backend.catalogStale(catalog.catalog)) && backend.installed(paths)) scope.launch { catalog.refresh() }
        // The reaper: idle deletion and the storage cap (core/ReapPolicy.kt).
        scope.launch {
            while (isActive) {
                try { manager.reap() } catch (e: Exception) { Log.w(TAG, "reap: $e") }
                delay(REAP_INTERVAL_MS)
            }
        }
        val login = LoginFlow(
            backend.loginLauncher(paths),
            saveToken = { t ->
                backend.saveCredential(paths, t)
                auth.tokenChanged()
                // Perhaps another account: which models it may use is asked again (free), and its plan's usage.
                catalog.accountChanged(signedIn = true)
                usage?.accountChanged()
                val n = manager.recycleIdle()
                Log.i(TAG, "signed in; $n idle Claude Code processes ended")
            },
            cleanup = { backend.removeScratchSessions(paths) },
            log = { Log.i(TAG, it) },
        ).also { login = it }
        val system = SystemSetup(paths, assets, manager, login, catalog, channel = { settings.get().claudeChannel }, log = { Log.i(TAG, it) }).also { it.startup(); setup = it }
        val tls = Tls(TlsIdentity(File(paths.host, "tls"), ips = { Network.lanAddresses() }, log = { Log.i(TAG, it) }))
        val admin = AdminContext(
            token = TokenFile(paths.adminToken), login = login,
            globalClaudeMd = backend.instructions(paths), oauthToken = credential,
            startedAt = System.currentTimeMillis(),
            info = {
                JSONObject().put("version", BuildConfig.VERSION_NAME).put("debug", BuildConfig.DEBUG)
                    .put("lanUrl", Network.url(this, https = tls.context != null && !settings.get().plainHttp))
                    .put("tls", tls.json(settings.get().plainHttp))
                    .put("rootfsPresent", File(paths.rootfs, "usr/bin").isDirectory)
                    .put("claudeInstalled", backend.installed(paths))
                    .put("appName", BuildConfig.APP_NAME).put("backend", backend.id)
                    .put("agentUnavailable", backend.unavailable ?: JSONObject.NULL)
            },
            log = { Log.i(TAG, it) },
            system = system,
            concurrency = { concurrency.statusJson() },
            auth = auth,
            checkToken = checkToken,
            part = part,
        )
        val api = Api(manager, settings, stats, tokens, admin, catalog, peerOf = { call ->
            val addr = call.request.local.remoteAddress
            val port = call.request.local.remotePort
            front?.peer(addr, port)?.takeIf { it != Peer.UNKNOWN } ?: siteFront?.peer(addr, port) ?: Peer.UNKNOWN
        }, usage = usage, probeUsage = probeUsage, sitePort = { siteFront?.localPort?.takeIf { it > 0 } })
        // HTTP on loopback only, on a port of the kernel's choosing; the LAN port is the front's
        // (core/TlsFront.kt: TLS, the redirect, and who each connection really is).
        val http = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            carapaceRoutes(this@ServerService, paths, api)
        }.start(wait = false)
        server = http
        val backendPort = runBlocking { http.engine.resolvedConnectors().first().port }
        front = TlsFront(PORT, backendPort = { backendPort }, tls = { tls.context }, plainHttp = { settings.get().plainHttp },
            log = { Log.i(TAG, it) }).also { it.start() }
        // Static sites: the same backend, its connections marked as the site port's.
        siteFront = try {
            TlsFront(SITE_PORT, backendPort = { backendPort }, tls = { tls.context }, plainHttp = { settings.get().plainHttp },
                log = { Log.i(TAG, it) }, site = true).also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "sites: can't listen on port $SITE_PORT: $e")
            null
        }
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "carapace:server").apply { acquire() }
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "carapace:server").apply { acquire() }
        startedAt = System.currentTimeMillis()
        running = true
        Log.i(TAG, "serving on port $PORT")
    }

    override fun onDestroy() {
        front?.stop()
        front = null
        siteFront?.stop()
        siteFront = null
        server?.stop(500, 2000)
        server = null
        login?.shutdown()
        login = null
        setup?.stop()
        setup = null
        concurrency?.stop()
        concurrency = null
        manager?.shutdown()
        manager = null
        scope?.cancel()
        scope = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        running = false
        Log.i(TAG, "stopped")
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Server", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_carapace)
            .setColor(getColor(R.color.brand_accent))
            .setContentTitle("${BuildConfig.APP_NAME} is serving")
            .setContentText(Network.url(this, https = !SettingsStore(Paths(this).settings).get().plainHttp) ?: "No Wi-Fi address")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        const val TAG = "carapace"
        /** The LAN port (per flavor: 8642 Carapace, 8644 OpenCarapace). */
        const val PORT = BuildConfig.PORT
        /** Static sites (core/Sites.kt). */
        const val SITE_PORT = io.github.gbkorr.carapace.core.Sites.SITE_PORT
        const val CHANNEL = "server"
        const val NOTIFICATION_ID = 1
        const val REAP_INTERVAL_MS = 5 * 60 * 1000L
        const val ACTION_STOP = "${BuildConfig.APPLICATION_ID}.STOP"
        @Volatile var running = false
        @Volatile var setup: SystemSetup? = null
        @Volatile var startedAt = 0L
    }
}

/** The certificate and the TLS context made from it, once per server start (core/TlsCert.kt). */
class Tls(identity: TlsIdentity) {
    private val loaded = try { identity.get() } catch (e: Exception) { Log.w(ServerService.TAG, "tls: no certificate: ${e.javaClass.simpleName}: ${e.message}"); null }
    private var error: String? = if (loaded == null) "couldn't make the certificate" else null
    /** Null: no HTTPS (plain HTTP only, reported on the admin page). */
    val context: javax.net.ssl.SSLContext? = try { loaded?.sslContext() } catch (e: Exception) {
        Log.w(ServerService.TAG, "tls: ${e.javaClass.simpleName}: ${e.message}"); error = "couldn't use the certificate"; null
    }

    fun json(plainHttp: Boolean): JSONObject = JSONObject()
        .put("https", context != null && !plainHttp)
        .put("plainHttp", plainHttp)
        .put("fingerprint", loaded?.fingerprint ?: JSONObject.NULL)
        .put("notAfter", loaded?.notAfter ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL)
}
