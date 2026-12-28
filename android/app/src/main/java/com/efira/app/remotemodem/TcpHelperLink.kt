package com.efira.app.remotemodem

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import com.efira.app.modem.qc.HelperInput
import com.efira.app.modem.qc.HelperLink
import com.efira.app.modem.qc.helperReply
import com.efira.app.speedtest.LocalNetwork
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicLong

/**
 * [HelperLink] speaking the `efira-diagd` JSON-lines protocol over TCP (started on a remote hotspot or rooted device
 * with `efira-diagd -tcp <port>`).
 *
 * Unlike [com.efira.app.modem.qc.RootHelper], [stop] only closes the TCP socket and leaves the remote daemon running
 * so the app can reconnect at any time.
 */
internal class TcpHelperLink(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    private val context: Context? = null,
) : HelperLink {
    private var socket: Socket? = null
    private var reader: HelperInput? = null
    private var writer: OutputStream? = null

    /** Version reported by the remote helper during the opening handshake. */
    @Volatile
    var remoteVersion: String = ""
        private set

    /** True when the remote helper announced embedded QMI support in its handshake. */
    @Volatile
    var remoteHasQmi: Boolean = false
        private set

    /** Remote device hostname, kernel release/arch, and hardware string from the handshake (empty if absent). */
    @Volatile
    var remoteHost: String = ""
        private set

    @Volatile
    var remoteKernel: String = ""
        private set

    @Volatile
    var remoteHardware: String = ""
        private set

    private val receivedBytes = AtomicLong(0L)

    /** Total payload bytes received over this link since creation. */
    val bytesReceived: Long get() = receivedBytes.get()

    val isConnected: Boolean
        @Synchronized get() = socket?.let { it.isConnected && !it.isClosed } == true

    @Synchronized
    override fun ensure() {
        if (isConnected) return
        close()
        val endpoint = resolveEndpoint()
        val s = Socket()
        try {
            s.connect(endpoint, connectTimeoutMs)
            s.soTimeout = readTimeoutMs
            s.tcpNoDelay = true
            s.keepAlive = true
            val input = HelperInput(s.getInputStream())
            val output = s.getOutputStream()
            socket = s
            reader = input
            writer = output
            val reply = request(JSONObject().put("cmd", "version"))
            if (!reply.optBoolean("ok")) {
                throw IOException("remote helper refused handshake")
            }
            remoteVersion = reply.optString("version")
            remoteHasQmi = reply.optBoolean("qmi", false)
            remoteHost = reply.optString("host")
            remoteKernel = reply.optString("kernel")
            remoteHardware = reply.optString("hardware")
        } catch (failure: Exception) {
            runCatching { s.close() }
            close()
            if (context != null && !LocalNetwork.allowed(context) && isEperm(failure)) {
                throw LocalNetwork.Blocked()
            }
            throw if (failure is IOException) failure else IOException(failure.message ?: "connection failed", failure)
        }
    }

    private fun resolveEndpoint(): InetSocketAddress {
        val ctx = context ?: return InetSocketAddress(host, port)
        val all = try {
            InetAddress.getAllByName(host).toList()
        } catch (e: UnknownHostException) {
            if (!LocalNetwork.allowed(ctx) && LocalNetwork.localHost(host)) throw LocalNetwork.Blocked()
            throw e
        }
        val open = LocalNetwork.open(ctx, null, all)
        val address = open.firstOrNull { it is Inet4Address } ?: open.firstOrNull() ?: throw UnknownHostException(host)
        return InetSocketAddress(address, port)
    }

    private fun isEperm(error: Throwable): Boolean = generateSequence(error) { it.cause }.any { cause ->
        val errno = (cause as? ErrnoException)?.let { runCatching { it.errno }.getOrDefault(-1) } ?: -1
        (errno > 0 && errno == OsConstants.EPERM) || cause.message?.contains("EPERM", ignoreCase = true) == true
    }

    @Synchronized
    override fun request(body: JSONObject): JSONObject {
        val line = requestLine(body)
        return try {
            helperReply(LABEL, line)
        } catch (failure: IOException) {
            close()
            throw failure
        }
    }

    @Synchronized
    override fun requestLine(body: JSONObject): String {
        val out = writer ?: throw IOException("$LABEL not connected")
        val input = reader ?: throw IOException("$LABEL not connected")
        try {
            val payload = (body.toString() + "\n").toByteArray(Charsets.UTF_8)
            out.write(payload)
            out.flush()
            val line = input.readLine() ?: throw IOException("$LABEL closed the connection")
            receivedBytes.addAndGet(line.length.toLong() + 1L)
            return line
        } catch (failure: Exception) {
            close()
            throw if (failure is IOException) failure else IOException(failure)
        }
    }

    @Synchronized
    override fun requestBytes(body: JSONObject): Pair<JSONObject, ByteArray> {
        val out = writer ?: throw IOException("$LABEL not connected")
        val input = reader ?: throw IOException("$LABEL not connected")
        try {
            val payload = (body.toString() + "\n").toByteArray(Charsets.UTF_8)
            out.write(payload)
            out.flush()
            val rawLine = input.readLine() ?: throw IOException("$LABEL closed the connection")
            receivedBytes.addAndGet(rawLine.length.toLong() + 1L)
            val line = helperReply(LABEL, rawLine)
            val size = line.optLong("bytes", 0)
            if (size < 0 || size > MOST_BYTES) throw IOException("$LABEL announced $size bytes")
            val bytes = if (size == 0L) ByteArray(0) else input.readBytes(size.toInt())
            receivedBytes.addAndGet(bytes.size.toLong())
            return line to bytes
        } catch (failure: Exception) {
            close()
            throw if (failure is IOException) failure else IOException(failure)
        }
    }

    @Synchronized
    override fun close() {
        runCatching { socket?.close() }
        socket = null
        reader = null
        writer = null
    }

    /** Remote daemon stays running on the hotspot; only close the client connection. */
    override fun stop() = close()

    companion object {
        private const val LABEL = "remote efira-diagd"
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val READ_TIMEOUT_MS = 5_000
        private const val MOST_BYTES = 16L shl 20
    }
}
