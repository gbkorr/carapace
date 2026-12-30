package io.github.gbkorr.carapace.opencode

import io.github.gbkorr.carapace.*
import io.github.gbkorr.carapace.core.*
import io.github.gbkorr.carapace.core.AgentCommand
import io.github.gbkorr.carapace.core.AgentInstaller
import io.github.gbkorr.carapace.core.AgentLauncher
import io.github.gbkorr.carapace.core.AgentProcess
import io.github.gbkorr.carapace.core.ClaudeInstaller
import io.github.gbkorr.carapace.core.Effort
import io.github.gbkorr.carapace.core.LoginLauncher
import io.github.gbkorr.carapace.core.ModelCatalog
import io.github.gbkorr.carapace.core.ModelInfo
import io.github.gbkorr.carapace.core.MODEL_NAME
import io.github.gbkorr.carapace.core.Settings
import io.github.gbkorr.carapace.core.Trees
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * OpenCode (OpenCarapace): `/opt/opencode/opencode` installed and
 * updated from GitHub (OpenCodeInstall.kt), one `opencode serve --stdio` per session driven over
 * HTTP + SSE (OpenCode.kt), the managed config in the rootfs (`/etc/opencode`,
 * rootfs/files-opencarapace). OpenCode's free models need no sign-in; signed in to OpenRouter
 * (OpenRouter.kt, OpenRouterServer.kt) its allowlist joins them ([pool]) and
 * `OPENROUTER_API_KEY` is the session's secret ([sandbox]). This package is only in OpenCarapace's
 * source set; the shared code reaches it through AgentBackend (Backends.kt).
 */
object OpenCodeBackend : AgentBackend {
    override val id = "opencode"
    override val agentName = "OpenCode"
    override val command: AgentCommand = OpenCodeCommand()
    override fun launcher(paths: Paths, freezable: () -> Boolean): AgentLauncher = OpenCodeLauncher(paths, freezable)
    override fun instructions(paths: Paths) = File(paths.host, "AGENTS.md")

    override fun sandbox(paths: Paths, s: SessionDirs, withSecret: Boolean): Proot.Sandbox {
        val global = instructions(paths)
        if (!global.exists()) global.writeText("")
        // OpenCode's global config dir is a read-only one in the rootfs, not the
        // session's ~/.config/opencode: a session can't add plugins or tools there (code that would
        // run in OpenCode's process, beside the OpenRouter key) or providers. The owner's AGENTS.md
        // is bound into it as OpenCode's global instructions. (/etc/opencode's policies deny the
        // same.)
        // Puppeteer and Playwright use the rootfs's Chromium (Claude Code gets these from its managed settings).
        val env = linkedMapOf("PATH" to "/usr/local/bin:/usr/bin:/bin", "OPENCODE_CONFIG_DIR" to CONFIG_DIR,
            "PUPPETEER_EXECUTABLE_PATH" to "/usr/local/bin/chromium", "PUPPETEER_SKIP_DOWNLOAD" to "1",
            "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD" to "1", "CHROME_PATH" to "/usr/local/bin/chromium")
        env.putAll(keyEnv(keyFile(paths), withSecret))
        return Proot.Sandbox(env, listOf(global to "$CONFIG_DIR/AGENTS.md"), SECRET_SPEC)
    }

    /**
     * The OpenRouter key's variable: whenever there's a key (signing in adds OpenRouter's
     * models to the pool; a session on one of OpenCode's own models just doesn't use it), never for
     * the sign-in's or discovery's sessions.
     */
    fun keyEnv(keyFile: File, withSecret: Boolean): Map<String, String> =
        if (!withSecret) emptyMap() else OpenRouterSignIn.readKey(keyFile)?.let { mapOf(SECRET_VAR to it) } ?: emptyMap()

    /** Signed in to OpenRouter with a key it hasn't refused ([server] sets it): the allowlist is in the pool. */
    @Volatile var openRouterOn: () -> Boolean = { false }

    /** The OpenRouter sign-in's routes and status (OpenRouterServer.kt); the pool follows the key and its verdict. */
    override fun server(deps: ServerDeps): BackendServer {
        openRouterOn = { deps.credential.isFile && deps.credential.length() > 0 && !deps.auth.rejected }
        return OpenRouterServer(deps)
    }

    override val settingKeys = listOf(OpenRouterAllowlist.SETTING)
    /** OpenRouter's models in the pool: `openrouter/<vendor>/<id>`. */
    override val modelNames = Regex("openrouter/[A-Za-z0-9][A-Za-z0-9._-]{0,63}/[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")
    override val webAgentName get() = agentName

