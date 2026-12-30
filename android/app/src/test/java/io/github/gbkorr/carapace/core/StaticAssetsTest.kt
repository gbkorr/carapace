package io.github.gbkorr.carapace.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class StaticAssetsTest {
    private val files = mapOf(
        "index.html" to "<!DOCTYPE html>",
        "js/app.js" to "export {}",
        "vendor/purify.min.js" to "x",
        "vendor/README.md" to "# vendor",
        "secret.kt" to "no",
        "admin/index.html" to "<!DOCTYPE html><title>admin</title>",
    )
    private var opens = 0
    private val assets = StaticAssets({ p ->
        opens++
        files[p]?.byteInputStream() ?: throw FileNotFoundException(p)
    }, "0.0.1-1798000000000")

    @Test fun indexAtRoot() {
        val a = assets.lookup("/")!!
        assertEquals("text/html; charset=utf-8", a.contentType)
        assertArrayEquals("<!DOCTYPE html>".toByteArray(), a.bytes)
        assertEquals("text/html; charset=utf-8", assets.lookup("/index.html")!!.contentType)
    }

    @Test fun folderIndex() {
        assertEquals("admin/index.html", StaticAssets.normalize("/admin/"))
        assertEquals("<!DOCTYPE html><title>admin</title>", String(assets.lookup("/admin/")!!.bytes))
        assertNull(assets.lookup("/admin")) // the route redirects it to /admin/
        assertNull(assets.lookup("/js/"))
        assertNull(assets.lookup("//"))
    }

    @Test fun typesAndCache() {
        assertEquals("text/javascript; charset=utf-8", assets.lookup("/js/app.js")!!.contentType)
        assertEquals("text/plain; charset=utf-8", assets.lookup("/vendor/README.md")!!.contentType)
        val before = opens
        assets.lookup("/js/app.js")
        assertEquals(before, opens)
    }

    @Test fun refusesOddPaths() {
        for (p in listOf("/../x.html", "/js/../index.html", "/.hidden.js", "/js//app.js", "/js/app.js/",
                "/a b.html", "/%2e%2e/x.js", "/secret.kt", "/missing.js", "/js")) {
            assertNull(p, assets.lookup(p))
        }
    }

    @Test fun etag() {
        assertEquals("\"0.0.1-1798000000000\"", assets.etag)
        assertTrue(assets.notModified("\"0.0.1-1798000000000\""))
        assertTrue(assets.notModified("W/\"0.0.1-1798000000000\", \"other\""))
        assertFalse(assets.notModified("\"0.0.1-1\""))
        assertFalse(assets.notModified(null))
        assertEquals("\"a_b\"", StaticAssets({ null }, "a b").etag)
    }

    @Test fun cspHasNoInline() {
        assertFalse(StaticAssets.CSP.contains("unsafe"))
        assertTrue(StaticAssets.CSP.contains("script-src 'self'"))
    }

    /** A flavor's name, pairing port and theme colours go into the pages as they're served. */
    @Test fun webBrandRewritesPages() {
        val html = """<meta name="theme-color" content="#faf8f6" media="(prefers-color-scheme: light)">
            |<meta name="theme-color" content="#171513" media="(prefers-color-scheme: dark)">
            |<title>Carapace</title> https://…:8642/pair Carapace’s window.carapaceAdmin""".trimMargin()
        val brand = WebBrand("OpenCarapace", 8644, "#f8f7fb", "#15141a")
        val out = String(StaticAssets({ html.byteInputStream() }, "1", brand).lookup("/")!!.bytes)
        assertTrue(out, "<title>OpenCarapace</title>" in out && "OpenCarapace’s" in out && ":8644/pair" in out)
        assertTrue(out, "content=\"#f8f7fb\" media=\"(prefers-color-scheme: light)\"" in out && "#15141a" in out)
        assertTrue(out, "window.carapaceAdmin" in out && "OpenOpen" !in out && "#faf8f6" !in out)
        assertEquals("OpenCarapace app", String(brand.apply("a.js", "Carapace app".toByteArray())))
        assertEquals("OpenCarapace", String(brand.apply("a.js", "OpenCarapace".toByteArray()))) // not twice
        assertEquals("Carapace", String(brand.apply("a.css", "Carapace".toByteArray()))) // styles untouched
        assertEquals(html, String(WebBrand.CARAPACE.apply("index.html", html.toByteArray())))
    }
}
