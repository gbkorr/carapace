package io.github.gbkorr.carapace.core

import io.github.gbkorr.carapace.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Models and effort levels (android/README.md → Models). Claude Code reports the models this
 * account can use in its answer to the stream-json `initialize` control request; Carapace keeps
 * that list (files/host/models.json), falls back to [ModelCatalog.BUILTIN], and the owner's
 * policy in settings.json (`models`, `defaultModel`) says which ones sessions may use and with
 * which effort.
 */
object Effort {
    /** Claude Code 2.1.357's levels (`--effort`), lowest first. */
    val LEVELS = listOf("low", "medium", "high", "xhigh", "max")
    /** As a rule's maxEffort: the model is disabled. */
    const val NONE = "none"
    const val DEFAULT = "medium"
    /** A family's max effort unless the owner sets one (`high`, was `max`). A model without it keeps its highest level below. */
    const val DEFAULT_MAX = "high"
    fun rank(level: String?): Int = LEVELS.indexOf(level)
}

/** One model as Claude Code describes it (initialize → `models[]`). */
data class ModelInfo(
    /** What `--model` takes: an alias (`sonnet`, `opus`, …) or a full id. */
    val value: String,
    val resolvedModel: String?,
    val displayName: String,
    val description: String,
    val supportsEffort: Boolean,
    /** Effort levels it takes, lowest first (empty without effort support). */
    val effortLevels: List<String>,
    /** An older version from [ModelCatalog.LEGACY], not in Claude Code's list (passed by its full id). */
    val legacy: Boolean = false,
    /** Its family as the agent's list gives it (a backend's models may each be their own), else from the id. */
    val ownFamily: String? = null,
) {
    /** "opus", "sonnet", "haiku", "fable"…: from the id ([ModelFamily]), unless [ownFamily]. */
    val family: String get() = ownFamily ?: ModelFamily.of(value, resolvedModel)

    fun toJson(): JSONObject = JSONObject().put("value", value).put("resolvedModel", resolvedModel ?: JSONObject.NULL)
        .put("displayName", displayName).put("description", description)
        .put("supportsEffort", supportsEffort).put("effortLevels", JSONArray(effortLevels))
        .also { o -> ownFamily?.let { o.put("family", it) } }

    companion object {
        fun fromJson(o: JSONObject): ModelInfo? {
            val value = o.optStringOrNull("value")?.takeIf { MODEL_NAME.matches(it) } ?: return null
            val supports = o.optBoolean("supportsEffort", false)
            val levels = (o.optJSONArray("supportedEffortLevels") ?: o.optJSONArray("effortLevels"))
                ?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { l -> l in Effort.LEVELS } } }
                ?.distinct()?.sortedBy { Effort.rank(it) }
                ?: if (supports) Effort.LEVELS else emptyList()
            return ModelInfo(
                value = value,
                resolvedModel = o.optStringOrNull("resolvedModel"),
                displayName = o.optStringOrNull("displayName") ?: value,
                description = o.optStringOrNull("description") ?: "",
                supportsEffort = supports && levels.isNotEmpty(),
                effortLevels = if (supports) levels else emptyList(),
                ownFamily = o.optStringOrNull("family"),
            )
        }
    }
}

/**
 * A model's family (the admin page turns whole families on and off): the
 * word after `claude-` in its id (`claude-opus-4-8` → opus, `claude-3-7-sonnet-…` → sonnet), or
 * the alias itself (`sonnet[1m]` → sonnet).
 */
object ModelFamily {
    fun of(value: String, resolvedModel: String? = null): String {
        val id = (resolvedModel ?: value).lowercase()
        if (id.startsWith("claude-")) {
            id.removePrefix("claude-").split('-').firstOrNull { it.isNotEmpty() && it.all { c -> c.isLetter() } }?.let { return it }
        }
        return value.lowercase().substringBefore('[').takeWhile { it.isLetter() }.ifEmpty { value.lowercase() }
    }

    /** "Opus" for display. */
    fun title(family: String) = family.replaceFirstChar { it.uppercase() }

