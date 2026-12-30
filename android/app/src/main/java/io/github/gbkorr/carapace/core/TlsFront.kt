package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.BuildConfig
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException

/**
 * Who is at the other end of a connection the HTTP server sees, as [TlsFront] accepted it, and
 * whether it came in on the site port (static sites, never the API).
 */
data class Peer(val address: String, val https: Boolean, val site: Boolean = false) {
    val loopback: Boolean get() = AdminAuth.isLoopback(address)
    val scheme: String get() = if (https) "https" else "http"

    companion object {
        /** A connection [TlsFront] doesn't know of: never loopback, never secure. */
        val UNKNOWN = Peer("unknown", false)
    }
}

/**
 * The listener on the LAN port: Ktor's CIO engine has no TLS, so this accepts
 * every connection on [port] and hands it, decrypted, to the HTTP server on loopback
 * ([backendPort], bound to 127.0.0.1 only). It reads the first byte of each connection:
 *  - a TLS handshake (0x16) is answered with the certificate from [tls] (Android's own TLS,
 *    Conscrypt, through an SSLEngine) and the plaintext goes to the backend;
 *  - plain HTTP from the phone itself (the app's WebView on 127.0.0.1, `adb forward`) goes to the
 *    backend as it is: loopback can't be overheard from the network;
 *  - plain HTTP from the network goes to the backend when [plainHttp] (the owner's "Plain HTTP"
 *    setting) is on, or when there's no certificate; otherwise it gets a redirect to the same
 *    URL over https (307, not cached, so turning plain HTTP on later works at once).
 * The backend sees every connection coming from 127.0.0.1: [peer] gives the real address and
 * whether it was TLS, by the backend connection's local port (registered before any byte is
 * passed on, so the backend never sees a connection before its entry). An unregistered loopback
 * connection (anything that reached the backend port directly) is [Peer.UNKNOWN]: not loopback,
 * so it can't use the admin API.
 */
