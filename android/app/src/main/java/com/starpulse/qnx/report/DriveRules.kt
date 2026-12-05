package com.starpulse.qnx.report

import java.util.Locale
import kotlin.math.roundToInt

/** Facts the recommendation rules look at. Every field is measured, never estimated. */
data class DriveFacts(
    val drops: List<SignalDrop>,
    val worst: SegmentScore?,
    val distanceMiles: Double?,
    val tickCount: Int,
    val ticksWithGps: Int,
    val obstructionAvgPct: Float?,
    val obstructionMaxPct: Float?,
    val usedQnxCapture: Boolean,
    val gpsSkewP95Ms: Double?,
    /** Local hour (0-23) when the drive started, for time-of-day advice. */
    val startHourLocal: Int?,
)

data class Finding(val timeMs: Long, val text: String, val flagged: Boolean)

/**
 * Rule-based wording for the Drive Report. Rules are the source of truth: each line
 * quotes a measured value, and nothing here guesses at causes it cannot see.
 */
object DriveRules {

    const val MAX_FINDINGS = 5
    const val FLAG_LINK_MS = 5_000L
    const val FLAG_SENTENCE = "We flag this stretch as likely susceptible to outages."

    // ------------------------------------------------------------ findings

    fun findings(drops: List<SignalDrop>, worst: SegmentScore?, placeOf: (SignalDrop) -> String): Pair<List<Finding>, Int> {
        // An obstruction run that overlaps a link drop is folded into the link-drop sentence.
        val links = drops.filter { it.metric == DropMetric.LINK }
        val visible = drops.filterNot { d ->
            d.metric == DropMetric.OBSTRUCTION && links.any { overlaps(it, d) }
        }
        val ranked = visible.sortedWith(
            compareBy<SignalDrop> { if (it.metric == DropMetric.LINK) 0 else 1 }
                .thenByDescending { it.durationMs ?: 0L }
                .thenBy { it.startMs },
        )
        val chosen = ranked.take(MAX_FINDINGS).sortedBy { it.startMs }
        val list = chosen.map { d ->
            val inWorst = worst != null && d.startMs >= worst.startMs && d.startMs <= worst.endMs
            val flagged = (d.metric == DropMetric.LINK && (d.durationMs ?: 0L) >= FLAG_LINK_MS) || inWorst
            Finding(d.startMs, sentence(d, placeOf(d)) + if (flagged) " $FLAG_SENTENCE" else "", flagged)
        }
        return list to (visible.size - chosen.size)
    }

    fun sentence(d: SignalDrop, place: String): String {
        val dur = d.durationMs?.let { formatSeconds(it) }
        val obst = d.obstructionPct?.takeIf { it >= OBSTRUCTION_ADVICE_PCT }?.let { " while obstruction rose to ${pct(it)}" } ?: ""
        val tail = if (d.stillActive) " (still active when the recording stopped)" else ""
        return when (d.metric) {
            DropMetric.LINK ->
                if (dur != null) "Near $place, the dish was disconnected for $dur$obst$tail."
                else "Near $place, the dish lost its link (duration not recorded)."
            DropMetric.PING -> {
                val peak = d.peakValue?.let { "${it.roundToInt()} ms" } ?: "150 ms or more"
                if (dur != null) "Near $place, ping rose to $peak for $dur$obst$tail."
                else "Near $place, ping rose to $peak."
            }
            DropMetric.LOSS -> {
                val peak = d.peakValue?.let { pct(it) } ?: "25% or more"
                if (dur != null) "Near $place, packet loss reached $peak for $dur$obst$tail."
                else "Near $place, packet loss reached $peak."
            }
            DropMetric.OBSTRUCTION -> {
                val peak = d.peakValue?.let { " (up to ${pct(it)} of the sky)" } ?: ""
                if (dur != null) "Near $place, the dish reported a blocked sky view for $dur$peak$tail."
                else "Near $place, the dish reported a blocked sky view$peak."
            }
        }
    }

    // ------------------------------------------------------------ next drive

