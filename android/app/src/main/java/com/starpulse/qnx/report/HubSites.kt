package com.starpulse.qnx.report

import java.util.Locale
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Candidate Wi-Fi hub sites: a suitability model, separate from outage clustering.
 *
 * 1. Every GPS-tagged tick with a dish reading, from every saved drive, lands in a fixed
 *    ~400 m lat/lon grid cell, so cells from different drives line up.
 * 2. A tick is clean when the link is up, ping < 100 ms, packet loss < 5% and obstruction < 2%.
 * 3. Cell (and zone) suitability = Wilson lower bound (95%) on the clean-sample fraction
 *    × drive factor min(1, drives / 3). Thin data ranks low on its own.
 * 4. Cells with a Wilson bound ≥ 0.8 and no incident are merged with their 8 neighbours
 *    into zones (connected components). A zone is a candidate only when at least
 *    [MIN_DRIVES] distinct drives back it and its suitability is ≥ [MIN_SCORE]; otherwise
 *    it is listed as provisional, to re-drive.
 *
 * It measures where a dish held a clean link. It says nothing about demand or need, and it is
 * not a Starlink service.
 */
object HubSites {

    const val CELL_M = 400.0
    const val CLEAN_PING_MS = 100f
    const val CLEAN_LOSS = 0.05f
    const val CLEAN_OBSTRUCTION = 0.02f
    const val Z = 1.96
    const val DRIVES_FOR_FULL_CONFIDENCE = 3
    const val CELL_MIN_LOWER_BOUND = 0.8
    const val MIN_DRIVES = 2
    const val MIN_SCORE = 0.5
    const val MIN_SAMPLES = 10
    const val TOP_N = 3

    const val FORMULA =
        "Hub suitability = Wilson lower bound (95%) on the share of clean samples (link up, ping < 100 ms, " +
            "loss < 5%, obstruction < 2%) × min(1, drives / 3), over ~400 m grid cells; cells with a bound ≥ 0.8 " +
            "and no incident merge into zones. A zone needs 2+ drives to count as a candidate."

    data class CellKey(val row: Int, val col: Int)

    class Cell(val key: CellKey) {
        var samples = 0
        var clean = 0
        var connected = 0
        var connKnown = 0
        val pings = ArrayList<Double>()
        var lossSum = 0.0
        var lossN = 0
        var obsSum = 0.0
        var obsN = 0
        var obsMax: Double? = null
        var drops = 0
        val drives = HashSet<String>()
        val timesOfDay = HashSet<String>()
        var latSum = 0.0
        var lonSum = 0.0
        val center: LatLon get() = LatLon(latSum / samples, lonSum / samples)
        val connectedFraction: Double? get() = if (connKnown == 0) null else connected.toDouble() / connKnown
        val lossMeanPct: Double? get() = if (lossN == 0) null else 100.0 * lossSum / lossN
        val obsMeanPct: Double? get() = if (obsN == 0) null else 100.0 * obsSum / obsN
        val lowerBound: Double get() = wilsonLower(clean, samples)
        val score: Double get() = lowerBound * driveFactor(drives.size)
    }

    data class Zone(
        val cells: List<Cell>,
        val center: LatLon,
        val miles: Double,
        val samples: Int,
        val clean: Int,
        val lowerBound: Double,
        val driveFactor: Double,
        val score: Double,
        val drives: Int,
        val timesOfDay: List<String>,
        val pingP50Ms: Double?,
        val pingP95Ms: Double?,
        val lossMeanPct: Double?,
        val obsMaxPct: Double?,
        val candidate: Boolean,
        var number: Int = 0,
        var place: String? = null,
        var why: String = "",
        var math: String = "",
    )

    data class Result(val zones: List<Zone>, val candidates: List<Zone>, val provisional: List<Zone>, val drivesConsidered: Int, val cells: Int)

