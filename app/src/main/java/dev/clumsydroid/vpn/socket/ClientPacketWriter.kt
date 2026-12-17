/*
 * Derived from ProxyPin (https://github.com/wanghongenpin/proxypin), Apache-2.0.
 * Changed: packets for the VPN client now go through the inbound impairment pipeline,
 * which owns the queue, the timing and the write to the tunnel.
 */
package dev.clumsydroid.vpn.socket

import dev.clumsydroid.impair.Pipeline

class ClientPacketWriter(private val inbound: Pipeline) {
    companion object {
        private const val MAX_PACKET_LEN = 32767
    }

    fun write(data: ByteArray) {
        if (data.size > MAX_PACKET_LEN) throw Error("Packet too large")
        inbound.submit(data)
    }
}
