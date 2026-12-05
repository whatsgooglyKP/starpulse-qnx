package com.starpulse.qnx.report

import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_BRIDGE
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_INCIDENTS
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_POLL
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_SESSION
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_TRAIL
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_QNX_CAPTURE
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_QNX_EVENTS
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_QNX_METRICS
import com.starpulse.qnx.route.RouteTrail

data class RemoteCapture(
    val captureJsonl: String? = null,
    val eventsJson: String? = null,
    val metricsJson: String? = null,
    val captureError: String? = null,
    val eventsError: String? = null,
    val metricsError: String? = null,
)

/**
 * Assembles a [BlackBoxReport] from real QNX logs (preferred) and Pixel session
 * data (fallback). Every section records which source supplied it. No mock values.
 */
object BlackBoxReportBuilder {

    fun build(
        generatedAtMs: Long,
        remote: RemoteCapture = RemoteCapture(),
        phoneSamples: List<SessionSample> = emptyList(),
        trail: RouteTrail = RouteTrail(),
        phoneIncidents: List<OutageIncident> = emptyList(),
        phonePollIntervalMs: Long = 500L,
    ): BlackBoxReport {
        val captureTicks = remote.captureJsonl?.let { BlackBoxParsers.parseCaptureJsonl(it) }.orEmpty()
        val qnxEvents = remote.eventsJson?.let { BlackBoxParsers.parseEventsJson(it) }.orEmpty()
        val metrics = remote.metricsJson?.let { BlackBoxParsers.parseMetrics(it) }
        val sessionTicks = BlackBoxParsers.ticksFromPhone(phoneSamples)
        val trailTicks = BlackBoxParsers.ticksFromTrail(trail)

        val sources = ArrayList<String>()
        val notes = ArrayList<String>()
        if (captureTicks.isNotEmpty()) sources += SOURCE_QNX_CAPTURE
        else remote.captureError?.let { notes += "QNX /capture not used: $it" }
        if (qnxEvents.isNotEmpty()) sources += SOURCE_QNX_EVENTS
        else remote.eventsError?.let { notes += "QNX /events not used: $it" }
        if (metrics != null) sources += SOURCE_QNX_METRICS
        else remote.metricsError?.let { notes += "QNX /metrics not used: $it" }
        if (sessionTicks.isNotEmpty()) sources += SOURCE_PIXEL_SESSION
        if (trail.points.isNotEmpty()) sources += SOURCE_PIXEL_TRAIL
        if (phoneIncidents.isNotEmpty()) sources += SOURCE_PIXEL_INCIDENTS

        val statTicks = captureTicks.ifEmpty { sessionTicks }
        val statSource = if (captureTicks.isNotEmpty()) SOURCE_QNX_CAPTURE else SOURCE_PIXEL_SESSION
        val locTicks = when {
            captureTicks.any { it.latitude != null } -> captureTicks
            trailTicks.isNotEmpty() -> trailTicks
            else -> sessionTicks
        }
        val locSource = when {
            captureTicks.any { it.latitude != null } -> SOURCE_QNX_CAPTURE
            trailTicks.isNotEmpty() -> SOURCE_PIXEL_TRAIL
            else -> SOURCE_PIXEL_SESSION
        }

        val lastFixTick = locTicks.lastOrNull { it.latitude != null && it.longitude != null }
        val lastKnown = lastFixTick?.let {
            GeoFix(it.latitude!!, it.longitude!!, it.timestampMs, it.speedMph, locSource)
        }

        val linkTicks = captureTicks.ifEmpty { sessionTicks }
        val linkSource = if (captureTicks.isNotEmpty()) SOURCE_QNX_CAPTURE else SOURCE_PIXEL_SESSION
        val lastGoodTick = linkTicks.lastOrNull { it.connected == true }
        val lastGoodLinkMs = lastGoodTick?.timestampMs
        val lastGoodLink = lastGoodTick?.let { tick ->
            if (tick.latitude != null && tick.longitude != null)
                GeoFix(tick.latitude, tick.longitude, tick.timestampMs, tick.speedMph, linkSource)
            else null
        }

        val areas = if (linkTicks.isNotEmpty()) {
            BlackBoxParsers.outageAreasFromTicks(linkTicks, linkSource)
        } else {
            areasFromLinkIncidents(
                if (qnxEvents.isNotEmpty()) BlackBoxParsers.incidentsFromQnx(qnxEvents)
                else BlackBoxParsers.incidentsFromPhone(phoneIncidents),
            )
        }

        val lastArea = areas.lastOrNull()
        val dropped = lastArea?.let { area ->
            if (area.startLatitude != null && area.startLongitude != null)
                GeoFix(area.startLatitude, area.startLongitude, area.startMs, area.speedMph, area.source)
            else null
        }
        val restored = lastArea?.let { area ->
            if (!area.stillDown && area.endLatitude != null && area.endLongitude != null)
                GeoFix(area.endLatitude, area.endLongitude, area.endMs, null, area.source)
            else null
        }
        if (lastArea?.stillDown == true) {
            notes += "Most recent outage area has no restore fix; the link was still down at the end of the record."
        }

        val pings = statTicks.mapNotNull { it.pingMs }
        val drops = statTicks.mapNotNull { it.dropRate }
        val obst = statTicks.mapNotNull { it.fractionObstructed }
        val speeds = (statTicks.mapNotNull { it.speedMph } + trail.points.mapNotNull { it.speedMph })
        val speedSource = when {
            statTicks.any { it.speedMph != null } -> statSource
            trail.points.any { it.speedMph != null } -> SOURCE_PIXEL_TRAIL
            else -> statSource
        }

        val times = buildList {
            captureTicks.firstOrNull()?.timestampMs?.let { add(it) }
            captureTicks.lastOrNull()?.timestampMs?.let { add(it) }
            sessionTicks.firstOrNull()?.timestampMs?.let { add(it) }
            sessionTicks.lastOrNull()?.timestampMs?.let { add(it) }
            if (trail.points.isNotEmpty()) {
                add(trail.startedAtMs)
                add(trail.points.first().timestampMs)
                add(trail.points.last().timestampMs)
            }
            phoneIncidents.minOfOrNull { it.timestampUtcMs }?.let { add(it) }
            phoneIncidents.maxOfOrNull { it.timestampUtcMs }?.let { add(it) }
            qnxEvents.minOfOrNull { it.timeMs }?.let { add(it) }
            qnxEvents.maxOfOrNull { it.timeMs }?.let { add(it) }
        }
        val startMs = times.minOrNull()
        val endMs = times.maxOrNull()
        val durationMs = if (startMs != null && endMs != null && endMs >= startMs) endMs - startMs else null

        val startFix = locTicks.firstOrNull { it.latitude != null && it.longitude != null }?.let {
            GeoFix(it.latitude!!, it.longitude!!, it.timestampMs, it.speedMph, locSource)
        }
        val endFix = lastKnown

        val distanceMiles: Double?
        val distanceSource: String
        if (trail.points.isNotEmpty()) {
            distanceMiles = trail.distanceMiles
            distanceSource = SOURCE_PIXEL_TRAIL
        } else {
            val gps = locTicks.filter { it.latitude != null && it.longitude != null }
            distanceMiles = if (gps.size >= 2) distanceOf(gps) else null
            distanceSource = locSource
        }

        val sessionSourceParts = LinkedHashSet<String>()
        if (captureTicks.isNotEmpty()) sessionSourceParts += SOURCE_QNX_CAPTURE
        else if (sessionTicks.isNotEmpty()) sessionSourceParts += SOURCE_PIXEL_SESSION
        if (trail.points.isNotEmpty()) sessionSourceParts += SOURCE_PIXEL_TRAIL
        if (speeds.isNotEmpty()) sessionSourceParts += speedSource
        val session = SessionSummary(
            startMs = startMs,
            endMs = endMs,
            durationMs = durationMs,
            distanceMiles = distanceMiles,
            routePointCount = if (trail.points.isNotEmpty()) trail.points.size else locTicks.count { it.latitude != null },
            startFix = startFix,
            endFix = endFix,
            speedMinMph = speeds.minOrNull(),
            speedAvgMph = BlackBoxParsers.mean(speeds),
            speedMaxMph = speeds.maxOrNull(),
            pingP50Ms = BlackBoxParsers.percentile(pings, 50.0),
            pingP95Ms = BlackBoxParsers.percentile(pings, 95.0),
            dropAvgPercent = BlackBoxParsers.mean(drops)?.times(100f),
            obstructionAvgPercent = BlackBoxParsers.mean(obst)?.times(100f),
            source = sessionSourceParts.joinToString(" · ").ifBlank { "no session data" },
        )

        val rawIncidents = if (qnxEvents.isNotEmpty()) {
            BlackBoxParsers.incidentsFromQnx(qnxEvents)
        } else {
            BlackBoxParsers.incidentsFromPhone(phoneIncidents)
        }
        val incidents = BlackBoxParsers.withDurations(rawIncidents, areas)

        val rtts = sessionTicks.mapNotNull { it.bridgeRttMs }
        if (rtts.isNotEmpty() && SOURCE_PIXEL_BRIDGE !in sources) sources += SOURCE_PIXEL_BRIDGE
        val qnx = QnxStats(
            pollIntervalMs = metrics?.periodMs,
            pollIntervalSource = if (metrics?.periodMs != null) SOURCE_QNX_METRICS else null,
            bridgeRttMedianMs = rtts.takeIf { it.isNotEmpty() }?.let {
                BlackBoxParsers.percentile(it.map { v -> v.toFloat() }, 50.0)?.toLong()
            },
            bridgeRttMaxMs = rtts.maxOrNull(),
            bridgeRttSource = if (rtts.isNotEmpty()) SOURCE_PIXEL_BRIDGE else null,
            tickCount = metrics?.tickCount,
            schedPolicy = metrics?.schedPolicy,
            schedPriority = metrics?.schedPriority,
            gpsSkewP50Ms = metrics?.gpsSkewP50Ms,
            gpsSkewP95Ms = metrics?.gpsSkewP95Ms,
            gpsSkewSamples = metrics?.gpsSkewSamples,
        )
        // If QNX metrics did not provide a period, surface the phone poller interval only as a note.
        val finalQnx = if (qnx.pollIntervalMs != null) qnx else qnx.copy(
            pollIntervalMs = phonePollIntervalMs,
            pollIntervalSource = SOURCE_PIXEL_POLL,
        )
        if (finalQnx.pollIntervalSource == SOURCE_PIXEL_POLL && SOURCE_PIXEL_POLL !in sources) {
            sources += SOURCE_PIXEL_POLL
        }

        if (incidents.isEmpty() && areas.isEmpty() && lastKnown == null && session.startMs == null) {
            notes += "No live capture, incident, or GPS data was available to include in this report."
        }

        return BlackBoxReport(
            generatedAtMs = generatedAtMs,
            lastKnownPosition = lastKnown,
            lastGoodLinkMs = lastGoodLinkMs,
            lastGoodLink = lastGoodLink,
            connectionDropped = dropped,
            connectionRestored = restored,
            session = session,
            incidents = incidents,
            outageAreas = areas,
            qnx = finalQnx,
            sourcesUsed = sources.distinct(),
            notes = notes,
        )
    }

