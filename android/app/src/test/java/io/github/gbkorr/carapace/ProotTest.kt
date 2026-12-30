package io.github.gbkorr.carapace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProotTest {
    @Test fun loopbackAddressIsStableAndOutside127_0() {
        val ids = (1..2000).map { "s-$it" } + listOf("login-0a1b2c3d4e5f", "models-abc", "debug", "x")
        val addresses = ids.map { Proot.loopbackAddress(it) }
        for (a in addresses) {
            val parts = a.split(".").map { it.toInt() }
            assertEquals(4, parts.size)
            assertEquals(127, parts[0])
            assertTrue(a, parts[1] in 1..254)
            assertTrue(a, parts[2] in 0..255)
            assertTrue(a, parts[3] in 1..254)
        }
        assertEquals(Proot.loopbackAddress("s-1"), Proot.loopbackAddress("s-1"))
        assertNotEquals(Proot.loopbackAddress("s-1"), Proot.loopbackAddress("s-2"))
        assertTrue(addresses.toSet().size > ids.size - 3) // a collision is ~1 in 16 million per pair
    }
}
