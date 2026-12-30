package io.github.gbkorr.carapace.core

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Static sites (android/README.md → Static sites): a session's `/work` served
 * whole on a second port ([SITE_PORT] beside the app's 8642, the same TLS front), so an HTML
 * page's relative links, scripts, fetches and localStorage work, at
 * `https://<phone>:8643/<site key>/<path in /work>`. The site key is the session's own random
 * capability (not its id; only its owner's API answers carry it), so a page can't name another
 * session's files, even one of the same browser on the same origin. Only the browser that owns
 * the session gets anything (its pairing cookies reach the second port: cookies don't separate
 * ports); the site's origin is not the app's, so the API's `Origin`, `Sec-Fetch-Site` and CORP
 * checks refuse the page's requests. This object is the pure part: the URL, who's asking, the folder's
 * index.html; the walk is [WorkTree]'s (no new path handling).
 */
object Sites {
    /** Per flavor (8643 Carapace, 8645 OpenCarapace; app/build.gradle). */
    const val SITE_PORT = io.github.gbkorr.carapace.BuildConfig.SITE_PORT

    /** What a site URL names. */
    sealed class Target {
        /** [rel] in the /work of the session whose site key is [key]; [slash]: the URL ended with "/" (a folder: its index.html). */
        data class Path(val key: String, val rel: String, val slash: Boolean) : Target()
        /** A site's root without its "/": redirect, so relative links resolve inside it. */
        data class AddSlash(val location: String) : Target()
        /** "/" itself: no site named. */
        object Home : Target()
        /** Not a path this serves (bad escapes, an encoded "/" or NUL, not a site key). */
        object Bad : Target()
    }

    private val KEY = Regex("[A-Za-z0-9_-]{16,64}")

    /** A new site key: 128 random bits, base64url (22 characters). */
    fun newKey(random: java.security.SecureRandom): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { random.nextBytes(it) })

    /** Whether [given] is [key] (in constant time). */
    fun keyMatches(key: String?, given: String): Boolean =
        key != null && java.security.MessageDigest.isEqual(key.toByteArray(), given.toByteArray())

    /** [rawPath]: the request target's path, still percent-encoded; [rawQuery] without the "?". */
    fun parse(rawPath: String, rawQuery: String? = null): Target {
        if (!rawPath.startsWith("/")) return Target.Bad
        if (rawPath == "/") return Target.Home
        val segs = rawPath.substring(1).split('/')
        val key = segs[0]
        if (!KEY.matches(key)) return Target.Bad
        if (segs.size == 1) return Target.AddSlash("/$key/" + (rawQuery?.let { "?$it" } ?: ""))
        val rest = segs.drop(1)
        val decoded = rest.filter { it.isNotEmpty() }.map { decodeSegment(it) ?: return Target.Bad }
        return Target.Path(key, decoded.joinToString("/"), rest.last().isEmpty())
    }

    /** Percent-decodes one path segment as UTF-8; null for a bad escape, malformed UTF-8, or a decoded "/" or NUL. */
    fun decodeSegment(s: String): String? {
        if ('%' !in s) return s.takeIf { '\u0000' !in it }
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%') {
                if (i + 3 > s.length) return null
                val hex = s.substring(i + 1, i + 3)
                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val h = hex.toInt(16)
                bytes.write(h); i += 3
            } else {
                bytes.write(c.toString().toByteArray(Charsets.UTF_8)); i++
            }
        }
        val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val out = try { dec.decode(ByteBuffer.wrap(bytes.toByteArray())).toString() } catch (e: CharacterCodingException) { return null }
        return out.takeIf { '/' !in it && '\u0000' !in it }
    }

    /** What to send for a [Target.Path]. */
    sealed class Resolved {
        class Serve(val file: OpenedFile) : Resolved()
        /** A folder asked without its "/". */
        class AddSlash(val location: String) : Resolved()
    }

    /**
     * Opens what [t] names in [tree]: the file; a folder's index.html when the URL ends with "/";
     * a folder without its "/" redirects to it (so the page's relative links resolve inside the
     * folder). [PathError]s are [WorkTree]'s (404 missing, 403 outside /work or not a regular
     * file, 400 `.`/`..`), plus 404 for a folder without index.html.
     */
    fun resolve(tree: WorkTree, t: Target.Path, rawPath: String, rawQuery: String?): Resolved {
        if (!t.slash && t.rel.isNotEmpty()) {
            return try { Resolved.Serve(tree.openFile(t.rel)) } catch (e: PathError) {
                if (e.status != 409) throw e
                Resolved.AddSlash("$rawPath/" + (rawQuery?.let { "?$it" } ?: ""))
            }
        }
        val index = if (t.rel.isEmpty()) INDEX else "${t.rel}/$INDEX"
        return try { Resolved.Serve(tree.openFile(index)) } catch (e: PathError) {
            if (e.status == 404) throw PathError(404, "this folder has no $INDEX") else throw e
        }
    }

    const val INDEX = "index.html"

    /** A weak validator for a file's version: size and mtime (the guest can rewrite files at any time). */
    fun etag(f: OpenedFile) = "\"${f.size.toString(36)}-${f.mtimeMs.toString(36)}\""

    /** True if [ifNoneMatch] (the request's header) names [etag]. */
    fun notModified(ifNoneMatch: String?, etag: String): Boolean =
        ifNoneMatch != null && ifNoneMatch.split(',').any { it.trim().removePrefix("W/") == etag || it.trim() == "*" }

    /**
     * Headers on every site answer (and [frameAncestors]'s CSP). The page is the guest's, with
     * scripts, on an origin of its own: nothing here limits what it does inside that origin; the
     * protection of the app is on the app's side (the API's checks, CORP, COOP and
     * `frame-ancestors 'none'`).
     *  - COOP `same-origin`: no window handle between it and the app (or anything else);
     *  - `Referrer-Policy: same-origin`: its URL (with the site key) never goes to other sites;
     *  - `nosniff`, `Cache-Control: private, no-cache` + ETag (fresh after every change, 304s otherwise).
     */
    val HEADERS = listOf(
        "Cross-Origin-Opener-Policy" to "same-origin",
        "Referrer-Policy" to "same-origin",
        "X-Content-Type-Options" to "nosniff",
        "Cache-Control" to "private, no-cache",
    )

    private val HOST = Regex("\\[[0-9A-Fa-f:.]+]|[A-Za-z0-9.-]{1,253}")

    /** The host of a `Host` header without its port; null unless it's a plain name or address (nothing to inject into a header). */
    fun hostOf(hostHeader: String?): String? {
        val h = hostHeader?.trim() ?: return null
        val host = if (h.startsWith("[")) h.substringBefore("]", "").takeIf { it.isNotEmpty() }?.let { "$it]" } else h.substringBefore(':')
        return host?.takeIf { HOST.matches(it) }
    }

    /**
     * The CSP of a site answer: who may frame it. Its own pages ('self'), and the app's web UI on
     * the same host ([appPort]), whose file pane previews the page in a frame; no one else (no
     * clickjacking by other pages). The host is the one the browser asked for ([hostHeader]): the
     * owner's browser reaches both ports by one name (the pairing cookies are per host). The
     * `http://` variant only when the app may be on plain HTTP ([http]: the setting, or this
     * request came in plain, from loopback).
     */
    fun frameAncestors(hostHeader: String?, appPort: Int, http: Boolean): String {
        val host = hostOf(hostHeader) ?: return "frame-ancestors 'self'"
        return "frame-ancestors 'self' https://$host:$appPort" + if (http) " http://$host:$appPort" else ""
    }
}

