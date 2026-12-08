package com.starpulse.qnx.report

import com.starpulse.qnx.route.RoutePoint
import com.starpulse.qnx.route.RouteTrail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.OutputStream
import java.net.ServerSocket
import java.util.TimeZone

/**
 * Timing and budget tests for Generate Report on a realistic 11-minute, 1 Hz drive
 * with 25+ incidents (TEST DATA, never shipped). These catch the hang Kevin hit:
 * one Nominatim call per unique pin at 1.1 s, a 15 s QNX /capture timeout, and
 * serial map-tile downloads with no overall deadline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReportPipelineTimingTest {

    @get:Rule val tmp = TemporaryFolder()

    private val zone: TimeZone = TimeZone.getTimeZone("America/New_York")

    @Test
    fun largeDrive_cpuBuildAndRender_finishesInACoupleSeconds() {
        val drive = LargeDriveFixture.build()
        val counter = CountingNamer()
        val started = System.nanoTime()
        val report = buildReport(drive, counter)
        val pages = DriveReportRenderer.renderPageBitmaps(report, tiles = null, scale = 1f)
        val cpuMs = (System.nanoTime() - started) / 1_000_000L

        assertTrue("expected 25+ incidents, got ${report.incidents.size}", report.incidents.size >= 25)
        assertTrue(report.drops.isNotEmpty())
        assertTrue(report.spots.isNotEmpty())
        assertTrue(report.route.size >= 2)
        assertTrue(pages.isNotEmpty())
        assertTrue("CPU build+render took ${cpuMs}ms", cpuMs < 2_500)

        // Before the cap, every unique place was a Nominatim call. At the old default of
        // 25 lookups with a 1.1 s interval, that is at least 24 × 1100 ms of sleeps (~26 s)
        // plus network time — long enough for the button to look hung.
        val unique = counter.keys.size
        val previousNominatimMs = (minOf(unique, 25) - 1).coerceAtLeast(0) * 1_100L
        assertTrue(
            "unique places=$unique should have been enough to stall the old 25 × 1.1s namer (est ${previousNominatimMs}ms)",
            unique >= 20 && previousNominatimMs >= 20_000,
        )
        println("TIMING cpuMs=$cpuMs uniquePlaces=$unique previousNominatimMs=$previousNominatimMs incidents=${report.incidents.size}")
    }

    @Test
    fun largeDrive_budgetedNamer_finishesInAFewSeconds_andKeepsHotspotMath() {
        val drive = LargeDriveFixture.build()
        val instant = CountingNamer()
        val baseline = buildReport(drive, instant)

        val server = geoServer()
        try {
            val namer = NominatimRoadNamer(
                cacheFile = tmp.newFile("geocode.json"),
                maxLookups = NominatimRoadNamer.DEFAULT_MAX_LOOKUPS,
                minIntervalMs = 1_100L,
                timeoutMs = 1_500,
                maxBudgetMs = NominatimRoadNamer.DEFAULT_BUDGET_MS,
                endpoint = "http://127.0.0.1:${server.port}/reverse",
            )
            val started = System.nanoTime()
            val report = buildReport(drive, namer)
            val ms = (System.nanoTime() - started) / 1_000_000L
            assertTrue(
                "budgeted namer should finish in a few seconds, took ${ms}ms with ${namer.networkLookups} lookups",
                ms < 4_000,
            )
            assertTrue("lookups=${namer.networkLookups}", namer.networkLookups in 1..NominatimRoadNamer.DEFAULT_MAX_LOOKUPS)
            assertTrue(namer.networkLookups < instant.keys.size)
            // Featured spots should have been named first (not raw coordinates-only for every top spot).
            assertTrue(report.spots.take(Hotspots.TOP_N).any { it.place?.startsWith("Test Road") == true })
            // Hotspot / hub formulas must not change: scores on the same feed stay equal.
            assertEquals(baseline.spots.size, report.spots.size)
            baseline.spots.zip(report.spots).forEach { (a, b) ->
                assertEquals(a.score, b.score, 1e-9)
                assertEquals(a.points, b.points, 1e-9)
                assertEquals(a.recurrence, b.recurrence, 1e-9)
                assertEquals(a.cls, b.cls)
            }
            assertEquals(baseline.hubs?.candidates?.map { it.score }, report.hubs?.candidates?.map { it.score })
            println("TIMING budgetedNamerMs=$ms lookups=${namer.networkLookups} uniqueWouldHaveBeen=${instant.keys.size}")
        } finally {
            server.stop()
        }
    }

    @Test
    fun nominatim_stopsWhenBudgetExpires_evenWithManyUniquePoints() {
        val server = geoServer()
        try {
            val namer = NominatimRoadNamer(
                cacheFile = null,
                maxLookups = 25,
                minIntervalMs = 1_100L,
                timeoutMs = 1_500,
                maxBudgetMs = 2_500L,
                endpoint = "http://127.0.0.1:${server.port}/reverse",
            )
            val started = System.currentTimeMillis()
            val names = (0 until 25).map { i -> namer.roadName(28.80 + i * 0.01, 98.32) }
            val took = System.currentTimeMillis() - started
            assertTrue("took ${took}ms lookups=${namer.networkLookups}", took < 4_000)
            assertTrue(namer.networkLookups in 1..4)
            assertTrue(names.any { it != null })
            assertTrue(names.any { it == null })
            // A later call on a new point must return immediately, not wait out the interval.
            val after = System.currentTimeMillis()
            assertNull(namer.roadName(29.5, -81.0))
            assertTrue(System.currentTimeMillis() - after < 200)
        } finally {
            server.stop()
        }
    }

    @Test
    fun qnxCapture_unreachable_returnsQuickly() {
        val started = System.currentTimeMillis()
        val r = QnxCaptureClient.fetch("127.0.0.1", port = closedPort(), probeTimeoutMs = 1_200, budgetMs = 3_500)
        val took = System.currentTimeMillis() - started
        assertTrue("took $took ms", took < 2_000)
        assertNull(r.captureJsonl)
        assertTrue(r.captureError!!.startsWith("bridge unreachable"))
    }

    @Test
    fun qnxCapture_healthOkButCaptureHangs_failsInsideBudget() {
        val server = hangingCaptureServer()
        try {
            val started = System.currentTimeMillis()
            val r = QnxCaptureClient.fetch(
                "127.0.0.1",
                port = server.port,
                probeTimeoutMs = 1_200,
                budgetMs = 3_500,
            )
            val took = System.currentTimeMillis() - started
            assertTrue("hanging /capture took ${took}ms, captureError=${r.captureError}", took < 4_500)
            assertNull(r.captureJsonl)
            assertTrue(r.captureError != null)
        } finally {
            server.stop()
        }
    }

    @Test
    fun osmTiles_slowServer_stopsAtBudget_andFallsBack() {
        val server = slowTileServer(delayMs = 400)
        try {
            val tiles = OsmTileSource(
                cacheDir = tmp.newFolder("tiles"),
                maxDownloads = 24,
                timeoutMs = 1_500,
                maxBudgetMs = 1_000,
                urlOf = { z, x, y -> "http://127.0.0.1:${server.port}/$z/$x/$y.png" },
            )
            val started = System.currentTimeMillis()
            // Ask for more tiles than the budget can cover.
            val got = (0 until 16).map { tiles.tile(15, 9000 + it, 13000) }
            val took = System.currentTimeMillis() - started
            // The first HttpURLConnection can be slow under Robolectric; the budget still
            // stops further downloads after it is spent (see networkDownloads).
            assertTrue("tile downloads took ${took}ms downloads=${tiles.networkDownloads}", took < 4_000)
            assertTrue("downloads=${tiles.networkDownloads}", tiles.networkDownloads in 1..8)
            assertTrue(got.any { it != null })
            assertTrue(got.any { it == null })
            println("TIMING tilesMs=$took downloads=${tiles.networkDownloads}")
        } finally {
            server.stop()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun buildReport(drive: LargeDriveFixture.Drive, namer: RoadNamer): DriveReport =
        DriveReportBuilder.build(
            generatedAtMs = drive.endMs + 1_000,
            sessionStartMs = drive.startMs,
            sessionEndMs = drive.endMs,
            remote = RemoteCapture(captureJsonl = drive.captureJsonl),
            phoneSamples = drive.samples,
            trail = drive.trail,
            phoneIncidents = emptyList(),
            roadNamer = namer,
            zone = zone,
            dataLabel = "TEST DATA — not a real drive",
            driveId = "test_large_drive",
        )

    private fun closedPort(): Int = ServerSocket(0).use { it.localPort }

    private fun geoServer(): TinyHttpServer = TinyHttpServer { path, out ->
        val body = """{"name":"Test Road","address":{"road":"Test Road","city":"Test Town","county":"Test County","ISO3166-2-lvl4":"US-FL"}}""".toByteArray()
        TinyHttpServer.respond(out, 200, "application/json", body)
    }

    private fun hangingCaptureServer(): TinyHttpServer = TinyHttpServer { path, out ->
        when {
            path.startsWith("/health") -> TinyHttpServer.respond(out, 200, "text/plain", "ok".toByteArray())
            path.startsWith("/capture") -> TinyHttpServer.hang(out)
            else -> TinyHttpServer.respond(out, 404, "text/plain", ByteArray(0))
        }
    }

    private fun slowTileServer(delayMs: Long): TinyHttpServer = TinyHttpServer { _, out ->
        Thread.sleep(delayMs)
        TinyHttpServer.respond(out, 200, "image/png", ONE_PX_PNG)
    }

    /** Minimal HTTP/1.1 server so tests do not depend on jdk.httpserver. */
    private class TinyHttpServer(private val handle: (path: String, out: OutputStream) -> Unit) {
        private val server = ServerSocket(0)
        val port: Int = server.localPort
        private val thread = Thread({
            while (!server.isClosed) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                Thread({
                    try {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val request = reader.readLine() ?: return@Thread
                            val path = request.split(" ").getOrNull(1) ?: "/"
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            handle(path, s.getOutputStream())
                        }
                    } catch (_: Exception) {
                    }
                }, "starpulse-test-http-client").apply { isDaemon = true; start() }
            }
        }, "starpulse-test-http").apply { isDaemon = true; start() }

        fun stop() { runCatching { server.close() } }

        companion object {
            fun respond(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
                val reason = if (status == 200) "OK" else "Error"
                val head = "HTTP/1.1 $status $reason\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray())
                out.write(body)
                out.flush()
            }

            fun hang(out: OutputStream) {
                val head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray())
                out.flush()
                repeat(50) { Thread.sleep(200) }
            }
        }
    }

    private class CountingNamer : RoadNamer {
        val keys = LinkedHashSet<String>()
        var calls = 0
        override fun roadName(lat: Double, lon: Double): String? {
            calls++
            keys += NominatimRoadNamer.key(lat, lon)
            return "Road ${keys.size}, Test Town"
        }
    }

    companion object {
        /** 1×1 white PNG. */
        private val ONE_PX_PNG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D,
            0x49, 0x48, 0x44, 0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02,
            0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(), 0x00, 0x00, 0x00, 0x0C,
            0x49, 0x44, 0x41, 0x54, 0x78, 0xDA.toByte(), 0x63, 0xF8.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0x3F, 0x00, 0x05, 0xFE.toByte(), 0x02, 0xFE.toByte(), 0x33, 0x12, 0x95.toByte(), 0x14,
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
    }
}

