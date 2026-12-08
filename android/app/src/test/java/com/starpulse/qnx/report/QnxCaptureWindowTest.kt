package com.starpulse.qnx.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.net.ServerSocket

/**
 * The Drive Report must get the END of its drive session from QNX /capture, not the first
 * 8 MB of the whole capture file (the "17-minute" cutoff).
 */
class QnxCaptureWindowTest {

    @Test
    fun captureQuery_padsSessionWindow() {
        assertEquals("?from_ms=95000&to_ms=205000", QnxCaptureClient.captureQuery(100_000, 200_000))
        assertEquals("?from_ms=0&to_ms=6000", QnxCaptureClient.captureQuery(1_000, 1_000))
        assertEquals("", QnxCaptureClient.captureQuery(null, 5))
        assertEquals("", QnxCaptureClient.captureQuery(5, null))
    }

    @Test
    fun dropPartialFirstLine_onlyWhenBodyStartsMidLine() {
        assertEquals("{\"a\":1}\n", QnxCaptureClient.dropPartialFirstLine("{\"a\":1}\n"))
        assertEquals("{\"b\":2}\n", QnxCaptureClient.dropPartialFirstLine("xxx\"unix_ms\":1}\n{\"b\":2}\n"))
        assertEquals("", QnxCaptureClient.dropPartialFirstLine("no newline"))
    }

    @Test
    fun newServer_asksForSessionWindowAndItsTail_andKeepsTheEnd() {
        val lines = (0 until 6_000).map { line(1_000_000L + it * 250L) }
        val server = CaptureServer(selectSupported = true, file = lines)
        try {
            val start = 1_000_000L + 1_000 * 250L
            val end = 1_000_000L + 5_999 * 250L
            val r = QnxCaptureClient.fetch("127.0.0.1", port = server.port, sessionStartMs = start, sessionEndMs = end)
            val req = server.captureRequests.single()
            assertTrue(req.requestLine, req.requestLine.contains("/capture?from_ms=${start - 5_000}&to_ms=${end + 5_000} "))
            assertEquals("bytes=-8000000", req.range)
            val got = r.captureJsonl!!.lines().filter { it.isNotBlank() }.map { it + "\n" }
            // Body is capped, starts on a whole line, and ends with the last line of the session.
            assertTrue(r.captureJsonl!!.toByteArray().size <= 8_000_000)
            assertTrue(got.first().startsWith("{"))
            assertEquals(lines.last(), got.last())
            assertTrue("end kept, start dropped", !got.contains(lines[1_000]))
        } finally {
            server.stop()
        }
    }

    @Test
    fun oldServer_ignoresSelection_behavesAsBefore() {
        val lines = (0 until 6_000).map { line(1_000_000L + it * 250L) }
        val server = CaptureServer(selectSupported = false, file = lines)
        try {
            val r = QnxCaptureClient.fetch(
                "127.0.0.1", port = server.port,
                sessionStartMs = 1_000_000L, sessionEndMs = 1_000_000L + 5_999 * 250L,
            )
            val got = r.captureJsonl!!.lines().filter { it.isNotBlank() }.map { it + "\n" }
            assertEquals(lines.first(), got.first())
            assertTrue(r.captureJsonl!!.toByteArray().size <= 8_000_000)
        } finally {
            server.stop()
        }
    }

    @Test
    fun noSession_sendsPlainCaptureRequest() {
        val server = CaptureServer(selectSupported = true, file = listOf(line(5)))
        try {
            val r = QnxCaptureClient.fetch("127.0.0.1", port = server.port)
            val req = server.captureRequests.single()
            assertTrue(req.requestLine, req.requestLine.contains("/capture "))
            assertNull(req.range)
            assertEquals(line(5).trim(), r.captureJsonl!!.trim())
        } finally {
            server.stop()
        }
    }

    private fun line(t: Long): String =
        "{\"capture\":\"starpulse_drive\",\"unix_ms\":$t,\"tick\":1,\"pad\":\"" + "x".repeat(1_900) + "\"}\n"

    private data class Req(val requestLine: String, val range: String?)

    /** Serves /health and /capture. Mimics new outage_monitor (window + suffix range) or an old one. */
    private class CaptureServer(private val selectSupported: Boolean, private val file: List<String>) {
        private val server = ServerSocket(0)
        val port: Int = server.localPort
        val captureRequests = java.util.Collections.synchronizedList(ArrayList<Req>())

        init {
            Thread({
                while (!server.isClosed) {
                    val sock = try { server.accept() } catch (_: Exception) { break }
                    Thread({
                        try {
                            sock.use { s ->
                                val reader = s.getInputStream().bufferedReader()
                                val requestLine = reader.readLine() ?: return@Thread
                                var range: String? = null
                                while (true) {
                                    val h = reader.readLine() ?: break
                                    if (h.isEmpty()) break
                                    if (h.startsWith("Range:", ignoreCase = true)) range = h.substringAfter(":").trim()
                                }
                                val out = s.getOutputStream()
                                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                                when {
                                    path.startsWith("/health") -> respond(out, 200, null, false, "ok")
                                    path.startsWith("/capture") -> {
                                        captureRequests += Req(requestLine, range)
                                        if (!selectSupported) {
                                            respond(out, 200, null, false, file.joinToString(""))
                                        } else {
                                            val q = path.substringAfter("?", "")
                                            val from = Regex("from_ms=(\\d+)").find(q)?.groupValues?.get(1)?.toLong()
                                            val to = Regex("to_ms=(\\d+)").find(q)?.groupValues?.get(1)?.toLong()
                                            val sel = file.filter { l ->
                                                val t = Regex("\"unix_ms\":(\\d+)").find(l)!!.groupValues[1].toLong()
                                                (from == null || t >= from) && (to == null || t <= to)
                                            }.toMutableList()
                                            val tail = range?.removePrefix("bytes=-")?.toLongOrNull()
                                            var dropped = false
                                            if (tail != null) {
                                                var bytes = sel.sumOf { it.toByteArray().size.toLong() }
                                                while (bytes > tail && sel.size > 1) {
                                                    bytes -= sel.removeAt(0).toByteArray().size
                                                    dropped = true
                                                }
                                            }
                                            respond(out, if (dropped) 206 else 200, "1", dropped, sel.joinToString(""))
                                        }
                                    }
                                    else -> respond(out, 404, null, false, "")
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }).apply { isDaemon = true; start() }
                }
            }).apply { isDaemon = true; start() }
        }

        fun stop() { runCatching { server.close() } }

        private fun respond(out: OutputStream, status: Int, select: String?, partial: Boolean, body: String) {
            val b = body.toByteArray()
            val h = StringBuilder("HTTP/1.1 $status X\r\nContent-Type: application/x-ndjson\r\n")
            if (select != null) h.append("X-StarPulse-Capture-Select: $select\r\n")
            if (partial) h.append("Content-Range: bytes 0-0/1\r\n")
            h.append("Content-Length: ${b.size}\r\nConnection: close\r\n\r\n")
            out.write(h.toString().toByteArray())
            out.write(b)
            out.flush()
        }
    }
}
