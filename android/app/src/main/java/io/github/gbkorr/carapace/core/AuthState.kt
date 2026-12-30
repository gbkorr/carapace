package io.github.gbkorr.carapace.core

import org.json.JSONObject
import java.io.File

/**
 * Whether Anthropic still accepts the saved sign-in (files/host/oauth-token), beside the plain
 * "the token file exists" check (android/README.md → Sign-in → A revoked or expired token).
 * Kept in files/host/auth.json so a restart doesn't forget it.
 *
 * Set by what Claude Code reports (a turn's `result` with `api_error_status` 401 /
 * `api_error_type` "authentication_error") and by the server's own free check
 * ([TokenCheck]: `GET /v1/models` with the token); cleared by a later successful turn or check,
 * a new token (sign-in) and sign-out. A report about a process started before the token file
 * last changed is about the old token and ignored, so a turn still running on the old sign-in
 * can't mark a new one rejected.
 */
class AuthState(
    private val file: File,
    private val tokenFile: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    data class State(
        val rejected: Boolean = false,
        /** Anthropic's words (Claude Code's result text, or the API's error message). */
        val message: String? = null,
        /** When it was seen (ms). */
        val at: Long = 0,
        /** "turn" or "check". */
        val source: String? = null,
        /** The last proactive check (ms), and what it said: "ok", "rejected", "unknown: …". */
        val checkedAt: Long = 0,
        val checkResult: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject().put("rejected", rejected).put("message", message ?: JSONObject.NULL)
            .put("at", at).put("source", source ?: JSONObject.NULL)
            .put("checkedAt", checkedAt).put("checkResult", checkResult ?: JSONObject.NULL)

        companion object {
            fun fromJson(o: JSONObject) = State(o.optBoolean("rejected"), o.optStringOrNull("message"), o.optLong("at"),
                o.optStringOrNull("source"), o.optLong("checkedAt"), o.optStringOrNull("checkResult"))
        }
    }

    @Volatile private var state: State = load()

    private fun load(): State = try {
        if (file.isFile) State.fromJson(JSONObject(file.readText())) else State()
    } catch (e: Exception) { State() }

    private fun tokenMtime(): Long = if (tokenFile.isFile && tokenFile.length() > 0) tokenFile.lastModified() else -1

    /** The state for the token now: a rejection recorded before the token was replaced doesn't count. */
    fun snapshot(): State {
        val s = state
        val mtime = tokenMtime()
        if (mtime < 0) return s.copy(rejected = false)
        if (s.rejected && s.at < mtime) return s.copy(rejected = false, message = null)
        return s
    }

    val rejected: Boolean get() = snapshot().rejected

    @Synchronized private fun set(s: State) {
        state = s
        try { writeAtomically(file, s.toJson().toString()) } catch (e: Exception) { log("auth: can't save: $e") }
    }

    /**
     * Claude Code (or the check) says Anthropic refused the token. [launchedAt]: when the process
     * that saw it was started (null: now). Ignored for an older token or no token.
     */
    @Synchronized fun reportRejected(message: String?, source: String, launchedAt: Long? = null) {
        val mtime = tokenMtime()
        if (mtime < 0 || (launchedAt != null && launchedAt < mtime)) return
        val was = state.rejected
        set(state.copy(rejected = true, message = message?.let { redact(it).take(500) }, at = maxOf(clock(), mtime), source = source))
        if (!was) log("auth: the sign-in was refused ($source)")
    }

    /** A turn (or the check) went through with the current token. */
    @Synchronized fun reportOk(source: String, launchedAt: Long? = null) {
        val mtime = tokenMtime()
        if (mtime < 0 || (launchedAt != null && launchedAt < mtime)) return
        if (!state.rejected) return
        set(state.copy(rejected = false, message = null, at = clock(), source = source))
        log("auth: the sign-in works again ($source)")
    }

    @Synchronized fun noteCheck(result: String) {
        set(state.copy(checkedAt = clock(), checkResult = result))
    }

    /** A new token was saved, or it was deleted (sign-out): forget the old verdict. */
    @Synchronized fun tokenChanged() {
        set(State())
    }

    /** True if a check is due: never checked, or longer than [minIntervalMs] ago. */
    fun checkDue(minIntervalMs: Long): Boolean = clock() - state.checkedAt >= minIntervalMs

    fun toJson(): JSONObject = snapshot().toJson()
}

