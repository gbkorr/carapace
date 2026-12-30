package io.github.gbkorr.carapace.core

import org.json.JSONObject
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** `claude setup-token` running under a pty (the Android side: a throwaway proot session + `script`). */
interface LoginProcess {
    /** Everything the terminal shows (stdout and stderr together). */
    val output: InputStream
    /** One write to the terminal's input, flushed. */
    fun write(bytes: ByteArray)
    fun isAlive(): Boolean
    fun kill()
}

fun interface LoginLauncher {
    fun start(): LoginProcess
}

/**
 * The sign-in flow (android/README.md → "Sign-in"): a small state machine around `claude
 * setup-token`.
 *
 *   idle ──start──▶ starting ──URL seen──▶ waiting_code ──submit(code)──▶ submitting ──token──▶ success
 *                      │                       │                             │
 *                      └──────── exit / timeout / error ──────────────────────┴──▶ failed
 *   any active state ──cancel──▶ cancelled
 *
 * The code is written as one write and Enter (`\r`) as a separate, later one: the TUI takes a
 * single fast write as a paste and wouldn't submit it. The token (`sk-ant-oat…`) is handed to
 * [saveToken] and never kept, logged or returned: the snapshot has no token, messages are
 * redacted, and the terminal buffer is dropped when the flow ends. [cleanup] removes the
 * throwaway session (after success, failure and cancel alike).
 */