    /** The display order: Fable, Opus, Sonnet, Haiku, then any other family. */
    val ORDER = listOf("fable", "opus", "sonnet", "haiku")
    fun rank(family: String): Int = ORDER.indexOf(family).let { if (it < 0) ORDER.size else it }
}

/**
 * A model name as settings and the API accept it: an alias or an id (`sonnet[1m]` too), or one of
 * the backend's own forms (AgentBackend.modelNames; OpenCarapace's `openrouter/<vendor>/<id>`).
 */
val MODEL_NAME: Regex by lazy {
    val base = "[A-Za-z0-9][A-Za-z0-9._\\[\\]-]{0,63}"
    io.github.gbkorr.carapace.Backends.current.modelNames?.let { Regex("$base|${it.pattern}") } ?: Regex(base)
}

data class ModelCatalog(
    /** Claude Code's current models (initialize), those the account can't use included. */
    val models: List<ModelInfo>,
    /** The model Claude Code uses for this account when none is given (its "default" entry). */
    val defaultModel: String?,
    /** "claude" (asked Claude Code) or "builtin". */
    val source: String,
    val claudeVersion: String?,
    /** When it was asked (ms); 0 for the built-in list. */
    val fetched: Long,
    /**
     * Older versions from the API's model list (`GET /v1/models` with the token: [olderFromApi]),
     * or null: [LEGACY] (not fetched yet, or it failed).
     */
    val older: List<ModelInfo>? = null,
    /**
     * Models a turn was refused for, by `value` or id, with Anthropic's words: a result with
     * `api_error: "model_requires_usage_credits"` (free: nothing is spent). Kept until the next
     * sign-in or sign-out.
     */
    val refused: Map<String, String> = emptyMap(),
) {
    /**
     * Why this account can't use [m], or null if it can: Claude Code's description says
     * "Requires usage credits" (Fable on a Pro plan, 2.1.358: "Fable 5.2 · For your toughest
     * challenges · Requires usage credits"), or a turn on it was refused ([refused]).
     */
    fun unavailableReason(m: ModelInfo): String? =
        refused[m.value] ?: m.resolvedModel?.let { refused[it] }
            ?: if (NEEDS_CREDITS.containsMatchIn(m.description)) "Requires usage credits" else null

    private val currentOk: List<ModelInfo> by lazy { models.filter { unavailableReason(it) == null } }

    /**
     * What the policy and the pickers work on: Claude Code's models the account can use, then
     * the older versions ([older], else [LEGACY]) that it didn't report (by alias or id), only
     * for families whose current model the account can use, and not refused. In the owner's
     * family order ([ModelFamily.ORDER]); within a family the current model first, then the
     * older ones newest first.
     */
    val all: List<ModelInfo> by lazy {
        val known = models.flatMap { listOfNotNull(it.value, it.resolvedModel) }.toSet()
        val families = currentOk.map { it.family }.toSet()
        val olderOk = (older ?: LEGACY).filter { it.value !in known && it.family in families && unavailableReason(it) == null }
        (currentOk + olderOk).withIndex()
            .sortedWith(compareBy({ ModelFamily.rank(it.value.family) }, { if (it.value.legacy) 1 else 0 }, { it.index }))
            .map { it.value }
    }

    /**
     * What the account can't use, for the admin page: a family whose current model it can't use
     * (its older versions go with it), and single older versions a turn was refused for.
     * [{name, reason}].
     */
    val unavailable: List<Pair<String, String>> by lazy {
        val fams = currentOk.map { it.family }.toSet()
        val current = models.mapNotNull { m -> unavailableReason(m)?.let { m to it } }
            .filter { it.first.family !in fams }.distinctBy { it.first.family }
            .sortedBy { ModelFamily.rank(it.first.family) }
            .map { (m, why) -> ModelFamily.title(m.family) to why }
        val olderRefused = (older ?: LEGACY).filter { it.family in fams }
            .mapNotNull { m -> unavailableReason(m)?.let { m.displayName to it } }
        current + olderRefused
    }

    fun find(value: String?): ModelInfo? = all.firstOrNull { it.value == value }

    /** With [model] (and the id it resolves to) refused for [reason]. */
    fun withRefused(model: String, reason: String): ModelCatalog {
        val m = (models + (older ?: LEGACY)).firstOrNull { it.value == model || it.resolvedModel == model }
        return copy(refused = refused + listOfNotNull(model, m?.value, m?.resolvedModel).associateWith { reason })
    }

    fun toJson(): JSONObject = JSONObject().put("models", JSONArray(models.map { it.toJson() }))
        .put("defaultModel", defaultModel ?: JSONObject.NULL).put("source", source)
        .put("claudeVersion", claudeVersion ?: JSONObject.NULL).put("fetched", fetched)
        .also { o -> older?.let { l -> o.put("older", JSONArray(l.map { it.toJson() })) } }
        .put("refused", JSONObject().also { o -> refused.forEach { (k, v) -> o.put(k, v) } })

    companion object {
        /** In a model's description from Claude Code: the account's plan doesn't include it. */
        val NEEDS_CREDITS = Regex("requires usage credits", RegexOption.IGNORE_CASE)
        /** A turn's result for a model the plan doesn't include (2.1.358: HTTP 429 `rate_limit_error`, nothing spent). */
        const val CREDITS_ERROR = "model_requires_usage_credits"

        fun fromJson(o: JSONObject): ModelCatalog? {
            val arr = o.optJSONArray("models") ?: return null
            val models = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(ModelInfo::fromJson) }
            if (models.isEmpty()) return null
            val older = o.optJSONArray("older")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(ModelInfo::fromJson)?.copy(legacy = true) } }
            val refused = o.optJSONObject("refused")?.let { r -> r.keys().asSequence().associateWith { r.optString(it) } } ?: emptyMap()
            return ModelCatalog(models, o.optStringOrNull("defaultModel"), o.optStringOrNull("source") ?: "claude",
                o.optStringOrNull("claudeVersion"), o.optLong("fetched"), older, refused)
        }

        /**
         * From the `response` of Claude Code's answer to `{"subtype":"initialize"}`. Its "default"
         * entry ("Default (recommended)") isn't a model of its own: it names the account's default
         * (`resolvedModel`), which becomes [defaultModel] as the alias resolving to the same model.
         */
        fun fromInitialize(r: JSONObject, now: Long): ModelCatalog {
            val arr = r.optJSONArray("models") ?: throw IllegalArgumentException("no models in Claude Code's answer")
            val all = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(ModelInfo::fromJson) }
            val dflt = all.firstOrNull { it.value == "default" }
            val models = all.filter { it.value != "default" }.distinctBy { it.value }
            if (models.isEmpty()) throw IllegalArgumentException("no models in Claude Code's answer")
            val defaultModel = dflt?.resolvedModel?.let { res -> models.firstOrNull { it.resolvedModel == res }?.value }
                ?: models.first().value
            return ModelCatalog(models, defaultModel, "claude", r.optStringOrNull("claude_code_version"), now)
        }

        /**
         * The older versions in the API's model list (`GET /v1/models?limit=1000` with the OAuth
         * token; free). It lists every model the API serves, the same for Pro (Fable included),
         * with each one's family (`line`), effort levels (`capabilities.effort`) and `lifecycle`.
         * Kept: active ones (not deprecated), older than their family's current model in
         * [current] (by `created_at`; a family Claude Code doesn't report is left out later).
         * Newest first, as the API lists them.
         */
        fun olderFromApi(list: JSONObject, current: List<ModelInfo>): List<ModelInfo> {
            val arr = list.optJSONArray("data") ?: throw IllegalArgumentException("no data in the model list")
            val entries = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            val created = entries.associate { it.optString("id") to it.optString("created_at") }
            val currentIds = current.flatMap { listOfNotNull(it.value, it.resolvedModel) }.toSet()
            val newest = current.groupBy { it.family }.mapValues { (_, ms) -> ms.mapNotNull { created[it.resolvedModel] }.maxOrNull() }
            return entries.mapNotNull { e ->
                val id = e.optStringOrNull("id")?.takeIf { MODEL_NAME.matches(it) && it !in currentIds } ?: return@mapNotNull null
                val lifecycle = e.optStringOrNull("lifecycle")
                if (lifecycle != null && lifecycle != "active") return@mapNotNull null
                if (e.optStringOrNull("deprecated_at") != null) return@mapNotNull null
                val family = ModelFamily.of(id)
                val at = e.optStringOrNull("created_at")
                val top = newest[family]
                if (top != null && at != null && at >= top) return@mapNotNull null
                val effort = e.optJSONObject("capabilities")?.optJSONObject("effort")
                val levels = if (effort?.optBoolean("supported") == true)
                    Effort.LEVELS.filter { effort.optJSONObject(it)?.optBoolean("supported") == true } else emptyList()
                val name = (e.optStringOrNull("display_name") ?: id).removePrefix("Claude ").trim()
                legacy(id, name, levels)
            }
        }

        private fun builtin(value: String, id: String, name: String, desc: String) =
            ModelInfo(value, id, name, desc, true, Effort.LEVELS)

        internal fun legacy(id: String, name: String, levels: List<String>) =
            ModelInfo(id, id, name, "Claude $name · older version", levels.isNotEmpty(), levels, legacy = true)

        private val NO_XHIGH = listOf("low", "medium", "high", "max")

        /**
         * Older versions Claude Code's `initialize` doesn't list (it reports only the current
         * one per family), passed by full id (`--model claude-opus-4-8`). From platform.claude.com
         * (Models overview, Model deprecations, Effort): the models still active on
         * the Claude API, not limited-access (Mythos) or deprecated (Opus 4.5). Effort: all five
         * levels on 4.7 and later; Opus 4.6 and Sonnet 4.6 have no `xhigh`; Haiku 4.5 none.
         * Claude Code 2.1.358 starts each with `--model <id>` and `availableModels: [<id>]` and
         * shows the pinned effort (`/model`, checked on the BLU). The fallback for [older]: the
         * API's own list (the same ids and levels) replaces it once fetched.
         */
        val LEGACY = listOf(
            legacy("claude-fable-5-1", "Fable 5.1", Effort.LEVELS),
            legacy("claude-fable-5", "Fable 5", Effort.LEVELS),
            legacy("claude-opus-5-5", "Opus 5.5", Effort.LEVELS),
            legacy("claude-opus-5", "Opus 5", Effort.LEVELS),
            legacy("claude-opus-4-8", "Opus 4.8", Effort.LEVELS),
            legacy("claude-opus-4-7", "Opus 4.7", Effort.LEVELS),
            legacy("claude-opus-4-6", "Opus 4.6", NO_XHIGH),
            legacy("claude-sonnet-5-5", "Sonnet 5.5", Effort.LEVELS),
            legacy("claude-sonnet-5", "Sonnet 5", Effort.LEVELS),
            legacy("claude-sonnet-4-6", "Sonnet 4.6", NO_XHIGH),
            legacy("claude-haiku-4-5-20251001", "Haiku 4.5", emptyList()),
        )

        /** Claude Code 2.1.357's answer for this subscription, for when it can't be asked. */
        val BUILTIN = ModelCatalog(
            listOf(
                builtin("sonnet", "claude-sonnet-5-6", "Sonnet", "Sonnet 5.6 · Most efficient for simpler tasks"),
                builtin("fable", "claude-fable-5-2", "Fable", "Fable 5.2 · For your toughest challenges"),
                builtin("opus", "claude-opus-5-6", "Opus", "Opus 5.6 · For complex work and everyday tasks"),
                builtin("haiku", "claude-haiku-5-5", "Haiku", "Haiku 5.5 · Fastest for quick answers"),
            ),
            defaultModel = "sonnet", source = "builtin", claudeVersion = "2.1.357", fetched = 0,
        )
    }
}

