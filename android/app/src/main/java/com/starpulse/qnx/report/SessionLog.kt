package com.starpulse.qnx.report

import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.route.RoutePoint
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/** Summary of one recording session saved on the phone. */
data class SessionInfo(
    val id: String,
    val startMs: Long,
    /** Null only for the session that is recording right now. */
    val stopMs: Long?,
    /** True when the app died before Stop and the stop time was set to the last saved record. */
    val recovered: Boolean = false,
)

/** Everything one saved session holds: real phone samples, GPS breadcrumbs and incidents. */
data class PersistedSession(
    val info: SessionInfo,
    val samples: List<SessionSample>,
    val points: List<RoutePoint>,
    val incidents: List<OutageIncident>,
)

/**
 * Append-only JSONL log of each recording session in app-private storage
 * (`filesDir/sessions/session_<startMs>.jsonl`), so a drive survives losing the
 * network, the bridge, or the app process. Records are buffered and flushed to
 * disk about every [flushIntervalMs] (30 s by default), on [end], and on [flush]
 * (when the app leaves the screen). Each incident is written and fsynced as it
 * arrives so a mid-drive crash still keeps the incident log.
 *
 * Line types: `start`, `s` (sample), `p` (GPS point), `i` (incident), `stop`.
 * Only real recorded values are written; nothing is synthesized on restore.
 */
