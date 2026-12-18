package dev.clumsydroid.impair

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Loops, pause, next, seeds and custom step values. */
class ScenarioRunTest {
    @After
    fun tearDown() {
        ScenarioRunner.cancel()
        Impairer.paused = false
        Impairer.config = ClumsyConfig()
        Impairer.setFixedSeed(0)
        SavedScenarios.set(emptyList())
    }

    private fun waitUntil(ms: Long = 3000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("condition not met in $ms ms", cond())
    }

    @Test
    fun loopsRepeatEveryStepAndCountDown() {
        val seen = CopyOnWriteArrayList<String>()
        ScenarioRunner.start("Loop", listOf(Step.Network("2g", 150), Step.Network("3g", 150)), loops = 3)
        val first = ScenarioRunner.state.value!!
        assertEquals(3, first.loops)
        assertEquals("3G 0.1s".substringBefore(' '), first.next!!.substringBefore(' '))
        assertTrue("total ${first.totalLeft()}", first.totalLeft() in 700..900)
        val end = System.currentTimeMillis() + 3000
        while (ScenarioRunner.state.value != null && System.currentTimeMillis() < end) {
            ScenarioRunner.state.value?.let { s -> "${s.loop}:${s.index}".let { if (seen.lastOrNull() != it) seen += it } }
            Thread.sleep(5)
        }
        assertEquals(listOf("0:0", "0:1", "1:0", "1:1", "2:0", "2:1"), seen)
        assertNull(Impairer.override)
    }

    @Test
    fun pauseFreezesTheCountdown() {
        ScenarioRunner.start("Hold", listOf(Step.Network("2g", 400), Step.Network("3g", 60_000)))
        Thread.sleep(100)
        Impairer.paused = true
        waitUntil { ScenarioRunner.state.value?.paused == true }
        val left = ScenarioRunner.state.value!!.stepLeft()
        Thread.sleep(600) // longer than the step: it would have ended without the pause
        assertEquals(0, ScenarioRunner.state.value!!.index)
        assertEquals(left, ScenarioRunner.state.value!!.stepLeft())
        Impairer.paused = false
        waitUntil { ScenarioRunner.state.value?.paused == false }
        waitUntil(1500) { ScenarioRunner.state.value?.index == 1 }
    }

    @Test
    fun nextCutsTheStepShort() {
        ScenarioRunner.start("Skip", listOf(Step.Network("2g", 60_000), Step.Network("3g", 60_000)))
        assertTrue(ScenarioRunner.next())
        waitUntil { ScenarioRunner.state.value?.index == 1 }
        assertEquals("3g", NetProfiles.match(Impairer.effective)?.key)
        assertTrue(ScenarioRunner.next())
        waitUntil { ScenarioRunner.state.value == null }
        assertFalse(ScenarioRunner.next())
    }

    @Test
    fun againRepeatsWithTheSameSeed() {
        ScenarioRunner.start("Once", listOf(Step.Network("2g", 60_000)), loops = 2)
        val seed = ScenarioRunner.state.value!!.seed
        assertTrue(seed in 1_000_000..9_999_999)
        assertEquals(seed, Impairer.seed)
        ScenarioRunner.cancel()
        Impairer.reseed(1)
        assertTrue(ScenarioRunner.again())
        assertEquals(seed, ScenarioRunner.state.value!!.seed)
        assertEquals(seed, Impairer.seed)
        assertEquals(2, ScenarioRunner.state.value!!.loops)

        Impairer.setFixedSeed(4242)
        ScenarioRunner.start("Fixed", listOf(Step.Network("2g", 60_000)))
        assertEquals(4242, ScenarioRunner.state.value!!.seed)
    }

    @Test
    fun customValuesParseApplyAndRoundTrip() {
        val steps = Scenarios.parseSteps("rtt=200/jitter=40/loss=1.5/down=750/up=250:10, 4g:5") { error(it) }!!
        val v = steps[0] as Step.Values
        assertEquals("rtt=200/jitter=40/loss=1.5/down=750/up=250:10", v.text())
        assertEquals(steps, Scenarios.parseSteps(steps.joinToString(",") { it.text() }) { error(it) })
        val c = Scenarios.configFor(v, ClumsyConfig().copy(filter = "tcp 443"))
        assertEquals(100, c.lagMs)
        assertEquals(20, c.lagJitterMs)
        assertEquals(1.5, c.dropChance, 0.0)
        assertTrue(c.sw(Fn.BANDWIDTH).enabled)
        assertEquals("tcp 443", c.filter)
        assertTrue(v.label().startsWith("RTT 200 ±40 ms"))
        for (bad in listOf("rtt=-1:5", "loss=101:5", "speed=3:5", "rtt=abc:5")) {
            var err: String? = null
            assertNull(bad, Scenarios.parseSteps(bad) { err = it })
            assertNotNull(bad, err)
        }
    }

    @Test
    fun savedScenariosKeepLoops() {
        assertNull(SavedScenarios.putSteps("Commute", listOf(Step.Network("4g", 10_000), Step.Cut), 3))
        val sc = Scenarios.find("commute")!!
        assertEquals(3, sc.loops)
        assertEquals(30_000, sc.totalMs)
        val back = SavedScenarios.fromJson(SavedScenarios.toJson())
        assertEquals(3, back.single().loops)
        assertNotNull(SavedScenarios.putSteps("Bad", listOf(Step.Cut), 100))
        assertEquals("1 min 50 s", durationText(110_000))
        assertEquals("2 min", durationText(120_000))
    }

    @Test
    fun statusShowsLoopNextAndSeed() {
        ScenarioRunner.start("Ride", listOf(Step.Network("4g", 60_000), Step.Network("offline", 15_000)), loops = 2, seed = 777)
        val s = JSONObject(ControlArgs.status(true, emptyList(), Impairer.config)).getJSONObject("scenario")
        assertEquals(1, s.getInt("loop"))
        assertEquals(2, s.getInt("loops"))
        assertEquals("Offline 15s", s.getString("next"))
        assertEquals(777, s.getLong("seed"))
        assertTrue(s.getLong("total_remaining_s") in 145..150)
    }

    @Test
    fun theSameSeedDropsTheSamePackets() {
        fun run(seed: Long): List<Int> {
            Impairer.config = ClumsyConfig().with(Fn.DROP, FnSwitch(enabled = true)).copy(dropChance = 50.0)
            Impairer.reseed(seed)
            val got = CopyOnWriteArrayList<Int>()
            val p = Pipeline(Direction.OUTBOUND, "seed") { got += it[40].toInt() }
            p.start()
            (1..60).forEach { p.submit(PipelineTest.tcp(it)) }
            val end = System.currentTimeMillis() + 2000
            var last = -1
            while (System.currentTimeMillis() < end) { Thread.sleep(50); if (got.size == last) break; last = got.size }
            p.stop()
            return got.toList()
        }
        val a = run(1234)
        assertTrue("some dropped, some passed: ${a.size}", a.size in 10..50)
        assertEquals(a, run(1234))
        assertNotEquals(a, run(98765))
    }
}
