package com.efira.app.modem.unisoc

import com.efira.app.modem.ModemJournal
import com.efira.app.modem.shizuku.UnisocNode
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * The log node through the root helper: its raw stream (modemd/stream_ring.h) as whole SMP frames.
 *
 * [ask] sends a request whose reply line is followed by bytes, [tell] one without; [path] is the node's, null when the phone
 * declares none.
 */
internal class UnisocNodeLog(
    private val path: () -> String?,
    private val ask: (JSONObject) -> Pair<JSONObject, ByteArray>,
    private val tell: (JSONObject) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : UnisocNode {
    private var since = 0L

    /** The first frames, until it is known which are of this session; null after that. */
    private var first: ArrayList<ByteArray>? = null
    private var openedAt = 0L
    private var lastTick = -1L

    override var more = false
        private set

    override fun open(): String {
        val node = path() ?: throw IOException("this phone declares no log node")
        since = 0
        lastTick = -1
        first = ArrayList()
        pull()
        openedAt = clock()
        return node
    }

    override fun take(): ByteArray {
        val frames = pull()
        val held = first ?: return joined(frames)
        if (clock() - openedAt < SETTLED_MS) return NOTHING
        first = null
        return joined(held)
    }

    override fun close() {
        first = null
        more = false
        tell(JSONObject().put("cmd", "diag").put("on", false))
    }

    /** One reply's frames; kept in [first] too while there is one. */
    private fun pull(): List<ByteArray> {
        val (line, bytes) = ask(JSONObject().put("cmd", "diag").put("since", since).put("all", false))
        if (!line.optBoolean("ok")) throw IOException(line.optString("error").ifEmpty { "the helper gave no stream" })
        since = line.optLong("last", since)
        more = line.optBoolean("more")
        val lost = line.optLong("lost")
        if (lost > 0) ModemJournal.add("UNISOC log: $lost frames lost (the helper's ring ran over before they were read)")
        val frames = framesOf(bytes)
        first?.let { held -> for (frame in frames) hold(held, frame) }
        return frames
    }

    /**
     * The modem's own buffers begin with the end of the session before, which may be minutes old: where the stack's ticks jump, what
     * was held is of that one. The version frame has no tick and stays.
     */
    private fun hold(held: ArrayList<ByteArray>, frame: ByteArray) {
        val tick = UnisocTrace.tick(frame, 0, frame.size)
        if (tick >= 0) {
            if (lastTick >= 0 && (tick - lastTick).toInt() !in -JUMP_MS..JUMP_MS) held.removeAll { !UnisocTrace.isVersion(it) }
            lastTick = tick
        }
        held += frame
    }

    companion object {
        private val NOTHING = ByteArray(0)

        /** The first blocks after the log goes on come within a second, the old ones before them. */
        private const val SETTLED_MS = 1_000L
        private const val JUMP_MS = 3_000

        /** An entry's head in the helper's stream, and its kind for an SMP frame. */
        private const val ENTRY = 14
        private const val FRAME = 0x74

        private fun joined(frames: List<ByteArray>): ByteArray {
            if (frames.isEmpty()) return NOTHING
            val out = ByteArrayOutputStream(frames.sumOf { it.size })
            frames.forEach(out::write)
            return out.toByteArray()
        }

        /** The SMP frames among the stream's entries [b]. */
        internal fun framesOf(b: ByteArray): List<ByteArray> {
            val frames = ArrayList<ByteArray>()
            var at = 0
            while (at + ENTRY <= b.size) {
                val length = (0 until 4).fold(0) { n, k -> n or ((b[at + 10 + k].toInt() and 0xFF) shl (8 * k)) }
                if (length < 0 || at + ENTRY + length > b.size) break
                if (b[at].toInt() == FRAME) frames += b.copyOfRange(at + ENTRY, at + ENTRY + length)
                at += ENTRY + length
            }
            return frames
        }
    }
}
