package com.starpulse.qnx.report

import com.starpulse.qnx.route.RouteTrail
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Sky-view class of one incident. Dish-reported cause first, measured obstruction second. */
enum class SkyClass(val key: String, val label: String) {
    CLEAR_SKY("clear_sky", "clear sky (likely network side)"),
    OBSTRUCTION("obstruction", "likely trees/overpass"),
    UNKNOWN("unknown", "sky view not measured"),
}

/**
 * One incident: a threshold crossing found anywhere in the whole drive feed (every tick of the
 * 250 ms QNX capture when present, else every phone sample), enriched with what the feed
 * measured while it lasted. Nothing here is estimated.
 */
data class Incident(
    val driveId: String,
    val drop: SignalDrop,
    val skyClass: SkyClass,
    /** How [skyClass] was decided: "dish cause", "measured obstruction", or "no sky data". */
    val classBasis: String,
    /** Dish-reported outage cause/state seen during the incident (QNX capture only), else null. */
    val dishCause: String?,
    val pingMaxMs: Float?,
    val lossMaxPct: Float?,
    val obstructionMaxPct: Float?,
    val speedMph: Float?,
    /** Course over ground from the GPS fixes either side of the incident (phone GPS), else null. */
    val headingDeg: Double?,
) {
    val point: LatLon? get() = if (drop.latitude != null && drop.longitude != null) LatLon(drop.latitude, drop.longitude) else null
    val durationS: Double? get() = drop.durationMs?.let { it / 1000.0 }
}

/** One recorded drive's incidents and route, the input to clustering across drives. */
data class DriveIncidents(
    val driveId: String,
    val startMs: Long,
    val incidents: List<Incident>,
    val route: List<LatLon>,
    /** The drive's whole feed (GPS-filtered), for the hub-site suitability model. */
    val ticks: List<ReportTick> = emptyList(),
)

/** A cluster of incidents within [Hotspots.EPS_M] of each other, with its transparent score. */
data class Hotspot(
    val number: Int,
    val center: LatLon,
    val incidents: List<Incident>,
    val drivesHit: Int,
    val drivesPassed: Int,
    val timesOfDay: List<String>,
    val clearCount: Int,
    val obstructionCount: Int,
    val unknownCount: Int,
    val treeShare: Double,
    val cls: SkyClass,
    val points: Double,
    val recurrence: Double,
    val score: Double,
    val worstMetric: DropMetric,
    val worstPeak: Float?,
    val worstDurationMs: Long?,
    val totalDurationMs: Long,
    val spanMiles: Double,
    /** First start to last end; only meaningful when every incident is from one drive. */
    val spanMs: Long?,
    var place: String? = null,
    var why: String = "",
    var math: String = "",
) {
    /** Plain confidence label: never implies certainty from one drive. */
    val confidence: String get() = when {
        drivesHit >= 2 -> "$drivesHit drives, repeated"
        drivesPassed >= 2 -> "1 of $drivesPassed drives, not repeated yet"
        else -> "1 drive, low confidence"
    }

    val label: String get() = when (cls) {
        SkyClass.CLEAR_SKY -> "clear-sky drops, likely network side"
        SkyClass.OBSTRUCTION -> "likely tree/overpass cover"
        SkyClass.UNKNOWN -> "sky view not measured"
    }
}

/**
 * Hotspot risk score from clustered incidents. Rule-based and documented, not AI and not a
 * trained model: every factor is a measured count or duration.
 *
 *   incident points = severity × sky weight × duration factor
 *     severity:     link lost 4, packet loss 3, ping 2, sky view blocked 1
 *     sky weight:   clear sky 1.0, not measured 0.6, trees/overpass 0.3
 *     duration:     1 + seconds/10, capped at 4 (so 30 s or longer counts 4×)
 *   recurrence = (0.5 + 0.5 × drives hit / drives that passed within 200 m)
 *              × (1 + 0.5 × (drives hit − 1)) × (1 + 0.25 × (times of day hit − 1))
 *   score = sum of incident points × recurrence
 *
 * Clusters: DBSCAN on incident positions (haversine, eps 200 m, minPts 1, so one incident
 * still forms a spot). Ranking: clear-sky clusters first, then not-measured, then clusters
 * that are mostly trees/overpass; score breaks ties inside each group.
 */