class LoginFlow(
    private val launcher: LoginLauncher,
    private val saveToken: (String) -> Unit,
    private val cleanup: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val enterDelayMs: Long = 800,
    private val urlTimeoutMs: Long = 90_000,
    private val codeTimeoutMs: Long = 15 * 60_000,
    private val submitTimeoutMs: Long = 90_000,
    private val log: (String) -> Unit = {},
) {
    enum class State(val json: String, val active: Boolean) {
        IDLE("idle", false), STARTING("starting", true), WAITING_CODE("waiting_code", true),
        SUBMITTING("submitting", true), SUCCESS("success", false), FAILED("failed", false),
        CANCELLED("cancelled", false),
    }

    enum class SubmitResult { OK, NOT_WAITING, BAD_CODE }

    private val lock = Any()
    private var state = State.IDLE
    private var attempt = 0
    private var url: String? = null
    private var message: String? = null
    private var changed = 0L
    private var proc: LoginProcess? = null
    private val buffer = StringBuilder()
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "carapace-login-timer").apply { isDaemon = true }
    }

    /** The state for the admin page: never contains the token. */
    fun snapshot(): JSONObject = synchronized(lock) {
        JSONObject().put("state", state.json).put("attempt", attempt).put("url", url)
            .put("message", message).put("since", changed)
    }

    val current: State get() = synchronized(lock) { state }

    /** Starts a new attempt (an active one is kept and returned as is). */
    fun start(): JSONObject {
        val n: Int
        synchronized(lock) {
            if (state.active) return snapshot()
            n = ++attempt
            buffer.setLength(0)
            url = null; message = null
            set(State.STARTING)
        }
        val p = try {
            launcher.start()
        } catch (e: Exception) {
            fail(n, "couldn't start setup-token: ${e.message ?: e.javaClass.simpleName}")
            return snapshot()
        }
        synchronized(lock) {
            if (attempt != n || state != State.STARTING) { p.kill(); return snapshot() }
            proc = p
        }
        thread(isDaemon = true, name = "carapace-login-reader") { read(n, p) }
        timeout(n, State.STARTING, urlTimeoutMs, "no sign-in link from setup-token")
        return snapshot()
    }

    /** Sends the code from the browser: one write, then Enter as a separate write. */
    fun submit(code: String): SubmitResult {
        val c = code.trim()
        if (c.isEmpty() || c.length > 1024 || c.any { it.code < 0x21 || it.code > 0x7e }) return SubmitResult.BAD_CODE
        val n: Int
        val p: LoginProcess
        synchronized(lock) {
            if (state != State.WAITING_CODE) return SubmitResult.NOT_WAITING
            p = proc ?: return SubmitResult.NOT_WAITING
            n = attempt
            set(State.SUBMITTING)
        }
        thread(isDaemon = true, name = "carapace-login-submit") {
            try {
                p.write(c.toByteArray())
                Thread.sleep(enterDelayMs)
                if (synchronized(lock) { attempt == n && state == State.SUBMITTING }) p.write(byteArrayOf('\r'.code.toByte()))
            } catch (e: Exception) {
                fail(n, "couldn't send the code: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        timeout(n, State.SUBMITTING, submitTimeoutMs, "no token from setup-token after the code was sent")
        return SubmitResult.OK
    }

    /** Stops an active attempt (kills setup-token, removes its session). */
    fun cancel(): Boolean {
        val p: LoginProcess?
        synchronized(lock) {
            if (!state.active) return false
            p = proc; proc = null
            buffer.setLength(0)
            set(State.CANCELLED)
        }
        finish(p)
        return true
    }

    /** Back to idle after a finished attempt (so the page stops showing its result). */
    fun reset() = synchronized(lock) { if (!state.active) { url = null; message = null; set(State.IDLE) } }

    fun shutdown() {
        cancel()
        timer.shutdownNow()
    }

    // ---- internals ----

    private fun set(s: State) {
        state = s
        changed = clock()
        log("login: ${s.json}")
    }

    private fun timeout(n: Int, inState: State, ms: Long, msg: String) {
        try {
            timer.schedule({
                val due = synchronized(lock) { attempt == n && state == inState }
                if (due) fail(n, "$msg (timed out)")
            }, ms, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.RejectedExecutionException) { /* shut down */ }
    }

    private fun read(n: Int, p: LoginProcess) {
        val buf = ByteArray(8192)
        try {
            p.output.use { input ->
                while (true) {
                    val k = input.read(buf)
                    if (k < 0) break
                    val chunk = String(buf, 0, k, Charsets.UTF_8)
                    if (!onOutput(n, chunk)) return
                }
            }
        } catch (e: Exception) { /* killed */ }
        onExit(n)
    }

    /** False once this attempt is over (stop reading). */
    private fun onOutput(n: Int, chunk: String): Boolean {
        var token: String? = null
        synchronized(lock) {
            if (attempt != n || !state.active) return false
            buffer.append(chunk)
            if (buffer.length > MAX_BUFFER) buffer.delete(0, buffer.length - MAX_BUFFER)
            when (state) {
                State.STARTING -> findUrl(buffer)?.let {
                    url = it
                    set(State.WAITING_CODE)
                    timeout(n, State.WAITING_CODE, codeTimeoutMs, "no code was entered")
                }
                State.SUBMITTING -> token = findToken(buffer)
                else -> {}
            }
        }
        val t = token ?: return true
        try {
            saveToken(t)
        } catch (e: Exception) {
            fail(n, "couldn't save the token: ${e.javaClass.simpleName}")
            return false
        }
        val p: LoginProcess?
        synchronized(lock) {
            if (attempt != n) return false
            p = proc; proc = null
            buffer.setLength(0)
            url = null
            message = null
            set(State.SUCCESS)
        }
        finish(p)
        return false
    }

    private fun onExit(n: Int) {
        // A token at the very end of the output is complete once the process has exited.
        val late = synchronized(lock) {
            if (attempt != n || !state.active) return
            if (state == State.SUBMITTING) findToken(buffer.toString() + "\n") else null
        }
        if (late != null) { onOutput(n, "\n"); return }
        val tail = synchronized(lock) {
            if (attempt != n || !state.active) return
            lastLines(buffer)
        }
        val what = when (current) {
            State.STARTING -> "setup-token exited before showing a sign-in link"
            State.WAITING_CODE -> "setup-token exited while waiting for the code"
            else -> "setup-token exited without a token (wrong or expired code?)"
        }
        fail(n, if (tail.isEmpty()) what else "$what: $tail")
    }

    private fun fail(n: Int, msg: String) {
        val p: LoginProcess?
        synchronized(lock) {
            if (attempt != n || !state.active) return
            p = proc; proc = null
            buffer.setLength(0)
            message = redact(msg)
            set(State.FAILED)
        }
        finish(p)
    }

    private fun finish(p: LoginProcess?) {
        try { p?.kill() } catch (e: Exception) {}
        try { cleanup() } catch (e: Exception) { log("login: cleanup: ${e.javaClass.simpleName}") }
    }

    companion object {
        const val MAX_BUFFER = 64 * 1024
        private val OSC = Regex("\u001b\\]([^\u0007\u001b]*)(?:\u0007|\u001b\\\\)")
        private val UNTERMINATED_OSC = Regex("\u001b\\][^\u0007\u001b]*$")
        private val CSI = Regex("\u001b\\[[0-?]*[ -/]*[@-~]")
        private val ESC_OTHER = Regex("\u001b[@-Z\\\\-_]")
        private val URL_RE = Regex("https://(?:claude\\.ai|claude\\.com|console\\.anthropic\\.com|platform\\.claude\\.com)/[^\\s\u0007\u001b\"'<>]*oauth[^\\s\u0007\u001b\"'<>]*")
        /** A token followed by something that can't be part of it (so it's complete). */
        private val TOKEN_RE = Regex("sk-ant-oat[A-Za-z0-9_-]{20,}(?=[^A-Za-z0-9_-])")
        private val REDACT_RE = Regex("sk-ant-[A-Za-z0-9_-]*")

        /** Terminal output as plain text: escape sequences removed, CR as a line break. */
        fun stripAnsi(s: String): String {
            val t = OSC.replace(s, "").let { CSI.replace(it, "") }.let { ESC_OTHER.replace(it, "") }
            val sb = StringBuilder(t.length)
            for (ch in t) when {
                ch == '\r' -> sb.append('\n')
                ch == '\n' || ch == '\t' -> sb.append(ch)
                ch.code < 0x20 || ch.code == 0x7f -> {}
                else -> sb.append(ch)
            }
            return sb.toString()
        }

        /** The sign-in URL: from an OSC 8 hyperlink if there is one (never wrapped), else the text. */
        fun findUrl(raw: CharSequence): String? {
            for (m in OSC.findAll(raw)) {
                val body = m.groupValues[1]
                if (!body.startsWith("8;")) continue
                val target = body.substringAfter(';').substringAfter(';')
                URL_RE.matchEntire(target)?.let { return it.value }
            }
            // An escape sequence still arriving is left out; a URL in the text counts once
            // something follows it (so it isn't cut at a chunk boundary).
            val text = stripAnsi(UNTERMINATED_OSC.replace(raw, ""))
            return URL_RE.find(text)?.takeIf { it.range.last + 1 < text.length && text[it.range.last + 1].isWhitespace() }?.value
        }

        fun findToken(raw: CharSequence): String? = TOKEN_RE.find(stripAnsi(raw.toString()))?.value

        fun redact(s: String): String = REDACT_RE.replace(s, "[redacted]")

        /** The last few non-empty lines of the terminal, for a failure message (redacted, short). */
        fun lastLines(raw: CharSequence, lines: Int = 4, max: Int = 400): String =
            redact(stripAnsi(raw.toString()).lines().map { it.trim() }.filter { it.isNotEmpty() }
                .takeLast(lines).joinToString(" / ")).takeLast(max)
    }
}
