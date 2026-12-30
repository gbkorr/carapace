package io.github.gbkorr.carapace.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What a stat describes (lstat for [FileSys.lstat], fstat for [Fd.stat]). */
enum class FileType { FILE, DIR, LINK, OTHER }

class FileStat(val type: FileType, val size: Long, val mtimeMs: Long)

/** A failed file call, by errno (ENOENT, ELOOP, EEXIST, EISDIR, ENOTDIR, anything else). */
class SysException(val reason: Reason, message: String) : IOException(message) {
    enum class Reason { NOT_FOUND, IS_LINK, EXISTS, IS_DIR, NOT_DIR, OTHER }
}

/** An open file descriptor. Its number names it in `/proc/self/fd`, which is how [WorkTree] opens files relative to it. */
interface Fd : Closeable {
    val num: Int
    /** fstat: what the descriptor itself is, whatever happened to its name since. */
    fun stat(): FileStat
    /** read(2); -1 at the end. */
    fun read(b: ByteArray, off: Int, len: Int): Int
    /** write(2), all of it. */
    fun write(b: ByteArray, off: Int, len: Int)
}

/**
 * The few file calls [WorkTree] needs, all by path: android.system.Os on the phone (AndroidFileSys),
 * java.nio in the JVM tests. The paths [WorkTree] passes are `/proc/self/fd/<dir>/<name>`, so the
 * kernel looks `name` up in a directory already open (openat semantics without openat, which
 * android.system.Os doesn't have), and every open is O_NOFOLLOW: a link as `name` fails (IS_LINK).
 */
interface FileSys {
    /** open(O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC): files and directories (no blocking on a FIFO). */
    fun openRead(path: String): Fd
    /** open(O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0666). */
    fun createExclusive(path: String): Fd
    fun lstat(path: String): FileStat
    /** The names in a directory (no `.`/`..`). */
    fun list(path: String): List<String>
    fun readlink(path: String): String
    fun mkdir(path: String)
    /** rename(2): replaces a file or link at [to]; neither name's last component is followed. */
    fun rename(from: String, to: String)
    fun unlink(path: String)
}

/** An [Fd] read as a stream; closing the stream doesn't close the fd. */
class FdInputStream(private val fd: Fd) : InputStream() {
    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else fd.read(b, off, len)
}

/** An [Fd] written as a stream; closing the stream doesn't close the fd. */
class FdOutputStream(private val fd: Fd) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    override fun write(b: ByteArray, off: Int, len: Int) { if (len > 0) fd.write(b, off, len) }
}

/** A regular file opened from /work; [name] is the name it was asked by. Close it after streaming. */
class OpenedFile(val fd: Fd, val name: String, val size: Long, val mtimeMs: Long) : Closeable {
    override fun close() = fd.close()
}

/**
 * A session's /work, read and written by the HTTP API from app storage (no proot), race-safe
 * against the guest swapping links while a request runs (docs/design.md, Isolation).
 *
 * Every lookup starts from the work dir's open descriptor and goes one component at a time: each
 * directory is opened with O_NOFOLLOW from the one before (through `/proc/self/fd/<n>/<name>`),
 * and fstat'ed to check it is a directory; the last component is opened the same way and fstat'ed
 * (a regular file to serve, a directory to list). A component swapped for a link between the
 * lstat and the open fails the open (ELOOP), so nothing outside the tree is ever opened, listed or
 * written, whatever the guest does meanwhile.
 *
 * Links are still followed **when they stay inside /work**, resolved here step by step with the
 * same no-follow opens: a relative target is looked up from the link's directory (`..` can't go
 * above /work), an absolute one only if it names /work, as the guest wrote it (`/work/…`) or as
 * a host path (the work dir's own path: proot's link2symlink, which fakes hard links, writes
 * those, into the `.l2s` store). Any other target is "outside" (403); a dangling link, or more
 * than [MAX_LINKS] links in one lookup, is "broken" (404).
 *
 * One instance per request: it holds the work dir open until [close].
 */
class WorkTree(private val sys: FileSys, workDir: File) : Closeable {
    private val hostRoots: List<String> = listOf(workDir.absolutePath, runCatching { workDir.canonicalPath }.getOrNull())
        .filterNotNull().map { it.trimEnd('/') }.distinct()
    private val root: Fd = try {
        sys.openRead(workDir.absolutePath)
    } catch (e: SysException) {
        throw PathError(404, "no work folder")
    }.also { if (it.stat().type != FileType.DIR) { it.close(); throw PathError(404, "no work folder") } }