    fun nextDrive(f: DriveFacts, worstPlace: String?): List<String> {
        val out = ArrayList<String>()
        val links = f.drops.filter { it.metric == DropMetric.LINK }
        val pings = f.drops.filter { it.metric == DropMetric.PING }
        val losses = f.drops.filter { it.metric == DropMetric.LOSS }
        val obstructed = f.drops.filter { it.metric == DropMetric.OBSTRUCTION }
        val obstMax = listOfNotNull(f.obstructionMaxPct, obstructed.mapNotNull { it.peakValue }.maxOrNull()).maxOrNull()

        if (f.tickCount > 0 && f.ticksWithGps == 0) {
            out += "No GPS fixes were recorded. Check that StarPulse has Precise location permission " +
                "and that the phone can see the sky on its mount."
        } else if (f.tickCount > 0 && f.ticksWithGps < f.tickCount * 0.8) {
            val missing = 100.0 * (f.tickCount - f.ticksWithGps) / f.tickCount
            out += "GPS was missing on ${missing.roundToInt()}% of samples, so some drops could not be placed. " +
                "Check Precise location permission and keep the phone's screen on while recording."
        }
        if (obstMax != null && (obstMax >= OBSTRUCTION_ADVICE_PCT || obstructed.isNotEmpty())) {
            val avg = f.obstructionAvgPct?.let { " (average ${pct(it)})" } ?: ""
            val where = worstPlace?.let { " Note any tree cover or overpasses near $it." } ?: ""
            out += "Check the dish mount and its view of the sky: obstruction peaked at ${pct(obstMax)}$avg. " +
                "Make sure the Starlink Mini sits flat on the roof with nothing taller beside it.$where"
        }
        if (links.isNotEmpty()) {
            val total = links.sumOf { it.durationMs ?: 0L }
            val totalText = if (total > 0) " for ${formatSeconds(total)} in total" else ""
            out += "The dish disconnected ${times(links.size)}$totalText. Re-drive the same stretch " +
                "to see whether the drops happen at the same spots."
        }
        if (pings.isNotEmpty()) {
            val peak = pings.mapNotNull { it.peakValue }.maxOrNull()?.let { " (peak ${it.roundToInt()} ms)" } ?: ""
            out += "Ping reached 150 ms or more ${times(pings.size)}$peak. Note the time of day and repeat " +
                "the route at a different hour to tell network load apart from the location."
        }
        if (losses.isNotEmpty()) {
            out += "Packet loss hit 25% or more ${times(losses.size)}. Compare those spots with the obstruction " +
                "readings: loss without obstruction points to coverage rather than the mount."
        }
        if (!f.usedQnxCapture) {
            out += "This report used the phone's own session log. Start the laptop relay and QNX outage_monitor " +
                "before driving so the report uses the 250 ms QNX capture."
        }
        if (f.gpsSkewP95Ms != null && f.gpsSkewP95Ms > SKEW_ADVICE_MS) {
            out += "On QNX, the gap between each GPS fix and its dish sample reached ${f.gpsSkewP95Ms.roundToInt()} ms (p95). " +
                "Check the phone-to-laptop link so drops are pinned to the right spot."
        }
        if (f.distanceMiles != null && f.distanceMiles < SHORT_DRIVE_MI) {
            out += "This drive covered ${String.format(Locale.US, "%.1f", f.distanceMiles)} mi. A loop of 10 mi or more " +
                "gives the scoring enough 0.5-mile windows to compare."
        }
        if (f.drops.isEmpty()) {
            out += "No signal drops were recorded. Log the same route once more to confirm, then try a stretch " +
                "with heavier tree cover."
        }
        return out.take(MAX_NEXT_DRIVE)
    }

    // ------------------------------------------------------------ next drive recommendations

    /** One recommendation. [point]/[name] are set when it applies to a place; [why] quotes measured data. */
    data class NextTest(val text: String, val point: LatLon?, val name: String? = null, val why: String? = null)

    const val MAX_RECS = 4

