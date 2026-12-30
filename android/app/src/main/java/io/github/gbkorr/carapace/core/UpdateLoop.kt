package io.github.gbkorr.carapace.core

import kotlin.concurrent.thread

/** Something the update loop runs when it's due: Debian's updates, Claude Code's. */
interface Periodic {
    val name: String
    /** When it wants to run next (ms); 0: now. */
    val nextAt: Long
    /** One run, blocking; sets [nextAt]. */
    fun runOnce(): Any?
}

/**
 * The automatic updates: at server start every item is due, then each
 * when its [Periodic.nextAt] comes (daily, an hour after a failure). Items run one at a time in
 * list order, so when Debian and Claude Code both need an update, Debian's goes first.
 * [kick] runs one early (Claude Code right after a new Linux system).
 */
class UpdateLoop(private val items: List<Periodic>, private val clock: () -> Long = System::currentTimeMillis) {
    private val lock = Object()
    @Volatile private var stopped = false
    private val kicked = LinkedHashSet<String>()
    private var t: Thread? = null

    /** The items to run now, in order. */
    fun due(now: Long, kicked: Set<String>): List<Periodic> = items.filter { it.name in kicked || now >= it.nextAt }

    /** Runs what's due now, in order (one failing doesn't stop the next). */
    fun runDue(kickedNow: Set<String> = takeKicked()) {
        for (p in due(clock(), kickedNow)) {
            if (stopped) return
            try { p.runOnce() } catch (e: Exception) { }
        }
    }

    private fun takeKicked(): Set<String> = synchronized(lock) { kicked.toSet().also { kicked.clear() } }

    fun start() {
        t = thread(name = "carapace-updates", isDaemon = true) {
            while (!stopped) {
                runDue()
                synchronized(lock) {
                    while (!stopped && kicked.isEmpty() && clock() < (items.minOfOrNull { it.nextAt } ?: Long.MAX_VALUE))
                        lock.wait(minOf(60_000L, maxOf(1L, (items.minOf { it.nextAt }) - clock())))
                }
            }
        }
    }

    fun kick(name: String) = synchronized(lock) { kicked += name; lock.notifyAll() }
    fun stop() = synchronized(lock) { stopped = true; lock.notifyAll() }
}
