package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.core.AdminAuth
import io.github.gbkorr.carapace.core.AuthState
import io.github.gbkorr.carapace.core.TokenCheck
import io.github.gbkorr.carapace.core.LoginFlow
import io.github.gbkorr.carapace.core.ModelCatalogStore
import io.github.gbkorr.carapace.core.ModelRefused
import io.github.gbkorr.carapace.core.SlashCommands
import io.github.gbkorr.carapace.core.PathError
import io.github.gbkorr.carapace.core.PromptResult
import io.github.gbkorr.carapace.core.SafePath
import io.github.gbkorr.carapace.core.FdInputStream
import io.github.gbkorr.carapace.core.FileSys
import io.github.gbkorr.carapace.core.WorkTree
import io.github.gbkorr.carapace.core.Session
import io.github.gbkorr.carapace.core.SessionManager
import io.github.gbkorr.carapace.core.SettingsStore
import io.github.gbkorr.carapace.core.StatsStore
import io.github.gbkorr.carapace.core.TokenFile
import io.github.gbkorr.carapace.core.Peer
import io.github.gbkorr.carapace.core.Trees
import io.github.gbkorr.carapace.core.UsageTracker
import io.github.gbkorr.carapace.core.CookieHeader
import io.github.gbkorr.carapace.core.FetchMetadata
import io.github.gbkorr.carapace.core.Sites
import io.ktor.server.response.respond
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.defaultForFilePath
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.path
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.SecureRandom
import java.util.Base64

/** What the HTTP API works on (android/README.md documents it). */
class Api(
    val manager: SessionManager,
    val settings: SettingsStore,
    val stats: StatsStore,
    /** The API token (pairing); rotated by "Unpair all devices". */
    val tokens: TokenFile,
    val admin: AdminContext,
    /** The models Claude Code offers (core/Models.kt); the policy is in [settings]. */
    val catalog: ModelCatalogStore,
    val clock: () -> Long = System::currentTimeMillis,
    /** How /work is opened (core/WorkTree.kt). */
    val fileSys: FileSys = AndroidFileSys,
    /** Who a call really comes from, and whether over TLS (core/TlsFront.kt: the HTTP server only sees loopback). */
    val peerOf: (ApplicationCall) -> Peer = { Peer.UNKNOWN },
    /** Plan usage and the browsers' shares (core/Usage.kt); null in tests without it. */
    val usage: UsageTracker? = null,
    /** Reads the plan's usage between turns (the header probe; at most every 5 min, only when stale: [UsageTracker.claimProbe]). */
    val probeUsage: () -> Unit = {},
    /** The static sites' port (core/Sites.kt), null while it isn't served. */
    val sitePort: () -> Int? = { null },
) {
    fun policy() = catalog.policy(settings.get())
    fun workTree(s: Session) = WorkTree(fileSys, s.workDir)

    /** Someone is looking at the usage: refresh it if it's stale (in the background; free but for a 1-token request). */
    fun usageLooked() {
        val u = usage ?: return
        if (admin.signedInOk && u.claimProbe()) Thread({ try { probeUsage() } catch (e: Exception) { admin.log("usage probe: $e") } }, "carapace-usage-probe")
            .apply { isDaemon = true }.start()
    }

    /** The refusal for a prompt over [client]'s share, or with the plan at its limit: `{error, code, usage}`. */
    fun usageRefusal(client: String, plan: Boolean): JSONObject {
        val u = usage?.browserJson(client) ?: JSONObject()
        return JSONObject().put("error", usageMessage(u, plan)).put("code", if (plan) "plan_limit" else "usage_limit").put("usage", u)
    }
}

/** "2h 13m", "45m", "3d 4h", "under a minute" (the web UI's js/usage.js inText). */
fun fmtIn(ms: Long): String {
    val m = Math.ceil(ms / 60_000.0).toLong()
    return when {
        m <= 0 -> "under a minute"
        m < 60 -> "${m}m"
        m < 48 * 60 -> "${m / 60}h ${"%02d".format(m % 60)}m"
        else -> "${m / (24 * 60)}d ${(m / 60) % 24}h"
    }
}

/**
 * The words of a usage refusal (the web UI writes its own with the local reset time).
 * The plan at its limit reads like this device being out of usage, with the reset of
 * the window that's full (the week's for the weekly limit).
 */
