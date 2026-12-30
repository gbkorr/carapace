package io.github.gbkorr.carapace

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.gbkorr.carapace.core.AutoLimits
import io.github.gbkorr.carapace.core.BackgroundJobs
import io.github.gbkorr.carapace.core.LiveJobs
import io.github.gbkorr.carapace.core.ExecGate
import io.github.gbkorr.carapace.core.ExecSlots
import io.github.gbkorr.carapace.core.MemoryGuard
import io.github.gbkorr.carapace.core.PhoneMemory
import io.github.gbkorr.carapace.core.SessionHooks
import io.github.gbkorr.carapace.core.SessionManager
import io.github.gbkorr.carapace.core.Settings
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * The concurrency strategies on the phone (on by default):
 * execution slots ([ExecGate] behind an abstract Unix socket per session),
 * background jobs ([BackgroundJobs], from a scan of the sessions' processes) and the memory guard
 * ([MemoryGuard]: freeze/thaw by signals to the session's proot, `--ratbox-freeze`; kills).
 * [start] runs the scan/guard loop; [stop] (the server stopping) thaws everything and closes the
 * gates.
 */
class Concurrency(
    private val paths: Paths,
    private val settings: () -> Settings,
) : SessionHooks {
    lateinit var manager: SessionManager

    /** lmkd's ro.lmk.swap_free_low_percentage (null if unset: AOSP's default applies). */
    private val floorPct: Long? by lazy {
        try {
            val p = Runtime.getRuntime().exec(arrayOf("/system/bin/getprop", "ro.lmk.swap_free_low_percentage"))
            p.inputStream.bufferedReader().readText().trim().toLongOrNull()
        } catch (e: Exception) { null }
    }
    /** The phone's memory, for the automatic limits (core/AutoLimits.kt). */
    val phone: PhoneMemory? by lazy { PhoneMemory.read(floorPct) }

    /** The guard's last level (MiB above lmkd's floor); null while it's off. */
    @Volatile private var lastLevel: Long? = null
    val slots = ExecSlots({ settings().execLimit(phone) },
        canAdmit = { lastLevel.let { it == null || it > settings().guardThawMb } },
        settleMs = { if (lastLevel != null) ADMIT_SETTLE_MS else 0 })
    private val background = BackgroundJobs()
    /** session → what the guard did to its last command, told to Claude by the PostToolUse hook. */
    private val notes = ConcurrentHashMap<String, String>()
    private val gate = ExecGate(slots, notify = { s, state, pos ->
        manager.sessionEvent(s, JSONObject().put("type", "exec").put("state", state).put("position", pos))
    }, noteFor = { notes.remove(it) }, backgroundStarted = { s ->
        background.started(s, System.currentTimeMillis())
        slots.setBackground(background.current())
    })
    private val servers = ConcurrentHashMap<String, GateServer>()
    @Volatile private var stopped = false
    @Volatile private var kills = 0
    /** session → its Claude Code's proot pid. */
    private val proots = ConcurrentHashMap<String, Int>()
    private val frozen = ConcurrentHashMap.newKeySet<String>()
    /** session → when it was frozen (for the thaw event's pausedMs). */
    private val frozenAt = ConcurrentHashMap<String, Long>()
    /** Frozen by hand (/debug/freeze): the guard leaves them alone. */
    private val manual = ConcurrentHashMap.newKeySet<String>()

    /**
     * Position notices go out on a thread of their own: slots change inside SessionManager's
     * hooks, under one session's lock, and the notices take the other sessions' locks.
     */
    private val notices = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "carapace-exec-notices").apply { isDaemon = true } }

    init {
        slots.onChange = {
            notices.execute {
                // Positions moved: tell the sessions still waiting.
                slots.waiting().forEachIndexed { i, s ->
                    manager.sessionEvent(s, JSONObject().put("type", "exec").put("state", "waiting").put("position", i + 1), buffered = false)
                }
            }
        }
    }

    // ---- SessionHooks ----

    /**
     * With execution slots: the session's gate (its socket) and the hooks. If the socket can't be
     * opened the launch fails (the turn shows the error) rather than run commands ungated.
     */
    override fun gated(sessionId: String): Boolean {
        if (settings().concurrencyStrategy != "exec" || stopped) return false
        servers.computeIfAbsent(sessionId) { GateServer(it) }
        return true
    }

    override fun processStarted(sessionId: String, pid: Int?) {
        if (pid != null) proots[sessionId] = pid
    }

    override fun processGone(sessionId: String) {
        servers.remove(sessionId)?.close()
        slots.releaseSession(sessionId)
        gate.forget(sessionId)
        background.forget(sessionId)
        slots.setBackground(background.current())
        proots.remove(sessionId)
        frozen.remove(sessionId)
        frozenAt.remove(sessionId)
        manual.remove(sessionId)
        notes.remove(sessionId)
    }

    // Called under the session's lock: thawing (up to 3 s) happens on a thread of its own. A
    // session with a background job may stay frozen (the guard decides; it needs no Claude Code).
    override fun turnEnded(sessionId: String) {
        slots.releaseSession(sessionId)
        if (sessionId in frozen && sessionId !in background.current()) thread { thaw(sessionId, "turn ended") }
    }

    /**
     * Whether ending [sessionId]'s idle Claude Code would end something it left running: a
     * background job holding memory ([BackgroundJobs]), or any other live process in its guest:
     * a `nohup … &` or dev server started at the end of a turn
     * is often under the 100 MB threshold, or younger than the two scans, and proot's
     * --kill-on-exit would end it with Claude Code. Memory is then the guard's freeze and kill
     * stages' job. Claude Code's own processes don't count ([MemoryGuard.jobs]).
     */
    override fun busyInBackground(sessionId: String): Boolean =
        sessionId in background.current() || liveJobs.jobsFor(sessionId, proots[sessionId]).isNotEmpty()

    /** Live processes besides Claude Code per session (core/BackgroundJobs.kt → LiveJobs). */
    private val liveJobs = LiveJobs({ readProcTable() })

    override fun turnStarting(sessionId: String) {
        // A prompt needs Claude Code running: a session paused for its background job resumes.
        if (sessionId in frozen) thread { thaw(sessionId, "new turn") }
    }

    override fun interrupting(sessionId: String) {
        if (sessionId in frozen) thread { thaw(sessionId, "interrupt") }
    }

    // ---- the execution gate's socket ----

    /**
     * Listens on the session's abstract name (the guest's `@carapace-gate`, as its proot rewrites
     * it). Only the app's own uid may connect (other apps could guess the name).
     */
    private inner class GateServer(val sessionId: String) {
        private val server = run {
            // A gate left by an earlier service instance in this process (the server restarted)
            // holds the name: close it first.
            openGates.remove(sessionId)?.close()
            LocalServerSocket(ExecGate.socketName(sessionId))
        }
        @Volatile private var closed = false
        init { openGates[sessionId] = this }
        private val acceptor = thread(name = "carapace-gate-$sessionId", isDaemon = true) {
            while (!closed) {
                val c = try { server.accept() } catch (e: Exception) { break }
                thread(name = "carapace-gate-conn", isDaemon = true) { serve(c) }
            }
        }

        private fun serve(c: LocalSocket) {
            try {
                c.use {
                    if (c.peerCredentials.uid != android.os.Process.myUid()) return
                    val input = c.inputStream
                    val (path, body) = readRequest(input) ?: return
                    val t0 = System.currentTimeMillis()
                    val answer = gate.handle(sessionId, path, body, peerClosed = { peerClosed(c) })
                    val tool = try { JSONObject(body).let { it.optString("tool_name") + (if (it.has("agent_id")) " (sub-agent)" else "") } } catch (e: Exception) { "?" }
                    Log.i(TAG, "gate $sessionId $path $tool ${System.currentTimeMillis() - t0} ms ${slots.snapshot()}")
                    val bytes = answer.toByteArray()
                    c.outputStream.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray() + bytes)
                    c.outputStream.flush()
                }
            } catch (e: Exception) {
                Log.w(TAG, "gate $sessionId: $e")
            }
        }

        fun close() {
            openGates.remove(sessionId, this)
            closed = true
            try { Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR) } catch (_: Exception) {}
            try { server.close() } catch (_: Exception) {}
        }
    }

    /**
     * True once the hook's end of [c] is closed (curl killed: an interrupt, or its timeout): a
     * non-blocking peek reads 0 bytes. (SO_RCVTIMEO reads throw a plain IOException on Android,
     * indistinguishable from a closed socket.)
     */
    private fun peerClosed(c: LocalSocket): Boolean = try {
        Os.recvfrom(c.fileDescriptor, ByteArray(1), 0, 1, OsConstants.MSG_PEEK or MSG_DONTWAIT, null) == 0
    } catch (e: android.system.ErrnoException) {
        e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR
    } catch (e: Exception) { true }

    /** A small HTTP request: (path, body). */
    private fun readRequest(input: InputStream): Pair<String, String>? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0 || head.length > 16384) return null
            head.append(b.toChar())
        }
        val lines = head.split("\r\n")
        val path = lines[0].split(' ').getOrNull(1) ?: return null
        val len = lines.firstOrNull { it.lowercase().startsWith("content-length:") }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        if (len > 1_000_000) return null
        val body = ByteArray(len)
        var n = 0
        while (n < len) { val r = input.read(body, n, len - n); if (r < 0) break; n += r }
        return path to String(body, 0, n)
    }

    // ---- freezing ----

    private fun freezeStatus(pid: Int): String? = try { File(paths.prootTmp, "ratbox-freeze/$pid").readText().trim() } catch (e: Exception) { null }

    /** Sends [signal] to proot until its status file says [want] (or 3 s pass). */
    private fun signalUntil(pid: Int, signal: Int, want: String): Boolean {
        val end = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < end) {
            try { android.os.Process.sendSignal(pid, signal) } catch (e: Exception) { return false }
            // freeze.c answers within an event or two; it repeats a lost signal at 150 ms.
            for (i in 0 until 15) {
                Thread.sleep(10)
                if (freezeStatus(pid)?.startsWith(want) == true) return true
            }
        }
        return false
    }

    fun freeze(sessionId: String, reason: String): Boolean {
        val pid = proots[sessionId] ?: return false
        if (reason == "debug") manual += sessionId
        if (!frozen.add(sessionId)) return true
        frozenAt[sessionId] = System.currentTimeMillis()
        val t = System.nanoTime()
        val ok = signalUntil(pid, SIG_FREEZE, "frozen")
        val ms = (System.nanoTime() - t) / 1_000_000
        Log.i(TAG, "guard: froze $sessionId in $ms ms ($ok): $reason")
        manager.sessionEvent(sessionId, JSONObject().put("type", "memory").put("state", "frozen").put("reason", reason).put("ms", ms))
        return ok
    }

    fun thaw(sessionId: String, reason: String): Boolean {
        manual -= sessionId
        if (!frozen.remove(sessionId)) return false
        val since = frozenAt.remove(sessionId)
        val pid = proots[sessionId] ?: return false
        val ok = signalUntil(pid, SIG_THAW, "thawed")
        Log.i(TAG, "guard: thawed $sessionId ($ok): $reason")
        manager.sessionEvent(sessionId, JSONObject().put("type", "memory").put("state", "thawed").put("reason", reason)
            .put("pausedMs", since?.let { System.currentTimeMillis() - it } ?: 0))
        return ok
    }

    // ---- the scan: background jobs and the memory guard ----

    private val policy = MemoryGuard(floorMb = { it.swapTotalMb * (floorPct ?: PhoneMemory.DEFAULT_FLOOR_PCT) / 100 })

    /**
     * The loop: every 250 ms while the guard is on, every second for background jobs alone (with
     * execution slots), else idle. The process table (~100 status files) is read only when it
     * matters: every second, more often near the guard's levels or while a session is frozen.
     */
    fun start() = thread(name = "carapace-guard", isDaemon = true) {
        var lastScan = 0L
        var lastRecycle = 0L
        var guests: List<MemoryGuard.Guest> = emptyList()
        while (!stopped) {
            try {
                val st = settings()
                val now = System.currentTimeMillis()
                if (!st.memoryGuard) {
                    if (lastLevel != null) { lastLevel = null; slots.pump() }
                    if (frozen.isNotEmpty()) frozen.toList().forEach { thaw(it, "guard off") }
                }
                val exec = st.concurrencyStrategy == "exec"
                if (!st.memoryGuard && !exec) {
                    if (background.current().isNotEmpty() || slots.background().isNotEmpty()) {
                        proots.keys.forEach { background.forget(it) }; slots.setBackground(emptySet())
                    }
                    Thread.sleep(1000); continue
                }
                val mem = if (st.memoryGuard) MemoryGuard.readMem() else null
                val level = mem?.let { policy.level(it) }
                if (st.memoryGuard) {
                    lastLevel = level
                    if (slots.waiting().isNotEmpty()) slots.pump()
                }
                val near = level != null && level < st.guardThawMb + 400
                if (now - lastScan >= 1000 || near || frozen.isNotEmpty()) {
                    guests = scan(); lastScan = now
                }
                if (mem != null && level != null) {
                    // Idle warm Claude Code first: ~30 MB each, and resuming costs ~1 s.
                    if (level < st.guardFreezeMb + 200 && now - lastRecycle > 10_000) {
                        lastRecycle = now
                        val n = manager.recycleIdle()
                        if (n > 0) Log.i(TAG, "guard: ended $n idle Claude Code processes (memory $level MiB above lmkd's floor)")
                    }
                    for (a in policy.decide(now, mem, guests, st.guardFreezeMb, st.guardThawMb, st.guardKillMb)) apply(a, level)
                }
                Thread.sleep(if (st.memoryGuard) 250 else 1000)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "guard: $e")
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }
    }

    /**
     * The server is stopping: no more gates or freezing; everything frozen is thawed (so the
     * sessions can be ended normally) and every slot released.
     */
    fun stop() {
        stopped = true
        frozen.toList().forEach { thaw(it, "server stopped") }
        servers.keys.toList().forEach { processGone(it) }
        lastLevel = null
    }

    private fun apply(a: MemoryGuard.Action, level: Long) {
        when (a) {
            is MemoryGuard.Action.Freeze -> freeze(a.session, a.reason)
            is MemoryGuard.Action.Thaw -> thaw(a.session, a.reason)
            is MemoryGuard.Action.Kill -> {
                try { android.os.Process.sendSignal(a.pid, android.os.Process.SIGNAL_KILL) } catch (e: Exception) {}
                kills++
                Log.i(TAG, "guard: killed ${a.name} (${a.pid}, ${a.rssMb} MB) in ${a.session}: ${a.reason}")
                val note = killNote(a.name, a.rssMb)
                notes[a.session] = note
                manager.sessionEvent(a.session, JSONObject().put("type", "memory").put("state", "killed")
                    .put("process", a.name).put("rssMb", a.rssMb).put("reason", a.reason).put("message", note))
            }
        }
    }

    /** pid → status of every process the app can see (Android shows it only its own). */
    private fun readProcTable(): Map<Int, MemoryGuard.Status> {
        val table = HashMap<Int, MemoryGuard.Status>()
        File("/proc").list()?.forEach { name ->
            val pid = name.toIntOrNull() ?: return@forEach
            val st = try { File("/proc/$pid/status").readText() } catch (e: Exception) { return@forEach }
            table[pid] = MemoryGuard.parseStatus(st) ?: return@forEach
        }
        return table
    }

    /** Each session's proot and its descendants, from /proc (Android shows the app only its own processes). */
    private fun scan(): List<MemoryGuard.Guest> {
        val roots = proots.toMap()
        if (roots.isEmpty()) {
            if (background.current().isNotEmpty()) slots.setBackground(background.update(System.currentTimeMillis(), emptyMap()))
            return emptyList()
        }
        val table = readProcTable()
        val tree = MemoryGuard.members(table, roots.values)
        val exec = settings().concurrencyStrategy == "exec"
        val seen = HashMap<String, BackgroundJobs.Seen>()
        val jobs = HashMap<String, List<String>>()
        val guests = roots.mapNotNull { (session, root) ->
            if (root !in table) return@mapNotNull null
            val procs = MemoryGuard.procsOf(table, tree[root] ?: emptyList())
            seen[session] = BackgroundJobs.Seen(slots.holds(session), procs.filter { !it.claude }.sumOf { it.rssMb })
            MemoryGuard.jobs(procs).takeIf { it.isNotEmpty() }?.let { j -> jobs[session] = j.map { it.name } }
            Triple(session, procs, root)
        }
        liveJobs.update(jobs)
        val bg = if (exec || settings().memoryGuard) background.update(System.currentTimeMillis(), seen) else emptySet()
        slots.setBackground(if (exec) bg else emptySet())
        return guests.mapNotNull { (session, procs, _) ->
            if (session in manual) return@mapNotNull null
            val inTurn = manager.runningTurn(session)
            val inBg = session in bg
            MemoryGuard.Guest(session, procs, frozen = session in frozen,
                active = (inTurn && (!exec || slots.holds(session))) || inBg, inTurn = inTurn, background = inBg)
        }
    }

    // ---- for the admin page ----

    /** The Server card's concurrency facts (android/README.md → Admin → status). */
    fun statusJson(): JSONObject {
        val st = settings()
        val p = phone
        return JSONObject()
            .put("strategy", st.concurrencyStrategy)
            .put("phone", p?.toJson() ?: JSONObject.NULL)
            .put("exec", slots.snapshot().put("auto", st.maxConcurrentExec == null)
                .put("autoValue", AutoLimits.execSlots(p ?: AutoLimits.FALLBACK, AutoLimits.current)))
            .put("turns", JSONObject().put("max", st.turnsLimit(p)).put("auto", st.maxConcurrentTurns == null)
                .put("autoValue", AutoLimits.turns(p ?: AutoLimits.FALLBACK, st.concurrencyStrategy, AutoLimits.current)))
            .put("guard", JSONObject().put("on", st.memoryGuard).put("levelMb", lastLevel ?: JSONObject.NULL)
                .put("floorMb", p?.floorMb ?: JSONObject.NULL)
                .put("freezeMb", st.guardFreezeMb).put("thawMb", st.guardThawMb).put("killMb", st.guardKillMb)
                .put("frozen", org.json.JSONArray(frozen.toList())).put("kills", kills))
    }

    init {
        instance = this
        MemoryGuard.agentNames = Backends.current.processNames
    }

    companion object {
        /** The service's (debug routes only). */
        @Volatile var instance: Concurrency? = null
        /** Every gate socket open in this process (a restarted service closes its predecessor's). */
        private val openGates = ConcurrentHashMap<String, Concurrency.GateServer>()

        /** What Claude is told (PostToolUse) and the page shows when the guard kills a command. */
        fun killNote(name: String, rssMb: Long) = "${BuildConfig.APP_NAME} (the app running this session) stopped `$name` ($rssMb MB) because the phone " +
            "was about to run out of memory while other sessions were working. Running it again later may work; " +
            "if it needs that much memory, consider making it use less."
        const val TAG = "carapace"
        /** With the guard on: a second command waits this long after the last grant (ExecSlots.settleMs). */
        const val ADMIT_SETTLE_MS = 3000L
        const val SIG_FREEZE = 61
        const val SIG_THAW = 62
        /** Linux's MSG_DONTWAIT (not in android.system.OsConstants). */
        const val MSG_DONTWAIT = 0x40
    }
}
