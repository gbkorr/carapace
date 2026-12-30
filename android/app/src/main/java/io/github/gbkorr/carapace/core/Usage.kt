package io.github.gbkorr.carapace.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/*
 * Plan usage and per-browser limits:
 *  - One server-wide reading of the plan's 5-hour and weekly windows: every turn's stream-json
 *    `rate_limit_event` (newest wins), and between turns, when the reading is stale and someone is
 *    looking, the `anthropic-ratelimit-unified-*` headers of a 1-token Haiku request (the probe).
 *  - A browser's use of the 5-hour window comes from its own turns' cost (prompted turns and its
 *    sessions' background-report turns) since the window started, converted to percent with a
 *    cost-per-percent rate learned from how the reading moves against Carapace's own spending.
 *    Usage outside Carapace (the owner's other Claude apps) only shows in the plan's total.
 *  - Each browser's share: adaptive (100 % split among the browsers that ran a turn in the past
 *    5 hours, the one asking included) or a fixed percentage; refused at share − [MARGIN]. A
 *    "browser" is a paired device (its client id comes in the pairing cookie); scripts that send
 *    the token with their own `X-Carapace-Client` header (the device tests) aren't counted in the
 *    split, so a test run doesn't shrink the devices' shares for 5 hours.
 * Pure apart from [UsageTracker]'s file; the probe's HTTP request is the app's (ServerService).
 */

/** One window of a reading: `utilization` as a fraction (0.23 = 23 %), when it resets (ms), its status. */
data class UsageWindow(val utilization: Double, val resetsAt: Long, val status: String?) {
    val percent: Double get() = utilization * 100
    /** The window has reset since the reading (its use starts again from 0). */
    fun over(now: Long) = resetsAt in 1..now
    /** Anthropic refuses requests in this window until it resets. */
    fun rejected(now: Long) = !over(now) && (status == "rejected" || utilization >= 1.0)

    fun toJson(): JSONObject = JSONObject().put("utilization", utilization).put("resetsAt", resetsAt).put("status", status)

    companion object {
        fun fromJson(o: JSONObject?): UsageWindow? = o?.let {
            if (!it.has("utilization")) null
            else UsageWindow(it.optDouble("utilization", 0.0), it.optLong("resetsAt"), it.optStringOrNull("status"))
        }
    }
}

/** The plan's windows as last read ([source]: "turn" from a stream, "probe" from the headers). */
data class UsageReading(
    val at: Long,
    val source: String,
    val fiveHour: UsageWindow?,
    val sevenDay: UsageWindow?,
    /** The overall status (`allowed`, `allowed_warning`, `rejected`). */
    val status: String?,
) {
    fun toJson(): JSONObject = JSONObject().put("at", at).put("source", source)
        .put("fiveHour", fiveHour?.toJson() ?: JSONObject.NULL).put("sevenDay", sevenDay?.toJson() ?: JSONObject.NULL)
        .put("status", status)

    companion object {
        fun fromJson(o: JSONObject?): UsageReading? = o?.let {
            UsageReading(it.optLong("at"), it.optString("source", "turn"),
                UsageWindow.fromJson(it.optJSONObject("fiveHour")), UsageWindow.fromJson(it.optJSONObject("sevenDay")),
                it.optStringOrNull("status")).takeIf { r -> r.fiveHour != null || r.sevenDay != null }
        }

        private fun secondsToMs(v: Long) = if (v in 1 until 100_000_000_000L) v * 1000 else v

        /**
         * A stream-json `rate_limit_event`'s `rate_limit_info` (Claude Code 2.1.358):
         * `unifiedWindows.five_hour` / `.seven_day` = `{utilization (fraction), resetsAt (s), status}`,
         * `status` overall. Without `unifiedWindows` (older versions), the top-level `utilization` of
         * the window `rateLimitType` names. Null if it has no window.
         */
        fun fromRateLimitInfo(info: JSONObject, at: Long): UsageReading? {
            val wins = info.optJSONObject("unifiedWindows")
            fun win(o: JSONObject?): UsageWindow? = o?.takeIf { it.has("utilization") }?.let {
                UsageWindow(it.optDouble("utilization", 0.0), secondsToMs(it.optLong("resetsAt")), it.optStringOrNull("status"))
            }
            var five = win(wins?.optJSONObject("five_hour"))
            var seven = win(wins?.optJSONObject("seven_day"))
            if (wins == null && info.has("utilization")) {
                val w = win(info)
                when (info.optStringOrNull("rateLimitType")) {
                    "five_hour" -> five = w
                    "seven_day" -> seven = w
                }
            }
            if (five == null && seven == null) return null
            return UsageReading(at, "turn", five, seven, info.optStringOrNull("status"))
        }

        /**
         * The `anthropic-ratelimit-unified-*` response headers (names in lower case):
         * `5h-utilization` (fraction), `5h-reset` (s), `5h-status`, the same for `7d`, and `status`.
         */
        fun fromHeaders(h: Map<String, String>, at: Long): UsageReading? {
            fun win(p: String): UsageWindow? {
                val u = h["anthropic-ratelimit-unified-$p-utilization"]?.trim()?.toDoubleOrNull() ?: return null
                val reset = h["anthropic-ratelimit-unified-$p-reset"]?.trim()?.toLongOrNull() ?: 0
                return UsageWindow(u, secondsToMs(reset), h["anthropic-ratelimit-unified-$p-status"]?.trim())
            }
            val five = win("5h")
            val seven = win("7d")
            if (five == null && seven == null) return null
            return UsageReading(at, "probe", five, seven, h["anthropic-ratelimit-unified-status"]?.trim())
        }
    }
}

