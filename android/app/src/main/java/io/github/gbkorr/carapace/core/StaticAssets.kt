package io.github.gbkorr.carapace.core

import java.io.FileNotFoundException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The web UI's static files (the APK's `assets/web/`), served at `/`. Paths are checked against a
 * strict pattern (no `..`, no hidden files), the bytes are cached in memory (the UI is small),
 * and every answer carries the UI's CSP. Caching: `Cache-Control: no-cache` with an ETag made of
 * the app version (and install time, so a reinstalled debug build is picked up): browsers
 * revalidate each load and get a 304 while the app is unchanged.
 */
class StaticAssets(
    /** Opens `web/<path>` from the APK's assets, or null / FileNotFoundException if missing. */
    private val open: (String) -> InputStream?,
    version: String,
    /** The flavor's name, port and theme colours put into the pages as they're served. */
    private val brand: WebBrand = WebBrand.CARAPACE,
) {
    class Asset(val bytes: ByteArray, val contentType: String)

    val etag = "\"" + version.replace(Regex("[^A-Za-z0-9._-]"), "_") + "\""
    private val cache = ConcurrentHashMap<String, Asset>()

    /** The asset for a request path ("/" → index.html), or null (404). */
    fun lookup(requestPath: String): Asset? {
        val path = normalize(requestPath) ?: return null
        cache[path]?.let { return it }
        val type = contentType(path) ?: return null
        val bytes = try {
            open(path)?.use { it.readBytes() }
        } catch (e: FileNotFoundException) { null } catch (e: java.io.IOException) { null } ?: return null
        return Asset(brand.apply(path, bytes), type).also { cache[path] = it }
    }

    /** True if the request's If-None-Match names this build. */
    fun notModified(ifNoneMatch: String?): Boolean =
        ifNoneMatch != null && ifNoneMatch.split(',').any { it.trim().removePrefix("W/") == etag }

    companion object {
        /** For the UI pages: scripts and styles only from files of this origin, nothing inline. */
        const val CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; " +
            "connect-src 'self'; frame-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; " +
            "frame-ancestors 'none'"

        /**
         * [CSP] for the web UI's pages with the static sites' origin [site] (`https://<host>:8643`)
         * allowed as a frame (the file pane's HTML preview) and for `connect-src` (the pane's check
         * that the browser accepts the site port's certificate); [CSP] itself when null.
         */
        fun csp(site: String?): String = if (site == null) CSP
            else CSP.replace("connect-src 'self'", "connect-src 'self' $site").replace("frame-src 'self'", "frame-src 'self' $site")

        private val SEGMENT = Regex("[A-Za-z0-9_][A-Za-z0-9._-]*")

        /** "web-relative" path for [requestPath], or null if it isn't one we serve. A folder's "/" is its index.html. */
        fun normalize(requestPath: String): String? {
            var p = requestPath.removePrefix("/")
            if (p.endsWith("/")) p += "index.html"
            if (p.isEmpty() || p == "index.html") return "index.html"
            if (p.length > 200) return null
            val segs = p.split('/')
            if (segs.any { !SEGMENT.matches(it) || it.contains("..") }) return null
            return p
        }

        private val TYPES = mapOf(
            "html" to "text/html; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "js" to "text/javascript; charset=utf-8",
            "mjs" to "text/javascript; charset=utf-8",
            "json" to "application/json",
            "webmanifest" to "application/manifest+json",
            "svg" to "image/svg+xml",
            "png" to "image/png",
            "ico" to "image/x-icon",
            "txt" to "text/plain; charset=utf-8",
            "md" to "text/plain; charset=utf-8",
            "woff2" to "font/woff2",
        )

        /** By extension; null for anything else (not served). */
        fun contentType(path: String): String? = TYPES[path.substringAfterLast('.', "").lowercase()]
    }
}

/**
 * A flavor's branding of the web pages. The pages and scripts are written for
 * Carapace; served, "Carapace" (as a word: not `carapaceAdmin`, not "OpenCarapace", not in a
 * hyphenated name such as a header's `X-Carapace-…`) becomes [appName] in HTML, scripts and JSON,
 * the pairing link's example port becomes [port], and the
 * pages' `theme-color` metas [themeLight]/[themeDark]. Colours and icons aren't rewritten: they come
 * from the flavor's own assets (`src/<flavor>/assets/web/brand.css`, `icon.svg`,
 * `apple-touch-icon.png` over main's). tests/web/mock_server.py does the same for `--flavor`.
 *
 * The words are meant as display text only (audited): code must not compare, match or send
 * a string with them in it; WebBrandAuditTest lists every occurrence in the assets, so a new one
 * has to be looked at.
 */
class WebBrand(
    val appName: String, val port: Int, val themeLight: String, val themeDark: String,
    /**
     * The agent's name where the pages say Claude's (OpenCarapace: "OpenCode"):
     * "Claude Code" and the word "Claude" (not `ClaudeMd`, not `CLAUDE.md`) become it. Null: kept.
     * Pages with more to change than the name ask js/flavor.js.
     */
    val agent: String? = null,
) {
    private val identity = appName == BASE_NAME && port == BASE_PORT && themeLight == BASE_LIGHT && themeDark == BASE_DARK && agent == null

    fun apply(path: String, bytes: ByteArray): ByteArray {
        val ext = path.substringAfterLast('.', "")
        if (identity || ext !in TEXT) return bytes
        var t = String(bytes, Charsets.UTF_8).replace(NAME, appName)
        if (agent != null) t = t.replace(AGENT_CODE, agent).replace(AGENT, agent)
        if (ext == "html") {
            t = t.replace(":$BASE_PORT/", ":$port/")
                .replace(themeMeta(BASE_LIGHT, "light"), themeMeta(themeLight, "light"))
                .replace(themeMeta(BASE_DARK, "dark"), themeMeta(themeDark, "dark"))
        }
        return t.toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val BASE_NAME = "Carapace"
        const val BASE_PORT = 8642
        const val BASE_LIGHT = "#faf8f6"
        const val BASE_DARK = "#171513"
        private val TEXT = setOf("html", "js", "json")
        /** A whole word, not joined to another by a hyphen (`X-Carapace-Client`, `Claude-only`). */
        private fun word(w: String) = Regex("(?<![\\w-])$w(?![\\w-])")
        val NAME = word(BASE_NAME)
        val AGENT_CODE = word("Claude Code")
        val AGENT = word("Claude")
        private fun themeMeta(color: String, scheme: String) =
            "<meta name=\"theme-color\" content=\"$color\" media=\"(prefers-color-scheme: $scheme)\">"
        val CARAPACE = WebBrand(BASE_NAME, BASE_PORT, BASE_LIGHT, BASE_DARK)
    }
}
