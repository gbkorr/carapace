package io.github.gbkorr.carapace.core

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Downloads and installs Claude Code's `linux-arm64` binary from downloads.claude.ai into the
 * rootfs (android/README.md → Claude Code): the channel's version, that version's manifest, the
 * binary (zstd-compressed when [unzstd] is available and the release has `claude.zst`, else
 * plain), resumable, checked against the manifest's size and SHA-256; then
 * `opt/claude/claude.new`, a `--version` run in a test session, and a rename over
 * `opt/claude/claude` (running processes keep the old file; new ones get the new binary).
 */
class ClaudeInstaller(
    private val layout: RootfsLayout,
    private val downloadDir: File,
    private val http: HttpSource,
    private val policy: UrlPolicy,
    private val freeBytes: () -> Long,
    /** Runs `<guestPath> --version` in a test session: its output, or throws. */
    private val versionProbe: (guestPath: String) -> String,
    /** zstd decompression (zstd-jni on the phone), or null to always download the plain binary. */
    private val unzstd: ((InputStream) -> InputStream)?,
    private val onInstalled: (version: String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val base: String = ClaudeReleases.BASE,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Where the last probed version is kept ({version, size, mtime}), so a page shown without the
     * server (MainActivity's offline status) can name it: [storedVersion].
     */
    private val versionFile: File? = null,
) : AgentInstaller {
    override val job = JobState(clock)
    private val cancelled = { job.cancelRequested }

    /** What the channels said at the last check. */
    private val latest = HashMap<String, Pair<String, Long>>()
    @Volatile private var lastCheckError: String? = null
    @Volatile private var installedCache: Triple<Long, Long, String?>? = null // size, mtime, version

    /**
     * The installed binary's version (`claude --version`, cached by size and mtime), or null if
     * none / it doesn't run. Failures aren't cached (a probe can fail while the tree is rebuilt).
     */
    @Synchronized
    override fun installedVersion(): String? {
        val f = layout.agent()
        if (!f.isFile) return null
        val key = f.length() to f.lastModified()
        installedCache?.let { if (it.first == key.first && it.second == key.second) return it.third }
        storedVersion(versionFile, f)?.let { installedCache = Triple(key.first, key.second, it); return it }
        val v = try { Versions.fromVersionOutput(versionProbe(GUEST_PATH)) } catch (e: Exception) { log("claude --version: ${e.message}"); null }
        if (v != null) remember(f, v)
        return v
    }

    private fun remember(f: File, version: String) {
        installedCache = Triple(f.length(), f.lastModified(), version)
        versionFile?.let { vf ->
            try { writeAtomically(vf, JSONObject().put("version", version).put("size", f.length()).put("mtime", f.lastModified()).toString()) }
            catch (e: Exception) { log("claude version file: $e") }
        }
    }

    /** Asks the channel for its version now (a few hundred bytes). Throws DownloadError/IllegalArgumentException. */
    override fun check(channel: String): String {
        try {
            val v = ClaudeReleases.parseChannel(Downloader(http, policy).text(ClaudeReleases.channelUrl(base, channel), 1024))
            synchronized(latest) { latest[channel] = v to clock() }
            lastCheckError = null
            return v
        } catch (e: Exception) {
            lastCheckError = e.message ?: e.toString()
            throw e
        }
    }

    override fun statusJson(channel: String): JSONObject {
        val installed = installedVersion()
        val l = synchronized(latest) { latest[channel] }
        val update = if (installed != null && l != null) try { Versions.compare(l.first, installed) > 0 } catch (e: Exception) { false } else null
        return JSONObject()
            .put("installed", layout.agent().isFile)
            .put("version", installed ?: JSONObject.NULL)
            .put("channel", channel)
            .put("latest", l?.first ?: JSONObject.NULL)
            .put("checkedAt", l?.second ?: 0)
            .put("checkError", lastCheckError ?: JSONObject.NULL)
            .put("updateAvailable", update ?: JSONObject.NULL)
            .put("job", job.toJson())
    }

    /** Starts installing the channel's version (or [version]) in the background. Null if started, else why not. */
    override fun start(channel: String, version: String?): String? {
        val why = begin(channel, version)
        if (why != null) return why
        thread(name = "carapace-claude-install", isDaemon = true) { runJob(channel, version) }
        return null
    }

    /** The same on the caller's thread (the automatic update): null once it ran (see [job] for how it ended), else why it didn't start. */
    override fun startBlocking(channel: String, version: String?): String? {
        val why = begin(channel, version)
        if (why != null) return why
        runJob(channel, version)
        return null
    }

    private fun begin(channel: String, version: String?): String? {
        if (!layout.present()) return "install the Linux system first"
        if (channel !in ClaudeReleases.CHANNELS) return "unknown channel: $channel"
        if (version != null && !Versions.valid(version)) return "bad version: $version"
        if (!job.begin("checking", channel)) return "an install is already running"
        return null
    }

    private fun runJob(channel: String, version: String?) {
        try {
            val v = install(channel, version)
            job.finish(JobState.DONE, "Claude Code $v installed.")
        } catch (e: DownloadCancelled) {
            clearDownloads()
            layout.agent().resolveSibling(NEW).delete()
            job.finish(JobState.CANCELLED, "Cancelled.")
        } catch (e: Exception) {
            layout.agent().resolveSibling(NEW).delete()
            log("claude install failed: ${e.message}")
            job.finish(JobState.FAILED, e.message ?: e.toString())
        }
    }

    override fun cancel() = job.cancel()

    /** A `claude.new` a crash left behind. */
    override fun cleanupInterrupted() { layout.agent().resolveSibling(NEW).delete() }

    /** Removes partial downloads (a cancel; at startup, those of other versions than [keepVersion]). */
    fun clearDownloads(keepVersion: String? = null) {
        downloadDir.listFiles()?.filter { keepVersion == null || !it.name.startsWith("claude-$keepVersion.") }?.forEach { it.delete() }
    }

    private fun install(channel: String, wanted: String?): String {
        val dl = Downloader(http, policy, cancelled)
        val version = wanted ?: ClaudeReleases.parseChannel(dl.text(ClaudeReleases.channelUrl(base, channel), 1024))
            .also { synchronized(latest) { latest[channel] = it to clock() } }
        job.put("version", version)
        val plain = ClaudeReleases.parseManifest(dl.text(ClaudeReleases.manifestUrl(base, version)), expectVersion = version)
        val zst = if (unzstd == null) null else try {
            ClaudeReleases.parseManifest(dl.text(ClaudeReleases.manifestUrl(base, version, zst = true)), expectVersion = version)
        } catch (e: DownloadCancelled) { throw e } catch (e: Exception) { log("claude: no zstd manifest (${e.message}); plain download"); null }

        downloadDir.mkdirs()
        clearDownloads(keepVersion = version)
        val target = layout.agent()
        target.parentFile.mkdirs()
        val newFile = target.resolveSibling(NEW)
        newFile.delete()

        var installedFrom: String
        if (zst != null) {
            try {
                fetchZst(dl, zst, plain, newFile)
                installedFrom = "zst"
            } catch (e: DownloadCancelled) { throw e } catch (e: DownloadError) { throw e } catch (e: Exception) {
                // A bad .zst (or its decompression) isn't fatal: the plain binary next to it.
                log("claude: zstd path failed (${e.message}); plain download")
                newFile.delete()
                fetchPlain(dl, plain, newFile)
                installedFrom = "plain"
            }
        } else {
            fetchPlain(dl, plain, newFile)
            installedFrom = "plain"
        }
        job.put("downloaded", installedFrom)

        newFile.setExecutable(true, false); newFile.setReadable(true, false)
        job.step("testing", "claude --version")
        val out = try { versionProbe("$GUEST_DIR/$NEW") } catch (e: Exception) { newFile.delete(); throw IOException("the new binary doesn't run: ${e.message}") }
        val got = Versions.fromVersionOutput(out)
        if (got != version) { newFile.delete(); throw IOException("the new binary says ${got ?: "nothing"}, expected $version") }
        job.step("installing")
        Files.move(newFile.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        remember(target, version)
        clearDownloads()
        log("claude: $version installed ($installedFrom)")
        try { onInstalled(version) } catch (e: Exception) { log("claude: after install: $e") }
        return version
    }

    private fun fetchPlain(dl: Downloader, a: ClaudeArtifact, newFile: File) {
        val part = File(downloadDir, "claude-${a.version}.part")
        job.step("downloading", "claude ${a.version}", a.size)
        dl.file(ClaudeReleases.binaryUrl(base, a), part, expectedSize = a.size,
            beforeBody = { space(a.size - (if (part.isFile) part.length() else 0)) },
            progress = { d, t -> job.progress(d, t) })
        job.step("verifying", "SHA-256", a.size)
        val got = Sha256.of(part, cancelled) { job.progress(it) }
        if (got != a.sha256) { part.delete(); throw IOException("the download doesn't match the manifest's SHA-256: deleted") }
        Files.move(part.toPath(), newFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun fetchZst(dl: Downloader, z: ClaudeArtifact, plain: ClaudeArtifact, newFile: File) {
        val part = File(downloadDir, "claude-${z.version}.zst.part")
        job.step("downloading", "claude ${z.version} (compressed)", z.size)
        dl.file(ClaudeReleases.binaryUrl(base, z), part, expectedSize = z.size,
            beforeBody = { space(z.size - (if (part.isFile) part.length() else 0) + plain.size) },
            progress = { d, t -> job.progress(d, t) })
        job.step("verifying", "SHA-256", z.size)
        val zgot = Sha256.of(part, cancelled) { job.progress(it) }
        if (zgot != z.sha256) { part.delete(); throw IOException("claude.zst doesn't match its manifest's SHA-256") }
        job.step("unpacking", "zstd", plain.size)
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        try {
            unzstd!!(part.inputStream().buffered(1 shl 16)).use { input ->
                newFile.outputStream().use { out ->
                    val b = ByteArray(1 shl 16); var last = 0L
                    while (true) {
                        if (cancelled()) throw DownloadCancelled()
                        val r = input.read(b)
                        if (r < 0) break
                        n += r
                        if (n > plain.size) throw IOException("claude.zst unpacks to more than ${plain.size} bytes")
                        md.update(b, 0, r); out.write(b, 0, r)
                        if (n - last >= Downloader.PROGRESS_STEP) { last = n; job.progress(n) }
                    }
                }
            }
        } finally {
            part.delete()
        }
        if (n != plain.size || Sha256.hex(md.digest()) != plain.sha256)
            throw IOException("claude.zst unpacked to something that doesn't match the manifest")
    }

    private fun space(bytes: Long) {
        FreeSpace.problem(freeBytes(), bytes, "Claude Code")?.let { throw IOException(it) }
    }

    companion object {
        /** The version kept in [file] if it was probed on [binary] as it is now (same size and mtime), else null. */
        fun storedVersion(file: File?, binary: File): String? = try {
            if (file == null || !file.isFile || !binary.isFile) null
            else JSONObject(file.readText()).let { o ->
                if (o.optLong("size", -1) == binary.length() && o.optLong("mtime", -1) == binary.lastModified())
                    o.optStringOrNull("version")?.takeIf { Versions.valid(it) } else null
            }
        } catch (e: Exception) { null }

        const val GUEST_DIR = "/opt/claude"
        const val GUEST_PATH = "$GUEST_DIR/claude"
        const val NEW = "claude.new"
    }
}
