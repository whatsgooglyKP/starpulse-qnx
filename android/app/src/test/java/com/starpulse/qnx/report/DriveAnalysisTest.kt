package com.starpulse.qnx.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveAnalysisTest {

    private fun tick(
        t: Long,
        connected: Boolean? = true,
        ping: Float? = 30f,
        drop: Float? = 0f,
        obst: Float? = 0.01f,
        lat: Double? = null,
        lon: Double? = null,
    ) = ReportTick(t, connected, ping, drop, obst, null, null, null, 40f, lat, lon, "test")

    /** Straight line north at ~0.0001 deg lat (~11 m) per 250 ms tick. */
    private fun line(n: Int, t0: Long = 1_000_000L, f: (Int) -> ReportTick.() -> ReportTick = { { this } }): List<ReportTick> =
        (0 until n).map { i -> tick(t0 + i * 250L, lat = 28.80 + i * 0.0001, lon = -81.68).let { f(i)(it) } }

    @Test
    fun linkDrop_hasDurationPlaceAndPeakObstruction() {
        val ticks = line(200) { i ->
            {
                when (i) {
                    in 100 until 140 -> copy(connected = false, fractionObstructed = if (i == 120) 0.18f else 0.06f)
                    else -> this
                }
            }
        }
        val drops = DriveAnalysis.detectDrops(ticks).filter { it.metric == DropMetric.LINK }
        assertEquals(1, drops.size)
        val d = drops.single()
        assertEquals(40 * 250L, d.durationMs)
        assertEquals(28.81, d.latitude!!, 1e-9)
        assertEquals(18f, d.obstructionPct!!, 1e-4f)
        assertTrue(!d.stillActive)
    }

    @Test
    fun linkDrop_beforeFirstConnectIsNotADrop() {
        val ticks = line(20) { i -> { if (i < 5) copy(connected = false) else this } }
        assertTrue(DriveAnalysis.detectDrops(ticks).none { it.metric == DropMetric.LINK })
    }

    @Test
    fun pingRuns_closeTogetherAreMerged_andPeakKept() {
        val ticks = line(100) { i ->
            {
                when (i) {
                    in 10..13 -> copy(pingMs = 180f)
                    in 16..18 -> copy(pingMs = 240f) // 0.75 s gap -> merged
                    in 60..61 -> copy(pingMs = 160f) // far away -> separate
                    else -> this
                }
            }
        }
        val pings = DriveAnalysis.detectDrops(ticks).filter { it.metric == DropMetric.PING }
        assertEquals(2, pings.size)
        assertEquals(240f, pings[0].peakValue!!, 0f)
        assertEquals((19 - 10) * 250L, pings[0].durationMs)
    }

    @Test
    fun stillActiveAtStop_isMarked() {
        val ticks = line(20) { i -> { if (i >= 15) copy(connected = false) else this } }
        val d = DriveAnalysis.detectDrops(ticks).single { it.metric == DropMetric.LINK }
        assertTrue(d.stillActive)
    }

    @Test
    fun attachPositions_usesNearestFixWithinGap() {
        val noGps = listOf(tick(1_000L), tick(50_000L))
        val fixes = listOf(tick(2_000L, lat = 28.9, lon = -81.7))
        val out = DriveAnalysis.attachPositions(noGps, fixes, maxGapMs = 10_000L)
        assertEquals(28.9, out[0].latitude!!, 0.0)
        assertNull(out[1].latitude)
    }

    // ------------------------------------------------------------ segment scoring

    @Test
    fun scoring_formulaIsTransparent() {
        // ~0.0001 deg/tick * 69 mi/deg = ~0.0069 mi/tick -> ~73 ticks per 0.5 mi window.
        val ticks = line(400) { i ->
            {
                when (i) {
                    in 200 until 240 -> copy(connected = false)            // 10 s disconnected
                    in 250 until 258 -> copy(pingMs = 200f)               // 2 s ping spike
                    else -> this
                }
            }
        }
        val segs = DriveAnalysis.scoreSegments(ticks)
        assertTrue(segs.size >= 4)
        val worst = DriveAnalysis.worst(segs)
        assertNotNull(worst)
        val expected = DriveAnalysis.W_DISCONNECT * worst!!.disconnectedSec +
            DriveAnalysis.W_PING * worst.pingSpikeSec +
            DriveAnalysis.W_LOSS * worst.lossSec +
            DriveAnalysis.W_OBSTRUCTION * (worst.obstructionAvgPct ?: 0.0)
        assertEquals(expected, worst.score, 1e-9)
        assertTrue(worst.disconnectedSec >= 5.0)
        // The worst window overlaps the disconnect (ticks 200-239).
        assertTrue(worst.startMs <= ticks[239].timestampMs && worst.endMs >= ticks[200].timestampMs)
        // Seconds are conserved across windows.
        assertEquals(10.0, segs.sumOf { it.disconnectedSec }, 1e-9)
        assertEquals(2.0, segs.sumOf { it.pingSpikeSec }, 1e-9)
        // Windows are about 0.5 mi each (the tail may be shorter).
        segs.dropLast(1).forEach { assertEquals(0.5, it.distanceMiles, 0.02) }
    }

    @Test
    fun scoring_cleanDriveHasNoWorst_butObstructionStillCounts() {
        val clean = line(300) { { copy(fractionObstructed = null) } }
        assertNull(DriveAnalysis.worst(DriveAnalysis.scoreSegments(clean)))
        val obstructed = line(300) { i -> { if (i > 150) copy(fractionObstructed = 0.2f) else copy(fractionObstructed = 0f) } }
        val w = DriveAnalysis.worst(DriveAnalysis.scoreSegments(obstructed))
        assertNotNull(w)
        assertEquals(DriveAnalysis.W_OBSTRUCTION * 20.0, w!!.score, 1e-3)
    }

    @Test
    fun scoring_noGpsMeansNoSegments() {
        val ticks = (0 until 50).map { tick(it * 250L) }
        assertTrue(DriveAnalysis.scoreSegments(ticks).isEmpty())
    }

    @Test
    fun scoring_relayGapIsCapped() {
        val ticks = listOf(
            tick(0L, connected = true, lat = 28.8, lon = -81.7),
            tick(1_000L, connected = false, lat = 28.8001, lon = -81.7),
            tick(61_000L, connected = true, lat = 28.8002, lon = -81.7), // 60 s relay gap
        )
        val s = DriveAnalysis.scoreSegments(ticks).single()
        assertEquals(DriveAnalysis.MAX_TICK_MS / 1000.0, s.disconnectedSec, 1e-9)
    }

    @Test
    fun projectAndBearing_roundTrip() {
        val a = LatLon(28.85, -81.68)
        val b = DriveAnalysis.project(a, 0.0, 2.0)
        assertEquals(2.0, DriveAnalysis.milesBetween(a, b), 0.01)
        assertEquals("north", DriveAnalysis.compass(DriveAnalysis.bearingDeg(a, b)))
    }
}
