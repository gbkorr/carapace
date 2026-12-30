package io.github.gbkorr.carapace.core

import org.json.JSONObject

/**
 * One line of `claude -p --output-format stream-json --verbose --include-partial-messages`,
 * classified for the session manager. Shapes measured on the BLU with Claude Code 2.1.357
 * (android/README.md):
 *  - `system/init`: `session_id` (what `--resume` takes); sent again at every user message.
 *  - `stream_event`: raw API stream events (text and tool-input deltas), with --include-partial-messages.
 *  - `assistant`, `user` (tool results), `system/status`, `system/task_*`, `rate_limit_event`: passed on
 *    (`rate_limit_event` read for the plan's usage, `assistant` and
 *    `system/compact_boundary` for the context's size).
 *  - `result`: ends a turn. `total_cost_usd` and `modelUsage` are cumulative over the *process*;
 *    `model_usage_since_last_result` (per model: tokens, `costUSD`) is this turn's.
 *  - `control_response`: the answer to a `control_request` we sent (interrupt).
 *  - `system/background_tasks_changed`: the background tasks Claude Code has running (2.1.358:
 *    the Agent tool runs sub-agents in the background by default, inside Claude Code's process);
 *    `system/task_started` / `task_notification`: a task (sub-agent or command) and its end, with
 *    the sub-agent's report.
 *  - Since 2.1.358: a result Claude Code produced on its own (a background task's
 *    notification, also an empty one at a `--resume` for a task the previous process left
 *    unfinished) has `origin: {"kind": "task-notification", …}`; a result for prompts sent with a
 *    `uuid` lists them in `user_message_uuids`.
 */
sealed class ClaudeLine {
    data class Init(val sessionId: String?, val model: String?, val claudeVersion: String? = null) : ClaudeLine()
    data class Result(
        val subtype: String?,
        val isError: Boolean,
        val numTurns: Int?,
        val durationMs: Long?,
        val totalCostUsd: Double?,
        /** This turn's cost (sum of model_usage_since_last_result's costUSD), if given. */
        val turnCostUsd: Double?,
        val tokens: Tokens,
        val usage: JSONObject?,
        val turnModelUsage: JSONObject?,
        val terminalReason: String?,
        val sessionId: String?,
        /** An API error behind an error result: `api_error_status` (401 for a revoked token), `api_error_type`, `api_error`. */
        val apiErrorStatus: Int? = null,
        val apiErrorType: String? = null,
        val apiError: String? = null,
        /** The result text (the final answer, or the error's words). */
        val text: String? = null,
        /** `origin.kind` ("task-notification"): Claude Code worked on its own, not on a prompt of ours. */
        val origin: String? = null,
        /** The `uuid`s of the prompts this result answers (`user_message_uuids`), if Claude Code listed any. */
        val userMessageUuids: List<String>? = null,
        /** Each model's context window (`modelUsage.<model>.contextWindow`, cumulative per process). */
        val contextWindows: Map<String, Long> = emptyMap(),
    ) : ClaudeLine() {
        /**
         * Whether this result ends the turn whose prompt went with [promptUuid]: not if Claude Code
         * produced it on its own ([origin]), nor if it lists other prompts than that one. (An
         * interrupted turn's error result may list none: that still counts.)
         */
        fun answers(promptUuid: String?): Boolean {
            if (origin != null) return false
            val ids = userMessageUuids
            return ids.isNullOrEmpty() || promptUuid == null || promptUuid in ids
        }
    }
    data class ControlResponse(val requestId: String?, val subtype: String?, val error: String?) : ClaudeLine()
    data class ControlRequest(val requestId: String?, val subtype: String?) : ClaudeLine()
    /**
     * `system/background_tasks_changed`: the background sub-agents (`task_type: local_agent`)
     * running now, each as `{taskId, description}` (the list is complete each time).
     */
    data class BackgroundTasks(val tasks: List<JSONObject>) : ClaudeLine() {
        val agents: Int get() = tasks.size
    }
    /**
     * `system/task_started`: a task (a sub-agent: `local_agent`; a command: `local_bash`) and the
     * tool call it runs for. [nested]: a sub-agent started it (`parent_task_id`, `spawn_depth` > 1,
     * `owned_by_subagent`), so its end is reported to that sub-agent, not to the main conversation.
     */
    data class TaskStarted(val taskId: String?, val toolUseId: String?, val description: String?, val taskType: String?,
                           val nested: Boolean) : ClaudeLine()
    /** `system/task_notification`: a task ended (`completed`, `stopped`, `failed`), with its report (`summary`). */
    data class TaskNotification(val taskId: String?, val toolUseId: String?, val status: String?, val summary: String?) : ClaudeLine()
    /** `rate_limit_event`: the plan's usage windows (`rate_limit_info`, core/Usage.kt). */
    data class RateLimit(val info: JSONObject) : ClaudeLine()
    /**
     * An `assistant` message. [contextTokens]: for the main conversation's messages (no
     * `parent_tool_use_id`) with a usage that isn't all zeros (local commands and `<synthetic>`
     * messages have none), `input + cache read + cache creation` tokens: the context's size.
     */
    data class Assistant(val contextTokens: Long?) : ClaudeLine()
    /** `system/compact_boundary`: the conversation was compacted, from [preTokens] to [postTokens]. */
    data class Compacted(val preTokens: Long?, val postTokens: Long?) : ClaudeLine()
    object StreamEvent : ClaudeLine()
    data class Other(val type: String?) : ClaudeLine()
    object Invalid : ClaudeLine()
}

