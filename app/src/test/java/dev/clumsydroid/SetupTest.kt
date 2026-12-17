package dev.clumsydroid

import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Fn
import dev.clumsydroid.impair.FnSwitch
import dev.clumsydroid.impair.Impairer
import dev.clumsydroid.impair.SavedProfiles
import dev.clumsydroid.impair.SavedScenarios
import org.junit.Assert.assertFalse
import dev.clumsydroid.impair.ControlArgs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupTest {
    @After
    fun tearDown() {
        SavedProfiles.set(emptyList())
        SavedScenarios.set(emptyList())
        Impairer.config = ClumsyConfig()
    }

    @Test
    fun exportThenParseRoundTrips() {
        Impairer.config = ClumsyConfig().with(Fn.LAG, FnSwitch(enabled = true)).copy(lagMs = 321, filter = "udp")
        SavedProfiles.put("Office", ClumsyConfig().copy(lagMs = 9))
        val (setup, err) = Settings.parseSetup(Settings.exportSetup())
        assertNull(err)
        assertEquals(Impairer.config, setup!!.config)
        assertTrue(setup.hasTarget); assertEquals(emptyList<String>(), setup.targets) // "all"
        assertEquals(listOf("Office"), setup.profiles.map { it.name })
        assertEquals(9, setup.profiles[0].config.lagMs)
        assertTrue(setup.scenarios.isEmpty())

        SavedScenarios.put("Commute", "office:10,cut")
        val (again, _) = Settings.parseSetup(Settings.exportSetup())
        assertEquals(listOf("Commute" to "office:10,cut"), again!!.scenarios.map { it.name to it.steps })
    }

    @Test
    fun rejectsOtherFiles() {
        for (bad in listOf("", "{}", "[]", "not json", """{"app":"other"}""")) {
            val (setup, err) = Settings.parseSetup(bad)
            assertNull(bad, setup); assertNotNull(bad, err)
        }
    }

    @Test
    fun importMergesProfilesByName() {
        val a = SavedProfiles.Saved("Home", ClumsyConfig().copy(lagMs = 1))
        val b = SavedProfiles.Saved("Office", ClumsyConfig().copy(lagMs = 2))
        val merged = Settings.mergeProfiles(listOf(a, b), listOf(SavedProfiles.Saved("office", ClumsyConfig().copy(lagMs = 3)),
            SavedProfiles.Saved("Lab", ClumsyConfig())))
        assertEquals(listOf("Home", "office", "Lab"), merged.map { it.name })
        assertEquals(3, merged[1].config.lagMs)
        val (s, _) = Settings.parseSetup("""{"app":"clumsy","target":"com.example","profiles":[{"name":"3g","config":{}},{"name":" X ","config":{"lagMs":5}}]}""")
        assertEquals(listOf("com.example"), s!!.targets) // a file from before 0.3: one "target"
        assertNull(s.config)
        assertEquals(listOf("X"), s.profiles.map { it.name }) // preset keys are not allowed as names
    }

    @Test
    fun severalTargetsRoundTripAndAreCapped() {
        assertEquals(listOf("a.b", "c.d"), Settings.parseTargets(" a.b, c.d ,a.b,, all"))
        assertEquals(emptyList<String>(), Settings.parseTargets("all"))
        val (s, _) = Settings.parseSetup("""{"app":"clumsy","targets":["p1","p2","p3","p4","p5","p6"]}""")
        assertEquals(listOf("p1", "p2", "p3", "p4", "p5"), s!!.targets)
        assertTrue(s.hasTarget)
        val (none, _) = Settings.parseSetup("""{"app":"clumsy"}""")
        assertFalse(none!!.hasTarget)
        val status = ControlArgs.status(false, listOf("p1", "p2"), ClumsyConfig())
        assertTrue(status, status.contains("\"target\":\"p1,p2\"") && status.contains("\"targets\":[\"p1\",\"p2\"]"))
    }
}
