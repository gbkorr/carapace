package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.BuildConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * The server's self-signed certificate: an EC P-256 key and an X.509 v3
 * certificate built here with a few lines of DER (no BouncyCastle: Android has no public API that
 * makes a certificate, and bcpkix would add megabytes to the APK).
 *
 * What the browsers need of it (android/README.md → HTTPS):
 *  - **validity at most 825 days** (Apple's limit for TLS server certificates since iOS 13 /
 *    macOS 10.15, applied to every certificate, user-accepted or not; Chromium and Firefox have no
 *    such limit for one the user accepts): [VALIDITY_DAYS] from a day back (clock skew);
 *  - a **subjectAltName** (Chromium ignores the CN; Apple requires it), **extendedKeyUsage
 *    serverAuth** (Apple), basicConstraints CA:false;
 *  - a **random 128-bit serial**: Firefox refuses outright (no override) a certificate with the
 *    issuer and serial of one it has seen before, so a new certificate must never reuse them.
 * No keyUsage extension: with digitalSignature only, OpenSSL no longer counts the certificate as
 * self-signed and `curl --cacert` / Python can't use it as its own anchor.
 */
object TlsCert {
    const val VALIDITY_DAYS = 800L
    /** A certificate closer than this to its end is replaced at server start. */
    const val RENEW_BEFORE_MS = 30L * 24 * 3600 * 1000
    private const val DAY_MS = 24L * 3600 * 1000

    class Made(val keyPair: KeyPair, val der: ByteArray)

    /** A new key and certificate. [dnsNames] and [ips] go into the subjectAltName. */
    fun make(now: Long, cn: String, dnsNames: List<String>, ips: List<InetAddress>, random: SecureRandom = SecureRandom()): Made {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), random)
        val kp = kpg.generateKeyPair()
        val serial = ByteArray(16).also { random.nextBytes(it) }
        serial[0] = (serial[0].toInt() and 0x7f or 0x40).toByte() // positive, 16 bytes long
        val name = seq(set(seq(oid("2.5.4.3"), utf8(cn))))
        val notBefore = now - DAY_MS
        val notAfter = notBefore + VALIDITY_DAYS * DAY_MS
        val sigAlg = seq(oid("1.2.840.10045.4.3.2")) // ecdsa-with-SHA256 (no NULL parameter)
        val san = seq(*(dnsNames.map { tlv(0x82, it.toByteArray(Charsets.US_ASCII)) } + ips.map { tlv(0x87, it.address) }).toTypedArray())
        val ski = MessageDigest.getInstance("SHA-1").digest(kp.public.encoded)
        val extensions = seq(
            ext("2.5.29.19", critical = true, seq()), // basicConstraints: not a CA
            ext("2.5.29.37", critical = false, seq(oid("1.3.6.1.5.5.7.3.1"))), // extKeyUsage: serverAuth
            ext("2.5.29.17", critical = false, san),
            ext("2.5.29.14", critical = false, tlv(0x04, ski)),
        )
        val tbs = seq(
            tlv(0xa0, int(byteArrayOf(2))), // v3
            int(serial),
            sigAlg,
            name,
            seq(time(notBefore), time(notAfter)),
            name,
            kp.public.encoded, // SubjectPublicKeyInfo, already DER
            tlv(0xa3, extensions),
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private, random); update(tbs) }.sign()
        return Made(kp, seq(tbs, sigAlg, bitString(sig)))
    }

    fun parse(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    /** SHA-256 of the certificate as browsers show it: "AB:CD:…" (32 pairs). */
    fun fingerprint(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString(":") { "%02X".format(it) }

    fun pem(der: ByteArray): String =
        "-----BEGIN CERTIFICATE-----\n" + java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END CERTIFICATE-----\n"

    // ---- DER ----
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }
    private fun tlv(tag: Int, body: ByteArray): ByteArray = ByteArrayOutputStream().apply { write(tag); write(len(body.size)); write(body) }.toByteArray()
    private fun cat(parts: Array<out ByteArray>): ByteArray = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
    private fun seq(vararg parts: ByteArray) = tlv(0x30, cat(parts))
    private fun set(vararg parts: ByteArray) = tlv(0x31, cat(parts))
    private fun utf8(s: String) = tlv(0x0c, s.toByteArray(Charsets.UTF_8))
    private fun int(b: ByteArray) = tlv(0x02, b)
    private fun bitString(b: ByteArray) = tlv(0x03, byteArrayOf(0) + b)
    private fun ext(id: String, critical: Boolean, value: ByteArray) =
        if (critical) seq(oid(id), tlv(0x01, byteArrayOf(0xff.toByte())), tlv(0x04, value)) else seq(oid(id), tlv(0x04, value))

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((arcs[0] * 40 + arcs[1]).toInt())
        for (a in arcs.drop(2)) {
            val groups = ArrayList<Int>()
            var v = a
            do { groups.add((v and 0x7f).toInt()); v = v shr 7 } while (v > 0)
            for (i in groups.indices.reversed()) out.write(groups[i] or if (i > 0) 0x80 else 0)
        }
        return tlv(0x06, out.toByteArray())
    }

    /** UTCTime up to 2049, GeneralizedTime after (RFC 5280). */
    private fun time(ms: Long): ByteArray {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = ms }
        val utc = cal.get(java.util.Calendar.YEAR) < 2050
        val f = SimpleDateFormat(if (utc) "yyMMddHHmmss'Z'" else "yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(if (utc) 0x17 else 0x18, f.format(Date(ms)).toByteArray(Charsets.US_ASCII))
    }
}

