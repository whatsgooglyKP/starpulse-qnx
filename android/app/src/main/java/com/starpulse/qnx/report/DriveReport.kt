package com.starpulse.qnx.report

import org.json.JSONArray
import org.json.JSONObject

/**
 * StarPulse QNX Drive Report: one recording session, start to stop, built only from
 * real telemetry. Wording comes from [DriveRules]; every number comes from the record.
 */
data class DriveReport(
    val generatedAtMs: Long,
    val sessionStartMs: Long?,
    val sessionEndMs: Long?,
    val zoneId: String,
    /** Non-null only for clearly labeled test renders (e.g. "TEST DATA"). Production leaves it null. */
    val dataLabel: String?,
    val route: List<LatLon>,
    val drops: List<SignalDrop>,
    val findings: List<Finding>,
    val moreFindings: Int,
    val segments: List<SegmentScore>,
    val worst: SegmentScore?,
    val worstStartPlace: String?,
    val worstEndPlace: String?,
    val nextDrive: List<String>,
    val whereNext: List<DriveRules.NextTest>,
    val lastKnown: GeoFix?,
    val lastKnownPlace: String?,
    val lastGoodLinkMs: Long?,
    val summary: SessionSummary,
    val connectedPct: Double?,
    val qnx: QnxStats,
    val sourcesUsed: List<String>,
    val notes: List<String>,
    /** Every incident found in this drive's whole feed (never capped). */
    val incidents: List<Incident> = emptyList(),
    /** Spot number (1 = highest ranked) of each incident's cluster, null when it has no GPS fix. */
    val spotNumberOf: Map<Incident, Int?> = emptyMap(),
    /** All clusters across saved drives, ranked; the report shows the top [Hotspots.TOP_N]. */
    val spots: List<Hotspot> = emptyList(),
    val hubs: HubSites.Result? = null,
    val drivesConsidered: Int = 1,
    val county: String? = null,
    val driveId: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("report", "starpulse_drive_report")
        put("title", TITLE)
        put("generated_at_ms", generatedAtMs)
        put("session_start_ms", sessionStartMs ?: JSONObject.NULL)
        put("session_end_ms", sessionEndMs ?: JSONObject.NULL)
        put("time_zone", zoneId)
        put("data_label", dataLabel ?: JSONObject.NULL)
        put("disclaimer", FOOTER)
        put("sources_used", JSONArray(sourcesUsed))
        put("notes", JSONArray(notes))
        put("score_formula", DriveAnalysis.SCORE_EXPLANATION)
        put("summary", JSONObject().apply {
            put("distance_miles", summary.distanceMiles ?: JSONObject.NULL)
            put("duration_ms", summary.durationMs ?: JSONObject.NULL)
            put("connected_percent", connectedPct ?: JSONObject.NULL)
            put("speed_avg_mph", summary.speedAvgMph?.toDouble() ?: JSONObject.NULL)
            put("speed_max_mph", summary.speedMaxMph?.toDouble() ?: JSONObject.NULL)
            put("ping_p50_ms", summary.pingP50Ms?.toDouble() ?: JSONObject.NULL)
            put("ping_p95_ms", summary.pingP95Ms?.toDouble() ?: JSONObject.NULL)
            put("drop_avg_percent", summary.dropAvgPercent?.toDouble() ?: JSONObject.NULL)
            put("obstruction_avg_percent", summary.obstructionAvgPercent?.toDouble() ?: JSONObject.NULL)
            put("source", summary.source)
        })
        put("signal_drops", JSONArray().apply {
            drops.forEach { d ->
                put(JSONObject().apply {
                    put("metric", d.metric.key)
                    put("label", d.metric.label)
                    put("start_ms", d.startMs)
                    put("end_ms", d.endMs ?: JSONObject.NULL)
                    put("duration_ms", d.durationMs ?: JSONObject.NULL)
                    put("lat", d.latitude ?: JSONObject.NULL)
                    put("lon", d.longitude ?: JSONObject.NULL)
                    put("road_name", d.place ?: JSONObject.NULL)
                    put("peak_value", d.peakValue?.toDouble() ?: JSONObject.NULL)
                    put("obstruction_pct", d.obstructionPct?.toDouble() ?: JSONObject.NULL)
                    put("speed_mph", d.speedMph?.toDouble() ?: JSONObject.NULL)
                    put("still_active", d.stillActive)
                    put("source", d.source)
                })
            }
        })
        put("findings", JSONArray().apply {
            findings.forEach { put(JSONObject().put("time_ms", it.timeMs).put("text", it.text).put("flagged", it.flagged)) }
        })
        put("segments", JSONArray().apply { segments.forEach { put(segmentJson(it)) } })
        put("section_needing_most_attention", worst?.let {
            segmentJson(it).put("start_place", worstStartPlace ?: JSONObject.NULL)
                .put("end_place", worstEndPlace ?: JSONObject.NULL)
        } ?: JSONObject.NULL)
        put("for_your_next_drive", JSONArray(nextDrive))
        put("where_to_test_next", JSONArray().apply {
            whereNext.forEach { n ->
                put(JSONObject().put("text", n.text)
                    .put("lat", n.point?.lat ?: JSONObject.NULL).put("lon", n.point?.lon ?: JSONObject.NULL))
            }
        })
        put("last_known_position", lastKnown?.toJson()?.put("road_name", lastKnownPlace ?: JSONObject.NULL) ?: JSONObject.NULL)
        put("last_good_link_ms", lastGoodLinkMs ?: JSONObject.NULL)
        put("qnx", JSONObject().apply {
            put("poll_interval_ms", qnx.pollIntervalMs ?: JSONObject.NULL)
            put("poll_interval_source", qnx.pollIntervalSource ?: JSONObject.NULL)
            put("tick_count", qnx.tickCount ?: JSONObject.NULL)
            put("sched_policy", qnx.schedPolicy ?: JSONObject.NULL)
            put("sched_priority", qnx.schedPriority ?: JSONObject.NULL)
            put("gps_dish_skew_p50_ms", qnx.gpsSkewP50Ms ?: JSONObject.NULL)
            put("gps_dish_skew_p95_ms", qnx.gpsSkewP95Ms ?: JSONObject.NULL)
            put("gps_dish_skew_samples", qnx.gpsSkewSamples ?: JSONObject.NULL)
        })
        put("route", JSONArray().apply { route.forEach { put(JSONArray().put(it.lat).put(it.lon)) } })
        ReportSections.putAll(this, this@DriveReport, maxIncidents = Int.MAX_VALUE)
        // Structured recommendations replace the old where_to_test_next text-only list.
        put("where_to_test_next", JSONArray().apply { whereNext.forEach { put(ReportSections.recJson(it)) } })
    }

    private fun segmentJson(s: SegmentScore) = JSONObject().apply {
        put("index", s.index)
        put("start_ms", s.startMs)
        put("end_ms", s.endMs)
        put("distance_miles", s.distanceMiles)
        put("disconnected_s", s.disconnectedSec)
        put("ping_spike_s", s.pingSpikeSec)
        put("loss_s", s.lossSec)
        put("obstruction_avg_pct", s.obstructionAvgPct ?: JSONObject.NULL)
        put("obstruction_max_pct", s.obstructionMaxPct ?: JSONObject.NULL)
        put("ping_max_ms", s.pingMaxMs ?: JSONObject.NULL)
        put("score", s.score)
        put("start", JSONArray().put(s.start.lat).put(s.start.lon))
        put("end", JSONArray().put(s.end.lat).put(s.end.lon))
    }

    companion object {
        const val TITLE = "StarPulse QNX Drive Report"
        const val FLAG_SENTENCE_PREFIX = "We flag this stretch"
        const val FOOTER = "Informational drive record — not an emergency or rescue service. " +
            "Map data © OpenStreetMap contributors."
    }
}
