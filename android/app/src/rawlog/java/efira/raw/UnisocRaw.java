package efira.raw;

import com.efira.app.modem.ModemProcessor;
import com.efira.app.modem.Reading;
import com.efira.app.modem.asn1.MessageDecoder;
import com.efira.app.modem.log.LogMeta;
import com.efira.app.modem.log.ModemSession;
import com.efira.app.modem.sec.SdmState;
import com.efira.app.modem.unisoc.UnisocTrace;
import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A UNISOC modem's log — the phone's own (/data/ylog/modem/md_*.log), or a .smpraw — as a modem log: its SMP frames
 * through the app's decoder ({@link UnisocTrace}), a reading every --rate ms.
 *
 * <p>The phone's file begins with 16 bytes: u32 0x12345678, u32 seconds and u32 microseconds of its local time of day and
 * date (counted as if it were UTC), u32 the modem's tick then, in ms since the modem started, but renewed only once a
 * second: a log's times are up to a second late ({@link UnisocTrace#clock}). Frames follow back to back. Frames alone have no wall time: they are laid to begin at --start, else to end at a guessed time.
 *
 * <p>The first blocks of a phone's file are what the modem still held of its last recording, minutes old. They are read
 * (a cell named just before the start is the one camped on), but readings begin with the recording.
 */
final class UnisocRaw {
    private UnisocRaw() {
    }

    static final long MAGIC = 0x12345678L;
    static final int HEAD = 16;
    private static final long SYNC = 0x7E7E7E7EL;
    /** A frame's length field at least: its 8 bytes from the field on, and a byte of payload. */
    private static final int LEAST = 9;

    /** The frame at [at] of [n] bytes: its length with the sync, 0 where [n] ends too early to tell, −1 for none. */
    static int frameAt(byte[] b, int at, int n) {
        if (at + 12 > n) return 0;
        if (Detect.u32(b, at) != SYNC) return -1;
        int length = Detect.u16(b, at + 4);
        long sum = length + (long) Detect.u16(b, at + 6) + Detect.u16(b, at + 8) + Detect.u16(b, at + 10);
        sum = (sum & 0xFFFF) + (sum >> 16);
        sum += sum >> 16;
        return length >= LEAST && (sum & 0xFFFF) == 0xFFFF ? length + 4 : -1;
    }

    /** Whether [b]'s first [n] bytes begin such a log: its head and a frame, or two frames in a row (one, if it is all). */
    static boolean is(byte[] b, int n, long size) {
        int at = 0;
        if (n >= HEAD && Detect.u32(b, 0) == MAGIC) at = HEAD;
        int first = frameAt(b, at, n);
        if (first <= 0) return false;
        if (at == HEAD || at + first == size) return true;
        return at + first + 12 > n || frameAt(b, at + first, n) > 0;
    }

    /** The frames of a file one by one, and its heads (a file may be several put together). */
    private static final class Frames implements Closeable {
        private final InputStream in;
        private byte[] b = new byte[1 << 18];
        private int at, n;
        private boolean over;
        long read, bad;
        /** The head met before the frame now returned: seconds, microseconds, tick. */
        long[] head;
        int channel, type;

        Frames(Path file) throws IOException {
            in = new BufferedInputStream(Files.newInputStream(file), 1 << 16);
        }

        private void fill() throws IOException {
            if (over) return;
            System.arraycopy(b, at, b, 0, n - at);
            n -= at;
            at = 0;
            int got = Io.read(in, b, n, b.length - n);
            read += got;
            if (got < b.length - n) over = true;
            n += got;
        }

