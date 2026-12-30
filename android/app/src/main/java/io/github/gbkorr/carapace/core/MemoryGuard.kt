package io.github.gbkorr.carapace.core

import java.io.File

/**
 * The memory guard's policy (setting `memoryGuard`). Android's
 * lmkd only knows the app's own process, not the sessions' processes under it: when it kills,
 * it kills the app (server, every session) or, first, the phone's other apps. On the BLU it
 * killed Carapace at adj 200 ("device is not responding": a PSI stall during an allocation burst)
 * with ~1.8–2.3 GB in sessions. So Carapace acts first, from /proc/meminfo:
 *
 * - **lmkd's free-swap figure** is `min(SwapFree, MemFree + Inactive(file))` (AOSP lmkd with
 *   `swap_compression_ratio` 1); its kills start when that is under `swap_free_low_percentage`
 *   of SwapTotal (BLU: 15 %, 376 MiB) with the low watermark breached. [level] is how far above
 *   that floor it is.
 * - Under [Settings.guardFreezeMb]: freeze the active session whose memory grew most in the last
 *   few seconds (the allocator), never the last active one (someone must finish to free memory).
 *   A frozen session's pages aren't touched, so the kernel can move them to zram.
 * - Under [Settings.guardKillMb]: kill the largest process any session started (not Claude Code
 *   itself); Claude sees the command killed, which beats lmkd taking the whole app.
 * - Over [Settings.guardThawMb] for [thawAfterMs], or when no unfrozen session is active any more:
 *   thaw the session frozen longest (one at a time, [thawGapMs] apart). Sessions not in a turn
 *   are thawed at once (an interrupt, a warm exit or a delete needs Claude Code to run).
 */
