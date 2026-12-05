package com.starpulse.qnx.network

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BridgeDiscoveryTest {

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

    @Test
    fun parsesRelayReply_usingReplySourceAddress() {
        val reply = bytes("""{"service":"starpulse_laptop_relay","ip":"192.168.1.241","http_port":9202,"udp_port":9201}""")
        val b = BridgeDiscovery.parseReply(reply, reply.size, "192.168.1.241")!!
        assertEquals("192.168.1.241", b.host)
        assertEquals(9202, b.httpPort)
        assertEquals(9201, b.udpPort)
        assertEquals("192.168.1.241", b.advertisedIp)
    }

    @Test
    fun ignoresOtherTrafficAndLoopback() {
        val other = bytes("""{"service":"something_else"}""")
        assertNull(BridgeDiscovery.parseReply(other, other.size, "192.168.1.10"))
        val junk = bytes("STARPULSE_DISCOVER 1")
        assertNull(BridgeDiscovery.parseReply(junk, junk.size, "192.168.1.10"))
        val ok = bytes("""{"service":"starpulse_laptop_relay"}""")
        assertNull(BridgeDiscovery.parseReply(ok, ok.size, "127.0.0.1"))
    }

    @Test
    fun directedBroadcast() {
        assertArrayEquals(
            byteArrayOf(192.toByte(), 168.toByte(), 1, 255.toByte()),
            BridgeDiscovery.directedBroadcast(byteArrayOf(192.toByte(), 168.toByte(), 1, 37), 24),
        )
        assertArrayEquals(
            byteArrayOf(10, 0, 3, 255.toByte()),
            BridgeDiscovery.directedBroadcast(byteArrayOf(10, 0, 2, 15), 23),
        )
        assertNull(BridgeDiscovery.directedBroadcast(byteArrayOf(10, 0, 2, 15), 32))
    }
}