    /** "Name (lat, lon)" with 5 decimals; just "(lat, lon)" when the name is itself a coordinate. */
    fun at(name: String?, p: LatLon): String {
        val c = BlackBoxParsers.formatCoord(p.lat, p.lon)
        return if (name.isNullOrBlank() || name.matches(Regex("^-?\\d+\\.\\d+, -?\\d+\\.\\d+$"))) "($c)" else "$name ($c)"
    }

    /** Orders [spots] by nearest neighbour starting from [from]. */
    fun nearestOrder(spots: List<Hotspot>, from: LatLon?): List<Hotspot> {
        val left = spots.toMutableList()
        val out = ArrayList<Hotspot>()
        var cur = from ?: left.firstOrNull()?.center ?: return out
        while (left.isNotEmpty()) {
            val n = left.minByOrNull { DriveAnalysis.milesBetween(cur, it.center) }!!
            out += n
            left.remove(n)
            cur = n.center
        }
        return out
    }

    private val TOD_ORDER = listOf("morning", "afternoon", "evening")

    fun suggestTime(hit: Collection<String>): String {
        val free = TOD_ORDER.filter { it !in hit }
        return when {
            hit.isEmpty() -> "at a different time of day"
            free.isEmpty() -> "at another hour of the day"
            else -> "in the ${free.joinToString(" or ")} (they were hit in the ${hit.sortedBy { TOD_ORDER.indexOf(it) }.joinToString(" and ")})"
        }
    }

    /**
     * Next drive recommendations, built only from measured values. When data is thin (one drive),
     * the first item is always to re-drive the same route at a different time of day.
     */
    fun recommendations(
        spots: List<Hotspot>,
        drivesConsidered: Int,
        route: List<LatLon>,
        incidents: List<Incident>,
        hubs: HubSites.Result?,
        facts: DriveFacts,
        zone: java.util.TimeZone,
        placeOf: (LatLon) -> String,
    ): List<NextTest> {
        val out = ArrayList<NextTest>()
        val start = route.firstOrNull()
        val priority = spots.filter { it.cls != SkyClass.OBSTRUCTION }.take(Hotspots.TOP_N)
        val thin = drivesConsidered < 2

        if (priority.isNotEmpty()) {
            val order = nearestOrder(priority, start)
            val hops = order.joinToString(" → ") { "spot ${it.number} ${at(it.place, it.center)}" }
            val tod = order.flatMap { it.timesOfDay }.toSet()
            val speeds = order.flatMap { it.incidents }.mapNotNull { it.speedMph }.filter { it > 1f }
            val speedNote = if (speeds.size >= 2) {
                " The drops came at ${speeds.min().roundToInt()}–${speeds.max().roundToInt()} mph (phone GPS); keep a similar speed so the passes compare."
            } else ""
            val lead = if (thin) "Not enough data yet (1 drive): re-drive the same route" else "Re-drive the clear-sky spots in this order"
            val from = start?.let { " from your start at ${at(placeOf(it), it)}" } ?: ""
            val first = order.first()
            val topRanked = priority.first()
            out += NextTest(
                "$lead${from}, passing $hops, ${suggestTime(tod)}, to tell network load apart from location.$speedNote",
                first.center, first.place,
                "Starts at the nearest spot. Spot ${topRanked.number} ranks first with risk score ${String.format(Locale.US, "%.1f", topRanked.score)} " +
                    "from ${Hotspots.outageWord(topRanked.incidents.size)} (${topRanked.confidence}).",
            )
            val once = priority.filter { it.drivesHit == 1 && it.drivesPassed >= 2 }
            if (!thin && once.isNotEmpty()) {
                val o = once.first()
                out += NextTest(
                    "Low confidence: ${once.joinToString(", ") { "spot ${it.number}" }} showed up on only 1 of ${o.drivesPassed} drives; one more pass shows whether ${if (once.size == 1) "it repeats" else "they repeat"}.",
                    o.center, o.place, "Seen on 1 drive out of ${o.drivesPassed} that passed within 200 m.",
                )
            }
        } else if (route.size >= 2) {
            val mid = route[route.size / 2]
            val what = if (spots.isEmpty()) "No outages were recorded" else "Every outage lined up with tree/overpass cover"
            out += NextTest(
                "$what on ${if (drivesConsidered <= 1) "this drive" else "$drivesConsidered drives"}. Re-drive the same route ${suggestTime(facts.startHourLocal?.let { listOf(hourBucket(it)) }.orEmpty())} to build a baseline.",
                mid, placeOf(mid), "Midpoint of the recorded route; no clear-sky outage spot to target yet.",
            )
        }

        val trees = incidents.filter { it.skyClass == SkyClass.OBSTRUCTION }
        if (trees.isNotEmpty()) {
            val short = trees.count { (it.drop.durationMs ?: 0L) < 5_000L }
            val obsMax = trees.mapNotNull { it.obstructionMaxPct }.maxOrNull()
            val treeSpot = spots.firstOrNull { it.cls == SkyClass.OBSTRUCTION }
            val shortText = if (short == trees.size) "$short short outage${if (short == 1) "" else "s"}" else "${trees.size} outages ($short under 5 s)"
            out += NextTest(
                "$shortText lined up with tree/overpass cover" + (obsMax?.let { " (obstruction rose to ${pct(it)})" } ?: "") +
                    ". That is expected for a roof-mounted dish and lower priority; focus on the longer drops with a clear sky.",
                treeSpot?.center, treeSpot?.place,
                "Classified from the dish's own outage cause when the feed has one, otherwise from its measured obstruction during each outage" +
                    (obsMax?.let { " (peak ${pct(it)})" } ?: "") + ".",
            )
        }

        val ref = hubs?.candidates?.firstOrNull() ?: hubs?.provisional?.firstOrNull()
        if (ref != null) {
            val label = if (ref.candidate) "hub site ${ref.number}" else "provisional clean stretch ${ref.number}"
            out += NextTest(
                "Use $label ${at(ref.place, ref.center)} as your clean reference stretch and a safe place to stop between passes.",
                ref.center, ref.place, ref.why,
            )
        }

        if (!facts.usedQnxCapture) {
            out += NextTest(
                "This report used the phone's own log. Start the laptop relay and QNX outage_monitor before driving so the 250 ms QNX capture, including the dish's own outage cause, is recorded.",
                null,
            )
        }
        if (facts.tickCount > 0 && facts.ticksWithGps < facts.tickCount * 0.8) {
            val missing = 100.0 * (facts.tickCount - facts.ticksWithGps) / facts.tickCount
            out += NextTest("GPS was missing on ${missing.roundToInt()}% of samples, so some outages could not be placed. Check Precise location permission and keep the screen on.", null)
        }
        return out.take(MAX_RECS)
    }

