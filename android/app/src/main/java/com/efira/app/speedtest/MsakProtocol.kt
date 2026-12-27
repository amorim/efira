package com.efira.app.speedtest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.withLock
import kotlin.random.Random

/**
 * An M-Lab server measured by its throughput protocol (MSAK throughput1, m-lab/msak): Locate gives the machine and a
 * token when the test starts; each connection is a WebSocket of its own that the server fills with binary messages
 * (download) or takes them from the phone (upload), sending its own counts (and the kernel's TCP figures) as JSON
 * between them. The upload is counted as the server counts it; the ping is the machine's own response time, as for HTTP
 * servers. Speeds, auto and the stop rule are as for HTTP servers, within the protocol's limits ([MOST_STREAMS],
 * [LONGEST_SECONDS]).
 */
internal class MsakProtocol(private val client: OkHttpClient, private val server: SpeedServer) : Protocol {
    /** Every socket of the direction, from its making; shut at the direction's end and on a stop. */
    private val gate = SocketGate()

    private val locating = Mutex()

    /** The machine Locate gave, and when (ns): its token lasts a minute. */
    @Volatile
    private var target: MlabTarget? = null

    @Volatile
    private var locatedAt = 0L

    /** The direction under way ([open]). */
    @Volatile
    private var openedAt = 0L

    @Volatile
    private var maxMs = 0L

    @Volatile
    private var streams = 1

    /** The upload's counts from the server, per connection. */
    private val received = ServerTally()

    /** The upload's count is read until the direction is shut. */
    @Volatile
    private var counting = false

    override val place: String?
        get() = target?.let { listOfNotNull(it.city, it.site).joinToString(" · ") }

    override fun open(upload: Boolean, maxMs: Long, streams: Int) {
        this.maxMs = maxMs
        this.streams = streams
        openedAt = System.nanoTime()
        received.reset()
        counting = upload
        gate.reopen()
    }

    override fun shut() {
        counting = false
        received.wake()
        gate.shut()
    }

    override fun close() = shut()

    /** The machine for the test from Locate; asked again, for the same site, once its token is about to expire. */
    private suspend fun located(): MlabTarget = locating.withLock {
        val now = System.nanoTime()
        target?.takeIf { now - locatedAt < TOKEN_FRESH_NS }?.let { return@withLock it }
        val ask = target?.let { MlabLocate.atSites(server.base, listOf(it.site)) } ?: server.base
        val found = MlabLocate.targets(client, ask).firstOrNull() ?: throw IOException("M-Lab has no server for this test now")
        target = found
        locatedAt = now
        found
    }

    /** Locate first; then requests to the machine's root on one connection, the first (TCP and TLS) not counted. */
    override suspend fun ping(count: Int, onSample: (Double) -> Unit): PingResult = withContext(Dispatchers.IO) {
        val root = located().root ?: throw IOException("M-Lab gave no address")
        val samples = ArrayList<Double>()
        repeat(count + 1) { index ->
            ensureActive()
            val started = System.nanoTime()
            client.newCall(Request.Builder().url(root).build()).await().use { it.body.bytes() }
            val took = (System.nanoTime() - started) / 1e6
            if (index > 0) {
                samples += took
                onSample(took)
            }
        }
        Meter.pingSummary(samples)!!
    }

    /** The server's own count of what it received, summed over the connections. */
    override suspend fun uploadCount(maxMs: Long): ServerCount = ServerCount { onCount ->
        val origin = System.nanoTime()
        var seen = -1L
        var last = 0L
        while (counting) {
            seen = received.await(seen, COUNT_WAIT_MS)
            val total = received.total()
            if (total > last) {
                last = total
                onCount((System.nanoTime() - origin) / 1_000_000, total)
            }
        }
    }

