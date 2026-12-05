package com.starpulse.qnx.network

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * One real /dev/starlink reading relayed by the QNX bridge. Every numeric field is nullable:
 * `null` = the dish/bridge did not report it, shown as a dash in the UI.
 * [connected] stays false until a real live packet with `"connected": true` arrives.
 */
data class StarlinkSnapshot(
    val connected: Boolean = false,
    val status: String = STATUS_AWAITING,
    /** True once the HTTP bridge itself answered (even if the dish is not attached yet). */
    val bridgeReachable: Boolean = false,
    val timestampNs: Long? = null,
    val pollLatencyUs: Long? = null,
    val deviceId: String? = null,
    val softwareVersion: String? = null,
    val uptimeS: Long? = null,
    val popPingLatencyMs: Float? = null,
    val popPingDropRate: Float? = null,
    val downlinkMbps: Float? = null,
    val uplinkMbps: Float? = null,
    val currentlyObstructed: Boolean? = null,
    val fractionObstructed: Float? = null,
    val validS: Float? = null,
    val boresightAzimuthDeg: Float? = null,
    val boresightElevationDeg: Float? = null,
    /** 12 x 30-degree azimuth wedges, or null when the dish has not reported them. */
    val wedgeFractionObstructed: List<Float>? = null,
    val isSnrAboveNoiseFloor: Boolean? = null,
    /** Phone -> bridge HTTP round trip, measured locally. */
    val httpRoundTripMs: Long? = null,
    /** elapsedRealtime() when this snapshot was received. */
    val receivedAtElapsedMs: Long? = null,
    val lastError: String? = null,
) {
    companion object {
        const val STATUS_AWAITING = "Awaiting live QNX / Starlink stream"
    }
}

/**
 * Polls `http://<qnxHost>:9202/starlink` at 2 Hz using plain HttpURLConnection.
 * The bridge serves the exact JSON that QNX `starlink_rm` exposes on /dev/starlink.
 */
class QnxStarlinkClient(private val scope: CoroutineScope) {

    private val _snapshot = MutableStateFlow(StarlinkSnapshot())
    val snapshot: StateFlow<StarlinkSnapshot> = _snapshot.asStateFlow()

    private var pollJob: Job? = null
    @Volatile private var host: String? = null
    @Volatile private var pollConnection: HttpURLConnection? = null
    // Bumped on stop/clear so an in-flight HTTP poll cannot write stale dish numbers back.
    private val epoch = AtomicInteger(0)

    fun start(qnxHost: String?) {
        host = qnxHost
        if (pollJob?.isActive == true) return
        val myEpoch = epoch.get()
        pollJob = scope.launch(Dispatchers.IO) { pollLoop(myEpoch) }
    }

    fun updateHost(qnxHost: String?) {
        host = qnxHost
    }

    fun stop() {
        invalidatePollers()
        _snapshot.value = StarlinkSnapshot(status = "Streaming stopped")
    }

    /** Resets /dev/starlink readouts to the idle awaiting state. */
    fun clearLiveReadings() {
        invalidatePollers()
        _snapshot.value = StarlinkSnapshot()
    }

    private fun invalidatePollers() {
        epoch.incrementAndGet()
        pollJob?.cancel()
        pollJob = null
        // disconnect() can block until the in-flight socket tears down; do it off the UI thread.
        val conn = pollConnection
        pollConnection = null
        if (conn != null) {
            scope.launch(Dispatchers.IO) { runCatching { conn.disconnect() } }
        }
    }

    private fun publish(myEpoch: Int, value: StarlinkSnapshot) {
        if (epoch.get() == myEpoch) _snapshot.value = value
    }

    private suspend fun pollLoop(myEpoch: Int) {
        var nextTick = SystemClock.elapsedRealtime()
        while (currentCoroutineContext().isActive && epoch.get() == myEpoch) {
            val h = host
            if (h == null) {
                publish(myEpoch, StarlinkSnapshot(status = "Set QNX host IP to start polling"))
            } else {
                pollOnce(h, myEpoch)
            }
            nextTick += POLL_PERIOD_MS
            val sleep = nextTick - SystemClock.elapsedRealtime()
            if (sleep > 0) delay(sleep) else nextTick = SystemClock.elapsedRealtime()
        }
    }

