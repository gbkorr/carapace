package io.github.gbkorr.carapace.opencode

import io.github.gbkorr.carapace.*
import io.github.gbkorr.carapace.core.*
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/**
 * OpenCode's releases on GitHub (`anomalyco/opencode`): the release API
 * gives the version (`tag_name`), and per asset its size, download URL and `digest`
 * (`sha256:…`, computed by GitHub when the asset was uploaded; the release's SHA256SUMS says the
 * same). The glibc `opencode-linux-arm64.tar.gz` holds one file, `opencode` (a Bun binary).
 */
object OpenCodeReleases {
    const val API = "https://api.github.com/repos/anomalyco/opencode/releases"
    const val ASSET = "opencode-linux-arm64.tar.gz"

    data class Release(val version: String, val url: String, val size: Long, val sha256: String)

    fun url(base: String, version: String?) = if (version == null) "$base/latest" else "$base/tags/v$version"

    /** The release API's answer → the linux-arm64 asset. Throws IllegalArgumentException if it isn't there or looks wrong. */
    fun parse(json: String): Release {
        val o = JSONObject(json)
        val version = o.optString("tag_name").removePrefix("v").takeIf { Versions.valid(it) }
            ?: throw IllegalArgumentException("no version in OpenCode's release")
        val assets = o.optJSONArray("assets") ?: throw IllegalArgumentException("no assets in OpenCode's release")
        val a = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }.firstOrNull { it.optString("name") == ASSET }
            ?: throw IllegalArgumentException("OpenCode $version has no $ASSET")
        val sha = a.optString("digest").removePrefix("sha256:").lowercase().takeIf { SHA256.matches(it) }
            ?: throw IllegalArgumentException("OpenCode $version's $ASSET has no SHA-256 digest")
        val size = a.optLong("size").takeIf { it in 1..MAX_TGZ } ?: throw IllegalArgumentException("bad size for $ASSET")
        val url = a.optString("browser_download_url").takeIf { it.startsWith("https://") } ?: throw IllegalArgumentException("no URL for $ASSET")
        return Release(version, url, size, sha)
    }

    /** `opencode --version` prints "opencode v2.6.7" (or "2.6.7"). */
    fun versionOf(out: String): String? = Regex("(?:^|\\s)v?(\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?)\\b").find(out)?.groupValues?.get(1)

    private val SHA256 = Regex("[0-9a-f]{64}")
    const val MAX_TGZ = 512L shl 20
    const val MAX_BINARY = 1L shl 30
}

/**
 * Installs and updates OpenCode in the Linux system at `opt/opencode/opencode` (OpenCarapace),
 * as [ClaudeInstaller] does Claude Code: the latest release (or [start]'s
 * version), the tarball resumable and checked against the release's size and SHA-256, its
 * `opencode` unpacked to `opencode.new`, a `--version` run in a test session, then a rename over
 * the old binary (running sessions keep theirs). There's one channel: [check]'s argument is ignored.
 */