    /** A paid OpenRouter model: never offered or started (free OpenRouter models only). */
    override fun refuseModel(model: String): String? =
        if (model.startsWith(OR_PREFIX) && !OpenRouterAllowlist.isFree(model))
            "Only OpenRouter's free models (ids ending :free) can be used here, not ${model.removePrefix(OR_PREFIX)}." else null

    /**
     * Measured on the BLU: OpenCode's `serve` ~180 MB idle, ~460 MB RSS after a
     * turn, three in turns at once 1.03 GB PSS (they share the binary's pages), which brought the
     * phone to 77 MiB above lmkd's floor. So 500 MB a turn (BLU: 2 at once), 1200 MB per execution
     * slot (commands get what the agents leave; BLU: 1), and idle OpenCode exits after 1 minute (a
     * resume is ~1 s).
     */
    override val limits = AutoLimits.AgentProfile(500, 1200, 1.0)

    override fun credentialFile(paths: Paths) = keyFile(paths)
    fun keyFile(paths: Paths) = File(paths.host, KEY_FILE)
    override fun credentialVerdict(status: Int, body: String?) = OpenRouterApi.verdict(status, body)
    override val planUsage = false

    /** The pool under [settings]: see [pool], with OpenRouter's part while signed in. */
    override fun catalogFor(settings: Settings, catalog: ModelCatalog): ModelCatalog = pool(settings, catalog, openRouterOn())

    /**
     * The models browsers may pick (one pool, no account toggle): OpenCode's
     * free models always, then, while [openRouter] (signed in, the key not refused), the admin's
     * OpenRouter allowlist (its free models only) in its order, with OpenCode's
     * description and variants where it knows the model (else the bare id, without effort). The
     * default stays OpenCode's unless the owner picks one ([Settings.defaultModel], any model of the pool).
     */
    fun pool(settings: Settings, catalog: ModelCatalog, openRouter: Boolean): ModelCatalog {
        val free = catalog.models.filter { !it.value.startsWith(OR_PREFIX) }.ifEmpty { builtinCatalog.models }
            .map { it.copy(displayName = plainName(it.displayName)) }
        if (!openRouter) return catalog.copy(models = free)
        val byValue = catalog.models.associateBy { it.value }
        // Free models only; Settings already drops paid ones, this is a second layer.
        val or = settings.openRouterModels.filter(OpenRouterAllowlist::isFree).map { id ->
            byValue[OR_PREFIX + id]?.let { it.copy(displayName = plainName(it.displayName)) }
                ?: ModelInfo(OR_PREFIX + id, OR_PREFIX + id, id, "OpenRouter", false, emptyList(), ownFamily = OR_PREFIX + id)
        }
        return catalog.copy(models = free + or)
    }

    /**
     * A model's name in the pickers: without "(free)" or "Free" (every model
     * OpenCarapace serves is free, so it adds nothing). A list stored before still has them. The
     * web UI tags OpenRouter's (`openrouter/…`) with their source, so a model both offer stays told apart.
     */
    fun plainName(name: String): String = name.trim().replace(FREE_WORD, "").trim().ifEmpty { name }
    private val FREE_WORD = Regex("""\s*(\(free\)|\bFree)$""", RegexOption.IGNORE_CASE)

    /** The list without OpenRouter models: families from the ids. */
    override fun catalogStale(catalog: ModelCatalog) = catalog.source != "builtin" && catalog.models.none { it.ownFamily != null }

    /** OpenRouter's free ids OpenCode knows (with tools): what the allowlist's search may turn on. */
    fun knownOpenRouter(catalog: ModelCatalog): Set<String> =
        catalog.models.filter { it.value.startsWith(OR_PREFIX) }.map { it.value.removePrefix(OR_PREFIX) }.filter(OpenRouterAllowlist::isFree).toSet()

    override val processNames = setOf("opencode", "opencode-pty")
    override val binaryPath = OpenCodeInstaller.ROOTFS_PATH
    override val managedConfig = "/etc/opencode/opencode.json"
    override val builtinCatalog = ModelCatalog(
        listOf(ModelInfo(OpenCodeCommand.DEFAULT_MODEL, OpenCodeCommand.DEFAULT_MODEL, "Big Pickle", "OpenCode's free default model", false, emptyList())),
        defaultModel = OpenCodeCommand.DEFAULT_MODEL, source = "builtin", claudeVersion = null, fetched = 0,
    )

    override fun installed(paths: Paths) = File(paths.rootfs, binaryPath).isFile
    override fun storedVersion(paths: Paths) = ClaudeInstaller.storedVersion(versionFile(paths), File(paths.rootfs, binaryPath))
    private fun versionFile(paths: Paths) = File(paths.host, "opencode-version.json")

