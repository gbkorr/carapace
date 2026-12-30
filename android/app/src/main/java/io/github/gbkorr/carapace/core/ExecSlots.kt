package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.BuildConfig
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Execution slots (`concurrencyStrategy: "exec"`): every
 * session's turn may run (its API calls cost little memory), but only [maxSlots] sessions run
 * *tools* at once. A Claude Code `PreToolUse` hook asks for a slot before each gated tool call
 * ([ExecGate]) and a `PostToolUse`/`PostToolUseFailure` hook gives it back; the session manager
 * releases whatever a session still holds when its turn ends or its process exits (a cancelled
 * tool fires no Post hook).
 *
 * A slot belongs to a session, not a tool call: a session that holds one runs its other tool
 * calls (parallel ones, sub-agents') at once, and gives the slot up when its last one ends. So no
 * session can take more than one slot, whatever it does. Sessions wait in one FIFO queue; a
 * session that gives up its slot and asks again goes to the back, so sessions alternate between
 * tool calls while the others think (the owner's "taking turns executing").
 *
 * **Fairness:** while other sessions wait, a session that has held its slot for [shareAfterMs]
 * doesn't add new calls to it (its sub-agents could otherwise keep it forever): they queue, and
 * the slot goes round when its running calls end.
 *
 * **Background commands** (the Bash tool's `run_in_background`, `nohup … &`, Monitor) outlive
 * their call. A session whose background processes hold memory is in [setBackground]'s set (the
 * caller watches the process trees) and counts as holding a slot; its own new calls go ahead at
 * once (one slot per session). Background holders take at most `max − 1` slots, so there is
 * always one for commands in the foreground: nobody waits forever behind a long-running server.
 */
class ExecSlots(
    private val maxSlots: () -> Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val shareAfterMs: Long = 60_000,
    /**
     * Whether memory allows another session to start running tools (the memory guard's level);
     * asked only while some session already holds a slot, like the turn gate's memory check.
     * [pump] re-asks.
     */
    private val canAdmit: () -> Boolean = { true },
    /**
     * With memory admission: how long after the last grant another session may be admitted, so
     * the level ([canAdmit]) already shows the last command's allocation (a numpy load is a burst
     * of ~250 MB/s; two at once outran the guard on the BLU). [pump] re-asks.
     */
    private val settleMs: () -> Long = { 0 },
) {
    class Ticket internal constructor(val session: String, val toolUseId: String) {
        internal val granted = CompletableFuture<Unit>()
        val isGranted: Boolean get() = granted.isDone && !granted.isCancelled
    }

    /** Called (outside the lock) when the holders or the queue change. */
    @Volatile var onChange: (() -> Unit)? = null

    private val lock = Any()
    /** session → its tool calls running now (non-empty while it holds a slot). */
    private val holders = LinkedHashMap<String, MutableSet<String>>()
    private val since = HashMap<String, Long>()
    private val queue = ArrayDeque<Ticket>()
    /** Sessions whose background processes hold a slot (see the class comment). */
    private var background: Set<String> = emptySet()
    private var lastGrant = Long.MIN_VALUE / 2

    /** Asks for a slot for [toolUseId] of [session]: granted now if possible, else queued. */
    fun request(session: String, toolUseId: String): Ticket {
        val t = Ticket(session, toolUseId)
        synchronized(lock) {
            val held = holders[session]
            val othersWait = queue.any { it.session != session }
            if (held != null && !(othersWait && clock() - (since[session] ?: clock()) >= shareAfterMs)) {
                held += toolUseId
                t.granted.complete(Unit)
                return t
            }
            if (held == null && session in background) {
                // Its background job already counts as its slot.
                holders[session] = linkedSetOf(toolUseId)
                since.putIfAbsent(session, clock())
                t.granted.complete(Unit)
                return t
            }
            queue.addLast(t)
            pumpLocked()
        }
        changed()
        return t
    }

    /**
     * Waits up to [timeoutMs] for [t]. True once granted; false on timeout (the ticket then leaves
     * the queue). [stillWanted] is asked about every [pollMs] (the hook's connection still open?);
     * false cancels.
     */
    fun await(t: Ticket, timeoutMs: Long, pollMs: Long = 500, stillWanted: () -> Boolean = { true }): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) { cancel(t); return t.isGranted }
            try {
                t.granted.get(minOf(left, pollMs), TimeUnit.MILLISECONDS)
                return true
            } catch (e: TimeoutException) {
                if (!stillWanted()) { cancel(t); return false }
            } catch (e: java.util.concurrent.CancellationException) {
                return false
            } catch (e: ExecutionException) {
                return false
            }
        }
    }

    /** Leaves the queue (no-op if granted: release it instead). */
    fun cancel(t: Ticket) {
        val removed = synchronized(lock) {
            if (t.granted.isDone) return
            t.granted.cancel(false)
            queue.remove(t).also { pumpLocked() }
        }
        if (removed) changed()
    }

    /** [toolUseId] of [session] ended; the session's slot is freed with its last tool call. */
    fun release(session: String, toolUseId: String) {
        synchronized(lock) {
            val held = holders[session] ?: return
            held.remove(toolUseId)
            if (held.isNotEmpty()) return
            holders.remove(session); since.remove(session)
            pumpLocked()
        }
        changed()
    }

    /** Everything [session] holds or waits for (its turn ended, its process exited). */
    fun releaseSession(session: String) {
        synchronized(lock) {
            val had = holders.remove(session) != null
            since.remove(session)
            val mine = queue.filter { it.session == session }
            mine.forEach { it.granted.cancel(false) }
            queue.removeAll(mine)
            if (!had && mine.isEmpty()) return
            pumpLocked()
        }
        changed()
    }

    fun holds(session: String): Boolean = synchronized(lock) { session in holders }

    /**
     * The sessions whose background processes hold memory now (the caller's process scan). A
     * session leaving the set frees its slot, unless it holds one for a call.
     */
    fun setBackground(sessions: Set<String>) {
        val changed = synchronized(lock) {
            if (sessions == background) return
            background = sessions.toSet()
            pumpLocked()
            true
        }
        if (changed) changed()
    }

    fun background(): Set<String> = synchronized(lock) { background }

    /** Slots in use now: sessions running calls, plus background holders (at most max − 1 of them). */
    fun used(): Int = synchronized(lock) { usedLocked() }

    private fun usedLocked(): Int {
        val bg = background.count { it !in holders }
        return holders.size + minOf(bg, (maxSlots().coerceAtLeast(1) - 1))
    }

    /** 1-based place of [session]'s first waiting ticket, or 0. */
    fun position(session: String): Int = synchronized(lock) {
        val sessions = queue.map { it.session }.distinct()
        sessions.indexOf(session) + 1
    }

    fun holders(): List<String> = synchronized(lock) { holders.keys.toList() }
    fun waiting(): List<String> = synchronized(lock) { queue.map { it.session }.distinct() }
    /** How long [session] has held its slot (ms), or null. */
    fun heldFor(session: String): Long? = synchronized(lock) { since[session]?.let { clock() - it } }

    fun snapshot(): JSONObject = synchronized(lock) {
        JSONObject().put("max", maxSlots()).put("used", usedLocked()).put("memoryOk", canAdmit()).put("holders", org.json.JSONArray(holders.keys.toList()))
            .put("waiting", org.json.JSONArray(queue.map { it.session }.distinct()))
            .put("background", org.json.JSONArray(background.filter { it !in holders }))
    }

    /** Grants waiting sessions what the limit and memory allow now (the guard calls it as memory changes). */
    fun pump() {
        val before = synchronized(lock) { queue.size.also { pumpLocked() } != queue.size }
        if (before) changed()
    }

    private fun pumpLocked() {
        while (queue.isNotEmpty()) {
            val head = queue.first()
            // A session that already holds a slot (a call running, or its background job) gets
            // its queued calls back without taking another.
            val own = head.session in holders || head.session in background
            if (!own) {
                if (usedLocked() >= maxSlots().coerceAtLeast(1)) return
                // Memory holds back a second command, never the first in the foreground (a long
                // background job under low memory mustn't block everyone; the guard covers it).
                if (holders.isNotEmpty() && (clock() - lastGrant < settleMs() || !canAdmit())) return
                lastGrant = clock()
            } else if (head.session in holders && queue.any { it.session != head.session } && holders.size >= maxSlots().coerceAtLeast(1)) {
                // (Queued by the fairness rule: wait until its running calls end.)
                return
            }
            queue.removeFirst()
            val ids = holders.getOrPut(head.session) { LinkedHashSet() }
            since.putIfAbsent(head.session, clock())
            ids += head.toolUseId
            head.granted.complete(Unit)
            // The same session's other waiting calls go with it.
            val more = queue.filter { it.session == head.session }
            queue.removeAll(more)
            more.forEach { ids += it.toolUseId; it.granted.complete(Unit) }
        }
    }

    private fun changed() { try { onChange?.invoke() } catch (_: Exception) {} }
}

