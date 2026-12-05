package com.starpulse.qnx.report

import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.route.RouteTrail
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

/**
 * Builds a [DriveReport] for one recording session (start to stop). QNX outage_monitor
 * data (/capture, /events, /metrics) is preferred; the phone's own session log is the
 * fallback. Road names come from [roadNamer] for drop and segment points only.
 */
object DriveReportBuilder {

    const val WINDOW_PAD_MS = 5_000L
    const val MAX_ROUTE_POINTS = 1_500

    fun build(
        generatedAtMs: Long,
        sessionStartMs: Long?,
        sessionEndMs: Long?,
        remote: RemoteCapture = RemoteCapture(),
        phoneSamples: List<SessionSample> = emptyList(),
        trail: RouteTrail = RouteTrail(),
        phoneIncidents: List<OutageIncident> = emptyList(),
        roadNamer: RoadNamer? = null,
        zone: TimeZone = TimeZone.getDefault(),
        dataLabel: String? = null,
    ): DriveReport {
        val notes = ArrayList<String>()
        fun inWin(t: Long) = sessionStartMs == null || sessionEndMs == null ||
            (t >= sessionStartMs - WINDOW_PAD_MS && t <= sessionEndMs + WINDOW_PAD_MS)

        // ---- keep only this session's data
        val captureIn = remote.captureJsonl?.let { filterCapture(it, ::inWin) }
        if (!remote.captureJsonl.isNullOrBlank() && captureIn.isNullOrBlank()) {
            notes += "QNX /capture had no ticks inside this session's start-stop window (check the QNX clock); phone data used."
        }
        val eventsIn = remote.eventsJson?.let { filterEvents(it, ::inWin) }
        val samples = phoneSamples.filter { inWin(it.timestampMs) }
        val trailIn = trail.copy(points = trail.points.filter { inWin(it.timestampMs) }).let {
            it.copy(distanceMiles = trailMiles(it))
        }
        val incidents = phoneIncidents.filter { inWin(it.timestampUtcMs) }
        val windowRemote = remote.copy(
            captureJsonl = captureIn?.takeIf { it.isNotBlank() },
            eventsJson = eventsIn,
        )

        val base = BlackBoxReportBuilder.build(
            generatedAtMs = generatedAtMs,
            remote = windowRemote,
            phoneSamples = samples,
            trail = trailIn,
            phoneIncidents = incidents,
        )
        notes += base.notes

        // ---- ticks for analysis
        val captureTicks = windowRemote.captureJsonl?.let { BlackBoxParsers.parseCaptureJsonl(it) }.orEmpty()
        val phoneTicks = BlackBoxParsers.ticksFromPhone(samples)
        val trailTicks = BlackBoxParsers.ticksFromTrail(trailIn)
        val usedCapture = captureTicks.isNotEmpty()
        val rawTicks = (if (usedCapture) captureTicks else phoneTicks).sortedBy { it.timestampMs }
        val ticks = DriveAnalysis.attachPositions(rawTicks, captureTicks + trailTicks + phoneTicks)

        val drops = when {
            ticks.isNotEmpty() -> DriveAnalysis.detectDrops(ticks)
            !eventsIn.isNullOrBlank() ->
                DriveAnalysis.dropsFromIncidentLines(BlackBoxParsers.incidentsFromQnx(BlackBoxParsers.parseEventsJson(eventsIn)))
            else -> DriveAnalysis.dropsFromIncidents(incidents)
        }
        val segments = DriveAnalysis.scoreSegments(ticks)
        val worst = DriveAnalysis.worst(segments)

        val route = routeOf(trailIn, ticks)
        val connKnown = ticks.filter { it.connected != null }
        val connectedPct = if (connKnown.isEmpty()) null else 100.0 * connKnown.count { it.connected == true } / connKnown.size

        // ---- road names (cached, rate-limited; coordinates when offline)
        val names = HashMap<String, String>()
        fun placeOf(p: LatLon?): String {
            if (p == null) return "an unknown spot (no GPS fix)"
            val k = NominatimRoadNamer.key(p.lat, p.lon)
            return names.getOrPut(k) {
                roadNamer?.roadName(p.lat, p.lon) ?: BlackBoxParsers.formatCoord(p.lat, p.lon)
            }
        }
        val worstStart = worst?.let { placeOf(it.start) }
        val worstEnd = worst?.let { placeOf(it.end) }
        val (findings, more) = DriveRules.findings(drops, worst) { d ->
            placeOf(if (d.latitude != null && d.longitude != null) LatLon(d.latitude, d.longitude) else null)
        }
        val namedDrops = drops.map { d ->
            if (d.latitude == null || d.longitude == null) d
            else d.copy(place = names[NominatimRoadNamer.key(d.latitude, d.longitude)])
        }

        val startHour = (sessionStartMs ?: base.session.startMs)?.let { ms ->
            Calendar.getInstance(zone).apply { timeInMillis = ms }.get(Calendar.HOUR_OF_DAY)
        }
        val facts = DriveFacts(
            drops = drops,
            worst = worst,
            distanceMiles = base.session.distanceMiles,
            tickCount = ticks.size,
            ticksWithGps = ticks.count { it.latitude != null && it.longitude != null },
            obstructionAvgPct = base.session.obstructionAvgPercent,
            obstructionMaxPct = ticks.mapNotNull { it.fractionObstructed }.maxOrNull()?.times(100f),
            usedQnxCapture = usedCapture,
            gpsSkewP95Ms = base.qnx.gpsSkewP95Ms,
            startHourLocal = startHour,
        )
        val nextDrive = DriveRules.nextDrive(facts, worstStart)
        val whereNext = DriveRules.whereNext(route, worst, startHour, ::placeOf)
        val lastKnownPlace = base.lastKnownPosition?.let { placeOf(LatLon(it.latitude, it.longitude)) }

        if (roadNamer != null && names.values.any { it.matches(COORD_RE) }) {
            notes += "Some road names were unavailable offline; coordinates are shown instead."
        }

        return DriveReport(
            generatedAtMs = generatedAtMs,
            sessionStartMs = sessionStartMs ?: base.session.startMs,
            sessionEndMs = sessionEndMs ?: base.session.endMs,
            zoneId = zone.id,
            dataLabel = dataLabel,
            route = route,
            drops = namedDrops,
            findings = findings,
            moreFindings = more,
            segments = segments,
            worst = worst,
            worstStartPlace = worstStart,
            worstEndPlace = worstEnd,
            nextDrive = nextDrive,
            whereNext = whereNext,
            lastKnown = base.lastKnownPosition,
            lastKnownPlace = lastKnownPlace,
            lastGoodLinkMs = base.lastGoodLinkMs,
            summary = base.session,
            connectedPct = connectedPct,
            qnx = base.qnx,
            sourcesUsed = base.sourcesUsed,
            notes = notes.distinct(),
        )
    }