    /** Wilson score interval lower bound for [k] successes out of [n] (95% with z = 1.96). */
    fun wilsonLower(k: Int, n: Int, z: Double = Z): Double {
        if (n <= 0) return 0.0
        val p = k.toDouble() / n
        val z2 = z * z
        val centre = p + z2 / (2 * n)
        val margin = z * sqrt(p * (1 - p) / n + z2 / (4.0 * n * n))
        return ((centre - margin) / (1 + z2 / n)).coerceIn(0.0, 1.0)
    }

    fun driveFactor(drives: Int): Double = min(1.0, drives.toDouble() / DRIVES_FOR_FULL_CONFIDENCE)

    fun isClean(t: ReportTick): Boolean = t.connected == true &&
        t.pingMs != null && t.pingMs < CLEAN_PING_MS &&
        (t.dropRate ?: 0f) < CLEAN_LOSS &&
        (t.fractionObstructed ?: 0f) < CLEAN_OBSTRUCTION && t.currentlyObstructed != true

    private const val M_PER_DEG_LAT = 111_320.0

    fun cellOf(lat: Double, lon: Double): CellKey {
        val latStep = CELL_M / M_PER_DEG_LAT
        val row = floor(lat / latStep).toInt()
        val rowLat = (row + 0.5) * latStep
        val lonStep = CELL_M / (M_PER_DEG_LAT * cos(Math.toRadians(rowLat)).coerceAtLeast(0.01))
        return CellKey(row, floor(lon / lonStep).toInt())
    }

    /** Aggregates every drive's ticks into grid cells (only ticks with GPS and a dish reading count). */
    fun aggregate(drives: List<DriveIncidents>, zone: java.util.TimeZone): Map<CellKey, Cell> {
        val cells = HashMap<CellKey, Cell>()
        for (d in drives) {
            for (t in d.ticks) {
                val lat = t.latitude ?: continue
                val lon = t.longitude ?: continue
                if (t.connected == null) continue
                val c = cells.getOrPut(cellOf(lat, lon)) { Cell(cellOf(lat, lon)) }
                c.samples++
                if (isClean(t)) c.clean++
                c.connKnown++
                if (t.connected == true) c.connected++
                t.pingMs?.let { c.pings += it.toDouble() }
                t.dropRate?.let { c.lossSum += it; c.lossN++ }
                t.fractionObstructed?.let {
                    c.obsSum += it; c.obsN++
                    c.obsMax = maxOf(c.obsMax ?: 0.0, it * 100.0)
                }
                c.drives += d.driveId
                c.timesOfDay += Hotspots.timeOfDay(t.timestampMs, zone)
                c.latSum += lat; c.lonSum += lon
            }
            for (i in d.incidents) {
                val p = i.point ?: continue
                cells[cellOf(p.lat, p.lon)]?.let { it.drops++ }
            }
        }
        return cells
    }

    fun evaluate(drives: List<DriveIncidents>, zone: java.util.TimeZone): Result {
        val cells = aggregate(drives, zone)
        val good = cells.values.filter { it.samples >= MIN_SAMPLES && it.drops == 0 && it.lowerBound >= CELL_MIN_LOWER_BOUND }
        val byKey = good.associateBy { it.key }
        val seen = HashSet<CellKey>()
        val zones = ArrayList<Zone>()
        for (c in good) {
            if (!seen.add(c.key)) continue
            val members = ArrayList<Cell>()
            val stack = ArrayDeque<Cell>().apply { add(c) }
            while (stack.isNotEmpty()) {
                val cur = stack.removeLast()
                members += cur
                for (dr in -1..1) for (dc in -1..1) {
                    val nk = CellKey(cur.key.row + dr, cur.key.col + dc)
                    val n = byKey[nk] ?: continue
                    if (seen.add(nk)) stack.add(n)
                }
            }
            zones += zoneOf(members, drives)
        }
        val ranked = zones.sortedWith(compareByDescending<Zone> { it.score }.thenByDescending { it.miles })
        val candidates = ranked.filter { it.candidate }.take(TOP_N)
        val provisional = ranked.filterNot { it.candidate }.sortedWith(
            compareByDescending<Zone> { it.lowerBound }.thenByDescending { it.miles },
        ).take(TOP_N)
        (candidates + provisional).forEachIndexed { i, z -> z.number = i + 1; z.why = why(z); z.math = math(z) }
        return Result(ranked, candidates, provisional, drives.size, cells.size)
    }

