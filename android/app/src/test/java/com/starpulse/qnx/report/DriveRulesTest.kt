package com.starpulse.qnx.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveRulesTest {

    private fun drop(m: DropMetric, durMs: Long? = 10_000L, peak: Float? = null, obst: Float? = null, t: Long = 1_000L) =
        SignalDrop(m, t, durMs?.let { t + it }, durMs, 28.9, 98.32, peak, obst, 40f, false, "test")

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
        val out = DriveRules.nextDrive(facts(obstAvg = 6f, obstMax = 18f), "Test Highway, Test Town")
        assertTrue(out.any { it.contains("dish mount") && it.contains("18%") && it.contains("Test Highway, Test Town") })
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
        val (f, more) = DriveRules.findings(listOf(link, obst, shortPing), null) { "Test Highway, Test Town" }
        assertEquals(0, more)
        assertEquals(2, f.size)
        assertEquals(
            "Near Test Highway, Test Town, the dish was disconnected for 42 s while obstruction rose to 18%. " + DriveRules.FLAG_SENTENCE,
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
    fun recommendations_thinData_leadsWithRedriveAtOtherTime_andNeverExtendsCorridor() {
        val tz = java.util.TimeZone.getTimeZone("America/New_York")
        val t0 = 1_796_483_100_000L // Fri Dec 5 2026 10:05 EST (morning)
        val route = (0..100).map { LatLon(28.80 + it * 0.002, 98.32) }
        val ticks = route.mapIndexed { i, p ->
            ReportTick(t0 + i * 1_000L, i !in 40..47, 35f, 0f, 0.002f, false, null, null, 38f, p.lat, p.lon, "test")
        }
        val drops = DriveAnalysis.detectDrops(ticks)
        val inc = Hotspots.incidents("d1", drops, ticks)
        val drive = DriveIncidents("d1", t0, inc, route, ticks)
        val spots = Hotspots.cluster(listOf(drive), tz).onEach { it.place = "Test Rd" }
        val hubs = HubSites.evaluate(listOf(drive), tz)
        val out = DriveRules.recommendations(spots, 1, route, inc, hubs, facts(), tz) { "Test Rd" }
        assertTrue(out.isNotEmpty() && out.size <= DriveRules.MAX_RECS)
        assertTrue(out[0].text, out[0].text.startsWith("Not enough data yet (1 drive): re-drive the same route"))
        assertTrue(out[0].text.contains("afternoon or evening"))
        assertTrue(out[0].text.contains("(28.8"))
        assertTrue(out.none { it.text.contains("continue about") || it.text.contains("Extend the corridor") })
        assertTrue(out[0].why!!.contains("1 drive, low confidence"))
    }

    @Test
    fun at_formatsNameAndFiveDecimals() {
        assertEquals("Test Road, Test Town (28.85712, 98.31466)", DriveRules.at("Test Road, Test Town", LatLon(28.857123, 98.314659)))
        assertEquals("(28.85712, 98.31466)", DriveRules.at("28.85712, 98.31466", LatLon(28.857123, 98.314659)))
    }

    @Test
    fun timeOfDay() {
        assertEquals("in the afternoon or evening", DriveRules.otherTimeOfDay(8))
        assertEquals("in the morning or evening", DriveRules.otherTimeOfDay(13))
        assertEquals("in the morning or midday", DriveRules.otherTimeOfDay(20))
    }

    @Test
    fun nominatimParse() {
        val o = org.json.JSONObject("""{"name":"","address":{"road":"Test Highway","town":"Test Town","county":"Test County"}}""")
        assertEquals("Test Highway, Test Town", NominatimRoadNamer.parse(o))
        assertEquals("28.8528,98.3149", NominatimRoadNamer.key(28.852812, 98.314851))
        val c = org.json.JSONObject("""{"address":{"road":"Test Highway","county":"Test County","ISO3166-2-lvl4":"US-FL"}}""")
        assertEquals("Test County, FL", NominatimRoadNamer.county(c))
        assertEquals(null, NominatimRoadNamer.county(org.json.JSONObject("""{"address":{"road":"Test Highway"}}""")))
    }
}
