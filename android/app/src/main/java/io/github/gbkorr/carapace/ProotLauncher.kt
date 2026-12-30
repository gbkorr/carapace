package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.core.AgentLauncher
import io.github.gbkorr.carapace.core.AgentProcess

/** Starts Claude Code in a session's proot (Proot.sessionCommand). */
class ProotLauncher(private val paths: Paths, private val freezable: () -> Boolean = { false }, private val binary: String = CLAUDE) : AgentLauncher {
    override fun launch(sessionId: String, args: List<String>, env: Map<String, String>): AgentProcess {
        val p = Proot.sessionCommand(paths, sessionId, listOf(binary) + args, extraEnv = env, freezable = freezable()).start()
        val pid = Processes.pid(p)
        return object : AgentProcess {
            override val pid: Int? = pid
            override val stdin = p.outputStream
            override val stdout = p.inputStream
            override val stderr = p.errorStream
            override fun isAlive() = p.isAlive
            override fun waitFor() = p.waitFor()
            // SIGKILL to proot; --kill-on-exit sets PTRACE_O_EXITKILL, so the kernel kills
            // every tracee (the whole session's guest) with it.
            override fun kill() { Processes.killHard(p) }
        }
    }

    companion object {
        const val CLAUDE = "/opt/claude/claude"
    }
}
