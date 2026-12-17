package dev.clumsydroid.impair

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScenarioTest {
    @After
    fun tearDown() {
        ScenarioRunner.cancel()
        SavedProfiles.set(emptyList())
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
        assertTrue(ControlArgs.status(true, null, Impairer.config).contains("\"of\":3"))

        waitUntil { ScenarioRunner.state.value == null }
        assertEquals(mine, Impairer.effective)
        assertTrue(ControlArgs.status(true, null, Impairer.config).contains("\"scenario\":null"))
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
        assertTrue(ControlArgs.status(true, null, r.config).contains("\"profile\":\"MINE\""))
    }

    @Test
    fun pcapHeaderIsRawIpLittleEndian() {
        val h = Capture.header()
        assertEquals(24, h.size)
        assertEquals(listOf(0xd4, 0xc3, 0xb2, 0xa1), h.take(4).map { it.toInt() and 0xff })
        assertEquals(101, h[20].toInt())
    }

    @Test
    fun captureWritesPacketsToFile() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val f = Capture.start(dir)
        Capture.record(ByteArray(40) { 0x45 })
        Capture.record(ByteArray(60) { 0x45 })
        Thread.sleep(200)
        Capture.stop()
        assertEquals(24L + 16 + 40 + 16 + 60, f.length())
        assertEquals(listOf(f), Capture.list(dir))
        dir.deleteRecursively()
    }
}
