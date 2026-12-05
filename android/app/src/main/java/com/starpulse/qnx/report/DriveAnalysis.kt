package com.starpulse.qnx.report

import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.route.RouteTrail
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Which dish metric went out, up or down. */
enum class DropMetric(val key: String, val label: String) {
    LINK("link_state", "Dish disconnected"),
    PING("ping_ms", "Ping high"),
    LOSS("drop_rate", "Packet loss high"),
    OBSTRUCTION("obstruction", "Sky view blocked"),
}

/**
 * One signal drop or degradation: a contiguous run of real telemetry ticks where a
 * dish metric crossed its threshold. Place and time come from the same QNX tick.
 */
data class SignalDrop(
    val metric: DropMetric,
    val startMs: Long,
    val endMs: Long?,
    val durationMs: Long?,
    val latitude: Double?,
    val longitude: Double?,
    /** Ping in ms, packet loss in %, obstruction in %; null for a link drop. */
    val peakValue: Float?,
    /** Highest fraction-obstructed reading (in %) seen during the run. */
    val obstructionPct: Float?,
    val speedMph: Float?,
    val stillActive: Boolean,
    val source: String,
    val place: String? = null,
)

/** One 0.5-mile window of the drive with its transparent attention score. */
data class SegmentScore(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val points: List<LatLon>,
    val distanceMiles: Double,
    val disconnectedSec: Double,
    val pingSpikeSec: Double,
    val lossSec: Double,
    val obstructionAvgPct: Double?,
    val obstructionMaxPct: Double?,
    val pingMaxMs: Double?,
    val score: Double,
) {
    val start: LatLon get() = points.first()
    val end: LatLon get() = points.last()
    val center: LatLon get() = points[points.size / 2]
}

data class LatLon(val lat: Double, val lon: Double)

object DriveAnalysis {

    const val PING_THRESHOLD_MS = 150f
    const val LOSS_THRESHOLD = 0.25f
    /** A dish obstruction counts once it covers at least this share of the sky (fraction). */
    const val OBSTRUCTION_THRESHOLD = 0.05f
    /** Runs of the same metric separated by less than this are merged into one drop. */
    const val MERGE_GAP_MS = 2_000L

    /** Keep only ticks inside the recording session (with a small pad for clock rounding). */
    fun inWindow(ticks: List<ReportTick>, startMs: Long?, endMs: Long?, padMs: Long = 5_000L): List<ReportTick> {
        if (startMs == null || endMs == null) return ticks
        return ticks.filter { it.timestampMs >= startMs - padMs && it.timestampMs <= endMs + padMs }
    }

    /**
     * Fill missing positions from the nearest real GPS fix within [maxGapMs].
     * Used when the dish tape and the phone's GPS trail were recorded separately.
     */
    fun attachPositions(ticks: List<ReportTick>, fixes: List<ReportTick>, maxGapMs: Long = 10_000L): List<ReportTick> {
        val located = fixes.filter { it.latitude != null && it.longitude != null }.sortedBy { it.timestampMs }
        if (located.isEmpty()) return ticks
        val times = located.map { it.timestampMs }.toLongArray()
        return ticks.map { t ->
            if (t.latitude != null && t.longitude != null) return@map t
            var idx = java.util.Arrays.binarySearch(times, t.timestampMs)
            if (idx < 0) idx = -idx - 1
            val candidates = listOfNotNull(located.getOrNull(idx - 1), located.getOrNull(idx))
            val best = candidates.minByOrNull { abs(it.timestampMs - t.timestampMs) } ?: return@map t
            if (abs(best.timestampMs - t.timestampMs) > maxGapMs) t
            else t.copy(latitude = best.latitude, longitude = best.longitude, speedMph = t.speedMph ?: best.speedMph)
        }
    }

    // ------------------------------------------------------------ drop detection

    fun detectDrops(ticks: List<ReportTick>): List<SignalDrop> {
        if (ticks.isEmpty()) return emptyList()
        val ordered = ticks.sortedBy { it.timestampMs }
        val out = ArrayList<SignalDrop>()
        out += runsFor(ordered, DropMetric.LINK)
        out += runsFor(ordered, DropMetric.PING)
        out += runsFor(ordered, DropMetric.LOSS)
        out += runsFor(ordered, DropMetric.OBSTRUCTION)
        return out.sortedBy { it.startMs }
    }

    /** true = degraded, false = healthy, null = no reading for this metric on this tick. */
    private fun state(t: ReportTick, m: DropMetric, everConnected: Boolean): Boolean? = when (m) {
        DropMetric.LINK -> when (t.connected) {
            true -> false
            false -> if (everConnected) true else null
            null -> null
        }
        DropMetric.PING -> if (t.connected == false) null else t.pingMs?.let { it >= PING_THRESHOLD_MS }
        DropMetric.LOSS -> if (t.connected == false) null else t.dropRate?.let { it >= LOSS_THRESHOLD }
        DropMetric.OBSTRUCTION -> when {
            t.currentlyObstructed == true -> true
            t.fractionObstructed != null -> t.fractionObstructed >= OBSTRUCTION_THRESHOLD
            t.currentlyObstructed == false -> false
            else -> null
        }
    }

