package io.github.gbkorr.carapace.core

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream

/*
 * The agent seam: what differs between Claude Code (Carapace) and OpenCode
 * (OpenCarapace) in the session engine. The app's side (install, sign-in, models, usage) is
 * AgentBackend in Backends.kt; this file is the part the JVM tests reach.
 *
 * Sessions speak **stream-json lines** (Claude Code's `-p --input-format stream-json
 * --output-format stream-json`): SessionManager writes user messages and control requests to
 * [AgentProcess.stdin] and parses [AgentProcess.stdout] with StreamJson into the events the web
 * UI renders. A backend whose agent speaks something else (OpenCode: one `opencode serve` per
 * session over HTTP + SSE) translates in its [AgentProcess]: its stdout yields
 * Claude-shaped lines (system/init with a session id for resuming, stream_event deltas, assistant
 * and user messages with tool_use/tool_result, result with usage), its stdin takes the same user
 * messages and interrupt requests.
 */

/** A running agent process for one session (in its proot on the phone; a fake in the tests). */
interface AgentProcess {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    fun isAlive(): Boolean
    /** Blocks until it exits; the exit code. */
    fun waitFor(): Int
    /** Kills it and everything it started (proot's --kill-on-exit takes the whole guest). */
    fun kill()
    /** proot's pid (for freezing it), if known. */
    val pid: Int? get() = null
}

fun interface AgentLauncher {
    /**
     * Starts the agent in session [sessionId]'s sandbox with [args] (the arguments after the
     * binary) and [env] added to its environment.
     */
    fun launch(sessionId: String, args: List<String>, env: Map<String, String>): AgentProcess
}

/** What a session process is started with: [AgentCommand]'s input. */
class SessionStart(
    val sessionId: String,
    /** The session's model (catalog value) and effort; null model: the agent's default. */
    val model: String?,
    val effort: String?,
    /** The agent's own session id to continue (Claude Code's `--resume`), or null for a new one. */
    val resume: String?,
    val settings: Settings,
    val policy: ModelPolicy,
    val phone: PhoneMemory?,
    /** The execution gate is open for this session (core/ExecSlots.kt): its commands must ask for a slot. */
    val gated: Boolean,
)

/** The command line of one session process. [effort]: the effort it really runs with (the owner may have lowered the max). */
class AgentCommandLine(val args: List<String>, val env: Map<String, String>, val effort: String?)

/** How a session's agent process is started: arguments and environment for [AgentLauncher.launch]. */
fun interface AgentCommand {
    /** Throws IllegalStateException if it can't start (e.g. its model has been turned off). */
    fun build(start: SessionStart): AgentCommandLine
}

/**
 * Claude Code's session command: stream-json in and out, the model and effort from the policy,
 * `--resume`, the pinned and owner settings in `--settings` and the environment (core/PinnedEnv.kt),
 * the execution gate's hooks (ExecGate.settings) when gated.
 */
class ClaudeCommand(private val baseArgs: List<String> = DEFAULT_ARGS) : AgentCommand {
    override fun build(start: SessionStart): AgentCommandLine {
        val args = baseArgs.toMutableList()
        var env = emptyMap<String, String>()
        var effort = start.effort
        start.model?.let { model ->
            val launch = start.policy.launchFor(model, start.effort)
                ?: throw IllegalStateException("its model ($model) is turned off now")
            effort = launch.effort
            args += launch.args
            env = launch.env
        }
        val st = start.settings
        if (st.disableSkills) args += "--disable-slash-commands"
        if (start.resume != null) args += listOf("--resume", start.resume)
        // The fixed Claude Code settings and the owner's, in --settings and the environment.
        val claudeEnv = PinnedEnv.FIXED_ENV + PinnedEnv.ownerEnv(st, start.model, st.subagentLimit(start.phone))
        env = env + claudeEnv
        var launchArgs = PinnedEnv.applyClaudeSettings(PinnedEnv.apply(args), claudeEnv)
        if (start.gated) launchArgs = PinnedEnv.mergeSettings(launchArgs, ExecGate.settings())
        return AgentCommandLine(launchArgs, env, effort)
    }

    companion object {
        val DEFAULT_ARGS = listOf(
            "-p", "--input-format", "stream-json", "--output-format", "stream-json",
            "--verbose", "--include-partial-messages",
        )
    }
}

/**
 * The agent's install in the Linux system and its updates (Claude Code: core/ClaudeInstall.kt,
 * checked daily by ClaudeAutoUpdate; the admin page's `system.claude`). [channel] is the
 * release channel setting.
 */
interface AgentInstaller {
    val job: JobState
    /** The installed version, or null if none (or it doesn't run). */
    fun installedVersion(): String?
    /** Asks for [channel]'s latest version (blocking): it, or throws. */
    fun check(channel: String): String
    /** Starts an install of [version] (or [channel]'s latest) in the background: null, or why not. */
    fun start(channel: String, version: String? = null): String?
    /** The same, blocking (the daily update). */
    fun startBlocking(channel: String, version: String? = null): String?
    fun cancel(): Boolean
    fun statusJson(channel: String): JSONObject
    /** Leftovers of an install a crash interrupted, removed at startup. */
    fun cleanupInterrupted() {}
}
