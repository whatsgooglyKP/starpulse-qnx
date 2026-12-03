package com.starpulse.qnx.route

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One real GPS breadcrumb recorded while streaming. Never synthesized. */
data class RoutePoint(
    val lat: Double,
    val lon: Double,
    val speedMph: Float?,
    /** True when the Starlink dish reported `currently_obstructed` at the moment of this fix. */
    val obstructed: Boolean,
    val timestampMs: Long,
)

/** Immutable breadcrumb trail + cumulative distance. */
data class RouteTrail(
    val points: List<RoutePoint> = emptyList(),
    val distanceMiles: Double = 0.0,
    /** Wall-clock start of this trail (VM creation or last "Clear Trail"); outage pins before it are hidden. */
    val startedAtMs: Long = System.currentTimeMillis(),
) {
    /**
     * Appends [p] only when it is at least [MIN_STEP_METERS] from the previous breadcrumb.
     * Returns this instance unchanged otherwise. Capped at [MAX_POINTS] (oldest dropped);
     * the cumulative distance keeps counting past the cap.
     */
    fun withPoint(p: RoutePoint): RouteTrail {
        val last = points.lastOrNull()
        var added = 0.0
        if (last != null) {
            val m = haversineMeters(last.lat, last.lon, p.lat, p.lon)
            if (m < MIN_STEP_METERS) return this
            added = m / METERS_PER_MILE
        }
        val next = if (points.size >= MAX_POINTS) points.subList(points.size - MAX_POINTS + 1, points.size) + p
        else points + p
        return copy(points = next, distanceMiles = distanceMiles + added)
    }

    companion object {
        const val MIN_STEP_METERS = 2.0
        const val MAX_POINTS = 2000
        const val METERS_PER_MILE = 1609.344
        private const val EARTH_RADIUS_M = 6_371_008.8

        fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(a)))
        }
    }
}
