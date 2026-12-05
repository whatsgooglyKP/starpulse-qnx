package com.starpulse.qnx.report

import com.starpulse.qnx.route.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsJumpFilterTest {

    private fun pt(i: Int, lat: Double, lon: Double = -81.68) = RoutePoint(lat, lon, 40f, false, 1_000_000L + i * 1_000L)

    @Test
    fun dropsSingleImpossibleJump() {
        // ~11 m/s north, with one fix 5 km to the north-west (would draw a straight line).
        val pts = (0 until 20).map { i -> if (i == 10) pt(i, 28.85, -81.72) else pt(i, 28.80 + i * 0.0001) }
        val out = GpsJumpFilter.filterPoints(pts)
        assertEquals(19, out.size)
        assertTrue(out.none { it.lon == -81.72 })
    }

    @Test
    fun dropsBadColdStartFix() {
        val pts = listOf(pt(0, 28.95, -81.90)) + (1 until 10).map { i -> pt(i, 28.80 + i * 0.0001) }
        val out = GpsJumpFilter.filterPoints(pts)
        assertEquals(9, out.size)
        assertTrue(out.none { it.lat == 28.95 })
    }

    @Test
    fun keepsRealFastDrivingAndJitter() {
        // 70 mph ≈ 31 m/s ≈ 0.00028°/s of latitude, plus stop-and-go jitter.
        val pts = (0 until 30).map { i -> pt(i, 28.80 + i * 0.00028) } + (30 until 40).map { i -> pt(i, 28.80 + 29 * 0.00028 + (i % 2) * 0.0003) }
        assertEquals(pts.size, GpsJumpFilter.filterPoints(pts).size)
    }

    @Test
    fun ticksKeepDishReadingButLosePosition() {
        val ticks = (0 until 10).map { i ->
            val lat = if (i == 5) 29.5 else 28.80 + i * 0.0001
            ReportTick(1_000L * i, true, 30f, 0f, 0f, false, null, null, 40f, lat, -81.68, "test")
        }
        val out = GpsJumpFilter.filterTicks(ticks)
        assertEquals(10, out.size)
        assertNull(out[5].latitude)
        assertEquals(30f, out[5].pingMs)
    }
}