/** Cookie headers as browsers send them (`a=1; b=2`), several of one name possible. */
object CookieHeader {
    /**
     * Every value of cookie [name] across [headers], in the order sent. A browser sends cookies
     * with longer paths first, so the app's own (`Path=/`) comes after any a page set for a
     * longer path (cookie tossing, from the site port: cookies are per host, not per port).
     */
    fun values(headers: List<String>, name: String): List<String> = headers.flatMap { h ->
        h.split(';').mapNotNull { part ->
            val i = part.indexOf('=')
            if (i < 0) null else part.substring(0, i).trim().takeIf { it == name }?.let { part.substring(i + 1).trim().removeSurrounding("\"") }
        }
    }
}

/**
 * Fetch metadata (`Sec-Fetch-Site`, sent by Chromium and Firefox to https:// and loopback):
 * the API answers only its own pages (`same-origin`) and the user's own navigations (`none`:
 * typed, a bookmark, the pairing QR code), or clients that send none (scripts, old browsers,
 * plain http on the LAN). `same-site` is the site port (and the sandboxed file pages:
 * `cross-site`, their origin being opaque).
 */
object FetchMetadata {
    fun allowed(secFetchSite: String?): Boolean = secFetchSite == null || secFetchSite == "same-origin" || secFetchSite == "none"
}
