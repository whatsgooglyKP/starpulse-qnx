package com.starpulse.qnx.report

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Turns a GPS point into a road name. Returns null when unknown (caller shows coordinates). */
fun interface RoadNamer {
    fun roadName(lat: Double, lon: Double): String?
}

/**
 * Reverse geocoder backed by OpenStreetMap Nominatim (https://nominatim.org).
 * Follows the public usage policy: at most 1 request per second, an identifying
 * User-Agent, and a local cache keyed by lat/lon rounded to 4 decimals (~11 m) so
 * repeated pins on the same stretch never re-query. Only drop and segment points
 * are looked up, never every sample, and [maxLookups] caps network calls per report.
 */
class NominatimRoadNamer(
    private val cacheFile: File?,
    private val maxLookups: Int = 25,
    private val minIntervalMs: Long = 1_100L,
    private val timeoutMs: Int = 4_000,
    private val endpoint: String = ENDPOINT,
) : RoadNamer {

    private val cache: MutableMap<String, String> = load()
    private var lookups = 0
    private var lastCallMs = 0L
    private var offline = false

    /** Start a fresh lookup budget (e.g. one per report) and retry the network. */
    @Synchronized
    fun resetBudget() {
        lookups = 0
        offline = false
    }

    /** Cached name only; never touches the network. */
    @Synchronized
    fun cached(lat: Double, lon: Double): String? = cache[key(lat, lon)]

    /** County and state (e.g. "Lake County, FL") from an earlier lookup of this point; cache only. */
    @Synchronized
    fun cachedCounty(lat: Double, lon: Double): String? = cache[COUNTY_PREFIX + key(lat, lon)]

    @Synchronized
    override fun roadName(lat: Double, lon: Double): String? {
        val key = key(lat, lon)
        cache[key]?.let { return it }
        if (offline || lookups >= maxLookups) return null
        val wait = minIntervalMs - (System.currentTimeMillis() - lastCallMs)
        if (wait > 0) Thread.sleep(wait)
        lookups++
        val name = try {
            fetch(lat, lon)
        } catch (e: Exception) {
            offline = true // one failure means no network; fall back to coordinates for the rest
            null
        } finally {
            lastCallMs = System.currentTimeMillis()
        }
        if (name != null) {
            cache[key] = name.first
            name.second?.let { cache[COUNTY_PREFIX + key] = it }
            save()
        }
        return name?.first
    }

    private fun fetch(lat: Double, lon: Double): Pair<String, String?>? {
        val url = String.format(
            Locale.US,
            "%s?format=jsonv2&lat=%.6f&lon=%.6f&zoom=17&addressdetails=1",
            endpoint, lat, lon,
        )
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept-Language", "en")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(body)
            return parse(o)?.let { it to county(o) }
        } finally {
            conn.disconnect()
        }
    }

    private fun load(): MutableMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val f = cacheFile ?: return map
        runCatching {
            if (f.exists()) {
                val o = JSONObject(f.readText())
                o.keys().forEach { k -> map[k] = o.getString(k) }
            }
        }
        return map
    }

    private fun save() {
        val f = cacheFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(JSONObject(cache as Map<*, *>).toString(2))
        }
    }

    companion object {
        const val ENDPOINT = "https://nominatim.openstreetmap.org/reverse"
        const val USER_AGENT = "StarPulseQNX/1.0 (+https://github.com/whatsgooglyKP/starpulse-qnx)"

        const val COUNTY_PREFIX = "county:"

        /** "Lake County, FL" from a Nominatim reply (county + ISO 3166-2 state code); null when absent. */
        fun county(o: JSONObject): String? {
            val a = o.optJSONObject("address") ?: return null
            val c = a.optString("county").takeIf { it.isNotBlank() } ?: return null
            val st = a.optString("ISO3166-2-lvl4").substringAfter("-", "").takeIf { it.length in 2..3 }
            return if (st != null) "$c, $st" else c
        }

        fun key(lat: Double, lon: Double): String = String.format(Locale.US, "%.4f,%.4f", lat, lon)

        /** "Road, Town" from a Nominatim jsonv2 reply; null when the reply has no usable name. */
        fun parse(o: JSONObject): String? {
            val addr = o.optJSONObject("address")
            val road = addr?.optString("road")?.takeIf { it.isNotBlank() }
                ?: o.optString("name").takeIf { it.isNotBlank() }
                ?: return null
            val town = addr?.let { a ->
                listOf("city", "town", "village", "hamlet", "county")
                    .firstNotNullOfOrNull { k -> a.optString(k).takeIf { it.isNotBlank() } }
            }
            return if (town != null && town != road) "$road, $town" else road
        }
    }
}
