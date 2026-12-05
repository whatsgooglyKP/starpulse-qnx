package com.starpulse.qnx.report

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The report's sections as structured JSON, shared by the saved report file and the compact
 * summary POSTed to /reports. Every place has a name plus lat/lon (5 decimals) as fields.
 * Section order: where, why this area, all incidents, next drive recommendations, hub sites.
 */
object ReportSections {

    const val SCHEMA = 2

    fun r(v: Double, places: Int): Double {
        val m = Math.pow(10.0, places.toDouble())
        return Math.round(v * m) / m
    }

    private fun n(v: Double?, places: Int): Any = v?.let { r(it, places) } ?: JSONObject.NULL
    private fun n(v: Float?, places: Int): Any = v?.let { r(it.toDouble(), places) } ?: JSONObject.NULL
    private fun s(v: String?): Any = v ?: JSONObject.NULL

    fun localTime(ms: Long, zone: TimeZone, withDate: Boolean = false): String =
        SimpleDateFormat(if (withDate) "MMM d, h:mm:ss a z" else "h:mm:ss a z", Locale.US).apply { timeZone = zone }.format(Date(ms))

    fun place(name: String?, p: LatLon): JSONObject = JSONObject()
        .put("name", s(name)).put("lat", r(p.lat, 5)).put("lon", r(p.lon, 5))

    fun spotJson(h: Hotspot, zone: TimeZone): JSONObject = place(h.place, h.center).apply {
        put("n", h.number)
        put("label", h.label)
        put("class", h.cls.key)
        put("confidence", h.confidence)
        put("score", r(h.score, 1))
        put("points", r(h.points, 2))
        put("recurrence", r(h.recurrence, 2))
        put("math", h.math)
        put("why", h.why)
        put("incidents", h.incidents.size)
        put("clear_sky", h.clearCount)
        put("obstruction", h.obstructionCount)
        put("unknown_sky", h.unknownCount)
        put("tree_share", r(h.treeShare, 2))
        put("drives_hit", h.drivesHit)
        put("drives_passed", h.drivesPassed)
        put("times_of_day", JSONArray(h.timesOfDay))
        put("worst_metric", h.worstMetric.key)
        put("worst_peak", n(h.worstPeak, 1))
        put("worst_duration_s", n(h.worstDurationMs?.div(1000.0), 1))
        put("total_duration_s", r(h.totalDurationMs / 1000.0, 1))
        put("span_mi", r(h.spanMiles, 3))
        put("span_s", n(h.spanMs?.div(1000.0), 1))
        put("first_ms", h.incidents.first().drop.startMs)
        put("last_ms", h.incidents.last().drop.startMs)
        put("when", h.incidents.map { it.drop.startMs }.distinctBy { it / 600_000 }.take(3)
            .joinToString(", ") { localTime(it, zone, withDate = h.drivesHit > 1) })
    }

    /** One incident, compact keys (the dashboard's All incidents table and engineer export read these). */
    fun incidentJson(i: Incident, spot: Int?, spotScore: Double?): JSONObject = JSONObject().apply {
        put("d", i.driveId)
        put("t", i.drop.startMs)
        put("e", i.drop.endMs ?: JSONObject.NULL)
        put("m", i.drop.metric.key)
        put("pk", n(i.drop.peakValue, 1))
        put("s", n(i.durationS, 1))
        put("lat", n(i.drop.latitude, 5))
        put("lon", n(i.drop.longitude, 5))
        put("pl", s(i.drop.place))
        put("loss", n(i.lossMaxPct, 1))
        put("ping", n(i.pingMaxMs, 0))
        put("obs", n(i.obstructionMaxPct, 1))
        put("mph", n(i.speedMph, 0))
        put("hdg", n(i.headingDeg, 0))
        put("cls", i.skyClass.key)
        put("cb", i.classBasis)
        put("cause", s(i.dishCause))
        put("c", spot ?: JSONObject.NULL)
        put("cs", n(spotScore, 1))
    }

    fun recJson(t: DriveRules.NextTest): JSONObject = JSONObject().apply {
        put("text", t.text)
        put("name", s(t.name))
        put("lat", n(t.point?.lat, 5))
        put("lon", n(t.point?.lon, 5))
        put("why", s(t.why))
    }

