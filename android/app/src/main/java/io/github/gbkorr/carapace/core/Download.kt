package io.github.gbkorr.carapace.core

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest

/** One HTTP GET's answer (redirects are not followed by the source: [Downloader] does it). */
open class HttpResponse(
    val code: Int,
    val location: String? = null,
    /** -1 if unknown. */
    val contentLength: Long = -1,
    /** `bytes a-b/total` on a 206. */
    val contentRange: String? = null,
    val body: InputStream,
) : Closeable {
    override fun close() { try { body.close() } catch (e: IOException) {} }
}

/** Plain HTTP GETs, optionally from a byte offset (`Range: bytes=<offset>-`). Faked in tests. */
fun interface HttpSource {
    fun get(url: String, offset: Long): HttpResponse
}

/**
 * Which URLs may be fetched: https only; plain http to 127.0.0.1 / localhost / [::1] in debug
 * builds ([allowLoopbackHttp]), for `adb reverse` test servers. Redirect targets are checked too.
 */
class UrlPolicy(private val allowLoopbackHttp: Boolean) {
    /** Null if [url] is allowed, else why not. */
    fun problem(url: String): String? {
        val u = try { URI(url) } catch (e: Exception) { return "not a URL" }
        val host = u.host ?: return "not a URL"
        if (u.rawUserInfo != null) return "URLs with a user name aren't allowed"
        return when (u.scheme?.lowercase()) {
            "https" -> null
            "http" -> if (allowLoopbackHttp && host.lowercase() in LOOPBACK) null else "only https:// URLs"
            else -> "only https:// URLs"
        }
    }

    companion object { private val LOOPBACK = setOf("127.0.0.1", "localhost", "[::1]", "::1") }
}

class DownloadCancelled : IOException("cancelled")
class DownloadError(message: String) : IOException(message)

/**
 * GETs with redirects followed by hand (each hop checked by [policy]; GitHub sends release assets
 * to another host), resumable file downloads, and progress. [cancelled] is polled between reads.
 */
