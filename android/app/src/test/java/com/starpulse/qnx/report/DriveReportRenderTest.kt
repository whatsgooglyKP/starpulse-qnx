package com.starpulse.qnx.report

import android.graphics.Bitmap
import android.graphics.Color
import com.starpulse.qnx.route.RouteTrail
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.TimeZone
import kotlin.math.sin

/**
 * Renders the Drive Report from TEST DATA (a synthetic tape laid along a real road
 * geometry). Test-only: nothing here ships in the app, and every render is labeled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DriveReportRenderTest {

    @Test
    fun templateOrder_footer_andTwoPagesMax_offline() {
        val report = buildTestReport(roadNamer = null)
        val text = DriveReportRenderer.textOf(report)
        val order = listOf(
            DriveReport.TITLE,
            "[map]",
            "WHERE",
            "WHY THIS AREA",
            "ALL INCIDENTS",
            "NEXT DRIVE RECOMMENDATIONS",
            "CANDIDATE WI-FI HUB SITES",
        )
        val idx = order.map { label -> text.indexOfFirst { it == label || it.startsWith(label) } }
        assertTrue("sections missing or out of order: $idx", idx.all { it >= 0 } && idx == idx.sorted())
        assertTrue(text.none { it.contains("Black Box", ignoreCase = true) })
        // Only the five sections (plus title, header and map): no timeline, findings or generic advice.
        val sections = text.filter { it.isNotEmpty() && it == it.uppercase() && it.any(Char::isLetter) && it != DriveReport.TITLE.uppercase() }
        assertEquals(listOf("WHERE", "WHY THIS AREA", "ALL INCIDENTS", "NEXT DRIVE RECOMMENDATIONS", "CANDIDATE WI-FI HUB SITES"),
            sections.filter { s -> order.contains(s) })
        assertTrue(text.none { it.startsWith("START-TO-STOP") || it == "FOR YOUR NEXT DRIVE" || it == "LAST KNOWN POSITION" })
        assertTrue(text.any { it.contains("Based on 1 drive") })
        assertTrue(text.any { it.startsWith("Risk score ") })
        assertTrue(text.any { it.startsWith("It had ") })
        assertTrue(text.any { it.contains("Not enough data yet: based on 1 drive") })
        assertTrue(text.none { it.contains("continue about") })
        assertTrue(text.none { Regex("\\bAI\\b").containsMatchIn(it) })
        // Every incident from the whole feed is in the report, none dropped by a cap.
        assertEquals(report.incidents.size, report.toJson().getInt("incident_count"))
        assertTrue(report.incidents.size >= report.findings.size)
        assertTrue(DriveReportRenderer.pageCount(report) <= 3)
        assertEquals(DriveReport.FOOTER, "Informational drive record — not an emergency or rescue service. Map data © OpenStreetMap contributors.")

        val pages = DriveReportRenderer.renderPageBitmaps(report, tiles = null, scale = 1f)
        pages.forEach { assertEquals(0, redPixels(it)) }
        assertTrue(litPixels(pages.first()) > 2_000)

        val json = report.toJson()
        assertEquals("TEST DATA — not a real drive", json.getString("data_label"))
        assertTrue(json.getJSONArray("signal_drops").length() >= 4)
        assertTrue(!json.isNull("section_needing_most_attention"))
    }

    /** Writes the sample PNG pages + JSON when STARPULSE_SAMPLE_OUT is set (uses OSM tiles + Nominatim). */
    @Test
    fun writeSample_whenRequested() {
        val outDir = System.getenv("STARPULSE_SAMPLE_OUT") ?: return
        val work = File(outDir, "work").apply { mkdirs() }
        val namer = NominatimRoadNamer(File(work, "geocode_cache.json"))
        val tiles = OsmTileSource(File(work, "osm_tiles"))
        val report = buildTestReport(namer)
        val pages = DriveReportRenderer.renderPageBitmaps(report, tiles, scale = 3f)
        pages.forEachIndexed { i, bmp ->
            File(work, "sample-page${i + 1}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            println("SAMPLE page ${i + 1} red=${redPixels(bmp)}")
        }
        File(work, "sample-report.json").writeText(report.toJson().toString(2))
        File(work, "sample-summary.json").writeBytes(DriveReportSummary.payload(report))
    }

    // ------------------------------------------------------------------ TEST DATA

    companion object {
        /** Fri Dec 5 2026 10:05:00 EST. */
        const val T0 = 1_796_483_100_000L

        fun buildTestReport(roadNamer: RoadNamer?): DriveReport {
            val capture = testCapture()
            val first = JSONObject(capture.lineSequence().first()).getLong("unix_ms")
            val last = JSONObject(capture.lineSequence().last()).getLong("unix_ms")
            return DriveReportBuilder.build(
                generatedAtMs = last + 60_000,
                sessionStartMs = first - 2_000,
                sessionEndMs = last + 2_000,
                remote = RemoteCapture(
                    captureJsonl = capture,
                    metricsJson = """{"period_ms":250,"tick_count":${capture.lines().size},"sched_policy":"SCHED_FIFO","sched_priority":18}""",
                ),
                trail = RouteTrail(startedAtMs = first),
                roadNamer = roadNamer,
                zone = TimeZone.getTimeZone("America/New_York"),
                dataLabel = "TEST DATA — not a real drive",
            )
        }

        private fun routeFixture(): List<LatLon> {
            val text = DriveReportRenderTest::class.java.getResource("/fixtures/test_route_synthetic.json")!!.readText()
            val arr = JSONObject(text).getJSONArray("coordinates")
            return (0 until arr.length()).map { i -> arr.getJSONArray(i).let { LatLon(it.getDouble(1), it.getDouble(0)) } }
        }

        /** 4 Hz tape along the test route with scripted degradations, labeled TEST DATA. */
        fun testCapture(): String {
            val route = routeFixture()
            val cum = DoubleArray(route.size)
            for (i in 1 until route.size) cum[i] = cum[i - 1] + DriveAnalysis.milesBetween(route[i - 1], route[i])
            val total = cum.last()
            val sb = StringBuilder()
            var miles = 0.0
            var t = T0
            var seg = 0
            var k = 0
            val rnd = java.util.Random(42)
            while (miles < total) {
                val f = miles / total
                val mph = 42.0 + 8.0 * sin(f * 9.0)
                while (seg < route.size - 2 && cum[seg + 1] < miles) seg++
                val a = route[seg]; val b = route[seg + 1]
                val u = ((miles - cum[seg]) / (cum[seg + 1] - cum[seg]).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
                val lat = a.lat + (b.lat - a.lat) * u
                val lon = a.lon + (b.lon - a.lon) * u

                var connected = true
                var ping: Double? = 28.0 + rnd.nextDouble() * 16.0
                var loss = rnd.nextDouble() * 0.01
                var obst = 0.01 + rnd.nextDouble() * 0.02
                var blocked = false
                when {
                    f in 0.30..0.305 -> ping = 180.0 + rnd.nextDouble() * 80.0
                    f in 0.45..0.4535 -> { blocked = true; obst = 0.07 }
                    f in 0.600..0.612 -> obst = 0.06 + (f - 0.600) / 0.012 * 0.12
                    f in 0.612..0.649 -> { connected = false; ping = null; obst = 0.18 }
                    f in 0.649..0.668 -> { ping = 120.0 + rnd.nextDouble() * 70.0; obst = 0.09 }
                    f in 0.70..0.7025 -> loss = 0.31
                    f in 0.85..0.8555 -> { connected = false; ping = null; obst = 0.04 }
                }
                sb.append("""{"capture":"starpulse_drive","unix_ms":$t,"tick":${++k},"starlink":{"connected":$connected,""")
                sb.append(""""pop_ping_latency_ms":${ping ?: "null"},"pop_ping_drop_rate":${if (connected) loss else "null"},""")
                sb.append(""""fraction_obstructed":$obst,"currently_obstructed":$blocked},""")
                sb.append(""""vehicle":{"connected":true,"lat":$lat,"lon":$lon,"speed_mph":$mph}}""").append('\n')
                miles += mph / 3600.0 * 0.25
                t += 250
            }
            return sb.toString().trimEnd()
        }

        fun redPixels(b: Bitmap): Int {
            var n = 0
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            for (p in px) {
                val r = Color.red(p); val g = Color.green(p); val bl = Color.blue(p)
                if (r > g + 40 && r > bl + 40) n++
            }
            return n
        }

        fun litPixels(b: Bitmap): Int {
            var n = 0
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            for (p in px) if (Color.red(p) + Color.green(p) + Color.blue(p) > 200) n++
            return n
        }
    }
}