/**
 * How many dollars of cost-equivalent (`costUSD`) move the 5-hour window by one percentage point.
 * Measured: ~$0.15–0.20 on Pro; Max plans are larger. Learned from samples: the reading's
 * movement against Carapace's own spending between two readings of one window, over at least
 * [MIN_POINTS] points (readings are whole percents). Usage outside Carapace moves the reading
 * without Carapace spending, so a sample can only come out too low, never too high (apart from
 * rounding): the estimate is the 75th percentile of the samples with the default counted twice,
 * so a few low samples don't drag it down and a plan with a larger window lifts it quickly.
 * Clamped to [MIN, MAX].
 */
class CostRate(samples: List<Double> = emptyList()) {
    private val samples = ArrayList(samples.takeLast(KEEP))
    fun samples(): List<Double> = samples.toList()

    fun add(sample: Double) {
        if (sample.isNaN() || sample <= 0) return
        samples += sample
        while (samples.size > KEEP) samples.removeAt(0)
    }

    fun clear() = samples.clear()

    val estimate: Double get() {
        val all = (samples + listOf(DEFAULT, DEFAULT)).sorted()
        val pos = 0.75 * (all.size - 1)
        val lo = all[pos.toInt()]
        val hi = all[minOf(pos.toInt() + 1, all.size - 1)]
        return (lo + (hi - lo) * (pos - pos.toInt())).coerceIn(MIN, MAX)
    }

    companion object {
        /** Pro's measured rate: about $0.17 per point. */
        const val DEFAULT = 0.17
        const val MIN = 0.05
        const val MAX = 10.0
        const val KEEP = 30
        /** A sample needs the reading to have moved at least this many points (whole-percent readings). */
        const val MIN_POINTS = 3
    }
}

/** A finished turn's cost, for its browser's use: [end] (ms) decides the window it counts in. */
data class TurnCost(val client: String, val end: Long, val cost: Double)

/** Why a prompt is refused for usage: the browser's own share, or the plan as a whole. */
enum class UsageBlock { DEVICE, PLAN }

/** A browser's standing in the current 5-hour window. */
data class BrowserUsage(
    val client: String,
    /** Its turns' cost since the window started. */
    val costUsd: Double,
    val turns: Int,
    /** That cost in percent of the 5-hour window (at most the plan's own percent). */
    val percent: Double,
    /** Its share (percent of the window), and the limit it's refused at (share − margin). */
    val share: Double,
    val limit: Double,
    val lastTurn: Long?,
) {
    val blocked: Boolean get() = percent >= limit
}