    override fun installer(paths: Paths, deps: InstallerDeps): AgentInstaller = OpenCodeInstaller(
        deps.layout, File(paths.files, "download/opencode"), deps.http, deps.policy, deps.freeBytes,
        versionProbe = { deps.probe(listOf(it, "--version")) },
        onInstalled = deps.onInstalled, log = deps.log, versionFile = versionFile(paths),
    )

    // OpenRouter's sign-in is OAuth in the browser (OpenRouter.kt), not a terminal flow.
    private const val NO_SIGN_IN = "OpenCarapace signs in to OpenRouter in the browser (the account card)."
    override fun loginLauncher(paths: Paths) = LoginLauncher { throw IOException(NO_SIGN_IN) }
    override fun saveCredential(paths: Paths, credential: String) = OpenRouterSignIn.saveKey(keyFile(paths), credential)
    /** `GET /api/v1/key` with the saved key (free). */
    override fun checkCredential(paths: Paths): Pair<Int, String?> =
        OpenRouterApi.key(OpenRouterSignIn.readKey(keyFile(paths)) ?: throw IllegalStateException("no key"))
    override fun listModels(paths: Paths): JSONObject = throw IllegalStateException("no API model list for OpenCode")
    override fun probeUsage(paths: Paths): Pair<Int, Map<String, String>> = throw IllegalStateException("no plan usage for OpenCode")

    /**
     * OpenCode's models as Claude Code's `initialize` answer (ModelCatalog.fromInitialize): a
     * throwaway session runs `serve`, its `/api/model` list once it fills (~2 s), the variants
     * OpenCode and the effort levels share as efforts. The free ones (provider `opencode`) and,
     * with a placeholder key that only switches the provider on (nothing is sent with it),
     * OpenRouter's as OpenCode knows them (`openrouter/<id>`, ~360).
     */
    override fun discoverModels(paths: Paths): JSONObject {
        val id = MODELS_PREFIX + ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val script = "export OPENCODE_SERVER_PASSWORD=m OPENCODE_DISABLE_PROJECT_CONFIG=1 OPENCODE_DISABLE_CLAUDE_CODE=1 OPENCODE_DISABLE_AUTOUPDATE=1 $SECRET_VAR=placeholder; " +
            "$BINARY serve --hostname 127.0.0.1 --port 4096 >/dev/null 2>&1 & sp=\$!; " +
            "for i in \$(seq 150); do out=\$(curl -s -u opencode:m http://127.0.0.1:4096/api/model); " +
            "case \"\$out\" in *'\"providerID\":\"opencode\"'*) break;; esac; sleep 0.2; done; " +
            "sleep 1; curl -s -u opencode:m http://127.0.0.1:4096/api/model; kill \$sp"
        try {
            val p = Proot.sessionCommand(paths, id, listOf("/bin/bash", "-c", script), withOauthToken = false).redirectErrorStream(false).start()
            p.outputStream.close()
            val text = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(60, TimeUnit.SECONDS)) Processes.killHard(p)
            return initializeFrom(JSONObject(text.substring(text.indexOf('{'))))
        } finally {
            try { Trees.delete(File(paths.sessions, id).toPath()) } catch (_: Exception) {}
        }
    }

    /** `/api/model`'s answer → `{models: [...]}` with a "default" entry (OpenCode's default free model). */
    fun initializeFrom(list: JSONObject): JSONObject {
        val data = list.optJSONArray("data") ?: throw IllegalArgumentException("no models from OpenCode")
        val models = JSONArray()
        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            val provider = m.optString("providerID")
            if ((provider != OpenCodeCommand.PROVIDER && provider != OPENROUTER) || !m.optBoolean("enabled", true) ||
                m.optString("status", "active") != "active" || m.optJSONObject("capabilities")?.optBoolean("tools", true) == false) continue
            val v = m.optJSONArray("variants")
            val levels = (0 until (v?.length() ?: 0)).mapNotNull { v!!.optJSONObject(it)?.optString("id") }.filter { it in Effort.LEVELS }
            val value = if (provider == OPENROUTER) OR_PREFIX + m.getString("id") else m.getString("id")
            if (!MODEL_NAME.matches(value)) continue
            // Each model is its own family (the admin page's rows; OpenCode's `family` groups unlike models).
            models.put(JSONObject().put("value", value).put("resolvedModel", value).put("family", value)
                .put("displayName", plainName(m.optString("name", m.getString("id"))))
                .put("description", if (provider == OPENROUTER) orDescription(m) else "OpenCode")
                .put("supportsEffort", levels.isNotEmpty()).put("supportedEffortLevels", JSONArray(levels)))
        }
        if (models.length() == 0) throw IllegalArgumentException("no free OpenCode models")
        models.put(JSONObject().put("value", "default").put("resolvedModel", OpenCodeCommand.DEFAULT_MODEL))
        return JSONObject().put("models", models)
    }

    /** "OpenRouter · $2/$10 per M tokens · 1M context" from OpenCode's cost and limit. */
    private fun orDescription(m: JSONObject): String {
        val c = m.optJSONArray("cost")?.optJSONObject(0)
        fun usd(d: Double) = if (d == 0.0) "0" else if (d < 0.1) "%.3f".format(java.util.Locale.ROOT, d).trimEnd('0') else "%.2f".format(java.util.Locale.ROOT, d).removeSuffix(".00")
        // Free ones (all that are offered) say no price (every model is free).
        val price = c?.let { if (it.optDouble("input", 0.0) == 0.0 && it.optDouble("output", 0.0) == 0.0) null else "\$${usd(it.optDouble("input"))}/\$${usd(it.optDouble("output"))} per M tokens" }
        val ctx = m.optJSONObject("limit")?.optLong("context")?.takeIf { it > 0 }?.let { if (it >= 1_000_000) "${Math.round(it / 100_000.0) / 10.0}M".replace(".0M", "M") + " context" else "${it / 1000}k context" }
        return listOfNotNull("OpenRouter", price, ctx).joinToString(" · ")
    }

    override fun removeScratchSessions(paths: Paths) {
        paths.sessions.listFiles()?.filter { it.name.startsWith(MODELS_PREFIX) }?.forEach {
            try { Trees.delete(it.toPath()) } catch (_: Exception) {}
        }
    }

    const val BINARY = OpenCodeInstaller.GUEST_PATH
    /** The OpenRouter key: in the session's first process (OpenCode) only (--carapace-secret). */
    const val SECRET_VAR = "OPENROUTER_API_KEY"
    /** --carapace-secret: the key stays in OpenCode's own process; every other program it starts loses it (native/ext/secret.c). */
    const val SECRET_SPEC = "$SECRET_VAR:$BINARY"
    const val KEY_FILE = "openrouter-key"
    const val OPENROUTER = "openrouter"
    const val OR_PREFIX = "openrouter/"
    /** OpenCode's global config dir (OPENCODE_CONFIG_DIR): read-only, in the rootfs (rootfs/files-opencarapace). */
    const val CONFIG_DIR = "/usr/local/lib/carapace/opencode-config"
    const val MODELS_PREFIX = "oc-models-"
}

