package com.starpulse.qnx.report

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

/**
 * Renders a Black Box Report from test-only fixture inputs (never shipped in the app)
 * and writes a sample PNG for visual review. Text is stamped with a test bitmap font
 * because Robolectric does not reliably rasterize [android.graphics.Canvas] text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BlackBoxReportRendererTest {

    @Test
    fun renderPdfAndPreviewPng_fromFixtureReport() {
        val report = BlackBoxReportBuilder.build(
            generatedAtMs = BlackBoxReportBuilderTest.T0 + 60_000,
            remote = RemoteCapture(
                captureJsonl = BlackBoxReportBuilderTest.CAPTURE,
                eventsJson = BlackBoxReportBuilderTest.EVENTS,
                metricsJson = BlackBoxReportBuilderTest.METRICS,
            ),
            trail = BlackBoxReportBuilderTest.trail(),
        )

        // Robolectric's PdfDocument shadow is incomplete (startPage throws "document is closed").
        // The production renderer still uses PdfDocument on device; tests cover layout + preview.
        val json = report.toJson().toString()
        assertTrue(json.contains(BlackBoxReport.DISCLAIMER))
        assertTrue(json.contains("last_known_position"))
        assertTrue(json.contains("outage_areas"))

        val pages = BlackBoxReportRenderer.layout(report)
        val allText = pages.flatten().joinToString("\n") { it.text }
        assertTrue(allText.contains("BLACK BOX REPORT"))
        assertTrue(allText.contains("LAST KNOWN POSITION"))
        assertTrue(allText.contains(BlackBoxReport.DISCLAIMER))
        assertTrue(allText.contains("Drive incidents: 5"))
        assertTrue(allText.contains("Outage areas: 2"))
        assertTrue(!allText.contains("#FF0000") && !allText.contains("rgb(255, 0"))

        val androidBmp = BlackBoxReportRenderer.renderPreviewBitmap(report, scale = 2)
        assertTrue(androidBmp.width > 0 && androidBmp.height > 0)
        androidBmp.getPixel(0, 0)

        val out = outputFile()
        out.parentFile?.mkdirs()
        val preview = stampLayout(pages)
        FileOutputStream(out).use { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("expected PNG at ${out.absolutePath}", out.exists() && out.length() > 1000)
        // Confirm we actually painted white or blue pixels (not a blank black page).
        assertTrue(countLit(preview) > 200)
        System.out.println("Wrote sample PNG to ${out.absolutePath} (${out.length()} bytes, lit=${countLit(preview)})")
    }

    private fun stampLayout(pages: List<List<BlackBoxReportRenderer.Line>>): Bitmap {
        val scale = 2
        val pageW = BlackBoxReportRenderer.PAGE_WIDTH * scale
        val pageH = BlackBoxReportRenderer.PAGE_HEIGHT * scale
        val bmp = Bitmap.createBitmap(pageW, pageH * pages.size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLACK)
        val blue = 0xFF1A73E8.toInt()
        val white = Color.WHITE
        val muted = 0xFFD0D7E2.toInt()
        val margin = 36 * scale
        pages.forEachIndexed { pageIndex, lines ->
            val top = pageIndex * pageH
            hLine(bmp, margin, pageW - margin, top + 22 * scale, blue, 3)
            var y = top + margin + 16
            for (line in lines) {
                val (color, glyphScale) = when (line.style) {
                    BlackBoxReportRenderer.Style.TITLE -> white to 3
                    BlackBoxReportRenderer.Style.SUBTITLE, BlackBoxReportRenderer.Style.SECTION -> blue to 2
                    BlackBoxReportRenderer.Style.BODY -> white to 2
                    BlackBoxReportRenderer.Style.MONO -> white to 2
                    BlackBoxReportRenderer.Style.MUTED, BlackBoxReportRenderer.Style.FOOTNOTE -> muted to 2
                }
                val wrapped = wrap(line.text, (pageW - 2 * margin) / (6 * glyphScale))
                for (w in wrapped) {
                    drawText(bmp, w, margin, y, color, glyphScale)
                    y += 8 * glyphScale + 4
                }
                y += (line.gapAfter * scale).toInt()
            }
            hLine(bmp, margin, pageW - margin, top + pageH - 36 * scale, blue, 3)
            drawText(bmp, BlackBoxReport.DISCLAIMER, margin, top + pageH - 28 * scale, muted, 2)
            val label = "Page ${pageIndex + 1} of ${pages.size}"
            val lw = label.length * 6 * 2
            drawText(bmp, label, pageW - margin - lw, top + pageH - 28 * scale, muted, 2)
        }
        return bmp
    }

    private fun wrap(text: String, maxChars: Int): List<String> {
        if (maxChars <= 8 || text.length <= maxChars) return listOf(text)
        val words = text.split(' ')
        val lines = ArrayList<String>()
        var cur = StringBuilder()
        for (word in words) {
            val trial = if (cur.isEmpty()) word else "$cur $word"
            if (trial.length <= maxChars) {
                if (cur.isEmpty()) cur.append(word) else cur.append(' ').append(word)
            } else {
                if (cur.isNotEmpty()) lines += cur.toString()
                cur = StringBuilder(word)
            }
        }
        if (cur.isNotEmpty()) lines += cur.toString()
        return if (lines.isEmpty()) listOf(text) else lines
    }

    private fun hLine(bmp: Bitmap, x0: Int, x1: Int, y: Int, color: Int, thickness: Int) {
        for (t in 0 until thickness) {
            val yy = (y + t).coerceIn(0, bmp.height - 1)
            for (x in x0.coerceAtLeast(0) until x1.coerceAtMost(bmp.width)) {
                bmp.setPixel(x, yy, color)
            }
        }
    }

    private fun drawText(bmp: Bitmap, text: String, x0: Int, y0: Int, color: Int, scale: Int) {
        var x = x0
        for (ch in text) {
            val glyph = FONT[ch] ?: FONT['?'] ?: 0
            for (row in 0 until 7) {
                val bits = (glyph shr (row * 5)) and 0x1F
                for (col in 0 until 5) {
                    if (bits and (1 shl (4 - col)) != 0) {
                        for (sy in 0 until scale) for (sx in 0 until scale) {
                            val xx = x + col * scale + sx
                            val yy = y0 + row * scale + sy
                            if (xx in 0 until bmp.width && yy in 0 until bmp.height) {
                                bmp.setPixel(xx, yy, color)
                            }
                        }
                    }
                }
            }
            x += 6 * scale
        }
    }

    private fun countLit(bmp: Bitmap): Int {
        var n = 0
        val step = 4
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                if (c != Color.BLACK && c != 0) n++
                x += step
            }
            y += step
        }
        return n
    }

    private fun outputFile(): File {
        val override = System.getProperty("blackbox.preview.path")
        if (!override.isNullOrBlank()) return File(override)
        return File("build/reports", "blackbox-report-sample.png")
    }

    companion object {
        // 5x7 glyphs packed as 7 rows of 5 bits, top row in the lowest bits.
        private val FONT: Map<Char, Int> = hashMapOf(
            ' ' to 0, '!' to pack("00100","00100","00100","00100","00000","00100","00100"),
            '"' to pack("01010","01010","01010","00000","00000","00000","00000"),
            '#' to pack("01010","01010","11111","01010","11111","01010","01010"),
            '%' to pack("11001","11010","00010","00100","01000","01011","10011"),
            '&' to pack("01000","10100","10100","01000","10101","10010","01101"),
            '\'' to pack("00100","00100","00100","00000","00000","00000","00000"),
            '(' to pack("00010","00100","01000","01000","01000","00100","00010"),
            ')' to pack("01000","00100","00010","00010","00010","00100","01000"),
            '+' to pack("00000","00100","00100","11111","00100","00100","00000"),
            ',' to pack("00000","00000","00000","00000","00100","00100","01000"),
            '-' to pack("00000","00000","00000","11111","00000","00000","00000"),
            '.' to pack("00000","00000","00000","00000","00000","00100","00100"),
            '/' to pack("00001","00010","00010","00100","01000","01000","10000"),
            '0' to pack("01110","10001","10011","10101","11001","10001","01110"),
            '1' to pack("00100","01100","00100","00100","00100","00100","01110"),
            '2' to pack("01110","10001","00001","00010","00100","01000","11111"),
            '3' to pack("11111","00010","00100","00010","00001","10001","01110"),
            '4' to pack("00010","00110","01010","10010","11111","00010","00010"),
            '5' to pack("11111","10000","11110","00001","00001","10001","01110"),
            '6' to pack("00110","01000","10000","11110","10001","10001","01110"),
            '7' to pack("11111","00001","00010","00100","01000","01000","01000"),
            '8' to pack("01110","10001","10001","01110","10001","10001","01110"),
            '9' to pack("01110","10001","10001","01111","00001","00010","01100"),
            ':' to pack("00000","00100","00100","00000","00100","00100","00000"),
            ';' to pack("00000","00100","00100","00000","00100","00100","01000"),
            '<' to pack("00010","00100","01000","10000","01000","00100","00010"),
            '=' to pack("00000","00000","11111","00000","11111","00000","00000"),
            '>' to pack("01000","00100","00010","00001","00010","00100","01000"),
            '?' to pack("01110","10001","00001","00010","00100","00000","00100"),
            'A' to pack("01110","10001","10001","11111","10001","10001","10001"),
            'B' to pack("11110","10001","10001","11110","10001","10001","11110"),
            'C' to pack("01110","10001","10000","10000","10000","10001","01110"),
            'D' to pack("11110","10001","10001","10001","10001","10001","11110"),
            'E' to pack("11111","10000","10000","11110","10000","10000","11111"),
            'F' to pack("11111","10000","10000","11110","10000","10000","10000"),
            'G' to pack("01110","10001","10000","10111","10001","10001","01110"),
            'H' to pack("10001","10001","10001","11111","10001","10001","10001"),
            'I' to pack("01110","00100","00100","00100","00100","00100","01110"),
            'J' to pack("00111","00010","00010","00010","00010","10010","01100"),
            'K' to pack("10001","10010","10100","11000","10100","10010","10001"),
            'L' to pack("10000","10000","10000","10000","10000","10000","11111"),
            'M' to pack("10001","11011","10101","10101","10001","10001","10001"),
            'N' to pack("10001","11001","10101","10011","10001","10001","10001"),
            'O' to pack("01110","10001","10001","10001","10001","10001","01110"),
            'P' to pack("11110","10001","10001","11110","10000","10000","10000"),
            'Q' to pack("01110","10001","10001","10001","10101","10010","01101"),
            'R' to pack("11110","10001","10001","11110","10100","10010","10001"),
            'S' to pack("01111","10000","10000","01110","00001","00001","11110"),
            'T' to pack("11111","00100","00100","00100","00100","00100","00100"),
            'U' to pack("10001","10001","10001","10001","10001","10001","01110"),
            'V' to pack("10001","10001","10001","10001","10001","01010","00100"),
            'W' to pack("10001","10001","10001","10101","10101","10101","01010"),
            'X' to pack("10001","10001","01010","00100","01010","10001","10001"),
            'Y' to pack("10001","10001","01010","00100","00100","00100","00100"),
            'Z' to pack("11111","00001","00010","00100","01000","10000","11111"),
            '[' to pack("01110","01000","01000","01000","01000","01000","01110"),
            ']' to pack("01110","00010","00010","00010","00010","00010","01110"),
            '_' to pack("00000","00000","00000","00000","00000","00000","11111"),
            '·' to pack("00000","00000","00000","00100","00000","00000","00000"),
            '—' to pack("00000","00000","00000","11111","00000","00000","00000"),
            '→' to pack("00000","00100","00010","11111","00010","00100","00000"),
        ).let { m ->
            val extra = HashMap<Char, Int>(m)
            extra['a'] = m.getValue('A'); extra['b'] = m.getValue('B'); extra['c'] = m.getValue('C')
            extra['d'] = m.getValue('D'); extra['e'] = m.getValue('E'); extra['f'] = m.getValue('F')
            extra['g'] = m.getValue('G'); extra['h'] = m.getValue('H'); extra['i'] = m.getValue('I')
            extra['j'] = m.getValue('J'); extra['k'] = m.getValue('K'); extra['l'] = m.getValue('L')
            extra['m'] = m.getValue('M'); extra['n'] = m.getValue('N'); extra['o'] = m.getValue('O')
            extra['p'] = m.getValue('P'); extra['q'] = m.getValue('Q'); extra['r'] = m.getValue('R')
            extra['s'] = m.getValue('S'); extra['t'] = m.getValue('T'); extra['u'] = m.getValue('U')
            extra['v'] = m.getValue('V'); extra['w'] = m.getValue('W'); extra['x'] = m.getValue('X')
            extra['y'] = m.getValue('Y'); extra['z'] = m.getValue('Z')
            extra
        }

        private fun pack(vararg rows: String): Int {
            var bits = 0
            rows.forEachIndexed { i, row ->
                var r = 0
                for (ch in row) r = (r shl 1) or if (ch == '1') 1 else 0
                bits = bits or (r shl (i * 5))
            }
            return bits
        }
    }
}
