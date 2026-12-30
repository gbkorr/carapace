package io.github.gbkorr.carapace.opencode

import io.github.gbkorr.carapace.*
import io.github.gbkorr.carapace.core.*
import io.github.gbkorr.carapace.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/*
 * OpenCarapace's session process: one `opencode serve --stdio
 * --hostname 127.0.0.1` in the session's proot, kept warm like Claude Code, driven over HTTP and
 * SSE from the app. [OpenCodeProcess] is the AgentProcess SessionManager sees: it takes the same
 * stream-json lines on stdin (user messages, interrupt control requests) and yields Claude-shaped
 * stream-json lines on stdout, made by [OpenCodeTranslator] from OpenCode's events, so the session
 * engine and the web UI need no OpenCode of their own (android/README.md → OpenCode).
 */

/**
 * OpenCode's session command: `serve --stdio` and its environment. What the adapter itself needs
 * (the model, variant and session to continue) travels in [ADAPTER_ENV] keys, which the launcher
 * takes out before starting OpenCode.
 */
class OpenCodeCommand(private val random: SecureRandom = SecureRandom()) : AgentCommand {
    override fun build(start: SessionStart): AgentCommandLine {
        var effort = start.effort
        val model = start.model ?: start.policy.defaultModel ?: DEFAULT_MODEL
        if (start.model != null) {
            val launch = start.policy.launchFor(model, start.effort)
                ?: throw IllegalStateException("its model ($model) is turned off now")
            effort = launch.effort
        }
        val env = linkedMapOf(
            "OPENCODE_SERVER_PASSWORD" to Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also { random.nextBytes(it) }),
            // The session's own files can't override the managed config (/etc/opencode): no
            // project config from /work, no Claude Code files.
            "OPENCODE_DISABLE_PROJECT_CONFIG" to "1",
            "OPENCODE_DISABLE_CLAUDE_CODE" to "1",
            "OPENCODE_DISABLE_AUTOUPDATE" to "1",
            "NO_COLOR" to "1",
            MODEL_ENV to (if ('/' in model) model else "$PROVIDER/$model"),
        )
        if (effort != null) env[VARIANT_ENV] = effort
        start.policy.get(model)?.info?.displayName?.let { env[NAME_ENV] = it }
        if (start.resume != null) env[RESUME_ENV] = start.resume
        // The exec-slot plugin (rootfs: /usr/local/lib/carapace/opencode-gate) asks the gate only then.
        if (start.gated) env["CARAPACE_GATE"] = "1"
        return AgentCommandLine(ARGS, env, effort)
    }

    companion object {
        val ARGS = listOf("serve", "--stdio", "--hostname", "127.0.0.1")
        /** OpenCode's free models' provider; its default model. */
        const val PROVIDER = "opencode"
        const val DEFAULT_MODEL = "big-pickle"
        const val MODEL_ENV = "CARAPACE_OC_MODEL"
        const val VARIANT_ENV = "CARAPACE_OC_VARIANT"
        const val RESUME_ENV = "CARAPACE_OC_RESUME"
        /** The model's name in the pickers, for the busy message ([OpenCodeTranslator.RETRY_BUDGET]). */
        const val NAME_ENV = "CARAPACE_OC_NAME"
        val ADAPTER_ENV = setOf(MODEL_ENV, VARIANT_ENV, RESUME_ENV, NAME_ENV)
    }
}

/**
 * OpenCode's events (`GET /api/event`, SSE: `{type, data}`) → Claude Code's stream-json lines
 * (core/StreamJson.kt; captured shapes in tests/fixtures/opencode/). One instance per `serve`,
 * whose events are all this session's: the main OpenCode session ([mainSid]) and its sub-agents'
 * child sessions. Not thread-safe: one SSE thread calls [event]; [prompt] and the interrupt
 * helpers are synchronized with it.
 *
 *  - Text and reasoning: `stream_event` deltas, then an `assistant` message with the block.
 *  - Tools: `tool.called` → an `assistant` tool_use (Claude's tool names and input keys, so the
 *    web UI's cards work: [mapTool]); `tool.success`/`failed` → a `user` tool_result.
 *  - Each main step's tokens → an `assistant` message with only `usage` (the context's size).
 *  - Sub-agents (the `subagent` tool; OpenCode always runs them in the background, in a child
 *    session): an Agent card (`tool_use_result.isAsync`), `system/task_started`,
 *    `background_tasks_changed` while children run, the child's messages with
 *    `parent_tool_use_id`, `task_notification` with its last text when it goes idle. OpenCode then
 *    answers the report in an execution of its own: an `init` first, so SessionManager runs it as
 *    an unprompted turn.
 *  - `session.execution.{succeeded,failed,interrupted}` of the main session → `result`.
 */
