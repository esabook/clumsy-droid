package dev.clumsydroid.usage

import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Fn
import dev.clumsydroid.impair.FnSwitch
import dev.clumsydroid.impair.NetProfiles
import dev.clumsydroid.impair.SavedScenarios
import dev.clumsydroid.impair.Scenarios
import dev.clumsydroid.impair.Step
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class UsageTest {
    private val meta = Usage.Meta("0.5.0", 6, 34, "Maker Phone")

    @After
    fun tearDown() {
        Usage.setConsent(null)
        Usage.configure("", "")
        SavedScenarios.set(emptyList())
    }

    private fun on() {
        Usage.configure("https://usage.example.com/", "t")
        Usage.setConsent(true)
    }

    /** An IPv4 packet of [proto] with the given ports. */
    private fun packet(proto: Int, src: Int, dst: Int, size: Int = 60) = ByteArray(size).also {
        it[0] = 0x45; it[9] = proto.toByte()
        it[20] = (src shr 8).toByte(); it[21] = src.toByte(); it[22] = (dst shr 8).toByte(); it[23] = dst.toByte()
    }

    @Test
    fun kindsFollowProtocolAndRemotePort() {
        assertEquals(Usage.Kind.WEB, Usage.kindOf(6, 443))
        assertEquals(Usage.Kind.QUIC, Usage.kindOf(17, 443))
        assertEquals(Usage.Kind.DNS, Usage.kindOf(17, 53))
        assertEquals(Usage.Kind.DNS, Usage.kindOf(6, 853))
        assertEquals(Usage.Kind.EMAIL, Usage.kindOf(6, 993))
        assertEquals(Usage.Kind.UDP, Usage.kindOf(17, 27015))
        assertEquals(Usage.Kind.TCP, Usage.kindOf(6, 5222))
        assertEquals(Usage.Kind.ICMP, Usage.kindOf(1, 0))
    }

    @Test
    fun nothingWithoutServerOrConsent() {
        Usage.setConsent(true)
        Usage.start(listOf("com.a"))
        assertFalse(Usage.recording) // no server in this build
        assertNull(Usage.stop(meta))
        Usage.configure("https://usage.example.com", "t")
        Usage.setConsent(false)
        Usage.start(listOf("com.a"))
        Usage.packet(packet(6, 50000, 443), Direction.OUTBOUND)
        assertNull(Usage.stop(meta))
        assertEquals("", Usage.installId)
    }

    @Test
    fun summaryCarriesTargetsTrafficAndFeatures() {
        on()
        val id = Usage.installId
        assertEquals(36, id.length)
        Usage.event("report_open") // before the session: carried into it
        Usage.start(listOf("com.shop", "com.mail"), nowMs = 1_000)
        Usage.packet(packet(6, 50000, 443, size = 100), Direction.OUTBOUND)   // web out
        Usage.packet(packet(6, 443, 50000, size = 1500), Direction.INBOUND)   // web in: the source port counts
        Usage.packet(packet(17, 40000, 443), Direction.OUTBOUND)              // QUIC
        Usage.packet(packet(6, 40000, 587), Direction.OUTBOUND)               // email
        // the engine's counts, per kind in Kind order: one more web packet, two pings
        Usage.traffic(longArrayOf(1, 40, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 168))
        Usage.config(NetProfiles.byKey("3g")!!.apply(ClumsyConfig()).copy(filter = "tcp"))
        Usage.config(ClumsyConfig().with(Fn.TAMPER, FnSwitch(enabled = true)))
        SavedScenarios.put("My secret project", "4g:10")
        Usage.scenario("My secret project", listOf(Step.Network("4g", 10_000)), 3, fixedSeed = true, again = false)
        val elevator = Scenarios.byKey("elevator")!!
        Usage.scenario(elevator.name, elevator.steps, 1, fixedSeed = false, again = true)
        Usage.scenario("Steps", listOf(Step.Cut), 1, fixedSeed = false, again = false)
        Usage.event("pause"); Usage.event("pause"); Usage.adb("set")
        val s = Usage.stop(meta, nowMs = 61_000)!!

        assertEquals(id, s.getString("install"))
        assertEquals(60, s.getLong("duration_s"))
        assertFalse(s.getBoolean("all_apps"))
        assertEquals("com.shop", s.getJSONArray("targets").getString(0))
        val t = s.getJSONObject("traffic")
        assertEquals(3, t.getJSONObject("web").getLong("packets"))
        assertEquals(1640, t.getJSONObject("web").getLong("bytes"))
        assertEquals(2, t.getJSONObject("icmp").getLong("packets"))
        assertEquals(168, t.getJSONObject("icmp").getLong("bytes"))
        assertEquals(1, t.getJSONObject("quic").getLong("packets"))
        assertEquals(1, t.getJSONObject("email").getLong("packets"))
        assertFalse(t.has("dns"))
        val fns = s.getJSONArray("functions").toString()
        assertTrue(fns, fns.contains("tamper") && fns.contains("lag") && fns.contains("drop"))
        assertEquals("[\"3g\"]", s.getJSONArray("presets").toString())
        assertTrue(s.getBoolean("filter"))
        val sc = s.getJSONArray("scenarios")
        assertEquals("saved", sc.getJSONObject(0).getString("name")) // the user's own name is never sent
        assertEquals(3, sc.getJSONObject(0).getInt("loops"))
        assertTrue(sc.getJSONObject(0).getBoolean("fixed_seed"))
        assertEquals("elevator", sc.getJSONObject(1).getString("name"))
        assertTrue(sc.getJSONObject(1).getBoolean("again"))
        assertEquals("steps", sc.getJSONObject(2).getString("name"))
        assertEquals(1, sc.getJSONObject(2).getInt("cuts"))
        assertEquals(2, s.getJSONObject("events").getInt("pause"))
        assertEquals(1, s.getJSONObject("events").getInt("report_open"))
        assertEquals(1, s.getJSONObject("adb").getInt("set"))
        assertFalse(s.toString(), s.toString().contains("secret"))
        assertNull(Usage.stop(meta)) // one summary per session
    }

    @Test
    fun queueKeepsTheNewestAndSendsOldestFirst() {
        on()
        val dir = Files.createTempDirectory("usage").toFile()
        for (i in 1..(Usage.KEEP + 5)) Usage.enqueue(dir, org.json.JSONObject().put("n", i), nowMs = 1_000L + i)
        assertEquals(Usage.KEEP, Usage.pending(dir).size)
        val sent = mutableListOf<Int>()
        var fail = 3
        Usage.flush(dir) { to, body ->
            assertEquals("https://usage.example.com/session", to)
            if (--fail == 0) false else { sent += org.json.JSONObject(body).getInt("n"); true }
        }
        assertEquals(listOf(6, 7), sent) // the oldest kept first; stops at the failure
        assertEquals(Usage.KEEP - 2, Usage.pending(dir).size)
        Usage.setConsent(false)
        Usage.flush(dir) { _, _ -> error("must not send without consent") }
        Usage.clear(dir)
        assertEquals(0, Usage.pending(dir).size)
        dir.deleteRecursively()
    }
}
