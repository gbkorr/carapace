package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamJsonTest {
    @Test fun init() {
        val l = StreamJson.parse("""{"type":"system","subtype":"init","cwd":"/work","session_id":"abc","model":"claude-sonnet-5-6"}""")
        assertEquals(ClaudeLine.Init("abc", "claude-sonnet-5-6"), l)
    }

    @Test fun otherSystemAndPassThrough() {
        assertEquals(ClaudeLine.Other("system"), StreamJson.parse("""{"type":"system","subtype":"status","status":"requesting"}"""))
        assertEquals(ClaudeLine.Assistant(null), StreamJson.parse("""{"type":"assistant","message":{}}"""))
        assertEquals(ClaudeLine.Other("rate_limit_event"), StreamJson.parse("""{"type":"rate_limit_event"}"""))
        assertEquals(ClaudeLine.StreamEvent, StreamJson.parse("""{"type":"stream_event","event":{"type":"message_stop"}}"""))
    }

    @Test fun invalid() {
        assertEquals(ClaudeLine.Invalid, StreamJson.parse("not json"))
        assertEquals(ClaudeLine.Invalid, StreamJson.parse("[1,2]"))
    }

    /** The second result of a process measured on the phone (cumulative total, per-turn since_last). */
    @Test fun resultPerTurnCost() {
        val line = """{"duration_api_ms":1236,"stop_reason":"end_turn","session_id":"s1","total_cost_usd":0.021788,
            "usage":{"input_tokens":4,"cache_creation_input_tokens":263,"cache_read_input_tokens":18697,"output_tokens":4},
            "modelUsage":{"claude-sonnet-5-6":{"inputTokens":6,"outputTokens":55,"costUSD":0.021788}},
            "terminal_reason":"completed","is_error":false,"num_turns":1,"subtype":"success","result":"ok","type":"result","duration_ms":509,
            "model_usage_since_last_result":{"claude-sonnet-5-6":{"inputTokens":4,"outputTokens":4,"cacheReadInputTokens":18697,
            "cacheCreationInputTokens":263,"costUSD":0.0029697}}}""".replace("\n", "")
        val r = StreamJson.parse(line) as ClaudeLine.Result
        assertEquals("success", r.subtype)
        assertEquals(false, r.isError)
        assertEquals(1, r.numTurns)
        assertEquals(509L, r.durationMs)
        assertEquals(0.021788, r.totalCostUsd!!, 1e-9)
        assertEquals(0.0029697, r.turnCostUsd!!, 1e-9)
        assertEquals(Tokens(4, 4, 18697, 263), r.tokens)
        assertEquals("completed", r.terminalReason)
        assertEquals("s1", r.sessionId)
    }

    @Test fun resultWithoutSinceLastFallsBackToUsage() {
        val r = StreamJson.parse("""{"type":"result","subtype":"error_during_execution","is_error":true,"total_cost_usd":0.5,
            "usage":{"input_tokens":2,"output_tokens":51,"cache_read_input_tokens":14483,"cache_creation_input_tokens":4214},
            "terminal_reason":"aborted_tools"}""".replace("\n", "")) as ClaudeLine.Result
        assertNull(r.turnCostUsd)
        assertTrue(r.isError)
        assertEquals(Tokens(2, 51, 14483, 4214), r.tokens)
        assertNull(r.numTurns)
    }

    @Test fun controlResponse() {
        assertEquals(ClaudeLine.ControlResponse("r2", "success", null),
            StreamJson.parse("""{"type":"control_response","response":{"subtype":"success","request_id":"r2","response":{"still_queued":[]}}}"""))
        assertEquals(ClaudeLine.ControlResponse("r3", "error", "nope"),
            StreamJson.parse("""{"type":"control_response","response":{"subtype":"error","request_id":"r3","error":"nope"}}"""))
        assertEquals(ClaudeLine.ControlRequest("q1", "can_use_tool"),
            StreamJson.parse("""{"type":"control_request","request_id":"q1","request":{"subtype":"can_use_tool"}}"""))
    }

    @Test fun outgoingLines() {
        val u = JSONObject(StreamJson.userMessage("hi \"there\"\nline2"))
        assertEquals("user", u.getString("type"))
        assertEquals("user", u.getJSONObject("message").getString("role"))
        assertEquals("hi \"there\"\nline2", u.getJSONObject("message").getString("content"))
        assertTrue('\n' !in StreamJson.userMessage("a\nb"))
        val i = JSONObject(StreamJson.interruptRequest("x1"))
        assertEquals("control_request", i.getString("type"))
        assertEquals("x1", i.getString("request_id"))
        assertEquals("interrupt", i.getJSONObject("request").getString("subtype"))
    }

    @Test fun originUuidsAndBackgroundAgents() {
        // Shapes recorded on the BLU with Claude Code 2.1.358.
        val own = StreamJson.parse("""{"type":"result","subtype":"success","is_error":false,"user_message_uuid":"u1","user_message_uuids":["u1"],"result":"ok"}""") as ClaudeLine.Result
        assertEquals(listOf("u1"), own.userMessageUuids)
        assertTrue(own.answers("u1"))
        assertFalse(own.answers("u2"))
        val notification = StreamJson.parse("""{"type":"result","subtype":"success","is_error":false,"num_turns":0,"result":"","origin":{"kind":"task-notification"}}""") as ClaudeLine.Result
        assertEquals("task-notification", notification.origin)
        assertFalse(notification.answers("u1"))
        // No uuids listed (an older Claude Code, or an interrupted turn's error result): it's the turn's.
        assertTrue((StreamJson.parse("""{"type":"result","subtype":"error_during_execution","is_error":true}""") as ClaudeLine.Result).answers("u1"))
        val bg = StreamJson.parse("""{"type":"system","subtype":"background_tasks_changed","tasks":[{"task_id":"a","task_type":"local_agent","description":"Look"},{"task_id":"b","task_type":"local_bash"}]}""") as ClaudeLine.BackgroundTasks
        assertEquals(1, bg.agents)
        assertEquals("a", bg.tasks[0].getString("taskId"))
        assertEquals("Look", bg.tasks[0].getString("description"))
        assertEquals(0, (StreamJson.parse("""{"type":"system","subtype":"background_tasks_changed","tasks":[]}""") as ClaudeLine.BackgroundTasks).agents)
        assertEquals(ClaudeLine.TaskStarted("a", "toolu_1", "Look", "local_agent", false),
            StreamJson.parse("""{"type":"system","subtype":"task_started","task_id":"a","tool_use_id":"toolu_1","description":"Look","task_type":"local_agent","is_backgrounded":true}"""))
        assertEquals(ClaudeLine.TaskStarted("c", "toolu_3", "Inner", "local_agent", true),
            StreamJson.parse("""{"type":"system","subtype":"task_started","task_id":"c","tool_use_id":"toolu_3","description":"Inner","task_type":"local_agent","spawn_depth":2,"parent_task_id":"a"}"""))
        assertEquals(ClaudeLine.TaskStarted("b", "toolu_2", "Sleep", "local_bash", true),
            StreamJson.parse("""{"type":"system","subtype":"task_started","task_id":"b","tool_use_id":"toolu_2","description":"Sleep","task_type":"local_bash","owned_by_subagent":true}"""))
        assertEquals(ClaudeLine.TaskNotification("a", "toolu_1", "completed", "kumquat"),
            StreamJson.parse("""{"type":"system","subtype":"task_notification","task_id":"a","tool_use_id":"toolu_1","status":"completed","summary":"kumquat"}"""))
        assertEquals("u9", JSONObject(StreamJson.userMessage("hi", "u9")).getString("uuid"))
        assertFalse(JSONObject(StreamJson.userMessage("hi")).has("uuid"))
    }

    @Test fun redaction() {
        assertEquals("token [redacted] end", redact("token sk-ant-oat01-AbC_d-9 end"))
    }

    /** The usage reading, the context's size, compaction (shapes from tests/web/fixtures). */
    @Test fun usageContextAndCompaction() {
        val rl = StreamJson.parse("""{"type":"rate_limit_event","rate_limit_info":{"status":"allowed","resetsAt":1798227000,"rateLimitType":"five_hour",
            "unifiedWindows":{"five_hour":{"utilization":0.51,"resetsAt":1798227000,"status":"allowed"},"seven_day":{"utilization":0.27,"resetsAt":1798437600,"status":"allowed"}}}}""".replace("\n", ""))
        assertTrue(rl is ClaudeLine.RateLimit)
        val a = StreamJson.parse("""{"type":"assistant","message":{"usage":{"input_tokens":2,"cache_creation_input_tokens":35048,"cache_read_input_tokens":14660,"output_tokens":6}}}""")
        assertEquals(ClaudeLine.Assistant(49710), a)
        // A sub-agent's message, and a synthetic one with no usage: not the conversation's context.
        assertEquals(ClaudeLine.Assistant(null), StreamJson.parse("""{"type":"assistant","parent_tool_use_id":"toolu_1","message":{"usage":{"input_tokens":5}}}"""))
        assertEquals(ClaudeLine.Assistant(null), StreamJson.parse("""{"type":"assistant","message":{"usage":{"input_tokens":0,"output_tokens":0}}}"""))
        assertEquals(ClaudeLine.Compacted(79652, 3701), StreamJson.parse("""{"type":"system","subtype":"compact_boundary","compact_metadata":{"trigger":"auto","pre_tokens":79652,"post_tokens":3701}}"""))
        val r = StreamJson.parse("""{"type":"result","subtype":"success","modelUsage":{"claude-haiku-5-5":{"costUSD":0.007,"contextWindow":1000000},"x":{"costUSD":0}}}""") as ClaudeLine.Result
        assertEquals(mapOf("claude-haiku-5-5" to 1_000_000L), r.contextWindows)
    }
}