fun usageMessage(u: JSONObject, plan: Boolean): String {
    val now = u.optLong("now", System.currentTimeMillis())
    val at = if (plan) u.optJSONObject("plan")?.optLong("resetsAt") else u.optJSONObject("fiveHour")?.optLong("resetsAt")
    val week = plan && u.optJSONObject("plan")?.optString("window") == "seven_day"
    val why = if (plan) " (the Claude plan's ${if (week) "weekly" else "5-hour"} limit is reached)" else ""
    return "This device has used up its usage$why; " + (if (at != null && at > now) "it resets in ${fmtIn(at - now)}." else "it resets when the plan's window does.")
}

/** What the admin API (the app's own page) works on besides the session manager. */
class AdminContext(
    /** Only the app's WebView has it (core/AdminAuth.kt). */
    val token: TokenFile,
    val login: LoginFlow,
    val globalClaudeMd: File,
    val oauthToken: File,
    val startedAt: Long,
    /** {version, lanUrl (or null), rootfsPresent, claudeInstalled}. */
    val info: () -> JSONObject,
    val log: (String) -> Unit = {},
    /** The Linux system and Claude Code: their builds, updates and installs (null in tests). */
    val system: SystemSetup? = null,
    /** Execution slots, background jobs and the memory guard now (Concurrency.statusJson; null in tests). */
    val concurrency: () -> JSONObject? = { null },
    /** Whether Anthropic still accepts the token (core/AuthState.kt; null in tests). */
    val auth: AuthState? = null,
    /** The free token check (TokenCheck.run with the HTTP request; null in tests). */
    val checkToken: (() -> TokenCheck.Verdict)? = null,
    /** The backend's own part of the server (AgentBackend.server: its routes and status); null: none. */
    val part: BackendServer? = null,
) {
    /** A token file is there (it may still have been revoked: [auth]). */
    val signedIn: Boolean get() = oauthToken.isFile && oauthToken.length() > 0
    /** Signed in and not refused by Anthropic as far as we know. */
    val signedInOk: Boolean get() = signedIn && auth?.rejected != true
    fun authJson(): JSONObject = auth?.toJson() ?: JSONObject().put("rejected", false)
}

// Per flavor (carapace_*, opencarapace_*): cookies are per host, not port, so two apps on one
// phone paired with one browser must not share names (app/build.gradle → brand).
val TOKEN_COOKIE = "${BuildConfig.COOKIE_PREFIX}_token"
val CLIENT_COOKIE = "${BuildConfig.COOKIE_PREFIX}_client"
const val TOKEN_HEADER = "X-Carapace-Token"
const val CLIENT_HEADER = "X-Carapace-Client"
val ADMIN_COOKIE = "${BuildConfig.COOKIE_PREFIX}_admin"
const val ADMIN_HEADER = "X-Carapace-Admin"
private val CLIENT_RE = Regex("[A-Za-z0-9_-]{8,64}")
private val ClientKey = AttributeKey<String>("carapaceClient")
private val random = SecureRandom()

val ApplicationCall.client: String get() = attributes[ClientKey]

private fun newClientId(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(18).also { random.nextBytes(it) })

/** Secure over HTTPS, so a browser never sends it over plain HTTP. */
private fun cookie(name: String, value: String, secure: Boolean) = Cookie(
    name, value, encoding = CookieEncoding.RAW, maxAge = 400 * 24 * 3600, path = "/",
    secure = secure, httpOnly = true, extensions = mapOf("SameSite" to "Strict"),
)

/** The client id from the header or cookie, or a new one (set as a cookie). */
private fun ensureClient(call: ApplicationCall, secure: Boolean): String = clientOf(call, secure).first

/**
 * Every value of cookie [name] the request carries (core/Sites.kt's CookieHeader): a page on the
 * site port can add cookies of the same name for longer paths, which browsers send first.
 */
private fun cookieValues(call: ApplicationCall, name: String): List<String> =
    CookieHeader.values(call.request.headers.getAll(HttpHeaders.Cookie) ?: emptyList(), name)

/** The pairing token from the header, or any `carapace_token` cookie that matches (one a page added can't hide the real one). */
internal fun pairedToken(call: ApplicationCall, tokens: TokenFile): Boolean {
    call.request.headers[TOKEN_HEADER]?.let { return tokens.matches(it) }
    return cookieValues(call, TOKEN_COOKIE).any { tokens.matches(it) }
}

