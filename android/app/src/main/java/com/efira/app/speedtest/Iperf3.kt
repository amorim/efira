package com.efira.app.speedtest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import javax.net.SocketFactory
import kotlin.random.Random

/**
 * iPerf result: bit rate over the test, bytes, duration; over UDP also the receiver's jitter, lost datagrams of those
 * counted, and out-of-order ones.
 */
class Iperf3Result(
    val bitsPerSecond: Double,
    val bytes: Long,
    val durationMs: Long,
    val jitterMs: Double? = null,
    val lost: Long? = null,
    val packets: Long? = null,
    val outOfOrder: Long? = null,
)

/**
 * An iPerf3 client (as `iperf3 -c host -p port -t seconds -P streams [-R] [-u] [-b bitrate] [-l length]`): control
 * connection with cookie, parameters as JSON, one data connection per stream (a UDP socket says hello first), the test,
 * then the results exchange. [reverse]: the server sends (download); otherwise the phone sends. [bitrate]: bit/s for
 * all streams together (0: as fast as TCP goes; UDP defaults to iperf's 1 Mbit/s).
 *
 * The result is the receiver's: for a download, what arrived; for an upload, what the server reports receiving (what
 * the phone hands to its sockets runs ahead of the network), or what was sent if the server doesn't report. Over UDP,
 * jitter and loss are measured as iperf3 does (RFC 1889 running jitter, gaps in datagram numbers).
 */
