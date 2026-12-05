package com.starpulse.qnx.report

import com.starpulse.qnx.route.RoutePoint
import com.starpulse.qnx.route.RouteTrail

/**
 * Drops GPS fixes that imply an impossible move: more than [MAX_MPH] between a fix and the
 * last accepted one (a multipath or cold-start jump draws a straight line across the map).
 * Runs before distance, route drawing, drop placement and hotspot clustering.
 *
 * If [REANCHOR_AFTER] fixes in a row are rejected but agree with each other, the earlier
 * accepted fix was the bad one, so the filter re-anchors on the new position instead of
 * throwing the rest of the drive away. Fixes closer together in time than [MIN_DT_MS] are
 * checked against a [MIN_JUMP_M] distance floor so GPS jitter at a stop is never flagged.
 */
object GpsJumpFilter {

    const val MAX_MPH = 100.0
    const val MIN_DT_MS = 1_000L
    const val MIN_JUMP_M = 150.0
    const val REANCHOR_AFTER = 3

    private const val MPS_PER_MPH = 0.44704

    /** One flag per input fix (time order): true = keep. */
    fun keepMask(ts: LongArray, lat: DoubleArray, lon: DoubleArray): BooleanArray {
        val n = ts.size
        val keep = BooleanArray(n) { true }
        var anchor = -1
        var anchorConfirmed = false
        val rejected = ArrayList<Int>()
        for (i in 0 until n) {
            if (anchor < 0) { anchor = i; continue }
            if (plausible(ts, lat, lon, anchor, i)) {
                anchor = i
                anchorConfirmed = true
                rejected.clear()
                continue
            }
            keep[i] = false
            rejected += i
            if (rejected.size >= REANCHOR_AFTER) {
                val consistent = (1 until rejected.size).all { k -> plausible(ts, lat, lon, rejected[k - 1], rejected[k]) }
                if (consistent) {
                    // The run agrees with itself. An unconfirmed lone anchor (e.g. a cold-start fix) was the outlier.
                    if (!anchorConfirmed) keep[anchor] = false
                    rejected.forEach { keep[it] = true }
                    anchor = rejected.last()
                    anchorConfirmed = true
                    rejected.clear()
                } else {
                    rejected.removeAt(0)
                }
            }
        }
        return keep
    }

    private fun plausible(ts: LongArray, lat: DoubleArray, lon: DoubleArray, a: Int, b: Int): Boolean {
        val d = RouteTrail.haversineMeters(lat[a], lon[a], lat[b], lon[b])
        if (d <= MIN_JUMP_M) return true
        val dtS = (ts[b] - ts[a]).coerceAtLeast(MIN_DT_MS) / 1000.0
        return d / dtS <= MAX_MPH * MPS_PER_MPH
    }

    fun filterPoints(points: List<RoutePoint>): List<RoutePoint> {
        if (points.size < 2) return points
        val sorted = points.sortedBy { it.timestampMs }
        val mask = keepMask(
            LongArray(sorted.size) { sorted[it].timestampMs },
            DoubleArray(sorted.size) { sorted[it].lat },
            DoubleArray(sorted.size) { sorted[it].lon },
        )
        return sorted.filterIndexed { i, _ -> mask[i] }
    }

    /** Keeps every tick (the dish reading is still real) but clears an implausible position. */
    fun filterTicks(ticks: List<ReportTick>): List<ReportTick> {
        val sorted = ticks.sortedBy { it.timestampMs }
        val idx = sorted.indices.filter { sorted[it].latitude != null && sorted[it].longitude != null }
        if (idx.size < 2) return sorted
        val mask = keepMask(
            LongArray(idx.size) { sorted[idx[it]].timestampMs },
            DoubleArray(idx.size) { sorted[idx[it]].latitude!! },
            DoubleArray(idx.size) { sorted[idx[it]].longitude!! },
        )
        val out = sorted.toMutableList()
        idx.forEachIndexed { k, i -> if (!mask[k]) out[i] = out[i].copy(latitude = null, longitude = null) }
        return out
    }
}