/** The client id from the cookies: the last valid one (the app's own, `Path=/`, comes after any a page added for a longer path). */
internal fun cookieClient(call: ApplicationCall): String? = cookieValues(call, CLIENT_COOKIE).lastOrNull { CLIENT_RE.matches(it) }

/** The client id and whether it's a browser's (the cookie; false: a script's own `X-Carapace-Client` header). */
private fun clientOf(call: ApplicationCall, secure: Boolean): Pair<String, Boolean> {
    call.request.headers[CLIENT_HEADER]?.takeIf { CLIENT_RE.matches(it) }?.let { return it to false }
    cookieClient(call)?.let { return it to true }
    return newClientId().also { call.response.cookies.append(cookie(CLIENT_COOKIE, it, secure)) } to true
}

/**
 * Who a site request is: the client that may see sites, or null (not paired).
 * A script's `X-Carapace-Client` counts only with the token in its header too, so a page can't
 * claim another client's id next to the owner's cookies.
 */
internal fun siteClient(call: ApplicationCall, tokens: TokenFile): String? {
    val headerToken = call.request.headers[TOKEN_HEADER]
    if (headerToken != null) {
        if (!tokens.matches(headerToken)) return null
        call.request.headers[CLIENT_HEADER]?.takeIf { CLIENT_RE.matches(it) }?.let { return it }
        return cookieClient(call)
    }
    if (!cookieValues(call, TOKEN_COOKIE).any { tokens.matches(it) }) return null
    return cookieClient(call)
}

/**
 * A cross-origin request (a page elsewhere, or a sandboxed file from /work: Origin "null"). The
 * scheme counts too: with HTTPS on, a page at http:// on the same host and port (one a machine
 * on the network made up) is another origin.
 */
private fun crossOrigin(call: ApplicationCall, peer: Peer): Boolean {
    val origin = call.request.headers[HttpHeaders.Origin] ?: return false
    val host = call.request.headers[HttpHeaders.Host] ?: return true
    val o = try { URI(origin) } catch (e: Exception) { return true }
    if (!peer.scheme.equals(o.scheme, ignoreCase = true)) return true
    val oh = (o.host ?: return true) + if (o.port > 0) ":${o.port}" else ""
    return !oh.equals(host, ignoreCase = true)
}

/** Runs the handler before routing and stops the call if it responded. */
private object CheckHook : Hook<suspend (ApplicationCall) -> Unit> {
    override fun install(pipeline: ApplicationCallPipeline, handler: suspend (ApplicationCall) -> Unit) {
        pipeline.intercept(ApplicationCallPipeline.Plugins) {
            handler(call)
            if (call.response.isCommitted) finish()
        }
    }
}

fun isAdminPath(path: String) = path == "/api/admin" || path.startsWith("/api/admin/")

/** Every /api call but the admin API: the token (header or cookie), same origin, and a client id. */
private fun authPlugin(api: Api) = createRouteScopedPlugin("CarapaceAuth") {
    on(CheckHook) { call ->
        val path = call.request.path()
        if (path == "/api/ping") return@on // liveness, no secrets
        if (isAdminPath(path)) return@on // adminPlugin
        val peer = api.peerOf(call)
        when {
            !pairedToken(call, api.tokens) -> call.respondJson(error("token"), HttpStatusCode.Unauthorized)
            crossOrigin(call, peer) -> call.respondJson(error("cross-origin request"), HttpStatusCode.Forbidden)
            // A page of the site port (same-site) or a sandboxed file (cross-site), even without an Origin (no-cors GETs, navigations).
            !FetchMetadata.allowed(call.request.headers["Sec-Fetch-Site"]) -> call.respondJson(error("cross-site request"), HttpStatusCode.Forbidden)
            else -> {
                val (client, browser) = clientOf(call, peer.https)
                call.attributes.put(ClientKey, client)
                // A paired device counts in the usage split (core/Usage.kt); a script's own header doesn't.
                if (browser) api.usage?.noteBrowser(client)
            }
        }
    }
}

/**
 * The admin API: from loopback only, with the admin token (core/AdminAuth.kt), same origin.
 * The API token isn't accepted here, so a paired browser can't use it.
 */