class Downloader(
    private val http: HttpSource,
    private val policy: UrlPolicy,
    private val cancelled: () -> Boolean = { false },
) {
    /** A small text file (a `.sha256`, a manifest, a channel's version). */
    fun text(url: String, maxBytes: Int = 1 shl 20): String {
        open(url, 0).use { r ->
            if (r.code != 200) throw DownloadError("HTTP ${r.code} for ${short(url)}")
            if (r.contentLength > maxBytes) throw DownloadError("${short(url)} is too large")
            val buf = java.io.ByteArrayOutputStream()
            val b = ByteArray(8192)
            while (true) {
                if (cancelled()) throw DownloadCancelled()
                val n = r.body.read(b)
                if (n < 0) break
                buf.write(b, 0, n)
                if (buf.size() > maxBytes) throw DownloadError("${short(url)} is too large")
            }
            return buf.toString("UTF-8")
        }
    }

    /**
     * Downloads [url] into [part], continuing from its current length if the server takes a
     * `Range` (206), else from the start. [expectedSize] (if known) is checked at the end, and
     * nothing larger than [maxBytes] is written. [beforeBody] sees the total size before the body
     * is read (the free-space check). Returns the number of bytes in [part].
     */
    fun file(
        url: String, part: File, expectedSize: Long? = null, maxBytes: Long = Long.MAX_VALUE,
        beforeBody: (total: Long) -> Unit = {}, progress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): Long {
        part.parentFile?.mkdirs()
        var have = if (part.isFile) part.length() else 0L
        if (expectedSize != null && have > expectedSize) { part.delete(); have = 0 }
        if (expectedSize != null && have == expectedSize && have > 0) return have
        val r = open(url, have)
        r.use {
            val append: Boolean
            val total: Long
            when (r.code) {
                206 -> {
                    val start = r.contentRange?.let { CONTENT_RANGE.find(it) }?.groupValues?.get(1)?.toLongOrNull()
                    if (start != have) throw DownloadError("the server resumed at the wrong place")
                    append = true
                    total = r.contentRange.let { CONTENT_RANGE.find(it!!)!!.groupValues[3].toLongOrNull() }
                        ?: (if (r.contentLength >= 0) have + r.contentLength else -1)
                }
                200 -> { append = false; total = r.contentLength }
                416 -> {
                    // Asked past the end: the part file is already whole, or longer than the file now.
                    if (expectedSize != null && have == expectedSize) return have
                    part.delete()
                    return file(url, part, expectedSize, maxBytes, beforeBody, progress)
                }
                else -> throw DownloadError("HTTP ${r.code} for ${short(url)}")
            }
            if (expectedSize != null && total >= 0 && total != expectedSize)
                throw DownloadError("${short(url)} is $total bytes, expected $expectedSize")
            if (total > maxBytes) throw DownloadError("${short(url)} is too large ($total bytes)")
            beforeBody(total)
            var done = if (append) have else 0L
            val limit = expectedSize ?: maxBytes
            FileOutputStream(part, append).use { out ->
                val b = ByteArray(1 shl 16)
                var lastReport = 0L
                progress(done, total)
                while (true) {
                    if (cancelled()) throw DownloadCancelled()
                    val n = try { r.body.read(b) } catch (e: IOException) {
                        throw DownloadError("the download broke off at $done bytes (${e.message}); trying again continues it")
                    }
                    if (n < 0) break
                    if (done + n > limit) throw DownloadError("${short(url)} is larger than expected")
                    out.write(b, 0, n)
                    done += n
                    if (done - lastReport >= PROGRESS_STEP) { lastReport = done; progress(done, total) }
                }
            }
            progress(done, total)
            if (total >= 0 && done != total) throw DownloadError("the download ended early ($done of $total bytes)")
            if (expectedSize != null && done != expectedSize) throw DownloadError("got $done bytes, expected $expectedSize")
            return done
        }
    }

    /** A GET with redirects (at most [MAX_REDIRECTS]) followed by hand; each URL checked by [policy]. */
    fun open(url: String, offset: Long): HttpResponse {
        var u = url
        repeat(MAX_REDIRECTS + 1) {
            policy.problem(u)?.let { throw DownloadError("${short(u)}: $it") }
            if (cancelled()) throw DownloadCancelled()
            val r = try { http.get(u, offset) } catch (e: DownloadCancelled) { throw e } catch (e: IOException) {
                throw DownloadError("${short(u)}: ${e.message ?: e.javaClass.simpleName}")
            }
            if (r.code in REDIRECTS) {
                val loc = r.location
                r.close()
                if (loc.isNullOrEmpty()) throw DownloadError("a redirect without a location")
                u = try { URI(u).resolve(loc).toString() } catch (e: Exception) { throw DownloadError("a bad redirect") }
            } else return r
        }
        throw DownloadError("too many redirects")
    }

    companion object {
        const val MAX_REDIRECTS = 5
        const val PROGRESS_STEP = 1L shl 20
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)")

        /** A URL for messages: no query string. */
        fun short(url: String) = url.substringBefore('?').let { if (it.length > 120) "…" + it.takeLast(110) else it }
    }
}

/** SHA-256 helpers. */
object Sha256 {
    fun of(file: File, cancelled: () -> Boolean = { false }, progress: (Long) -> Unit = {}): String =
        file.inputStream().use { of(it, cancelled, progress) }

    fun of(input: InputStream, cancelled: () -> Boolean = { false }, progress: (Long) -> Unit = {}): String {
        val md = MessageDigest.getInstance("SHA-256")
        val b = ByteArray(1 shl 16)
        var done = 0L; var last = 0L
        while (true) {
            if (cancelled()) throw DownloadCancelled()
            val n = input.read(b)
            if (n < 0) break
            md.update(b, 0, n)
            done += n
            if (done - last >= Downloader.PROGRESS_STEP) { last = done; progress(done) }
        }
        return hex(md.digest())
    }

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}

/** Free space: is there room for [needed] bytes, keeping [reserve] free for everything else? */
object FreeSpace {
    const val RESERVE = 200L * 1024 * 1024

    /** Null if it fits, else a message. */
    fun problem(available: Long, needed: Long, what: String, reserve: Long = RESERVE): String? =
        if (available - needed >= reserve) null
        else "not enough free space for $what: needs ${mb(needed + reserve)} (with ${mb(reserve)} to spare), ${mb(available)} free"

    fun mb(b: Long) = "${(b + 524_288) / 1_048_576} MB"
}
