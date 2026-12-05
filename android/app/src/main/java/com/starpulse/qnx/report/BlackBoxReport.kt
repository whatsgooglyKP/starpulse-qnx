package com.starpulse.qnx.report

import org.json.JSONArray
import org.json.JSONObject

/** A labeled real value. [source] names the origin; never a placeholder. */
data class SourcedString(
    val value: String,
    val source: String,
)

data class GeoFix(
    val latitude: Double,
    val longitude: Double,
    val timestampMs: Long? = null,
    val speedMph: Float? = null,
    val source: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("lat", latitude)
        put("lon", longitude)
        put("timestamp_ms", timestampMs ?: JSONObject.NULL)
        put("speed_mph", speedMph?.toDouble() ?: JSONObject.NULL)
        put("source", source)
    }
}

data class SessionSummary(
    val startMs: Long?,
    val endMs: Long?,
    val durationMs: Long?,
    val distanceMiles: Double?,
    val routePointCount: Int,
    val startFix: GeoFix?,
    val endFix: GeoFix?,
    val speedMinMph: Float?,
    val speedAvgMph: Float?,
    val speedMaxMph: Float?,
    val pingP50Ms: Float?,
    val pingP95Ms: Float?,
    val dropAvgPercent: Float?,
    val obstructionAvgPercent: Float?,
    val source: String,
)

data class IncidentLine(
    val timeMs: Long,
    val type: String,
    val durationMs: Long?,
    val speedMph: Float?,
    val latitude: Double?,
    val longitude: Double?,
    val source: String,
)

/** A contiguous stretch where the Starlink link was actually lost. */
data class OutageArea(
    val startMs: Long,
    val endMs: Long?,
    val durationMs: Long?,
    val startLatitude: Double?,
    val startLongitude: Double?,
    val endLatitude: Double?,
    val endLongitude: Double?,
    val speedMph: Float?,
    val stillDown: Boolean,
    val source: String,
)

data class QnxStats(
    val pollIntervalMs: Long?,
    val pollIntervalSource: String?,
    val bridgeRttMedianMs: Long?,
    val bridgeRttMaxMs: Long?,
    val bridgeRttSource: String?,
    val tickCount: Long? = null,
    val schedPolicy: String? = null,
    val schedPriority: Int? = null,
    val gpsSkewP50Ms: Double? = null,
    val gpsSkewP95Ms: Double? = null,
    val gpsSkewSamples: Long? = null,
)

/**
 * Informational Black Box Report assembled only from real QNX and/or Pixel
 * session data. Missing fields stay null and render as a dash.
 */