    override fun close() = root.close()

    // ---- the walk ----

    /** The directories opened so far from the root (the root itself isn't kept), with their names. */
    private inner class Walk : Closeable {
        val dirs = ArrayList<Fd>()
        val names = ArrayList<String>()
        val top: Fd get() = dirs.lastOrNull() ?: root
        fun push(fd: Fd, name: String) { dirs += fd; names += name }
        fun pop() { dirs.removeAt(dirs.size - 1).close(); names.removeAt(names.size - 1) }
        fun reset() { while (dirs.isNotEmpty()) pop() }
        override fun close() = reset()
    }

    /** Where a lookup ended: [name] in [walk]'s top directory, or (name null) that directory itself. */
    private inner class Found(val walk: Walk, val name: String?, val stat: FileStat?) : Closeable {
        val dir: Fd get() = walk.top
        /** The path from /work, links resolved. */
        val physical: List<String> get() = if (name == null) walk.names.toList() else walk.names + name
        override fun close() = walk.close()
    }

    private fun at(dir: Fd, name: String) = "/proc/self/fd/${dir.num}/$name"
    private fun at(dir: Fd) = "/proc/self/fd/${dir.num}"

    /**
     * Looks [path] up from the root, following links that stay in the tree (the last one too);
     * [mkdirs] creates missing directories (the last component too).
     */
    private fun locate(path: List<String>, mkdirs: Boolean = false): Found {
        val w = Walk()
        try {
            val queue = ArrayDeque(path)
            var links = 0
            while (queue.isNotEmpty()) {
                val seg = queue.removeFirst()
                if (seg.isEmpty() || seg == ".") continue
                if (seg == "..") {
                    if (w.names.isEmpty()) throw PathError(403, "outside /work")
                    w.pop(); continue
                }
                val last = queue.none { it.isNotEmpty() && it != "." }
                var st = lstatOrNull(at(w.top, seg))
                if (st == null && mkdirs) {
                    try { sys.mkdir(at(w.top, seg)) } catch (e: SysException) {
                        if (e.reason != SysException.Reason.EXISTS) throw PathError(403, "can't create folder $seg")
                    }
                    st = lstatOrNull(at(w.top, seg))
                }
                if (st == null) throw PathError(404, if (links > 0) "dangling link" else "not found")
                when {
                    st.type == FileType.LINK -> {
                        if (++links > MAX_LINKS) throw PathError(404, "too many links")
                        val target = try { sys.readlink(at(w.top, seg)) } catch (e: SysException) { throw PathError(404, "changed while reading") }
                        val (absolute, rest) = splitTarget(target) ?: throw PathError(403, "outside /work")
                        if (absolute) w.reset()
                        for (s in rest.asReversed()) queue.addFirst(s)
                    }
                    last -> return Found(w, seg, st)
                    st.type == FileType.DIR -> w.push(openDir(at(w.top, seg)), seg)
                    else -> throw PathError(409, "not a directory: $seg")
                }
            }
            return Found(w, null, w.top.stat())
        } catch (e: Throwable) {
            w.close(); throw e
        }
    }

    private fun lstatOrNull(p: String): FileStat? = try {
        sys.lstat(p)
    } catch (e: SysException) {
        if (e.reason == SysException.Reason.NOT_FOUND) null else throw PathError(404, "not found")
    }

    /** Opens a directory (no-follow) and checks the descriptor is one. */
    private fun openDir(p: String): Fd {
        val fd = try { sys.openRead(p) } catch (e: SysException) { throw PathError(404, "changed while reading") }
        if (fd.stat().type != FileType.DIR) { fd.close(); throw PathError(409, "not a directory") }
        return fd
    }

    /** A link's target as (absolute, segments from /work), or null if it leads out of /work. */
    private fun splitTarget(t: String): Pair<Boolean, List<String>>? {
        if (!t.startsWith("/")) return false to t.split('/')
        for (r in hostRoots + GUEST_ROOT) if (t == r || t.startsWith("$r/")) return true to t.substring(r.length).split('/')
        return null
    }

    /** The open directory [f] names (the walk's top itself, or a new descriptor the caller closes). */
    private fun dirOf(f: Found): Pair<Fd, Boolean> {
        if (f.name == null) return f.dir to false
        if (f.stat?.type != FileType.DIR) throw PathError(409, "not a directory")
        return openDir(at(f.dir, f.name)) to true
    }

