package io.github.gbkorr.carapace

import java.io.File

/**
 * The proot command line for one session (docs/design.md, Isolation): its own /work, home,
 * /tmp and /dev/shm, the rootfs read-only (--carapace-rw), only its own processes (--carapace-pids),
 * the login token only in Claude Code itself (--carapace-secret), its own loopback address
 * (--carapace-lo), running as user claude (uid 1000). The Carapace options come last: proot notifies
 * extensions in the reverse order of their options, and these must decide first
 * (native/ext/carapace.c).
 *
 * The guest's environment is proot's own (ProcessBuilder.environment()), not `env -i K=V`
 * arguments, so the token is on no process's command line; proot passes its environment to the
 * first guest process, and `env -u` there drops what proot itself uses or sets ([PROOT_VARS]).
 */
object Proot {
    const val GUEST_HOME = "/home/claude"

    fun sessionCommand(
        paths: Paths, id: String, command: List<String>, extraEnv: Map<String, String> = emptyMap(),
        /** False for the sign-in session (setup-token makes a new token; it needn't see the old one). */
        withOauthToken: Boolean = true,
        /** --ratbox-freeze: the app can stop and resume the whole guest (signals 61/62; the memory guard). */
        freezable: Boolean = false,
        /** The tree to run in: the live rootfs, or (the Linux system's check) another one. */
        rootfs: java.io.File = paths.rootfs,
    ): ProcessBuilder {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "bad session id" }
        val s = paths.session(id)
        listOf(s.work, s.home, s.tmp, s.shm, paths.prootTmp, paths.host).forEach { it.mkdirs() }
        s.tmp.setWritable(true, false); s.shm.setWritable(true, false)
        // What differs per agent (Backends.kt): its config dir and the owner's instructions bound
        // read-only into it, its environment, the secret only its own binary keeps.
        val box = Backends.current.sandbox(paths, s, withOauthToken)

        val guestEnv = linkedMapOf(
            "HOME" to GUEST_HOME, "USER" to "claude", "LOGNAME" to "claude",
            "TERM" to "dumb", "LANG" to "C.UTF-8", "TMPDIR" to "/tmp",
        )
        guestEnv.putAll(box.env)
        guestEnv.putAll(extraEnv)

        val args = mutableListOf(
            paths.proot.path,
            "--kill-on-exit", "--link2symlink", "--sysvipc", "-L", "-i", "1000:1000",
            "--ratbox-ids", "--ratbox-proc", "--ratbox-dev", "--ratbox-xdev", "--ratbox-onestop",
            "--ratbox-abstract=s-$id",
            "-r", rootfs.path, "-w", "/work",
            "-b", "/proc", "-b", "/sys",
            "-b", "${s.tmp.path}:/tmp", "-b", "${s.shm.path}:/dev/shm",
            "-b", "${s.work.path}:/work", "-b", "${s.home.path}:$GUEST_HOME",
            *box.binds.flatMap { (host, guest) -> listOf("-b", "${host.path}:$guest") }.toTypedArray(),
            *(if (freezable) arrayOf("--ratbox-freeze") else emptyArray()),
            "--carapace-rw=${listOf(s.work, s.home, s.tmp, s.shm).joinToString(":") { it.path }}",
            "--carapace-pids",
            "--carapace-secret=${box.secret}",
            "--carapace-lo=${loopbackAddress(id)}:${ServerService.PORT},${ServerService.SITE_PORT}",
            "/usr/bin/env", *PROOT_VARS.flatMap { listOf("-u", it) }.toTypedArray(),
        )
        args += command

        return ProcessBuilder(args).apply {
            environment().clear()
            environment().putAll(guestEnv)
            environment()["PROOT_LOADER"] = paths.prootLoader.path
            environment()["PROOT_TMP_DIR"] = paths.prootTmp.path
            directory(paths.files)
        }
    }

    const val TOKEN_VAR = "CLAUDE_CODE_OAUTH_TOKEN"

    /**
     * An agent's part of a session's sandbox: [env] for the guest (PATH, the agent's own
     * variables, its secret if any), [binds] (host file → guest path, read-only by --carapace-rw),
     * and [secret] for --carapace-secret (`VAR:/guest/binary`: only that binary keeps VAR).
     */
    class Sandbox(val env: Map<String, String>, val binds: List<Pair<File, String>>, val secret: String)

    /**
     * Not for the guest: `env -u` removes them. PROOT_LOADER and PROOT_TMP_DIR are proot's
     * settings; proot sets PWD (to -w), and --ratbox-proc sets PROOT_NO_MOUNTINFO.
     */
    private val PROOT_VARS = listOf("PROOT_LOADER", "PROOT_TMP_DIR", "PROOT_NO_MOUNTINFO", "PWD")

    /**
     * The session's own loopback address for --carapace-lo: 127.x.y.z from a hash of its id, never in
     * 127.0.0.0/16 (127.0.0.1, Debian's 127.0.1.1, resolvers' 127.0.0.53). Two live sessions
     * sharing one (1 in ~16 million) would reach each other's servers, nothing worse.
     */
    fun loopbackAddress(id: String): String {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
        val x = (h[0].toInt() and 0xff) % 254 + 1
        val y = h[1].toInt() and 0xff
        val z = (h[2].toInt() and 0xff) % 254 + 1
        return "127.$x.$y.$z"
    }

    /**
     * Fake-root proot over a tree (the live rootfs by default), for setup only: building and
     * updating the Linux system (apt, dpkg, maintainer scripts), never for a session. [binds]:
     * host folder → guest path (guest.sh's stage and logs).
     */
    fun setupCommand(
        paths: Paths, command: List<String>, extraOptions: List<String> = emptyList(),
        root: File = paths.rootfs, binds: List<Pair<File, String>> = emptyList(),
    ): ProcessBuilder {
        paths.prootTmp.mkdirs()
        val args = mutableListOf(
            paths.proot.path, *extraOptions.toTypedArray(), "--kill-on-exit", "--link2symlink", "--sysvipc", "-L", "-0",
            "--ratbox-ids", "--ratbox-proc", "--ratbox-dev", "--ratbox-xdev",
            "-r", root.path, "-w", "/root", "-b", "/proc", "-b", "/sys",
            *binds.flatMap { (host, guest) -> listOf("-b", "${host.path}:$guest") }.toTypedArray(),
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "LANG=C.UTF-8", "TMPDIR=/tmp",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        )
        args += command
        return ProcessBuilder(args).apply {
            environment().clear()
            environment()["PROOT_LOADER"] = paths.prootLoader.path
            environment()["PROOT_TMP_DIR"] = paths.prootTmp.path
            directory(paths.files)
        }
    }
}
