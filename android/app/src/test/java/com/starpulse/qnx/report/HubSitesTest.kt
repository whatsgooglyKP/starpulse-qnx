package com.starpulse.qnx.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** TEST DATA only. */
class HubSitesTest {

    private val tz = TimeZone.getTimeZone("America/New_York")
    private val t0 = 1_796_483_100_000L

    @Test
    fun wilsonLowerBound_knownValues() {
        assertEquals(0.0, HubSites.wilsonLower(0, 0), 0.0)
        // 10/10 at 95%: n/(n+z²) = 10/13.8416 = 0.7225
        assertEquals(0.7225, HubSites.wilsonLower(10, 10), 1e-3)
        // 81/100 → 0.7222 (textbook value)
        assertEquals(0.7222, HubSites.wilsonLower(81, 100), 1e-3)
        assertTrue(HubSites.wilsonLower(1000, 1000) > HubSites.wilsonLower(100, 100))
    }

    private fun cleanDrive(id: String, start: Long, ping: Float = 35f): DriveIncidents {
        val ticks = (0 until 300).map { i ->
            ReportTick(start + i * 1_000L, true, ping, 0f, 0.001f, false, null, null, 40f, 28.80 + i * 0.0001, 98.32, "test")
        }
        return DriveIncidents(id, start, emptyList(), ticks.map { LatLon(it.latitude!!, it.longitude!!) }, ticks)
    }

    @Test
    fun aggregatesIntoAlignedGridCells() {
        val a = cleanDrive("a", t0)
        val b = cleanDrive("b", t0 + 86_400_000L)
        val cells = HubSites.aggregate(listOf(a, b), tz)
        assertTrue(cells.size in 7..10) // 3.3 km of road / 400 m cells
        val c = cells.values.maxByOrNull { it.samples }!!
        assertEquals(2, c.drives.size)
        assertEquals(c.samples, c.clean)
        assertEquals(1.0, c.connectedFraction!!, 0.0)
        assertEquals(HubSites.cellOf(28.8, 98.32), HubSites.cellOf(28.8000001, 98.3199999))
    }

    @Test
    fun gating_oneDriveIsProvisional_twoDrivesCanBeCandidate() {
        val one = HubSites.evaluate(listOf(cleanDrive("a", t0)), tz)
        assertTrue(one.candidates.isEmpty())
        assertTrue(one.provisional.isNotEmpty())
        val z = one.provisional.first()
        assertFalse(z.candidate)
        assertEquals(1.0 / 3, z.driveFactor, 1e-9)
        assertTrue(ReportSections.hubStatus(one).startsWith("Not enough data yet: based on 1 drive."))
        assertTrue(z.math.startsWith("Suitability "))
        assertTrue(z.why, z.why.startsWith("Held a clean link for ") && z.why.contains("on 1 drive so far"))

        val two = HubSites.evaluate(listOf(cleanDrive("a", t0), cleanDrive("b", t0 + 5 * 3_600_000L)), tz)
        assertTrue(two.candidates.isNotEmpty())
        val c = two.candidates.first()
        assertEquals(2, c.drives)
        assertEquals(c.lowerBound * 2.0 / 3, c.score, 1e-9)
    }

    @Test
    fun highPingStretchNeverQualifies() {
        val r = HubSites.evaluate(listOf(cleanDrive("a", t0, ping = 140f), cleanDrive("b", t0 + 86_400_000L, ping = 140f)), tz)
        assertTrue(r.candidates.isEmpty() && r.provisional.isEmpty())
        assertTrue(ReportSections.hubStatus(r).contains("no stretch held a clean link"))
    }

    @Test
    fun hubIntro_namesCountyOnlyWhenKnown() {
        assertTrue(ReportSections.hubIntro("Test County, FL").endsWith("e.g. across Test County, FL."))
        assertFalse(ReportSections.hubIntro(null).contains("Test County"))
        assertTrue(ReportSections.hubIntro(null).contains("could host free public Wi-Fi"))
    }
}