    // ---- what the API does ----

    /** The segments of a request path (SafePath's checks: 400 for `..` and absolute paths, 404 for the link store). */
    fun segments(rel: String): List<String> = SafePath.segments(rel)

    /**
     * A directory listing: `{path, entries: [{name, type: file|dir|other|symlink, size, mtime, link?, broken?, outside?}]}`,
     * directories first. A link that leads inside /work shows its target's type and size plus
     * `link` (its target as written); a faked hard link (into the `.l2s` store) looks like a plain
     * file; a dangling or escaping link is `symlink` with `broken` or `outside`.
     */
    fun list(rel: String): JSONObject {
        locate(segments(rel)).use { f ->
            val (dir, owned) = dirOf(f)
            try {
                val base = f.physical
                val entries = mutableListOf<JSONObject>()
                val names = try { sys.list(at(dir)) } catch (e: SysException) { throw PathError(404, "changed while reading") }
                for (name in names) {
                    if (hidden(name)) continue
                    val st = try { sys.lstat(at(dir, name)) } catch (e: SysException) { continue }
                    val e = JSONObject().put("name", name)
                    if (st.type == FileType.LINK) {
                        val target = try { sys.readlink(at(dir, name)) } catch (x: SysException) { null }
                        try {
                            locate(base + name).use { t ->
                                val ts = t.stat ?: throw PathError(404, "gone")
                                e.put("type", kind(ts)).put("size", ts.size).put("mtime", ts.mtimeMs)
                                if (t.physical.none(SafePath::isLinkStore)) e.put("link", target)
                            }
                        } catch (x: PathError) {
                            e.put("type", "symlink").put("link", target).put("mtime", st.mtimeMs)
                                .put(if (x.status == 403) "outside" else "broken", true)
                        }
                    } else {
                        e.put("type", kind(st)).put("size", st.size).put("mtime", st.mtimeMs)
                    }
                    entries += e
                }
                entries.sortWith(compareBy({ it.optString("type") != "dir" }, { it.optString("name") }))
                return JSONObject().put("path", base.joinToString("/")).put("entries", JSONArray(entries))
            } finally {
                if (owned) dir.close()
            }
        }
    }

    /** Opens the regular file at [rel] (links in the tree followed): 409 for a directory, 403 for anything else. */
    fun openFile(rel: String): OpenedFile {
        val path = segments(rel)
        locate(path).use { f ->
            val name = f.name ?: throw PathError(409, "is a directory")
            when (f.stat?.type) {
                FileType.DIR -> throw PathError(409, "is a directory")
                FileType.FILE -> {}
                else -> throw PathError(403, "not a regular file")
            }
            val fd = try { sys.openRead(at(f.dir, name)) } catch (e: SysException) { throw PathError(404, "changed while reading") }
            val st = fd.stat()
            if (st.type != FileType.FILE) { fd.close(); throw PathError(if (st.type == FileType.DIR) 409 else 403, "not a regular file") }
            return OpenedFile(fd, path.last(), st.size, st.mtimeMs)
        }
    }

    /**
     * Writes a new file at [rel]: missing folders are made if [makeParents] (else 404); folders on
     * the way may be links in the tree. [write] fills a temp file (O_EXCL, no-follow) in the target
     * folder, which is then renamed over the name: a link there is replaced, never written through;
     * a directory there is 409. Returns the path written (links resolved) and its size.
     */
    fun create(rel: String, makeParents: Boolean, write: (OutputStream) -> Unit): Pair<String, Long> {
        val path = segments(rel)
        if (path.isEmpty()) throw PathError(400, "no file name")
        val name = path.last()
        val parent = try {
            locate(path.dropLast(1), mkdirs = makeParents)
        } catch (e: PathError) {
            throw if (e.status == 404 && !makeParents) PathError(404, "no such directory") else e
        }
        parent.use { f ->
            val (dir, owned) = dirOf(f)
            try {
                if (lstatOrNull(at(dir, name))?.type == FileType.DIR) throw PathError(409, "is a directory")
                val tmp = "$UPLOAD_PREFIX${UUID.randomUUID()}"
                val size: Long
                try {
                    val fd = try { sys.createExclusive(at(dir, tmp)) } catch (e: SysException) { throw PathError(403, "can't write in this folder") }
                    fd.use {
                        write(FdOutputStream(fd))
                        size = fd.stat().size
                    }
                    try {
                        sys.rename(at(dir, tmp), at(dir, name))
                    } catch (e: SysException) {
                        throw when (e.reason) {
                            SysException.Reason.IS_DIR, SysException.Reason.EXISTS -> PathError(409, "is a directory")
                            else -> PathError(403, "can't write $name")
                        }
                    }
                } finally {
                    try { sys.unlink(at(dir, tmp)) } catch (e: IOException) {}
                }
                return (f.physical + name).joinToString("/") to size
            } finally {
                if (owned) dir.close()
            }
        }
    }

