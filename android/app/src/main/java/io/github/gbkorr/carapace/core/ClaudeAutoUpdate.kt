package io.github.gbkorr.carapace.core

import org.json.JSONObject

/**
 * Claude Code updates itself through the app: at server start,
 * right after a Linux system is installed, then daily (core/UpdateLoop.kt, after Debian's updates), the channel (`claudeChannel`, default
 * `latest`) is asked for its version; if it's newer than the installed one, or nothing is
 * installed, [ClaudeInstaller] downloads, verifies, tests (`claude.new --version`) and renames it
 * over the old binary. Running turns aren't touched (their processes keep the old file); a
 * failed or partial download never replaces it. A failure is retried after [RETRY_MS], then the
 * daily check goes on.
 */
class ClaudeAutoUpdate(
    private val installer: AgentInstaller,
    private val rootfsPresent: () -> Boolean,
    private val channel: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) : Periodic {
    override val name = "claude"

    data class Last(
        val at: Long,
        /** "up_to_date", "updated", "installed", "failed", "skipped". */
        val result: String,
        val version: String? = null,
        val message: String? = null,
    )

    @Volatile var last: Last? = null
        private set
    @Volatile override var nextAt: Long = 0
        private set

    /** One check (and install if needed); blocking. Returns what happened and schedules the next. */
    override fun runOnce(): Last {
        val now = clock()
        val r = try { check() } catch (e: Exception) {
            Last(now, "failed", message = e.message ?: e.toString())
        }
        last = r
        nextAt = clock() + if (r.result == "failed" || r.result == "skipped") RETRY_MS else DAILY_MS
        log("claude auto-update: ${r.result}${r.version?.let { " $it" } ?: ""}${r.message?.let { ": $it" } ?: ""}")
        return r
    }

    private fun check(): Last {
        val now = clock()
        if (!rootfsPresent()) return Last(now, "skipped", message = "no Linux system yet")
        if (installer.job.running()) return Last(now, "skipped", message = "an install is running")
        val ch = channel()
        val latest = installer.check(ch)
        val installed = installer.installedVersion()
        val needed = installed == null || try { Versions.compare(latest, installed) > 0 } catch (e: Exception) { false }
        if (!needed) return Last(now, "up_to_date", installed)
        val why = installer.startBlocking(ch, latest)
        if (why != null) return Last(now, "skipped", message = why)
        val job = installer.job.toJson()
        return if (job.optString("phase") == JobState.DONE) Last(now, if (installed == null) "installed" else "updated", latest)
        else Last(now, "failed", latest, job.optString("message").ifEmpty { job.optString("phase") })
    }

    fun toJson(): JSONObject {
        val l = last
        return JSONObject().put("checkedAt", l?.at ?: 0).put("result", l?.result ?: JSONObject.NULL)
            .put("version", l?.version ?: JSONObject.NULL).put("message", l?.message ?: JSONObject.NULL)
            .put("nextAt", nextAt)
    }

    companion object {
        const val DAILY_MS = 24 * 3_600_000L
        const val RETRY_MS = 3_600_000L
    }
}
