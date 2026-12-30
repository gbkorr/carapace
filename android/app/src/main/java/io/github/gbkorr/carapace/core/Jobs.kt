package io.github.gbkorr.carapace.core

import org.json.JSONObject

/**
 * A long task's state for the admin page (the Linux system's build, Claude Code's install): `phase` is
 * `idle`, a running phase, or `done` / `failed` / `cancelled`; `done`/`total` bytes for a progress
 * bar (`total` -1 = unknown). Thread-safe snapshots.
 */
class JobState(private val clock: () -> Long = System::currentTimeMillis) {
    private var phase = IDLE
    private var detail: String? = null
    private var done = 0L
    private var total = -1L
    private var message: String? = null
    private var startedAt = 0L
    private var finishedAt = 0L
    private var extra = JSONObject()
    @Volatile var cancelRequested = false
        private set

    @Synchronized fun running() = phase !in FINISHED
    @Synchronized fun phase() = phase

    /** Starts a new run (false if one is running). */
    @Synchronized fun begin(phase: String, detail: String? = null): Boolean {
        if (running()) return false
        this.phase = phase; this.detail = detail; done = 0; total = -1; message = null
        startedAt = clock(); finishedAt = 0; extra = JSONObject(); cancelRequested = false
        return true
    }

    @Synchronized fun step(phase: String, detail: String? = null, total: Long = -1) {
        this.phase = phase; this.detail = detail; this.done = 0; this.total = total
    }

    @Synchronized fun progress(done: Long, total: Long = this.total) { this.done = done; this.total = total }

    @Synchronized fun put(key: String, value: Any?) { extra.put(key, value ?: JSONObject.NULL) }

    @Synchronized fun finish(phase: String, message: String? = null) {
        this.phase = phase; this.message = message; finishedAt = clock()
    }

    fun cancel(): Boolean { if (!running()) return false; cancelRequested = true; return true }

    /** Back to idle after a finished run (the admin page's "Close"). */
    @Synchronized fun reset() { if (!running()) { phase = IDLE; message = null; detail = null; extra = JSONObject() } }

    @Synchronized fun toJson(): JSONObject {
        val o = JSONObject().put("phase", phase).put("running", running())
            .put("detail", detail ?: JSONObject.NULL).put("done", done).put("total", total)
            .put("message", message ?: JSONObject.NULL).put("startedAt", startedAt).put("finishedAt", finishedAt)
        for (k in extra.keys()) o.put(k, extra.get(k))
        return o
    }

    companion object {
        const val IDLE = "idle"
        const val DONE = "done"
        const val FAILED = "failed"
        const val CANCELLED = "cancelled"
        val FINISHED = setOf(IDLE, DONE, FAILED, CANCELLED)
    }
}