data class BlackBoxReport(
    val generatedAtMs: Long,
    val lastKnownPosition: GeoFix?,
    val lastGoodLinkMs: Long?,
    val lastGoodLink: GeoFix?,
    val connectionDropped: GeoFix?,
    val connectionRestored: GeoFix?,
    val session: SessionSummary,
    val incidents: List<IncidentLine>,
    val outageAreas: List<OutageArea>,
    val qnx: QnxStats,
    val sourcesUsed: List<String>,
    val notes: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("report", "starpulse_black_box")
        put("generated_at_ms", generatedAtMs)
        put("disclaimer", DISCLAIMER)
        put("sources_used", JSONArray(sourcesUsed))
        put("notes", JSONArray(notes))
        put("last_known_position", lastKnownPosition?.toJson() ?: JSONObject.NULL)
        put("last_good_link_ms", lastGoodLinkMs ?: JSONObject.NULL)
        put("last_good_link", lastGoodLink?.toJson() ?: JSONObject.NULL)
        put("connection_dropped", connectionDropped?.toJson() ?: JSONObject.NULL)
        put("connection_restored", connectionRestored?.toJson() ?: JSONObject.NULL)
        put("session", JSONObject().apply {
            put("start_ms", session.startMs ?: JSONObject.NULL)
            put("end_ms", session.endMs ?: JSONObject.NULL)
            put("duration_ms", session.durationMs ?: JSONObject.NULL)
            put("distance_miles", session.distanceMiles ?: JSONObject.NULL)
            put("route_point_count", session.routePointCount)
            put("start_fix", session.startFix?.toJson() ?: JSONObject.NULL)
            put("end_fix", session.endFix?.toJson() ?: JSONObject.NULL)
            put("speed_min_mph", session.speedMinMph?.toDouble() ?: JSONObject.NULL)
            put("speed_avg_mph", session.speedAvgMph?.toDouble() ?: JSONObject.NULL)
            put("speed_max_mph", session.speedMaxMph?.toDouble() ?: JSONObject.NULL)
            put("ping_p50_ms", session.pingP50Ms?.toDouble() ?: JSONObject.NULL)
            put("ping_p95_ms", session.pingP95Ms?.toDouble() ?: JSONObject.NULL)
            put("drop_avg_percent", session.dropAvgPercent?.toDouble() ?: JSONObject.NULL)
            put("obstruction_avg_percent", session.obstructionAvgPercent?.toDouble() ?: JSONObject.NULL)
            put("source", session.source)
        })
        put("incidents", JSONArray().apply {
            incidents.forEach { inc ->
                put(JSONObject().apply {
                    put("time_ms", inc.timeMs)
                    put("type", inc.type)
                    put("duration_ms", inc.durationMs ?: JSONObject.NULL)
                    put("speed_mph", inc.speedMph?.toDouble() ?: JSONObject.NULL)
                    put("lat", inc.latitude ?: JSONObject.NULL)
                    put("lon", inc.longitude ?: JSONObject.NULL)
                    put("source", inc.source)
                })
            }
        })
        put("outage_areas", JSONArray().apply {
            outageAreas.forEach { a ->
                put(JSONObject().apply {
                    put("start_ms", a.startMs)
                    put("end_ms", a.endMs ?: JSONObject.NULL)
                    put("duration_ms", a.durationMs ?: JSONObject.NULL)
                    put("start_lat", a.startLatitude ?: JSONObject.NULL)
                    put("start_lon", a.startLongitude ?: JSONObject.NULL)
                    put("end_lat", a.endLatitude ?: JSONObject.NULL)
                    put("end_lon", a.endLongitude ?: JSONObject.NULL)
                    put("speed_mph", a.speedMph?.toDouble() ?: JSONObject.NULL)
                    put("still_down", a.stillDown)
                    put("source", a.source)
                })
            }
        })
        put("qnx", JSONObject().apply {
            put("poll_interval_ms", qnx.pollIntervalMs ?: JSONObject.NULL)
            put("poll_interval_source", qnx.pollIntervalSource ?: JSONObject.NULL)
            put("bridge_rtt_median_ms", qnx.bridgeRttMedianMs ?: JSONObject.NULL)
            put("bridge_rtt_max_ms", qnx.bridgeRttMaxMs ?: JSONObject.NULL)
            put("bridge_rtt_source", qnx.bridgeRttSource ?: JSONObject.NULL)
            put("tick_count", qnx.tickCount ?: JSONObject.NULL)
            put("sched_policy", qnx.schedPolicy ?: JSONObject.NULL)
            put("sched_priority", qnx.schedPriority ?: JSONObject.NULL)
            put("gps_dish_skew_p50_ms", qnx.gpsSkewP50Ms ?: JSONObject.NULL)
            put("gps_dish_skew_p95_ms", qnx.gpsSkewP95Ms ?: JSONObject.NULL)
            put("gps_dish_skew_samples", qnx.gpsSkewSamples ?: JSONObject.NULL)
        })
    }

    companion object {
        const val DISCLAIMER = "Informational drive record — not an emergency or rescue service."
        const val SOURCE_QNX_CAPTURE = "QNX outage_monitor /capture"
        const val SOURCE_QNX_EVENTS = "QNX outage_monitor /events"
        const val SOURCE_QNX_METRICS = "QNX outage_monitor /metrics"
        const val SOURCE_PIXEL_SESSION = "Pixel session"
        const val SOURCE_PIXEL_TRAIL = "Pixel route trail"
        const val SOURCE_PIXEL_INCIDENTS = "Pixel incident log"
        const val SOURCE_PIXEL_BRIDGE = "Pixel → bridge HTTP RTT"
        const val SOURCE_PIXEL_POLL = "Pixel /starlink poller (500 ms)"
    }
}