private fun adminPlugin(api: Api) = createRouteScopedPlugin("CarapaceAdmin") {
    on(CheckHook) { call ->
        val given = call.request.headers[ADMIN_HEADER] ?: call.request.cookies[ADMIN_COOKIE, CookieEncoding.RAW]
        val peer = api.peerOf(call)
        val d = AdminAuth.decide(peer.address, call.request.headers[HttpHeaders.Host], given, api.admin.token.get())
        call.response.header(HttpHeaders.CacheControl, "no-store")
        when {
            d == AdminAuth.Decision.NOT_FOUND -> call.respondJson(error("not found"), HttpStatusCode.NotFound)
            d == AdminAuth.Decision.FORBIDDEN -> call.respondJson(error("admin token"), HttpStatusCode.Forbidden)
            crossOrigin(call, peer) -> call.respondJson(error("cross-origin request"), HttpStatusCode.Forbidden)
            !FetchMetadata.allowed(call.request.headers["Sec-Fetch-Site"]) -> call.respondJson(error("cross-site request"), HttpStatusCode.Forbidden)
        }
    }
}

private fun error(msg: String) = JSONObject().put("error", msg)
private fun error(msg: String, code: String) = JSONObject().put("error", msg).put("code", code)

const val MAINTENANCE_MESSAGE = "${BuildConfig.APP_NAME} is reinstalling its Linux system (about 20 minutes): try again later."
const val MODEL_DISABLED_MESSAGE = "This session's model has been turned off for ${BuildConfig.APP_NAME} sessions: continue in a new session."

suspend fun ApplicationCall.respondJson(o: Any, status: HttpStatusCode = HttpStatusCode.OK) =
    respondText(o.toString(), ContentType.Application.Json, status)

private suspend fun ApplicationCall.jsonBody(): JSONObject? {
    val text = receiveText()
    if (text.isBlank()) return JSONObject()
    return try { JSONObject(text) } catch (e: Exception) { respondJson(error("body: a JSON object"), HttpStatusCode.BadRequest); null }
}

/** The pairing link (the admin page shows it as a QR code): sets the token and client cookies. */
fun Route.pairRoute(api: Api) {
    get("/pair") {
        if (!api.tokens.matches(call.request.queryParameters["token"]))
            return@get call.respondText("Wrong or missing pairing token.", status = HttpStatusCode.Unauthorized)
        val peer = api.peerOf(call)
        call.response.cookies.append(cookie(TOKEN_COOKIE, api.tokens.get(), peer.https))
        val client = ensureClient(call, peer.https)
        api.stats.appendConnection(JSONObject().put("event", "pair").put("client", client)
            .put("remote", peer.address).put("time", api.clock()))
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondRedirect("/")
    }
}

