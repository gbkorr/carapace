package io.github.gbkorr.carapace.opencode

import io.github.gbkorr.carapace.*
import io.github.gbkorr.carapace.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files

/** OpenRouter's OAuth PKCE sign-in, the key's storage and passing, the account's models. */
class OpenRouterTest {
    @get:Rule val tmp = TemporaryFolder()
    private var now = 1_000_000L
    private val key get() = File(tmp.root, "openrouter-key")
    private val exchanged = mutableListOf<Pair<String, String>>()
    private var answer: () -> String = { "sk-or-v1-" + "ab".repeat(32) }
    private var saved = 0
    private fun signIn() = OpenRouterSignIn(key, { c, v -> exchanged += c to v; answer() }, onSaved = { saved++ }, clock = { now })

    private fun params(url: String): Map<String, String> = url.substringAfter('?').split('&')
        .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
    private fun stateOf(url: String) = params(url).getValue("callback_url").substringAfterLast('/')

    @Test fun startMakesThePkceUrl() {
        val s = signIn()
        val url = s.start("http://localhost:8644")
        assertTrue(url, url.startsWith("https://openrouter.ai/auth?"))
        val p = params(url)
        assertEquals("S256", p["code_challenge_method"])
        val cb = p.getValue("callback_url")
        assertTrue(cb, cb.matches(Regex("http://localhost:8644/openrouter/callback/[A-Za-z0-9_-]{32}")))
        assertEquals("waiting", s.snapshot().getString("state"))
        // The challenge is S256 of the verifier the exchange later gets.
        assertEquals(OpenRouterSignIn.Outcome.OK, s.callback(stateOf(url), "code-1"))
        assertEquals(listOf("code-1"), exchanged.map { it.first })
        assertEquals(p["code_challenge"], OpenRouterSignIn.challenge(exchanged[0].second))
        assertTrue(exchanged[0].second.length >= 43)
        // Another start: another state and verifier.
        val url2 = s.start("http://localhost:8644")
        assertFalse(stateOf(url) == stateOf(url2))
    }

    @Test fun wrongOrMissingStateIsRefusedAndKeepsTheSignIn() {
        val s = signIn()
        val url = s.start("http://localhost:8644")
        val st = stateOf(url)
        assertEquals(OpenRouterSignIn.Outcome.BAD_STATE, s.callback("x" + st.drop(1), "code"))
        assertEquals(OpenRouterSignIn.Outcome.BAD_STATE, s.callback(null, "code"))
        assertEquals(OpenRouterSignIn.Outcome.BAD_STATE, s.callback("", "code"))
        assertTrue(exchanged.isEmpty())
        assertFalse(key.exists())
        assertEquals("waiting", s.snapshot().getString("state"))
        // The real one still works, once.
        assertEquals(OpenRouterSignIn.Outcome.OK, s.callback(st, "code"))
        assertEquals(OpenRouterSignIn.Outcome.BAD_STATE, s.callback(st, "code"))
        assertEquals(1, exchanged.size)
        assertEquals(1, saved)
    }

    @Test fun noPendingSignInRefusesEverything() {
        val s = signIn()
        assertEquals(OpenRouterSignIn.Outcome.BAD_STATE, s.callback("anything", "code"))
        val st = stateOf(s.start("http://localhost:8644"))
        s.cancel()
        assertEquals(OpenRouterSignIn.Outcome.BAD_STATE, s.callback(st, "code"))
        assertTrue(exchanged.isEmpty())
    }

