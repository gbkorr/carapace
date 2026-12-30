package io.github.gbkorr.carapace.opencode

import io.github.gbkorr.carapace.AUTH_CHECK_MIN_MS
import io.github.gbkorr.carapace.Api
import io.github.gbkorr.carapace.BackendServer
import io.github.gbkorr.carapace.BuildConfig
import io.github.gbkorr.carapace.ServerDeps
import io.github.gbkorr.carapace.core.TokenCheck
import io.github.gbkorr.carapace.loginState
import io.github.gbkorr.carapace.respondJson
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenCarapace's part of the server (AgentBackend.server): the
 * OpenRouter sign-in (OAuth PKCE in the phone's browser, [OpenRouterSignIn]) with its admin
 * routes under /api/admin/openrouter/ and its loopback-only callback page, the allowlist's search
 * of OpenRouter's catalog, and the sign-in's state in the admin status (`openrouter`). Whether
 * OpenRouter's models are in the pool follows the key file and its verdict (OpenCodeBackend.openRouterOn).
 */
class OpenRouterServer(
    private val deps: ServerDeps,
    /** OpenRouter's public catalog (`GET /api/v1/models`), for the allowlist's search. */
    private val catalog: () -> JSONObject = { OpenRouterApi.models() },
    /** The saved key's details (`GET /api/v1/key`): status and body. */
    private val keyInfo: () -> Pair<Int, String?> = { OpenCodeBackend.checkCredential(deps.paths) },
) : BackendServer {
    val signIn = OpenRouterSignIn(deps.credential, OpenRouterApi::exchange,
        onSaved = { deps.auth.tokenChanged(); val n = deps.recycleIdle(); deps.log("signed in to OpenRouter; $n idle OpenCode processes ended") },
        log = deps.log)

    /** The key's last details (the check's answer), for the account card between checks. */
    @Volatile private var keyCache: JSONObject? = null

    /** OpenRouter's catalog, fetched at most every 10 minutes. */
    @Volatile private var orCache: Pair<Long, JSONObject>? = null
    private fun orCatalog(): JSONObject {
        orCache?.let { (at, list) -> if (System.currentTimeMillis() - at < 10 * 60_000L) return list }
        return catalog().also { orCache = System.currentTimeMillis() to it }
    }

    override fun status(into: JSONObject) { into.put("openrouter", signIn.snapshot()) }

    // Without the key, OpenRouter's models leave the pool by themselves (OpenCodeBackend.pool).
    override fun signingOut() { signIn.cancel() }

    override fun adminRoutes(route: Route, api: Api) = with(route) {
        val a = api.admin
        post("/openrouter/start") {
            // The callback comes to the phone's own browser: localhost, the app's port (plain HTTP from loopback).
            val url = signIn.start("http://localhost:${BuildConfig.PORT}")
            call.respondJson(signIn.snapshot().put("url", url))
        }
        post("/openrouter/cancel") {
            signIn.cancel()
            call.respondJson(signIn.snapshot())
        }
        // The key's details (label, credits used, limit) and whether OpenRouter still takes it: at most once a minute.
        post("/openrouter/check") {
            if (!a.signedIn) return@post call.respondJson(loginState(a).put("checked", false).put("key", JSONObject.NULL))
            if (a.auth?.checkDue(AUTH_CHECK_MIN_MS) == false && keyCache != null)
                return@post call.respondJson(loginState(a).put("checked", false).put("key", keyCache ?: JSONObject.NULL))
            val (st, body) = withContext(Dispatchers.IO) { try { keyInfo() } catch (e: Exception) { -1 to null } }
            a.auth?.let { auth -> TokenCheck.run(auth, OpenRouterApi::verdict) { if (st < 0) throw java.io.IOException("network") else st to body } }
            keyCache = OpenRouterApi.keyInfo(body)
            call.respondJson(loginState(a).put("checked", true).put("key", keyCache ?: JSONObject.NULL))
        }
        // OpenRouter's free models (ids ending :free), trimmed and filtered by ?q= (id or
        // name), with whether OpenCode knows each model.
        get("/openrouter/models") {
            val q = call.request.queryParameters["q"]?.trim()?.lowercase().orEmpty()
            val onlyAllowed = call.request.queryParameters["allowed"] == "1"
            val list = try { withContext(Dispatchers.IO) { orCatalog() } } catch (e: Exception) {
                return@get call.respondJson(JSONObject().put("error", "couldn't load OpenRouter's models: ${e.message}"), HttpStatusCode.BadGateway)
            }
            val known = OpenCodeBackend.knownOpenRouter(api.catalog.catalog)
            val allowed = api.settings.get()[OpenRouterAllowlist.SETTING].toSet()
            val all = OpenRouterApi.searchList(list, known, freeOnly = true)
            val out = JSONArray()
            for (i in 0 until all.length()) {
                val m = all.getJSONObject(i)
                if (onlyAllowed && m.getString("id") !in allowed) continue
                if (q.isNotEmpty() && !m.getString("id").lowercase().contains(q) && !m.getString("name").lowercase().contains(q)) continue
                out.put(m.put("allowed", m.getString("id") in allowed))
                if (out.length() >= 100) break
            }
            call.respondJson(JSONObject().put("models", out).put("total", all.length()))
        }
        Unit
    }

    // OpenRouter's sign-in comes back here, in the phone's own browser: loopback only (the LAN
    // gets 404, like the admin page); no admin token (that browser hasn't one), so only the one
    // pending sign-in's random state is taken, once.
    override fun pageRoutes(route: Route, api: Api) = with(route) {
        get("${OpenRouterSignIn.CALLBACK_PATH}/{state}") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("Referrer-Policy", "no-referrer")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
            val (status, title, text) = withContext(Dispatchers.IO) {
                signIn.respond(api.peerOf(call).address, call.request.headers[HttpHeaders.Host], call.parameters["state"],
                    call.request.queryParameters["code"], BuildConfig.APP_NAME)
            }
            if (status == 404) return@get call.respondText("Not found", status = HttpStatusCode.NotFound)
            call.respondText(callbackPage(title, text), ContentType.Text.Html.withCharset(Charsets.UTF_8), HttpStatusCode.fromValue(status))
        }
        Unit
    }
}

/** The small page the phone's browser shows after OpenRouter's sign-in. */
private fun callbackPage(title: String, text: String) = """<!DOCTYPE html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>$title · ${BuildConfig.APP_NAME}</title>
<style>body{font:17px/1.5 system-ui,sans-serif;margin:0;display:grid;place-items:center;min-height:100vh;background:#f8f7fb;color:#1d1030}
main{max-width:28em;padding:2em}h1{font-size:1.4em;color:#6b2fb0}@media(prefers-color-scheme:dark){body{background:#141319;color:#eee}h1{color:#c3a2ff}}</style>
</head><body><main><h1>$title</h1><p>$text</p></main></body></html>"""

