package com.starpulse.qnx.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.starpulse.qnx.network.StarlinkSnapshot
import com.starpulse.qnx.sensors.VehicleSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * CS153 spec: Outcome-First Black Box + Hybrid Inference Router + Structured Tool Calling.
 *
 * 1. Watches live /dev/starlink snapshots and fires on a real transition into outage/degradation.
 * 2. Runs an explicit tool pipeline: log_outage_incident -> classify_obstruction_wedge ->
 *    generate_driver_brief, producing a structured [OutageIncident].
 * 3. Routes the brief: dead zone / no key -> on-device Gemini Nano ($0.00), online + key -> cloud API.
 * 4. Instruments routing ([UsageMetrics]) and appends every incident to
 *    `filesDir/starpulse_incidents.jsonl` so nothing is lost in a dead zone.
 */
class HybridOutageEngine(
    context: Context,
    private val scope: CoroutineScope,
    private val vehicle: StateFlow<VehicleSnapshot>,
    private val cloudApiKey: () -> String,
) {
    private val appContext = context.applicationContext
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val incidentsFile = File(appContext.filesDir, INCIDENTS_FILE)
    private val metricsFile = File(appContext.filesDir, METRICS_FILE)

    val nano = GeminiNanoClient(scope)
    private val cloud = CloudApiClient()

    private val _incidents = MutableStateFlow<List<OutageIncident>>(emptyList())
    /** Newest first. */
    val incidents: StateFlow<List<OutageIncident>> = _incidents.asStateFlow()

    private val _metrics = MutableStateFlow(UsageMetrics())
    val metrics: StateFlow<UsageMetrics> = _metrics.asStateFlow()

    private val _online = MutableStateFlow(false)
    /** Validated internet on the phone's default network (ConnectivityManager). */
    val online: StateFlow<Boolean> = _online.asStateFlow()

    private val _outageActive = MutableStateFlow(false)
    val outageActive: StateFlow<Boolean> = _outageActive.asStateFlow()

    private val _lastRouteLog = MutableStateFlow("No incidents routed yet")
    val lastRouteLog: StateFlow<String> = _lastRouteLog.asStateFlow()

    private val pipelineMutex = Mutex()
    private var watchJob: Job? = null
    private var everConnected = false
    private var healthyStreak = 0
    private var lastFireElapsedMs = 0L

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            _online.value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        override fun onLost(network: Network) {
            _online.value = hasValidatedInternet()
        }
    }

    init {
        _online.value = hasValidatedInternet()
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
        scope.launch(Dispatchers.IO) {
            loadPersisted()
            nano.refreshStatus()
        }
    }

    // ------------------------------------------------------------------ trigger

    fun watch(starlink: StateFlow<StarlinkSnapshot>) {
        if (watchJob?.isActive == true) return
        resetLinkState()
        watchJob = scope.launch { starlink.collect { evaluate(it) } }
    }

    fun stopWatching() {
        watchJob?.cancel()
        watchJob = null
        resetLinkState()
    }

    /** Forget link history (stream stopped / host changed) so that is not mistaken for an outage. */
    fun resetLinkState() {
        everConnected = false
        healthyStreak = 0
        _outageActive.value = false
    }

    /**
     * Clears the in-memory live incident list shown on screen.
     * Does not delete [incidentsFile] or any saved session / report.
     */
    fun clearLiveIncidents() {
        _incidents.value = emptyList()
        _lastRouteLog.value = "No incidents routed yet"
        resetLinkState()
    }

    /** Test hook: seed the running all-drive totals without the live pipeline. */
    internal fun replaceTotalsForTest(
        incidents: List<OutageIncident>,
        metrics: UsageMetrics = _metrics.value,
        routeLog: String = _lastRouteLog.value,
    ) {
        _incidents.value = incidents
        _metrics.value = metrics
        _lastRouteLog.value = routeLog
    }

    private fun evaluate(s: StarlinkSnapshot) {
        val reasons = degradationReasons(s)
        if (s.connected) everConnected = true
        if (reasons.isEmpty()) {
            if (++healthyStreak >= CLEAR_STREAK) _outageActive.value = false
            return
        }
        healthyStreak = 0
        val now = SystemClock.elapsedRealtime()
        if (!_outageActive.value && now - lastFireElapsedMs >= COOLDOWN_MS) {
            _outageActive.value = true
            lastFireElapsedMs = now
            val vehicleAtTrigger = vehicle.value
            scope.launch(Dispatchers.Default) { runPipeline(reasons, s, vehicleAtTrigger) }
        }
    }

    private fun degradationReasons(s: StarlinkSnapshot): List<String> {
        val reasons = mutableListOf<String>()
        if (!s.connected) {
            if (everConnected) reasons += "starlink_link_lost (connected -> false)"
            return reasons
        }
        if (s.currentlyObstructed == true) reasons += "currently_obstructed"
        s.popPingDropRate?.let { if (it >= DROP_THRESHOLD) reasons += "pop_ping_drop_rate ${pct(it)} >= 25%" }
        s.popPingLatencyMs?.let { if (it >= LATENCY_THRESHOLD_MS) reasons += "pop_ping_latency ${it.roundToInt()} ms >= 150 ms" }
        return reasons
    }

    // ------------------------------------------------------------------ tool pipeline

    private suspend fun runPipeline(reasons: List<String>, s: StarlinkSnapshot, v: VehicleSnapshot) =
        pipelineMutex.withLock {
            val tools = mutableListOf<ToolCallRecord>()

            // Tool 1: log_outage_incident
            val logArgs = JSONObject().apply {
                put("trigger_reasons", JSONArray(reasons))
                put("starlink", JSONObject().apply {
                    put("connected", s.connected)
                    put("status", s.status)
                    put("pop_ping_drop_rate", s.popPingDropRate?.toDouble() ?: JSONObject.NULL)
                    put("pop_ping_latency_ms", s.popPingLatencyMs?.toDouble() ?: JSONObject.NULL)
                    put("fraction_obstructed", s.fractionObstructed?.toDouble() ?: JSONObject.NULL)
                    put("timestamp_ns", s.timestampNs ?: JSONObject.NULL)
                })
                put("vehicle", JSONObject().apply {
                    put("gps_fix", v.hasFix)
                    put("lat", v.latitude ?: JSONObject.NULL)
                    put("lon", v.longitude ?: JSONObject.NULL)
                    put("accuracy_m", v.accuracyM?.toDouble() ?: JSONObject.NULL)
                    put("speed_mph", v.speedMph?.toDouble() ?: JSONObject.NULL)
                })
            }
            val logged = timedTool("log_outage_incident", logArgs, tools) { logOutageIncident(it) }

            // Tool 2: classify_obstruction_wedge
            val wedgeArgs = JSONObject().apply {
                put("wedge_fraction_obstructed", s.wedgeFractionObstructed?.let { w ->
                    JSONArray().apply { w.forEach { put(it.toDouble()) } }
                } ?: JSONObject.NULL)
                put("boresight_azimuth_deg", s.boresightAzimuthDeg?.toDouble() ?: JSONObject.NULL)
            }
            val wedge = timedTool("classify_obstruction_wedge", wedgeArgs, tools) { classifyObstructionWedge(it) }

            // Tool 3: generate_driver_brief (routed through the Hybrid Inference Router)
            val briefArgs = JSONObject().apply {
                put("incident", logged)
                put("wedge", wedge)
            }
            val online = hasValidatedInternet()
            _online.value = online
            val deadZone = !online
            var routed: RoutedBrief? = null
            timedTool("generate_driver_brief", briefArgs, tools) { args ->
                val r = routeBrief(args, online)
                routed = r
                JSONObject().apply {
                    put("route", r.route.name)
                    put("engine", r.engine)
                    put("latency_ms", r.latencyMs)
                    put("estimated_cost_usd", r.costUsd)
                    put("brief", r.text)
                }
            }
            val r = routed ?: return@withLock

            val incident = OutageIncident(
                id = logged.optString("incident_id"),
                timestampUtcMs = logged.optLong("timestamp_utc_ms"),
                triggerReasons = reasons,
                latitude = v.latitude,
                longitude = v.longitude,
                gpsAccuracyM = v.accuracyM,
                speedMph = v.speedMph,
                dominantWedgeIndex = if (wedge.isNull("dominant_index")) null else wedge.optInt("dominant_index"),
                dominantWedgeLabel = if (wedge.isNull("label")) null else wedge.optString("label"),
                dominantWedgeFraction = if (wedge.isNull("fraction")) null else wedge.optDouble("fraction").toFloat(),
                dropPercent = s.popPingDropRate?.let { it * 100f },
                latencyMs = s.popPingLatencyMs,
                starlinkConnected = s.connected,
                deadZone = deadZone,
                route = r.route,
                engine = r.engine,
                routeReason = r.reason,
                inferenceLatencyMs = r.latencyMs,
                estimatedCostUsd = r.costUsd,
                driverBrief = r.text,
                toolCalls = tools.toList(),
            )

            _metrics.update { m ->
                var n = m.copy(
                    deadZoneTriggers = m.deadZoneTriggers + if (deadZone) 1 else 0,
                    onlineTriggers = m.onlineTriggers + if (deadZone) 0 else 1,
                    totalEstimatedCostUsd = m.totalEstimatedCostUsd + r.costUsd,
                    cloudFallbacks = m.cloudFallbacks + if (r.cloudFallback) 1 else 0,
                )
                n = if (r.route == InferenceRoute.CLOUD_API) {
                    n.copy(cloudApiCalls = n.cloudApiCalls + 1, totalCloudLatencyMs = n.totalCloudLatencyMs + r.latencyMs)
                } else {
                    val model = r.engine == ENGINE_NANO
                    n.copy(
                        onDeviceNanoCalls = n.onDeviceNanoCalls + 1,
                        nanoModelCalls = n.nanoModelCalls + if (model) 1 else 0,
                        totalNanoLatencyMs = n.totalNanoLatencyMs + if (model) r.latencyMs else 0L,
                    )
                }
                n
            }
            _incidents.update { (listOf(incident) + it).take(MAX_IN_MEMORY) }
            _lastRouteLog.value = "${r.route.name} via ${r.engine}: ${r.reason}"
            persist(incident)
        }

    private inline fun timedTool(
        name: String,
        args: JSONObject,
        sink: MutableList<ToolCallRecord>,
        block: (JSONObject) -> JSONObject,
    ): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val result = try {
            block(args)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            JSONObject().put("error", "${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
        sink += ToolCallRecord(name, args, result, SystemClock.elapsedRealtime() - t0)
        return result
    }

    /** Tool: log_outage_incident. Stamps an id + UTC time and normalises the live readings. */
    private fun logOutageIncident(args: JSONObject): JSONObject {
        val sl = args.getJSONObject("starlink")
        val ve = args.getJSONObject("vehicle")
        return JSONObject().apply {
            put("incident_id", UUID.randomUUID().toString().take(8))
            put("timestamp_utc_ms", System.currentTimeMillis())
            put("trigger_reasons", args.getJSONArray("trigger_reasons"))
            put("starlink_connected", sl.optBoolean("connected"))
            put("drop_percent", if (sl.isNull("pop_ping_drop_rate")) JSONObject.NULL else sl.getDouble("pop_ping_drop_rate") * 100.0)
            put("latency_ms", sl.opt("pop_ping_latency_ms") ?: JSONObject.NULL)
            put("fraction_obstructed", sl.opt("fraction_obstructed") ?: JSONObject.NULL)
            put("gps_fix", ve.optBoolean("gps_fix"))
            put("lat", ve.opt("lat") ?: JSONObject.NULL)
            put("lon", ve.opt("lon") ?: JSONObject.NULL)
            put("speed_mph", ve.opt("speed_mph") ?: JSONObject.NULL)
        }
    }

    /** Tool: classify_obstruction_wedge. Picks the most obstructed of the 12 real 30-degree wedges. */
    private fun classifyObstructionWedge(args: JSONObject): JSONObject {
        val arr = args.optJSONArray("wedge_fraction_obstructed")
        if (arr == null || arr.length() != 12) {
            return JSONObject().apply {
                put("dominant_index", JSONObject.NULL)
                put("label", JSONObject.NULL)
                put("fraction", JSONObject.NULL)
                put("note", "dish did not report wedge data")
            }
        }
        var best = 0
        for (i in 1 until 12) if (arr.getDouble(i) > arr.getDouble(best)) best = i
        val obstructed = JSONArray()
        for (i in 0 until 12) if (arr.getDouble(i) >= 0.05) obstructed.put(wedgeLabel(i))
        return JSONObject().apply {
            if (arr.getDouble(best) <= 0.0) {
                put("dominant_index", JSONObject.NULL)
                put("label", JSONObject.NULL)
                put("fraction", 0.0)
                put("note", "no wedge currently obstructed")
            } else {
                put("dominant_index", best)
                put("label", wedgeLabel(best))
                put("fraction", arr.getDouble(best))
            }
            put("obstructed_wedges", obstructed)
        }
    }

    // ------------------------------------------------------------------ hybrid inference router

    private class RoutedBrief(
        val route: InferenceRoute,
        val engine: String,
        val reason: String,
        val text: String,
        val latencyMs: Long,
        val costUsd: Double,
        val cloudFallback: Boolean,
    )

    private suspend fun routeBrief(args: JSONObject, online: Boolean): RoutedBrief {
        val key = cloudApiKey().trim()
        if (online && key.isNotEmpty()) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val res = withContext(Dispatchers.IO) {
                    cloud.generate(key, CLOUD_SYSTEM_PROMPT, cloudUserPrompt(args))
                }
                return RoutedBrief(
                    InferenceRoute.CLOUD_API, res.engine,
                    "Online (validated ${transportName()}) + API key configured",
                    res.text, SystemClock.elapsedRealtime() - t0, res.estimatedCostUsd, false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                return onDevice(args, "Cloud call failed (${t.javaClass.simpleName}: ${t.message?.take(80) ?: ""}); fell back on-device", true)
            }
        }
        val reason = when {
            !online -> "Dead zone: no validated internet on the phone"
            else -> "Online, but no cloud API key configured in Settings"
        }
        return onDevice(args, reason, false)
    }

    private suspend fun onDevice(args: JSONObject, reason: String, cloudFallback: Boolean): RoutedBrief {
        val t0 = SystemClock.elapsedRealtime()
        val text = nano.generate(nanoPrompt(args))
        val latency = SystemClock.elapsedRealtime() - t0
        return if (text != null) {
            RoutedBrief(InferenceRoute.ON_DEVICE_NANO, ENGINE_NANO, reason, text, latency, 0.0, cloudFallback)
        } else {
            val t1 = SystemClock.elapsedRealtime()
            val brief = deterministicBrief(args)
            RoutedBrief(
                InferenceRoute.ON_DEVICE_NANO, ENGINE_FALLBACK,
                "$reason; ${nano.detail.value}", brief, SystemClock.elapsedRealtime() - t1, 0.0, cloudFallback,
            )
        }
    }

    private fun nanoPrompt(args: JSONObject): String =
        "You are a vehicle connectivity black box. Write a plain-English brief of at most 2 short " +
            "sentences for the driver about this Starlink outage. Use only the numbers in the JSON; " +
            "if a value is null, do not mention it. No markdown.\nINCIDENT_JSON: $args"

    private fun cloudUserPrompt(args: JSONObject): String {
        val recent = JSONArray()
        _incidents.value.take(5).forEach { inc ->
            recent.put(JSONObject().apply {
                put("t_utc_ms", inc.timestampUtcMs)
                put("reasons", JSONArray(inc.triggerReasons))
                put("wedge", inc.dominantWedgeLabel ?: JSONObject.NULL)
                put("drop_percent", inc.dropPercent?.toDouble() ?: JSONObject.NULL)
                put("latency_ms", inc.latencyMs?.toDouble() ?: JSONObject.NULL)
                put("lat", inc.latitude ?: JSONObject.NULL)
                put("lon", inc.longitude ?: JSONObject.NULL)
            })
        }
        return JSONObject().apply {
            put("current_incident", args)
            put("recent_incidents", recent)
        }.toString()
    }

    /** Structured template used only when Gemini Nano is not provisioned. Uses only real fields. */
    private fun deterministicBrief(args: JSONObject): String {
        val inc = args.optJSONObject("incident") ?: JSONObject()
        val wedge = args.optJSONObject("wedge") ?: JSONObject()
        val reasons = inc.optJSONArray("trigger_reasons")
        val lost = (0 until (reasons?.length() ?: 0)).any { reasons!!.optString(it).startsWith("starlink_link_lost") }
        val parts = mutableListOf<String>()
        parts += if (lost) "Starlink link dropped" else "Starlink link degraded"
        if (!inc.isNull("speed_mph") && inc.has("speed_mph")) {
            parts[0] += String.format(Locale.US, " at %.0f mph", inc.getDouble("speed_mph"))
        }
        if (!inc.isNull("lat") && inc.has("lat") && !inc.isNull("lon")) {
            parts[0] += String.format(Locale.US, " near %.5f, %.5f", inc.getDouble("lat"), inc.getDouble("lon"))
        }
        parts[0] += "."
        if (wedge.has("label") && !wedge.isNull("label")) {
            parts += String.format(
                Locale.US, "Sky blocked most toward %s (%.0f%% of that wedge).",
                wedge.getString("label"), wedge.optDouble("fraction") * 100.0,
            )
        }
        val metrics = mutableListOf<String>()
        if (inc.has("drop_percent") && !inc.isNull("drop_percent")) {
            metrics += String.format(Locale.US, "%.0f%% ping drop", inc.getDouble("drop_percent"))
        }
        if (inc.has("latency_ms") && !inc.isNull("latency_ms")) {
            metrics += String.format(Locale.US, "%.0f ms latency", inc.getDouble("latency_ms"))
        }
        if (metrics.isNotEmpty()) parts += metrics.joinToString(", ").replaceFirstChar { it.uppercase() } + "."
        parts += "Logged to the black box; expect video/voice calls to stutter until the sky clears."
        return parts.joinToString(" ")
    }

    // ------------------------------------------------------------------ connectivity

    fun hasValidatedInternet(): Boolean {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun transportName(): String {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "network"
        }
    }

    // ------------------------------------------------------------------ persistence

    private suspend fun persist(incident: OutageIncident) = withContext(Dispatchers.IO) {
        runCatching { incidentsFile.appendText(incident.toJson().toString() + "\n") }
        runCatching { metricsFile.writeText(_metrics.value.toJson().toString()) }
    }

    private fun loadPersisted() {
        runCatching {
            if (incidentsFile.exists()) {
                val loaded = incidentsFile.readLines()
                    .takeLast(MAX_IN_MEMORY)
                    .mapNotNull { line -> runCatching { OutageIncident.fromJson(JSONObject(line)) }.getOrNull() }
                    .reversed()
                _incidents.update { current -> (current + loaded).distinctBy { it.id }.take(MAX_IN_MEMORY) }
            }
        }
        runCatching {
            if (metricsFile.exists()) {
                val saved = UsageMetrics.fromJson(JSONObject(metricsFile.readText()))
                _metrics.update { live ->
                    if (live == UsageMetrics()) saved else live
                }
            }
        }
    }

    fun incidentsFilePath(): String = incidentsFile.absolutePath

    fun close() {
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        nano.close()
    }

    companion object {
        const val INCIDENTS_FILE = "starpulse_incidents.jsonl"
        const val METRICS_FILE = "starpulse_usage_metrics.json"
        const val ENGINE_NANO = "gemini-nano"
        const val ENGINE_FALLBACK = "deterministic-fallback"
        const val DROP_THRESHOLD = 0.25f
        const val LATENCY_THRESHOLD_MS = 150.0f
        private const val CLEAR_STREAK = 6 // 3 s of healthy 2 Hz samples re-arms the trigger
        private const val COOLDOWN_MS = 5_000L
        private const val MAX_IN_MEMORY = 50

        private const val CLOUD_SYSTEM_PROMPT =
            "You are StarPulse, an in-vehicle Starlink outage black box. Given the current incident " +
                "and recent incidents as JSON, write at most 3 plain-English sentences for the driver: " +
                "what happened, the likely cause (sky obstruction direction, drops, latency) and any " +
                "pattern across recent events. Use only numbers present in the JSON; ignore nulls. No markdown."

        private val COMPASS16 = arrayOf(
            "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
            "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW",
        )

        /**
         * Label for Starlink wedge [index] (0..11). Assumes wedge 0 spans 0-30 deg clockwise from
         * true north, matching the radar drawing. Example: index 1 -> "NE (30°-60°)".
         */
        fun wedgeLabel(index: Int): String {
            val start = index * 30
            val center = start + 15
            val dir = COMPASS16[((center / 22.5) + 0.5).toInt() % 16]
            return "$dir ($start°-${start + 30}°)"
        }

        private fun pct(f: Float) = "${(f * 100).roundToInt()}%"
    }
}