/**
 * The owner's rule for a model family (settings.json → `models.<family>`, e.g. `models.opus`):
 * on or off (the whole family, every version), and its default and maximum effort, applied to
 * each version within the levels it supports. A key that names one model (an alias or id) instead
 * of a family overrides that model's efforts; it can turn the model off, but not on in a family
 * that's off. `maxEffort: "none"` (the old way to turn a model off) still reads as `enabled: false`.
 */
data class ModelRule(val defaultEffort: String = Effort.DEFAULT, val maxEffort: String = Effort.DEFAULT_MAX, val enabled: Boolean = true) {
    fun toJson(): JSONObject = JSONObject().put("enabled", enabled).put("defaultEffort", defaultEffort).put("maxEffort", maxEffort)

    companion object {
        /** Strict: throws IllegalArgumentException naming what's wrong. */
        fun fromJson(key: String, v: Any?): ModelRule {
            val o = v as? JSONObject ?: throw IllegalArgumentException("models.$key: an object {enabled, defaultEffort, maxEffort}")
            for (k in o.keys()) require(k == "defaultEffort" || k == "maxEffort" || k == "enabled") { "models.$key: unknown key $k" }
            val d = o.opt("defaultEffort") ?: Effort.DEFAULT
            val m = o.opt("maxEffort") ?: Effort.DEFAULT_MAX
            val e = o.opt("enabled") ?: true
            require(e is Boolean) { "models.$key.enabled: true or false" }
            require(d is String && d in Effort.LEVELS) { "models.$key.defaultEffort: one of ${Effort.LEVELS.joinToString()}" }
            require(m is String && (m in Effort.LEVELS || m == Effort.NONE)) { "models.$key.maxEffort: one of ${Effort.LEVELS.joinToString()}, none" }
            if (m == Effort.NONE) return ModelRule(d, if (Effort.rank(d) > Effort.rank(Effort.DEFAULT_MAX)) d else Effort.DEFAULT_MAX, enabled = false)
            require(Effort.rank(d) <= Effort.rank(m)) { "models.$key: defaultEffort is above maxEffort" }
            return ModelRule(d, m, e)
        }
    }
}

