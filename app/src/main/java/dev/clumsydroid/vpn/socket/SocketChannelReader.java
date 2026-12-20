package dev.clumsydroid.vpn.socket;

import androidx.annotation.NonNull;

import android.util.Log;

import dev.clumsydroid.vpn.Connection;
import dev.clumsydroid.vpn.TagKt;
import dev.clumsydroid.vpn.TcpSender;
import dev.clumsydroid.vpn.transport.protocol.IPHeader;
import dev.clumsydroid.vpn.transport.protocol.TCPHeader;
import dev.clumsydroid.vpn.transport.protocol.TCPPacketFactory;
import dev.clumsydroid.vpn.transport.protocol.UDPPacketFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.NotYetConnectedException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.channels.spi.AbstractSelectableChannel;


/**
 * Takes a session, and reads all available upstream data back into it.
 * Used by the NIO thread, and run synchronously as part of that non-blocking loop.
 */
class SocketChannelReader {

    private final String TAG = TagKt.getTAG(this);

    private final ClientPacketWriter writer;
    /** One read buffer for every connection: only the NIO thread reads. */
    private final ByteBuffer readBuffer = ByteBuffer.allocate(Constant.MAX_RECEIVE_BUFFER_SIZE);

    public SocketChannelReader(ClientPacketWriter writer) {
        this.writer = writer;
    }

    public void read(Connection connection) {
        AbstractSelectableChannel channel = connection.getChannel();

        if (channel instanceof SocketChannel) {
            readTCP(connection);
        } else if (channel instanceof DatagramChannel) {
            readUDP(connection);
        } else {
            return;
        }

        // Resubscribe to reads, so that we're triggered again if more data arrives later; for
        // TCP not after the end of the stream (it would fire at once, for ever) nor while the
        // data held for the app is at its limit.
        if (channel instanceof SocketChannel) {
            TcpSender.INSTANCE.updateReads(connection);
        } else {
            connection.subscribeKey(SelectionKey.OP_READ);
        }

        if (connection.isAbortingConnection()) {
            Log.d(TAG, "removing aborted connection -> " + connection);
            connection.cancelKey();
            if (channel instanceof SocketChannel) {
                try {
                    SocketChannel socketChannel = (SocketChannel) channel;
                    if (socketChannel.isConnected()) {
                        socketChannel.close();
                    }
                } catch (IOException e) {
                    Log.e(TAG, e.toString());
                }
            } else {
                try {
                    DatagramChannel datagramChannel = (DatagramChannel) channel;
                    if (datagramChannel.isConnected()) {
                        datagramChannel.close();
                    }
                } catch (IOException e) {
                    e.printStackTrace();
                }
            }
            connection.closeConnection();
        }
    }

    private void readTCP(@NonNull Connection connection) {
        if (connection.isAbortingConnection()) {
            return;
        }

        SocketChannel channel = (SocketChannel) connection.getChannel();
        ByteBuffer buffer = readBuffer;
        buffer.clear();
        int len;

        if (connection.getUpEof()) {
            return;
        }
        try {
            do {
                if (connection.bufferedCount() >= TcpSender.MAX_BUFFER) {
                    break; // the app is behind: the socket's own buffer and the server wait
                }
                len = channel.read(buffer);
                if (len > 0) { //-1 mean it reach the end of stream
                    connection.setLastSeen(System.currentTimeMillis());
                    sendToRequester(buffer, len, connection);
                    buffer.clear();
                } else if (len == -1) {
                    // The server is done sending. The app may still be (half-close): the
                    // session stays until it closes too, then afterClientData ends it.
                    Log.d(TAG, "server done: " + connection);
                    connection.setUpEof(true);
                    TcpSender.INSTANCE.pump(connection, writer); // the FIN, after the data
                    connection.afterClientData();
                }
            } while (len > 0);
        } catch (NotYetConnectedException e) {
            Log.e(TAG, "socket not connected");
        } catch (ClosedByInterruptException e) {
            Log.e(TAG, "ClosedByInterruptException reading SocketChannel: " + e.getMessage());
        } catch (ClosedChannelException e) {
            Log.e(TAG, "ClosedChannelException reading SocketChannel: " + e.getMessage());
        } catch (IOException e) {
            Log.e(TAG, "Error reading data from SocketChannel: " + e.getMessage());
            connection.setAbortingConnection(true);
        }
    }

    private void sendToRequester(ByteBuffer buffer, int dataSize, @NonNull Connection connection) {
        connection.addReceivedData(buffer.array(), 0, dataSize);
        TcpSender.INSTANCE.pump(connection, writer);
    }

    private void readUDP(Connection connection) {
        DatagramChannel channel = (DatagramChannel) connection.getChannel();
        ByteBuffer buffer = ByteBuffer.allocate(Constant.MAX_RECEIVE_BUFFER_SIZE);
        int len;

        try {
            do {
                if (connection.isAbortingConnection()) {
                    break;
                }

                len = channel.read(buffer);
                if (len > 0) {
                    buffer.limit(len);
                    buffer.flip();

                    //create UDP packet
                    byte[] data = new byte[len];
                    System.arraycopy(buffer.array(), 0, data, 0, len);
                    connection.setLastSeen(System.currentTimeMillis());
                    byte[] packetData = UDPPacketFactory.createResponsePacket(
                            connection.getLastIpHeader(), connection.getLastUdpHeader(), data);

                    //write to client
                    writer.write(packetData);

                    buffer.clear();
                }
            } while (len > 0);
        } catch (NotYetConnectedException ex) {
            Log.e(TAG, "failed to read from unconnected UDP socket");
        } catch (IOException e) {
            Log.e(TAG, "Failed to read from UDP socket, aborting connection");
            connection.setAbortingConnection(true);
        }
    }
}
