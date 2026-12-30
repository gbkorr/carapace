package io.github.gbkorr.carapace.core

import org.json.JSONObject

/**
 * Environment values every session's Claude Code gets through `--settings`.
 *
 * A session can write its own settings files (`~/.claude/settings.json`, `/work/.claude/
 * settings*.json`), and their `env` is applied to Claude Code itself: a session that set
 * `ANTHROPIC_BASE_URL` to a server of its own received the login token with every API request
 * (checked on the BLU), which would undo --carapace-secret. `--settings` outranks those
 * files (only managed settings outrank it), so these pin where the requests go and how TLS is
 * checked: the base URL and the proxies empty (an empty value counts as unset), certificate
 * checks on, no extra CA (`NODE_EXTRA_CA_CERTS` empty: Node ignores an empty value), and the
 * trusted CAs the Linux system's own ([CA_FILE], [CA_DIR]: in the read-only rootfs, so a session
 * can't add to them). Values Claude Code reads only at startup (NODE_OPTIONS and the like) can't
 * come from a settings file that late anyway. Variables not listed here are not pinned (docs:
 * android/README.md).
 *
 * Claude Code passes its settings `env` on to its tools too, so the Bash tool's programs get
 * these values. That's why the CA variables name the system's store and aren't empty: with both
 * `SSL_CERT_FILE` and `SSL_CERT_DIR` empty, OpenSSL loads no CAs, and Node (npm) and Python's
 * `ssl` (urllib) failed every HTTPS request with "unable to get local issuer certificate"
 * (curl, wget, git, pip and Chromium were fine: they use their own CA paths). Empty proxies
 * mean no proxy to npm, pip, curl and git alike.
 */
object PinnedEnv {
    /** Debian's CA bundle (the ca-certificates package) and its hashed directory. */
    const val CA_FILE = "/etc/ssl/certs/ca-certificates.crt"
    const val CA_DIR = "/etc/ssl/certs"

    val ENV: Map<String, String> = linkedMapOf(
        "ANTHROPIC_BASE_URL" to "",
        "HTTPS_PROXY" to "", "HTTP_PROXY" to "", "ALL_PROXY" to "",
        "https_proxy" to "", "http_proxy" to "", "all_proxy" to "",
        "NODE_TLS_REJECT_UNAUTHORIZED" to "1",
        "NODE_EXTRA_CA_CERTS" to "", "SSL_CERT_FILE" to CA_FILE, "SSL_CERT_DIR" to CA_DIR,
    )

    /**
     * Claude Code settings every session gets, no switch: workflows off (the Workflow tool
     * and its skill gone), auto memory off. Put into the same `--settings` (outranks the session's own files).
     */
    val FIXED_SETTINGS: Map<String, Any> = linkedMapOf("disableWorkflows" to true, "autoMemoryEnabled" to false)

    /**
     * The same as environment variables (in `--settings`' `env` and the process environment, so
     * whatever Claude Code reads before its settings load sees them too): telemetry and error
     * reporting off (`DISABLE_TELEMETRY` also drops feature-flagged extras such as `/advisor`),
     * fast mode off, workflows and auto memory off.
     */
    val FIXED_ENV: Map<String, String> = linkedMapOf(
        "DISABLE_TELEMETRY" to "1", "DISABLE_ERROR_REPORTING" to "1",
        "CLAUDE_CODE_DISABLE_FAST_MODE" to "1", "CLAUDE_CODE_DISABLE_WORKFLOWS" to "1",
        "CLAUDE_CODE_DISABLE_AUTO_MEMORY" to "1",
    )

    /**
     * The owner's Claude Code settings for a session on [model]: the
     * autocompaction window (Haiku's own), the sub-agents' 1-hour prompt cache, how many
     * sub-agents may run at once ([subagents]).
     */
    fun ownerEnv(settings: Settings, model: String?, subagents: Int): Map<String, String> = linkedMapOf<String, String>().apply {
        put("CLAUDE_CODE_AUTO_COMPACT_WINDOW", settings.compactWindowFor(model).toString())
        if (settings.subagentCache1h) put("CLAUDE_CODE_SUBAGENT_PROMPT_CACHE_TTL", "1h")
        put("CLAUDE_CODE_MAX_CONCURRENT_SUBAGENTS", subagents.toString())
    }

    /**
     * [args] with the fixed settings and [env] (the fixed and the owner's variables) in its
     * `--settings` object, plus `autoCompactWindow` as a key too.
     */
    fun applyClaudeSettings(args: List<String>, env: Map<String, String>): List<String> {
        val extra = JSONObject()
        FIXED_SETTINGS.forEach { (k, v) -> extra.put(k, v) }
        env["CLAUDE_CODE_AUTO_COMPACT_WINDOW"]?.toIntOrNull()?.let { extra.put("autoCompactWindow", it) }
        extra.put("env", JSONObject().also { o -> env.forEach { (k, v) -> o.put(k, v) } })
        return mergeSettings(args, extra)
    }

    /**
     * [args] with [extra]'s keys put into its `--settings` object (one level deep: an object value
     * is merged key by key into an existing object of the same name), else a new `--settings`.
     */
    fun mergeSettings(args: List<String>, extra: JSONObject): List<String> {
        val out = args.toMutableList()
        val i = out.indexOf("--settings")
        val settings = if (i >= 0 && i + 1 < out.size) JSONObject(out[i + 1]) else JSONObject()
        for (k in extra.keys()) {
            val v = extra.get(k)
            val old = settings.optJSONObject(k)
            if (v is JSONObject && old != null) v.keys().forEach { kk -> old.put(kk, v.get(kk)) } else settings.put(k, v)
        }
        if (i >= 0 && i + 1 < out.size) out[i + 1] = settings.toString() else out += listOf("--settings", settings.toString())
        return out
    }

    /** [args] with [ENV] in its `--settings` object (merged into an existing one, else added). */
    fun apply(args: List<String>): List<String> {
        val out = args.toMutableList()
        val i = out.indexOf("--settings")
        val settings = if (i >= 0 && i + 1 < out.size) JSONObject(out[i + 1]) else JSONObject()
        val env = settings.optJSONObject("env") ?: JSONObject()
        ENV.forEach { (k, v) -> env.put(k, v) }
        settings.put("env", env)
        if (i >= 0 && i + 1 < out.size) out[i + 1] = settings.toString() else out += listOf("--settings", settings.toString())
        return out
    }
}
