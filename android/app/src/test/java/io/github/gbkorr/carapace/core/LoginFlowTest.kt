package io.github.gbkorr.carapace.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class LoginFlowTest {
    private val token = "sk-ant-oat01-" + "Ab_-".repeat(23) + "xyz" // 108 characters
    private val saved = CopyOnWriteArrayList<String>()
    private val cleanups = AtomicInteger()
    private val logs = CopyOnWriteArrayList<String>()
    private val fakes = CopyOnWriteArrayList<FakeSetupToken>()
    private var flow: LoginFlow? = null

    /**
     * setup-token's terminal: the URL, then the code. Like the real TUI, the code is only
     * submitted by an Enter that arrives as a write of its own (a write with both is a paste).
     */
    inner class FakeSetupToken(val good: String = "good#state", val urlChunks: List<String>? = null, val exitEarly: Boolean = false) : LoginProcess {
        private val pipe = Pipe.open()
        private val out = Channels.newOutputStream(pipe.sink())
        override val output: InputStream = Channels.newInputStream(pipe.source())
        val writes = CopyOnWriteArrayList<String>()
        @Volatile var alive = true
        @Volatile var killed = false
        private var typed = StringBuilder()

        init {
            Thread {
                Thread.sleep(30)
                val chunks = urlChunks ?: listOf(
                    "\u001b[?25l\u001b[2J\u001b[1mWelcome\u001b[0m\r\nBrowser didn't open? Use the url below\r\n",
                    "\u001b]8;;https://claude.ai/oauth/authorize?code=true&state=s1\u0007https://claude.ai/oauth/authorize?code=true&state=s1\u001b]8;;\u0007\r\n",
                    "Paste code here if prompted > ",
                )
                for (c in chunks) { emit(c); Thread.sleep(10) }
                if (exitEarly) { emit("\r\nError: something broke sk-ant-oat01-secretsecretsecretsecret\r\n"); exit() }
            }.apply { isDaemon = true }.start()
        }

        fun emit(s: String) = synchronized(out) { if (alive) try { out.write(s.toByteArray()); out.flush() } catch (e: Exception) {} }
        fun exit() { alive = false; try { out.close() } catch (e: Exception) {} }

        override fun write(bytes: ByteArray) {
            val s = String(bytes)
            writes += s
            if (s == "\r") {
                val code = typed.toString(); typed = StringBuilder()
                Thread {
                    Thread.sleep(20)
                    if (code == good) {
                        emit("\r\n\u001b[32m✓\u001b[0m Long-lived authentication token created successfully!\r\n\r\nYour OAuth token (valid for 1 year):\r\n\r\n")
                        // The token split across two writes: it mustn't be taken half-done.
                        emit("\u001b[1m" + token.substring(0, 50)); Thread.sleep(30)
                        emit(token.substring(50) + "\u001b[0m\r\n\r\nStore this token securely.\r\n")
                    } else {
                        emit("\r\n\u001b[31mOAuth error: Invalid code\u001b[0m\r\n"); exit()
                    }
                }.apply { isDaemon = true }.start()
            } else {
                typed.append(s)
            }
        }

        override fun isAlive() = alive
        override fun kill() { killed = true; exit() }
    }

    private fun newFlow(launcher: LoginLauncher? = null, urlTimeoutMs: Long = 5000, codeTimeoutMs: Long = 5000, submitTimeoutMs: Long = 5000) =
        LoginFlow(
            launcher ?: LoginLauncher { FakeSetupToken().also { fakes += it } },
            saveToken = { saved += it },
            cleanup = { cleanups.incrementAndGet() },
            enterDelayMs = 50, urlTimeoutMs = urlTimeoutMs, codeTimeoutMs = codeTimeoutMs, submitTimeoutMs = submitTimeoutMs,
            log = { logs += it },
        ).also { flow = it }

    @After fun tearDown() { flow?.shutdown() }

    private fun waitFor(f: LoginFlow, vararg states: LoginFlow.State, ms: Long = 5000) {
        val end = System.currentTimeMillis() + ms
        while (f.current !in states) {
            if (System.currentTimeMillis() > end) throw AssertionError("still ${f.current}, wanted ${states.toList()}")
            Thread.sleep(10)
        }
    }

    @Test fun signInSuccess() {
        val f = newFlow()
        assertEquals("idle", f.snapshot().getString("state"))
        assertEquals("starting", f.start().getString("state"))
        waitFor(f, LoginFlow.State.WAITING_CODE)
        assertEquals("https://claude.ai/oauth/authorize?code=true&state=s1", f.snapshot().getString("url"))
        // A second start while active keeps the same attempt.
        assertEquals(1, f.start().getInt("attempt"))
        assertEquals(1, fakes.size)
        assertEquals(LoginFlow.SubmitResult.OK, f.submit("  good#state \n"))
        assertEquals("submitting", f.snapshot().getString("state"))
        waitFor(f, LoginFlow.State.SUCCESS)
        assertEquals(listOf(token), saved)
        // The code and Enter were separate writes, in that order.
        assertEquals(listOf("good#state", "\r"), fakes[0].writes)
        assertTrue(fakes[0].killed)
        assertEquals(1, cleanups.get())
        val snap = f.snapshot().toString()
        assertFalse(snap.contains("sk-ant"))
        assertTrue(f.snapshot().isNull("url"))
        assertFalse(logs.any { it.contains("sk-ant") })
        // Done: submitting again is refused; reset goes back to idle.
        assertEquals(LoginFlow.SubmitResult.NOT_WAITING, f.submit("good#state"))
        f.reset()
        assertEquals("idle", f.snapshot().getString("state"))
    }

    @Test fun wrongCodeFails() {
        val f = newFlow()
        f.start()
        waitFor(f, LoginFlow.State.WAITING_CODE)
        f.submit("bad#code")
        waitFor(f, LoginFlow.State.FAILED)
        val msg = f.snapshot().getString("message")
        assertTrue(msg, msg.contains("Invalid code"))
        assertTrue(saved.isEmpty())
        assertEquals(1, cleanups.get())
        // A new attempt starts a new process.
        assertEquals(2, f.start().getInt("attempt"))
        waitFor(f, LoginFlow.State.WAITING_CODE)
        assertEquals(2, fakes.size)
    }

    @Test fun badCodesRefusedBeforeWriting() {
        val f = newFlow()
        assertEquals(LoginFlow.SubmitResult.NOT_WAITING, f.submit("abc"))
        f.start()
        waitFor(f, LoginFlow.State.WAITING_CODE)
        assertEquals(LoginFlow.SubmitResult.BAD_CODE, f.submit(""))
        assertEquals(LoginFlow.SubmitResult.BAD_CODE, f.submit("has space"))
        assertEquals(LoginFlow.SubmitResult.BAD_CODE, f.submit("tab\tcode"))
        assertEquals(LoginFlow.SubmitResult.BAD_CODE, f.submit("x".repeat(2000)))
        assertTrue(fakes[0].writes.isEmpty())
        assertEquals("waiting_code", f.snapshot().getString("state"))
    }

    @Test fun cancelKillsAndCleansUp() {
        val f = newFlow()
        f.start()
        waitFor(f, LoginFlow.State.WAITING_CODE)
        assertTrue(f.cancel())
        assertEquals("cancelled", f.snapshot().getString("state"))
        assertTrue(fakes[0].killed)
        assertEquals(1, cleanups.get())
        assertFalse(f.cancel())
        Thread.sleep(100)
        assertEquals("cancelled", f.snapshot().getString("state")) // the reader's EOF doesn't turn it into "failed"
    }

    @Test fun exitBeforeUrlFailsRedacted() {
        val f = newFlow(LoginLauncher { FakeSetupToken(urlChunks = listOf("Starting…\r\n"), exitEarly = true).also { fakes += it } })
        f.start()
        waitFor(f, LoginFlow.State.FAILED)
        val msg = f.snapshot().getString("message")
        assertTrue(msg, msg.startsWith("setup-token exited before showing a sign-in link"))
        assertTrue(msg, msg.contains("[redacted]") && !msg.contains("sk-ant-oat"))
    }

    @Test fun urlTimeout() {
        val f = newFlow(LoginLauncher { FakeSetupToken(urlChunks = listOf("nothing useful\r\n")).also { fakes += it } }, urlTimeoutMs = 200)
        f.start()
        waitFor(f, LoginFlow.State.FAILED)
        assertTrue(f.snapshot().getString("message").contains("timed out"))
        assertTrue(fakes[0].killed)
    }

    @Test fun pasteWithEnterInOneWriteIsNotSubmitted() {
        // Documents why Enter is separate: a fake that only submits on a lone "\r" times out
        // if the code and Enter come together. (The flow never does that; this checks the fake.)
        val p = FakeSetupToken()
        p.write("good#state\r".toByteArray())
        Thread.sleep(100)
        assertTrue(p.alive)
        p.kill()
    }

    @Test fun launcherFailure() {
        val f = newFlow(LoginLauncher { throw java.io.IOException("no proot") })
        f.start()
        assertEquals("failed", f.snapshot().getString("state"))
        assertTrue(f.snapshot().getString("message").contains("no proot"))
    }

    @Test fun urlInChunksAndPlainText() {
        // No OSC 8, and the URL cut across chunks: taken only once complete.
        val chunks = listOf("Use the url below:\r\nhttps://claude.ai/oauth/author", "ize?code=true&state=s2", "\r\nPaste code here if prompted > ")
        val f = newFlow(LoginLauncher { FakeSetupToken(urlChunks = chunks).also { fakes += it } })
        f.start()
        waitFor(f, LoginFlow.State.WAITING_CODE)
        assertEquals("https://claude.ai/oauth/authorize?code=true&state=s2", f.snapshot().getString("url"))
    }

    @Test fun parsing() {
        assertEquals("Hello world\nnext", LoginFlow.stripAnsi("\u001b[1mHello\u001b[0m \u001b]8;;http://x\u0007world\u001b]8;;\u001b\\\r\nnext").replace("\n\n", "\n"))
        assertEquals("https://claude.ai/oauth/authorize?a=1", LoginFlow.findUrl("\u001b]8;id=1;https://claude.ai/oauth/authorize?a=1\u001b\\link\u001b]8;;\u001b\\"))
        assertNull(LoginFlow.findUrl("\u001b]8;;https://evil.example/oauth?x\u0007x"))
        assertNull(LoginFlow.findUrl("https://claude.ai/oauth/authorize?a=1")) // nothing after it yet
        assertNull(LoginFlow.findUrl("\u001b]8;;https://claude.ai/oauth/authorize?a=1")) // unterminated
        assertEquals(token, LoginFlow.findToken("\u001b[1m$token\u001b[0m\r\n"))
        assertNull(LoginFlow.findToken("\u001b[1m${token.take(60)}"))
        assertEquals("a [redacted] b", LoginFlow.redact("a sk-ant-oat01-xyz_-1 b"))
    }

    /** The real process plumbing, with a bash script standing in for setup-token. */
    @Test fun withScript() {
        val script = File(javaClass.classLoader!!.getResource("fake-setup-token.sh")!!.toURI())
        val procs = CopyOnWriteArrayList<Process>()
        val launcher = LoginLauncher {
            val p = ProcessBuilder("bash", script.path).redirectErrorStream(true).start().also { procs += it }
            object : LoginProcess {
                override val output = p.inputStream
                override fun write(bytes: ByteArray) { p.outputStream.write(bytes); p.outputStream.flush() }
                override fun isAlive() = p.isAlive
                override fun kill() { p.destroyForcibly() }
            }
        }
        val f = newFlow(launcher)
        f.start()
        waitFor(f, LoginFlow.State.WAITING_CODE)
        assertEquals("https://claude.ai/oauth/authorize?code=true&client_id=abc&state=xyz", f.snapshot().getString("url"))
        f.submit("good-code#state")
        waitFor(f, LoginFlow.State.SUCCESS)
        assertEquals(listOf("sk-ant-oat01-" + "A".repeat(95)), saved)
        assertEquals(108, saved[0].length)
        procs[0].waitFor()
        assertFalse(procs[0].isAlive) // killed, not left sleeping

        f.start()
        waitFor(f, LoginFlow.State.WAITING_CODE)
        f.submit("wrong")
        waitFor(f, LoginFlow.State.FAILED)
        val msg = f.snapshot().getString("message")
        assertTrue(msg, msg.contains("OAuth error: Invalid code") && msg.contains("[redacted]") && !msg.contains("sk-ant-should"))
    }
}
