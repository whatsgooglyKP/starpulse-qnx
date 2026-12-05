package com.starpulse.qnx.report

import com.starpulse.qnx.route.RoutePoint
import com.starpulse.qnx.route.RouteTrail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.ServerSocket
import java.util.TimeZone

/**
 * Airplane-mode path: bridge unreachable, no map tiles, no road-name lookups. The report
 * must still build from the phone's saved log (TEST DATA defined here, never shipped).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineReportTest {

    @get:Rule val tmp = TemporaryFolder()

    private val t0 = 1_764_950_000_000L

    private fun closedPort(): Int = ServerSocket(0).use { it.localPort } // free port, nothing listening

    @Test
    fun unreachableBridge_returnsQuicklyWithErrors() {
        val started = System.currentTimeMillis()
        val r = QnxCaptureClient.fetch("127.0.0.1", port = closedPort(), probeTimeoutMs = 2_000)
        val took = System.currentTimeMillis() - started
        assertTrue("took $took ms", took < 3_000)
        assertNull(r.captureJsonl)
        assertNull(r.eventsJson)
        assertTrue(r.captureError!!.startsWith("bridge unreachable"))
    }

    @Test
    fun offlineTiles_cacheOnly_neverDownload() {
        val tiles = OsmTileSource(tmp.newFolder("tiles"), maxDownloads = 0)
        assertNull(tiles.tile(15, 9000, 13000))
        assertTrue(tiles.wentOffline)
    }

    @Test
    fun reportBuildsAndRendersFromPhoneLog_withNoNetwork() {
        // Persist a TEST session, reload it like the app does after a restart.
        val log = SessionLog(tmp.newFolder("sessions"))
        val id = log.begin(t0)
        for (i in 0 until 240) {
            val connected = i !in 100..115 // a TEST link drop
            log.appendSample(
                SessionSample(
                    timestampMs = t0 + i * 500L, connected = connected,
                    pingMs = if (connected) 32f else null, dropRate = if (connected) 0f else 1f,
                    fractionObstructed = 0.02f, currentlyObstructed = !connected, pollLatencyUs = 1100L,
                    bridgeRttMs = 35L, speedMph = 40f, latitude = 28.50 + i * 0.0001, longitude = -81.30 - i * 0.00005,
                    hasFix = true,
                )
            )
            if (i % 4 == 0) log.appendPoint(RoutePoint(28.50 + i * 0.0001, -81.30 - i * 0.00005, 40f, !connected, t0 + i * 500L))
        }
        log.flush() // then the app is killed: no end()
        val restarted = SessionLog(log.let { tmp.root.resolve("sessions") })
        restarted.recoverUnfinished()
        val s = restarted.load(id)!!
        assertNotNull(s.info.stopMs)

        val remote = QnxCaptureClient.fetch("127.0.0.1", port = closedPort(), probeTimeoutMs = 1_000)
        assertTrue(BlackBoxReportBuilder.hasReportableData(remote, s.samples, RouteTrail(points = s.points), s.incidents))
        val cachedOnly = NominatimRoadNamer(null)
        val report = DriveReportBuilder.build(
            generatedAtMs = s.info.stopMs!! + 1_000,
            sessionStartMs = s.info.startMs,
            sessionEndMs = s.info.stopMs,
            remote = remote,
            phoneSamples = s.samples,
            trail = RouteTrail(points = s.points, startedAtMs = s.info.startMs),
            phoneIncidents = s.incidents,
            roadNamer = RoadNamer { lat, lon -> cachedOnly.cached(lat, lon) },
            zone = TimeZone.getTimeZone("America/New_York"),
            dataLabel = "TEST DATA — not a real drive",
        )
        assertTrue(report.route.size >= 2)
        assertTrue(report.drops.isNotEmpty())
        // Robolectric cannot write a real PdfDocument; the page bitmaps use the same drawing code.
        val pages = DriveReportRenderer.renderPageBitmaps(report, OsmTileSource(tmp.newFolder("t2"), maxDownloads = 0), scale = 1f)
        assertTrue(pages.isNotEmpty())
        assertTrue(pages[0].width > 0 && pages[0].height > 0)
    }

    @Test
    fun gridStep_givesAFewLines() {
        assertEquals(0.005, DriveReportRenderer.gridStep(0.02), 1e-12)
        assertEquals(0.0005, DriveReportRenderer.gridStep(0.001), 1e-12)
        assertTrue(0.3 / DriveReportRenderer.gridStep(0.3) in 1.0..6.0)
    }
}