    private fun peak(t: ReportTick, m: DropMetric): Float? = when (m) {
        DropMetric.LINK -> null
        DropMetric.PING -> t.pingMs
        DropMetric.LOSS -> t.dropRate?.times(100f)
        DropMetric.OBSTRUCTION -> t.fractionObstructed?.times(100f)
    }

    private fun runsFor(ordered: List<ReportTick>, m: DropMetric): List<SignalDrop> {
        val runs = ArrayList<SignalDrop>()
        var everConnected = false
        var run: MutableList<ReportTick>? = null
        var lastFix: ReportTick? = null

        fun close(endTick: ReportTick?) {
            val r = run ?: return
            run = null
            val first = r.first()
            val last = r.last()
            val endMs = endTick?.timestampMs ?: last.timestampMs
            val fix = r.firstOrNull { it.latitude != null && it.longitude != null } ?: lastFixBefore(ordered, first)
            val peaks = r.mapNotNull { peak(it, m) }
            val obst = r.mapNotNull { it.fractionObstructed?.times(100f) }
            val drop = SignalDrop(
                metric = m,
                startMs = first.timestampMs,
                endMs = endMs,
                durationMs = (endMs - first.timestampMs).coerceAtLeast(0L),
                latitude = fix?.latitude,
                longitude = fix?.longitude,
                peakValue = peaks.maxOrNull(),
                obstructionPct = obst.maxOrNull(),
                speedMph = first.speedMph ?: fix?.speedMph,
                stillActive = endTick == null,
                source = first.source,
            )
            val prev = runs.lastOrNull()
            if (prev != null && prev.endMs != null && drop.startMs - prev.endMs < MERGE_GAP_MS) {
                runs[runs.size - 1] = prev.copy(
                    endMs = drop.endMs,
                    durationMs = (drop.endMs!! - prev.startMs).coerceAtLeast(0L),
                    peakValue = listOfNotNull(prev.peakValue, drop.peakValue).maxOrNull(),
                    obstructionPct = listOfNotNull(prev.obstructionPct, drop.obstructionPct).maxOrNull(),
                    stillActive = drop.stillActive,
                )
            } else {
                runs += drop
            }
        }

        for (t in ordered) {
            if (t.latitude != null && t.longitude != null) lastFix = t
            when (state(t, m, everConnected)) {
                true -> (run ?: ArrayList<ReportTick>().also { run = it }).add(t)
                false -> if (run != null) close(t)
                null -> {}
            }
            if (t.connected == true) everConnected = true
        }
        if (run != null) close(null)
        return runs
    }

    private fun lastFixBefore(ordered: List<ReportTick>, t: ReportTick): ReportTick? =
        ordered.lastOrNull { it.timestampMs <= t.timestampMs && it.latitude != null && it.longitude != null }

    /** Point events from the phone's live incident log (used only when no tick data exists). */
    fun dropsFromIncidents(incidents: List<OutageIncident>): List<SignalDrop> =
        incidents.sortedBy { it.timestampUtcMs }.flatMap { inc ->
            val types = BlackBoxParsers.humanPhoneType(inc.triggerReasons, inc.starlinkConnected).split(" + ")
            types.map { type ->
                val metric = metricForType(type)
                SignalDrop(
                    metric = metric,
                    startMs = inc.timestampUtcMs,
                    endMs = null,
                    durationMs = null,
                    latitude = inc.latitude,
                    longitude = inc.longitude,
                    peakValue = when (metric) {
                        DropMetric.PING -> inc.latencyMs
                        DropMetric.LOSS -> inc.dropPercent
                        DropMetric.OBSTRUCTION -> inc.dominantWedgeFraction?.times(100f)
                        DropMetric.LINK -> null
                    },
                    obstructionPct = null,
                    speedMph = inc.speedMph,
                    stillActive = false,
                    source = BlackBoxReport.SOURCE_PIXEL_INCIDENTS,
                )
            }
        }

    /** Point events from QNX /events (used only when no /capture ticks exist). */
    fun dropsFromIncidentLines(lines: List<IncidentLine>): List<SignalDrop> =
        lines.filter { it.type != "Road shock" }.map {
            SignalDrop(
                metric = metricForType(it.type),
                startMs = it.timeMs,
                endMs = it.durationMs?.let { d -> it.timeMs + d },
                durationMs = it.durationMs,
                latitude = it.latitude,
                longitude = it.longitude,
                peakValue = null,
                obstructionPct = null,
                speedMph = it.speedMph,
                stillActive = false,
                source = it.source,
            )
        }

    private fun metricForType(type: String): DropMetric = when {
        BlackBoxParsers.isLinkLost(type) -> DropMetric.LINK
        type.startsWith("Latency") -> DropMetric.PING
        type.startsWith("Packet") -> DropMetric.LOSS
        type.startsWith("Sky") -> DropMetric.OBSTRUCTION
        else -> DropMetric.LINK
    }

    // ------------------------------------------------------------ segment scoring

