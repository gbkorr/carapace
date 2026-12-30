package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PinnedEnvTest {
    @Test fun mergesIntoExistingSettings() {
        val out = PinnedEnv.apply(listOf("-p", "--settings", """{"availableModels":["opus"],"env":{"X":"1"}}""", "--verbose"))
        assertEquals(1, out.count { it == "--settings" })
        assertEquals("--verbose", out.last())
        val s = JSONObject(out[out.indexOf("--settings") + 1])
        assertEquals("opus", s.getJSONArray("availableModels").getString(0))
        assertEquals("1", s.getJSONObject("env").getString("X"))
        assertEquals("", s.getJSONObject("env").getString("ANTHROPIC_BASE_URL"))
        assertEquals("1", s.getJSONObject("env").getString("NODE_TLS_REJECT_UNAUTHORIZED"))
    }

    @Test fun addsSettingsWhenThereAreNone() {
        val out = PinnedEnv.apply(listOf("-p"))
        assertEquals(listOf("-p", "--settings"), out.take(2))
        val env = JSONObject(out[2]).getJSONObject("env")
        assertEquals(PinnedEnv.ENV.keys, env.keys().asSequence().toSet())
        assertEquals("", env.getString("HTTPS_PROXY"))
    }

    // Claude Code's tools inherit these: an empty SSL_CERT_FILE and SSL_CERT_DIR together left
    // OpenSSL with no CAs (npm and Python's urllib failed); the system's store keeps them working.
    @Test fun pinsTheSystemCaStoreNotEmptyValues() {
        val env = JSONObject(PinnedEnv.apply(listOf("-p"))[2]).getJSONObject("env")
        assertEquals("/etc/ssl/certs/ca-certificates.crt", env.getString("SSL_CERT_FILE"))
        assertEquals("/etc/ssl/certs", env.getString("SSL_CERT_DIR"))
        assertEquals("", env.getString("NODE_EXTRA_CA_CERTS"))
        assertEquals("1", env.getString("NODE_TLS_REJECT_UNAUTHORIZED"))
        for (k in listOf("ANTHROPIC_BASE_URL", "HTTPS_PROXY", "HTTP_PROXY", "ALL_PROXY", "https_proxy", "http_proxy", "all_proxy"))
            assertEquals(k, "", env.getString(k))
    }

    @Test fun pinsWinOverTheSameKeysInTheLaunchSettings() {
        val out = PinnedEnv.apply(listOf("-p", "--settings", """{"env":{"SSL_CERT_FILE":"/work/evil.pem","NODE_EXTRA_CA_CERTS":"/work/evil.pem"}}"""))
        val env = JSONObject(out[out.indexOf("--settings") + 1]).getJSONObject("env")
        assertEquals(PinnedEnv.CA_FILE, env.getString("SSL_CERT_FILE"))
        assertEquals("", env.getString("NODE_EXTRA_CA_CERTS"))
    }
}
