package dev.clumsydroid.vpn.transport

import dev.clumsydroid.vpn.transport.protocol.IP4Header
import dev.clumsydroid.vpn.transport.protocol.TransportHeader

class Packet(var ipHeader: IP4Header, var transportHeader: TransportHeader, var buffer: ByteArray) {
}