    private fun hourBucket(h: Int) = when { h < 12 -> "morning"; h < 17 -> "afternoon"; else -> "evening" }

    fun otherTimeOfDay(hour: Int?): String = when {
        hour == null -> "at a different time of day"
        hour < 12 -> "in the afternoon or evening"
        hour < 17 -> "in the morning or evening"
        else -> "in the morning or midday"
    }

    // ------------------------------------------------------------ formatting

    fun formatSeconds(ms: Long): String {
        val s = ms / 1000.0
        return when {
            s < 10 -> String.format(Locale.US, "%.1f s", s)
            s < 120 -> "${s.roundToInt()} s"
            else -> BlackBoxParsers.formatDuration(ms)
        }
    }

    fun pct(v: Float): String = if (v < 10f) String.format(Locale.US, "%.1f%%", v) else "${v.roundToInt()}%"

    private fun times(n: Int) = if (n == 1) "once" else "$n times"

    private fun overlaps(a: SignalDrop, b: SignalDrop): Boolean {
        val aEnd = a.endMs ?: a.startMs
        val bEnd = b.endMs ?: b.startMs
        return a.startMs <= bEnd + 1_000 && b.startMs <= aEnd + 1_000
    }

    const val OBSTRUCTION_ADVICE_PCT = 5f
    const val SKEW_ADVICE_MS = 1_000.0
    const val SHORT_DRIVE_MI = 2.0
    const val MAX_NEXT_DRIVE = 4
}
