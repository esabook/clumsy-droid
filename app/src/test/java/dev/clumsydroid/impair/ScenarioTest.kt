package dev.clumsydroid.impair

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScenarioTest {
    @After
    fun tearDown() {
        ScenarioRunner.cancel()
        SavedProfiles.set(emptyList())
        SavedScenarios.set(emptyList())
        Impairer.config = ClumsyConfig()
    }

    private fun waitUntil(ms: Long = 3000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("condition not met in $ms ms", cond())
    }

    @Test
    fun builtInScenariosOnlyUseKnownPresets() {
        for (s in Scenarios.all) for (step in s.steps) {
            if (step is Step.Network) assertNotNull("${s.key}: ${step.profile}", NetProfiles.byKey(step.profile))
        }
        assertEquals("4G 20s → Offline 15s → 4G 20s", Scenarios.byKey("ELEVATOR")!!.summary)
    }

    @Test
    fun parsesAdHocSteps() {
        SavedProfiles.put("Office VPN", ClumsyConfig().copy(lagMs = 77))
        val steps = Scenarios.parseSteps("4G:10, cut ,office vpn:2.5,offline:1") { error(it) }!!
        assertEquals(listOf(Step.Network("4g", 10_000), Step.Cut, Step.Network("office vpn", 2_500), Step.Network("offline", 1_000)), steps)
        for (bad in listOf("", "4g", "4g:0", "6g:5", "4g:abc", "cut,9g:1")) {
            var err: String? = null
            assertNull(bad, Scenarios.parseSteps(bad) { err = it })
            assertNotNull(bad, err)
        }
    }

    @Test
    fun runsStepsOverridesThenRestores() {
        val mine = ClumsyConfig().with(Fn.TAMPER, FnSwitch(enabled = true)).copy(filter = "udp")
        Impairer.config = mine
        var cuts = 0
        ScenarioRunner.onCut = { cuts++ }
        ScenarioRunner.start("Test", listOf(Step.Network("offline", 300), Step.Cut, Step.Network("3g", 300)))

        waitUntil { ScenarioRunner.state.value?.index == 0 }
        val first = Impairer.effective
        assertEquals(100.0, first.dropChance, 0.0)
        assertTrue(first.sw(Fn.DROP).enabled)
        assertEquals("udp", first.filter)
        assertEquals(mine, Impairer.config) // the user's own settings are untouched

        waitUntil { ScenarioRunner.state.value?.index == 2 }
        assertEquals(1, cuts)
        assertEquals("3g", NetProfiles.match(Impairer.effective)?.key)
        assertTrue(ControlArgs.status(true, emptyList(), Impairer.config).contains("\"of\":3"))

        waitUntil { ScenarioRunner.state.value == null }
        assertEquals(mine, Impairer.effective)
        assertTrue(ControlArgs.status(true, emptyList(), Impairer.config).contains("\"scenario\":null"))
    }

    @Test
    fun cancelRestoresAtOnce() {
        ScenarioRunner.start("Long", listOf(Step.Network("2g", 60_000)))
        waitUntil { Impairer.override != null }
        ScenarioRunner.cancel()
        assertNull(Impairer.override)
        assertNull(ScenarioRunner.state.value)
        assertEquals(ClumsyConfig(), Impairer.effective)
    }

    @Test
    fun savedProfilesKeepTheFilterAndRoundTrip() {
        val cfg = ClumsyConfig().with(Fn.LAG, FnSwitch(enabled = true)).copy(lagMs = 333, filter = "tcp 443")
        SavedProfiles.put("Mine", cfg)
        val saved = SavedProfiles.byName("mine")!!
        assertEquals("", saved.config.filter)
        val applied = saved.applyTo(ClumsyConfig().copy(filter = "udp"))
        assertEquals(333, applied.lagMs); assertEquals("udp", applied.filter)
        assertEquals("Mine", SavedProfiles.match(applied)?.name)
        SavedProfiles.put("MINE", cfg.copy(lagMs = 1)) // same name, any case: replaced
        assertEquals(1, SavedProfiles.list.value.size)
        val back = SavedProfiles.fromJson(SavedProfiles.toJson())
        assertEquals(SavedProfiles.list.value.map { it.name to it.config }, back.map { it.name to it.config })
        // adb can apply it by name
        val r = ControlArgs.apply(ClumsyConfig(), mapOf("profile" to "mine"))
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertEquals(1, r.config.lagMs)
        assertTrue(ControlArgs.status(true, emptyList(), r.config).contains("\"profile\":\"MINE\""))
    }

    @Test
    fun pcapHeaderIsRawIpLittleEndian() {
        val h = Capture.header()
        assertEquals(24, h.size)
        assertEquals(listOf(0xd4, 0xc3, 0xb2, 0xa1), h.take(4).map { it.toInt() and 0xff })
        assertEquals(101, h[20].toInt())
    }

    @Test
    fun captureNamesTheFileAndHandsItToTheRecorder() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val calls = mutableListOf<String>()
        Capture.recorder = object : Capture.Recorder {
            override fun startRecording(file: java.io.File) { calls += "start ${file.length()}" }
            override fun stopRecording() { calls += "stop" }
        }
        try {
            val f = Capture.start(dir)
            assertEquals(Capture.header().toList(), f.readBytes().toList())
            Capture.progress(f, 2, 24L + 16 + 40 + 16 + 60)
            assertEquals(2L, Capture.state.value!!.packets)
            val done = Capture.finished.value
            Capture.stop()
            assertEquals(null, Capture.state.value)
            assertEquals(done + 1, Capture.finished.value)
            assertEquals(listOf("start 24", "stop"), calls)
            assertEquals(listOf(f), Capture.list(dir))
            // the engine ending a recording on its own (full) ends it here too
            val g = Capture.start(dir)
            Capture.ended(g)
            assertEquals(null, Capture.state.value)
        } finally {
            Capture.recorder = null
            dir.deleteRecursively()
        }
    }

    @Test
    fun savedScenariosParseFindAndRoundTrip() {
        SavedProfiles.put("Kantor", ClumsyConfig().copy(lagMs = 40))
        assertNull(SavedScenarios.putText(" Commute = 4G:10, cut, kantor:2.5 , offline:1 "))
        val sc = Scenarios.find("commute")!!
        assertEquals("Commute", sc.name)
        assertEquals(listOf(Step.Network("4g", 10_000), Step.Cut, Step.Network("kantor", 2_500), Step.Network("offline", 1_000)), sc.steps)
        assertEquals("4g:10,cut,kantor:2.5,offline:1", SavedScenarios.byName("COMMUTE")!!.steps)
        assertEquals("Elevator ride", Scenarios.find("elevator")!!.name) // built-ins first

        assertNull(SavedScenarios.putText("commute = 3g:5")) // same name: replaced
        assertEquals(1, SavedScenarios.list.value.size)
        for (bad in listOf("no equals sign", "= 4g:5", "elevator = 4g:5", "a,b = 4g:5", "x = 9g:5", "x = 4g:0", "x = "))
            assertNotNull(bad, SavedScenarios.putText(bad))

        val back = SavedScenarios.fromJson(SavedScenarios.toJson())
        assertEquals(SavedScenarios.list.value.map { it.name to it.steps }, back.map { it.name to it.steps })

        // a step whose saved profile was deleted: the scenario can no longer run
        SavedScenarios.put("Lost", "ghost:5")
        assertNull(Scenarios.find("lost"))
    }

    @Test
    fun ipv4OnlyIsKeptByPresetsAndSetOverAdb() {
        val r = ControlArgs.apply(ClumsyConfig(), mapOf("ipv6" to "off", "profile" to "3g"))
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertTrue(r.config.ipv4Only)
        assertEquals("3g", NetProfiles.match(r.config)?.key) // presets ignore it, like the filter
        assertTrue(ClumsyConfig.fromJson(r.config.toJson()).ipv4Only)
        assertFalse(ClumsyConfig.fromJson("""{"lagMs":5}""").ipv4Only)
        assertFalse(ControlArgs.apply(r.config, mapOf("ipv6" to "on")).config.ipv4Only)
        assertEquals(1, ControlArgs.apply(r.config, mapOf("ipv6" to "maybe")).errors.size)
    }

    @Test
    fun restartingKeepsTheNewScenarioAndShowsItAtOnce() {
        ScenarioRunner.start("First", listOf(Step.Network("2g", 60_000)))
        assertEquals("First", ScenarioRunner.state.value?.name) // set before start returns
        assertEquals("2g", NetProfiles.match(Impairer.effective)?.key)
        ScenarioRunner.start("Second", listOf(Step.Network("3g", 60_000)))
        assertEquals("Second", ScenarioRunner.state.value?.name)
        Thread.sleep(300) // the first run's cleanup has had time to run
        assertEquals("Second", ScenarioRunner.state.value?.name)
        assertEquals("3g", NetProfiles.match(Impairer.effective)?.key)
        ScenarioRunner.cancel()
        assertNull(Impairer.override)
    }
}