data class Tokens(val input: Long = 0, val output: Long = 0, val cacheRead: Long = 0, val cacheCreation: Long = 0) {
    operator fun plus(o: Tokens) = Tokens(input + o.input, output + o.output, cacheRead + o.cacheRead, cacheCreation + o.cacheCreation)
    fun toJson(): JSONObject = JSONObject().put("input", input).put("output", output)
        .put("cacheRead", cacheRead).put("cacheCreation", cacheCreation)
}

object StreamJson {
    fun parse(line: String): ClaudeLine {
        val o = try { JSONObject(line) } catch (e: Exception) { return ClaudeLine.Invalid }
        return classify(o)
    }

    fun classify(o: JSONObject): ClaudeLine = when (val type = o.optStringOrNull("type")) {
        "system" -> when (o.optStringOrNull("subtype")) {
            "init" -> ClaudeLine.Init(o.optStringOrNull("session_id"), o.optStringOrNull("model"), o.optStringOrNull("claude_code_version"))
            "background_tasks_changed" -> o.optJSONArray("tasks").let { a ->
                ClaudeLine.BackgroundTasks((0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }
                    .filter { it.optString("task_type") == "local_agent" }
                    .map { JSONObject().put("taskId", it.optStringOrNull("task_id")).put("description", it.optStringOrNull("description")) })
            }
            "task_started" -> ClaudeLine.TaskStarted(o.optStringOrNull("task_id"), o.optStringOrNull("tool_use_id"),
                o.optStringOrNull("description"), o.optStringOrNull("task_type"),
                o.optBoolean("owned_by_subagent", false) || o.has("parent_task_id") || o.optInt("spawn_depth", 1) > 1)
            "task_notification" -> ClaudeLine.TaskNotification(o.optStringOrNull("task_id"), o.optStringOrNull("tool_use_id"),
                o.optStringOrNull("status"), o.optStringOrNull("summary"))
            "compact_boundary" -> o.optJSONObject("compact_metadata").let { m ->
                ClaudeLine.Compacted(m?.takeIf { it.has("pre_tokens") }?.optLong("pre_tokens"), m?.takeIf { it.has("post_tokens") }?.optLong("post_tokens"))
            }
            else -> ClaudeLine.Other(type)
        }
        "rate_limit_event" -> o.optJSONObject("rate_limit_info")?.let { ClaudeLine.RateLimit(it) } ?: ClaudeLine.Other(type)
        "assistant" -> ClaudeLine.Assistant(contextTokens(o))
        "stream_event" -> ClaudeLine.StreamEvent
        "result" -> result(o)
        "control_response" -> o.optJSONObject("response").let { r ->
            ClaudeLine.ControlResponse(r?.optStringOrNull("request_id"), r?.optStringOrNull("subtype"), r?.optStringOrNull("error"))
        }
        "control_request" -> ClaudeLine.ControlRequest(
            o.optStringOrNull("request_id"), o.optJSONObject("request")?.optStringOrNull("subtype"),
        )
        else -> ClaudeLine.Other(type)
    }

