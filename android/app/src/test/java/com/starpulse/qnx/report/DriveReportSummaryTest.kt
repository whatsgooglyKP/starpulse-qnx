package com.starpulse.qnx.report

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/** Payload built from the labeled TEST report (test-only fixture; never shipped). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveReportSummaryTest {

    private val report by lazy { DriveReportRenderTest.buildTestReport(roadNamer = null) }

    @Test
    fun payload_isSingleLine_bounded_andCarriesWhatTheDashboardDraws() {
        val bytes = DriveReportSummary.payload(report)
        assertTrue("payload ${bytes.size} B", bytes.size <= DriveReportSummary.MAX_BYTES)
        val text = String(bytes, Charsets.UTF_8)
        assertFalse(text.contains('\n') || text.contains('\r'))
        val o = JSONObject(text)
        assertEquals("sess-" + report.sessionStartMs, o.getString("id"))
        assertEquals(DriveReport.TITLE, o.getString("title"))
        assertTrue(o.getLong("start_ms") in 1_000_000_000_000L..o.getLong("stop_ms"))
        assertTrue(o.getString("start_et").contains("EST") || o.getString("start_et").contains("EDT"))
        assertEquals(report.drops.size, o.getInt("drop_count"))
        assertEquals(report.connectedPct!!, o.getDouble("connected_pct"), 0.06)
        assertEquals(report.summary.distanceMiles!!, o.getDouble("distance_mi"), 0.006)
        assertTrue(o.getJSONArray("route").length() in 2..DriveReportSummary.MAX_ROUTE_POINTS)
        val worst = o.getJSONObject("worst")
        assertEquals(report.worst!!.score, worst.getDouble("score"), 0.5)
        assertTrue(worst.getJSONArray("points").length() in 2..DriveReportSummary.MAX_WORST_POINTS)
        assertEquals(report.whereNext.first().text, o.getJSONArray("where_next").getJSONObject(0).getString("text"))
        assertTrue(o.getJSONArray("findings").length() in 1..DriveReportSummary.MAX_FINDINGS)
        assertEquals("TEST DATA — not a real drive", o.getString("data_label"))
    }

    @Test
    fun downsample_keepsEndpointsAndBound() {
        val pts = (0 until 5000).map { LatLon(28.0 + it * 1e-4, -81.0) }
        val d = DriveReportSummary.downsample(pts, 300)
        assertEquals(300, d.size)
        assertEquals(pts.first(), d.first())
        assertEquals(pts.last(), d.last())
        assertEquals(pts, DriveReportSummary.downsample(pts, 10_000))
    }

    @Test
    fun post_sendsJsonToReportsPath_andFailsSoftWhenUnreachable() {
        val seen = AtomicReference<Triple<String, String, String>>()
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val th = Thread {
            server.accept().use { sock ->
                val inp = sock.getInputStream()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(inp.read().toChar())
                val h = head.toString()
                val len = Regex("(?i)content-length: (\\d+)").find(h)!!.groupValues[1].toInt()
                val body = ByteArray(len)
                var n = 0
                while (n < len) n += inp.read(body, n, len - n)
                val ct = Regex("(?i)content-type: ([^\\r]+)").find(h)?.groupValues?.get(1) ?: ""
                seen.set(Triple(h.substringBefore(" "), ct, body.toString(Charsets.UTF_8)))
                sock.getOutputStream().write(
                    "HTTP/1.1 201 Created\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"ok\":true}".toByteArray(),
                )
            }
        }
        th.start()
        try {
            val body = DriveReportSummary.payload(report)
            val r = ReportPoster.post("127.0.0.1", body, server.localPort)
            assertEquals(PostResult.Added, r)
            th.join(2000)
            assertEquals("POST", seen.get().first)
            assertEquals("application/json", seen.get().second)
            assertEquals(String(body, Charsets.UTF_8), seen.get().third)
        } finally {
            server.close()
        }
        val failed = ReportPoster.post("127.0.0.1", "{}".toByteArray(), 1)
        assertTrue(failed is PostResult.Failed)
        assertTrue(failed.note()!!.startsWith("Report saved, but"))
    }
}
