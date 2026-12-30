package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime

class StatsStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir get() = File(tmp.root, "stats")

    private fun ms(y: Int, m: Int, d: Int = 15) = ZonedDateTime.of(y, m, d, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
    private fun names() = dir.list()!!.sorted()

    @Test fun monthlyFilesAndRead() {
        var now = ms(2026, 11)
        val s = StatsStore(dir, { 12 }, { now })
        s.appendTurn(JSONObject().put("start", now).put("costUsd", 0.01))
        s.appendSession(JSONObject().put("event", "created").put("time", now))
        now = ms(2026, 12, 1)
        s.appendTurn(JSONObject().put("start", now).put("costUsd", 0.02))
        val h = s.openConnection(JSONObject().put("client", "c").put("connected", now))
        assertEquals(1, s.openCount())
        assertEquals(1, s.read().getJSONArray("openConnections").length())
        s.closeConnection(h, now + 5000)
        assertEquals(0, s.openCount())
        assertEquals(listOf("connections-2026-12.ndjson", "sessions-2026-11.ndjson", "turns-2026-11.ndjson", "turns-2026-12.ndjson"), names())
        val all = s.read()
        assertEquals(2, all.getJSONArray("turns").length())
        assertEquals(5000, all.getJSONArray("connections").getJSONObject(0).getLong("durationMs"))
        // since: skips older months' files and older records.
        val dec = s.read(ms(2026, 12, 1))
        assertEquals(1, dec.getJSONArray("turns").length())
        assertEquals(0, dec.getJSONArray("sessions").length())
        val f = s.files()
        assertEquals(listOf("2026-11", "2026-12"), (0 until f.getJSONArray("months").length()).map { f.getJSONArray("months").getString(it) })
        assertTrue(f.getLong("bytes") > 0)
    }

    @Test fun keepsOnlyRecentMonths() {
        var now = ms(2026, 1)
        var keep = 3
        val s = StatsStore(dir, { keep }, { now })
        for (m in 1..6) {
            now = ms(2026, m)
            s.appendTurn(JSONObject().put("start", now))
        }
        // Started June: April, May and June are kept.
        assertEquals(listOf("turns-2026-04.ndjson", "turns-2026-05.ndjson", "turns-2026-06.ndjson"), names())
        // A smaller setting applies at the next new month (or restart).
        keep = 1
        StatsStore(dir, { keep }, { now })
        assertEquals(listOf("turns-2026-06.ndjson"), names())
        // Across a year boundary.
        keep = 2
        now = ms(2027, 1)
        s.appendTurn(JSONObject().put("start", now))
        assertEquals(listOf("turns-2027-01.ndjson"), names())
    }

    @Test fun usageReadingsWithTheOneBeforeTheRange() {
        var now = ms(2026, 11, 20)
        val s = StatsStore(dir, { 12 }, { now })
        s.appendUsage(JSONObject().put("time", now).put("five", 10.0))
        now = ms(2026, 12, 2)
        s.appendUsage(JSONObject().put("time", now).put("five", 20.0))
        now = ms(2026, 12, 10)
        s.appendUsage(JSONObject().put("time", now).put("five", 30.0))
        assertTrue("usage-2026-11.ndjson" in names())
        fun fives(since: Long) = s.read(since).getJSONArray("usage").let { a -> (0 until a.length()).map { a.getJSONObject(it).getDouble("five") } }
        assertEquals(listOf(10.0, 20.0, 30.0), fives(0))
        // The range starts after the first two: the level at its start (the last before) comes first.
        assertEquals(listOf(20.0, 30.0), fives(ms(2026, 12, 5)))
        // ...also from an older month's file.
        assertEquals(listOf(10.0, 20.0, 30.0), fives(ms(2026, 12, 1)))
        assertEquals(listOf(30.0), fives(ms(2026, 12, 11)))
    }
}
