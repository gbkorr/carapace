package io.github.gbkorr.carapace.opencode

import io.github.gbkorr.carapace.*
import io.github.gbkorr.carapace.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * OpenCarapace's sign-in to OpenRouter (OAuth PKCE, no
 * paste-a-key). [start] makes a verifier, its S256 challenge and a random state, and gives the
 * URL the admin page opens in the phone's browser:
 *
 *   https://openrouter.ai/auth?callback_url=http://localhost:<port>/openrouter/callback/<state>
 *       &code_challenge=<S256(verifier)>&code_challenge_method=S256
 *
 * OpenRouter sends the browser back to the callback with `?code=`; the app's loopback-only route
 * (Routes.kt) hands it to [callback], which takes it only for the one pending sign-in's state
 * (constant time; single use: the state is gone after the first callback, right or wrong code),
 * within [ttlMs] (OpenRouter's codes live 10 minutes), and trades it for a key
 * ([exchange]: `POST /api/v1/auth/keys` with the code and the verifier). The key is written like
 * the Claude token (mode 600, files/host/) and never returned, logged or kept in memory.
 */
class OpenRouterSignIn(
    private val keyFile: File,
    /** (code, verifier) → the key; throws with OpenRouter's words on failure. */
    private val exchange: (String, String) -> String,
    /** After the key is saved (the caller forgets the old key's verdict, recycles idle sessions). */
    private val onSaved: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    private val ttlMs: Long = 10 * 60_000L,
    private val log: (String) -> Unit = {},
) {
    enum class State(val json: String) { IDLE("idle"), WAITING("waiting"), EXCHANGING("exchanging"), SUCCESS("success"), FAILED("failed") }

    enum class Outcome { OK, BAD_STATE, EXPIRED, FAILED }

    private class Pending(val state: String, val verifier: String, val at: Long)

    private var pending: Pending? = null
    private var state = State.IDLE
    private var message: String? = null
    private var url: String? = null
    private var since = 0L

    @Synchronized fun snapshot(): JSONObject {
        if (state == State.WAITING && pending?.let { clock() - it.at > ttlMs } == true) {
            pending = null; set(State.FAILED, "The sign-in took longer than 10 minutes: start again.")
        }
        return JSONObject().put("state", state.json).put("message", message ?: JSONObject.NULL)
            .put("url", if (state == State.WAITING) url else JSONObject.NULL).put("since", since)
    }

    private fun set(s: State, msg: String? = null) { state = s; message = msg; since = clock() }

    /** A new sign-in (any earlier pending one is dropped): the URL to open. [callbackBase]: `http://localhost:<port>`. */
    @Synchronized fun start(callbackBase: String): String {
        val verifier = b64(ByteArray(32).also { random.nextBytes(it) })
        val st = b64(ByteArray(24).also { random.nextBytes(it) })
        pending = Pending(st, verifier, clock())
        val callback = "${callbackBase.trimEnd('/')}$CALLBACK_PATH/$st"
        url = "$AUTH_URL?callback_url=${enc(callback)}&code_challenge=${challenge(verifier)}&code_challenge_method=S256"
        set(State.WAITING)
        log("openrouter: sign-in started")
        return url!!
    }

    @Synchronized fun cancel() {
        pending = null
        if (state == State.WAITING || state == State.FAILED || state == State.SUCCESS) set(State.IDLE)
    }

    /**
     * The browser came back with [code] for [st]. Anything but the pending state is refused
     * without touching the pending sign-in (a stray or forged request can't end it); the right
     * state is used up whatever happens next.
     */
    fun callback(st: String?, code: String?): Outcome {
        val p: Pending
        synchronized(this) {
            val cur = pending
            if (cur == null || st == null || !TokenFile.tokenEquals(st, cur.state)) return Outcome.BAD_STATE
            pending = null
            if (clock() - cur.at > ttlMs) { set(State.FAILED, "The sign-in took longer than 10 minutes: start again."); return Outcome.EXPIRED }
            if (code.isNullOrBlank() || code.length > 512) { set(State.FAILED, "OpenRouter sent no code: start again."); return Outcome.FAILED }
            set(State.EXCHANGING)
            p = cur
        }
        return try {
            val key = exchange(code!!, p.verifier)
            require(KEY_SHAPE.matches(key)) { "OpenRouter's answer had no key" }
            saveKey(keyFile, key)
            synchronized(this) { set(State.SUCCESS) }
            log("openrouter: signed in")
            try { onSaved() } catch (e: Exception) { log("openrouter: after sign-in: $e") }
            Outcome.OK
        } catch (e: Exception) {
            val why = redact(e.message ?: e.javaClass.simpleName).take(300)
            synchronized(this) { set(State.FAILED, "OpenRouter refused the sign-in: $why") }
            log("openrouter: sign-in failed: $why")
            Outcome.FAILED
        }
    }

    /**
     * The callback route's answer (Routes.kt): its status and the page's title and text. 404 for
     * anything but the phone itself (loopback address and Host, as the admin page: never the LAN).
     */
    fun respond(remote: String?, host: String?, st: String?, code: String?, appName: String): Triple<Int, String, String> {
        if (!AdminAuth.pageVisible(remote, host)) return Triple(404, "", "")
        return when (callback(st, code)) {
            Outcome.OK -> Triple(200, "Signed in", "Signed in to OpenRouter. Return to $appName.")
            Outcome.BAD_STATE -> Triple(400, "Not signed in", "This sign-in link isn't valid (any more). Start again in $appName.")
            Outcome.EXPIRED -> Triple(400, "Not signed in", "The sign-in took longer than 10 minutes. Start again in $appName.")
            Outcome.FAILED -> Triple(502, "Not signed in", "OpenRouter didn't give a key. Return to $appName for the details.")
        }
    }

    /** Sign-out: forgets the key (OpenRouter has no cheap way for a key to delete itself). */
    @Synchronized fun signOut(): Boolean {
        pending = null
        set(State.IDLE)
        return keyFile.delete()
    }

    companion object {
        const val AUTH_URL = "https://openrouter.ai/auth"
        const val CALLBACK_PATH = "/openrouter/callback"
        /** A key as OpenRouter makes them (`sk-or-v1-<hex>`), loosely. */
        val KEY_SHAPE = Regex("[A-Za-z0-9_-]{16,256}")

        fun challenge(verifier: String): String =
            b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        /** Written as the Claude token is (ProotLoginLauncher.saveToken): a 600 file, renamed into place. */
        fun saveKey(keyFile: File, key: String) {
            keyFile.parentFile?.mkdirs()
            val tmp = File(keyFile.parentFile, ".${keyFile.name}.tmp")
            tmp.delete()
            tmp.createNewFile()
            TokenFile.privateFile(tmp)
            tmp.writeText(key)
            Files.move(tmp.toPath(), keyFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }

        fun readKey(keyFile: File): String? = keyFile.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/** OpenRouter's HTTP API as OpenCarapace uses it (https://openrouter.ai/docs). */
object OpenRouterApi {
    const val BASE = "https://openrouter.ai/api/v1"

    /** PKCE step 2: `POST /auth/keys` {code, code_verifier, code_challenge_method} → `{key}`. */
    fun exchange(code: String, verifier: String): String {
        val body = JSONObject().put("code", code).put("code_verifier", verifier).put("code_challenge_method", "S256")
        val (status, text) = request("POST", "$BASE/auth/keys", null, body.toString(), 16 * 1024)
        val o = try { JSONObject(text ?: "") } catch (e: Exception) { null }
        if (status !in 200..299) throw IllegalStateException(errorText(o) ?: "HTTP $status")
        return o?.optStringOrNull("key") ?: throw IllegalStateException("no key in the answer")
    }

    /** `GET /key` with [key]: the key's own details (free). Status and body. */
    fun key(key: String): Pair<Int, String?> = request("GET", "$BASE/key", key, null, 16 * 1024)

    /** The public catalog, `GET /models` (no key): ~500 models, ~1 MB. */
    fun models(): JSONObject {
        val (status, text) = request("GET", "$BASE/models", null, null, 8 * 1024 * 1024)
        if (status != 200 || text == null) throw IllegalStateException("HTTP $status")
        return JSONObject(text)
    }

    fun errorText(o: JSONObject?): String? = o?.optJSONObject("error")?.optStringOrNull("message") ?: o?.optStringOrNull("message")

    private fun request(method: String, url: String, key: String?, body: String?, max: Int): Pair<Int, String?> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.requestMethod = method
            c.setRequestProperty("User-Agent", "opencarapace")
            if (key != null) c.setRequestProperty("Authorization", "Bearer $key")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = c.responseCode
            val text = (if (status in 200..299) c.inputStream else c.errorStream)?.use { String(it.readNBytesCompat(max)) }
            return status to text
        } finally { c.disconnect() }
    }

    /**
     * Whether OpenRouter still takes the key (`GET /key`): 200 → fine; 401 (or 403) → refused
     * ("User not found", a revoked or invalid key); anything else proves nothing.
     */
    fun verdict(status: Int, body: String?): TokenCheck.Verdict {
        if (status in 200..299) return TokenCheck.Verdict.Ok
        val o = try { JSONObject(body ?: "") } catch (e: Exception) { null }
        if (status == 401 || status == 403) return TokenCheck.Verdict.Rejected(redact(errorText(o) ?: "the key was refused (HTTP $status)").take(300))
        return TokenCheck.Verdict.Unknown("HTTP $status")
    }

    /** The key's details for the account card: {label, usage, limit, limitRemaining, isFreeTier}, from `GET /key`'s `data`. */
    fun keyInfo(body: String?): JSONObject? {
        val d = try { JSONObject(body ?: "").optJSONObject("data") } catch (e: Exception) { null } ?: return null
        return JSONObject().put("label", d.optStringOrNull("label") ?: JSONObject.NULL)
            .put("usage", d.opt("usage") ?: JSONObject.NULL).put("limit", d.opt("limit") ?: JSONObject.NULL)
            .put("limitRemaining", d.opt("limit_remaining") ?: JSONObject.NULL)
            .put("isFreeTier", d.optBoolean("is_free_tier", false))
    }

    /**
     * The catalog trimmed for the admin page's search: [{id, name, context, prompt, completion
     * (USD per million tokens), free, known (OpenCode has it with tools: it can be allowed)}].
     * [freeOnly]: only OpenRouter's free models (OpenRouterAllowlist.isFree; the admin page's search).
     */
    fun searchList(models: JSONObject, known: Set<String>, freeOnly: Boolean = false): JSONArray {
        val out = JSONArray()
        val data = models.optJSONArray("data") ?: return out
        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            val id = m.optStringOrNull("id") ?: continue
            if (freeOnly && !OpenRouterAllowlist.isFree(id)) continue
            val p = m.optJSONObject("pricing")
            fun perM(k: String) = p?.optString(k)?.toDoubleOrNull()?.let { Math.round(it * 1e8) / 100.0 }
            out.put(JSONObject().put("id", id).put("name", m.optStringOrNull("name") ?: id)
                .put("context", m.optLong("context_length"))
                .put("prompt", perM("prompt") ?: JSONObject.NULL).put("completion", perM("completion") ?: JSONObject.NULL)
                .put("free", OpenRouterAllowlist.isFree(id)).put("known", id in known))
        }
        return out
    }
}

private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val b = ByteArray(4096)
    while (out.size() < max) { val n = read(b, 0, minOf(b.size, max - out.size())); if (n < 0) break; out.write(b, 0, n) }
    return out.toByteArray()
}