/**
 * Starts `opencode serve --stdio` in the session's proot and wraps it in [OpenCodeProcess]. The
 * adapter's settings (model, variant, the session to continue) come in OpenCodeCommand's
 * ADAPTER_ENV keys and aren't passed to OpenCode.
 */
class OpenCodeLauncher(private val paths: Paths, private val freezable: () -> Boolean = { false }) : AgentLauncher {
    override fun launch(sessionId: String, args: List<String>, env: Map<String, String>): AgentProcess {
        val ocEnv = env.filterKeys { it !in OpenCodeCommand.ADAPTER_ENV }
        val proot = ProotLauncher(paths, freezable, binary = OpenCodeBackend.BINARY).launch(sessionId, args, ocEnv)
        return OpenCodeProcess(
            proot, host = Proot.loopbackAddress(sessionId), password = env.getValue("OPENCODE_SERVER_PASSWORD"),
            model = env[OpenCodeCommand.MODEL_ENV] ?: "${OpenCodeCommand.PROVIDER}/${OpenCodeCommand.DEFAULT_MODEL}",
            variant = env[OpenCodeCommand.VARIANT_ENV], resume = env[OpenCodeCommand.RESUME_ENV],
            killGroup = ::killGroup, log = { android.util.Log.i(Concurrency.TAG, it) }, modelName = env[OpenCodeCommand.NAME_ENV],
        )
    }

    /** SIGKILL to every process in group [pgid] (the app sees only its own: the sessions'). */
    private fun killGroup(pgid: Int) {
        var n = 0
        File("/proc").list()?.forEach { name ->
            val pid = name.toIntOrNull() ?: return@forEach
            val stat = try { File("/proc/$pid/stat").readText() } catch (e: Exception) { return@forEach }
            if (OpenCodeTranslator.pgrpOfStat(stat) == pgid) {
                try { android.os.Process.sendSignal(pid, android.os.Process.SIGNAL_KILL); n++ } catch (_: Exception) {}
            }
        }
        if (n > 0) android.util.Log.i(Concurrency.TAG, "opencode: killed $n leftover processes of group $pgid after an interrupt")
    }
}
