package com.starpulse.qnx.report

import com.starpulse.qnx.network.QnxStarlinkClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Compact, size-bounded summary of a [DriveReport] for the Mission Control "Drive Reports" list.
 * Posted to the QNX bridge (POST /reports) only when the user taps Generate Report.
 * It carries what the dashboard needs to redraw the report: a downsampled route, the worst
 * section's coordinates, and the report's own text. Nothing is invented here.
 */
object DriveReportSummary {

    const val MAX_ROUTE_POINTS = 300
    const val MAX_WORST_POINTS = 60
    const val MAX_DROPS = 40
    const val MAX_FINDINGS = 8
    const val MAX_NEXT_DRIVE = 6
    const val MAX_BYTES = 60_000 // the bridge accepts up to 64 KiB
    /** Incidents carried in the POST; the rest are counted in incidents_omitted. Shrinks if the body is too big. */
    const val MAX_INCIDENTS = 150
    /** outage_monitor's validator allows at most 4 where_next items. */
    const val MAX_WHERE_NEXT = 4

    fun sessionId(report: DriveReport): String = "sess-" + (report.sessionStartMs ?: report.generatedAtMs)

    /** Evenly thins [pts] to at most [max] points, always keeping the first and last. */
    fun downsample(pts: List<LatLon>, max: Int): List<LatLon> {
        if (pts.size <= max || max < 2) return pts
        val out = ArrayList<LatLon>(max)
        val step = (pts.size - 1).toDouble() / (max - 1)
        for (i in 0 until max - 1) out += pts[(i * step).toInt()]
        out += pts.last()
        return out
    }

    private fun pair(p: LatLon) = JSONArray().put(round(p.lat, 5)).put(round(p.lon, 5))

    private fun round(v: Double, places: Int): Double {
        val m = Math.pow(10.0, places.toDouble())
        return Math.round(v * m) / m
    }

    private fun etLabel(ms: Long?, zone: TimeZone): String? =
        ms?.let { SimpleDateFormat("EEE, MMM d, yyyy h:mm a z", Locale.US).apply { timeZone = zone }.format(Date(it)) }

