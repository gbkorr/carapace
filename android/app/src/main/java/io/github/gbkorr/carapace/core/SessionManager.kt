package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * What a concurrency strategy adds to a session's agent (core/ExecSlots.kt): whether its commands
 * go through the execution gate (the backend's [AgentCommand] adds its hooks: Claude Code's in
 * `--settings`), and the moments it must release what the session holds.
 */
interface SessionHooks {
    /** [sessionId]'s agent, starting now, must ask the execution gate before each command (its gate is open). */
    fun gated(sessionId: String): Boolean = false
    /** [sessionId] has no Claude Code running any more (exited, killed, deleted). */
    fun processGone(sessionId: String) {}
    /** [sessionId]'s turn ended (result, death, interrupt while queued, delete). */
    fun turnEnded(sessionId: String) {}
    /** Claude Code started for [sessionId]: its proot's [pid] (null if unknown). */
    fun processStarted(sessionId: String, pid: Int?) {}
    /** An interrupt is about to be sent to [sessionId]'s Claude Code (thaw it first). */
    fun interrupting(sessionId: String) {}
    /** A prompt for [sessionId] was accepted (thaw it: the turn needs its Claude Code). */
    fun turnStarting(sessionId: String) {}
    /**
     * [sessionId] has a background job holding memory (core/BackgroundJobs.kt): its idle Claude
     * Code isn't ended (proot would take the job with it) by the warm timer or [SessionManager.recycleIdle].
     */
    fun busyInBackground(sessionId: String): Boolean = false

    companion object { val NONE = object : SessionHooks {} }
}

enum class TurnState { IDLE, QUEUED, RUNNING;
    val json: String get() = name.lowercase()
}

/** What's persisted in files/sessions/<id>/meta.json (outside the dirs bound into the guest). */
class SessionMeta(
    val id: String,
    /** The client id (cookie) that created it; null for a folder found without metadata. */
    val owner: String?,
    val created: Long,
    var lastActivity: Long,
    var claudeSessionId: String? = null,
    var title: String? = null,
    /** Turns started (the number of the latest). */
    var turns: Int = 0,
    var costUsd: Double = 0.0,
    var tokens: Tokens = Tokens(),
    var lastError: String? = null,
    var status: String = TurnState.IDLE.json,
    /** The model (catalog value, e.g. "sonnet") chosen at creation; null for sessions from before models. */
    var model: String? = null,
    /** Its effort level; null without one (Claude Code's default). Lowered if the owner lowers the max. */
    var effort: String? = null,
    /** The context's size after the last main-conversation message (input + cache tokens), if known. */
    var contextTokens: Long? = null,
    /** The model's context window as Claude Code reported it (`modelUsage.<model>.contextWindow`), if known. */
    var contextWindow: Long? = null,
    /** The session's static site's capability (core/Sites.kt); made when first asked for. */
    var siteKey: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("owner", owner).put("created", created).put("lastActivity", lastActivity)
        .put("claudeSessionId", claudeSessionId).put("title", title).put("turns", turns)
        .put("costUsd", costUsd).put("tokens", tokens.toJson()).put("lastError", lastError).put("status", status)
        .put("model", model).put("effort", effort)
        .put("contextTokens", contextTokens).put("contextWindow", contextWindow).put("siteKey", siteKey)

    companion object {
        fun fromJson(o: JSONObject) = SessionMeta(
            id = o.getString("id"),
            owner = o.optStringOrNull("owner"),
            created = o.optLong("created"),
            lastActivity = o.optLong("lastActivity", o.optLong("created")),
            claudeSessionId = o.optStringOrNull("claudeSessionId"),
            title = o.optStringOrNull("title"),
            turns = o.optInt("turns"),
            costUsd = o.optDouble("costUsd", 0.0),
            tokens = o.optJSONObject("tokens")?.let {
                Tokens(it.optLong("input"), it.optLong("output"), it.optLong("cacheRead"), it.optLong("cacheCreation"))
            } ?: Tokens(),
            lastError = o.optStringOrNull("lastError"),
            model = o.optStringOrNull("model"),
            effort = o.optStringOrNull("effort"),
            contextTokens = if (o.has("contextTokens") && !o.isNull("contextTokens")) o.optLong("contextTokens") else null,
            contextWindow = if (o.has("contextWindow") && !o.isNull("contextWindow")) o.optLong("contextWindow") else null,
            siteKey = o.optStringOrNull("siteKey"),
        )
    }
}

/** A WebSocket's (or any subscriber's) queue of outgoing event texts. */
class Listener(capacity: Int) {
    val channel = Channel<String>(capacity)
}

/** The last [max] characters of a process's stderr. */
class RingText(private val max: Int) {
    private val sb = StringBuilder()
    @Synchronized fun add(line: String) {
        sb.append(line).append('\n')
        if (sb.length > max) sb.delete(0, sb.length - max)
    }
    @Synchronized fun text(): String = sb.toString()
}

class Proc(val process: AgentProcess, val resumed: Boolean, val startedAt: Long = 0) {
    @Volatile var sawInit = false
    var lastTotalCost = 0.0
    val stderrTail = RingText(8192)
    var interruptSeq = 0
    /** Why Carapace stopped it ("warm", "interrupt", "delete", "shutdown"), or null if it died. */
    @Volatile var stopReason: String? = null
    /** The `uuid` the running turn's prompt was sent with: its result lists it (StreamJson.Result.answers). */
    var promptUuid: String? = null
    /**
     * Background sub-agents running inside this Claude Code (`system/background_tasks_changed`):
     * ending the process would end them, so the warm timer and [SessionManager.recycleIdle] wait.
     */
    @Volatile var backgroundAgents = 0
    /** Those sub-agents, as `{taskId, description, toolUseId}` (the session's `background` for a reconnecting page). */
    var background: List<JSONObject> = emptyList()
    /** Tasks Claude Code started (`system/task_started`): task id → (its tool call's id, description, a top-level sub-agent?). */
    val tasks = HashMap<String, Triple<String?, String?, Boolean>>()
    /**
     * Top-level sub-agents' reports (`task_notification`) not yet carried by an `unprompted`
     * event: Claude Code answers them in a turn of its own after the running one (also when they
     * come while a turn runs: recorded every time, e.g. two parallel sub-agents that finish inside
     * their own turn: `subagent-bg-parallel`), so the next unprompted turn's event lists them.
     */
    val pendingReports = ArrayList<JSONObject>()
    /** The reports the running unprompted turn's event carried: back to [pendingReports] if it ends empty (Claude Code's `num_turns: 0` result before the one that answers). */
    var carriedReports: List<JSONObject> = emptyList()
    /** The main conversation's model (`system/init`), for its context window in the results' `modelUsage`. */
    var mainModel: String? = null

