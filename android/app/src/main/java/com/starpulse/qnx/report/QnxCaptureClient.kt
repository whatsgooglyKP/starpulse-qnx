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
     *
     * The whole fetch is also capped by [budgetMs] so a reachable but slow `/capture`
     * (large log, stalled stream) cannot hang report generation. Leftover complete JSONL
     * lines are still used. Events and metrics are skipped if no time remains.
     */
    fun fetch(
        host: String,
        port: Int = QnxStarlinkClient.STARLINK_HTTP_PORT,
        probeTimeoutMs: Int = PROBE_TIMEOUT_MS,
        budgetMs: Int = FETCH_BUDGET_MS,
    ): RemoteCapture {
        val deadline = System.currentTimeMillis() + budgetMs
        val probeBudget = minOf(probeTimeoutMs, remainingMs(deadline))
        if (probeBudget <= MIN_USEFUL_MS) {
            val why = "bridge unreachable (timed out)"
            return RemoteCapture(captureError = why, eventsError = why, metricsError = why)
        }
        val probe = get("$host:$port/health", timeoutMs = probeBudget, deadlineMs = deadline, maxBytes = 4_096)
        if (probe.body == null) {
            val why = "bridge unreachable (" + (probe.error ?: "no answer") + ")"
            return RemoteCapture(captureError = why, eventsError = why, metricsError = why)
        }
        val capture = get(
            "$host:$port/capture",
            timeoutMs = minOf(CAPTURE_TIMEOUT_MS, remainingMs(deadline)),
            deadlineMs = deadline,
            maxBytes = MAX_CAPTURE_BYTES,
            keepCompleteLines = true,
        )
        val events = if (remainingMs(deadline) > MIN_USEFUL_MS) {
            get("$host:$port/events", timeoutMs = minOf(EVENTS_TIMEOUT_MS, remainingMs(deadline)), deadlineMs = deadline, maxBytes = MAX_EVENTS_BYTES)
        } else {
            Fetch(null, "skipped (time budget)")
        }
        val metrics = if (remainingMs(deadline) > MIN_USEFUL_MS) {
            get("$host:$port/metrics", timeoutMs = minOf(METRICS_TIMEOUT_MS, remainingMs(deadline)), deadlineMs = deadline, maxBytes = MAX_METRICS_BYTES)
        } else {
            Fetch(null, "skipped (time budget)")
        }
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

    private fun remainingMs(deadlineMs: Long): Int =
        (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(0)

    private fun get(
        hostPortPath: String,
        timeoutMs: Int,
        deadlineMs: Long,
        maxBytes: Int,
        keepCompleteLines: Boolean = false,
    ): Fetch {
        val budget = minOf(timeoutMs, remainingMs(deadlineMs))
        if (budget <= MIN_USEFUL_MS) return Fetch(null, "timed out")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$hostPortPath").openConnection() as HttpURLConnection).apply {
                connectTimeout = minOf(budget, CONNECT_TIMEOUT_MS)
                readTimeout = budget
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
            var cutShort = false
            val body = conn.inputStream.bufferedReader().use { reader ->
                val buf = StringBuilder()
                var n = 0
                while (n < maxBytes) {
                    if (remainingMs(deadlineMs) <= 0) {
                        cutShort = true
                        break
                    }
                    val chunk = CharArray(minOf(16_384, maxBytes - n))
                    val read = reader.read(chunk)
                    if (read < 0) break
                    buf.append(chunk, 0, read)
                    n += read
                }
                buf.toString()
            }
            val usable = if (cutShort && keepCompleteLines) {
                val cut = body.substringBeforeLast('\n', missingDelimiterValue = "")
                cut.takeIf { it.isNotBlank() } ?: ""
            } else body
            when {
                usable.isNotBlank() -> Fetch(usable, if (cutShort) "truncated (time budget)" else null)
                cutShort -> Fetch(null, "timed out")
                body.isBlank() -> Fetch(null, "empty body")
                else -> Fetch(null, "timed out")
            }
        } catch (e: Exception) {
            Fetch(null, e.javaClass.simpleName + ": " + (e.message ?: "unreachable"))
        } finally {
            conn?.disconnect()
        }
    }

    const val PROBE_TIMEOUT_MS = 1_200
    const val FETCH_BUDGET_MS = 3_500
    const val CAPTURE_TIMEOUT_MS = 2_500
    const val EVENTS_TIMEOUT_MS = 1_000
    const val METRICS_TIMEOUT_MS = 800
    private const val CONNECT_TIMEOUT_MS = 1_200
    private const val MIN_USEFUL_MS = 80
    private const val MAX_CAPTURE_BYTES = 8_000_000
    private const val MAX_EVENTS_BYTES = 1_000_000
    private const val MAX_METRICS_BYTES = 64_000
}