/** Synthetic 11-minute, 1 Hz phone log plus a 4 Hz QNX capture with 25 scripted drops. */
object LargeDriveFixture {

    /** Saturday Dec 5, 2026, 8:44 PM EST. */
    const val START_MS = 1_796_521_440_000L
    const val DURATION_MS = 11 * 60 * 1000L
    const val LAT0 = 28.8100
    const val LON0 = 98.3200
    const val SPEED_MPH = 45f
    const val DROP_COUNT = 25

    data class Drive(
        val startMs: Long,
        val endMs: Long,
        val samples: List<SessionSample>,
        val trail: RouteTrail,
        val captureJsonl: String,
    )

    fun build(): Drive {
        val endMs = START_MS + DURATION_MS
        val mPerSec = SPEED_MPH * 1609.344 / 3600.0
        val dLat = mPerSec / 111_320.0
        val samples = ArrayList<SessionSample>(700)
        val points = ArrayList<RoutePoint>(700)
        val sb = StringBuilder()
        // 25 drops, 4 s each, spaced along the drive so each is a unique ~11 m geocode cell.
        val dropStarts = (0 until DROP_COUNT).map { START_MS + 20_000L + it * 24_000L }
        fun inDrop(t: Long) = dropStarts.any { t in it until (it + 4_000L) }

        var t = START_MS
        var tick = 0
        while (t <= endMs) {
            val sec = (t - START_MS) / 1000.0
            val lat = LAT0 + dLat * sec
            val lon = LON0
            val dropped = inDrop(t)
            val connected = !dropped
            val ping = if (connected) 32f else null
            val loss = if (connected) 0.01f else 1f
            val obst = if (dropped) 0.08f else 0.01f
            if ((t - START_MS) % 1000L == 0L) {
                samples += SessionSample(
                    timestampMs = t, connected = connected, pingMs = ping, dropRate = loss,
                    fractionObstructed = obst, currentlyObstructed = dropped, pollLatencyUs = 1100L,
                    bridgeRttMs = 35L, speedMph = SPEED_MPH, latitude = lat, longitude = lon, hasFix = true,
                )
                points += RoutePoint(lat, lon, SPEED_MPH, dropped, t)
            }
            sb.append("""{"capture":"starpulse_drive","unix_ms":$t,"tick":${++tick},"starlink":{"connected":$connected,""")
            sb.append(""""pop_ping_latency_ms":${ping ?: "null"},"pop_ping_drop_rate":${if (connected) loss else "null"},""")
            sb.append(""""fraction_obstructed":$obst,"currently_obstructed":$dropped},""")
            sb.append(""""vehicle":{"connected":true,"lat":$lat,"lon":$lon,"speed_mph":$SPEED_MPH}}""").append('\n')
            t += 250
        }
        return Drive(START_MS, endMs, samples, RouteTrail(points = points, startedAtMs = START_MS), sb.toString().trimEnd())
    }
}