/** One catalog model under the owner's policy. */
data class PolicyModel(
    val info: ModelInfo,
    val enabled: Boolean,
    /** Levels a session may pick (supported and not above the max); empty without effort support. */
    val efforts: List<String>,
    /** Null without effort support (or when disabled). */
    val defaultEffort: String?,
    /** The rule's maxEffort (a level), for the admin page. */
    val maxEffort: String,
    /** The rule's defaultEffort as set (may be clamped in [defaultEffort]). */
    val ruleDefaultEffort: String,
) {
    /** For the web UI (GET /api/models). */
    fun publicJson(): JSONObject = JSONObject().put("value", info.value).put("displayName", info.displayName)
        .put("description", info.description).put("resolvedModel", info.resolvedModel ?: JSONObject.NULL)
        .put("family", info.family).put("legacy", info.legacy)
        .put("supportsEffort", info.supportsEffort).put("efforts", JSONArray(efforts))
        .put("defaultEffort", defaultEffort ?: JSONObject.NULL)

    /** For the admin page: everything, disabled models too. */
    fun adminJson(): JSONObject = publicJson().put("enabled", enabled).put("maxEffort", maxEffort)
        .put("ruleDefaultEffort", ruleDefaultEffort).put("effortLevels", JSONArray(info.effortLevels))
}

