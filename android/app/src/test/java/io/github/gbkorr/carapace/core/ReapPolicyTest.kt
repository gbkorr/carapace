package io.github.gbkorr.carapace.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ReapPolicyTest {
    private val hour = 3_600_000L
    private val mb = 1024L * 1024

    @Test fun idleOnesGo() {
        val now = 100 * hour
        val d = ReapPolicy.select(listOf(
            ReapCandidate("old", now - 40 * hour, 1, busy = false),
            ReapCandidate("fresh", now - 1 * hour, 1, busy = false),
            ReapCandidate("oldBusy", now - 50 * hour, 1, busy = true),
        ), now, 36 * hour, 1000 * mb)
        assertEquals(listOf(ReapDecision("old", ReapDecision.IDLE)), d)
    }

    @Test fun storageCapLeastRecentFirstNeverBusy() {
        val now = 100 * hour
        val d = ReapPolicy.select(listOf(
            ReapCandidate("a", now - 5 * hour, 400 * mb, busy = true),   // oldest, but running
            ReapCandidate("b", now - 4 * hour, 300 * mb, busy = false),
            ReapCandidate("c", now - 3 * hour, 300 * mb, busy = false),
            ReapCandidate("d", now - 1 * hour, 300 * mb, busy = false),
        ), now, 36 * hour, 800 * mb)
        // 1300 MB: b (→1000), c (→700 ≤ 800). a is busy and counts toward the total.
        assertEquals(listOf(ReapDecision("b", ReapDecision.STORAGE), ReapDecision("c", ReapDecision.STORAGE)), d)
    }

    @Test fun idleDeletionsCountTowardTheCap() {
        val now = 100 * hour
        val d = ReapPolicy.select(listOf(
            ReapCandidate("old", now - 40 * hour, 900 * mb, busy = false),
            ReapCandidate("new", now - 1 * hour, 100 * mb, busy = false),
        ), now, 36 * hour, 500 * mb)
        assertEquals(listOf(ReapDecision("old", ReapDecision.IDLE)), d)
    }

    @Test fun onlyBusyOverCapDeletesNothing() {
        val d = ReapPolicy.select(listOf(ReapCandidate("x", 0, 10 * mb, busy = true)), 1, hour, 1 * mb)
        assertEquals(emptyList<ReapDecision>(), d)
    }
}