class Iperf3(
    private val sockets: SocketFactory,
    private val resolve: (String) -> List<java.net.InetAddress>,
    private val host: String,
    private val port: Int,
    private val seconds: Int,
    private val streams: Int,
    private val reverse: Boolean,
    /** Also counts every byte moved (a script's data limit). */
    private val moved: AtomicLong? = null,
    private val udp: Boolean = false,
    private val bitrate: Long = 0,
    /** UDP: datagram payload, bytes. */
    private val length: Int = DEFAULT_UDP_LENGTH,
    /** UDP: binds a socket to the tested network. */
    private val bindUdp: (DatagramSocket) -> Unit = {},
) {
    private val rate = if (udp && bitrate <= 0) DEFAULT_UDP_BITRATE else bitrate
    private val block = if (udp) length.coerceIn(MIN_UDP_LENGTH, MAX_UDP_LENGTH) else BLOCK

    /** [onTick]: bit rate over the last second and progress 0…1, about every 200 ms. */
    suspend fun run(onTick: (Double, Float) -> Unit): Iperf3Result = withContext(Dispatchers.IO) {
        val addresses = resolve(host).ifEmpty { throw IOException("cannot resolve $host") }
        val cookie = cookie()
        val control = connectFirst(sockets, addresses, port, CONNECT_TIMEOUT_MS) { it.tcpNoDelay = true; it.soTimeout = SO_TIMEOUT_MS }
        // Streams connect to the same address as the control connection.
        val target = InetSocketAddress(control.inetAddress, port)
        val data = ArrayList<Socket>()
        val datagrams = ArrayList<DatagramSocket>()
        val received = ArrayList<UdpCount>()
        val counted = AtomicLong()
        val measuring = AtomicBoolean(false)
        val stop = AtomicBoolean(false)
        val workers = ArrayList<Thread>()
        var started = 0L
        var ended = 0L
        var server: JsonObject? = null
        try {
            val output = control.getOutputStream()
            val input = DataInputStream(control.getInputStream())
            output.write(cookie)
            output.flush()
            loop@ while (true) {
                currentCoroutineContext().ensureActive()
                when (val state = input.readByte().toInt()) {
                    PARAM_EXCHANGE -> writeJson(output, parameters())
                    CREATE_STREAMS -> repeat(streams) {
                        if (udp) {
                            datagrams += udpConnect(target)
                        } else {
                            val socket = connect(target)
                            socket.getOutputStream().apply { write(cookie); flush() }
                            data += socket
                        }
                    }
                    TEST_START -> Unit
                    TEST_RUNNING -> {
                        started = System.nanoTime()
                        measuring.set(true)
                        val perStream = if (rate > 0) rate / streams else 0L
                        for (socket in data) workers += tcpWorker(socket, counted, measuring, stop, perStream).also { it.start() }
                        for (socket in datagrams) {
                            val count = UdpCount()
                            received += count
                            workers += udpWorker(socket, counted, measuring, stop, perStream, count).also { it.start() }
                        }
                        // The client times the test and ends it, in either direction.
                        ticks(counted, started, onTick)
                        measuring.set(false)
                        ended = System.nanoTime()
                        output.write(TEST_END)
                        output.flush()
                    }
                    EXCHANGE_RESULTS -> {
                        writeJson(output, results(counted.get(), (ended - started) / 1e9, received))
                        server = readJson(input)
                    }
                    DISPLAY_RESULTS -> {
                        output.write(IPERF_DONE)
                        output.flush()
                        break@loop
                    }
                    IPERF_DONE -> break@loop
                    ACCESS_DENIED -> throw IOException("the iPerf3 server is busy")
                    SERVER_ERROR -> throw IOException("the iPerf3 server failed (${runCatching { input.readInt() }.getOrDefault(0)})")
                    SERVER_TERMINATE -> throw IOException("the iPerf3 server ended the test")
                    else -> throw IOException("iPerf3: unknown state $state")
                }
            }
        } finally {
            stop.set(true)
            for (socket in data) runCatching { socket.close() }
            for (socket in datagrams) runCatching { socket.close() }
            runCatching { control.close() }
            for (worker in workers) worker.join(1000)
        }
        if (started == 0L) throw IOException("the iPerf3 test did not start")
        val durationMs = (ended - started) / 1_000_000
        val serverBytes = server?.let(::receivedBytes)
        val bytes = if (!reverse && serverBytes != null && serverBytes > 0) serverBytes else counted.get()
        val bps = if (durationMs > 0) bytes * 8_000.0 / durationMs else 0.0
        if (!udp) return@withContext Iperf3Result(bps, bytes, durationMs)
        if (reverse) {
            // Download: this side's own count.
            val packets = received.sumOf { it.packets }
            Iperf3Result(
                bps, bytes, durationMs,
                jitterMs = received.filter { it.packets > 0 }.map { it.jitter * 1000 }.average().takeIf { !it.isNaN() },
                lost = received.sumOf { it.lost }, packets = packets, outOfOrder = received.sumOf { it.outOfOrder },
            )
        } else {
            // Upload: the server's results.
            val udpStats = server?.let(::udpStats)
            Iperf3Result(bps, bytes, durationMs, udpStats?.jitterMs, udpStats?.lost, udpStats?.packets, udpStats?.outOfOrder)
        }
    }

    private fun connect(target: InetSocketAddress): Socket = sockets.createSocket().apply {
        tcpNoDelay = true
        soTimeout = SO_TIMEOUT_MS
        connect(target, CONNECT_TIMEOUT_MS)
    }

    /** Opens a UDP stream: a socket on the tested network, connected to the server's port, after the hello exchange. */
    private fun udpConnect(target: InetSocketAddress): DatagramSocket {
        val socket = DatagramSocket()
        try {
            bindUdp(socket)
            socket.receiveBufferSize = UDP_BUFFER
            socket.sendBufferSize = UDP_BUFFER
            socket.connect(target)
            socket.soTimeout = UDP_HELLO_MS
            val answer = DatagramPacket(ByteArray(64), 64)
            for (attempt in 1..UDP_HELLO_TRIES) {
                socket.send(DatagramPacket(UDP_CONNECT_MSG, UDP_CONNECT_MSG.size))
                try {
                    socket.receive(answer)
                    if (answer.length >= 4 && isConnectReply(answer.data)) return socket
                } catch (_: SocketTimeoutException) {
                    // Lost in transit: retry.
                }
            }
            throw IOException("no UDP answer from the iPerf3 server")
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    /** One TCP stream: reads (download) or writes noise (upload, at [rate] bit/s if set). */
    private fun tcpWorker(socket: Socket, counted: AtomicLong, measuring: AtomicBoolean, stop: AtomicBoolean, rate: Long): Thread = Thread {
        try {
            if (reverse) {
                val stream: InputStream = socket.getInputStream()
                val buffer = ByteArray(SOCKET_READ_BYTES)
                while (!stop.get()) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (measuring.get()) counted.addAndGet(read.toLong())
                    moved?.addAndGet(read.toLong())
                }
            } else {
                val stream: OutputStream = socket.getOutputStream()
                val noise = Random.nextBytes(BLOCK)
                val pace = Pace(rate)
                while (!stop.get() && measuring.get()) {
                    val size = pace.next(BLOCK, PACED_TCP_PIECE)
                    if (size == 0) continue
                    stream.write(noise, 0, size)
                    pace.sent(size)
                    counted.addAndGet(size.toLong())
                    moved?.addAndGet(size.toLong())
                }
            }
        } catch (_: IOException) {
            // Closed at the end, or by the server.
        }
    }.apply { isDaemon = true }

    /** One UDP stream: sends numbered, timestamped datagrams at its rate, or receives and counts them like iperf3. */
    private fun udpWorker(socket: DatagramSocket, counted: AtomicLong, measuring: AtomicBoolean, stop: AtomicBoolean, rate: Long, count: UdpCount): Thread = Thread {
        try {
            if (reverse) {
                socket.soTimeout = 500
                val packet = DatagramPacket(ByteArray(MAX_UDP_LENGTH + 64), MAX_UDP_LENGTH + 64)
                while (!stop.get()) {
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val size = packet.length
                    if (measuring.get()) counted.addAndGet(size.toLong())
                    moved?.addAndGet(size.toLong())
                    if (size >= 12) count.add(ByteBuffer.wrap(packet.data, 0, size), System.nanoTime())
                }
            } else {
                val payload = ByteArray(block).also { Random.nextBytes(it, 12, block) }
                val header = ByteBuffer.wrap(payload)
                val packet = DatagramPacket(payload, block)
                val pace = Pace(rate)
                var number = 0L
                while (!stop.get() && measuring.get()) {
                    if (pace.next(block, block) < block) continue
                    val now = System.currentTimeMillis()
                    val micros = (System.nanoTime() / 1000) % 1000
                    header.putInt(0, (now / 1000).toInt())
                    header.putInt(4, ((now % 1000) * 1000 + micros).toInt())
                    header.putInt(8, (++number).toInt())
                    try {
                        socket.send(packet)
                    } catch (e: IOException) {
                        // Full buffer (ENOBUFS): the datagram is dropped, as in iperf3.
                        if (stop.get()) break
                    }
                    pace.sent(block)
                    counted.addAndGet(block.toLong())
                    moved?.addAndGet(block.toLong())
                }
            }
        } catch (_: IOException) {
            // Closed at the end.
        }
    }.apply { isDaemon = true }

    /** Reports the rate over the last second every 200 ms until the test time is up. */
    private suspend fun ticks(counted: AtomicLong, started: Long, onTick: (Double, Float) -> Unit) {
        val points = ArrayDeque<Pair<Long, Long>>()
        val end = started + seconds * 1_000_000_000L
        while (currentCoroutineContext().isActive) {
            val now = System.nanoTime()
            if (now >= end) break
            delay(minOf(TICK_MS, (end - now) / 1_000_000).coerceAtLeast(1))
            val at = System.nanoTime()
            val bytes = counted.get()
            points.addLast(at to bytes)
            while (points.size > 1 && at - points.first().first > 1_000_000_000L) points.removeFirst()
            val first = points.first()
            val bps = if (at > first.first) (bytes - first.second) * 8e9 / (at - first.first) else 0.0
            onTick(bps, ((at - started).toFloat() / (end - started)).coerceIn(0f, 1f))
        }
        currentCoroutineContext().ensureActive()
    }

    private fun parameters(): JsonObject = buildJsonObject {
        if (udp) put("udp", true) else put("tcp", true)
        put("omit", 0)
        put("time", seconds)
        put("num", 0)
        put("blockcount", 0)
        put("parallel", streams)
        if (reverse) put("reverse", true)
        put("len", block)
        if (rate > 0) put("bandwidth", rate)
        put("pacing_timer", 1000)
        put("client_version", CLIENT_VERSION)
    }

    /** This side's results: for TCP all bytes on the first stream (only the sum counts); for UDP per stream. */
    private fun results(bytes: Long, seconds: Double, received: List<UdpCount>): JsonObject = buildJsonObject {
        put("cpu_util_total", 0)
        put("cpu_util_user", 0)
        put("cpu_util_system", 0)
        put("sender_has_retransmits", if (reverse || udp) -1 else 0)
        put(
            "streams",
            buildJsonArray {
                for (index in 0 until streams) {
                    val udpCount = received.getOrNull(index)
                    add(
                        buildJsonObject {
                            put("id", streamId(index))
                            put("bytes", if (index == 0) bytes else 0)
                            put("retransmits", -1)
                            put("jitter", udpCount?.jitter ?: 0.0)
                            put("errors", udpCount?.lost ?: 0)
                            put("omitted_errors", 0)
                            put("packets", udpCount?.packets ?: 0)
                            put("omitted_packets", 0)
                            put("start_time", 0)
                            put("end_time", seconds)
                        },
                    )
                }
            },
        )
    }

    private fun writeJson(output: OutputStream, json: JsonObject) {
        val bytes = json.toString().toByteArray()
        output.write(byteArrayOf((bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(), (bytes.size ushr 8).toByte(), bytes.size.toByte()))
        output.write(bytes)
        output.flush()
    }

    private fun readJson(input: DataInputStream): JsonObject? {
        val length = input.readInt()
        if (length <= 0 || length > MAX_JSON) return null
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return runCatching { Json.parseToJsonElement(String(bytes)).jsonObject }.getOrNull()
    }

    /** Arrivals on one UDP stream, counted as iperf3's receiver does. */
    internal class UdpCount {
        @Volatile var packets = 0L
        @Volatile var lost = 0L
        @Volatile var outOfOrder = 0L
        /** Seconds. */
        @Volatile var jitter = 0.0
        private var previousTransit: Double? = null

        /** Counts a datagram: send time (s, µs) and number from its header; [arrival] on this side's clock, ns. */
        fun add(head: ByteBuffer, arrival: Long) {
            val sent = (head.getInt(0).toLong() and 0xFFFFFFFFL) + (head.getInt(4).toLong() and 0xFFFFFFFFL) / 1e6
            val number = head.getInt(8).toLong() and 0xFFFFFFFFL
            // The clock offset is constant and cancels out in the differences.
            val transit = arrival / 1e9 - sent
            previousTransit?.let { before -> jitter += (kotlin.math.abs(transit - before) - jitter) / 16.0 }
            previousTransit = transit
            if (number >= packets + 1) {
                if (number > packets + 1) lost += number - 1 - packets
                packets = number
            } else {
                outOfOrder++
                if (lost > 0) lost--
            }
        }
    }

    /** Limits sending to [rate] bit/s (0: no limit), in pacing-timer steps. */
    private class Pace(private val rate: Long) {
        private val start = System.nanoTime()
        private var sent = 0L

        /** Bytes allowed now, up to [most] ([least] at a time); 0 after a short wait when none are. */
        fun next(most: Int, least: Int): Int {
            if (rate <= 0) return most
            val allowed = (System.nanoTime() - start) / 1e9 * rate / 8 - sent
            if (allowed >= least) return minOf(most.toLong(), allowed.toLong()).toInt().coerceAtLeast(least)
            LockSupport.parkNanos(PACING_NS)
            return 0
        }

        fun sent(bytes: Int) {
            sent += bytes
        }
    }

    internal class UdpStats(val jitterMs: Double?, val lost: Long?, val packets: Long?, val outOfOrder: Long?)

    companion object {
        const val DEFAULT_PORT = 5201
        const val DEFAULT_UDP_LENGTH = 1400
        const val MIN_UDP_LENGTH = 16
        const val MAX_UDP_LENGTH = 65_000
        const val DEFAULT_UDP_BITRATE = 1_000_000L

        // The control connection's states (iperf_api.h).
        private const val TEST_START = 1
        private const val TEST_RUNNING = 2
        private const val TEST_END = 4
        private const val PARAM_EXCHANGE = 9
        private const val CREATE_STREAMS = 10
        private const val SERVER_TERMINATE = 11
        private const val EXCHANGE_RESULTS = 13
        private const val DISPLAY_RESULTS = 14
        private const val IPERF_DONE = 16
        private const val ACCESS_DENIED = -1
        private const val SERVER_ERROR = -2

        private const val BLOCK = 128 * 1024
        private const val PACED_TCP_PIECE = 8 * 1024
        private const val TICK_MS = 200L
        private const val PACING_NS = 500_000L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val SO_TIMEOUT_MS = 20_000
        private const val UDP_HELLO_MS = 3_000
        private const val UDP_HELLO_TRIES = 3
        private const val UDP_BUFFER = 4 * 1024 * 1024
        private const val MAX_JSON = 1 shl 20
        private const val CLIENT_VERSION = "3.16"
        private const val COOKIE_CHARS = "abcdefghijklmnopqrstuvwxyz234567"

        /**
         * iperf3 writes its UDP hello and reply as a host-order int (0x36373839, 0x39383736: little-endian on all
         * phones and servers); old servers reply 987654321.
         */
        private val UDP_CONNECT_MSG = byteArrayOf(0x39, 0x38, 0x37, 0x36)

        internal fun isConnectReply(bytes: ByteArray): Boolean {
            val little = ByteBuffer.wrap(bytes, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            val big = ByteBuffer.wrap(bytes, 0, 4).int
            return little == 0x39383736 || big == 0x39383736 || little == 987654321 || big == 987654321
        }

        /** 36 characters and a NUL, as iperf3's make_cookie. */
        internal fun cookie(): ByteArray = ByteArray(37) { index -> if (index < 36) COOKIE_CHARS[Random.nextInt(COOKIE_CHARS.length)].code.toByte() else 0 }

        /** iperf3 numbers streams 1, 3, 4, 5…; the server matches each stream's results by that number. */
        internal fun streamId(index: Int): Int = if (index == 0) 1 else index + 2

        /** Bytes the server reports receiving, all streams together (null if not reported). */
        internal fun receivedBytes(json: JsonObject): Long? =
            runCatching { json["streams"]?.jsonArray?.sumOf { it.jsonObject["bytes"]?.jsonPrimitive?.longOrNull ?: 0L } }.getOrNull()

        /** A UDP receiver's stats from its results: mean jitter of the streams, losses and datagrams. */
        internal fun udpStats(json: JsonObject): UdpStats? = runCatching {
            val streams = json["streams"]?.jsonArray?.map { it.jsonObject } ?: return null
            val packets = streams.sumOf { it["packets"]?.jsonPrimitive?.longOrNull ?: 0L }
            val jitters = streams.mapNotNull { it["jitter"]?.jsonPrimitive?.doubleOrNull }
            UdpStats(
                jitterMs = jitters.takeIf { it.isNotEmpty() }?.average()?.times(1000),
                lost = streams.sumOf { it["errors"]?.jsonPrimitive?.longOrNull ?: 0L },
                packets = packets.takeIf { it > 0 },
                outOfOrder = null,
            )
        }.getOrNull()
    }
}
