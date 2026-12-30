package io.github.gbkorr.carapace

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import io.github.gbkorr.carapace.core.Fd
import io.github.gbkorr.carapace.core.FileStat
import io.github.gbkorr.carapace.core.FileSys
import io.github.gbkorr.carapace.core.FileType
import io.github.gbkorr.carapace.core.SysException
import java.io.File
import java.io.FileDescriptor

/**
 * core/WorkTree.kt's file calls on the phone: android.system.Os, which has open(2) with
 * O_NOFOLLOW but no openat(2) (and no O_DIRECTORY constant), so WorkTree passes
 * `/proc/self/fd/<n>/<name>` paths and checks each descriptor's type with fstat. The descriptor's
 * number comes from a ParcelFileDescriptor (public API; FileDescriptor's own int is hidden).
 */
object AndroidFileSys : FileSys {
    private class AndroidFd(private val pfd: ParcelFileDescriptor) : Fd {
        private val fd: FileDescriptor get() = pfd.fileDescriptor
        override val num: Int get() = pfd.fd
        override fun stat(): FileStat = errno { Os.fstat(fd).toStat() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = errno {
            val n = Os.read(fd, b, off, len)
            if (n == 0 && len > 0) -1 else n
        }
        override fun write(b: ByteArray, off: Int, len: Int) = errno {
            var o = off
            var left = len
            while (left > 0) {
                val n = Os.write(fd, b, o, left)
                o += n; left -= n
            }
        }
        override fun close() = pfd.close()
    }

    private fun open(path: String, flags: Int, mode: Int): Fd = errno {
        val raw = Os.open(path, flags or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, mode)
        try { AndroidFd(ParcelFileDescriptor.dup(raw)) } finally { Os.close(raw) }
    }

    override fun openRead(path: String): Fd = open(path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
    override fun createExclusive(path: String): Fd =
        open(path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL, "666".toInt(8))
    override fun lstat(path: String): FileStat = errno { Os.lstat(path).toStat() }
    override fun list(path: String): List<String> =
        File(path).list()?.toList() ?: throw SysException(SysException.Reason.OTHER, "can't list $path")
    override fun readlink(path: String): String = errno { Os.readlink(path) }
    override fun mkdir(path: String) = errno { Os.mkdir(path, "777".toInt(8)) }
    override fun rename(from: String, to: String) = errno { Os.rename(from, to) }
    override fun unlink(path: String) = errno { Os.remove(path) }

    private fun StructStat.toStat(): FileStat {
        val type = when (st_mode and OsConstants.S_IFMT) {
            OsConstants.S_IFREG -> FileType.FILE
            OsConstants.S_IFDIR -> FileType.DIR
            OsConstants.S_IFLNK -> FileType.LINK
            else -> FileType.OTHER
        }
        val mtime = if (Build.VERSION.SDK_INT >= 27) st_mtim.tv_sec * 1000 + st_mtim.tv_nsec / 1_000_000 else st_mtime * 1000
        return FileStat(type, st_size, mtime)
    }

    private inline fun <T> errno(block: () -> T): T = try {
        block()
    } catch (e: ErrnoException) {
        val reason = when (e.errno) {
            OsConstants.ENOENT -> SysException.Reason.NOT_FOUND
            OsConstants.ELOOP -> SysException.Reason.IS_LINK
            OsConstants.EEXIST -> SysException.Reason.EXISTS
            OsConstants.EISDIR -> SysException.Reason.IS_DIR
            OsConstants.ENOTDIR -> SysException.Reason.NOT_DIR
            else -> SysException.Reason.OTHER
        }
        throw SysException(reason, e.message ?: "errno ${e.errno}")
    }
}