    private fun pollOnce(h: String, myEpoch: Int) {
        if (epoch.get() != myEpoch) return
        val started = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://$h:$STARLINK_HTTP_PORT/starlink").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                useCaches = false
                setRequestProperty("Accept", "application/json")
            }
            pollConnection = conn
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                markUnreachable(myEpoch, "HTTP $code from bridge", bridgeUp = true)
                return
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val rtt = SystemClock.elapsedRealtime() - started
            publish(myEpoch, parse(body, rtt))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            markUnreachable(myEpoch, e.javaClass.simpleName + ": " + (e.message ?: "no route to bridge"), bridgeUp = false)
        } finally {
            if (pollConnection === conn) pollConnection = null
            conn?.disconnect()
        }
    }

    private fun markUnreachable(myEpoch: Int, reason: String, bridgeUp: Boolean) {
        // Drop every number: stale telemetry must never look live.
        publish(
            myEpoch,
            StarlinkSnapshot(
                connected = false,
                status = StarlinkSnapshot.STATUS_AWAITING,
                bridgeReachable = bridgeUp,
                lastError = reason,
            ),
        )
    }

    /** Test hook: epoch captured before a stop/clear, used to simulate a late poll write. */
    internal fun epochForTest(): Int = epoch.get()

    /** Test hook: attempt to publish as a poll started in [myEpoch]. */
    internal fun publishIfCurrentForTest(myEpoch: Int, value: StarlinkSnapshot) = publish(myEpoch, value)

    /** Test hook: seed dish numbers without polling. */
    internal fun replaceSnapshotForTest(value: StarlinkSnapshot) {
        _snapshot.value = value
    }

    companion object {
        const val STARLINK_HTTP_PORT = 9202
        private const val POLL_PERIOD_MS = 500L // 2 Hz
        private const val TIMEOUT_MS = 450

        /** Parses the /dev/starlink JSON contract. Missing keys stay null. */
        fun parse(body: String, httpRoundTripMs: Long?): StarlinkSnapshot {
            val o = JSONObject(body)
            val connected = o.optBoolean("connected", false)
            fun f(key: String): Float? =
                if (o.has(key) && !o.isNull(key)) o.optDouble(key).takeIf { !it.isNaN() }?.toFloat() else null
            fun l(key: String): Long? =
                if (o.has(key) && !o.isNull(key)) o.optLong(key) else null
            fun s(key: String): String? =
                if (o.has(key) && !o.isNull(key)) o.optString(key) else null
            fun b(key: String): Boolean? =
                if (o.has(key) && !o.isNull(key)) o.optBoolean(key) else null

            val wedges = o.optJSONArray("wedge_fraction_obstructed")?.let { arr ->
                if (arr.length() == 12) List(12) { i -> arr.optDouble(i, 0.0).toFloat().coerceIn(0f, 1f) } else null
            }
            return StarlinkSnapshot(
                connected = connected,
                status = s("status") ?: if (connected) "live" else StarlinkSnapshot.STATUS_AWAITING,
                bridgeReachable = true,
                timestampNs = l("timestamp_ns"),
                pollLatencyUs = l("poll_latency_us"),
                deviceId = s("device_id"),
                softwareVersion = s("software_version"),
                uptimeS = l("uptime_s"),
                popPingLatencyMs = f("pop_ping_latency_ms"),
                popPingDropRate = f("pop_ping_drop_rate"),
                downlinkMbps = f("downlink_mbps"),
                uplinkMbps = f("uplink_mbps"),
                currentlyObstructed = b("currently_obstructed"),
                fractionObstructed = f("fraction_obstructed"),
                validS = f("valid_s"),
                boresightAzimuthDeg = f("boresight_azimuth_deg"),
                boresightElevationDeg = f("boresight_elevation_deg"),
                wedgeFractionObstructed = wedges,
                isSnrAboveNoiseFloor = b("is_snr_above_noise_floor"),
                httpRoundTripMs = httpRoundTripMs,
                receivedAtElapsedMs = SystemClock.elapsedRealtime(),
            )
        }
    }
}
