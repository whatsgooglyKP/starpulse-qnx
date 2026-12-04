package com.starpulse.qnx.report

import com.starpulse.qnx.ai.InferenceRoute
import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.route.RoutePoint
import com.starpulse.qnx.route.RouteTrail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Builder tests use fixture inputs that exist only in this test source set.
 * None of these figures are shipped in the application.
 */
class BlackBoxReportBuilderTest {

    @Test
    fun percentile_isLinearBetweenSortedValues() {
        assertNull(BlackBoxParsers.percentile(emptyList(), 50.0))
        assertEquals(7f, BlackBoxParsers.percentile(listOf(7f), 95.0))
        val v = listOf(10f, 20f, 30f, 40f, 50f)
        assertEquals(10f, BlackBoxParsers.percentile(v, 0.0))
        assertEquals(30f, BlackBoxParsers.percentile(v, 50.0))
        assertEquals(50f, BlackBoxParsers.percentile(v, 100.0))
        assertEquals(48f, BlackBoxParsers.percentile(v, 95.0)!!, 0.01f)
    }

    @Test
    fun prefersQnxCaptureAndEvents_andLabelsSources() {
        val report = BlackBoxReportBuilder.build(
            generatedAtMs = T0 + 60_000,
            remote = RemoteCapture(
                captureJsonl = CAPTURE,
                eventsJson = EVENTS,
                metricsJson = METRICS,
            ),
            phoneSamples = emptyList(),
            trail = trail(),
            phoneIncidents = listOf(phoneIncident(T0 + 8_000, linkLost = false)),
        )

        assertEquals(2, report.outageAreas.size)
        assertEquals(5, report.incidents.size)
        assertEquals("Link lost", report.incidents[1].type)
        assertNotNull(report.incidents[1].durationMs)
        assertEquals(SOURCE_EVENTS, report.incidents[0].source)
        assertTrue(report.sourcesUsed.contains(BlackBoxReport.SOURCE_QNX_CAPTURE))
        assertTrue(report.sourcesUsed.contains(BlackBoxReport.SOURCE_QNX_EVENTS))
        assertTrue(report.sourcesUsed.contains(BlackBoxReport.SOURCE_QNX_METRICS))

        val last = report.lastKnownPosition!!
        assertEquals(40.7210, last.latitude, 1e-6)
        assertEquals(-74.0010, last.longitude, 1e-6)
        assertEquals(BlackBoxReport.SOURCE_QNX_CAPTURE, last.source)

        assertEquals(T0 + 8_000, report.lastGoodLinkMs)
        val dropped = report.connectionDropped!!
        assertEquals(40.7210, dropped.latitude, 1e-6) // most recent outage start
        assertNull(report.connectionRestored) // most recent area still down
        assertTrue(report.outageAreas.last().stillDown)
        assertEquals(T0 + 3_000, report.outageAreas[0].startMs)
        assertEquals(T0 + 5_000, report.outageAreas[0].endMs)
        assertEquals(2_000L, report.outageAreas[0].durationMs)

        assertEquals(18f, report.session.speedMinMph)
        assertEquals(50f, report.session.speedMaxMph)
        assertNotNull(report.session.pingP50Ms)
        assertNotNull(report.session.pingP95Ms)
        assertEquals(250L, report.qnx.pollIntervalMs)
        assertEquals(BlackBoxReport.SOURCE_QNX_METRICS, report.qnx.pollIntervalSource)
        assertEquals("SCHED_FIFO", report.qnx.schedPolicy)
    }

