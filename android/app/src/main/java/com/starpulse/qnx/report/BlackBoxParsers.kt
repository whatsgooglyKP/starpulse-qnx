package com.starpulse.qnx.report

import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_INCIDENTS
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_SESSION
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_PIXEL_TRAIL
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_QNX_CAPTURE
import com.starpulse.qnx.report.BlackBoxReport.Companion.SOURCE_QNX_EVENTS
import com.starpulse.qnx.route.RouteTrail
import com.starpulse.qnx.ai.OutageIncident
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor

/** A normalized telemetry tick used to compute session stats and outage intervals. */
data class ReportTick(
    val timestampMs: Long,
    val connected: Boolean?,
    val pingMs: Float?,
    val dropRate: Float?,
    val fractionObstructed: Float?,
    val currentlyObstructed: Boolean?,
    val pollLatencyUs: Long?,
    val bridgeRttMs: Long?,
    val speedMph: Float?,
    val latitude: Double?,
    val longitude: Double?,
    val source: String,
    /**
     * The dish's own outage cause or state on this tick (e.g. OBSTRUCTED, NO_SCHEDULE, SEARCHING),
     * read from the /dev/starlink JSON in the QNX capture. Null when the feed did not carry one
     * (the phone session log never does) or the dish reported CONNECTED.
     */
    val dishState: String? = null,
)

data class RawQnxEvent(
    val timeMs: Long,
    val type: String,
    val speedMph: Float?,
    val latitude: Double?,
    val longitude: Double?,
)

data class ParsedMetrics(
    val periodMs: Long?,
    val tickCount: Long?,
    val schedPolicy: String?,
    val schedPriority: Int?,
    val gpsSkewP50Ms: Double? = null,
    val gpsSkewP95Ms: Double? = null,
    val gpsSkewSamples: Long? = null,
)

object BlackBoxParsers {

