package io.github.gbkorr.carapace.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Decides when a turn may start. The session manager asks before every turn and releases the
 * permit when the turn ends. Kept behind this interface so later ideas
 * (sessions taking turns executing, pausing and paging out waiting sessions) can replace the
 * simple policy without touching the manager.
 */
interface TurnGate {
    /**
     * Suspends until [sessionId]'s turn may start. While it waits, [onWait] is called with the
     * reason ("slots" or "memory") and the turn's place in the queue (1 = next), again whenever
     * either changes. Cancelling the caller leaves the queue.
     */
    suspend fun acquire(sessionId: String, onWait: (reason: String, position: Int) -> Unit): Permit

    /** Turns holding a permit now. */
    fun running(): Int

    /** Turns waiting now. */
    fun waiting(): Int
}

interface Permit {
    /** Idempotent. */
    fun release()
}

/**
 * FIFO queue in front of [maxConcurrent] slots, plus a free-memory check: the head of the queue
 * waits while MemAvailable is under [minFreeMb] *and* another turn is running (with nothing
 * running, waiting wouldn't free anything, so it starts). Memory is polled every [pollMs] while
 * a turn waits on it.
 */
class SlotGate(
    private val maxConcurrent: () -> Int,
    private val minFreeMb: () -> Long,
    private val memAvailableMb: () -> Long?,
    private val pollMs: Long = 2000,
) : TurnGate {
    private class Waiter(val sessionId: String) {
        val granted = CompletableDeferred<Permit>()
        var reason: String = ""
        var position: Int = 0
    }

    private val lock = Any()
    private val queue = ArrayDeque<Waiter>()
    private var held = 0

    override fun running(): Int = synchronized(lock) { held }
    override fun waiting(): Int = synchronized(lock) { queue.size }

    override suspend fun acquire(sessionId: String, onWait: (String, Int) -> Unit): Permit {
        val w = Waiter(sessionId)
        synchronized(lock) { queue.addLast(w) }
        try {
            while (true) {
                pump()
                if (w.granted.isCompleted) return w.granted.await()
                val (reason, position) = synchronized(lock) {
                    val pos = queue.indexOf(w) + 1
                    val r = if (pos == 1 && held < maxConcurrent().coerceAtLeast(1)) "memory" else "slots"
                    r to pos
                }
                if (reason != w.reason || position != w.position) {
                    w.reason = reason; w.position = position
                    onWait(reason, position)
                }
                withTimeoutOrNull(pollMs) { w.granted.await() }?.let { return it }
            }
        } catch (e: CancellationException) {
            synchronized(lock) {
                queue.remove(w)
                if (w.granted.isCompleted) w.granted.getCompleted().release()
            }
            pump()
            throw e
        }
    }

    /** Grants permits to the head of the queue while slots and memory allow. */
    private fun pump() {
        synchronized(lock) {
            while (queue.isNotEmpty()) {
                if (held >= maxConcurrent().coerceAtLeast(1)) return
                if (held > 0) {
                    val avail = memAvailableMb()
                    if (avail != null && avail < minFreeMb()) return
                }
                val w = queue.removeFirst()
                held++
                w.granted.complete(SlotPermit())
            }
        }
    }

    private inner class SlotPermit : Permit {
        private var released = false
        override fun release() {
            synchronized(lock) {
                if (released) return
                released = true
                held--
            }
            pump()
        }
    }

    companion object {
        /** MemAvailable from /proc/meminfo, in MiB, or null if unreadable. */
        fun memAvailableMb(meminfo: File = File("/proc/meminfo")): Long? = try {
            meminfo.useLines { lines ->
                lines.firstOrNull { it.startsWith("MemAvailable:") }
                    ?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.div(1024)
            }
        } catch (e: Exception) { null }
    }
}