object Hotspots {

    const val EPS_M = 200.0
    const val TOP_N = 3
    const val SKY_OBSTRUCTED_PCT = DriveRules.OBSTRUCTION_ADVICE_PCT // 5 %
    const val W_CLEAR = 1.0
    const val W_UNKNOWN = 0.6
    const val W_TREES = 0.3
    const val GOOD_PING_MS = 100f

    const val FORMULA =
        "Hotspot risk score from clustered incidents (rule-based, not AI): sum over incidents of severity " +
            "(link 4, loss 3, ping 2, sky blocked 1) × sky weight (clear 1.0, not measured 0.6, trees/overpass 0.3) " +
            "× (1 + s/10, max 4), times recurrence (0.5 + 0.5 × drives hit / drives passed) × (1 + 0.5 × (drives hit − 1)) " +
            "× (1 + 0.25 × (times of day − 1)). Clusters: incidents within 200 m."

    /** Dish states that mean the sky view was blocked vs. the network side (no satellite schedule, no pings). */
    private val DISH_OBSTRUCTED = setOf("OBSTRUCTED")
    private val DISH_NETWORK = setOf("NO_SCHEDULE", "NO_SATS", "NO_DOWNLINK", "NO_PINGS", "SEARCHING", "SKY_SEARCH")

    fun severity(m: DropMetric): Int = when (m) {
        DropMetric.LINK -> 4
        DropMetric.LOSS -> 3
        DropMetric.PING -> 2
        DropMetric.OBSTRUCTION -> 1
    }

    fun skyWeight(c: SkyClass): Double = when (c) {
        SkyClass.CLEAR_SKY -> W_CLEAR
        SkyClass.UNKNOWN -> W_UNKNOWN
        SkyClass.OBSTRUCTION -> W_TREES
    }

    fun durationFactor(ms: Long?): Double = if (ms == null) 1.0 else min(1.0 + ms / 10_000.0, 4.0)

    fun incidentPoints(i: Incident): Double = severity(i.drop.metric) * skyWeight(i.skyClass) * durationFactor(i.drop.durationMs)

    // ------------------------------------------------------------ incidents from a whole feed

    /**
     * Every drop in [drops] becomes an incident, except an obstruction run that overlaps another
     * drop (it is the same event, and its obstruction is already measured on that drop).
     */
    fun incidents(driveId: String, drops: List<SignalDrop>, ticks: List<ReportTick>): List<Incident> {
        val ordered = ticks.sortedBy { it.timestampMs }
        val times = ordered.map { it.timestampMs }.toLongArray()
        val others = drops.filter { it.metric != DropMetric.OBSTRUCTION }
        val kept = drops.filterNot { d -> d.metric == DropMetric.OBSTRUCTION && others.any { overlaps(it, d) } }
        return kept.sortedBy { it.startMs }.map { d -> enrich(driveId, d, ordered, times) }
    }

    private fun window(ordered: List<ReportTick>, times: LongArray, from: Long, to: Long): List<ReportTick> {
        var lo = java.util.Arrays.binarySearch(times, from)
        if (lo < 0) lo = -lo - 1
        val out = ArrayList<ReportTick>()
        var i = lo
        while (i < ordered.size && ordered[i].timestampMs <= to) { out += ordered[i]; i++ }
        return out
    }

