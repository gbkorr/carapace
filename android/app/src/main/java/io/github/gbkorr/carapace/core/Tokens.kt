package io.github.gbkorr.carapace.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * A random secret kept in a file under files/host/ (mode 600): the API token (pairing) and the
 * admin token (the app's own WebView). Made on first use; [rotate] replaces it, so everything
 * holding the old value (paired browsers' cookies) stops working at once.
 */
class TokenFile(private val file: File, private val bytes: Int = 24) {
    @Volatile private var cached: String? = null

    fun get(): String {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val existing = try { file.readText().trim() } catch (e: Exception) { "" }
            val t = if (existing.length >= 32) existing else write(newToken())
            cached = t
            return t
        }
    }

    /** A new token, saved before it's returned. */
    @Synchronized
    fun rotate(): String = write(newToken()).also { cached = it }

    /** Constant-time comparison with the current token; null never matches. */
    fun matches(given: String?): Boolean = tokenEquals(given, get())

    private fun newToken(): String {
        val b = ByteArray(bytes).also { random.nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun write(token: String): String {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.delete()
        tmp.writeText(token)
        privateFile(tmp)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return token
    }

    companion object {
        private val random = SecureRandom()

        fun tokenEquals(given: String?, token: String): Boolean =
            given != null && MessageDigest.isEqual(given.toByteArray(), token.toByteArray())

        /** Owner read/write only (600). */
        fun privateFile(f: File) {
            try {
                Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------"))
            } catch (e: Exception) {
                f.setReadable(false, false); f.setWritable(false, false)
                f.setReadable(true, true); f.setWritable(true, true)
            }
        }
    }
}
