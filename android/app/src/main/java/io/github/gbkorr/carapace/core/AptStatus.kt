package io.github.gbkorr.carapace.core

/**
 * What rootfs/bootstrap/guest.sh prints while it builds or upgrades the Linux system, as progress
 * for the admin page (android/README.md → The Linux system):
 * - `carapace:phase NAME` (recovering, updating, downloading, installing, configuring, finishing, checking);
 * - apt's `APT::Status-Fd` lines: `dlstatus:<n>:<percent>:<text>` while downloading (apt's
 *   percent is by bytes), `pmstatus:<package>:<percent>:<text>` while dpkg runs (Unpacking …,
 *   Configuring …; over the whole dpkg run), `pmerror:<package>:<percent>:<text>`, `pmconffile:…`;
 *   a package name can hold `:` (`libc6:arm64`), the text too, so the percent is the first field
 *   that is a number;
 * - `carapace:inst PACKAGE OLD NEW` (the check step: what an upgrade would install; OLD `-` for new);
 * - `carapace:log LINE` (the end of a failed command's log), `carapace:error TEXT`, `carapace:done`.
 * Anything else is ignored. Not thread-safe: one reader feeds it, readers take [snapshot]s.
 */
class AptProgress {
    data class Inst(val name: String, val from: String?, val to: String)

    var phase: String? = null; private set
    /** 0–100 per apt run; the download and install runs of one step add up (see [overall]). */
    var downloadPercent = 0.0; private set
    var installPercent = 0.0; private set
    /** The package dpkg is on, and what it does ("Unpacking golang-1.24-src"). */
    var current: String? = null; private set
    val inst = mutableListOf<Inst>()
    val errors = mutableListOf<String>()
    val log = mutableListOf<String>()
    var error: String? = null; private set
    var done = false; private set
    var lines = 0; private set

    fun line(raw: String) {
        val s = raw.trimEnd('\r', '\n')
        lines++
        when {
            s.startsWith("carapace:phase ") -> {
                phase = s.substringAfter(' ').trim()
                // An upgrade runs apt more than once per phase; the bar restarts with the phase.
                if (phase == "downloading") downloadPercent = 0.0
                if (phase == "installing") installPercent = 0.0
            }
            s.startsWith("carapace:inst ") -> {
                val p = s.removePrefix("carapace:inst ").trim().split(Regex("\\s+"))
                if (p.size >= 3 && inst.none { it.name == p[0] }) inst += Inst(p[0], p[1].takeIf { it != "-" }, p[2])
            }
            s.startsWith("carapace:log ") -> { log += s.removePrefix("carapace:log "); if (log.size > 40) log.removeAt(0) }
            s.startsWith("carapace:error ") -> error = s.removePrefix("carapace:error ").trim()
            s == "carapace:done" -> done = true
            s.startsWith("dlstatus:") -> status(s)?.let { (_, pct, _) -> downloadPercent = maxOf(downloadPercent, pct) }
            s.startsWith("pmstatus:") -> status(s)?.let { (pkg, pct, text) ->
                installPercent = maxOf(installPercent, pct)
                current = text.ifEmpty { pkg }
            }
            s.startsWith("pmerror:") -> status(s)?.let { (pkg, _, text) -> errors += "$pkg: $text"; if (errors.size > 20) errors.removeAt(0) }
        }
    }

    /**
     * One number for one bar, 0–100: downloading counts [DOWNLOAD_SHARE] of it, dpkg the rest
     * but the last 2 % (hooks, links, the check); phases before the download count 0.
     */
    fun overall(): Double = when (phase) {
        null, "recovering", "updating", "checking" -> 0.0
        "downloading" -> downloadPercent * DOWNLOAD_SHARE / 100
        "installing" -> DOWNLOAD_SHARE + installPercent * (98 - DOWNLOAD_SHARE) / 100
        else -> 98.0
    }

    companion object {
        /** Of the build's ~17 min, the 935 MB download took 3–5 (measured on the BLU). */
        const val DOWNLOAD_SHARE = 25.0
        /** Phases with no progress of their own. */
        val UNMEASURED = setOf("recovering", "updating", "checking")

        /** `kind:<fields…>:<percent>:<text>` → (fields, percent, text), or null. */
        fun status(s: String): Triple<String, Double, String>? {
            val parts = s.split(':')
            if (parts.size < 3) return null
            for (i in 2 until parts.size) {
                val pct = parts[i].toDoubleOrNull() ?: continue
                if (pct < 0 || pct > 100.0001) continue
                return Triple(parts.subList(1, i).joinToString(":"), minOf(pct, 100.0), parts.drop(i + 1).joinToString(":").trim())
            }
            return null
        }
    }
}
