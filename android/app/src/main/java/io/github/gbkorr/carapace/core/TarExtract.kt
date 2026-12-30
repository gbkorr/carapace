package io.github.gbkorr.carapace.core

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission

/**
 * Unpacks a rootfs tarball (already decompressed) into [dest], an empty staging directory, as
 * the app's uid (Ratbox's RootfsImporter, simplified):
 * - ownership is ignored (sessions run as uid 1000 under proot's `-i`, the app owns the files);
 * - permission bits are kept without setuid/setgid/sticky; owner read is forced on files and
 *   owner rwx on directories so the app can always copy and delete the tree;
 * - symlinks are made as they are (absolute targets are guest paths); nothing is ever written
 *   through a symlink an earlier entry made, and `..` paths are refused, so the archive can't
 *   write outside [dest];
 * - hard links become copies: Android doesn't let apps make them, and sessions' proot fakes
 *   them with `--link2symlink`, whose links hold absolute host paths (a copy has none, so the
 *   staging tree can be renamed into place);
 * - device nodes and FIFOs are skipped (proot provides /dev);
 * - mtimes are set; directories' modes and mtimes last, deepest first.
 */
class TarExtractor(
    private val dest: Path,
    private val cancelled: () -> Boolean = { false },
) {
    class Counts {
        var files = 0; var dirs = 0; var symlinks = 0; var hardlinks = 0; var skipped = 0; var bytes = 0L
        override fun toString() = "$files files, $dirs dirs, $symlinks symlinks, $hardlinks hard links copied, $skipped skipped, $bytes bytes"
    }

    val counts = Counts()
    private val links = HashSet<String>()

    fun extract(input: InputStream) {
        Files.createDirectories(dest)
        val dirs = ArrayList<Triple<String, Int, Long>>()
        val tar = TarArchiveInputStream(input)
        while (true) {
            if (cancelled()) throw DownloadCancelled()
            val e = tar.nextEntry ?: break
            val rel = sanitize(e.name) ?: throw IOException("unsafe path in the archive: ${e.name.take(200)}")
            if (throughLink(rel, includeSelf = e.isDirectory)) throw IOException("the archive writes through a link: ${e.name.take(200)}")
            val out = if (rel.isEmpty()) dest else dest.resolve(rel)
            when {
                e.isFIFO || e.isCharacterDevice || e.isBlockDevice -> counts.skipped++
                e.isDirectory -> {
                    if (!Files.isDirectory(out, LinkOption.NOFOLLOW_LINKS)) {
                        removeExisting(out)
                        Files.createDirectories(out)
                    }
                    dirs += Triple(rel, (e.mode and 0x1ff) or 0x1c0, e.modTime.time)
                    counts.dirs++
                }
                e.isSymbolicLink -> {
                    if (rel.isEmpty()) { counts.skipped++; continue }
                    Files.createDirectories(out.parent)
                    removeExisting(out)
                    Files.createSymbolicLink(out, out.fileSystem.getPath(e.linkName))
                    links += rel
                    counts.symlinks++
                }
                e.isLink -> {
                    val target = sanitize(e.linkName)?.takeIf { it.isNotEmpty() && !throughLink(it, includeSelf = true) }
                        ?.let { dest.resolve(it) }
                    if (target == null || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                        counts.skipped++
                        continue
                    }
                    Files.createDirectories(out.parent)
                    removeExisting(out)
                    Files.copy(target, out, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
                    counts.hardlinks++
                }
                e.isFile -> {
                    Files.createDirectories(out.parent)
                    removeExisting(out)
                    Files.newOutputStream(out).use { o ->
                        val b = ByteArray(1 shl 16)
                        while (true) {
                            val n = tar.read(b)
                            if (n < 0) break
                            o.write(b, 0, n)
                            counts.bytes += n
                        }
                    }
                    Files.setPosixFilePermissions(out, perms((e.mode and 0x1ff) or 0x100))
                    Files.setLastModifiedTime(out, FileTime.fromMillis(e.modTime.time))
                    counts.files++
                }
                else -> counts.skipped++
            }
        }
        for ((rel, mode, mtime) in dirs.sortedByDescending { it.first.count { c -> c == '/' } + if (it.first.isEmpty()) 0 else 1 }) {
            val p = if (rel.isEmpty()) dest else dest.resolve(rel)
            if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue
            Files.setPosixFilePermissions(p, perms(mode))
            Files.setLastModifiedTime(p, FileTime.fromMillis(mtime))
        }
    }

    /** True if one of [rel]'s parents (or, with [includeSelf], [rel] itself) is a link an earlier entry made. */
    private fun throughLink(rel: String, includeSelf: Boolean): Boolean {
        if (links.isEmpty() || rel.isEmpty()) return false
        var i = rel.indexOf('/')
        while (i >= 0) {
            if (rel.substring(0, i) in links) return true
            i = rel.indexOf('/', i + 1)
        }
        return includeSelf && rel in links
    }

    /** Removes whatever an earlier entry put at [p] (a directory entry keeps an existing directory: see extract). */
    private fun removeExisting(p: Path) {
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            Trees.delete(p)
        } else if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(p)
            links.remove(dest.relativize(p).toString())
        }
    }

    companion object {
        /** An archive path relative to the root ("" for the root), or null if it has `..`. */
        fun sanitize(name: String): String? {
            val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.any { it == ".." }) return null
            return parts.joinToString("/")
        }

        fun perms(mode: Int): Set<PosixFilePermission> {
            val all = PosixFilePermission.values() // OWNER_READ … OTHERS_EXECUTE, bit 8 … bit 0
            return all.filterIndexed { i, _ -> mode and (1 shl (8 - i)) != 0 }.toSet()
        }
    }
}