/** What a session's Claude Code is started with for its model and effort. */
data class ModelLaunch(val args: List<String>, val env: Map<String, String>, val effort: String?)

/** A model and effort a new session may use. */
data class ModelChoice(val model: String, val effort: String?)

class ModelRefused(message: String) : IllegalArgumentException(message)

/**
 * The catalog under the policy in [settings]; cheap, made per use. [refuse]: models the backend
 * never runs, whatever the rules say (AgentBackend.refuseModel: why, or null).
 */
class ModelPolicy(settings: Settings, val catalog: ModelCatalog, private val refuse: (String) -> String? = { null }) {
    /** Older versions are offered at all (settings.json → olderModels, the admin page's "Allow older models"). */
    val olderModels = settings.olderModels
    val models: List<PolicyModel> = catalog.all.filter { olderModels || !it.legacy }.map { info ->
        val familyRule = settings.models[info.family] ?: ModelRule()
        val own = if (info.value != info.family) settings.models[info.value] else null
        val rule = own ?: familyRule
        val enabled = familyRule.enabled && (own?.enabled ?: true)
        val efforts = if (!enabled || !info.supportsEffort) emptyList()
            else info.effortLevels.filter { Effort.rank(it) <= Effort.rank(rule.maxEffort) }.ifEmpty { listOf(info.effortLevels.first()) }
        PolicyModel(info, enabled, efforts, clamp(rule.defaultEffort, efforts), rule.maxEffort, rule.defaultEffort)
    }
    val allowed: List<PolicyModel> get() = models.filter { it.enabled }

