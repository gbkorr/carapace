package io.github.gbkorr.carapace.core

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/** [HttpSource] over HttpURLConnection; redirects are left to [Downloader]. */
class HttpUrlSource(
    private val userAgent: String = "carapace",
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 60_000,
) : HttpSource {
    override fun get(url: String, offset: Long): HttpResponse {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = connectTimeoutMs
        c.readTimeout = readTimeoutMs
        c.setRequestProperty("User-Agent", userAgent)
        // Identity: lengths and ranges are then about the file's own bytes.
        c.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
        val code = c.responseCode
        val body = if (code in 200..299) c.inputStream else (c.errorStream ?: ByteArrayInputStream(ByteArray(0)))
        return object : HttpResponse(
            code = code,
            location = c.getHeaderField("Location"),
            contentLength = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1,
            contentRange = c.getHeaderField("Content-Range"),
            body = body,
        ) {
            override fun close() { super.close(); c.disconnect() }
        }
    }
}
