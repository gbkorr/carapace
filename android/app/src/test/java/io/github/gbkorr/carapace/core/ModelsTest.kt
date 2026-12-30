package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelsTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Claude Code 2.1.357's initialize answer on the BLU (models and version only). */
    private val initialize = JSONObject(javaClass.classLoader!!.getResource("initialize-models-2.1.357.json")!!.readText())

    private fun policy(s: Settings = Settings(), c: ModelCatalog = ModelCatalog.BUILTIN) = ModelPolicy(s, c)

    @Test fun catalogFromInitialize() {
        val c = ModelCatalog.fromInitialize(initialize, 42)
        assertEquals(listOf("sonnet", "fable", "opus", "haiku"), c.models.map { it.value }) // "default" dropped
        assertEquals("sonnet", c.defaultModel) // default's resolvedModel = sonnet's
        assertEquals("2.1.357", c.claudeVersion)
        assertEquals("claude", c.source)
        assertEquals(42L, c.fetched)
        val opus = c.find("opus")!!
        assertEquals("claude-opus-5-6", opus.resolvedModel)
        assertEquals("Opus", opus.displayName)
        assertTrue(opus.supportsEffort)
        assertEquals(Effort.LEVELS, opus.effortLevels)
        // Round trip through models.json.
        assertEquals(c, ModelCatalog.fromJson(JSONObject(c.toJson().toString())))
        // The built-in list is the same answer.
        assertEquals(ModelCatalog.BUILTIN.models, c.models)
    }

    @Test fun catalogRejectsEmptyAndSkipsBadEntries() {
        assertThrows(IllegalArgumentException::class.java) { ModelCatalog.fromInitialize(JSONObject("{}"), 0) }
        assertThrows(IllegalArgumentException::class.java) { ModelCatalog.fromInitialize(JSONObject("""{"models":[{"value":"default"}]}"""), 0) }
        val c = ModelCatalog.fromInitialize(JSONObject("""{"models":[{"value":"bad name!"},
            {"value":"x1","displayName":"X","supportsEffort":false},
            {"value":"y1","supportsEffort":true,"supportedEffortLevels":["high","low","bogus"]}]}"""), 0)
        assertEquals(listOf("x1", "y1"), c.models.map { it.value })
        assertFalse(c.find("x1")!!.supportsEffort)
        assertEquals(listOf("low", "high"), c.find("y1")!!.effortLevels)
        assertEquals("x1", c.defaultModel) // no "default" entry: the first
    }

    @Test fun defaultPolicy() {
        val p = policy()
        // The display order: Fable, Opus, Sonnet, Haiku.
        assertEquals(listOf("fable", "opus", "sonnet", "haiku"), p.allowed.filter { !it.info.legacy }.map { it.info.value })
        assertEquals(ModelCatalog.LEGACY.size, p.allowed.count { it.info.legacy })
        assertEquals("sonnet", p.defaultModel)
        // Max effort high by default (was max).
        for (m in p.models.filter { !it.info.legacy }) {
            assertEquals("medium", m.defaultEffort)
            assertEquals("high", m.maxEffort)
            assertEquals(listOf("low", "medium", "high"), m.efforts)
        }
        assertThrows(ModelRefused::class.java) { p.choose("opus", "max") }
        // A model whose levels lack high keeps its nearest lower one.
        val noHigh = ModelCatalog(listOf(ModelInfo("opus", "claude-opus-5-6", "Opus", "Opus 5.6", true, listOf("low", "medium", "max"))), "opus", "claude", "x", 1)
        assertEquals(listOf("low", "medium"), ModelPolicy(Settings(olderModels = false), noHigh).get("opus")!!.efforts)
        // The owner can still allow max.
        assertEquals(Effort.LEVELS, policy(Settings(models = mapOf("opus" to ModelRule(maxEffort = "max")))).get("opus")!!.efforts)
        assertEquals(ModelChoice("sonnet", "medium"), p.choose(null, null))
        assertEquals(ModelChoice("opus", "medium"), p.choose("opus", null))
        assertEquals(ModelChoice("haiku", "low"), p.choose("haiku", "low"))
    }

    @Test fun rulesLimitAndDisable() {
        val s = Settings(defaultModel = "opus", models = mapOf(
            "fable" to ModelRule("medium", enabled = false),
            "opus" to ModelRule("low", "high"),
            "sonnet" to ModelRule("high", "high"),
        ))
        val p = policy(s)
        assertEquals(listOf("opus", "sonnet", "haiku"), p.allowed.filter { !it.info.legacy }.map { it.info.value })
        assertTrue(p.allowed.none { it.info.family == "fable" }) // the whole family
        assertEquals("opus", p.defaultModel)
        assertEquals(listOf("low", "medium", "high"), p.get("opus")!!.efforts)
        assertEquals(ModelChoice("opus", "low"), p.choose(null, null))
        assertEquals(ModelChoice("sonnet", "high"), p.choose("sonnet", null))
        assertThrows(ModelRefused::class.java) { p.choose("fable", null) }
        assertThrows(ModelRefused::class.java) { p.choose("opus", "xhigh") }
        assertThrows(ModelRefused::class.java) { p.choose("opus", "bogus") }
        assertThrows(ModelRefused::class.java) { p.choose("gpt", null) }
        // The owner's default disabled: Claude Code's default; that disabled too: the first allowed.
        assertEquals("sonnet", policy(s.copy(defaultModel = "fable")).defaultModel)
        val s2 = s.copy(defaultModel = "fable", models = s.models + ("sonnet" to ModelRule("medium", enabled = false)))
        assertEquals("opus", policy(s2).defaultModel)
    }

    @Test fun nothingAllowed() {
        val none = Settings(models = ModelCatalog.BUILTIN.models.associate { it.value to ModelRule("medium", enabled = false) })
        val p = policy(none)
        assertTrue(p.allowed.isEmpty())
        assertNull(p.defaultModel)
        val e = assertThrows(ModelRefused::class.java) { p.choose(null, null) }
        assertTrue(e.message!!.contains("No model is enabled"))
        assertEquals(0, p.publicJson().getJSONArray("models").length())
        assertEquals(4 + ModelCatalog.LEGACY.size, p.adminJson().getJSONArray("models").length())
    }

    @Test fun modelWithoutEffort() {
        val c = ModelCatalog(listOf(ModelInfo("plain", null, "Plain", "", false, emptyList())), "plain", "claude", "x", 1)
        val p = policy(Settings(), c)
        assertEquals(ModelChoice("plain", null), p.choose(null, null))
        assertThrows(ModelRefused::class.java) { p.choose("plain", "low") }
        val l = p.launchFor("plain", null)!!
        assertEquals(listOf("--model", "plain", "--settings", """{"availableModels":["plain"]}"""), l.args)
        assertTrue(l.env.isEmpty())
        assertNull(p.get("plain")!!.defaultEffort)
    }

    @Test fun launchArgs() {
        val p = policy(Settings(models = mapOf("opus" to ModelRule("low", "high"))))
        val l = p.launchFor("opus", "medium")!!
        assertEquals(listOf("--model", "opus", "--effort", "medium",
            "--settings", """{"availableModels":["opus","claude-opus-5-6"]}"""), l.args)
        assertEquals(mapOf("CLAUDE_CODE_EFFORT_LEVEL" to "medium"), l.env)
        // The max lowered since the session was made: the effort follows it down.
        assertEquals("high", p.launchFor("opus", "max")!!.effort)
        assertNull(policy(Settings(models = mapOf("opus" to ModelRule("low", enabled = false)))).launchFor("opus", "low"))
        assertNull(p.launchFor("gone", "low"))
    }

    @Test fun familiesAndOlderVersions() {
        assertEquals("opus", ModelFamily.of("opus"))
        assertEquals("opus", ModelFamily.of("opus", "claude-opus-5-6"))
        assertEquals("sonnet", ModelFamily.of("sonnet[1m]"))
        assertEquals("haiku", ModelFamily.of("claude-haiku-4-5-20251001"))
        assertEquals("sonnet", ModelFamily.of("claude-3-7-sonnet-20250219"))
        assertEquals("fable", ModelFamily.of("claude-fable-5"))
        // Older versions follow Claude Code's list: deduplicated by alias/id, only its families.
        // In the owner's family order, each family's current model first.
        val c = ModelCatalog.fromInitialize(initialize, 1)
        assertEquals(listOf("fable", "claude-fable-5-1", "claude-fable-5", "opus", "claude-opus-5-5"), c.all.take(5).map { it.value })
        assertEquals(listOf("fable", "opus", "sonnet", "haiku"), c.all.filter { !it.legacy }.map { it.value })
        assertTrue("claude-opus-4-8" in c.all.map { it.value })
        val onlyOpus = ModelCatalog(listOf(ModelInfo("opus", "claude-opus-4-8", "Opus", "Opus 4.8", true, Effort.LEVELS)), "opus", "claude", "x", 1)
        assertEquals(listOf("opus", "claude-opus-5-5", "claude-opus-5", "claude-opus-4-7", "claude-opus-4-6"), onlyOpus.all.map { it.value })
        // Effort per version: Opus 4.6 has no xhigh, Haiku 4.5 none.
        val p = policy()
        assertEquals(listOf("low", "medium", "high"), p.get("claude-opus-4-6")!!.efforts)
        assertEquals(listOf("low", "medium", "high", "max"), policy(Settings(models = mapOf("opus" to ModelRule(maxEffort = "max")))).get("claude-opus-4-6")!!.efforts)
        val h = p.get("claude-haiku-4-5-20251001")!!
        assertFalse(h.info.supportsEffort)
        assertEquals(ModelChoice("claude-haiku-4-5-20251001", null), p.choose("claude-haiku-4-5-20251001", null))
        assertEquals(listOf("--model", "claude-haiku-4-5-20251001", "--settings", """{"availableModels":["claude-haiku-4-5-20251001"]}"""),
            p.launchFor("claude-haiku-4-5-20251001", null)!!.args)
        val l = p.launchFor("claude-opus-4-6", "xhigh")!!
        assertEquals(listOf("--model", "claude-opus-4-6", "--effort", "high", "--settings", """{"availableModels":["claude-opus-4-6"]}"""), l.args)
        // A family's rule: off turns off every version; its efforts apply to each within its levels.
        val s = Settings(models = mapOf("opus" to ModelRule("high", "xhigh"), "haiku" to ModelRule(enabled = false)))
        val q = policy(s)
        assertTrue(q.models.filter { it.info.family == "haiku" }.none { it.enabled })
        assertEquals(listOf("low", "medium", "high"), q.get("claude-opus-4-6")!!.efforts)
        assertEquals("high", q.get("claude-opus-4-6")!!.defaultEffort)
        assertEquals(listOf("low", "medium", "high", "xhigh"), q.get("claude-opus-4-8")!!.efforts)
        assertThrows(ModelRefused::class.java) { q.choose("claude-haiku-4-5-20251001", null) }
        // A rule for one model id overrides its efforts, and can turn just that one off.
        val r = policy(Settings(models = mapOf("claude-opus-5" to ModelRule(enabled = false), "claude-opus-4-8" to ModelRule("low", "low"))))
        assertFalse(r.get("claude-opus-5")!!.enabled)
        assertTrue(r.get("opus")!!.enabled)
        assertEquals(listOf("low"), r.get("claude-opus-4-8")!!.efforts)
        // The admin view lists the families with their rule and members.
        val fams = q.adminJson().getJSONArray("families")
        val famList = (0 until fams.length()).map { fams.getJSONObject(it) }
        assertEquals(listOf("fable", "opus", "sonnet", "haiku"), famList.map { it.getString("family") })
        val opus = famList.first { it.getString("family") == "opus" }
        assertEquals("opus", opus.getString("current"))
        assertEquals("xhigh", opus.getString("maxEffort"))
        assertFalse(famList.first { it.getString("family") == "haiku" }.getBoolean("enabled"))
        // The web UI's list marks the older ones.
        val pub = q.publicJson().getJSONArray("models")
        val older = (0 until pub.length()).map { pub.getJSONObject(it) }.first { it.getString("value") == "claude-opus-4-8" }
        assertTrue(older.getBoolean("legacy"))
        assertEquals("opus", older.getString("family"))
    }

    /** Claude Code 2.1.358's initialize answer for a Pro account (models and version only). */
    private val initializePro = JSONObject(javaClass.classLoader!!.getResource("initialize-models-2.1.358-pro.json")!!.readText())
    /** GET /v1/models?limit=1000 with that account's token (ids, names, dates, lifecycle, effort only). */
    private val apiList = JSONObject(javaClass.classLoader!!.getResource("v1-models-2026-12-24.json")!!.readText())

    @Test fun aModelThatNeedsUsageCreditsIsntOffered() {
        val c = ModelCatalog.fromInitialize(initializePro, 1)
        assertEquals(listOf("sonnet", "fable", "opus", "haiku"), c.models.map { it.value }) // Claude Code lists it
        assertEquals("Requires usage credits", c.unavailableReason(c.models[1]))
        // Not offered, its older versions neither; named for the admin page.
        assertTrue(c.all.none { it.family == "fable" })
        assertEquals(listOf("opus", "sonnet", "haiku"), c.all.filter { !it.legacy }.map { it.value })
        assertEquals(listOf("Fable" to "Requires usage credits"), c.unavailable)
        assertNull(c.find("fable"))
        val p = policy(Settings(defaultModel = "fable"), c)
        assertEquals("sonnet", p.defaultModel) // Claude Code's default
        assertThrows(ModelRefused::class.java) { p.choose("fable", null) }
        assertNull(p.launchFor("fable", "low"))
        val a = p.adminJson()
        assertEquals("Fable", a.getJSONArray("unavailable").getJSONObject(0).getString("name"))
        val fams = a.getJSONArray("families")
        assertEquals(listOf("opus", "sonnet", "haiku"), (0 until fams.length()).map { fams.getJSONObject(it).getString("family") })
        assertEquals(c, ModelCatalog.fromJson(JSONObject(c.toJson().toString())))
    }

    @Test fun olderVersionsFromTheApi() {
        val c0 = ModelCatalog.fromInitialize(initializePro, 1)
        val older = ModelCatalog.olderFromApi(apiList, c0.models)
        // Active, not deprecated (Opus 4.5), not the current ones; newest first.
        assertEquals(listOf("claude-sonnet-5-5", "claude-opus-5-5", "claude-fable-5-1", "claude-opus-5", "claude-sonnet-5", "claude-fable-5",
            "claude-opus-4-8", "claude-opus-4-7", "claude-sonnet-4-6", "claude-opus-4-6", "claude-haiku-4-5-20251001"), older.map { it.value })
        assertTrue(older.all { it.legacy })
        // The same models, names and effort levels as the built-in fallback.
        assertEquals(ModelCatalog.LEGACY.sortedBy { it.value }, older.sortedBy { it.value })
        val c = c0.copy(older = older)
        assertEquals(listOf("opus", "claude-opus-5-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6",
            "sonnet", "claude-sonnet-5-5", "claude-sonnet-5", "claude-sonnet-4-6", "haiku", "claude-haiku-4-5-20251001"), c.all.map { it.value })
        assertEquals(c, ModelCatalog.fromJson(JSONObject(c.toJson().toString())))
        // A model newer than the family's current one (Claude Code doesn't know it yet) isn't "older".
        val oldOpus = listOf(ModelInfo("opus", "claude-opus-4-8", "Opus", "Opus 4.8", true, Effort.LEVELS))
        assertEquals(listOf("claude-opus-4-7", "claude-opus-4-6"), ModelCatalog.olderFromApi(apiList, oldOpus).filter { it.family == "opus" }.map { it.value })
        assertThrows(IllegalArgumentException::class.java) { ModelCatalog.olderFromApi(JSONObject("{}"), oldOpus) }
    }

    @Test fun aRefusedOlderVersionIsDropped() {
        val c = ModelCatalog.fromInitialize(initializePro, 1).withRefused("claude-opus-4-6", "Opus 4.6 requires usage credits.")
        assertNull(c.find("claude-opus-4-6"))
        assertTrue(c.find("claude-opus-4-7") != null)
        assertEquals(listOf("Fable" to "Requires usage credits", "Opus 4.6" to "Opus 4.6 requires usage credits."), c.unavailable)
        // A current model refused by its alias: the family goes, with its older versions.
        val d = ModelCatalog.fromInitialize(initialize, 1).withRefused("opus", "no")
        assertTrue(d.all.none { it.family == "opus" })
        assertTrue(d.refused.containsKey("claude-opus-5-6"))
    }

    @Test fun olderModelsCanBeTurnedOff() {
        val p = policy(Settings(olderModels = false))
        assertTrue(p.models.none { it.info.legacy })
        assertEquals(listOf("fable", "opus", "sonnet", "haiku"), p.allowed.map { it.info.value })
        assertThrows(ModelRefused::class.java) { p.choose("claude-opus-4-8", null) }
        assertNull(p.launchFor("claude-opus-4-8", "low"))
        assertFalse(p.adminJson().getBoolean("olderModels"))
        assertEquals(ModelCatalog.LEGACY.size, p.adminJson().getInt("olderCount"))
        assertEquals(0, (0 until p.publicJson().getJSONArray("models").length()).count { p.publicJson().getJSONArray("models").getJSONObject(it).getBoolean("legacy") })
        assertFalse(Settings.merge(Settings(), JSONObject("""{"olderModels":false}"""), true).olderModels)
        assertThrows(IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"olderModels":"no"}"""), true) }
    }

    @Test fun ruleJson() {
        assertEquals(ModelRule("medium", "high", false), ModelRule.fromJson("opus", JSONObject("""{"maxEffort":"none"}""")))
        assertEquals(ModelRule("medium", "high"), ModelRule.fromJson("opus", JSONObject("""{}""")))
        assertEquals(ModelRule("low", "high", false), ModelRule.fromJson("opus", JSONObject("""{"enabled":false,"defaultEffort":"low","maxEffort":"high"}""")))
        assertThrows(IllegalArgumentException::class.java) { ModelRule.fromJson("opus", JSONObject("""{"enabled":"no"}""")) }
        assertEquals(ModelRule("low", "high", false), ModelRule.fromJson("opus", ModelRule("low", "high", false).toJson()))
    }

    @Test fun clamp() {
        assertEquals("high", ModelPolicy.clamp("max", listOf("low", "medium", "high")))
        assertEquals("medium", ModelPolicy.clamp("medium", listOf("low", "medium", "high")))
        assertEquals("high", ModelPolicy.clamp("low", listOf("high", "max")))
        assertNull(ModelPolicy.clamp("low", emptyList()))
    }

    @Test fun slashCommands() {
        for (t in listOf("/loop 5m check", "/goal ship it", "/model opus", "/effort max", "/fast", "  /compact",
            "\n/model\nopus", "/plugin:skill arg", "/code-review high", "/tmp is full", "/foo.py"))
            assertTrue(t, SlashCommands.command(t) != null)
        assertEquals("model", SlashCommands.command("/model opus"))
        assertEquals("plugin:skill", SlashCommands.command("/plugin:skill x"))
        for (t in listOf("/work/foo.py is broken", "/work/", "/usr/bin/python3 crashes", "Run /loop later", "hello /model",
            "/", "/ hi", "/123 go", "//comment", "~/x", "./run.sh", "/work/a b"))
            assertNull(t, SlashCommands.command(t))
        assertEquals("Slash commands are disabled.", SlashCommands.MESSAGE)
    }

    @Test fun catalogStore() {
        val f = File(tmp.root, "models.json")
        var answer: JSONObject? = initialize
        var calls = 0
        val store = ModelCatalogStore(f, { calls++; answer ?: throw IllegalStateException("no answer") }, clock = { 7 })
        assertEquals("builtin", store.catalog.source)
        assertFalse(store.hasFile)
        store.refresh()
        assertEquals("claude", store.catalog.source)
        assertEquals(7L, store.catalog.fetched)
        assertTrue(f.isFile)
        assertNull(store.lastError)
        // A failure keeps the list and says why.
        answer = null
        store.refresh()
        assertEquals("claude", store.catalog.source)
        assertEquals("no answer", store.lastError)
        // Loaded from the file next time.
        assertEquals(store.catalog, ModelCatalogStore(f, null).catalog)
        // Same version: no refresh; another one: refresh in the background.
        answer = initialize
        val before = calls
        store.noteClaudeVersion("2.1.357")
        Thread.sleep(100)
        assertEquals(before, calls)
        store.noteClaudeVersion("2.1.400")
        val t0 = System.currentTimeMillis()
        while (calls == before && System.currentTimeMillis() - t0 < 3000) Thread.sleep(20)
        assertEquals(before + 1, calls)
    }

    @Test fun catalogStoreOlderAndRefused() {
        val f = File(tmp.root, "models.json")
        var list: JSONObject? = apiList
        val store = ModelCatalogStore(f, { initializePro }, clock = { 7 }, listModels = { list ?: throw IllegalStateException("offline") })
        store.refresh()
        assertEquals(11, store.catalog.older!!.size)
        assertEquals("api", store.statusJson().getString("olderSource"))
        // The API's list failing keeps the older versions it gave last time.
        list = null
        store.refresh()
        assertEquals(11, store.catalog.older!!.size)
        // A turn refused for a model: dropped, saved, kept over a refresh, forgotten at a sign-in.
        store.markRefused("claude-opus-4-6", "Opus 4.6 requires usage credits.")
        assertNull(store.catalog.find("claude-opus-4-6"))
        assertNull(ModelCatalogStore(f, null).catalog.find("claude-opus-4-6"))
        store.refresh()
        assertNull(store.catalog.find("claude-opus-4-6"))
        store.accountChanged(signedIn = false)
        val t1 = System.currentTimeMillis()
        while (store.catalog.find("claude-opus-4-6") == null && System.currentTimeMillis() - t1 < 3000) Thread.sleep(20)
        assertTrue(store.catalog.find("claude-opus-4-6") != null)
        store.markRefused("claude-opus-4-6", "x")
        store.refresh(forgetRefused = true)
        assertTrue(store.catalog.find("claude-opus-4-6") != null)
        // A sign-in asks again in the background.
        var asked = 0
        val s2 = ModelCatalogStore(File(tmp.root, "m2.json"), { asked++; initializePro }, listModels = { apiList })
        s2.accountChanged(signedIn = true)
        val t0 = System.currentTimeMillis()
        while ((asked == 0 || s2.refreshing) && System.currentTimeMillis() - t0 < 3000) Thread.sleep(20)
        assertEquals(1, asked)
        assertEquals("claude", s2.catalog.source)
    }

    @Test fun settingsPolicyKeys() {
        val s = Settings.merge(Settings(), JSONObject("""{"defaultModel":"opus","models":{"fable":{"maxEffort":"none"},
            "opus":{"defaultEffort":"low","maxEffort":"high"}},"disableSkills":true}"""), strict = true)
        assertEquals("opus", s.defaultModel)
        assertEquals(mapOf("fable" to ModelRule("medium", "high", false), "opus" to ModelRule("low", "high")), s.models)
        assertTrue(s.disableSkills)
        assertEquals(s, Settings.merge(Settings(), s.toJson(), strict = true))
        assertNull(Settings.merge(s, JSONObject("""{"defaultModel":null}"""), true).defaultModel)
        for (bad in listOf("""{"defaultModel":"bad name"}""", """{"defaultModel":3}""", """{"models":[]}""",
            """{"models":{"opus":{"maxEffort":"huge"}}}""", """{"models":{"opus":{"defaultEffort":"max","maxEffort":"low"}}}""",
            """{"models":{"opus":{"other":1}}}""", """{"models":{"bad name":{}}}""", """{"disableSkills":"yes"}"""))
            assertThrows(bad, IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject(bad), true) }
        // The file at startup: bad rows dropped, good ones kept.
        val lenient = Settings.merge(Settings(), JSONObject("""{"models":{"opus":{"maxEffort":"huge"},"haiku":{"maxEffort":"low","defaultEffort":"low"}}}"""), false)
        assertEquals(mapOf("haiku" to ModelRule("low", "low")), lenient.models)
    }
}