    /** The owner's default if enabled, else Claude Code's default for the account if enabled, else the first enabled. */
    val defaultModel: String? = allowed.let { ok ->
        settings.defaultModel?.takeIf { d -> ok.any { it.info.value == d } }
            ?: catalog.defaultModel?.takeIf { d -> ok.any { it.info.value == d } }
            ?: ok.firstOrNull()?.info?.value
    }

    fun get(model: String?): PolicyModel? = models.firstOrNull { it.info.value == model }
    fun isAllowed(model: String?): Boolean = get(model)?.enabled == true

    /**
     * A new session's model and effort: the given ones if allowed, the defaults for missing ones.
     * Throws [ModelRefused] (an HTTP 400) with a message for the user otherwise.
     */
    fun choose(model: String?, effort: String?): ModelChoice {
        val name = model ?: defaultModel
            ?: throw ModelRefused("No model is enabled: the owner can enable one on the ${BuildConfig.APP_NAME} app's admin page (Models).")
        refuse(name)?.let { throw ModelRefused(it) }
        val m = get(name) ?: throw ModelRefused("Unknown model: $name")
        if (!m.enabled) throw ModelRefused("${m.info.displayName} is turned off for ${BuildConfig.APP_NAME} sessions.")
        if (!m.info.supportsEffort) {
            if (effort != null) throw ModelRefused("${m.info.displayName} has no effort levels.")
            return ModelChoice(name, null)
        }
        if (effort == null) return ModelChoice(name, m.defaultEffort)
        if (effort !in Effort.LEVELS) throw ModelRefused("Unknown effort level: $effort (one of ${Effort.LEVELS.joinToString()})")
        if (effort !in m.efforts) throw ModelRefused("${m.info.displayName} allows effort up to ${m.efforts.last()} here.")
        return ModelChoice(name, effort)
    }

    /**
     * How to start Claude Code for a session on [model] with [effort] (lowered to the current max
     * if the owner lowered it since), or null if the model is disabled or gone now.
     *  - `--model` and `--effort`: what Claude Code runs with.
     *  - `--settings {"availableModels": [...]}`: Claude Code itself then refuses other models
     *    (`/model`, `/config model=`, a sub-agent's `model`; checked on the BLU, 2.1.357).
     *  - `CLAUDE_CODE_EFFORT_LEVEL`: outranks `/effort` (Claude Code says so and keeps the level).
     * The server refuses slash commands anyway ([SlashCommands]); these are a second layer.
     */
    fun launchFor(model: String, effort: String?): ModelLaunch? {
        if (refuse(model) != null) return null
        val m = get(model)?.takeIf { it.enabled } ?: return null
        val e = if (m.info.supportsEffort) clamp(effort ?: m.defaultEffort ?: Effort.DEFAULT, m.efforts) else null
        val available = JSONArray(listOfNotNull(model, m.info.resolvedModel).distinct())
        val args = mutableListOf("--model", model)
        if (e != null) args += listOf("--effort", e)
        args += listOf("--settings", JSONObject().put("availableModels", available).toString())
        return ModelLaunch(args, if (e != null) mapOf(EFFORT_ENV to e) else emptyMap(), e)
    }

    /** The families in catalog order (Fable, Opus, Sonnet, Haiku, others), each with its rule (settings.json → models.<family>). */
    val families: List<Pair<String, ModelRule>> = models.map { it.info.family }.distinct().map { it to (settings.models[it] ?: ModelRule()) }

