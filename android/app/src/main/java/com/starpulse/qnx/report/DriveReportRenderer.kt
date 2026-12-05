package com.starpulse.qnx.report

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Draws the StarPulse QNX Drive Report on an Android [Canvas] (PDF page or bitmap).
 * Palette: black, white, blue #1A73E8, and neutral grays only. Never red.
 */
object DriveReportRenderer {

    const val PAGE_WIDTH = 612
    const val PAGE_HEIGHT = 792
    private const val MARGIN = 36f
    private const val CONTENT_W = PAGE_WIDTH - 2 * MARGIN
    private const val FOOTER_TOP = PAGE_HEIGHT - 38f
    const val MAP_HEIGHT = 196f
    private const val TIMELINE_H = 36f

    const val BLUE = 0xFF1A73E8.toInt()
    const val BLACK = 0xFF000000.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()
    private const val MUTED = 0xFFC8CCD2.toInt()
    private const val RULE = 0xFF3A3A3A.toInt()

    // ------------------------------------------------------------------ public API

    fun renderPdf(report: DriveReport, tiles: TileSource?): ByteArray {
        val pages = paginate(blocks(report, tiles))
        val doc = PdfDocument()
        try {
            pages.forEachIndexed { i, page ->
                val p = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, i + 1).create())
                drawPage(p.canvas, page, i, pages.size)
                doc.finishPage(p)
            }
            val out = ByteArrayOutputStream()
            doc.writeTo(out)
            return out.toByteArray()
        } finally {
            doc.close()
        }
    }

    /** Every page as a bitmap (used for previews and tests; production saves the PDF). */
    fun renderPageBitmaps(report: DriveReport, tiles: TileSource?, scale: Float = 2f): List<Bitmap> {
        val pages = paginate(blocks(report, tiles))
        return pages.mapIndexed { i, page ->
            val bmp = Bitmap.createBitmap((PAGE_WIDTH * scale).toInt(), (PAGE_HEIGHT * scale).toInt(), Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.scale(scale, scale)
            drawPage(c, page, i, pages.size)
            bmp
        }
    }

    /** Plain text of every block, in order (for tests and accessibility). */
    fun textOf(report: DriveReport): List<String> = blocks(report, null).mapNotNull { it.text }

    fun pageCount(report: DriveReport): Int = paginate(blocks(report, null)).size

    // ------------------------------------------------------------------ blocks

    internal class Block(
        val height: Float,
        val text: String? = null,
        val keepWithNext: Boolean = false,
        val draw: (Canvas, Float) -> Unit,
    )

    private enum class Style { TITLE, SUB, SECTION, BODY, BODY_BOLD, MUTED, SMALL }

    private fun paintFor(s: Style): Paint = when (s) {
        Style.TITLE -> paint(WHITE, 19f, bold = true)
        Style.SUB -> paint(MUTED, 9.5f)
        Style.SECTION -> paint(BLUE, 10f, bold = true).apply { letterSpacing = 0.08f }
        Style.BODY -> paint(WHITE, 9f)
        Style.BODY_BOLD -> paint(WHITE, 9f, bold = true)
        Style.MUTED -> paint(MUTED, 8f)
        Style.SMALL -> paint(MUTED, 7f)
    }

    private fun lineH(p: Paint) = p.textSize * 1.22f

    private fun textBlock(
        text: String,
        style: Style,
        gapAfter: Float = 3f,
        indent: Float = 0f,
        bullet: String? = null,
        bulletBlue: Boolean = false,
        keepWithNext: Boolean = false,
    ): Block {
        val p = paintFor(style)
        val lines = wrap(text, p, CONTENT_W - indent)
        val h = lines.size * lineH(p) + gapAfter
        return Block(h, text, keepWithNext) { c, top ->
            var y = top + p.textSize
            if (bullet != null) {
                val bp = Paint(p).apply { color = if (bulletBlue) BLUE else WHITE; typeface = Typeface.DEFAULT_BOLD }
                c.drawText(bullet, MARGIN + indent - 10f, y, bp)
            }
            for (l in lines) {
                c.drawText(l, MARGIN + indent, y, p)
                y += lineH(p)
            }
        }
    }

    private fun section(title: String) = textBlock(title.uppercase(Locale.US), Style.SECTION, gapAfter = 3f, keepWithNext = true)

    internal fun blocks(r: DriveReport, tiles: TileSource?): List<Block> {
        val zone = TimeZone.getTimeZone(r.zoneId)
        val out = ArrayList<Block>()

        // Title + one header line, then the map with numbered pins.
        out += Block(28f, DriveReport.TITLE) { c, top ->
            c.drawText(DriveReport.TITLE, MARGIN, top + 20f, paintFor(Style.TITLE))
            r.dataLabel?.let { label ->
                val p = paint(BLUE, 8f, bold = true)
                val w = p.measureText(label) + 12f
                val rect = RectF(PAGE_WIDTH - MARGIN - w, top + 6f, PAGE_WIDTH - MARGIN, top + 21f)
                c.drawRect(rect, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BLUE; style = Paint.Style.STROKE; strokeWidth = 1f })
                c.drawText(label, rect.left + 6f, rect.bottom - 4.5f, p)
            }
        }
        out += textBlock(ReportSections.headerLine(r), Style.SUB, gapAfter = 6f)
        out += Block(MAP_HEIGHT + 8f, "[map]") { c, top -> drawMap(c, MARGIN, top, CONTENT_W, MAP_HEIGHT, r, tiles) }

        val top = r.spots.take(Hotspots.TOP_N)

        // 1. Where
        out += section(SECTION_WHERE)
        if (top.isEmpty()) {
            out += textBlock(
                if (r.incidents.isEmpty()) "No outages were recorded on ${ReportSections.drives(r.drivesConsidered)}."
                else "No outage had a GPS fix, so no spot could be placed.",
                Style.BODY, gapAfter = 4f,
            )
        }
        top.forEach { h ->
            val whenText = h.incidents.map { it.drop.startMs }.distinctBy { it / 600_000 }.take(3)
                .joinToString(", ") { ReportSections.localTime(it, zone, withDate = h.drivesHit > 1) }
            out += textBlock(
                "${DriveRules.at(h.place, h.center)}  ·  ${Hotspots.outageWord(h.incidents.size)}  ·  ${h.label}  ·  ${h.confidence}  ·  $whenText",
                Style.BODY, gapAfter = 2f, indent = 14f, bullet = "${h.number}.", bulletBlue = true,
            )
        }
        out += Block(4f) { _, _ -> }

        // 2. Why this area
        out += section(SECTION_WHY)
        if (top.isEmpty()) out += textBlock("Nothing to explain yet: no spot was placed.", Style.BODY, gapAfter = 4f)
        top.forEach { h ->
            out += textBlock(h.why, Style.BODY, gapAfter = 1f, indent = 14f, bullet = "${h.number}.", bulletBlue = true)
            out += textBlock(h.math, Style.MUTED, gapAfter = 3f, indent = 14f)
        }
        out += Block(3f) { _, _ -> }

        // 3. All incidents (whole feed; display may truncate)
        out += section(SECTION_INCIDENTS)
        if (r.incidents.isEmpty()) out += textBlock("No threshold crossings in the whole feed for this drive.", Style.BODY, gapAfter = 4f)
        r.incidents.take(MAX_INCIDENT_ROWS).forEach { i ->
            val where = i.point?.let { DriveRules.at(i.drop.place, it) } ?: "no GPS fix"
            val dur = i.drop.durationMs?.let { DriveRules.formatSeconds(it) } ?: "—"
            val peak = peakText(i)
            val spot = r.spotNumberOf[i]?.let { "  ·  spot $it" } ?: ""
            val cls = when (i.skyClass) {
                SkyClass.OBSTRUCTION -> "  ·  likely trees/overpass"
                SkyClass.CLEAR_SKY -> "  ·  clear sky"
                SkyClass.UNKNOWN -> ""
            }
            val cause = i.dishCause?.let { "  ·  dish: $it" } ?: ""
            out += textBlock(
                "${time(i.drop.startMs, zone, seconds = true)}  ${i.drop.metric.label}$peak, $dur  ·  $where$spot$cls$cause",
                Style.SMALL, gapAfter = 1.2f,
            )
        }
        if (r.incidents.size > MAX_INCIDENT_ROWS) {
            out += textBlock("+${r.incidents.size - MAX_INCIDENT_ROWS} more in the engineer download on the dashboard.", Style.MUTED, gapAfter = 3f)
        }
        out += Block(4f) { _, _ -> }

        // 4. Next drive recommendations
        out += section(SECTION_NEXT)
        if (r.whereNext.isEmpty()) out += textBlock("Record a drive with GPS to get a recommendation.", Style.BODY)
        r.whereNext.forEachIndexed { k, n ->
            val place = n.point?.let { p ->
                val tag = DriveRules.at(n.name, p)
                if (n.text.contains(BlackBoxParsers.formatCoord(p.lat, p.lon))) "" else "  ·  $tag"
            } ?: ""
            out += textBlock(n.text + place, Style.BODY, gapAfter = 1f, indent = 14f, bullet = "${k + 1}.", bulletBlue = true)
            n.why?.let { out += textBlock("Why: $it", Style.MUTED, gapAfter = 3f, indent = 14f) }
        }
        out += Block(4f) { _, _ -> }

        // 5. Candidate Wi-Fi hub sites
        out += section(SECTION_HUBS)
        out += textBlock(ReportSections.hubIntro(r.county), Style.BODY, gapAfter = 1f)
        out += textBlock(ReportSections.hubStatus(r.hubs), Style.MUTED, gapAfter = 3f)
        val hubs = r.hubs?.let { if (it.candidates.isNotEmpty()) it.candidates else it.provisional }.orEmpty()
        hubs.forEach { z ->
            val tag = if (z.candidate) "candidate" else "provisional"
            out += textBlock(
                "${DriveRules.at(z.place, z.center)}  ·  ${fmt(z.miles, "%.1f")} mi  ·  suitability ${fmt(z.score, "%.2f")} ($tag)",
                Style.BODY_BOLD, gapAfter = 1f, indent = 14f, bullet = "H${z.number}", bulletBlue = true,
            )
            out += textBlock(z.why, Style.BODY, gapAfter = 1f, indent = 14f)
            out += textBlock(z.math, Style.MUTED, gapAfter = 3f, indent = 14f)
        }
        return out
    }

    const val SECTION_WHERE = "Where"
    const val SECTION_WHY = "Why this area"
    const val SECTION_INCIDENTS = "All incidents"
    const val SECTION_NEXT = "Next drive recommendations"
    const val SECTION_HUBS = "Candidate Wi-Fi hub sites"
    const val MAX_INCIDENT_ROWS = 40

    private fun peakText(i: Incident): String {
        val v = i.drop.peakValue ?: return ""
        return when (i.drop.metric) {
            DropMetric.PING -> " ${v.roundToInt()} ms"
            DropMetric.LOSS, DropMetric.OBSTRUCTION -> " ${DriveRules.pct(v)}"
            DropMetric.LINK -> ""
        }
    }

    private fun sessionLine(r: DriveReport, zone: TimeZone): String {
        val s = r.sessionStartMs
        val e = r.sessionEndMs
        val parts = ArrayList<String>()
        if (s != null) {
            parts += SimpleDateFormat("EEE, MMM d, yyyy", Locale.US).apply { timeZone = zone }.format(Date(s))
            parts += "Session " + time(s, zone, seconds = false, zoneLabel = false) + " – " +
                (e?.let { time(it, zone, seconds = false) } ?: "—")
        } else {
            parts += "Session time not recorded"
        }
        r.summary.distanceMiles?.let { parts += fmt(it, "%.1f") + " mi" }
        r.summary.durationMs?.let { parts += BlackBoxParsers.formatDuration(it) }
        return parts.joinToString("  ·  ")
    }

    private fun summaryCells(r: DriveReport): List<Pair<String, String>> {
        val s = r.summary
        val links = r.drops.count { it.metric == DropMetric.LINK }
        return listOf(
            "DISTANCE" to (s.distanceMiles?.let { fmt(it, "%.1f") + " mi" } ?: "—"),
            "CONNECTED" to (r.connectedPct?.let { fmt(it, "%.1f") + "%" } ?: "—"),
            "SIGNAL DROPS" to "${r.drops.size}" + if (links > 0) " ($links link)" else "",
            "PING P50 / P95" to if (s.pingP50Ms == null) "—" else "${s.pingP50Ms.roundToInt()} / ${s.pingP95Ms?.roundToInt() ?: "—"} ms",
            "OBSTRUCTION AVG" to (s.obstructionAvgPercent?.let { fmt(it.toDouble(), "%.1f") + "%" } ?: "—"),
            "AVG SPEED" to (s.speedAvgMph?.let { fmt(it.toDouble(), "%.0f") + " mph" } ?: "—"),
        )
    }

    private fun summaryText(r: DriveReport) = summaryCells(r).joinToString("  ") { "${it.first} ${it.second}" }

    private fun drawSummary(c: Canvas, top: Float, r: DriveReport) {
        val cells = summaryCells(r)
        val cw = CONTENT_W / cells.size
        val lp = paint(MUTED, 6.5f, bold = true).apply { letterSpacing = 0.06f }
        val vp = paint(WHITE, 11f, bold = true)
        cells.forEachIndexed { i, (label, value) ->
            val x = MARGIN + i * cw
            if (i > 0) c.drawLine(x - 4f, top + 2f, x - 4f, top + 24f, stroke(RULE, 0.8f))
            c.drawText(label, x, top + 8f, lp)
            c.drawText(ellipsize(value, vp, cw - 8f), x, top + 22f, vp)
        }
    }

    // ------------------------------------------------------------------ pagination + page

    private fun paginate(blocks: List<Block>): List<List<Block>> {
        val usable = FOOTER_TOP - 6f - (MARGIN - 6f)
        val pages = ArrayList<List<Block>>()
        var cur = ArrayList<Block>()
        var y = 0f
        var i = 0
        while (i < blocks.size) {
            val b = blocks[i]
            // Keep a section title with the block that follows it.
            val need = if (b.keepWithNext && i + 1 < blocks.size) b.height + blocks[i + 1].height else b.height
            if (cur.isNotEmpty() && y + need > usable) {
                pages += cur
                cur = ArrayList()
                y = 0f
            }
            cur += b
            y += b.height
            i++
        }
        if (cur.isNotEmpty()) pages += cur
        return pages
    }

    private fun drawPage(c: Canvas, blocks: List<Block>, index: Int, count: Int) {
        c.drawColor(BLACK)
        c.drawLine(MARGIN, 22f, PAGE_WIDTH - MARGIN, 22f, stroke(BLUE, 2f))
        var y = MARGIN - 6f
        for (b in blocks) {
            b.draw(c, y)
            y += b.height
        }
        c.drawLine(MARGIN, FOOTER_TOP, PAGE_WIDTH - MARGIN, FOOTER_TOP, stroke(BLUE, 1f))
        val fp = paintFor(Style.SMALL)
        val label = "Page ${index + 1} of $count"
        val lw = fp.measureText(label)
        val footer = wrap(DriveReport.FOOTER, fp, CONTENT_W - lw - 12f)
        var fy = FOOTER_TOP + 12f
        for (l in footer) {
            c.drawText(l, MARGIN, fy, fp)
            fy += lineH(fp)
        }
        c.drawText(label, PAGE_WIDTH - MARGIN - lw, FOOTER_TOP + 12f, fp)
    }

    // ------------------------------------------------------------------ map figure

    internal data class Bbox(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double)

    private fun bboxOf(points: List<LatLon>): Bbox? {
        if (points.isEmpty()) return null
        return Bbox(points.minOf { it.lat }, points.minOf { it.lon }, points.maxOf { it.lat }, points.maxOf { it.lon })
    }

    private fun worldX(lon: Double, z: Int) = (lon + 180.0) / 360.0 * 256.0 * 2.0.pow(z)
    private fun worldY(lat: Double, z: Int): Double {
        val r = Math.toRadians(lat)
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * 256.0 * 2.0.pow(z)
    }

    /** Pixels per point inside the figure; tiles are fetched at this density for a crisp PDF. */
    private const val PX_PER_PT = 1.6

    internal fun drawMap(c: Canvas, left: Float, top: Float, w: Float, h: Float, r: DriveReport, tiles: TileSource?) {
        val frame = RectF(left, top, left + w, top + h)
        c.save()
        c.clipRect(frame)
        c.drawRect(frame, fill(BLACK))
        val pts = r.route + r.drops.mapNotNull { d -> d.latitude?.let { la -> d.longitude?.let { lo -> LatLon(la, lo) } } } +
            r.spots.take(Hotspots.TOP_N).map { it.center }
        val box = bboxOf(pts)
        if (box == null) {
            val p = paint(MUTED, 9f)
            val msg = "No GPS route was recorded in this session."
            c.drawText(msg, left + (w - p.measureText(msg)) / 2f, top + h / 2f, p)
            c.restore()
            c.drawRect(frame, stroke(RULE, 1f))
            return
        }
        // Pad the drive's bounding box so the route never touches the frame.
        val latSpan = max(box.maxLat - box.minLat, 0.004)
        val lonSpan = max(box.maxLon - box.minLon, 0.004)
        val padded = Bbox(
            box.minLat - latSpan * 0.18, box.minLon - lonSpan * 0.12,
            box.maxLat + latSpan * 0.18, box.maxLon + lonSpan * 0.12,
        )
        val wPx = w * PX_PER_PT
        val hPx = h * PX_PER_PT
        var zFit = 3
        for (cand in 17 downTo 3) {
            val bw = worldX(padded.maxLon, cand) - worldX(padded.minLon, cand)
            val bh = worldY(padded.minLat, cand) - worldY(padded.maxLat, cand)
            if (bw <= wPx && bh <= hPx) { zFit = cand; break }
        }
        // Fractional zoom so the padded box fills the frame; tiles come from the next level down-scaled.
        val bwFit = worldX(padded.maxLon, zFit) - worldX(padded.minLon, zFit)
        val bhFit = worldY(padded.minLat, zFit) - worldY(padded.maxLat, zFit)
        val k = min(wPx / bwFit.coerceAtLeast(1e-6), hPx / bhFit.coerceAtLeast(1e-6)).coerceIn(1.0, 2.0)
        val z = if (k > 1.0001 && zFit < 17) zFit + 1 else zFit
        val sc = if (z == zFit) 1.0 else k / 2.0
        val cx = (worldX(box.minLon, z) + worldX(box.maxLon, z)) / 2.0 * sc
        val cy = (worldY(box.minLat, z) + worldY(box.maxLat, z)) / 2.0 * sc
        val ox = cx - wPx / 2.0
        val oy = cy - hPx / 2.0
        fun px(p: LatLon) = (left + (worldX(p.lon, z) * sc - ox) / PX_PER_PT).toFloat()
        fun py(p: LatLon) = (top + (worldY(p.lat, z) * sc - oy) / PX_PER_PT).toFloat()

        var drewTiles = 0
        if (tiles != null) {
            val tp = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(darkGrayMatrix()) }
            val n = 1 shl z
            val tilePx = 256.0 * sc
            for (tx in floor(ox / tilePx).toInt()..floor((ox + wPx) / tilePx).toInt()) {
                for (ty in floor(oy / tilePx).toInt()..floor((oy + hPx) / tilePx).toInt()) {
                    if (ty < 0 || ty >= n) continue
                    val bmp = tiles.tile(z, ((tx % n) + n) % n, ty) ?: continue
                    val dl = (left + (tx * tilePx - ox) / PX_PER_PT).toFloat()
                    val dt = (top + (ty * tilePx - oy) / PX_PER_PT).toFloat()
                    val size = (tilePx / PX_PER_PT).toFloat()
                    c.drawBitmap(bmp, null, RectF(dl, dt, dl + size, dt + size), tp)
                    drewTiles++
                }
            }
        }

        if (drewTiles == 0) {
            // Offline (airplane mode / no internet): no base map, so draw a lat/lon grid instead.
            fun lonAt(x: Float) = ((x - left) * PX_PER_PT + ox) / sc / (256.0 * 2.0.pow(z)) * 360.0 - 180.0
            fun latAt(y: Float): Double {
                val wy = ((y - top) * PX_PER_PT + oy) / sc / (256.0 * 2.0.pow(z))
                return Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * wy))))
            }
            drawLatLonGrid(
                c, left, top, w, h,
                lonAt(left), lonAt(left + w), latAt(top + h), latAt(top),
                { lon -> (left + (worldX(lon, z) * sc - ox) / PX_PER_PT).toFloat() },
                { lat -> (top + (worldY(lat, z) * sc - oy) / PX_PER_PT).toFloat() },
            )
        }

        // Route in white, worst section in thicker blue.
        if (r.route.size >= 2) {
            val path = Path()
            r.route.forEachIndexed { i, p -> if (i == 0) path.moveTo(px(p), py(p)) else path.lineTo(px(p), py(p)) }
            c.drawPath(path, stroke(BLACK, 4.2f))
            c.drawPath(path, stroke(WHITE, 2.2f))
        }
        // Every incident as a small blue dot.
        r.incidents.mapNotNull { it.point }.forEach { p ->
            c.drawCircle(px(p), py(p), 2.6f, fill(BLACK))
            c.drawCircle(px(p), py(p), 1.9f, fill(BLUE))
        }
        // Start and stop markers.
        if (r.route.isNotEmpty()) {
            val s = r.route.first()
            val e = r.route.last()
            c.drawCircle(px(s), py(s), 4f, fill(WHITE))
            c.drawCircle(px(s), py(s), 4f, stroke(BLACK, 1f))
            c.drawRect(px(e) - 3.6f, py(e) - 3.6f, px(e) + 3.6f, py(e) + 3.6f, fill(WHITE))
            c.drawRect(px(e) - 3.6f, py(e) - 3.6f, px(e) + 3.6f, py(e) + 3.6f, stroke(BLACK, 1f))
            haloText(c, "Start", px(s) + 6f, py(s) + 3f, frame)
            haloText(c, "Stop", px(e) + 6f, py(e) + 3f, frame)
        }
        // Hub sites: white rings with "H" numbers. Weak spots: numbered blue pins, opacity by score.
        val hubs = r.hubs?.let { if (it.candidates.isNotEmpty()) it.candidates else it.provisional }.orEmpty()
        hubs.forEach { hz ->
            val x = px(hz.center); val y = py(hz.center)
            c.drawCircle(x, y, 7f, fill(BLACK))
            c.drawCircle(x, y, 7f, stroke(WHITE, 1.4f))
            val tp = paint(WHITE, 6f, bold = true)
            val label = "H${hz.number}"
            c.drawText(label, x - tp.measureText(label) / 2f, y + 2.2f, tp)
        }
        val spots = r.spots.take(Hotspots.TOP_N)
        val maxScore = spots.maxOfOrNull { it.score }?.takeIf { it > 0 } ?: 1.0
        spots.asReversed().forEach { hs ->
            val x = px(hs.center); val y = py(hs.center)
            val alpha = (110 + 145 * (hs.score / maxScore)).toInt().coerceIn(110, 255)
            c.drawCircle(x, y, 7.5f, fill(BLACK))
            c.drawCircle(x, y, 6.5f, fill((alpha shl 24) or (BLUE and 0x00FFFFFF)))
            c.drawCircle(x, y, 6.5f, stroke(WHITE, 1f))
            val tp = paint(WHITE, 7.5f, bold = true)
            val label = hs.number.toString()
            c.drawText(label, x - tp.measureText(label) / 2f, y + 2.7f, tp)
        }

        drawScaleBar(c, left, top, h, z, sc, (box.minLat + box.maxLat) / 2.0)
        drawInset(c, left + w - INSET_W - 6f, top + 6f, box)

        if (drewTiles > 0) {
            val ap = paint(WHITE, 6.5f)
            val t = OsmTileSource.ATTRIBUTION
            val tw = ap.measureText(t)
            val rect = RectF(left + w - tw - 8f, top + h - 12f, left + w, top + h)
            c.drawRect(rect, fill(BLACK))
            c.drawText(t, rect.left + 4f, rect.bottom - 3.5f, ap)
        } else {
            val ap = paint(MUTED, 6.5f)
            val t = OFFLINE_MAP_NOTE
            val tw = ap.measureText(t)
            val rect = RectF(left + w - tw - 8f, top + h - 12f, left + w, top + h)
            c.drawRect(rect, fill(BLACK))
            c.drawText(t, rect.left + 4f, rect.bottom - 3.5f, ap)
        }
        c.restore()
        c.drawRect(frame, stroke(RULE, 1f))
    }

    /** Shown on the map when no OSM tile could be loaded (no network and nothing cached). */
    const val OFFLINE_MAP_NOTE = "Map tiles unavailable offline: route drawn on a lat/lon grid"

    private val GRID_STEPS = doubleArrayOf(0.0005, 0.001, 0.002, 0.005, 0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1.0, 2.0, 5.0, 10.0)

    /** Picks a grid step that gives about 3 to 6 lines across [span] degrees. */
    internal fun gridStep(span: Double): Double = GRID_STEPS.firstOrNull { span / it <= 6.0 } ?: GRID_STEPS.last()

    private fun drawLatLonGrid(
        c: Canvas, left: Float, top: Float, w: Float, h: Float,
        minLon: Double, maxLon: Double, minLat: Double, maxLat: Double,
        xOf: (Double) -> Float, yOf: (Double) -> Float,
    ) {
        val line = stroke(RULE, 0.6f)
        val lp = paint(MUTED, 6f)
        val lonStep = gridStep(maxLon - minLon)
        val latStep = gridStep(maxLat - minLat)
        val lonDec = decimalsFor(lonStep)
        val latDec = decimalsFor(latStep)
        var lon = ceil(minLon / lonStep) * lonStep
        while (lon <= maxLon) {
            val x = xOf(lon)
            c.drawLine(x, top, x, top + h, line)
            c.drawText(String.format(Locale.US, "%.${lonDec}f°", lon), x + 2f, top + 8f, lp)
            lon += lonStep
        }
        var lat = ceil(minLat / latStep) * latStep
        while (lat <= maxLat) {
            val y = yOf(lat)
            c.drawLine(left, y, left + w, y, line)
            c.drawText(String.format(Locale.US, "%.${latDec}f°", lat), left + 3f, y - 2f, lp)
            lat += latStep
        }
    }

    private fun decimalsFor(step: Double): Int = when {
        step >= 1.0 -> 0
        step >= 0.1 -> 1
        step >= 0.01 -> 2
        step >= 0.001 -> 3
        else -> 4
    }

    /** Grayscale, darkened OSM tiles so the white route and blue highlight stand out (and no red survives). */
    private fun darkGrayMatrix(): ColorMatrix {
        val k = 0.36f
        val r = 0.299f * k
        val g = 0.587f * k
        val b = 0.114f * k
        return ColorMatrix(floatArrayOf(
            r, g, b, 0f, -6f,
            r, g, b, 0f, -6f,
            r, g, b, 0f, -6f,
            0f, 0f, 0f, 1f, 0f,
        ))
    }

    private fun drawScaleBar(c: Canvas, left: Float, top: Float, h: Float, z: Int, sc: Double, lat: Double) {
        val metersPerPx = 156_543.03392 * cos(Math.toRadians(lat)) / 2.0.pow(z) / sc
        val milesPerPt = metersPerPx * PX_PER_PT / 1609.344
        val options = doubleArrayOf(0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0, 25.0, 50.0, 100.0)
        val miles = options.lastOrNull { it / milesPerPt <= 90.0 } ?: options.first()
        val len = (miles / milesPerPt).toFloat()
        val x = left + 8f
        val y = top + h - 10f
        c.drawRect(x - 3f, y - 11f, x + len + 3f + 30f, y + 4f, fill(BLACK))
        c.drawLine(x, y, x + len, y, stroke(WHITE, 1.5f))
        c.drawLine(x, y - 3f, x, y + 1f, stroke(WHITE, 1.2f))
        c.drawLine(x + len, y - 3f, x + len, y + 1f, stroke(WHITE, 1.2f))
        val label = (if (miles < 1) String.format(Locale.US, "%.2g", miles) else miles.roundToInt().toString()) + " mi"
        c.drawText(label, x + len + 4f, y + 2.5f, paint(WHITE, 7f))
    }

    private const val INSET_W = 112f
    private const val INSET_H = 104f

    internal fun insetBounds(drive: Bbox): DoubleArray {
        val fl = StateOutlines.FLORIDA_BOUNDS
        val minLon = min(fl[0], drive.minLon)
        val minLat = min(fl[1], drive.minLat)
        val maxLon = max(fl[2], drive.maxLon)
        val maxLat = max(fl[3], drive.maxLat)
        val outside = minLon < fl[0] || minLat < fl[1] || maxLon > fl[2] || maxLat > fl[3]
        val pad = if (outside) 0.6 else 0.15
        return doubleArrayOf(minLon - pad, minLat - pad, maxLon + pad, maxLat + pad)
    }

    private fun drawInset(c: Canvas, left: Float, top: Float, drive: Bbox) {
        val b = insetBounds(drive)
        val rect = RectF(left, top, left + INSET_W, top + INSET_H)
        c.drawRect(rect, fill(BLACK))
        val midLat = (b[1] + b[3]) / 2.0
        val kx = cos(Math.toRadians(midLat))
        val spanX = (b[2] - b[0]) * kx
        val spanY = b[3] - b[1]
        val pad = 6f
        val s = min((INSET_W - 2 * pad) / spanX, (INSET_H - 2 * pad - 8f) / spanY)
        val offX = left + pad + ((INSET_W - 2 * pad) - spanX * s).toFloat() / 2f
        val offY = top + pad + ((INSET_H - 2 * pad - 8f) - spanY * s).toFloat() / 2f
        fun ix(lon: Double) = (offX + (lon - b[0]) * kx * s).toFloat()
        fun iy(lat: Double) = (offY + (b[3] - lat) * s).toFloat()
        c.save()
        c.clipRect(rect)
        StateOutlines.states.forEach { (code, rings) ->
            val p = if (code == "FL") stroke(WHITE, 0.9f) else stroke(MUTED, 0.5f)
            rings.forEach { ring ->
                val path = Path()
                for (i in ring.lons.indices) {
                    val x = ix(ring.lons[i]); val y = iy(ring.lats[i])
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                c.drawPath(path, p)
            }
        }
        val x0 = ix(drive.minLon); val x1 = ix(drive.maxLon)
        val y0 = iy(drive.maxLat); val y1 = iy(drive.minLat)
        if (x1 - x0 < 6f && y1 - y0 < 6f) {
            val cx = (x0 + x1) / 2f; val cy = (y0 + y1) / 2f
            c.drawCircle(cx, cy, 3.2f, fill(BLUE))
            c.drawCircle(cx, cy, 6.5f, stroke(BLUE, 1f))
        } else {
            c.drawRect(x0, y0, x1, y1, stroke(BLUE, 1.6f))
        }
        c.restore()
        c.drawText("FLORIDA · drive area in blue", left + 5f, top + INSET_H - 4f, paint(MUTED, 5.8f))
        c.drawRect(rect, stroke(WHITE, 0.8f))
    }

    // ------------------------------------------------------------------ timeline

    private fun drawTimeline(c: Canvas, left: Float, top: Float, w: Float, h: Float, r: DriveReport, zone: TimeZone) {
        val start = r.sessionStartMs ?: r.summary.startMs
        val end = r.sessionEndMs ?: r.summary.endMs
        val lp = paint(MUTED, 7f)
        if (start == null || end == null || end <= start) {
            c.drawText("Session start and stop times were not recorded.", left, top + 14f, lp)
            return
        }
        val total = (end - start).toFloat()
        fun x(t: Long) = left + ((t - start).toFloat() / total).coerceIn(0f, 1f) * w
        val base = top + 16f
        r.worst?.let { ws ->
            c.drawLine(x(ws.startMs), top + 3f, x(ws.endMs).coerceAtLeast(x(ws.startMs) + 2f), top + 3f, stroke(BLUE, 2.4f))
        }
        c.drawLine(left, base, left + w, base, stroke(WHITE, 1f))
        c.drawLine(left, base - 4f, left, base + 4f, stroke(WHITE, 1f))
        c.drawLine(left + w, base - 4f, left + w, base + 4f, stroke(WHITE, 1f))
        r.drops.forEach { d ->
            val x0 = x(d.startMs)
            val x1 = max(x0 + 1.6f, x(d.endMs ?: d.startMs))
            if (d.metric == DropMetric.LINK) c.drawRect(x0, base - 8f, x1, base + 8f, fill(BLUE))
            else c.drawRect(x0, base + 2f, x1, base + 7f, fill(BLUE))
        }
        val sLabel = "Start " + time(start, zone)
        val eLabel = "Stop " + time(end, zone)
        c.drawText(sLabel, left, base + 18f, lp)
        c.drawText(eLabel, left + w - lp.measureText(eLabel), base + 18f, lp)
        val legend = "Tall blue = dish disconnected  ·  short blue = ping, loss or obstruction  ·  blue bar above = worst section"
        c.drawText(legend, left + (w - lp.measureText(legend)) / 2f, base + 18f, lp)
    }

    // ------------------------------------------------------------------ helpers

    private fun haloText(c: Canvas, text: String, x: Float, y: Float, frame: RectF) {
        val p = paint(WHITE, 7f, bold = true)
        val tx = min(x, frame.right - p.measureText(text) - 2f)
        val halo = Paint(p).apply { color = BLACK; style = Paint.Style.STROKE; strokeWidth = 2.4f }
        c.drawText(text, tx, y, halo)
        c.drawText(text, tx, y, p)
    }

    private fun time(ms: Long, zone: TimeZone, seconds: Boolean = false, zoneLabel: Boolean = true): String {
        val pattern = (if (seconds) "h:mm:ss a" else "h:mm a") + if (zoneLabel) " z" else ""
        return SimpleDateFormat(pattern, Locale.US).apply { timeZone = zone }.format(Date(ms))
    }

    private fun fmt(v: Double, pattern: String) = String.format(Locale.US, pattern, v)

    private fun paint(color: Int, size: Float, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun stroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = width
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

    private fun ellipsize(text: String, p: Paint, width: Float): String {
        if (p.measureText(text) <= width) return text
        var t = text
        while (t.isNotEmpty() && p.measureText("$t…") > width) t = t.dropLast(1)
        return "$t…"
    }

    private fun wrap(text: String, paint: Paint, width: Float): List<String> {
        if (text.isEmpty()) return listOf("")
        if (paint.measureText(text) <= width) return listOf(text)
        val lines = ArrayList<String>()
        var cur = StringBuilder()
        for (word in text.split(' ')) {
            val trial = if (cur.isEmpty()) word else "$cur $word"
            if (paint.measureText(trial) <= width || cur.isEmpty()) {
                cur = StringBuilder(trial)
            } else {
                lines += cur.toString()
                cur = StringBuilder(word)
            }
        }
        if (cur.isNotEmpty()) lines += cur.toString()
        return lines
    }
}
