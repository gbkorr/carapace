package io.github.gbkorr.carapace.core

/**
 * Which sessions have a background job holding memory, for [ExecSlots.setBackground] and the
 * memory guard. Commands that outlive their tool call (the Bash tool's `run_in_background`, a
 * command Claude Code moves to the background at its timeout, `nohup … &`, `setsid`, Monitor)
 * keep running after the PostToolUse hook gave the slot back. The app sees every process a session
 * runs (same uid), so it accounts for them by memory, from its process scan (every second or so):
 *
 * - A session that holds no slot and whose processes other than Claude Code use at least [inMb]
 *   in two scans in a row has a background job ([ExecSlots] counts it as holding a slot). Two
 *   scans, so a foreground command still exiting just after its slot went back isn't counted.
 * - A call known to start one (`run_in_background`, Monitor: [started]) counts at once, for
 *   [graceMs] at least (its processes may take a moment to grow), then like the others.
 * - It stops counting when they use less than [outMb] (a dev server or a `tail -f` costs little:
 *   it doesn't hold a slot) or the session's Claude Code is gone ([forget]; proot's
 *   --kill-on-exit ends the guest with it, so a background job lives at most until the session's
 *   warm Claude Code exits).
 *
 * While a session holds a slot for a call, its state stays as it was (its memory is the call's).
 */
class BackgroundJobs(
    private val inMb: Long = IN_MB,
    private val outMb: Long = OUT_MB,
    private val graceMs: Long = 5000,
) {
    private val marked = HashMap<String, Long>()
    private val streak = HashMap<String, Int>()
    private val current = LinkedHashSet<String>()

    /** What a scan saw of one session: whether it holds a slot for a call, and its processes' RSS without Claude Code. */
    data class Seen(val holdsSlot: Boolean, val mb: Long)

    @Synchronized fun started(session: String, now: Long) {
        marked[session] = now
        current += session
    }

    @Synchronized fun forget(session: String) {
        marked.remove(session); streak.remove(session); current.remove(session)
    }

    /** One scan of every session with a live guest; returns the sessions with a background job. */
    @Synchronized fun update(now: Long, seen: Map<String, Seen>): Set<String> {
        (current.toList() + marked.keys + streak.keys).filter { it !in seen }.forEach { forget(it) }
        for ((s, v) in seen) {
            if (v.holdsSlot) continue
            val m = marked[s]
            if (m != null && now - m < graceMs) continue
            marked.remove(s)
            when {
                v.mb >= inMb -> {
                    val n = (streak[s] ?: 0) + 1
                    streak[s] = n
                    if (n >= 2) current += s
                }
                v.mb < outMb -> { streak.remove(s); current.remove(s) }
                else -> if (s !in current) streak.remove(s)
            }
        }
        return current.toSet()
    }

    @Synchronized fun current(): Set<String> = current.toSet()

    companion object {
        const val IN_MB = 100L
        const val OUT_MB = 50L
    }
}

/**
 * Which sessions have live processes besides Claude Code:
 * ending a session's idle Claude Code ends its whole guest (proot's --kill-on-exit), so neither
 * the warm timer nor the guard's recycling may end it while anything Claude started still runs
 * ([MemoryGuard.jobs]: a `nohup … &` server, a dev server, a `sleep`), whatever its size and
 * however new; [BackgroundJobs]' 100 MB and two scans decide only whether it holds a slot. The
 * guard's scan reports what it saw ([update]); between scans (the warm timer, the guard off),
 * [jobsFor] reads the process table itself when the last scan is older than [freshMs].
 */
class LiveJobs(
    private val readTable: () -> Map<Int, MemoryGuard.Status>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val freshMs: Long = 1000,
) {
    @Volatile private var last: Map<String, List<String>> = emptyMap()
    @Volatile private var lastAt = Long.MIN_VALUE / 2

    /** A scan's result: session → names of its jobs (sessions without any left out). */
    fun update(jobs: Map<String, List<String>>) {
        last = jobs
        lastAt = clock()
    }

    /** The names of [session]'s live processes besides Claude Code; [root] its proot's pid (null: no guest). */
    fun jobsFor(session: String, root: Int?): List<String> {
        root ?: return emptyList()
        if (clock() - lastAt < freshMs) return last[session] ?: emptyList()
        val table = readTable()
        if (root !in table) return emptyList()
        return MemoryGuard.jobs(MemoryGuard.procsOf(table, MemoryGuard.members(table, listOf(root))[root].orEmpty())).map { it.name }
    }
}