    override suspend fun carry(upload: Boolean, chunk: Long, active: () -> Boolean, count: (Long) -> Unit) {
        val left = maxMs - (System.nanoTime() - openedAt) / 1_000_000
        if (left <= 0) {
            while (active()) delay(100)
            return
        }
        val target = located()
        val url = (target.url(upload) ?: throw IOException("M-Lab gave no address")).newBuilder()
            .setQueryParameter("streams", streams.toString())
            .setQueryParameter("duration", (left + SPARE_MS).coerceIn(MIN_STREAM_MS, MAX_RUNTIME_MS).toString())
            .setQueryParameter("cc", CONGESTION_CONTROL)
            .build()
        val socket = withContext(Dispatchers.IO) { WebSocketStream.open(client, url, SUBPROTOCOL, SpeedTests.USER_AGENT, gate) }
        var ended = false
        try {
            if (upload) send(socket, active, count) else receive(socket, active, count)
            ended = true
        } catch (e: IOException) {
            // The direction's end shuts its sockets on purpose; a broken connection is opened again.
            if (active()) throw e
        } finally {
            socket.close()
        }
        // The server closed it (its time or its limit): another one in its place would be another test.
        if (ended) while (active()) delay(100)
    }

    /** Counts the server's binary messages as they arrive, until the end or the server's close. */
    private fun receive(socket: WebSocketStream, active: () -> Boolean, count: (Long) -> Unit) {
        while (active()) socket.next(count) ?: return
    }

    /**
     * Sends binary messages, each counted as it goes into the socket, their size doubling from [MIN_MESSAGE] while
     * under a sixteenth of what was sent, up to [MAX_MESSAGE] (the server's own rule); the server's counts are read
     * meanwhile.
     */
    private suspend fun send(socket: WebSocketStream, active: () -> Boolean, count: (Long) -> Unit) = coroutineScope {
        val id = received.open()
        val reader = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val text = socket.next {} ?: break
                    receivedBytes(text)?.let { received.update(id, it) }
                }
            } catch (_: IOException) {
                // Closed at the end.
            }
        }
        try {
            var size = MIN_MESSAGE
            var sent = 0L
            while (active() && !socket.ended) {
                socket.sendNoise(size, count)
                sent += size
                if (size < MAX_MESSAGE && size <= sent / SCALING) size *= 2
            }
        } finally {
            received.finish(id)
            socket.close()
            reader.cancel()
        }
    }

    /**
     * Ping under the load: the machine's root every [LOADED_GAP_MS] on a connection of its own (the first opens it, not
     * counted), queued behind the streams' data.
     */
    override suspend fun loadedPing(deadline: AtomicLong, latencies: MutableList<Double>, onLatency: (Double) -> Unit) {
        val root = target?.root ?: return
        val context = currentCoroutineContext()
        var opened = false
        while (context.isActive && System.nanoTime() < deadline.get()) {
            val sent = System.nanoTime()
            try {
                client.newCall(Request.Builder().url(root).build()).await().use { it.body.bytes() }
                val took = (System.nanoTime() - sent) / 1e6
                if (opened && System.nanoTime() < deadline.get()) {
                    latencies += took
                    onLatency(took)
                }
                opened = true
            } catch (_: IOException) {
                // Lost under the load; the next one still goes on time.
            }
            val wait = LOADED_GAP_MS - (System.nanoTime() - sent) / 1_000_000
            if (wait > 0) delay(wait)
        }
    }

    override fun pingResult(samples: List<Double>): PingResult? = Meter.pingSummary(samples)

    /** As for HTTP servers: the result window and the steady stop. */
    override fun figure(maxMs: Long, upload: Boolean): Figure? = null

    /** «Auto»: all the connections the protocol allows from the start. */
    override fun autoFirst(upload: Boolean): Int = MOST_STREAMS

    override fun autoMost(upload: Boolean): Int = MOST_STREAMS

    override fun autoStreams(bitsPerSecond: Double, pingMs: Double, most: Int): Int = MOST_STREAMS

    override val autoStepMs = 1_000L

    override suspend fun startLoss(udp: () -> DatagramSocket): LossCount? = null

    companion object {
        const val DOWNLOAD_PATH = "/throughput/v1/download"
        const val UPLOAD_PATH = "/throughput/v1/upload"
        const val SUBPROTOCOL = "net.measurementlab.throughput.v1"

        /** Connections a direction may use: M-Lab's own client takes 1 to 4. */
        const val MOST_STREAMS = 4

        /** The server ends every connection 25 s after it opened (MaxRuntime); a direction stays under it, seconds. */
        const val LONGEST_SECONDS = 24
        private const val MAX_RUNTIME_MS = 25_000L

        /** A connection asks for the time left plus this, so the server does not end it first, ms. */
        private const val SPARE_MS = 1_000L

        /** The shortest time a connection asks for, ms. */
        private const val MIN_STREAM_MS = 1_000L

        /** The server's congestion control for the test: BBR, as M-Lab's own client asks by default. */
        private const val CONGESTION_CONTROL = "bbr"

        /** Message sizes, bytes, and the share of the bytes sent a message may reach before it doubles (throughput1). */
        private const val MIN_MESSAGE = 1 shl 10
        internal const val MAX_MESSAGE = 1 shl 20
        private const val SCALING = 16

        /** Locate's tokens expire a minute after it gives them; a connection opened later asks again, ns. */
        private const val TOKEN_FRESH_NS = 50_000_000_000L

        private const val LOADED_GAP_MS = 250L

        /** The upload's count is looked at least this often while no new count comes, ms. */
        private const val COUNT_WAIT_MS = 200L

        private val json = Json { ignoreUnknownKeys = true }

        /** What the server has received so far on this connection (`Application.BytesReceived`); null if not said. */
        internal fun receivedBytes(text: String): Long? = runCatching {
            val measurement = json.parseToJsonElement(text).jsonObject
            (measurement["Application"] as? JsonObject)?.get("BytesReceived")?.jsonPrimitive?.longOrNull
        }.getOrNull()
    }
}