/** The per-browser math (pure; [UsageTracker] holds the state). */
object UsageMath {
    const val HOUR = 3_600_000L
    const val WINDOW_MS = 5 * HOUR
    /** Points kept back below a browser's share: a turn that's running when the limit is reached finishes, and one can move ~1 %. */
    const val MARGIN = 2.0

    /**
     * When the current 5-hour window started: its `resetsAt` − 5 h while the reading's window
     * lasts; after it reset, the reset time (everything since is in the new window); without a
     * reading, the past 5 hours. Never earlier than 5 hours ago.
     */
    fun windowStart(now: Long, reading: UsageReading?): Long {
        val rolling = now - WINDOW_MS
        val fh = reading?.fiveHour?.takeIf { it.resetsAt > 0 } ?: return rolling
        return maxOf(rolling, if (fh.resetsAt > now) fh.resetsAt - WINDOW_MS else fh.resetsAt)
    }

    /**
     * The browsers that count for the adaptive share: those that ran a turn in the past 5 hours,
     * and [asking] (a browser that only looks doesn't shrink everyone's share). [isBrowser]: only
     * paired devices count (not scripts with their own client header).
     */
    fun activeBrowsers(now: Long, turns: List<TurnCost>, asking: String?, isBrowser: (String) -> Boolean = { true }): Set<String> {
        val since = now - WINDOW_MS
        val out = turns.filter { it.end >= since && isBrowser(it.client) }.mapTo(LinkedHashSet()) { it.client }
        if (asking != null) out += asking
        return out
    }

    /** A browser's share in percent: the fixed one, or 100 split among [active] browsers. */
    fun share(settings: Settings, active: Int): Double =
        if (settings.usageShareFixed) settings.usageSharePercent.toDouble() else 100.0 / maxOf(1, active)

    /** The plan's 5-hour percent now as far as we know: the reading, plus what Carapace spent since. */
    fun planPercentNow(now: Long, reading: UsageReading?, turns: List<TurnCost>, rate: Double): Double? {
        val fh = reading?.fiveHour ?: return null
        if (fh.over(now)) return null
        return fh.percent + turns.filter { it.end > reading.at }.sumOf { it.cost } / rate
    }

    fun browser(client: String, now: Long, reading: UsageReading?, turns: List<TurnCost>, rate: Double, settings: Settings,
                isBrowser: (String) -> Boolean = { true }): BrowserUsage {
        val start = windowStart(now, reading)
        val mine = turns.filter { it.client == client && it.end >= start }
        val cost = mine.sumOf { it.cost }
        var pct = cost / rate
        // Its turns are part of the plan's movement, so never more than the plan's own percent.
        planPercentNow(now, reading, turns, rate)?.let { pct = minOf(pct, it) }
        val share = share(settings, activeBrowsers(now, turns, client, isBrowser).size)
        return BrowserUsage(client, cost, mine.size, pct, share, share - MARGIN, turns.filter { it.client == client }.maxOfOrNull { it.end })
    }

    /** The plan refuses requests now: the window that does (five_hour first), or null. */
    fun planBlocked(now: Long, reading: UsageReading?): Pair<String, UsageWindow>? {
        reading ?: return null
        reading.fiveHour?.takeIf { it.rejected(now) }?.let { return "five_hour" to it }
        reading.sevenDay?.takeIf { it.rejected(now) }?.let { return "seven_day" to it }
        return null
    }

    /** Whether [client] may start a turn now: null, or why not. */
    fun check(client: String, now: Long, reading: UsageReading?, turns: List<TurnCost>, rate: Double, settings: Settings,
              isBrowser: (String) -> Boolean = { true }): UsageBlock? {
        if (planBlocked(now, reading) != null) return UsageBlock.PLAN
        return if (browser(client, now, reading, turns, rate, settings, isBrowser).blocked) UsageBlock.DEVICE else null
    }
}