class OpenCodeTranslator(
    /** "provider/id": the model, as the results' `modelUsage` key and the init's `model`. */
    private val model: String,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The model's name for the busy message (the pickers'); null: its id. */
    private val modelName: String? = null,
    /** Past [RETRY_BUDGET]: ends the turn (the process interrupts OpenCode; off the event thread). */
    private val giveUp: () -> Unit = {},
    private val emit: (JSONObject) -> Unit,
) {
    @Volatile var mainSid: String? = null
    /** The model's context window (`context/usage` → `window.limit`), when the adapter knows it. */
    @Volatile var contextLimit: Long? = null

    /** child session → (the subagent call that made it, the child's parent session) */
    private val children = HashMap<String, Pair<String, String>>()
    /** Children working now: task id (= child session) → description. */
    private val running = LinkedHashMap<String, String>()
    private val childText = HashMap<String, String>()
    private val toolNames = HashMap<String, String>()
    private val subagentInput = HashMap<String, JSONObject>()
    /** Main-session calls started and not ended. */
    private val openCalls = LinkedHashSet<String>()
    /** call id → the shell's pid (`shell.created` → `info.pid`, `metadata.callID`). */
    private val shellPids = HashMap<String, Int>()

    private var promptUuid: String? = null
    private var promptPending = false
    /** A main execution is under way (ours, or OpenCode's own: answering a sub-agent's report). */
    @Volatile var inExecution = false
        private set
    private var executionStart = 0L
    private var steps = 0
    private var lastText: String? = null
    private var lastError: JSONObject? = null
    /** The turn was given up after [RETRY_BUDGET] retries: its end says this. */
    private var givenUp: Pair<String, String>? = null
    private var turnTokens = Tokens()
    private var turnCost = 0.0
    private var totalCost = 0.0
    private var lastContext: Long? = null

    /** A user message is about to be sent: the next main execution is its turn. Emits the turn's init. */
    @Synchronized fun prompt(uuid: String?) {
        promptUuid = uuid
        promptPending = true
        emit(init())
    }

    /** The prompt couldn't be sent: its turn ends with an error result. */
    @Synchronized fun promptFailed(message: String) {
        promptPending = false
        emit(result("error", true, message, "prompt_failed", ours = true))
    }

    /** The pids of the shells the main session's running calls started (to clean up after an interrupt). */
    @Synchronized fun runningShells(): List<Int> = openCalls.mapNotNull { shellPids[it] }

    private fun init() = JSONObject().put("type", "system").put("subtype", "init")
        .put("session_id", mainSid).put("model", model).put("tools", JSONArray())

    @Synchronized fun event(ev: JSONObject) {
        val type = ev.optString("type")
        val d = ev.optJSONObject("data") ?: JSONObject()
        if (type.startsWith("shell.")) { shell(type, d); return }
        val sid = d.optStringOrNull("sessionID") ?: return
        val main = sid == mainSid
        val parentCall = children[sid]?.first
        if (!main && parentCall == null) return
        when (type) {
            "session.execution.started" -> if (main) {
                if (!promptPending && !inExecution) emit(init()) // OpenCode's own turn (a sub-agent's report)
                promptPending = false
                inExecution = true
                executionStart = clock()
                steps = 0; lastText = null; lastError = null; givenUp = null
            }
            "session.text.started" -> if (main) stream(blockStart(d.optInt("ordinal") * 2, JSONObject().put("type", "text").put("text", "")))
            "session.text.delta" -> if (main) stream(JSONObject().put("type", "content_block_delta").put("index", d.optInt("ordinal") * 2)
                .put("delta", JSONObject().put("type", "text_delta").put("text", d.optString("delta"))))
            "session.text.ended" -> {
                val text = d.optString("text")
                if (main) lastText = text else childText[sid] = text
                if (text.isNotEmpty()) emit(assistant(JSONArray().put(JSONObject().put("type", "text").put("text", text)), parentCall))
            }
            // OpenCode waits and tries the request again (a rate limit, an overloaded provider): the page's status line says so.
            // Past the budget the turn ends instead (OpenCode itself would try ~11 times over ~95 s).
            "session.retry.scheduled" -> if (main && d.optInt("attempt") > RETRY_BUDGET + 1) {
                if (givenUp == null && inExecution) { givenUp = giveUpText(d.optJSONObject("error")); giveUp() }
            } else if (main) emit(JSONObject().put("type", "system").put("subtype", "retry")
                .put("attempt", d.optInt("attempt")).put("retry_at", d.optLong("at"))
                .put("error", d.optJSONObject("error")?.let { e -> (providerSays(e)?.let { firstSentence(it) } ?: e.optStringOrNull("message"))?.let { redact(it).take(300) } }
                    ?: JSONObject.NULL)
                .put("session_id", mainSid))
            "session.reasoning.started" -> if (main) stream(blockStart(d.optInt("ordinal") * 2 + 1, JSONObject().put("type", "thinking").put("thinking", "")))
            "session.reasoning.delta" -> if (main) stream(JSONObject().put("type", "content_block_delta").put("index", d.optInt("ordinal") * 2 + 1)
                .put("delta", JSONObject().put("type", "thinking_delta").put("thinking", d.optString("delta"))))
            "session.reasoning.ended" -> d.optString("text").takeIf { it.isNotBlank() }?.let { text ->
                emit(assistant(JSONArray().put(JSONObject().put("type", "thinking").put("thinking", text)), parentCall))
            }
            "session.tool.input.started" -> d.optStringOrNull("id")?.let { toolNames[it] = d.optString("name") }
            "session.tool.called" -> {
                val id = d.optString("id")
                val name = toolNames[id] ?: d.optString("name")
                val input = d.optJSONObject("input") ?: JSONObject()
                if (name == "subagent" || name == "task") subagentInput[id] = input
                if (main) openCalls += id
                val (n, i) = mapTool(name, input)
                emit(assistant(JSONArray().put(JSONObject().put("type", "tool_use").put("id", id).put("name", n).put("input", i)), parentCall))
            }
            "session.tool.progress" -> {
                // The subagent call's child session: its card shows the child's work from now on.
                val id = d.optString("id")
                val child = d.optJSONObject("metadata")?.optStringOrNull("sessionID")
                if (child != null && id in subagentInput && child !in children) startChild(child, id, sid)
            }
            "session.tool.success", "session.tool.failed" -> {
                val id = d.optString("id")
                if (main) openCalls -= id
                val failed = type == "session.tool.failed"
                val text = if (failed) d.optJSONObject("error")?.optString("message").orEmpty()
                    else resultText(d.optJSONArray("content"))
                val block = JSONObject().put("type", "tool_result").put("tool_use_id", id).put("content", text).put("is_error", failed)
                val o = JSONObject().put("type", "user").put("message", JSONObject().put("role", "user").put("content", JSONArray().put(block)))
                    .put("parent_tool_use_id", parentCall ?: JSONObject.NULL).put("session_id", mainSid)
                // A launched sub-agent: the card waits for its report, as for Claude Code's background agents.
                if (id in subagentInput && !failed) o.put("tool_use_result", JSONObject().put("isAsync", true).put("status", "async_launched"))
                emit(o)
            }
            "session.step.ended", "session.step.failed" -> {
                val t = d.optJSONObject("tokens")
                val tokens = tokensOf(t)
                turnTokens += tokens
                turnCost += d.optDouble("cost", 0.0).takeIf { !it.isNaN() } ?: 0.0
                if (type == "session.step.failed") d.optJSONObject("error")?.let { if (main) lastError = it }
                if (main) {
                    steps++
                    val ctx = tokens.input + tokens.cacheRead + tokens.cacheCreation
                    if (ctx > 0) {
                        lastContext = ctx
                        emit(assistant(JSONArray(), null).also { a ->
                            a.getJSONObject("message").put("usage", JSONObject().put("input_tokens", tokens.input)
                                .put("cache_read_input_tokens", tokens.cacheRead).put("cache_creation_input_tokens", tokens.cacheCreation)
                                .put("output_tokens", tokens.output))
                        })
                    }
                }
            }
            "session.compaction.started" -> if (main) emit(JSONObject().put("type", "system").put("subtype", "status").put("status", "compacting"))
            "session.compaction.ended" -> if (main) emit(JSONObject().put("type", "system").put("subtype", "compact_boundary")
                .put("compact_metadata", JSONObject().put("trigger", d.optString("reason", "auto")).put("pre_tokens", lastContext ?: JSONObject.NULL)))
            "session.compaction.failed" -> if (main) emit(JSONObject().put("type", "system").put("subtype", "status")
                .put("status", JSONObject.NULL).put("compact_result", "failed"))
            "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted" ->
                if (main) endExecution(type, d) else endChild(sid, type)
        }
    }

    private fun startChild(child: String, call: String, parentSid: String) {
        children[child] = call to parentSid
        val input = subagentInput[call]
        val description = input?.optStringOrNull("description") ?: input?.optStringOrNull("prompt")?.take(80) ?: "sub-agent"
        running[child] = description
        val nested = parentSid != mainSid
        emit(JSONObject().put("type", "system").put("subtype", "task_started").put("task_id", child).put("tool_use_id", call)
            .put("description", description).put("task_type", "local_agent").put("is_backgrounded", true)
            .apply { if (nested) put("parent_task_id", parentSid) })
        backgroundChanged()
    }

    private fun endChild(child: String, type: String) {
        val (call, _) = children[child] ?: return
        val status = when (type) { "session.execution.succeeded" -> "completed"; "session.execution.failed" -> "failed"; else -> "stopped" }
        running.remove(child)
        emit(JSONObject().put("type", "system").put("subtype", "task_notification").put("task_id", child).put("tool_use_id", call)
            .put("status", status).put("summary", childText[child] ?: ""))
        backgroundChanged()
    }

    private fun backgroundChanged() {
        emit(JSONObject().put("type", "system").put("subtype", "background_tasks_changed").put("tasks", JSONArray(running.map { (id, desc) ->
            JSONObject().put("task_id", id).put("task_type", "local_agent").put("description", desc)
        })))
    }

    private fun endExecution(type: String, d: JSONObject) {
        if (!inExecution) return
        inExecution = false
        openCalls.clear()
        val ours = promptUuid != null
        val gaveUp = givenUp
        when {
            type == "session.execution.succeeded" -> emit(result("success", false, lastText ?: "", null, ours))
            // Our own interrupt after the retries ran out (or OpenCode failing first): the plain words.
            gaveUp != null -> emit(result("error", true, gaveUp.second, gaveUp.first, ours))
            type == "session.execution.interrupted" -> emit(result("error_during_execution", true, "", "aborted_tools", ours))
            else -> {
                val err = d.optJSONObject("error") ?: lastError
                val t = err?.optStringOrNull("type") ?: "error"
                emit(result("error", true, errorText(t, err?.optStringOrNull("message"), err), t, ours))
            }
        }
        promptUuid = null
    }

    /**
     * The turn's end after [RETRY_BUDGET] retries of [error]: (terminal reason, text). A busy model
     * (a rate limit, an overloaded provider, anything else OpenCode retries) says to pick another;
     * the limits and refusals [errorText] knows keep their own words.
     */
    fun giveUpText(error: JSONObject?): Pair<String, String> {
        val type = error?.optStringOrNull("type")
        if (type != null && type in OWN_WORDS) return type to errorText(type, error.optStringOrNull("message"), error)
        val name = modelName ?: model.removePrefix(OpenCodeCommand.PROVIDER + "/").removePrefix("openrouter/")
        return BUSY to "$name is busy right now. Pick another model and resend."
    }

    /**
     * A failed turn's words: OpenCode's limits and refusals said plainly, with what
     * to do on the admin page, then OpenCode's own message.
     */
    fun errorText(type: String, message: String?, error: JSONObject? = null): String {
        // OpenRouter's own words (its error's metadata.raw) say more than OpenCode's "Provider returned error".
        val says = error?.let { providerSays(it) }?.let { redact(it).take(500) }
        val own = message?.let { redact(it).take(500) }
        val app = BuildConfig.APP_NAME
        val credits = listOfNotNull(own, says).any { CREDITS.containsMatchIn(it) }
        val upstream = type == "provider.rate-limit" && error != null && overloadedUpstream(error)
        val what = when {
            type == "provider.free-limit" -> "OpenCode's free usage limit is reached: try again later, or pick an OpenRouter model (sign in on the $app app's admin page: Account)."
            type == "provider.auth" -> "OpenRouter refused the sign-in (the key is invalid or was revoked): sign in again on the $app app's admin page (Account)."
            // Only free models are offered, and they cost nothing; OpenRouter still refuses them for an
            // account whose balance is below zero, or a key whose own limit is reached.
            credits || type == "provider.budget-limit" || type == "provider.model-budget-limit" ->
                "OpenRouter refused the request for the account's credits or the key's limit (its free models cost nothing, " +
                    "but a negative balance stops them too): check the account at openrouter.ai, or pick one of OpenCode's own models."
            // A free model whose providers are all busy (OpenRouter: limit_source upstream_provider_shared_pool, 429
            // "…is temporarily rate-limited upstream"): OpenCode tried for a minute and a half; another model may answer.
            upstream -> "This model is overloaded at its provider right now (OpenRouter's free models share a busy pool): try again later, or pick another model " +
                "(the $app app's admin page can offer more of OpenRouter's free models: Models)."
            type == "provider.quota" -> "The account's usage quota is used up: try again later, or pick a model from the other source (OpenCode's or OpenRouter's)."
            type == "provider.rate-limit" -> "Too many requests for now (the provider's rate limit): try again in a little while, or pick another model."
            else -> return says?.let { "$it\n\n(OpenCode: ${own ?: type})" } ?: own ?: "OpenCode's turn failed"
        }
        return when {
            !says.isNullOrBlank() -> "$what\n\n(OpenRouter: $says)"
            !own.isNullOrBlank() -> "$what\n\n(OpenCode: $own)"
            else -> what
        }
    }

    private fun result(subtype: String, isError: Boolean, text: String, reason: String?, ours: Boolean): JSONObject {
        val t = turnTokens
        totalCost += turnCost
        val o = JSONObject().put("type", "result").put("subtype", subtype).put("is_error", isError)
            .put("num_turns", steps).put("duration_ms", if (executionStart > 0) clock() - executionStart else 0)
            .put("result", text).put("session_id", mainSid).put("total_cost_usd", totalCost)
            .put("usage", JSONObject().put("input_tokens", t.input).put("output_tokens", t.output)
                .put("cache_read_input_tokens", t.cacheRead).put("cache_creation_input_tokens", t.cacheCreation))
            .put("model_usage_since_last_result", JSONObject().put(model, JSONObject().put("inputTokens", t.input)
                .put("outputTokens", t.output).put("cacheReadInputTokens", t.cacheRead)
                .put("cacheCreationInputTokens", t.cacheCreation).put("costUSD", turnCost)))
            .put("terminal_reason", reason ?: JSONObject.NULL)
        contextLimit?.let { o.put("modelUsage", JSONObject().put(model, JSONObject().put("contextWindow", it))) }
        if (ours) promptUuid?.let { o.put("user_message_uuids", JSONArray().put(it)) }
        turnTokens = Tokens(); turnCost = 0.0; executionStart = 0
        return o
    }

    private fun shell(type: String, d: JSONObject) {
        if (type != "shell.created") return
        val info = d.optJSONObject("info") ?: return
        val call = info.optJSONObject("metadata")?.optStringOrNull("callID") ?: return
        if (info.has("pid")) shellPids[call] = info.optInt("pid")
    }

    private fun stream(event: JSONObject) {
        emit(JSONObject().put("type", "stream_event").put("event", event).put("parent_tool_use_id", JSONObject.NULL).put("session_id", mainSid))
    }

    private fun blockStart(index: Int, block: JSONObject) = JSONObject().put("type", "content_block_start").put("index", index).put("content_block", block)

    private fun assistant(content: JSONArray, parent: String?) = JSONObject().put("type", "assistant")
        .put("message", JSONObject().put("role", "assistant").put("model", model).put("content", content))
        .put("parent_tool_use_id", parent ?: JSONObject.NULL).put("session_id", mainSid)

    companion object {
        /** Retries OpenCode may make before the app ends the turn (~12 s on OpenRouter's busy free pools, not ~95). */
        const val RETRY_BUDGET = 2
        /** The terminal reason of a turn given up as busy (the web UI then puts the prompt back: reduce.js). */
        const val BUSY = "provider.busy"
        /** Retried errors whose own words say more than "busy". */
        private val OWN_WORDS = setOf("provider.free-limit", "provider.auth", "provider.quota", "provider.budget-limit", "provider.model-budget-limit")

        /** An OpenRouter error about money (HTTP 402 "Insufficient credits", a key's limit). */
        private val CREDITS = Regex("insufficient credits|more credits|credit limit|key limit|payment required|\\b402\\b", RegexOption.IGNORE_CASE)

        /**
         * What the provider said in a failed request's body (OpenCode's error `response.body`): OpenRouter's
         * `error.metadata.raw` (the upstream's words, sometimes JSON of its own), else its `error.message`
         * when that's more than "Provider returned error"; null when there's nothing better than OpenCode's message.
         */
        fun providerSays(error: JSONObject): String? {
            val body = error.optJSONObject("response")?.optStringOrNull("body") ?: return null
            val e = try { JSONObject(body).optJSONObject("error") } catch (_: Exception) { null } ?: return null
            val raw = e.optJSONObject("metadata")?.optStringOrNull("raw")?.trim()?.takeIf { it.isNotEmpty() }
            if (raw != null) {
                val inner = if (raw.startsWith("{")) try { JSONObject(raw) } catch (_: Exception) { null } else null
                val innerMsg = inner?.let { it.optJSONObject("error")?.optStringOrNull("message") ?: it.optStringOrNull("message") }
                return (innerMsg ?: raw).trim().takeIf { it.isNotEmpty() }
            }
            return e.optStringOrNull("message")?.trim()?.takeIf { it.isNotEmpty() && !it.equals("Provider returned error", ignoreCase = true) }
        }

        /** OpenRouter's 429 for a model whose upstream providers are busy (not this key's own limit). */
        fun overloadedUpstream(error: JSONObject): Boolean {
            val body = error.optJSONObject("response")?.optStringOrNull("body") ?: return false
            val m = try { JSONObject(body).optJSONObject("error")?.optJSONObject("metadata") } catch (_: Exception) { null } ?: return false
            return m.optString("limit_source").startsWith("upstream") || m.optString("provider_error_code") == "overloaded" ||
                m.optString("raw").contains("rate-limited upstream", ignoreCase = true)
        }

        /** "a. b" → "a." (the status line's short form: OpenRouter's advice after it is about its own keys). */
        fun firstSentence(s: String): String = s.trim().let { t -> Regex("^(.+?[.!?])(\\s|$)").find(t)?.groupValues?.get(1) ?: t }

        /** OpenCode's tokens (`{input, output, reasoning, cache: {read, write}}`): reasoning counts as output. */
        fun tokensOf(t: JSONObject?): Tokens {
            t ?: return Tokens()
            val c = t.optJSONObject("cache")
            return Tokens(t.optLong("input"), t.optLong("output") + t.optLong("reasoning"), c?.optLong("read") ?: 0, c?.optLong("write") ?: 0)
        }

        fun resultText(content: JSONArray?): String {
            content ?: return ""
            return (0 until content.length()).mapNotNull { content.optJSONObject(it) }.joinToString("\n") { b ->
                if (b.optString("type") == "text") b.optString("text") else "[${b.optString("type", "content")}]"
            }
        }

        private val NAMES = mapOf(
            "shell" to "Bash", "bash" to "Bash", "read" to "Read", "write" to "Write", "edit" to "Edit", "glob" to "Glob",
            "grep" to "Grep", "list" to "LS", "webfetch" to "WebFetch", "websearch" to "WebSearch", "subagent" to "Agent",
            "task" to "Agent", "todowrite" to "TodoWrite", "todo" to "TodoWrite",
        )
        /** OpenCode input keys → Claude Code's, per tool (the rest are kept as they are). */
        private val KEYS = mapOf(
            "Bash" to mapOf("background" to "run_in_background"),
            "Read" to mapOf("path" to "file_path", "filePath" to "file_path"),
            "Write" to mapOf("path" to "file_path", "filePath" to "file_path"),
            "Edit" to mapOf("path" to "file_path", "filePath" to "file_path", "oldString" to "old_string",
                "newString" to "new_string", "replaceAll" to "replace_all"),
            "Grep" to mapOf("include" to "glob"),
            "Agent" to mapOf("agent" to "subagent_type", "subagent_type" to "subagent_type"),
        )

        /** An OpenCode tool call as the web UI's tool cards know it (web/js/tools.js, render.js): Claude Code's name and keys. */
        fun mapTool(name: String, input: JSONObject): Pair<String, JSONObject> {
            val n = NAMES[name] ?: return name to input
            val keys = KEYS[n] ?: return n to input
            val out = JSONObject()
            for (k in input.keys()) out.put(keys[k] ?: k, input.get(k))
            return n to out
        }

        /** The process group of a /proc/<pid>/stat line (the 5th field, after the parenthesised name), or null. */
        fun pgrpOfStat(stat: String): Int? =
            stat.substringAfterLast(')').trim().split(' ').getOrNull(2)?.toIntOrNull()
    }
}

