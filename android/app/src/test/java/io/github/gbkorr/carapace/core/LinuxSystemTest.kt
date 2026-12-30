package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Guest.sh's progress lines, the build (first install = Reinstall, in place, as
 * crash recovery) with resume, the in-place updates, a failed check reinstalling at once, and the
 * update order (Debian, then Claude Code). Fakes for the seed, the proot runner and the check;
 * temp dirs.
 */
class LinuxSystemTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---- AptProgress ----

    @Test fun statusLinesBecomeProgress() {
        val p = AptProgress()
        p.line("carapace:phase updating")
        assertEquals(0.0, p.overall(), 0.0)
        p.line("carapace:phase downloading")
        p.line("dlstatus:1:0.0000:Retrieving file 1 of 943")
        p.line("dlstatus:512:48.5:Retrieving file 512 of 943")
        assertEquals(48.5, p.downloadPercent, 1e-9)
        assertEquals(48.5 * 0.25, p.overall(), 1e-9)
        p.line("dlstatus:500:40:Retrieving file 500 of 943") // never goes back
        assertEquals(48.5, p.downloadPercent, 1e-9)
        p.line("carapace:phase installing")
        p.line("pmstatus:dpkg-exec:0.0000:Running dpkg")
        p.line("pmstatus:libc6:arm64:12.5:Unpacking libc6:arm64 (2.41-12)")
        assertEquals(12.5, p.installPercent, 1e-9)
        assertEquals("Unpacking libc6:arm64 (2.41-12)", p.current)
        assertEquals(25 + 12.5 * 73 / 100, p.overall(), 1e-9)
        p.line("pmerror:/var/cache/apt/archives/x.deb:13:trying to overwrite '/usr/bin/x'")
        assertEquals(listOf("/var/cache/apt/archives/x.deb: trying to overwrite '/usr/bin/x'"), p.errors)
        p.line("garbage line from somewhere")
        p.line("carapace:phase configuring")
        assertEquals(98.0, p.overall(), 0.0)
        p.line("carapace:inst libc6 2.41-12 2.41-12+deb13u1")
        p.line("carapace:inst newpkg - 1.0")
        p.line("carapace:inst libc6 2.41-12 2.41-12+deb13u1")
        assertEquals(listOf(AptProgress.Inst("libc6", "2.41-12", "2.41-12+deb13u1"), AptProgress.Inst("newpkg", null, "1.0")), p.inst)
        assertFalse(p.done)
        p.line("carapace:log E: Failed to fetch http://deb.debian.org/x  Temporary failure resolving")
        p.line("carapace:error downloading the packages failed")
        assertEquals("downloading the packages failed", p.error)
        assertTrue(LinuxBuilder.failure(p, 1).contains("Failed to fetch"))
        p.line("carapace:done")
        assertTrue(p.done)
        assertNull(AptProgress.status("pmstatus:x"))
        assertEquals(Triple("a:b", 7.0, "c:d"), AptProgress.status("pmstatus:a:b:7:c:d"))
    }

    // ---- fakes ----

    private val l by lazy { RootfsLayout(tmp.root) }
    private val state by lazy { LinuxStateFile(File(tmp.root, "host/linux.json")) }
    private var now = 1_800_000_000_000L
    private var free = 20L shl 30
    private val logs = CopyOnWriteArrayList<String>()
    private val unpacks = AtomicInteger()
    private val runs = CopyOnWriteArrayList<String>()
    private val checks = CopyOnWriteArrayList<String>()
    private var checkProblem: String? = null
    /** What the tree held when the build quiesced (Claude Code must be gone before it's touched). */
    private val quiesced = CopyOnWriteArrayList<String>()
    private val installed = AtomicInteger()
    private val staged = CopyOnWriteArrayList<JSONObject>()
    /** What a guest.sh step prints, and its exit code; it may change the tree. */
    private var script: (root: File, step: String) -> Pair<List<String>, Int> = { root, step -> ok(root, step) }

    private fun ok(root: File, step: String): Pair<List<String>, Int> {
        if (step == "build") {
            File(root, "etc").mkdirs()
            File(root, "etc/passwd").writeText("claude:x:1000:\n")
            // dpkg made a hard link: link2symlink's store and an absolute link into it.
            val store = File(root, ".l2s").apply { mkdirs() }
            val d = File(store, ".l2s.perlbug1").apply { writeText("perl") }
            File(root, "usr/bin/perlthanks").let { if (!Files.isSymbolicLink(it.toPath())) Files.createSymbolicLink(it.toPath(), d.toPath()) }
        }
        return listOf("carapace:phase downloading", "dlstatus:1:50:Retrieving file 1 of 2", "carapace:phase installing",
            "pmstatus:jq:40:Unpacking jq", "carapace:done") to 0
    }

    private val seed = object : Seed {
        override fun info() = JSONObject().put("snapshot", "20261224T000000Z").put("built", "2026-12-24T00:00:00Z")
        override fun unpack(dir: File, cancelled: () -> Boolean, progress: (Long, Long) -> Unit) {
            unpacks.incrementAndGet()
            assertFalse("unpacked into a tree that's still there", File(dir, "marker").exists())
            File(dir, "usr/bin").mkdirs()
            File(dir, "usr/bin/apt-get").writeText("apt")
            progress(10, 10)
        }
    }
    private val runner = object : GuestRunner {
        override fun run(root: File, stage: File, step: String, onLine: (String) -> Unit, cancelled: () -> Boolean): Int {
            runs += "${root.name}:$step"
            val (lines, rc) = script(root, step)
            lines.forEach(onLine)
            return if (cancelled()) -1 else rc
        }
    }
    private val stage: (String, JSONObject) -> File = { name, info -> staged += info; File(tmp.root, "stage-$name").apply { mkdirs() } }

    private fun builder() = LinuxBuilder(l, state, seed, stage, runner, { free },
        quiesce = { quiesced += (File(l.rootfs, "marker").takeIf { it.isFile }?.readText() ?: "-") },
        check = { root -> checks += root.name; checkProblem }, onInstalled = { installed.incrementAndGet() },
        filesHash = { "hash-1" }, log = { logs += it }, clock = { now })

    private fun await(j: JobState) {
        val until = System.currentTimeMillis() + 10_000
        while (j.running() && System.currentTimeMillis() < until) Thread.sleep(5)
        assertFalse("still running: ${j.toJson()}", j.running())
    }

    private fun live(marker: String, claude: String? = null) {
        File(l.rootfs, "usr/bin").mkdirs()
        File(l.rootfs, "marker").writeText(marker)
        if (claude != null) File(l.rootfs, "opt/claude").apply { mkdirs() }.resolve("claude").writeText(claude)
    }

    // ---- LinuxBuilder: in place, as crash recovery ----

    @Test fun firstInstallIsAReinstallWithNothingToDelete() {
        val b = builder()
        b.startup() // no system at server start: the build starts by itself
        await(b.job)
        assertEquals(b.job.toJson().toString(), JobState.DONE, b.job.phase())
        assertEquals(listOf("-"), quiesced)
        assertEquals(1, unpacks.get())
        assertEquals(listOf("rootfs:build"), runs)
        assertEquals(listOf("rootfs"), checks)
        assertTrue(l.present())
        assertEquals(1, installed.get())
        assertEquals("install", b.stored()!!.getString("kind"))
        assertEquals("Installed.", b.job.toJson().getString("message"))
        // Built where it lives: the faked link keeps pointing into the tree's store.
        assertEquals("perl", File(l.rootfs, "usr/bin/perlthanks").readText())
        assertTrue(Files.isSymbolicLink(File(l.rootfs, "usr/bin/perlthanks").toPath()))
        val info = staged.single()
        assertEquals("phone", info.getString("builder"))
        assertFalse(info.has("variant"))
        assertEquals("http://deb.debian.org/debian", info.getString("mirror"))
        assertEquals("20261224T000000Z", info.getJSONObject("seed").getString("snapshot"))
        assertEquals("hash-1", info.getString("filesHash"))
        assertEquals(LinuxBuilder.DONE, b.stored()!!.getString("status"))
        assertFalse(b.unfinished())
        // A ready system at the next start: nothing to do.
        builder().startup()
        assertEquals(1, unpacks.get())
    }

    @Test fun reinstallQuiescesDeletesTheTreeAndKeepsClaudeCode() {
        live("old", claude = "claude-bin")
        val b = builder()
        assertNull(b.start(reason = "the owner's Reinstall"))
        await(b.job)
        assertEquals(b.job.toJson().toString(), JobState.DONE, b.job.phase())
        assertEquals(listOf("old"), quiesced) // before the tree was touched
        assertEquals("reinstall", b.stored()!!.getString("kind"))
        assertEquals("the owner's Reinstall", b.stored()!!.getString("reason"))
        assertEquals("Reinstalled.", b.job.toJson().getString("message"))
        assertFalse(File(l.rootfs, "marker").exists()) // the old tree is gone
        assertEquals("claude-bin", l.agent().readText()) // kept aside and put back
        assertFalse(l.agentKept.exists())
        assertEquals(listOf("rootfs:build"), runs)
        assertEquals(1, installed.get())
    }

    @Test fun aFailedBuildResumesWithoutTheSeedAndStartOverBeginsAgain() {
        script = { _, _ -> listOf("carapace:phase downloading", "carapace:log E: Failed to fetch http://deb.debian.org/…",
            "carapace:error downloading the packages failed") to 1 }
        val b = builder()
        assertNull(b.start())
        await(b.job)
        assertEquals(JobState.FAILED, b.job.phase())
        assertTrue(b.job.toJson().getString("message").contains("downloading the packages failed"))
        assertTrue(b.unfinished()) // the system counts as missing
        assertTrue(b.toJson().getBoolean("resumable"))
        assertEquals(LinuxBuilder.FAILED, b.stored()!!.getString("status"))
        // The next server start resumes a failed build: the seed isn't unpacked again.
        script = { root, step -> ok(root, step) }
        b.startup()
        await(b.job)
        assertEquals(JobState.DONE, b.job.phase())
        assertEquals(1, unpacks.get())
        assertTrue(b.job.toJson().getBoolean("resumed"))
        assertEquals(listOf("rootfs:build", "rootfs:build"), runs)
        // Start over unpacks the seed again.
        assertNull(b.start(startOver = true))
        await(b.job)
        assertEquals(2, unpacks.get())
    }

    @Test fun aBuildKilledMidwayResumesAtStartup() {
        // Killed in dpkg: linux.json says running, the seed was unpacked.
        File(l.rootfs, "usr/bin").mkdirs()
        state.put(LinuxBuilder.SECTION, JSONObject().put("kind", "reinstall").put("status", "running").put("startedAt", now).put("seeded", true))
        val b = builder()
        assertTrue(b.unfinished())
        b.startup()
        await(b.job)
        assertEquals(JobState.DONE, b.job.phase())
        assertEquals(0, unpacks.get())
        assertEquals(listOf("rootfs:build"), runs)
        // Killed while the old tree was being deleted, Claude Code already aside: deleted again, Claude Code back.
        live("half-deleted")
        l.agentKept.parentFile!!.mkdirs(); l.agentKept.writeText("claude-bin")
        state.put(LinuxBuilder.SECTION, JSONObject().put("kind", "reinstall").put("status", "running").put("startedAt", now).put("seeded", false))
        val b2 = builder()
        b2.startup()
        await(b2.job)
        assertEquals(JobState.DONE, b2.job.phase())
        assertEquals(1, unpacks.get())
        assertFalse(File(l.rootfs, "marker").exists())
        assertEquals("claude-bin", l.agent().readText())
    }

    @Test fun aStoppedBuildWaitsForRetryAndAFailedCheckStaysUnfinished() {
        var started = 0
        script = { root, step -> started++; Thread.sleep(200); ok(root, step) }
        val b = builder()
        assertNull(b.start())
        while (started == 0) Thread.sleep(5)
        assertTrue(b.cancel())
        await(b.job)
        assertEquals(JobState.CANCELLED, b.job.phase())
        assertEquals(LinuxBuilder.STOPPED, b.stored()!!.getString("status"))
        val b2 = builder()
        b2.startup()
        assertFalse(b2.job.running())
        assertTrue(b2.unfinished())
        // Retry resumes it; the new system fails its check: failed, still unfinished, not installed.
        checkProblem = "python3 missing"
        assertNull(b2.start())
        await(b2.job)
        assertEquals(JobState.FAILED, b2.job.phase())
        assertTrue(b2.job.toJson().getString("message").contains("python3 missing"))
        assertTrue(b2.unfinished())
        assertEquals(0, installed.get())
    }

    @Test fun notEnoughSpaceFailsBeforeUnpacking() {
        free = 2L shl 30
        val b = builder()
        assertNull(b.start())
        await(b.job)
        assertEquals(JobState.FAILED, b.job.phase())
        assertTrue(b.job.toJson().getString("message").contains("not enough free space"))
        assertEquals(0, unpacks.get())
    }

    // ---- LinuxUpdater ----

    private var turns = 0
    private val broken = CopyOnWriteArrayList<String>()
    private fun updater(b: LinuxBuilder = builder()) = LinuxUpdater(l, state, b, stage, runner, filesHash = { "hash-1" },
        readInfo = { dir -> File(dir, "etc/carapace-rootfs.json").takeIf { it.isFile }?.let { JSONObject(it.readText()) } },
        turnsBusy = { turns }, check = { root -> checks += root.name; checkProblem },
        onBroken = { broken += it; b.start(reason = "the system failed its check: $it") }, log = { logs += it },
        clock = { now }, sleep = { now += it; if (turns > 0) turns-- }, turnWaitMs = 30 * 60_000L)

    private fun liveInfo(hash: String) {
        live("live")
        File(l.rootfs, "etc").mkdirs()
        File(l.rootfs, "etc/carapace-rootfs.json").writeText(JSONObject().put("version", "20261225").put("built", "x").put("filesHash", hash).toString())
    }

    @Test fun nothingToDoIsUpToDate() {
        val u = updater()
        assertEquals("skipped", u.runOnce().getString("result"))
        assertEquals(now + LinuxUpdater.RETRY_MS, u.nextAt)
        liveInfo("hash-1")
        script = { _, step -> listOf("carapace:phase updating", "carapace:phase checking", "carapace:done") to 0 }
        val r = u.runOnce()
        assertEquals("up_to_date", r.getString("result"))
        assertEquals(listOf("rootfs:check"), runs)
        assertEquals(now + LinuxUpdater.DAILY_MS, u.nextAt)
        assertEquals("up_to_date", state.get("update")!!.getString("result"))
        assertEquals(listOf("rootfs"), checks) // the first run after a server start checks the system
        u.runOnce()
        assertEquals(listOf("rootfs"), checks) // later ones only after a change
        assertTrue(broken.isEmpty())
    }

    @Test fun pendingUpdatesWaitForTurnsThenUpgradeInPlace() {
        liveInfo("hash-1")
        turns = 3
        script = { _, step ->
            (if (step == "check") listOf("carapace:inst libc6 2.41-12 2.41-12+deb13u1", "carapace:inst openssl 3.5.1-1 3.5.4-1", "carapace:done")
            else listOf("carapace:phase downloading", "carapace:phase installing", "carapace:done")) to 0
        }
        val r = updater().runOnce()
        assertEquals(r.toString(), "upgraded", r.getString("result"))
        assertEquals(2, r.getInt("packages"))
        assertEquals(listOf("rootfs:check", "rootfs:upgrade"), runs)
        assertEquals(0, turns) // it waited for them
        assertEquals(listOf("rootfs", "rootfs"), checks) // at the first run, and after the upgrade
        assertTrue(r.isNull("checkProblem"))
        assertEquals(now, r.getLong("upgradedAt"))
        assertEquals("libc6 2.41-12+deb13u1", r.getJSONArray("names").getString(0))
        // The staged /etc/carapace-rootfs.json keeps the build's facts and notes the upgrade.
        val info = staged.last()
        assertEquals("20261225", info.getString("version"))
        assertFalse(info.has("variant"))
        assertTrue(info.has("upgraded"))
    }

    @Test fun turnsThatNeverEndDontBlockTheUpgradeForever() {
        liveInfo("hash-1")
        turns = 1_000_000
        script = { _, step -> (if (step == "check") listOf("carapace:inst jq 1 2", "carapace:done") else listOf("carapace:done")) to 0 }
        val start = now
        val r = updater().runOnce()
        assertEquals("upgraded", r.getString("result"))
        assertTrue(now - start >= 30 * 60_000L)
        assertTrue(r.getString("message").contains("still running"))
    }

    @Test fun newAppFilesRefreshAndAFailedUpgradeIsReported() {
        liveInfo("hash-0") // the APK's hooks or files changed
        script = { _, step -> listOf("carapace:done") to 0 }
        assertEquals("refreshed", updater().runOnce().getString("result"))
        assertEquals(listOf("rootfs:check", "rootfs:refresh"), runs)
        // An upgrade that fails (the system still passes its check): kept for the page, retried in an hour.
        liveInfo("hash-1")
        script = { _, step -> if (step == "check") listOf("carapace:inst node 1 2", "carapace:done") to 0
            else listOf("carapace:phase installing", "pmerror:node:50:subprocess failed", "carapace:error installing the updates failed") to 1 }
        val u = updater()
        val r = u.runOnce()
        assertEquals("failed", r.getString("result"))
        assertTrue(r.getString("message").contains("installing the updates failed"))
        assertTrue(r.isNull("checkProblem"))
        assertEquals(now + LinuxUpdater.RETRY_MS, u.nextAt)
        assertFalse(r.has("upgradedAt"))
        assertTrue(broken.isEmpty())
    }

    @Test fun aSystemThatFailsItsCheckIsReinstalledAtOnce() {
        // At the first run after a server start (before apt): broken → the reinstall starts right away.
        liveInfo("hash-1")
        checkProblem = "python3 missing"
        val b = builder()
        val u = updater(b)
        val r = u.runOnce()
        assertEquals("broken", r.getString("result"))
        assertEquals(listOf("python3 missing"), broken)
        assertTrue(runs.isEmpty()) // no apt in the broken tree
        assertTrue(b.unfinished())
        checkProblem = null
        await(b.job)
        assertEquals(JobState.DONE, b.job.phase())
        assertEquals("reinstall", b.stored()!!.getString("kind"))
        assertTrue(b.stored()!!.getString("reason").contains("python3 missing"))
        assertEquals(listOf("live"), quiesced)
        // After an upgrade (the first run's check passed): the same.
        liveInfo("hash-1")
        script = { _, step -> (if (step == "check") listOf("carapace:inst libc6 1 2", "carapace:done") else listOf("carapace:done")) to 0 }
        var n = 0
        val u2 = LinuxUpdater(l, state, b, stage, runner, filesHash = { "hash-1" }, readInfo = { null }, turnsBusy = { 0 },
            check = { n++; if (n == 1) null else "libc6 broken" }, onBroken = { broken += it; b.start(reason = it) }, clock = { now })
        val r2 = u2.runOnce()
        assertEquals("upgraded", r2.getString("result"))
        assertEquals("libc6 broken", r2.getString("checkProblem"))
        assertEquals("libc6 broken", broken.last())
        await(b.job)
        assertEquals(JobState.DONE, b.job.phase())
        assertEquals(listOf("live", "live"), quiesced)
    }

    @Test fun noUpdatesWhileABuildRunsOrIsUnfinished() {
        liveInfo("hash-1")
        script = { root, step -> Thread.sleep(300); ok(root, step) }
        val b = builder()
        assertNull(b.start())
        while (b.job.phase() != "starting" && b.job.running()) Thread.sleep(2)
        assertEquals("skipped", updater(b).runOnce().getString("result"))
        assertTrue(b.cancel())
        await(b.job)
        assertTrue(b.unfinished())
        assertEquals("skipped", updater(b).runOnce().getString("result"))
    }

    // ---- the order: Debian, then Claude Code ----

    class FakePeriodic(override val name: String, var at: Long, private val order: MutableList<String>) : Periodic {
        override val nextAt get() = at
        override fun runOnce(): Any? { order += name; at = Long.MAX_VALUE; return null }
    }

    @Test fun debianUpdatesRunBeforeClaudeCode() {
        val order = mutableListOf<String>()
        val linux = FakePeriodic("linux", 0, order)
        val claude = FakePeriodic("claude", 0, order)
        val loop = UpdateLoop(listOf(linux, claude), clock = { 100 })
        // Server start: both due, Debian first.
        loop.runDue(emptySet())
        assertEquals(listOf("linux", "claude"), order)
        // A day later both are due again in the same round: same order.
        linux.at = 50; claude.at = 60
        loop.runDue(emptySet())
        assertEquals(listOf("linux", "claude", "linux", "claude"), order)
        // Only Claude Code due, or kicked (a new Linux system): only it.
        linux.at = 1000; claude.at = 1000
        assertEquals(listOf<Periodic>(), loop.due(100, emptySet()))
        assertEquals(listOf("claude"), loop.due(100, setOf("claude")).map { it.name })
        // A failing first item doesn't stop the second.
        val failing = object : Periodic {
            override val name = "linux"; override val nextAt = 0L
            override fun runOnce(): Any? { order += "boom"; throw IllegalStateException("x") }
        }
        order.clear(); claude.at = 0
        UpdateLoop(listOf(failing, claude), clock = { 100 }).runDue(emptySet())
        assertEquals(listOf("boom", "claude"), order)
    }
}
