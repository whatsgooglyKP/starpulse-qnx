package com.starpulse.qnx.report

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Supplies 256 px raster map tiles for the report figure; null when a tile is unavailable. */
fun interface TileSource {
    fun tile(z: Int, x: Int, y: Int): Bitmap?
}

/**
 * OpenStreetMap standard tiles, used lightly per https://operations.osmfoundation.org/policies/tiles/:
 * identifying User-Agent, a local disk cache (tiles reused for 7 days), at most [maxDownloads]
 * new tiles per report, and the "© OpenStreetMap contributors" credit on every map.
 * After one network failure it stops trying, and the report falls back to a plain background.
 */
class OsmTileSource(
    private val cacheDir: File,
    private val maxDownloads: Int = 48,
    private val timeoutMs: Int = 4_000,
) : TileSource {

    /** True once a download failed or the source was built with no download budget (offline). */
    val wentOffline: Boolean get() = offline || maxDownloads == 0

    private var downloads = 0
    private var offline = false

    @Synchronized
    override fun tile(z: Int, x: Int, y: Int): Bitmap? {
        val f = File(cacheDir, "$z/$x/$y.png")
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < MAX_AGE_MS
        if (fresh) BitmapFactory.decodeFile(f.absolutePath)?.let { return it }
        if (offline || downloads >= maxDownloads) {
            return if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
        }
        downloads++
        val bytes = try {
            val conn = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.setRequestProperty("User-Agent", NominatimRoadNamer.USER_AGENT)
                if (conn.responseCode != HttpURLConnection.HTTP_OK) null
                else conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            offline = true
            null
        } ?: return if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
        runCatching {
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    companion object {
        const val MAX_AGE_MS = 7L * 24 * 3600 * 1000
        const val ATTRIBUTION = "© OpenStreetMap contributors"
    }
}
