package io.github.gbkorr.carapace.core

/** A refused or missing path, with the HTTP status to answer. */
class PathError(val status: Int, message: String) : Exception(message)

/**
 * Request paths inside a session's /work (the file API): relative to /work, no absolute paths,
 * no `.` or `..` segments, no NUL, nothing in proot's link2symlink store (the `.l2s` directory
 * --ratbox-xdev keeps at the top of each bound tree, i.e. /work/.l2s, and `.l2s.*` intermediates
 * of plain link2symlink). [WorkTree] looks the segments up, race-safe, following only links that
 * stay in the tree.
 */
object SafePath {
    /** The segments of a request path; "" or "." or "/" alone mean /work itself. */
    fun segments(rel: String): List<String> {
        if (rel.indexOf('\u0000') >= 0) throw PathError(400, "bad path")
        if (rel.startsWith("/") && rel.trim('/').isNotEmpty()) throw PathError(400, "absolute paths are refused; paths are relative to /work")
        val segs = rel.split('/').filter { it.isNotEmpty() }
        if (segs == listOf(".")) return emptyList()
        for (s in segs) {
            if (s == "." || s == "..") throw PathError(400, "'.' and '..' are refused")
            if (isLinkStore(s)) throw PathError(404, "not found")
        }
        return segs
    }

    /**
     * proot's link2symlink store: the ".l2s" directory (--ratbox-xdev, native/ext/xdev.c) and
     * link2symlink's own ".l2s.<name>NNNN" intermediates (".proot.l2s." in its userland build).
     */
    fun isLinkStore(name: String) = name == ".l2s" || name.startsWith(".l2s.") || name.startsWith(".proot.l2s.")
}