    private fun zoneOf(members: List<Cell>, drives: List<DriveIncidents>): Zone {
        val n = members.sumOf { it.samples }
        val k = members.sumOf { it.clean }
        val driveIds = members.flatMap { it.drives }.toSet()
        val tod = members.flatMap { it.timesOfDay }.distinct()
        val lb = wilsonLower(k, n)
        val df = driveFactor(driveIds.size)
        val keys = members.map { it.key }.toSet()
        // Length = the longest single-drive pass through the zone's cells (consecutive ticks in the zone).
        var bestMiles = 0.0
        for (d in drives) {
            var mi = 0.0
            var prev: ReportTick? = null
            for (t in d.ticks.sortedBy { it.timestampMs }) {
                val lat = t.latitude; val lon = t.longitude
                val inZone = lat != null && lon != null && cellOf(lat, lon) in keys
                if (inZone && prev != null && t.timestampMs - prev.timestampMs <= 10_000L) {
                    mi += DriveAnalysis.milesBetween(LatLon(prev.latitude!!, prev.longitude!!), LatLon(lat!!, lon!!))
                }
                prev = if (inZone) t else null
            }
            bestMiles = maxOf(bestMiles, mi)
        }
        val pings = members.flatMap { it.pings }
        val lossN = members.sumOf { it.lossN }
        val wLat = members.sumOf { it.latSum } / n
        val wLon = members.sumOf { it.lonSum } / n
        return Zone(
            cells = members, center = LatLon(wLat, wLon), miles = bestMiles, samples = n, clean = k,
            lowerBound = lb, driveFactor = df, score = lb * df, drives = driveIds.size, timesOfDay = tod,
            pingP50Ms = Hotspots.percentile(pings, 0.5), pingP95Ms = Hotspots.percentile(pings, 0.95),
            lossMeanPct = if (lossN == 0) null else 100.0 * members.sumOf { it.lossSum } / lossN,
            obsMaxPct = members.mapNotNull { it.obsMax }.maxOrNull(),
            candidate = driveIds.size >= MIN_DRIVES && lb * df >= MIN_SCORE,
        )
    }

    fun why(z: Zone): String {
        val span = if (z.miles >= 0.1) String.format(Locale.US, "%.1f miles", z.miles) else "${(z.miles * 5280).roundToInt()} ft"
        val drives = if (z.drives == 1) "on 1 drive so far" else "on ${z.drives} drives (${z.timesOfDay.joinToString(" and ")})"
        val ping = z.pingP95Ms?.let { "ping p95 ${it.roundToInt()} ms" } ?: "ping under 100 ms"
        val obs = z.obsMaxPct?.let { if (it < 0.5) "obstruction under 0.5%" else String.format(Locale.US, "obstruction at most %.1f%%", it) }
            ?: "obstruction not reported"
        val cleanPct = (100.0 * z.clean / z.samples).roundToInt()
        return "Held a clean link for $span $drives: $cleanPct% of ${z.samples} samples clean, $ping, no drops, $obs."
    }

    fun math(z: Zone): String = String.format(
        Locale.US,
        "Suitability %.2f = Wilson lower bound %.2f on %d/%d clean samples × drive factor %.2f (%d drive%s / %d).",
        z.score, z.lowerBound, z.clean, z.samples, z.driveFactor, z.drives, if (z.drives == 1) "" else "s", DRIVES_FOR_FULL_CONFIDENCE,
    )
}