/**
 * The protocol between the hooks and [ExecSlots]: HTTP/1.0-ish requests from `curl
 * --abstract-unix-socket carapace-gate` in the session (proot's `--ratbox-abstract` makes the name
 * the session's own: [socketName]). `POST /pre` (PreToolUse's input JSON as the body) waits for
 * a slot; `POST /post` releases. The answer's body is the hook's output: `{}` to go on, or a
 * PreToolUse `deny` after [maxWaitMs].
 */
class ExecGate(
    val slots: ExecSlots,
    private val maxWaitMs: Long = 55 * 60_000L,
    /** A session's wait/grant, for its event stream: (session, "waiting"/"running", position). */
    private val notify: (String, String, Int) -> Unit = { _, _, _ -> },
    /** A note for Claude about the tool call that just ended (e.g. the guard killed it), taken once. */
    private val noteFor: (String) -> String? = { null },
    /**
     * A call that leaves processes running ended ([isBackground]): the session's background job
     * holds its slot from now until the caller's process scan sees it end or shrink.
     */
    private val backgroundStarted: (String) -> Unit = {},
) {
    /** Calls (tool_use_id) that start background processes, between their /pre and /post. */
    private val backgroundCalls = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** [session]'s Claude Code is gone: its calls' Post hooks won't come. */
    fun forget(session: String) { backgroundCalls.values.removeIf { it == session } }

    /** One connection: the request, already read; [peerClosed] tells whether the hook gave up. */
    fun handle(session: String, path: String, body: String, peerClosed: () -> Boolean): String {
        val input = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        val id = input.optString("tool_use_id").ifEmpty { "anon-" + System.nanoTime() }
        return when (path.substringBefore('?')) {
            "/pre" -> {
                if (isBackground(input)) backgroundCalls[id] = session
                val t = slots.request(session, id)
                // Events only when it had to wait: "waiting" (and position updates), then "running".
                if (!t.isGranted) {
                    notify(session, "waiting", slots.position(session))
                    val ok = slots.await(t, maxWaitMs, stillWanted = { !peerClosed() })
                    if (!ok) {
                        backgroundCalls.remove(id)
                        // Never "{}" here: if the hook is still there, it must not run the tool.
                        return if (peerClosed()) deny("cancelled") else deny("The phone is busy running other sessions' commands " +
                            "(waited ${maxWaitMs / 60_000} min for a turn to execute). Try the command again later.")
                    }
                    notify(session, "running", 0)
                }
                "{}"
            }
            "/post" -> {
                if (backgroundCalls.remove(id) != null) backgroundStarted(session)
                slots.release(session, id)
                val note = noteFor(session) ?: return "{}"
                JSONObject().put("hookSpecificOutput", JSONObject()
                    .put("hookEventName", input.optString("hook_event_name").ifEmpty { "PostToolUse" })
                    .put("additionalContext", note)).toString()
            }
            else -> "{}"
        }
    }

    private fun deny(reason: String) = JSONObject().put("hookSpecificOutput", JSONObject()
        .put("hookEventName", "PreToolUse").put("permissionDecision", "deny")
        .put("permissionDecisionReason", reason)).toString()

    companion object {
        /** The abstract socket name the guest uses (`@carapace-gate`), as --ratbox-abstract=s-<id> rewrites it. */
        fun socketName(sessionId: String) = "ratbox.s-$sessionId:$GUEST_NAME"
        const val GUEST_NAME = "carapace-gate"

        /**
         * Tools that start processes: the ones that hold memory beyond Claude Code's own. Claude
         * Code 2.1.358 has two: Bash and Monitor (a command whose output lines come back as
         * notifications; it runs in the background). Sub-agents' calls fire the same hooks.
         */
        const val MATCHER = "Bash|Monitor"

        /** Whether the call leaves its processes running after it ends (Bash's run_in_background, Monitor). */
        fun isBackground(input: JSONObject): Boolean = input.optString("tool_name") == "Monitor" ||
            input.optJSONObject("tool_input")?.optBoolean("run_in_background", false) == true

        private fun hook(path: String, timeoutS: Int, onFail: String) =
            "curl -sS --max-time $timeoutS --abstract-unix-socket $GUEST_NAME -H 'Content-Type: application/json' " +
                "--data-binary @- http://gate$path || $onFail"

        /**
         * The hooks for `--settings` (flag settings: a session's own settings files can't remove
         * them; `disableAllHooks: false` there outranks a session-written `true`). The PreToolUse
         * hook waits up to an hour (its timeout blocks the tool, so a wedged gate can't be skipped);
         * if the gate can't be reached at all, the tool is blocked (exit 2).
         */
        fun settings(): JSONObject {
            val pre = hook("/pre", 3600, "{ echo '${BuildConfig.APP_NAME}: the execution gate did not answer' >&2; exit 2; }")
            val post = hook("/post", 20, "true")
            fun entry(cmd: String, timeout: Int) = org.json.JSONArray().put(JSONObject().put("matcher", MATCHER)
                .put("hooks", org.json.JSONArray().put(JSONObject().put("type", "command").put("command", cmd).put("timeout", timeout))))
            return JSONObject().put("disableAllHooks", false).put("hooks", JSONObject()
                .put("PreToolUse", entry(pre, 3660))
                .put("PostToolUse", entry(post, 30))
                .put("PostToolUseFailure", entry(post, 30)))
        }
    }
}