class TlsFront(
    private val port: Int,
    private val backendPort: () -> Int,
    private val tls: () -> SSLContext?,
    private val plainHttp: () -> Boolean,
    private val bindAddress: InetAddress? = null,
    /** Whether a client is the phone itself (plain HTTP always passed on). Tests stand in for the LAN with it. */
    private val isLocal: (InetAddress) -> Boolean = { it.isLoopbackAddress },
    private val log: (String) -> Unit = {},
    /** The site port's front: its connections' [Peer.site] is true. */
    private val site: Boolean = false,
) {
    /** By identity (not data-class equality), so a stale removal never drops a newer entry on the same port. */
    private class Reg(val peer: Peer)
    private val peers = ConcurrentHashMap<Int, Reg>()
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val counter = AtomicInteger()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var stopped = false

    /** Binds now (throws if the port is taken); accepts on a thread of its own. */
    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bindAddress, port), 128)
        server = ss
        Thread({ acceptLoop(ss) }, if (site) "carapace-site-front" else "carapace-front").apply { isDaemon = true }.start()
    }

    val localPort: Int get() = server?.localPort ?: -1

    fun stop() {
        stopped = true
        try { server?.close() } catch (e: Exception) {}
        open.forEach { try { it.close() } catch (e: Exception) {} }
        open.clear()
        peers.clear()
    }

    /** The real peer of a backend connection from [remoteAddress]:[remotePort]. */
    fun peer(remoteAddress: String?, remotePort: Int): Peer {
        if (!AdminAuth.isLoopback(remoteAddress)) return Peer.UNKNOWN
        return peers[remotePort]?.peer ?: Peer.UNKNOWN
    }

    /** Connections being passed on now (tests). */
    val connections: Int get() = peers.size

    private fun acceptLoop(ss: ServerSocket) {
        while (!stopped) {
            val s = try { ss.accept() } catch (e: Exception) { if (stopped || ss.isClosed) return; log("front: accept: $e"); continue }
            try {
                Thread({ handle(s) }, "carapace-conn-${counter.incrementAndGet()}").apply { isDaemon = true }.start()
            } catch (t: Throwable) {
                // No thread to be had (memory): drop this connection, keep accepting.
                log("front: no thread for a connection: $t")
                try { s.close() } catch (e: Exception) {}
                try { Thread.sleep(100) } catch (e: InterruptedException) { return }
            }
        }
    }

    private var lastFailureLog = 0L
    private var unlogged = 0
    /**
     * At most one line per 10 s: a failed handshake is usually a browser that hasn't accepted the
     * certificate yet. The failures left out since the last line are counted in the next one.
     */
    private fun logFailure(what: String) {
        val line = synchronized(this) {
            val now = System.currentTimeMillis()
            if (now - lastFailureLog < 10_000) { unlogged++; return }
            lastFailureLog = now
            (if (unlogged > 0) "$what (and $unlogged more not logged)" else what).also { unlogged = 0 }
        }
        log(line)
    }

    /** Failures since the last logged line, not logged yet (tests). */
    val unloggedFailures: Int get() = synchronized(this) { unlogged }

    private fun handle(client: Socket) {
        open.add(client)
        try {
            client.tcpNoDelay = true
            client.soTimeout = FIRST_BYTE_TIMEOUT_MS
            val input = client.getInputStream()
            val first = input.read()
            if (first < 0) return
            val remote = client.inetAddress
            val loopback = isLocal(remote)
            val ctx = if (first == 0x16) tls() else null
            when {
                first == 0x16 && ctx != null -> tlsConnection(client, first, ctx, Peer(remote.hostAddress ?: "unknown", true, site))
                first == 0x16 -> return // TLS without a certificate: nothing to answer with
                loopback || plainHttp() || tls() == null -> plain(client, first, Peer(remote.hostAddress ?: "unknown", false, site))
                else -> redirect(client, first)
            }
        } catch (e: SSLException) {
            // Mostly a browser that hasn't accepted the certificate yet, or a scanner; logged
            // sparingly (never anything secret: the engine's message and the client's address).
            logFailure("front: TLS with ${client.inetAddress?.hostAddress} failed: ${e.javaClass.simpleName}: ${e.message}")
        } catch (e: Throwable) {
            // Resets, timeouts, a client that closed: normal on a LAN port.
            if (e !is SocketTimeoutException && e !is EOFException && e !is java.net.SocketException) logFailure("front: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            open.remove(client)
            try { client.close() } catch (e: Exception) {}
        }
    }

    /** Connects to the backend and registers [peer] under the connection's local port. */
    private fun backend(peer: Peer): Pair<Socket, () -> Unit> {
        val b = Socket()
        b.tcpNoDelay = true
        b.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), backendPort()), 5000)
        val key = b.localPort
        val reg = Reg(peer)
        peers[key] = reg
        open.add(b)
        return b to { peers.remove(key, reg); open.remove(b); try { b.close() } catch (e: Exception) {} }
    }

    private fun plain(client: Socket, first: Int, peer: Peer) {
        client.soTimeout = 0
        val (b, release) = backend(peer)
        try {
            val bOut = b.getOutputStream()
            bOut.write(first)
            val done = AtomicBoolean(false)
            val closeBoth = { if (done.compareAndSet(false, true)) { try { client.close() } catch (e: Exception) {}; try { b.close() } catch (e: Exception) {} } }
            val back = Thread({ try { copy(b.getInputStream(), client.getOutputStream()) } catch (e: Exception) {} finally { closeBoth() } }, Thread.currentThread().name + "-out")
            back.isDaemon = true
            back.start()
            try { copy(client.getInputStream(), bOut) } catch (e: Exception) {} finally { closeBoth() }
            back.join(2000)
        } finally {
            release()
        }
    }

    private fun tlsConnection(client: Socket, first: Int, ctx: SSLContext, peer: Peer) {
        val engine = ctx.createSSLEngine().apply { useClientMode = false }
        val conn = EngineConnection(engine, client.getInputStream(), client.getOutputStream(), first)
        conn.handshake() // under the first-byte timeout: a stalled handshake is dropped
        client.soTimeout = 0
        val (b, release) = backend(peer)
        try {
            val done = AtomicBoolean(false)
            val closeBoth = { if (done.compareAndSet(false, true)) { try { client.close() } catch (e: Exception) {}; try { b.close() } catch (e: Exception) {} } }
            val back = Thread({
                try {
                    val bIn = b.getInputStream()
                    val buf = ByteArray(BUF)
                    while (true) {
                        val n = bIn.read(buf)
                        if (n < 0) break
                        conn.send(ByteBuffer.wrap(buf, 0, n))
                    }
                    conn.closeOutbound()
                } catch (e: Exception) {
                } finally { closeBoth() }
            }, Thread.currentThread().name + "-out")
            back.isDaemon = true
            back.start()
            try {
                val bOut = b.getOutputStream()
                while (conn.receive { bb -> bOut.write(bb.array(), bb.arrayOffset() + bb.position(), bb.remaining()) }) {}
            } catch (e: Exception) {
            } finally { closeBoth() }
            back.join(2000)
        } finally {
            release()
        }
    }

    /** Plain HTTP from the network while HTTPS is on: the same URL over https. */
    private fun redirect(client: Socket, first: Int) {
        client.soTimeout = HEAD_TIMEOUT_MS
        val head = StringBuilder().append(first.toChar())
        val input = client.getInputStream()
        while (!head.endsWith("\r\n\r\n") && !head.endsWith("\n\n")) {
            if (head.length > MAX_HEAD) return
            val c = input.read()
            if (c < 0) return
            head.append(c.toChar())
        }
        val response = redirectResponse(head.toString())
        client.getOutputStream().apply { write(response.toByteArray(Charsets.ISO_8859_1)); flush() }
        try { client.shutdownOutput() } catch (e: Exception) {}
        // Let the client read it before the close (a reset could drop it).
        try { client.soTimeout = 2000; while (input.read() >= 0) {} } catch (e: Exception) {}
    }

    companion object {
        const val FIRST_BYTE_TIMEOUT_MS = 30_000
        const val HEAD_TIMEOUT_MS = 10_000
        const val MAX_HEAD = 16 * 1024
        private const val BUF = 16 * 1024
        private val HOST = Regex("""^([A-Za-z0-9.-]+|\[[0-9A-Fa-f:.]+])(:\d{1,5})?$""")
        private val TARGET = Regex("""^/[\x21-\x7e]*$""")

        /** The response to a plain HTTP request [head] (request line and headers): 307 to https, or 400. */
        fun redirectResponse(head: String): String {
            val lines = head.split("\r\n", "\n")
            val target = lines.first().split(' ').getOrNull(1) ?: ""
            val host = lines.drop(1).firstOrNull { it.startsWith("host:", ignoreCase = true) }?.substringAfter(':')?.trim() ?: ""
            if (!HOST.matches(host) || !TARGET.matches(target)) {
                val body = "${BuildConfig.APP_NAME} serves HTTPS on this port: open it with https://.\n"
                return "HTTP/1.1 400 Bad Request\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            }
            val url = "https://$host$target"
            val body = "${BuildConfig.APP_NAME} uses HTTPS: $url\n"
            return "HTTP/1.1 307 Temporary Redirect\r\nLocation: $url\r\nCache-Control: no-store\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
        }

        private fun copy(i: InputStream, o: OutputStream) {
            val buf = ByteArray(BUF)
            while (true) {
                val n = i.read(buf)
                if (n < 0) return
                o.write(buf, 0, n)
                o.flush()
            }
        }
    }
}

