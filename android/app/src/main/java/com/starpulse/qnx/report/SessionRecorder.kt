package com.starpulse.qnx.report

import com.starpulse.qnx.network.StarlinkSnapshot
import com.starpulse.qnx.sensors.VehicleSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One real merged Starlink + vehicle reading taken while live streaming. Never synthesized. */
data class SessionSample(
    val timestampMs: Long,
    val connected: Boolean?,
    val pingMs: Float?,
    val dropRate: Float?,
    val fractionObstructed: Float?,
    val currentlyObstructed: Boolean?,
    val pollLatencyUs: Long?,
    val bridgeRttMs: Long?,
    val speedMph: Float?,
    val latitude: Double?,
    val longitude: Double?,
    val hasFix: Boolean,
)

/**
 * Ring-buffer of live snapshots recorded only while the user is streaming.
 * Used as a fallback when the QNX `/capture` tape is not reachable.
 */
class SessionRecorder(private val maxSamples: Int = MAX_SAMPLES) {

    private val lock = Any()
    private val items = ArrayList<SessionSample>(4096)
    private val _hasData = MutableStateFlow(false)
    val hasData: StateFlow<Boolean> = _hasData.asStateFlow()

    /** Records one sample and returns it, or null when the snapshot carried nothing useful. */
    fun record(starlink: StarlinkSnapshot, vehicle: VehicleSnapshot, nowMs: Long = System.currentTimeMillis()): SessionSample? {
        val useful = starlink.connected ||
            starlink.popPingLatencyMs != null ||
            starlink.fractionObstructed != null ||
            starlink.bridgeReachable ||
            vehicle.hasFix
        if (!useful) return null
        // Never record the post-stop "Streaming stopped" snapshot as a link loss.
        if (starlink.status == "Streaming stopped") return null
        val sample = SessionSample(
            timestampMs = nowMs,
            connected = if (starlink.bridgeReachable || starlink.connected) starlink.connected else null,
            pingMs = starlink.popPingLatencyMs,
            dropRate = starlink.popPingDropRate,
            fractionObstructed = starlink.fractionObstructed,
            currentlyObstructed = starlink.currentlyObstructed,
            pollLatencyUs = starlink.pollLatencyUs,
            bridgeRttMs = starlink.httpRoundTripMs,
            speedMph = if (vehicle.hasFix) vehicle.speedMph else null,
            latitude = if (vehicle.hasFix) vehicle.latitude else null,
            longitude = if (vehicle.hasFix) vehicle.longitude else null,
            hasFix = vehicle.hasFix,
        )
        synchronized(lock) {
            items.add(sample)
            if (items.size > maxSamples) {
                items.subList(0, items.size - maxSamples).clear()
            }
        }
        if (!_hasData.value) _hasData.value = true
        return sample
    }

    fun snapshot(): List<SessionSample> = synchronized(lock) { items.toList() }

    /** Drops the in-memory buffer only. Saved session files on disk are not touched. */
    fun clear() = synchronized(lock) {
        items.clear()
        _hasData.value = false
    }

    fun isEmpty(): Boolean = synchronized(lock) { items.isEmpty() }

    companion object {
        const val MAX_SAMPLES = 25_000
    }
}
