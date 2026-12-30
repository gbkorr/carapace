package io.github.gbkorr.carapace.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset

/**
 * Append-only statistics under files/host/stats/, one JSON object per line, one file per kind
 * and month (UTC): `<kind>-YYYY-MM.ndjson`.
 *  - connections: a browser's WebSocket to a session, written when it closes
 *    {client, remote, session, connected, disconnected, durationMs}; pairings
 *    {event:"pair", client, remote, time}.
 *  - turns: one per finished turn (android/README.md → Stats).
 *  - sessions: {event:"created"|"deleted", session, client, time, reason?, totals?}.
 *  - usage: the plan's usage readings (core/Usage.kt), written when a window's percent or reset
 *    time changes: {time, source, five, fiveResetsAt, week, weekResetsAt} (percents; null if the
 *    reading lacked the window).
 * Months older than [keepMonths] (the current one included) are deleted when a new month's
 * file is started and at startup. The admin page reads them through GET /api/admin/stats.
 */
class StatsStore(
    private val dir: File,
    private val keepMonths: () -> Int = { 12 },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val open = linkedMapOf<Long, JSONObject>()
    private var nextOpen = 0L
    private var lastMonth: YearMonth? = null

    init {
        synchronized(lock) {
            prune(month(clock()))
        }
    }

    fun appendTurn(o: JSONObject) = append(TURNS, o)
    fun appendSession(o: JSONObject) = append(SESSIONS, o)
    fun appendConnection(o: JSONObject) = append(CONNECTIONS, o)
    fun appendUsage(o: JSONObject) = append(USAGE, o)

    /** Registers an open connection (listed as "open" until [closeConnection]). */
    fun openConnection(o: JSONObject): Long = synchronized(lock) { nextOpen++.also { open[it] = o } }

    fun openCount(): Int = synchronized(lock) { open.size }

    /** Ends an open connection and appends its record with the disconnect time and duration. */
    fun closeConnection(handle: Long, now: Long) {
        val o = synchronized(lock) { open.remove(handle) } ?: return
        o.put("disconnected", now).put("durationMs", now - o.optLong("connected", now))
        appendConnection(o)
    }

    private fun append(kind: String, o: JSONObject) {
        synchronized(lock) {
            dir.mkdirs()
            val m = month(clock())
            if (m != lastMonth) { prune(m); lastMonth = m }
            File(dir, fileName(kind, m)).appendText(o.toString() + "\n")
        }
    }

    /**
     * Every record with a time at or after [since] (ms since the epoch). For `usage`, also the last
     * reading before it (the level the range starts at).
     */
    fun read(since: Long = 0): JSONObject {
        val sinceMonth = if (since <= 0) null else month(since)
        fun load(kind: String, timeKey: String, before: Boolean = false): JSONArray {
            val arr = JSONArray()
            val all = synchronized(lock) { monthFiles(kind) }
            val files = all.filter { (m, _) -> sinceMonth == null || m >= sinceMonth }
            var last: JSONObject? = null
            if (before && sinceMonth != null) {
                // The latest record before [since]: in the first month read, or the newest older month.
                (all.lastOrNull { (m, _) -> m < sinceMonth })?.let { (_, f) ->
                    val lines = synchronized(lock) { try { f.readLines() } catch (e: Exception) { emptyList() } }
                    lines.lastOrNull { it.isNotBlank() }?.let { try { last = JSONObject(it) } catch (e: Exception) {} }
                }
            }
            for ((_, f) in files) {
                val lines = synchronized(lock) { try { f.readLines() } catch (e: Exception) { emptyList() } }
                lines.forEach { line ->
                    val o = try { JSONObject(line) } catch (e: Exception) { return@forEach }
                    if (time(o, timeKey) >= since) arr.put(o) else if (before) last = o
                }
            }
            if (before && last != null) {
                val out = JSONArray().put(last)
                for (i in 0 until arr.length()) out.put(arr.get(i))
                return out
            }
            return arr
        }
        val openArr = JSONArray()
        synchronized(lock) { open.values.forEach { openArr.put(JSONObject(it.toString())) } }
        return JSONObject()
            .put("connections", load(CONNECTIONS, "connected"))
            .put("openConnections", openArr)
            .put("turns", load(TURNS, "start"))
            .put("sessions", load(SESSIONS, "time"))
            .put("usage", load(USAGE, "time", before = true))
    }

    /** The months on disk, oldest first, and their total size (for the admin page). */
    fun files(): JSONObject = synchronized(lock) {
        val all = KINDS.flatMap { monthFiles(it) }
        JSONObject().put("months", JSONArray(all.map { it.first.toString() }.distinct().sorted()))
            .put("bytes", all.sumOf { it.second.length() }).put("keepMonths", keepMonths())
    }

    // ---- files ----

    private fun monthFiles(kind: String): List<Pair<YearMonth, File>> =
        (dir.listFiles() ?: emptyArray()).mapNotNull { f ->
            val m = FILE_RE.matchEntire(f.name) ?: return@mapNotNull null
            if (m.groupValues[1] != kind) return@mapNotNull null
            YearMonth.of(m.groupValues[2].toInt(), m.groupValues[3].toInt()) to f
        }.sortedBy { it.first }

    /** Deletes months before the [keepMonths] most recent ones (counting [now]'s). */
    private fun prune(now: YearMonth) {
        val keep = keepMonths().coerceAtLeast(1)
        val oldest = now.minusMonths((keep - 1).toLong())
        for (kind in KINDS) for ((m, f) in monthFiles(kind)) if (m < oldest) f.delete()
    }

    companion object {
        const val TURNS = "turns"
        const val SESSIONS = "sessions"
        const val CONNECTIONS = "connections"
        const val USAGE = "usage"
        val KINDS = listOf(TURNS, SESSIONS, CONNECTIONS, USAGE)
        private val FILE_RE = Regex("(turns|sessions|connections|usage)-(\\d{4})-(\\d{2})\\.ndjson")

        fun month(ms: Long): YearMonth = YearMonth.from(Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC))
        fun fileName(kind: String, m: YearMonth) = "$kind-$m.ndjson"
        private fun time(o: JSONObject, key: String) = o.optLong(key, o.optLong("time", 0))
    }
}