        /** The next frame's payload; null at the end. */
        byte[] next() throws IOException {
            head = null;
            while (true) {
                if (n - at < (1 << 16) + HEAD + 4) fill();
                if (n - at < 12) {
                    bad += n - at;
                    at = n;
                    return null;
                }
                int length = frameAt(b, at, n);
                if (length > 0 && at + length <= n) {
                    channel = b[at + 6] & 0xFF;
                    type = b[at + 7] & 0xFF;
                    byte[] payload = Arrays.copyOfRange(b, at + 12, at + length);
                    at += length;
                    return payload;
                }
                if (length < 0 && at + HEAD + 12 <= n && Detect.u32(b, at) == MAGIC && frameAt(b, at + HEAD, n) > 0) {
                    head = new long[]{Detect.u32(b, at + 4), Detect.u32(b, at + 8), Detect.u32(b, at + 12)};
                    at += HEAD;
                    continue;
                }
                at++;
                bad++;
            }
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** What a file's clock is: a head's, else none; the first and last ticks of its blocks. */
    private static final class Span {
        final Path file;
        long[] head;
        long first = -1, last = -1;

        Span(Path file) throws IOException {
            this.file = file;
            try (Frames frames = new Frames(file)) {
                for (byte[] b; (b = frames.next()) != null; ) {
                    if (frames.head != null && head == null) head = frames.head;
                    // A file with a clock needs no more; one without is read whole for its length.
                    if (head != null) return;
                    if (frames.channel != 0 || !UnisocTrace.Companion.isBlock(b)) continue;
                    last = Detect.u32(b, 16);
                    if (first < 0) first = last;
                }
            }
        }
    }

    /** The phone's local time of a head, ms since 1970 by [zone]. */
    static long wall(long[] head, ZoneId zone) {
        LocalDateTime local = LocalDateTime.ofEpochSecond(head[0], (int) Math.min(999_999, head[1]) * 1000, ZoneOffset.UTC);
        return local.atZone(zone).toInstant().toEpochMilli();
    }

    static Open.Result convert(Open.Options o, Inputs inputs, List<Places.Fix> fixes, Progress progress) throws Exception {
        ZoneId zone = ZoneId.of(o.zone);
        List<Span> files = new ArrayList<>();
        for (Path p : inputs.raw.getOrDefault(Detect.Kind.SMPRAW, List.of())) files.add(new Span(p));
        long clocked = files.stream().filter(f -> f.head != null).count();
        if (clocked < files.size() && files.size() > 1) throw new Open.Refused(ShannonRaw.SEVERAL);
        if (clocked > 0) files.sort((a, b) -> Long.compare(wall(a.head, zone), wall(b.head, zone)));
        Span one = files.get(0);
        boolean guessed = false;
        String from = "log";
        long start;
        if (one.head != null) {
            start = wall(one.head, zone);
            if (start < Detect.Y2015 || start > Detect.Y2040) throw new Open.Refused("the log's time is not known: give when it began");
        } else {
            if (one.first < 0) throw new Open.Refused("no UNISOC log blocks in it");
            // The span runs over the u32 tick's end too.
            long length = one.last - one.first & 0xFFFFFFFFL;
            if (o.start != null) {
                start = o.start;
                from = "given";
            } else {
                Open.Anchor end = Open.guessedEnd(fixes, Files.getLastModifiedTime(one.file).toMillis());
                start = end.ms() - length;
                from = end.from();
                guessed = true;
            }
        }

        MessageDecoder decoder = new MessageDecoder(Open::asset);
        // The signalling waits for the timeline, made once the log's description is.
        Timeline[] to = new Timeline[1];
        UnisocTrace trace = new UnisocTrace(decoder, log -> {
            if (to[0] != null) to[0].signal(log);
            return kotlin.Unit.INSTANCE;
        });
        // The version text is a file's first frame: read before the log's description is written.
        try (Frames frames = new Frames(one.file)) {
            for (int i = 0; i < 16 && trace.getFirmware() == null; i++) {
                byte[] b = frames.next();
                if (b == null) break;
                if (frames.channel != 0) trace.frame(frames.channel, frames.type, b, at -> { });
            }
        }
        LogMeta meta = new LogMeta(start, "", Open.device(o, "UNISOC", inputs), o.android, o.zone, null,
                trace.getChip() != null ? "UNISOC " + trace.getChip() : "UNISOC", trace.getFirmware() != null ? trace.getFirmware() : o.baseband,
                null, null, Map.of(), false);
        ModemSession session = ModemSession.Companion.live(o.writing.toFile(), meta, new ModemProcessor(decoder, null), new SdmState(), ModemSession.FAST_PRESET);
        long total = Math.max(1, inputs.bytes()), done = 0, bad = 0, frameCount = 0;
        // No places beyond the log: its end is not known before it is read, so the last file's time stands for it.
        long lastMs = guessed || one.head == null ? start + (one.last - one.first & 0xFFFFFFFFL) : Long.MAX_VALUE;
        Timeline timeline = new Timeline(session, fixes, start, lastMs);
        to[0] = timeline;
        Rounds rounds = new Rounds(trace, timeline, start, o.rateMs);
        try (timeline) {
            for (Span file : files) {
                if (file.head == null) trace.clock(file.first, start);
                try (Frames frames = new Frames(file.file)) {
                    for (byte[] b; (b = frames.next()) != null; ) {
                        if (frames.head != null) {
                            long wall = wall(frames.head, zone);
                            trace.clock(frames.head[2], wall);
                            rounds.from(wall);
                        }
                        trace.frame(frames.channel, frames.type, b, rounds);
                        if ((++frameCount & 255) == 0) {
                            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("stopped");
                            progress.at(0.99 * (done + frames.read) / total);
                        }
                    }
                    bad += frames.bad;
                    done += frames.read;
                }
            }
            rounds.end();
        }
        if (trace.getBlocks() == 0) throw new Open.Refused("no UNISOC log blocks in it");
        if (timeline.readings == 0) throw new Open.Refused("the modem had no cell in the log");
        Open.Result result = new Open.Result().from(timeline);
        JSONObject unread = new JSONObject();
        for (Map.Entry<Integer, Integer> e : trace.getUnread().entrySet()) {
            unread.put(String.format(java.util.Locale.ROOT, "%02X:%04X", e.getKey() >> 16, e.getKey() & 0xFFFF), e.getValue());
        }
        result.info.put("frames", frameCount).put("badBytes", bad).put("blocks", trace.getBlocks()).put("lost", trace.getLost()).put("torn", trace.getTorn())
                .put("records", trace.getRecords()).put("unreadSignals", unread).put("timeGuessed", guessed).put("timeFrom", from)
                .put("lacks", new JSONArray(List.of("3G cells", "operator names", "Android's cells and SIM names",
                        "places (add a .gpx)")));
        return result;
    }

    /** A reading every [rate] ms of the modem's time, made before the first signal after its moment is taken. */
    private static final class Rounds implements java.util.function.LongConsumer {
        private final UnisocTrace trace;
        private final Timeline timeline;
        private final long rate;
        private long next, seen;

        Rounds(UnisocTrace trace, Timeline timeline, long start, long rate) {
            this.trace = trace;
            this.timeline = timeline;
            this.rate = rate;
            this.next = start + rate;
        }

        /** A recording begins at [start]: no reading before it. */
        void from(long start) {
            next = Math.max(next, start + rate);
        }

        @Override
        public void accept(long at) {
            if (at < next) {
                seen = Math.max(seen, at);
                return;
            }
            // Past what a measurement stands there is nothing to read until the next one.
            while (next <= at && next <= seen + HOLD_MS) take();
            if (next <= at) next += (at - next) / rate * rate;
            while (next <= at) next += rate;
            seen = at;
            timeline.settle(at);
        }

        private void take() {
            Reading.Cells reading = trace.reading(next);
            if (reading != null) timeline.reading(reading);
            next += rate;
        }

        /** The last moment heard, which no signal came after. */
        void end() {
            if (seen <= next - rate || seen == 0) return;
            next = seen;
            take();
        }
    }

    /** Longer than the decoder holds a cell without a new measurement. */
    private static final long HOLD_MS = 10_000;
}
