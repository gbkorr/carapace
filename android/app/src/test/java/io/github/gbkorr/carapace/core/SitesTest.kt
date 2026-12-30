package io.github.gbkorr.carapace.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Static sites' URLs, folders and index.html, and the request checks beside them. */
class SitesTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var work: Path
    private lateinit var tree: WorkTree

    @Before fun setUp() {
        val root = tmp.root.toPath()
        work = Files.createDirectories(root.resolve("sessions/s1/work"))
        val host = Files.createDirectories(root.resolve("host"))
        host.resolve("api-token").toFile().writeText("secret")
        Files.createDirectories(work.resolve("site/img"))
        work.resolve("site/index.html").toFile().writeText("<h1>hi</h1>")
        work.resolve("site/page two.html").toFile().writeText("two")
        work.resolve("site/img/crab.png").toFile().writeBytes(byteArrayOf(1, 2, 3))
        work.resolve("index.html").toFile().writeText("root")
        Files.createDirectories(work.resolve("noindex"))
        work.resolve("noindex/a.css").toFile().writeText("a")
        Files.createSymbolicLink(work.resolve("site/escape.html"), host.resolve("api-token").toAbsolutePath())
        Files.createSymbolicLink(work.resolve("escape-dir"), host.toAbsolutePath())
        Files.createSymbolicLink(work.resolve("alias"), Paths.get("site"))
        tree = WorkTree(JvmFileSys, work.toFile())
    }

    private fun path(raw: String, q: String? = null) = Sites.parse(raw, q) as Sites.Target.Path

    @Test fun parsesUrls() {
        assertEquals(Sites.Target.Home, Sites.parse("/"))
        assertEquals(Sites.Target.AddSlash("/k1k2k3k4k5k6k7k8/"), Sites.parse("/k1k2k3k4k5k6k7k8"))
        assertEquals(Sites.Target.AddSlash("/k1k2k3k4k5k6k7k8/?x=1"), Sites.parse("/k1k2k3k4k5k6k7k8", "x=1"))
        assertEquals(Sites.Target.Path("k1k2k3k4k5k6k7k8", "", true), Sites.parse("/k1k2k3k4k5k6k7k8/"))
        assertEquals(Sites.Target.Path("k1k2k3k4k5k6k7k8", "site/index.html", false), Sites.parse("/k1k2k3k4k5k6k7k8/site/index.html"))
        assertEquals(Sites.Target.Path("k1k2k3k4k5k6k7k8", "site", true), Sites.parse("/k1k2k3k4k5k6k7k8/site/"))
        assertEquals(Sites.Target.Path("k1k2k3k4k5k6k7k8", "site/page two.html", false), Sites.parse("/k1k2k3k4k5k6k7k8/site/page%20two.html"))
        assertEquals(Sites.Target.Path("k1k2k3k4k5k6k7k8", "caf\u00e9.html", false), Sites.parse("/k1k2k3k4k5k6k7k8/caf%C3%A9.html"))
        assertEquals(Sites.Target.Path("k1k2k3k4k5k6k7k8", "a/b", false), Sites.parse("/k1k2k3k4k5k6k7k8/a//b"))
        // Not session ids, bad escapes, an encoded slash or NUL, malformed UTF-8.
        for (bad in listOf("", "x", "/a.b/x", "/short/x", "/a%2Fb/x", "/k1k2k3k4k5k6k7k8/a%2Fb", "/k1k2k3k4k5k6k7k8/a%2fb", "/k1k2k3k4k5k6k7k8/%00", "/k1k2k3k4k5k6k7k8/%zz", "/k1k2k3k4k5k6k7k8/%+f", "/k1k2k3k4k5k6k7k8/%4", "/k1k2k3k4k5k6k7k8/%C3", "/k1k2k3k4k5k6k7k8/%FF"))
            assertEquals(bad, Sites.Target.Bad, Sites.parse(bad))
        // ".." decoded stays a segment: WorkTree refuses it (400), never a walk upwards.
        assertEquals("..", path("/k1k2k3k4k5k6k7k8/%2e%2e/x").rel.split('/')[0])
    }

    @Test fun keys() {
        val r = java.security.SecureRandom()
        val k = Sites.newKey(r)
        assertEquals(22, k.length)
        assertTrue(Sites.parse("/$k/") is Sites.Target.Path)
        assertFalse(k == Sites.newKey(r))
        assertTrue(Sites.keyMatches(k, k))
        assertFalse(Sites.keyMatches(k, k.dropLast(1) + "x"))
        assertFalse(Sites.keyMatches(null, k))
    }

    @Test fun decodesSegments() {
        assertEquals("a b", Sites.decodeSegment("a%20b"))
        assertEquals("+", Sites.decodeSegment("+"))
        assertNull(Sites.decodeSegment("a%2Fb"))
        assertNull(Sites.decodeSegment("%"))
        assertNull(Sites.decodeSegment("a\u0000"))
    }

    private fun serve(raw: String, q: String? = null): Sites.Resolved = Sites.resolve(tree, path(raw, q), raw, q)
    private fun body(r: Sites.Resolved): String = (r as Sites.Resolved.Serve).file.use { String(FdInputStream(it.fd).readBytes()) }

    @Test fun servesFilesAndFolderIndexes() {
        assertEquals("<h1>hi</h1>", body(serve("/k1k2k3k4k5k6k7k8/site/index.html")))
        assertEquals("<h1>hi</h1>", body(serve("/k1k2k3k4k5k6k7k8/site/")))
        assertEquals("root", body(serve("/k1k2k3k4k5k6k7k8/")))
        assertEquals("two", body(serve("/k1k2k3k4k5k6k7k8/site/page%20two.html")))
        assertEquals("<h1>hi</h1>", body(serve("/k1k2k3k4k5k6k7k8/alias/"))) // a link inside /work
        // A folder without its "/" redirects (relative links must resolve inside it), keeping the query.
        val r = serve("/k1k2k3k4k5k6k7k8/site", "a=1")
        assertEquals("/k1k2k3k4k5k6k7k8/site/?a=1", (r as Sites.Resolved.AddSlash).location)
        assertEquals("/k1k2k3k4k5k6k7k8/alias/", (serve("/k1k2k3k4k5k6k7k8/alias") as Sites.Resolved.AddSlash).location)
    }

    private fun status(raw: String): Int = try { serve(raw); fail("served $raw"); 0 } catch (e: PathError) { e.status }

    @Test fun refusesWhatTheFileApiRefuses() {
        assertEquals(404, status("/k1k2k3k4k5k6k7k8/nope.html"))
        assertEquals(404, status("/k1k2k3k4k5k6k7k8/noindex/"))
        assertEquals(403, status("/k1k2k3k4k5k6k7k8/site/escape.html")) // a link to a host file
        assertEquals(403, status("/k1k2k3k4k5k6k7k8/escape-dir/api-token"))
        assertEquals(403, status("/k1k2k3k4k5k6k7k8/escape-dir/"))
        assertEquals(400, status("/k1k2k3k4k5k6k7k8/%2e%2e/%2e%2e/host/api-token"))
        assertEquals(400, status("/k1k2k3k4k5k6k7k8/site/%2e%2e/index.html"))
        assertEquals(404, status("/k1k2k3k4k5k6k7k8/.l2s/x"))
    }

    @Test fun etags() {
        val f = (serve("/k1k2k3k4k5k6k7k8/site/index.html") as Sites.Resolved.Serve).file
        f.use {
            val e = Sites.etag(it)
            assertTrue(Sites.notModified(e, e))
            assertTrue(Sites.notModified("W/$e, \"x\"", e))
            assertFalse(Sites.notModified("\"x\"", e))
            assertFalse(Sites.notModified(null, e))
        }
        Thread.sleep(5)
        work.resolve("site/index.html").toFile().writeText("<h1>changed</h1>")
        val g = (serve("/k1k2k3k4k5k6k7k8/site/index.html") as Sites.Resolved.Serve).file
        g.use { h -> f.let { assertFalse(Sites.etag(h) == "\"${it.size.toString(36)}-${it.mtimeMs.toString(36)}\"") } }
    }

    @Test fun cookieValuesInOrder() {
        val h = listOf("carapace_token=page; carapace_client=fromPage123", "a=1; carapace_client=real-client-1; carapace_token=real")
        assertEquals(listOf("page", "real"), CookieHeader.values(h, "carapace_token"))
        assertEquals(listOf("fromPage123", "real-client-1"), CookieHeader.values(h, "carapace_client"))
        assertEquals(emptyList<String>(), CookieHeader.values(listOf("x=1;;y"), "carapace_token"))
        assertEquals(listOf("v"), CookieHeader.values(listOf(" carapace_token = \"v\" "), "carapace_token"))
    }

    @Test fun fetchMetadata() {
        assertTrue(FetchMetadata.allowed(null))
        assertTrue(FetchMetadata.allowed("same-origin"))
        assertTrue(FetchMetadata.allowed("none"))
        assertFalse(FetchMetadata.allowed("same-site")) // the site port
        assertFalse(FetchMetadata.allowed("cross-site"))
        assertFalse(FetchMetadata.allowed("garbage"))
    }

    @Test fun headers() {
        val h = Sites.HEADERS.toMap()
        assertFalse("Content-Security-Policy" in h) // per request: frameAncestors
        assertEquals("same-origin", h["Cross-Origin-Opener-Policy"])
        assertEquals("nosniff", h["X-Content-Type-Options"])
        assertFalse("sandbox" in h.values.joinToString()) // scripts and storage work
    }

    @Test fun frameAncestors() {
        // Only the app's web UI on the host the browser asked for (and the site's own pages).
        assertEquals("frame-ancestors 'self' https://192.168.1.5:8642", Sites.frameAncestors("192.168.1.5:8643", 8642, http = false))
        assertEquals("frame-ancestors 'self' https://192.168.1.5:8642 http://192.168.1.5:8642", Sites.frameAncestors("192.168.1.5:8643", 8642, http = true))
        assertEquals("frame-ancestors 'self' https://[fe80::1]:8644", Sites.frameAncestors("[fe80::1]:8645", 8644, http = false))
        assertEquals("frame-ancestors 'self' https://phone.local:8642", Sites.frameAncestors("phone.local:8643", 8642, http = false))
        // Nothing usable: its own pages only.
        for (bad in listOf(null, "", "a b:8643", "x;frame-ancestors *:1", "[::1", "evil.com'*")) assertEquals("$bad", "frame-ancestors 'self'", Sites.frameAncestors(bad, 8642, http = true))
        assertEquals("192.168.1.5", Sites.hostOf("192.168.1.5"))
    }

    @Test fun uiCspAllowsTheSiteFrame() {
        val c = StaticAssets.csp("https://192.168.1.5:8643")
        assertTrue("frame-src 'self' https://192.168.1.5:8643;" in c)
        assertTrue("connect-src 'self' https://192.168.1.5:8643;" in c)
        assertTrue("frame-ancestors 'none'" in c)
        assertEquals(StaticAssets.CSP, StaticAssets.csp(null))
    }
}