    fun toJson(report: DriveReport, maxIncidents: Int = MAX_INCIDENTS): JSONObject {
        val zone = TimeZone.getTimeZone(report.zoneId)
        val start = report.sessionStartMs
        val stop = report.sessionEndMs
        val s = report.summary
        val o = JSONObject()
        o.put("v", 2)
        o.put("id", sessionId(report))
        o.put("title", DriveReport.TITLE)
        o.put("generated_ms", report.generatedAtMs)
        o.put("start_ms", start ?: JSONObject.NULL)
        o.put("stop_ms", stop ?: JSONObject.NULL)
        o.put("start_et", etLabel(start, zone) ?: JSONObject.NULL)
        o.put("stop_et", etLabel(stop, zone) ?: JSONObject.NULL)
        o.put("time_zone", report.zoneId)
        o.put("data_label", report.dataLabel ?: JSONObject.NULL)
        o.put("distance_mi", s.distanceMiles?.let { round(it, 2) } ?: JSONObject.NULL)
        o.put("duration_ms", s.durationMs ?: JSONObject.NULL)
        o.put("connected_pct", report.connectedPct?.let { round(it, 1) } ?: JSONObject.NULL)
        o.put("drop_count", report.drops.size)
        o.put("link_drop_count", report.drops.count { it.metric == DropMetric.LINK })
        o.put("ping_p50_ms", s.pingP50Ms?.toDouble()?.let { round(it, 0) } ?: JSONObject.NULL)
        o.put("ping_p95_ms", s.pingP95Ms?.toDouble()?.let { round(it, 0) } ?: JSONObject.NULL)
        o.put("obstruction_avg_pct", s.obstructionAvgPercent?.toDouble()?.let { round(it, 1) } ?: JSONObject.NULL)
        o.put("speed_avg_mph", s.speedAvgMph?.toDouble()?.let { round(it, 0) } ?: JSONObject.NULL)
        o.put("source", s.source)
        o.put("score_formula", DriveAnalysis.SCORE_SHORT)

        val w = report.worst
        o.put("worst", if (w == null) JSONObject.NULL else JSONObject().apply {
            put("start_place", report.worstStartPlace ?: JSONObject.NULL)
            put("end_place", report.worstEndPlace ?: JSONObject.NULL)
            put("score", round(w.score, 0))
            put("distance_mi", round(w.distanceMiles, 2))
            put("start_ms", w.startMs)
            put("end_ms", w.endMs)
            put("disconnected_s", round(w.disconnectedSec, 0))
            put("ping_spike_s", round(w.pingSpikeSec, 0))
            put("loss_s", round(w.lossSec, 0))
            put("ping_max_ms", w.pingMaxMs?.let { round(it, 0) } ?: JSONObject.NULL)
            put("obstruction_avg_pct", w.obstructionAvgPct?.let { round(it, 1) } ?: JSONObject.NULL)
            put("obstruction_max_pct", w.obstructionMaxPct?.let { round(it, 0) } ?: JSONObject.NULL)
            put("points", JSONArray().apply { downsample(w.points, MAX_WORST_POINTS).forEach { put(pair(it)) } })
        })
        o.put("route", JSONArray().apply { downsample(report.route, MAX_ROUTE_POINTS).forEach { put(pair(it)) } })
        o.put("drops", JSONArray().apply {
            report.drops.sortedByDescending { it.durationMs ?: 0L }.take(MAX_DROPS).sortedBy { it.startMs }.forEach { d ->
                put(JSONObject().apply {
                    put("metric", d.metric.key)
                    put("label", d.metric.label)
                    put("t_ms", d.startMs)
                    put("duration_ms", d.durationMs ?: JSONObject.NULL)
                    put("lat", d.latitude?.let { round(it, 5) } ?: JSONObject.NULL)
                    put("lon", d.longitude?.let { round(it, 5) } ?: JSONObject.NULL)
                    put("place", d.place ?: JSONObject.NULL)
                    put("peak", d.peakValue?.toDouble()?.let { round(it, 1) } ?: JSONObject.NULL)
                    put("obstruction_pct", d.obstructionPct?.toDouble()?.let { round(it, 1) } ?: JSONObject.NULL)
                })
            }
        })
        o.put("findings", JSONArray().apply { report.findings.take(MAX_FINDINGS).forEach { put(clip(it.text, 380)) } })
        o.put("next_drive", JSONArray().apply { report.nextDrive.take(MAX_NEXT_DRIVE).forEach { put(clip(it, 580)) } })
        o.put("where_next", JSONArray().apply {
            report.whereNext.take(MAX_WHERE_NEXT).forEach { n -> put(ReportSections.recJson(n).put("text", clip(n.text, 580))) }
        })
        val lk = report.lastKnown
        o.put("last_known", if (lk == null) JSONObject.NULL else JSONObject().apply {
            put("lat", round(lk.latitude, 5)); put("lon", round(lk.longitude, 5))
            put("place", report.lastKnownPlace ?: JSONObject.NULL)
            put("t_ms", lk.timestampMs ?: JSONObject.NULL)
        })
        ReportSections.putAll(o, report, maxIncidents)
        o.put("recs", JSONArray().apply {
            report.whereNext.take(MAX_WHERE_NEXT).forEach { n -> put(ReportSections.recJson(n).put("text", clip(n.text, 580))) }
        })
        return o
    }

    private fun clip(s: String, max: Int) = if (s.length <= max) s else s.take(max - 1) + "…"

    /**
     * Single-line JSON bytes for the bridge. If the payload is somehow over [MAX_BYTES],
     * the route is thinned further rather than dropping the report.
     */
    fun payload(report: DriveReport): ByteArray {
        var maxInc = MAX_INCIDENTS
        var json = toJson(report, maxInc)
        var bytes = json.toString().toByteArray(Charsets.UTF_8)
        // Shed incidents first (the count of omitted ones is kept), then thin the route.
        while (bytes.size > MAX_BYTES && maxInc > 20) {
            maxInc /= 2
            json = toJson(report, maxInc)
            bytes = json.toString().toByteArray(Charsets.UTF_8)
        }
        var keep = MAX_ROUTE_POINTS
        while (bytes.size > MAX_BYTES && keep > 20) {
            keep /= 2
            val thin = downsample(report.route, keep)
            json.put("route", JSONArray().apply { thin.forEach { put(pair(it)) } })
            bytes = json.toString().toByteArray(Charsets.UTF_8)
        }
        return bytes
    }
}

/** Result of trying to add a row to the Mission Control Drive Reports list. */
sealed class PostResult {
    data object Added : PostResult()
    data class Failed(val reason: String) : PostResult()

    fun note(): String? = when (this) {
        Added -> "Added to the Mission Control Drive Reports list."
        is Failed -> "Report saved, but it could not be added to Mission Control ($reason)."
    }
}

/** POSTs to the same bridge host the app already uses (the laptop relay or QNX outage_monitor). */
object ReportPoster {
    fun post(host: String, body: ByteArray, port: Int = QnxStarlinkClient.STARLINK_HTTP_PORT): PostResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$host:$port/reports").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3_000
                readTimeout = 4_000
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code in 200..299) PostResult.Added else PostResult.Failed("bridge answered HTTP $code")
        } catch (e: Exception) {
            PostResult.Failed("bridge unreachable")
        } finally {
            conn?.disconnect()
        }
    }
}