/**
 * The server's usage state: the last reading, the cost-per-percent rate, the recent turns' costs
 * (rebuilt from the stats files at start: [load]). Persisted in `files/host/usage.json` (the
 * reading, the rate's samples and the sample in the making, the paired devices). Thread-safe.
 */
class UsageTracker(
    private val file: File?,
    private val settings: () -> Settings,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    /**
     * A reading for the statistics (StatsStore.appendUsage; the admin page's usage chart): called
     * when a window's percent or reset time differs from the last one recorded, so a new window's
     * first reading (its reset) is always recorded.
     */
    private val record: (JSONObject) -> Unit = {},
) {
    private val lock = Any()
    private var reading: UsageReading? = null
    private val rate = CostRate()
    private val turns = ArrayList<TurnCost>()
    /**
     * The reading a rate sample starts from (its window's `resetsAt` and percent) and Carapace's
     * spending since. Persisted, so a sample in the making survives a restart: the reading moves a
     * few points over many turns, often more than one server run (each device test restarts it).
     */
    private class Anchor(val resetsAt: Long, val percent: Double, var cost: Double = 0.0) {
        fun toJson(): JSONObject = JSONObject().put("resetsAt", resetsAt).put("percent", percent).put("costUsd", cost)
        companion object {
            fun fromJson(o: JSONObject?): Anchor? = o?.takeIf { it.has("resetsAt") && it.has("percent") }?.let {
                Anchor(it.optLong("resetsAt"), it.optDouble("percent", 0.0), it.optDouble("costUsd", 0.0).takeIf { c -> !c.isNaN() && c >= 0 } ?: 0.0)
            }
        }
    }
    private var anchor: Anchor? = null
    /** What was last recorded for the statistics ([record]), persisted so a restart doesn't repeat it. */
    private var recorded: JSONObject? = null
    private var lastProbe = 0L
    private val remotes = HashMap<String, String>()
    /** Paired devices (client ids that came in the pairing cookie) → when last seen; persisted. */
    private val browsers = HashMap<String, Long>()
    private var browsersSaved = 0L
    private val isBrowser: (String) -> Boolean = { it in browsers }

    init {
        try {
            if (file != null && file.isFile) {
                val o = JSONObject(file.readText())
                reading = UsageReading.fromJson(o.optJSONObject("reading"))
                o.optJSONArray("samples")?.let { a -> for (i in 0 until a.length()) rate.add(a.optDouble(i)) }
                anchor = Anchor.fromJson(o.optJSONObject("anchor"))
                recorded = o.optJSONObject("recorded")
                o.optJSONObject("browsers")?.let { b -> for (k in b.keys()) browsers[k] = b.optLong(k) }
            }
        } catch (e: Exception) { log("usage: couldn't read ${file?.name}: $e") }
    }

    /** The last [UsageMath.WINDOW_MS] of turns from the stats (`turns` records), after a start. */
    fun load(records: JSONArray) = synchronized(lock) {
        val since = clock() - UsageMath.WINDOW_MS
        for (i in 0 until records.length()) {
            val r = records.optJSONObject(i) ?: continue
            val client = r.optStringOrNull("client") ?: continue
            val end = r.optLong("start") + r.optLong("durationMs", 0)
            if (end >= since) turns += TurnCost(client, end, r.optDouble("costUsd", 0.0).takeIf { !it.isNaN() } ?: 0.0)
        }
    }

    /** A finished turn (from the session manager's stats record). */
    fun noteTurn(client: String?, end: Long, cost: Double): Unit = synchronized(lock) {
        if (client == null) return
        val c = if (cost.isNaN() || cost < 0) 0.0 else cost
        turns += TurnCost(client, end, c)
        prune()
        anchor?.let { if (c > 0) { it.cost += c; save() } }
    }

    /** A new reading (a turn's rate_limit_event, or the probe): newest wins; feeds the rate. */
    fun noteReading(r: UsageReading) = synchronized(lock) {
        val old = reading
        if (old != null && r.at < old.at) return
        reading = r
        r.fiveHour?.let { fh ->
            val a = anchor
            if (a == null || a.resetsAt != fh.resetsAt || fh.percent < a.percent) {
                anchor = Anchor(fh.resetsAt, fh.percent)
            } else {
                val points = fh.percent - a.percent
                if (points >= CostRate.MIN_POINTS - 1e-6) {
                    val cost = a.cost
                    // Only Carapace's spending explains a sample; none means the movement was all outside usage.
                    if (cost > 0) {
                        rate.add(cost / points)
                        log("usage: rate sample $${"%.3f".format(cost / points)}/point (${"%.0f".format(points)} points, $${"%.3f".format(cost)}); estimate $${"%.3f".format(rate.estimate)}")
                    }
                    anchor = Anchor(fh.resetsAt, fh.percent)
                }
            }
        }
        recordReading(r)
        save()
    }

    /** [record]s [r] if a window's percent or reset differs from the last recorded reading. */
    private fun recordReading(r: UsageReading) {
        fun pct(w: UsageWindow?): Any = w?.let { Math.round(it.percent * 100) / 100.0 } ?: JSONObject.NULL
        fun reset(w: UsageWindow?): Any = w?.resetsAt?.takeIf { it > 0 } ?: JSONObject.NULL
        val key = JSONObject().put("five", pct(r.fiveHour)).put("fiveResetsAt", reset(r.fiveHour))
            .put("week", pct(r.sevenDay)).put("weekResetsAt", reset(r.sevenDay))
        val last = recorded
        // Numbers compared as numbers (a reloaded 21.0 reads back as 21).
        fun same(a: Any?, b: Any?) = if (a is Number && b is Number) a.toDouble() == b.toDouble() else a?.toString() == b?.toString()
        if (last != null && key.keys().asSequence().all { same(last.opt(it), key.opt(it)) }) return
        recorded = key
        try { record(JSONObject(key.toString()).put("time", r.at).put("source", r.source)) } catch (e: Exception) { log("usage: couldn't record: $e") }
    }

    /** From a stream-json rate_limit_event's `rate_limit_info`. */
    fun noteRateLimitInfo(info: JSONObject) {
        UsageReading.fromRateLimitInfo(info, clock())?.let { noteReading(it) }
    }

    /** Signed in or out: perhaps another account (another plan), so the reading and the rate start over. */
    fun accountChanged() = synchronized(lock) {
        reading = null
        anchor = null
        rate.clear()
        save()
    }

    /**
     * [client] came with the pairing cookie: a paired device, which counts in the adaptive split
     * (scripts sending their own client header don't). Saved at most once a minute.
     */
    fun noteBrowser(client: String) = synchronized(lock) {
        val now = clock()
        val first = browsers.put(client, now) == null
        if (first || now - browsersSaved > 60_000) save()
    }

    /** The browser's address as last seen (for the admin page's list). */
    fun noteRemote(client: String, remote: String?) { if (remote != null) synchronized(lock) { remotes[client] = remote } }

    /**
     * Whether to probe now: the reading is older than [STALE_MS] (or missing), and the last probe
     * was at least [PROBE_EVERY_MS] ago. True claims the slot (call it only when someone looks).
     */
    fun claimProbe(): Boolean = synchronized(lock) {
        val now = clock()
        val r = reading
        if (r != null && now - r.at < STALE_MS) return false
        if (now - lastProbe < PROBE_EVERY_MS) return false
        lastProbe = now
        true
    }

    fun check(client: String): UsageBlock? = synchronized(lock) {
        UsageMath.check(client, clock(), reading, turns, rate.estimate, settings(), isBrowser)
    }

    fun reading(): UsageReading? = synchronized(lock) { reading }
    fun rate(): Double = synchronized(lock) { rate.estimate }

    /** GET /api/usage for [client] (and the refusals' `usage`). */
    fun browserJson(client: String): JSONObject = synchronized(lock) {
        val now = clock()
        val st = settings()
        val est = rate.estimate
        val b = UsageMath.browser(client, now, reading, turns, est, st, isBrowser)
        val active = UsageMath.activeBrowsers(now, turns, client, isBrowser).size
        readingJson(now).put("you", JSONObject()
            .put("percent", b.percent).put("costUsd", b.costUsd).put("turns", b.turns)
            .put("share", b.share).put("limit", b.limit).put("fixed", st.usageShareFixed).put("browsers", active)
            .put("windowStart", UsageMath.windowStart(now, reading)).put("blocked", b.blocked))
    }

    /** The admin status's `usage`: the reading, the rate, and every browser with a turn in the window or the past 5 hours. */
    fun adminJson(): JSONObject = synchronized(lock) {
        val now = clock()
        val st = settings()
        val est = rate.estimate
        val start = UsageMath.windowStart(now, reading)
        val clients = turns.filter { it.end >= minOf(start, now - UsageMath.WINDOW_MS) }.map { it.client }.distinct()
        val arr = JSONArray()
        clients.map { UsageMath.browser(it, now, reading, turns, est, st, isBrowser) }.sortedByDescending { it.costUsd }.forEach { b ->
            arr.put(JSONObject().put("client", b.client).put("remote", remotes[b.client]).put("browser", isBrowser(b.client)).put("percent", b.percent)
                .put("costUsd", b.costUsd).put("turns", b.turns).put("share", b.share).put("limit", b.limit)
                .put("blocked", b.blocked).put("lastTurn", b.lastTurn))
        }
        readingJson(now).put("browsers", arr).put("samples", rate.samples().size)
            .put("fixed", st.usageShareFixed).put("windowStart", start)
    }

    private fun readingJson(now: Long): JSONObject {
        val r = reading
        fun win(w: UsageWindow?) = w?.let {
            JSONObject().put("percent", if (it.over(now)) 0.0 else it.percent).put("resetsAt", it.resetsAt)
                .put("status", if (it.over(now)) "allowed" else it.status).put("over", it.over(now))
        } ?: JSONObject.NULL
        val blocked = UsageMath.planBlocked(now, r)
        return JSONObject()
            .put("fiveHour", win(r?.fiveHour)).put("sevenDay", win(r?.sevenDay))
            .put("at", r?.at ?: JSONObject.NULL).put("source", r?.source ?: JSONObject.NULL)
            .put("stale", r == null || now - r.at >= STALE_MS)
            .put("ratePerPercent", rate.estimate)
            .put("plan", if (blocked == null) JSONObject.NULL else JSONObject().put("window", blocked.first).put("resetsAt", blocked.second.resetsAt))
            .put("now", now)
    }

    private fun prune() {
        val since = clock() - UsageMath.WINDOW_MS - UsageMath.HOUR
        turns.removeAll { it.end < since }
    }

    private fun save() {
        val f = file ?: return
        browsersSaved = clock()
        // Devices not seen for 30 days are forgotten (they'd count again after their next call).
        browsers.entries.removeAll { browsersSaved - it.value > 30L * 24 * UsageMath.HOUR }
        try {
            writeAtomically(f, JSONObject().put("reading", reading?.toJson() ?: JSONObject.NULL)
                .put("samples", JSONArray(rate.samples())).put("anchor", anchor?.toJson() ?: JSONObject.NULL)
                .put("recorded", recorded ?: JSONObject.NULL).put("browsers", JSONObject(browsers as Map<*, *>)).toString())
        } catch (e: Exception) { log("usage: couldn't save: $e") }
    }

    companion object {
        /** A reading older than this is refreshed by the probe when someone looks. */
        const val STALE_MS = 10 * 60_000L
        /** The probe at most this often. */
        const val PROBE_EVERY_MS = 5 * 60_000L
        /** The probe's request: 1 output token of Haiku, ~$0.00004. */
        const val PROBE_URL = "https://api.anthropic.com/v1/messages"
        const val PROBE_MODEL = "claude-haiku-5-5"
        fun probeBody(model: String = PROBE_MODEL): String = JSONObject().put("model", model).put("max_tokens", 1)
            .put("system", "You are Claude Code, Anthropic's official CLI for Claude.")
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))).toString()
    }
}
