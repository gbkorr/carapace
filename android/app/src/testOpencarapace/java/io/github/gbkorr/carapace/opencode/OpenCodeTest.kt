package io.github.gbkorr.carapace.opencode

import io.github.gbkorr.carapace.*
import io.github.gbkorr.carapace.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * OpenCode's events → stream-json (core/OpenCode.kt), from SSE captured on the BLU with OpenCode
 * 2.6.7 (the test resources in opencode/: a turn with write, read, edit, glob and grep; a sub-agent
 * with its report answered in OpenCode's own execution; a shell call interrupted).
 */
class OpenCodeTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(name: String): List<JSONObject> = javaClass.getResourceAsStream("/opencode/$name")!!.bufferedReader().readLines()
        .filter { it.startsWith("data: ") }.map { JSONObject(it.removePrefix("data: ")) }

    /** The main session's id: the first session.created without a parent (else the first event's session: a capture begun later). */
    private fun mainSid(evs: List<JSONObject>) = (evs.firstOrNull { it.optString("type") == "session.created" && !it.getJSONObject("data").has("parentID") }
        ?: evs.first { it.optJSONObject("data")?.has("sessionID") == true }).getJSONObject("data").getString("sessionID")

    private fun translate(name: String, uuid: String? = "u1", model: String = "opencode/big-pickle", modelName: String? = null, giveUp: () -> Unit = {},
                          each: (OpenCodeTranslator, JSONObject) -> Unit = { _, _ -> }): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val evs = fixture(name)
        val t = OpenCodeTranslator(model, clock = { 1000 }, modelName = modelName, giveUp = giveUp) { out += JSONObject(it.toString()) }
        t.mainSid = mainSid(evs)
        t.contextLimit = 160_000
        t.prompt(uuid)
        evs.forEach { t.event(it); each(t, it) }
        return out
    }

    private fun blocks(lines: List<JSONObject>, type: String, parent: Boolean = false) = lines
        .filter { it.optString("type") == (if (type == "tool_result") "user" else "assistant") && (it.opt("parent_tool_use_id") is String) == parent }
        .flatMap { l -> l.getJSONObject("message").getJSONArray("content").let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }
        .filter { it.optString("type") == type }

    @Test fun aToolTurn() {
        val lines = translate("tools-2.6.7.sse")
        assertEquals("system", lines.first().getString("type"))
        assertEquals("init", lines.first().getString("subtype"))
        val init = StreamJson.classify(lines.first()) as ClaudeLine.Init
        assertTrue(init.sessionId!!.startsWith("ses_"))
        val uses = blocks(lines, "tool_use")
        assertEquals(listOf("Write", "Read", "Edit", "Glob", "Grep"), uses.map { it.getString("name") })
        assertEquals("/work/notes.txt", uses[0].getJSONObject("input").getString("file_path"))
        assertEquals("beta", uses[2].getJSONObject("input").getString("old_string"))
        assertEquals("BETA", uses[2].getJSONObject("input").getString("new_string"))
        val results = blocks(lines, "tool_result")
        assertEquals(uses.map { it.getString("id") }, results.map { it.getString("tool_use_id") })
        assertTrue(results[1].getString("content").contains("2: beta"))
        assertFalse(results.any { it.getBoolean("is_error") })
        // Text streamed, then the whole text; reasoning as thinking blocks.
        assertTrue(lines.any { it.optString("type") == "stream_event" && it.getJSONObject("event").optJSONObject("delta")?.optString("type") == "text_delta" })
        assertTrue(blocks(lines, "text").last().getString("text").startsWith("Created /work/notes.txt"))
        assertTrue(blocks(lines, "thinking").isNotEmpty())
        // Each step's size as an assistant usage: the last is the context.
        val ctx = lines.filter { it.optString("type") == "assistant" }.mapNotNull { (StreamJson.classify(it) as ClaudeLine.Assistant).contextTokens }
        assertEquals(6, ctx.size)
        assertEquals(2220L + 5888, ctx.last())
        // One result: it answers the prompt, with this turn's tokens (reasoning as output) and cost.
        val res = lines.filter { it.optString("type") == "result" }
        assertEquals(1, res.size)
        val r = StreamJson.classify(res.single()) as ClaudeLine.Result
        assertEquals("success", r.subtype)
        assertFalse(r.isError)
        assertTrue(r.answers("u1"))
        assertEquals(Tokens(8505, 151 + 329, 28928, 0), r.tokens)
        assertEquals(0.0, r.turnCostUsd!!, 0.0)
        assertEquals(6, r.numTurns)
        assertEquals(160_000L, r.contextWindows["opencode/big-pickle"])
        assertTrue(r.text!!.startsWith("Created /work/notes.txt"))
    }

    @Test fun aSubAgentInTheBackground() {
        val lines = translate("subagent-2.6.7.sse")
        val agent = blocks(lines, "tool_use").single { it.getString("name") == "Agent" }
        assertEquals("general", agent.getJSONObject("input").getString("subagent_type"))
        val callId = agent.getString("id")
        // Launched: the card waits for the report.
        val launch = lines.first { it.optString("type") == "user" && it.has("tool_use_result") }
        assertTrue(launch.getJSONObject("tool_use_result").getBoolean("isAsync"))
        val started = lines.single { it.optString("subtype") == "task_started" }
        assertEquals(callId, started.getString("tool_use_id"))
        assertEquals("local_agent", started.getString("task_type"))
        assertFalse(started.has("parent_task_id"))
        // The child's shell call, nested in the card.
        val nested = blocks(lines, "tool_use", parent = true)
        assertEquals(listOf("Bash"), nested.map { it.getString("name") })
        assertEquals("ls /work | wc -l", nested.single().getJSONObject("input").getString("command"))
        assertTrue(lines.filter { it.opt("parent_tool_use_id") is String }.all { it.getString("parent_tool_use_id") == callId })
        // While it runs, a background task; at its end, the report and none.
        val bg = lines.filter { it.optString("subtype") == "background_tasks_changed" }.map { it.getJSONArray("tasks").length() }
        assertEquals(listOf(1, 0), bg)
        val note = lines.single { it.optString("subtype") == "task_notification" }
        assertEquals("completed", note.getString("status"))
        assertEquals("3\n\nPINEAPPLE", note.getString("summary"))
        // The prompt's turn ended before the report; OpenCode's own execution answering it is a turn
        // of its own: an init (no prompt pending), then a result without the prompt's uuid.
        val types = lines.map { it.optString("type") + "/" + it.optString("subtype") }
        val firstResult = types.indexOf("result/success")
        val secondInit = types.withIndex().indexOfFirst { (i, v) -> i > firstResult && v == "system/init" }
        assertTrue(secondInit > firstResult && types.indexOf("system/task_notification") < secondInit)
        val results = lines.filter { it.optString("type") == "result" }.map { StreamJson.classify(it) as ClaudeLine.Result }
        assertEquals(2, results.size)
        assertEquals(listOf("u1"), results[0].userMessageUuids)
        assertNull(results[1].userMessageUuids)
        assertTrue(results[1].text!!.contains("main-done") || results[1].text!!.contains("PINEAPPLE"))
    }

    @Test fun anInterruptedShell() {
        // Two prompts in one capture: a tool turn, then `sleep 60` interrupted.
        val evs = fixture("interrupt-2.6.7.sse")
        val out = ArrayList<JSONObject>()
        val t = OpenCodeTranslator("opencode/deepseek-v4.1-flash-free") { out += JSONObject(it.toString()) }
        t.mainSid = mainSid(evs)
        val second = evs.indexOfFirst { it.optString("type") == "session.inbox.enqueued" && it.toString().contains("sleep 60") }
        t.prompt("u1")
        evs.take(second).forEach { t.event(it) }
        t.prompt("u2")
        var shellsWhileRunning = emptyList<Int>()
        evs.drop(second).forEach { e ->
            // (This capture predates the shells' pids: one as 2.6.7 on the phone sends them.)
            if (e.optString("type") == "shell.created") e.getJSONObject("data").getJSONObject("info").put("pid", 4242)
            t.event(e)
            if (e.optString("type") == "shell.created") shellsWhileRunning = t.runningShells()
        }
        assertEquals(listOf(4242), shellsWhileRunning)
        assertTrue(t.runningShells().isEmpty())
        val results = out.filter { it.optString("type") == "result" }.map { StreamJson.classify(it) as ClaudeLine.Result }
        assertEquals(listOf("success", "error_during_execution"), results.map { it.subtype })
        assertTrue(results[1].isError && results[1].answers("u2") && !results[1].answers("u1"))
        val failed = blocks(out, "tool_result").last()
        assertTrue(failed.getBoolean("is_error"))
    }

    @Test fun aFailedTurnSaysWhy() {
        val out = ArrayList<JSONObject>()
        val t = OpenCodeTranslator("opencode/x") { out += it }
        t.mainSid = "ses_a"
        t.prompt("u")
        fun ev(type: String, data: JSONObject) = t.event(JSONObject().put("type", type).put("data", data.put("sessionID", "ses_a")))
        ev("session.execution.started", JSONObject())
        ev("session.step.failed", JSONObject().put("error", JSONObject().put("type", "provider.free-limit").put("message", "Free usage limit reached.")))
        ev("session.execution.failed", JSONObject().put("error", JSONObject().put("type", "provider.free-limit").put("message", "Free usage limit reached.")))
        val r = StreamJson.classify(out.last()) as ClaudeLine.Result
        assertTrue(r.isError)
        assertTrue(r.text, r.text!!.startsWith("OpenCode's free usage limit is reached") && r.text!!.endsWith("(OpenCode: Free usage limit reached.)"))
        assertEquals("provider.free-limit", r.terminalReason)
        assertNull(r.apiErrorStatus) // not Claude's sign-in
        // Events of other sessions (not ours, not our children's) are ignored.
        val n = out.size
        t.event(JSONObject().put("type", "session.text.ended").put("data", JSONObject().put("sessionID", "ses_other").put("text", "x")))
        assertEquals(n, out.size)
    }

    /**
     * OpenRouter's free GLM 5.3 answered every request with a 429 from its
     * busy upstream pool; OpenCode retried for 95 s and the page said only "Provider returned error"
     * (the owner pressed Stop). Captured on the BLU (2.6.7, `openrouter/z-ai/glm-5.3:free`, variant low):
     * the status line and the failure now carry OpenRouter's own words and say what to do.
     */
    @Test fun anOverloadedFreeOpenRouterModel() {
        // After RETRY_BUDGET (2) retries the app gives up (the process interrupts OpenCode);
        // the rest of the capture (OpenCode's own retries 4…11, its failure) says nothing more.
        var gaveUp = 0
        val lines = translate("openrouter-overloaded-2.6.7.sse", model = "openrouter/z-ai/glm-5.3:free", modelName = "GLM 5.3", giveUp = { gaveUp++ })
        val retries = lines.filter { it.optString("subtype") == "retry" }
        assertEquals(listOf(2, 3), retries.map { it.getInt("attempt") })
        assertEquals(1, gaveUp)
        assertTrue(retries.all { it.getString("error") == "z-ai/glm-5.3:free is temporarily rate-limited upstream." })
        assertTrue(retries.all { it.getLong("retry_at") > 1798399449000 })
        val r = StreamJson.classify(lines.last()) as ClaudeLine.Result
        assertTrue(r.isError)
        assertEquals(OpenCodeTranslator.BUSY, r.terminalReason)
        assertEquals("GLM 5.3 is busy right now. Pick another model and resend.", r.text)
        assertEquals(listOf("u1"), r.userMessageUuids)
        assertEquals(1, lines.count { it.optString("type") == "result" })
        assertFalse(lines.any { it.optString("terminal_reason") == "aborted_tools" })
        // The same capture ending with our interrupt (as on the phone): the busy words too, not "Interrupted".
        val evs = fixture("openrouter-overloaded-2.6.7.sse")
        val sid = mainSid(evs)
        val cut = evs.indexOfFirst { it.optString("type") == "session.retry.scheduled" && it.getJSONObject("data").optInt("attempt") == 4 }
        val out = ArrayList<JSONObject>()
        val t = OpenCodeTranslator("openrouter/z-ai/glm-5.3:free", clock = { 1000 }) { out += JSONObject(it.toString()) }
        t.mainSid = sid
        t.prompt("u2")
        evs.take(cut + 1).forEach { t.event(it) }
        t.event(JSONObject().put("type", "session.execution.interrupted").put("data", JSONObject().put("sessionID", sid)))
        val r2 = StreamJson.classify(out.last()) as ClaudeLine.Result
        assertEquals(OpenCodeTranslator.BUSY, r2.terminalReason)
        assertEquals("z-ai/glm-5.3:free is busy right now. Pick another model and resend.", r2.text) // no name given: the id
        // OpenRouter's words for an overloaded upstream when OpenCode fails first (still errorText's).
        val err = evs.last { it.optString("type") == "session.step.failed" }.getJSONObject("data").getJSONObject("error")
        val words = t.errorText(err.getString("type"), err.optString("message"), err)
        assertTrue(words, words.startsWith("This model is overloaded at its provider right now (OpenRouter's free models share a busy pool)"))
        assertTrue(words, words.endsWith("(OpenRouter: z-ai/glm-5.3:free is temporarily rate-limited upstream. Please retry shortly, " +
            "or add your own provider key to use your own limits: https://openrouter.ai/workspaces/default/byok)"))
    }

    /** Limits with words of their own keep them when the budget runs out; a later execution starts afresh. */
    @Test fun theRetryBudget() {
        val sid = "ses_1"
        fun ev(type: String, d: JSONObject = JSONObject()) = JSONObject().put("type", type).put("data", d.put("sessionID", sid))
        fun retry(n: Int, type: String) = ev("session.retry.scheduled", JSONObject().put("attempt", n).put("at", 1)
            .put("error", JSONObject().put("type", type).put("message", "m")))
        val out = ArrayList<JSONObject>()
        var gaveUp = 0
        val t = OpenCodeTranslator("opencode/big-pickle", modelName = "Big Pickle", giveUp = { gaveUp++ }) { out += JSONObject(it.toString()) }
        t.mainSid = sid
        t.prompt("u1")
        listOf(ev("session.execution.started"), retry(2, "provider.free-limit"), retry(3, "provider.free-limit"), retry(4, "provider.free-limit"),
            retry(5, "provider.free-limit"), ev("session.execution.interrupted")).forEach(t::event)
        assertEquals(1, gaveUp)
        val r = StreamJson.classify(out.last()) as ClaudeLine.Result
        assertEquals("provider.free-limit", r.terminalReason)
        assertTrue(r.text, r.text!!.startsWith("OpenCode's free usage limit is reached"))
        // The next turn: retries count again, and a plain interrupt is an interrupt.
        t.prompt("u2")
        listOf(ev("session.execution.started"), retry(2, "provider.rate-limit"), ev("session.execution.interrupted")).forEach(t::event)
        assertEquals(1, gaveUp)
        assertEquals("aborted_tools", (StreamJson.classify(out.last()) as ClaudeLine.Result).terminalReason)
        // Given up, but the request got through first: the answer wins.
        t.prompt("u3")
        listOf(ev("session.execution.started"), retry(4, "provider.rate-limit"), ev("session.text.ended", JSONObject().put("text", "hi")),
            ev("session.execution.succeeded")).forEach(t::event)
        assertEquals(2, gaveUp)
        val ok = StreamJson.classify(out.last()) as ClaudeLine.Result
        assertFalse(ok.isError)
        assertEquals("hi", ok.text)
    }

    @Test fun toolNamesAndKeys() {
        val (n, i) = OpenCodeTranslator.mapTool("shell", JSONObject().put("command", "ls").put("background", true).put("workdir", "/work"))
        assertEquals("Bash", n)
        assertEquals("ls", i.getString("command")); assertTrue(i.getBoolean("run_in_background")); assertEquals("/work", i.getString("workdir"))
        assertEquals("Grep" to "*.kt", OpenCodeTranslator.mapTool("grep", JSONObject().put("include", "*.kt")).let { it.first to it.second.getString("glob") })
        assertEquals("WebFetch", OpenCodeTranslator.mapTool("webfetch", JSONObject().put("url", "https://x")).first)
        assertEquals("Agent", OpenCodeTranslator.mapTool("subagent", JSONObject()).first)
        assertEquals("execute", OpenCodeTranslator.mapTool("execute", JSONObject().put("code", "1")).first) // code mode: as it is
        assertEquals(Tokens(1, 5, 3, 4), OpenCodeTranslator.tokensOf(JSONObject("""{"input":1,"output":2,"reasoning":3,"cache":{"read":3,"write":4}}""")))
        assertEquals(12345, OpenCodeTranslator.pgrpOfStat("9418 (sleep (x)) S 9400 12345 12345 0 -1 4194560"))
    }

    /** What a session costs (AgentBackend.limits; measured on the BLU): 1 slot, 2 turns, warm 1 minute. */
    @Test fun limits() {
        val blu = PhoneMemory(3648, 2507, 15)
        val a = OpenCodeBackend.limits
        assertEquals(a, AutoLimits.current)
        assertEquals(1, AutoLimits.execSlots(blu, a))
        assertEquals(2, AutoLimits.turns(blu, "exec", a))
        assertEquals(4, AutoLimits.turns(PhoneMemory((5.5 * 1024).toLong(), (2.75 * 1024).toLong(), 15), "exec", a))
        val s = Settings()
        assertEquals(1.0, s.warmMinutes, 0.0) // idle OpenCode costs ~400 MB
        assertEquals(60_000L, s.warmMs)
        assertEquals(1, s.execLimit(AutoLimits.FALLBACK)); assertEquals(2, s.turnsLimit(AutoLimits.FALLBACK))
    }

    @Test fun theCommand() {
        val st = Settings()
        val cat = ModelCatalog(listOf(ModelInfo("deepseek-v4.1-flash-free", "deepseek-v4.1-flash-free", "DeepSeek", "", true, listOf("low", "high", "max")),
            ModelInfo("big-pickle", "big-pickle", "Big Pickle", "", false, emptyList())), "big-pickle", "builtin", null, 0)
        val policy = ModelPolicy(st, cat)
        val c = OpenCodeCommand().build(SessionStart("s1", "deepseek-v4.1-flash-free", "max", "ses_old", st, policy, null, gated = true))
        assertEquals(listOf("serve", "--stdio", "--hostname", "127.0.0.1"), c.args)
        assertEquals("opencode/deepseek-v4.1-flash-free", c.env[OpenCodeCommand.MODEL_ENV])
        assertEquals("high", c.effort) // the owner's max (high by default)
        assertEquals("high", c.env[OpenCodeCommand.VARIANT_ENV])
        assertEquals("ses_old", c.env[OpenCodeCommand.RESUME_ENV])
        assertEquals("1", c.env["CARAPACE_GATE"])
        assertEquals("1", c.env["OPENCODE_DISABLE_PROJECT_CONFIG"])
        assertEquals("DeepSeek", c.env[OpenCodeCommand.NAME_ENV]) // for the busy message
        assertTrue(c.env.getValue("OPENCODE_SERVER_PASSWORD").length >= 32)
        val d = OpenCodeCommand().build(SessionStart("s1", null, null, null, st, policy, null, gated = false))
        assertEquals("opencode/big-pickle", d.env[OpenCodeCommand.MODEL_ENV])
        assertFalse(d.env.containsKey("CARAPACE_GATE") || d.env.containsKey(OpenCodeCommand.VARIANT_ENV))
    }

    @Test fun releases() {
        val r = OpenCodeReleases.parse(javaClass.getResourceAsStream("/opencode/release-v2.6.7.json")!!.bufferedReader().readText())
        assertEquals("2.6.7", r.version)
        assertEquals(127608651L, r.size)
        assertEquals("0dfa90d9c80b232d017b6d14432306e47ed491eb9e99efdf2a8c2b4e261ee184", r.sha256)
        assertTrue(r.url.endsWith("/v2.6.7/opencode-linux-arm64.tar.gz"))
        assertEquals("2.6.7", OpenCodeReleases.versionOf("opencode v2.6.7\n"))
        assertEquals("2.6.7", OpenCodeReleases.versionOf("2.6.7"))
        assertEquals("https://x/releases/tags/v2.6.8", OpenCodeReleases.url("https://x/releases", "2.6.8"))
        assertThrowsIae { OpenCodeReleases.parse("""{"tag_name":"v2.6.7","assets":[{"name":"opencode-linux-arm64.tar.gz","size":5,"browser_download_url":"https://x"}]}""") }
    }

    private fun assertThrowsIae(f: () -> Unit) {
        try { f(); throw AssertionError("no exception") } catch (e: IllegalArgumentException) {}
    }

    /**
     * The whole path through SessionManager: a fake OpenCode process that answers a prompt with the
     * sub-agent capture's events, translated. The prompt's turn, then OpenCode's own (the report).
     */
    @Test fun throughTheSessionManager() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val evs = fixture("subagent-2.6.7.sse")
        val launcher = AgentLauncher { _, _, _ ->
            val out = LineQueueInputStream()
            val t = OpenCodeTranslator("opencode/big-pickle") { out.put(it.toString()) }
            t.mainSid = mainSid(evs)
            object : AgentProcess {
                @Volatile var alive = true
                override val stdout: InputStream = out
                override val stderr: InputStream = LineQueueInputStream().also { it.close() }
                override val stdin: OutputStream = LineOutputStream(onLine = { line ->
                    val o = JSONObject(line)
                    if (o.optString("type") == "user") { t.prompt(o.optString("uuid")); Thread { evs.forEach { t.event(it) } }.start() }
                }, onClose = { alive = false; out.close() })
                override fun isAlive() = alive
                override fun waitFor(): Int { while (alive) Thread.sleep(10); return 0 }
                override fun kill() { alive = false; out.close() }
            }
        }
        val m = SessionManager(File(tmp.root, "sessions"), { Settings(warmMinutes = 10.0) }, launcher,
            SlotGate({ 3 }, { 0 }, { null }, pollMs = 20), StatsStore(File(tmp.root, "stats")), scope, command = OpenCodeCommand())
        try {
            val s = m.create("c")
            val l = m.subscribe(s)!!
            assertEquals(PromptResult.STARTED, m.prompt(s, "use a subagent", "c"))
            val seen = ArrayList<JSONObject>()
            runBlocking {
                withTimeout(10_000) {
                    var idles = 0
                    while (idles < 2) {
                        val o = JSONObject(l.channel.receive())
                        seen += o
                        if (o.optString("type") == "status" && o.optString("status") == "idle") idles++
                    }
                }
            }
            val unprompted = seen.single { it.optString("type") == "unprompted" }
            assertEquals(2, unprompted.getInt("turn"))
            assertEquals("3\n\nPINEAPPLE", unprompted.getJSONArray("reports").getJSONObject(0).getString("summary"))
            val info = m.info(s)
            assertTrue(info.getString("claudeSessionId").startsWith("ses_"))
            assertEquals(2, info.getInt("turns"))
            assertTrue(info.getJSONObject("context").getLong("tokens") > 0)
        } finally { m.shutdown(); scope.cancel() }
    }

    @Test fun lineStreams() {
        val q = LineQueueInputStream()
        q.put("a"); q.put("bc"); q.close(); q.put("lost")
        assertEquals("a\nbc\n", q.readBytes().toString(Charsets.UTF_8))
        val got = ArrayList<String>()
        var closed = false
        val o = LineOutputStream({ got += it }, { closed = true })
        o.write("x\ny".toByteArray()); o.write("z\n\n".toByteArray()); o.close()
        assertEquals(listOf("x", "yz"), got)
        assertTrue(closed)
        assertEquals(0, JSONArray().length())
    }
}