/**
 * The session process SessionManager drives (an [AgentProcess]): [underlying] is proot running
 * `opencode serve --stdio` (its first stdout line `{"url": …}`; it exits when its stdin closes).
 * The adapter talks to it at the session's own loopback address ([host], `--carapace-lo`) with
 * HTTP Basic `opencode:<password>`; [killGroup] kills a process group (the interrupt's cleanup).
 */
class OpenCodeProcess(
    private val underlying: AgentProcess,
    private val host: String,
    private val password: String,
    /** "provider/id" and the variant (effort), or null for the model's default. */
    private val model: String,
    private val variant: String?,
    /** The OpenCode session to continue (SessionManager's resume id), or null for a new one. */
    private val resume: String?,
    private val killGroup: (Int) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val startTimeoutMs: Long = 60_000,
    /** The model's name in the pickers (the busy message). */
    private val modelName: String? = null,
) : AgentProcess {
    private val out = LineQueueInputStream()
    private val err = LineQueueInputStream()
    private val translator: OpenCodeTranslator = OpenCodeTranslator(model, modelName = modelName, giveUp = {
        thread(name = "carapace-oc-giveup", isDaemon = true) {
            log("opencode: $model still failing after ${OpenCodeTranslator.RETRY_BUDGET} retries; interrupting the turn")
            try { request("POST", "/api/session/${translator.mainSid}/interrupt", JSONObject()) } catch (e: Exception) { log("opencode: give-up interrupt: ${e.message}") }
        }
    }) { out.put(it.toString()) }
    @Volatile private var base: String? = null
    private val ready = java.util.concurrent.CountDownLatch(1)
    @Volatile private var failed: String? = null
    private val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:$password".toByteArray())

    override val pid: Int? get() = underlying.pid
    override val stdout: InputStream get() = out
    override val stderr: InputStream get() = err
    override fun isAlive() = underlying.isAlive()
    override fun waitFor() = underlying.waitFor()
    override fun kill() = underlying.kill()

    /** Our side ended it (stdin closed: the warm exit, a stop): the event stream's end is expected then. */
    @Volatile private var closing = false

    override val stdin: OutputStream = LineOutputStream(onLine = ::onInput, onClose = {
        closing = true
        try { underlying.stdin.close() } catch (_: IOException) {}
    })

    init {
        thread(name = "carapace-oc-err", isDaemon = true) {
            try { underlying.stderr.bufferedReader().forEachLine { err.put(it) } } catch (_: IOException) {}
        }
        thread(name = "carapace-oc-start", isDaemon = true) { start() }
        thread(name = "carapace-oc-exit", isDaemon = true) {
            try { underlying.waitFor() } catch (_: InterruptedException) {}
            ready.countDown()
            out.close(); err.close()
        }
    }

    private fun start() {
        try {
            val first = underlying.stdout.bufferedReader().readLine() ?: throw IOException("OpenCode exited before it listened")
            val port = URL(JSONObject(first).getString("url")).port
            base = "http://$host:$port"
            thread(name = "carapace-oc-out", isDaemon = true) {
                try { underlying.stdout.bufferedReader().forEachLine { if (it.isNotBlank()) err.put("opencode: $it") } } catch (_: IOException) {}
            }
            val events = open("GET", "/api/event", null, readTimeoutMs = 0)
            val reader = BufferedReader(InputStreamReader(events.inputStream, Charsets.UTF_8))
            val sid = resume?.takeIf { exists(it) } ?: createSession()
            if (resume != null && sid != resume) log("opencode: session $resume not found; started $sid")
            translator.mainSid = sid
            ready.countDown()
            thread(name = "carapace-oc-events", isDaemon = true) { readEvents(reader) }
        } catch (e: Exception) {
            failed = e.message ?: e.toString()
            err.put("${javaClass.simpleName}: couldn't start OpenCode's session: $failed")
            log("opencode: start failed: $failed")
            ready.countDown()
            underlying.kill()
        }
    }

    private fun readEvents(reader: BufferedReader) {
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val ev = try { JSONObject(line.substring(5).trim()) } catch (e: Exception) { continue }
                val type = ev.optString("type")
                if (type.startsWith("session.execution.") && type != "session.execution.started" &&
                    ev.optJSONObject("data")?.optString("sessionID") == translator.mainSid) noteContext()
                translator.event(ev)
            }
        } catch (e: IOException) {
            if (underlying.isAlive() && !closing) log("opencode: event stream: $e")
        }
        // The stream ended while OpenCode runs (and we didn't end it): nothing more would reach the session; end it.
        if (underlying.isAlive() && !closing) { err.put("OpenCode's event stream ended"); underlying.kill() }
    }

    /** The model's window for the context figure (`GET …/context/usage` → `window.limit`); best effort. */
    private fun noteContext() {
        try {
            val w = request("GET", "/api/experimental/session/${translator.mainSid}/context/usage", null, readTimeoutMs = 3000)
                .optJSONObject("data")?.optJSONObject("window")
            w?.optLong("limit")?.takeIf { it > 0 }?.let { translator.contextLimit = it }
        } catch (e: Exception) { log("opencode: context usage: ${e.message}") }
    }

    private fun exists(id: String): Boolean = try { request("GET", "/api/session/$id", null); true } catch (e: Exception) { false }

    private fun createSession(): String {
        val (provider, id) = model.substringBefore('/') to model.substringAfter('/')
        val m = JSONObject().put("providerID", provider).put("id", id).apply { if (variant != null) put("variant", variant) }
        val body = JSONObject().put("model", m).put("location", JSONObject().put("directory", "/work"))
        return request("POST", "/api/session", body).getJSONObject("data").getString("id")
    }

    /** A line from SessionManager: a user message, or a control request (interrupt). */
    private fun onInput(line: String) {
        val o = try { JSONObject(line) } catch (e: Exception) { return }
        if (!ready.await(startTimeoutMs, TimeUnit.MILLISECONDS) || failed != null || base == null) {
            if (o.optString("type") == "user") translator.promptFailed("OpenCode didn't start: ${failed ?: "timed out"}")
            return
        }
        when (o.optString("type")) {
            "user" -> {
                val content = o.optJSONObject("message")?.opt("content")
                val text = (content as? String) ?: (content as? JSONArray)?.let { a ->
                    (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optStringOrNull("text") }.joinToString("\n")
                } ?: return
                translator.prompt(o.optStringOrNull("uuid"))
                try {
                    request("POST", "/api/session/${translator.mainSid}/prompt", JSONObject().put("text", text))
                } catch (e: Exception) {
                    translator.promptFailed("OpenCode refused the prompt: ${e.message}")
                }
            }
            "control_request" -> {
                val id = o.optString("request_id")
                if (o.optJSONObject("request")?.optString("subtype") != "interrupt") {
                    out.put(controlResponse(id, "error", "not supported"))
                    return
                }
                // The shells running now, before OpenCode kills them: their children can outlive the
                // interrupt (spike: `sleep` reparented, same process group). Their groups go after it.
                val shells = translator.runningShells()
                val ok = try { request("POST", "/api/session/${translator.mainSid}/interrupt", JSONObject()); true } catch (e: Exception) {
                    out.put(controlResponse(id, "error", e.message ?: "interrupt failed")); false
                }
                if (ok) out.put(controlResponse(id, "success", null))
                if (shells.isNotEmpty()) thread(name = "carapace-oc-cleanup", isDaemon = true) {
                    val end = System.currentTimeMillis() + 5000
                    while (translator.inExecution && System.currentTimeMillis() < end) Thread.sleep(100)
                    Thread.sleep(300)
                    shells.forEach { pgid -> try { killGroup(pgid) } catch (e: Exception) { log("opencode: cleanup $pgid: $e") } }
                }
            }
        }
    }

    private fun controlResponse(id: String, subtype: String, error: String?) = JSONObject().put("type", "control_response")
        .put("response", JSONObject().put("subtype", subtype).put("request_id", id).apply { if (error != null) put("error", error) }).toString()

    private fun open(method: String, path: String, body: JSONObject?, readTimeoutMs: Int = 30_000): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 10_000
        c.readTimeout = readTimeoutMs
        c.setRequestProperty("Authorization", auth)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        if (c.responseCode !in 200..299) {
            val msg = (c.errorStream ?: c.inputStream)?.bufferedReader()?.readText()?.take(300)
            c.disconnect()
            throw IOException("HTTP ${c.responseCode} for $method $path: $msg")
        }
        return c
    }

    private fun request(method: String, path: String, body: JSONObject?, readTimeoutMs: Int = 30_000): JSONObject {
        val c = open(method, path, body, readTimeoutMs)
        try {
            val text = c.inputStream.bufferedReader().readText()
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally { c.disconnect() }
    }
}

