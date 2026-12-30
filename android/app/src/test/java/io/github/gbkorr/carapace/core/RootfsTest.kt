package io.github.gbkorr.carapace.core

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Tar extraction (the seed) and the startup leftovers (temp dirs). */
class RootfsTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---- building test archives ----

    class Tar {
        private val bytes = ByteArrayOutputStream()
        private val out = TarArchiveOutputStream(bytes).apply { setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX) }

        fun dir(name: String, mode: Int = 0x1ed) = apply {
            out.putArchiveEntry(TarArchiveEntry(name.trimEnd('/') + "/").also { it.mode = mode or 0x4000 }); out.closeArchiveEntry()
        }
        fun file(name: String, text: String, mode: Int = 0x1a4) = apply {
            val b = text.toByteArray()
            out.putArchiveEntry(TarArchiveEntry(name).also { it.size = b.size.toLong(); it.mode = mode or 0x8000 })
            out.write(b); out.closeArchiveEntry()
        }
        fun symlink(name: String, target: String) = apply {
            out.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_SYMLINK).also { it.linkName = target }); out.closeArchiveEntry()
        }
        fun hardlink(name: String, target: String) = apply {
            out.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_LINK).also { it.linkName = target }); out.closeArchiveEntry()
        }
        fun fifo(name: String) = apply {
            out.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_FIFO)); out.closeArchiveEntry()
        }
        fun tar(): ByteArray { out.finish(); out.close(); return bytes.toByteArray() }
        fun xz(): ByteArray {
            val t = tar()
            val o = ByteArrayOutputStream()
            XZOutputStream(o, LZMA2Options(1)).use { it.write(t) }
            return o.toByteArray()
        }
    }

    private fun perms(f: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath()))

    // ---- extraction ----

    @Test fun extractKeepsModesLinksAndCopiesHardLinks() {
        val dest = File(tmp.root, "out")
        val t = Tar().dir("./").dir("./usr/bin", 0x1c0).file("./usr/bin/tool", "x", 0xded /* 06755 */)
            .file("./etc/secret", "s", 0x100 /* 0400 */).symlink("./bin", "usr/bin").symlink("./etc/abs", "/etc/secret")
            .hardlink("./usr/bin/tool2", "./usr/bin/tool").fifo("./run/fifo").tar()
        val ex = TarExtractor(dest.toPath())
        ex.extract(t.inputStream())
        assertEquals("rwxr-xr-x", perms(File(dest, "usr/bin/tool"))) // setuid/setgid dropped
        assertEquals("r--------", perms(File(dest, "etc/secret")))
        assertEquals("rwx------", perms(File(dest, "usr/bin")))
        assertEquals("usr/bin", Files.readSymbolicLink(File(dest, "bin").toPath()).toString())
        assertEquals("/etc/secret", Files.readSymbolicLink(File(dest, "etc/abs").toPath()).toString())
        val copy = File(dest, "usr/bin/tool2")
        assertFalse(Files.isSymbolicLink(copy.toPath()))
        assertEquals("x", copy.readText())
        assertFalse(File(dest, "run/fifo").exists())
        assertEquals(2, ex.counts.files)
        assertEquals(1, ex.counts.hardlinks)
        assertEquals(1, ex.counts.skipped)
    }

    @Test fun extractRefusesEscapes() {
        val dest = File(tmp.root, "out")
        assertThrows(IOException::class.java) {
            TarExtractor(dest.toPath()).extract(Tar().file("../evil", "x").tar().inputStream())
        }
        // Writing through a link the archive made (here to a host path) is refused.
        val outside = tmp.newFolder("outside")
        assertThrows(IOException::class.java) {
            TarExtractor(File(tmp.root, "out2").toPath()).extract(
                Tar().symlink("./x", outside.path).file("./x/pwned", "x").tar().inputStream())
        }
        assertFalse(File(outside, "pwned").exists())
        // A hard link to a path through a link is skipped, not followed.
        val ex = TarExtractor(File(tmp.root, "out3").toPath())
        File(outside, "f").writeText("host")
        ex.extract(Tar().symlink("./x", outside.path).hardlink("./copy", "./x/f").tar().inputStream())
        assertFalse(File(tmp.root, "out3/copy").exists())
        assertEquals(1, ex.counts.skipped)
    }

    @Test fun sanitize() {
        assertEquals("usr/bin", TarExtractor.sanitize("./usr/bin/"))
        assertEquals("etc/x", TarExtractor.sanitize("/etc/x"))
        assertEquals("", TarExtractor.sanitize("./"))
        assertNull(TarExtractor.sanitize("a/../../b"))
    }
}
