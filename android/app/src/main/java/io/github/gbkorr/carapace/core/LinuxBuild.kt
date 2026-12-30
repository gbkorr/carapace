package io.github.gbkorr.carapace.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.concurrent.thread

/** Runs rootfs/bootstrap/guest.sh in a tree under the app's fake-root proot (Proot.setupCommand). */
interface GuestRunner {
    /**
     * Runs `guest.sh [step]` with [root] as `/` and [stage] (the staged APK files) at `/mnt/stage`,
     * every stdout line to [onLine]; returns the exit code. When [cancelled] turns true the proot
     * is killed (and the result is negative).
     */
    fun run(root: File, stage: File, step: String, onLine: (String) -> Unit, cancelled: () -> Boolean): Int
}

/** The seed in the APK (rootfs/bootstrap/seed.sh): the Debian tree builds start from. */
interface Seed {
    /** /etc/carapace-seed.json of the seed: {snapshot, built, …}. */
    fun info(): JSONObject
    /** Verifies the seed (its SHA-256 from the build) and unpacks it into [dir] (empty or missing); throws if it's bad. */
    fun unpack(dir: File, cancelled: () -> Boolean, progress: (done: Long, total: Long) -> Unit)
}

/**
 * `files/host/linux.json`: what the builds and updates of the Linux system last did, so a build
 * resumes after the app is killed and the admin page can show the last update while the server
 * is stopped. Two sections: `build` (LinuxBuilder) and `update` (LinuxUpdater).
 */
class LinuxStateFile(private val file: File) {
    @Synchronized fun get(section: String): JSONObject? = read().optJSONObject(section)

    @Synchronized fun put(section: String, value: JSONObject?) {
        val all = read()
        if (value == null) all.remove(section) else all.put(section, value)
        writeAtomically(file, all.toString(1))
    }

    @Synchronized fun update(section: String, f: (JSONObject) -> Unit) {
        val o = get(section) ?: JSONObject()
        f(o)
        put(section, o)
    }

    private fun read(): JSONObject = try {
        if (file.isFile) JSONObject(file.readText()) else JSONObject()
    } catch (e: Exception) { JSONObject() }
}

/**
 * The Linux system's directories (android/README.md → The Linux system), all in `files/`:
 *
 * ```
 * rootfs        the system: built here from the seed, upgraded in place, never moved
 * ```
 *
 * The agent's binary ([agentPath]: Claude Code's `opt/claude/claude`, OpenCarapace's
 * `opt/opencode/opencode`) isn't part of a build: a Reinstall keeps it aside ([agentKept]) while
 * the tree is deleted and puts it back into the fresh one.
 */
class RootfsLayout(val files: File, val agentPath: String = CLAUDE) {
    val rootfs = File(files, "rootfs")
    val agentKept = File(files, "linux/agent.kept")

    fun present(dir: File = rootfs) = File(dir, "usr/bin").isDirectory || File(dir, "bin/sh").exists()
    fun agent(dir: File = rootfs) = File(dir, agentPath)

