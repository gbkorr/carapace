package io.github.gbkorr.carapace.core

import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime

/**
 * [FileSys] for the JVM tests (Linux): java.nio with NOFOLLOW_LINKS, so WorkTree's
 * `/proc/self/fd/<n>/<name>` paths go through the same kernel lookups as on the phone. A
 * FileChannel's fd number is private: read by reflection (build.gradle opens the packages).
 * Unlike the phone's O_NONBLOCK, opening a FIFO would block, so openRead refuses non-regular,
 * non-directory names first (test-only shortcut).
 */
object JvmFileSys : FileSys {
    private val chFd = Class.forName("sun.nio.ch.FileChannelImpl").getDeclaredField("fd").apply { isAccessible = true }
    private val fdInt = FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }

    private class JvmFd(val ch: FileChannel) : Fd {
        override val num: Int = fdInt.getInt(chFd.get(ch) as FileDescriptor)
        override fun stat(): FileStat = io { statOf(Paths.get("/proc/self/fd/$num"), follow = true) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = io { ch.read(ByteBuffer.wrap(b, off, len)) }
        override fun write(b: ByteArray, off: Int, len: Int) = io {
            val buf = ByteBuffer.wrap(b, off, len)
            while (buf.hasRemaining()) ch.write(buf)
        }
        override fun close() = ch.close()
    }

    override fun openRead(path: String): Fd = io {
        if (lstat(path).type == FileType.OTHER) throw SysException(SysException.Reason.OTHER, "not a file or directory")
        JvmFd(FileChannel.open(Paths.get(path), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))
    }
    override fun createExclusive(path: String): Fd = io {
        JvmFd(FileChannel.open(Paths.get(path), StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS))
    }
    override fun lstat(path: String): FileStat = io { statOf(Paths.get(path), follow = false) }
    override fun list(path: String): List<String> =
        File(path).list()?.toList() ?: throw SysException(SysException.Reason.OTHER, "can't list $path")
    override fun readlink(path: String): String = io { Files.readSymbolicLink(Paths.get(path)).toString() }
    override fun mkdir(path: String) { io { Files.createDirectory(Paths.get(path)) } }
    override fun rename(from: String, to: String) { io { Files.move(Paths.get(from), Paths.get(to), StandardCopyOption.ATOMIC_MOVE) } }
    override fun unlink(path: String) { io { Files.delete(Paths.get(path)) } }

    private fun statOf(p: Path, follow: Boolean): FileStat {
        val opts = if (follow) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
        val a = Files.readAttributes(p, "unix:mode,size,lastModifiedTime", *opts)
        val type = when ((a["mode"] as Int) and 0xF000) {
            0x8000 -> FileType.FILE
            0x4000 -> FileType.DIR
            0xA000 -> FileType.LINK
            else -> FileType.OTHER
        }
        return FileStat(type, a["size"] as Long, (a["lastModifiedTime"] as FileTime).toMillis())
    }

    private inline fun <T> io(block: () -> T): T = try {
        block()
    } catch (e: SysException) {
        throw e
    } catch (e: NoSuchFileException) {
        throw SysException(SysException.Reason.NOT_FOUND, e.toString())
    } catch (e: FileAlreadyExistsException) {
        throw SysException(SysException.Reason.EXISTS, e.toString())
    } catch (e: NotDirectoryException) {
        throw SysException(SysException.Reason.NOT_DIR, e.toString())
    } catch (e: DirectoryNotEmptyException) {
        throw SysException(SysException.Reason.OTHER, e.toString())
    } catch (e: java.io.IOException) {
        val m = e.message ?: ""
        throw SysException(when {
            "symbolic links" in m -> SysException.Reason.IS_LINK
            "Is a directory" in m -> SysException.Reason.IS_DIR
            "Not a directory" in m -> SysException.Reason.NOT_DIR
            else -> SysException.Reason.OTHER
        }, e.toString())
    }
}