    fun hubJson(z: HubSites.Zone): JSONObject = place(z.place, z.center).apply {
        put("n", z.number)
        put("candidate", z.candidate)
        put("score", r(z.score, 2))
        put("wilson_lb", r(z.lowerBound, 3))
        put("drive_factor", r(z.driveFactor, 2))
        put("clean", z.clean)
        put("samples", z.samples)
        put("drives", z.drives)
        put("times_of_day", JSONArray(z.timesOfDay))
        put("miles", r(z.miles, 2))
        put("cells", z.cells.size)
        put("ping_p50_ms", n(z.pingP50Ms, 0))
        put("ping_p95_ms", n(z.pingP95Ms, 0))
        put("loss_mean_pct", n(z.lossMeanPct, 2))
        put("obstruction_max_pct", n(z.obsMaxPct, 2))
        put("why", z.why)
        put("math", z.math)
    }

    fun hubIntro(county: String?): String =
        "Sites where a Starlink receiver could host free public Wi-Fi when switched on during a declared state of emergency, " +
            "or for rural areas with slow internet" + (county?.let { ", e.g. across $it" } ?: "") + "."

    fun hubStatus(h: HubSites.Result?): String = when {
        h == null || h.drivesConsidered == 0 -> "No drive data yet."
        h.candidates.isNotEmpty() -> "Based on ${drives(h.drivesConsidered)}. Each site held a clean link on ${HubSites.MIN_DRIVES}+ drives."
        h.provisional.isNotEmpty() -> "Not enough data yet: based on ${drives(h.drivesConsidered)}. These stretches held a clean link on fewer than " +
            "${HubSites.MIN_DRIVES} drives; re-drive them to confirm (provisional):"
        else -> "Not enough data yet: based on ${drives(h.drivesConsidered)}, no stretch held a clean link long enough to list."
    }

    fun drives(n: Int) = if (n == 1) "1 drive" else "$n drives"

    /** Puts all new sections on [o] (used by both JSON outputs). */
    fun putAll(o: JSONObject, rep: DriveReport, maxIncidents: Int) {
        val zone = TimeZone.getTimeZone(rep.zoneId)
        o.put("schema", SCHEMA)
        o.put("drive_id", s(rep.driveId))
        o.put("drives_considered", rep.drivesConsidered)
        o.put("hotspot_formula", Hotspots.FORMULA)
        o.put("hub_formula", HubSites.FORMULA)
        o.put("header", headerLine(rep))
        o.put("where", JSONArray().apply { rep.spots.take(Hotspots.TOP_N).forEach { put(spotJson(it, zone)) } })
        val inc = rep.incidents
        val scoreOf = rep.spots.associate { it.number to it.score }
        o.put("incidents", JSONArray().apply {
            inc.take(maxIncidents).forEach { i -> val c = rep.spotNumberOf[i]; put(incidentJson(i, c, c?.let { scoreOf[it] })) }
        })
        o.put("incident_count", inc.size)
        o.put("incidents_omitted", (inc.size - maxIncidents).coerceAtLeast(0))
        o.put("recs", JSONArray().apply { rep.whereNext.forEach { put(recJson(it)) } })
        val h = rep.hubs
        o.put("hubs", JSONObject().apply {
            put("intro", hubIntro(rep.county))
            put("status", hubStatus(h))
            put("county", s(rep.county))
            put("min_drives", HubSites.MIN_DRIVES)
            put("candidates", JSONArray().apply { h?.candidates?.forEach { put(hubJson(it)) } })
            put("provisional", JSONArray().apply { h?.provisional?.forEach { put(hubJson(it)) } })
        })
    }

    fun headerLine(r: DriveReport): String {
        val zone = TimeZone.getTimeZone(r.zoneId)
        val parts = ArrayList<String>()
        val st = r.sessionStartMs
        if (st != null) {
            val day = SimpleDateFormat("EEE, MMM d, yyyy", Locale.US).apply { timeZone = zone }.format(Date(st))
            val t0 = SimpleDateFormat("h:mm a", Locale.US).apply { timeZone = zone }.format(Date(st))
            val t1 = r.sessionEndMs?.let { SimpleDateFormat("h:mm a z", Locale.US).apply { timeZone = zone }.format(Date(it)) } ?: "—"
            parts += "$day $t0–$t1"
        }
        r.summary.distanceMiles?.let { parts += String.format(Locale.US, "%.1f mi", it) }
        parts += "${r.incidents.size} incident${if (r.incidents.size == 1) "" else "s"}"
        parts += "Based on ${drives(r.drivesConsidered)}"
        return parts.joinToString("  ·  ")
    }
}
