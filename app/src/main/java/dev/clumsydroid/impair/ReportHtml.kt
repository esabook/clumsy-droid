package dev.clumsydroid.impair

import dev.clumsydroid.impair.Report.DELAY_MAX
import dev.clumsydroid.impair.Report.DELAY_N
import dev.clumsydroid.impair.Report.DELAY_SUM
import dev.clumsydroid.impair.Report.DROPPED
import dev.clumsydroid.impair.Report.OFFERED
import dev.clumsydroid.impair.Report.OFFERED_BYTES
import dev.clumsydroid.impair.Report.SENT
import dev.clumsydroid.impair.Report.SENT_BYTES
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders a [Report.Data] as one self-contained HTML page: no network, no external file. The
 * tables are plain HTML; the charts are drawn by a small script from the same numbers, so they
 * fit any screen and show values on hover or touch.
 */
object ReportHtml {
    private val DIRS = listOf(Direction.INBOUND, Direction.OUTBOUND)
    /** Rows of the per-sample table at most; longer sessions are grouped. */
    private const val MAX_ROWS = 1800

    /** Counters summed over samples [from] until [to], plus the function hits. */
    class Totals(val c: LongArray, val hits: LongArray) {
        fun get(dir: Direction, key: Int) = c[dir.ordinal * Report.N + key]
        fun lossPct(dir: Direction): Double? = get(dir, OFFERED).takeIf { it > 0 }?.let { get(dir, DROPPED) * 100.0 / it }
        fun delayAvg(dir: Direction): Double? = get(dir, DELAY_N).takeIf { it > 0 }?.let { get(dir, DELAY_SUM).toDouble() / it }
    }

    /** A stretch of consecutive samples with the same phase. */
    class Run(val phase: Int, val from: Int, val to: Int)

    fun totals(samples: List<Report.Sample>, from: Int = 0, to: Int = samples.size): Totals {
        val c = LongArray(2 * Report.N)
        val hits = LongArray(Fn.entries.size)
        for (i in from until to) {
            val s = samples[i]
            for (k in c.indices) c[k] = if (k % Report.N == DELAY_MAX) maxOf(c[k], s.c[k]) else c[k] + s.c[k]
            for (k in hits.indices) hits[k] += s.hits[k]
        }
        return Totals(c, hits)
    }

    fun runs(samples: List<Report.Sample>): List<Run> {
        val out = ArrayList<Run>()
        var start = 0
        for (i in 1..samples.size) {
            if (i == samples.size || samples[i].phase != samples[start].phase) {
                out += Run(samples[start].phase, start, i)
                start = i
            }
        }
        return out
    }

    /** Delay (ms) under which [q] of the packets fall, from the log histogram: the bucket's middle. */
    fun percentile(hist: LongArray, q: Double): Long? {
        val total = hist.sum()
        if (total == 0L) return null
        val want = Math.ceil(total * q).toLong().coerceAtLeast(1)
        var seen = 0L
        for (b in hist.indices) {
            seen += hist[b]
            if (seen >= want) {
                val lo = Report.bucketFloor(b)
                val hi = Report.bucketFloor(b + 1)
                return if (lo == 0L) hi / 2 else Math.round(Math.sqrt(lo.toDouble() * hi))
            }
        }
        return null
    }

    fun fileName(startedAt: Long): String =
        "clumsy-report-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startedAt)) + ".html"

    fun render(d: Report.Data): String {
        val m = d.meta
        val step = d.stepSec
        val n = d.samples.size
        // From the samples, not the wall clock, which can jump (time zone, network time).
        val durSec = maxOf(1L, n.toLong() * step)
        val all = totals(d.samples)
        val runs = runs(d.samples)
        val title = "Clumsy report · " + SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).format(Date(m.startedAt))
        val targets = if (m.targets.isEmpty()) "All apps" else m.targets.joinToString(", ") { (label, pkg) ->
            if (label == pkg) pkg else "$label ($pkg)"
        }

