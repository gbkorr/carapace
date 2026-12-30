package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.core.BackgroundJobs.Seen
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundJobsTest {
    @Test fun countedAfterTwoScansAboveTheLevel() {
        val b = BackgroundJobs()
        assertEquals(emptySet<String>(), b.update(0, mapOf("A" to Seen(false, 400), "B" to Seen(false, 20))))
        assertEquals(setOf("A"), b.update(1000, mapOf("A" to Seen(false, 400), "B" to Seen(false, 20))))
        // Between the levels: stays; under the lower one: gone.
        assertEquals(setOf("A"), b.update(2000, mapOf("A" to Seen(false, 70), "B" to Seen(false, 20))))
        assertEquals(emptySet<String>(), b.update(3000, mapOf("A" to Seen(false, 30), "B" to Seen(false, 20))))
    }

    @Test fun aForegroundCommandExitingIsNotCounted() {
        val b = BackgroundJobs()
        b.update(0, mapOf("A" to Seen(true, 500))) // its call is running: the call's memory
        b.update(1000, mapOf("A" to Seen(true, 500)))
        assertEquals(emptySet<String>(), b.update(2000, mapOf("A" to Seen(false, 500)))) // just released, still exiting
        assertEquals(emptySet<String>(), b.update(3000, mapOf("A" to Seen(false, 0))))
    }

    @Test fun aKnownBackgroundStartCountsAtOnceWithGrace() {
        val b = BackgroundJobs(graceMs = 5000)
        b.started("A", 0)
        assertEquals(setOf("A"), b.current())
        assertEquals(setOf("A"), b.update(1000, mapOf("A" to Seen(false, 5)))) // still starting
        assertEquals(emptySet<String>(), b.update(6000, mapOf("A" to Seen(false, 5)))) // light (a server, tail -f): no slot
        // Holding a slot for a call leaves the state as it was.
        b.started("B", 10_000)
        assertEquals(setOf("B"), b.update(20_000, mapOf("B" to Seen(true, 0))))
    }

    @Test fun goneWithTheSession() {
        val b = BackgroundJobs()
        b.started("A", 0)
        assertEquals(emptySet<String>(), b.update(100, emptyMap())) // its guest is gone
        b.started("B", 0)
        b.forget("B")
        assertEquals(emptySet<String>(), b.current())
    }

    /** The guard fix: any live process besides Claude Code keeps its idle Claude Code, by the tree or TracerPid. */
    @Test fun liveJobsBesidesClaudeCode() {
        var t = 0L
        val S = { pp: Int, name: String, tr: Int -> MemoryGuard.Status(pp, name, 5, tr) }
        var table = mapOf(100 to S(1, "libproot.so", 0), 101 to S(100, "claude", 100))
        var reads = 0
        val j = LiveJobs({ reads++; table }, clock = { t })
        assertEquals(emptyList<String>(), j.jobsFor("s", 100))
        assertEquals(emptyList<String>(), j.jobsFor("s", null)) // no guest
        // A small nohup'd server, reparented to init but traced by the session's proot: counts at once.
        table = table + (102 to S(1, "python3", 100))
        assertEquals(listOf("python3"), j.jobsFor("s", 100))
        // A zombie doesn't.
        table = table + (102 to MemoryGuard.Status(1, "python3", 0, 100, zombie = true))
        assertEquals(emptyList<String>(), j.jobsFor("s", 100))
        // A fresh scan's answer is used without reading the table again; a stale one reads it.
        j.update(mapOf("s" to listOf("node")))
        val before = reads
        assertEquals(listOf("node"), j.jobsFor("s", 100))
        assertEquals(before, reads)
        t += 1500
        assertEquals(emptyList<String>(), j.jobsFor("s", 100))
        assertEquals(before + 1, reads)
        // Its proot gone from the table: nothing to keep.
        table = emptyMap()
        assertEquals(emptyList<String>(), j.jobsFor("s", 100))
    }
}