    @Test
    fun fallsBackToPhoneSessionWhenCaptureMissing() {
        val samples = listOf(
            sample(T0, connected = true, ping = 20f, drop = 0.01f, obst = 0.02f, speed = 30f, lat = 1.0, lon = 2.0),
            sample(T0 + 1_000, connected = false, ping = null, drop = null, obst = null, speed = 28f, lat = 1.001, lon = 2.001),
            sample(T0 + 3_000, connected = true, ping = 24f, drop = 0.0f, obst = 0.0f, speed = 32f, lat = 1.002, lon = 2.002),
        )
        val report = BlackBoxReportBuilder.build(
            generatedAtMs = T0 + 4_000,
            remote = RemoteCapture(captureError = "HTTP 404 (no capture or path not served yet)"),
            phoneSamples = samples,
            trail = RouteTrail(
                points = listOf(
                    RoutePoint(1.0, 2.0, 30f, false, T0),
                    RoutePoint(1.002, 2.002, 32f, false, T0 + 3_000),
                ),
                distanceMiles = 0.16,
                startedAtMs = T0,
            ),
            phoneIncidents = listOf(
                phoneIncident(T0 + 1_000, linkLost = true, lat = 1.001, lon = 2.001, mph = 28f),
                phoneIncident(T0 + 1_500, linkLost = false, lat = 1.0015, lon = 2.0015, mph = 29f),
            ),
        )
        assertEquals(2, report.incidents.size)
        assertEquals(BlackBoxReport.SOURCE_PIXEL_INCIDENTS, report.incidents[0].source)
        assertEquals(1, report.outageAreas.size)
        assertEquals(BlackBoxReport.SOURCE_PIXEL_SESSION, report.outageAreas[0].source)
        assertEquals(T0 + 1_000, report.outageAreas[0].startMs)
        assertEquals(T0 + 3_000, report.outageAreas[0].endMs)
        assertEquals(2_000L, report.outageAreas[0].durationMs)
        assertFalse(report.outageAreas[0].stillDown)
        assertEquals(T0 + 3_000, report.lastGoodLinkMs)
        assertNotNull(report.connectionDropped)
        assertNotNull(report.connectionRestored)
        assertEquals(0.16, report.session.distanceMiles!!, 1e-6)
        assertEquals(BlackBoxReport.SOURCE_PIXEL_POLL, report.qnx.pollIntervalSource)
        assertEquals(500L, report.qnx.pollIntervalMs)
        assertTrue(report.notes.any { it.contains("/capture") })
        assertTrue(report.toJson().getString("disclaimer").contains("not an emergency"))
    }

    @Test
    fun hasReportableData_requiresRealInput() {
        assertFalse(
            BlackBoxReportBuilder.hasReportableData(
                remote = RemoteCapture(),
                phoneSamples = emptyList(),
                trail = RouteTrail(startedAtMs = T0),
                phoneIncidents = emptyList(),
            ),
        )
        assertTrue(
            BlackBoxReportBuilder.hasReportableData(
                phoneIncidents = listOf(phoneIncident(T0, linkLost = true)),
            ),
        )
    }

    @Test
    fun parseNestedObstructionAndMissingConnected() {
        val line = """{"capture":"starpulse_drive","unix_ms":$T0,"starlink":{"connected":true,"obstruction":{"currently_obstructed":true,"fraction_obstructed":0.25}},"vehicle":{"lat":10.0,"lon":20.0,"spd_mph":12}}"""
        val ticks = BlackBoxParsers.parseCaptureJsonl(line)
        assertEquals(1, ticks.size)
        assertEquals(true, ticks[0].connected)
        assertEquals(true, ticks[0].currentlyObstructed)
        assertEquals(0.25f, ticks[0].fractionObstructed)
        assertEquals(10.0, ticks[0].latitude!!, 0.0)
        assertEquals(12f, ticks[0].speedMph)
    }