/**
 * An SSLEngine over a blocking socket's streams, server side: [handshake] once, then [receive]
 * on one thread and [send] on another (the engine serialises wrap and unwrap itself; writes to
 * the socket are serialised here, since unwrap may need a wrap: TLS 1.3 key updates, tickets).
 */
class EngineConnection(private val engine: SSLEngine, private val input: InputStream, private val output: OutputStream, firstByte: Int = -1) {
    private var netIn: ByteBuffer = ByteBuffer.allocate(engine.session.packetBufferSize).also {
        if (firstByte >= 0) it.put(firstByte.toByte())
        it.flip()
    }
    private var appIn: ByteBuffer = ByteBuffer.allocate(engine.session.applicationBufferSize)
    private var netOut: ByteBuffer = ByteBuffer.allocate(engine.session.packetBufferSize)
    private val writeLock = Any()
    private val empty = ByteBuffer.allocate(0)

    fun handshake() {
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.FINISHED, SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> return
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> send(empty)
                SSLEngineResult.HandshakeStatus.NEED_TASK -> runTasks()
                // NEED_UNWRAP (and NEED_UNWRAP_AGAIN, which older Androids don't have as a constant)
                else -> if (!unwrap()) throw EOFException("closed during the handshake")
            }
        }
    }

    /** Waits for application data and gives it to [sink] (possibly empty calls); false once the peer closed. */
    fun receive(sink: (ByteBuffer) -> Unit): Boolean {
        // The handshake's last read may already have brought application data (the request).
        val more = if (appIn.position() == 0) unwrap() else true
        if (appIn.position() > 0) {
            appIn.flip()
            sink(appIn)
            appIn.clear()
        }
        return more
    }

    /** Encrypts and writes all of [src] (empty: whatever the engine has to send). */
    fun send(src: ByteBuffer) {
        synchronized(writeLock) {
            while (true) {
                netOut.clear()
                val r = engine.wrap(src, netOut)
                when (r.status) {
                    SSLEngineResult.Status.BUFFER_OVERFLOW -> { netOut = ByteBuffer.allocate(netOut.capacity() * 2); continue }
                    else -> {}
                }
                if (r.bytesProduced() > 0) output.write(netOut.array(), 0, netOut.position())
                if (r.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks()
                if (r.status == SSLEngineResult.Status.CLOSED) break
                val again = src.hasRemaining() || engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP
                if (!again || (r.bytesProduced() == 0 && r.bytesConsumed() == 0)) break
            }
            output.flush()
        }
    }

    /** Sends close_notify. */
    fun closeOutbound() {
        engine.closeOutbound()
        try { send(empty) } catch (e: Exception) {}
    }

    /** One step of unwrapping (reading from the socket if needed); false once closed. */
    private fun unwrap(): Boolean {
        while (true) {
            val r = engine.unwrap(netIn, appIn)
            when (r.status) {
                SSLEngineResult.Status.OK -> {
                    when (r.handshakeStatus) {
                        SSLEngineResult.HandshakeStatus.NEED_TASK -> runTasks()
                        SSLEngineResult.HandshakeStatus.NEED_WRAP -> send(empty)
                        else -> {}
                    }
                    if (r.bytesProduced() > 0 || r.bytesConsumed() > 0) return true
                    if (!readMore()) return false
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> if (!readMore()) return false
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    // Not drained yet, or the engine wants more room: grow (keeping what's there).
                    val bigger = ByteBuffer.allocate(maxOf(appIn.capacity() * 2, engine.session.applicationBufferSize + appIn.position()))
                    appIn.flip(); bigger.put(appIn); appIn = bigger
                }
                SSLEngineResult.Status.CLOSED -> {
                    if (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) try { send(empty) } catch (e: Exception) {}
                    return false
                }
                else -> return false
            }
        }
    }

    /** Reads more ciphertext into [netIn]; false at end of stream. */
    private fun readMore(): Boolean {
        netIn.compact()
        if (!netIn.hasRemaining()) {
            val bigger = ByteBuffer.allocate(netIn.capacity() * 2)
            netIn.flip(); bigger.put(netIn); netIn = bigger
        }
        val n = input.read(netIn.array(), netIn.arrayOffset() + netIn.position(), netIn.remaining())
        if (n > 0) netIn.position(netIn.position() + n)
        netIn.flip()
        return n >= 0
    }

    private fun runTasks() {
        while (true) (engine.delegatedTask ?: return).run()
    }
}