    private val COORD_RE = Regex("^-?\\d+\\.\\d+, -?\\d+\\.\\d+$")

    fun filterCapture(body: String, keep: (Long) -> Boolean): String =
        body.lineSequence().filter { line ->
            val l = line.trim()
            if (l.isEmpty()) return@filter false
            val t = runCatching { JSONObject(l).let { it.optLong("unix_ms", it.optLong("rx_unix_ms", -1L)) } }.getOrDefault(-1L)
            t > 0 && keep(t)
        }.joinToString("\n")

    fun filterEvents(body: String, keep: (Long) -> Boolean): String? {
        val arr = runCatching {
            val t = body.trim()
            if (t.startsWith("[")) JSONArray(t) else JSONArray().put(JSONObject(t))
        }.getOrNull() ?: return null
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (keep(o.optLong("unix_ms", -1L))) out.put(o)
        }
        return if (out.length() == 0) null else out.toString()
    }

    private fun trailMiles(t: RouteTrail): Double {
        var m = 0.0
        for (i in 1 until t.points.size) {
            val a = t.points[i - 1]; val b = t.points[i]
            m += RouteTrail.haversineMeters(a.lat, a.lon, b.lat, b.lon) / RouteTrail.METERS_PER_MILE
        }
        return m
    }

    private fun routeOf(trail: RouteTrail, ticks: List<ReportTick>): List<LatLon> {
        val pts = if (trail.points.size >= 2) trail.points.map { LatLon(it.lat, it.lon) }
        else ticks.filter { it.latitude != null && it.longitude != null }.map { LatLon(it.latitude!!, it.longitude!!) }
        val dedup = ArrayList<LatLon>(pts.size)
        for (p in pts) if (dedup.lastOrNull() != p) dedup += p
        if (dedup.size <= MAX_ROUTE_POINTS) return dedup
        val step = dedup.size.toDouble() / MAX_ROUTE_POINTS
        return (0 until MAX_ROUTE_POINTS).map { dedup[(it * step).toInt()] } + dedup.last()
    }
}