class OpenCodeInstaller(
    private val layout: RootfsLayout,
    private val downloadDir: File,
    private val http: HttpSource,
    private val policy: UrlPolicy,
    private val freeBytes: () -> Long,
    private val versionProbe: (guestPath: String) -> String,
    private val onInstalled: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val api: String = OpenCodeReleases.API,
    private val clock: () -> Long = System::currentTimeMillis,
    private val versionFile: File? = null,
) : AgentInstaller {
    override val job = JobState(clock)
    private val cancelled = { job.cancelRequested }
    @Volatile private var latest: Pair<String, Long>? = null
    @Volatile private var lastCheckError: String? = null
    @Volatile private var installedCache: Triple<Long, Long, String?>? = null

    @Synchronized
    override fun installedVersion(): String? {
        val f = layout.agent()
        if (!f.isFile) return null
        installedCache?.let { if (it.first == f.length() && it.second == f.lastModified()) return it.third }
        ClaudeInstaller.storedVersion(versionFile, f)?.let { installedCache = Triple(f.length(), f.lastModified(), it); return it }
        val v = try { OpenCodeReleases.versionOf(versionProbe(GUEST_PATH)) } catch (e: Exception) { log("opencode --version: ${e.message}"); null }
        if (v != null) remember(f, v)
        return v
    }

    private fun remember(f: File, version: String) {
        installedCache = Triple(f.length(), f.lastModified(), version)
        versionFile?.let { vf ->
            try { writeAtomically(vf, JSONObject().put("version", version).put("size", f.length()).put("mtime", f.lastModified()).toString()) }
            catch (e: Exception) { log("opencode version file: $e") }
        }
    }

    private fun release(version: String?): OpenCodeReleases.Release =
        OpenCodeReleases.parse(Downloader(http, policy, cancelled).text(OpenCodeReleases.url(api, version), 4 shl 20))

    override fun check(channel: String): String {
        try {
            val r = release(null)
            latest = r.version to clock()
            lastCheckError = null
            return r.version
        } catch (e: Exception) {
            lastCheckError = e.message ?: e.toString()
            throw e
        }
    }

    override fun statusJson(channel: String): JSONObject {
        val installed = installedVersion()
        val l = latest
        val update = if (installed != null && l != null) try { Versions.compare(l.first, installed) > 0 } catch (e: Exception) { false } else null
        return JSONObject().put("installed", layout.agent().isFile).put("version", installed ?: JSONObject.NULL)
            .put("channel", "latest").put("latest", l?.first ?: JSONObject.NULL).put("checkedAt", l?.second ?: 0)
            .put("checkError", lastCheckError ?: JSONObject.NULL).put("updateAvailable", update ?: JSONObject.NULL)
            .put("job", job.toJson())
    }

    override fun start(channel: String, version: String?): String? {
        begin(version)?.let { return it }
        thread(name = "carapace-opencode-install", isDaemon = true) { runJob(version) }
        return null
    }

    override fun startBlocking(channel: String, version: String?): String? {
        begin(version)?.let { return it }
        runJob(version)
        return null
    }

    private fun begin(version: String?): String? {
        if (!layout.present()) return "install the Linux system first"
        if (version != null && !Versions.valid(version)) return "bad version: $version"
        if (!job.begin("checking", "latest")) return "an install is already running"
        return null
    }

    private fun runJob(version: String?) {
        try {
            val v = install(version)
            job.finish(JobState.DONE, "OpenCode $v installed.")
        } catch (e: DownloadCancelled) {
            downloadDir.listFiles()?.forEach { it.delete() }
            newFile().delete()
            job.finish(JobState.CANCELLED, "Cancelled.")
        } catch (e: Exception) {
            newFile().delete()
            log("opencode install failed: ${e.message}")
            job.finish(JobState.FAILED, e.message ?: e.toString())
        }
    }

    override fun cancel() = job.cancel()
    override fun cleanupInterrupted() { newFile().delete() }

    private fun newFile() = layout.agent().resolveSibling(NEW)

    private fun install(wanted: String?): String {
        val r = release(wanted).also { latest = it.version to clock() }
        job.put("version", r.version)
        downloadDir.mkdirs()
        downloadDir.listFiles()?.filter { it.name != "opencode-${r.version}.tar.gz.part" }?.forEach { it.delete() }
        val part = File(downloadDir, "opencode-${r.version}.tar.gz.part")
        job.step("downloading", "opencode ${r.version}", r.size)
        val dl = Downloader(http, policy, cancelled)
        dl.file(r.url, part, expectedSize = r.size,
            beforeBody = { FreeSpace.problem(freeBytes(), r.size * 3, "OpenCode")?.let { throw IOException(it) } },
            progress = { d, t -> job.progress(d, t) })
        job.step("verifying", "SHA-256", r.size)
        if (Sha256.of(part, cancelled) { job.progress(it) } != r.sha256) { part.delete(); throw IOException("the download doesn't match the release's SHA-256: deleted") }

        val target = layout.agent()
        target.parentFile.mkdirs()
        target.parentFile.setReadable(true, false); target.parentFile.setExecutable(true, false)
        val nf = newFile()
        nf.delete()
        job.step("unpacking", "opencode")
        try { unpack(part, nf) } finally { part.delete() }
        nf.setExecutable(true, false); nf.setReadable(true, false)
        job.step("testing", "opencode --version")
        val out = try { versionProbe("$GUEST_DIR/$NEW") } catch (e: Exception) { nf.delete(); throw IOException("the new binary doesn't run: ${e.message}") }
        val got = OpenCodeReleases.versionOf(out)
        if (got != r.version) { nf.delete(); throw IOException("the new binary says ${got ?: "nothing"}, expected ${r.version}") }
        job.step("installing")
        Files.move(nf.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        remember(target, r.version)
        log("opencode: ${r.version} installed")
        try { onInstalled(r.version) } catch (e: Exception) { log("opencode: after install: $e") }
        return r.version
    }

    /** The tarball's `opencode` (a plain ustar/GNU entry) to [dest]. */
    private fun unpack(tgz: File, dest: File) {
        GZIPInputStream(tgz.inputStream().buffered(1 shl 16)).use { input ->
            val header = ByteArray(512)
            while (true) {
                if (!readFully(input, header)) throw IOException("no opencode in the tarball")
                if (header.all { it.toInt() == 0 }) throw IOException("no opencode in the tarball")
                val name = String(header, 0, 100).trimEnd('\u0000').removePrefix("./")
                val size = String(header, 124, 12).trim('\u0000', ' ').toLong(8)
                val kind = header[156].toInt().toChar()
                val padded = (size + 511) / 512 * 512
                if (name == "opencode" && (kind == '0' || kind == '\u0000')) {
                    if (size > OpenCodeReleases.MAX_BINARY) throw IOException("opencode is too large")
                    dest.outputStream().use { out ->
                        val b = ByteArray(1 shl 16); var left = size
                        while (left > 0) {
                            if (cancelled()) throw DownloadCancelled()
                            val n = input.read(b, 0, minOf(b.size.toLong(), left).toInt())
                            if (n < 0) throw IOException("the tarball ended early")
                            out.write(b, 0, n); left -= n
                        }
                    }
                    return
                }
                var skip = padded
                while (skip > 0) { val n = input.skip(skip); if (n <= 0) throw IOException("the tarball ended early"); skip -= n }
            }
        }
    }

    private fun readFully(i: java.io.InputStream, b: ByteArray): Boolean {
        var n = 0
        while (n < b.size) { val r = i.read(b, n, b.size - n); if (r < 0) return false; n += r }
        return true
    }

    companion object {
        const val GUEST_DIR = "/opt/opencode"
        const val GUEST_PATH = "$GUEST_DIR/opencode"
        const val NEW = "opencode.new"
        const val ROOTFS_PATH = "opt/opencode/opencode"
    }
}