    fun hasReportableData(
        remote: RemoteCapture = RemoteCapture(),
        phoneSamples: List<SessionSample> = emptyList(),
        trail: RouteTrail = RouteTrail(),
        phoneIncidents: List<OutageIncident> = emptyList(),
    ): Boolean {
        if (phoneSamples.isNotEmpty() || trail.points.isNotEmpty() || phoneIncidents.isNotEmpty()) return true
        if (!remote.captureJsonl.isNullOrBlank() || !remote.eventsJson.isNullOrBlank()) return true
        return false
    }

    private fun areasFromLinkIncidents(incidents: List<IncidentLine>): List<OutageArea> {
        val drops = incidents.filter { BlackBoxParsers.isLinkLost(it.type) }.sortedBy { it.timeMs }
        return drops.map { inc ->
            OutageArea(
                startMs = inc.timeMs,
                endMs = null,
                durationMs = null,
                startLatitude = inc.latitude,
                startLongitude = inc.longitude,
                endLatitude = null,
                endLongitude = null,
                speedMph = inc.speedMph,
                stillDown = true,
                source = inc.source,
            )
        }
    }

    private fun distanceOf(ticks: List<ReportTick>): Double {
        var miles = 0.0
        for (i in 1 until ticks.size) {
            val a = ticks[i - 1]
            val b = ticks[i]
            miles += RouteTrail.haversineMeters(a.latitude!!, a.longitude!!, b.latitude!!, b.longitude!!) /
                RouteTrail.METERS_PER_MILE
        }
        return miles
    }
}