    /** The context size an `assistant` message shows (see [ClaudeLine.Assistant]), or null. */
    fun contextTokens(o: JSONObject): Long? {
        if (o.optStringOrNull("parent_tool_use_id") != null) return null
        val u = o.optJSONObject("message")?.optJSONObject("usage") ?: return null
        val n = u.optLong("input_tokens") + u.optLong("cache_read_input_tokens") + u.optLong("cache_creation_input_tokens")
        return if (n > 0 || u.optLong("output_tokens") > 0) n else null
    }

    private fun result(o: JSONObject): ClaudeLine.Result {
        val since = o.optJSONObject("model_usage_since_last_result")
        var cost: Double? = null
        var tokens = Tokens()
        if (since != null) {
            for (model in since.keys()) {
                val m = since.optJSONObject(model) ?: continue
                if (m.has("costUSD")) cost = (cost ?: 0.0) + m.optDouble("costUSD", 0.0)
                tokens += Tokens(
                    m.optLong("inputTokens"), m.optLong("outputTokens"),
                    m.optLong("cacheReadInputTokens"), m.optLong("cacheCreationInputTokens"),
                )
            }
        } else o.optJSONObject("usage")?.let { u ->
            tokens = Tokens(
                u.optLong("input_tokens"), u.optLong("output_tokens"),
                u.optLong("cache_read_input_tokens"), u.optLong("cache_creation_input_tokens"),
            )
        }
        return ClaudeLine.Result(
            subtype = o.optStringOrNull("subtype"),
            isError = o.optBoolean("is_error", false),
            numTurns = if (o.has("num_turns")) o.optInt("num_turns") else null,
            durationMs = if (o.has("duration_ms")) o.optLong("duration_ms") else null,
            totalCostUsd = if (o.has("total_cost_usd")) o.optDouble("total_cost_usd") else null,
            turnCostUsd = cost,
            tokens = tokens,
            usage = o.optJSONObject("usage"),
            turnModelUsage = since,
            terminalReason = o.optStringOrNull("terminal_reason"),
            sessionId = o.optStringOrNull("session_id"),
            apiErrorStatus = if (o.has("api_error_status") && !o.isNull("api_error_status")) o.optInt("api_error_status") else null,
            apiErrorType = o.optStringOrNull("api_error_type"),
            apiError = o.optStringOrNull("api_error"),
            text = o.opt("result") as? String,
            origin = o.optJSONObject("origin")?.optStringOrNull("kind"),
            userMessageUuids = o.optJSONArray("user_message_uuids")?.let { a -> (0 until a.length()).map { a.optString(it) } },
            contextWindows = o.optJSONObject("modelUsage")?.let { mu ->
                mu.keys().asSequence().mapNotNull { k -> mu.optJSONObject(k)?.takeIf { it.has("contextWindow") }?.let { k to it.optLong("contextWindow") } }.toMap()
            } ?: emptyMap(),
        )
    }

    /**
     * A user message line for Claude Code's stdin. With [uuid], Claude Code lists it in the
     * `user_message_uuids` of the result that answers it (and in `command_lifecycle` lines).
     */
    fun userMessage(text: String, uuid: String? = null): String = JSONObject()
        .put("type", "user")
        .put("message", JSONObject().put("role", "user").put("content", text))
        .apply { if (uuid != null) put("uuid", uuid) }
        .toString()

    /** The stream-json control protocol's interrupt (what the Agent SDKs send). */
    fun interruptRequest(requestId: String): String = JSONObject()
        .put("type", "control_request")
        .put("request_id", requestId)
        .put("request", JSONObject().put("subtype", "interrupt"))
        .toString()
}

fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) opt(key)?.toString() else null

private val SECRET = Regex("sk-(ant|or)-[A-Za-z0-9_-]*")

/** Hides anything shaped like an Anthropic key or OAuth token, or an OpenRouter key. */
fun redact(s: String): String = SECRET.replace(s, "[redacted]")
