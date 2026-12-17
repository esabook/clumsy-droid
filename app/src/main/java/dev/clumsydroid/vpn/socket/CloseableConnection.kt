package dev.clumsydroid.vpn.socket

import dev.clumsydroid.vpn.Connection

interface CloseableConnection {
    /**
     * 关闭连接
     */
    fun closeConnection(connection: Connection)
}