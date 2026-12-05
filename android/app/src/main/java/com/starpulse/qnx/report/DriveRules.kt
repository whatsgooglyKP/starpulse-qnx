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

    // ------------------------------------------------------------ where to test next

    data class NextTest(val text: String, val point: LatLon?)

    /**
     * 1) Re-drive the worst window at a different time of day.
     * 2) The adjacent stretch just past whichever end of this drive sits closer to the worst window.
     */
    fun whereNext(
        route: List<LatLon>,
        worst: SegmentScore?,
        startHourLocal: Int?,
        placeOf: (LatLon) -> String,
        extendMiles: Double = EXTEND_MILES,
    ): List<NextTest> {
        val out = ArrayList<NextTest>()
        if (worst != null) {
            val a = placeOf(worst.start)
            val b = placeOf(worst.end)
            val span = if (a == b) "the stretch near $a" else "$a to $b"
            out += NextTest(
                "Re-drive $span (about ${String.format(Locale.US, "%.1f", worst.distanceMiles)} mi) " +
                    "${otherTimeOfDay(startHourLocal)} to confirm whether the drop repeats there.",
                worst.center,
            )
        } else if (route.size >= 2) {
            out += NextTest("Repeat this route once more to build a baseline; no window scored above zero.", null)
        }
        if (route.size >= 2) {
            val first = route.first()
            val last = route.last()
            val nearEnd = worst == null ||
                DriveAnalysis.milesBetween(worst.center, last) <= DriveAnalysis.milesBetween(worst.center, first)
            val anchor = if (nearEnd) last else first
            val inner = pointBack(route, fromEnd = nearEnd, miles = 1.5)
            val bearing = DriveAnalysis.bearingDeg(inner, anchor)
            val target = DriveAnalysis.project(anchor, bearing, extendMiles)
            val verb = if (nearEnd) "ended" else "started"
            out += NextTest(
                "Extend the corridor: continue about ${extendMiles.roundToInt()} mi ${DriveAnalysis.compass(bearing)} past " +
                    "${placeOf(anchor)}, where this drive $verb, toward ${placeOf(target)} (approximate). " +
                    "That stretch was not covered on this drive.",
                target,
            )
        }
        return out
    }

    private fun pointBack(route: List<LatLon>, fromEnd: Boolean, miles: Double): LatLon {
        val seq = if (fromEnd) route.asReversed() else route
        val anchor = seq.first()
        for (p in seq) if (DriveAnalysis.milesBetween(anchor, p) >= miles) return p
        return seq.last()
    }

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
    const val EXTEND_MILES = 2.0
    const val MAX_NEXT_DRIVE = 4
}
