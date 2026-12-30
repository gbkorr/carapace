package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.core.MemoryGuard.Action
import io.github.gbkorr.carapace.core.MemoryGuard.Guest
import io.github.gbkorr.carapace.core.MemoryGuard.Mem
import io.github.gbkorr.carapace.core.MemoryGuard.Proc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGuardTest {
    /** Floor 376 (15 % of 2508, the BLU); lmkSwap = free + inactive file here. */
    private fun mem(levelAboveFloor: Long) = Mem(freeMb = 376 + levelAboveFloor, inactiveFileMb = 0, swapFreeMb = 2000, swapTotalMb = 2508, availMb = 1000)
    private fun guard() = MemoryGuard(floorMb = { it.swapTotalMb * 15 / 100 })
    private fun g(s: String, rss: Long, frozen: Boolean = false, active: Boolean = true, inTurn: Boolean = true) =
        Guest(s, listOf(Proc(1, "claude", 150, claude = true), Proc(s.hashCode(), "python3", rss, claude = false)), frozen, active, inTurn)

    private fun MemoryGuard.tick(t: Long, level: Long, vararg gs: Guest) = decide(t, mem(level), gs.toList(), 350, 800, 100)

    @Test fun lmkSwapIsTheSmallerFigure() {
        assertEquals(300, Mem(100, 200, 1000, 2508, 0).lmkSwapMb)
        assertEquals(50, Mem(100, 200, 50, 2508, 0).lmkSwapMb)
        assertEquals(300, Mem(100, 200, 0, 0, 0).lmkSwapMb) // no swap
        val m = MemoryGuard.readMem("MemTotal: 3735804 kB\nMemFree: 283320 kB\nMemAvailable: 1930236 kB\nInactive(file): 622500 kB\nSwapTotal: 2567764 kB\nSwapFree: 1442900 kB\n")!!
        assertEquals(Mem(276, 607, 1409, 2507, 1884), m)
    }

    @Test fun nothingWhilePlenty() {
        val gd = guard()
        assertTrue(gd.tick(0, 2000, g("A", 100), g("B", 100)).isEmpty())
    }

    @Test fun freezesTheGrowerNotTheLastActive() {
        val gd = guard()
        gd.tick(0, 1000, g("A", 400), g("B", 10))
        val acts = gd.tick(1000, 300, g("A", 400), g("B", 300))
        assertEquals(listOf("B"), acts.filterIsInstance<Action.Freeze>().map { it.session })
        // Alone: never frozen (nobody else would free anything).
        val gd2 = guard()
        assertTrue(gd2.tick(0, 300, g("A", 400)).none { it is Action.Freeze })
    }

    @Test fun burstFreezesAllGrowersButTheLargest() {
        val gd = guard()
        gd.tick(0, 1500, g("A", 10), g("B", 10), g("C", 10), g("D", 10))
        val acts = gd.tick(500, 200, g("A", 300), g("B", 200), g("C", 150), g("D", 10))
        assertEquals(setOf("B", "C"), acts.filterIsInstance<Action.Freeze>().map { it.session }.toSet())
    }

    @Test fun killsTheLargestUnfrozenProcessLast() {
        val gd = guard()
        val acts = gd.tick(0, 50, g("A", 900, frozen = true), g("B", 500), g("C", 300))
        val k = acts.single() as Action.Kill
        assertEquals("B", k.session); assertEquals("python3", k.name)
        // Not again at once (the kill takes a moment to free memory).
        assertTrue(gd.tick(500, 50, g("A", 900, frozen = true), g("C", 300)).none { it is Action.Kill })
        // Only frozen ones left: one of them.
        val gd2 = guard()
        assertEquals("A", (gd2.tick(0, 50, g("A", 900, frozen = true)).single() as Action.Kill).session)
        // Claude Code itself is never the victim.
        val gd3 = guard()
        val only = Guest("Z", listOf(Proc(9, "claude", 600, claude = true)), false, true, true)
        assertTrue(gd3.tick(0, 50, only).isEmpty())
    }

    @Test fun thawsOldestWhenRecoveredOrStuck() {
        val gd = guard()
        // Recovered: level above thaw for 3 s.
        gd.tick(0, 900, g("A", 100, frozen = true), g("B", 100, frozen = true), g("C", 100))
        assertTrue(gd.tick(2000, 900, g("A", 100, frozen = true), g("B", 100, frozen = true), g("C", 100)).isEmpty())
        val t1 = gd.tick(3100, 900, g("A", 100, frozen = true), g("B", 100, frozen = true), g("C", 100))
        assertEquals(listOf("A"), t1.filterIsInstance<Action.Thaw>().map { it.session })
        // One at a time: the next only after the gap.
        assertTrue(gd.tick(4000, 900, g("A", 100), g("B", 100, frozen = true), g("C", 100)).isEmpty())
        // Stuck: nobody else active → thaw even at low memory (after the gap).
        val t2 = gd.tick(8200, 400, g("A", 100, active = false, inTurn = false), g("B", 100, frozen = true), g("C", 100, active = false))
        assertEquals(listOf("B"), t2.filterIsInstance<Action.Thaw>().map { it.session })
    }

    @Test fun frozenOutsideATurnIsThawedAtOnce() {
        val gd = guard()
        val acts = gd.tick(0, 100, g("A", 300, frozen = true, inTurn = false, active = false), g("B", 300), g("C", 200))
        assertTrue(acts.contains(Action.Thaw("A", "turn ended")))
    }

    @Test fun aBackgroundJobMayStayFrozenOutsideATurn() {
        val gd = guard()
        val bg = Guest("A", listOf(Proc(5, "python3", 400, claude = false)), frozen = true, active = true, inTurn = false, background = true)
        assertTrue(gd.tick(0, 100, bg, g("B", 300), g("C", 200)).none { it is Action.Thaw })
        // Its job ended (no longer background): thawed at once.
        assertTrue(gd.tick(100, 100, bg.copy(background = false, active = false), g("B", 300), g("C", 200)).contains(Action.Thaw("A", "turn ended")))
        // A growing background job is frozen like a turn's command (not the last active one).
        val gd2 = guard()
        val job = { rss: Long -> Guest("J", listOf(Proc(6, "python3", rss, claude = false)), false, active = true, inTurn = false, background = true) }
        gd2.tick(0, 1000, job(100), g("B", 400))
        assertEquals(listOf("J"), gd2.tick(1000, 300, job(400), g("B", 400)).filterIsInstance<Action.Freeze>().map { it.session })
    }

    @Test fun procHelpers() {
        val st = "Name:\tpython3\nUmask:\t0022\nState:\tS (sleeping)\nTgid:\t7\nPid:\t7\nPPid:\t5\nVmRSS:\t  409600 kB\n"
        assertEquals(MemoryGuard.Status(5, "python3", 400L, 0), MemoryGuard.parseStatus(st))
        assertEquals(812, MemoryGuard.parseStatus(st + "TracerPid:\t812\n")!!.tracer)
        // A detached process (nohup … &: reparented to init) still belongs to the proot tracing it.
        val S = { pp: Int, tr: Int -> MemoryGuard.Status(pp, "x", 1, tr) }
        val table = mapOf(100 to S(1, 0), 101 to S(100, 100), 102 to S(101, 100), 103 to S(1, 100), 200 to S(1, 0), 201 to S(200, 200), 300 to S(1, 0))
        val m = MemoryGuard.members(table, listOf(100, 200))
        assertEquals(setOf(101, 102, 103), m[100]!!.toSet())
        assertEquals(listOf(201), m[200])
        val d = MemoryGuard.descendants(mapOf(2 to 1, 3 to 2, 4 to 3, 5 to 1, 9 to 8), listOf(2, 8))
        assertEquals(setOf(3, 4), d[2]!!.toSet())
        assertEquals(listOf(9), d[8])
    }

    @Test fun jobsBesidesClaudeCode() {
        // Guard fix: any live process besides Claude Code and proot keeps
        // an idle Claude Code alive, however small; zombies don't.
        val st = "Name:\tpython3\nState:\tZ (zombie)\nPPid:\t5\n"
        assertTrue(MemoryGuard.parseStatus(st)!!.zombie)
        assertFalse(MemoryGuard.parseStatus(st.replace("Z (zombie)", "S (sleeping)"))!!.zombie)
        assertTrue(MemoryGuard.isClaude("claude") && MemoryGuard.isClaude("libproot.so") && MemoryGuard.isClaude("libproot-loader.so"))
        assertFalse(MemoryGuard.isClaude("python3"))
        val claude = Proc(10, "claude", 120, claude = true)
        val proot = Proc(9, "libproot.so", 8, claude = true)
        assertEquals(emptyList<Proc>(), MemoryGuard.jobs(listOf(proot, claude)))
        val server = Proc(11, "python3", 18, claude = false)
        assertEquals(listOf(server), MemoryGuard.jobs(listOf(proot, claude, server)))
        assertEquals(emptyList<Proc>(), MemoryGuard.jobs(listOf(proot, claude, Proc(12, "sh", 0, claude = false, zombie = true))))
    }
}