class SessionLog(
    private val dir: File,
    private val keep: Int = KEEP_SESSIONS,
    private val flushIntervalMs: Long = FLUSH_INTERVAL_MS,
) {
    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var stream: FileOutputStream? = null
    private var currentId: String? = null
    private var lastFlushMs = 0L
    private var dirty = false

    val activeId: String? get() = synchronized(lock) { currentId }

    /** Opens a new session file and returns its id. Ends any session still open. */
    fun begin(startMs: Long): String = synchronized(lock) {
        if (currentId != null) endLocked(startMs)
        dir.mkdirs()
        val id = "session_$startMs"
        val f = File(dir, "$id.jsonl")
        val out = FileOutputStream(f, true)
        stream = out
        writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 16 * 1024)
        currentId = id
        writeLocked(JSONObject().put("t", "start").put("start_ms", startMs))
        flushLocked(startMs)
        pruneLocked()
        id
    }

    fun appendSample(s: SessionSample) = append(sampleJson(s), s.timestampMs)

    fun appendPoint(p: RoutePoint) = append(pointJson(p), p.timestampMs)

    /** Writes one incident and fsyncs immediately (incidents are rare; they must survive a crash). */
    fun appendIncident(i: OutageIncident) = synchronized(lock) {
        if (currentId == null) return@synchronized
        writeLocked(JSONObject().put("t", "i").put("v", i.toJson()))
        flushLocked(i.timestampUtcMs)
    }

    /** Buffers one record; [flushIfDue] (checked every ~2 s while recording) writes it to disk about every 30 s. */
    @Suppress("UNUSED_PARAMETER")
    private fun append(o: JSONObject, nowMs: Long) = synchronized(lock) {
        if (currentId == null) return@synchronized
        writeLocked(o)
    }

    /** Flushes buffered records if [flushIntervalMs] has passed. Cheap to call often. */
    fun flushIfDue(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        if (dirty && nowMs - lastFlushMs >= flushIntervalMs) flushLocked(nowMs)
    }

    /** Forces buffered records to disk (e.g. when the app goes to the background). */
    fun flush() = synchronized(lock) { if (dirty) flushLocked(System.currentTimeMillis()) }

    /** Writes the stop record and closes the file. */
    fun end(stopMs: Long) = synchronized(lock) { endLocked(stopMs) }

    private fun endLocked(stopMs: Long) {
        if (currentId == null) return
        writeLocked(JSONObject().put("t", "stop").put("stop_ms", stopMs))
        flushLocked(stopMs)
        runCatching { writer?.close() }
        writer = null
        stream = null
        currentId = null
    }

    private fun writeLocked(o: JSONObject) {
        val w = writer ?: return
        try {
            w.write(o.toString())
            w.write("\n")
            dirty = true
        } catch (_: Exception) {
            // Disk full or file gone: keep recording in memory; the report falls back to it.
        }
    }

    private fun flushLocked(nowMs: Long) {
        try {
            writer?.flush()
            stream?.fd?.sync()
        } catch (_: Exception) {
        }
        dirty = false
        lastFlushMs = nowMs
    }

    private fun files(): List<File> =
        (dir.listFiles { f -> f.name.startsWith("session_") && f.name.endsWith(".jsonl") } ?: emptyArray())
            .sortedByDescending { startOf(it) }

    private fun pruneLocked() {
        files().drop(keep).forEach { f -> if (f.nameWithoutExtension != currentId) f.delete() }
    }

    /**
     * For every saved session with no stop record (the app was killed or the phone
     * restarted mid-drive), appends a stop at the last saved record's time so the
     * report can be generated. Returns the sessions it closed.
     */
    fun recoverUnfinished(): List<SessionInfo> = synchronized(lock) {
        val out = ArrayList<SessionInfo>()
        for (f in files()) {
            if (f.nameWithoutExtension == currentId) continue
            val scan = scan(f) ?: continue
            if (scan.stopMs != null) continue
            val stop = scan.lastMs
            runCatching { appendRecoveredStop(f, stop) }
            out += SessionInfo(f.nameWithoutExtension, scan.startMs, stop, recovered = true)
        }
        out
    }

    /** Saved sessions, newest first. The recording one (if any) has stopMs == null. */
    fun list(): List<SessionInfo> = synchronized(lock) {
        files().mapNotNull { f ->
            val s = scan(f) ?: return@mapNotNull null
            SessionInfo(f.nameWithoutExtension, s.startMs, s.stopMs, s.recovered)
        }
    }

    /** Full contents of one session; null if it is missing or unreadable. */
    fun load(id: String): PersistedSession? = synchronized(lock) {
        if (id == currentId) flushLocked(System.currentTimeMillis())
        val f = File(dir, "$id.jsonl")
        if (!f.exists()) return@synchronized null
        var start: Long? = null
        var stop: Long? = null
        var recovered = false
        var last = 0L
        val samples = ArrayList<SessionSample>()
        val points = ArrayList<RoutePoint>()
        val incidents = ArrayList<OutageIncident>()
        f.useLines { lines ->
            for (line in lines) {
                val o = runCatching { JSONObject(line) }.getOrNull() ?: continue // torn last line
                when (o.optString("t")) {
                    "start" -> start = o.getLong("start_ms")
                    "stop" -> { stop = o.getLong("stop_ms"); recovered = o.optBoolean("recovered") }
                    "s" -> runCatching { sampleFrom(o) }.getOrNull()?.let { samples += it; last = maxOf(last, it.timestampMs) }
                    "p" -> runCatching { pointFrom(o) }.getOrNull()?.let { points += it; last = maxOf(last, it.timestampMs) }
                    "i" -> runCatching { OutageIncident.fromJson(o.getJSONObject("v")) }.getOrNull()?.let {
                        incidents += it; last = maxOf(last, it.timestampUtcMs)
                    }
                }
            }
        }
        val s = start ?: return@synchronized null
        val stopOrRecovered = stop ?: if (id == currentId) null else maxOf(s, last)
        PersistedSession(
            SessionInfo(id, s, stopOrRecovered, recovered || (stop == null && id != currentId)),
            samples, points, incidents,
        )
    }

    /**
     * Writes a recovered stop record on its own line. If a crash left a truncated last line
     * with no trailing newline, start a new line first so the stop marker stays parseable.
     */
    private fun appendRecoveredStop(f: File, stopMs: Long) {
        val rec = JSONObject().put("t", "stop").put("stop_ms", stopMs).put("recovered", true).toString() + "\n"
        java.io.RandomAccessFile(f, "rw").use { raf ->
            if (raf.length() > 0L) {
                raf.seek(raf.length() - 1)
                if (raf.readByte() != '\n'.code.toByte()) raf.writeByte('\n'.code)
            }
            raf.seek(raf.length())
            raf.write(rec.toByteArray(Charsets.UTF_8))
        }
    }

    private data class Scan(val startMs: Long, val stopMs: Long?, val lastMs: Long, val recovered: Boolean)

    private fun scan(f: File): Scan? {
        var start: Long? = null
        var stop: Long? = null
        var recovered = false
        var last = 0L
        runCatching {
            f.useLines { lines ->
                for (line in lines) {
                    val o = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when (o.optString("t")) {
                        "start" -> start = o.optLong("start_ms")
                        "stop" -> { stop = o.optLong("stop_ms"); recovered = o.optBoolean("recovered") }
                        "s", "p" -> last = maxOf(last, o.optLong("ts"))
                        "i" -> last = maxOf(last, o.optJSONObject("v")?.optLong("timestamp_utc_ms") ?: 0L)
                    }
                }
            }
        }
        val s = start ?: return null
        return Scan(s, stop, maxOf(s, last), recovered)
    }

    private fun startOf(f: File): Long = f.nameWithoutExtension.removePrefix("session_").toLongOrNull() ?: 0L

    companion object {
        const val KEEP_SESSIONS = 5
        const val FLUSH_INTERVAL_MS = 30_000L

        private fun JSONObject.putOpt2(k: String, v: Any?): JSONObject = put(k, v ?: JSONObject.NULL)
        private fun JSONObject.optDoubleOrNull(k: String): Double? = if (isNull(k) || !has(k)) null else getDouble(k)
        private fun JSONObject.optLongOrNull(k: String): Long? = if (isNull(k) || !has(k)) null else getLong(k)
        private fun JSONObject.optBoolOrNull(k: String): Boolean? = if (isNull(k) || !has(k)) null else getBoolean(k)

        fun sampleJson(s: SessionSample): JSONObject = JSONObject()
            .put("t", "s")
            .put("ts", s.timestampMs)
            .putOpt2("c", s.connected)
            .putOpt2("ping", s.pingMs?.toDouble())
            .putOpt2("drop", s.dropRate?.toDouble())
            .putOpt2("obs", s.fractionObstructed?.toDouble())
            .putOpt2("cobs", s.currentlyObstructed)
            .putOpt2("poll_us", s.pollLatencyUs)
            .putOpt2("rtt", s.bridgeRttMs)
            .putOpt2("mph", s.speedMph?.toDouble())
            .putOpt2("lat", s.latitude)
            .putOpt2("lon", s.longitude)
            .put("fix", s.hasFix)

        fun sampleFrom(o: JSONObject) = SessionSample(
            timestampMs = o.getLong("ts"),
            connected = o.optBoolOrNull("c"),
            pingMs = o.optDoubleOrNull("ping")?.toFloat(),
            dropRate = o.optDoubleOrNull("drop")?.toFloat(),
            fractionObstructed = o.optDoubleOrNull("obs")?.toFloat(),
            currentlyObstructed = o.optBoolOrNull("cobs"),
            pollLatencyUs = o.optLongOrNull("poll_us"),
            bridgeRttMs = o.optLongOrNull("rtt"),
            speedMph = o.optDoubleOrNull("mph")?.toFloat(),
            latitude = o.optDoubleOrNull("lat"),
            longitude = o.optDoubleOrNull("lon"),
            hasFix = o.optBoolean("fix"),
        )

        fun pointJson(p: RoutePoint): JSONObject = JSONObject()
            .put("t", "p")
            .put("ts", p.timestampMs)
            .put("lat", p.lat)
            .put("lon", p.lon)
            .putOpt2("mph", p.speedMph?.toDouble())
            .put("obs", p.obstructed)

        fun pointFrom(o: JSONObject) = RoutePoint(
            lat = o.getDouble("lat"),
            lon = o.getDouble("lon"),
            speedMph = o.optDoubleOrNull("mph")?.toFloat(),
            obstructed = o.optBoolean("obs"),
            timestampMs = o.getLong("ts"),
        )
    }
}
