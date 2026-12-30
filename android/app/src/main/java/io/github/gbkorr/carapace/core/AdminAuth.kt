package io.github.gbkorr.carapace.core

/**
 * Who may use the admin API (/api/admin/…) and the admin page (/admin/): only the app's own
 * WebView. Two conditions, both required:
 *  - the connection comes from loopback (the phone itself; a LAN client never does), and the
 *    Host header names loopback too (so a DNS-rebound name can't be used);
 *  - the admin token (files/host/admin-token) is presented, as the `carapace_admin` cookie the app
 *    sets in its WebView's cookie store or the `X-Carapace-Admin` header. Sessions also run on the
 *    phone and share 127.0.0.1, but they can't read files/host/, so they don't have it.
 * Non-loopback requests get 404 (the admin API isn't there for the LAN); loopback ones without
 * the right token get 403.
 */
object AdminAuth {
    enum class Decision(val status: Int) { ALLOW(200), NOT_FOUND(404), FORBIDDEN(403) }

    fun decide(remoteAddress: String?, hostHeader: String?, givenToken: String?, adminToken: String): Decision = when {
        !isLoopback(remoteAddress) || !isLoopbackHost(hostHeader) -> Decision.NOT_FOUND
        !TokenFile.tokenEquals(givenToken, adminToken) -> Decision.FORBIDDEN
        else -> Decision.ALLOW
    }

    /** Only for the page's static files (no token needed to load them; their API calls need it). */
    fun pageVisible(remoteAddress: String?, hostHeader: String?): Boolean =
        isLoopback(remoteAddress) && isLoopbackHost(hostHeader)

    /**
     * A loopback IP literal: 127.0.0.0/8, ::1, or IPv4-mapped 127.x. Never resolves names (a
     * hostname here is not trusted to mean anything).
     */
    fun isLoopback(addr: String?): Boolean {
        if (addr.isNullOrEmpty()) return false
        var a = addr.trim().removePrefix("[").removeSuffix("]").substringBefore('%').lowercase()
        if (a.startsWith("/")) a = a.substring(1) // InetAddress.toString() style
        ipv4(a)?.let { return it[0] == 127 }
        if (!a.contains(':')) return false
        // IPv4-mapped (::ffff:127.0.0.1): the dotted tail becomes two hex groups.
        val tail = a.substringAfterLast(':')
        if (tail.contains('.')) {
            val v4 = ipv4(tail) ?: return false
            a = a.substringBeforeLast(':') + ":" + "%x:%x".format(v4[0] shl 8 or v4[1], v4[2] shl 8 or v4[3])
            val g = expand(a) ?: return false
            return g.subList(0, 5).all { it == 0 } && g[5] == 0xffff && g[6] shr 8 == 127
        }
        val g = expand(a) ?: return false
        return g.subList(0, 7).all { it == 0 } && g[7] == 1
    }

    /** The Host header names loopback: 127.x, [::1], or localhost (any port). Missing → false. */
    fun isLoopbackHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.trim().lowercase()
        val name = if (h.startsWith("[")) h.substringBefore(']') + "]" else h.substringBefore(':')
        return name == "localhost" || isLoopback(name)
    }

    private fun ipv4(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            out[i] = p.toInt().takeIf { it <= 255 } ?: return null
        }
        return out
    }

    /** The 8 groups of an IPv6 address (:: expanded), or null if it isn't one. */
    private fun expand(s: String): List<Int>? {
        fun groups(part: String): List<Int>? =
            if (part.isEmpty()) emptyList()
            else part.split(':').map { g ->
                if (g.isEmpty() || g.length > 4 || !g.all { it.isDigit() || it in 'a'..'f' }) return null
                g.toInt(16)
            }
        val dbl = s.indexOf("::")
        if (dbl < 0) return groups(s)?.takeIf { it.size == 8 }
        if (s.indexOf("::", dbl + 1) >= 0) return null
        val left = groups(s.substring(0, dbl)) ?: return null
        val right = groups(s.substring(dbl + 2)) ?: return null
        val zeros = 8 - left.size - right.size
        if (zeros < 1) return null
        return left + List(zeros) { 0 } + right
    }
}