    companion object {
        const val CLAUDE = "opt/claude/claude"
        fun exists(f: File) = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
}

/**
 * Builds the Linux system on the phone from the seed (android/README.md → The Linux
 * system), **in place**: a first install and a Reinstall are the same build,
 * started as soon as it's needed (no system at server start, a system that fails its check, the
 * owner's Reinstall), and it works like crash recovery: [quiesce] first (Claude Code no longer
 * offered: prompts refused, its processes ended), the broken tree deleted (Claude Code kept
 * aside), the seed unpacked at `rootfs`, guest.sh's `build` step (apt-get install of packages.txt
 * from deb.debian.org, build.sh's hooks), Claude Code put back, the check, [onInstalled]. The
 * tree never moves, so the hard links proot's link2symlink fakes (absolute host paths into the
 * tree's `/.l2s/`) stay valid.
 *
 * Resumable: `rootfs` and `files/host/linux.json` survive a kill; running the build again
 * (Retry, or the next server start: [startup]) skips the seed once it's unpacked and reruns
 * guest.sh, which finishes an interrupted dpkg run and keeps finished downloads. "Start over"
 * deletes the tree and begins again. Until a build finishes the system counts as missing
 * ([unfinished]).
 */
class LinuxBuilder(
    private val layout: RootfsLayout,
    private val state: LinuxStateFile,
    private val seed: Seed,
    /** Stages the APK's files for guest.sh (packages.txt, hooks, files) with this /etc/carapace-rootfs.json, in a folder of its [name]. */
    private val stage: (name: String, info: JSONObject) -> File,
    private val runner: GuestRunner,
    private val freeBytes: () -> Long,
    /** Before the tree is touched: nothing may run in it any more (blocking). */
    private val quiesce: () -> Unit,
    /** Runs in a tree (a test session): null if it works, else the problem. */
    private val check: (root: File) -> String?,
    /** The new system passed its check. */
    private val onInstalled: () -> Unit = {},
    /** The hash of the staged files (LinuxUpdater compares it later). */
    private val filesHash: () -> String = { "" },
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val job = JobState(clock)
    @Volatile private var worker: Thread? = null
    private val cancelled = { job.cancelRequested }

    /** The stored state, for the admin page: {kind, status, reason, startedAt, finishedAt, message, …} or null. */
    fun stored(): JSONObject? = state.get(SECTION)

    /** A build was begun and hasn't finished (running, failed, stopped, or interrupted by a kill): the system counts as missing. */
    fun unfinished(): Boolean = stored()?.let { it.str("status") != DONE } ?: false

    /**
     * Starts (or resumes) a build; [reason] for the log and the page. [startOver]: from the seed
     * again even if an unfinished build could resume. Null if started, else why not.
     */
    fun start(startOver: Boolean = false, reason: String? = null): String? {
        if (!job.begin("preparing")) return "the Linux system is already being built"
        val before = stored()
        if (startOver || before == null || before.str("status") == DONE) {
            val kind = if (layout.present()) REINSTALL else INSTALL
            state.put(SECTION, JSONObject().put("kind", kind).put("status", RUNNING).put("startedAt", clock())
                .put("reason", reason ?: JSONObject.NULL).put("seeded", false))
        } else {
            state.update(SECTION) { it.put("status", RUNNING).put("message", JSONObject.NULL).put("resumedAt", clock()) }
        }
        val b = stored()!!
        log("linux: ${b.str("kind")}${if (b.has("resumedAt")) " resumed" else ""}${reason?.let { ": $it" } ?: ""}")
        job.put("kind", b.str("kind"))
        job.put("reason", b.str("reason").ifEmpty { null })
        job.put("resumed", b.has("resumedAt"))
        job.put("buildStartedAt", b.optLong("startedAt"))
        worker = thread(name = "carapace-linux-build", isDaemon = true) { run() }
        return null
    }

    fun cancel(): Boolean = job.cancel()

    /**
     * Server start: no system → install it; an unfinished build (failed, or interrupted by a kill)
     * resumes; one the owner stopped waits for Retry.
     */
    fun startup() {
        val b = stored()
        when {
            b != null && b.str("status") == STOPPED -> {}
            b != null && b.str("status") != DONE -> start(reason = "resuming the unfinished build")
            !layout.present() -> start(reason = "there's no Linux system")
        }
    }

    private fun run() {
        try {
            job.step("stopping", "ending Claude Code")
            quiesce()
            val b = stored() ?: JSONObject()
            build(b)
            job.step("checking", "starting a test session in the new system")
            val problem = try { check(layout.rootfs) } catch (e: Exception) { e.message ?: e.toString() }
            if (problem != null) throw IOException("the new system failed its check: $problem")
            val message = if (b.str("kind") == REINSTALL) "Reinstalled." else "Installed."
            state.update(SECTION) { it.put("status", DONE).put("message", message).put("finishedAt", clock()).remove("seeded") }
            job.finish(JobState.DONE, message)
            log("linux: $message")
            onInstalled()
        } catch (e: DownloadCancelled) {
            state.update(SECTION) { it.put("status", STOPPED).put("message", "Stopped.").put("finishedAt", clock()) }
            job.finish(JobState.CANCELLED, "Stopped. Retry carries on where it stopped.")
        } catch (e: Exception) {
            val msg = e.message ?: e.toString()
            log("linux: build failed: $msg")
            state.update(SECTION) { it.put("status", FAILED).put("message", msg).put("finishedAt", clock()) }
            job.finish(JobState.FAILED, msg)
        }
    }

    /** The old tree deleted and the seed unpacked (unless that's done), then guest.sh's build step. */
    private fun build(b: JSONObject) {
        val seeded = b.optBoolean("seeded") && layout.present()
        if (!seeded) {
            if (RootfsLayout.exists(layout.rootfs)) {
                job.step("deleting", "the old system")
                val agent = layout.agent()
                if (agent.isFile && !layout.agentKept.exists()) {
                    layout.agentKept.parentFile?.mkdirs()
                    if (!agent.renameTo(layout.agentKept)) log("linux: couldn't keep the agent's binary aside")
                }
                Trees.delete(layout.rootfs.toPath())
            }
            FreeSpace.problem(freeBytes(), BUILD_BYTES, "building the Linux system")?.let { throw IOException(it) }
            job.step("unpacking", "the seed")
            seed.unpack(layout.rootfs, cancelled) { d, t -> job.progress(d, t) }
            if (cancelled()) throw DownloadCancelled()
            if (layout.agentKept.isFile) {
                layout.agent().parentFile?.mkdirs()
                if (!layout.agentKept.renameTo(layout.agent())) log("linux: couldn't put the agent's binary back")
            }
            state.update(SECTION) { it.put("seeded", true) }
        } else {
            FreeSpace.problem(freeBytes(), RESUME_BYTES, "building the Linux system")?.let { throw IOException(it) }
        }
        val staged = stage("build", buildInfo(b))
        val p = AptProgress()
        job.step("starting")
        val rc = runner.run(layout.rootfs, staged, "build", { line -> p.line(line); publish(p) }, cancelled)
        if (cancelled()) throw DownloadCancelled()
        if (rc != 0 || !p.done) throw IOException(failure(p, rc))
    }

    private fun publish(p: AptProgress) {
        val phase = p.phase ?: return
        if (job.phase() != phase) job.step(phase)
        // Before the download there's nothing to measure: an indeterminate bar.
        if (phase in AptProgress.UNMEASURED) job.progress(0, -1) else job.progress((p.overall() * 10).toLong(), 1000)
        job.put("download", p.downloadPercent.toInt())
        job.put("install", p.installPercent.toInt())
        job.put("current", p.current)
    }

    private fun buildInfo(b: JSONObject): JSONObject {
        val s = try { seed.info() } catch (e: Exception) { JSONObject() }
        val started = b.optLong("startedAt", clock())
        return JSONObject()
            .put("name", "carapace-rootfs")
            .put("version", Dates.ymd(started))
            .put("built", Dates.iso(started))
            .put("builder", "phone")
            .put("suite", "trixie").put("arch", "arm64")
            .put("mirror", MIRROR)
            .put("snapshot", JSONObject.NULL)
            .put("seed", JSONObject().put("snapshot", s.opt("snapshot") ?: JSONObject.NULL).put("built", s.opt("built") ?: JSONObject.NULL))
            .put("upgraded", JSONObject.NULL)
            .put("filesHash", filesHash())
    }

    fun toJson(): JSONObject = job.toJson().put("stored", stored() ?: JSONObject.NULL).put("resumable", !job.running() && unfinished())

    companion object {
        const val SECTION = "build"
        const val INSTALL = "install"
        const val REINSTALL = "reinstall"
        const val RUNNING = "running"
        const val FAILED = "failed"
        const val STOPPED = "stopped"
        const val DONE = "done"
        const val MIRROR = "http://deb.debian.org/debian"
        /** Peak use of a build: the tree (3.7 GiB) and apt's downloads (0.9 GB) until `apt-get clean`, measured 5.2 GiB. */
        const val BUILD_BYTES = 6L shl 30
        /** Resuming: the downloads still to come, and dpkg's room. */
        const val RESUME_BYTES = 3L shl 29

        /** The last lines of a failed guest.sh run, for the admin page. */
        fun failure(p: AptProgress, rc: Int): String {
            val what = p.error ?: "the build stopped (exit $rc)"
            val detail = (p.errors.takeLast(3) + p.log.filter { it.startsWith("E:") || it.contains("rror") }.takeLast(3)).distinct()
            return if (detail.isEmpty()) what else "$what: ${detail.joinToString("; ").take(600)}"
        }
    }
}

/** Dates for /etc/carapace-rootfs.json and the admin page (UTC). */
object Dates {
    private fun fmt(p: String) = java.text.SimpleDateFormat(p, java.util.Locale.ROOT).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    fun iso(ms: Long): String = fmt("yyyy-MM-dd'T'HH:mm:ss'Z'").format(java.util.Date(ms))
    fun ymd(ms: Long): String = fmt("yyyyMMdd").format(java.util.Date(ms))
}

/** A JSON array of strings. */
internal fun jsonStrings(items: List<String>) = JSONArray().also { a -> items.forEach { a.put(it) } }

/** A string value, "" when it's missing or null (Android's optString gives "null" for JSON null). */
internal fun JSONObject.str(key: String): String = if (!has(key) || isNull(key)) "" else optString(key)