    const val WINDOW_MILES = 0.5
    const val W_DISCONNECT = 3.0
    const val W_PING = 1.0
    const val W_LOSS = 1.0
    const val W_OBSTRUCTION = 0.5
    /** A tick never stands for more than this much time (covers relay gaps). */
    const val MAX_TICK_MS = 2_000L

    const val SCORE_EXPLANATION =
        "Score per 0.5-mile window = 3 × seconds disconnected + 1 × seconds with ping ≥ 150 ms " +
            "+ 1 × seconds with packet loss ≥ 25% + 0.5 × average obstruction %."

    const val SCORE_SHORT =
        "Score per 0.5-mi window = 3 × s disconnected + 1 × s ping ≥ 150 ms + 1 × s loss ≥ 25% + 0.5 × avg obstruction %."

    fun scoreSegments(ticks: List<ReportTick>): List<SegmentScore> {
        val ordered = ticks.sortedBy { it.timestampMs }
        if (ordered.none { it.latitude != null && it.longitude != null }) return emptyList()
        val out = ArrayList<SegmentScore>()

        var points = ArrayList<LatLon>()
        var miles = 0.0
        var disc = 0.0
        var ping = 0.0
        var loss = 0.0
        val obst = ArrayList<Double>()
        var pingMax: Double? = null
        var startMs = ordered.first().timestampMs
        var lastFix: LatLon? = null
        var everConnected = false

        fun close(endMs: Long) {
            if (points.isEmpty()) return
            val obstAvg = if (obst.isEmpty()) null else obst.average()
            val score = W_DISCONNECT * disc + W_PING * ping + W_LOSS * loss + W_OBSTRUCTION * (obstAvg ?: 0.0)
            out += SegmentScore(
                index = out.size,
                startMs = startMs,
                endMs = endMs,
                points = points.toList(),
                distanceMiles = miles,
                disconnectedSec = disc,
                pingSpikeSec = ping,
                lossSec = loss,
                obstructionAvgPct = obstAvg,
                obstructionMaxPct = obst.maxOrNull(),
                pingMaxMs = pingMax,
                score = score,
            )
            val carry = points.last()
            points = arrayListOf(carry)
            miles = 0.0; disc = 0.0; ping = 0.0; loss = 0.0; pingMax = null
            obst.clear()
            startMs = endMs
        }

        for (i in ordered.indices) {
            val t = ordered[i]
            val nextMs = ordered.getOrNull(i + 1)?.timestampMs
            val dtMs = if (nextMs != null) (nextMs - t.timestampMs).coerceIn(0L, MAX_TICK_MS) else 0L
            val dt = dtMs / 1000.0
            if (t.connected == false && everConnected) disc += dt
            if (t.connected == true) everConnected = true
            if (t.connected != false) {
                t.pingMs?.let {
                    if (it >= PING_THRESHOLD_MS) ping += dt
                    pingMax = maxOf(pingMax ?: 0.0, it.toDouble())
                }
                t.dropRate?.let { if (it >= LOSS_THRESHOLD) loss += dt }
            }
            t.fractionObstructed?.let { obst += it * 100.0 }

            if (t.latitude != null && t.longitude != null) {
                val here = LatLon(t.latitude, t.longitude)
                lastFix?.let { miles += RouteTrail.haversineMeters(it.lat, it.lon, here.lat, here.lon) / RouteTrail.METERS_PER_MILE }
                if (points.isEmpty() || points.last() != here) points.add(here)
                lastFix = here
                if (miles >= WINDOW_MILES) close(t.timestampMs)
            }
        }
        // Close the tail window unless it holds only the carried-over point.
        if (points.size > 1 || out.isEmpty()) close(ordered.last().timestampMs)
        return out
    }

    fun worst(segments: List<SegmentScore>): SegmentScore? =
        segments.filter { it.score > 0.0 }.maxByOrNull { it.score }

    // ------------------------------------------------------------ geometry helpers

    fun bearingDeg(a: LatLon, b: LatLon): Double {
        val p1 = Math.toRadians(a.lat)
        val p2 = Math.toRadians(b.lat)
        val dl = Math.toRadians(b.lon - a.lon)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Point [miles] from [from] along [bearingDeg] (great-circle). */
    fun project(from: LatLon, bearingDeg: Double, miles: Double): LatLon {
        val r = 6_371_008.8
        val d = miles * RouteTrail.METERS_PER_MILE / r
        val b = Math.toRadians(bearingDeg)
        val p1 = Math.toRadians(from.lat)
        val l1 = Math.toRadians(from.lon)
        val p2 = Math.asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(b))
        val l2 = l1 + atan2(sin(b) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2))
        return LatLon(Math.toDegrees(p2), Math.toDegrees(l2))
    }

    fun compass(bearingDeg: Double): String {
        val names = arrayOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")
        return names[(((bearingDeg + 22.5) % 360.0) / 45.0).toInt()]
    }

    fun milesBetween(a: LatLon, b: LatLon): Double =
        RouteTrail.haversineMeters(a.lat, a.lon, b.lat, b.lon) / RouteTrail.METERS_PER_MILE
}
