package io.github.gbkorr.carapace

/**
 * Killing a child for sure. On Android, java.lang.Process.destroyForcibly() turned out not to
 * SIGKILL proot (seen with the sign-in session: proot and its guest stayed up), while a SIGKILL
 * to proot ends the whole guest (--kill-on-exit). So: SIGKILL by pid (Android's Process.toString()
 * is "Process[pid=…, hasExited=…]"), then destroyForcibly() as well.
 */
object Processes {
    private val PID = Regex("pid=(\\d+)")

    fun pid(p: Process): Int? = PID.find(p.toString())?.groupValues?.get(1)?.toIntOrNull()

    fun killHard(p: Process) {
        if (p.isAlive) pid(p)?.let { android.os.Process.sendSignal(it, android.os.Process.SIGNAL_KILL) }
        p.destroyForcibly()
    }
}
