package com.starpulse.qnx.ai

import org.json.JSONArray
import org.json.JSONObject

/** Which inference path produced an incident brief. */
enum class InferenceRoute { ON_DEVICE_NANO, CLOUD_API }

/** One structured tool call executed by the black-box pipeline, with its real wall-clock duration. */
data class ToolCallRecord(
    val name: String,
    val arguments: JSONObject,
    val result: JSONObject,
    val durationMs: Long,
)

/** A fully structured outage / degradation incident. All values come from live telemetry. */
data class OutageIncident(
    val id: String,
    val timestampUtcMs: Long,
    val triggerReasons: List<String>,
    val latitude: Double?,
    val longitude: Double?,
    val gpsAccuracyM: Float?,
    val speedMph: Float?,
    val dominantWedgeIndex: Int?,
    val dominantWedgeLabel: String?,
    val dominantWedgeFraction: Float?,
    val dropPercent: Float?,
    val latencyMs: Float?,
    val starlinkConnected: Boolean,
    val deadZone: Boolean,
    val route: InferenceRoute,
    /** "gemini-nano", "deterministic-fallback", "openai:<model>" or "gemini:<model>". */
    val engine: String,
    val routeReason: String,
    val inferenceLatencyMs: Long,
    val estimatedCostUsd: Double,
    val driverBrief: String,
    val toolCalls: List<ToolCallRecord>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestamp_utc_ms", timestampUtcMs)
        put("trigger_reasons", JSONArray(triggerReasons))
        put("lat", latitude ?: JSONObject.NULL)
        put("lon", longitude ?: JSONObject.NULL)
        put("gps_accuracy_m", gpsAccuracyM?.toDouble() ?: JSONObject.NULL)
        put("speed_mph", speedMph?.toDouble() ?: JSONObject.NULL)
        put("dominant_wedge_index", dominantWedgeIndex ?: JSONObject.NULL)
        put("dominant_wedge_label", dominantWedgeLabel ?: JSONObject.NULL)
        put("dominant_wedge_fraction", dominantWedgeFraction?.toDouble() ?: JSONObject.NULL)
        put("drop_percent", dropPercent?.toDouble() ?: JSONObject.NULL)
        put("latency_ms", latencyMs?.toDouble() ?: JSONObject.NULL)
        put("starlink_connected", starlinkConnected)
        put("dead_zone", deadZone)
        put("route", route.name)
        put("engine", engine)
        put("route_reason", routeReason)
        put("inference_latency_ms", inferenceLatencyMs)
        put("estimated_cost_usd", estimatedCostUsd)
        put("driver_brief", driverBrief)
        put("tool_calls", JSONArray().apply {
            toolCalls.forEach {
                put(JSONObject().apply {
                    put("name", it.name)
                    put("arguments", it.arguments)
                    put("result", it.result)
                    put("duration_ms", it.durationMs)
                })
            }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): OutageIncident {
            fun d(k: String): Double? = if (o.isNull(k)) null else o.optDouble(k).takeIf { !it.isNaN() }
            val reasons = o.optJSONArray("trigger_reasons")
            val tools = o.optJSONArray("tool_calls")
            return OutageIncident(
                id = o.optString("id"),
                timestampUtcMs = o.optLong("timestamp_utc_ms"),
                triggerReasons = List(reasons?.length() ?: 0) { reasons!!.optString(it) },
                latitude = d("lat"),
                longitude = d("lon"),
                gpsAccuracyM = d("gps_accuracy_m")?.toFloat(),
                speedMph = d("speed_mph")?.toFloat(),
                dominantWedgeIndex = if (o.isNull("dominant_wedge_index")) null else o.optInt("dominant_wedge_index"),
                dominantWedgeLabel = if (o.isNull("dominant_wedge_label")) null else o.optString("dominant_wedge_label"),
                dominantWedgeFraction = d("dominant_wedge_fraction")?.toFloat(),
                dropPercent = d("drop_percent")?.toFloat(),
                latencyMs = d("latency_ms")?.toFloat(),
                starlinkConnected = o.optBoolean("starlink_connected"),
                deadZone = o.optBoolean("dead_zone"),
                route = runCatching { InferenceRoute.valueOf(o.optString("route")) }
                    .getOrDefault(InferenceRoute.ON_DEVICE_NANO),
                engine = o.optString("engine"),
                routeReason = o.optString("route_reason"),
                inferenceLatencyMs = o.optLong("inference_latency_ms"),
                estimatedCostUsd = o.optDouble("estimated_cost_usd", 0.0),
                driverBrief = o.optString("driver_brief"),
                toolCalls = List(tools?.length() ?: 0) { i ->
                    val t = tools!!.getJSONObject(i)
                    ToolCallRecord(
                        name = t.optString("name"),
                        arguments = t.optJSONObject("arguments") ?: JSONObject(),
                        result = t.optJSONObject("result") ?: JSONObject(),
                        durationMs = t.optLong("duration_ms"),
                    )
                },
            )
        }
    }
}

/** Real feature-usage and routing counters. Persisted so dead-zone sessions are never lost. */
data class UsageMetrics(
    val deadZoneTriggers: Int = 0,
    val onlineTriggers: Int = 0,
    val onDeviceNanoCalls: Int = 0,
    /** Subset of onDeviceNanoCalls where Gemini Nano itself answered (vs the template fallback). */
    val nanoModelCalls: Int = 0,
    val cloudApiCalls: Int = 0,
    val cloudFallbacks: Int = 0,
    val totalNanoLatencyMs: Long = 0,
    val totalCloudLatencyMs: Long = 0,
    val totalEstimatedCostUsd: Double = 0.0,
) {
    /** Average real Gemini Nano inference latency (template fallbacks excluded). */
    val avgNanoLatencyMs: Double
        get() = if (nanoModelCalls == 0) 0.0 else totalNanoLatencyMs.toDouble() / nanoModelCalls
    val avgCloudLatencyMs: Double
        get() = if (cloudApiCalls == 0) 0.0 else totalCloudLatencyMs.toDouble() / cloudApiCalls

    fun toJson(): JSONObject = JSONObject().apply {
        put("deadZoneTriggers", deadZoneTriggers)
        put("onlineTriggers", onlineTriggers)
        put("onDeviceNanoCalls", onDeviceNanoCalls)
        put("nanoModelCalls", nanoModelCalls)
        put("cloudApiCalls", cloudApiCalls)
        put("cloudFallbacks", cloudFallbacks)
        put("totalNanoLatencyMs", totalNanoLatencyMs)
        put("totalCloudLatencyMs", totalCloudLatencyMs)
        put("avgNanoLatencyMs", avgNanoLatencyMs)
        put("avgCloudLatencyMs", avgCloudLatencyMs)
        put("totalEstimatedCostUsd", totalEstimatedCostUsd)
    }

    companion object {
        fun fromJson(o: JSONObject) = UsageMetrics(
            deadZoneTriggers = o.optInt("deadZoneTriggers"),
            onlineTriggers = o.optInt("onlineTriggers"),
            onDeviceNanoCalls = o.optInt("onDeviceNanoCalls"),
            nanoModelCalls = o.optInt("nanoModelCalls"),
            cloudApiCalls = o.optInt("cloudApiCalls"),
            cloudFallbacks = o.optInt("cloudFallbacks"),
            totalNanoLatencyMs = o.optLong("totalNanoLatencyMs"),
            totalCloudLatencyMs = o.optLong("totalCloudLatencyMs"),
            totalEstimatedCostUsd = o.optDouble("totalEstimatedCostUsd", 0.0),
        )
    }
}
