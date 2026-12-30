package io.github.gbkorr.carapace

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.github.gbkorr.carapace.core.AdminAuth
import io.github.gbkorr.carapace.core.Sites
import io.github.gbkorr.carapace.core.StaticAssets
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.request.receiveText
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import org.json.JSONArray
import org.json.JSONObject
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

fun Application.carapaceRoutes(context: Context, paths: Paths, api: Api) {
    install(WebSockets) {
        pingPeriod = 30.seconds
        timeout = 90.seconds
        maxFrameSize = 16L * 1024 * 1024
    }
    // Before routing: the site port's connections get the sites and nothing else (SiteRoutes.kt);
    // everything of the app's own origin may be loaded only by its own pages (CORP: a page on the
    // site port is same-site but another origin, so no-cors loads of API answers fail too).
    intercept(ApplicationCallPipeline.Plugins) {
        if (api.peerOf(call).site) {
            serveSite(api, call)
            finish()
            return@intercept
        }
        call.response.header("Cross-Origin-Resource-Policy", "same-origin")
    }
    routing {
        pairRoute(api)
        apiRoutes(api)
        // The web UI (assets/web/, android/app/src/main/assets/web/README.md).
        val installed = try {
            @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (e: Exception) { 0L }
        val static = StaticAssets({ context.assets.open("web/$it") }, "${BuildConfig.VERSION_NAME}-$installed", Backends.webBrand)
        val serveStatic: suspend RoutingContext.() -> Unit = {
            val path = call.request.path()
            // The admin page (assets/web/admin/) is only for the app's own WebView (loopback).
            val adminPage = path == "/admin" || path.startsWith("/admin/")
            val hidden = adminPage && !AdminAuth.pageVisible(api.peerOf(call).address, call.request.headers[HttpHeaders.Host])
            val asset = if (hidden) null else static.lookup(path)
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Referrer-Policy", "no-referrer")
            // The sites' origin on the host the browser used (the file pane frames its pages).
            val site = api.sitePort()?.let { port -> Sites.hostOf(call.request.headers[HttpHeaders.Host])?.let { "${api.peerOf(call).scheme}://$it:$port" } }
            call.response.header("Content-Security-Policy", StaticAssets.csp(site))
            // No window handle between the app and pages it opens or that open it (a site, a file).
            call.response.header("Cross-Origin-Opener-Policy", "same-origin")
            when {
                asset == null -> call.respondText("Not found", status = HttpStatusCode.NotFound)
                static.notModified(call.request.headers[HttpHeaders.IfNoneMatch]) -> {
                    call.response.header(HttpHeaders.ETag, static.etag)
                    call.response.header(HttpHeaders.CacheControl, "no-cache")
                    call.respond(HttpStatusCode.NotModified)
                }
                else -> {
                    call.response.header(HttpHeaders.ETag, static.etag)
                    call.response.header(HttpHeaders.CacheControl, "no-cache")
                    call.respondBytes(asset.bytes, ContentType.parse(asset.contentType))
                }
            }
        }
        get("/admin") {
            if (!AdminAuth.pageVisible(api.peerOf(call).address, call.request.headers[HttpHeaders.Host]))
                return@get call.respondText("Not found", status = HttpStatusCode.NotFound)
            call.respondRedirect("/admin/")
        }
        // The backend's own pages (OpenCarapace: OpenRouter's sign-in callback, loopback only).
        api.admin.part?.pageRoutes(this, api)
        get("/", serveStatic)
        get("/{path...}", serveStatic)
        get("/api/ping") { call.respondText("carapace ${BuildConfig.VERSION_NAME}") }

        if (BuildConfig.DEBUG) {
            /*
             * Debug builds only: one reaper pass now, optionally with a tiny idle threshold
             * (tests/device/session-api-test.sh).
             *   POST /debug/reap?idleSeconds=N&only=ID,ID   → {"reaped":[{"id","reason"}]}
             * (only: limit the pass to those sessions; the storage cap then counts only them)
             */
            post("/debug/reap") {
                if (!authorized(call, api)) return@post
                val idleMs = call.request.queryParameters["idleSeconds"]?.toDoubleOrNull()?.let { (it * 1000).toLong() }
                val only = call.request.queryParameters["only"]?.split(',')?.filter { it.isNotEmpty() }?.toSet()
                val reaped = withContext(Dispatchers.IO) { api.manager.reap(idleMs, only) }
                val arr = JSONArray()
                reaped.forEach { arr.put(JSONObject().put("id", it.id).put("reason", it.reason)) }
                call.respondJson(JSONObject().put("reaped", arr))
            }

            /*
             * Debug builds only: freeze or thaw a session's Claude Code (and its whole guest) by
             * hand, for the concurrency experiments (needs memoryGuard on when it started, i.e.
             * --ratbox-freeze).   POST /debug/freeze?id=<session>&on=1|0 → {"ok": bool}
             */
            post("/debug/freeze") {
                if (!authorized(call, api)) return@post
                val id = call.request.queryParameters["id"] ?: return@post call.respondText("id?", status = HttpStatusCode.BadRequest)
                val on = call.request.queryParameters["on"] != "0"
                val c = Concurrency.instance ?: return@post call.respondText("no", status = HttpStatusCode.ServiceUnavailable)
                val ok = withContext(Dispatchers.IO) { if (on) c.freeze(id, "debug") else c.thaw(id, "debug") }
                call.respondJson(JSONObject().put("ok", ok))
            }

            /*
             * Debug builds only: run a shell command in the app's own process context (its
             * SELinux domain and seccomp filter, unlike run-as) for the spike's checks.
             *   POST /debug/exec?mode=session&id=<id>   body: a bash command, in that session
             *                                           (&env=tools: with the agent's tool env, AgentBackend.toolEnv)
             *   POST /debug/exec?mode=setup              body: a bash command, fake root on the rootfs
             *   POST /debug/exec?mode=park               the same with --ratbox-park
             *   POST /debug/exec?mode=raw                body: a sh command under `proot -l -0`, host paths
             * Header X-Carapace-Token: the API token (files/host/api-token).
             */
            post("/debug/exec") {
                if (!authorized(call, api)) return@post
                val cmd = call.receiveText()
                val timeout = call.request.queryParameters["timeout"]?.toLongOrNull() ?: 600
                val pb = when (call.request.queryParameters["mode"]) {
                    "session" -> Proot.sessionCommand(
                        paths, call.request.queryParameters["id"] ?: "debug", listOf("/bin/bash", "-c", cmd),
                        extraEnv = if (call.request.queryParameters["env"] == "tools") Backends.current.toolEnv else emptyMap(),
                        freezable = call.request.queryParameters["freeze"] == "1",
                    )
                    "setup" -> Proot.setupCommand(paths, listOf("/bin/bash", "-c", cmd))
                    // Fake root with --ratbox-park (for measuring parking).
                    "park" -> Proot.setupCommand(paths, listOf("/bin/bash", "-c", cmd), listOf("--ratbox-park"))
                    "raw" -> ProcessBuilder(
                        paths.proot.path, "--link2symlink", "-0", "/system/bin/sh", "-c", cmd
                    ).apply {
                        environment()["PROOT_LOADER"] = paths.prootLoader.path
                        environment()["PROOT_TMP_DIR"] = paths.prootTmp.also { it.mkdirs() }.path
                        directory(paths.files)
                    }
                    else -> return@post call.respondText("mode?", status = HttpStatusCode.BadRequest)
                }
                val out = withContext(Dispatchers.IO) { run(pb, timeout) }
                call.respondText(out)
            }
        }
    }
}

private suspend fun authorized(call: ApplicationCall, api: Api): Boolean {
    if (api.tokens.matches(call.request.headers["X-Carapace-Token"])) return true
    call.respondText("token", status = HttpStatusCode.Unauthorized)
    return false
}

private fun run(pb: ProcessBuilder, timeoutSeconds: Long): String {
    pb.redirectErrorStream(true)
    val p = pb.start()
    p.outputStream.close()
    val out = StringBuilder()
    // destroyForcibly closes the stream under a blocked read: an IOException here, not a crash of the app.
    val reader = Thread {
        try {
            p.inputStream.bufferedReader().use { r -> r.forEachLine { synchronized(out) { out.appendLine(it) } } }
        } catch (_: java.io.IOException) {}
    }
    reader.start()
    val done = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
    if (!done) p.destroyForcibly()
    reader.join(2000)
    synchronized(out) { out.append(if (done) "[exit ${p.exitValue()}]\n" else "[timeout]\n") }
    return out.toString()
}