    private fun enrich(driveId: String, d: SignalDrop, ordered: List<ReportTick>, times: LongArray): Incident {
        val end = d.endMs ?: d.startMs
        val during = window(ordered, times, d.startMs, end)
        val ping = during.mapNotNull { it.pingMs }.maxOrNull()
        val loss = during.mapNotNull { it.dropRate?.times(100f) }.maxOrNull()
        val obsVals = during.mapNotNull { it.fractionObstructed?.times(100f) }
        val obs = listOfNotNull(obsVals.maxOrNull(), d.obstructionPct).maxOrNull()
        val flaggedObstructed = during.any { it.currentlyObstructed == true }
        val causes = during.mapNotNull { it.dishState }
        val cause = causes.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

        val (cls, basis) = when {
            cause != null && cause in DISH_OBSTRUCTED -> SkyClass.OBSTRUCTION to "dish cause"
            cause != null && cause in DISH_NETWORK -> SkyClass.CLEAR_SKY to "dish cause"
            d.metric == DropMetric.OBSTRUCTION -> SkyClass.OBSTRUCTION to "measured obstruction"
            flaggedObstructed || (obs != null && obs >= SKY_OBSTRUCTED_PCT) -> SkyClass.OBSTRUCTION to "measured obstruction"
            obs != null || during.any { it.currentlyObstructed == false } -> SkyClass.CLEAR_SKY to "measured obstruction"
            else -> SkyClass.UNKNOWN to "no sky data"
        }
        val before = ordered.lastOrNull { it.timestampMs <= d.startMs && it.latitude != null && it.timestampMs >= d.startMs - 30_000 }
        val after = ordered.firstOrNull { it.timestampMs >= end && it.latitude != null && it.timestampMs <= end + 30_000 }
        val heading = if (before != null && after != null) {
            val a = LatLon(before.latitude!!, before.longitude!!)
            val b = LatLon(after.latitude!!, after.longitude!!)
            if (RouteTrail.haversineMeters(a.lat, a.lon, b.lat, b.lon) >= 10.0) DriveAnalysis.bearingDeg(a, b) else null
        } else null
        return Incident(
            driveId = driveId, drop = d, skyClass = cls, classBasis = basis, dishCause = cause,
            pingMaxMs = ping ?: d.peakValue.takeIf { d.metric == DropMetric.PING },
            lossMaxPct = loss ?: d.peakValue.takeIf { d.metric == DropMetric.LOSS },
            obstructionMaxPct = obs,
            speedMph = d.speedMph ?: during.mapNotNull { it.speedMph }.firstOrNull(),
            headingDeg = heading,
        )
    }

    private fun overlaps(a: SignalDrop, b: SignalDrop): Boolean {
        val aEnd = a.endMs ?: a.startMs
        val bEnd = b.endMs ?: b.startMs
        return a.startMs <= bEnd + 1_000 && b.startMs <= aEnd + 1_000
    }

    // ------------------------------------------------------------ clustering + scoring