class MemoryGuard(
    /** lmkd's floor in MiB (SwapTotal × ro.lmk.swap_free_low_percentage / 100). */
    private val floorMb: (Mem) -> Long,
    private val thawAfterMs: Long = 3000,
    private val thawGapMs: Long = 5000,
    private val freezeGapMs: Long = 250,
    /** Growth (MiB per [growthWindowMs]) that marks a session as allocating now. */
    private val growingMb: Long = 50,
    private val killGapMs: Long = 3000,
    private val growthWindowMs: Long = 3000,
) {
    data class Mem(val freeMb: Long, val inactiveFileMb: Long, val swapFreeMb: Long, val swapTotalMb: Long, val availMb: Long) {
        /** lmkd's free swap: min(SwapFree, MemFree + Inactive(file)); without swap the latter. */
        val lmkSwapMb: Long get() = if (swapTotalMb > 0) minOf(swapFreeMb, freeMb + inactiveFileMb) else freeMb + inactiveFileMb
    }

    data class Proc(val pid: Int, val name: String, val rssMb: Long, val claude: Boolean, val zombie: Boolean = false)

    /** What the scan needs from /proc/<pid>/status. */
    data class Status(val ppid: Int, val name: String, val rssMb: Long, val tracer: Int, val zombie: Boolean = false)

    /**
     * A session with a live guest. [active]: doing work that holds memory (running a turn; with
     * execution slots, holding a slot; or a background job). [inTurn]: its turn is running.
     * [background]: processes it left running hold memory (a background command). Neither in a
     * turn nor with a background job, it's thawed at once.
     */
    data class Guest(val session: String, val procs: List<Proc>, val frozen: Boolean, val active: Boolean, val inTurn: Boolean,
                     val background: Boolean = false) {
        /** Something it runs still needs the memory it holds: it may stay frozen. */
        val holding: Boolean get() = inTurn || background
        val rssMb: Long get() = procs.sumOf { it.rssMb }
    }

    sealed class Action {
        data class Freeze(val session: String, val reason: String) : Action()
        data class Thaw(val session: String, val reason: String) : Action()
        data class Kill(val session: String, val pid: Int, val name: String, val rssMb: Long, val reason: String) : Action()
    }

    private val history = HashMap<String, ArrayDeque<Pair<Long, Long>>>()
    private val frozenSince = LinkedHashMap<String, Long>()
    private var lastFreeze = Long.MIN_VALUE / 2
    private var lastThaw = Long.MIN_VALUE / 2
    private var lastKill = Long.MIN_VALUE / 2
    private var aboveSince: Long? = null

    fun level(mem: Mem): Long = mem.lmkSwapMb - floorMb(mem)

    /** One tick: what to do now. The caller applies the actions and reports frozen state back next tick. */
    fun decide(now: Long, mem: Mem, guests: List<Guest>, freezeMb: Long, thawMb: Long, killMb: Long): List<Action> {
        val out = ArrayList<Action>()
        val live = guests.map { it.session }.toSet()
        history.keys.retainAll(live)
        frozenSince.keys.retainAll(guests.filter { it.frozen }.map { it.session }.toSet())
        guests.filter { it.frozen }.forEach { frozenSince.putIfAbsent(it.session, now) }
        for (g in guests) {
            val h = history.getOrPut(g.session) { ArrayDeque() }
            h.addLast(now to g.rssMb)
            while (h.size > 1 && now - h.first().first > growthWindowMs) h.removeFirst()
        }
        val level = level(mem)
        aboveSince = if (level > thawMb) (aboveSince ?: now) else null

        // Not in a turn and nothing in the background: nothing to hold it for.
        for (g in guests) if (g.frozen && !g.holding) out += Action.Thaw(g.session, "turn ended")
        val thawed = out.map { (it as Action.Thaw).session }.toSet()

        if (level < killMb && now - lastKill >= killGapMs) {
            // The largest process of a session still running (a frozen one isn't growing, and its
            // pages can go to zram), else of any.
            fun largest(gs: List<Guest>) = gs.flatMap { g -> g.procs.filter { !it.claude }.map { g to it } }.maxByOrNull { it.second.rssMb }
            val victim = largest(guests.filter { !it.frozen }) ?: largest(guests)
            if (victim != null && victim.second.rssMb > 0) {
                lastKill = now
                out += Action.Kill(victim.first.session, victim.second.pid, victim.second.name, victim.second.rssMb,
                    "memory ${level} MiB above lmkd's floor")
                return out
            }
        }
        val unfrozenActive = guests.filter { !it.frozen && it.active && it.session !in thawed }
        if (level < freezeMb && now - lastFreeze >= freezeGapMs && unfrozenActive.size >= 2) {
            // Several allocating at once (a burst): freeze all of them but the one furthest along
            // (the largest), so one keeps going; else the fastest-growing one.
            val growing = unfrozenActive.filter { growth(it.session) >= growingMb }
            val keep = (if (growing.size >= 2) growing else unfrozenActive).maxByOrNull { it.rssMb }!!
            val victims = if (growing.size >= 2) growing - keep
                else listOf(unfrozenActive.filter { it !== keep }.maxWithOrNull(compareBy<Guest>({ growth(it.session) }, { it.rssMb }))!!)
            lastFreeze = now
            for (v in victims) {
                frozenSince[v.session] = now
                out += Action.Freeze(v.session, "memory ${level} MiB above lmkd's floor; grew ${growth(v.session)} MiB")
            }
            return out
        }
        val waiting = guests.filter { it.frozen && it.holding }.sortedBy { frozenSince[it.session] ?: now }
        if (waiting.isNotEmpty() && now - lastThaw >= thawGapMs) {
            val stuck = unfrozenActive.isEmpty()
            val recovered = aboveSince?.let { now - it >= thawAfterMs } == true
            if (stuck || recovered) {
                lastThaw = now
                out += Action.Thaw(waiting.first().session, if (stuck) "no other session is working" else "memory recovered ($level MiB above the floor)")
            }
        }
        return out
    }

    private fun growth(session: String): Long {
        val h = history[session] ?: return 0
        return if (h.size < 2) 0 else h.last().second - h.first().second
    }

    companion object {
        /**
         * The agent's own process names (Claude Code: `claude`; set from the backend's
         * `processNames` at startup, Concurrency.kt).
         */
        @Volatile var agentNames: Set<String> = setOf("claude")

        /** The agent itself ([agentNames]) and proot (`libproot.so`, its loader): what a session is without anything the agent ran. */
        fun isClaude(name: String) = name in agentNames || name.startsWith("libproot")

        /**
         * A session's processes that Claude Code ending would take with it (proot's --kill-on-exit)
         * and that aren't Claude Code's own: anything Claude started and left running (a
         * `nohup … &` server, a dev server, a browser, a `sleep`), however small. Not zombies
         * (exited, waiting to be reaped). An idle Claude Code 2.1.358 has no children of its own
         * (no MCP servers are configured; the exec gate hooks' `curl` runs only within a tool call,
         * i.e. during a turn or a background sub-agent, which keep Claude Code anyway).
         */
        fun jobs(procs: List<Proc>): List<Proc> = procs.filter { !it.claude && !it.zombie }

        /** The [Proc]s of [pids] in a process table. */
        fun procsOf(table: Map<Int, Status>, pids: List<Int>): List<Proc> =
            pids.mapNotNull { pid -> table[pid]?.let { Proc(pid, it.name, it.rssMb, claude = isClaude(it.name), zombie = it.zombie) } }

        /** /proc/meminfo's fields for [Mem]; null if unreadable. */
        fun readMem(text: String): Mem? {
            val kb = HashMap<String, Long>()
            text.lineSequence().forEach { line ->
                val i = line.indexOf(':')
                if (i > 0) line.substring(i + 1).trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()?.let { kb[line.substring(0, i)] = it }
            }
            fun mb(k: String) = kb[k]?.div(1024)
            return Mem(mb("MemFree") ?: return null, mb("Inactive(file)") ?: return null, mb("SwapFree") ?: 0,
                mb("SwapTotal") ?: 0, mb("MemAvailable") ?: 0)
        }

        fun readMem(file: File = File("/proc/meminfo")): Mem? = try { readMem(file.readText()) } catch (e: Exception) { null }

        /** /proc/<pid>/status's text → [Status]; null without PPid. */
        fun parseStatus(text: String): Status? {
            var ppid: Int? = null; var name = ""; var rss = 0L; var tracer = 0; var zombie = false
            text.lineSequence().forEach { l ->
                when {
                    l.startsWith("Name:") -> name = l.substring(5).trim()
                    l.startsWith("State:") -> zombie = l.substring(6).trim().let { it.startsWith("Z") || it.startsWith("X") }
                    l.startsWith("PPid:") -> ppid = l.substring(5).trim().toIntOrNull()
                    l.startsWith("TracerPid:") -> tracer = l.substring(10).trim().toIntOrNull() ?: 0
                    l.startsWith("VmRSS:") -> rss = l.substring(6).trim().split(Regex("\\s+"))[0].toLongOrNull()?.div(1024) ?: 0
                }
            }
            return ppid?.let { Status(it, name, rss, tracer, zombie) }
        }

        /**
         * Each session's processes: the descendants of its proot ([roots]) and every process its
         * proot traces. Proot traces the whole guest, while the parent links break when a guest
         * process detaches (`nohup … &`, `setsid`: the orphan is reparented to init, outside the tree).
         */
        fun members(table: Map<Int, Status>, roots: Collection<Int>): Map<Int, List<Int>> {
            val tree = descendants(table.mapValues { it.value.ppid }, roots)
            val traced = table.entries.filter { it.value.tracer != 0 }.groupBy({ it.value.tracer }, { it.key })
            return roots.associateWith { root -> (tree[root].orEmpty() + traced[root].orEmpty()).distinct().filter { it != root } }
        }

        /** The descendants of each root pid in a (pid → ppid) table. */
        fun descendants(ppids: Map<Int, Int>, roots: Collection<Int>): Map<Int, List<Int>> {
            val children = HashMap<Int, MutableList<Int>>()
            ppids.forEach { (pid, pp) -> children.getOrPut(pp) { ArrayList() } += pid }
            return roots.associateWith { root ->
                val out = ArrayList<Int>(); val stack = ArrayDeque(listOf(root))
                while (stack.isNotEmpty()) { val p = stack.removeLast(); children[p]?.forEach { out += it; stack += it } }
                out
            }
        }
    }
}
