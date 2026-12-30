package io.github.gbkorr.carapace

import android.content.Context
import java.io.File

/** The app's storage layout (docs/design.md, Architecture). */
class Paths(context: Context) {
    val files: File = context.filesDir
    val nativeLibs = File(context.applicationInfo.nativeLibraryDir)
    val proot = File(nativeLibs, "libproot.so")
    val prootLoader = File(nativeLibs, "libproot_loader.so")
    val prootTmp = File(files, "tmp/proot")
    /** Shared Debian tree: read-only to every session (--carapace-rw). */
    val rootfs = File(files, "rootfs")
    /** The owner's files: the global CLAUDE.md, the login token, the API and admin tokens. */
    val host = File(files, "host")
    val globalClaudeMd = File(host, "CLAUDE.md")
    val apiToken = File(host, "api-token")
    /** Only the app's own WebView gets it (a cookie): the admin API needs it (core/AdminAuth.kt). */
    val adminToken = File(host, "admin-token")
    /** From `claude setup-token`: passed to sessions as CLAUDE_CODE_OAUTH_TOKEN. */
    val oauthToken = File(host, "oauth-token")
    /** The owner's settings (core/Settings.kt). */
    val settings = File(host, "settings.json")
    /** Append-only statistics (core/Stats.kt). */
    val stats = File(host, "stats")
    val sessions = File(files, "sessions")
    /** Claude Code in the rootfs (downloaded at first run). */
    val claudeBinary = File(rootfs, "opt/claude/claude")
    /** Its version as last probed (core/ClaudeInstall.kt), for the admin page while the server is stopped. */
    val claudeVersionFile = File(host, "claude-version.json")

    fun session(id: String) = SessionDirs(File(sessions, id))
}

/** A session's folder: the four bound into its guest, and meta.json beside them (not bound). */
class SessionDirs(val root: File) {
    val work = File(root, "work")
    val home = File(root, "home")
    val tmp = File(root, "tmp")
    val shm = File(root, "shm")
}