    /**
     * Lines for stdin go through one writer thread, in the order they were sent: a prompt sent
     * before an interrupt reaches Claude Code before it. A failed write kills the process (its
     * exit is then reported as usual).
     */
    private val outbox = java.util.concurrent.LinkedBlockingQueue<String>()
    private val writer = thread(name = "carapace-in", isDaemon = true) {
        try {
            while (true) {
                val line = outbox.take()
                if (line === CLOSE) { process.stdin.close(); break }
                process.stdin.write((line + "\n").toByteArray())
                process.stdin.flush()
            }
        } catch (e: InterruptedException) {
        } catch (e: IOException) {
            process.kill()
        }
    }

    fun send(line: String) { outbox.put(line) }

    /** Ends the writer thread (the process has exited). */
    fun dispose() { writer.interrupt() }

    /** Closes stdin after the lines already sent (Claude Code exits at end of input). */
    fun closeInput() { outbox.put(CLOSE) }

    private companion object { val CLOSE = String(charArrayOf('\u0000')) }
}

class Session internal constructor(val id: String, val dir: File, val meta: SessionMeta) {
    internal val lock = Any()
    @Volatile var state = TurnState.IDLE
        internal set
    internal var proc: Proc? = null
    internal var permit: Permit? = null
    internal var turnJob: Job? = null
    internal var warmJob: Job? = null
    internal var watchdog: Job? = null
    internal var turnStart = 0L
    internal var turnClient: String? = null
    /** The running turn is Claude Code's own (answering a background sub-agent's report), not a prompt's. */
    internal var unprompted = false
    @Volatile var deleted = false
        internal set
    internal var seq = 0L
    internal val buffer = ArrayDeque<String>()
    internal var bufferChars = 0L
    internal var truncated = false
    internal val listeners = LinkedHashSet<Listener>()

    val workDir: File get() = File(dir, "work")
    val turn: Int get() = meta.turns
    val processAlive: Boolean get() = proc?.process?.isAlive() == true
}

enum class PromptResult { STARTED, BUSY, GONE, EMPTY,
    /** Starts with a slash command ([SlashCommands]): never sent to Claude Code. */
    SLASH_COMMAND,
    /** The session's model has been disabled since it was created. */
    MODEL_DISABLED,
    /** Claude Code isn't offered while the Linux system is reinstalled ([SessionManager.enterMaintenance]): try again later. */
    MAINTENANCE,
    /** This build can't run sessions (a backend that isn't built yet): [SessionManager]'s `unavailable` says why. */
    UNAVAILABLE,
    /** The browser has used its share of the plan's 5-hour window (core/Usage.kt): it frees up when the window resets. */
    USAGE_LIMIT,
    /** The plan itself is at its limit (Anthropic refuses requests until the window resets). */
    PLAN_LIMIT,
}

/**
 * Sessions: one folder each (files/sessions/<id>/{work,home,tmp,shm} + meta.json), one Claude Code
 * process each while warm, spoken to over stream-json (android/README.md has the protocol and
 * the event shapes). Thread-safe; each session's state is guarded by its own lock, and events
 * are handed to listeners without blocking.
 */
