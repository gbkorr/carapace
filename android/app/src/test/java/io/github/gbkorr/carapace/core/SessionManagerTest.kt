package io.github.gbkorr.carapace.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionManagerTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private lateinit var launcher: FakeLauncher
    private lateinit var stats: StatsStore
    private var settings = Settings(warmMinutes = 10.0)
    private lateinit var gate: SlotGate
    private lateinit var m: SessionManager
    private var now = 1_000_000L
    private val sessionsDir get() = File(tmp.root, "sessions")

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        launcher = FakeLauncher()
        stats = StatsStore(File(tmp.root, "stats"))
        gate = SlotGate({ settings.maxConcurrentTurns ?: 3 }, { 0 }, { null }, pollMs = 20)
        m = newManager()
    }

    private fun newManager() = SessionManager(sessionsDir, { settings }, launcher, gate, stats, scope,
        clock = { now }, interruptGraceMs = 300)

    @After fun tearDown() { m.shutdown(); scope.cancel() }

    /** Events until one matches [until] (inclusive), as parsed objects. */
    private fun collect(l: Listener, until: (JSONObject) -> Boolean): List<JSONObject> = runBlocking {
        val out = mutableListOf<JSONObject>()
        withTimeout(5000) {
            while (true) {
                val o = JSONObject(l.channel.receive())
                if (System.getenv("DEBUG_EVENTS") != null) println("EVT " + o.toString().take(300))
                out += o
                if (until(o)) break
            }
        }
        out
    }

    private fun isStatus(s: String) = { o: JSONObject -> o.optString("type") == "status" && o.optString("status") == s }
    private fun types(evts: List<JSONObject>) = evts.map {
        when (it.getString("type")) {
            "claude" -> "claude:" + it.getJSONObject("event").getString("type")
            "status" -> "status:" + it.getString("status")
            else -> it.getString("type")
        }
    }

    @Test fun turnEventsStatsAndMeta() {
        val s = m.create("clientA")
        val l = m.subscribe(s)!!
        assertEquals(PromptResult.STARTED, m.prompt(s, "hello", "clientA"))
        val evts = collect(l, isStatus("idle"))
        assertEquals(listOf("hello", "prompt", "status:running", "claude:system", "claude:stream_event", "claude:assistant",
            "claude:result", "status:idle"), types(evts))
        assertEquals("started", evts[2].getString("process"))
        val seqs = evts.drop(1).map { it.getLong("seq") }
        assertEquals(seqs.sorted(), seqs)
        assertTrue(evts.drop(1).all { it.getInt("turn") == 1 })
        val turnStats = evts.last().getJSONObject("turnStats")
        assertEquals(0.01, turnStats.getDouble("costUsd"), 1e-9)
        assertEquals("completed", turnStats.getString("terminalReason"))
        assertEquals(1, stats.read().getJSONArray("turns").length())
        val meta = JSONObject(File(s.dir, "meta.json").readText())
        assertEquals("clientA", meta.getString("owner"))
        assertEquals(launcher.launches[0].second.sessionId, meta.getString("claudeSessionId"))
        assertEquals("hello", meta.getString("title"))
        assertEquals("idle", meta.getString("status"))
        assertEquals(103L, meta.getJSONObject("tokens").getLong("input") + meta.getJSONObject("tokens").getLong("cacheRead"))

        // Second turn: same (warm) process, cost from since-last (not the cumulative total).
        m.prompt(s, "again", "clientA")
        val e2 = collect(l, isStatus("idle"))
        assertEquals("warm", e2.first { isStatus("running")(it) }.getString("process"))
        assertEquals(1, launcher.launches.size)
        assertEquals(0.02, m.info(s).getDouble("costUsd"), 1e-9)
        assertEquals(2, m.info(s).getInt("turns"))
        // Replay: a new subscriber gets the last turn's buffered events, without stream_events.
        val l2 = m.subscribe(s)!!
        val replay = collect(l2, isStatus("idle"))
        assertEquals(6, replay[0].getInt("replay"))
        assertEquals(listOf("hello", "prompt", "status:running", "claude:system", "claude:assistant", "claude:result", "status:idle"), types(replay))
    }

    @Test fun revokedTokenMarksTheSignInRejectedAndAGoodTurnClearsIt() {
        val token = File(tmp.root, "oauth-token").apply { writeText("t"); setLastModified(500_000) }
        val auth = AuthState(File(tmp.root, "auth.json"), token, clock = { now })
        m.shutdown()
        m = SessionManager(sessionsDir, { settings }, launcher, gate, stats, scope, clock = { now }, interruptGraceMs = 300, auth = auth)
        val s = m.create("clientA")
        val l = m.subscribe(s)!!
        m.prompt(s, "REVOKED", "clientA")
        val evts = collect(l, isStatus("idle"))
        assertTrue(evts.any { it.optString("type") == "claude" && it.getJSONObject("event").optString("type") == "result" })
        assertTrue(auth.rejected)
        assertTrue(auth.snapshot().message!!.contains("OAuth token revoked"))
        assertEquals("api_error", m.info(s).getString("lastError"))
        now += 1000
        m.prompt(s, "hello", "clientA")
        collect(l, isStatus("idle"))
        assertFalse(auth.rejected)
    }

    @Test fun aModelThePlanDoesntIncludeIsReported() {
        val refused = mutableListOf<Pair<String, String>>()
        m.shutdown()
        m = SessionManager(sessionsDir, { settings }, launcher, gate, stats, scope, clock = { now }, interruptGraceMs = 300,
            onModelRefused = { model, why -> refused += model to why })
        val s = m.create("a", model = "fable", effort = "low")
        val l = m.subscribe(s)!!
        m.prompt(s, "CREDITS", "a")
        collect(l, isStatus("idle"))
        assertEquals(listOf("fable" to "Fable 5.2 requires usage credits. Switch to another model to continue."), refused)
        m.prompt(s, "hello", "a")
        collect(l, isStatus("idle"))
        assertEquals(1, refused.size)
    }

    @Test fun unpromptedResultCounted() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "BACKGROUND", "a")
        collect(l, isStatus("idle"))
        val evts = collect(l) { it.optString("type") == "claude" && it.getJSONObject("event").getString("type") == "result" }
        assertEquals(1, evts.last().getInt("turn"))
        runBlocking { withTimeout(2000) { while (stats.read().getJSONArray("turns").length() < 2) kotlinx.coroutines.delay(10) } }
        assertEquals(0.02, m.info(s).getDouble("costUsd"), 1e-9)
        assertTrue(stats.read().getJSONArray("turns").getJSONObject(1).getBoolean("unprompted"))
        assertEquals("idle", m.info(s).getString("status"))
    }

    @Test fun taskNotificationResultDoesNotEndThePromptsTurn() {
        // At a --resume after a background sub-agent was cut off, Claude Code 2.1.358 first sends an
        // empty result with origin task-notification; the turn is the prompt's, ended by its own result.
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "NOTIFY_FIRST hello", "a")
        val evts = collect(l, isStatus("idle"))
        val results = evts.filter { it.optString("type") == "claude" && it.getJSONObject("event").getString("type") == "result" }
        assertEquals(2, results.size)
        assertEquals("echo: NOTIFY_FIRST hello", evts.last { it.optString("type") == "claude" && it.getJSONObject("event").getString("type") == "assistant" }
            .getJSONObject("event").getJSONObject("message").getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(0.01, evts.last().getJSONObject("turnStats").getDouble("costUsd"), 1e-9)
        // The prompt went with a uuid, which the result lists.
        val sent = JSONObject(launcher.launches.single().second.received.first())
        assertTrue(sent.getString("uuid").isNotEmpty())
        val turns = stats.read().getJSONArray("turns")
        assertEquals(2, turns.length())
        assertTrue(turns.getJSONObject(0).getBoolean("unprompted"))
        assertFalse(turns.getJSONObject(1).optBoolean("unprompted"))
    }

    @Test fun backgroundSubAgentKeepsClaudeCodeAlive() {
        settings = Settings(warmMinutes = 0.001) // 60 ms
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "BG_AGENT", "a")
        collect(l, isStatus("idle"))
        // The sub-agent runs inside Claude Code: neither the warm timer nor recycling ends it.
        Thread.sleep(250)
        assertTrue(s.processAlive)
        assertEquals(0, m.recycleIdle())
        // It reports (an unprompted turn), then the warm exit goes ahead.
        val evts = collect(l, isStatus("exited"))
        val last = evts.last { it.optString("type") == "claude" && it.getJSONObject("event").getString("type") == "result" }
        assertEquals("task-notification", last.getJSONObject("event").getJSONObject("origin").getString("kind"))
        assertEquals("warm", evts.last().getString("reason"))
        assertEquals(0.02, m.info(s).getDouble("costUsd"), 1e-9)
    }

    @Test fun aBackgroundReportIsATurnOfItsOwn() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        assertEquals(PromptResult.STARTED, m.prompt(s, "BG_AGENT REPORT_WAIT NESTED", "a"))
        collect(l, isStatus("idle"))
        // Between the turns: the sub-agent shows in the session (for a page that reconnects).
        val bg = m.info(s).getJSONArray("background")
        assertEquals("Look around", bg.getJSONObject(0).getString("description"))
        assertEquals("toolu_bg", bg.getJSONObject(0).getString("toolUseId"))
        assertTrue(m.runningTurn(s.id)) // working, for the memory guard
        // The report: a turn of its own (2), with the report, while prompts are refused as busy.
        val start = collect(l) { it.optString("type") == "unprompted" }.last()
        assertEquals(2, start.getInt("turn"))
        assertEquals(1, start.getJSONArray("reports").length()) // not its own sub-agent's
        val report = start.getJSONArray("reports").getJSONObject(0)
        assertEquals("toolu_bg", report.getString("toolUseId"))
        assertEquals("Look around", report.getString("description"))
        assertEquals("done", report.getString("summary"))
        assertEquals("completed", report.getString("status"))
        collect(l, isStatus("running"))
        assertTrue(m.info(s).getBoolean("unprompted"))
        assertEquals(PromptResult.BUSY, m.prompt(s, "too soon", "a"))
        val end = collect(l, isStatus("idle"))
        val st = end.last().getJSONObject("turnStats")
        assertTrue(st.getBoolean("unprompted"))
        assertEquals(2, st.getInt("turn"))
        assertEquals("a", st.getString("client")) // the session's browser
        assertEquals(0.01, st.getDouble("costUsd"), 1e-9)
        assertEquals(2, m.info(s).getInt("turns"))
        assertEquals(0, m.info(s).getJSONArray("background").length())
        assertFalse(m.runningTurn(s.id))
        assertEquals(0.02, m.info(s).getDouble("costUsd"), 1e-9)
        // Each cost once: the prompt's turn and the report's.
        val turns = stats.read().getJSONArray("turns")
        assertEquals(2, turns.length())
        assertEquals(0.02, (0 until 2).sumOf { turns.getJSONObject(it).getDouble("costUsd") }, 1e-9)
        // Then prompts go as usual.
        assertEquals(PromptResult.STARTED, m.prompt(s, "next", "a"))
        assertEquals(3, collect(l, isStatus("idle")).last().getInt("turn"))
    }

    /**
     * Two background sub-agents that both report inside the turn that started them (recorded:
     * `subagent-bg-parallel`): Claude Code answers them after it, in an empty unprompted turn and
     * then one that answers both. The reports go with the one that answers (none was seen there).
     */
    @Test fun reportsThatComeInsideATurnGoWithTheTurnThatAnswersThem() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "PARALLEL", "a")
        collect(l, isStatus("idle"))
        val first = collect(l) { it.optString("type") == "unprompted" }.last()
        assertEquals(2, first.getInt("turn"))
        val end2 = collect(l, isStatus("idle")).last()
        assertEquals(0, end2.getJSONObject("turnStats").getInt("numTurns")) // the empty one
        val second = collect(l) { it.optString("type") == "unprompted" }.last()
        assertEquals(3, second.getInt("turn"))
        val reports = second.getJSONArray("reports")
        assertEquals(listOf("toolu_p1", "toolu_p2"), (0 until reports.length()).map { reports.getJSONObject(it).getString("toolUseId") })
        assertEquals("beta", reports.getJSONObject(1).getString("summary"))
        collect(l, isStatus("idle"))
    }

    /** Readings from the stream, each turn's cost to its browser, refusals; the context's size. */
    @Test fun usageReadingsCostsAndRefusals() {
        now = 1_798_220_000_000L // in the fake's 5-hour window (it resets at 1798227000 s)
        var st = Settings(warmMinutes = 10.0)
        val usage = UsageTracker(null, { st }, clock = { now })
        m.shutdown()
        m = SessionManager(sessionsDir, { st }, launcher, gate, stats, scope, clock = { now }, interruptGraceMs = 300, usage = usage)
        val s = m.create("a")
        val l = m.subscribe(s)!!
        assertEquals(PromptResult.STARTED, m.prompt(s, "RATE=0.42", "a"))
        val evts = collect(l, isStatus("idle"))
        assertTrue(evts.any { it.optString("type") == "claude" && it.getJSONObject("event").optString("type") == "rate_limit_event" })
        assertEquals(42.0, usage.reading()!!.fiveHour!!.percent, 1e-6)
        assertEquals(0.01 / CostRate.DEFAULT, usage.browserJson("a").getJSONObject("you").getDouble("percent"), 1e-9)
        // The context: the last message's input + cache tokens, of the model's window (200k < the 400k autocompaction).
        val ctx = m.info(s).getJSONObject("context")
        assertEquals(113L, ctx.getLong("tokens"))
        assertEquals(200_000L, ctx.getLong("window"))
        // Its share used up (a fixed 1 %: nothing left after the margin): refused, nothing started.
        st = st.copy(usageShareFixed = true, usageSharePercent = 1)
        assertEquals(PromptResult.USAGE_LIMIT, m.prompt(s, "more", "a"))
        assertEquals(1, m.info(s).getInt("turns"))
        st = st.copy(usageShareFixed = false)
        // The plan at its limit.
        assertEquals(PromptResult.STARTED, m.prompt(s, "RATE=1.0 REJECTED", "a"))
        collect(l, isStatus("idle"))
        assertEquals(PromptResult.PLAN_LIMIT, m.prompt(s, "more", "a"))
        usage.noteReading(UsageReading(now + 1, "probe", UsageWindow(0.1, now + 3_600_000, "allowed"), null, "allowed"))
        // A background report's turn isn't refused (it's Claude Code's own), and its cost is the browser's.
        st = st.copy(usageShareFixed = true, usageSharePercent = 1)
        val s2 = m.create("b")
        val l2 = m.subscribe(s2)!!
        st = st.copy(usageShareFixed = false)
        m.prompt(s2, "BG_AGENT", "b")
        collect(l2, isStatus("idle"))
        st = st.copy(usageShareFixed = true, usageSharePercent = 1)
        assertEquals(2, collect(l2) { it.optString("type") == "unprompted" }.last().getInt("turn"))
        val end = collect(l2, isStatus("idle")).last().getJSONObject("turnStats")
        assertEquals("b", end.getString("client"))
        assertEquals(2, usage.browserJson("b").getJSONObject("you").getInt("turns"))
        // Persisted with the session.
        assertEquals(113L, SessionMeta.fromJson(JSONObject(File(s.dir, SessionManager.META).readText())).contextTokens)
    }

    @Test fun promptsGoWhileASubAgentWorksInTheBackground() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "BG_AGENT LATE", "a")
        collect(l, isStatus("idle"))
        // Claude Code answers a prompt while its sub-agent works (recorded on the BLU).
        assertEquals(PromptResult.STARTED, m.prompt(s, "meanwhile", "a"))
        val evts = collect(l, isStatus("idle"))
        assertEquals(2, evts.last().getInt("turn"))
        assertFalse(evts.last().getJSONObject("turnStats").optBoolean("unprompted"))
        assertEquals(3, collect(l) { it.optString("type") == "unprompted" }.last().getInt("turn"))
        collect(l, isStatus("idle"))
    }

    @Test fun aBackgroundSubAgentKeepsTheSessionsSlotUntilItEnds() {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val hooks = object : SessionHooks {
            override fun turnEnded(sessionId: String) { calls += "ended" }
            override fun processStarted(sessionId: String, pid: Int?) { calls += "started" }
            override fun turnStarting(sessionId: String) { calls += "starting" }
        }
        m.shutdown()
        m = SessionManager(sessionsDir, { settings }, launcher, gate, stats, scope, clock = { now }, interruptGraceMs = 300, hooks = hooks)
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "BG_AGENT", "a")
        collect(l, isStatus("idle"))
        // The turn ended, but its sub-agent may be running a command under the session's slot.
        assertEquals(listOf("starting", "started"), calls.toList())
        collect(l) { it.optString("type") == "unprompted" }
        collect(l, isStatus("idle"))
        // Released when the last sub-agent ended (between turns), then the report's turn.
        assertEquals(listOf("starting", "started", "ended", "starting", "ended"), calls.toList())
    }

    @Test fun stopEndsBackgroundSubAgents() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "BG_AGENT LATE", "a")
        collect(l, isStatus("idle"))
        assertTrue(m.interrupt(s)) // no turn, but a sub-agent: Claude Code ends, the agent with it
        assertEquals("stopped", collect(l, isStatus("exited")).last().getString("reason"))
        runBlocking { withTimeout(2000) { while (launcher.launches.single().second.isAlive()) kotlinx.coroutines.delay(10) } }
        assertFalse(m.interrupt(s)) // nothing left
        assertEquals(0, m.info(s).getJSONArray("background").length())
    }

    @Test fun fixedAndOwnersClaudeCodeSettings() {
        settings = Settings(warmMinutes = 10.0, autoCompactWindow = 600_000, subagentCache1h = false, maxConcurrentSubagents = 3)
        val s = m.create("a", model = "sonnet")
        val l = m.subscribe(s)!!
        m.prompt(s, "hi", "a")
        collect(l, isStatus("idle"))
        val args = launcher.launches[0].second.args
        val st = JSONObject(args[args.indexOf("--settings") + 1])
        assertEquals(true, st.getBoolean("disableWorkflows"))
        assertEquals(false, st.getBoolean("autoMemoryEnabled"))
        assertEquals(600_000, st.getInt("autoCompactWindow"))
        assertEquals(1, args.count { it == "--settings" })
        val env = st.getJSONObject("env")
        for (k in listOf("DISABLE_TELEMETRY", "DISABLE_ERROR_REPORTING", "CLAUDE_CODE_DISABLE_FAST_MODE", "CLAUDE_CODE_DISABLE_WORKFLOWS", "CLAUDE_CODE_DISABLE_AUTO_MEMORY"))
            assertEquals(k, "1", env.getString(k))
        assertEquals("600000", env.getString("CLAUDE_CODE_AUTO_COMPACT_WINDOW"))
        assertEquals("3", env.getString("CLAUDE_CODE_MAX_CONCURRENT_SUBAGENTS"))
        assertFalse(env.has("CLAUDE_CODE_SUBAGENT_PROMPT_CACHE_TTL"))
        assertTrue(env.has("ANTHROPIC_BASE_URL")) // still pinned
        assertTrue(st.has("availableModels")) // the model's settings kept
        // The process environment too.
        assertEquals("1", launcher.envs[0]["DISABLE_TELEMETRY"])
        assertEquals("600000", launcher.envs[0]["CLAUDE_CODE_AUTO_COMPACT_WINDOW"])
        // Haiku: its own window; the defaults: 1-hour sub-agent cache, automatic sub-agent limit (BLU: 4).
        settings = Settings(warmMinutes = 10.0)
        val h = m.create("a", model = "haiku")
        val lh = m.subscribe(h)!!
        m.prompt(h, "hi", "a")
        collect(lh, isStatus("idle"))
        val ha = launcher.launches[1].second.args
        val hs = JSONObject(ha[ha.indexOf("--settings") + 1])
        assertEquals(100_000, hs.getInt("autoCompactWindow"))
        assertEquals("1h", hs.getJSONObject("env").getString("CLAUDE_CODE_SUBAGENT_PROMPT_CACHE_TTL"))
        assertEquals("4", hs.getJSONObject("env").getString("CLAUDE_CODE_MAX_CONCURRENT_SUBAGENTS"))
    }

    @Test fun busyAndOwnership() {
        val s = m.create("a")
        assertNull(m.get(s.id, "b"))
        assertEquals(s, m.get(s.id, "a"))
        assertEquals(listOf(s), m.list("a"))
        assertEquals(emptyList<Session>(), m.list("b"))
        val l = m.subscribe(s)!!
        m.prompt(s, "SLOW", "a")
        collect(l, isStatus("running"))
        assertEquals(PromptResult.BUSY, m.prompt(s, "more", "a"))
        assertEquals(PromptResult.EMPTY, m.prompt(s, "  ", "a"))
        assertTrue(m.interrupt(s))
        val evts = collect(l, isStatus("idle"))
        assertTrue(types(evts).contains("status:interrupting"))
        assertEquals("error_during_execution", evts.last { it.optString("type") == "claude" }.getJSONObject("event").getString("subtype"))
        assertFalse(m.interrupt(s))
        // The process survives an interrupt.
        assertTrue(s.processAlive)
    }

    @Test fun maintenanceInterruptsTurnsEndsClaudeCodeAndRefusesPrompts() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        val s2 = m.create("b")
        val l2 = m.subscribe(s2)!!
        val s3 = m.create("c")
        val l3 = m.subscribe(s3)!!
        m.prompt(s2, "hi", "b")
        collect(l2, isStatus("idle")) // a warm Claude Code
        m.prompt(s, "SLOW", "a")
        collect(l, isStatus("running"))
        m.prompt(s3, "SLOW IGNORE_INTERRUPT", "c")
        collect(l3, isStatus("running"))
        // The Linux system is reinstalled: returns once no Claude Code is left.
        m.enterMaintenance("reinstalling")
        assertEquals("reinstalling", m.maintenance)
        assertTrue(launcher.launches.none { it.second.isAlive() })
        // The running turn ended as Stop ends it; the warm process went; the stuck one was killed.
        val evts = collect(l, isStatus("exited"))
        assertTrue(types(evts).contains("status:interrupting"))
        assertEquals("error_during_execution", evts.last { it.optString("type") == "claude" }.getJSONObject("event").getString("subtype"))
        assertEquals("maintenance", evts.last().getString("reason"))
        assertEquals("maintenance", collect(l2, isStatus("exited")).last().getString("reason"))
        assertTrue(types(collect(l3, isStatus("exited"))).contains("error"))
        // Prompts are refused until it's over.
        assertEquals(PromptResult.MAINTENANCE, m.prompt(s, "now?", "a"))
        m.exitMaintenance()
        assertEquals(PromptResult.STARTED, m.prompt(s, "now", "a"))
        collect(l, isStatus("idle"))
    }

    @Test fun interruptIgnoredKillsAfterGrace() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "SLOW IGNORE_INTERRUPT", "a")
        collect(l, isStatus("running"))
        m.interrupt(s)
        val evts = collect(l, isStatus("exited"))
        val err = evts.first { it.getString("type") == "error" }
        assertTrue(err.getString("message").contains("killed"))
        assertTrue(types(evts).containsAll(listOf("status:idle", "status:exited")))
        assertEquals("carapace_killed", stats.read().getJSONArray("turns").getJSONObject(0).getString("terminalReason"))
        // Next prompt resumes the conversation in a new process.
        m.prompt(s, "after", "a")
        collect(l, isStatus("idle"))
        assertEquals(2, launcher.launches.size)
        val args = launcher.launches[1].second.args
        assertEquals(launcher.launches[0].second.sessionId, args[args.indexOf("--resume") + 1])
    }

    /** A build whose backend can't run sessions (OpenCarapace's stub): prompts are refused, nothing launched. */
    @Test fun unavailableBackendRefusesPrompts() {
        m.shutdown()
        m = SessionManager(sessionsDir, { settings }, launcher, gate, stats, scope, clock = { now }, unavailable = { "not yet" })
        val s = m.create("a")
        assertEquals(PromptResult.UNAVAILABLE, m.prompt(s, "hi", "a"))
        assertEquals(0, launcher.launches.size)
    }

    /** The concurrency strategy's hooks: the gate's hooks merged into --settings, releases at every end. */
    @Test fun sessionHooksCalledAtTurnAndProcessEnds() {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val hooks = object : SessionHooks {
            override fun gated(sessionId: String) = true
            override fun processGone(sessionId: String) { calls += "gone" }
            override fun turnEnded(sessionId: String) { calls += "ended" }
            override fun processStarted(sessionId: String, pid: Int?) { calls += "started" }
            override fun interrupting(sessionId: String) { calls += "interrupting" }
            override fun turnStarting(sessionId: String) { calls += "starting" }
        }
        m.shutdown()
        m = SessionManager(sessionsDir, { settings }, launcher, gate, stats, scope, clock = { now }, interruptGraceMs = 300, hooks = hooks)
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "hi", "a")
        collect(l, isStatus("idle"))
        val args = launcher.launches[0].second.args
        val st = JSONObject(args[args.indexOf("--settings") + 1])
        assertTrue(st.getJSONObject("hooks").has("PreToolUse"))
        assertTrue(st.getJSONObject("env").has("ANTHROPIC_BASE_URL")) // pinned env kept
        assertEquals(listOf("starting", "started", "ended"), calls.toList())
        // Interrupt of a running turn: thaw first, then the turn ends (no PostToolUse needed).
        calls.clear()
        m.prompt(s, "SLOW", "a")
        collect(l, isStatus("running"))
        m.interrupt(s)
        collect(l, isStatus("idle"))
        assertEquals(listOf("starting", "interrupting", "ended"), calls.toList())
        // An unprompted turn (a background task finishing) releases at its result too.
        calls.clear()
        m.prompt(s, "BACKGROUND", "a")
        collect(l, isStatus("idle"))
        collect(l) { it.optString("type") == "claude" && it.getJSONObject("event").getString("type") == "result" }
        runBlocking { withTimeout(2000) { while (calls.count { it == "ended" } < 2) kotlinx.coroutines.delay(10) } }
        assertEquals(listOf("starting", "ended", "ended"), calls.toList())
        // Death mid-turn: the turn ends and the process is gone.
        m.prompt(s, "DIE", "a")
        collect(l, isStatus("exited"))
        assertTrue(calls.takeLast(2).containsAll(listOf("ended", "gone")))
        // Delete: both again.
        calls.clear()
        m.delete(s, "client")
        assertEquals(listOf("ended", "gone"), calls.toList())
        // Server stop: every session's slots released, mid-turn too.
        val s2 = m.create("a")
        val l2 = m.subscribe(s2)!!
        m.prompt(s2, "SLOW", "a")
        collect(l2, isStatus("running"))
        calls.clear()
        m.shutdown()
        assertTrue(calls.toList().containsAll(listOf("ended", "gone")))
    }

    @Test fun sessionEventsAreDelivered() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.sessionEvent(s.id, JSONObject().put("type", "exec").put("state", "waiting").put("position", 2))
        val e = collect(l) { it.optString("type") == "exec" }.last()
        assertEquals(2, e.getInt("position"))
        m.sessionEvent("nope", JSONObject().put("type", "exec")) // unknown: ignored
        assertFalse(m.runningTurn(s.id))
    }

    @Test fun processDeathMidTurn() {
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "DIE", "a")
        val evts = collect(l, isStatus("exited"))
        val err = evts.first { it.getString("type") == "error" }
        assertTrue(err.getString("message").contains("code 3"))
        assertTrue(err.getString("stderr").contains("boom"))
        assertEquals("idle", m.info(s).getString("status"))
        assertEquals(PromptResult.STARTED, m.prompt(s, "ok now", "a"))
        val e2 = collect(l, isStatus("idle"))
        assertEquals("resumed", e2.first { isStatus("running")(it) }.getString("process"))
    }

    @Test fun failedResumeStartsFresh() {
        val s = m.create("a")
        s.meta.claudeSessionId = "missing"
        val l = m.subscribe(s)!!
        m.prompt(s, "hi", "a")
        val evts = collect(l, isStatus("exited"))
        assertTrue(evts.first { it.getString("type") == "error" }.getString("message").contains("couldn't be resumed"))
        assertNull(s.meta.claudeSessionId)
        m.prompt(s, "hi again", "a")
        collect(l, isStatus("idle"))
        assertFalse(launcher.launches.last().second.args.contains("--resume"))
    }

    @Test fun titles() {
        assertEquals("My chat", m.create("c", "My chat\nsecond line").meta.title)
        assertEquals("x".repeat(80), m.create("c", "x".repeat(200)).meta.title)
        assertEquals(null, m.create("c", " \n ").meta.title)
        assertEquals("hello", SessionManager.titleFromPrompt("\n  hello\nworld"))
        val resumed = "<previous_conversation>\nThis continues…\n[User] old\n</previous_conversation>\n\nNew question here\nmore"
        assertEquals("New question here", SessionManager.titleFromPrompt(resumed))
        assertEquals("Resumed conversation", SessionManager.titleFromPrompt("<previous_conversation>x</previous_conversation>\n"))
        assertEquals("<previous_conversation> unclosed", SessionManager.titleFromPrompt("<previous_conversation> unclosed"))
        // An explicit title wins over the first prompt's.
        val s = m.create("clientA", "Resumed: primes")
        val l = m.subscribe(s)!!
        m.prompt(s, resumed, "clientA")
        collect(l, isStatus("idle"))
        assertEquals("Resumed: primes", m.info(s).getString("title"))
        val s2 = m.create("clientA")
        val l2 = m.subscribe(s2)!!
        m.prompt(s2, resumed, "clientA")
        collect(l2, isStatus("idle"))
        assertEquals("New question here", m.info(s2).getString("title"))
    }

    @Test fun recycleIdleEndsWarmProcesses() {
        val s = m.create("clientA")
        val l = m.subscribe(s)!!
        m.prompt(s, "hello", "clientA")
        collect(l, isStatus("idle"))
        assertTrue(s.processAlive)
        assertEquals(1, m.counts().getInt("processes"))
        assertEquals(1, m.recycleIdle())
        val exited = collect(l, isStatus("exited")).last()
        assertEquals("warm", exited.getString("reason"))
        runBlocking { withTimeout(3000) { while (launcher.launches[0].second.isAlive()) kotlinx.coroutines.delay(20) } }
        assertEquals(0, m.recycleIdle())
        // The next prompt resumes in a new process.
        m.prompt(s, "again", "clientA")
        val e = collect(l, isStatus("idle"))
        assertEquals("resumed", e.first { isStatus("running")(it) }.getString("process"))
        assertEquals(JSONObject().put("sessions", 1).put("running", 0).put("queued", 0).put("processes", 1).toString(), m.counts().toString())
    }

    /** A background job keeps the session's Claude Code (and with it the job) running. */
    @Test fun backgroundJobKeepsTheProcessWarm() {
        var busy = true
        val hooks = object : SessionHooks { override fun busyInBackground(sessionId: String) = busy }
        m.shutdown()
        settings = settings.copy(warmMinutes = 0.005) // 300 ms
        m = SessionManager(sessionsDir, { settings }, launcher, gate, stats, scope, clock = { now }, interruptGraceMs = 300, hooks = hooks)
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "hello", "a")
        collect(l, isStatus("idle"))
        assertEquals(0, m.recycleIdle()) // the guard's memory recycling leaves it alone
        Thread.sleep(1000) // three warm periods
        assertTrue(s.processAlive)
        busy = false // the job ended: the next warm check ends it
        assertEquals("warm", collect(l, isStatus("exited")).last().getString("reason"))
    }

    @Test fun warmExitThenResume() {
        settings = settings.copy(warmMinutes = 0.005) // 300 ms
        val s = m.create("a")
        val l = m.subscribe(s)!!
        m.prompt(s, "one", "a")
        collect(l, isStatus("idle"))
        val exited = collect(l, isStatus("exited")).last()
        assertEquals("warm", exited.getString("reason"))
        runBlocking { withTimeout(3000) { while (launcher.launches[0].second.isAlive()) kotlinx.coroutines.delay(20) } }
        assertFalse(s.processAlive)
        m.prompt(s, "two", "a")
        collect(l, isStatus("idle"))
        assertEquals(2, launcher.launches.size)
        assertTrue(launcher.launches[1].second.args.contains("--resume"))
    }

    @Test fun queueingAcrossSessions() {
        settings = settings.copy(maxConcurrentTurns = 1)
        val a = m.create("c"); val b = m.create("c")
        val la = m.subscribe(a)!!; val lb = m.subscribe(b)!!
        m.prompt(a, "SLOW", "c")
        collect(la, isStatus("running"))
        m.prompt(b, "quick", "c")
        val q = collect(lb, isStatus("queued")).last()
        assertEquals("slots", q.getString("reason"))
        assertEquals(1, q.getInt("position"))
        assertEquals("queued", m.info(b).getString("status"))
        m.interrupt(a)
        collect(la, isStatus("idle"))
        collect(lb, isStatus("idle"))
        // Interrupting a queued turn just leaves the queue.
        m.prompt(a, "SLOW", "c"); collect(la, isStatus("running"))
        m.prompt(b, "quick", "c"); collect(lb, isStatus("queued"))
        assertTrue(m.interrupt(b))
        val e = collect(lb, isStatus("idle")).last()
        assertTrue(e.getBoolean("interrupted"))
        runBlocking { withTimeout(1000) { while (gate.waiting() + gate.running() != 1) kotlinx.coroutines.delay(10) } }
        m.interrupt(a); collect(la, isStatus("idle"))
    }

    @Test fun deleteAndReap() {
        val a = m.create("c"); val b = m.create("c"); val busy = m.create("c")
        File(a.workDir, "f.txt").writeText("x")
        val la = m.subscribe(a)!!
        val lbusy = m.subscribe(busy)!!
        m.prompt(busy, "SLOW", "c"); collect(lbusy, isStatus("running"))
        now += 10_000
        m.touch(b)
        // Idle threshold 5 s: a (10 s idle) goes; b was touched; busy is running.
        val reaped = m.reap(idleDeleteMsOverride = 5_000)
        assertEquals(listOf(ReapDecision(a.id, ReapDecision.IDLE)), reaped)
        assertFalse(a.dir.exists())
        assertTrue(b.dir.exists()); assertTrue(busy.dir.exists())
        val last = collect(la, isStatus("deleted")).last()
        assertEquals("idle", last.getString("reason"))
        try { runBlocking { la.channel.receive() }; throw AssertionError("channel open") } catch (_: ClosedReceiveChannelException) {}
        assertNull(m.get(a.id, "c"))
        // Explicit delete kills the running process.
        val p = launcher.launches.single().second
        assertTrue(m.delete(busy, "client"))
        assertFalse(p.isAlive())
        assertFalse(busy.dir.exists())
        val sess = stats.read().getJSONArray("sessions")
        assertEquals(5, sess.length()) // 3 created, 2 deleted
    }

    @Test fun storageCapReap() {
        settings = settings.copy(storageCapMb = 1)
        val old = m.create("c"); now += 1000
        val mid = m.create("c"); now += 1000
        val new = m.create("c")
        File(old.workDir, "big").writeBytes(ByteArray(600 * 1024))
        File(mid.workDir, "big").writeBytes(ByteArray(600 * 1024))
        File(new.workDir, "big").writeBytes(ByteArray(600 * 1024))
        val reaped = m.reap()
        assertEquals(listOf(ReapDecision(old.id, ReapDecision.STORAGE), ReapDecision(mid.id, ReapDecision.STORAGE)), reaped)
        assertTrue(new.dir.exists())
    }

    /** Each session's site key (core/Sites.kt), only its owner finds it by the key. */
    @Test fun siteKeys() {
        val a = m.create("clientA")
        val b = m.create("clientA")
        val key = a.meta.siteKey!!
        assertEquals(22, key.length)
        assertFalse(key == b.meta.siteKey)
        assertEquals(key, JSONObject(File(a.dir, "meta.json").readText()).getString("siteKey"))
        assertEquals(key, m.info(a).getString("siteKey"))
        assertEquals(a, m.bySiteKey(key, "clientA"))
        assertNull(m.bySiteKey(key, "clientB"))           // another browser
        assertNull(m.bySiteKey(a.id + "xxxxxxxx", "clientA")) // the id isn't the key
        assertNull(m.bySiteKey(key.dropLast(1) + "A".takeIf { !key.endsWith("A") }.orEmpty().ifEmpty { "B" }, "clientA"))
        // An older session gets one when first asked, kept across a restart.
        m.shutdown()
        val meta = JSONObject(File(b.dir, "meta.json").readText()).apply { remove("siteKey") }
        File(b.dir, "meta.json").writeText(meta.toString())
        val m2 = newManager()
        m2.load()
        val b2 = m2.get(b.id, "clientA")!!
        assertNull(b2.meta.siteKey)
        val made = m2.siteKey(b2)
        assertEquals(made, JSONObject(File(b.dir, "meta.json").readText()).getString("siteKey"))
        assertEquals(b2, m2.bySiteKey(made, "clientA"))
        assertEquals(key, m2.get(a.id, "clientA")!!.meta.siteKey)
        // Gone with the session.
        m2.delete(m2.get(a.id, "clientA")!!, "client")
        assertNull(m2.bySiteKey(key, "clientA"))
        m2.shutdown()
    }

    @Test fun reloadFromDisk() {
        val s = m.create("c")
        val l = m.subscribe(s)!!
        m.prompt(s, "hello", "c"); collect(l, isStatus("idle"))
        File(sessionsDir, "orphan/work").mkdirs()
        File(sessionsDir, "orphan").setLastModified(now)
        m.shutdown()
        val m2 = newManager()
        m2.load()
        val s2 = m2.get(s.id, "c")
        assertNotNull(s2)
        assertEquals(s.meta.claudeSessionId, s2!!.meta.claudeSessionId)
        assertEquals(1, s2.meta.turns)
        assertEquals(0.01, s2.meta.costUsd, 1e-9)
        // A folder without metadata belongs to nobody, but the reaper sees it.
        assertTrue(m2.all().any { it.id == "orphan" && it.meta.owner == null })
        now += 3_600_000
        val reaped = m2.reap(idleDeleteMsOverride = 1).map { it.id }.toSet()
        assertTrue("orphan" in reaped && s.id in reaped)
    }

    @Test fun modelAndEffortPassedAndRecorded() {
        val s = m.create("a", model = "opus", effort = "high")
        assertEquals("opus", m.info(s).getString("model"))
        assertEquals("high", m.info(s).getString("effort"))
        assertTrue(m.info(s).getBoolean("modelAllowed"))
        val l = m.subscribe(s)!!
        m.prompt(s, "hello", "a")
        val evts = collect(l, isStatus("idle"))
        val args = launcher.launches[0].second.args
        val i = args.indexOf("--model")
        assertEquals(listOf("--model", "opus", "--effort", "high"), args.subList(i, i + 4))
        val launchSettings = JSONObject(args[args.indexOf("--settings") + 1])
        assertEquals("""["opus","claude-opus-5-6"]""", launchSettings.getJSONArray("availableModels").toString())
        assertTrue(launchSettings.getJSONObject("env").keys().asSequence().toSet().containsAll(PinnedEnv.ENV.keys))
        assertEquals("", launchSettings.getJSONObject("env").getString("ANTHROPIC_BASE_URL"))
        assertEquals(1, args.count { it == "--settings" })
        assertFalse("--disable-slash-commands" in args)
        assertEquals("high", launcher.envs[0]["CLAUDE_CODE_EFFORT_LEVEL"])
        val ts = evts.last().getJSONObject("turnStats")
        assertEquals("opus", ts.getString("model"))
        assertEquals("high", ts.getString("effort"))
        val created = stats.read().getJSONArray("sessions").getJSONObject(0)
        assertEquals("opus", created.getString("model"))
        assertEquals("high", JSONObject(File(s.dir, "meta.json").readText()).getString("effort"))

        // The owner lowers opus's max: the next process (a resume) runs at the new max.
        settings = settings.copy(models = mapOf("opus" to ModelRule("low", "medium")), disableSkills = true)
        m.recycleIdle()
        collect(l, isStatus("exited"))
        m.prompt(s, "again", "a")
        collect(l, isStatus("idle"))
        val args2 = launcher.launches[1].second.args
        assertEquals("medium", args2[args2.indexOf("--effort") + 1])
        assertTrue("--resume" in args2 && "--disable-slash-commands" in args2)
        assertEquals("medium", m.info(s).getString("effort"))

        // Disabled: prompts refused, nothing launched.
        settings = settings.copy(models = mapOf("opus" to ModelRule("low", enabled = false)))
        assertFalse(m.info(s).getBoolean("modelAllowed"))
        assertEquals(PromptResult.MODEL_DISABLED, m.prompt(s, "more", "a"))
        assertEquals(2, launcher.launches.size)
        assertEquals(2, m.info(s).getInt("turns"))
    }

    @Test fun slashCommandsRefused() {
        val s = m.create("a")
        for (t in listOf("/loop 5m hi", "/model opus", "  /goal x", "/tmp is full"))
            assertEquals(t, PromptResult.SLASH_COMMAND, m.prompt(s, t, "a"))
        assertTrue(launcher.launches.isEmpty())
        assertEquals(0, m.info(s).getInt("turns"))
        // A path is an ordinary prompt.
        val l = m.subscribe(s)!!
        assertEquals(PromptResult.STARTED, m.prompt(s, "/work/app.py is broken", "a"))
        collect(l, isStatus("idle"))
        // A session from before models: no model arguments.
        assertFalse("--model" in launcher.launches[0].second.args)
        assertFalse(launcher.envs[0].containsKey("CLAUDE_CODE_EFFORT_LEVEL"))
    }
}