/**
 * The OpenRouter models browsers may pick (the admin allowlist; settings.json `openRouterModels`,
 * a backend setting: core/Settings.kt's SettingKey). They join OpenCode's free models while the
 * owner is signed in to OpenRouter (one pool, no account toggle; an
 * `account` key in an older file is ignored). Free models only.
 */
object OpenRouterAllowlist {
    /**
     * The default. Picked from OpenRouter's catalog: free, known to OpenCode 2.6.7
     * with tools, 4 vendors (a busy shared free pool blocks one, not all). The first is the
     * default: NVIDIA's Nemotron 3.5 Lightning answered on the BLU while GLM 5.3's and Gemma 4's
     * free pools were rate-limited.
     */
    val DEFAULTS = listOf("nvidia/nemotron-3.5-lightning:free", "z-ai/glm-5.3:free",
        "google/gemma-4-31b-it:free", "prime-intellect/intellect-4:free")

    /**
     * Whether an OpenRouter id is one of its free variants (only those). The id's
     * `:free` suffix, not the catalog's prices: OpenRouter bills `:free` variants nothing and the
     * suffix needs no catalog, while zero prices also mark routers (`openrouter/free`) and media models.
     */
    fun isFree(id: String) = id.endsWith(FREE_SUFFIX)
    const val FREE_SUFFIX = ":free"
    /** An OpenRouter model id (`vendor/name`, `:free` and the like). */
    val ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}/[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")

    val SETTING = SettingKey("openRouterModels", DEFAULTS, { JSONArray(it) }, ::parse)

    /**
     * Free models only. Strict (the admin API) refuses a paid one; lenient (the file: lists saved
     * before free-only held paid ones) drops them, and a list left empty by that becomes the defaults.
     */
    private fun parse(v: Any?, strict: Boolean): List<String> {
        val a = v as? JSONArray ?: throw IllegalArgumentException("openRouterModels: a list of OpenRouter model ids")
        require(a.length() <= 200) { "openRouterModels: at most 200" }
        val ids = (0 until a.length()).map {
            (a.opt(it) as? String)?.takeIf { id -> ID.matches(id) } ?: throw IllegalArgumentException("openRouterModels: bad id ${a.opt(it)}")
        }.distinct()
        val paid = ids.filterNot(::isFree)
        if (paid.isEmpty()) return ids
        require(!strict) { "openRouterModels: only OpenRouter's free models (ids ending $FREE_SUFFIX), not ${paid.first()}" }
        return ids.filter(::isFree).ifEmpty { DEFAULTS }
    }
}

/** The allowlist in [Settings] ([OpenRouterAllowlist.SETTING]). */
val Settings.openRouterModels: List<String> get() = this[OpenRouterAllowlist.SETTING]
