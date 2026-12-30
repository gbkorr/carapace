package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.core.LoginFlow
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Largest global CLAUDE.md the editor saves. */
const val CLAUDE_MD_MAX = 256 * 1024

/**
 * The admin API under /api/admin (android/README.md → Admin), behind adminPlugin: only the app's
 * own WebView reaches it. Nothing here ever returns the OAuth token.
 */
fun Route.adminRoutes(api: Api) {
    val a = api.admin
    val m = api.manager

    get("/status") {
        val info = a.info()
        val lan = info.optString("lanUrl", "").takeIf { it.isNotEmpty() }
        val now = api.clock()
        val stats = withContext(Dispatchers.IO) { api.stats.files() }
        call.respondJson(info
            .put("startedAt", a.startedAt).put("uptimeMs", now - a.startedAt).put("now", now)
            .put("pairUrl", lan?.let { pairUrl(it, api.tokens.get()) })
            .put("counts", m.counts())
            .put("concurrency", a.concurrency() ?: JSONObject.NULL)
            .put("openConnections", api.stats.openCount())
            .put("server", "running")
            .put("signedIn", a.signedIn)
            .put("auth", a.authJson())
            .put("login", a.login.snapshot())
            .put("stats", stats)
            .put("usage", api.usage?.adminJson()?.also { api.usageLooked() } ?: JSONObject.NULL)
            .put("system", withContext(Dispatchers.IO) { a.system?.statusJson(api.settings.get().claudeChannel) } ?: JSONObject.NULL)
            .also { a.part?.status(it) })
    }

    // ---- pairing ----
    post("/pairing/rotate") {
        val token = withContext(Dispatchers.IO) { api.tokens.rotate() }
        a.log("API token rotated (all devices unpaired)")
        val lan = a.info().optString("lanUrl", "").takeIf { it.isNotEmpty() }
        call.respondJson(JSONObject().put("rotated", true).put("pairUrl", lan?.let { pairUrl(it, token) }))
    }

    // ---- sessions (every client's) ----
    get("/sessions") {
        val arr = JSONArray()
        m.all().filter { !it.deleted && it.meta.owner != null }.sortedByDescending { it.meta.lastActivity }
            .forEach { arr.put(m.info(it).put("owner", it.meta.owner)) }
        call.respondJson(JSONObject().put("sessions", arr))
    }

    // ---- global CLAUDE.md ----
    get("/claude-md") {
        val f = a.globalClaudeMd
        val text = withContext(Dispatchers.IO) { if (f.isFile) f.readText() else "" }
        call.respondJson(JSONObject().put("text", text).put("mtime", if (f.isFile) f.lastModified() else 0))
    }
    put("/claude-md") {
        val body = jsonBody(call) ?: return@put
        val text = body.opt("text") as? String
            ?: return@put call.respondJson(JSONObject().put("error", "text: a string"), HttpStatusCode.BadRequest)
        if (text.toByteArray().size > CLAUDE_MD_MAX)
            return@put call.respondJson(JSONObject().put("error", "larger than ${CLAUDE_MD_MAX / 1024} KB"), HttpStatusCode.PayloadTooLarge)
        withContext(Dispatchers.IO) {
            // Written in place, not renamed over: sessions bind this file (proot binds by path,
            // so either works, but in place keeps the inode a running guest may hold open).
            a.globalClaudeMd.parentFile?.mkdirs()
            a.globalClaudeMd.writeText(text)
        }
        call.respondJson(JSONObject().put("saved", true).put("mtime", a.globalClaudeMd.lastModified()))
    }

    // ---- sign-in (claude setup-token) ----
    get("/login") { call.respondJson(loginState(a)) }
    post("/login/start") {
        val info = a.info()
        Backends.current.unavailable?.let { return@post call.respondJson(JSONObject().put("error", it), HttpStatusCode.Conflict) }
        if (!info.optBoolean("claudeInstalled"))
            return@post call.respondJson(JSONObject().put("error", "Claude Code isn't installed in the rootfs"), HttpStatusCode.Conflict)
        if (a.system?.ready() == false)
            return@post call.respondJson(JSONObject().put("error", "the Linux system is being installed"), HttpStatusCode.Conflict)
        withContext(Dispatchers.IO) { a.login.start() }
        call.respondJson(loginState(a))
    }
    post("/login/code") {
        val body = jsonBody(call) ?: return@post
        when (a.login.submit(body.optString("code", ""))) {
            LoginFlow.SubmitResult.OK -> call.respondJson(loginState(a))
            LoginFlow.SubmitResult.BAD_CODE -> call.respondJson(JSONObject().put("error", "the code looks wrong (paste the whole code)"), HttpStatusCode.BadRequest)
            LoginFlow.SubmitResult.NOT_WAITING -> call.respondJson(JSONObject().put("error", "not waiting for a code"), HttpStatusCode.Conflict)
        }
    }
    post("/login/cancel") {
        withContext(Dispatchers.IO) { a.login.cancel() }
        call.respondJson(loginState(a))
    }
    post("/login/reset") {
        a.login.reset()
        call.respondJson(loginState(a))
    }
    // ---- whether Anthropic still accepts the token (core/AuthState.kt) ----
    // The page asks when it opens; at most once a minute (unless the last check found nothing to
    // go on), so it never hammers the API. Free: GET /v1/models.
    post("/auth/check") {
        val check = a.checkToken
        if (check == null || !a.signedIn) return@post call.respondJson(loginState(a).put("checked", false))
        val due = a.auth?.checkDue(AUTH_CHECK_MIN_MS) != false
        if (due) withContext(Dispatchers.IO) { check() }
        call.respondJson(loginState(a).put("checked", due))
    }
    post("/signout") {
        a.part?.signingOut()
        val deleted = withContext(Dispatchers.IO) { a.oauthToken.delete().also { a.auth?.tokenChanged(); api.catalog.accountChanged(signedIn = false); api.usage?.accountChanged() } }
        val recycled = m.recycleIdle()
        a.log("signed out (token file deleted: $deleted); $recycled idle Claude Code processes ended")
        call.respondJson(loginState(a).put("recycled", recycled))
    }

    // ---- models: Claude Code's list under the owner's policy (core/Models.kt) ----
    get("/models") { call.respondJson(modelsState(api)) }
    post("/models/refresh") {
        withContext(Dispatchers.IO) { api.catalog.refresh() }
        call.respondJson(modelsState(api))
    }

    // ---- the Linux system (rootfs) and Claude Code (SystemSetup) ----
    get("/system") {
        val sys = a.system ?: return@get call.respondJson(JSONObject().put("error", "not available"), HttpStatusCode.NotFound)
        call.respondJson(withContext(Dispatchers.IO) { sys.statusJson(api.settings.get().claudeChannel) })
    }
    // ---- the Linux system: built on the phone (core/LinuxBuild.kt), updated in place (core/LinuxUpdate.kt) ----
    post("/rootfs/install") {
        // Reinstall (crash recovery: Claude Code isn't offered until it's done), or Retry of an
        // unfinished build, which resumes unless startOver.
        val body = jsonBody(call) ?: return@post
        systemAction(api, HttpStatusCode.Accepted) { it.reinstall(startOver = body.optBoolean("startOver", false)) }
    }
    post("/rootfs/cancel") { systemAction(api) { it.builder.cancel(); null } }
    post("/rootfs/reset") { systemAction(api) { it.builder.job.reset(); it.updater.job.reset(); null } }
    post("/rootfs/update") { systemAction(api, HttpStatusCode.Accepted) { it.updateNow() } }
    post("/claude/check") {
        val sys = a.system ?: return@post call.respondJson(JSONObject().put("error", "not available"), HttpStatusCode.NotFound)
        val installer = sys.claude ?: return@post call.respondJson(JSONObject().put("error", Backends.current.unavailable ?: "not available"), HttpStatusCode.Conflict)
        val channel = api.settings.get().claudeChannel
        try {
            withContext(Dispatchers.IO) { installer.check(channel) }
        } catch (e: Exception) {
            return@post call.respondJson(JSONObject().put("error", "couldn't check: ${e.message}"), HttpStatusCode.BadGateway)
        }
        call.respondJson(withContext(Dispatchers.IO) { sys.statusJson(channel) })
    }
    post("/claude/install") {
        val body = jsonBody(call) ?: return@post
        val version = body.optString("version", "").takeIf { it.isNotEmpty() }
        systemAction(api, HttpStatusCode.Accepted) {
            val installer = it.claude
            if (installer == null) Backends.current.unavailable ?: "not available"
            else if (!it.ready()) "the Linux system is being installed" else installer.start(api.settings.get().claudeChannel, version)
        }
    }
    post("/claude/cancel") { systemAction(api) { it.claude?.cancel(); null } }
    post("/claude/reset") { systemAction(api) { it.claude?.job?.reset(); null } }

    // ---- settings and stats ----
    get("/stats") {
        val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0
        call.respondJson(withContext(Dispatchers.IO) { api.stats.read(since) }.put("now", api.clock()))
    }
    get("/settings") { call.respondJson(api.settings.get().toJson()) }
    put("/settings") {
        val body = jsonBody(call) ?: return@put
        try {
            val before = api.settings.get()
            val after = api.settings.update(body)
            // A new model policy, or new Claude Code settings (autocompaction, the sub-agent cache
            // and limit), apply from each session's next Claude Code start: end the idle ones now
            // (as sign-in does) so their next turn uses them.
            if (before.models != after.models || before.defaultModel != after.defaultModel || before.disableSkills != after.disableSkills || before.olderModels != after.olderModels ||
                before.extra != after.extra ||
                before.autoCompactWindow != after.autoCompactWindow ||
                before.subagentCache1h != after.subagentCache1h || before.maxConcurrentSubagents != after.maxConcurrentSubagents) {
                val n = m.recycleIdle()
                a.log("model policy or Claude Code settings changed; $n idle Claude Code processes ended")
            }
            call.respondJson(after.toJson())
        } catch (e: IllegalArgumentException) {
            call.respondJson(JSONObject().put("error", e.message ?: "bad setting"), HttpStatusCode.BadRequest)
        }
    }

    // The backend's own admin routes (AgentBackend.server; OpenCarapace's OpenRouter sign-in and allowlist search).
    a.part?.adminRoutes(this, api)
}