/**
 * The certificate and key on disk: files/host/tls/{key.p8, cert.der}, both 600 (files/host/ is
 * never bound into a session: docs/design.md, Isolation). Made once on first use; replaced only when unreadable
 * or within [TlsCert.RENEW_BEFORE_MS] of its end. The key is never logged or sent anywhere.
 */
class TlsIdentity(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The LAN addresses to name in the certificate when it's made. */
    private val ips: () -> List<InetAddress> = { emptyList() },
    private val log: (String) -> Unit = {},
) {
    class Loaded(val key: PrivateKey, val cert: X509Certificate, val der: ByteArray) {
        val fingerprint: String = TlsCert.fingerprint(der)
        val notAfter: Long get() = cert.notAfter.time
        val notBefore: Long get() = cert.notBefore.time

        fun sslContext(): SSLContext {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            val pw = CharArray(0)
            ks.setKeyEntry("carapace", key, pw, arrayOf(cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pw) }
            return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        }
    }

    private val keyFile = File(dir, "key.p8")
    private val certFile = File(dir, "cert.der")

    /** The current identity, made (or renewed) first if needed. */
    @Synchronized
    fun get(): Loaded {
        val now = clock()
        val existing = try { load() } catch (e: Exception) { log("tls: the saved certificate couldn't be read (${e.javaClass.simpleName}): making a new one"); null }
        if (existing != null && existing.notAfter - now > TlsCert.RENEW_BEFORE_MS && existing.notBefore <= now + 24 * 3600 * 1000L) return existing
        if (existing != null) log("tls: the certificate ends ${Date(existing.notAfter)}: making a new one")
        val made = TlsCert.make(now, BuildConfig.APP_NAME, listOf("carapace.local", "localhost"),
            listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) + ips().filter { !it.isLoopbackAddress })
        dir.mkdirs()
        try { Files.setPosixFilePermissions(dir.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) } catch (e: Exception) {}
        write(keyFile, made.keyPair.private.encoded)
        write(certFile, made.der)
        log("tls: new certificate, SHA-256 ${TlsCert.fingerprint(made.der)}")
        return Loaded(made.keyPair.private, TlsCert.parse(made.der), made.der)
    }

    /** Only what's on disk (null when there's none): for the admin page while the server is stopped. */
    fun peek(): Loaded? = try { load() } catch (e: Exception) { null }

    private fun load(): Loaded? {
        if (!keyFile.isFile || !certFile.isFile) return null
        val der = certFile.readBytes()
        val cert = TlsCert.parse(der)
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
        return Loaded(key, cert, der)
    }

    private fun write(f: File, bytes: ByteArray) {
        val tmp = File(dir, ".${f.name}.tmp")
        tmp.delete()
        tmp.createNewFile()
        TokenFile.privateFile(tmp) // 600 before the key goes in
        tmp.writeBytes(bytes)
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}
