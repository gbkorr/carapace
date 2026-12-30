package io.github.gbkorr.carapace.core

import org.json.JSONObject

/** SHA-256 hashes as Claude Code's manifests give them (lowercased). */
object Sha256Text {
    fun isHash(s: String?) = s != null && s.matches(Regex("[0-9a-f]{64}"))
}

/** Claude Code's version numbers: `2.1.358`, maybe with a `-suffix` (a pre-release, lower). */
object Versions {
    private val RE = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?$")

    fun valid(v: String?) = v != null && RE.matches(v)

    /** The version at the start of `claude --version`'s output ("2.1.357 (Claude Code)"). */
    fun fromVersionOutput(out: String): String? =
        Regex("(?m)^\\s*(\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?)\\b").find(out)?.groupValues?.get(1)

    /** Negative, zero, positive as [a] is older than, the same as, newer than [b]. Invalid → IllegalArgumentException. */
    fun compare(a: String, b: String): Int {
        val x = RE.matchEntire(a) ?: throw IllegalArgumentException("bad version: $a")
        val y = RE.matchEntire(b) ?: throw IllegalArgumentException("bad version: $b")
        for (i in 1..3) {
            val c = x.groupValues[i].toBigInteger().compareTo(y.groupValues[i].toBigInteger())
            if (c != 0) return c
        }
        val px = x.groupValues[4]; val py = y.groupValues[4]
        return when {
            px == py -> 0
            px.isEmpty() -> 1 // a release is newer than its pre-releases
            py.isEmpty() -> -1
            else -> px.compareTo(py)
        }
    }
}

/** One platform's file in a Claude Code release manifest. */
data class ClaudeArtifact(val version: String, val platform: String, val binary: String, val sha256: String, val size: Long)

/**
 * Claude Code's releases at downloads.claude.ai (what its install.sh does): `<base>/<channel>` is
 * the channel's version; `<base>/<version>/manifest.json` has each platform's `binary`, `checksum`
 * (SHA-256) and `size`; `manifest.zst.json` the same for the zstd-compressed `claude.zst`.
 */
object ClaudeReleases {
    const val BASE = "https://downloads.claude.ai/claude-code-releases"
    const val PLATFORM = "linux-arm64"
    val CHANNELS = listOf("latest", "stable")
    /** Sanity limits: the binary was 350 MB in 2026-12. */
    const val MAX_BINARY = 2L * 1024 * 1024 * 1024

    fun channelUrl(base: String, channel: String): String {
        require(channel in CHANNELS) { "unknown channel: $channel" }
        return "${base.trimEnd('/')}/$channel"
    }
    fun manifestUrl(base: String, version: String, zst: Boolean = false) =
        "${base.trimEnd('/')}/$version/${if (zst) "manifest.zst.json" else "manifest.json"}"
    fun binaryUrl(base: String, a: ClaudeArtifact) = "${base.trimEnd('/')}/${a.version}/${a.platform}/${a.binary}"

    /** The version a channel file names (one line), or IllegalArgumentException (e.g. an HTML error page). */
    fun parseChannel(text: String): String {
        val v = text.trim()
        require(Versions.valid(v)) { "not a version: ${v.take(40)}" }
        return v
    }

    /** [platform]'s entry of a manifest. Throws IllegalArgumentException if it's missing or malformed. */
    fun parseManifest(text: String, platform: String = PLATFORM, expectVersion: String? = null): ClaudeArtifact {
        val o = try { JSONObject(text) } catch (e: Exception) { throw IllegalArgumentException("manifest isn't JSON") }
        val version = o.optString("version")
        require(Versions.valid(version)) { "manifest: bad version" }
        if (expectVersion != null) require(version == expectVersion) { "manifest is for $version, not $expectVersion" }
        val p = o.optJSONObject("platforms")?.optJSONObject(platform) ?: throw IllegalArgumentException("manifest has no $platform")
        val sha = p.optString("checksum").lowercase()
        require(Sha256Text.isHash(sha)) { "manifest: bad checksum for $platform" }
        val size = p.optLong("size", -1)
        require(size in 1..MAX_BINARY) { "manifest: bad size for $platform" }
        val binary = p.optString("binary", "claude")
        require(binary.matches(Regex("[A-Za-z0-9._-]{1,64}")) && binary != "." && binary != "..") { "manifest: bad binary name" }
        return ClaudeArtifact(version, platform, binary, sha, size)
    }
}
