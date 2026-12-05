package com.starpulse.qnx.report

import com.starpulse.qnx.StarPulseViewModel
import com.starpulse.qnx.ai.InferenceRoute
import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.route.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Session persistence / restore. All values are TEST DATA built in this file; the app
 * itself only ever writes real recorded readings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionLogTest {

    @get:Rule val tmp = TemporaryFolder()

    private val t0 = 1_764_950_000_000L

    private fun sample(i: Int, connected: Boolean = true) = SessionSample(
        timestampMs = t0 + i * 500L,
        connected = connected,
        pingMs = if (connected) 30f + i % 5 else null,
        dropRate = if (connected) 0f else 1f,
        fractionObstructed = 0.01f,
        currentlyObstructed = false,
        pollLatencyUs = 1200L,
        bridgeRttMs = 40L,
        speedMph = 45f,
        latitude = 28.5 + i * 0.0002,
        longitude = -81.3 - i * 0.0002,
        hasFix = true,
    )

    private fun point(i: Int) = RoutePoint(28.5 + i * 0.0002, -81.3 - i * 0.0002, 45f, false, t0 + i * 500L)

    private fun incident(i: Int) = OutageIncident(
        id = "inc-$i", timestampUtcMs = t0 + i * 500L, triggerReasons = listOf("link_lost"),
        latitude = 28.5, longitude = -81.3, gpsAccuracyM = 4f, speedMph = 45f,
        dominantWedgeIndex = null, dominantWedgeLabel = null, dominantWedgeFraction = null,
        dropPercent = 100f, latencyMs = null, starlinkConnected = false, deadZone = true,
        route = InferenceRoute.ON_DEVICE_NANO, engine = "deterministic-fallback", routeReason = "test",
        inferenceLatencyMs = 1, estimatedCostUsd = 0.0, driverBrief = "test", toolCalls = emptyList(),
    )

    @Test
    fun roundTrip_samplesPointsIncidents() {
        val log = SessionLog(tmp.root)
        val id = log.begin(t0)
        repeat(20) { log.appendSample(sample(it, connected = it != 7)) }
        repeat(10) { log.appendPoint(point(it)) }
        log.appendIncident(incident(7))
        log.end(t0 + 20_000)

        val loaded = SessionLog(tmp.root).load(id)!!
        assertEquals(t0, loaded.info.startMs)
        assertEquals(t0 + 20_000, loaded.info.stopMs)
        assertFalse(loaded.info.recovered)
        assertEquals((0 until 20).map { sample(it, connected = it != 7) }, loaded.samples)
        assertEquals((0 until 10).map { point(it) }, loaded.points)
        assertEquals(listOf("inc-7"), loaded.incidents.map { it.id })
    }

    @Test
    fun appKilledMidDrive_isRecoveredAndStoppedAtLastSample() {
        val log = SessionLog(tmp.root)
        val id = log.begin(t0)
        repeat(30) { log.appendSample(sample(it)) }
        log.flushIfDue(t0 + 30_500)
        // Process death: no end(), a fresh instance on the next app start.
        val restarted = SessionLog(tmp.root)
        val recovered = restarted.recoverUnfinished()
        assertEquals(1, recovered.size)
        assertEquals(id, recovered[0].id)
        assertEquals(sample(29).timestampMs, recovered[0].stopMs)
        assertTrue(recovered[0].recovered)
        val listed = restarted.list().single()
        assertEquals(sample(29).timestampMs, listed.stopMs)
        assertTrue(listed.recovered)
        assertEquals(30, restarted.load(id)!!.samples.size)
        // Idempotent: a second start does not add another stop.
        assertTrue(SessionLog(tmp.root).recoverUnfinished().isEmpty())
    }

    @Test
    fun recordsReachDiskOnlyAfterFlushInterval() {
        val log = SessionLog(tmp.root, flushIntervalMs = 30_000)
        val id = log.begin(t0)
        log.appendSample(sample(1))
        log.flushIfDue(t0 + 3_500) // too soon (interval is 30 s)
        assertEquals(0, SessionLog(tmp.root).load(id)!!.samples.size)
        log.flushIfDue(t0 + 30_500)
        assertEquals(1, SessionLog(tmp.root).load(id)!!.samples.size)
    }

    @Test
    fun appKilledMidSession_recoversAllIncidentsAndFinalizes() {
        val log = SessionLog(tmp.root)
        val id = log.begin(t0)
        repeat(8) { log.appendSample(sample(it)) }
        log.appendIncident(incident(3))
        log.appendIncident(incident(7))
        // Simulate a crash mid-write of a later sample: no flush(), no end(), torn last line.
        java.io.File(tmp.root, "$id.jsonl").appendText("{\"t\":\"s\",\"ts\":12")

        val restarted = SessionLog(tmp.root)
        val recovered = restarted.recoverUnfinished()
        assertEquals(1, recovered.size)
        assertEquals(id, recovered[0].id)
        assertTrue(recovered[0].recovered)
        assertNotNull(recovered[0].stopMs)
        val loaded = restarted.load(id)!!
        assertEquals(listOf("inc-3", "inc-7"), loaded.incidents.map { it.id })
        assertTrue(loaded.info.recovered)
        assertEquals(incident(7).timestampUtcMs, loaded.info.stopMs)
        // A second start must not append another stop.
        assertTrue(SessionLog(tmp.root).recoverUnfinished().isEmpty())
    }

    @Test
    fun samplesAfterLastFlushMayBeLost_butIncidentsAreNot() {
        val log = SessionLog(tmp.root, flushIntervalMs = 30_000)
        val id = log.begin(t0)
        log.appendSample(sample(1))
        log.flushIfDue(t0 + 30_500) // sample 1 is on disk
        log.appendSample(sample(2)) // still in the 30 s buffer
        log.appendIncident(incident(3)) // fsynced immediately (also persists sample 2 as a side effect)
        log.appendSample(sample(4)) // after the last flush; may be lost on a crash
        // Process death: no flush(), no end(). Keep `log` alive so its writer is not finalized.

        val restarted = SessionLog(tmp.root)
        val recovered = restarted.recoverUnfinished()
        assertEquals(1, recovered.size)
        assertTrue(recovered[0].recovered)
        val loaded = restarted.load(id)!!
        assertEquals(listOf("inc-3"), loaded.incidents.map { it.id })
        assertTrue(loaded.samples.any { it.timestampMs == sample(1).timestampMs })
        assertFalse(
            "sample recorded after the last fsync must not be required on disk",
            loaded.samples.any { it.timestampMs == sample(4).timestampMs },
        )
        assertNotNull(loaded.info.stopMs)
    }

    @Test
    fun tornLastLine_isIgnored() {
        val log = SessionLog(tmp.root)
        val id = log.begin(t0)
        repeat(5) { log.appendSample(sample(it)) }
        log.flush()
        java.io.File(tmp.root, "$id.jsonl").appendText("{\"t\":\"s\",\"ts\":12")
        val r = SessionLog(tmp.root)
        val recovered = r.recoverUnfinished()
        assertEquals(1, recovered.size)
        assertTrue(recovered[0].recovered)
        val loaded = r.load(id)!!
        assertEquals(5, loaded.samples.size)
        assertEquals(sample(4).timestampMs, loaded.info.stopMs)
        assertTrue(loaded.info.recovered)
        assertTrue(SessionLog(tmp.root).recoverUnfinished().isEmpty())
    }

    @Test
    fun keepsOnlyLastSessions_newestFirst() {
        val log = SessionLog(tmp.root, keep = 3)
        for (k in 0 until 5) {
            log.begin(t0 + k * 100_000L)
            log.appendSample(sample(k))
            log.end(t0 + k * 100_000L + 50_000)
        }
        val list = log.list()
        assertEquals(3, list.size)
        assertEquals(listOf(4, 3, 2).map { "session_${t0 + it * 100_000L}" }, list.map { it.id })
    }

    @Test
    fun activeSession_listsWithoutStop_andLoadsLive() {
        val log = SessionLog(tmp.root)
        val id = log.begin(t0)
        log.appendSample(sample(1))
        assertNull(log.list().single().stopMs)
        val live = log.load(id)!!
        assertNull(live.info.stopMs)
        assertEquals(1, live.samples.size)
        assertTrue(log.recoverUnfinished().isEmpty()) // never closes the one still recording
    }

    @Test
    fun mergePrefersDisk_fallsBackToMemory() {
        val disk = (0 until 10).map { sample(it) }
        val mem = (0 until 4).map { sample(it) }
        val merged = StarPulseViewModel.mergeSessionData(disk, emptyList(), listOf(incident(1)), mem, listOf(point(1)), listOf(incident(1), incident(2)), t0)
        assertEquals(10, merged.samples.size)
        assertEquals(1, merged.trail.points.size) // disk had no points: memory used
        assertEquals(listOf("inc-1", "inc-2"), merged.incidents.map { it.id })
        val noDisk = StarPulseViewModel.mergeSessionData(null, null, null, mem, emptyList(), emptyList(), t0)
        assertEquals(4, noDisk.samples.size)
    }

    @Test
    fun sourceNote_isHonestAboutOfflineAndBridge() {
        assertNull(StarPulseViewModel.reportSourceNote(online = true, bridgeReached = true, recovered = false))
        val n = StarPulseViewModel.reportSourceNote(online = false, bridgeReached = false, recovered = true)!!
        assertTrue(n.contains("map tiles unavailable offline"))
        assertTrue(n.contains("phone's saved log"))
        assertTrue(n.contains("Recovered after app closed"))
        assertNotNull(n)
    }
}
