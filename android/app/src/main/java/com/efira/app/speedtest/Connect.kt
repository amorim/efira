package com.efira.app.speedtest

import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

/**
 * Connects over TCP to the first of [addresses] that accepts: test servers often listen on one family only (IPv6 in
 * DNS, the server on IPv4). [setup] runs on each socket before connecting.
 */
internal fun connectFirst(sockets: SocketFactory, addresses: List<InetAddress>, port: Int, timeoutMs: Int, setup: (Socket) -> Unit = {}): Socket {
    if (addresses.isEmpty()) throw IOException("no address")
    var last: IOException? = null
    for (address in addresses) {
        val socket = sockets.createSocket()
        try {
            setup(socket)
            socket.connect(InetSocketAddress(address, port), timeoutMs)
            return socket
        } catch (e: IOException) {
            runCatching { socket.close() }
            last = e
        }
    }
    throw last!!
}

/**
 * The most to ask a socket for at once. Up to this much the system reads by way of the stack; for more it allocates and
 * frees a native buffer on every read. An allocator that maps such a block anew each time (hardened ones do) then holds
 * up every thread that touches new memory, the screen's too.
 */
internal const val SOCKET_READ_BYTES = 64 * 1024

/** Target of a UDP-only test: IPv4 first, since a datagram sent where nobody listens gets no answer. */
internal fun udpAddress(addresses: List<InetAddress>, host: String): InetAddress =
    addresses.sortedBy { it is Inet6Address }.firstOrNull() ?: throw IOException("cannot resolve $host")

/**
 * The sockets of a test's phase, each from the moment it is made. [shut] closes them all, which ends whatever waits on
 * one (a connect, the server's hello, a read, a write: a socket is not interrupted otherwise), and closes at once any made
 * after it until [reopen]. Without it a stream caught connecting as the time ran out held the phase's end, and Stop, for
 * its timeouts or longer on a network that had just gone.
 */
internal class SocketGate {
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var shut = false

    fun add(socket: Socket) {
        sockets += socket
        if (shut) close(socket)
    }

    fun remove(socket: Socket) {
        sockets -= socket
    }

    fun shut() {
        shut = true
        sockets.forEach(::close)
    }

    fun reopen() {
        shut = false
    }

    private fun close(socket: Socket) {
        sockets -= socket
        runCatching { socket.close() }
    }
}
