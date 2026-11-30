package com.pixhawk.gcslab.link

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException

/**
 * UDP link. In server mode it binds [LinkConfig.Udp.localPort] and answers the most recent
 * sender; in client mode it sends to the configured remote and accepts replies from anyone.
 */
class UdpLink(private val config: LinkConfig.Udp) : Link {
    private var socket: DatagramSocket? = null
    @Volatile private var peer: SocketAddress? = null
    private val packet = DatagramPacket(ByteArray(4096), 4096)

    override fun open() {
        val s = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            soTimeout = 250
            bind(InetSocketAddress(if (config.remoteHost.isNullOrBlank()) config.localPort else 0))
        }
        socket = s
        if (!config.remoteHost.isNullOrBlank()) {
            peer = InetSocketAddress(InetAddress.getByName(config.remoteHost), config.remotePort)
        }
    }

    override fun read(buffer: ByteArray): Int {
        val s = socket ?: return -1
        return try {
            s.receive(packet)
            if (config.remoteHost.isNullOrBlank()) peer = packet.socketAddress
            val n = minOf(packet.length, buffer.size)
            System.arraycopy(packet.data, packet.offset, buffer, 0, n)
            n
        } catch (_: SocketTimeoutException) {
            0
        } catch (e: IOException) {
            if (s.isClosed) -1 else throw e
        }
    }

    override fun write(data: ByteArray) {
        val s = socket ?: throw IOException("UDP socket closed")
        val target = peer ?: return // nobody has talked to us yet
        s.send(DatagramPacket(data, data.size, target))
    }

    override fun close() {
        socket?.close()
        socket = null
    }
}

/** TCP client link. */
class TcpLink(private val config: LinkConfig.Tcp) : Link {
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val writeLock = Any()

    override fun open() {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(config.host, config.port), 5000)
        s.soTimeout = 250
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()
    }

    override fun read(buffer: ByteArray): Int {
        val inp = input ?: return -1
        return try {
            inp.read(buffer)
        } catch (_: SocketTimeoutException) {
            0
        }
    }

    override fun write(data: ByteArray) {
        val out = output ?: throw IOException("TCP socket closed")
        synchronized(writeLock) { out.write(data); out.flush() }
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null; input = null; output = null
    }
}
