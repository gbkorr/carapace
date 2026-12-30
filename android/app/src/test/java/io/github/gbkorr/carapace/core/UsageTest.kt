package io.github.gbkorr.carapace.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UsageTest {
    @get:Rule val tmp = TemporaryFolder()
    private val H = UsageMath.HOUR
    private val now = 1_798_220_000_000L

    private fun reading(five: Double, resetsAt: Long = now + 2 * H, at: Long = now, status: String = "allowed", seven: Double = 0.3) =
        UsageReading(at, "turn", UsageWindow(five, resetsAt, status), UsageWindow(seven, now + 50 * H, "allowed"), status)

    @Test fun readingFromTheStreamAndFromTheHeaders() {
        // Recorded (tests/web/fixtures/subagent-bg-parallel.jsonl, Claude Code 2.1.358).
        val info = JSONObject("""{"status":"allowed","resetsAt":1798227000,"rateLimitType":"five_hour","overageStatus":"rejected",
            "unifiedWindows":{"five_hour":{"utilization":0.51,"resetsAt":1798227000,"status":"allowed"},
            "seven_day":{"utilization":0.27,"resetsAt":1798437600,"status":"allowed"}}}""")
        val r = UsageReading.fromRateLimitInfo(info, 5)!!
        assertEquals(51.0, r.fiveHour!!.percent, 1e-9)
        assertEquals(1_798_227_000_000L, r.fiveHour!!.resetsAt)
        assertEquals(27.0, r.sevenDay!!.percent, 1e-9)
        assertEquals("allowed", r.status)
        assertEquals("turn", r.source)
        // Older shape: one window at the top level.
        val old = UsageReading.fromRateLimitInfo(JSONObject("""{"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.8,"resetsAt":1798437600}"""), 5)!!
        assertNull(old.fiveHour)
        assertEquals(80.0, old.sevenDay!!.percent, 1e-9)
        assertNull(UsageReading.fromRateLimitInfo(JSONObject("""{"status":"allowed"}"""), 5))
        // The probe's headers (recorded).
        val h = mapOf("anthropic-ratelimit-unified-5h-utilization" to "0.34", "anthropic-ratelimit-unified-5h-reset" to "1798227000",
            "anthropic-ratelimit-unified-5h-status" to "allowed", "anthropic-ratelimit-unified-7d-utilization" to "0.27",
            "anthropic-ratelimit-unified-7d-reset" to "1798437600", "anthropic-ratelimit-unified-status" to "allowed")
        val p = UsageReading.fromHeaders(h, 7)!!
        assertEquals(34.0, p.fiveHour!!.percent, 1e-9)
        assertEquals(1_798_437_600_000L, p.sevenDay!!.resetsAt)
        assertEquals("probe", p.source)
        assertNull(UsageReading.fromHeaders(mapOf("content-type" to "application/json"), 7))
        // Round trip.
        assertEquals(p, UsageReading.fromJson(JSONObject(p.toJson().toString())))
    }

    @Test fun rateEstimate() {
        val r = CostRate()
        assertEquals(CostRate.DEFAULT, r.estimate, 1e-9)
        // Low samples (usage outside Carapace moved the reading too) don't drag it below the default.
        r.add(0.06); r.add(0.08)
        assertEquals(CostRate.DEFAULT, r.estimate, 1e-9)
        // A larger plan (Max: ~5×) lifts it quickly.
        val max = CostRate(listOf(0.9))
        assertTrue(max.estimate > 0.5)
        val max3 = CostRate(listOf(0.9, 0.85, 0.95))
        assertTrue(max3.estimate > 0.85)
        // Many low samples: the plan really is cheaper per point.
        val low = CostRate(List(12) { 0.1 })
        assertEquals(0.1, low.estimate, 1e-9)
        // Clamped; junk ignored; only the last KEEP kept.
        assertEquals(CostRate.MAX, CostRate(List(10) { 50.0 }).estimate, 1e-9)
        assertEquals(CostRate.MIN, CostRate(List(10) { 0.001 }).estimate, 1e-9)
        val j = CostRate(); j.add(-1.0); j.add(Double.NaN); j.add(0.0)
        assertTrue(j.samples().isEmpty())
        val k = CostRate(); repeat(40) { k.add(1.0 + it) }
        assertEquals(CostRate.KEEP, k.samples().size)
        assertEquals(40.0, k.samples().last(), 1e-9)
    }

    @Test fun windowStart() {
        // The reading's window: resetsAt − 5 h.
        assertEquals(now - 3 * H, UsageMath.windowStart(now, reading(0.2, resetsAt = now + 2 * H)))
        // It has reset since: everything after the reset is in the new window.
        assertEquals(now - H, UsageMath.windowStart(now, reading(0.2, resetsAt = now - H)))
        // Long ago, or no reading: the past 5 hours.
        assertEquals(now - 5 * H, UsageMath.windowStart(now, reading(0.2, resetsAt = now - 9 * H)))
        assertEquals(now - 5 * H, UsageMath.windowStart(now, null))
    }

    @Test fun activeBrowsersAndShares() {
        val turns = listOf(TurnCost("a", now - 4 * H, 0.1), TurnCost("b", now - 6 * H, 0.1), TurnCost("c", now - 10_000, 0.0))
        // b's last turn was over 5 hours ago; the one asking counts even without a turn.
        assertEquals(setOf("a", "c", "d"), UsageMath.activeBrowsers(now, turns, "d"))
        assertEquals(setOf("a", "c"), UsageMath.activeBrowsers(now, turns, "a"))
        val st = Settings()
        assertEquals(100.0, UsageMath.share(st, 1), 1e-9)
        assertEquals(50.0, UsageMath.share(st, 2), 1e-9)
        assertEquals(25.0, UsageMath.share(st, 4), 1e-9)
        // The fixed share: the same for everyone, however many.
        val fixed = st.copy(usageShareFixed = true, usageSharePercent = 30)
        assertEquals(30.0, UsageMath.share(fixed, 1), 1e-9)
        assertEquals(30.0, UsageMath.share(fixed, 5), 1e-9)
    }

    @Test fun aBrowsersUseFromItsOwnTurns() {
        val rate = 0.2
        // The plan at 40 % (much of it outside Carapace); a spent $3 this window (15 %), b $1 (5 %);
        // a turn of a's from before the window doesn't count.
        val r = reading(0.40, resetsAt = now + 2 * H, at = now - 60_000)
        val turns = listOf(TurnCost("a", now - 4 * H, 5.0), TurnCost("a", now - 2 * H, 2.0), TurnCost("a", now - 30 * 60_000, 1.0),
            TurnCost("b", now - H, 1.0))
        val a = UsageMath.browser("a", now, r, turns, rate, Settings())
        assertEquals(3.0, a.costUsd, 1e-9)
        assertEquals(2, a.turns)
        assertEquals(15.0, a.percent, 1e-9)
        assertEquals(50.0, a.share, 1e-9) // a and b (the turn 4 h ago is a's too)
        assertEquals(48.0, a.limit, 1e-9)
        assertFalse(a.blocked)
        assertNull(UsageMath.check("a", now, r, turns, rate, Settings()))
        // Over its limit: refused (b isn't).
        val big = turns + TurnCost("a", now - 10 * 60_000, 6.7) // 48.5 % now
        assertEquals(UsageBlock.DEVICE, UsageMath.check("a", now, reading(0.9, at = now), big, rate, Settings()))
        assertNull(UsageMath.check("b", now, reading(0.9, at = now), big, rate, Settings()))
        // Never more than the plan's own percent (a rate estimated too low would say so).
        val capped = UsageMath.browser("a", now, reading(0.05, at = now), turns, 0.01, Settings())
        assertEquals(5.0, capped.percent, 1e-9)
        // … plus what Carapace spent after the reading.
        val later = UsageMath.browser("a", now, reading(0.05, at = now - 40 * 60_000), turns, 0.01, Settings())
        assertEquals(5.0 + 100.0, later.percent, 1e-9)
        // The fixed share: refused at 30 − 2 for each browser.
        val fixed = Settings(usageShareFixed = true, usageSharePercent = 10)
        assertEquals(UsageBlock.DEVICE, UsageMath.check("a", now, r, turns, rate, fixed)) // 15 ≥ 8
        assertNull(UsageMath.check("b", now, r, turns, rate, fixed)) // 5 < 8
        // 1 %: nothing left after the margin, refused at once (the device test's cheap way to a refusal).
        assertEquals(UsageBlock.DEVICE, UsageMath.check("new", now, r, turns, rate, fixed.copy(usageSharePercent = 1)))
        // After the window resets, its use starts from 0.
        val reset = UsageMath.browser("a", now, reading(0.40, resetsAt = now - 45 * 60_000), turns, rate, Settings())
        assertEquals(1.0, reset.costUsd, 1e-9)
    }

    @Test fun thePlanAtItsLimit() {
        assertEquals(UsageBlock.PLAN, UsageMath.check("a", now, reading(1.0, status = "rejected"), emptyList(), 0.17, Settings()))
        assertEquals("five_hour", UsageMath.planBlocked(now, reading(1.0, status = "rejected"))!!.first)
        // Rejected until it resets; then allowed again.
        assertNull(UsageMath.planBlocked(now, reading(1.0, status = "rejected", resetsAt = now - 1)))
        // The weekly window rejecting.
        val week = UsageReading(now, "turn", UsageWindow(0.3, now + H, "allowed"), UsageWindow(1.0, now + 30 * H, "rejected"), "rejected")
        assertEquals("seven_day", UsageMath.planBlocked(now, week)!!.first)
        assertNull(UsageMath.planBlocked(now, reading(0.99)))
        assertNull(UsageMath.planBlocked(now, null))
    }

    @Test fun trackerLearnsTheRateFromReadingsAndPersists() {
        var t = now
        val f = File(tmp.root, "usage.json")
        val u = UsageTracker(f, { Settings() }, clock = { t })
        fun readAt(pct: Int) { u.noteReading(reading(pct / 100.0, resetsAt = now + 3 * H, at = t)) }
        readAt(20)
        u.noteTurn("a", t, 0.4); t += 60_000
        readAt(22) // 2 points: not yet a sample
        u.noteTurn("a", t, 0.5); t += 60_000
        readAt(25) // 5 points for $0.9: $0.18
        u.noteTurn("a", t, 3.0); t += 60_000
        readAt(30) // 5 points for $3: $0.6 per point
        assertEquals(2, u.adminJson().getInt("samples"))
        // Outside usage only: moved without Carapace spending, no sample.
        t += 60_000; readAt(40)
        assertEquals(2, u.adminJson().getInt("samples"))
        val est = u.rate()
        assertTrue(est > CostRate.DEFAULT)
        // An older reading doesn't replace a newer one.
        u.noteReading(reading(0.10, at = t - 10 * 60_000))
        assertEquals(40.0, u.reading()!!.fiveHour!!.percent, 1e-9)
        // Persisted: the reading and the samples (not the turns: those come from the stats).
        val again = UsageTracker(f, { Settings() }, clock = { t })
        assertEquals(40.0, again.reading()!!.fiveHour!!.percent, 1e-9)
        assertEquals(est, again.rate(), 1e-9)
        // Another account: start over.
        again.accountChanged()
        assertNull(again.reading())
        assertEquals(CostRate.DEFAULT, again.rate(), 1e-9)
        assertNull(UsageTracker(f, { Settings() }, clock = { t }).reading())
    }

    @Test fun aSampleInTheMakingSurvivesARestart() {
        var t = now
        val f = File(tmp.root, "usage.json")
        fun tracker() = UsageTracker(f, { Settings() }, clock = { t })
        fun UsageTracker.readAt(pct: Int) = noteReading(reading(pct / 100.0, resetsAt = now + 3 * H, at = t))
        val u = tracker()
        u.readAt(20)
        u.noteTurn("a", t, 0.3); t += 60_000
        u.readAt(21) // 1 point: not yet a sample
        // A restart (every device test run is one): the anchor and its $0.3 are kept.
        val v = tracker()
        v.noteTurn("a", t, 0.3); t += 60_000
        v.readAt(23) // 3 points since the anchor for $0.6: $0.2 a point
        assertEquals(1, v.adminJson().getInt("samples"))
        val w = tracker()
        assertEquals(1, w.adminJson().getInt("samples"))
        assertTrue(w.rate() > CostRate.DEFAULT)
        // The sample started a new anchor (at 23); spending since is kept across a restart too.
        w.noteTurn("a", t, 0.9); t += 60_000
        tracker().also { it.readAt(26) }
        assertEquals(2, tracker().adminJson().getInt("samples"))
        // Bounded: never more than the last KEEP samples, before and after a restart.
        val x = tracker()
        repeat(CostRate.KEEP + 5) { x.noteTurn("a", t, 0.5); t += 60_000; x.readAt(26 + 3 * (it + 1)) }
        assertEquals(CostRate.KEEP, x.adminJson().getInt("samples"))
        assertEquals(CostRate.KEEP, tracker().adminJson().getInt("samples"))
        // Sign-in or sign-out: the samples and the anchor are gone, also after a restart.
        x.noteTurn("a", t, 0.6)
        x.accountChanged()
        val y = tracker()
        assertEquals(0, y.adminJson().getInt("samples"))
        assertEquals(CostRate.DEFAULT, y.rate(), 1e-9)
        y.readAt(10); y.readAt(14) // a fresh anchor at 10, no spending since: no sample
        assertEquals(0, tracker().adminJson().getInt("samples"))
    }

    @Test fun trackerFromTheStatsAndItsJson() {
        var t = now
        var settings = Settings()
        val u = UsageTracker(null, { settings }, clock = { t })
        val records = JSONArray()
            .put(JSONObject().put("client", "a").put("start", now - 2 * H).put("durationMs", 1000).put("costUsd", 1.7))
            .put(JSONObject().put("client", "b").put("start", now - H).put("durationMs", 1000).put("costUsd", 0.34).put("unprompted", true))
            .put(JSONObject().put("client", "a").put("start", now - 7 * H).put("costUsd", 9.0)) // too old
            .put(JSONObject().put("session", "x").put("start", now).put("costUsd", 1.0)) // no browser
        u.load(records)
        u.noteBrowser("a"); u.noteBrowser("b")
        u.noteReading(reading(0.3, resetsAt = now + 2 * H, at = t))
        val a = u.browserJson("a")
        assertEquals(30.0, a.getJSONObject("fiveHour").getDouble("percent"), 1e-9)
        assertEquals(30.0, a.getJSONObject("sevenDay").getDouble("percent"), 1e-9)
        assertFalse(a.getBoolean("stale"))
        assertTrue(a.isNull("plan"))
        val you = a.getJSONObject("you")
        assertEquals(10.0, you.getDouble("percent"), 1e-9) // $1.7 at $0.17
        assertEquals(50.0, you.getDouble("share"), 1e-9)
        assertEquals(48.0, you.getDouble("limit"), 1e-9)
        assertEquals(2, you.getInt("browsers"))
        assertFalse(you.getBoolean("blocked"))
        // A third browser asking: thirds for it (the others' shares stay halves until it runs a turn).
        assertEquals(3, u.browserJson("c").getJSONObject("you").getInt("browsers"))
        assertEquals(2, u.browserJson("b").getJSONObject("you").getInt("browsers"))
        // The admin's list: by cost, with the addresses last seen.
        u.noteRemote("a", "192.168.1.20")
        val admin = u.adminJson()
        val list = admin.getJSONArray("browsers")
        assertEquals(2, list.length())
        assertEquals("a", list.getJSONObject(0).getString("client"))
        assertEquals("192.168.1.20", list.getJSONObject(0).getString("remote"))
        assertEquals(2.0, list.getJSONObject(1).getDouble("percent"), 1e-9)
        // A script with its own client header (a device test) ran a turn: not a device, so the devices' shares stay halves.
        u.noteTurn("script-1", t, 0.01)
        assertEquals(2, u.browserJson("a").getJSONObject("you").getInt("browsers"))
        assertEquals(3, u.browserJson("script-1").getJSONObject("you").getInt("browsers")) // its own share counts itself
        assertFalse(u.adminJson().getJSONArray("browsers").getJSONObject(2).getBoolean("browser"))
        // The fixed share at 1 %: everyone refused.
        settings = Settings(usageShareFixed = true, usageSharePercent = 1)
        assertEquals(UsageBlock.DEVICE, u.check("b"))
        assertTrue(u.browserJson("b").getJSONObject("you").getBoolean("blocked"))
        settings = Settings()
        assertNull(u.check("b"))
        // The plan rejecting: refused, with when it frees up.
        u.noteReading(reading(1.0, resetsAt = now + H, at = t + 1, status = "rejected"))
        assertEquals(UsageBlock.PLAN, u.check("a"))
        assertEquals(now + H, u.browserJson("a").getJSONObject("plan").getLong("resetsAt"))
        // After the reset: 0 % and allowed until a new reading says otherwise.
        t = now + H + 1
        assertNull(u.check("a"))
        assertEquals(0.0, u.browserJson("a").getJSONObject("fiveHour").getDouble("percent"), 1e-9)
        assertTrue(u.browserJson("a").getJSONObject("fiveHour").getBoolean("over"))
    }

    @Test fun pairedDevicesArePersisted() {
        val f = File(tmp.root, "usage.json")
        val u = UsageTracker(f, { Settings() }, clock = { now })
        u.noteBrowser("dev1")
        u.noteTurn("dev1", now, 0.1); u.noteTurn("script", now, 0.1)
        val again = UsageTracker(f, { Settings() }, clock = { now })
        again.noteTurn("dev1", now, 0.1); again.noteTurn("script", now, 0.1)
        assertEquals(2, again.browserJson("dev2").getJSONObject("you").getInt("browsers")) // dev1 and the one asking
        // Forgotten after 30 days unseen.
        val later = UsageTracker(f, { Settings() }, clock = { now + 31 * 24 * H })
        later.noteBrowser("dev2")
        assertFalse(JSONObject(f.readText()).getJSONObject("browsers").has("dev1"))
    }

    @Test fun probeOnlyWhenStaleAndNotTooOften() {
        var t = now
        val u = UsageTracker(null, { Settings() }, clock = { t })
        assertTrue(u.claimProbe()) // nothing read yet
        assertFalse(u.claimProbe()) // not again within 5 min
        t += UsageTracker.PROBE_EVERY_MS
        u.noteReading(reading(0.2, at = t))
        assertFalse(u.claimProbe()) // fresh
        t += UsageTracker.STALE_MS - 1
        assertFalse(u.claimProbe())
        t += 1
        assertTrue(u.claimProbe())
        assertTrue(u.browserJson("a").getBoolean("stale"))
        val body = JSONObject(UsageTracker.probeBody())
        assertEquals(1, body.getInt("max_tokens"))
        assertTrue(body.getString("model").startsWith("claude-haiku"))
    }

    @Test fun readingsAreRecordedWhenTheyChange() {
        var t = now
        val f = File(tmp.root, "usage.json")
        val recs = ArrayList<JSONObject>()
        val u = UsageTracker(f, { Settings() }, clock = { t }, record = { recs += it })
        u.noteReading(reading(0.20, resetsAt = now + 3 * H, at = t))
        t += 60_000; u.noteReading(reading(0.20, resetsAt = now + 3 * H, at = t)) // the same: not recorded
        t += 60_000; u.noteReading(reading(0.21, resetsAt = now + 3 * H, at = t))
        assertEquals(listOf(20.0, 21.0), recs.map { it.getDouble("five") })
        assertEquals(now + 60_000 * 2, recs[1].getLong("time"))
        assertEquals(30.0, recs[1].getDouble("week"), 1e-9)
        assertEquals(now + 3 * H, recs[1].getLong("fiveResetsAt"))
        assertEquals("turn", recs[1].getString("source"))
        // A restart doesn't record the same reading again.
        val again = UsageTracker(f, { Settings() }, clock = { t }, record = { recs += it })
        t += 60_000; again.noteReading(reading(0.21, resetsAt = now + 3 * H, at = t))
        assertEquals(2, recs.size)
        // A new window (another reset time) is recorded even at the same percent.
        t += 60_000; again.noteReading(reading(0.21, resetsAt = now + 8 * H, at = t))
        assertEquals(3, recs.size)
        assertEquals(now + 8 * H, recs[2].getLong("fiveResetsAt"))
    }
}