/**
 * The server's own free check of the saved token: `GET https://api.anthropic.com/v1/models?limit=1`
 * with it as a Bearer token (Claude Code's `anthropic-beta: oauth-2025-04-20`). Listing models
 * spends nothing. With the revoked token on the BLU it answered 401
 * `{"type":"error","error":{"type":"authentication_error","message":"OAuth access token has been revoked."}}`.
 * With the owner's valid token it answered 200 with the model list. Only a 401
 * `authentication_error` whose message says revoked, expired or invalid counts as a refusal;
 * anything else (other errors, no network) proves nothing either way; a 200 clears an earlier
 * refusal.
 */
object TokenCheck {
    const val URL = "https://api.anthropic.com/v1/models?limit=1"
    /** The whole list (core/Models.kt's olderFromApi): ~16 models, 1000 is the API's page maximum. */
    const val MODELS_URL = "https://api.anthropic.com/v1/models?limit=1000"
    val HEADERS = mapOf("anthropic-beta" to "oauth-2025-04-20", "anthropic-version" to "2023-06-01")

    sealed class Verdict {
        object Ok : Verdict()
        data class Rejected(val message: String) : Verdict()
        data class Unknown(val why: String) : Verdict()
    }

    private val REFUSED = Regex("revoked|expired|invalid", RegexOption.IGNORE_CASE)

    fun verdict(status: Int, body: String?): Verdict {
        if (status in 200..299) return Verdict.Ok
        val err = try { JSONObject(body ?: "").optJSONObject("error") } catch (e: Exception) { null }
        val type = err?.optStringOrNull("type")
        val message = err?.optStringOrNull("message")
        if (status == 401 && type == "authentication_error" && message != null && REFUSED.containsMatchIn(message))
            return Verdict.Rejected(redact(message).take(300))
        return Verdict.Unknown("HTTP $status${type?.let { " $it" } ?: ""}")
    }

    /**
     * Applies a check's outcome to [auth]. [fetch] does the request (status, body), or throws on a
     * network error.
     */
    fun run(auth: AuthState, judge: (Int, String?) -> Verdict = ::verdict, fetch: () -> Pair<Int, String?>): Verdict {
        val v = try { val (st, body) = fetch(); judge(st, body) } catch (e: Exception) { Verdict.Unknown(e.javaClass.simpleName) }
        when (v) {
            is Verdict.Ok -> { auth.reportOk("check"); auth.noteCheck("ok") }
            is Verdict.Rejected -> { auth.reportRejected(v.message, "check"); auth.noteCheck("rejected") }
            is Verdict.Unknown -> auth.noteCheck("unknown: ${v.why}")
        }
        return v
    }
}

/** A turn's result as far as the sign-in goes (Claude Code 2.1.358 on the BLU with a revoked token). */
object AuthSignal {
    /**
     * The result line said Anthropic refused the token: `api_error_status` 401 or
     * `api_error_type` "authentication_error" (with `api_error` "token_revoked" and the text
     * "Failed to authenticate: OAuth token revoked. …" for a revoked one).
     */
    fun isAuthFailure(r: ClaudeLine.Result): Boolean =
        r.isError && (r.apiErrorStatus == 401 || r.apiErrorType == "authentication_error" || r.terminalReason == CREDENTIAL_REFUSED)

    /**
     * The `terminal_reason` a translating agent process (core/Agent.kt) gives a turn whose
     * credential the provider refused (OpenCode's own error type, which OpenCarapace passes on).
     */
    const val CREDENTIAL_REFUSED = "provider.auth"

    /** A result that shows the API accepted the token (a real answer, not a local error). */
    fun isOk(r: ClaudeLine.Result): Boolean = !r.isError && r.apiErrorStatus == null && r.subtype == "success"
}
