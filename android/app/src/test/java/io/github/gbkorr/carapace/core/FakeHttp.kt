package io.github.gbkorr.carapace.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A fake [HttpSource]: files by URL, with Range support (switchable), redirects, failures after
 * N bytes (a dropped connection), and a log of the requests.
 */
class FakeHttp : HttpSource {
    val files = HashMap<String, ByteArray>()
    val redirects = HashMap<String, String>()
    var rangeSupported = true
    /** url → the connection drops after this many body bytes (once). */
    val dropAfter = HashMap<String, Int>()
    val requests = CopyOnWriteArrayList<Pair<String, Long>>()

    fun put(url: String, bytes: ByteArray) { files[url] = bytes }
    fun put(url: String, text: String) { files[url] = text.toByteArray() }

    override fun get(url: String, offset: Long): HttpResponse {
        requests += url to offset
        redirects[url]?.let { return HttpResponse(302, location = it, body = ByteArrayInputStream(ByteArray(0))) }
        val data = files[url] ?: return HttpResponse(404, body = ByteArrayInputStream("not found".toByteArray()))
        val drop = dropAfter.remove(url)
        if (offset > 0 && rangeSupported) {
            if (offset >= data.size) return HttpResponse(416, body = ByteArrayInputStream(ByteArray(0)))
            val rest = data.copyOfRange(offset.toInt(), data.size)
            return HttpResponse(206, contentLength = rest.size.toLong(), contentRange = "bytes $offset-${data.size - 1}/${data.size}",
                body = body(rest, drop))
        }
        return HttpResponse(200, contentLength = data.size.toLong(), body = body(data, drop))
    }

    private fun body(b: ByteArray, drop: Int?): InputStream {
        if (drop == null) return ByteArrayInputStream(b)
        return object : InputStream() {
            var pos = 0
            override fun read(): Int {
                if (pos >= drop) throw IOException("connection reset")
                return if (pos < b.size) b[pos++].toInt() and 0xff else -1
            }
            override fun read(buf: ByteArray, off: Int, len: Int): Int {
                if (pos >= drop) throw IOException("connection reset")
                if (pos >= b.size) return -1
                val n = minOf(len, b.size - pos, drop - pos)
                System.arraycopy(b, pos, buf, off, n); pos += n
                return n
            }
        }
    }
}
