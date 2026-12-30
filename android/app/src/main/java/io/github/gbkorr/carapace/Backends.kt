package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.core.AgentCommand
import io.github.gbkorr.carapace.core.AgentInstaller
import io.github.gbkorr.carapace.core.AgentLauncher
import io.github.gbkorr.carapace.core.AuthState
import io.github.gbkorr.carapace.core.AutoLimits
import io.github.gbkorr.carapace.core.ClaudeCommand
import io.github.gbkorr.carapace.core.ClaudeInstaller
import io.github.gbkorr.carapace.core.HttpSource
import io.github.gbkorr.carapace.core.ModelCatalog
import io.github.gbkorr.carapace.core.PinnedEnv
import io.github.gbkorr.carapace.core.LoginLauncher
import io.github.gbkorr.carapace.core.RootfsLayout
import io.github.gbkorr.carapace.core.SettingKey
import io.github.gbkorr.carapace.core.UrlPolicy
import io.github.gbkorr.carapace.core.WebBrand
import io.ktor.server.routing.Route
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/**
 * What differs per agent: one implementation per flavor ([Backends.current], from
 * the flavor's own Flavor.kt: src/carapace, src/opencarapace). The session engine's part is
 * core/Agent.kt ([AgentCommand], [AgentLauncher], [AgentInstaller]); this adds the app's: the
 * install, sign-in, the model catalog's sources, the usage probe and the owner's instructions file.
 * ServerService, SystemSetup, MainActivity and the admin API ask it instead of naming Claude Code.
 * Claude Code's is [ClaudeBackend] (here); OpenCode's lives in OpenCarapace's source set only
 * (package `opencode`), and adds to the shared code through the hooks at the end.
 */
interface AgentBackend {
    /** BuildConfig.BACKEND: "claude" or "opencode". */
    val id: String
    /** The agent as people read it ("Claude Code"). */
    val agentName: String
    /** Why this build can't run sessions, or null (it can). Prompts are refused with it; the admin page shows it. */
    val unavailable: String? get() = null

    // ---- sessions ----
    /** A session process's command line (stream-json in and out: core/Agent.kt). */
    val command: AgentCommand
    /** Starts it in the session's proot. [freezable]: the memory guard may freeze it. */
    fun launcher(paths: Paths, freezable: () -> Boolean): AgentLauncher
    /** The owner's global instructions (CLAUDE.md for Claude Code), bound read-only into every session. */
    fun instructions(paths: Paths): File
    /**
     * The agent's part of session [s]'s proot (Proot.sessionCommand): its config dir, the bound
     * instructions, PATH and variables, the secret only its binary keeps ([withSecret]: false for
     * the sign-in session).
     */
    fun sandbox(paths: Paths, s: SessionDirs, withSecret: Boolean): Proot.Sandbox
    /**
     * What the agent adds to its tools' environment beyond the proot's (Claude Code: the `env` of
     * its `--settings`, which its Bash tool inherits). Debug builds' `/debug/exec?env=tools` runs
     * with it, so the device tests see what the agent's tools see.
     */
    val toolEnv: Map<String, String> get() = emptyMap()
    /** Names (`/proc/<pid>/status` → Name) of the agent's own processes: not "jobs" (core/MemoryGuard.kt). */
    val processNames: Set<String>
    /** Its binary in the rootfs (relative), kept aside during a Reinstall (core/LinuxBuild.kt). */
    val binaryPath: String
    /** A managed config file the Linux system's check expects (SystemSetup.checkRootfs). */
    val managedConfig: String
    /** The model list before the agent was asked (core/Models.kt). */
    val builtinCatalog: ModelCatalog get() = ModelCatalog.BUILTIN

    // ---- install and updates ----
    /** The agent's binary is in the Linux system. */
    fun installed(paths: Paths): Boolean
    /** Its version as last probed, for the admin page while the server is stopped (MainActivity). */
    fun storedVersion(paths: Paths): String?
    /** Its installer and daily update (SystemSetup); null: nothing to install. */
    fun installer(paths: Paths, deps: InstallerDeps): AgentInstaller?

