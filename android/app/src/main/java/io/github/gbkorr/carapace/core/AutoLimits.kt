package io.github.gbkorr.carapace.core

import java.io.File

/**
 * What the phone has, for the automatic limits: `MemTotal` and `SwapTotal` from /proc/meminfo
 * and lmkd's `ro.lmk.swap_free_low_percentage` (its kill floor is that share of SwapTotal; AOSP's
 * default is 10 when the property isn't set).
 */
data class PhoneMemory(val memTotalMb: Long, val swapTotalMb: Long, val floorPct: Long) {
    /** lmkd's floor (MiB): under it, with the low watermark breached, lmkd starts killing. */
    val floorMb: Long get() = swapTotalMb * floorPct / 100

    fun toJson(): org.json.JSONObject = org.json.JSONObject().put("memTotalMb", memTotalMb).put("swapTotalMb", swapTotalMb)
        .put("floorPct", floorPct).put("floorMb", floorMb)

    companion object {
        /** From /proc/meminfo's text; null if MemTotal is missing. */
        fun parse(meminfo: String, floorPct: Long?): PhoneMemory? {
            fun mb(key: String) = meminfo.lineSequence().firstOrNull { it.startsWith("$key:") }
                ?.substringAfter(':')?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toLongOrNull()?.div(1024)
            return PhoneMemory(mb("MemTotal") ?: return null, mb("SwapTotal") ?: 0, floorPct ?: DEFAULT_FLOOR_PCT)
        }

        fun read(floorPct: Long?, meminfo: File = File("/proc/meminfo")): PhoneMemory? =
            try { parse(meminfo.readText(), floorPct) } catch (e: Exception) { null }

        const val DEFAULT_FLOOR_PCT = 10L
    }
}

/**
 * The automatic `maxConcurrentExec` and `maxConcurrentTurns` (settings value `"auto"`, the
 * default), prioritising stability (android/README.md → Settings):
 *
 * - **Memory for commands** = MemTotal / 2 − lmkd's floor. Android, the phone's other apps and
 *   Carapace itself take about half of RAM; under lmkd's floor Carapace is at risk. On the BLU
 *   (3648 MiB, floor 376 MiB) that's 1448 MiB, under the 1.8–2.3 GB of concurrent command memory
 *   at which lmkd killed the app in the experiments.
 * - **Execution slots** = that / [JOB_MB] (one heavy command: a 400 MB numpy array or a headless
 *   browser, with its interpreter and an allocation burst's headroom), at least 1, at most
 *   [MAX_EXEC] (phones have 2–4 fast cores: more commands at once slow each other down rather
 *   than finish sooner). BLU: 2.
 * - **Turns** with execution slots = that / [TURN_MB] (Claude Code's own memory during a turn,
 *   ~35 MB private, up to ~70 MB with a long conversation, plus the small processes it runs
 *   outside slots), 2 to [MAX_TURNS]. BLU: 8. Memory isn't really what limits turns then (API rate
 *   limits and spend are). With the `"turns"` strategy every turn may run commands, so turns get
 *   the execution slots' number.
 */
object AutoLimits {
    const val JOB_MB = 600L
    /**
     * Sub-agents at once per session (`CLAUDE_CODE_MAX_CONCURRENT_SUBAGENTS`; Claude Code's own
     * default is 32 on ≤ 4 GB): memory for commands / [SUBAGENT_MB], 2 to [MAX_SUBAGENTS]. A
     * sub-agent itself costs Claude Code ~6–10 MB; its commands share the session's execution
     * slot, so this bounds how many may run at once under it. BLU: 4 (about 4
     * on ≤ 4 GB phones).
     */
    const val SUBAGENT_MB = 350L
    const val MAX_SUBAGENTS = 8
    const val TURN_MB = 170L
    const val MAX_EXEC = 4
    const val MAX_TURNS = 16
    /** When /proc/meminfo can't be read: the BLU's numbers (the smallest phone Carapace targets). */
    val FALLBACK = PhoneMemory(3648, 2507, 15)

    fun commandMemoryMb(p: PhoneMemory): Long = (p.memTotalMb / 2 - p.floorMb).coerceAtLeast(0)

    /**
     * What a session's agent costs in memory, per app (measured on the BLU): MB a
     * turn and per execution slot, and how long it stays warm after a turn. Claude Code ~35 MB warm
     * and up to ~170 MB in a turn ([TURN_MB]). Each backend gives its own (AgentBackend.limits;
     * OpenCarapace's in its OpenCodeBackend).
     */
    data class AgentProfile(val turnMb: Long, val execMb: Long, val warmMinutes: Double)
    val CLAUDE = AgentProfile(TURN_MB, JOB_MB, 5.0)
    /** This app's (its backend's). */
    val current: AgentProfile get() = io.github.gbkorr.carapace.Backends.current.limits

    fun execSlots(p: PhoneMemory, a: AgentProfile = CLAUDE): Int = (commandMemoryMb(p) / a.execMb).coerceIn(1, MAX_EXEC.toLong()).toInt()

    fun subagents(p: PhoneMemory): Int = (commandMemoryMb(p) / SUBAGENT_MB).coerceIn(2, MAX_SUBAGENTS.toLong()).toInt()

    fun turns(p: PhoneMemory, strategy: String, a: AgentProfile = CLAUDE): Int =
        if (strategy == "exec") (commandMemoryMb(p) / a.turnMb).coerceIn(2, MAX_TURNS.toLong()).toInt() else execSlots(p, a)
}