/** The server's counts of a direction's upload connections, and their sum (with those already closed). */
internal class ServerTally {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val live = HashMap<Int, Long>()
    private var closed = 0L
    private var next = 0
    private var version = 0L

    fun reset() = lock.withLock {
        live.clear()
        closed = 0
        version++
        changed.signalAll()
    }

    /** A new connection's id. */
    fun open(): Int = lock.withLock { next++ }

    fun update(id: Int, bytes: Long) = lock.withLock {
        live[id] = maxOf(live[id] ?: 0L, bytes)
        version++
        changed.signalAll()
    }

    /** The connection ended: its last count stays in the sum. */
    fun finish(id: Int) = lock.withLock {
        closed += live.remove(id) ?: 0L
    }

    fun total(): Long = lock.withLock { closed + live.values.sum() }

    /** Waits up to [ms] for a change after [seen]; returns the latest change's number. */
    fun await(seen: Long, ms: Long): Long = lock.withLock {
        if (version == seen) changed.await(ms, TimeUnit.MILLISECONDS)
        version
    }

    /** Wakes whoever waits ([await]). */
    fun wake() = lock.withLock {
        version++
        changed.signalAll()
    }
}

/**
 * A client's WebSocket connection (RFC 6455) on a socket of the tested network, read and written directly: data is
 * counted as it arrives or leaves rather than per message, and nothing received is copied out. Frames from the phone are
 * masked, as the protocol requires; a binary payload goes as random bytes with a fresh key and no masking pass, since
 * what the server unmasks is just as random.
 */
internal class WebSocketStream private constructor(private val socket: Socket, private val input: InputStream, private val output: OutputStream) : Closeable {
    private val writing = Any()
    private val scratch = ByteArray(SOCKET_READ_BYTES)
    private val key = ByteArray(4)

    /** The server sent its close (or the connection ended). */
    @Volatile
    var ended = false
        private set

