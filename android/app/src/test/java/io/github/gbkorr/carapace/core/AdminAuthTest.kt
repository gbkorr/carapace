package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.core.AdminAuth.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class AdminAuthTest {
    @get:Rule val tmp = TemporaryFolder()
    private val admin = "a".repeat(48)

    @Test fun decisions() {
        assertEquals(Decision.ALLOW, AdminAuth.decide("127.0.0.1", "127.0.0.1:8642", admin, admin))
        assertEquals(Decision.ALLOW, AdminAuth.decide("::1", "localhost:8642", admin, admin))
        assertEquals(Decision.ALLOW, AdminAuth.decide("::ffff:127.0.0.1", "[::1]:8642", admin, admin))
        // Loopback, but no or the wrong token (a session on the phone, a page in another app).
        assertEquals(Decision.FORBIDDEN, AdminAuth.decide("127.0.0.1", "127.0.0.1:8642", null, admin))
        assertEquals(Decision.FORBIDDEN, AdminAuth.decide("127.0.0.1", "127.0.0.1:8642", "", admin))
        assertEquals(Decision.FORBIDDEN, AdminAuth.decide("127.0.0.1", "127.0.0.1:8642", admin.dropLast(1), admin))
        assertEquals(Decision.FORBIDDEN, AdminAuth.decide("127.0.0.1", "127.0.0.1:8642", "b".repeat(48), admin))
        // From the LAN: not there at all, even with the right token.
        assertEquals(Decision.NOT_FOUND, AdminAuth.decide("192.168.1.20", "192.168.1.5:8642", admin, admin))
        assertEquals(Decision.NOT_FOUND, AdminAuth.decide("192.168.1.20", "127.0.0.1:8642", admin, admin))
        assertEquals(Decision.NOT_FOUND, AdminAuth.decide("fe80::1", "127.0.0.1:8642", admin, admin))
        assertEquals(Decision.NOT_FOUND, AdminAuth.decide(null, "127.0.0.1:8642", admin, admin))
        // Loopback connection, but a name that isn't (DNS rebinding) or no Host.
        assertEquals(Decision.NOT_FOUND, AdminAuth.decide("127.0.0.1", "evil.example:8642", admin, admin))
        assertEquals(Decision.NOT_FOUND, AdminAuth.decide("127.0.0.1", null, admin, admin))
        assertTrue(AdminAuth.pageVisible("127.0.0.1", "127.0.0.1:8642"))
        assertFalse(AdminAuth.pageVisible("10.0.0.2", "10.0.0.1:8642"))
    }

    @Test fun loopbackLiterals() {
        for (a in listOf("127.0.0.1", "127.1.2.3", "/127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1",
                "0:0:0:0:0:ffff:127.0.0.1", "::1%lo"))
            assertTrue(a, AdminAuth.isLoopback(a))
        for (a in listOf("", "localhost", "128.0.0.1", "10.0.0.1", "192.168.0.127", "::2", "::", "1::1", "::ffff:10.0.0.1",
                "127.0.0.256", "127.0.0", "127.0.0.1.5", "fe80::1", "::ffff:7f00:1:1", "1:0:0:0:0:0:0:1", "abc"))
            assertFalse(a, AdminAuth.isLoopback(a))
        for (h in listOf("127.0.0.1:8642", "localhost:8642", "LOCALHOST", "[::1]:8642", "127.0.0.1"))
            assertTrue(h, AdminAuth.isLoopbackHost(h))
        for (h in listOf("", "192.168.1.5:8642", "localhost.evil.example:8642", "127.0.0.1.nip.io", "[::2]:8642"))
            assertFalse(h, AdminAuth.isLoopbackHost(h))
    }

    @Test fun tokenFileMakesKeepsAndRotates() {
        val f = File(tmp.root, "host/admin-token")
        val t = TokenFile(f)
        val first = t.get()
        assertEquals(48, first.length)
        assertTrue(first.matches(Regex("[0-9a-f]{48}")))
        assertEquals(first, f.readText())
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())))
        assertEquals(first, TokenFile(f).get()) // kept across restarts
        assertTrue(t.matches(first))
        assertFalse(t.matches(null))
        assertFalse(t.matches(first.uppercase()))
        val second = t.rotate()
        assertNotEquals(first, second)
        assertFalse(t.matches(first)) // old cookies stop working at once
        assertTrue(t.matches(second))
        assertEquals(second, TokenFile(f).get())
        assertFalse(File(f.parentFile, ".admin-token.tmp").exists())
        // A short or empty file is replaced.
        f.writeText("short")
        assertEquals(48, TokenFile(f).get().length)
    }
}