fun Route.apiRoutes(api: Api) = route("/api") {
    install(authPlugin(api))
    val m = api.manager

    get("/whoami") {
        call.respondJson(JSONObject().put("client", call.client).put("sitePort", api.sitePort() ?: JSONObject.NULL))
    }

    // ---- plan usage: the 5-hour and weekly windows, this browser's use and share (core/Usage.kt) ----
    get("/usage") {
        val u = api.usage ?: return@get call.respondJson(error("not available"), HttpStatusCode.NotFound)
        u.noteRemote(call.client, api.peerOf(call).address)
        api.usageLooked()
        call.respondJson(u.browserJson(call.client))
    }

    // ---- models (the ones the owner allows, core/Models.kt) ----
    get("/models") { call.respondJson(api.policy().publicJson()) }

    // ---- sessions ----
    get("/sessions") {
        val arr = JSONArray()
        m.list(call.client).forEach { arr.put(m.info(it)) }
        call.respondJson(JSONObject().put("sessions", arr))
    }
    post("/sessions") {
        val body = call.jsonBody() ?: return@post
        val model = body.opt("model").takeIf { it != null && it != JSONObject.NULL }
        val effort = body.opt("effort").takeIf { it != null && it != JSONObject.NULL }
        if ((model != null && model !is String) || (effort != null && effort !is String))
            return@post call.respondJson(error("model and effort: strings", "bad_request"), HttpStatusCode.BadRequest)
        val choice = try { api.policy().choose(model as String?, effort as String?) } catch (e: ModelRefused) {
            return@post call.respondJson(error(e.message ?: "model not allowed", "model_not_allowed"), HttpStatusCode.BadRequest)
        }
        val prompt = body.optString("prompt", "")
        if (SlashCommands.command(prompt) != null)
            return@post call.respondJson(error(SlashCommands.MESSAGE, "slash_command"), HttpStatusCode.BadRequest)
        val s = m.create(call.client, body.optString("title", "").takeIf { it.isNotBlank() }, choice.model, choice.effort)
        val started = prompt.isNotBlank() && m.prompt(s, prompt, call.client) == PromptResult.STARTED
        call.respondJson(m.info(s).put("started", started), HttpStatusCode.Created)
    }
    get("/sessions/{id}") {
        val s = session(api) ?: return@get
        val size = withContext(Dispatchers.IO) { Trees.size(s.dir.toPath()) }
        call.respondJson(m.info(s).put("sizeBytes", size))
    }
    delete("/sessions/{id}") {
        val s = session(api) ?: return@delete
        withContext(Dispatchers.IO) { m.delete(s, "client") }
        call.respondJson(JSONObject().put("deleted", true))
    }
    post("/sessions/{id}/prompt") {
        val s = session(api) ?: return@post
        val body = call.jsonBody() ?: return@post
        when (m.prompt(s, body.optString("text", ""), call.client)) {
            PromptResult.STARTED -> call.respondJson(JSONObject().put("turn", s.turn), HttpStatusCode.Accepted)
            PromptResult.BUSY -> call.respondJson(error("busy"), HttpStatusCode.Conflict)
            PromptResult.EMPTY -> call.respondJson(error("empty prompt"), HttpStatusCode.BadRequest)
            PromptResult.GONE -> call.respondJson(error("no such session"), HttpStatusCode.NotFound)
            PromptResult.SLASH_COMMAND -> call.respondJson(error(SlashCommands.MESSAGE, "slash_command"), HttpStatusCode.BadRequest)
            PromptResult.MODEL_DISABLED -> call.respondJson(error(MODEL_DISABLED_MESSAGE, "model_disabled"), HttpStatusCode.Conflict)
            PromptResult.MAINTENANCE -> call.respondJson(error(MAINTENANCE_MESSAGE, "maintenance"), HttpStatusCode.ServiceUnavailable)
            PromptResult.UNAVAILABLE -> call.respondJson(error(Backends.current.unavailable ?: "", "unavailable"), HttpStatusCode.ServiceUnavailable)
            PromptResult.USAGE_LIMIT -> call.respondJson(api.usageRefusal(call.client, plan = false), HttpStatusCode.TooManyRequests)
            PromptResult.PLAN_LIMIT -> call.respondJson(api.usageRefusal(call.client, plan = true), HttpStatusCode.TooManyRequests)
        }
    }
    post("/sessions/{id}/interrupt") {
        val s = session(api) ?: return@post
        call.respondJson(JSONObject().put("interrupted", m.interrupt(s)))
    }

    webSocket("/sessions/{id}/ws") {
        val client = call.client
        val s = m.get(call.parameters["id"] ?: "", client)
            ?: return@webSocket close(CloseReason(4404, "no such session"))
        val l = m.subscribe(s) ?: return@webSocket close(CloseReason(4404, "no such session"))
        m.touch(s)
        api.usage?.noteRemote(client, api.peerOf(call).address)
        val conn = api.stats.openConnection(JSONObject().put("client", client)
            .put("remote", api.peerOf(call).address).put("session", s.id).put("connected", api.clock()))
        val sender = launch {
            for (text in l.channel) outgoing.send(Frame.Text(text))
            // Closed by the manager: the session was deleted, or this socket fell behind.
            close(if (s.deleted) CloseReason(4410, "session deleted") else CloseReason(4408, "too slow; reconnect"))
        }
        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val msg = try { JSONObject(frame.readText()) } catch (e: Exception) {
                    outgoing.send(Frame.Text(rejected("bad_message", "not a JSON object"))); continue
                }
                when (msg.optString("type")) {
                    "prompt" -> when (val it = m.prompt(s, msg.optString("text", ""), client)) {
                        PromptResult.STARTED -> {}
                        PromptResult.BUSY -> outgoing.send(Frame.Text(rejected("busy", "a turn is already queued or running")))
                        PromptResult.EMPTY -> outgoing.send(Frame.Text(rejected("empty", "empty prompt")))
                        PromptResult.GONE -> outgoing.send(Frame.Text(rejected("gone", "session deleted")))
                        PromptResult.SLASH_COMMAND -> outgoing.send(Frame.Text(rejected("slash_command", SlashCommands.MESSAGE)))
                        PromptResult.MODEL_DISABLED -> outgoing.send(Frame.Text(rejected("model_disabled", MODEL_DISABLED_MESSAGE)))
                        PromptResult.MAINTENANCE -> outgoing.send(Frame.Text(rejected("maintenance", MAINTENANCE_MESSAGE)))
                        PromptResult.UNAVAILABLE -> outgoing.send(Frame.Text(rejected("unavailable", Backends.current.unavailable ?: "")))
                        PromptResult.USAGE_LIMIT, PromptResult.PLAN_LIMIT -> {
                            val r = api.usageRefusal(client, plan = it == PromptResult.PLAN_LIMIT)
                            outgoing.send(Frame.Text(JSONObject().put("type", "rejected").put("code", r.getString("code"))
                                .put("message", r.getString("error")).put("usage", r.getJSONObject("usage")).toString()))
                        }
                    }
                    "interrupt" -> m.interrupt(s)
                    "ping" -> outgoing.send(Frame.Text(JSONObject().put("type", "pong").toString()))
                    else -> outgoing.send(Frame.Text(rejected("bad_message", "unknown type")))
                }
            }
        } finally {
            m.unsubscribe(s, l)
            sender.cancel()
            api.stats.closeConnection(conn, api.clock())
        }
    }

    // ---- files in /work (core/WorkTree.kt: no-follow opens from the work dir's descriptor) ----
    get("/sessions/{id}/files") {
        val s = session(api) ?: return@get
        val path = call.request.queryParameters["path"] ?: ""
        pathErrors {
            val listing = withContext(Dispatchers.IO) { api.workTree(s).use { it.list(path) } }
            call.respondJson(listing)
        }
    }
    get("/sessions/{id}/file") {
        val s = session(api) ?: return@get
        val path = call.request.queryParameters["path"] ?: ""
        pathErrors {
            val file = withContext(Dispatchers.IO) { api.workTree(s).use { it.openFile(path) } }
            val disposition = if (call.request.queryParameters["download"] == "1") ContentDisposition.Attachment else ContentDisposition.Inline
            call.response.header(HttpHeaders.ContentDisposition,
                disposition.withParameter(ContentDisposition.Parameters.FileName, file.name).toString())
            fileHeaders(call)
            respondOpened(call, file)
        }
    }
    post("/sessions/{id}/files") {
        val s = session(api) ?: return@post
        val dir = call.request.queryParameters["path"] ?: ""
        val max = api.settings.get().uploadMaxBytes
        pathErrors {
            val base = SafePath.segments(dir).joinToString("/")
            val saved = JSONArray()
            var total = 0L
            val multipart = call.receiveMultipart(formFieldLimit = max + 1024 * 1024)
            withContext(Dispatchers.IO) {
                api.workTree(s).use { tree ->
                    multipart.forEachPart { part ->
                        try {
                            if (part is PartData.FileItem) {
                                val name = part.originalFileName?.takeIf { it.isNotBlank() } ?: throw PathError(400, "a file part without a file name")
                                val (written, size) = part.provider().toInputStream().use { input ->
                                    tree.create(if (base.isEmpty()) name else "$base/$name", makeParents = true) { out ->
                                        val buf = ByteArray(64 * 1024)
                                        while (true) {
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            total += n
                                            if (total > max) throw PathError(413, "upload larger than ${max / 1024 / 1024} MB (setting uploadMaxMb)")
                                            out.write(buf, 0, n)
                                        }
                                    }
                                }
                                saved.put(JSONObject().put("path", written).put("size", size))
                            }
                        } finally {
                            part.dispose()
                        }
                    }
                }
            }
            m.touch(s)
            call.respondJson(JSONObject().put("files", saved), HttpStatusCode.Created)
        }
    }
    get("/sessions/{id}/zip") {
        val s = session(api) ?: return@get
        val paths = call.request.queryParameters.getAll("path")?.takeIf { it.isNotEmpty() } ?: listOf("")
        pathErrors {
            val items = withContext(Dispatchers.IO) { api.workTree(s).use { it.zipItems(paths) } }
            val zipName = if (items.size == 1 && items[0].isNotEmpty()) items[0].substringAfterLast('/') + ".zip" else "work-${s.id}.zip"
            call.response.header(HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, zipName).toString())
            call.respondOutputStream(ContentType.Application.Zip) {
                withContext(Dispatchers.IO) { api.workTree(s).use { it.writeZip(items, this@respondOutputStream) } }
            }
        }
    }

    route("/admin") {
        install(adminPlugin(api))
        adminRoutes(api)
    }
}