    /** Admin view: the catalog with the rules applied, the families, and the effective default. */
    fun adminJson(): JSONObject = JSONObject().put("models", JSONArray(models.map { it.adminJson() }))
        .put("families", JSONArray(families.map { (f, r) ->
            val members = models.filter { it.info.family == f }
            val levels = members.flatMap { it.info.effortLevels }.distinct().sortedBy { Effort.rank(it) }
            // A family of its own (one model, as OpenCarapace's) is shown by its model's name.
            val name = members.singleOrNull()?.info?.takeIf { it.ownFamily != null }?.displayName ?: ModelFamily.title(f)
            JSONObject().put("family", f).put("displayName", name).put("enabled", r.enabled)
                .put("defaultEffort", r.defaultEffort).put("maxEffort", r.maxEffort).put("effortLevels", JSONArray(levels))
                .put("current", members.firstOrNull { !it.info.legacy }?.info?.value ?: JSONObject.NULL)
                .put("models", JSONArray(members.map { it.info.value }))
        }))
        .put("defaultModel", defaultModel ?: JSONObject.NULL)
        .put("olderModels", olderModels)
        .put("olderCount", catalog.all.count { it.legacy })
        .put("unavailable", JSONArray(catalog.unavailable.map { (name, why) -> JSONObject().put("name", name).put("reason", why) }))

    /** Web UI view: only the allowed models. */
    fun publicJson(): JSONObject = JSONObject().put("models", JSONArray(allowed.map { it.publicJson() }))
        .put("defaultModel", defaultModel ?: JSONObject.NULL)

    companion object {
        const val EFFORT_ENV = "CLAUDE_CODE_EFFORT_LEVEL"

        /** [level] if allowed, else the highest allowed below it, else the lowest allowed. */
        fun clamp(level: String, allowed: List<String>): String? {
            if (allowed.isEmpty()) return null
            if (level in allowed) return level
            return allowed.lastOrNull { Effort.rank(it) <= Effort.rank(level) } ?: allowed.first()
        }
    }
}

/**
 * Prompts that would run a Claude Code slash command (all of them are
 * refused; `/loop`, `/goal` and the like could spend a lot by accident, `/model` and `/effort`
 * would get around the model policy). Claude Code treats a message as a command only when it
 * starts with `/name`; text starting with an unknown `/name` goes to the model as an ordinary
 * prompt, and so does a path (both checked on the BLU).
 *
 * The rule: refused if, after leading whitespace, the text starts with `/`, a letter, then
 * letters, digits or `_ - . :`, up to whitespace or the end. That's every command and skill name
 * Claude Code has (plugin ones contain `:`), and ones made later (a skill Claude writes during
 * the session) without a list to keep up to date. A path with a second `/` (`/work/app.py is
 * broken`) doesn't match; a bare top-level path at the very start (`/tmp is full`) does, and
 * needs a word before it.
 */
object SlashCommands {
    const val MESSAGE = "Slash commands are disabled."
    private val RE = Regex("^\\s*/([A-Za-z][A-Za-z0-9_.:-]*)(?=\\s|$)")

    /** The command name if [text] would run one, else null. */
    fun command(text: String): String? = RE.find(text)?.groupValues?.get(1)
}

/**
 * files/host/models.json: what Claude Code last said about models ([ModelCatalog]), or the
 * built-in list. [discover] asks Claude Code (the `initialize` answer's `response`); [listModels]
 * fetches the API's model list with the token (`GET /v1/models`, for the older versions). Both
 * are free. A refresh runs on demand (the admin page's "Refresh from Claude Code"), at startup if
 * there's no file, after every sign-in ([accountChanged]: the account may be another one), and
 * when a session's Claude Code reports a different version than the one asked.
 */