        return buildString {
            append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
            append("<meta name=\"generator\" content=\"Clumsy ${esc(m.appVersion)}\">")
            append("<title>${esc(title)}</title><style>$CSS</style></head><body><main class=\"viz-root\">")

            append("<header><h1>Clumsy network report</h1>")
            append("<p class=\"sub\">${esc(SimpleDateFormat("EEEE d MMMM yyyy, HH:mm:ss", Locale.US).format(Date(m.startedAt)))}")
            append(" · ${esc(duration(durSec))}</p></header>")

            append("<dl class=\"meta\">")
            meta("Target", targets)
            meta("Device", "${m.device} · Android ${m.android}")
            meta("Clumsy", m.appVersion)
            if (m.seed > 0) meta("Seed", m.seed.toString())
            meta("Phases", runs.size.toString() + if (d.markers.isEmpty()) "" else " · ${d.markers.size} event" + (if (d.markers.size > 1) "s" else ""))
            append("</dl>")

            // Summary per direction.
            append("<section><h2>Summary</h2><div class=\"scroll\"><table class=\"sum\"><thead><tr><th></th>")
            append("<th>Incoming</th><th>Outgoing</th></tr></thead><tbody>")
            sumRow("Packets", "Packets the target apps sent (outgoing) or were sent (incoming), counted as they entered Clumsy") { dir ->
                num(all.get(dir, OFFERED))
            }
            sumRow("Data delivered", null) { dir -> bytes(all.get(dir, SENT_BYTES)) }
            sumRow("Average throughput", null) { dir -> kbps(all.get(dir, SENT_BYTES).toDouble() / durSec / 1024) + " KB/s" }
            sumRow("Packets lost", "Discarded by drop, throttle (drop throttled) or tamper. Incoming TCP is never lost: it arrives late instead (see Delay)") { dir ->
                val lost = all.get(dir, DROPPED)
                num(lost) + (all.lossPct(dir)?.let { " <span class=\"muted\">(${pct(it)})</span>" } ?: "")
            }
            sumRow("Delay added, average", "Time a packet spent inside Clumsy") { dir -> ms(all.delayAvg(dir)) }
            sumRow("Delay added, median", "Within about 20%") { dir -> approxMs(percentile(d.hist[dir.ordinal], 0.5)) }
            sumRow("Delay added, 95th percentile", "Within about 20%") { dir -> approxMs(percentile(d.hist[dir.ordinal], 0.95)) }
            sumRow("Delay added, maximum", null) { dir -> ms(all.get(dir, DELAY_MAX).takeIf { all.get(dir, DELAY_N) > 0 }?.toDouble()) }
            append("</tbody></table></div></section>")

            // Charts, drawn by the script from #report-data.
            append("<section><h2>Over time</h2>")
            append("<p class=\"legend\"><span class=\"key s1\"></span>Incoming<span class=\"key s2\"></span>Outgoing")
            append("<span class=\"note\">Bands on top: the phase in force. Dashed lines: events.</span></p>")
            chart("Delay added (ms, average per ${secs(step)})", "dIn,dOut", 0)
            chart("Throughput delivered (KB/s)", "tIn,tOut", 1)
            chart("Packets lost (%)", "lIn,lOut", 1)
            append("<noscript><p class=\"muted\">The charts need JavaScript; the same numbers are in the tables.</p></noscript>")
            append("</section>")

            // Phases.
            append("<section><h2>Phases</h2><div class=\"scroll\"><table class=\"phases\"><thead><tr>")
            append("<th>Time</th><th>Phase</th><th class=\"r\">Delay in / out</th><th class=\"r\">Lost in / out</th>")
            append("<th class=\"r\">KB/s in / out</th></tr></thead><tbody>")
            for (r in runs) {
                val t = totals(d.samples, r.from, r.to)
                val p = d.phases[r.phase]
                val secs = (r.to - r.from).toLong() * step
                append("<tr><td class=\"nowrap\">${clock(r.from.toLong() * step)}–${clock(r.to.toLong() * step)}")
                append("<br><span class=\"muted\">${esc(duration(secs))}</span></td>")
                append("<td><b>${esc(p.label)}</b><br><span class=\"muted\">${esc(p.detail)}</span></td>")
                append("<td class=\"r nowrap\">${ms(t.delayAvg(Direction.INBOUND))} / ${ms(t.delayAvg(Direction.OUTBOUND))}</td>")
                append("<td class=\"r nowrap\">${pctOrDash(t.lossPct(Direction.INBOUND))} / ${pctOrDash(t.lossPct(Direction.OUTBOUND))}</td>")
                append("<td class=\"r nowrap\">${kbps(t.get(Direction.INBOUND, SENT_BYTES).toDouble() / secs / 1024)} / ")
                append("${kbps(t.get(Direction.OUTBOUND, SENT_BYTES).toDouble() / secs / 1024)}</td></tr>")
            }
            append("</tbody></table></div>")
            if (d.markers.isNotEmpty()) {
                append("<p class=\"events\"><b>Events:</b> ")
                append(d.markers.joinToString(" · ") { "${clock(it.atMs / 1000)} ${esc(it.label)}" })
                append("</p>")
            }
            append("</section>")

            // Function hits.
            append("<section><h2>Functions</h2>")
            val hit = Fn.entries.filter { all.hits[it.ordinal] > 0 }
            if (hit.isEmpty()) {
                append("<p class=\"muted\">No function acted on any packet.</p>")
            } else {
                append("<div class=\"scroll\"><table class=\"fns\"><thead><tr><th>Function</th><th class=\"r\">Packets acted on</th></tr></thead><tbody>")
                for (f in hit) append("<tr><td>${esc(f.title)}</td><td class=\"r\">${num(all.hits[f.ordinal])}</td></tr>")
                append("</tbody></table></div>")
            }
            append("</section>")

            // Every sample, as a table (also the charts' table view).
            val group = maxOf(1, Math.ceil(n.toDouble() / MAX_ROWS).toInt())
            append("<section><details><summary>All samples (${num(n.toLong() / group + if (n % group > 0) 1 else 0)} rows, ")
            append("${secs(step * group)} each)</summary><div class=\"scroll\"><table class=\"samples\"><thead><tr>")
            append("<th>Time</th><th>Phase</th><th class=\"r\">Delay in</th><th class=\"r\">Max in</th><th class=\"r\">KB/s in</th>")
            append("<th class=\"r\">Lost in</th><th class=\"r\">Delay out</th><th class=\"r\">Max out</th><th class=\"r\">KB/s out</th>")
            append("<th class=\"r\">Lost out</th></tr></thead><tbody>")
            var i = 0
            while (i < n) {
                val to = minOf(n, i + group)
                val t = totals(d.samples, i, to)
                val secs = (to - i).toLong() * step
                append("<tr><td>${clock(i.toLong() * step)}</td><td>${esc(d.phases[d.samples[i].phase].label)}</td>")
                for (dir in DIRS) {
                    val any = t.get(dir, DELAY_N) > 0
                    append("<td class=\"r\">${ms(t.delayAvg(dir))}</td>")
                    append("<td class=\"r\">${if (any) ms(t.get(dir, DELAY_MAX).toDouble()) else "–"}</td>")
                    append("<td class=\"r\">${kbps(t.get(dir, SENT_BYTES).toDouble() / secs / 1024)}</td>")
                    append("<td class=\"r\">${num(t.get(dir, DROPPED))}</td>")
                }
                append("</tr>")
                i = to
            }
            append("</tbody></table></div></details></section>")

            append("<footer><p><b>How to read this.</b> Clumsy sees packets where the target apps meet the VPN. ")
            append("<i>Delay added</i> is how long a packet stayed inside Clumsy (lag, throttle, bandwidth queue, and the ")
            append("retransmit delay of a lost incoming TCP packet); the server's own round trip is not included. ")
            append("<i>Lost</i> counts packets Clumsy discarded, out of those it received. Incoming TCP is never discarded, ")
            append("as Clumsy cannot retransmit it: it is delivered after a real retransmission delay, so it shows as delay. ")
            append("Duplicated packets count once per copy delivered.</p>")
            append("<p class=\"muted\">Clumsy ${esc(m.appVersion)} · github.com/esabook/clumsy-droid</p></footer>")

            append("</main><script type=\"application/json\" id=\"report-data\">")
            append(json(d, runs).replace("</", "<\\/"))
            append("</script><script>$JS</script></body></html>")
        }
    }

    private fun StringBuilder.meta(k: String, v: String) = append("<div><dt>${esc(k)}</dt><dd>${esc(v)}</dd></div>")

    private fun StringBuilder.sumRow(label: String, hint: String?, cell: (Direction) -> String) {
        append("<tr><th>${esc(label)}")
        if (hint != null) append("<br><span class=\"hint\">${esc(hint)}</span>")
        append("</th>")
        for (dir in DIRS) append("<td>${cell(dir)}</td>")
        append("</tr>")
    }

    private fun StringBuilder.chart(title: String, keys: String, dec: Int) {
        append("<figure><figcaption>${esc(title)}</figcaption>")
        append("<div class=\"chart\" data-keys=\"$keys\" data-dec=\"$dec\" data-title=\"${esc(title)}\"></div></figure>")
    }

    /** The numbers the charts draw: one value per sample and series, null where there was no traffic. */
    private fun json(d: Report.Data, runs: List<Run>): String = buildString {
        fun series(f: (Report.Sample) -> Double?) =
            d.samples.joinToString(",", "[", "]") { s -> f(s)?.let { v -> String.format(Locale.US, "%.1f", v) } ?: "null" }
        fun avg(s: Report.Sample, dir: Direction) =
            s.get(dir, DELAY_N).takeIf { it > 0 }?.let { s.get(dir, DELAY_SUM).toDouble() / it }
        fun loss(s: Report.Sample, dir: Direction) =
            s.get(dir, OFFERED).takeIf { it > 0 }?.let { s.get(dir, DROPPED) * 100.0 / it }
        fun tput(s: Report.Sample, dir: Direction) = s.get(dir, SENT_BYTES).toDouble() / d.stepSec / 1024
        val i = Direction.INBOUND
        val o = Direction.OUTBOUND
        append("{\"step\":${d.stepSec},\"n\":${d.samples.size}")
        append(",\"phases\":").append(d.phases.joinToString(",", "[", "]") { jsonStr(it.label) })
        append(",\"runs\":").append(runs.joinToString(",", "[", "]") { "[${it.phase},${it.from},${it.to}]" })
        append(",\"markers\":").append(d.markers.joinToString(",", "[", "]") {
            "[${String.format(Locale.US, "%.1f", it.atMs / 1000.0)},${jsonStr(it.label)}]"
        })
        append(",\"s\":{")
        append("\"dIn\":").append(series { avg(it, i) })
        append(",\"dOut\":").append(series { avg(it, o) })
        append(",\"tIn\":").append(series { tput(it, i) })
        append(",\"tOut\":").append(series { tput(it, o) })
        append(",\"lIn\":").append(series { loss(it, i) })
        append(",\"lOut\":").append(series { loss(it, o) })
        append("}}")
    }

    fun esc(s: String): String = buildString(s.length) {
        for (ch in s) when (ch) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
            '"' -> append("&quot;"); '\'' -> append("&#39;")
            else -> append(ch)
        }
    }

    private fun jsonStr(s: String): String = buildString {
        append('"')
        for (ch in s) when {
            ch == '"' -> append("\\\""); ch == '\\' -> append("\\\\")
            ch < ' ' -> append(String.format(Locale.US, "\\u%04x", ch.code))
            else -> append(ch)
        }
        append('"')
    }

    private fun num(v: Long) = String.format(Locale.US, "%,d", v)
    private fun pct(v: Double) = when {
        v == 0.0 -> "0%"
        v < 0.1 -> "<0.1%"
        else -> String.format(Locale.US, "%.1f%%", v)
    }
    private fun pctOrDash(v: Double?) = v?.let(::pct) ?: "–"
    private fun ms(v: Double?) = v?.let { if (it >= 100) "${Math.round(it)} ms" else String.format(Locale.US, "%.1f ms", it) } ?: "–"
    private fun approxMs(v: Long?) = v?.let { "≈ $it ms" } ?: "–"
    private fun kbps(v: Double) = if (v >= 100) "${Math.round(v)}" else String.format(Locale.US, "%.1f", v)
    private fun bytes(b: Long) = when {
        b >= 1 shl 30 -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
        b >= 1 shl 20 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
        b >= 1 shl 10 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        else -> "$b B"
    }
    private fun secs(s: Int) = if (s == 1) "second" else "$s s"

    fun clock(sec: Long): String {
        val h = sec / 3600
        val m = sec % 3600 / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
    }

    fun duration(sec: Long): String = when {
        sec >= 3600 -> String.format(Locale.US, "%d h %02d min", sec / 3600, sec % 3600 / 60)
        sec >= 60 -> String.format(Locale.US, "%d min %02d s", sec / 60, sec % 60)
        else -> "$sec s"
    }

    // Colours: categorical slots 1 and 2 of the reference palette, light and dark steps.
    private const val CSS = """
.viz-root{color-scheme:light;--surface-1:#ffffff;--surface-2:#f6f6f6;--text-primary:#191919;--text-secondary:#666666;
--line:#e3e3e3;--axis:#bdbdbd;--band-0:#ececec;--band-1:#dedede;--shade-0:transparent;--shade-1:rgba(0,0,0,.03);
--series-1:#257de0;--series-2:#f47230}
@media (prefers-color-scheme:dark){.viz-root{color-scheme:dark;--surface-1:#191919;--surface-2:#222222;--text-primary:#efefef;
--text-secondary:#9c9c9c;--line:#2e2e2e;--axis:#4a4a4a;--band-0:#2a2a2a;--band-1:#353535;--shade-0:transparent;
--shade-1:rgba(255,255,255,.035);--series-1:#338ced;--series-2:#e76624}}
html,body{margin:0;background:var(--surface-1)}
body{font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
.viz-root{max-width:880px;margin:0 auto;padding:20px 16px 40px;color:var(--text-primary);background:var(--surface-1)}
h1{font-size:22px;margin:0 0 2px}h2{font-size:17px;margin:28px 0 10px}
.sub,.muted,.hint,.note,figcaption,.events{color:var(--text-secondary)}
.hint{font-size:12px;font-weight:400}.sub{margin:0}
.meta{display:grid;grid-template-columns:repeat(auto-fit,minmax(200px,1fr));gap:10px 18px;margin:18px 0 0;padding:14px 16px;
background:var(--surface-2);border-radius:10px}
.meta dt{font-size:12px;color:var(--text-secondary);text-transform:uppercase;letter-spacing:.04em}.meta dd{margin:0;word-break:break-word}
.scroll{overflow-x:auto}
table{border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums}
th,td{text-align:left;padding:7px 10px;border-bottom:1px solid var(--line);vertical-align:top}
thead th{font-size:12px;color:var(--text-secondary);font-weight:600;text-transform:uppercase;letter-spacing:.03em}
.sum tbody th{font-weight:500;width:46%}.r{text-align:right}.nowrap{white-space:nowrap}
.phases{min-width:600px}.phases td:nth-child(2){min-width:200px}
.samples{font-size:13px}.samples td,.samples th{padding:4px 8px;white-space:nowrap}
figure{margin:0 0 20px}figcaption{font-size:13px;margin-bottom:4px}
.chart{position:relative;width:100%;height:190px;touch-action:pan-y}
.chart svg{display:block;overflow:visible}
.chart text{font-size:11px;fill:var(--text-secondary);font-variant-numeric:tabular-nums}
.chart .bandtxt{fill:var(--text-primary);font-size:10.5px}
.chart .lbl{fill:var(--text-primary);font-size:11px;font-weight:600}
.band0{fill:var(--band-0)}.band1{fill:var(--band-1)}.shade0{fill:var(--shade-0)}.shade1{fill:var(--shade-1)}
.grid{stroke:var(--line);stroke-width:1}.axis{stroke:var(--axis);stroke-width:1}
.sep{stroke:var(--surface-1);stroke-width:2}.mark{stroke:var(--text-secondary);stroke-width:1;stroke-dasharray:3 3}
.ln{fill:none;stroke-width:2;stroke-linejoin:round;stroke-linecap:round}
.s1{stroke:var(--series-1);fill:var(--series-1)}.s2{stroke:var(--series-2);fill:var(--series-2)}
.ln.s1,.ln.s2{fill:none}
.dot{stroke:var(--surface-1);stroke-width:2}
.cross{stroke:var(--text-secondary);stroke-width:1}
.tip{position:absolute;top:22px;pointer-events:none;background:var(--surface-1);color:var(--text-primary);
border:1px solid var(--line);border-radius:8px;padding:6px 9px;font-size:12px;line-height:1.45;white-space:nowrap;
box-shadow:0 2px 10px rgba(0,0,0,.15);z-index:2}
.tip .k{display:inline-block;width:8px;height:8px;border-radius:2px;margin-right:6px}
.legend{font-size:13px;display:flex;flex-wrap:wrap;align-items:center;gap:4px 6px;margin:0 0 12px}
.legend .note{flex-basis:100%;font-size:12px}
.key{display:inline-block;width:14px;height:3px;border-radius:2px;margin-left:8px}.key:first-child{margin-left:0}
.key.s1{background:var(--series-1)}.key.s2{background:var(--series-2)}
details summary{cursor:pointer;font-weight:600;margin:28px 0 10px}
footer{margin-top:32px;font-size:13px;color:var(--text-secondary)}footer b,footer i{color:var(--text-primary)}
@media print{.chart{break-inside:avoid}details{display:block}}
"""

    private const val JS = """
(function(){
var D=JSON.parse(document.getElementById('report-data').textContent),NS='http://www.w3.org/2000/svg';
var NAMES={dIn:'Incoming',dOut:'Outgoing',tIn:'Incoming',tOut:'Outgoing',lIn:'Incoming',lOut:'Outgoing'};
var UNIT={d:' ms',t:' KB/s',l:'%'};
function el(n,a,p){var e=document.createElementNS(NS,n);for(var k in a)e.setAttribute(k,a[k]);if(p)p.appendChild(e);return e}
function pad(v){return(v<10?'0':'')+v}
function clock(s){s=Math.round(s);var h=Math.floor(s/3600),m=Math.floor(s%3600/60),x=s%60;return(h?h+':'+pad(m):m)+':'+pad(x)}
function nice(v){if(!(v>0))return 0.25;var p=Math.pow(10,Math.floor(Math.log(v)/Math.LN10)),m=[1,2,2.5,5,10];
for(var i=0;i<m.length;i++)if(m[i]*p>=v)return m[i]*p;return 10*p}
function tstep(span,cnt){var s=[1,2,5,10,15,30,60,120,300,600,900,1800,3600,7200,14400,28800,86400],r=span/cnt;
for(var i=0;i<s.length;i++)if(s[i]>=r)return s[i];return r}
function fmt(v,dec){if(v==null)return'–';var d=Math.abs(v)>=100?0:dec;return(+v.toFixed(d)).toLocaleString('en-US',{maximumFractionDigits:d})}
function tickDec(step){var d=0;while(d<3&&Math.abs(Math.round(step*Math.pow(10,d))-step*Math.pow(10,d))>1e-9)d++;return d}
function fit(t,w){var max=Math.floor(w/6);return t.length<=max?t:t.slice(0,Math.max(1,max-1))+'…'}
function draw(box){
 var keys=box.getAttribute('data-keys').split(','),dec=+box.getAttribute('data-dec'),unit=UNIT[keys[0][0]];
 var W=box.clientWidth,H=190,L=44,R=40,T=22,B=24,pw=Math.max(10,W-L-R),ph=H-T-B,step=D.step,n=D.n,span=Math.max(n*step,1);
 box.innerHTML='';
 var svg=el('svg',{width:W,height:H,viewBox:'0 0 '+W+' '+H,role:'img','aria-label':box.getAttribute('data-title')},box);
 function x(s){return L+s/span*pw}
 var max=0;keys.forEach(function(k){D.s[k].forEach(function(v){if(v!=null&&v>max)max=v})});
 var tick=nice(max*1.08/4);if(keys[0][0]==='l'&&tick>25)tick=25;var top=tick*4,dd=tickDec(tick);
 function y(v){return T+ph-v/top*ph}
 D.runs.forEach(function(r,i){var x0=x(r[1]*step),x1=x(r[2]*step),w=Math.max(0,x1-x0);
  el('rect',{x:x0,y:0,width:w,height:16,'class':'band'+(i%2)},svg);
  el('rect',{x:x0,y:T,width:w,height:ph,'class':'shade'+(i%2)},svg);
  if(w>28){var t=el('text',{x:x0+4,y:11.5,'class':'bandtxt'},svg);t.textContent=fit(D.phases[r[0]],w-8)}
  if(i>0)el('line',{x1:x0,x2:x0,y1:0,y2:T+ph,'class':'sep'},svg)});
 for(var g=0;g<=4;g++){var v=top*g/4,yy=y(v);el('line',{x1:L,x2:L+pw,y1:yy,y2:yy,'class':g?'grid':'axis'},svg);
  var tt=el('text',{x:L-6,y:yy+3.5,'text-anchor':'end'},svg);tt.textContent=v.toLocaleString('en-US',{minimumFractionDigits:dd,maximumFractionDigits:dd})}
 var ts=tstep(span,Math.max(2,Math.floor(pw/60)));
 for(var s=0;s<=span+0.001;s+=ts){var a=s===0?'start':(s+ts>span+0.001&&x(s)>L+pw-20?'end':'middle');
  var tx=el('text',{x:x(s),y:H-6,'text-anchor':a},svg);tx.textContent=clock(s)}
 D.markers.forEach(function(m){if(m[0]>span)return;var mx=x(m[0]);
  var ml=el('line',{x1:mx,x2:mx,y1:T,y2:T+ph,'class':'mark'},svg);el('title',{},ml).textContent=clock(m[0])+' '+m[1]});
 var ends=[];
 keys.forEach(function(k,j){var d='',pen=false,last=-1,vals=D.s[k];
  for(var i=0;i<n;i++){var v=vals[i];if(v==null){pen=false;continue}
   d+=(pen?'L':'M')+x((i+0.5)*step).toFixed(1)+' '+y(v).toFixed(1);pen=true;last=i}
  if(n===1&&last===0)el('circle',{cx:x(0.5*step),cy:y(vals[0]),r:3,'class':'s'+(j+1)},svg);
  else if(d)el('path',{d:d,'class':'ln s'+(j+1)},svg);
  if(last>=0)ends.push({j:j,x:x((last+0.5)*step),y:y(vals[last])})});
 if(ends.length===2&&Math.abs(ends[0].y-ends[1].y)<12){var up=ends[0].y<=ends[1].y?0:1,mid=(ends[0].y+ends[1].y)/2;
  ends[up].y=mid-6;ends[1-up].y=mid+6}
 ends.forEach(function(e){var t=el('text',{x:Math.min(e.x+5,L+pw+4),y:e.y+4,'class':'lbl'},svg);t.textContent=e.j?'OUT':'IN'});
 var cross=el('line',{x1:0,x2:0,y1:T,y2:T+ph,'class':'cross',visibility:'hidden'},svg);
 var dots=keys.map(function(k,j){return el('circle',{r:4,'class':'dot s'+(j+1),visibility:'hidden'},svg)});
 var tip=document.createElement('div');tip.className='tip';tip.style.display='none';box.appendChild(tip);
 var hit=el('rect',{x:L,y:0,width:pw,height:T+ph,fill:'transparent'},svg);
 function show(ev){var r=svg.getBoundingClientRect(),px=ev.clientX-r.left,i=Math.floor((px-L)/pw*span/step);
  if(i<0||i>=n){hide();return}
  var cx=x((i+0.5)*step);cross.setAttribute('x1',cx);cross.setAttribute('x2',cx);cross.setAttribute('visibility','visible');
  var ph_='';D.runs.forEach(function(r){if(i>=r[1]&&i<r[2])ph_=D.phases[r[0]]});
  var h='<b>'+clock(i*step)+'–'+clock((i+1)*step)+'</b><br>'+ph_.replace(/[&<>]/g,function(c){return{'&':'&amp;','<':'&lt;','>':'&gt;'}[c]});
  keys.forEach(function(k,j){var v=D.s[k][i],dt=dots[j];
   if(v==null)dt.setAttribute('visibility','hidden');else{dt.setAttribute('cx',cx);dt.setAttribute('cy',y(v));dt.setAttribute('visibility','visible')}
   h+='<br><span class="k" style="background:var(--series-'+(j+1)+')"></span>'+NAMES[k]+' '+(v==null?'no traffic':fmt(v,dec)+unit)});
  tip.innerHTML=h;tip.style.display='block';var tw=tip.offsetWidth;
  tip.style.left=Math.max(0,Math.min(W-tw,cx+12+tw>W?cx-12-tw:cx+12))+'px'}
 function hide(){cross.setAttribute('visibility','hidden');dots.forEach(function(d){d.setAttribute('visibility','hidden')});tip.style.display='none'}
 hit.addEventListener('pointermove',show);hit.addEventListener('pointerdown',show);hit.addEventListener('pointerleave',hide)}
var boxes=[].slice.call(document.querySelectorAll('.chart'));
function all(){boxes.forEach(draw)}all();
var tm;window.addEventListener('resize',function(){clearTimeout(tm);tm=setTimeout(all,120)});
})();
"""
}
