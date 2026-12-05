package com.starpulse.qnx.report

import com.starpulse.qnx.network.QnxStarlinkClient
import java.net.HttpURLConnection
import java.net.URL

/** Fetches real outage_monitor logs from the QNX bridge (or the laptop relay in front of it). */
object QnxCaptureClient {

    /**
     * Never throws. Probes `/health` first with a short timeout ([probeTimeoutMs]); if the
     * bridge does not answer (airplane mode, laptop closed, relay down) it returns at once
     * with the errors filled in so the report falls back to the phone's own log.
     */
    fun fetch(
        host: String,
        port: Int = QnxStarlinkClient.STARLINK_HTTP_PORT,
        probeTimeoutMs: Int = PROBE_TIMEOUT_MS,
    ): RemoteCapture {
        val probe = get("$host:$port/health", timeoutMs = probeTimeoutMs, maxBytes = 4_096)
        if (probe.body == null) {
            val why = "bridge unreachable (" + (probe.error ?: "no answer") + ")"
            return RemoteCapture(captureError = why, eventsError = why, metricsError = why)
        }
        val capture = get("$host:$port/capture", timeoutMs = 15_000, maxBytes = MAX_CAPTURE_BYTES)
        val events = get("$host:$port/events", timeoutMs = 4_000, maxBytes = MAX_EVENTS_BYTES)
        val metrics = get("$host:$port/metrics", timeoutMs = 4_000, maxBytes = MAX_METRICS_BYTES)
        return RemoteCapture(
            captureJsonl = capture.body,
            eventsJson = events.body,
            metricsJson = metrics.body,
            captureError = capture.error,
            eventsError = events.error,
            metricsError = metrics.error,
        )
    }

    private data class Fetch(val body: String?, val error: String?)

    private fun get(hostPortPath: String, timeoutMs: Int, maxBytes: Int): Fetch {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$hostPortPath").openConnection() as HttpURLConnection).apply {
                connectTimeout = minOf(timeoutMs, CONNECT_TIMEOUT_MS)
                readTimeout = timeoutMs
                requestMethod = "GET"
                useCaches = false
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return Fetch(null, "HTTP 404 (no capture or path not served yet)")
            }
            if (code != HttpURLConnection.HTTP_OK) {
                return Fetch(null, "HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { reader ->
                val buf = StringBuilder()
                var n = 0
                while (n < maxBytes) {
                    val chunk = CharArray(minOf(16_384, maxBytes - n))
                    val read = reader.read(chunk)
                    if (read < 0) break
                    buf.append(chunk, 0, read)
                    n += read
                }
                buf.toString()
            }
            if (body.isBlank()) Fetch(null, "empty body") else Fetch(body, null)
        } catch (e: Exception) {
            Fetch(null, e.javaClass.simpleName + ": " + (e.message ?: "unreachable"))
        } finally {
            conn?.disconnect()
        }
    }

    const val PROBE_TIMEOUT_MS = 2_500
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val MAX_CAPTURE_BYTES = 8_000_000
    private const val MAX_EVENTS_BYTES = 1_000_000
    private const val MAX_METRICS_BYTES = 64_000
}
