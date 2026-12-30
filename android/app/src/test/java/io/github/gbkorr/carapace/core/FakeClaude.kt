package io.github.gbkorr.carapace.core

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A stand-in for Claude Code speaking stream-json, with the shapes measured on the phone. A user
 * message containing SLOW runs until interrupted (10 s at most); DIE exits with code 3 mid-turn;
 * IGNORE_INTERRUPT makes a SLOW turn ignore interrupts; BACKGROUND sends a second, unprompted
 * result 200 ms after the turn's; REVOKED answers as Claude Code does with a revoked token;
 * CREDITS as it does for a model the plan doesn't include (Fable on Pro); NOTIFY_FIRST first sends
 * the empty `origin: task-notification` result Claude Code 2.1.358 sends at a --resume for a
 * sub-agent the last process left unfinished; BG_AGENT starts a background sub-agent that reports
 * 600 ms after the turn's result (background_tasks_changed, task_started, task_notification, an
 * unprompted turn with `origin`; LATE: 1.5 s; NESTED: it runs a sub-agent of its own first; REPORT_WAIT: the report's turn takes 500 ms), as the
 * Agent tool does by default in 2.1.358; PARALLEL starts two that both report inside the turn,
 * then (recorded: `subagent-bg-parallel`) an empty unprompted result and one that answers both;
 * RATE=0.42 sends a `rate_limit_event` with the 5-hour window at that utilization (REJECTED: status rejected);
 * anything else answers at once. Results list the prompt's `uuid` in `user_message_uuids`. Each
 * result costs $0.01 (cumulative total_cost_usd, per-turn model_usage_since_last_result).
 */