/** Runs [action] (null = done, else why not → 409) and answers with the system state. */
private suspend fun io.ktor.server.routing.RoutingContext.systemAction(api: Api, ok: HttpStatusCode = HttpStatusCode.OK, action: (SystemSetup) -> String?) {
    val sys = api.admin.system ?: return call.respondJson(JSONObject().put("error", "not available"), HttpStatusCode.NotFound)
    val why = withContext(Dispatchers.IO) { action(sys) }
    if (why != null) return call.respondJson(JSONObject().put("error", why), HttpStatusCode.Conflict)
    call.respondJson(withContext(Dispatchers.IO) { sys.statusJson(api.settings.get().claudeChannel) }, ok)
}

private fun modelsState(api: Api) = api.policy().adminJson()
    .put("catalog", api.catalog.statusJson())
    .put("policy", JSONObject().put("defaultModel", api.settings.get().defaultModel ?: JSONObject.NULL)
        .put("models", api.settings.get().toJson().getJSONObject("models")))

/** The sign-in's state for the page (the login flow's, signed in, whether the provider still takes it). */
internal fun loginState(a: AdminContext) = a.login.snapshot().put("signedIn", a.signedIn).put("auth", a.authJson())

/** The admin page's token check runs at most this often. */
const val AUTH_CHECK_MIN_MS = 60_000L

fun pairUrl(lanUrl: String, token: String) = lanUrl.trimEnd('/') + "/pair?token=" + token

private suspend fun jsonBody(call: ApplicationCall): JSONObject? {
    val text = call.receiveText()
    if (text.isBlank()) return JSONObject()
    return try { JSONObject(text) } catch (e: Exception) {
        call.respondJson(JSONObject().put("error", "body: a JSON object"), HttpStatusCode.BadRequest); null
    }
}
