package io.github.gbkorr.carapace.core

import org.json.JSONObject
import java.io.File

/**
 * The owner's settings (files/host/settings.json). Missing keys take the defaults; the admin
 * page edits them through PUT /api/admin/settings, which merges a partial object.
 */
data class Settings(
    /** A session idle this long is deleted, files and all. */
    val idleDeleteHours: Double = 36.0,
    /** Total size of all sessions' folders; above it the least recently active idle ones go. */
    val storageCapMb: Long = 4096,
    /** Turns running at once; more wait in a queue (status "queued"). Null: automatic ([AutoLimits], `"auto"` in JSON). */
    val maxConcurrentTurns: Int? = null,
    /** Claude Code stays running this long after a turn, then exits (the next prompt resumes). */
    val warmMinutes: Double = AutoLimits.current.warmMinutes,
    /** A turn waits while MemAvailable is below this and another turn is running. */
    val minFreeMemMb: Long = 300,
    /** Largest upload request (all its files together). */
    val uploadMaxMb: Long = 512,
    /** Months of statistics kept (files/host/stats/, one file per kind and month). */
    val statsKeepMonths: Int = 12,
    /**
     * The model a new session gets when the browser doesn't pick one (an alias from the model
     * catalog, core/Models.kt). Null: Claude Code's default for the account. A disabled or unknown
     * one falls back the same way.
     */
    val defaultModel: String? = null,
    /** Per model (catalog `value`): its default and maximum effort; maxEffort "none" disables it. Missing models: [ModelRule]'s defaults. */
    val models: Map<String, ModelRule> = emptyMap(),
    /** Also start Claude Code with --disable-slash-commands: no skills or commands at all, not even ones Claude would use itself. */
    val disableSkills: Boolean = false,
    /** Offer older versions of the families (core/Models.kt, the admin page's "Allow older models"); off: only the current models. */
    val olderModels: Boolean = true,
    /** Claude Code's release channel for "Check for updates" / "Update": "latest" or "stable" (downloads.claude.ai). */
    val claudeChannel: String = "latest",
    /**
     * "exec" (the default: execution slots, only
     * [maxConcurrentExec] sessions run commands at once, through PreToolUse/PostToolUse hooks;
     * core/ExecSlots.kt) or "turns" (the turn gate only: whole turns wait).
     */
    val concurrencyStrategy: String = "exec",
    /** With "exec": sessions running commands at once. Null: automatic ([AutoLimits], `"auto"` in JSON). */
    val maxConcurrentExec: Int? = null,
    /**
     * Watch memory every 250 ms and, before Android's low-memory killer would act, freeze the
     * session whose memory grows fastest (thawed when memory recovers), and as a last resort kill
     * the largest process a session started (core/MemoryGuard.kt).
     */
    val memoryGuard: Boolean = true,
    /** Memory guard: freeze when lmkd's free-swap figure is less than this above lmkd's floor. */
    val guardFreezeMb: Long = 150,
    /** Memory guard: thaw when it is this much above the floor again. */
    val guardThawMb: Long = 400,
    /**
     * Memory guard: kill the largest session process when lmkd's figure is less than this above
     * its floor; negative = below it. Below the floor lmkd kills cached apps first (normal on
     * Android); Carapace (adj 200) went at about −150…−230 on the BLU.
     */
    val guardKillMb: Long = -100,
    /**
     * Serve plain HTTP to the network instead of HTTPS (the admin page's "Plain
     * HTTP" switch, behind a warning): anything on the network can then read and change the
     * traffic. Off (the default): plain requests from the network are redirected to https.
     */
    val plainHttp: Boolean = false,
    /**
     * Claude Code's autocompaction window in tokens (the admin page's
     * "Autocompaction"): it summarizes the conversation when the context nears this size (it
     * starts at the window minus ~33k). One of [COMPACT_WINDOWS]; no "off" (people use 1M).
     * Every model but Haiku, which always compacts at [HAIKU_COMPACT_WINDOW]
     * (fixed, not shown). Models with a smaller context (200k) are capped by Claude Code.
     */
    val autoCompactWindow: Int = 400_000,
    /** Sub-agents' prompt cache lives an hour instead of 5 minutes (`CLAUDE_CODE_SUBAGENT_PROMPT_CACHE_TTL=1h`; on by default). */
    val subagentCache1h: Boolean = true,
    /** Sub-agents running at once in one session (`CLAUDE_CODE_MAX_CONCURRENT_SUBAGENTS`). Null: automatic ([AutoLimits.subagents]). */
    val maxConcurrentSubagents: Int? = null,
    /**
     * Every browser's share of the plan's 5-hour usage window is [usageSharePercent] instead of the
     * adaptive one (100 % split among the browsers that ran a turn in the past 5 hours;
     * core/Usage.kt). Off by default.
     */
    val usageShareFixed: Boolean = false,
    /** With [usageShareFixed]: each browser's share in percent (1–100). Refused 2 points below it ([UsageMath.MARGIN]). */
    val usageSharePercent: Int = 30,
    /**
     * The backend's own settings ([SettingKey], AgentBackend.settingKeys; OpenCarapace's OpenRouter
     * allowlist), by key; a missing one is its default ([get]).
     */
    val extra: Map<String, Any> = emptyMap(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("idleDeleteHours", idleDeleteHours)
        .put("storageCapMb", storageCapMb)
        .put("maxConcurrentTurns", maxConcurrentTurns ?: AUTO)
        .put("warmMinutes", warmMinutes)
        .put("minFreeMemMb", minFreeMemMb)
        .put("uploadMaxMb", uploadMaxMb)
        .put("statsKeepMonths", statsKeepMonths)
        .put("defaultModel", defaultModel ?: JSONObject.NULL)
        .put("models", JSONObject().also { o -> models.forEach { (k, v) -> o.put(k, v.toJson()) } })
        .put("disableSkills", disableSkills)
        .put("olderModels", olderModels)
        .put("claudeChannel", claudeChannel)
        .put("concurrencyStrategy", concurrencyStrategy)
        .put("maxConcurrentExec", maxConcurrentExec ?: AUTO)
        .put("memoryGuard", memoryGuard)
        .put("guardFreezeMb", guardFreezeMb)
        .put("guardThawMb", guardThawMb)
        .put("guardKillMb", guardKillMb)
        .put("plainHttp", plainHttp)
        .put("autoCompactWindow", autoCompactWindow)
        .put("subagentCache1h", subagentCache1h)
        .put("maxConcurrentSubagents", maxConcurrentSubagents ?: AUTO)
        .put("usageShareFixed", usageShareFixed)
        .put("usageSharePercent", usageSharePercent)
        .also { o -> for (k in EXTRA) o.put(k.key, k.json(this)) }

    /** A backend's own setting, or its default. */
    @Suppress("UNCHECKED_CAST")
    operator fun <T : Any> get(k: SettingKey<T>): T = extra[k.key] as T? ?: k.default

    /** These settings with [k] set to [v] (its default is kept as no entry, so equal settings stay equal). */
    fun <T : Any> with(k: SettingKey<T>, v: T): Settings = copy(extra = if (v == k.default) extra - k.key else extra + (k.key to v))

    /** What settings.json holds: the keys that differ from the defaults, and [VERSION]. */
    fun toFileJson(): JSONObject {
        val all = toJson()
        val defaults = Settings().toJson()
        val out = JSONObject().put("version", VERSION)
        for (k in all.keys()) if (all.opt(k).toString() != defaults.opt(k).toString()) out.put(k, all.opt(k))
        return out
    }

    /** The turn gate's limit now. */
    fun turnsLimit(phone: PhoneMemory?): Int = maxConcurrentTurns ?: AutoLimits.turns(phone ?: AutoLimits.FALLBACK, concurrencyStrategy, AutoLimits.current)

    /** Execution slots now. */
    fun execLimit(phone: PhoneMemory?): Int = maxConcurrentExec ?: AutoLimits.execSlots(phone ?: AutoLimits.FALLBACK, AutoLimits.current)

    /** Sub-agents at once per session now. */
    fun subagentLimit(phone: PhoneMemory?): Int = maxConcurrentSubagents ?: AutoLimits.subagents(phone ?: AutoLimits.FALLBACK)

    /** The autocompaction window for a session on [model] (a catalog value or id; null: Claude Code's default, not Haiku). */
    fun compactWindowFor(model: String?): Int =
        if (model != null && ModelFamily.of(model) == "haiku") HAIKU_COMPACT_WINDOW else autoCompactWindow

    val idleDeleteMs: Long get() = (idleDeleteHours * 3_600_000).toLong()
    val warmMs: Long get() = (warmMinutes * 60_000).toLong()
    val storageCapBytes: Long get() = storageCapMb * 1024 * 1024
    val uploadMaxBytes: Long get() = uploadMaxMb * 1024 * 1024

    companion object {
        val KEYS: Set<String> get() = setOf("idleDeleteHours", "storageCapMb", "maxConcurrentTurns", "warmMinutes", "minFreeMemMb", "uploadMaxMb", "statsKeepMonths",
            "defaultModel", "models", "disableSkills", "olderModels", "claudeChannel",
            "concurrencyStrategy", "maxConcurrentExec", "memoryGuard", "guardFreezeMb", "guardThawMb", "guardKillMb", "plainHttp",
            "autoCompactWindow", "subagentCache1h", "maxConcurrentSubagents",
            "usageShareFixed", "usageSharePercent") + EXTRA.map { it.key }
        /** The backend's own keys (AgentBackend.settingKeys). */
        val EXTRA: List<SettingKey<*>> get() = io.github.gbkorr.carapace.Backends.current.settingKeys
        /** The autocompaction windows the admin page offers. */
        val COMPACT_WINDOWS = listOf(200_000, 400_000, 600_000, 800_000, 1_000_000)
        /**
         * Haiku sessions always compact at 100k (Haiku 5.5 charges 5× per token for prompts over
         * 100k; Claude Code's minimum). Fixed, not a setting.
         */
        const val HAIKU_COMPACT_WINDOW = 100_000
        val STRATEGIES = listOf("exec", "turns")
        const val AUTO = "auto"

        /**
         * settings.json's format: only the keys that differ from the defaults. Currently 3;
         * the files of earlier formats were the old app id's, so none are read here.
         */
        const val VERSION = 3

        /**
         * [base] with the keys of [patch] applied. Strict (an API PUT): an unknown key or a value of
         * the wrong type or out of range throws IllegalArgumentException naming it. Lenient (the
         * file at startup): such keys are skipped.
         */
        fun merge(base: Settings, patch: JSONObject, strict: Boolean): Settings {
            var s = base
            for (key in patch.keys()) {
                val v = patch.opt(key)
                try {
                    s = when (key) {
                        "idleDeleteHours" -> s.copy(idleDeleteHours = num(key, v, 0.0001, 24.0 * 3650))
                        "storageCapMb" -> s.copy(storageCapMb = long(key, v, 1, 1L shl 30))
                        "maxConcurrentTurns" -> s.copy(maxConcurrentTurns = if (v == AUTO) null else autoOrLong(key, v, 64).toInt())
                        "warmMinutes" -> s.copy(warmMinutes = num(key, v, 0.0, 24.0 * 60))
                        "minFreeMemMb" -> s.copy(minFreeMemMb = long(key, v, 0, 1L shl 20))
                        "uploadMaxMb" -> s.copy(uploadMaxMb = long(key, v, 1, 1L shl 20))
                        "statsKeepMonths" -> s.copy(statsKeepMonths = long(key, v, 1, 120).toInt())
                        "defaultModel" -> s.copy(defaultModel = when {
                            v == null || v == JSONObject.NULL -> null
                            v is String && MODEL_NAME.matches(v) -> v
                            else -> throw IllegalArgumentException("defaultModel: a model name or null")
                        })
                        // The whole table at once (the admin page sends it whole). Lenient: bad rows are dropped.
                        "models" -> s.copy(models = modelRules(v, strict))
                        "disableSkills" -> s.copy(disableSkills = v as? Boolean ?: throw IllegalArgumentException("disableSkills: true or false"))
                        "olderModels" -> s.copy(olderModels = v as? Boolean ?: throw IllegalArgumentException("olderModels: true or false"))
                        "claudeChannel" -> s.copy(claudeChannel = (v as? String)?.takeIf { it in ClaudeReleases.CHANNELS }
                            ?: throw IllegalArgumentException("claudeChannel: one of ${ClaudeReleases.CHANNELS.joinToString()}"))
                        "concurrencyStrategy" -> s.copy(concurrencyStrategy = (v as? String)?.takeIf { it in STRATEGIES }
                            ?: throw IllegalArgumentException("concurrencyStrategy: one of ${STRATEGIES.joinToString()}"))
                        "maxConcurrentExec" -> s.copy(maxConcurrentExec = if (v == AUTO) null else autoOrLong(key, v, 16).toInt())
                        "memoryGuard" -> s.copy(memoryGuard = v as? Boolean ?: throw IllegalArgumentException("memoryGuard: true or false"))
                        "guardFreezeMb" -> s.copy(guardFreezeMb = long(key, v, -4096, 1L shl 16))
                        "guardThawMb" -> s.copy(guardThawMb = long(key, v, -4096, 1L shl 16))
                        "guardKillMb" -> s.copy(guardKillMb = long(key, v, -4096, 1L shl 16))
                        "plainHttp" -> s.copy(plainHttp = v as? Boolean ?: throw IllegalArgumentException("plainHttp: true or false"))
                        "autoCompactWindow" -> s.copy(autoCompactWindow = oneOf(key, v, COMPACT_WINDOWS))
                        "subagentCache1h" -> s.copy(subagentCache1h = v as? Boolean ?: throw IllegalArgumentException("subagentCache1h: true or false"))
                        "maxConcurrentSubagents" -> s.copy(maxConcurrentSubagents = if (v == AUTO) null else autoOrLong(key, v, 64).toInt())
                        "usageShareFixed" -> s.copy(usageShareFixed = v as? Boolean ?: throw IllegalArgumentException("usageShareFixed: true or false"))
                        "usageSharePercent" -> s.copy(usageSharePercent = long(key, v, 1, 100).toInt())
                        else -> EXTRA.firstOrNull { it.key == key }?.into(s, v, strict) ?: throw IllegalArgumentException("unknown setting: $key")
                    }
                } catch (e: IllegalArgumentException) {
                    if (strict) throw e
                }
            }
            return s
        }

        private fun modelRules(v: Any?, strict: Boolean): Map<String, ModelRule> {
            val o = v as? JSONObject ?: throw IllegalArgumentException("models: an object of model → {defaultEffort, maxEffort}")
            val out = LinkedHashMap<String, ModelRule>()
            for (k in o.keys()) {
                try {
                    require(MODEL_NAME.matches(k)) { "models: bad model name $k" }
                    out[k] = ModelRule.fromJson(k, o.opt(k))
                } catch (e: IllegalArgumentException) {
                    if (strict) throw e
                }
            }
            return out
        }

        private fun num(key: String, v: Any?, min: Double, max: Double): Double {
            val d = (v as? Number)?.toDouble() ?: throw IllegalArgumentException("$key: a number")
            require(!d.isNaN() && d >= min && d <= max) { "$key: between $min and $max" }
            return d
        }

        private fun oneOf(key: String, v: Any?, allowed: List<Int>): Int {
            val n = (v as? Number)?.toDouble()
            return allowed.firstOrNull { it.toDouble() == n } ?: throw IllegalArgumentException("$key: one of ${allowed.joinToString()}")
        }

        private fun autoOrLong(key: String, v: Any?, max: Long): Long {
            if (v !is Number) throw IllegalArgumentException("$key: \"auto\" or an integer from 1 to $max")
            return long(key, v, 1, max)
        }

        private fun long(key: String, v: Any?, min: Long, max: Long): Long {
            val n = v as? Number ?: throw IllegalArgumentException("$key: an integer")
            val d = n.toDouble()
            require(d == Math.floor(d)) { "$key: an integer" }
            require(d >= min && d <= max) { "$key: between $min and $max" }
            return d.toLong()
        }
    }
}

/**
 * A setting a backend adds (AgentBackend.settingKeys; OpenCarapace's OpenRouter
 * allowlist): its key in settings.json and the API, its [default], its JSON form, and [parse],
 * which checks a value: strict (the admin API) throws IllegalArgumentException with the words for
 * the page, lenient (the file at startup) may also fix a value up. Read with `settings[key]`.
 */
class SettingKey<T : Any>(val key: String, val default: T, private val toJson: (T) -> Any, private val parse: (v: Any?, strict: Boolean) -> T) {
    fun json(s: Settings): Any = toJson(s[this])
    fun into(s: Settings, v: Any?, strict: Boolean): Settings = s.with(this, parse(v, strict))
}

/** Reads settings.json once, keeps it in memory, writes it back atomically on update. */
class SettingsStore(private val file: File) {
    @Volatile private var current: Settings = load()

    private fun load(): Settings = try {
        if (file.exists()) {
            val raw = JSONObject(file.readText())
            raw.remove("version")
            Settings.merge(Settings(), raw, strict = false)
        } else Settings()
    } catch (e: Exception) {
        Settings()
    }

    fun get(): Settings = current

    /** Applies a partial object (strict: see [Settings.merge]) and saves the whole. */
    @Synchronized
    fun update(patch: JSONObject): Settings {
        val next = Settings.merge(current, patch, strict = true)
        writeAtomically(file, next.toFileJson().toString(2))
        current = next
        return next
    }
}
