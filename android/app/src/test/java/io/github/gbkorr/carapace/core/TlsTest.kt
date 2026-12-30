package io.github.gbkorr.carapace.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Random
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class TlsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val day = 24L * 3600 * 1000
    private val now = 1_798_000_000_000L // Dec 2026

    // ---- the certificate ----

    @Test fun certificateFields() {
        val lan = InetAddress.getByName("192.168.1.50")
        val made = TlsCert.make(now, "Carapace", listOf("carapace.local", "localhost"), listOf(InetAddress.getByName("127.0.0.1"), lan))
        val c = TlsCert.parse(made.der)
        c.verify(made.keyPair.public) // self-signed, ECDSA with SHA-256
        assertEquals("SHA256withECDSA", c.sigAlgName)
        assertEquals(3, c.version)
        assertEquals("CN=Carapace", c.subjectX500Principal.name)
        assertEquals(c.subjectX500Principal, c.issuerX500Principal)
        assertEquals(-1, c.basicConstraints) // not a CA
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), c.extendedKeyUsage)
        assertEquals(null, c.keyUsage)
        val sans = c.subjectAlternativeNames.map { it[0] as Int to it[1].toString() }.toSet()
        assertEquals(setOf(2 to "carapace.local", 2 to "localhost", 7 to "127.0.0.1", 7 to "192.168.1.50"), sans)
        // Apple's limit is 825 days; a day back for clocks behind the phone's.
        assertTrue(c.notAfter.time - c.notBefore.time <= 825 * day)
        assertEquals(now - day, c.notBefore.time)
        assertTrue(c.notAfter.time > now + 790 * day)
        assertTrue(c.serialNumber.signum() > 0 && c.serialNumber.bitLength() in 120..128)
        assertEquals("EC", c.publicKey.algorithm)
        assertTrue(c.criticalExtensionOIDs.contains("2.5.29.19"))
        // A new certificate never repeats the serial (Firefox refuses a reused issuer + serial).
        assertNotEquals(c.serialNumber, TlsCert.parse(TlsCert.make(now, "Carapace", listOf("localhost"), emptyList()).der).serialNumber)
    }

    @Test fun fingerprintAndOids() {
        val made = TlsCert.make(now, "Carapace", listOf("localhost"), emptyList())
        val fp = TlsCert.fingerprint(made.der)
        assertTrue(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}").matches(fp))
        assertArrayEquals(byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02), TlsCert.oid("1.2.840.10045.4.3.2"))
        assertArrayEquals(byteArrayOf(0x06, 0x03, 0x55, 0x1d, 0x11), TlsCert.oid("2.5.29.17"))
        assertTrue(TlsCert.pem(made.der).startsWith("-----BEGIN CERTIFICATE-----\n"))
        // A certificate past 2049 uses GeneralizedTime and still parses.
        val late = TlsCert.parse(TlsCert.make(2_524_000_000_000L, "Carapace", listOf("localhost"), emptyList()).der)
        assertTrue(late.notAfter.time > 2_524_000_000_000L)
    }

    @Test fun identityMadeOnceKeptAndRenewed() {
        var clock = now
        val logs = ArrayList<String>()
        val dir = File(tmp.root, "host/tls")
        val id = TlsIdentity(dir, clock = { clock }, ips = { listOf(InetAddress.getByName("10.0.0.7")) }, log = { logs.add(it) })
        val a = id.get()
        assertTrue(File(dir, "key.p8").isFile && File(dir, "cert.der").isFile)
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(File(dir, "key.p8").toPath())))
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())))
        assertTrue(a.cert.subjectAlternativeNames.any { it[1] == "10.0.0.7" })
        // Kept: another instance (a restart) loads the same one.
        val b = TlsIdentity(dir, clock = { clock }).get()
        assertEquals(a.fingerprint, b.fingerprint)
        assertEquals(a.fingerprint, TlsIdentity(dir).peek()?.fingerprint)
        // The key is never logged; the fingerprint is.
        val keyHex = a.key.encoded.joinToString("") { "%02x".format(it) }
        assertTrue(logs.none { it.contains(keyHex) || it.contains(java.util.Base64.getEncoder().encodeToString(a.key.encoded)) })
        // Within 30 days of its end: a new one.
        clock = a.notAfter - 29 * day
        val c = TlsIdentity(dir, clock = { clock }).get()
        assertNotEquals(a.fingerprint, c.fingerprint)
        // Unreadable: a new one.
        File(dir, "cert.der").writeText("junk")
        val d = TlsIdentity(dir, clock = { clock }).get()
        assertNotEquals(c.fingerprint, d.fingerprint)
        assertEquals(d.fingerprint, TlsIdentity(dir, clock = { clock }).get().fingerprint)
    }

    // ---- the front ----

    private val stops = ArrayList<() -> Unit>()
    @After fun stopAll() { stops.forEach { it() } }

    private fun identity() = TlsIdentity(File(tmp.root, "tls")).get()

    /**
     * A stand-in for the HTTP server: `GET /peer` answers with what the front says of the
     * connection; `POST /echo` (Content-Length) echoes the body. Keep-alive.
     */
    private fun backend(front: () -> TlsFront): ServerSocket {
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        stops.add { ss.close() }
        Thread {
            while (true) {
                val s = try { ss.accept() } catch (e: Exception) { return@Thread }
                s.tcpNoDelay = true
                Thread {
                    s.use {
                        val i = BufferedInputStream(s.getInputStream())
                        val o = s.getOutputStream()
                        while (true) {
                            val head = readHead(i) ?: break
                            val first = head.lineSequence().first()
                            if (first.startsWith("GET /duplex")) {
                                // A WebSocket's stand-in: an echo of every byte until the client closes.
                                o.write("HTTP/1.1 101 Switching Protocols\r\n\r\n".toByteArray()); o.flush()
                                val buf = ByteArray(8192)
                                while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); o.flush() }
                                break
                            }
                            val body = if (first.startsWith("POST /echo")) {
                                val n = head.lineSequence().first { it.startsWith("Content-Length:") }.substringAfter(':').trim().toInt()
                                i.readNBytes(n)
                            } else {
                                val p = front().peer(s.inetAddress.hostAddress, s.port)
                                ("${p.address} ${p.https}" + if (p.site) " site" else "").toByteArray()
                            }
                            o.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                            o.write(body)
                            o.flush()
                        }
                    }
                }.start()
            }
        }.start()
        return ss
    }

    private fun readHead(i: InputStream): String? {
        val b = StringBuilder()
        while (!b.endsWith("\r\n\r\n")) { val c = i.read(); if (c < 0) return null; b.append(c.toChar()) }
        return b.toString()
    }

    private fun readResponse(i: InputStream): Pair<String, ByteArray> {
        val head = readHead(i) ?: error("no response")
        val n = head.lineSequence().firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
        return head to i.readNBytes(n)
    }

    private fun front(plainHttp: Boolean = false, local: Boolean = true, tls: Boolean = true, site: Boolean = false): TlsFront {
        val ctx = if (tls) identity().sslContext() else null
        var f: TlsFront? = null
        val be = backend { f!! }
        f = TlsFront(0, backendPort = { be.localPort }, tls = { ctx }, plainHttp = { plainHttp },
            bindAddress = InetAddress.getByName("127.0.0.1"), isLocal = { local }, site = site)
        f.start()
        stops.add { f.stop() }
        return f
    }

    private fun clientContext(protocol: String = "TLS"): SSLContext {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("c", identity().cert) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        return SSLContext.getInstance(protocol).apply { init(null, tmf.trustManagers, SecureRandom()) }
    }

    private fun tlsSocket(port: Int, protocols: Array<String>? = null): SSLSocket {
        val s = clientContext().socketFactory.createSocket("127.0.0.1", port) as SSLSocket
        protocols?.let { s.enabledProtocols = it }
        // Hostname checked against the certificate's IP SAN, as a browser would.
        s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        s.soTimeout = 20000
        s.tcpNoDelay = true
        return s
    }

    @Test fun httpsReachesTheBackendAsHttps() {
        val f = front()
        for (proto in listOf(arrayOf("TLSv1.3"), arrayOf("TLSv1.2"))) {
            tlsSocket(f.localPort, proto).use { s ->
                s.outputStream.write("GET /peer HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                assertEquals("127.0.0.1 true", String(readResponse(s.inputStream).second))
                assertEquals(proto[0], s.session.protocol)
                // Keep-alive: a second request on the same connection.
                s.outputStream.write("GET /peer HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                assertEquals("127.0.0.1 true", String(readResponse(s.inputStream).second))
            }
        }
    }

    @Test fun largeBodiesBothWays() {
        val f = front()
        val body = ByteArray(5 * 1024 * 1024 + 123).also { Random(7).nextBytes(it) }
        tlsSocket(f.localPort).use { s ->
            val t0 = System.currentTimeMillis()
            val w = Thread { s.outputStream.write("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body); s.outputStream.flush() }
            w.start()
            val (_, got) = readResponse(s.inputStream)
            w.join()
            assertArrayEquals(body, got)
            println("5 MB each way: ${System.currentTimeMillis() - t0} ms")
            // Many small exchanges afterwards (a WebSocket's frames).
            repeat(200) { n ->
                val b = "m$n".toByteArray()
                s.outputStream.write("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: ${b.size}\r\n\r\n".toByteArray() + b)
                assertEquals("m$n", String(readResponse(s.inputStream).second))
            }
        }
    }

    /** The site port's front marks its connections, over TLS and plain, and redirects plain HTTP from the network the same way. */
    @Test fun siteFrontMarksItsPeers() {
        val f = front(site = true)
        tlsSocket(f.localPort).use { s ->
            s.outputStream.write("GET /peer HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            assertEquals("127.0.0.1 true site", String(readResponse(s.inputStream).second))
        }
        Socket("127.0.0.1", f.localPort).use { s ->
            s.getOutputStream().write("GET /peer HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            assertEquals("127.0.0.1 false site", String(readResponse(s.getInputStream()).second))
        }
        val lan = front(local = false, site = true)
        Socket("127.0.0.1", lan.localPort).use { s ->
            s.getOutputStream().write("GET /s1/index.html HTTP/1.1\r\nHost: 192.168.1.5:8643\r\n\r\n".toByteArray())
            val (head, _) = readResponse(s.getInputStream())
            assertTrue(head, head.startsWith("HTTP/1.1 307") && "Location: https://192.168.1.5:8643/s1/index.html" in head)
        }
        // The app's own front doesn't.
        val app = front()
        tlsSocket(app.localPort).use { s ->
            s.outputStream.write("GET /peer HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            assertEquals("127.0.0.1 true", String(readResponse(s.inputStream).second))
        }
    }

    @Test fun plainFromThePhoneIsPassedOn() {
        val f = front(local = true)
        Socket("127.0.0.1", f.localPort).use { s ->
            s.getOutputStream().write("GET /peer HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            assertEquals("127.0.0.1 false", String(readResponse(s.getInputStream()).second))
        }
    }

    @Test fun plainFromTheNetworkIsRedirected() {
        val f = front(local = false)
        Socket("127.0.0.1", f.localPort).use { s ->
            s.soTimeout = 10000
            s.getOutputStream().write("GET /pair?token=abc HTTP/1.1\r\nHost: 192.168.1.50:8642\r\nAccept: */*\r\n\r\n".toByteArray())
            val (head, _) = readResponse(s.getInputStream())
            assertTrue(head, head.startsWith("HTTP/1.1 307 "))
            assertTrue(head, head.contains("\r\nLocation: https://192.168.1.50:8642/pair?token=abc\r\n"))
            assertTrue(head.contains("Cache-Control: no-store"))
            assertEquals(-1, s.getInputStream().read()) // closed
        }
        // TLS from the network still works.
        tlsSocket(f.localPort).use { s ->
            s.outputStream.write("GET /peer HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            assertEquals("127.0.0.1 true", String(readResponse(s.inputStream).second))
        }
    }

    @Test fun plainHttpSettingPassesItOn() {
        val f = front(plainHttp = true, local = false)
        Socket("127.0.0.1", f.localPort).use { s ->
            s.getOutputStream().write("GET /peer HTTP/1.1\r\nHost: 192.168.1.50:8642\r\n\r\n".toByteArray())
            assertEquals("127.0.0.1 false", String(readResponse(s.getInputStream()).second))
        }
        // Without a certificate, plain is all there is.
        val g = front(local = false, tls = false)
        Socket("127.0.0.1", g.localPort).use { s ->
            s.getOutputStream().write("GET /peer HTTP/1.1\r\nHost: 192.168.1.50:8642\r\n\r\n".toByteArray())
            assertEquals("127.0.0.1 false", String(readResponse(s.getInputStream()).second))
        }
    }

    @Test fun redirectResponses() {
        val ok = TlsFront.redirectResponse("GET /a/b?c=d HTTP/1.1\r\nhost: [fe80::1]:8642\r\n\r\n")
        assertTrue(ok.contains("Location: https://[fe80::1]:8642/a/b?c=d\r\n"))
        // Header injection, odd targets, no Host: 400.
        for (bad in listOf("GET / HTTP/1.1\r\nHost: a\rb\r\n\r\n", "GET http://x/ HTTP/1.1\r\nHost: a\r\n\r\n", "GET / HTTP/1.1\r\n\r\n",
            "GET /x\u0000 HTTP/1.1\r\nHost: a\r\n\r\n", "GET / HTTP/1.1\r\nHost: evil.com/x\r\n\r\n"))
            assertTrue(bad, TlsFront.redirectResponse(bad).startsWith("HTTP/1.1 400"))
    }

    @Test fun untrustedClientFailsAndBackendDirectIsUnknown() {
        val f = front()
        // A client that doesn't accept the certificate: the handshake fails, nothing reaches the backend.
        val other = TlsIdentity(File(tmp.root, "other")).get()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("c", other.cert) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        val s = ctx.socketFactory.createSocket("127.0.0.1", f.localPort) as SSLSocket
        var failed = false
        try { s.startHandshake() } catch (e: SSLHandshakeException) { failed = true } finally { s.close() }
        assertTrue(failed)
        assertEquals(0, f.connections)
        // A connection straight to the backend port (not through the front) is nobody: not loopback.
        assertEquals(Peer.UNKNOWN, f.peer("127.0.0.1", 1))
        assertFalse(Peer.UNKNOWN.loopback)
        assertEquals(Peer.UNKNOWN, f.peer("192.168.1.9", 1))
    }

    /**
     * Load (the device tests' TLS failures): many clients at once, keep-alive requests,
     * duplex connections (the backend writing while the client writes: wrap and unwrap at the same
     * time on one engine), each closed (abruptly or with close_notify) and followed at once by a
     * new connection's request. Nothing may fail, the front logs nothing, and every connection's
     * threads and peer entry are gone afterwards.
     */
    @Test fun manyConnectionsAtOnce() {
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val ctx = identity().sslContext()
        var f: TlsFront? = null
        val be = backend { f!! }
        f = TlsFront(0, backendPort = { be.localPort }, tls = { ctx }, plainHttp = { false },
            bindAddress = InetAddress.getByName("127.0.0.1"), log = { logs.add(it) })
        f.start()
        stops.add { f.stop() }
        val threadsBefore = Thread.activeCount()
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val workers = (0 until 12).map { w ->
            Thread {
                val rnd = Random(w.toLong())
                try {
                    repeat(25) { k ->
                        tlsSocket(f.localPort).use { s ->
                            repeat(3) {
                                val b = ByteArray(rnd.nextInt(100_000)).also { rnd.nextBytes(it) }
                                s.outputStream.write("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: ${b.size}\r\n\r\n".toByteArray() + b)
                                if (!readResponse(s.inputStream).second.contentEquals(b)) failures.add("echo $w/$k")
                            }
                        }
                        val s = tlsSocket(f.localPort)
                        s.outputStream.write("GET /duplex HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                        readHead(s.inputStream)
                        val sent = java.io.ByteArrayOutputStream()
                        val chunks = (0 until 60).map { ByteArray(1 + rnd.nextInt(3000)).also { rnd.nextBytes(it) } }
                        chunks.forEach { sent.write(it) }
                        val writer = Thread { chunks.forEach { c -> s.outputStream.write(c); s.outputStream.flush() } }
                        writer.start()
                        val got = s.inputStream.readNBytes(sent.size())
                        writer.join()
                        if (!got.contentEquals(sent.toByteArray())) failures.add("duplex $w/$k")
                        if (k % 2 == 1) s.setSoLinger(true, 0) // every other one reset rather than closed
                        s.close()
                        // At once a new connection (the device tests' DELETE after a WebSocket closed).
                        tlsSocket(f.localPort).use { n ->
                            n.outputStream.write("GET /peer HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                            if (String(readResponse(n.inputStream).second) != "127.0.0.1 true") failures.add("after close $w/$k")
                        }
                    }
                } catch (e: Exception) { failures.add("$w: $e") }
            }.apply { start() }
        }
        workers.forEach { it.join(120_000) }
        assertEquals(listOf<String>(), failures.toList())
        val until = System.currentTimeMillis() + 5000
        while ((f.connections > 0 || Thread.activeCount() > threadsBefore + 2) && System.currentTimeMillis() < until) Thread.sleep(50)
        assertEquals(0, f.connections)
        // Two threads per connection while it's open, none left after (the backend's included).
        assertTrue("threads ${Thread.activeCount()} vs $threadsBefore", Thread.activeCount() <= threadsBefore + 2)
        assertEquals(listOf<String>(), logs.toList())
        assertEquals(0, f.unloggedFailures)
    }

    @Test fun failedHandshakesAreLoggedSparinglyAndCounted() {
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val ctx = identity().sslContext()
        val f = TlsFront(0, backendPort = { 1 }, tls = { ctx }, plainHttp = { false },
            bindAddress = InetAddress.getByName("127.0.0.1"), log = { logs.add(it) })
        f.start()
        stops.add { f.stop() }
        val other = TlsIdentity(File(tmp.root, "other")).get()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("c", other.cert) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val untrusting = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        repeat(3) {
            val s = untrusting.socketFactory.createSocket("127.0.0.1", f.localPort) as SSLSocket
            try { s.startHandshake() } catch (e: SSLHandshakeException) {} finally { s.close() }
        }
        val until = System.currentTimeMillis() + 5000
        while (f.unloggedFailures < 2 && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(1, logs.size)
        assertTrue(logs[0], logs[0].startsWith("front: TLS with 127.0.0.1 failed: "))
        assertEquals(2, f.unloggedFailures) // counted in the next line logged
    }

    @Test fun peersAreForgottenWhenClosed() {
        val f = front()
        tlsSocket(f.localPort).use { s ->
            s.outputStream.write("GET /peer HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            readResponse(s.inputStream)
            assertEquals(1, f.connections)
        }
        val until = System.currentTimeMillis() + 5000
        while (f.connections > 0 && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(0, f.connections)
    }

}
