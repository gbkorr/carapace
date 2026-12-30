package io.github.gbkorr.carapace

import android.content.res.AssetManager
import android.os.StatFs
import io.github.gbkorr.carapace.core.ClaudeAutoUpdate
import io.github.gbkorr.carapace.core.AgentInstaller
import io.github.gbkorr.carapace.core.JobState
import io.github.gbkorr.carapace.core.DownloadCancelled
import io.github.gbkorr.carapace.core.GuestRunner
import io.github.gbkorr.carapace.core.HttpUrlSource
import io.github.gbkorr.carapace.core.LinuxBuilder
import io.github.gbkorr.carapace.core.LinuxStateFile
import io.github.gbkorr.carapace.core.LinuxUpdater
import io.github.gbkorr.carapace.core.LoginFlow
import io.github.gbkorr.carapace.core.ModelCatalogStore
import io.github.gbkorr.carapace.core.RootfsLayout
import io.github.gbkorr.carapace.core.Seed
import io.github.gbkorr.carapace.core.SessionManager
import io.github.gbkorr.carapace.core.Sha256
import io.github.gbkorr.carapace.core.TarExtractor
import io.github.gbkorr.carapace.core.Trees
import io.github.gbkorr.carapace.core.UpdateLoop
import io.github.gbkorr.carapace.core.UrlPolicy
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The Linux system (built and updated on the phone from the APK's seed: core/LinuxBuild.kt,
 * core/LinuxUpdate.kt) and Claude Code (core/ClaudeInstall.kt) with the app's assets, proot,
 * HTTP, free space, test sessions, zstd, and the session manager, which stops offering Claude
 * Code while the system is (re)installed (android/README.md → The Linux system, Claude Code).
 */
