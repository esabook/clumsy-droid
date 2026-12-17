package dev.clumsydroid.vpn.transport

import dev.clumsydroid.vpn.transport.protocol.IPHeader
import dev.clumsydroid.vpn.transport.protocol.TransportHeader

class Packet(var ipHeader: IPHeader, var transportHeader: TransportHeader, var buffer: ByteArray) {
}