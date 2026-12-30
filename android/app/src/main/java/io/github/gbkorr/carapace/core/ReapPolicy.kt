package io.github.gbkorr.carapace.core

/** What the reaper knows about a session. Busy = a turn running or queued: never deleted. */
data class ReapCandidate(val id: String, val lastActivity: Long, val sizeBytes: Long, val busy: Boolean)

data class ReapDecision(val id: String, val reason: String) {
    companion object {
        const val IDLE = "idle"
        const val STORAGE = "storage"
    }
}

object ReapPolicy {
    /**
     * Sessions to delete: first every non-busy one idle longer than [idleDeleteMs]; then, while
     * the remaining total size (busy ones count too) is over [capBytes], the least recently
     * active non-busy ones.
     */
    fun select(candidates: List<ReapCandidate>, now: Long, idleDeleteMs: Long, capBytes: Long): List<ReapDecision> {
        val out = mutableListOf<ReapDecision>()
        val remaining = mutableListOf<ReapCandidate>()
        for (c in candidates) {
            if (!c.busy && now - c.lastActivity > idleDeleteMs) out += ReapDecision(c.id, ReapDecision.IDLE)
            else remaining += c
        }
        var total = remaining.sumOf { it.sizeBytes }
        if (total > capBytes) {
            for (c in remaining.filter { !it.busy }.sortedWith(compareBy({ it.lastActivity }, { it.id }))) {
                if (total <= capBytes) break
                out += ReapDecision(c.id, ReapDecision.STORAGE)
                total -= c.sizeBytes
            }
        }
        return out
    }
}
