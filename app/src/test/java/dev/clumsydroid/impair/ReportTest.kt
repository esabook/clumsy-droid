package dev.clumsydroid.impair

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReportTest {
    private val meta = Report.Meta(1_766_000_000_000, listOf("Chrome" to "com.android.chrome"), "Pixel 9", "16", "0.4.0")
    private var phase = Report.Phase("4G / LTE", "Lag 30±7ms")

    private fun start() {
        Report.phaseNow = { phase }
        Report.start(meta, sampleThread = false)
    }

    @After
    fun tearDown() {
        Report.stop()
        Report.phaseNow = Report::currentPhase
    }

    @Test
    fun nothingRecordedWithoutSession() {
        Report.offered(Direction.INBOUND, 100)
        assertNull(Report.stop())
    }

    @Test
    fun sessionWithoutTrafficGivesNoReport() {
        start()
        Report.tick()
        assertNull(Report.stop())
    }

    @Test
    fun countsPerSecondAndPhase() {
        start()
        repeat(10) { Report.offered(Direction.OUTBOUND, 100); Report.sent(Direction.OUTBOUND, 100, 40) }
        Report.offered(Direction.OUTBOUND, 100); Report.dropped(Direction.OUTBOUND)
        Report.offered(Direction.INBOUND, 1500); Report.sent(Direction.INBOUND, 1500, 300)
        Report.tick()
        phase = Report.Phase("Paused", "Traffic passed untouched")
        Report.offered(Direction.INBOUND, 500); Report.sent(Direction.INBOUND, 500, 0)
        val d = Report.stop()!!

        assertEquals(2, d.samples.size)
        assertEquals(listOf("4G / LTE", "Paused"), d.phases.map { it.label })
        val s = d.samples[0]
        assertEquals(11, s.get(Direction.OUTBOUND, Report.OFFERED))
        assertEquals(10, s.get(Direction.OUTBOUND, Report.SENT))
        assertEquals(1, s.get(Direction.OUTBOUND, Report.DROPPED))
        assertEquals(400, s.get(Direction.OUTBOUND, Report.DELAY_SUM))
        assertEquals(300, s.get(Direction.INBOUND, Report.DELAY_MAX))
        assertEquals(1, d.samples[1].phase)

        val t = ReportHtml.totals(d.samples)
        assertEquals(100.0 / 11, t.lossPct(Direction.OUTBOUND)!!, 1e-9)
        assertEquals(150.0, t.delayAvg(Direction.INBOUND)!!, 1e-9)
        assertEquals(2, ReportHtml.runs(d.samples).size)
    }

    @Test
    fun longSessionsFoldIntoLongerSamples() {
        start()
        repeat(7200 + 10) {
            Report.offered(Direction.INBOUND, 10); Report.sent(Direction.INBOUND, 10, it.toLong() % 50)
            Report.tick()
        }
        val d = Report.stop()!!
        assertEquals(2, d.stepSec)
        assertTrue(d.samples.size in 3600..3606)
        assertEquals(7210L, ReportHtml.totals(d.samples).get(Direction.INBOUND, Report.OFFERED))
        assertEquals(49L, ReportHtml.totals(d.samples).get(Direction.INBOUND, Report.DELAY_MAX))
    }

    @Test
    fun histogramPercentileIsWithinItsBucket() {
        val h = LongArray(Report.HIST)
        for (ms in listOf(10L, 10, 10, 10, 10, 10, 10, 10, 10, 400)) h[Report.bucketOf(ms)]++
        val p50 = ReportHtml.percentile(h, 0.5)!!
        val p99 = ReportHtml.percentile(h, 0.99)!!
        assertTrue("p50 $p50", p50 in 8..12)
        assertTrue("p99 $p99", p99 in 340..460)
        assertNull(ReportHtml.percentile(LongArray(Report.HIST), 0.5))
        for (ms in listOf(0L, 1, 5, 99, 1000, 30000)) {
            val b = Report.bucketOf(ms)
            assertTrue("$ms in bucket $b", ms >= Report.bucketFloor(b) && (b == Report.HIST - 1 || ms < Report.bucketFloor(b + 1)))
        }
    }

    @Test
    fun htmlEscapesTextAndCarriesValidData() {
        phase = Report.Phase("Custom", "filter: host <evil>&\"x\"")
        start()
        Report.offered(Direction.INBOUND, 100); Report.sent(Direction.INBOUND, 100, 12)
        Report.mark("Cut all connections")
        Report.tick()
        val html = ReportHtml.render(Report.stop()!!)
        assertFalse(html.contains("<evil>"))
        assertTrue(html.contains("host &lt;evil&gt;&amp;&quot;x&quot;"))
        assertTrue(html.contains("Chrome (com.android.chrome)"))
        val json = html.substringAfter("id=\"report-data\">").substringBefore("</script>")
        val o = JSONObject(json)
        assertEquals(1, o.getInt("n"))
        assertEquals(12.0, o.getJSONObject("s").getJSONArray("dIn").getDouble(0), 1e-9)
        assertTrue(o.getJSONObject("s").getJSONArray("dOut").isNull(0))
        assertEquals("Cut all connections", o.getJSONArray("markers").getJSONArray(0).getString(1))
        assertFalse("no external resources", Regex("(src|href)=\"https?:").containsMatchIn(html))
    }

    @Test
    fun clockAndDuration() {
        assertEquals("0:05", ReportHtml.clock(5))
        assertEquals("1:02:03", ReportHtml.clock(3723))
        assertEquals("4 min 05 s", ReportHtml.duration(245))
        assertEquals("clumsy-report-", ReportHtml.fileName(0).take(14))
    }

    /** Writes a realistic report (an elevator ride over 4G) for a look in a browser; set REPORT_SAMPLE=path. */
    @Test
    fun sampleReport() {
        val out = System.getenv("REPORT_SAMPLE") ?: return
        val rnd = java.util.Random(7)
        start()
        val plan = listOf(
            Triple(Report.Phase("Custom", "Lag 250ms · Drop 2.5% in · filter: tcp 443"), 30, Triple(250, 2.5, 900)),
            Triple(Report.Phase("Elevator ride: 4G 20s", "4G / LTE · Lag 30±7ms · Drop 0.1% · BW 1464KB/s"), 20, Triple(30, 0.1, 1400)),
            Triple(Report.Phase("Elevator ride: Offline 15s", "Offline · Drop 100%"), 15, Triple(0, 100.0, 0)),
            Triple(Report.Phase("Elevator ride: 4G 20s", "4G / LTE · Lag 30±7ms · Drop 0.1% · BW 1464KB/s"), 20, Triple(30, 0.1, 1400)),
            Triple(Report.Phase("Paused", "Traffic passed untouched"), 10, Triple(0, 0.0, 1600)),
        )
        for ((p, secs, v) in plan) {
            phase = p
            repeat(secs) { sec ->
                val (lag, loss, kb) = v
                val pk = if (kb == 0) 40 else 60 + rnd.nextInt(80)
                repeat(pk) {
                    for (dir in Direction.entries) {
                        val size = if (dir == Direction.INBOUND) kb * 1024 / pk / 2 + 200 else 120
                        Report.offered(dir, size)
                        if (rnd.nextDouble() * 100 < loss) {
                            if (dir == Direction.OUTBOUND || loss >= 100) Report.dropped(dir)
                            else Report.sent(dir, size, lag + 200L)
                        } else Report.sent(dir, size, (lag + rnd.nextGaussian() * lag * 0.15).toLong().coerceAtLeast(0))
                    }
                }
                if (p.label.contains("Offline") && sec == 0) Report.mark("Cut all connections", 50_000)
                Report.tick()
            }
        }
        File(out).writeText(ReportHtml.render(Report.stop()!!))
        assertNotNull(out)
    }
}
