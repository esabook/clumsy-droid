package dev.clumsydroid.impair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlArgsTest {
    private val base = ClumsyConfig()

    private fun ok(vararg kv: Pair<String, String>): ClumsyConfig {
        val r = ControlArgs.apply(base, kv.toMap())
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        return r.config
    }

    @Test
    fun valuesEnableFunctions() {
        val c = ok("lag" to "300", "drop" to "12.5", "throttle" to "100:20:drop",
            "duplicate" to "3:40", "tamper" to "5:nochecksum", "bandwidth" to "64")
        assertEquals(300, c.lagMs)
        assertEquals(12.5, c.dropChance, 0.0)
        assertEquals(100, c.throttleFrameMs); assertEquals(20.0, c.throttleChance, 0.0); assertTrue(c.throttleDrop)
        assertEquals(3, c.dupCount); assertEquals(40.0, c.dupChance, 0.0)
        assertEquals(5.0, c.tamperChance, 0.0); assertFalse(c.tamperChecksum)
        assertEquals(64, c.bandwidthKBps)
        listOf(Fn.LAG, Fn.DROP, Fn.THROTTLE, Fn.DUPLICATE, Fn.TAMPER, Fn.BANDWIDTH).forEach { assertTrue(c.sw(it).enabled) }
        assertFalse(c.sw(Fn.OOD).enabled)
    }

    @Test
    fun directionAndOff() {
        val on = ok("lag" to "100", "lag_dir" to "in")
        assertTrue(on.sw(Fn.LAG).inbound); assertFalse(on.sw(Fn.LAG).outbound)
        val off = ControlArgs.apply(on, mapOf("lag" to "off")).config
        assertFalse(off.sw(Fn.LAG).enabled)
        assertEquals(100, off.lagMs)
        val all = ControlArgs.apply(ok("drop" to "5", "ood" to "5"), mapOf("off" to "all")).config
        assertFalse(all.anyEnabled)
    }

    @Test
    fun badInputChangesNothing() {
        for (args in listOf(
            mapOf("lag" to "abc"), mapOf("lag" to "20000"), mapOf("drop" to "101"),
            mapOf("duplicate" to "1:50"), mapOf("throttle" to "30"), mapOf("lag_dir" to "up"),
            mapOf("speed" to "1"), mapOf("lag" to "100", "drop" to "x"),
        )) {
            val r = ControlArgs.apply(base, args)
            assertTrue("$args should fail", r.errors.isNotEmpty())
            assertEquals(base, r.config)
        }
    }

    @Test
    fun clearStartsFromDefaults() {
        val dirty = ok("lag" to "999", "drop" to "50")
        val c = ControlArgs.apply(dirty, mapOf("clear" to "true", "ood" to "10")).config
        assertEquals(ClumsyConfig().with(Fn.OOD, FnSwitch(enabled = true)), c)
    }
}
