package io.github.gbkorr.carapace.core

import org.json.JSONObject
import java.io.File

/**
 * Debian's updates, applied in place (android/README.md → The Linux system):
 * with Claude Code's check (server start, then daily: [UpdateLoop], Debian first), guest.sh's
 * `check` step runs `apt-get update` and lists what `dist-upgrade` (and packages.txt's names not
 * installed yet) would install. With something to do it waits for a moment with no running turn
 * (at most [turnWaitMs]; in-place upgrades don't disturb running programs, the spike showed, so
 * it doesn't wait forever), then runs `upgrade` (dist-upgrade, the new names, autoremove, the
 * hooks, `apt-get clean`) in the live tree. When only the APK's managed files changed (a new app
 * version) it runs `refresh` (the hooks). Afterwards the app's check runs, and at the first run
 * after a server start it runs before anything else. A system that fails it is reinstalled at
 * once ([onBroken]: crash recovery). A killed upgrade is finished by the next
 * run (guest.sh's recover).
 */
class LinuxUpdater(
    private val layout: RootfsLayout,
    private val state: LinuxStateFile,
    private val builder: LinuxBuilder,
    private val stage: (name: String, info: JSONObject) -> File,
    private val runner: GuestRunner,
    private val filesHash: () -> String,
    private val readInfo: (File) -> JSONObject?,
    /** Turns running or queued now. */
    private val turnsBusy: () -> Int,
    private val check: (root: File) -> String?,
    /** The system failed the check: reinstall it (called after this run finished). */
    private val onBroken: (problem: String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val turnWaitMs: Long = 30 * 60_000L,
) : Periodic {
    override val name = "linux"
    val job = JobState(clock)

    @Volatile override var nextAt: Long = 0
        private set
    /** The check runs at the first update run after a server start, before apt. */
    @Volatile private var checkedSinceStart = false

    /** One check (and upgrade if needed); blocking. Returns the record it stored. */
    override fun runOnce(): JSONObject {
        val r = try { attempt() } catch (e: Exception) {
            record(clock(), "failed", message = e.message ?: e.toString())
        }
        val result = r.str("result")
        nextAt = clock() + if (result == "failed" || result == "skipped") RETRY_MS else DAILY_MS
        if (job.running()) job.finish(if (result == "failed") JobState.FAILED else JobState.DONE, r.str("message").ifEmpty { result })
        log("linux update: $result${r.optInt("packages").takeIf { it > 0 }?.let { " ($it packages)" } ?: ""}${r.str("message").takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""}")
        r.str("checkProblem").takeIf { it.isNotEmpty() && result != "skipped" }?.let { onBroken(it) }
        return r
    }

    private fun attempt(): JSONObject {
        val started = clock()
        if (!layout.present()) return record(started, "skipped", message = "no Linux system yet", keep = true)
        if (builder.job.running() || builder.unfinished()) return record(started, "skipped", message = "the Linux system is being built", keep = true)
        if (!job.begin("checking")) return record(started, "skipped", message = "an update is running", keep = true)
        if (!checkedSinceStart) {
            checkedSinceStart = true
            job.step("checking", "starting a test session")
            safeCheck()?.let { return record(started, "broken", message = "the system failed its check", checkProblem = it) }
        }
        val info = readInfo(layout.rootfs) ?: JSONObject()
        val hash = filesHash()
        val staged = stage("update", JSONObject(info.toString())
            .put("mirror", LinuxBuilder.MIRROR)
            .put("upgraded", Dates.iso(started)).put("filesHash", hash))

        val p = AptProgress()
        val rc = runner.run(layout.rootfs, staged, "check", { p.line(it); publish(p) }, { false })
        if (rc != 0 || !p.done) return record(started, "failed", message = "checking for updates: " + LinuxBuilder.failure(p, rc))
        val pending = p.inst.toList()
        val filesChanged = info.str("filesHash") != hash
        if (pending.isEmpty() && !filesChanged) return record(started, "up_to_date")

        job.step("waiting", "for running turns to finish")
        val until = clock() + turnWaitMs
        while (turnsBusy() > 0 && clock() < until) sleep(10_000)
        val waited = turnsBusy() > 0

        val step = if (pending.isEmpty()) "refresh" else "upgrade"
        job.step("starting", step)
        job.put("packages", pending.size)
        val u = AptProgress()
        val urc = runner.run(layout.rootfs, staged, step, { u.line(it); publish(u) }, { false })
        val failed = if (urc != 0 || !u.done) LinuxBuilder.failure(u, urc) else null
        job.step("checking", "starting a test session")
        val problem = safeCheck()
        val result = when {
            failed != null -> "failed"
            pending.isEmpty() -> "refreshed"
            else -> "upgraded"
        }
        return record(started, result, pending, message = failed ?: if (waited) "started while a turn was still running (waited ${turnWaitMs / 60_000} min)" else null,
            checkProblem = problem, upgraded = failed == null && pending.isNotEmpty())
    }

    private fun safeCheck(): String? = try { check(layout.rootfs) } catch (e: Exception) { e.message ?: e.toString() }

    private fun publish(p: AptProgress) {
        val phase = p.phase ?: return
        if (job.phase() != phase) job.step(phase)
        // Before the download there's nothing to measure: an indeterminate bar.
        if (phase in AptProgress.UNMEASURED) job.progress(0, -1) else job.progress((p.overall() * 10).toLong(), 1000)
        job.put("download", p.downloadPercent.toInt())
        job.put("install", p.installPercent.toInt())
        job.put("current", p.current)
    }

    /**
     * Stores the result in `linux.json` → `update`: {checkedAt, result (up_to_date, upgraded,
     * refreshed, broken, failed, skipped), seconds, packages, names (the first 30), message, checkProblem
     * (the app's check; null when it passed), upgradedAt/upgradedPackages (the
     * last real upgrade)}. A skip ([keep]) leaves the last real result and only notes the skip.
     */
    private fun record(started: Long, result: String, pending: List<AptProgress.Inst> = emptyList(), message: String? = null,
                       checkProblem: String? = null, keep: Boolean = false, upgraded: Boolean = false): JSONObject {
        val now = clock()
        val o = JSONObject()
        state.update(SECTION) { u ->
            if (keep) { u.put("skipped", message).put("skippedAt", now); o.put("result", result).put("message", message); return@update }
            u.remove("skipped"); u.remove("skippedAt")
            u.put("checkedAt", now).put("result", result).put("seconds", (now - started) / 1000)
                .put("packages", pending.size)
                .put("names", jsonStrings(pending.take(30).map { "${it.name} ${it.to}" }))
                .put("message", message ?: JSONObject.NULL)
            if (result != "up_to_date") u.put("checkProblem", checkProblem ?: JSONObject.NULL)
            if (upgraded) u.put("upgradedAt", now).put("upgradedPackages", pending.size)
            for (k in u.keys()) o.put(k, u.get(k))
        }
        return o
    }

    /** The last result for the admin page, with the job and when the next check is due. */
    fun toJson(): JSONObject = (state.get(SECTION) ?: JSONObject()).put("nextAt", nextAt).put("job", job.toJson())

    /** A system that was just built counts as checked: the next check is a day later. */
    fun builtNow() {
        nextAt = clock() + DAILY_MS
        state.update(SECTION) { it.put("checkedAt", clock()).put("result", "up_to_date").put("packages", 0).put("checkProblem", JSONObject.NULL).put("message", JSONObject.NULL) }
    }

    companion object {
        const val SECTION = "update"
        const val DAILY_MS = 24 * 3_600_000L
        const val RETRY_MS = 3_600_000L
    }
}