    // ---- sign-in (core/LoginFlow.kt, core/AuthState.kt) ----
    fun loginLauncher(paths: Paths): LoginLauncher
    fun saveCredential(paths: Paths, credential: String)
    /** TokenCheck's request (free): status and body. Throws without a credential or on a network error. */
    fun checkCredential(paths: Paths): Pair<Int, String?>

    /** The saved credential (Claude's OAuth token; OpenCarapace's OpenRouter key): signed in while it's there. */
    fun credentialFile(paths: Paths): File
    /** What [checkCredential]'s answer says about the credential. */
    fun credentialVerdict(status: Int, body: String?): io.github.gbkorr.carapace.core.TokenCheck.Verdict =
        io.github.gbkorr.carapace.core.TokenCheck.verdict(status, body)

    // ---- models (core/Models.kt's ModelCatalogStore) ----
    /** The models the policy works on under [settings] (a backend may narrow the agent's list or add to it). */
    fun catalogFor(settings: io.github.gbkorr.carapace.core.Settings, catalog: ModelCatalog): ModelCatalog = catalog
    /** The saved list is from an older app (asked again at startup). */
    fun catalogStale(catalog: ModelCatalog): Boolean = false
    /** The agent's own model list (Claude Code: its `initialize` answer). Throws on failure. */
    fun discoverModels(paths: Paths): JSONObject
    /** The provider's list (Claude: the API's /v1/models with the sign-in). Throws on failure. */
    fun listModels(paths: Paths): JSONObject

    // ---- usage (core/Usage.kt) ----
    /** The plan's usage windows and the browsers' shares exist (Claude); OpenCarapace counts tokens only. */
    val planUsage: Boolean get() = true
    /** A request whose answer's headers carry the plan's usage: status and headers. Throws on failure. */
    fun probeUsage(paths: Paths): Pair<Int, Map<String, String>>

    /** Deletes the throwaway sessions of sign-in and model discovery (after a crash; at startup). */
    fun removeScratchSessions(paths: Paths)

    // ---- what a backend adds to the shared code ----
    /** What its sessions cost in memory: the automatic limits and the warm time (core/AutoLimits.kt). */
    val limits: AutoLimits.AgentProfile get() = AutoLimits.CLAUDE
    /** The name the web pages give the agent where they say "Claude Code" or "Claude" (core/StaticAssets.kt's WebBrand); null: as written. */
    val webAgentName: String? get() = null
    /** Settings of its own in settings.json and the settings API (core/Settings.kt). */
    val settingKeys: List<SettingKey<*>> get() = emptyList()
    /** Model names of its own forms that settings and the API accept besides aliases and ids (core/Models.kt's MODEL_NAME); null: none. */
    val modelNames: Regex? get() = null
    /** Why a session may never run [model], whatever the policy says (the words for the user), or null (core/Models.kt's ModelPolicy). */
    fun refuseModel(model: String): String? = null
    /** Its part of the running server (routes, status), or null: none (ServerService). */
    fun server(deps: ServerDeps): BackendServer? = null
}

/** What a backend's server part adds to the HTTP server (AgentBackend.server). */
interface BackendServer {
    /** Admin routes of its own, under /api/admin (behind the admin check: android/README.md → Admin). */
    fun adminRoutes(route: Route, api: Api) {}
    /** Routes outside /api, before the static files; they check who may call them themselves. */
    fun pageRoutes(route: Route, api: Api) {}
    /** Adds its part to GET /api/admin/status. */
    fun status(into: JSONObject) {}
    /** The owner signs out (before the credential file is deleted). */
    fun signingOut() {}
}

/** What ServerService gives a backend's server part. */
class ServerDeps(
    val paths: Paths,
    /** The saved credential ([AgentBackend.credentialFile]). */
    val credential: File,
    /** Whether the provider still takes it (core/AuthState.kt). */
    val auth: AuthState,
    /** Ends idle sessions' agents so their next turn starts with the new state; how many. */
    val recycleIdle: () -> Int,
    val log: (String) -> Unit,
)

