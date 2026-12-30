package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.core.LoginLauncher
import io.github.gbkorr.carapace.core.LoginProcess
import io.github.gbkorr.carapace.core.TokenFile
import io.github.gbkorr.carapace.core.Trees
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/**
 * `claude setup-token` for core/LoginFlow.kt: in a throwaway session (`sessions/login-<random>`,
 * without the current token in its environment) under util-linux `script`, which gives it the
 * pty its TUI needs; its input is the process's stdin pipe. The terminal is made very wide so
 * the URL and the token aren't wrapped.
 */
class ProotLoginLauncher(private val paths: Paths) : LoginLauncher {
    override fun start(): LoginProcess {
        removeLoginSessions(paths)
        val id = "login-" + ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val pb = Proot.sessionCommand(
            paths, id,
            listOf("/usr/bin/script", "-q", "-f", "-e", "-c",
                "stty cols 1000 rows 50 2>/dev/null; exec ${ProotLauncher.CLAUDE} setup-token", "/dev/null"),
            extraEnv = mapOf("TERM" to "xterm-256color"),
            withOauthToken = false,
        ).redirectErrorStream(true)
        val p = pb.start()
        return object : LoginProcess {
            override val output = p.inputStream
            override fun write(bytes: ByteArray) { p.outputStream.write(bytes); p.outputStream.flush() }
            override fun isAlive() = p.isAlive
            override fun kill() { Processes.killHard(p) }
        }
    }

    companion object {
        /** Deletes every throwaway sign-in session (after an attempt, and at startup). */
        fun removeLoginSessions(paths: Paths) {
            paths.sessions.listFiles()?.filter { it.name.startsWith("login-") }?.forEach {
                try { Trees.delete(it.toPath()) } catch (e: Exception) {}
            }
        }

        /**
         * core/AuthState.kt's TokenCheck request: `GET /v1/models?limit=1` with the saved token as
         * a Bearer token (free). Throws without a token or on a network error.
         */
        fun checkToken(paths: Paths): Pair<Int, String?> = apiGet(paths, io.github.gbkorr.carapace.core.TokenCheck.URL, 16 * 1024)

        /**
         * The API's model list with the saved token (core/Models.kt's olderFromApi; free).
         * Throws unless it answers 200 with JSON.
         */
        fun listModels(paths: Paths): org.json.JSONObject {
            val (code, body) = apiGet(paths, io.github.gbkorr.carapace.core.TokenCheck.MODELS_URL, 1024 * 1024)
            if (code != 200 || body == null) throw IllegalStateException("HTTP $code")
            return org.json.JSONObject(body)
        }

        /**
         * A GET to api.anthropic.com with the saved token as a Bearer token and Claude Code's
         * OAuth headers. The token goes only into this request's header; the answers (a model
         * list, or Anthropic's error) never contain it.
         */
        private fun apiGet(paths: Paths, url: String, max: Int): Pair<Int, String?> {
            val token = paths.oauthToken.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IllegalStateException("no token")
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 10_000
                c.readTimeout = 15_000
                c.setRequestProperty("Authorization", "Bearer $token")
                io.github.gbkorr.carapace.core.TokenCheck.HEADERS.forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.setRequestProperty("User-Agent", "carapace")
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val body = stream?.use { String(it.readNBytesCompat(max)) }
                return code to body
            } finally { c.disconnect() }
        }

        private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val b = ByteArray(4096)
            while (out.size() < max) { val n = read(b, 0, minOf(b.size, max - out.size())); if (n < 0) break; out.write(b, 0, n) }
            return out.toByteArray()
        }

        /**
         * The usage probe (core/Usage.kt): a 1-output-token Haiku `POST /v1/messages`
         * with the saved token (~$0.00004 of usage); its `anthropic-ratelimit-unified-*` headers
         * carry the plan's windows. Returns the response headers (lower-case names) and the status.
         */
        fun probeUsage(paths: Paths): Pair<Int, Map<String, String>> {
            val token = paths.oauthToken.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IllegalStateException("no token")
            val c = java.net.URL(io.github.gbkorr.carapace.core.UsageTracker.PROBE_URL).openConnection() as java.net.HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 10_000
                c.readTimeout = 30_000
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Authorization", "Bearer $token")
                io.github.gbkorr.carapace.core.TokenCheck.HEADERS.forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("User-Agent", "carapace")
                c.outputStream.use { it.write(io.github.gbkorr.carapace.core.UsageTracker.probeBody().toByteArray()) }
                val code = c.responseCode
                (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readNBytesCompat(64 * 1024) }
                val headers = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull() ?: "" }
                return code to headers
            } finally { c.disconnect() }
        }

        /** Saves the token from setup-token: mode 600, written beside and renamed over. */
        fun saveToken(paths: Paths, token: String) {
            paths.host.mkdirs()
            val tmp = File(paths.host, ".oauth-token.tmp")
            tmp.delete()
            tmp.createNewFile()
            TokenFile.privateFile(tmp)
            tmp.writeText(token)
            Files.move(tmp.toPath(), paths.oauthToken.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}
