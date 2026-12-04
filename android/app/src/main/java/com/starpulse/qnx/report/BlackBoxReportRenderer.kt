package com.starpulse.qnx.report

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Draws a Black Box Report onto an Android [Canvas] (PDF page or bitmap).
 * Palette is strictly black, white, and #1A73E8. No red, no mock figures.
 */
object BlackBoxReportRenderer {

    val PAGE_WIDTH = 612
    val PAGE_HEIGHT = 792
    private const val MARGIN = 36f
    private const val FOOTER_H = 36f
    private val BLUE = 0xFF1A73E8.toInt()
    private val BLACK = 0xFF000000.toInt()
    private val WHITE = 0xFFFFFFFF.toInt()
    private val MUTED = 0xFFD0D7E2.toInt()
    private val RULE = 0xFF2B3A4E.toInt()

    fun renderPdf(report: BlackBoxReport): ByteArray {
        val pages = layout(report)
        val doc = PdfDocument()
        try {
            pages.forEachIndexed { i, lines ->
                val page = doc.startPage(
                    PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, i + 1).create(),
                )
                drawPage(page.canvas, lines, i, pages.size)
                doc.finishPage(page)
            }
            val out = ByteArrayOutputStream()
            doc.writeTo(out)
            return out.toByteArray()
        } finally {
            doc.close()
        }
    }

    /** First-page preview used by unit tests. Production UI saves the PDF, not this bitmap. */
    fun renderPreviewBitmap(report: BlackBoxReport, scale: Int = 2): Bitmap {
        val pages = layout(report)
        val w = PAGE_WIDTH * scale
        val h = PAGE_HEIGHT * scale
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.scale(scale.toFloat(), scale.toFloat())
        drawPage(canvas, pages.first(), 0, pages.size)
        return bmp
    }

    internal data class Line(
        val text: String,
        val style: Style,
        val gapAfter: Float = 0f,
    )

    internal enum class Style { TITLE, SUBTITLE, SECTION, BODY, MUTED, MONO, FOOTNOTE }

    internal fun layout(report: BlackBoxReport): List<List<Line>> {
        val lines = ArrayList<Line>()
        fun add(text: String, style: Style, gap: Float = 3f) {
            lines += Line(text, style, gap)
        }

        add("STARPULSE QNX", Style.SUBTITLE, 2f)
        add("BLACK BOX REPORT", Style.TITLE, 6f)
        add("Generated " + formatLocal(report.generatedAtMs), Style.MUTED, 4f)
        add(BlackBoxReport.DISCLAIMER, Style.FOOTNOTE, 10f)

        add("LAST KNOWN POSITION", Style.SECTION, 6f)
        val last = report.lastKnownPosition
        if (last != null) {
            add(BlackBoxParsers.formatCoord(last.latitude, last.longitude), Style.MONO, 2f)
            last.timestampMs?.let { add("Fix time  " + formatLocal(it), Style.BODY, 2f) }
            last.speedMph?.let { add(String.format(Locale.US, "Speed     %.1f mph", it), Style.BODY, 2f) }
            add("Source    " + last.source, Style.MUTED, 8f)
        } else {
            add("No GPS fix was present in the record.", Style.BODY, 8f)
        }
        if (report.lastGoodLinkMs != null) {
            val where = report.lastGoodLink?.let { " at " + BlackBoxParsers.formatCoord(it.latitude, it.longitude) } ?: ""
            add("Last good link  " + formatLocal(report.lastGoodLinkMs) + where, Style.BODY, 2f)
            report.lastGoodLink?.let { add("Source    " + it.source, Style.MUTED, 6f) }
        } else {
            add("Last good link  —", Style.BODY, 6f)
        }
        if (report.connectionDropped != null) {
            val d = report.connectionDropped
            add(
                "Connection dropped  " + (d.timestampMs?.let { formatLocal(it) } ?: "—") +
                    "  " + BlackBoxParsers.formatCoord(d.latitude, d.longitude),
                Style.BODY,
                2f,
            )
            add("Source    " + d.source, Style.MUTED, 4f)
        } else {
            add("Connection dropped  —", Style.BODY, 4f)
        }
        if (report.connectionRestored != null) {
            val r = report.connectionRestored
            add(
                "Connection restored  " + (r.timestampMs?.let { formatLocal(it) } ?: "—") +
                    "  " + BlackBoxParsers.formatCoord(r.latitude, r.longitude),
                Style.BODY,
                2f,
            )
            add("Source    " + r.source, Style.MUTED, 10f)
        } else {
            add("Connection restored  —", Style.BODY, 10f)
        }

        val s = report.session
        add("SESSION SUMMARY", Style.SECTION, 6f)
        add("Start      " + (s.startMs?.let { formatLocal(it) } ?: "—"), Style.BODY, 2f)
        add("End        " + (s.endMs?.let { formatLocal(it) } ?: "—"), Style.BODY, 2f)
        add("Duration   " + BlackBoxParsers.formatDuration(s.durationMs), Style.BODY, 2f)
        add(
            "Distance   " + (s.distanceMiles?.let { String.format(Locale.US, "%.2f mi", it) } ?: "—") +
                "  ·  " + s.routePointCount + " route points",
            Style.BODY,
            2f,
        )
        val start = s.startFix
        val end = s.endFix
        val route = when {
            start != null && end != null ->
                BlackBoxParsers.formatCoord(start.latitude, start.longitude) +
                    "  →  " + BlackBoxParsers.formatCoord(end.latitude, end.longitude)
            end != null -> "ended at " + BlackBoxParsers.formatCoord(end.latitude, end.longitude)
            else -> "—"
        }
        add("Route      $route", Style.MONO, 2f)
        add(
            "Speed      " + trio(s.speedMinMph, s.speedAvgMph, s.speedMaxMph, "mph"),
            Style.BODY,
            2f,
        )
        add(
            "Ping       p50 " + num(s.pingP50Ms, "%.0f") + " ms   p95 " + num(s.pingP95Ms, "%.0f") + " ms",
            Style.BODY,
            2f,
        )
        add("Drop       " + num(s.dropAvgPercent, "%.2f") + " % average", Style.BODY, 2f)
        add("Obstruction " + num(s.obstructionAvgPercent, "%.2f") + " % average", Style.BODY, 2f)
        add("Source     " + s.source, Style.MUTED, 10f)

        add(
            "INCIDENTS AND OUTAGE AREAS    Drive incidents: ${report.incidents.size}  ·  Outage areas: ${report.outageAreas.size}",
            Style.SECTION,
            6f,
        )
        if (report.incidents.isEmpty()) {
            add("No incidents were logged.", Style.BODY, 6f)
        } else {
            report.incidents.forEach { inc ->
                val loc = if (inc.latitude != null && inc.longitude != null)
                    BlackBoxParsers.formatCoord(inc.latitude, inc.longitude) else "no GPS fix"
                val mph = inc.speedMph?.let { String.format(Locale.US, "%.0f mph", it) } ?: "—"
                add(
                    formatLocal(inc.timeMs) + "  ·  " + inc.type +
                        "  ·  " + BlackBoxParsers.formatDuration(inc.durationMs) +
                        "  ·  " + mph + "  ·  " + loc,
                    Style.MONO,
                    1f,
                )
                add("Source    " + inc.source, Style.MUTED, 4f)
            }
        }
        if (report.outageAreas.isEmpty()) {
            add("No link-loss outage areas were identified.", Style.BODY, 8f)
        } else {
            add("Outage areas (Starlink link lost)", Style.BODY, 4f)
            report.outageAreas.forEachIndexed { i, a ->
                val startLoc = if (a.startLatitude != null && a.startLongitude != null)
                    BlackBoxParsers.formatCoord(a.startLatitude, a.startLongitude) else "—"
                val endLoc = if (a.endLatitude != null && a.endLongitude != null)
                    BlackBoxParsers.formatCoord(a.endLatitude, a.endLongitude) else "—"
                val mph = a.speedMph?.let { String.format(Locale.US, "%.0f mph", it) } ?: "—"
                val endLabel = if (a.stillDown) "still down" else (a.endMs?.let { formatLocal(it) } ?: "—")
                add(
                    "Area ${i + 1}  " + formatLocal(a.startMs) + "  →  " + endLabel +
                        "  ·  " + BlackBoxParsers.formatDuration(a.durationMs) + "  ·  " + mph,
                    Style.MONO,
                    1f,
                )
                add("Dropped   $startLoc    Restored  $endLoc", Style.MONO, 1f)
                add("Source    " + a.source, Style.MUTED, 4f)
            }
        }

        add("QNX STATS", Style.SECTION, 6f)
        val q = report.qnx
        add(
            "Poll interval  " + (q.pollIntervalMs?.let { "$it ms" } ?: "—") +
                (q.pollIntervalSource?.let { "  (" + it + ")" } ?: ""),
            Style.BODY,
            2f,
        )
        add(
            "Bridge RTT     median " + (q.bridgeRttMedianMs?.let { "$it ms" } ?: "—") +
                "   max " + (q.bridgeRttMaxMs?.let { "$it ms" } ?: "—") +
                (q.bridgeRttSource?.let { "  (" + it + ")" } ?: ""),
            Style.BODY,
            2f,
        )
        if (q.tickCount != null || q.schedPolicy != null) {
            add(
                listOfNotNull(
                    q.tickCount?.let { "ticks $it" },
                    q.schedPolicy?.let { policy ->
                        policy + (q.schedPriority?.let { " prio $it" } ?: "")
                    },
                ).joinToString("  ·  "),
                Style.MUTED,
                6f,
            )
        }
        if (report.sourcesUsed.isNotEmpty()) {
            add("Sources used  " + report.sourcesUsed.joinToString("  ·  "), Style.MUTED, 4f)
        }
        report.notes.forEach { add(it, Style.FOOTNOTE, 3f) }

        return paginate(lines)
    }

    private fun paginate(lines: List<Line>): List<List<Line>> {
        val pages = ArrayList<List<Line>>()
        val usable = PAGE_HEIGHT - MARGIN - FOOTER_H - 8f - MARGIN
        var y = 0f
        var page = ArrayList<Line>()
        // Title block height is measured with the same paints as drawing.
        val paints = paints()
        for (line in lines) {
            val h = textHeight(line, paints) + line.gapAfter
            if (page.isNotEmpty() && y + h > usable) {
                pages += page
                page = ArrayList()
                y = 0f
            }
            page += line
            y += h
        }
        if (page.isNotEmpty()) pages += page
        if (pages.isEmpty()) pages += listOf(Line("Empty report", Style.BODY, 0f))
        return pages
    }

    private fun drawPage(canvas: Canvas, lines: List<Line>, pageIndex: Int, pageCount: Int) {
        val paints = paints()
        canvas.drawColor(BLACK)
        // Thin blue header rule
        val rule = Paint().apply { color = BLUE; strokeWidth = 2f }
        canvas.drawLine(MARGIN, 22f, PAGE_WIDTH - MARGIN, 22f, rule)

        var y = MARGIN + 8f
        for (line in lines) {
            val paint = paints.getValue(line.style)
            val wrapped = wrap(line.text, paint, PAGE_WIDTH - 2 * MARGIN)
            for (w in wrapped) {
                y += paint.textSize
                canvas.drawText(w, MARGIN, y, paint)
                y += 2f
            }
            y += line.gapAfter
        }

        val footerY = PAGE_HEIGHT - 22f
        canvas.drawLine(MARGIN, PAGE_HEIGHT - FOOTER_H, PAGE_WIDTH - MARGIN, PAGE_HEIGHT - FOOTER_H, rule)
        val footer = paints.getValue(Style.FOOTNOTE)
        canvas.drawText(BlackBoxReport.DISCLAIMER, MARGIN, footerY, footer)
        val pageLabel = "Page ${pageIndex + 1} of $pageCount"
        val pw = footer.measureText(pageLabel)
        canvas.drawText(pageLabel, PAGE_WIDTH - MARGIN - pw, footerY, footer)
    }

    private fun textHeight(line: Line, paints: Map<Style, Paint>): Float {
        val paint = paints.getValue(line.style)
        val wrapped = wrap(line.text, paint, PAGE_WIDTH - 2 * MARGIN)
        return wrapped.size * (paint.textSize + 2f)
    }

    private fun wrap(text: String, paint: Paint, width: Float): List<String> {
        if (text.isEmpty()) return listOf("")
        if (paint.measureText(text) <= width) return listOf(text)
        val words = text.split(' ')
        val lines = ArrayList<String>()
        var cur = StringBuilder()
        for (word in words) {
            val trial = if (cur.isEmpty()) word else "$cur $word"
            if (paint.measureText(trial) <= width) {
                if (cur.isEmpty()) cur.append(word) else cur.append(' ').append(word)
            } else {
                if (cur.isNotEmpty()) lines += cur.toString()
                cur = StringBuilder(word)
            }
        }
        if (cur.isNotEmpty()) lines += cur.toString()
        return if (lines.isEmpty()) listOf(text) else lines
    }

    private fun paints(): Map<Style, Paint> = mapOf(
        Style.TITLE to paint(WHITE, 22f, true),
        Style.SUBTITLE to paint(BLUE, 11f, true, letter = 1.4f),
        Style.SECTION to paint(BLUE, 11f, true, letter = 1.1f),
        Style.BODY to paint(WHITE, 10f, true),
        Style.MUTED to paint(MUTED, 8.5f, false),
        Style.MONO to paint(WHITE, 8.5f, true, mono = true),
        Style.FOOTNOTE to paint(MUTED, 8f, false),
    )

    private fun paint(color: Int, size: Float, bold: Boolean, mono: Boolean = false, letter: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = when {
                mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                mono -> Typeface.MONOSPACE
                bold -> Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                else -> Typeface.DEFAULT
            }
            letterSpacing = letter / size
        }

    private fun formatLocal(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date(ms))

    private fun num(value: Float?, pattern: String): String =
        value?.takeIf { !it.isNaN() }?.let { String.format(Locale.US, pattern, it) } ?: "—"

    private fun trio(min: Float?, avg: Float?, max: Float?, unit: String): String {
        if (min == null && avg == null && max == null) return "—"
        return "min " + num(min, "%.1f") + "   avg " + num(avg, "%.1f") + "   max " + num(max, "%.1f") + " " + unit
    }

    // Keep a UTC helper available for tests that want a zone-stable stamp in JSON only.
    internal fun formatUtc(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(ms))
}