/** An InputStream of lines handed over by other threads ([put]); EOF after [close]. */
class LineQueueInputStream : InputStream() {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var current: ByteArray? = null
    private var pos = 0
    @Volatile private var closed = false

    fun put(line: String) { if (!closed) queue.put((line + "\n").toByteArray()) }
    override fun close() { if (!closed) { closed = true; queue.put(EOF) } }

    private fun fill(): Boolean {
        val c = current
        if (c != null && pos < c.size) return true
        if (c === EOF) return false
        val next = queue.take()
        if (next === EOF) { current = EOF; queue.put(EOF); return false }
        current = next; pos = 0
        return true
    }

    override fun read(): Int = if (!fill()) -1 else current!![pos++].toInt() and 0xff

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val c = current!!
        val n = minOf(len, c.size - pos)
        System.arraycopy(c, pos, b, off, n)
        pos += n
        return n
    }

    override fun available(): Int = current?.let { if (it === EOF) 0 else it.size - pos } ?: 0

    private companion object { val EOF = ByteArray(0) }
}

/** An OutputStream that hands each complete line to [onLine] on the writer's thread; [onClose] at close. */
class LineOutputStream(private val onLine: (String) -> Unit, private val onClose: () -> Unit) : OutputStream() {
    private val buf = java.io.ByteArrayOutputStream()
    private var closed = false

    override fun write(b: Int) {
        if (b == '\n'.code) { val s = buf.toString(Charsets.UTF_8.name()); buf.reset(); if (s.isNotBlank()) onLine(s) } else buf.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) { for (i in off until off + len) write(b[i].toInt()) }

    override fun close() { if (!closed) { closed = true; onClose() } }
}