class SessionManager(
    private val sessionsDir: File,
    private val settings: () -> Settings,
    private val launcher: AgentLauncher,
    private val gate: TurnGate,
    private val stats: StatsStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The agent's command line (the flavor's backend; Claude Code's by default). */
    private val command: AgentCommand = ClaudeCommand(),
    private val interruptGraceMs: Long = 20_000,
    private val log: (String) -> Unit = {},
    /** The model policy now (settings + catalog); sessions with a model are started from it. */
    private val models: () -> ModelPolicy = { ModelPolicy(settings(), ModelCatalog.BUILTIN) },
    /** Each init's `claude_code_version` (the catalog refreshes when it changes). */
    private val onClaudeVersion: (String?) -> Unit = {},
    /** The concurrency strategy's hooks (core/ExecSlots.kt); none by default. */
    private val hooks: SessionHooks = SessionHooks.NONE,
    /** What each result says about the sign-in (core/AuthState.kt); none by default. */
    private val auth: AuthState? = null,
    /**
     * A turn on (model, Anthropic's words) was refused because the plan doesn't include the model
     * ([ModelCatalog.CREDITS_ERROR]); the catalog stops offering it.
     */
    private val onModelRefused: (String, String) -> Unit = { _, _ -> },
    /** The phone's memory, for the automatic sub-agent limit (core/AutoLimits.kt); null: the fallback. */
    private val phone: () -> PhoneMemory? = { null },
    /** Plan usage and the browsers' shares (core/Usage.kt): readings from the streams, turn costs, the check before a prompt. */
    private val usage: UsageTracker? = null,
    /** Why this build can't run sessions (AgentBackend.unavailable), or null: prompts are refused with it. */
    private val unavailable: () -> String? = { null },
    /** The agent as people read it, in the session's error messages ("Claude Code", "OpenCode"). */
    private val agentName: String = "Claude Code",
) {
    private val sessions = ConcurrentHashMap<String, Session>()
    private val random = SecureRandom()
    /** Set while Claude Code isn't offered ([enterMaintenance]): prompts are refused with MAINTENANCE. */
    @Volatile var maintenance: String? = null
        private set

    /** Picks up the session folders already on disk (after an app restart). */
    fun load() {
        sessionsDir.listFiles()?.filter { it.isDirectory && ID_RE.matches(it.name) }?.forEach { dir ->
            val meta = try {
                SessionMeta.fromJson(JSONObject(File(dir, META).readText())).takeIf { it.id == dir.name }
            } catch (e: Exception) { null }
                ?: SessionMeta(dir.name, owner = null, created = dir.lastModified(), lastActivity = dir.lastModified())
            meta.status = TurnState.IDLE.json
            sessions.putIfAbsent(dir.name, Session(dir.name, dir, meta))
        }
    }

    /**
     * A new session; [title] (e.g. a resumed conversation's) instead of one from the first prompt.
     * [model] and [effort] are stored as given (the API checks them against the policy first).
     */
    fun create(owner: String, title: String? = null, model: String? = null, effort: String? = null): Session {
        val id = newId()
        val dir = File(sessionsDir, id)
        File(dir, "work").mkdirs()
        val now = clock()
        val s = Session(id, dir, SessionMeta(id, owner, now, now, model = model, effort = effort, siteKey = Sites.newKey(random)))
        cleanTitle(title)?.let { s.meta.title = it }
        synchronized(s.lock) { persist(s) }
        sessions[id] = s
        stats.appendSession(JSONObject().put("event", "created").put("session", id).put("client", owner).put("time", now)
            .put("model", model).put("effort", effort))
        return s
    }

    /** The session if it exists and [owner] made it (others get null, i.e. 404). */
    fun get(id: String, owner: String): Session? = sessions[id]?.takeIf { it.meta.owner == owner && !it.deleted }

    /** The session whose site key is [key] (core/Sites.kt), if [owner]'s and not deleted. */
    fun bySiteKey(key: String, owner: String): Session? =
        sessions.values.firstOrNull { Sites.keyMatches(it.meta.siteKey, key) }?.takeIf { it.meta.owner == owner && !it.deleted }

    /** [s]'s site key, made (and saved) the first time (older sessions have none). */
    fun siteKey(s: Session): String = synchronized(s.lock) {
        s.meta.siteKey ?: Sites.newKey(random).also { s.meta.siteKey = it; persist(s) }
    }

    fun list(owner: String): List<Session> =
        sessions.values.filter { it.meta.owner == owner && !it.deleted }.sortedByDescending { it.meta.lastActivity }

    fun all(): List<Session> = sessions.values.toList()

    fun info(s: Session): JSONObject = synchronized(s.lock) {
        JSONObject()
            .put("id", s.id).put("created", s.meta.created).put("lastActivity", s.meta.lastActivity)
            .put("status", s.state.json).put("title", s.meta.title).put("turns", s.meta.turns)
            .put("costUsd", s.meta.costUsd).put("tokens", s.meta.tokens.toJson())
            .put("claudeSessionId", s.meta.claudeSessionId).put("processAlive", s.processAlive)
            .put("lastError", s.meta.lastError)
            .put("model", s.meta.model).put("effort", s.meta.effort)
            .put("modelAllowed", s.meta.model == null || models().isAllowed(s.meta.model))
            .put("background", org.json.JSONArray(s.proc?.takeIf { it.process.isAlive() }?.background ?: emptyList<JSONObject>()))
            .put("unprompted", s.state == TurnState.RUNNING && s.unprompted)
            .put("context", contextJson(s))
            .put("siteKey", siteKey(s))
    }

    /**
     * The context's size: `{tokens, window}`; `window` is the autocompaction window
     * the session's Claude Code runs with, or the model's own context if that's smaller.
     */
    private fun contextJson(s: Session): JSONObject {
        val compact = settings().compactWindowFor(s.meta.model).toLong()
        val window = s.meta.contextWindow?.takeIf { it > 0 }?.let { minOf(it, compact) } ?: compact
        return JSONObject().put("tokens", s.meta.contextTokens ?: JSONObject.NULL).put("window", window)
    }

    /** Marks activity (uploads, a browser opening the session): pushes back idle deletion. */
    fun touch(s: Session) {
        synchronized(s.lock) { if (!s.deleted) { s.meta.lastActivity = clock(); persist(s) } }
    }

    // ---- events -------------------------------------------------------------------------

    /**
     * Subscribes to [s]'s events. The channel starts with a `hello` (the session's info and how
     * many replayed events follow), then the buffered events of the current (or last) turn, then
     * live events. Null if the session is gone. The channel is closed if the subscriber falls
     * too far behind (it should reconnect) or the session is deleted.
     */
    fun subscribe(s: Session): Listener? = synchronized(s.lock) {
        if (s.deleted) return null
        val l = Listener(s.buffer.size + LISTENER_SLACK)
        val hello = JSONObject().put("type", "hello").put("session", info(s))
            .put("replay", s.buffer.size).put("truncated", s.truncated).put("seq", s.seq)
        l.channel.trySend(hello.toString())
        s.buffer.forEach { l.channel.trySend(it) }
        s.listeners += l
        l
    }

    fun unsubscribe(s: Session, l: Listener) {
        synchronized(s.lock) { s.listeners.remove(l) }
        l.channel.close()
    }

    private fun emitClaude(s: Session, raw: String, buffered: Boolean) {
        val seq = ++s.seq
        deliver(s, "{\"type\":\"claude\",\"seq\":$seq,\"turn\":${s.turn},\"event\":$raw}", buffered)
    }

    private fun emit(s: Session, o: JSONObject, buffered: Boolean = true) {
        o.put("seq", ++s.seq).put("turn", s.turn)
        deliver(s, o.toString(), buffered)
    }

    private fun status(st: String) = JSONObject().put("type", "status").put("status", st)

    private fun deliver(s: Session, text: String, buffered: Boolean) {
        if (buffered) {
            s.buffer.addLast(text)
            s.bufferChars += text.length
            while (s.buffer.size > MAX_BUFFER_EVENTS || (s.bufferChars > MAX_BUFFER_CHARS && s.buffer.size > 1)) {
                s.bufferChars -= s.buffer.removeFirst().length
                s.truncated = true
            }
        }
        val it = s.listeners.iterator()
        while (it.hasNext()) {
            val l = it.next()
            if (!l.channel.trySend(text).isSuccess) { it.remove(); l.channel.close() }
        }
    }

    /** Adds a Carapace event to session [id]'s stream (the concurrency strategies' notices). */
    fun sessionEvent(id: String, o: JSONObject, buffered: Boolean = true) {
        val s = sessions[id] ?: return
        synchronized(s.lock) { if (!s.deleted) emit(s, o, buffered) }
    }

    /**
     * The session's Claude Code is working now (for the memory guard): running a turn, or a
     * background sub-agent (which works like a turn: API calls and commands, inside Claude Code).
     */
    fun runningTurn(id: String): Boolean = sessions[id]?.let {
        synchronized(it.lock) { !it.deleted && (it.state == TurnState.RUNNING || (it.proc?.backgroundAgents ?: 0) > 0) }
    } == true

    // ---- turns --------------------------------------------------------------------------

    /**
     * Starts a turn with [text] as the user's message (busy if one is queued or running). Slash
     * commands are refused, and so is a prompt to a session whose model was disabled since.
     */
    fun prompt(s: Session, text: String, client: String?): PromptResult {
        if (text.isBlank()) return PromptResult.EMPTY
        if (SlashCommands.command(text) != null) return PromptResult.SLASH_COMMAND
        synchronized(s.lock) {
            if (s.deleted) return PromptResult.GONE
            if (s.state != TurnState.IDLE) return PromptResult.BUSY
            if (maintenance != null) return PromptResult.MAINTENANCE
            if (unavailable() != null) return PromptResult.UNAVAILABLE
            s.meta.model?.let { if (!models().isAllowed(it)) return PromptResult.MODEL_DISABLED }
            when (usage?.check(client ?: s.meta.owner ?: "")) {
                UsageBlock.PLAN -> return PromptResult.PLAN_LIMIT
                UsageBlock.DEVICE -> return PromptResult.USAGE_LIMIT
                null -> {}
            }
            s.meta.turns++
            s.buffer.clear(); s.bufferChars = 0; s.truncated = false
            s.state = TurnState.QUEUED
            s.unprompted = false
            s.turnClient = client
            s.meta.lastActivity = clock()
            if (s.meta.title == null) s.meta.title = titleFromPrompt(text)
            s.warmJob?.cancel(); s.warmJob = null
            hooks.turnStarting(s.id)
            emit(s, JSONObject().put("type", "prompt").put("text", text).put("client", client))
            persist(s)
            val turn = s.turn
            s.turnJob = scope.launch { runTurn(s, turn, text) }
        }
        return PromptResult.STARTED
    }

    private suspend fun runTurn(s: Session, turn: Int, text: String) {
        val permit = try {
            gate.acquire(s.id) { reason, position ->
                synchronized(s.lock) {
                    if (!s.deleted && s.turn == turn && s.state == TurnState.QUEUED)
                        emit(s, status("queued").put("reason", reason).put("position", position))
                }
            }
        } catch (e: CancellationException) {
            synchronized(s.lock) { cancelQueued(s, turn) }
            throw e
        }
        val proc: Proc
        synchronized(s.lock) {
            if (s.deleted || s.turn != turn || s.state != TurnState.QUEUED) {
                permit.release()
                return
            }
            s.permit = permit
            val before = s.proc
            proc = try {
                ensureProcess(s)
            } catch (e: Exception) {
                log("session ${s.id}: launch failed: $e")
                s.meta.lastError = "could not start $agentName: ${e.message}"
                emit(s, JSONObject().put("type", "error").put("message", s.meta.lastError))
                endTurn(s, null)
                return
            }
            proc.promptUuid = java.util.UUID.randomUUID().toString()
            proc.send(StreamJson.userMessage(text, proc.promptUuid))
            s.state = TurnState.RUNNING
            s.turnStart = clock()
            // process: "warm" (kept from the last turn), "started" (new conversation), "resumed" (--resume)
            val how = if (proc === before) "warm" else if (proc.resumed) "resumed" else "started"
            emit(s, status("running").put("process", how))
            persist(s)
        }
    }

    private fun cancelQueued(s: Session, turn: Int) {
        if (s.deleted || s.turn != turn || s.state != TurnState.QUEUED) return
        s.state = TurnState.IDLE
        emit(s, status("idle").put("interrupted", true))
        persist(s)
        scheduleWarmExit(s)
    }

    /** The session's live process, or a new one (resuming the Claude session if there is one). */
    private fun ensureProcess(s: Session): Proc {
        s.proc?.let { if (it.process.isAlive() && it.stopReason == null) return it }
        val resume = s.meta.claudeSessionId
        val cmd = command.build(SessionStart(s.id, s.meta.model, s.meta.effort, resume, settings(), models(), phone(), hooks.gated(s.id)))
        if (s.meta.model != null && cmd.effort != s.meta.effort) s.meta.effort = cmd.effort // the owner lowered the max
        val startedAt = clock()
        val p = Proc(launcher.launch(s.id, cmd.args, cmd.env), resumed = resume != null, startedAt = startedAt)
        s.proc = p
        hooks.processStarted(s.id, p.process.pid)
        val err = thread(name = "carapace-err-${s.id}", isDaemon = true) {
            try { p.process.stderr.bufferedReader().forEachLine { p.stderrTail.add(it) } } catch (_: IOException) {}
        }
        thread(name = "carapace-out-${s.id}", isDaemon = true) {
            try { p.process.stdout.bufferedReader().forEachLine { onLine(s, p, it) } } catch (_: IOException) {}
            val code = try { p.process.waitFor() } catch (e: InterruptedException) { -1 }
            err.join(1000) // the last of stderr, for the error event
            p.dispose()
            onExit(s, p, code)
        }
        return p
    }

    private fun onLine(s: Session, p: Proc, line: String) {
        if (line.isBlank()) return
        val parsed = StreamJson.parse(line)
        if (parsed is ClaudeLine.Init) onClaudeVersion(parsed.claudeVersion)
        var answer: String? = null
        synchronized(s.lock) {
            if (s.proc !== p || s.deleted) return
            // Output between turns (background work) keeps the process warm a while longer.
            if (s.state == TurnState.IDLE) scheduleWarmExit(s)
            when (parsed) {
                is ClaudeLine.Init -> {
                    // Claude Code starting a turn on its own between ours (a background sub-agent's
                    // report): a turn of its own, so the page shows it as one and prompts wait.
                    if (s.state == TurnState.IDLE && maintenance == null) startUnprompted(s, p)
                    p.sawInit = true
                    parsed.model?.let { p.mainModel = it }
                    if (parsed.sessionId != null && parsed.sessionId != s.meta.claudeSessionId) {
                        s.meta.claudeSessionId = parsed.sessionId
                        persist(s)
                    }
                    emitClaude(s, line, true)
                }
                is ClaudeLine.StreamEvent -> emitClaude(s, line, buffered = false)
                is ClaudeLine.RateLimit -> {
                    try { usage?.noteRateLimitInfo(parsed.info) } catch (e: Exception) { log("usage: $e") }
                    emitClaude(s, line, true)
                }
                is ClaudeLine.Assistant -> {
                    parsed.contextTokens?.let { s.meta.contextTokens = it }
                    emitClaude(s, line, true)
                }
                is ClaudeLine.Compacted -> {
                    parsed.postTokens?.let { s.meta.contextTokens = it }
                    emitClaude(s, line, true)
                }
                is ClaudeLine.BackgroundTasks -> {
                    val before = p.backgroundAgents
                    p.backgroundAgents = parsed.agents
                    p.background = parsed.tasks.map { t ->
                        JSONObject(t.toString()).put("toolUseId", p.tasks[t.optString("taskId")]?.first)
                    }
                    emitClaude(s, line, true)
                    // The last one ended between turns: what its commands held is released now
                    // (endTurn left it to them).
                    if (before > 0 && parsed.agents == 0 && s.state == TurnState.IDLE) hooks.turnEnded(s.id)
                }
                is ClaudeLine.TaskStarted -> {
                    parsed.taskId?.let { p.tasks[it] = Triple(parsed.toolUseId, parsed.description, parsed.taskType == "local_agent" && !parsed.nested) }
                    p.background = p.background.map { b ->
                        if (b.optString("taskId") == parsed.taskId) JSONObject(b.toString()).put("toolUseId", parsed.toolUseId) else b
                    }
                    emitClaude(s, line, true)
                }
                is ClaudeLine.TaskNotification -> {
                    val task = parsed.taskId?.let { p.tasks[it] }
                    if (task?.third == true) {
                        p.pendingReports += JSONObject().put("taskId", parsed.taskId).put("toolUseId", parsed.toolUseId ?: task.first)
                            .put("description", task.second).put("status", parsed.status).put("summary", parsed.summary?.take(MAX_REPORT_CHARS))
                    }
                    emitClaude(s, line, true)
                }
                is ClaudeLine.Result -> {
                    emitClaude(s, line, true)
                    noteAuth(p, parsed)
                    (p.mainModel?.let { parsed.contextWindows[it] } ?: parsed.contextWindows.values.singleOrNull())?.let { s.meta.contextWindow = it }
                    if (parsed.isError && parsed.apiError == ModelCatalog.CREDITS_ERROR) s.meta.model?.let { m ->
                        try { onModelRefused(m, parsed.text ?: parsed.apiError) } catch (e: Exception) { log("models: $e") }
                    }
                    finishTurn(s, p, parsed)
                }
                is ClaudeLine.ControlResponse -> {
                    if (parsed.subtype == "error")
                        emit(s, JSONObject().put("type", "error").put("message", "control request failed: ${parsed.error}"))
                }
                is ClaudeLine.ControlRequest -> {
                    // Nothing Carapace starts asks for these (no --permission-prompt-tool); say so
                    // rather than leave Claude Code waiting.
                    answer = JSONObject().put("type", "control_response").put("response", JSONObject()
                        .put("subtype", "error").put("request_id", parsed.requestId)
                        .put("error", "not supported by ${BuildConfig.APP_NAME}")).toString()
                }
                ClaudeLine.Invalid -> emit(s, JSONObject().put("type", "stdout").put("text", redact(line).take(4000)))
                is ClaudeLine.Other -> emitClaude(s, line, true)
            }
        }
        answer?.let { p.send(it) }
    }

    /** A refused token (401) or a turn that went through, for the admin page's sign-in state. */
    private fun noteAuth(p: Proc, r: ClaudeLine.Result) {
        val a = auth ?: return
        try {
            if (AuthSignal.isAuthFailure(r)) a.reportRejected(r.text ?: r.apiError, "turn", p.startedAt)
            else if (AuthSignal.isOk(r)) a.reportOk("turn", p.startedAt)
        } catch (e: Exception) { log("auth: $e") }
    }

    private fun finishTurn(s: Session, p: Proc, r: ClaudeLine.Result) {
        val total = r.totalCostUsd
        val cost = r.turnCostUsd ?: total?.let { (it - p.lastTotalCost).coerceAtLeast(0.0) } ?: 0.0
        if (total != null) p.lastTotalCost = total
        val now = clock()
        if (s.state == TurnState.RUNNING && s.unprompted) {
            // The end of Claude Code's own turn (any result: it has no prompt of ours to list).
            s.meta.costUsd += cost
            s.meta.tokens += r.tokens
            s.meta.lastActivity = now
            val record = turnRecord(s, now).put("unprompted", true)
                .put("numTurns", r.numTurns).put("costUsd", cost).put("processTotalCostUsd", total)
                .put("tokens", r.tokens.toJson()).put("usage", r.usage).put("modelUsage", r.turnModelUsage)
                .put("terminalReason", r.terminalReason).put("subtype", r.subtype).put("isError", r.isError)
            // An empty turn (Claude Code took the notifications into the next one): the reports
            // go with the next unprompted turn's event, the one that answers them.
            if (r.numTurns == 0) p.pendingReports.addAll(0, p.carriedReports)
            p.carriedReports = emptyList()
            recordTurn(record)
            endTurn(s, record)
            return
        }
        if (s.state != TurnState.RUNNING || !r.answers(p.promptUuid)) {
            // Claude Code worked on its own (a background task finishing, a scheduled wakeup; at
            // a --resume, an empty result for a task the last process left unfinished, which
            // used to end the prompt's turn before its answer came): count what it cost, but
            // there's no turn of ours to end. Between turns, what its commands held is released
            // (a cancelled call fires no Post hook).
            if (s.state == TurnState.IDLE && p.backgroundAgents == 0) hooks.turnEnded(s.id)
            s.meta.costUsd += cost
            s.meta.tokens += r.tokens
            persist(s)
            recordTurn(JSONObject().put("session", s.id).put("client", s.meta.owner).put("turn", s.turn)
                .put("start", now).put("durationMs", r.durationMs).put("unprompted", true)
                .put("model", s.meta.model).put("effort", s.meta.effort)
                .put("numTurns", r.numTurns).put("costUsd", cost).put("processTotalCostUsd", total)
                .put("tokens", r.tokens.toJson()).put("usage", r.usage).put("modelUsage", r.turnModelUsage)
                .put("terminalReason", r.terminalReason).put("subtype", r.subtype).put("isError", r.isError))
            return
        }
        s.meta.costUsd += cost
        s.meta.tokens += r.tokens
        s.meta.lastActivity = now
        s.meta.lastError = if (r.isError) (r.terminalReason ?: r.subtype) else null
        val record = turnRecord(s, now)
            .put("numTurns", r.numTurns).put("costUsd", cost).put("processTotalCostUsd", total)
            .put("tokens", r.tokens.toJson()).put("usage", r.usage).put("modelUsage", r.turnModelUsage)
            .put("terminalReason", r.terminalReason).put("subtype", r.subtype).put("isError", r.isError)
            .put("resumed", p.resumed)
        recordTurn(record)
        endTurn(s, record)
    }

    /** A turn's stats record: to the stats files, and its cost to its browser's usage (core/Usage.kt). */
    private fun recordTurn(record: JSONObject) {
        stats.appendTurn(record)
        try {
            usage?.noteTurn(record.optStringOrNull("client"), record.optLong("start") + record.optLong("durationMs", 0),
                record.optDouble("costUsd", 0.0))
        } catch (e: Exception) { log("usage: $e") }
    }

    private fun turnRecord(s: Session, now: Long) = JSONObject()
        .put("session", s.id).put("client", s.turnClient ?: s.meta.owner).put("turn", s.turn)
        .put("start", s.turnStart).put("durationMs", now - s.turnStart)
        .put("model", s.meta.model).put("effort", s.meta.effort)

    /**
     * Claude Code started a turn by itself while [s] was idle (a background sub-agent's report):
     * a new turn number, an `unprompted` event with the reports it answers, status running. No
     * turn-gate permit (it's already under way); prompts get `busy` until its result, so the
     * page holds them. Any result ends it.
     */
    private fun startUnprompted(s: Session, p: Proc) {
        s.meta.turns++
        s.buffer.clear(); s.bufferChars = 0; s.truncated = false
        s.state = TurnState.RUNNING
        s.unprompted = true
        s.turnClient = null
        s.turnStart = clock()
        s.meta.lastActivity = s.turnStart
        s.warmJob?.cancel(); s.warmJob = null
        hooks.turnStarting(s.id)
        p.carriedReports = p.pendingReports.toList()
        emit(s, JSONObject().put("type", "unprompted").put("reports", org.json.JSONArray(p.carriedReports)))
        p.pendingReports.clear()
        emit(s, status("running").put("process", "warm"))
        persist(s)
    }

    /** Back to idle: the permit returned, the warm-exit timer started. */
    private fun endTurn(s: Session, turnStats: JSONObject?) {
        s.watchdog?.cancel(); s.watchdog = null
        s.permit?.release(); s.permit = null
        // A background sub-agent may be running a command under the session's slot: its own
        // hooks release it, and so does the last sub-agent's end (or the process's).
        if ((s.proc?.backgroundAgents ?: 0) == 0) hooks.turnEnded(s.id)
        s.state = TurnState.IDLE
        s.unprompted = false
        persist(s) // before the event: whoever reacts to it finds the metadata current
        emit(s, status("idle").put("turnStats", turnStats?.let { JSONObject(it.toString()) }))
        scheduleWarmExit(s)
    }

    private fun onExit(s: Session, p: Proc, code: Int) {
        synchronized(s.lock) {
            if (s.proc == null || s.proc === p) hooks.processGone(s.id)
            if (s.proc !== p) return
            s.proc = null
            s.warmJob?.cancel(); s.warmJob = null
            if (s.deleted) return
            val resumeFailed = p.resumed && !p.sawInit
            // A --resume that never got going (transcript missing or unreadable): start a new
            // conversation next time rather than fail the same way forever.
            if (resumeFailed) s.meta.claudeSessionId = null
            if (s.state == TurnState.RUNNING) {
                val msg = when (p.stopReason) {
                    "interrupt" -> "$agentName didn't stop when interrupted, so it was killed"
                    else -> "$agentName exited (code $code) during the turn" +
                        if (resumeFailed) "; its conversation couldn't be resumed, the next prompt starts a new one" else ""
                }
                s.meta.lastError = msg
                emit(s, JSONObject().put("type", "error").put("message", msg)
                    .put("stderr", redact(p.stderrTail.text()).takeLast(2000)))
                val record = turnRecord(s, clock()).put("costUsd", 0.0)
                    .put("terminalReason", if (p.stopReason == "interrupt") "carapace_killed" else "carapace_process_exited")
                    .put("isError", true).put("exitCode", code).put("resumed", p.resumed)
                recordTurn(record)
                endTurn(s, record)
            }
            emit(s, status("exited").put("code", code).put("reason", p.stopReason ?: "died"))
            persist(s)
        }
    }

    private fun scheduleWarmExit(s: Session) {
        val p = s.proc ?: return
        s.warmJob?.cancel()
        val ms = settings().warmMs
        s.warmJob = scope.launch {
            delay(ms)
            synchronized(s.lock) {
                if (s.proc !== p || s.state != TurnState.IDLE || s.deleted) return@launch
                // A background job or sub-agent still running: ending Claude Code would end it too. Later.
                if (hooks.busyInBackground(s.id) || p.backgroundAgents > 0) { scheduleWarmExit(s); return@launch }
                // Detach first, so a prompt arriving now starts a fresh process (with --resume).
                p.stopReason = "warm"
                s.proc = null
                emit(s, status("exited").put("code", 0).put("reason", "warm"))
                persist(s)
            }
            stopGracefully(p)
        }
    }

    private suspend fun stopGracefully(p: Proc) {
        p.closeInput()
        var waited = 0L
        while (p.process.isAlive() && waited < 5000) { delay(100); waited += 100 }
        if (p.process.isAlive()) p.process.kill()
    }

    /**
     * Interrupts the turn: a queued one leaves the queue; a running one gets the stream-json
     * control protocol's interrupt (Claude Code stops its tools and answers with a `result`,
     * subtype error_during_execution); if no result comes within the grace time, the process is
     * killed (the next prompt resumes). False if nothing was running.
     */
    fun interrupt(s: Session): Boolean {
        val p: Proc
        val req: String
        synchronized(s.lock) {
            when (s.state) {
                TurnState.IDLE -> return stopBackground(s)
                TurnState.QUEUED -> {
                    s.turnJob?.cancel()
                    cancelQueued(s, s.turn)
                    return true
                }
                TurnState.RUNNING -> {
                    p = s.proc ?: return false
                    hooks.interrupting(s.id)
                    req = "carapace-interrupt-${++p.interruptSeq}"
                    emit(s, status("interrupting"))
                    if (s.watchdog == null) {
                        val turn = s.turn
                        s.watchdog = scope.launch {
                            delay(interruptGraceMs)
                            synchronized(s.lock) {
                                if (s.proc !== p || s.turn != turn || s.state != TurnState.RUNNING) return@launch
                                p.stopReason = "interrupt"
                            }
                            p.process.kill()
                        }
                    }
                }
            }
        }
        p.send(StreamJson.interruptRequest(req))
        return true
    }

    /**
     * Stop while no turn runs but background sub-agents do (the page's "Stop" by the "sub-agent
     * working" line): Claude Code is ended, and the sub-agents with it (the next prompt resumes;
     * Claude Code then reports them as stopped). Under [s]'s lock. False if there were none.
     */
    private fun stopBackground(s: Session): Boolean {
        val p = s.proc ?: return false
        if (p.backgroundAgents == 0 || !p.process.isAlive()) return false
        p.stopReason = "stopped"
        s.proc = null
        s.warmJob?.cancel(); s.warmJob = null
        emit(s, status("exited").put("code", 0).put("reason", "stopped"))
        persist(s)
        hooks.interrupting(s.id) // thaw first, so the kill is felt
        scope.launch { p.process.kill() }
        return true
    }

    // ---- deletion -----------------------------------------------------------------------

    /**
     * Deletes [s]: stops its process (and the whole guest with it), tells its listeners
     * (`status: deleted`), removes its folder. With [onlyIfIdle], a session with a turn queued or
     * running is left alone (false).
     */
    fun delete(s: Session, reason: String, onlyIfIdle: Boolean = false): Boolean {
        val p: Proc?
        val totals: JSONObject
        synchronized(s.lock) {
            if (s.deleted) return false
            if (onlyIfIdle && s.state != TurnState.IDLE) return false
            s.deleted = true
            s.turnJob?.cancel(); s.warmJob?.cancel(); s.watchdog?.cancel()
            s.permit?.release(); s.permit = null
            hooks.turnEnded(s.id); hooks.processGone(s.id)
            p = s.proc; s.proc = null
            p?.stopReason = "delete"
            s.state = TurnState.IDLE
            emit(s, status("deleted").put("reason", reason))
            s.listeners.forEach { it.channel.close() }
            s.listeners.clear()
            totals = JSONObject().put("turns", s.meta.turns).put("costUsd", s.meta.costUsd).put("tokens", s.meta.tokens.toJson())
        }
        sessions.remove(s.id, s)
        if (p != null) {
            p.process.kill()
            var waited = 0
            while (p.process.isAlive() && waited < 5000) { Thread.sleep(50); waited += 50 }
        }
        try { Trees.delete(s.dir.toPath()) } catch (e: Exception) { log("session ${s.id}: delete: $e") }
        stats.appendSession(JSONObject().put("event", "deleted").put("session", s.id).put("client", s.meta.owner)
            .put("time", clock()).put("reason", reason).put("totals", totals))
        return true
    }

    /**
     * One reaper pass (ReapPolicy): sessions idle past the setting (or [idleDeleteMsOverride]),
     * then the least recently active idle ones while over the storage cap. [only] limits the
     * pass to those sessions (the device test uses it to leave other folders alone).
     */
    fun reap(idleDeleteMsOverride: Long? = null, only: Set<String>? = null): List<ReapDecision> {
        val st = settings()
        val now = clock()
        val candidates = sessions.values.filter { only == null || it.id in only }.map { s ->
            val (last, busy) = synchronized(s.lock) { s.meta.lastActivity to (s.state != TurnState.IDLE) }
            ReapCandidate(s.id, last, Trees.size(s.dir.toPath()), busy)
        }
        val decisions = ReapPolicy.select(candidates, now, idleDeleteMsOverride ?: st.idleDeleteMs, st.storageCapBytes)
        return decisions.filter { d ->
            val s = sessions[d.id] ?: return@filter false
            delete(s, d.reason, onlyIfIdle = true).also { if (it) log("reaped ${d.id} (${d.reason})") }
        }
    }

    /**
     * Ends every idle session's warm Claude Code now (as the warm timer would), so the next
     * prompt starts a fresh process with the current environment (after sign-in or sign-out), or
     * to free memory (the guard). Sessions in a turn keep theirs until it exits after the turn,
     * and so do sessions with a background job running ([SessionHooks.busyInBackground]) or a
     * background sub-agent ([Proc.backgroundAgents]). Returns
     * how many were ended.
     */
    fun recycleIdle(): Int {
        var n = 0
        for (s in sessions.values) {
            val p = synchronized(s.lock) {
                val p = s.proc
                if (p == null || s.state != TurnState.IDLE || s.deleted || hooks.busyInBackground(s.id) || p.backgroundAgents > 0) return@synchronized null
                s.warmJob?.cancel(); s.warmJob = null
                p.stopReason = "warm"
                s.proc = null
                emit(s, status("exited").put("code", 0).put("reason", "warm"))
                persist(s)
                p
            } ?: continue
            n++
            scope.launch { stopGracefully(p) }
        }
        return n
    }

    /**
     * Claude Code stops being offered (the Linux system is reinstalled): new prompts are refused
     * with MAINTENANCE ([reason]), queued turns leave the queue, running ones are interrupted as
     * by Stop (killed after the grace time if they don't stop), then every Claude Code process
     * ends. Blocking; returns when none is left. [exitMaintenance] offers it again.
     */
    fun enterMaintenance(reason: String) {
        maintenance = reason // first, so a prompt racing this is refused or seen as busy below
        val running = sessions.values.filter { s -> synchronized(s.lock) { !s.deleted && s.state != TurnState.IDLE } }
        running.forEach { interrupt(it) }
        val until = System.nanoTime() + (interruptGraceMs + 5_000) * 1_000_000
        while (System.nanoTime() < until && running.any { s -> synchronized(s.lock) { s.state != TurnState.IDLE } }) Thread.sleep(100)
        val procs = ArrayList<Proc>()
        for (s in sessions.values) synchronized(s.lock) {
            val p = s.proc ?: return@synchronized
            s.warmJob?.cancel(); s.warmJob = null
            p.stopReason = "maintenance"
            s.proc = null
            emit(s, status("exited").put("code", 0).put("reason", "maintenance"))
            persist(s)
            procs += p
        }
        procs.forEach { it.closeInput() }
        val deadline = System.nanoTime() + 5_000_000_000L
        while (procs.any { it.process.isAlive() } && System.nanoTime() < deadline) Thread.sleep(100)
        procs.filter { it.process.isAlive() }.forEach { it.process.kill() }
        log("maintenance ($reason): ${running.size} turns interrupted, ${procs.size} Claude Code processes ended")
    }

    fun exitMaintenance() { maintenance = null }

    /** Counts for the admin page: sessions on disk, turns running, turns queued, warm processes. */
    fun counts(): JSONObject {
        var running = 0; var queued = 0; var warm = 0; var total = 0
        for (s in sessions.values) synchronized(s.lock) {
            if (s.deleted) return@synchronized
            total++
            when (s.state) { TurnState.RUNNING -> running++; TurnState.QUEUED -> queued++; else -> {} }
            if (s.processAlive) warm++
        }
        return JSONObject().put("sessions", total).put("running", running).put("queued", queued).put("processes", warm)
    }

    /** Stops every process (the service is going away); sessions stay on disk. */
    fun shutdown() {
        for (s in sessions.values) {
            val p = synchronized(s.lock) {
                s.turnJob?.cancel(); s.warmJob?.cancel(); s.watchdog?.cancel()
                s.permit?.release(); s.permit = null
                hooks.turnEnded(s.id); hooks.processGone(s.id)
                s.state = TurnState.IDLE
                persist(s)
                s.proc.also { it?.stopReason = "shutdown"; s.proc = null }
            }
            p?.process?.kill()
        }
    }

    private fun persist(s: Session) {
        if (s.meta.owner == null || s.deleted) return
        s.meta.status = s.state.json
        try { writeAtomically(File(s.dir, META), s.meta.toJson().toString()) } catch (e: IOException) {
            log("session ${s.id}: meta: $e")
        }
    }

    private fun newId(): String {
        while (true) {
            val b = ByteArray(12).also { random.nextBytes(it) }
            val id = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
            if (!File(sessionsDir, id).exists()) return id
        }
    }

    companion object {
        const val META = "meta.json"
        private val PREVIOUS = Regex("^\\s*<previous_conversation>.*?</previous_conversation>\\s*", RegexOption.DOT_MATCHES_ALL)

        /** One line, no control characters, at most 80 characters; null if nothing is left. */
        fun cleanTitle(t: String?): String? =
            t?.lineSequence()?.map { line -> line.filter { it >= ' ' && it != '\u007f' }.trim() }
                ?.firstOrNull { it.isNotEmpty() }?.take(80)

        /**
         * The first line of a session's first prompt. A resumed conversation's first prompt starts
         * with the old transcript in <previous_conversation>…</previous_conversation> (the web UI's
         * resume.js): the title comes from the message after it.
         */
        fun titleFromPrompt(text: String): String? {
            val rest = PREVIOUS.replaceFirst(text, "")
            return cleanTitle(rest) ?: if (rest.length != text.length) "Resumed conversation" else null
        }
        val ID_RE = Regex("[A-Za-z0-9_-]{1,64}")
        const val MAX_BUFFER_EVENTS = 2000
        const val MAX_BUFFER_CHARS = 4L * 1024 * 1024
        const val LISTENER_SLACK = 4096
        /** A sub-agent report kept for the `unprompted` event (the full text is in its `task_notification`). */
        const val MAX_REPORT_CHARS = 20_000
    }
}
