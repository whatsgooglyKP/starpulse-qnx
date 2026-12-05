package com.starpulse.qnx.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException

/** A laptop relay that answered the discovery probe. */
data class DiscoveredBridge(
    /** Address to use as the QNX bridge host: the source address of the relay's reply. */
    val host: String,
    val httpPort: Int,
    val udpPort: Int,
    /** The address the relay says it used to reply (should equal [host]). */
    val advertisedIp: String?,
)

/**
 * Finds `scripts/laptop_relay.py` on the local Wi-Fi without typing an IP.
 *
 * The phone sends `STARPULSE_DISCOVER 1` as a UDP broadcast to port [DISCOVERY_PORT]
 * (255.255.255.255 and the Wi-Fi subnet's directed broadcast). The relay replies by
 * unicast with a small JSON document. The reply's SOURCE address is the laptop's
 * address on this Wi-Fi (e.g. 192.168.1.241 on Starlink), so VirtualBox / Hyper-V
 * adapters (192.168.56.1, 172.x) are never picked. A Wi-Fi multicast lock is held
 * during the probe because some Wi-Fi drivers filter broadcast traffic otherwise.
 */
object BridgeDiscovery {
    const val DISCOVERY_PORT = 9203
    const val PROBE = "STARPULSE_DISCOVER 1"
    const val SERVICE = "starpulse_laptop_relay"

    /** Parses the relay's reply; null for anything that is not a StarPulse relay. */
    fun parseReply(data: ByteArray, length: Int, sourceIp: String): DiscoveredBridge? {
        val text = runCatching { String(data, 0, length, Charsets.UTF_8) }.getOrNull() ?: return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optString("service") != SERVICE) return null
        if (sourceIp.isBlank() || sourceIp.startsWith("127.")) return null
        return DiscoveredBridge(
            host = sourceIp,
            httpPort = o.optInt("http_port", QnxStarlinkClient.STARLINK_HTTP_PORT),
            udpPort = o.optInt("udp_port", 9201),
            advertisedIp = o.optString("ip").takeIf { it.isNotBlank() },
        )
    }

    /** Broadcasts the probe and returns the first relay that answers within [timeoutMs]; blocking. */
    fun discover(context: Context, timeoutMs: Int = 2_500): DiscoveredBridge? {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching { wifi?.createMulticastLock("starpulse-discovery")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 400
                val payload = PROBE.toByteArray(Charsets.UTF_8)
                val targets = broadcastTargets(context)
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(2048)
                var nextSend = 0L
                while (System.currentTimeMillis() < deadline) {
                    val now = System.currentTimeMillis()
                    if (now >= nextSend) {
                        for (t in targets) runCatching { sock.send(DatagramPacket(payload, payload.size, t, DISCOVERY_PORT)) }
                        nextSend = now + 800
                    }
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val src = pkt.address?.hostAddress ?: continue
                    parseReply(pkt.data, pkt.length, src)?.let { return it }
                }
            }
        } catch (_: Exception) {
            // No Wi-Fi / airplane mode: nothing to find.
        } finally {
            runCatching { lock?.release() }
        }
        return null
    }

    private fun broadcastTargets(context: Context): List<InetAddress> {
        val out = linkedSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                for (la in lp.linkAddresses) {
                    val a = la.address as? Inet4Address ?: continue
                    directedBroadcast(a.address, la.prefixLength)?.let { out += InetAddress.getByAddress(it) }
                }
            }
        }
        return out.toList()
    }

    /** e.g. 192.168.1.37/24 -> 192.168.1.255. */
    fun directedBroadcast(addr: ByteArray, prefix: Int): ByteArray? {
        if (addr.size != 4 || prefix !in 1..30) return null
        val ip = addr.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val bc = (ip and mask) or (mask.inv() and 0xFFFFFFFFL)
        return byteArrayOf((bc shr 24).toByte(), (bc shr 16).toByte(), (bc shr 8).toByte(), bc.toByte())
    }
}
