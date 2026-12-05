package com.starpulse.qnx.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveRulesTest {

    private fun drop(m: DropMetric, durMs: Long? = 10_000L, peak: Float? = null, obst: Float? = null, t: Long = 1_000L) =
        SignalDrop(m, t, durMs?.let { t + it }, durMs, 28.9, -81.68, peak, obst, 40f, false, "test")

    private fun facts(
        drops: List<SignalDrop> = emptyList(),
        ticks: Int = 100,
        gps: Int = 100,
        obstAvg: Float? = 1f,
        obstMax: Float? = 2f,
        qnx: Boolean = true,
        skew: Double? = null,
        miles: Double? = 12.0,
    ) = DriveFacts(drops, null, miles, ticks, gps, obstAvg, obstMax, qnx, skew, 9)

    @Test
    fun highObstruction_checksMountAndSkyView() {
        val out = DriveRules.nextDrive(facts(obstAvg = 6f, obstMax = 18f), "SR-19, Eustis")
        assertTrue(out.any { it.contains("dish mount") && it.contains("18%") && it.contains("SR-19, Eustis") })
    }

    @Test
    fun pingSpikes_noteTimeOfDayAndRepeat() {
        val out = DriveRules.nextDrive(facts(drops = listOf(drop(DropMetric.PING, peak = 212f))), null)
        assertTrue(out.any { it.contains("time of day") && it.contains("212 ms") && it.contains("once") })
    }

    @Test
    fun missingGps_checksLocationPermission() {
        assertTrue(DriveRules.nextDrive(facts(gps = 0), null).first().contains("Precise location"))
        assertTrue(DriveRules.nextDrive(facts(gps = 50), null).first().contains("50%"))
    }

    @Test
    fun phoneOnly_asksForQnxCapture_andSkewAdvice() {
        val out = DriveRules.nextDrive(facts(qnx = false, skew = 1500.0), null)
        assertTrue(out.any { it.contains("outage_monitor") })
        assertTrue(out.any { it.contains("1500 ms") })
    }

    @Test
    fun cleanDrive_saysNoDrops_andShortDriveAdvice() {
        val out = DriveRules.nextDrive(facts(miles = 1.2), null)
        assertTrue(out.any { it.startsWith("No signal drops") })
        assertTrue(out.any { it.contains("1.2 mi") })
    }

    @Test
    fun linkDrops_reportCountAndTotal() {
        val out = DriveRules.nextDrive(facts(drops = listOf(drop(DropMetric.LINK, 42_000L), drop(DropMetric.LINK, 8_000L))), null)
        assertTrue(out.any { it.contains("2 times") && it.contains("50 s") })
    }

    @Test
    fun findings_flagLongDisconnects_andFoldOverlappingObstruction() {
        val link = drop(DropMetric.LINK, 42_000L, obst = 18f, t = 10_000L)
        val obst = drop(DropMetric.OBSTRUCTION, 40_000L, peak = 18f, t = 11_000L)
        val shortPing = drop(DropMetric.PING, 1_000L, peak = 160f, t = 200_000L)
        val (f, more) = DriveRules.findings(listOf(link, obst, shortPing), null) { "SR-19, Eustis" }
        assertEquals(0, more)
        assertEquals(2, f.size)
        assertEquals(
            "Near SR-19, Eustis, the dish was disconnected for 42 s while obstruction rose to 18%. " + DriveRules.FLAG_SENTENCE,
            f[0].text,
        )
        assertTrue(f[0].flagged)
        assertTrue(!f[1].flagged && f[1].text.contains("160 ms"))
    }

    @Test
    fun findings_capAndCountTheRest() {
        val many = (0 until 10).map { drop(DropMetric.PING, 1_000L, peak = 170f, t = it * 60_000L) }
        val (f, more) = DriveRules.findings(many, null) { "X" }
        assertEquals(DriveRules.MAX_FINDINGS, f.size)
        assertEquals(5, more)
    }

    @Test
    fun whereNext_redrivesWorstAtOtherTime_andExtendsNearestEnd() {
        val route = (0..100).map { LatLon(28.80 + it * 0.002, -81.68) } // north, ~14 mi
        val worstPts = route.subList(90, 97)
        val worst = SegmentScore(0, 0L, 1L, worstPts, 0.5, 30.0, 0.0, 0.0, null, null, null, 90.0)
        val out = DriveRules.whereNext(route, worst, startHourLocal = 9, placeOf = { p -> String.format("%.3f", p.lat) })
        assertEquals(2, out.size)
        assertTrue(out[0].text.startsWith("Re-drive") && out[0].text.contains("afternoon or evening"))
        // Worst is near the end, so extend past the end, heading north.
        assertTrue(out[1].text.contains("north past") && out[1].text.contains("ended"))
        assertTrue(out[1].point!!.lat > route.last().lat)
        assertEquals(DriveRules.EXTEND_MILES, DriveAnalysis.milesBetween(route.last(), out[1].point!!), 0.05)
    }

    @Test
    fun timeOfDay() {
        assertEquals("in the afternoon or evening", DriveRules.otherTimeOfDay(8))
        assertEquals("in the morning or evening", DriveRules.otherTimeOfDay(13))
        assertEquals("in the morning or midday", DriveRules.otherTimeOfDay(20))
    }

    @Test
    fun nominatimParse() {
        val o = org.json.JSONObject("""{"name":"","address":{"road":"State Road 19","town":"Umatilla","county":"Lake County"}}""")
        assertEquals("State Road 19, Umatilla", NominatimRoadNamer.parse(o))
        assertEquals("28.8528,-81.6851", NominatimRoadNamer.key(28.852812, -81.685149))
    }
}
