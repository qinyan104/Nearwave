package com.hx.phonesync.discovery

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Quiet, on-demand UDP LAN discovery for home WiFi (non-hotspot).
 *
 * Only sends 1-2 small anonymous probes when explicitly invoked (never loops in background).
 * Security is still enforced solely by mTLS 1.3 certificate pinning.
 */
object LanDiscoveryClient {
    const val DISCOVERY_PORT = 48194
    private const val DISCOVER_PREFIX = "PHONESYNC_DISCOVER_V1 "
    private const val RESPONSE_PREFIX = "PHONESYNC_HERE_V1 "

    fun discoverPcIp(localDeviceId: String, timeoutMs: Int = 1200): String? {
        if (localDeviceId.isBlank()) return null
        return runCatching {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = timeoutMs

                val payload = "$DISCOVER_PREFIX$localDeviceId".toByteArray(Charsets.UTF_8)
                val bcast = InetAddress.getByName("255.255.255.255")
                sock.send(DatagramPacket(payload, payload.size, bcast, DISCOVERY_PORT))

                val buf = ByteArray(256)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    return null
                }
                val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8).trim()
                if (!text.startsWith(RESPONSE_PREFIX)) return null
                pkt.address?.hostAddress?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }
}
