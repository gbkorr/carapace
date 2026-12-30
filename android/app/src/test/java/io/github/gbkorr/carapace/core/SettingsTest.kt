package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SettingsTest {
    /** This flavor's agent profile (Claude Code's 5 min, 2 slots, 8 turns on the BLU; OpenCarapace's own: its tests). */
    private val A = AutoLimits.current

    @get:Rule val tmp = TemporaryFolder()

    @Test fun defaults() {
        val s = Settings()
        assertEquals(36.0, s.idleDeleteHours, 0.0)
        assertEquals(4096L, s.storageCapMb)
        assertEquals(null, s.maxConcurrentTurns) // automatic
        assertEquals("exec", s.concurrencyStrategy)
        assertEquals(null, s.maxConcurrentExec)
        assertEquals(true, s.memoryGuard)
        assertEquals(Triple(150L, 400L, -100L), Triple(s.guardFreezeMb, s.guardThawMb, s.guardKillMb))
        assertEquals("auto", s.toJson().get("maxConcurrentExec"))
        assertEquals("auto", s.toJson().get("maxConcurrentTurns"))
        assertEquals(A.warmMinutes, s.warmMinutes, 0.0)
        assertEquals(300L, s.minFreeMemMb)
        assertEquals(512L, s.uploadMaxMb)
        assertEquals(36L * 3600 * 1000, s.idleDeleteMs)
        assertEquals((A.warmMinutes * 60_000).toLong(), s.warmMs)
        assertEquals(Settings.KEYS, s.toJson().keys().asSequence().toSet())
        assertEquals(false, s.plainHttp) // HTTPS by default
    }

    @Test fun plainHttp() {
        assertEquals(true, Settings.merge(Settings(), JSONObject("""{"plainHttp":true}"""), true).plainHttp)
        assertEquals(JSONObject("""{"version":3,"plainHttp":true}""").toString(), Settings(plainHttp = true).toFileJson().toString())
        try { Settings.merge(Settings(), JSONObject("""{"plainHttp":"yes"}"""), true); org.junit.Assert.fail() } catch (e: IllegalArgumentException) {
            assertEquals("plainHttp: true or false", e.message)
        }
    }

    @Test fun lenientMergeSkipsBadKeys() {
        val s = Settings.merge(Settings(), JSONObject("""{"maxConcurrentTurns":1,"warmMinutes":"x","storageCapMb":-5,"bogus":1,"idleDeleteHours":0.5}"""), strict = false)
        assertEquals(Settings(maxConcurrentTurns = 1, idleDeleteHours = 0.5), s)
    }

    @Test fun claudeChannel() {
        assertEquals("latest", Settings().claudeChannel)
        assertEquals("stable", Settings.merge(Settings(), JSONObject("""{"claudeChannel":"stable"}"""), true).claudeChannel)
        assertThrows(IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"claudeChannel":"nightly"}"""), true) }
    }

    @Test fun strictMergeRejects() {
        assertThrows(IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"bogus":1}"""), true) }
        assertThrows(IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"maxConcurrentTurns":1.5}"""), true) }
        assertThrows(IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"maxConcurrentTurns":0}"""), true) }
        assertThrows(IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"warmMinutes":"5"}"""), true) }
        assertThrows(IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"idleDeleteHours":0}"""), true) }
        // Fractions where they make sense (tests use tiny warm times).
        assertEquals(0.05, Settings.merge(Settings(), JSONObject("""{"warmMinutes":0.05}"""), true).warmMinutes, 0.0)
        assertEquals(0.0, Settings.merge(Settings(), JSONObject("""{"warmMinutes":0}"""), true).warmMinutes, 0.0)
    }

    @Test fun autoOrNumber() {
        val s = Settings.merge(Settings(), JSONObject("""{"maxConcurrentExec":3,"maxConcurrentTurns":5}"""), true)
        assertEquals(3, s.maxConcurrentExec); assertEquals(5, s.maxConcurrentTurns)
        assertEquals(3, s.execLimit(AutoLimits.FALLBACK)); assertEquals(5, s.turnsLimit(AutoLimits.FALLBACK))
        val back = Settings.merge(s, JSONObject("""{"maxConcurrentExec":"auto","maxConcurrentTurns":"auto"}"""), true)
        assertEquals(Settings(), back)
        // The BLU, by the flavor's profile (Claude Code: 2 slots, 8 turns).
        val slots = AutoLimits.execSlots(AutoLimits.FALLBACK, A)
        assertEquals(slots, back.execLimit(AutoLimits.FALLBACK)); assertEquals(AutoLimits.turns(AutoLimits.FALLBACK, "exec", A), back.turnsLimit(AutoLimits.FALLBACK))
        assertEquals(slots, back.copy(concurrencyStrategy = "turns").turnsLimit(AutoLimits.FALLBACK)) // turns run commands: the slots' number
        assertEquals(slots, back.execLimit(null)) // unreadable phone: the BLU's numbers
        for (bad in listOf("\"Auto\"", "\"2\"", "0", "17", "2.5", "true")) {
            assertThrows(bad, IllegalArgumentException::class.java) { Settings.merge(Settings(), JSONObject("""{"maxConcurrentExec":$bad}"""), true) }
        }
    }

    @Test fun fileHoldsOnlyChangedKeys() {
        val f = File(tmp.root, "settings.json")
        val store = SettingsStore(f)
        store.update(JSONObject("""{"maxConcurrentExec":3,"warmMinutes":${Settings().warmMinutes}}"""))
        val o = JSONObject(f.readText())
        assertEquals(setOf("version", "maxConcurrentExec"), o.keys().asSequence().toSet())
        assertEquals(3, o.getInt("version"))
        store.update(JSONObject("""{"maxConcurrentExec":"auto","memoryGuard":false}"""))
        val o2 = JSONObject(f.readText())
        assertEquals(setOf("version", "memoryGuard"), o2.keys().asSequence().toSet())
        assertEquals(false, o2.getBoolean("memoryGuard"))
        assertEquals(Settings(memoryGuard = false), SettingsStore(f).get())
        assertThrows(IllegalArgumentException::class.java) { store.update(JSONObject("""{"version":4}""")) }
    }

    @Test fun storePersistsAndMerges() {
        val f = File(tmp.root, "host/settings.json")
        val store = SettingsStore(f)
        assertEquals(Settings(), store.get())
        store.update(JSONObject("""{"maxConcurrentTurns":1}"""))
        store.update(JSONObject("""{"storageCapMb":100}"""))
        assertEquals(Settings(maxConcurrentTurns = 1, storageCapMb = 100), store.get())
        assertEquals(Settings(maxConcurrentTurns = 1, storageCapMb = 100), SettingsStore(f).get())
        assertThrows(IllegalArgumentException::class.java) { store.update(JSONObject("""{"storageCapMb":0}""")) }
        assertEquals(100L, SettingsStore(f).get().storageCapMb)
    }

    @Test fun corruptFileGivesDefaults() {
        val f = File(tmp.root, "settings.json").apply { writeText("{not json") }
        assertEquals(Settings(), SettingsStore(f).get())
    }

    @Test fun claudeCodeSettings() {
        val d = Settings()
        assertEquals(400_000, d.autoCompactWindow)
        assertTrue(d.subagentCache1h)
        assertEquals(4, d.subagentLimit(AutoLimits.FALLBACK)) // the BLU
        assertEquals(100_000, d.compactWindowFor("haiku"))
        assertEquals(100_000, d.compactWindowFor("claude-haiku-4-5-20251001"))
        assertEquals(400_000, d.compactWindowFor("sonnet"))
        assertEquals(400_000, d.compactWindowFor(null))
        val s = Settings.merge(d, JSONObject("""{"autoCompactWindow":1000000,"subagentCache1h":false,"maxConcurrentSubagents":6}"""), strict = true)
        assertEquals(1_000_000, s.autoCompactWindow)
        // Haiku always compacts at 100k (fixed, not a setting).
        assertEquals(100_000, s.compactWindowFor("haiku"))
        assertEquals(1_000_000, s.compactWindowFor("opus"))
        assertFalse(s.subagentCache1h)
        assertEquals(6, s.subagentLimit(null))
        assertEquals(4, Settings.merge(s, JSONObject("""{"maxConcurrentSubagents":"auto"}"""), strict = true).subagentLimit(null))
        // Only the offered windows (no "off", nothing under Claude Code's 100k minimum); Haiku's isn't a setting any more.
        for (bad in listOf("""{"autoCompactWindow":100000}""", """{"autoCompactWindow":0}""", """{"autoCompactWindow":"400k"}""",
                """{"haikuAutoCompactWindow":200000}""", """{"subagentCache1h":1}""", """{"maxConcurrentSubagents":0}"""))
            assertThrows(IllegalArgumentException::class.java) { Settings.merge(d, JSONObject(bad), strict = true) }
        // The file keeps only what differs from the defaults.
        assertEquals(1_000_000, s.toFileJson().getInt("autoCompactWindow"))
        assertFalse(Settings().toFileJson().has("autoCompactWindow"))
        assertEquals("auto", d.toJson().getString("maxConcurrentSubagents"))
    }
}
