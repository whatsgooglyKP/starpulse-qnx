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
 * fallback. Road names come from [roadNamer] for featured spots, hubs and other shown points first, then remaining drops, with a per-report lookup budget.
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
        /** Other saved drives (see [pastDrive]) for clustering and hub suitability across drives. */
        pastDrives: List<DriveIncidents> = emptyList(),
        /** County/state for a point, from the reverse geocoder's cache (null = omit). */
        countyOf: ((Double, Double) -> String?)? = null,
        driveId: String? = null,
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
        // GPS jump filter first, so distance, the route line, drop placement and clustering never see a jump.
        val trailIn = trail.copy(points = GpsJumpFilter.filterPoints(trail.points.filter { inWin(it.timestampMs) })).let {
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
        val captureTicks = GpsJumpFilter.filterTicks(windowRemote.captureJsonl?.let { BlackBoxParsers.parseCaptureJsonl(it) }.orEmpty())
        val phoneTicks = GpsJumpFilter.filterTicks(BlackBoxParsers.ticksFromPhone(samples))
        val trailTicks = BlackBoxParsers.ticksFromTrail(trailIn)
        val usedCapture = captureTicks.isNotEmpty()
        val rawTicks = (if (usedCapture) captureTicks else phoneTicks).sortedBy { it.timestampMs }
        // The whole ride feed: every tick of the 250 ms QNX capture when present, else every phone sample.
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

        // ---- incidents from the whole feed, clustered with every other saved drive
        val thisId = driveId ?: ("session_" + (sessionStartMs ?: base.session.startMs ?: generatedAtMs))
        val feedIncidents = Hotspots.incidents(thisId, drops, ticks)
        val thisDrive = DriveIncidents(thisId, sessionStartMs ?: base.session.startMs ?: generatedAtMs, feedIncidents, route, ticks)
        val drives = listOf(thisDrive) + pastDrives.filter { it.driveId != thisId }
        val clusters = Hotspots.cluster(drives, zone)
        val spotOf = HashMap<Incident, Hotspot>()
        clusters.forEach { h -> h.incidents.forEach { spotOf[it] = h } }
        val hubs = HubSites.evaluate(drives, zone)

        // ---- road names (cached, rate-limited, budget-capped; coordinates when offline)
        // Spend the lookup budget on what the report shows first: top spots, hubs, then
        // the worst stretch and last-known point. Remaining incidents reuse the cache
        // or fall back to coordinates so a long drive cannot stall on one Nominatim call per pin.
        val names = HashMap<String, String>()
        fun placeOf(p: LatLon?): String {
            if (p == null) return "an unknown spot (no GPS fix)"
            val k = NominatimRoadNamer.key(p.lat, p.lon)
            return names.getOrPut(k) {
                roadNamer?.roadName(p.lat, p.lon) ?: BlackBoxParsers.formatCoord(p.lat, p.lon)
            }
        }
        val featuredSpots = (clusters.take(Hotspots.TOP_N) + listOfNotNull(clusters.firstOrNull { it.cls == SkyClass.OBSTRUCTION })).distinct()
        featuredSpots.forEach { h ->
            h.place = placeOf(h.center)
            h.why = Hotspots.why(h)
            h.math = Hotspots.math(h)
        }
        (hubs.candidates + hubs.provisional).forEach { z -> z.place = placeOf(z.center) }

        val worstStart = worst?.let { placeOf(it.start) }
        val worstEnd = worst?.let { placeOf(it.end) }
        val lastKnownPlace = base.lastKnownPosition?.let { placeOf(LatLon(it.latitude, it.longitude)) }
        val (findings, more) = DriveRules.findings(drops, worst) { d ->
            placeOf(if (d.latitude != null && d.longitude != null) LatLon(d.latitude, d.longitude) else null)
        }
        val namedIncidents = feedIncidents.map { i ->
            val p = i.point
            if (p == null) i else i.copy(drop = i.drop.copy(place = placeOf(p)))
        }
        val namedDrops = drops.map { d ->
            if (d.latitude == null || d.longitude == null) d
            else d.copy(place = names[NominatimRoadNamer.key(d.latitude, d.longitude)])
        }
        // County is cache-only (filled when a nearby point was named). Do not spend a
        // Nominatim call on the mid-route point just to fill this label.
        val county = route.getOrNull(route.size / 2)?.let { mid -> countyOf?.invoke(mid.lat, mid.lon) }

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
        val whereNext = DriveRules.recommendations(clusters, drives.size, route, feedIncidents, hubs, facts, zone, ::placeOf)
        val nextDrive = whereNext.map { it.text }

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
            incidents = namedIncidents,
            spotNumberOf = namedIncidents.zip(feedIncidents).associate { (named, raw) -> named to spotOf[raw]?.number },
            spots = clusters,
            hubs = hubs,
            drivesConsidered = drives.size,
            county = county,
            driveId = thisId,
        )
    }

    /**
     * One saved drive from the phone's session log, run through the same pipeline (GPS jump
     * filter, whole-feed drop detection, incident enrichment) so it can be clustered with this one.
     */
    fun pastDrive(id: String, startMs: Long, samples: List<SessionSample>, points: List<com.starpulse.qnx.route.RoutePoint>): DriveIncidents {
        val trailPts = GpsJumpFilter.filterPoints(points)
        val phone = GpsJumpFilter.filterTicks(BlackBoxParsers.ticksFromPhone(samples))
        val ticks = DriveAnalysis.attachPositions(phone, BlackBoxParsers.ticksFromTrail(RouteTrail(points = trailPts)) + phone)
        val drops = DriveAnalysis.detectDrops(ticks)
        val route = trailPts.map { LatLon(it.lat, it.lon) }.ifEmpty {
            ticks.filter { it.latitude != null }.map { LatLon(it.latitude!!, it.longitude!!) }
        }
        return DriveIncidents(id, startMs, Hotspots.incidents(id, drops, ticks), route, ticks)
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
