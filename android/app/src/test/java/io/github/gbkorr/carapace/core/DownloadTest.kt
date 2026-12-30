package io.github.gbkorr.carapace.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

class DownloadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val http = FakeHttp()
    private val data = Random(1).nextBytes(3_000_000)
    private val url = "https://example.org/a.bin"

    @Test fun urlPolicy() {
        val rel = UrlPolicy(allowLoopbackHttp = false)
        val dbg = UrlPolicy(allowLoopbackHttp = true)
        assertNull(rel.problem("https://github.com/o/r/releases/download/v1/x.tar.xz"))
        assertNotNull(rel.problem("http://127.0.0.1:8765/x.tar.xz"))
        assertNull(dbg.problem("http://127.0.0.1:8765/x.tar.xz"))
        assertNull(dbg.problem("http://localhost:8765/x.tar.xz"))
        assertNotNull(dbg.problem("http://192.168.1.2/x.tar.xz"))
        assertNotNull(dbg.problem("http://127.0.0.1.evil.com/x"))
        assertNotNull(rel.problem("file:///sdcard/x.tar.xz"))
        assertNotNull(rel.problem("ftp://x/y"))
        assertNotNull(rel.problem("https://user:pw@x/y"))
        assertNotNull(rel.problem("not a url"))
    }

    @Test fun downloadWithRedirects() {
        http.put("https://cdn.example.net/a.bin", data)
        http.redirects[url] = "https://cdn.example.net/a.bin"
        val part = File(tmp.root, "a.part")
        val progress = mutableListOf<Long>()
        val n = Downloader(http, UrlPolicy(false)).file(url, part, expectedSize = data.size.toLong(), progress = { d, _ -> progress += d })
        assertEquals(data.size.toLong(), n)
        assertArrayEquals(data, part.readBytes())
        assertEquals(data.size.toLong(), progress.last())
        assertEquals(Sha256.of(data.inputStream()), Sha256.of(part))
    }

    @Test fun redirectToPlainHttpRefused() {
        http.redirects[url] = "http://cdn.example.net/a.bin"
        val e = assertThrows(DownloadError::class.java) { Downloader(http, UrlPolicy(false)).text(url) }
        assertTrue(e.message!!.contains("https"))
    }

    @Test fun redirectLoop() {
        http.redirects[url] = "/b"
        http.redirects["https://example.org/b"] = url
        val e = assertThrows(DownloadError::class.java) { Downloader(http, UrlPolicy(false)).text(url) }
        assertTrue(e.message!!.contains("too many redirects"))
    }

    @Test fun resumeAfterADroppedConnection() {
        http.put(url, data)
        http.dropAfter[url] = 1_234_567
        val part = File(tmp.root, "a.part")
        val dl = Downloader(http, UrlPolicy(false))
        val e = assertThrows(DownloadError::class.java) { dl.file(url, part, expectedSize = data.size.toLong()) }
        assertTrue(e.message!!.contains("broke off"))
        assertEquals(1_234_567L, part.length())
        dl.file(url, part, expectedSize = data.size.toLong())
        assertArrayEquals(data, part.readBytes())
        assertEquals(1_234_567L, http.requests.last().second) // asked for the rest only
    }

    @Test fun serverWithoutRangesRestarts() {
        http.put(url, data)
        http.rangeSupported = false
        val part = File(tmp.root, "a.part")
        part.writeBytes(data.copyOfRange(0, 1000))
        Downloader(http, UrlPolicy(false)).file(url, part, expectedSize = data.size.toLong())
        assertArrayEquals(data, part.readBytes())
    }

    @Test fun completePartIsKept() {
        http.put(url, data)
        val part = File(tmp.root, "a.part")
        part.writeBytes(data)
        // Known size: no request at all. Unknown size: 416 → already complete is not assumed, so it restarts.
        Downloader(http, UrlPolicy(false)).file(url, part, expectedSize = data.size.toLong())
        assertTrue(http.requests.isEmpty())
        Downloader(http, UrlPolicy(false)).file(url, part)
        assertArrayEquals(data, part.readBytes())
    }

    @Test fun sizeChecks() {
        http.put(url, data)
        val part = File(tmp.root, "a.part")
        val e = assertThrows(DownloadError::class.java) { Downloader(http, UrlPolicy(false)).file(url, part, expectedSize = 10) }
        assertTrue(e.message, e.message!!.contains("expected 10"))
        assertThrows(DownloadError::class.java) { Downloader(http, UrlPolicy(false)).file(url, part, maxBytes = 1000) }
        // A part file larger than the expected size is thrown away.
        part.writeBytes(ByteArray(data.size + 5))
        Downloader(http, UrlPolicy(false)).file(url, part, expectedSize = data.size.toLong())
        assertArrayEquals(data, part.readBytes())
    }

    @Test fun beforeBodyCanRefuse() {
        http.put(url, data)
        val part = File(tmp.root, "a.part")
        assertThrows(java.io.IOException::class.java) {
            Downloader(http, UrlPolicy(false)).file(url, part, beforeBody = { throw java.io.IOException("no space") })
        }
        assertEquals(0L, part.length())
    }

    @Test fun cancel() {
        http.put(url, data)
        var reads = 0
        val dl = Downloader(http, UrlPolicy(false), cancelled = { ++reads > 5 })
        assertThrows(DownloadCancelled::class.java) { dl.file(url, File(tmp.root, "a.part")) }
    }

    @Test fun notFound() {
        val e = assertThrows(DownloadError::class.java) { Downloader(http, UrlPolicy(false)).text("https://example.org/missing") }
        assertTrue(e.message!!.contains("404"))
    }
}
