package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ExecSlotsTest {
    @Test fun oneSlotFifoAcrossSessions() {
        val slots = ExecSlots({ 1 })
        val a = slots.request("A", "a1")
        val b = slots.request("B", "b1")
        val c = slots.request("C", "c1")
        assertTrue(a.isGranted); assertFalse(b.isGranted); assertFalse(c.isGranted)
        assertEquals(listOf("A"), slots.holders())
        assertEquals(listOf("B", "C"), slots.waiting())
        assertEquals(1, slots.position("B")); assertEquals(2, slots.position("C"))
        slots.release("A", "a1")
        assertTrue(b.isGranted); assertFalse(c.isGranted)
        // A asks again: behind C (taking turns).
        val a2 = slots.request("A", "a2")
        slots.release("B", "b1")
        assertTrue(c.isGranted); assertFalse(a2.isGranted)
        slots.release("C", "c1")
        assertTrue(a2.isGranted)
    }

    @Test fun aSessionNeverHoldsMoreThanOneSlot() {
        val slots = ExecSlots({ 2 })
        val a1 = slots.request("A", "a1")
        val a2 = slots.request("A", "a2") // parallel call of the same session: shares the slot
        val b = slots.request("B", "b1")
        val c = slots.request("C", "c1")
        assertTrue(a1.isGranted && a2.isGranted && b.isGranted)
        assertFalse(c.isGranted)
        assertEquals(setOf("A", "B"), slots.holders().toSet())
        slots.release("A", "a1")
        assertFalse(c.isGranted) // A still runs a2
        slots.release("A", "a2")
        assertTrue(c.isGranted)
    }

    @Test fun waitingCallsOfOneSessionAreGrantedTogether() {
        val slots = ExecSlots({ 1 })
        slots.request("A", "a1")
        val b1 = slots.request("B", "b1")
        val b2 = slots.request("B", "b2")
        val c = slots.request("C", "c1")
        assertEquals(listOf("B", "C"), slots.waiting())
        slots.release("A", "a1")
        assertTrue(b1.isGranted && b2.isGranted); assertFalse(c.isGranted)
        slots.release("B", "b1"); assertFalse(c.isGranted)
        slots.release("B", "b2"); assertTrue(c.isGranted)
    }

    @Test fun releaseSessionFreesHeldAndQueued() {
        // A cancelled tool fires no PostToolUse: the turn's end releases it.
        val slots = ExecSlots({ 1 })
        slots.request("A", "a1")
        val b = slots.request("B", "b1")
        val a2 = slots.request("C", "c1")
        slots.releaseSession("B") // B's turn ended while waiting: leaves the queue
        assertTrue(b.granted.isCancelled)
        assertEquals(listOf("C"), slots.waiting())
        slots.releaseSession("A")
        assertTrue(a2.isGranted)
        assertEquals(listOf("C"), slots.holders())
        slots.releaseSession("nobody") // no-op
        slots.release("C", "unknown") // unknown id: still held by c1
        assertTrue(slots.holds("C"))
    }

    @Test fun awaitTimesOutAndCancels() {
        val slots = ExecSlots({ 1 })
        slots.request("A", "a1")
        val b = slots.request("B", "b1")
        assertFalse(slots.await(b, 100, pollMs = 20))
        assertEquals(emptyList<String>(), slots.waiting())
        slots.release("A", "a1")
        assertFalse(b.isGranted) // a cancelled ticket isn't granted later
        assertEquals(emptyList<String>(), slots.holders())
    }

    @Test fun awaitStopsWhenThePeerGoes() {
        val slots = ExecSlots({ 1 })
        slots.request("A", "a1")
        val b = slots.request("B", "b1")
        val gone = AtomicBoolean(false)
        val ex = Executors.newSingleThreadExecutor()
        val f = ex.submit<Boolean> { slots.await(b, 10_000, pollMs = 20) { !gone.get() } }
        Thread.sleep(60)
        gone.set(true) // the hook was killed (an interrupt)
        assertFalse(f.get(2, TimeUnit.SECONDS))
        assertTrue(slots.waiting().isEmpty())
        ex.shutdown()
    }

    @Test fun maxFollowsTheSetting() {
        var max = 1
        val slots = ExecSlots({ max })
        slots.request("A", "a")
        val b = slots.request("B", "b")
        assertFalse(b.isGranted)
        max = 2
        slots.request("C", "c") // any change pumps
        assertTrue(b.isGranted)
    }

    @Test fun manyThreadsNeverExceedTheLimit() {
        val slots = ExecSlots({ 2 })
        val ex = Executors.newFixedThreadPool(8)
        val inside = java.util.concurrent.atomic.AtomicInteger()
        val maxSeen = java.util.concurrent.atomic.AtomicInteger()
        val done = (0 until 8).map { s ->
            ex.submit {
                repeat(20) { i ->
                    val t = slots.request("S$s", "t$i")
                    assertTrue(slots.await(t, 10_000, pollMs = 5))
                    val n = inside.incrementAndGet(); maxSeen.accumulateAndGet(n) { x, y -> maxOf(x, y) }
                    Thread.sleep(1)
                    inside.decrementAndGet()
                    slots.release("S$s", "t$i")
                }
            }
        }
        done.forEach { it.get(30, TimeUnit.SECONDS) }
        ex.shutdown()
        assertTrue("max ${maxSeen.get()}", maxSeen.get() <= 2)
        assertTrue(slots.holders().isEmpty() && slots.waiting().isEmpty())
    }

    @Test fun memoryHoldsBackAdmissionButNeverTheFirst() {
        var ok = false
        val slots = ExecSlots({ 3 }, canAdmit = { ok })
        val a = slots.request("A", "a") // nobody running: admitted whatever memory says
        val b = slots.request("B", "b")
        assertTrue(a.isGranted); assertFalse(b.isGranted)
        slots.pump(); assertFalse(b.isGranted)
        ok = true
        slots.pump(); assertTrue(b.isGranted)
        ok = false
        slots.release("A", "a"); slots.release("B", "b")
        assertTrue(slots.request("C", "c").isGranted) // empty again
    }

    @Test fun aSecondCommandWaitsForTheFirstToSettle() {
        var now = 0L
        val slots = ExecSlots({ 3 }, clock = { now }, settleMs = { 3000 })
        assertTrue(slots.request("A", "a").isGranted) // the first: at once
        val b = slots.request("B", "b")
        assertFalse(b.isGranted)
        now = 2900; slots.pump(); assertFalse(b.isGranted)
        now = 3000; slots.pump(); assertTrue(b.isGranted)
        val c = slots.request("C", "c")
        assertFalse(c.isGranted) // 3 s after B's grant
        assertTrue(slots.request("A", "a2").isGranted) // a holder's own calls don't wait
        now = 6000; slots.pump(); assertTrue(c.isGranted)
    }

    @Test fun postHookCarriesTheGuardsNote() {
        val slots = ExecSlots({ 1 })
        var note: String? = "killed python3"
        val gate = ExecGate(slots, noteFor = { note.also { note = null } })
        gate.handle("A", "/pre", "{\"tool_use_id\":\"a\"}") { false }
        val out = JSONObject(gate.handle("A", "/post", "{\"tool_use_id\":\"a\",\"hook_event_name\":\"PostToolUseFailure\"}") { false })
            .getJSONObject("hookSpecificOutput")
        assertEquals("PostToolUseFailure", out.getString("hookEventName"))
        assertEquals("killed python3", out.getString("additionalContext"))
        assertEquals("{}", gate.handle("A", "/post", "{}") { false }) // taken once
    }

    @Test fun gateProtocol() {
        val slots = ExecSlots({ 1 })
        val notes = CopyOnWriteArrayList<String>()
        val gate = ExecGate(slots, maxWaitMs = 150, notify = { s, st, pos -> notes += "$s:$st:$pos" })
        val body = { id: String -> JSONObject().put("tool_use_id", id).put("tool_name", "Bash").toString() }
        assertEquals("{}", gate.handle("A", "/pre", body("a1")) { false })
        // B waits past maxWait: denied with a reason, never "{}".
        val denied = JSONObject(gate.handle("B", "/pre", body("b1")) { false })
        val out = denied.getJSONObject("hookSpecificOutput")
        assertEquals("deny", out.getString("permissionDecision"))
        assertEquals("PreToolUse", out.getString("hookEventName"))
        assertTrue(slots.waiting().isEmpty())
        // The hook went away while waiting: denied too (nobody reads it), queue left.
        assertTrue(gate.handle("B", "/pre", body("b2")) { true }.contains("deny"))
        assertEquals("{}", gate.handle("A", "/post", body("a1")) { false })
        assertTrue(slots.holders().isEmpty())
        assertEquals("{}", gate.handle("B", "/pre", body("b3")) { false })
        // Events only for waits: a call granted at once says nothing.
        assertEquals(listOf("B:waiting:1", "B:waiting:1"), notes.toList())
        notes.clear()
        val ex = Executors.newSingleThreadExecutor()
        val c = ex.submit<String> { gate.handle("C", "/pre", body("c1")) { false } }
        while (notes.isEmpty()) Thread.sleep(5)
        gate.handle("B", "/post", body("b3")) { false }
        assertEquals("{}", c.get(5, TimeUnit.SECONDS))
        assertEquals(listOf("C:waiting:1", "C:running:0"), notes.toList())
        ex.shutdown()
    }

    @Test fun backgroundJobsHoldASlotButNeverTheLast() {
        val slots = ExecSlots({ 2 })
        slots.setBackground(setOf("A"))
        assertEquals(1, slots.used())
        val b = slots.request("B", "b1")
        assertTrue(b.isGranted)
        val c = slots.request("C", "c1") // A's job + B's call: full
        assertFalse(c.isGranted)
        // A's own call goes ahead at once: its job already counts as its slot.
        val a = slots.request("A", "a1")
        assertTrue(a.isGranted)
        assertEquals(2, slots.used())
        slots.release("A", "a1") // back to its background slot
        assertFalse(c.isGranted)
        slots.setBackground(emptySet()) // the job ended
        assertTrue(c.isGranted)
        // Background holders take at most max − 1: one slot always stays for the foreground.
        slots.release("B", "b1"); slots.release("C", "c1")
        slots.setBackground(setOf("X", "Y", "Z"))
        assertEquals(1, slots.used())
        val d = slots.request("D", "d1")
        assertTrue(d.isGranted)
        assertFalse(slots.request("E", "e1").isGranted)
        // Low memory holds back a second command, but a background job alone never blocks the first.
        val low = ExecSlots({ 3 }, canAdmit = { false })
        low.setBackground(setOf("X"))
        assertTrue(low.request("D", "d1").isGranted)
        assertFalse(low.request("E", "e1").isGranted)
        val one = ExecSlots({ 1 })
        one.setBackground(setOf("X"))
        assertTrue(one.request("D", "d1").isGranted) // with one slot, background jobs never block
        assertEquals(listOf("X"), slots.snapshot().getJSONArray("background").let { a -> (0 until a.length()).map { a.getString(it) } }.take(1))
    }

    @Test fun aLongHolderSharesItsSlotWhenOthersWait() {
        var now = 0L
        val slots = ExecSlots({ 1 }, clock = { now }, shareAfterMs = 60_000)
        assertTrue(slots.request("A", "a1").isGranted)
        val b = slots.request("B", "b1")
        assertTrue(slots.request("A", "a2").isGranted) // still young: joins its slot
        now = 61_000
        val a3 = slots.request("A", "a3") // held a minute with B waiting: queues behind B
        assertFalse(a3.isGranted)
        slots.release("A", "a1"); assertFalse(b.isGranted)
        slots.release("A", "a2")
        assertTrue(b.isGranted); assertFalse(a3.isGranted)
        slots.release("B", "b1")
        assertTrue(a3.isGranted)
        // Nobody waiting: a long holder keeps adding calls.
        now = 200_000
        assertTrue(slots.request("A", "a4").isGranted)
    }

    @Test fun gateMarksBackgroundCalls() {
        val slots = ExecSlots({ 2 })
        val started = CopyOnWriteArrayList<String>()
        val gate = ExecGate(slots, backgroundStarted = { started += it })
        fun body(id: String, tool: String, bg: Boolean?) = JSONObject().put("tool_use_id", id).put("tool_name", tool)
            .put("tool_input", JSONObject().put("command", "x").apply { if (bg != null) put("run_in_background", bg) }).toString()
        gate.handle("A", "/pre", body("a1", "Bash", null)) { false }; gate.handle("A", "/post", body("a1", "Bash", null)) { false }
        gate.handle("A", "/pre", body("a2", "Bash", false)) { false }; gate.handle("A", "/post", body("a2", "Bash", false)) { false }
        assertTrue(started.isEmpty())
        gate.handle("A", "/pre", body("a3", "Bash", true)) { false }
        assertTrue(started.isEmpty()) // not until it started
        gate.handle("A", "/post", body("a3", "Bash", true)) { false }
        gate.handle("B", "/pre", body("b1", "Monitor", null)) { false }; gate.handle("B", "/post", body("b1", "Monitor", null)) { false }
        assertEquals(listOf("A", "B"), started.toList())
        // A cancelled background call (no Post) is forgotten with its session.
        gate.handle("C", "/pre", body("c1", "Bash", true)) { false }
        gate.forget("C")
        gate.handle("C", "/post", body("c1", "Bash", true)) { false }
        assertEquals(listOf("A", "B"), started.toList())
    }

    @Test fun gateFailsClosedOnGarbage() {
        val slots = ExecSlots({ 1 })
        val gate = ExecGate(slots, maxWaitMs = 100)
        assertEquals("{}", gate.handle("A", "/pre", "not json") { false }) // granted under an anonymous id…
        assertTrue(gate.handle("B", "/pre", "") { false }.contains("deny")) // …so others wait, then are denied
        slots.releaseSession("A") // the turn's end frees it whatever the hooks said
        assertEquals("{}", gate.handle("B", "/pre", "{}") { false })
        assertEquals("{}", gate.handle("A", "/nope", "{}") { false })
    }

    @Test fun hookSettingsShape() {
        val s = ExecGate.settings()
        assertFalse(s.getBoolean("disableAllHooks"))
        val hooks = s.getJSONObject("hooks")
        for (ev in listOf("PreToolUse", "PostToolUse", "PostToolUseFailure")) {
            val e = hooks.getJSONArray(ev).getJSONObject(0)
            assertEquals("Bash|Monitor", e.getString("matcher"))
            val cmd = e.getJSONArray("hooks").getJSONObject(0).getString("command")
            assertTrue(cmd, cmd.contains("--abstract-unix-socket carapace-gate"))
        }
        val pre = hooks.getJSONArray("PreToolUse").getJSONObject(0).getJSONArray("hooks").getJSONObject(0)
        assertTrue(pre.getString("command").endsWith("exit 2; }")) // fail closed
        assertTrue(pre.getInt("timeout") > 3600)
        assertEquals("ratbox.s-abc:carapace-gate", ExecGate.socketName("abc"))
    }

    @Test fun mergeSettingsKeepsPinnedEnvAndModels() {
        val args = PinnedEnv.apply(listOf("-p", "--settings", JSONObject().put("availableModels", org.json.JSONArray().put("haiku")).toString()))
        val merged = PinnedEnv.mergeSettings(args, ExecGate.settings())
        assertEquals(1, merged.count { it == "--settings" })
        val s = JSONObject(merged[merged.indexOf("--settings") + 1])
        assertEquals("haiku", s.getJSONArray("availableModels").getString(0))
        assertEquals("", s.getJSONObject("env").getString("ANTHROPIC_BASE_URL"))
        assertTrue(s.getJSONObject("hooks").has("PreToolUse"))
    }
}