    companion object {
        const val T0 = 1_700_000_000_000L
        const val SOURCE_EVENTS = BlackBoxReport.SOURCE_QNX_EVENTS

        // Five 1-second ticks: live, live, down, down, up, live-at-new-fix, down (still down).
        val CAPTURE = """
            {"capture":"starpulse_drive","unix_ms":${T0},"starlink":{"connected":true,"pop_ping_latency_ms":20,"pop_ping_drop_rate":0.0,"fraction_obstructed":0.0},"vehicle":{"lat":40.7200,"lon":-74.0000,"speed_mph":40}}
            {"capture":"starpulse_drive","unix_ms":${T0 + 1000},"starlink":{"connected":true,"pop_ping_latency_ms":22,"pop_ping_drop_rate":0.01,"fraction_obstructed":0.0},"vehicle":{"lat":40.7202,"lon":-74.0002,"speed_mph":50}}
            {"capture":"starpulse_drive","unix_ms":${T0 + 3000},"starlink":{"connected":false},"vehicle":{"lat":40.7204,"lon":-74.0004,"speed_mph":38}}
            {"capture":"starpulse_drive","unix_ms":${T0 + 4000},"starlink":{"connected":false},"vehicle":{"lat":40.7206,"lon":-74.0006,"speed_mph":18}}
            {"capture":"starpulse_drive","unix_ms":${T0 + 5000},"starlink":{"connected":true,"pop_ping_latency_ms":30,"pop_ping_drop_rate":0.0,"fraction_obstructed":0.1},"vehicle":{"lat":40.7208,"lon":-74.0008,"speed_mph":33}}
            {"capture":"starpulse_drive","unix_ms":${T0 + 8000},"starlink":{"connected":true,"pop_ping_latency_ms":28,"pop_ping_drop_rate":0.0,"fraction_obstructed":0.0},"vehicle":{"lat":40.7209,"lon":-74.0009,"speed_mph":34}}
            {"capture":"starpulse_drive","unix_ms":${T0 + 9000},"starlink":{"connected":false},"vehicle":{"lat":40.7210,"lon":-74.0010,"speed_mph":31}}
        """.trimIndent()

        val EVENTS = """
            [
              {"event":"SKY_OBSTRUCTION","unix_ms":${T0 + 500},"vehicle":{"lat":40.7201,"lon":-74.0001,"speed_mph":41}},
              {"event":"STARLINK_DROP","unix_ms":${T0 + 3000},"vehicle":{"lat":40.7204,"lon":-74.0004,"speed_mph":38}},
              {"event":"HIGH_PACKET_LOSS","unix_ms":${T0 + 3100},"vehicle":{"lat":40.7204,"lon":-74.0004,"speed_mph":38}},
              {"event":"LATENCY_SPIKE","unix_ms":${T0 + 5200},"vehicle":{"lat":40.7208,"lon":-74.0008,"speed_mph":33}},
              {"event":"STARLINK_DROP","unix_ms":${T0 + 9000},"vehicle":{"lat":40.7210,"lon":-74.0010,"speed_mph":31}}
            ]
        """.trimIndent()

        const val METRICS =
            """{"service":"starpulse_outage_monitor","tick_count":1024,"period_ms":250,"sched_policy":"SCHED_FIFO","sched_priority":18}"""

        fun trail(): RouteTrail = RouteTrail(
            points = listOf(
                RoutePoint(40.7200, -74.0000, 40f, false, T0),
                RoutePoint(40.7210, -74.0010, 31f, false, T0 + 9_000),
            ),
            distanceMiles = 0.08,
            startedAtMs = T0,
        )

        fun sample(
            t: Long,
            connected: Boolean?,
            ping: Float?,
            drop: Float?,
            obst: Float?,
            speed: Float?,
            lat: Double?,
            lon: Double?,
        ) = SessionSample(
            timestampMs = t,
            connected = connected,
            pingMs = ping,
            dropRate = drop,
            fractionObstructed = obst,
            currentlyObstructed = obst != null && obst > 0f,
            pollLatencyUs = 800,
            bridgeRttMs = 12,
            speedMph = speed,
            latitude = lat,
            longitude = lon,
            hasFix = lat != null,
        )

        fun phoneIncident(
            t: Long,
            linkLost: Boolean,
            lat: Double? = 40.72,
            lon: Double? = -74.0,
            mph: Float? = 30f,
        ) = OutageIncident(
            id = "t$t",
            timestampUtcMs = t,
            triggerReasons = if (linkLost) listOf("starlink_link_lost (connected -> false)")
            else listOf("currently_obstructed"),
            latitude = lat,
            longitude = lon,
            gpsAccuracyM = 5f,
            speedMph = mph,
            dominantWedgeIndex = null,
            dominantWedgeLabel = null,
            dominantWedgeFraction = null,
            dropPercent = if (linkLost) null else 0f,
            latencyMs = 20f,
            starlinkConnected = !linkLost,
            deadZone = false,
            route = InferenceRoute.ON_DEVICE_NANO,
            engine = "deterministic-fallback",
            routeReason = "test fixture",
            inferenceLatencyMs = 10,
            estimatedCostUsd = 0.0,
            driverBrief = "fixture",
            toolCalls = emptyList(),
        )
    }
}