    /** Checks each of [rels] exists (errors before a zip starts); returns their names in the zip. */
    fun zipItems(rels: List<String>): List<String> = rels.map { rel ->
        val path = segments(rel)
        locate(path).use { f -> if (f.name != null && f.stat?.type != FileType.DIR && f.stat?.type != FileType.FILE) throw PathError(403, "not a regular file") }
        path.joinToString("/")
    }

    /**
     * A zip of [items] (from [zipItems]; folders recursively) to [out]: walked without following
     * links, each file opened no-follow and fstat'ed. Links are included only if they lead to a
     * file inside /work (faked hard links among them), never to directories (loops); the link
     * store and upload temp files are skipped. Things that vanish meanwhile are skipped.
     */
    fun writeZip(items: List<String>, out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            val seen = HashSet<String>()
            for (item in items) {
                val path = item.split('/').filter { it.isNotEmpty() }
                val f = try { locate(path) } catch (e: PathError) { continue }
                f.use {
                    val name = f.name
                    if (name != null && f.stat?.type == FileType.FILE) {
                        addFile(zip, seen, f.dir, name, item)
                    } else if (name == null || f.stat?.type == FileType.DIR) {
                        val (dir, owned) = try { dirOf(f) } catch (e: PathError) { return@use }
                        try { zipDir(zip, seen, dir, f.physical, if (item.isEmpty()) "" else "$item/") } finally { if (owned) dir.close() }
                    }
                }
            }
        }
    }

    private fun zipDir(zip: ZipOutputStream, seen: MutableSet<String>, dir: Fd, physical: List<String>, base: String) {
        val names = try { sys.list(at(dir)) } catch (e: SysException) { return }
        for (name in names.sorted()) {
            if (hidden(name)) continue
            val st = try { sys.lstat(at(dir, name)) } catch (e: SysException) { continue }
            val entry = base + name
            when (st.type) {
                FileType.DIR -> {
                    val sub = try { openDir(at(dir, name)) } catch (e: PathError) { continue }
                    sub.use {
                        if (seen.add("$entry/")) { zip.putNextEntry(ZipEntry("$entry/")); zip.closeEntry() }
                        zipDir(zip, seen, sub, physical + name, "$entry/")
                    }
                }
                FileType.FILE -> addFile(zip, seen, dir, name, entry)
                FileType.LINK -> try {
                    locate(physical + name).use { t ->
                        if (t.name != null && t.stat?.type == FileType.FILE) addFile(zip, seen, t.dir, t.name, entry)
                    }
                } catch (e: PathError) {}
                FileType.OTHER -> {}
            }
        }
    }

    private fun addFile(zip: ZipOutputStream, seen: MutableSet<String>, dir: Fd, name: String, entry: String) {
        if (entry.isEmpty() || entry in seen) return
        val fd = try { sys.openRead(at(dir, name)) } catch (e: SysException) { return }
        fd.use {
            val st = fd.stat()
            if (st.type != FileType.FILE) return
            seen += entry
            zip.putNextEntry(ZipEntry(entry).apply { time = st.mtimeMs })
            FdInputStream(fd).copyTo(zip)
            zip.closeEntry()
        }
    }

    companion object {
        /** Where the work dir is in the guest: a link's absolute target under it is in the tree. */
        const val GUEST_ROOT = "/work"
        /** Links followed in one lookup (Linux's own limit is 40). */
        const val MAX_LINKS = 40
        /** Upload temp files: never listed or zipped. */
        const val UPLOAD_PREFIX = ".carapace-upload-"

        fun hidden(name: String) = SafePath.isLinkStore(name) || name.startsWith(UPLOAD_PREFIX)

        private fun kind(s: FileStat) = when (s.type) {
            FileType.DIR -> "dir"
            FileType.FILE -> "file"
            else -> "other"
        }
    }
}
