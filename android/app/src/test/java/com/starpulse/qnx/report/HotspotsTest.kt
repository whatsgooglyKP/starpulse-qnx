package com.starpulse.qnx.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** TEST DATA only: synthetic ticks along a straight line; nothing here ships. */
class HotspotsTest {

    private val tz = TimeZone.getTimeZone("America/New_York")
    private val t0 = 1_796_483_100_000L // Fri Dec 5 2026 10:05 EST

    private fun tick(t: Long, lat: Double, connected: Boolean = true, ping: Float = 35f, loss: Float = 0f, obs: Float = 0.002f, state: String? = null) =
        ReportTick(t, connected, ping, loss, obs, obs >= 0.05f, null, null, 40f, lat, -81.68, "test", state)

    /** A drive heading north 0.0001°/tick (~11 m per second); [bad] maps tick index -> modifier. */
    private fun drive(id: String, start: Long, bad: (Int, Long, Double) -> ReportTick?): DriveIncidents {
        val ticks = (0 until 600).map { i ->
            val t = start + i * 1_000L
            val lat = 28.80 + i * 0.0001
            bad(i, t, lat) ?: tick(t, lat)
        }
        val inc = Hotspots.incidents(id, DriveAnalysis.detectDrops(ticks), ticks)
        return DriveIncidents(id, start, inc, ticks.map { LatLon(it.latitude!!, it.longitude!!) }, ticks)
    }

    @Test
    fun classifiesByDishCauseFirst_thenMeasuredObstruction() {
        val d = drive("a", t0) { i, t, lat ->
            when (i) {
                in 100..104 -> tick(t, lat, connected = false, state = "NO_SCHEDULE")       // dish says network side
                in 200..202 -> tick(t, lat, connected = false, obs = 0.20f)                // obstruction rose
                in 300..309 -> tick(t, lat, connected = false, obs = 0.001f)               // clear sky
                in 400..402 -> tick(t, lat, connected = false, obs = 0.30f, state = "OBSTRUCTED")
                else -> null
            }
        }
        val links = d.incidents.filter { it.drop.metric == DropMetric.LINK }
        assertEquals(4, links.size)
        assertEquals(SkyClass.CLEAR_SKY, links[0].skyClass); assertEquals("dish cause", links[0].classBasis); assertEquals("NO_SCHEDULE", links[0].dishCause)
        assertEquals(SkyClass.OBSTRUCTION, links[1].skyClass); assertEquals("measured obstruction", links[1].classBasis)
        assertEquals(SkyClass.CLEAR_SKY, links[2].skyClass)
        assertEquals(SkyClass.OBSTRUCTION, links[3].skyClass); assertEquals("OBSTRUCTED", links[3].dishCause)
        // An obstruction run overlapping a link drop is the same event, not a second incident.
        assertTrue(d.incidents.none { it.drop.metric == DropMetric.OBSTRUCTION })
    }

    @Test
    fun clustersWithin200m_scoresAndRanksClearSkyFirst() {
        // Clear-sky burst: three link drops ~45 m apart. Tree spot: one short drop with obstruction 40 s later... far away.
        val d = drive("a", t0) { i, t, lat ->
            when (i) {
                in 100..101, in 104..105, in 108..112 -> tick(t, lat, connected = false)
                in 500..501 -> tick(t, lat, connected = false, obs = 0.25f)
                else -> null
            }
        }
        val spots = Hotspots.cluster(listOf(d), tz)
        assertEquals(2, spots.size)
        val clear = spots[0]
        assertEquals(1, clear.number)
        assertEquals(SkyClass.CLEAR_SKY, clear.cls)
        assertEquals(3, clear.incidents.size)
        assertEquals(1.0, clear.recurrence, 1e-9) // 1 of 1 drives, 1 time of day
        val expected = clear.incidents.sumOf { 4 * 1.0 * (1 + (it.drop.durationMs!! / 10_000.0)) }
        assertEquals(expected, clear.score, 1e-6)
        assertEquals(SkyClass.OBSTRUCTION, spots[1].cls)
        assertEquals(1.0, spots[1].treeShare, 1e-9)
        assertEquals("1 drive, low confidence", clear.confidence)

        clear.place = "Test Rd"
        val why = Hotspots.why(clear)
        assertTrue(why, why.startsWith("It had 3 outages within 13 seconds on the 1 drive recorded here"))
        assertTrue(why, why.contains("not the mount"))
        val math = Hotspots.math(clear)
        assertTrue(math, math.startsWith(String.format(java.util.Locale.US, "Risk score %.1f = ", clear.score)))
        assertTrue(math, math.contains("recurrence 1.00 (1 of 1 drives, 1 time of day)") && math.contains("class: clear-sky"))
        val treeMath = Hotspots.math(spots[1])
        assertTrue(treeMath, treeMath.contains("sky 0.3") && treeMath.contains("tree share 100%"))
    }

    @Test
    fun recurrenceAcrossDrivesAndTimesOfDay_multipliesScore_andUsesDistance() {
        val bad: (Int, Long, Double) -> ReportTick? = { i, t, lat -> if (i in 100..104) tick(t, lat, connected = false) else null }
        val morning = drive("a", t0, bad)
        val afternoon = drive("b", t0 + 5 * 3_600_000L, bad) // 3:05 PM
        val one = Hotspots.cluster(listOf(morning), tz).first()
        val two = Hotspots.cluster(listOf(morning, afternoon), tz).first()
        assertEquals(2, two.drivesHit)
        assertEquals(listOf("morning", "afternoon"), two.timesOfDay)
        // (0.5 + 0.5 × 2/2) × (1 + 0.5) × (1 + 0.25) = 1.875
        assertEquals(1.875, two.recurrence, 1e-9)
        assertEquals(one.points * 2 * 1.875, two.score, 1e-6)
        assertNull(two.spanMs)
        assertEquals("2 drives, repeated", two.confidence)
        assertTrue(Hotspots.densityText(two), Hotspots.densityText(two).matches(Regex("It had 2 outages within \\d+ ft on 2 of 2 drives")))
    }

    @Test
    fun drivesThatPassedButMissed_lowerRecurrence() {
        val hit = drive("a", t0) { i, t, lat -> if (i in 100..104) tick(t, lat, connected = false) else null }
        val clean = drive("b", t0 + 86_400_000L) { _, _, _ -> null }
        val h = Hotspots.cluster(listOf(hit, clean), tz).first()
        assertEquals(1, h.drivesHit)
        assertEquals(2, h.drivesPassed)
        assertEquals(0.75, h.recurrence, 1e-9)
        assertEquals("1 of 2 drives, not repeated yet", h.confidence)
    }
}