    fun cluster(drives: List<DriveIncidents>, zone: TimeZone): List<Hotspot> {
        val all = drives.flatMap { it.incidents }.filter { it.point != null }
        if (all.isEmpty()) return emptyList()
        // DBSCAN with minPts = 1: connected components of the "within eps" graph (union-find).
        val parent = IntArray(all.size) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; var y = x; while (parent[y] != r) { val n = parent[y]; parent[y] = r; y = n }; return r }
        for (i in all.indices) for (j in i + 1 until all.size) {
            val a = all[i].point!!; val b = all[j].point!!
            if (RouteTrail.haversineMeters(a.lat, a.lon, b.lat, b.lon) <= EPS_M) {
                val ri = find(i); val rj = find(j); if (ri != rj) parent[ri] = rj
            }
        }
        val groups = all.indices.groupBy { find(it) }.values.map { ix -> ix.map { all[it] } }
        val spots = groups.map { members -> score(members, drives, zone) }
        val ranked = spots.sortedWith(
            compareBy<Hotspot> { rankGroup(it.cls) }.thenByDescending { it.score }.thenBy { it.incidents.first().drop.startMs },
        )
        return ranked.mapIndexed { i, h -> h.copy(number = i + 1) }
    }

    private fun rankGroup(c: SkyClass) = when (c) { SkyClass.CLEAR_SKY -> 0; SkyClass.UNKNOWN -> 1; SkyClass.OBSTRUCTION -> 2 }

    fun timeOfDay(ms: Long, zone: TimeZone): String {
        val h = Calendar.getInstance(zone).apply { timeInMillis = ms }.get(Calendar.HOUR_OF_DAY)
        return when { h < 12 -> "morning"; h < 17 -> "afternoon"; else -> "evening" }
    }

    private fun score(members: List<Incident>, drives: List<DriveIncidents>, zone: TimeZone): Hotspot {
        val center = LatLon(members.map { it.point!!.lat }.average(), members.map { it.point!!.lon }.average())
        val hitIds = members.map { it.driveId }.toSet()
        val passed = drives.count { d ->
            d.driveId in hitIds || d.route.any { p -> RouteTrail.haversineMeters(p.lat, p.lon, center.lat, center.lon) <= EPS_M }
        }.coerceAtLeast(hitIds.size)
        val tod = members.map { timeOfDay(it.drop.startMs, zone) }.distinct()
        val clear = members.count { it.skyClass == SkyClass.CLEAR_SKY }
        val trees = members.count { it.skyClass == SkyClass.OBSTRUCTION }
        val unknown = members.size - clear - trees
        val treeShare = trees.toDouble() / members.size
        val cls = when {
            treeShare > 0.5 -> SkyClass.OBSTRUCTION
            clear > 0 && clear >= unknown -> SkyClass.CLEAR_SKY
            else -> SkyClass.UNKNOWN
        }
        val pts = members.sumOf { incidentPoints(it) }
        val hitRate = hitIds.size.toDouble() / passed
        val rec = (0.5 + 0.5 * hitRate) * (1 + 0.5 * (hitIds.size - 1)) * (1 + 0.25 * (tod.size - 1))
        val worstMetric = members.maxByOrNull { severity(it.drop.metric) }!!.drop.metric
        val ofWorst = members.filter { it.drop.metric == worstMetric }
        val longest = ofWorst.maxByOrNull { it.drop.durationMs ?: 0L }!!
        var span = 0.0
        for (i in members.indices) for (j in i + 1 until members.size) {
            span = max(span, DriveAnalysis.milesBetween(members[i].point!!, members[j].point!!))
        }
        val spanMs = if (hitIds.size == 1) {
            members.maxOf { it.drop.endMs ?: it.drop.startMs } - members.minOf { it.drop.startMs }
        } else null
        return Hotspot(
            number = 0, center = center, incidents = members.sortedBy { it.drop.startMs },
            drivesHit = hitIds.size, drivesPassed = passed, timesOfDay = tod,
            clearCount = clear, obstructionCount = trees, unknownCount = unknown, treeShare = treeShare, cls = cls,
            points = pts, recurrence = rec, score = pts * rec,
            worstMetric = worstMetric,
            worstPeak = if (worstMetric == DropMetric.LINK) null else ofWorst.mapNotNull { it.drop.peakValue }.maxOrNull(),
            worstDurationMs = longest.drop.durationMs,
            totalDurationMs = members.sumOf { it.drop.durationMs ?: 0L },
            spanMiles = span, spanMs = spanMs,
        )
    }

    // ------------------------------------------------------------ wording (measured values only)

    fun outageWord(n: Int) = if (n == 1) "1 outage" else "$n outages"

    fun distanceText(mi: Double): String = if (mi < 0.1) "${(mi * 5280).roundToInt()} ft" else String.format(Locale.US, "%.1f miles", mi)

    fun timeSpanText(ms: Long): String {
        val s = ms / 1000.0
        return if (s < 120) "${s.roundToInt()} seconds" else "${(s / 60).roundToInt()} minutes"
    }

    /** Lead with density: by distance across drives (or when the burst is long), by time for a one-drive burst. */
    fun densityText(h: Hotspot): String {
        val n = h.incidents.size
        val drives = if (h.drivesPassed <= 1) " on the 1 drive recorded here" else " on ${h.drivesHit} of ${h.drivesPassed} drives"
        if (n == 1) return "It had 1 outage$drives"
        val byTime = h.spanMs != null && h.spanMs <= 120_000L
        val within = if (byTime) timeSpanText(h.spanMs!!) else distanceText(h.spanMiles)
        return "It had $n outages within $within$drives"
    }

    fun metricText(h: Hotspot): String {
        val dur = h.worstDurationMs?.let { " for ${DriveRules.formatSeconds(it)}" } ?: ""
        return when (h.worstMetric) {
            DropMetric.LINK -> "the dish lost its link$dur"
            DropMetric.LOSS -> "packet loss peaked at ${h.worstPeak?.let { DriveRules.pct(it) } ?: "25% or more"}$dur"
            DropMetric.PING -> "ping peaked at ${h.worstPeak?.let { "${it.roundToInt()} ms" } ?: "150 ms or more"}$dur"
            DropMetric.OBSTRUCTION -> "the sky view was blocked up to ${h.worstPeak?.let { DriveRules.pct(it) } ?: "5% or more"}$dur"
        }
    }

    fun why(h: Hotspot): String {
        val obs = h.incidents.mapNotNull { it.obstructionMaxPct }.maxOrNull()
        val pingP95 = percentile(h.incidents.mapNotNull { it.pingMaxMs?.toDouble() }, 0.95)
        val causes = h.incidents.mapNotNull { it.dishCause }.distinct()
        val parts = ArrayList<String>()
        parts += metricText(h)
        if (pingP95 != null && h.worstMetric != DropMetric.PING) parts += "ping reached ${pingP95.roundToInt()} ms"
        val causeText = if (causes.isNotEmpty()) "the dish itself reported ${causes.take(2).joinToString(" and ")}" else null
        val tail = when (h.cls) {
            SkyClass.CLEAR_SKY -> {
                val o = obs?.let { if (it < 1f) "obstruction stayed under 1%" else "obstruction stayed at ${DriveRules.pct(it)} or less" }
                listOfNotNull(causeText, o).joinToString(" and ") +
                    (if (causeText != null || o != null) ", so" else "So") + " it looks like coverage on the network side, not the mount"
            }
            SkyClass.OBSTRUCTION -> {
                val o = obs?.let { "obstruction rose to ${DriveRules.pct(it)}" }
                listOfNotNull(causeText, o).joinToString(" and ") +
                    (if (causeText != null || o != null) ", so" else "So") + " these look like trees or an overpass, not a coverage gap"
            }
            SkyClass.UNKNOWN -> "the feed had no sky-view reading here, so it cannot tell trees from coverage yet"
        }
        return "${densityText(h)}; ${parts.joinToString(", ")}; $tail."
            .replace("; So", "; so")
    }

    fun math(h: Hotspot): String {
        val sevParts = h.incidents.groupBy { it.drop.metric }.entries.sortedByDescending { severity(it.key) }.joinToString(" + ") { (m, list) ->
            val dur = list.sumOf { it.drop.durationMs ?: 0L } / 1000.0
            val w = list.map { skyWeight(it.skyClass) }.distinct().joinToString("/") { String.format(Locale.US, "%.1f", it) }
            "${list.size} ${shortMetric(m)} (sev ${severity(m)} × sky $w, ${String.format(Locale.US, "%.1f", dur)} s)"
        }
        return String.format(
            Locale.US,
            "Risk score %.1f = %.1f incident points [%s] × recurrence %.2f (%d of %d drives, %d time%s of day); class: %s, tree share %d%%.",
            h.score, h.points, sevParts, h.recurrence, h.drivesHit, h.drivesPassed, h.timesOfDay.size,
            if (h.timesOfDay.size == 1) "" else "s", h.cls.key.replace('_', '-'), (h.treeShare * 100).roundToInt(),
        )
    }

    fun shortMetric(m: DropMetric) = when (m) {
        DropMetric.LINK -> "link"
        DropMetric.LOSS -> "loss"
        DropMetric.PING -> "ping"
        DropMetric.OBSTRUCTION -> "sky-blocked"
    }

    fun percentile(v: List<Double>, q: Double): Double? {
        if (v.isEmpty()) return null
        val s = v.sorted()
        return s[((s.size - 1) * q).roundToInt().coerceIn(0, s.size - 1)]
    }
}
