package io.github.gbkorr.carapace.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleasesTest {
    @Test fun sha256Hashes() {
        assertTrue(Sha256Text.isHash("a".repeat(64)))
        assertFalse(Sha256Text.isHash("B".repeat(64))) // lowercase only (manifests are lowercased first)
        assertFalse(Sha256Text.isHash("abc123"))
        assertFalse(Sha256Text.isHash(null))
    }

    @Test fun versions() {
        assertTrue(Versions.compare("2.1.358", "2.1.357") > 0)
        assertTrue(Versions.compare("2.1.99", "2.1.100") < 0)
        assertTrue(Versions.compare("10.0.0", "9.99.99") > 0)
        assertEquals(0, Versions.compare("2.1.357", "2.1.357"))
        assertTrue(Versions.compare("2.1.357", "2.1.357-beta.1") > 0)
        assertTrue(Versions.compare("2.1.357-beta.2", "2.1.357-beta.1") > 0)
        assertThrows(IllegalArgumentException::class.java) { Versions.compare("2.1", "2.1.0") }
        assertFalse(Versions.valid("<html>"))
        assertFalse(Versions.valid("2.1.358\n"))
        assertEquals("2.1.357", Versions.fromVersionOutput("2.1.357 (Claude Code)\n"))
        assertEquals("2.1.358", Versions.fromVersionOutput("some warning\n2.1.358 (Claude Code)"))
        assertNull(Versions.fromVersionOutput("bash: claude: not found"))
    }

    @Test fun channelsAndManifest() {
        assertEquals("2.1.358", ClaudeReleases.parseChannel("2.1.358\n"))
        assertThrows(IllegalArgumentException::class.java) { ClaudeReleases.parseChannel("<!doctype html>") }
        assertEquals("https://d/x/stable", ClaudeReleases.channelUrl("https://d/x/", "stable"))
        assertThrows(IllegalArgumentException::class.java) { ClaudeReleases.channelUrl("https://d", "nightly") }

        // The shape of downloads.claude.ai's manifest.json (2.1.358, trimmed).
        val m = """{"version":"2.1.358","manifestSignatureEnforcement":"flag","buildDate":"2026-12-24T02:07:36Z",
            "platforms":{"darwin-arm64":{"binary":"claude","checksum":"${"1".repeat(64)}","size":5},
            "linux-arm64":{"binary":"claude","checksum":"8e28298e689f84b8fbe66f09ecf9acade601a50383a2bf4631bb33dd1c21c401","size":350676552}}}"""
        val a = ClaudeReleases.parseManifest(m, expectVersion = "2.1.358")
        assertEquals(ClaudeArtifact("2.1.358", "linux-arm64", "claude", "8e28298e689f84b8fbe66f09ecf9acade601a50383a2bf4631bb33dd1c21c401", 350676552), a)
        assertEquals("https://d/2.1.358/linux-arm64/claude", ClaudeReleases.binaryUrl("https://d", a))
        assertEquals("https://d/2.1.358/manifest.zst.json", ClaudeReleases.manifestUrl("https://d", "2.1.358", zst = true))
        assertThrows(IllegalArgumentException::class.java) { ClaudeReleases.parseManifest(m, expectVersion = "2.1.357") }
        assertThrows(IllegalArgumentException::class.java) { ClaudeReleases.parseManifest(m, platform = "linux-x64") }
        assertThrows(IllegalArgumentException::class.java) { ClaudeReleases.parseManifest("not json") }
        assertThrows(IllegalArgumentException::class.java) {
            ClaudeReleases.parseManifest("""{"version":"1.0.0","platforms":{"linux-arm64":{"checksum":"xyz","size":1}}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClaudeReleases.parseManifest("""{"version":"1.0.0","platforms":{"linux-arm64":{"checksum":"${"a".repeat(64)}","size":0}}}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClaudeReleases.parseManifest("""{"version":"1.0.0","platforms":{"linux-arm64":{"binary":"../x","checksum":"${"a".repeat(64)}","size":3}}}""")
        }
    }

    @Test fun freeSpace() {
        val mb = 1024L * 1024
        assertNull(FreeSpace.problem(2000 * mb, 1000 * mb, "x"))
        assertNull(FreeSpace.problem(1200 * mb, 1000 * mb, "x"))
        val p = FreeSpace.problem(1100 * mb, 1000 * mb, "the image")!!
        assertTrue(p, p.contains("the image") && p.contains("1200 MB") && p.contains("1100 MB free"))
    }
}