class FakeClaude(val args: List<String>, val sessionId: String = "fake-" + System.nanoTime()) : AgentProcess {
    private val inPipe = Pipe.open()
    private val outPipe = Pipe.open()
    private val errPipe = Pipe.open()
    override val stdin: OutputStream = Channels.newOutputStream(inPipe.sink())
    override val stdout: InputStream = Channels.newInputStream(outPipe.source())
    override val stderr: InputStream = Channels.newInputStream(errPipe.source())
    private val out = Channels.newOutputStream(outPipe.sink())
    private val err = Channels.newOutputStream(errPipe.sink())
    private val exited = CountDownLatch(1)
    @Volatile private var code = 0
    @Volatile private var killed = false
    @Volatile private var interrupted = CountDownLatch(1)
    @Volatile var ignoreInterrupt = false
    private var total = 0.0
    private var results = 0
    val received = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true) { run() }
    }

    private fun emit(o: JSONObject) {
        synchronized(out) { out.write((o.toString() + "\n").toByteArray()); out.flush() }
    }

    private fun run() {
        val sid = args.indexOf("--resume").takeIf { it >= 0 }?.let { args[it + 1] } ?: sessionId
        if (sid == "missing") { err.write("No conversation found with session ID: missing\n".toByteArray()); finish(1); return }
        val reader = Channels.newInputStream(inPipe.source()).bufferedReader()
        var turn: Thread? = null
        while (!killed) {
            val line = try { reader.readLine() } catch (e: Exception) { null } ?: break
            received += line
            val o = JSONObject(line)
            when (o.optString("type")) {
                "user" -> {
                    val text = o.getJSONObject("message").getString("content")
                    interrupted = CountDownLatch(1)
                    if ("IGNORE_INTERRUPT" in text) ignoreInterrupt = true
                    val uuid = o.optString("uuid").takeIf { it.isNotEmpty() }
                    turn = thread(isDaemon = true) { turn(sid, text, uuid) }
                }
                "control_request" -> if (!ignoreInterrupt) {
                    emit(JSONObject("""{"type":"control_response","response":{"subtype":"success","request_id":"${o.getString("request_id")}","response":{"still_queued":[]}}}"""))
                    interrupted.countDown()
                }
            }
        }
        turn?.join(2000)
        finish(0)
    }

    private fun turn(sid: String, text: String, uuid: String? = null) {
        if ("NOTIFY_FIRST" in text) {
            emit(JSONObject().put("type", "system").put("subtype", "task_notification").put("status", "stopped").put("reason", "unfinished_at_resume"))
            emit(JSONObject().put("type", "system").put("subtype", "init").put("session_id", sid).put("model", "fake"))
            emit(JSONObject().put("type", "result").put("subtype", "success").put("is_error", false).put("num_turns", 0)
                .put("total_cost_usd", total).put("result", "").put("model_usage_since_last_result", JSONObject())
                .put("origin", JSONObject().put("kind", "task-notification")).put("session_id", sid))
        }
        emit(JSONObject().put("type", "system").put("subtype", "init").put("session_id", sid).put("model", "fake"))
        if ("DIE" in text) { err.write("boom\n".toByteArray()); finish(3); return }
        if ("REVOKED" in text) { revoked(sid); return }
        if ("CREDITS" in text) { credits(sid); return }
        Regex("RATE=([0-9.]+)").find(text)?.let { m ->
            val st = if ("REJECTED" in text) "rejected" else "allowed"
            emit(JSONObject("""{"type":"rate_limit_event","rate_limit_info":{"status":"$st","resetsAt":1798227000,"rateLimitType":"five_hour",
                "unifiedWindows":{"five_hour":{"utilization":${m.groupValues[1]},"resetsAt":1798227000,"status":"$st"},
                "seven_day":{"utilization":0.27,"resetsAt":1798437600,"status":"allowed"}}}}"""))
        }
        emit(JSONObject("""{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi"}}}"""))
        var subtype = "success"
        if ("SLOW" in text) {
            if (interrupted.await(10, TimeUnit.SECONDS)) subtype = "error_during_execution"
        }
        if (killed) return
        if ("PARALLEL" in text) {
            emit(JSONObject("""{"type":"system","subtype":"background_tasks_changed","tasks":[{"task_id":"p1","task_type":"local_agent","description":"Alpha"},{"task_id":"p2","task_type":"local_agent","description":"Beta"}]}"""))
            emit(JSONObject("""{"type":"system","subtype":"task_started","task_id":"p1","tool_use_id":"toolu_p1","description":"Alpha","task_type":"local_agent","is_backgrounded":true}"""))
            emit(JSONObject("""{"type":"system","subtype":"task_started","task_id":"p2","tool_use_id":"toolu_p2","description":"Beta","task_type":"local_agent","is_backgrounded":true}"""))
            emit(JSONObject("""{"type":"system","subtype":"task_notification","task_id":"p1","tool_use_id":"toolu_p1","status":"completed","summary":"alpha"}"""))
            emit(JSONObject("""{"type":"system","subtype":"task_notification","task_id":"p2","tool_use_id":"toolu_p2","status":"completed","summary":"beta"}"""))
            emit(JSONObject("""{"type":"system","subtype":"background_tasks_changed","tasks":[]}"""))
            result(sid, text, subtype, uuid)
            Thread.sleep(100)
            emit(JSONObject().put("type", "system").put("subtype", "init").put("session_id", sid).put("model", "fake"))
            emit(JSONObject().put("type", "result").put("subtype", "success").put("is_error", false).put("num_turns", 0)
                .put("total_cost_usd", total).put("result", "").put("model_usage_since_last_result", JSONObject())
                .put("origin", JSONObject().put("kind", "task-notification")).put("session_id", sid))
            Thread.sleep(100)
            emit(JSONObject().put("type", "system").put("subtype", "init").put("session_id", sid).put("model", "fake"))
            result(sid, "alpha beta", "success", origin = "task-notification")
            return
        }
        if ("BG_AGENT" in text) {
            emit(JSONObject("""{"type":"system","subtype":"background_tasks_changed","tasks":[{"task_id":"a1","task_type":"local_agent","description":"Look around"}]}"""))
            emit(JSONObject("""{"type":"system","subtype":"task_started","task_id":"a1","tool_use_id":"toolu_bg","description":"Look around","task_type":"local_agent","is_backgrounded":true}"""))
        }
        result(sid, text, subtype, uuid)
        if ("BG_AGENT" in text) {
            Thread.sleep(if ("LATE" in text) 1500 else 600)
            if (killed) return
            if ("NESTED" in text) { // the sub-agent's own sub-agent: reported to it, not to the conversation
                emit(JSONObject("""{"type":"system","subtype":"task_started","task_id":"a2","tool_use_id":"toolu_in","description":"Inner","task_type":"local_agent","is_backgrounded":false,"spawn_depth":2,"parent_task_id":"a1"}"""))
                emit(JSONObject("""{"type":"system","subtype":"task_notification","task_id":"a2","tool_use_id":"toolu_in","status":"completed","summary":"inner"}"""))
            }
            emit(JSONObject("""{"type":"system","subtype":"task_notification","task_id":"a1","tool_use_id":"toolu_bg","status":"completed","summary":"done"}"""))
            emit(JSONObject("""{"type":"system","subtype":"background_tasks_changed","tasks":[]}"""))
            emit(JSONObject().put("type", "system").put("subtype", "init").put("session_id", sid).put("model", "fake"))
            if ("REPORT_WAIT" in text) Thread.sleep(500)
            result(sid, "agent reported", "success", origin = "task-notification")
        }
        // BACKGROUND: Claude Code carries on by itself after the turn (a background task's end).
        if ("BACKGROUND" in text) { Thread.sleep(200); result(sid, "background", "success") }
    }

    private fun result(sid: String, text: String, subtype: String, uuid: String? = null, origin: String? = null) {
        emit(JSONObject().put("type", "assistant").put("message", JSONObject().put("role", "assistant")
            .put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", "echo: $text")))
            .put("usage", JSONObject().put("input_tokens", 3).put("cache_read_input_tokens", 100).put("cache_creation_input_tokens", 10).put("output_tokens", 4))))
        total += 0.01; results++
        emit(JSONObject().put("type", "result").put("subtype", subtype).put("is_error", subtype != "success")
            .put("num_turns", 1).put("duration_ms", 5).put("total_cost_usd", total)
            .put("terminal_reason", if (subtype == "success") "completed" else "aborted_tools")
            .put("usage", JSONObject().put("input_tokens", 3).put("output_tokens", 4))
            .put("model_usage_since_last_result", JSONObject().put("fake", JSONObject()
                .put("inputTokens", 3).put("outputTokens", 4).put("cacheReadInputTokens", 100)
                .put("cacheCreationInputTokens", 10).put("costUSD", 0.01)))
            .put("modelUsage", JSONObject().put("fake", JSONObject().put("costUSD", total).put("contextWindow", 200_000)))
            .put("session_id", sid)
            .apply {
                if (uuid != null) put("user_message_uuids", org.json.JSONArray().put(uuid))
                if (origin != null) put("origin", JSONObject().put("kind", origin))
            })
    }

    /** What Claude Code 2.1.358 sends with a revoked token (recorded on the BLU). */
    private fun revoked(sid: String) {
        val msg = "Failed to authenticate: OAuth token revoked. Set CLAUDE_CODE_OAUTH_TOKEN to a new token from `claude setup-token`, or unset it and run `claude auth login`."
        emit(JSONObject().put("type", "system").put("subtype", "api_retry").put("attempt", 1).put("error_status", 401).put("error", "authentication_failed"))
        emit(JSONObject().put("type", "assistant").put("error", "authentication_failed").put("is_api_error_message", true)
            .put("api_error_status", 401).put("api_error", "token_revoked").put("api_error_type", "authentication_error")
            .put("message", JSONObject().put("role", "assistant").put("model", "<synthetic>")
                .put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", msg)))))
        emit(JSONObject().put("type", "result").put("subtype", "success").put("is_error", true).put("num_turns", 1)
            .put("duration_ms", 2446).put("total_cost_usd", 0).put("terminal_reason", "api_error")
            .put("api_error_status", 401).put("api_error_type", "authentication_error").put("api_error", "token_revoked")
            .put("result", msg).put("usage", JSONObject()).put("modelUsage", JSONObject()).put("session_id", sid))
    }

    /** What Claude Code 2.1.358 sends for Fable on a Pro plan (recorded on the BLU). */
    private fun credits(sid: String) {
        val msg = "Fable 5.2 requires usage credits. Switch to another model to continue."
        emit(JSONObject().put("type", "assistant").put("error", "rate_limit")
            .put("message", JSONObject().put("role", "assistant").put("model", "<synthetic>")
                .put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", msg)))))
        emit(JSONObject().put("type", "result").put("subtype", "success").put("is_error", true).put("num_turns", 1)
            .put("duration_ms", 900).put("total_cost_usd", 0).put("terminal_reason", "api_error")
            .put("api_error_status", 429).put("api_error_type", "rate_limit_error").put("api_error", "model_requires_usage_credits")
            .put("result", msg).put("usage", JSONObject()).put("modelUsage", JSONObject()).put("session_id", sid))
    }

    private fun finish(c: Int) {
        if (exited.count == 0L) return
        code = c
        try { out.close() } catch (_: Exception) {}
        try { err.close() } catch (_: Exception) {}
        exited.countDown()
    }

    override fun isAlive() = exited.count > 0
    override fun waitFor(): Int { exited.await(); return code }
    override fun kill() { killed = true; interrupted.countDown(); finish(137) }
}

/** Records every launch. */
class FakeLauncher : AgentLauncher {
    val launches = CopyOnWriteArrayList<Pair<String, FakeClaude>>()
    val envs = CopyOnWriteArrayList<Map<String, String>>()
    override fun launch(sessionId: String, args: List<String>, env: Map<String, String>): AgentProcess =
        FakeClaude(args).also { launches += sessionId to it; envs += env }
}