    @Test fun theKeyIsSavedPrivately() {
        val s = signIn()
        assertEquals(OpenRouterSignIn.Outcome.OK, s.callback(stateOf(s.start("http://localhost:8644")), "c"))
        assertEquals("sk-or-v1-" + "ab".repeat(32), key.readText())
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(key.toPath())))
        val snap = s.snapshot()
        assertEquals("success", snap.getString("state"))
        assertFalse(snap.toString().contains("sk-or"))
        assertTrue(s.signOut())
        assertFalse(key.exists())
    }

    @Test fun expiredAndFailedExchanges() {
        val s = signIn()
        var st = stateOf(s.start("http://localhost:8644"))
        now += 10 * 60_000L + 1
        assertEquals(OpenRouterSignIn.Outcome.EXPIRED, s.callback(st, "c"))
        assertEquals("failed", s.snapshot().getString("state"))
        st = stateOf(s.start("http://localhost:8644"))
        answer = { throw IllegalStateException("Invalid code sk-or-v1-deadbeefdeadbeef") }
        assertEquals(OpenRouterSignIn.Outcome.FAILED, s.callback(st, "c"))
        val msg = s.snapshot().getString("message")
        assertTrue(msg, msg.contains("Invalid code") && !msg.contains("deadbeef"))
        assertFalse(key.exists())
        st = stateOf(s.start("http://localhost:8644"))
        assertEquals(OpenRouterSignIn.Outcome.FAILED, s.callback(st, null))
    }

    @Test fun theCallbackRouteAnswersOnlyThePhoneItself() {
        val s = signIn()
        val st = stateOf(s.start("http://localhost:8644"))
        // The LAN, or loopback with a LAN Host (DNS rebinding): 404, and the sign-in is untouched.
        assertEquals(404, s.respond("192.168.1.20", "192.168.1.5:8644", st, "c", "OpenCarapace").first)
        assertEquals(404, s.respond("127.0.0.1", "evil.example:8644", st, "c", "OpenCarapace").first)
        assertTrue(exchanged.isEmpty())
        assertEquals(400, s.respond("127.0.0.1", "localhost:8644", "wrong", "c", "OpenCarapace").first)
        assertEquals(400, s.respond("::1", "localhost:8644", null, "c", "OpenCarapace").first)
        val ok = s.respond("127.0.0.1", "localhost:8644", st, "c", "OpenCarapace")
        assertEquals(200, ok.first)
        assertTrue(ok.third.contains("Return to OpenCarapace"))
    }

    @Test fun keyCheckVerdicts() {
        assertEquals(TokenCheck.Verdict.Ok, OpenRouterApi.verdict(200, """{"data":{"label":"x"}}"""))
        val r = OpenRouterApi.verdict(401, """{"error":{"message":"User not found.","code":401}}""")
        assertEquals(TokenCheck.Verdict.Rejected("User not found."), r)
        assertTrue(OpenRouterApi.verdict(500, null) is TokenCheck.Verdict.Unknown)
        val info = OpenRouterApi.keyInfo("""{"data":{"label":"sk-or-v1-abc...","usage":1.5,"limit":null,"is_free_tier":false}}""")!!
        assertEquals(1.5, info.getDouble("usage"), 0.0)
        // AuthState takes the verdict for the key file.
        key.writeText("k")
        val auth = AuthState(File(tmp.root, "auth.json"), key, clock = { now })
        TokenCheck.run(auth, OpenRouterApi::verdict) { 401 to """{"error":{"message":"User not found."}}""" }
        assertTrue(auth.rejected)
    }

    /** The key goes to every session's OpenCode while signed in (no account toggle), never to discovery's or the sign-in's. */
    @Test fun theKeyGoesToOpenCodeWhileSignedIn() {
        assertEquals("OPENROUTER_API_KEY:/opt/opencode/opencode", OpenCodeBackend.SECRET_SPEC)
        assertTrue(OpenCodeBackend.keyEnv(key, withSecret = true).isEmpty()) // no key yet
        key.writeText("sk-or-v1-x\n")
        assertEquals(mapOf("OPENROUTER_API_KEY" to "sk-or-v1-x"), OpenCodeBackend.keyEnv(key, withSecret = true))
        assertTrue(OpenCodeBackend.keyEnv(key, withSecret = false).isEmpty())
    }

    @Test fun signingInAddsTheAllowlistToThePool() {
        val list = JSONObject().put("data", JSONArray()
            .put(JSONObject().put("id", "big-pickle").put("providerID", "opencode").put("name", "Big Pickle"))
            .put(JSONObject().put("id", "nemotron-3.5-lightning-free").put("providerID", "opencode").put("name", "Nemotron 3.5 Lightning Free"))
            .put(JSONObject().put("id", "z-ai/glm-5.3").put("providerID", "openrouter").put("name", "GLM 5.3")
                .put("cost", JSONArray().put(JSONObject().put("input", 0.45).put("output", 2.0)))
                .put("limit", JSONObject().put("context", 1048576))
                .put("variants", JSONArray().put(JSONObject().put("id", "low")).put(JSONObject().put("id", "high")).put(JSONObject().put("id", "none"))))
            .put(JSONObject().put("id", "z-ai/glm-5.3:free").put("providerID", "openrouter").put("name", "GLM 5.3 (free)")
                .put("variants", JSONArray().put(JSONObject().put("id", "low")).put(JSONObject().put("id", "high"))))
            .put(JSONObject().put("id", "x/notools").put("providerID", "openrouter").put("capabilities", JSONObject().put("tools", false)))
            .put(JSONObject().put("id", "other").put("providerID", "anthropic")))
        val cat = ModelCatalog.fromInitialize(OpenCodeBackend.initializeFrom(list), 1)
        assertEquals(listOf("big-pickle", "nemotron-3.5-lightning-free", "openrouter/z-ai/glm-5.3", "openrouter/z-ai/glm-5.3:free"), cat.models.map { it.value })
        // Each model is its own family, shown by its name ("big", "nemotron"…).
        assertEquals("nemotron-3.5-lightning-free", cat.models[1].family)
        val glm = cat.models[2]
        assertEquals(listOf("low", "high"), glm.effortLevels)
        assertEquals("OpenRouter · \$0.45/\$2 per M tokens · 1M context", glm.description)
        assertEquals("OpenRouter", cat.models[3].description) // free: no price
        assertEquals("OpenCode", cat.models[0].description)

        // Signed out: OpenCode's own models only, its default.
        val catD = cat.copy(defaultModel = "big-pickle")
        val free = OpenCodeBackend.pool(Settings(), catD, openRouter = false)
        assertEquals(listOf("big-pickle", "nemotron-3.5-lightning-free"), free.models.map { it.value })
        val p = ModelPolicy(Settings(), free)
        assertEquals(listOf("Big Pickle", "Nemotron 3.5 Lightning"), (0 until 2).map { p.adminJson().getJSONArray("families").getJSONObject(it).getString("displayName") })
        assertEquals("big-pickle", p.defaultModel)
        // An OpenRouter model as the default while signed out: OpenCode's default instead.
        val orDefault = Settings(defaultModel = "openrouter/z-ai/glm-5.3:free")
        assertEquals("big-pickle", ModelPolicy(orDefault, OpenCodeBackend.pool(orDefault, catD, openRouter = false)).defaultModel)
        assertNull(ModelPolicy(orDefault, OpenCodeBackend.pool(orDefault, catD, openRouter = false)).launchFor("openrouter/z-ai/glm-5.3:free", null))

        // Signed in: OpenCode's models, then the allowlist. A paid model in it (built directly:
        // Settings' parser drops them) is never offered.
        val or = Settings().with(OpenRouterAllowlist.SETTING, listOf("qwen/unknown:free", "z-ai/glm-5.3", "z-ai/glm-5.3:free"))
        val orCat = OpenCodeBackend.pool(or, catD, openRouter = true)
        assertEquals(listOf("big-pickle", "nemotron-3.5-lightning-free", "openrouter/qwen/unknown:free", "openrouter/z-ai/glm-5.3:free"), orCat.models.map { it.value })
        val op = ModelPolicy(or, orCat)
        assertEquals("big-pickle", op.defaultModel) // one default across the pool: OpenCode's unless the owner picks one
        assertEquals("openrouter/z-ai/glm-5.3:free", ModelPolicy(orDefault.with(OpenRouterAllowlist.SETTING, or.openRouterModels),
            OpenCodeBackend.pool(orDefault.with(OpenRouterAllowlist.SETTING, or.openRouterModels), catD, openRouter = true)).defaultModel)
        assertEquals(listOf("low", "high"), op.get("openrouter/z-ai/glm-5.3:free")!!.efforts)
        assertEquals("high", op.choose("openrouter/z-ai/glm-5.3:free", "high").effort)
        assertNull(op.choose("openrouter/qwen/unknown:free", null).effort)
        // OpenCode's models keep working while signed in.
        assertNotNull(op.launchFor("big-pickle", null))
        assertEquals("big-pickle", op.choose("big-pickle", null).model)
        // The search may turn on only the free ones OpenCode knows.
        assertEquals(setOf("z-ai/glm-5.3:free"), OpenCodeBackend.knownOpenRouter(cat))
    }

    /** A paid OpenRouter model is refused even when the catalog has it. */
    @Test fun paidOpenRouterModelsAreRefused() {
        val paid = ModelInfo("openrouter/z-ai/glm-5.3", "openrouter/z-ai/glm-5.3", "GLM 5.3", "OpenRouter", false, emptyList(), ownFamily = "openrouter/z-ai/glm-5.3")
        val free = paid.copy(value = "openrouter/z-ai/glm-5.3:free", resolvedModel = "openrouter/z-ai/glm-5.3:free", ownFamily = "openrouter/z-ai/glm-5.3:free")
        val p = ModelPolicy(Settings(), ModelCatalog(listOf(paid, free), defaultModel = paid.value, source = "test", claudeVersion = null, fetched = 0), OpenCodeBackend::refuseModel)
        val e = try { p.choose(paid.value, null); null } catch (e: ModelRefused) { e }
        assertTrue(e?.message, e!!.message!!.startsWith("Only OpenRouter's free models"))
        assertNull(p.launchFor(paid.value, null))
        assertNotNull(p.launchFor(free.value, null))
        assertEquals(free.value, p.choose(free.value, null).model)
        assertNotNull(OpenCodeBackend.refuseModel("openrouter/anthropic/claude-sonnet-5.6"))
        assertNull(OpenCodeBackend.refuseModel("openrouter/nvidia/nemotron-3.5-lightning:free"))
        assertNull(OpenCodeBackend.refuseModel("big-pickle"))
        // The search list: only the free ones when asked (the admin page), `free` from the id.
        val cat = JSONObject().put("data", JSONArray()
            .put(JSONObject().put("id", "z-ai/glm-5.3").put("pricing", JSONObject().put("prompt", "0.00000045").put("completion", "0.000002")))
            .put(JSONObject().put("id", "z-ai/glm-5.3:free").put("pricing", JSONObject().put("prompt", "0").put("completion", "0")))
            .put(JSONObject().put("id", "openrouter/free").put("pricing", JSONObject().put("prompt", "0").put("completion", "0"))))
        val all = OpenRouterApi.searchList(cat, setOf("z-ai/glm-5.3:free"), freeOnly = true)
        assertEquals(1, all.length())
        assertEquals("z-ai/glm-5.3:free", all.getJSONObject(0).getString("id"))
        assertTrue(all.getJSONObject(0).getBoolean("free") && all.getJSONObject(0).getBoolean("known"))
        assertEquals(3, OpenRouterApi.searchList(cat, emptySet()).length())
    }

    /** Every model is free, so no name says "(free)" or "Free" (the page tags OpenRouter's). */
    @Test fun namesWithoutFree() {
        val list = JSONObject().put("data", JSONArray()
            .put(JSONObject().put("id", "big-pickle").put("providerID", "opencode").put("name", "Big Pickle"))
            .put(JSONObject().put("id", "nemotron-3.5-lightning-free").put("providerID", "opencode").put("name", "Nemotron 3.5 Lightning Free"))
            .put(JSONObject().put("id", "z-ai/glm-5.3").put("providerID", "openrouter").put("name", "GLM-5.3"))
            .put(JSONObject().put("id", "z-ai/glm-5.3:free").put("providerID", "openrouter").put("name", "GLM 5.3 (free)")))
        val cat = ModelCatalog.fromInitialize(OpenCodeBackend.initializeFrom(list), 1)
        assertEquals(listOf("Big Pickle", "Nemotron 3.5 Lightning", "GLM-5.3", "GLM 5.3"), cat.models.map { it.displayName })
        // A list stored before (e.g. "GLM 5.3 (free)") loses it in the pool.
        val old = cat.copy(models = cat.models.map { if (it.value.endsWith(":free")) it.copy(displayName = "GLM 5.3 (free)") else it })
        val or = Settings().with(OpenRouterAllowlist.SETTING, listOf("z-ai/glm-5.3:free"))
        assertEquals(listOf("Big Pickle", "Nemotron 3.5 Lightning", "GLM 5.3"), OpenCodeBackend.pool(or, old, openRouter = true).models.map { it.displayName })
        assertEquals("Gemma 4 31B", OpenCodeBackend.plainName("Gemma 4 31B (free)"))
        assertEquals("DeepSeek V4.1 Flash", OpenCodeBackend.plainName("DeepSeek V4.1 Flash Free"))
        assertEquals("Carefree", OpenCodeBackend.plainName("Carefree"))
        assertEquals("Free", OpenCodeBackend.plainName("Free"))
    }

    @Test fun settingsForOpenRouter() {
        val s = Settings.merge(Settings(), JSONObject()
            .put("openRouterModels", JSONArray().put("z-ai/glm-5.3:free").put("google/gemma-4-31b-it:free")), strict = true)
        assertEquals(listOf("z-ai/glm-5.3:free", "google/gemma-4-31b-it:free"), s.openRouterModels)
        // The defaults: all free, several vendors.
        assertEquals(OpenRouterAllowlist.DEFAULTS, Settings().openRouterModels)
        assertTrue(OpenRouterAllowlist.DEFAULTS.all { OpenRouterAllowlist.isFree(it) })
        assertTrue(OpenRouterAllowlist.DEFAULTS.map { it.substringBefore('/') }.distinct().size >= 3)
        // A file saved before free-only (the BLU's): the paid ones dropped, the free ones kept in order.
        val file = JSONObject().put("openRouterModels", JSONArray().put("anthropic/claude-sonnet-5.6").put("deepseek/deepseek-v4.1-flash-1214")
            .put("z-ai/glm-5.3:free").put("nvidia/nemotron-3.5-super-vl:free"))
        assertEquals(listOf("z-ai/glm-5.3:free", "nvidia/nemotron-3.5-super-vl:free"), Settings.merge(Settings(), file, strict = false).openRouterModels)
        // Only paid ones: the defaults; an empty list stays empty.
        assertEquals(OpenRouterAllowlist.DEFAULTS, Settings.merge(Settings(), JSONObject().put("openRouterModels", JSONArray().put("z-ai/glm-5.3")), strict = false).openRouterModels)
        assertEquals(emptyList<String>(), Settings.merge(Settings(), JSONObject().put("openRouterModels", JSONArray()), strict = true).openRouterModels)
        // The admin API won't save a paid one.
        val e = try { Settings.merge(Settings(), JSONObject().put("openRouterModels", JSONArray().put("z-ai/glm-5.3:free").put("anthropic/claude-sonnet-5.6")), strict = true); null }
            catch (e: IllegalArgumentException) { e }
        assertEquals("openRouterModels: only OpenRouter's free models (ids ending :free), not anthropic/claude-sonnet-5.6", e?.message)
        for (bad in listOf(JSONObject().put("account", "openrouter"), JSONObject().put("openRouterModels", JSONArray().put("no-slash")),
            JSONObject().put("openRouterModels", "z-ai/glm"))) {
            try { Settings.merge(Settings(), bad, strict = true); throw AssertionError("accepted $bad") } catch (e: IllegalArgumentException) {}
        }
        // Saved only when it differs from the default; no account any more.
        assertFalse(Settings().toFileJson().has("account"))
        assertFalse(s.toJson().has("account"))
        assertTrue(s.toFileJson().has("openRouterModels"))
        assertTrue(MODEL_NAME.matches("openrouter/z-ai/glm-5.3:free"))
        assertFalse(MODEL_NAME.matches("evil/z-ai/glm"))
    }

    /** Settings.json from before (the BLU's: `account` and the allowlist) reads without the account, keeps the list, and drops it on the next save. */
    @Test fun anOlderFileWithAnAccountMigrates() {
        val f = File(tmp.root, "settings.json")
        f.writeText(JSONObject().put("version", Settings.VERSION).put("account", "openrouter")
            .put("openRouterModels", JSONArray().put("z-ai/glm-5.3:free").put("liquid/lfm-3-1.7b:free")).toString())
        val store = SettingsStore(f)
        assertEquals(listOf("z-ai/glm-5.3:free", "liquid/lfm-3-1.7b:free"), store.get().openRouterModels)
        store.update(JSONObject().put("uploadMaxMb", 256))
        val saved = JSONObject(f.readText())
        assertFalse(saved.has("account"))
        assertEquals(2, saved.getJSONArray("openRouterModels").length())
        // The admin API refuses the key now.
        try { store.update(JSONObject().put("account", "free")); throw AssertionError("accepted account") } catch (e: IllegalArgumentException) {}
    }

    @Test fun openCodeErrorsSaidPlainly() {
        val t = OpenCodeTranslator(model = "opencode/big-pickle", emit = {})
        assertTrue(t.errorText("provider.free-limit", "Free usage exceeded").startsWith("OpenCode's free usage limit is reached"))
        assertTrue(t.errorText("provider.auth", "User not found").contains("sign in again"))
        assertTrue(t.errorText("provider.error", "402 Insufficient credits").contains("its free models cost nothing"))
        assertTrue(t.errorText("provider.rate-limit", null).startsWith("Too many requests"))
        assertEquals("something else", t.errorText("provider.unknown", "something else"))
        assertFalse(t.errorText("provider.auth", "bad key sk-or-v1-0123456789abcdef").contains("0123456789"))
        // OpenRouter's own words from the response body: an account that never bought credits.
        val credits = JSONObject().put("type", "provider.error").put("message", "Insufficient credits. This account never purchased credits.")
            .put("status", 402).put("response", JSONObject().put("body",
                JSONObject().put("error", JSONObject().put("message", "Insufficient credits. This account never purchased credits.").put("code", 402)).toString()))
        val c = t.errorText("provider.error", credits.getString("message"), credits)
        assertTrue(c, c.contains("check the account at openrouter.ai") && c.endsWith("(OpenRouter: Insufficient credits. This account never purchased credits.)"))
        // An upstream provider's own JSON in metadata.raw: its message.
        val wrapped = JSONObject().put("response", JSONObject().put("body", JSONObject().put("error", JSONObject().put("message", "Provider returned error")
            .put("metadata", JSONObject().put("raw", "{\"error\":{\"message\":\"context too long\"}}"))).toString()))
        assertEquals("context too long", OpenCodeTranslator.providerSays(wrapped))
        assertEquals("context too long\n\n(OpenCode: Provider returned error)", t.errorText("provider.unknown", "Provider returned error", wrapped))
        // Nothing better than OpenCode's message: none.
        assertNull(OpenCodeTranslator.providerSays(JSONObject().put("response", JSONObject().put("body", "{\"error\":{\"message\":\"Provider returned error\"}}"))))
        assertNull(OpenCodeTranslator.providerSays(JSONObject().put("response", JSONObject().put("body", "<html>"))))
        assertEquals("a is b.", OpenCodeTranslator.firstSentence("a is b. Then c: https://x.y/z"))
        assertEquals("z-ai/glm-5.3:free is busy", OpenCodeTranslator.firstSentence("z-ai/glm-5.3:free is busy"))
    }
}