class SystemSetup(
    private val paths: Paths,
    private val assets: AssetManager,
    private val manager: SessionManager,
    private val login: LoginFlow,
    private val catalog: ModelCatalogStore,
    /** Claude Code's release channel (settings: claudeChannel). */
    private val channel: () -> String,
    private val log: (String) -> Unit,
) {
    val layout = RootfsLayout(paths.files, Backends.current.binaryPath)
    private val http = HttpUrlSource("carapace/${BuildConfig.VERSION_NAME}")
    private val policy = UrlPolicy(allowLoopbackHttp = false)
    private val freeBytes = { StatFs(paths.files.path).availableBytes }
    private val linuxDir = File(paths.files, "linux")
    private val state = LinuxStateFile(File(paths.host, "linux.json"))

    private val seed = AssetSeed(assets)
    private val runner = ProotGuestRunner(paths, File(linuxDir, "logs"))
    private val filesHash by lazy { stageHash(assets) }

    val builder: LinuxBuilder = LinuxBuilder(
        layout, state, seed, stage = { name, info -> stage(name, info) }, runner, freeBytes,
        quiesce = { quiesce() },
        check = { checkRootfs(it) },
        onInstalled = {
            updater.builtNow()
            manager.exitMaintenance()
            // Claude Code was kept aside and put back (or a first install has none): check it now.
            updates.kick("claude")
        },
        filesHash = { filesHash },
        log = log,
    )

    val updater: LinuxUpdater = LinuxUpdater(
        layout, state, builder, stage = { name, info -> stage(name, info) }, runner,
        filesHash = { filesHash }, readInfo = { readInfo(it) },
        turnsBusy = { manager.counts().let { it.optInt("running") + it.optInt("queued") } },
        // Twice before it counts: a reinstall takes 20 minutes.
        check = { root -> checkRootfs(root)?.let { log("linux: check failed ($it): once more"); checkRootfs(root) } },
        onBroken = { problem -> builder.start(reason = "the system failed its check: $problem") },
        log = log,
    )

    /** The agent's installer (Claude Code's; null for a backend with nothing to install: OpenCarapace's stub). */
    val claude: AgentInstaller? = Backends.current.installer(paths, InstallerDeps(
        layout, http, policy, freeBytes,
        probe = { probe(it, 60) },
        unzstd = zstd(),
        onInstalled = { v ->
            // A new Claude Code may know other models: ask it (free, a few seconds).
            thread(name = "carapace-models", isDaemon = true) { catalog.refresh() }
            log("${Backends.current.agentName}: $v installed; model list refresh started")
        },
        log = log,
    ))

    val claudeAuto: ClaudeAutoUpdate? = claude?.let { ClaudeAutoUpdate(it, { ready() }, channel, log = log) }

    /** Debian first, then Claude Code: at server start, then daily. */
    val updates: UpdateLoop = UpdateLoop(listOfNotNull(updater, claudeAuto))

    /** A Linux system is there and no build of it is unfinished: Claude Code can be offered. */
    fun ready(): Boolean = layout.present() && !builder.unfinished()

    /**
     * Startup: with no ready system Claude Code isn't offered and the build
     * starts (or resumes; one the owner stopped waits for Retry); the updates started.
     */
    fun startup() {
        claude?.cleanupInterrupted()
        if (!ready()) manager.enterMaintenance(REINSTALLING)
        builder.startup()
        updates.start()
    }

    fun stop() {
        updates.stop()
        builder.cancel()
        claude?.cancel()
    }

    fun statusJson(channel: String): JSONObject {
        val info = readInfo(layout.rootfs)
        return JSONObject()
            .put("rootfs", JSONObject()
                .put("present", layout.present())
                .put("ready", ready())
                .put("info", info ?: JSONObject.NULL)
                .put("freeBytes", freeBytes())
                .put("job", builder.toJson())
                .put("update", updater.toJson()))
            .put("claude", claude?.statusJson(channel)?.put("auto", claudeAuto?.toJson())
                ?: JSONObject().put("installed", false).put("version", JSONObject.NULL).put("job", JobState().toJson())
                    .put("auto", JSONObject.NULL).put("unavailable", Backends.current.unavailable))
            .put("maintenance", manager.maintenance != null)
    }

    /** The admin page's Reinstall, Retry and Start over: the build starts now (not while an update runs). */
    fun reinstall(startOver: Boolean): String? {
        if (updater.job.running()) return "the Linux system is being updated: try again in a few minutes"
        return builder.start(startOver = startOver, reason = if (builder.unfinished()) "Retry" else "the owner's Reinstall")
    }

    /**
     * Before a build touches the tree: Claude Code no longer offered (prompts refused, turns
     * interrupted, its processes ended), a sign-in and Claude Code's install cancelled, and a
     * moment (at most a minute) for them, the model discovery and an update to finish.
     */
    private fun quiesce() {
        manager.enterMaintenance(REINSTALLING)
        login.cancel()
        claude?.cancel()
        val until = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < until && (claude?.job?.running() == true || updater.job.running() || catalog.refreshing ||
                login.snapshot().optString("state") in ACTIVE_LOGIN)) Thread.sleep(500)
    }

    /** A check of Debian's updates now (the admin page's Try now after a failure). */
    fun updateNow(): String? {
        if (updater.job.running()) return "an update is running"
        if (builder.job.running() || builder.unfinished()) return "the Linux system is being built"
        updates.kick("linux")
        return null
    }

    // ---- staging the APK's files for guest.sh ----

    /** Copies `assets/linux/stage/` to `files/linux/stage-<name>/` and writes its carapace-rootfs.json. */
    private fun stage(name: String, info: JSONObject): File {
        val dir = File(linuxDir, "stage-$name")
        if (dir.exists()) Trees.delete(dir.toPath())
        copyAssets(assets, STAGE_ASSETS, dir)
        val exec = try { assets.open("$STAGE_ASSETS/executables.txt").bufferedReader().readLines() } catch (e: IOException) { emptyList() }
        for (rel in exec.map { it.trim() }.filter { it.isNotEmpty() }) File(dir, rel).setExecutable(true, false)
        File(dir, "files/carapace-rootfs.json").writeText(info.toString(1) + "\n")
        return dir
    }

    /**
     * The new tree works for a session: a test session (uid 1000, the usual isolation, no token)
     * in [root] finds the tools sessions need and the managed settings; dpkg's database is
     * consistent. (Claude Code is checked by its installer.)
     */
    private fun checkRootfs(root: File): String? {
        val out = try {
            probe(listOf("/bin/bash", "-c",
                "id -u; for c in env bash script python3 node npm git curl rg gcc chromium; do command -v \$c >/dev/null || echo missing:\$c; done; " +
                    "test -r ${Backends.current.managedConfig} || echo missing:managed-config; " +
                    "python3 -c 'import numpy' 2>/dev/null || echo missing:numpy; " +
                    "test -z \"\$(dpkg --audit 2>&1)\" || echo missing:dpkg-consistent; echo carapace-ok"), 120, root)
        } catch (e: Exception) { return e.message ?: e.toString() }
        val lines = out.lines().map { it.trim() }
        if ("carapace-ok" !in lines) return "the test session didn't finish: ${out.takeLast(300)}"
        if (lines.firstOrNull() != "1000") return "the test session didn't run as uid 1000"
        lines.filter { it.startsWith("missing:") }.takeIf { it.isNotEmpty() }?.let { m -> return m.joinToString { it.removePrefix("missing:") } + " missing" }
        return null
    }

    /** Runs [command] in a throwaway session (`sessions/check-<random>`) in [root]: its output, or throws on a non-zero exit. */
    fun probe(command: List<String>, timeoutS: Long, root: File = layout.rootfs): String {
        if (!layout.present(root)) throw IllegalStateException("no Linux system")
        val id = CHECK_PREFIX + ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        try {
            val p = Proot.sessionCommand(paths, id, command, withOauthToken = false, rootfs = root).redirectErrorStream(true).start()
            p.outputStream.close()
            val out = StringBuilder()
            val reader = thread(isDaemon = true, name = "carapace-probe") {
                try { p.inputStream.bufferedReader().forEachLine { synchronized(out) { if (out.length < 16_384) out.appendLine(it) } } } catch (e: Exception) {}
            }
            if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) {
                Processes.killHard(p)
                throw IllegalStateException("timed out")
            }
            reader.join(2000)
            val text = synchronized(out) { out.toString() }.replace(Regex("sk-ant-[A-Za-z0-9_-]*"), "[redacted]")
            if (p.exitValue() != 0) throw IllegalStateException("exit ${p.exitValue()}: ${text.trim().takeLast(300)}")
            return text
        } finally {
            try { Trees.delete(File(paths.sessions, id).toPath()) } catch (e: Exception) {}
        }
    }

    /** guest.sh under the fake-root proot, its stdout line by line; the stage at /mnt/stage, logs at /mnt/out. */
    class ProotGuestRunner(private val paths: Paths, private val logs: File) : GuestRunner {
        override fun run(root: File, stage: File, step: String, onLine: (String) -> Unit, cancelled: () -> Boolean): Int {
            logs.mkdirs()
            val mounts = listOf(File(root, "mnt/stage"), File(root, "mnt/out"))
            mounts.forEach { it.mkdirs() }
            val p = Proot.setupCommand(paths, listOf("/bin/sh", "/mnt/stage/guest.sh", step), root = root,
                binds = listOf(stage to "/mnt/stage", logs to "/mnt/out")).redirectErrorStream(true).start()
            p.outputStream.close()
            val watcher = thread(isDaemon = true, name = "carapace-guest-cancel") {
                try {
                    while (p.isAlive) { if (cancelled()) { Processes.killHard(p); break }; Thread.sleep(500) }
                } catch (e: InterruptedException) {}
            }
            try {
                p.inputStream.bufferedReader().forEachLine { onLine(it) }
            } catch (e: IOException) { }
            val rc = p.waitFor()
            watcher.interrupt()
            mounts.forEach { it.delete() }
            return if (cancelled()) -1 else rc
        }
    }

    /**
     * The seed in the APK (`assets/linux/seed.tar.xz`, rootfs/bootstrap/seed.sh), checked against
     * the SHA-256 the build recorded (BuildConfig.SEED_SHA256, from rootfs/bootstrap/seed.sha256),
     * unpacked by TarExtractor (hard links → copies, no setuid).
     */
    class AssetSeed(private val assets: AssetManager) : Seed {
        override fun info(): JSONObject = JSONObject(assets.open(SEED_INFO).bufferedReader().readText())

        override fun unpack(dir: File, cancelled: () -> Boolean, progress: (Long, Long) -> Unit) {
            val md = MessageDigest.getInstance("SHA-256")
            assets.open(SEED).use { input ->
                val b = ByteArray(1 shl 16)
                while (true) { val n = input.read(b); if (n < 0) break; md.update(b, 0, n) }
            }
            val got = Sha256.hex(md.digest())
            if (got != BuildConfig.SEED_SHA256) throw IOException("the seed in the app doesn't match its SHA-256 (got $got): reinstall the app")
            // Stored uncompressed in the APK (build.gradle: noCompress), so its length is known.
            val total = try { assets.openFd(SEED).use { it.length } } catch (e: IOException) { -1L }
            assets.open(SEED).use { raw ->
                val counting = object : FilterInputStream(BufferedInputStream(raw, 1 shl 16)) {
                    var n = 0L
                    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) { n += it; progress(n, total) } }
                }
                val tar = BufferedInputStream(XZInputStream(counting), 1 shl 20)
                TarExtractor(dir.toPath(), cancelled).extract(tar)
                val sink = ByteArray(1 shl 16)
                while (tar.read(sink) >= 0) { /* to the end: xz checks its index */ }
            }
            if (cancelled()) throw DownloadCancelled()
        }
    }

    companion object {
        const val CHECK_PREFIX = "check-"
        const val SEED = "linux/seed.tar.xz"
        const val SEED_INFO = "linux/seed.json"
        const val STAGE_ASSETS = "linux/stage"
        const val REINSTALLING = "the Linux system is being reinstalled"
        private val ACTIVE_LOGIN = setOf("starting", "waiting_code", "submitting")

        fun removeCheckSessions(paths: Paths) {
            paths.sessions.listFiles()?.filter { it.name.startsWith(CHECK_PREFIX) }?.forEach {
                try { Trees.delete(it.toPath()) } catch (e: Exception) {}
            }
        }

        /** The tree's /etc/carapace-rootfs.json, or null (e.g. the spike's hand-made tree). */
        fun readInfo(dir: File): JSONObject? = try {
            File(dir, "etc/carapace-rootfs.json").takeIf { it.isFile && it.length() < 4096 }?.let { JSONObject(it.readText()) }
        } catch (e: Exception) { null }

        private fun copyAssets(assets: AssetManager, from: String, to: File) {
            val kids = assets.list(from) ?: emptyArray()
            if (kids.isEmpty()) {
                to.parentFile?.mkdirs()
                assets.open(from).use { i -> to.outputStream().use { o -> i.copyTo(o) } }
                return
            }
            to.mkdirs()
            for (k in kids) copyAssets(assets, "$from/$k", File(to, k))
        }

        /** SHA-256 over the staged files (names and contents, sorted), so an app update's new hooks or files are noticed. */
        private fun stageHash(assets: AssetManager): String {
            val md = MessageDigest.getInstance("SHA-256")
            fun walk(path: String) {
                val kids = assets.list(path) ?: emptyArray()
                if (kids.isEmpty()) {
                    md.update(path.toByteArray()); md.update(0)
                    try { assets.open(path).use { i -> val b = ByteArray(8192); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } } } catch (e: IOException) {}
                    return
                }
                for (k in kids.sorted()) walk("$path/$k")
            }
            walk(STAGE_ASSETS)
            return Sha256.hex(md.digest()).take(16)
        }

        /** zstd-jni's decompressor, or null if its native library doesn't load (then plain downloads). */
        private fun zstd(): ((InputStream) -> InputStream)? = try {
            com.github.luben.zstd.util.Native.load()
            val f: (InputStream) -> InputStream = { input -> com.github.luben.zstd.ZstdInputStream(input) }
            f
        } catch (e: Throwable) { null }
    }
}
