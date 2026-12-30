package io.github.gbkorr.carapace.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class TurnGateTest {
    @Test fun slotsQueueFifo() = runBlocking {
        val gate = SlotGate({ 1 }, { 0 }, { null }, pollMs = 20)
        val waits = CopyOnWriteArrayList<String>()
        val p1 = gate.acquire("a") { r, pos -> waits += "a:$r:$pos" }
        val b = async { gate.acquire("b") { r, pos -> waits += "b:$r:$pos" } }
        val c = async { delay(30); gate.acquire("c") { r, pos -> waits += "c:$r:$pos" } }
        delay(100)
        assertFalse(b.isCompleted); assertFalse(c.isCompleted)
        assertEquals(1, gate.running()); assertEquals(2, gate.waiting())
        p1.release(); p1.release() // idempotent
        val p2 = withTimeout(1000) { b.await() }
        delay(50)
        assertFalse(c.isCompleted)
        p2.release()
        withTimeout(1000) { c.await() }.release()
        assertEquals(listOf("b:slots:1", "c:slots:2", "c:slots:1"), waits.toList())
        assertEquals(0, gate.running())
    }

    @Test fun memoryCheckOnlyWhileOthersRun() = runBlocking {
        var mem = 100L
        val gate = SlotGate({ 3 }, { 300 }, { mem }, pollMs = 20)
        val waits = CopyOnWriteArrayList<String>()
        // Nothing running: starts despite low memory (waiting wouldn't free any).
        val p1 = withTimeout(500) { gate.acquire("a") { r, _ -> waits += r } }
        val b = async { gate.acquire("b") { r, _ -> waits += r } }
        delay(100)
        assertFalse(b.isCompleted)
        assertEquals(listOf("memory"), waits.toList())
        mem = 1000 // freed: picked up by polling, without a release
        withTimeout(1000) { b.await() }.release()
        p1.release()
    }

    @Test fun cancelLeavesQueue() = runBlocking {
        val gate = SlotGate({ 1 }, { 0 }, { null }, pollMs = 20)
        val p1 = gate.acquire("a") { _, _ -> }
        val b = async(start = CoroutineStart.UNDISPATCHED) { gate.acquire("b") { _, _ -> } }
        assertEquals(1, gate.waiting())
        b.cancel()
        delay(50)
        assertEquals(0, gate.waiting())
        p1.release()
        assertEquals(0, gate.running())
        val p3 = withTimeout(500) { gate.acquire("c") { _, _ -> } }
        assertTrue(gate.running() == 1)
        p3.release()
    }

    @Test fun meminfo() {
        val f = kotlin.io.path.createTempFile().toFile()
        f.writeText("MemTotal:        3733504 kB\nMemFree:          100000 kB\nMemAvailable:    2097152 kB\n")
        assertEquals(2048L, SlotGate.memAvailableMb(f))
        f.writeText("garbage")
        assertEquals(null, SlotGate.memAvailableMb(f))
        f.delete()
    }
}
