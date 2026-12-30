package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.core.Trees
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Asks Claude Code which models this account can use, for core/Models.kt's catalog: the
 * stream-json `initialize` control request (what the Agent SDKs' `supportedModels()` sends) in a
 * throwaway session (`sessions/models-<random>`, the usual isolation and token). No prompt is
 * sent, so it costs nothing; it takes a few seconds on the BLU.
 */
object ModelDiscovery {
    private const val PREFIX = "models-"
    private const val TIMEOUT_S = 60L

    /** The `response` object of Claude Code's answer. Throws on failure or timeout. */
    fun run(paths: Paths): JSONObject {
        removeSessions(paths)
        val id = PREFIX + ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        try {
            if (!paths.claudeBinary.isFile) throw IllegalStateException("Claude Code isn't installed")
            val p = Proot.sessionCommand(paths, id, listOf(ProotLauncher.CLAUDE,
                "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose"))
                .redirectErrorStream(true).start()
            val answer = AtomicReference<JSONObject?>()
            val tail = StringBuilder()
            val reader = thread(isDaemon = true, name = "carapace-models-out") {
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        if (answer.get() != null) return@forEachLine
                        val o = try { JSONObject(line) } catch (e: Exception) {
                            synchronized(tail) { tail.append(line.take(300)).append('\n'); if (tail.length > 2000) tail.delete(0, tail.length - 2000) }
                            return@forEachLine
                        }
                        val r = o.optJSONObject("response")
                        if (o.optString("type") == "control_response" && r?.optString("request_id") == REQUEST_ID) {
                            answer.set(r)
                            try { p.outputStream.close() } catch (e: Exception) {}
                        }
                    }
                } catch (e: Exception) {}
            }
            try {
                p.outputStream.write((JSONObject().put("type", "control_request").put("request_id", REQUEST_ID)
                    .put("request", JSONObject().put("subtype", "initialize")).toString() + "\n").toByteArray())
                p.outputStream.flush()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
                while (answer.get() == null && reader.isAlive && System.nanoTime() < deadline) reader.join(200)
            } finally {
                if (!p.waitFor(3, TimeUnit.SECONDS)) Processes.killHard(p)
            }
            val r = answer.get() ?: throw IllegalStateException("Claude Code didn't answer" +
                synchronized(tail) { tail.toString().replace(Regex("sk-ant-[A-Za-z0-9_-]*"), "[redacted]").trim().takeLast(300) }
                    .let { if (it.isEmpty()) "" else ": $it" })
            if (r.optString("subtype") != "success")
                throw IllegalStateException("Claude Code refused: ${r.optString("error").take(300)}")
            return r.optJSONObject("response") ?: throw IllegalStateException("an empty answer")
        } finally {
            removeSessions(paths)
        }
    }

    /** Deletes the throwaway sessions (after each run, and at startup). */
    fun removeSessions(paths: Paths) {
        paths.sessions.listFiles()?.filter { it.name.startsWith(PREFIX) }?.forEach {
            try { Trees.delete(it.toPath()) } catch (e: Exception) {}
        }
    }

    private const val REQUEST_ID = "carapace-models"
}