/** What SystemSetup gives an installer: the tree, HTTP, free space, `--version` probes, zstd, hooks. */
class InstallerDeps(
    val layout: RootfsLayout,
    val http: HttpSource,
    val policy: UrlPolicy,
    val freeBytes: () -> Long,
    /** Runs a command in a test session: its output, or throws. */
    val probe: (List<String>) -> String,
    val unzstd: ((InputStream) -> InputStream)?,
    val onInstalled: (String) -> Unit,
    val log: (String) -> Unit,
)

object Backends {
    const val CLAUDE = "claude"

    /** This build's backend: its flavor's (Flavor.kt in src/<flavor>; its `id` is BuildConfig.BACKEND). */
    val current: AgentBackend get() = Flavor.backend

    /** The web pages' name, port and theme colours for this flavor (core/StaticAssets.kt). */
    val webBrand by lazy { WebBrand(BuildConfig.APP_NAME, BuildConfig.PORT, BuildConfig.THEME_LIGHT, BuildConfig.THEME_DARK, agent = current.webAgentName) }
}

/** Claude Code (Carapace): the original backend. */
object ClaudeBackend : AgentBackend {
    override val id = Backends.CLAUDE
    override val agentName = "Claude Code"
    override val command: AgentCommand = ClaudeCommand()
    override fun launcher(paths: Paths, freezable: () -> Boolean): AgentLauncher = ProotLauncher(paths, freezable)
    override fun instructions(paths: Paths) = paths.globalClaudeMd
    override fun credentialFile(paths: Paths) = paths.oauthToken
    override fun sandbox(paths: Paths, s: SessionDirs, withSecret: Boolean): Proot.Sandbox {
        File(s.home, ".claude").mkdirs()
        if (!paths.globalClaudeMd.exists()) paths.globalClaudeMd.writeText("")
        // The mount point of the bound global CLAUDE.md.
        File(s.home, ".claude/CLAUDE.md").let { if (!it.exists()) it.writeText("") }
        val env = linkedMapOf(
            "PATH" to "/opt/claude/bin:/usr/local/bin:/usr/bin:/bin",
            "CLAUDE_CONFIG_DIR" to "${Proot.GUEST_HOME}/.claude",
        )
        paths.oauthToken.takeIf { withSecret && it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { env[Proot.TOKEN_VAR] = it }
        return Proot.Sandbox(env, listOf(paths.globalClaudeMd to "${Proot.GUEST_HOME}/.claude/CLAUDE.md"),
            "${Proot.TOKEN_VAR}:${ProotLauncher.CLAUDE}")
    }
    override val toolEnv get() = PinnedEnv.ENV + PinnedEnv.FIXED_ENV
    override val processNames = setOf("claude")
    override val binaryPath = RootfsLayout.CLAUDE
    override val managedConfig = "/etc/claude-code/managed-settings.json"
    override fun installed(paths: Paths) = paths.claudeBinary.isFile
    override fun storedVersion(paths: Paths) = ClaudeInstaller.storedVersion(paths.claudeVersionFile, paths.claudeBinary)
    override fun installer(paths: Paths, deps: InstallerDeps): AgentInstaller = ClaudeInstaller(
        deps.layout, File(paths.files, "download/claude"), deps.http, deps.policy, deps.freeBytes,
        versionProbe = { deps.probe(listOf(it, "--version")) },
        unzstd = deps.unzstd,
        onInstalled = deps.onInstalled,
        log = deps.log,
        versionFile = paths.claudeVersionFile,
    )
    override fun loginLauncher(paths: Paths): LoginLauncher = ProotLoginLauncher(paths)
    override fun saveCredential(paths: Paths, credential: String) = ProotLoginLauncher.saveToken(paths, credential)
    override fun checkCredential(paths: Paths) = ProotLoginLauncher.checkToken(paths)
    override fun discoverModels(paths: Paths) = ModelDiscovery.run(paths)
    override fun listModels(paths: Paths) = ProotLoginLauncher.listModels(paths)
    override fun probeUsage(paths: Paths) = ProotLoginLauncher.probeUsage(paths)
    override fun removeScratchSessions(paths: Paths) {
        ProotLoginLauncher.removeLoginSessions(paths)
        ModelDiscovery.removeSessions(paths)
    }
}