private fun rejected(code: String, msg: String) =
    JSONObject().put("type", "rejected").put("code", code).put("message", msg).toString()

private suspend fun RoutingContext.session(api: Api): Session? {
    val s = api.manager.get(call.parameters["id"] ?: "", call.client)
    if (s == null) call.respondJson(error("no such session"), HttpStatusCode.NotFound)
    return s
}

private suspend fun RoutingContext.pathErrors(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: PathError) {
        if (!call.response.isCommitted) call.respondJson(error(e.message ?: "path"), HttpStatusCode.fromValue(e.status))
    } catch (e: java.nio.file.AccessDeniedException) {
        if (!call.response.isCommitted) call.respondJson(error("permission denied"), HttpStatusCode.Forbidden)
    }
}

/**
 * Served session files are the guest's: never let them run as this origin's pages (CSP sandbox:
 * an opaque origin, no scripts; framed only by the app's own viewer). Cached like a site's files:
 * revalidated each time, a 304 while unchanged.
 */
private fun fileHeaders(call: ApplicationCall) {
    call.response.header("X-Content-Type-Options", "nosniff")
    call.response.header("Content-Security-Policy", FILE_CSP)
    call.response.header(HttpHeaders.CacheControl, "private, no-cache")
}

const val FILE_CSP = "sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'; media-src 'self'; frame-ancestors 'self'"

