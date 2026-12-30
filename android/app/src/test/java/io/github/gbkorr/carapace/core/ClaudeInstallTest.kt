package io.github.gbkorr.carapace.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * The Claude Code installer against a fake downloads.claude.ai. gzip stands in for zstd (the
 * decompressor is injected), and the `--version` probe reads the "binary"'s first line.
 */
class ClaudeInstallTest {
    @get:Rule val tmp = TemporaryFolder()
    private val base = "https://dl.example/claude-code-releases"
    private val http = FakeHttp()
    private lateinit var l: RootfsLayout
    private val installed = CopyOnWriteArrayList<String>()
    private var free = 10L shl 30
    private val probes = CopyOnWriteArrayList<String>()

    private fun binary(v: String) = ("$v (Claude Code)\n").toByteArray() + Random(v.hashCode()).nextBytes(200_000)
    private fun gz(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    private fun release(v: String, zst: Boolean = true, badZst: Boolean = false, badPlain: Boolean = false) {
        val bin = binary(v)
        val z = gz(bin)
        http.put("$base/$v/linux-arm64/claude", bin)
        http.put("$base/$v/manifest.json", """{"version":"$v","platforms":{"linux-arm64":{"binary":"claude",
            "checksum":"${if (badPlain) "0".repeat(64) else Sha256.of(bin.inputStream())}","size":${bin.size}}}}""")
        if (zst) {
            http.put("$base/$v/linux-arm64/claude.zst", z)
            http.put("$base/$v/manifest.zst.json", """{"version":"$v","platforms":{"linux-arm64":{"binary":"claude.zst",
                "checksum":"${if (badZst) "0".repeat(64) else Sha256.of(z.inputStream())}","size":${z.size}}}}""")
        }
    }

    @Before fun setUp() {
        l = RootfsLayout(tmp.root)
        File(l.rootfs, "usr/bin").mkdirs()
        http.put("$base/latest", "2.1.358\n")
        http.put("$base/stable", "2.1.352\n")
        release("2.1.358")
        release("2.1.352")
    }

    private fun installer(unzstd: ((java.io.InputStream) -> java.io.InputStream)? = { GZIPInputStream(it) }, versionFile: File? = null) = ClaudeInstaller(
        l, File(tmp.root, "download/claude"), http, UrlPolicy(false), { free },
        versionProbe = { guest ->
            probes += guest
            val f = File(l.rootfs, guest.removePrefix("/"))
            if (!f.isFile) throw IllegalStateException("not found")
            f.inputStream().bufferedReader().readLine()
        },
        unzstd = unzstd, onInstalled = { installed += it }, base = base, versionFile = versionFile,
    )

    private fun await(j: JobState) {
        val until = System.currentTimeMillis() + 10_000
        while (j.running() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertFalse(j.running())
    }

    @Test fun checkAndInstallTheCompressedBinary() {
        val c = installer()
        assertNull(c.installedVersion())
        assertEquals("2.1.358", c.check("latest"))
        val st = c.statusJson("latest")
        assertEquals(false, st.getBoolean("installed"))
        assertEquals("2.1.358", st.getString("latest"))
        assertNull(c.start("latest"))
        await(c.job)
        assertEquals(c.job.toJson().toString(), JobState.DONE, c.job.phase())
        assertArrayEquals(binary("2.1.358"), l.agent().readBytes())
        assertTrue(l.agent().canExecute())
        assertFalse(File(l.rootfs, "opt/claude/claude.new").exists())
        assertEquals("zst", c.job.toJson().getString("downloaded"))
        assertEquals(listOf("2.1.358"), installed)
        assertEquals("/opt/claude/claude.new", probes.last())
        assertTrue(File(tmp.root, "download/claude").listFiles()!!.isEmpty())
        assertEquals("2.1.358", c.installedVersion())
        val after = c.statusJson("latest")
        assertEquals(false, after.getBoolean("updateAvailable"))
        assertTrue(http.requests.none { it.first.endsWith("/linux-arm64/claude") })
    }

    @Test fun updateFromStableToLatestReplacesTheFile() {
        val c = installer()
        c.start("stable"); await(c.job)
        assertEquals("2.1.352", c.installedVersion())
        c.check("latest")
        assertEquals(true, c.statusJson("latest").getBoolean("updateAvailable"))
        // A running process keeps its file: the old inode stays readable after the rename.
        val held = l.agent().inputStream()
        c.start("latest"); await(c.job)
        assertEquals("2.1.358", c.installedVersion())
        assertEquals("2.1.352 (Claude Code)", held.bufferedReader().readLine())
        held.close()
    }

    @Test fun theProbedVersionIsKeptForThePageWithoutTheServer() {
        val vf = File(tmp.root, "host/claude-version.json")
        val c = installer(versionFile = vf)
        c.start("stable"); await(c.job)
        assertEquals("2.1.352", c.installedVersion())
        assertEquals("2.1.352", ClaudeInstaller.storedVersion(vf, l.agent()))
        // A new process (the app restarted) reads it without probing.
        val n = probes.size
        assertEquals("2.1.352", installer(versionFile = vf).installedVersion())
        assertEquals(n, probes.size)
        // Another binary (an update): the kept version no longer applies.
        c.start("latest"); await(c.job)
        assertEquals("2.1.358", c.installedVersion())
        assertEquals("2.1.358", ClaudeInstaller.storedVersion(vf, l.agent()))
        l.agent().setLastModified(l.agent().lastModified() - 5000)
        assertNull(ClaudeInstaller.storedVersion(vf, l.agent()))
        assertNull(ClaudeInstaller.storedVersion(null, l.agent()))
    }

    @Test fun badZstFallsBackToThePlainBinary() {
        release("2.1.358", badZst = true)
        val c = installer()
        c.start("latest"); await(c.job)
        assertEquals(JobState.DONE, c.job.phase())
        assertEquals("plain", c.job.toJson().getString("downloaded"))
        assertArrayEquals(binary("2.1.358"), l.agent().readBytes())
    }

    @Test fun withoutZstdPlainDownload() {
        val c = installer(unzstd = null)
        c.start("latest"); await(c.job)
        assertEquals("plain", c.job.toJson().getString("downloaded"))
        assertTrue(http.requests.none { it.first.contains("zst") })
    }

    @Test fun badChecksumLeavesTheInstalledOneAlone() {
        val c = installer(unzstd = null)
        c.start("stable"); await(c.job)
        release("2.1.358", zst = false, badPlain = true)
        c.start("latest"); await(c.job)
        assertEquals(JobState.FAILED, c.job.phase())
        assertTrue(c.job.toJson().getString("message").contains("SHA-256"))
        assertEquals("2.1.352", c.installedVersion())
        assertFalse(File(l.rootfs, "opt/claude/claude.new").exists())
        assertTrue(File(tmp.root, "download/claude").listFiles()!!.isEmpty())
    }

    @Test fun aBinaryThatSaysAnotherVersionIsRefused() {
        val c = installer(unzstd = null)
        // The manifest says 2.1.358, the file says 2.1.000.
        val bin = binary("2.1.000")
        http.put("$base/2.1.358/linux-arm64/claude", bin)
        http.put("$base/2.1.358/manifest.json", """{"version":"2.1.358","platforms":{"linux-arm64":{"checksum":"${Sha256.of(bin.inputStream())}","size":${bin.size}}}}""")
        c.start("latest"); await(c.job)
        assertEquals(JobState.FAILED, c.job.phase())
        assertTrue(c.job.toJson().getString("message").contains("expected 2.1.358"))
        assertFalse(l.agent().exists())
        assertTrue(installed.isEmpty())
    }

    @Test fun droppedDownloadResumesOnRetry() {
        val c = installer(unzstd = null)
        http.dropAfter["$base/2.1.358/linux-arm64/claude"] = 100_000
        c.start("latest"); await(c.job)
        assertEquals(JobState.FAILED, c.job.phase())
        assertEquals(100_000L, File(tmp.root, "download/claude/claude-2.1.358.part").length())
        c.start("latest"); await(c.job)
        assertEquals(JobState.DONE, c.job.phase())
        assertEquals(100_000L, http.requests.last { it.first.endsWith("/claude") }.second)
    }

    @Test fun autoUpdateInstallsUpdatesAndRetriesAfterAFailure() {
        var now = 1_000_000L
        var rootfs = false
        val c = installer(unzstd = null)
        val auto = ClaudeAutoUpdate(c, { rootfs }, { "stable" }, clock = { now })
        // No Linux system yet: nothing to do, retried in an hour (a finished build also starts it).
        assertEquals("skipped", auto.runOnce().result)
        assertEquals(now + ClaudeAutoUpdate.RETRY_MS, auto.nextAt)
        rootfs = true
        // Nothing installed: the first install.
        val first = auto.runOnce()
        assertEquals("installed", first.result)
        assertEquals("2.1.352", c.installedVersion())
        assertEquals(now + ClaudeAutoUpdate.DAILY_MS, auto.nextAt)
        assertEquals("up_to_date", auto.runOnce().result)
        // A newer version whose download is bad: the installed binary stays, retried in an hour.
        http.put("$base/stable", "2.1.358\n")
        release("2.1.358", zst = false, badPlain = true)
        now += 10
        val bad = auto.runOnce()
        assertEquals("failed", bad.result)
        assertTrue(bad.message!!.contains("SHA-256"))
        assertEquals("2.1.352", c.installedVersion())
        assertFalse(File(l.rootfs, "opt/claude/claude.new").exists())
        assertEquals(now + ClaudeAutoUpdate.RETRY_MS, auto.nextAt)
        // Fixed upstream: the next try updates.
        release("2.1.358", zst = false)
        assertEquals("updated", auto.runOnce().result)
        assertEquals("2.1.358", c.installedVersion())
        assertEquals("updated", auto.toJson().getString("result"))
        // The channel can't be reached: failed, nothing changes.
        http.put("$base/stable", "garbage")
        assertEquals("failed", auto.runOnce().result)
        assertEquals("2.1.358", c.installedVersion())
    }

    @Test fun refusals() {
        assertEquals("unknown channel: nightly", installer().start("nightly"))
        free = 1L shl 20
        val c = installer()
        c.start("latest"); await(c.job)
        assertTrue(c.job.toJson().getString("message").contains("not enough free space"))
        Trees.delete(l.rootfs.toPath())
        assertEquals("install the Linux system first", installer().start("latest"))
    }
}