class ModelCatalogStore(
    private val file: File,
    private val discover: (() -> JSONObject)?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val listModels: (() -> JSONObject)? = null,
    /** The list before the agent was asked (AgentBackend.builtinCatalog). */
    private val builtin: ModelCatalog = ModelCatalog.BUILTIN,
    /** What the policy works on under [Settings] (AgentBackend.catalogFor). */
    private val view: (Settings, ModelCatalog) -> ModelCatalog = { _, c -> c },
    /** Models the backend never runs (AgentBackend.refuseModel). */
    private val refuse: (String) -> String? = { null },
) {
    /** The catalog the policy and pickers use now. */
    fun forSettings(s: Settings): ModelCatalog = view(s, catalog)

    /** The policy under [s], on [forSettings]' catalog. */
    fun policy(s: Settings): ModelPolicy = ModelPolicy(s, forSettings(s), refuse)

    @Volatile var catalog: ModelCatalog = load() ?: builtin
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var refreshing = false
        private set
    val hasFile: Boolean get() = file.isFile

    private fun load(): ModelCatalog? = try {
        if (file.isFile) ModelCatalog.fromJson(JSONObject(file.readText())) else null
    } catch (e: Exception) { null }

    /**
     * Asks Claude Code now, then the API for the older versions (blocking, tens of seconds at
     * most). The catalog, new or kept. [forgetRefused]: a new account; models refused for the old
     * one are forgotten.
     */
    fun refresh(forgetRefused: Boolean = false): ModelCatalog {
        val d = discover ?: return catalog
        synchronized(this) {
            refreshing = true
            try {
                val prev = catalog
                var c = ModelCatalog.fromInitialize(d(), clock())
                val older = listModels?.let { l ->
                    try { ModelCatalog.olderFromApi(l(), c.models) } catch (e: Exception) { log("models: the API's list failed: ${e.message}"); null }
                } ?: prev.older
                c = c.copy(older = older, refused = if (forgetRefused) emptyMap() else prev.refused)
                save(c)
                lastError = null
                log("models: ${c.models.joinToString { it.value }}, older: ${c.all.count { it.legacy }}" +
                    ", unavailable: ${c.unavailable.joinToString { it.first }.ifEmpty { "none" }} (Claude Code ${c.claudeVersion})")
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
                log("models: refresh failed: $lastError")
            } finally {
                refreshing = false
            }
        }
        return catalog
    }

    private fun save(c: ModelCatalog) {
        if (c.source != "builtin" || file.isFile) writeAtomically(file, c.toJson().toString(2))
        catalog = c
    }

    /**
     * A turn on [model] was refused because the plan doesn't include it ([ModelCatalog.CREDITS_ERROR]):
     * not offered any more. Blocks while a refresh runs (call it off the session's thread).
     */
    fun markRefused(model: String, reason: String) {
        synchronized(this) {
            if (catalog.refused.containsKey(model)) return
            try { save(catalog.withRefused(model, redact(reason).take(200))) } catch (e: Exception) { log("models: can't save: $e") }
        }
        log("models: $model refused for this account; no longer offered")
    }

    /**
     * Signed in (perhaps another account) or out: in the background (a refresh may hold the lock
     * for a while), forget refused models and, after a sign-in, ask Claude Code again.
     */
    fun accountChanged(signedIn: Boolean) {
        if (signedIn && discover != null) refreshing = true
        Thread({
            synchronized(this) {
                if (catalog.refused.isNotEmpty()) try { save(catalog.copy(refused = emptyMap())) } catch (e: Exception) { log("models: can't save: $e") }
            }
            if (signedIn && discover != null) refresh(forgetRefused = true)
        }, "carapace-models").apply { isDaemon = true }.start()
    }

    /** Refreshes in the background if [version] (from a session's init) isn't the one asked. */
    fun noteClaudeVersion(version: String?) {
        if (version == null || discover == null || refreshing) return
        if (catalog.source == "claude" && catalog.claudeVersion == version) return
        if (catalog.source == "builtin" && lastError != null) return // asked already; don't loop
        refreshing = true
        Thread({ refresh() }, "carapace-models").apply { isDaemon = true }.start()
    }

    fun statusJson(): JSONObject = JSONObject().put("source", catalog.source)
        .put("claudeVersion", catalog.claudeVersion ?: JSONObject.NULL).put("fetched", catalog.fetched)
        .put("claudeDefault", catalog.defaultModel ?: JSONObject.NULL)
        .put("olderSource", if (catalog.older != null) "api" else "builtin")
        .put("refreshing", refreshing).put("lastError", lastError ?: JSONObject.NULL)
}
