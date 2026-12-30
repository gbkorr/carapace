package io.github.gbkorr.carapace.core

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoLimitsTest {
    private fun phone(gib: Double, swapGib: Double, pct: Long) = PhoneMemory((gib * 1024).toLong(), (swapGib * 1024).toLong(), pct)

    @Test fun theDocumentedPhones() {
        // The BLU B1661V: MemTotal 3648 MiB, zram 2507 MiB, ro.lmk.swap_free_low_percentage 15.
        val blu = PhoneMemory(3648, 2507, 15)
        assertEquals(376, blu.floorMb)
        assertEquals(1448, AutoLimits.commandMemoryMb(blu))
        assertEquals(2, AutoLimits.execSlots(blu))
        assertEquals(8, AutoLimits.turns(blu, "exec"))
        assertEquals(2, AutoLimits.turns(blu, "turns"))
        // 6 GB (MemTotal ~5.5 GiB, zram half of RAM): 3; with a 10 % floor, 4.
        assertEquals(3, AutoLimits.execSlots(phone(5.5, 2.75, 15)))
        assertEquals(4, AutoLimits.execSlots(phone(5.6, 2.8, 10)))
        assertEquals(14, AutoLimits.turns(phone(5.5, 2.75, 15), "exec"))
        // 8 and 12 GB: the cap.
        assertEquals(4, AutoLimits.execSlots(phone(7.5, 4.0, 15)))
        assertEquals(16, AutoLimits.turns(phone(7.5, 4.0, 15), "exec"))
        assertEquals(4, AutoLimits.execSlots(phone(11.3, 6.0, 10)))
        // Tiny or odd: never below 1 slot / 2 turns.
        assertEquals(1, AutoLimits.execSlots(phone(2.0, 1.0, 15)))
        assertEquals(2, AutoLimits.turns(phone(1.0, 2.0, 50), "exec"))
        assertEquals(2, AutoLimits.execSlots(PhoneMemory(3000, 0, 15))) // no swap: floor 0 → 1500/600
    }

    @Test fun parsesMeminfo() {
        val p = PhoneMemory.parse("MemTotal:        3732940 kB\nMemFree: 1 kB\nSwapTotal:       2569212 kB\n", 15)!!
        assertEquals(PhoneMemory(3645, 2508, 15), p)
        assertEquals(PhoneMemory(3645, 0, 10), PhoneMemory.parse("MemTotal: 3732940 kB\n", null))
        assertEquals(null, PhoneMemory.parse("nothing", 15))
    }
}