    /**
     * Reads frames until a whole text message, which it returns; binary data goes to [onData] in pieces as it
     * arrives. Pings are answered. Null once the server closes.
     */
    fun next(onData: (Long) -> Unit): String? {
        var text: ByteArrayOutputStream? = null
        var textMessage = false
        while (true) {
            val first = readByte()
            val second = readByte()
            val opcode = first and 0x0F
            val fin = first and 0x80 != 0
            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                length = ((readByte() shl 8) or readByte()).toLong()
            } else if (length == 127L) {
                length = 0
                repeat(8) { length = (length shl 8) or readByte().toLong() }
            }
            val mask = if (second and 0x80 != 0) ByteArray(4).also { readFully(it) } else null
            when (opcode) {
                OP_CONTINUATION, OP_TEXT, OP_BINARY -> {
                    if (opcode != OP_CONTINUATION) textMessage = opcode == OP_TEXT
                    if (textMessage) {
                        if (length > MAX_TEXT) throw IOException("WebSocket text message of $length bytes")
                        val bytes = ByteArray(length.toInt()).also { readFully(it) }
                        if (mask != null) unmask(bytes, mask)
                        val message = text ?: ByteArrayOutputStream().also { text = it }
                        message.write(bytes)
                        if (message.size() > MAX_TEXT) throw IOException("WebSocket text message over $MAX_TEXT bytes")
                        if (fin) return message.toString(Charsets.UTF_8.name())
                    } else {
                        discard(length, onData)
                    }
                }
                OP_PING -> send(OP_PONG, control(length, mask))
                OP_PONG -> control(length, mask)
                OP_CLOSE -> {
                    val payload = control(length, mask)
                    ended = true
                    // The close code back, as the protocol asks; the connection may already be going.
                    runCatching { send(OP_CLOSE, payload.copyOf(minOf(2, payload.size))) }
                    return null
                }
                else -> throw IOException("WebSocket opcode $opcode")
            }
        }
    }

    /** One binary message of [length] random bytes, counted into [onSent] as it goes into the socket. */
    fun sendNoise(length: Int, onSent: (Long) -> Unit) = synchronized(writing) {
        output.write(header(OP_BINARY, length.toLong()))
        var offset = 0
        while (offset < length) {
            val piece = minOf(PIECE, length - offset)
            output.write(NOISE, offset, piece)
            onSent(piece.toLong())
            offset += piece
        }
        output.flush()
    }

    override fun close() {
        ended = true
        runCatching { socket.close() }
    }

    /** A masked frame from the phone (a control frame or a short message). */
    private fun send(opcode: Int, payload: ByteArray) = synchronized(writing) {
        val head = header(opcode, payload.size.toLong())
        val masked = payload.copyOf()
        unmask(masked, key)
        output.write(head)
        output.write(masked)
        output.flush()
    }

    /** A frame's start: FIN, [opcode], the masked length and a fresh mask key (kept in [key]). */
    private fun header(opcode: Int, length: Long): ByteArray {
        Random.nextBytes(key)
        val head = ByteArrayOutputStream(14)
        head.write(0x80 or opcode)
        when {
            length < 126 -> head.write(0x80 or length.toInt())
            length < 65_536 -> {
                head.write(0x80 or 126)
                head.write((length shr 8).toInt() and 0xFF)
                head.write(length.toInt() and 0xFF)
            }
            else -> {
                head.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) head.write((length shr shift).toInt() and 0xFF)
            }
        }
        head.write(key)
        return head.toByteArray()
    }

    private fun control(length: Long, mask: ByteArray?): ByteArray {
        if (length > 125) throw IOException("WebSocket control frame of $length bytes")
        val payload = ByteArray(length.toInt()).also { readFully(it) }
        if (mask != null) unmask(payload, mask)
        return payload
    }

    private fun discard(length: Long, onData: (Long) -> Unit) {
        var left = length
        while (left > 0) {
            val read = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (read < 0) throw EOFException("WebSocket closed mid-message")
            left -= read
            onData(read.toLong())
        }
    }

    private fun readByte(): Int {
        val value = input.read()
        if (value < 0) {
            ended = true
            throw EOFException("WebSocket closed")
        }
        return value
    }

    private fun readFully(into: ByteArray) {
        var at = 0
        while (at < into.size) {
            val read = input.read(into, at, into.size - at)
            if (read < 0) throw EOFException("WebSocket closed")
            at += read
        }
    }

    companion object {
        private const val OP_CONTINUATION = 0x0
        private const val OP_TEXT = 0x1
        private const val OP_BINARY = 0x2
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA

        /** The protocol's key suffix for Sec-WebSocket-Accept (RFC 6455). */
        private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        private const val CONNECT_MS = 10_000
        private const val READ_MS = 15_000

        /** Binary data is written in pieces of this many bytes, and read in pieces of [SOCKET_READ_BYTES] at most. */
        private const val PIECE = 64 * 1024
        private const val BUFFER = 64 * 1024

        /** Text messages (the server's counts) are a few hundred bytes; longer is an error. */
        private const val MAX_TEXT = 1 shl 20

        /** Random bytes for every binary message ([MsakProtocol.MAX_MESSAGE] long). */
        private val NOISE = Random.nextBytes(MsakProtocol.MAX_MESSAGE)

        /**
         * Connects to [url] (`https`: TLS, checked like any HTTPS connection of [client]) over [client]'s sockets and
         * name lookups, and upgrades to a WebSocket of [subprotocol]. Throws [HttpStatus] if the server answers with
         * a status instead.
         */
        fun open(client: OkHttpClient, url: HttpUrl, subprotocol: String, agent: String, gate: SocketGate): WebSocketStream {
            val addresses = client.dns.lookup(url.host)
            var failure: IOException? = null
            for (address in addresses) {
                val socket = client.socketFactory.createSocket()
                gate.add(socket)
                try {
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(address, url.port), CONNECT_MS)
                    socket.soTimeout = READ_MS
                    val connected = if (url.isHttps) tls(client, socket, url) else socket
                    return handshake(connected, url, subprotocol, agent)
                } catch (e: HttpStatus) {
                    gate.remove(socket)
                    runCatching { socket.close() }
                    throw e
                } catch (e: IOException) {
                    gate.remove(socket)
                    runCatching { socket.close() }
                    failure = e
                }
            }
            throw failure ?: IOException("No address for ${url.host}")
        }

        private fun tls(client: OkHttpClient, socket: Socket, url: HttpUrl): Socket {
            val tls = client.sslSocketFactory.createSocket(socket, url.host, url.port, true) as SSLSocket
            tls.sslParameters = tls.sslParameters.apply { serverNames = listOf(SNIHostName(url.host)) }
            tls.startHandshake()
            if (!client.hostnameVerifier.verify(url.host, tls.session)) throw SSLPeerUnverifiedException("${url.host}: the certificate is for another name")
            return tls
        }

        private fun handshake(socket: Socket, url: HttpUrl, subprotocol: String, agent: String): WebSocketStream {
            val key = Base64.getEncoder().encodeToString(Random.nextBytes(16))
            val host = (if (':' in url.host) "[${url.host}]" else url.host) + if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
            val target = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
            val request = "GET $target HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: $subprotocol\r\n" +
                "User-Agent: $agent\r\n\r\n"
            val output = socket.getOutputStream()
            output.write(request.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            val input = BufferedInputStream(socket.getInputStream(), BUFFER)
            val status = line(input)
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Not an HTTP answer: ${status.take(40)}")
            val headers = generateSequence { line(input).ifEmpty { null } }.toList()
            if (code != 101) throw HttpStatus(code)
            val accept = headers.firstOrNull { it.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) }?.substringAfter(':')?.trim()
            val expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_GUID).toByteArray(Charsets.ISO_8859_1)))
            if (accept != expected) throw IOException("WebSocket handshake: wrong Sec-WebSocket-Accept")
            return WebSocketStream(socket, input, output)
        }

        /** A header line without its CRLF. */
        private fun line(input: InputStream): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value < 0) throw EOFException("Connection closed in the handshake")
                if (value == '\n'.code) break
                if (value != '\r'.code) bytes.write(value)
                if (bytes.size() > 8192) throw IOException("Handshake line too long")
            }
            return bytes.toString(Charsets.ISO_8859_1.name())
        }

        /** XOR with the 4-byte [mask] (masking and unmasking are the same). */
        private fun unmask(bytes: ByteArray, mask: ByteArray) {
            for (index in bytes.indices) bytes[index] = (bytes[index].toInt() xor mask[index and 3].toInt()).toByte()
        }
    }
}