/**
 * Sends [file] (and closes it): its type from the name and first bytes, an ETag of its size and
 * mtime (`If-None-Match` → 304), at most the size fstat gave (the Content-Length), even if the
 * file grows meanwhile.
 */
internal suspend fun respondOpened(call: ApplicationCall, file: io.github.gbkorr.carapace.core.OpenedFile) {
    try {
        val etag = Sites.etag(file)
        call.response.header(HttpHeaders.ETag, etag)
        if (Sites.notModified(call.request.headers[HttpHeaders.IfNoneMatch], etag)) {
            call.respond(HttpStatusCode.NotModified)
            return
        }
        val input = FdInputStream(file.fd)
        val head = withContext(Dispatchers.IO) { input.readNBytes(minOf(8192L, file.size).toInt()) }
        val type = guessType(file.name, head, file.size)
        call.respondOutputStream(type, HttpStatusCode.OK, file.size) {
            withContext(Dispatchers.IO) {
                write(head)
                var left = file.size - head.size
                val buf = ByteArray(64 * 1024)
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    write(buf, 0, n); left -= n
                }
            }
        }
    } finally {
        file.close()
    }
}

/** Content type from the name; unknown names whose first bytes ([head]) look like UTF-8 text are text/plain. */
private fun guessType(name: String, head: ByteArray, size: Long): ContentType {
    val byName = ContentType.defaultForFilePath(name)
    val textual = byName.contentType == "text" || byName.match(ContentType.Application.Json) ||
        byName.match(ContentType.Application.Xml) || byName.match(ContentType.Application.JavaScript)
    if (textual) return byName.withCharset(Charsets.UTF_8)
    if (byName != ContentType.Application.OctetStream) return byName
    if (head.any { it == 0.toByte() }) return byName
    val dec = Charsets.UTF_8.newDecoder()
    return try {
        dec.decode(java.nio.ByteBuffer.wrap(head)); ContentType.Text.Plain.withCharset(Charsets.UTF_8)
    } catch (e: java.nio.charset.CharacterCodingException) {
        // A multi-byte character cut at the end of the sample is still text.
        if (size > head.size) ContentType.Text.Plain.withCharset(Charsets.UTF_8) else byName
    }
}