    fun parseCaptureJsonl(body: String): List<ReportTick> {
        if (body.isBlank()) return emptyList()
        val ticks = ArrayList<ReportTick>()
        body.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            val tick = runCatching { parseCaptureLine(JSONObject(line)) }.getOrNull()
            if (tick != null) ticks += tick
        }
        return ticks
    }

    fun parseCaptureLine(o: JSONObject): ReportTick? {
        val t = o.optLong("unix_ms", o.optLong("rx_unix_ms", -1L))
        if (t <= 0L) return null
        val sl = o.optJSONObject("starlink")
        val veh = o.optJSONObject("vehicle") ?: o.optJSONObject("frame")
        val connected = if (sl == null || !sl.has("connected") || sl.isNull("connected")) null
            else sl.optBoolean("connected")
        return ReportTick(
            timestampMs = t,
            connected = connected,
            pingMs = sl?.let { optFloat(it, "pop_ping_latency_ms") },
            dropRate = sl?.let { optFloat(it, "pop_ping_drop_rate") },
            fractionObstructed = sl?.let { obstructionFloat(it, "fraction_obstructed") },
            currentlyObstructed = sl?.let { obstructionBool(it, "currently_obstructed") },
            pollLatencyUs = sl?.let { optLong(it, "poll_latency_us") },
            bridgeRttMs = null,
            speedMph = veh?.let { vehicleSpeedMph(it) },
            latitude = veh?.let { vehicleCoord(it, "lat", "latitude") },
            longitude = veh?.let { vehicleCoord(it, "lon", "longitude") },
            source = SOURCE_QNX_CAPTURE,
            dishState = sl?.let { dishStateOf(it) },
        )
    }

    /** starlink_rm writes `outage.cause` (enum name) and `state`; CONNECTED/live means no outage. */
    fun dishStateOf(sl: JSONObject): String? {
        val cause = sl.optJSONObject("outage")?.let { o ->
            if (o.isNull("cause")) null else o.opt("cause")?.toString()
        }?.takeIf { it.isNotBlank() && it != "null" }
        if (cause != null) return cause
        val st = if (sl.isNull("state")) null else sl.optString("state", "")
        return st?.takeIf { it.isNotBlank() && it != "CONNECTED" }
    }

    fun parseEventsJson(body: String): List<RawQnxEvent> {
        if (body.isBlank()) return emptyList()
        val trimmed = body.trim()
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> JSONArray().put(JSONObject(trimmed))
            else -> return emptyList()
        }
        val out = ArrayList<RawQnxEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ev = parseEventObject(o) ?: continue
            out += ev
        }
        return out
    }

    fun parseEventObject(o: JSONObject): RawQnxEvent? {
        val type = o.optString("event").ifBlank { return null }
        val t = o.optLong("unix_ms", -1L)
        if (t <= 0L) return null
        val veh = o.optJSONObject("vehicle")
        return RawQnxEvent(
            timeMs = t,
            type = humanEventType(type),
            speedMph = veh?.let { vehicleSpeedMph(it) },
            latitude = veh?.let { vehicleCoord(it, "lat", "latitude") },
            longitude = veh?.let { vehicleCoord(it, "lon", "longitude") },
        )
    }

    fun parseMetrics(body: String): ParsedMetrics? {
        if (body.isBlank()) return null
        return runCatching {
            val o = JSONObject(body)
            ParsedMetrics(
                periodMs = optLong(o, "period_ms"),
                tickCount = optLong(o, "tick_count"),
                schedPolicy = if (o.has("sched_policy") && !o.isNull("sched_policy")) o.optString("sched_policy") else null,
                schedPriority = if (o.has("sched_priority") && !o.isNull("sched_priority")) o.optInt("sched_priority") else null,
                gpsSkewP50Ms = o.optJSONObject("gps_dish_skew")?.let { optDouble(it, "p50_ms") },
                gpsSkewP95Ms = o.optJSONObject("gps_dish_skew")?.let { optDouble(it, "p95_ms") },
                gpsSkewSamples = o.optJSONObject("gps_dish_skew")?.let { optLong(it, "samples") },
            )
        }.getOrNull()
    }

    fun ticksFromPhone(samples: List<SessionSample>): List<ReportTick> =
        samples.map {
            ReportTick(
                timestampMs = it.timestampMs,
                connected = it.connected,
                pingMs = it.pingMs,
                dropRate = it.dropRate,
                fractionObstructed = it.fractionObstructed,
                currentlyObstructed = it.currentlyObstructed,
                pollLatencyUs = it.pollLatencyUs,
                bridgeRttMs = it.bridgeRttMs,
                speedMph = it.speedMph,
                latitude = it.latitude,
                longitude = it.longitude,
                source = SOURCE_PIXEL_SESSION,
            )
        }

    fun ticksFromTrail(trail: RouteTrail): List<ReportTick> =
        trail.points.map {
            ReportTick(
                timestampMs = it.timestampMs,
                connected = null,
                pingMs = null,
                dropRate = null,
                fractionObstructed = null,
                currentlyObstructed = if (it.obstructed) true else null,
                pollLatencyUs = null,
                bridgeRttMs = null,
                speedMph = it.speedMph,
                latitude = it.lat,
                longitude = it.lon,
                source = SOURCE_PIXEL_TRAIL,
            )
        }

    fun incidentsFromPhone(incidents: List<OutageIncident>): List<IncidentLine> =
        incidents.sortedBy { it.timestampUtcMs }.map { inc ->
            IncidentLine(
                timeMs = inc.timestampUtcMs,
                type = humanPhoneType(inc.triggerReasons, inc.starlinkConnected),
                durationMs = null,
                speedMph = inc.speedMph,
                latitude = inc.latitude,
                longitude = inc.longitude,
                source = SOURCE_PIXEL_INCIDENTS,
            )
        }

    fun incidentsFromQnx(events: List<RawQnxEvent>): List<IncidentLine> =
        events.sortedBy { it.timeMs }.map {
            IncidentLine(
                timeMs = it.timeMs,
                type = it.type,
                durationMs = null,
                speedMph = it.speedMph,
                latitude = it.latitude,
                longitude = it.longitude,
                source = SOURCE_QNX_EVENTS,
            )
        }

    /**
     * Contiguous runs where the dish had been live and then `connected` became false
     * (or the starlink document disappeared after a live tick).
     */
    fun outageAreasFromTicks(ticks: List<ReportTick>, source: String): List<OutageArea> {
        if (ticks.isEmpty()) return emptyList()
        val ordered = ticks.sortedBy { it.timestampMs }
        val areas = ArrayList<OutageArea>()
        var everConnected = false
        var runStart: ReportTick? = null
        var lastDown: ReportTick? = null

        fun close(endTick: ReportTick?, restored: Boolean) {
            val start = runStart ?: return
            val end = if (restored) endTick else lastDown
            val duration = if (end != null && end.timestampMs >= start.timestampMs) {
                end.timestampMs - start.timestampMs
            } else null
            areas += OutageArea(
                startMs = start.timestampMs,
                endMs = if (restored) endTick?.timestampMs else null,
                durationMs = duration,
                startLatitude = start.latitude,
                startLongitude = start.longitude,
                endLatitude = if (restored) endTick?.latitude else lastDown?.latitude,
                endLongitude = if (restored) endTick?.longitude else lastDown?.longitude,
                speedMph = start.speedMph,
                stillDown = !restored,
                source = source,
            )
            runStart = null
            lastDown = null
        }

        for (tick in ordered) {
            when (tick.connected) {
                true -> {
                    everConnected = true
                    if (runStart != null) close(tick, restored = true)
                }
                false -> {
                    if (everConnected && runStart == null) runStart = tick
                    if (runStart != null) lastDown = tick
                }
                null -> { /* unknown; do not invent a drop or a restore */ }
            }
        }
        if (runStart != null) close(null, restored = false)
        return areas
    }

    /** Attach interval duration to an incident when a matching outage area covers its timestamp. */
    fun withDurations(incidents: List<IncidentLine>, areas: List<OutageArea>): List<IncidentLine> =
        incidents.map { inc ->
            if (inc.durationMs != null || !isLinkLost(inc.type)) return@map inc
            val area = areas.firstOrNull { covers(it, inc.timeMs) } ?: return@map inc
            inc.copy(durationMs = area.durationMs)
        }

    fun isLinkLost(type: String): Boolean {
        val t = type.lowercase()
        return t.contains("link lost") || t.contains("starlink_drop") || t.contains("starlink_link_lost")
    }

    fun percentile(values: List<Float>, p: Double): Float? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        if (sorted.size == 1) return sorted[0]
        val idx = (p / 100.0).coerceIn(0.0, 1.0) * (sorted.size - 1)
        val lo = floor(idx).toInt()
        val hi = ceil(idx).toInt()
        if (lo == hi) return sorted[lo]
        val w = (idx - lo).toFloat()
        return sorted[lo] * (1f - w) + sorted[hi] * w
    }

    fun mean(values: List<Float>): Float? = if (values.isEmpty()) null else values.average().toFloat()

    fun humanEventType(raw: String): String = when (raw) {
        "STARLINK_DROP" -> "Link lost"
        "SKY_OBSTRUCTION" -> "Sky obstruction"
        "HIGH_PACKET_LOSS" -> "Packet drop"
        "LATENCY_SPIKE" -> "Latency"
        "ROAD_SHOCK_GFORCE" -> "Road shock"
        else -> raw.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }
    }

    fun humanPhoneType(reasons: List<String>, starlinkConnected: Boolean): String {
        val labels = LinkedHashSet<String>()
        for (r in reasons) {
            val s = r.lowercase()
            when {
                s.contains("starlink_link_lost") || s.contains("connected") && s.contains("false") ->
                    labels += "Link lost"
                s.contains("currently_obstructed") -> labels += "Sky obstruction"
                s.contains("pop_ping_drop") || s.contains("drop_rate") -> labels += "Packet drop"
                s.contains("pop_ping_latency") || s.contains("latency") -> labels += "Latency"
                else -> {}
            }
        }
        if (labels.isEmpty()) {
            return if (!starlinkConnected) "Link lost" else "Degradation"
        }
        return labels.joinToString(" + ")
    }

    fun formatCoord(lat: Double, lon: Double): String =
        String.format(java.util.Locale.US, "%.5f, %.5f", lat, lon)

    fun formatDuration(ms: Long?): String {
        if (ms == null || ms < 0) return "—"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return when {
            h > 0 -> String.format(java.util.Locale.US, "%d h %02d m %02d s", h, m, s)
            m > 0 -> String.format(java.util.Locale.US, "%d m %02d s", m, s)
            else -> String.format(java.util.Locale.US, "%d s", s)
        }
    }

    private fun covers(area: OutageArea, timeMs: Long): Boolean {
        val end = area.endMs ?: Long.MAX_VALUE
        // Allow a 2 s window so an event stamped just before the first down tick still matches.
        return timeMs >= area.startMs - 2_000 && timeMs <= end + 2_000
    }

    private fun optFloat(o: JSONObject, key: String): Float? =
        if (o.has(key) && !o.isNull(key)) o.optDouble(key).takeIf { !it.isNaN() }?.toFloat() else null

    private fun optDouble(o: JSONObject, key: String): Double? =
        if (o.has(key) && !o.isNull(key)) o.optDouble(key).takeIf { !it.isNaN() } else null

    private fun optLong(o: JSONObject, key: String): Long? =
        if (o.has(key) && !o.isNull(key)) o.optLong(key) else null

    private fun obstructionFloat(sl: JSONObject, key: String): Float? {
        optFloat(sl, key)?.let { return it }
        val nested = sl.optJSONObject("obstruction") ?: return null
        return optFloat(nested, key)
    }

    private fun obstructionBool(sl: JSONObject, key: String): Boolean? {
        if (sl.has(key) && !sl.isNull(key)) return sl.optBoolean(key)
        val nested = sl.optJSONObject("obstruction") ?: return null
        return if (nested.has(key) && !nested.isNull(key)) nested.optBoolean(key) else null
    }

    private fun vehicleSpeedMph(v: JSONObject): Float? {
        optFloat(v, "speed_mph")?.let { return it }
        optFloat(v, "spd_mph")?.let { return it }
        optFloat(v, "spd_mps")?.let { return it * 2.2369363f }
        optFloat(v, "speed_mps")?.let { return it * 2.2369363f }
        return null
    }

    private fun vehicleCoord(v: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (v.has(k) && !v.isNull(k)) {
                val d = v.optDouble(k)
                if (!d.isNaN()) return d
            }
        }
        return null
    }
}
