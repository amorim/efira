"""Made-up logger files for follow.sh, and its cases: the helper's answers over its stdin and stdout, all cases at once."""
import json, os, random, re, struct, subprocess, sys, threading, time

sys.path.insert(0, __file__.rsplit('/', 1)[0])
import mddb

RECORDS = 60000
MESSAGES = 3000


def record(kind, code, number, ms, size):
    """An ICD record (0x11): logcode at 6, the modem's ms at 12, its number at 20."""
    raw = bytes([kind]) + (4 + size).to_bytes(3, 'little') + b'\0\0' + struct.pack('<H', code) + b'\0\0\0\0' + struct.pack('<III', ms, 0, number)
    return raw + bytes(4 + size - len(raw))


def classic(rnd):
    """The log of a modem without the agent: numbered messages of the network and engineering ones among other bytes."""
    out = bytearray()
    for n in range(MESSAGES):
        out += rnd.randbytes(rnd.randrange(0, 1500)).replace(b'\x20', b'\x21')
        id_, before = (mddb.SIB1, b'') if n % 4 else (mddb.REQUEST, b'\x14\5\0\0\x5b\0')
        pdu = struct.pack('<I', n) + bytes(n % 7)
        # The message's head begins 12 bytes in, after the parameters.
        body = struct.pack('<IHH', id_, 0, 667 if n % 5 == 0 else 666) + before + bytes(4) + struct.pack('<HHHH', 0, 701, 0, len(pdu)) + pdu
        body += bytes(-len(body) % 4)
        out += bytes((0x20, 1)) + struct.pack('<HI', len(body), n) + body
        if n % 25 == 0:
            status = struct.pack('<HIH', 752, 0, mddb.STATUS) + bytes(12) + struct.pack('<I', n) + bytes(56)
            measured = struct.pack('<HIH', 664, 0, mddb.MEASURED) + bytes(16) + struct.pack('<I', n) + bytes(mddb.LEVELS - 4)
            for body in (status, measured):
                out += bytes((0x20, 0)) + struct.pack('<HI', len(body), n) + body
    return bytes(out)


def block(kind, data):
    """A block of the classic log as the logger writes it: its head, then the bytes."""
    return struct.pack('<HHH', 0xCAAC, kind, len(data)) + data


def blocks(log, rnd):
    """The trace in blocks, a border in the middle of many a message; between them the physical layer's, where what looks
    like messages is none."""
    out, at = [], 0
    false = struct.pack('<IHH', mddb.SIB1, 0, 666) + bytes(4) + struct.pack('<HHHHI', 0, 701, 0, 4, 0xFFFFFFFF)
    status = struct.pack('<HIH', 752, 0, mddb.STATUS) + b'\xff' * 72
    while at < len(log):
        size = rnd.choice((65530, 4000, 333))
        out.append(block(0xFF00, log[at:at + size]))
        at += size
        for kind in (0x6798, 0x6996):
            if rnd.random() < 0.2:
                junk = rnd.randbytes(rnd.randrange(0, 60000))
                out.append(block(kind, junk + bytes((0x20, 1)) + struct.pack('<HI', len(false), 0) + false
                                 + bytes((0x20, 0)) + struct.pack('<HI', len(status), 0) + status))
    return out


def snappy(data):
    """Literals only, as Snappy writes bytes it can not shorten."""
    out, n = bytearray(), len(data)
    while True:
        out.append(n & 0x7F | (0x80 if n > 0x7F else 0))
        n >>= 7
        if not n:
            break
    for i in range(0, len(data), 60000):
        part = data[i:i + 60000]
        out += bytes([61 << 2]) + (len(part) - 1).to_bytes(2, 'little') + part
    return bytes(out)


def packed(block):
    """A block of a logger's file."""
    data = snappy(block)
    return len(block).to_bytes(3, 'little') + len(data).to_bytes(3, 'little') + data


def answer(number, kind, body):
    return bytes([0x12]) + (20 + len(body)).to_bytes(3, 'little') + bytes([0xA8, number, kind, 0]) + bytes(12) + body


def confirm_record(data=b'\xaa\xbb\xcc', destination=7, result=0):
    """A protocol-stack confirm (record 0x15, kind 0) to module 7: NVRAM read confirm 7760, access 0x5a."""
    local = bytes.fromhex('010b14005a000000480b00000100') + bytes([len(data) & 0xff, (len(data) >> 8) & 0xff, result, 0, 0, 0])
    peer = bytes([len(data) & 0xff, (len(data) >> 8) & 0xff, 1, 0, 0, 0, 0, 0]) + data
    length = 36 + len(local) + len(peer)
    head = bytes([0x15, length & 0xff, (length >> 8) & 0xff, (length >> 16) & 0xff]) + bytes.fromhex('0400f8fc044f0b900700') + \
        struct.pack('<H', destination) + bytes.fromhex('0400501e') + struct.pack('<II', len(local), len(peer)) + bytes.fromhex('e8dee52640134326')
    return head + local + peer


def inject_muxz():
    rec = confirm_record()
    log = bytearray(struct.pack('<IIII', 0x10EFCAAC, len(rec), 0x10, 0x10EFCAAC ^ len(rec) ^ 0x10) + rec)
    n = 0
    while len(log) < 240000:
        r = record(0x11, 0x9001, n, 1000 + n, 204)
        log += struct.pack('<IIII', 0x10EFCAAC, len(r), 0x10, 0x10EFCAAC ^ len(r) ^ 0x10) + r
        n += 1
    return muxz_head('MT6899', 'MOLY.NR17.R2') + b''.join(packed(bytes(log[i:i + 65536])) for i in range(0, len(log), 65536))


# ── The logger's filter: the same file made another way ──

IDS = {name: [int(x, 16) for x in re.findall(r'0x[0-9a-f]+', body)] for name, body in
       re.findall(r'(\w+)_IDS\[\d*\] = \{(.*?)\}', open(__file__.rsplit('/', 3)[0] + '/efira-mtkd-ids.h').read(), re.S)}
# Kind, the IDs on, the ranges a Dimensity 8400 (MOLY.NR17.R2.MP2) names.
KINDS = [(3, [], [(0, 0x400)]), (4, IDS['OTA'], [(0, 0x800)]),
         (0, IDS['EVENT'], [(0x2200, 0x2280), (0xA200, 0xA2C0), (0x7500, 0x772B), (0x9500, 0x9695), (0xF500, 0xF700)]),
         (1, IDS['RECORD'], [(0x2000, 0x2001), (0xA000, 0xA0C1), (0x2300, 0x2302), (0x7000, 0x7205), (0x9000, 0x9180), (0xF000, 0xF200)])]
HEAD = bytes.fromhex('cdab542402000000')
# The kind of a phone's own frames: since MOLY.NR17, and before.
NEWER, OLDER = 0xA010, 0x10
frame_kind = NEWER


def sent(record):
    body = bytes.fromhex('17080000acdbcfe5') + record
    return struct.pack('<IIII', 0x10EFCAAC, len(body), frame_kind, 0x10EFCAAC ^ len(body) ^ frame_kind) + body


def request(number, kind, body=b''):
    first, second = 0x12 | (12 + len(body)) << 8, kind << 16 | number << 8
    return sent(struct.pack('<III', first, second, first + second & 0xFFFFFFFF) + body)


def by_name(name):
    body = bytes((0, 0x37, 0, 0x37)) + name.encode().ljust(256, b'\0')
    return sent(bytes([0x16]) + (8 + len(body)).to_bytes(3, 'little') + body + b'\xBD\xDB' + (sum(body) & 0xFFFF).to_bytes(2, 'little'))


MESSAGE = '00112233445566778899'


def command(number, payload):
    body = bytes((0, number, 0, number)) + payload
    return sent(bytes([0x16]) + (8 + len(body)).to_bytes(3, 'little') + body + b'\xBD\xDB' + (sum(body) & 0xFFFF).to_bytes(2, 'little'))


def stopping(tasks):
    """Command 43, a task's traces let in, as a trial build of the helper wrote it into the filter: it stops a modem of MOLY.NR17.R2."""
    for task in tasks:
        body = bytes((0, 43, 0, 43)) + struct.pack('<IH', 1, task) + b'\xFF' * 8
        yield sent(bytes([0x16]) + (8 + len(body)).to_bytes(3, 'little') + body + b'\xBD\xDB' + (sum(body) & 0xFFFF).to_bytes(2, 'little'))


def turned_on(first, kind, ids, ranges):
    for number, (a, b) in enumerate(ranges, first):
        bits = bytearray((b - a + 8) // 8)
        for i in ids:
            if a <= i <= b:
                bits[(i - a) // 8] |= 1 << (i - a) % 8
        yield request(number, 7, bytes((15, 0, kind)) + struct.pack('<HH', a, b) + bits)


def questions():
    one = lambda n: request(n, 1) + b''.join(request(n + 1 + i, 5, bytes((1, kind, 0))) for i, (kind, _, _) in enumerate(KINDS)) + request(n + 5, 3, b'\0')
    return one(0) + one(6)


def full():
    out, number = request(0, 1), 1
    for kind, ids, ranges in KINDS:
        out += b''.join(turned_on(number, kind, ids, ranges))
        number += len(ranges)
    return out + request(number, 3, b'\0')


def filters(folder):
    global frame_kind
    files = {}
    for name, frame_kind in (('named', NEWER), ('sixteen', OLDER)):
        files |= {f'{name}-rest': HEAD + by_name('PLS_PS_ONLY'), f'{name}-ask': HEAD + by_name('Default') + questions(), f'{name}-full': HEAD + by_name('Default') + full()}
    frame_kind = NEWER
    files['named-stopping'] = files['named-full'] + b''.join(stopping((1012, 1013)))
    # The default set of a modem without names is requests itself.
    frame_kind = OLDER
    default = HEAD + b''.join(turned_on(0, 1, IDS['RECORD'][:40], KINDS[3][2]))
    files |= {'default': default, 'older-ask': default + questions(), 'older-full': default + full()}
    # An NVRAM message after the default set: module 7 and SAP 4 let into the log, then the message itself.
    files['older-nvram'] = default + command(41, bytes((1, 0, 0, 0, 7, 0, 1))) + command(42, bytes((1, 0, 0, 0, 4, 0, 7))) + command(14, bytes.fromhex(MESSAGE))
    frame_kind = NEWER
    # Over the phone's own set: the requests alone.
    for name, frame_kind in (('over', NEWER), ('over15', OLDER)):
        files |= {f'{name}-ask': HEAD + questions(), f'{name}-full': HEAD + full()}
    frame_kind = NEWER
    files |= {'moderate': HEAD + by_name('1_Moderate'), 'order-on': order(True), 'order-off': order(False)}
    for name, body in files.items():
        open(f'{folder}/{name}.bin', 'wb').write(body)
    with open(f'{folder}/sizes', 'w') as sizes:
        for name in ('named-ask', 'named-full', 'older-ask', 'older-full'):
            sizes.write(f'{name[6:]} {len(files[name])}\n')


def order(on):
    """The file that orders a Helio's engineering messages, made another way."""
    source = open(__file__.rsplit('/', 3)[0] + '/efira-mtkd.c').read()
    reports = [int(n) for n in re.findall(r'\d+', re.sub(r'/\*.*?\*/', '', re.search(r' REPORTS\[\] = \{(.*?)\};', source, re.S)[1], flags=re.S))]
    message, sap, sender, *tasks = mddb.ORDER
    out = HEAD
    for l4c in tasks:
        table = bytearray(1024)
        for n in reports if on else ():
            table[n] = 1
        body = struct.pack('<B5HII', 2, 0x10, 0x18, sender, l4c, sap, message, 1028) + bytes(2) + struct.pack('<I', 1028) + bytes(13) + struct.pack('<BBH', 1, 0, 1028) + table
        head = b'\x40\x0D' + struct.pack('<H', len(body))
        out += bytes.fromhex('acdbcfe5') + head + body + bytes.fromhex('00ff04000000') + bytes([sum(body) & 0xFF, sum(head) & 0xFF])
    return out


def muxz_head(chip, software):
    field = lambda tag, text: bytes([tag]) + struct.pack('<H', len(text) + 1) + text.encode() + b'\0'
    return b'MUZ\x1a' + field(0xA0, chip) + field(0xA1, software) + b'MUZ\x1a'


def flush_head(head, counter):
    """[head] with what a flush's file has besides: the second (put in as it is copied), the zone, the modem's counter, its name."""
    return head[:-4] + b'\5' + struct.pack('<HIII', 29, 0, 3600, counter) + b'2026_0000_000000\0' + head[-4:]


REQUEST = bytes.fromhex('17080000acdbcfe5')


def count(ms):
    """The text trace's counter, 64 µs a step."""
    return bytes.fromhex('151000000005f8fd0101') + (70_000_000 + ms * 1000 // 64).to_bytes(6, 'little')


def event(number):
    """A record without a time of its own."""
    return bytes([0x16]) + (28).to_bytes(3, 'little') + struct.pack('<i', number) + bytes(20)


def held():
    """A recording that begins with what the modem had held: the end of the one before, a silence of 200 s, then 500 s of its
    memory, an event every 10 s, and the recording's own 3 s. In frames, a request before the first, the second and the third
    of the logger's reads."""
    before = b''.join(count(ms) + event(ms // 100) for ms in range(-710_000, -700_000, 100))
    memory = [count(ms) + (event(ms // 1000) if ms % 10_000 == 0 else b'') for ms in range(-500_000, 0, 500)]
    own = [count(ms) + (event(1000 + ms // 100) if ms % 100 == 0 else b'') for ms in range(0, 3000, 20)]
    cut = len(memory) - 20
    # Text traces besides, so that the file grows for a while, as a logger's does.
    rnd = random.Random(5)
    text = lambda: bytes([0x15]) + (50_000).to_bytes(3, 'little') + bytes(4) + rnd.randbytes(49_992)
    return [REQUEST, before, b''.join(memory[:cut]), REQUEST, b''.join(memory[cut:] + own[:20]), REQUEST] + [text() + b''.join(own[i:i + 10]) for i in range(20, len(own), 10)]


def framed(body):
    return struct.pack('<IIII', 0x10EFCAAC, len(body), 0x10, 0x10EFCAAC ^ len(body) ^ 0x10) + body


def rings():
    """The logger's memory at nine flushes, as frames: three events after each value of the counter, 20 ms apart, and a flush
    between the first of them and the second. It holds 2 s and moves on by 200 ms, so a file has most of the one before;
    before the 7th it let go 500 ms that no file had, before the 8th the modem started over with its counter."""
    rnd = random.Random(11)
    count_at = lambda ms, base: bytes.fromhex('151000000005f8fd0101') + (base + ms * 1000 // 64).to_bytes(6, 'little')
    def frames(since, ends, base, first):
        out, body, begun = [], b'', since
        for ms in range(since, max(ends) + 20, 20):
            n = first + 3 * (ms - since) // 20
            body += count_at(ms, base) + event(n)
            if ms in ends:
                out.append((begun, ms, framed(body)))
                body, begun = b'', ms
            body += event(n + 1) + event(n + 2)
            if ms % 100 == 80:
                body += bytes([0x15]) + (30_000).to_bytes(3, 'little') + bytes(4) + rnd.randbytes(29_992)
                out.append((begun, ms, framed(body)))
                body, begun = b'', ms + 20
        return out
    ends = [2000 + 200 * k for k in range(6)] + [5500]
    before, after = frames(0, ends, 70_000_000, 0), frames(0, [1500, 1700], 3_000_000, 10_000)
    files = [[f for f in before if f[0] >= end - 2000 and f[1] <= end] for end in ends]
    return files + [[f for f in after if f[1] <= end] for end in (1500, 1700)]


def seconds():
    """Four flushes 2.7 s apart of a memory of 6 s: ten records a second, each with its moment as the modem's ms."""
    frames, rnd = [], random.Random(13)
    for ms in range(0, 14_100, 100):
        if ms % 300 == 0:
            frames.append([ms, ms, b''])
        frames[-1][1] = ms
        frames[-1][2] += count(ms) + record(0x11, 0x9001, ms // 100, 1_000_000 + ms, 60) + bytes([0x15]) + (20_000).to_bytes(3, 'little') + bytes(4) + rnd.randbytes(19_992)
    return [[(a, b, framed(f)) for a, b, f in frames if end - 6000 <= a < end] for end in range(6000, 14_101, 2700)]


def ring_events(files):
    """What a reader that takes each record once gets: (event, its file)."""
    told = {}
    for k, file in enumerate(files):
        for _, _, frame in file:
            for at in range(len(frame) - 28):
                if frame[at:at + 4] == b'\x16\x1c\0\0' and frame[at + 8:at + 28] == bytes(20):
                    told.setdefault(struct.unpack_from('<i', frame, at + 4)[0], k)
    return told


def make(folder):
    rnd = random.Random(7)
    log, frame, number = bytearray(), bytearray(), 0
    while number < RECORDS:
        # One in a few thousand is as long as a busy modem's longest.
        frame += record(0x11, 0x9001 if number % 3 else 0x7001, number, 5_000_000 + number // 8, 300_000 if number % 20011 == 9 else rnd.randrange(24, 160))
        number += 1
        if len(frame) > 500_000 or number == RECORDS:
            log += struct.pack('<IIII', 0x10EFCAAC, len(frame), 0x10, 0x10EFCAAC ^ len(frame) ^ 0x10) + frame
            frame = bytearray()
    filters(folder)
    head = muxz_head('MT6899', 'MOLY.NR17.R2')
    # Of other generations, of the same length: follow.sh puts them on the same logs.
    for number, chip, software in ((15, 'MT6833', 'MOLY.NR15.R3'), (16, 'MT6895', 'MOLY.NR16.R1'), (99, 'MT9999', 'MOLY.NR99.R1')):
        open(f'{folder}/{number}.head', 'wb').write(muxz_head(chip, software))
    half = len(log) // 2 + 12345   # in the middle of a frame and of a record
    # The same first half after the modem's answers: to the questions, and to the requests that turn its IDs on.
    def said(answers):
        body = b''.join(answers)
        return struct.pack('<IIII', 0x10EFCAAC, len(body), 0x10, 0x10EFCAAC ^ len(body) ^ 0x10) + body + bytes(log[:2_000_000])
    named = [answer(k + 1, 9, b'\2\0' + bytes((len(r), 0)) + b''.join(struct.pack('<HH', *x) for x in r)) for k, (_, _, r) in enumerate(KINDS)]
    taken = [answer(k + 1, 8, b'') for k in range(sum(len(r) for _, _, r in KINDS))]
    older = muxz_head('MT6765', 'MOLY.LR12A.R')
    for name, part in (('a', log[:half]), ('b', log[half:]), ('ask', said(named)), ('full', said(taken))):
        out, i = bytearray(head), 0
        while i < len(part):
            size = rnd.choice((65536, 65536, 131072, 262144, 777))
            out += packed(bytes(part[i:i + size]))
            i += size
        open(f'{folder}/{name}.muxz', 'wb').write(out)
    # In pieces of whole blocks, inside and out: a report ordered can come between any two.
    out, held_back, k = bytearray(older), b'', 0
    for one in blocks(classic(rnd), rnd) + [None]:
        held_back += one or b''
        if one and len(held_back) < 100_000:
            continue
        middle = rnd.randrange(1, len(held_back))
        out += packed(held_back[:middle]) + packed(held_back[middle:])
        open(f'{folder}/c.{k:02}', 'wb').write(out)
        out, held_back, k = bytearray(), b'', k + 1
    a = open(f'{folder}/a.muxz', 'rb').read()
    b = open(f'{folder}/b.muxz', 'rb').read()
    open(f'{folder}/pls.muxz', 'wb').write(a + b[len(older):])
    report = struct.pack('<HIH', 752, 0, mddb.ORDERED) + bytes(80)
    open(f'{folder}/report', 'wb').write(packed(block(0xFF00, bytes((0x20, 0)) + struct.pack('<HI', len(report), 0) + report)))
    open(f'{folder}/db.EDB', 'wb').write(mddb.made())
    open(f'{folder}/meta.EDB', 'wb').write(b'CATD' + bytes(5000))
    open(f'{folder}/inject.muxz', 'wb').write(inject_muxz())
    # A log in pieces of whole frames, for what comes between any two: the answers to requests sent during it.
    framed = lambda body: packed(struct.pack('<IIII', 0x10EFCAAC, len(body), 0x10, 0x10EFCAAC ^ len(body) ^ 0x10) + body)
    open(f'{folder}/h.muxz', 'wb').write(head + b''.join(framed(body) for body in held()))
    open(f'{folder}/second', 'w').write(str(len(flush_head(head, 0)) - 4 - 29))
    for name, k, file in [('ring', k, f) for k, f in enumerate(rings())] + [('sec', k, f) for k, f in enumerate(seconds())]:
        counter = 70_000_000 + (6000 + 2700 * k) * 1000 // 64 if name == 'sec' else (3_000_000 if k > 6 else 70_000_000) + file[-1][1] * 1000 // 64
        whole, at, out = b''.join(f for _, _, f in file), 0, bytearray(flush_head(head, counter))
        while at < len(whole):
            size = rnd.choice((65536, 20000, 777))
            out += packed(whole[at:at + size])
            at += size
        open(f'{folder}/{name}{k + 1}.muxz', 'wb').write(out)
    for k in range(20):
        open(f'{folder}/s.{k}', 'wb').write(framed(b''.join(record(0x11, 0x9001, 100 * k + n, 5_000_000, 200) for n in range(100))))
    for generation, chip, software in (('', 'MT6899', 'MOLY.NR17.R2'), (15, 'MT6833', 'MOLY.NR15.R3'), (99, 'MT9999', 'MOLY.NR99.R1')):
        open(f'{folder}/top{generation}', 'wb').write(muxz_head(chip, software))
    open(f'{folder}/said-ask', 'wb').write(framed(b''.join(named)))
    open(f'{folder}/said-full', 'wb').write(framed(b''.join(taken)))
    json.dump({'bytes': len(log), 'held': sum(16 + len(body) for body in held())}, open(f'{folder}/made.json', 'w'))


def run(folder, d, serial):
    made = json.load(open(f'{folder}/made.json'))
    adb = ['adb'] + (['-s', serial] if serial else [])
    failed = []
    sock = f'efira-follow-{os.getpid()}'

    def sh(command):
        return subprocess.run(adb + ['shell', command], capture_output=True, text=True, stdin=subprocess.DEVNULL).stdout

    def check(case, what, good, told=''):
        print(('ok: ' if good else 'FAILED: ') + f'{case}: {what}' + ('' if good else f' {told}'), flush=True)
        if not good:
            failed.append(what)

    class Helper:
        def __init__(self, case, more='', folder='log'):
            self.of = f'{d}/{case}'
            self.p = subprocess.Popen(adb + ['shell', '-T', f'cd {d}/{case} && CASE={case} exec ./helper -follow {d}/{case}/{folder} {more} -bridge {d}/{case}/bridge -bridge-ds {d}/{case}/EfiraLog_dynamic.ds -emd-socket {sock}-{case} -redirect-base {d}/{case}/base'], stdin=subprocess.PIPE, stdout=subprocess.PIPE)

        def ask(self, **body):
            self.p.stdin.write((json.dumps(body, separators=(',', ':')) + '\n').encode())
            self.p.stdin.flush()
            return json.loads(self.p.stdout.readline())

        def until(self, good, seconds):
            end = time.time() + seconds
            while True:
                state = self.ask(cmd='state')
                if good(state) or time.time() > end:
                    return state
                time.sleep(0.3)

        def raw(self, all, seconds, good):
            """The raw stream until [good] says so of the bytes by entry kind and their number."""
            sums, counts, since, end = {}, {}, 0, time.time() + seconds
            while not good(sums, counts) and time.time() < end:
                self.p.stdin.write(('{"cmd":"diag","since":%d%s}\n' % (since, ',"all":true' if all else '')).encode())
                self.p.stdin.flush()
                head = json.loads(self.p.stdout.readline())
                data, at = self.p.stdout.read(head['bytes']) if head['bytes'] else b'', 0
                since = head['last']
                if head['lost']:
                    sums['lost'] = sums.get('lost', 0) + head['lost']
                while at < len(data):
                    kind, size = data[at], int.from_bytes(data[at + 10:at + 14], 'little')
                    sums[kind] = sums.get(kind, 0) + size
                    counts[kind] = counts.get(kind, 0) + 1
                    at += 14 + size
                if not data:
                    time.sleep(0.1)
            return sums, counts

        def close(self):
            self.p.stdin.close()
            self.p.wait(8)

        def leave(self):
            """Closed, and its guard gone too: that stops the logger in its own time."""
            self.close()
            for _ in range(60):
                if not sh(f"pgrep -f '[h]elper -follow {self.of}/'").strip():
                    break
                time.sleep(0.2)

    def whole(case):
        h = Helper(case)
        check(case, 'the modem channel is refused', h.ask(cmd='at', line='AT').get('error') == 'not without root')
        s = h.until(lambda s: s['bytes'] == made['bytes'], 25)
        check(case, 'every byte and record of both files', (s['bytes'], s['records'], s['bad']) == (made['bytes'], RECORDS, 0), s)
        check(case, 'the modem named', 'NR17' in s['hw'] and s['sw'] == 'MT6899', s)
        h.leave()
        check(case, 'the logger stopped', sh(f'cat {d}/{case}/am.log').split() == ['start', 'stop'])

    def goesback(case):
        """What the modem had held is not of now: told with its own time, once, and nothing of before a long silence."""
        sh(f'touch {d}/{case}/held {d}/{case}/slow')
        h = Helper(case)
        s = h.until(lambda s: s['bytes'] >= made['held'], 20)
        came = time.time()
        now = float(sh('date +%s.%N')) - (time.time() - came) / 2
        told = {int.from_bytes(bytes.fromhex(m['hex'])[4:8], 'little', signed=True): m['t'] / 1000 for m in h.ask(cmd='recent', since=0)['msgs']}
        check(case, 'every byte counted once', (s['bytes'], s['bad']) == (made['held'], 0), s)
        check(case, 'all of its memory and its own, none from before the silence', sorted(told) == list(range(-500, 0, 10)) + list(range(1000, 1030)), sorted(told))
        off = [told.get(n, 0) - told.get(1029, 0) - (n - 2.9 if n < 0 else (n - 1029) / 10) for n in told]
        check(case, 'each at its own time', all(abs(x) < 0.2 for x in off), (min(off), max(off)))
        check(case, 'the last of them now', 0 <= now - told.get(1029, 0) < 5, now - told.get(1029, 0))
        h.leave()

    def killed(case):
        sh(f'touch {d}/{case}/named')
        h = Helper(case)
        h.until(lambda s: s['bytes'] > 0 and sh(f'ls {d}/{case}/menu').count('Efira'), 12)
        # The helper, not the process it left to watch it (its child): collect the parents before killing any.
        sh(f"all=\" $(pgrep -f '[h]elper -follow {d}/{case}/' | tr '\\n' ' ')\"; "
           f"for p in $all; do up=$(cut -d' ' -f4 /proc/$p/stat); case \"$all\" in *\" $up \"*) ;; *) echo $p ;; esac; done > {d}/{case}/kill; "
           f"for p in $(cat {d}/{case}/kill); do kill -9 $p; done")
        # The guard stops the logger on its own time (it runs beside a busy log writer).
        for _ in range(100):
            if sh(f'cat {d}/{case}/am.log').split() == ['start', 'stop']:
                break
            time.sleep(0.3)
        check(case, 'and left with its own small filter', same(case, 'menu/' + FILE, 'named-rest'))
        check(case, 'the logger stopped after kill -9', sh(f'cat {d}/{case}/am.log').split() == ['start', 'stop'], sh(f'cat {d}/{case}/am.log'))

    def recording(case):
        sh(f'CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1')
        h = Helper(case)
        s = h.until(lambda s: s['agent'], 8)
        check(case, 'a log already recorded is joined', s['agent'] and s['bad'] == 0, s)
        h.leave()
        check(case, 'and left running', sh(f'cat {d}/{case}/am.log').split() == ['start'])

    def again(case):
        """Another helper right after the first: what it joined is still being stopped by that one's guard."""
        h = Helper(case)
        h.until(lambda s: s['agent'], 10)
        h.close()
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and told(case) == ['start', 'stop', 'start'], 40)
        check(case, 'the log is begun anew', s['agent'] and not s['error'] and told(case) == ['start', 'stop', 'start'], (s, told(case)))
        h.leave()
        check(case, 'and stopped with it', told(case) == ['start', 'stop', 'start', 'stop'] and marks(case) == [], (told(case), marks(case)))

    # ── A run left behind: its helper and guard gone at once ──

    def marks(case):
        """What the helpers have noted of their runs."""
        return sh(f'ls -a {d}/{case} | grep efira-mtk-log').split()

    def together(case):
        """The helper, its guard and whatever they were sending, killed at once: so does Android."""
        sh(f"kill -9 $(pgrep -f '[h]elper -follow {d}/{case}/')")
        time.sleep(0.5)

    def writing(case, folder='log'):
        size = lambda: sh(f'cat {d}/{case}/{folder}/*/*.muxz.tmp 2>/dev/null | wc -c').strip()
        first = size()
        time.sleep(1.5)
        return size() != first

    def ends_by(case, s, *stops):
        """What the state says of the recording: the file it is noted in, and the commands that stop it; none, no recording of this helper's."""
        run = {'run': './' + marks(case)[0], 'stops': list(stops)} if stops else {}
        check(case, f'told how it is stopped: {", ".join(stops) or "not by this one"}', {k: s[k] for k in ('run', 'stops') if k in s} == run, (s.get('run'), s.get('stops'), marks(case)))

    def alone(case, s):
        """The app, left alone with the logger, sends it what it was told: one command after the other."""
        for command in s['stops']:
            sh(f'CASE={case} {d}/am broadcast -e cmd_name {command} --ei cmd_target 2')
        time.sleep(1.5)

    def begin(case):
        """The logger started by somebody else, or by itself after a restart of the phone."""
        sh(f'CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1.5')

    def begun(case, more=''):
        """A run read, then left behind."""
        sh(f'cd {d}/{case}; touch named slow dated; echo one > boot')
        h = Helper(case, more)
        s = h.until(lambda s: s['agent'], 15)
        together(case)
        check(case, 'the logger records on', s['agent'] and told(case)[-1:] == ['start'] and writing(case) and len(marks(case)) == 1, (s, told(case), marks(case)))
        ends_by(case, s, 'stop')
        return s

    def restarted(case):
        """The phone restarted: the file cut short, the clock of its start and its name anew."""
        sh(f'cd {d}/{case}; touch cut; sleep 1.5; rm cut; echo two > boot; date +%s > started; sleep 1.1')

    def ended(case, before, own=('start',), after=('stop',), more=''):
        """The next helper stops what was left behind, begins its own, and that ends as any other."""
        h = Helper(case, more)
        first = h.ask(cmd='state')
        s = h.until(lambda s: s['agent'] and told(case) == before + ['stop', *after[1:], *own], 40)
        check(case, 'the next one stops it, then begins its own', s['agent'] and not s['error'] and told(case) == before + ['stop', *after[1:], *own], (s, told(case)))
        check(case, 'told so, and never joined', 'left behind is stopped' in s['start'] and 'already recording' not in s['start'] and not first['agent'] and not first['error'], (first, s['start']))
        check(case, 'with one note, its own', len(marks(case)) == 1, marks(case))
        h.leave()
        check(case, 'which ends as any other', ends(case, before + ['stop', *after[1:], *own, *after]) and marks(case) == [] and not writing(case), (told(case), marks(case)))

    def joined(case, before):
        """Somebody else's recording: read, and left running."""
        h = Helper(case)
        s = h.until(lambda s: s['agent'], 15)
        check(case, "somebody else's is read", s['agent'] and "somebody else's recording" in s['start'] and 'already recording' in s['start'], s)
        h.leave()
        check(case, 'and left running', told(case) == before and writing(case), told(case))

    def leftbehind(case):
        begun(case)
        ended(case, ['start'])
        check(case, 'the filter at rest', same(case, 'menu/' + FILE, 'named-rest'))

    def leftalone(case):
        """The app stopped the logger by itself meanwhile; what else there was to do is done by the next helper."""
        alone(case, begun(case))
        check(case, 'stopped by the app, noted still', not writing(case) and told(case) == ['start', 'stop'] and len(marks(case)) == 1, (told(case), marks(case)))
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and told(case) == ['start', 'stop', 'stop', 'start'], 40)
        check(case, 'the run is ended, then the next begun', s['agent'] and not s['error'] and told(case) == ['start', 'stop', 'stop', 'start'] and 'a run left behind is ended' in s['start'] and len(marks(case)) == 1, (s, told(case), marks(case)))
        ends_by(case, s, 'stop')
        h.leave()
        check(case, 'which ends as any other', ends(case, ['start', 'stop', 'stop', 'start', 'stop']) and marks(case) == [], (told(case), marks(case)))

    def leftshared(case):
        """Its storage is given back in between."""
        sh(f'echo device_storage > {d}/{case}/storage')
        more = f'-follow {d}/{case}/shared -public device_storage'
        begun(case, more=more)
        ended(case, [MOVED, 'start'], own=(MOVED, 'start'), after=('stop', BACK), more=more)

    def lefttheirs(case):
        """Stopped by hand since, and another recording begun: that is nobody's to stop. Once it is over, what was left is done."""
        begun(case)
        sh(f'touch {d}/{case}/stop; sleep 1.5')
        begin(case)
        joined(case, ['start', 'start'])
        check(case, 'the note is kept meanwhile', len(marks(case)) == 1, marks(case))
        sh(f'touch {d}/{case}/stop; sleep 1.5')
        h = Helper(case)
        s = h.until(lambda s: s['agent'], 30)
        check(case, 'then ended', s['agent'] and told(case) == ['start', 'start', 'stop', 'start'] and 'a run left behind is ended' in s['start'] and len(marks(case)) == 1, (s, told(case), marks(case)))
        h.leave()
        check(case, 'nothing noted any more', marks(case) == [], marks(case))

    def leftjoined(case):
        """Killed beside somebody else's recording: nothing was left to be done."""
        sh(f'cd {d}/{case}; touch named slow dated')
        begin(case)
        h = Helper(case)
        h.until(lambda s: s['agent'], 15)
        together(case)
        h = Helper(case)
        s = h.until(lambda s: s['agent'], 15)
        check(case, 'read again', s['agent'] and 'already recording' in s['start'] and 'left behind' not in s['start'] and len(marks(case)) == 1, (s, marks(case)))
        ends_by(case, s)
        h.leave()
        check(case, 'and left running', told(case) == ['start'] and writing(case) and marks(case) == [], (told(case), marks(case)))

    def leftrestart(case):
        """The logger goes on by itself after a restart of the phone, in a folder of another name."""
        begun(case)
        restarted(case)
        begin(case)
        ended(case, ['start', 'start'])

    def leftpruned(case):
        """The same, and the logger has deleted the run's own folder since: told by the moment."""
        begun(case)
        restarted(case)
        sh(f'rm -r {d}/{case}/log/*')
        begin(case)
        ended(case, ['start', 'start'])

    def leftlater(case):
        """The same, but begun long after the restart: that may have been anybody."""
        begun(case)
        restarted(case)
        sh(f'cd {d}/{case}; rm -r log/*; echo $(($(date +%s) - 2000)) > started')
        begin(case)
        joined(case, ['start', 'start'])

    def leftstopped(case):
        """Somebody has stopped the logger after the restart, and begun a recording of their own."""
        begun(case)
        restarted(case)
        begin(case)
        sh(f'touch {d}/{case}/stop; sleep 1.5')
        begin(case)
        joined(case, ['start'] * 3)

    def leftothers(case):
        """Somebody else's recording since, and the run's own folder deleted for it: what goes on after a restart may be theirs."""
        begun(case)
        sh(f'touch {d}/{case}/stop; sleep 1.5; rm -r {d}/{case}/log/*')
        begin(case)
        restarted(case)
        begin(case)
        joined(case, ['start'] * 3)

    def leftclosed(case):
        """Stopped by hand shortly before a restart: what somebody begins long after it is theirs."""
        begun(case)
        sh(f'touch {d}/{case}/stop; sleep 1.5')
        restarted(case)
        sh(f'cd {d}/{case}; echo $(($(date +%s) - 2000)) > started; touch -d "$(date -d @$(($(date +%s) - 2060)) +%Y-%m-%dT%H:%M:%S)" log/*/*.muxz')
        begin(case)
        joined(case, ['start', 'start'])

    def leftunseen(case):
        """Killed between the word to start and the first file: the recording is the run's."""
        sh(f'cd {d}/{case}; touch named slow dated lazy; echo one > boot')
        h = Helper(case)
        h.until(lambda s: 'logger: start' in s['start'], 6)
        together(case)
        time.sleep(3)
        check(case, 'the logger begins all the same', told(case) == ['start'] and writing(case) and len(marks(case)) == 1, (told(case), marks(case)))
        ended(case, ['start'])

    def leftunheard(case):
        """The logger never began, and long after somebody starts it by hand."""
        sh(f'cd {d}/{case}; touch named slow dated never; echo one > boot')
        h = Helper(case)
        h.until(lambda s: 'logger: start' in s['start'], 6)
        time.sleep(1)
        together(case)
        sh(f'sleep 8; rm {d}/{case}/never')
        begin(case)
        joined(case, ['start', 'start'])

    def downearly(case):
        """The phone shut down right after the start: the stop may have come first, so that is kept in mind."""
        sh(f'cd {d}/{case}; touch named slow dated lazy; echo one > boot')
        h = Helper(case)
        h.until(lambda s: 'logger: start' in s['start'], 6)
        sh(f'touch {d}/{case}/down')
        time.sleep(5)
        together(case)
        check(case, 'noted still', 'stop' in told(case) and len(marks(case)) == 1, (told(case), marks(case)))

    def leftoff(case):
        """The phone restarted, and nothing is recorded: the cut file is nobody's."""
        begun(case)
        restarted(case)
        h = Helper(case)
        s = h.until(lambda s: s['agent'], 30)
        check(case, 'ended, then begun', s['agent'] and told(case) == ['start', 'stop', 'start'] and 'already recording' not in s['start'] and len(marks(case)) == 1, (s, told(case), marks(case)))
        h.leave()
        check(case, 'nothing noted any more', marks(case) == [], marks(case))

    def leftdeaf(case):
        """A stop that does not get through: noted still, for the next helper."""
        sh(f'cd {d}/{case}; touch named slow dated misses; echo one > boot')
        h = Helper(case)
        h.until(lambda s: s['agent'], 15)
        h.close()
        for _ in range(80):
            if not sh(f"pgrep -f '[h]elper -follow {d}/{case}/'").strip():
                break
            time.sleep(0.2)
        check(case, 'the logger records on, and that is kept in mind', told(case) == ['start', 'stop'] and writing(case) and len(marks(case)) == 1, (told(case), marks(case)))
        ended(case, ['start', 'stop'])

    def down(case):
        """The phone is being shut down: the logger is stopped at once, not to go on at the next start, and none is begun."""
        sh(f'cd {d}/{case}; touch named slow dated; echo one > boot')
        h = Helper(case)
        h.until(lambda s: s['agent'], 15)
        sh(f'touch {d}/{case}/down')
        began = time.time()
        check(case, 'stopped', ends(case, ['start', 'stop']) and time.time() - began < 6, (told(case), time.time() - began))
        time.sleep(2)
        s = h.ask(cmd='state')
        check(case, 'closed, nothing left to be done, and the helper still answers', not writing(case) and marks(case) == [] and 'being shut down' in s['start'], (marks(case), s))
        time.sleep(6)
        check(case, 'nor started again', told(case) == ['start', 'stop'], told(case))
        h.leave()
        check(case, 'or stopped once more', told(case) == ['start', 'stop'], told(case))

    def ending(case, more=''):
        """The helper run to end what was left, and for nothing else; what it says."""
        return sh(f'cd {d}/{case} && CASE={case} ./helper -end -follow {d}/{case}/log {more} -redirect-base {d}/{case}/base </dev/null').strip()

    def leftunread(case):
        """Nobody reads the log any more: it is stopped and none begun."""
        begun(case)
        said = ending(case)
        check(case, 'stopped', 'left behind is stopped' in said and told(case) == ['start', 'stop'] and marks(case) == [] and not writing(case), (said, told(case), marks(case)))
        began = time.time()
        check(case, 'and nothing to do the next time', ending(case) == '' and told(case) == ['start', 'stop'] and time.time() - began < 5, (told(case), time.time() - began))
        begin(case)
        check(case, "somebody else's is not touched", ending(case) == '' and told(case) == ['start', 'stop', 'start'] and writing(case), told(case))

    def besideread(case):
        """The same beside a helper at work."""
        sh(f'cd {d}/{case}; touch named slow dated')
        h = Helper(case)
        h.until(lambda s: s['agent'], 15)
        said = ending(case)
        s = h.ask(cmd='state')
        check(case, 'left alone', said == '' and told(case) == ['start'] and s['agent'] and len(marks(case)) == 1 and writing(case), (said, told(case), s, marks(case)))
        h.leave()
        check(case, 'and stopped by its own', ends(case, ['start', 'stop']) and marks(case) == [], (told(case), marks(case)))

    def beside(case):
        """Another helper alive: the second joins its recording and takes nothing with it."""
        sh(f'cd {d}/{case}; touch named slow dated')
        first = Helper(case)
        first.until(lambda s: s['agent'], 15)
        second = Helper(case)
        s = second.until(lambda s: s['agent'], 15)
        check(case, 'the second joins', s['agent'] and 'already recording' in s['start'] and 'left behind' not in s['start'] and len(marks(case)) == 2, (s, marks(case)))
        second.close()
        time.sleep(3)
        s = first.ask(cmd='state')
        check(case, 'the first reads on', s['agent'] and not s['error'] and told(case) == ['start'] and writing(case) and len(marks(case)) == 1, (s, told(case), marks(case)))
        first.leave()
        check(case, 'and stops it', ends(case, ['start', 'stop']) and marks(case) == [], (told(case), marks(case)))

    def leftpls(case):
        """The daemon left in its PLS mode, its path in shared storage."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named')
        lines = lambda: sh(f'cat {d}/{case}/pls.log 2>/dev/null').splitlines()
        h = Helper(case)
        h.until(lambda s: s.get('pls_files', 0) >= 1, 25)
        together(case)
        time.sleep(2)
        before, whole = lines(), ['silent_log_path,/data', 'silent_log_path,/data']
        h = Helper(case)
        s = h.until(lambda s: s.get('pls_files', 0) >= 1, 45)
        after = lines()[len(before):]
        check(case, '/data back, then its own', 'silent_log_path,/data' not in before and after[:2] == whole and 'deep_start,3' in after[2:] and s['pls_files'] >= 1 and len(marks(case)) == 1, (before, after, marks(case)))
        check(case, 'the logger stopped in between', told(case)[:3] == ['stop', 'start', 'stop'], told(case))
        h.leave()
        check(case, 'and once more at the end', lines()[-2:] == whole and marks(case) == [], (lines()[-4:], marks(case)))

    def leftalonepls(case):
        """The same with the daemon still refusing to stop: the app frees it first."""
        lines, sent = pls_daemon(case, 'loses')
        h = Helper(case)
        for _ in range(200):
            if not sh(f'test -e {d}/{case}/loses && echo yes').strip():
                break
            time.sleep(0.1)
        s = h.ask(cmd='state')
        together(case)
        ends_by(case, s, 'pull_mdlog_stop', 'stop')
        runs = lambda: sh(f'ls {d}/{case}/dm | grep -E "noted|run"').split()
        was = runs()
        alone(case, s)
        check(case, 'freed, then stopped', was == ['noted', 'run'] and runs() == [] and 'stop' not in lines('refused.log'), (was, runs(), lines('refused.log')))

    def leftbridge(case):
        """Where the folder is closed to this user, what goes on there is taken for the run's."""
        sh(f'cd {d}/{case}; touch appbridge named slow dated noauto')
        h = Helper(case, '-closed')
        h.until(lambda s: s['agent'], 45)
        together(case)
        h = Helper(case, '-closed')
        s = h.until(lambda s: s['agent'] and told(case) == ['start', 'stop', 'start'], 45)
        check(case, 'stopped, then begun and copied out anew', s['agent'] and s['bridge'] and told(case) == ['start', 'stop', 'start'] and 'a run left behind is ended' in s['start'], (s, told(case)))
        h.leave()
        check(case, 'which ends as any other', ends(case, ['start', 'stop', 'start', 'stop']) and marks(case) == [], (told(case), marks(case)))

    def leftredirect(case):
        """The daemon left writing in shared storage: its own path is given back first."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; cd {d}/{case}; touch redirectapp named slow dated')
        lines = lambda: sh(f'cat {d}/{case}/emd_app.log 2>/dev/null').splitlines()
        more, there, back = f'-follow {base}/debuglogger/mdlog1', [f'silent_log_path,{base}'], ['silent_log_path,/data'] * 2
        h = Helper(case, more)
        h.until(lambda s: s['agent'], 30)
        together(case)
        check(case, 'the logger records on there', writing(case, 'base/debuglogger/mdlog1') and told(case) == ['stop', 'start'] and lines() == there * 3, (told(case), lines()))
        h = Helper(case, more)
        s = h.until(lambda s: s['agent'] and told(case)[:3] == ['stop', 'start', 'stop'] and told(case)[-1] == 'start' and len(told(case)) > 4, 45)
        check(case, 'stopped, its path back, then begun anew', s['agent'] and told(case) == ['stop', 'start', 'stop', 'stop', 'start'] and lines() == there * 3 + back + there * 3 and 'left behind is stopped' in s['start'], (s, told(case), lines()))
        h.leave()
        check(case, 'which ends as any other', ends(case, ['stop', 'start', 'stop', 'stop', 'start', 'stop']) and lines()[-2:] == back and marks(case) == [], (told(case), lines(), marks(case)))

    def againpls(case):
        """Another helper right after the first, where the recording can't be seen: it begins once that one's guard is through."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named')
        lines = lambda: sh(f'cat {d}/{case}/pls.log 2>/dev/null').splitlines()
        h = Helper(case)
        h.until(lambda s: s.get('pls_files', 0) >= 1, 25)
        h.close()
        h = Helper(case)
        s = h.until(lambda s: s.get('pls_files', 0) >= 2, 45)
        got = lines()
        end = got.index('silent_log_path,/data') if 'silent_log_path,/data' in got else 0
        check(case, 'read on, begun after the end of the first', s['pls_files'] >= 2 and got[end:end + 2] == ['silent_log_path,/data'] * 2 and got.count('silent_log_path,/data') == 2 and
              got[:end].count('deep_start,3') == 1 and got[end:].count('deep_start,3') == 1, (s['pls_files'], got))
        h.leave()
        check(case, 'and ended as any other', lines()[-2:] == ['silent_log_path,/data'] * 2 and marks(case) == [], (lines()[-4:], marks(case)))

    def leftorder(case):
        """A Helio's order in force: ended while the recording left behind can still carry that."""
        sh(f'cd {d}/{case}; mkdir -p log_config; : > log_config/filter_config; touch classic slow dated')
        h = Helper(case, '-no-choice')
        s = h.until(lambda s: s['filter'] == 'full', 30)
        together(case)
        check(case, 'the order stands', s['filter'] == 'full' and same(case, 'order.1', 'order-on') and told(case) == ['start'], (s, told(case)))
        h = Helper(case, '-no-choice')
        s = h.until(lambda s: s['filter'] == 'full' and told(case) == ['start', 'stop', 'start'], 40)
        check(case, 'ended, then given anew', s['filter'] == 'full' and told(case) == ['start', 'stop', 'start'] and same(case, 'order.2', 'order-off') and same(case, 'order.3', 'order-on') and lies(case) == [], (s, told(case), lies(case)))
        h.leave()
        check(case, 'which ends as any other', same(case, 'order.4', 'order-off') and ends(case, ['start', 'stop', 'start', 'stop']) and marks(case) == [], (told(case), marks(case)))

    def leftchoice(case):
        """Killed while the order's file lay there to be chosen: it is taken back even beside somebody else's recording, which had nothing else."""
        sh(f'cd {d}/{case}; mkdir -p log_config; : > log_config/filter_config; touch classic slow dated mute')
        h = Helper(case, '-no-choice')
        for _ in range(100):
            if CHOICE in lies(case) and same(case, 'order.1', 'order-on'):
                break
            time.sleep(0.1)
        together(case)
        lay = lies(case)
        sh(f'touch {d}/{case}/stop; sleep 1.5')
        begin(case)
        said = ending(case, '-no-choice')
        check(case, 'the file and the choice gone', CHOICE in lay and lies(case) == [] and "somebody else's recording" in said, (lay, lies(case), said))
        check(case, 'the recording goes on', told(case) == ['start', 'start', 'with-ours'] and len(marks(case)) == 1 and sh(f'ls {d}/{case}/log/*/c.muxz.tmp').count('c.muxz.tmp') == 1, (told(case), marks(case)))

    def leftjoinedchoice(case):
        """The same beside a recording that was somebody else's from the first."""
        sh(f'cd {d}/{case}; mkdir -p log_config; : > log_config/filter_config; touch classic slow dated mute')
        begin(case)
        h = Helper(case, '-no-choice')
        for _ in range(100):
            if CHOICE in lies(case) and same(case, 'order.1', 'order-on'):
                break
            time.sleep(0.1)
        together(case)
        lay = lies(case)
        ending(case, '-no-choice')
        check(case, 'the file and the choice gone, the recording not', CHOICE in lay and lies(case) == [] and marks(case) == [] and told(case) == ['start'] and sh(f'ls {d}/{case}/log/*/c.muxz.tmp').count('c.muxz.tmp') == 1, (lay, lies(case), marks(case), told(case)))

    def leftbetween(case):
        """Killed as it tells the logger to go over to its memory: the recording before goes on, and is the run's."""
        h = quieting(case, 'dated', 'lost')
        h.until(lambda s: s['filter'] == 'setting' and s['bytes'] > 0, 30)
        time.sleep(1.5)
        together(case)
        check(case, 'it goes on', told(case) == ['start'] and sh(f'ls {d}/{case}/log/*/c.muxz.tmp').count('c.muxz.tmp') == 1 and len(marks(case)) == 1, (told(case), marks(case)))
        sh(f'rm {d}/{case}/lost')
        h = quieting(case)
        s = h.until(lambda s: 'left behind is stopped' in s['start'] and told(case).count('start') >= 2, 40)
        check(case, 'stopped, then begun anew', 'left behind is stopped' in s['start'] and told(case)[:5] == ['start', 'pause', 'path', 'stop', 'start'], (s, told(case)))
        h.leave()
        check(case, 'nothing left lying', strewn(case) == [] and marks(case) == [], (strewn(case), marks(case)))

    def leftquiet(case):
        """Killed while the daemon keeps a Helio's log in memory, for an order."""
        h = quieting(case, 'unread')
        for _ in range(100):
            if 'memory' in told(case):
                break
            time.sleep(0.2)
        ends_by(case, h.ask(cmd='state'), 'deep_pause', f'silent_log_path,{d}/{case}/log', 'stop')
        together(case)
        h = quieting(case)
        s = h.until(lambda s: s['classic'], 40)
        check(case, 'the daemon gets its path back first', told(case)[:8] == ['start', 'pause', 'path', 'memory', 'pause', 'path', 'stop', 'start'] and s['classic'] and s['folder'] == f'{d}/{case}/log', (s, told(case)))
        h.leave()
        check(case, 'nothing left lying', strewn(case) == [] and marks(case) == [] and sh(f'cat {d}/{case}/quiet.path').strip() == f'{d}/{case}/log', (strewn(case), marks(case)))

    def leftasked(case):
        """Killed while the logger asks the person about a log on the public storage: its question goes, the storage is as it was."""
        before = [MOVED, 'start', 'stop', LENT, 'start']
        h = lending(case)
        asked(case, h)
        ends(case, before)
        ends_by(case, h.ask(cmd='state'), MOVED, 'stop')
        together(case)
        h = lending(case)
        s = h.until(lambda s: s['filter'] == 'once', 45)
        check(case, 'closed, then begun as usual', s['filter'] == 'once' and told(case) == before + ['quit', MOVED, 'stop', BACK, MOVED, 'start'] and laid(case) == [], (s, told(case), laid(case)))
        h.leave()
        check(case, 'nothing noted any more', marks(case) == [], marks(case))

    def leftlent(case):
        """Killed in the midst of that log: it is deleted."""
        sh(f'touch {d}/{case}/mute')
        h = lending(case)
        asked(case, h)
        sh(f'touch {d}/{case}/ok')
        for _ in range(60):
            if same(case, 'order.1', 'order-on'):
                break
            time.sleep(0.3)
        together(case)
        lay = laid(case)
        h = lending(case)
        s = h.until(lambda s: s['layout'] == 'ready' and s['folder'] == f'{d}/{case}/log', 45)
        check(case, 'the public log gone, on in the closed folder', lay != [] and laid(case) == [] and s['folder'] == f'{d}/{case}/log' and told(case)[5:] == [MOVED, 'stop', BACK, MOVED, 'start'], (lay, laid(case), s, told(case)))
        h.leave()

    def told(case):
        return sh(f'cat {d}/{case}/am.log 2>/dev/null').split()

    def ends(case, commands):
        """Whether the logger was told these; the last of them come from the guard, in its own time."""
        for _ in range(40):
            if told(case) == commands:
                return True
            time.sleep(0.3)
        return False

    def shared(case):
        """The log is on the public storage; the dump of a modem that stopped lies beside it."""
        sh(f'echo device_storage > {d}/{case}/storage; touch {d}/{case}/dump')
        h = Helper(case, f'-follow {d}/{case}/shared')
        s = h.until(lambda s: s['records'] == RECORDS, 25)
        check(case, 'read out of the second folder', (s['bytes'], s['records'], s['bad'], s['folder']) == (made['bytes'], RECORDS, 0, f'{d}/{case}/shared'), s)
        h.leave()

    def card(case):
        """The log is on a memory card."""
        sh(f"echo card > {d}/{case}/storage; mkdir -p {d}/{case}/cards/self {d}/{case}/cards/0000-0000/log")
        h = Helper(case, f"-follow '{d}/{case}/cards/*/log'")
        s = h.until(lambda s: s['agent'], 10)
        check(case, 'found under its name', s['agent'] and s['folder'] == f'{d}/{case}/cards/1234-ABCD/log', s)
        h.leave()

    MOVED, BACK = 'switch_logpath_system_data', 'switch_logpath_device_storage'

    def moved(case):
        """Told to use the closed folder before the start, and given the public storage back."""
        sh(f'echo device_storage > {d}/{case}/storage; touch {d}/{case}/refused')
        h = Helper(case, f'-follow {d}/{case}/shared -public device_storage')
        s = h.until(lambda s: s['agent'], 12)
        check(case, 'read out of the closed folder', s['agent'] and s['folder'] == f'{d}/{case}/log' and told(case) == [MOVED, 'start'], (s, told(case)))
        check(case, "what am said is told", 'am: java.lang.SecurityException: not today' in s['start'], s)
        h.leave()
        check(case, 'and given back once stopped', ends(case, [MOVED, 'start', 'stop', BACK]), told(case))

    def handed(case):
        """The logger was stopped by hand: nothing is stopped again, its storage is given back all the same."""
        sh(f'echo device_storage > {d}/{case}/storage')
        h = Helper(case, f'-follow {d}/{case}/shared -public device_storage')
        h.until(lambda s: s['agent'], 12)
        sh(f'touch {d}/{case}/stop')
        h.until(lambda s: 'stopped' in s['error'], 12)
        h.leave()
        time.sleep(1)
        check(case, 'only its storage given back', told(case) == [MOVED, 'start', BACK], told(case))

    def brief(case):
        """Gone right after it asked for the log: the stop does not get ahead of the start, which takes its time here."""
        sh(f'echo device_storage > {d}/{case}/storage; touch {d}/{case}/lazy')
        h = Helper(case, f'-follow {d}/{case}/shared -public device_storage')
        h.until(lambda s: 'logger: start' in s['start'], 5)
        h.leave()
        check(case, 'started, then stopped', ends(case, [MOVED, 'start', 'stop', BACK]), told(case))

    def shut(case):
        """The firmware keeps the shell user out of the logger's folder and the daemon socket too."""
        sh(f'mkdir -p {d}/{case}/log; chmod 0 {d}/{case}/log')
        h = Helper(case, f'-follow {d}/{case}/shared')
        s = h.until(lambda s: s['closed'], 12)
        check(case, 'told at once', s['closed'] and not s['no_file'] and 'closed' in s['error'], s)
        check(case, 'the logger path was tried and refused', s['redirect']['tried'] and not s['redirect']['ok'] and s['redirect']['step'] == 'connect' and s['redirect']['errno'] != 0 and s['redirect']['via'] == '' and s['redirect']['app']['tried'] and not s['redirect']['app']['sent'], s['redirect'])
        h.ask(cmd='log_start')
        time.sleep(3)
        h.leave()
        check(case, 'and the logger never started', told(case) == [], told(case))
        check(case, 'and the copy was not left behind', not sh(f'ls {d}/{case}/bridge {d}/{case}/EfiraLog_dynamic.ds 2>/dev/null').strip())
        sh(f'chmod 700 {d}/{case}/log')

    def redirect(case):
        """The shell user is kept out of the folder: the logger's daemon is told to write in shared storage instead."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log')
        sh(f'CASE={case} setsid {d}/fake_emd {sock}-{case} {d}/{case}/emd </dev/null >/dev/null 2>&1 & sleep 0.4')
        lines = lambda: sh(f'cat {d}/{case}/emd/emd.log 2>/dev/null').splitlines()
        h = Helper(case)
        s = h.until(lambda s: s['records'] == RECORDS, 30)
        check(case, 'read where the logger was told to write', s['redirect']['ok'] and s['redirect']['via'] == 'socket' and s['redirect']['step'] == 'accepted' and not s['redirect']['app']['tried'] and s['folder'] == f'{base}/debuglogger/mdlog1' and (s['bytes'], s['records'], s['bad']) == (made['bytes'], RECORDS, 0), s)
        check(case, 'the daemon got the shared base', lines()[:1] == [f'silent_log_path,{base}'], lines())
        h.leave()
        check(case, 'stopped and started on the new path', ends(case, ['stop', 'start', 'stop']), told(case))
        for _ in range(40):
            if 'silent_log_path,/data' in lines():
                break
            time.sleep(0.2)
        check(case, 'the daemon got its own path back', lines() == [f'silent_log_path,{base}', 'silent_log_path,/data'], lines())

    def redirectapp(case):
        """The daemon socket is closed to the shell user: its app sends the path command and gives it back."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp')
        lines = lambda: sh(f'cat {d}/{case}/emd_app.log 2>/dev/null').splitlines()
        h = Helper(case)
        s = h.until(lambda s: s['records'] == RECORDS, 30)
        check(case, 'read where the app told the daemon to write', s['redirect']['ok'] and s['redirect']['via'] == 'app' and s['redirect']['step'] == 'connect' and s['redirect']['errno'] != 0 and s['redirect']['app']['tried'] and s['redirect']['app']['sent'] and 'Broadcast completed' in s['redirect']['app']['result'] and s['folder'] == f'{base}/debuglogger/mdlog1' and (s['bytes'], s['records'], s['bad']) == (made['bytes'], RECORDS, 0), s)
        h.leave()
        check(case, 'stopped and started on the new path', ends(case, ['stop', 'start', 'stop']), told(case))
        for _ in range(40):
            if 'silent_log_path,/data' in lines():
                break
            time.sleep(0.2)
        check(case, 'the app gave the daemon its own path back', lines() == [f'silent_log_path,{base}'] * 3 + ['silent_log_path,/data'] * 2, lines())

    def pls(case):
        """The customer load keeps SD logs in /data: the flush mode copies each flush into shared storage."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named; mkdir -p {d}/{case}/menu; cp {d}/moderate.bin {d}/{case}/menu/catcher_filter_1_ulwctg_n_1_Moderate.bin')
        pdir = f'{base}/efira-mtk/mdlog1'
        cfg = f'{pdir}/debuglogger/mdlog1_config/filter_config'
        lines = lambda: sh(f'cat {d}/{case}/pls.log 2>/dev/null').splitlines()
        h = Helper(case)
        s = h.until(lambda s: s.get('pls_files', 0) >= 2, 25)
        check(case, 'the flush files are read', s.get('pls') and s.get('pls_files', 0) >= 2 and s['folder'] == f'{base}/efira-mtk' and (s['bytes'], s['records'], s['bad']) == (made['bytes'] * s['pls_files'], RECORDS * s['pls_files'], 0), s)
        check(case, 'the choice is gone once its filter was given', s.get('filter') == 'setting' and not sh(f'test -e {cfg} && echo yes').strip(), (s.get('filter'), sh(f'ls {d}/{case}/menu 2>/dev/null')))
        got = lines()
        switch = next((i for i in range(len(got) - 1) if got[i:i + 2] == ['setauto,3', 'deep_start,3']), -1)
        check(case, 'the logger was started in PLS mode', switch >= 0 and len(got) > switch + 2 and got[switch + 2] == f'silent_log_path,{pdir}', got)
        first = got.index('log_flush') if 'log_flush' in got else 0
        check(case, 'the path before the first flush, then once after each', got.count('log_flush') >= 2 and got[first - 1] == f'silent_log_path,{pdir}' and all(got[i + 1:i + 2] in ([f'silent_log_path,{pdir}'], []) and got[i + 2:i + 3] in (['log_flush'], []) for i, x in enumerate(got) if x == 'log_flush' and i > first), got)
        check(case, 'files known by their renaming, none left in /data', s['pls_told'] == s['pls_files'] and not sh(f'cat {d}/{case}/kept.log {d}/{case}/early.log 2>/dev/null').strip(), (s['pls_told'], s['pls_files']))
        h.leave()
        check(case, 'the logger stopped, its autostart left off, /data back', ends(case, ['stop', 'start', 'stop']) and lines()[-2:] == ['silent_log_path,/data'] * 2 and 'setauto,2' not in lines()[switch:], (lines(), told(case)))
        check(case, 'no flush file left', not sh(f'ls {pdir} 2>/dev/null').strip())

    def plsring(case):
        """Each flush gives the logger's whole memory: what the file before had is read once, at its own time."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named; echo ring > {d}/{case}/ring')
        files = rings()
        expected = ring_events(files)
        h = Helper(case)
        s = h.until(lambda s: s.get('pls_files', 0) >= len(files), 40)
        msgs = h.ask(cmd='recent', since=0)['msgs']
        got = [(struct.unpack_from('<i', bytes.fromhex(m['hex']), 4)[0], m['t']) for m in msgs]
        numbers = [n for n, _ in got]
        # Where the memory had let go of something, what comes before its first counter value can't be placed.
        check(case, 'every record once, in order', numbers == sorted(set(numbers)) and set(expected) - set(numbers) == set(), (len(numbers), len(set(numbers)), sorted(set(expected) - set(numbers))[:9]))
        for name, first, span in (('before the gap', 0, range(0, 451)), ('after it', 0, range(526, 827)), ('after the modem started over', 10_000, range(10_000, 10_256))):
            part = [(n, t) for n, t in got if n in span]
            off = [t - part[0][1] - ((n - first) // 3 - (part[0][0] - first) // 3) * 20 for n, t in part]
            check(case, f'each at its own time, {name}', len(part) > 200 and all(abs(x) <= 25 for x in off), (len(part), min(off, default=None), max(off, default=None)))
        check(case, 'the gap told', 480 <= s['lost_ms'] <= 520, s['lost_ms'])
        check(case, 'the start over told', s['start'].count('began anew') == 1, s['start'])
        once = sum(len(f) for f in {(k == 7 or k == 8, a, b): f for k, file in enumerate(files) for a, b, f in file}.values())
        read = sum(len(f) for file in files for _, _, f in file)
        check(case, 'the raw log without the repeats', once <= s['bytes'] <= once + len(files) * 65536 and s['bad'] == 0 and s['again'] > 0, (once, s['bytes'], read, s['again'], s['bad']))
        now = h.ask(cmd='records')['now']
        check(case, 'ages count to the newest record', -5 <= now - got[-1][1] < 100 or s['age'] > 6000, now - got[-1][1])
        h.leave()

    def plspast(case):
        """A poll sees the end of a flush file alone: what it would have been told at the seconds before is kept."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named {d}/{case}/paced; echo sec > {d}/{case}/ring; mkdir -p {d}/{case}/menu; cp {d}/moderate.bin {d}/{case}/menu/catcher_filter_1_ulwctg_n_1_Moderate.bin')
        h = Helper(case)
        told, since, end, files, polls = [], 0, time.time() + 40, 0, []
        while time.time() < end and files < 4:
            files = h.ask(cmd='state').get('pls_files', 0)
            last = h.ask(cmd='records', codes=[0x9001])
            polls.append(last)
            reply = h.ask(cmd='past', since=since, step=1000)
            told, since = told + reply['past'], reply['last']
            time.sleep(0.4)
        same = h.ask(cmd='records', codes=[0x9001], unless=last['now'])
        check(case, 'nothing new is not said again', same.get('same') is True and same['now'] == last['now'] and 'records' not in same, same)
        numbers = [x['number'] for x in told]
        check(case, 'two seconds inside each file after the first, once each', numbers == list(range(1, 7)), numbers)
        newest = lambda x: max((int.from_bytes(bytes.fromhex(r['hex'])[12:16], 'little') - 1_000_000, r['age']) for r in x['records'])
        moments = [newest(x)[0] for x in told]
        # The files end at 5.9, 8.6, 11.3 and 14.0 s.
        check(case, 'each with the records up to its moment', all(abs(a - b) <= 200 for a, b in zip(moments, [6900, 7900, 9600, 10600, 12300, 13300])), moments)
        check(case, 'their ages counted to it', all(0 <= newest(x)[1] <= 150 for x in told), [newest(x)[1] for x in told])
        apart = [b['now'] - a['now'] for a, b in zip(told[::2], told[1::2])]
        check(case, "a second apart, before the poll's own moment", all(abs(x - 1000) <= 2 for x in apart) and len(apart) == 3 and told[-1]['now'] < last['now'] and newest(last)[0] >= 13_900, (apart, newest(last)))
        # From a file to the next flush: not before the daemon is through with it, and without the path's own time (the
        # smallest: with several runs on one phone the others grow).
        when = [(x.split()[1], float(x.split()[0])) for x in sh(f'cat {d}/{case}/pace.log').splitlines()]
        # The newest record of a file was made 100 ms before its flush, by the clock on the wall: not when the file came. These
        # files' own clock does not go with the phone's: 2.7 s from one to the next, whatever the stand took.
        clocks = [round(at * 1000) - 6000 - 2700 * k for k, at in enumerate([at for name, at in when if name == 'flush'][:4])]
        off = sorted({(k, x['now'] - (5900 + 2700 * k + min(clocks[:k + 1]))) for x in polls if x['records'] for k in [(newest(x)[0] - 5900) // 2700] if k in range(4)})
        print(f'{case}: records later than they were made', off, 'ms, the last file read', h.ask(cmd='state')['pls_lag'], 'ms after')
        check(case, 'every file at the time of its flush', len({k for k, _ in off}) >= 3 and all(-20 <= x <= 400 for _, x in off), (off, clocks))
        check(case, 'how late a file is told', 2000 < h.ask(cmd='state')['pls_lag'] < 4500, h.ask(cmd='state')['pls_lag'])
        waits = sorted(b[1] - a[1] for a, b in zip(when, when[1:]) if a[0] == 'file' and b[0] == 'flush')
        print(f'{case}: file to flush', [round(x * 1000) for x in waits], 'ms')
        check(case, 'the next flush soon after a file, not at once', len(waits) >= 3 and 0.03 <= waits[0] < 0.3, waits)
        h.leave()

    def plsawait(case):
        """The next file is told of as soon as it has been read, and a wait ends when it was to end."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named {d}/{case}/paced; echo sec > {d}/{case}/ring')
        h = Helper(case)
        h.until(lambda s: s.get('pls_files', 0) >= 1, 25)
        first = h.ask(cmd='records', codes=[0x9001])
        begun = time.time()
        short = h.ask(cmd='await', unless=first['now'], wait=300)
        waited = time.time() - begun
        check(case, 'nothing came', short == {'ok': True, 'came': False} and 0.25 < waited < 0.8, (short, waited))
        long = h.ask(cmd='await', unless=first['now'], wait=5000)
        came = time.time()
        files = h.ask(cmd='state')['pls_files']
        then = h.ask(cmd='records', codes=[0x9001], unless=first['now'])
        clocks = []
        for _ in range(5):
            a = time.time(); phone = float(sh('date +%s.%N')); b = time.time()
            clocks.append((b - a, phone - (a + b) / 2))
        at = [float(x.split()[0]) for x in sh(f'cat {d}/{case}/pace.log').splitlines() if x.endswith(' file')]
        late = came + min(clocks)[1] - at[1]
        print(f'{case}: told', round(late * 1000), 'ms after the file')
        check(case, 'the next file', long == {'ok': True, 'came': True} and files == 2 and then['now'] - first['now'] > 1500 and then.get('records'), (long, files, then['now'] - first['now']))
        # Its own time is printed above: with all the cases on one phone it grows.
        check(case, 'told at once', -0.1 < late < 2, late)
        begun = time.time()
        again = h.ask(cmd='await', unless=first['now'], wait=5000)
        check(case, 'one read already is not waited for', again['came'] and time.time() - begun < 2, (again, time.time() - begun))
        # A request behind a wait ends it.
        then = h.ask(cmd='records', codes=[0x9001])
        h.p.stdin.write(b'{"cmd":"await","unless":%d,"wait":5000}\n{"cmd":"version"}\n' % then['now'])
        h.p.stdin.flush()
        begun = time.time()
        got = [json.loads(h.p.stdout.readline()) for _ in range(2)]
        check(case, 'the request after it is answered', got[0] == {'ok': True, 'came': False} and 'version' in got[1] and time.time() - begun < 2, (got, time.time() - begun))
        h.leave()

    def plsodd(case):
        """A head whose second is not its flush's says nothing of the clocks: the file's end is then the moment it was read."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named {d}/{case}/paced {d}/{case}/oddhead; echo sec > {d}/{case}/ring')
        h = Helper(case)
        s = h.until(lambda s: s.get('pls_files', 0) >= 2, 25)
        check(case, 'taken as read at once', s['pls_files'] >= 2 and 0 <= s['pls_lag'] < 1500 and s['bad'] == 0, s)
        h.leave()

    def plslost(case):
        """A path that came too late leaves a file in /data: asked again, and on. This daemon writes its copies in place."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named {d}/{case}/deaf {d}/{case}/inplace')
        h = Helper(case)
        s = h.until(lambda s: s.get('pls_files', 0) >= 5, 40)
        check(case, 'read on after a file that stayed', s['pls_files'] >= 5 and s['pls_told'] == 0 and s['bad'] == 0, s)
        check(case, 'one stayed', sh(f'cat {d}/{case}/kept.log 2>/dev/null').split() == ['3'], sh(f'cat {d}/{case}/kept.log'))
        when = [(x.split()[1], float(x.split()[0])) for x in sh(f'cat {d}/{case}/pace.log').splitlines()]
        apart = [b[1] - a[1] for a, b in zip(when, when[1:]) if a[0] == b[0] == 'flush']
        check(case, 'asked again after 6 s', len(apart) == 1 and 5.9 < apart[0] < 7.5, apart)
        h.leave()

    def plsleft(case):
        """Killed between a flush and the path of its copy: the path does not follow the guard's own end."""
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch {d}/{case}/redirectapp {d}/{case}/pls {d}/{case}/named')
        h = Helper(case)
        h.until(lambda s: s.get('pls_files', 0) >= 1, 25)
        sh(f"all=\" $(pgrep -f '[h]elper -follow {d}/{case}/' | tr '\\n' ' ')\"; n=0; cd {d}/{case}; "
           f"for p in $all; do up=$(cut -d' ' -f4 /proc/$p/stat); case \"$all\" in *\" $up \"*) ;; *) top=$p ;; esac; done; "
           f"was=$(grep -c log_flush pls.log); while [ $(grep -c log_flush pls.log) = $was ] && [ $n -lt 300 ]; do sleep 0.02; n=$((n+1)); done; kill -9 $top")
        lines = lambda: sh(f'cat {d}/{case}/pls.log').splitlines()
        for _ in range(40):
            if lines()[-2:] == ['silent_log_path,/data'] * 2:
                break
            time.sleep(0.3)
        time.sleep(1)
        got = lines()
        last = len(got) - 1 - got[::-1].index('log_flush')
        check(case, 'the logger keeps its own path', got[-2:] == ['silent_log_path,/data'] * 2 and not any('efira-mtk' in x for x in got[last:]), got[-8:])

    def pls_daemon(case, *more):
        base = f'{d}/{case}/base'
        sh(f'mkdir -p {d}/{case}/log {base} {d}/{case}/emd; chmod 0 {d}/{case}/log; touch ' + ' '.join(f'{d}/{case}/{x}' for x in ('redirectapp', 'pls', 'named', 'daemon') + more))
        sh(f'mkdir -p {d}/{case}/menu; cp {d}/moderate.bin {d}/{case}/menu/catcher_filter_1_ulwctg_n_1_Moderate.bin')
        return (lambda name: sh(f'cat {d}/{case}/{name} 2>/dev/null').splitlines()), (lambda: [x.rsplit('/', 1)[1] for x in sh(f'grep sent: {d}/{case}/dm/logcat').splitlines()])

    def plsfilter(case):
        """The modem gets this helper's filter by the daemon's own command, and the daemon does not take it back."""
        lines, sent = pls_daemon(case)
        h = Helper(case)
        s = h.until(lambda s: s.get('filter') == 'full', 45)
        check(case, 'the ID ranges named, then all taken', s.get('filter') == 'full' and '4 kinds of IDs named' in s['start'] and 'ranges taken' in s['start'], s)
        small = 'catcher_filter_PLS_PS_ONLY.bin'
        check(case, 'given after the small set at both starts', sent() == [small, FILE, small, FILE], sent())
        time.sleep(7)
        s = h.ask(cmd='state')
        check(case, 'and still in force after more of its looks', sent() == [small, FILE, small, FILE] and s['filter'] == 'full' and FILE in s['filter_sent'], (sent(), s['filter'], s['filter_sent']))
        got = lines('daemon.log')
        check(case, 'the note taken back at once', all(got[i + 1] == 'pull_mdlog_stop' for i, x in enumerate(got) if x == 'meta_mdfilter,0') and got.count('meta_mdfilter,0') == 2, got)
        # Told by the daemon's log, not by the clock: begun 2 s after the first start (from a stop), at once after the second.
        when = [(x.split(' ', 1)[1], float(x.split(' ', 1)[0])) for x in lines('dm/commands')]
        waits = [next(t for n, t in when[i:] if n == 'meta_mdfilter,0') - at for i, (name, at) in enumerate(when) if name == 'deep_start,3']
        check(case, 'given as soon as the daemon had begun', len(waits) == 2 and 2.4 < waits[0] < 3.9 and 0.4 < waits[1] < 1.9, waits)
        h.leave()
        check(case, 'the daemon refused nothing', not lines('refused.log') and lines('daemon.log')[-4:] == ['pull_mdlog_stop', 'stop', 'silent_log_path,/data', 'silent_log_path,/data'], (lines('refused.log'), lines('daemon.log')[-6:]))
        # The ranges are kept: the next helper gives the full one at its first start.
        h = Helper(case)
        s = h.until(lambda s: s.get('filter') == 'full', 25)
        check(case, 'the full one at once the next time', s.get('filter') == 'full' and sent()[4:] == [small, FILE], sent())
        h.leave()

    def plskilled(case):
        """Killed with the daemon still refusing: the guard makes it obey again before it tells it to stop."""
        lines, sent = pls_daemon(case, 'loses')
        h = Helper(case)
        for _ in range(100):
            if not sh(f'test -e {d}/{case}/loses && echo yes').strip():
                break
            time.sleep(0.1)
        sh(f"all=\" $(pgrep -f '[h]elper -follow {d}/{case}/' | tr '\\n' ' ')\"; "
           f"for p in $all; do up=$(cut -d' ' -f4 /proc/$p/stat); case \"$all\" in *\" $up \"*) ;; *) echo $p ;; esac; done > {d}/{case}/kill; "
           f"for p in $(cat {d}/{case}/kill); do kill -9 $p; done")
        for _ in range(60):
            if lines('daemon.log')[-2:] == ['silent_log_path,/data'] * 2:
                break
            time.sleep(0.3)
        check(case, 'stopped, freed and set back', not sh(f'ls {d}/{case}/dm | grep -E "noted|run"').strip() and [x for x in lines('daemon.log') if x in ('pull_mdlog_stop', 'stop', 'setauto,2')][-2:] == ['pull_mdlog_stop', 'stop'] and 'stop' not in lines('refused.log'), (lines('daemon.log'), lines('refused.log')))

    def plskept(case, *more):
        """A daemon that takes the filter back, or does not know the command: two more tries, then the log as the phone has it."""
        lines, sent = pls_daemon(case, *(more or ('quick',)))
        h = Helper(case)
        s = h.until(lambda s: 'keeps its own' in s['start'], 70)
        check(case, 'given up after two more tries', s['filter'] == 'unable' and s['start'].count('gave its own after it') == 2 and not lines('refused.log'), (s['filter'], s['start'], lines('refused.log')))
        files, starts = s['pls_files'], lines('daemon.log').count('deep_start,3')
        s = h.until(lambda s: s['pls_files'] >= files + 2, 15)
        check(case, 'the log goes on', s['pls_files'] >= files + 2 and s['agent'] and lines('daemon.log').count('deep_start,3') == starts, s)
        h.leave()

    def plsunknown(case):
        plskept(case, 'unknown')

    def bridge(case):
        """The shell user is kept out of the folder: its app copies the log into shared storage."""
        sh(f'touch {d}/{case}/appbridge')
        h = Helper(case, '-closed')
        s = h.until(lambda s: s['agent'] and s['records'] == RECORDS, 45)
        check(case, 'read through its app', s['agent'] and s['bridge'] and s['bytes'] == made['bytes'] and s['records'] == RECORDS and s['bad'] == 0, s)
        check(case, 'the copy runs on the app', 'bridge: the logger\'s app copies its files' in s['start'] and 'bridge: its app runs it' in s['start'], s['start'])
        raw = subprocess.run(adb + ['exec-out', 'cat', f'{d}/{case}/EfiraLog_dynamic.ds'], capture_output=True).stdout
        head = b'dynamic settings V1.0'
        decoded, xml = '', ''
        if raw:
            inv = lambda a: pow(a, -1, 256)
            buf = bytearray(raw)
            for i, e in enumerate(buf):
                x = (e - 25) * inv(7) & 255
                x = (x - 10) * inv(3) & 255
                buf[i] = (x - 3) * inv(5) & 255
            decoded = bytes(buf).decode(errors='replace')
            xml = decoded[len(head):] if decoded.startswith(head.decode()) else ''
        check(case, 'Dynamic Settings file names the script', f'button_action="adb shell sh {d}/{case}/bridge/.sync.sh"' in xml and '<Category name="Efira">' in xml, (raw[:40], decoded))
        h.leave()
        check(case, 'its files gone and the logger stopped', not sh(f'ls {d}/{case}/bridge {d}/{case}/EfiraLog_dynamic.ds 2>/dev/null').strip() and told(case) == ['start', 'stop'], (told(case), sh(f'ls {d}/{case}')))

    def bridgeauto(case):
        """Kept out of the folder, the filter is chosen through the app as usual and read from its copy."""
        sh(f'mkdir -p {d}/{case}/log_config; touch {d}/{case}/named {d}/{case}/slow {d}/{case}/appbridge')
        h = Helper(case, '-closed')
        s = h.until(lambda s: s['filter'] == 'full' and s['agent'], 70)
        got = sizes(case)
        check(case, 'chosen automatically, then full', s['filter'] == 'full' and s['bridge'] and got[0] == size('named-ask') and
              got[1:] and all(x == size('named-full') for x in got[1:]), (s, got))
        check(case, 'the very bytes', all(same(case, 'sent.' + size(n), n) for n in ('named-ask', 'named-full')))
        h.leave()

    def none(case):
        """No app of the logger's: its log is waited for, read, and left running."""
        h = Helper(case, '-logger none')
        s = h.until(lambda s: s['no_file'], 6)
        check(case, 'waited for', s['no_file'] and not s['error'] and s['filter'] == 'unable' and told(case) == [], (s, told(case)))
        sh(f'CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1')
        s = h.until(lambda s: s['records'] == RECORDS, 25)
        check(case, 'and read whole', (s['bytes'], s['records'], s['bad']) == (made['bytes'], RECORDS, 0) and not s['no_file'], s)
        h.leave()
        check(case, 'without a command', told(case) == ['start'], told(case))

    def memory(case):
        """The logger is set to write to the memory: told to write files at the second try."""
        sh(f'touch {d}/{case}/memory; setsid /system/bin/sh -c "sleep 60; true" </dev/null >/dev/null 2>&1 &')
        h = Helper(case, '-logger /system/bin/sh')
        s = h.until(lambda s: s['agent'], 40)
        check(case, 'the second try sets the mode', s['agent'] and told(case) == ['start', 'switch_modem_log_mode_2', 'start'], (s, told(case)))
        h.leave()

    def asks(case):
        """It asks the person before it writes."""
        sh(f'touch {d}/{case}/never')
        h = Helper(case, '-asks')
        s = h.until(lambda s: s['asks'], 9)
        check(case, 'told while it asks', s['asks'] and not s['no_file'], s)
        sh(f'rm {d}/{case}/never; CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1')
        s = h.until(lambda s: s['agent'], 8)
        check(case, 'until the log comes', s['agent'] and not s['asks'], s)
        h.leave()

    def closed(case):
        h = Helper(case)
        h.until(lambda s: s['agent'], 10)
        sh(f'touch {d}/{case}/stop')
        s = h.until(lambda s: not s['agent'], 12)
        check(case, 'a logger stopped by hand is told', not s['agent'] and 'stopped' in s['error'], s)
        ends_by(case, s)
        h.leave()
        check(case, 'and not started again', sh(f'cat {d}/{case}/am.log').split() == ['start'])

    def never(case):
        sh(f'touch {d}/{case}/never')
        h = Helper(case)
        s = h.until(lambda s: s['error'], 32)
        check(case, 'a logger that writes nothing is told', 'no file' in s['error'] and s['started'] and s['no_file'], s)
        check(case, 'with its app and folder', "logger's app: not awake" in s['start'] and 'folder: 0 files' in s['start'], s)
        sh(f'rm {d}/{case}/never; CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1')
        s = h.until(lambda s: s['agent'], 8)
        check(case, 'a log begun by hand later is read', s['agent'] and s['bad'] == 0 and not s['error'] and not s['no_file'], s)
        s = h.until(lambda s: s['records'] == RECORDS, 25)
        check(case, 'from its first record', (s['bytes'], s['records'], s['bad']) == (made['bytes'], RECORDS, 0), s)
        h.leave()
        check(case, 'and stopped afterwards', sh(f'cat {d}/{case}/am.log').split() == ['start', 'start', 'stop'])

    def woken(case):
        """Its app was asleep, and is asked again once it is opened."""
        sh(f'touch {d}/{case}/never')
        h = Helper(case)
        h.until(lambda s: s['error'], 32)
        sh(f'rm {d}/{case}/never')
        check(case, 'asked again', h.ask(cmd='log_start') == {'ok': True})
        s = h.until(lambda s: s['agent'], 10)
        check(case, 'the log comes', s['agent'] and s['bad'] == 0 and not s['error'] and not s['no_file'], s)
        check(case, 'asked once', sh(f'cat {d}/{case}/am.log').split() == ['start', 'start'])
        h.ask(cmd='log_start')
        time.sleep(3)
        check(case, 'a log that comes is left alone', sh(f'cat {d}/{case}/am.log').split() == ['start', 'start'])
        h.leave()
        check(case, 'the logger stopped', sh(f'cat {d}/{case}/am.log').split() == ['start', 'start', 'stop'])

    FILE = 'catcher_filter_1_ulwctg_n_Efira.bin'

    def same(case, file, made_as):
        return sh(f'cmp {d}/{case}/{file} {d}/{made_as}.bin && echo same').strip().endswith('same')

    def choose(case, name):
        sh(f'mkdir -p {d}/{case}/log_config; printf %s "/storage/emulated/0/mdlogfilters/{name}" > {d}/{case}/log_config/filter_config')

    def inject(case):
        """An NVRAM exchange without root: frames in the filter file, the logger restarted, the confirm out of the log."""
        sh(f'mkdir -p {d}/{case}/log_config; touch {d}/{case}/named {d}/{case}/slow {d}/{case}/noauto')
        choose(case, FILE)
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 60)
        check(case, 'the filter is full before the exchange', s['filter'] == 'full', s)
        msg = '00112233445566778899'
        base = len(open(f'{folder}/named-full.bin', 'rb').read())
        inject_size = base + 2 * (36 + 7) + (36 + len(msg) // 2)
        sh(f'printf %s {inject_size} > {d}/{case}/inject_size')
        reply = h.ask(cmd='nvram', dhl=14, hex=msg, cnf=7760, module=7, access=90, modfilter=41, sapfilter=42, sap=4)
        check(case, 'the confirm comes out of the new log', reply.get('ok') and reply.get('hex') == confirm_record().hex(), reply)
        check(case, 'the logger got the injected frames once', sh(f'cat {d}/{case}/inject.log 2>/dev/null').split() == ['inject'])
        check(case, 'the filter file is put back', same(case, 'menu/' + FILE, 'named-full'))
        s = h.ask(cmd='state')
        check(case, 'and the filter stays full', s['filter'] == 'full', s)
        h.leave()

    def sizes(case):
        return sh(f'cat {d}/{case}/filter.log').split()

    def size(name):
        return str(len(open(f'{folder}/{name}.bin', 'rb').read()))

    def mended(case):
        """A filter file a trial build left, with the command that stops the modem: written anew before the logger starts."""
        sh(f'mkdir -p {d}/{case}/log_config {d}/{case}/menu; touch {d}/{case}/named {d}/{case}/slow {d}/{case}/noauto; cp {d}/named-stopping.bin {d}/{case}/menu/{FILE}')
        choose(case, FILE)
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 40)
        check(case, 'the old file never reached the modem', s['filter'] == 'full' and sizes(case) == [size('named-ask'), size('named-full')], (s, sizes(case)))
        check(case, 'the very bytes', same(case, 'sent.' + size('named-full'), 'named-full'))
        ask = dict(cmd='combos', since=0, dhl=17, messages=[24467, 24466], module=1012, traces=[28, 40])
        told = h.ask(**ask)
        time.sleep(5)
        check(case, 'asking for the combinations sends nothing', told['ok'] and told['msgs'] == [] and len(sizes(case)) == 2, (told, sizes(case)))
        h.leave()

    def picked(case):
        """Without Dynamic Settings: the file is there to choose, then chosen while the log is read; the next time no questions.
        A modem of a generation not known, told by the phone's own files."""
        sh(f'mkdir -p {d}/{case}/log_config; echo 99 > {d}/{case}/generation; touch {d}/{case}/named {d}/{case}/slow {d}/{case}/noauto')
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and same(case, 'menu/' + FILE, 'named-rest') and s['filter'] == 'phone', 25)
        check(case, 'the file lies there to be chosen, at rest', same(case, 'menu/' + FILE, 'named-rest') and s['filter'] == 'phone', s)
        choose(case, FILE)
        s = h.until(lambda s: s['filter'] == 'full', 40)
        check(case, 'asked, then full', s['filter'] == 'full' and sizes(case) == [size('named-ask'), size('named-full')], (s, sizes(case)))
        check(case, 'the very bytes', all(same(case, 'sent.' + size(n), n) for n in ('named-ask', 'named-full')))
        h.leave()
        check(case, 'at rest again', same(case, 'menu/' + FILE, 'named-rest'))
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 20)
        check(case, 'no questions the second time', s['filter'] == 'full' and sizes(case)[2:] == [size('named-full')], (s, sizes(case)))
        sh(f': > {d}/{case}/log_config/filter_config')
        s = h.until(lambda s: s['filter'] == 'phone' and s['agent'], 20)
        check(case, 'given up in the menu', s['filter'] == 'phone' and s['agent'], s)
        h.leave()

    def sixteen(case):
        """The generation before: its sets by name too, in frames of the older kind; its logger extracts nothing."""
        sh(f'mkdir -p {d}/{case}/log_config; echo 16 > {d}/{case}/generation; touch {d}/{case}/slow {d}/{case}/noauto')
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and same(case, 'menu/' + FILE, 'sixteen-rest') and s['filter'] == 'phone', 25)
        check(case, 'the file lies there to be chosen, at rest', same(case, 'menu/' + FILE, 'sixteen-rest') and s['filter'] == 'phone', s)
        choose(case, FILE)
        s = h.until(lambda s: s['filter'] == 'full', 40)
        check(case, 'asked, then full, in the very bytes', s['filter'] == 'full' and all(same(case, 'sent.' + size(n), n) for n in ('sixteen-ask', 'sixteen-full')), (s, sizes(case)))
        h.leave()
        check(case, 'at rest again', same(case, 'menu/' + FILE, 'sixteen-rest'))

    def auto(case):
        """A new user: the helper selects Efira's file itself through the logger's Dynamic Settings."""
        sh(f'mkdir -p {d}/{case}/log_config; touch {d}/{case}/named {d}/{case}/slow')
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 45)
        log = sh(f'cat {d}/{case}/auto.log 2>/dev/null').splitlines()
        check(case, 'chosen automatically, then full', s['filter'] == 'full' and sizes(case) == [size('named-ask'), size('named-full')], (s, sizes(case)))
        check(case, 'the very bytes', all(same(case, 'sent.' + size(n), n) for n in ('named-ask', 'named-full')))
        check(case, 'one Dynamic Settings command, its files gone',
              len([line for line in log if line.startswith('dynamic ')]) == 1 and 'execute_dynamic_settings_command_CLICK' in log[0] and
              'cmd_target EfiraAuto/Efira/Filter/Apply' in log[0] and 'ds 379' in log and
              sh(f'cat {d}/{case}/auto_payload') == '/storage/emulated/0/mdlogfilters/' + FILE and
              not sh(f'ls {d}/{case}/.efira_filter_path {d}/{case}/EfiraAuto_dynamic.ds 2>/dev/null').strip(), (log, sh(f'cat {d}/{case}/auto_payload')))
        h.leave()

    def autofail(case):
        """A logger without Dynamic Settings: one try, then the manual choice; no temporary files stay."""
        sh(f'mkdir -p {d}/{case}/log_config; touch {d}/{case}/named {d}/{case}/slow {d}/{case}/noauto')
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and same(case, 'menu/' + FILE, 'named-rest'), 15)
        check(case, 'the file is there at rest', s['agent'] and same(case, 'menu/' + FILE, 'named-rest'), s)
        time.sleep(6)
        s = h.ask(cmd='state')
        log = sh(f'cat {d}/{case}/auto.log 2>/dev/null').splitlines()
        check(case, 'one try and the manual choice stays', s['filter'] == 'phone' and len([line for line in log if line.startswith('dynamic ')]) == 1, (s, log))
        check(case, 'no temporary files left', not sh(f'ls {d}/{case}/.efira_filter_path {d}/{case}/EfiraAuto_dynamic.ds 2>/dev/null').strip(), sh(f'ls -a {d}/{case}'))
        h.leave()

    def older(case):
        """A modem without names: the phone's default set is a file of requests."""
        sh(f'echo 15 > {d}/{case}/generation; touch {d}/{case}/older {d}/{case}/slow')
        choose(case, FILE)
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 45)
        check(case, 'full over its own default set', s['filter'] == 'full' and same(case, 'sent.' + size('older-full'), 'older-full'), (s, sizes(case)))
        h.leave()

    def section(case):
        """The app gives out no default set; the daemon does, asked for the section by name. Then NVRAM over it."""
        sh(f'mkdir -p {d}/{case}/log_config; echo 15 > {d}/{case}/generation; touch {d}/{case}/section {d}/{case}/slow {d}/{case}/noauto')
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and s['filter'] == 'phone' and same(case, 'menu/' + FILE, 'default'), 20)
        check(case, 'the file lies there to be chosen', s['filter'] == 'phone' and same(case, 'menu/' + FILE, 'default'), s)
        said = sh(f'cat {d}/{case}/section.log; cat {d}/{case}/extract.log 2>/dev/null').splitlines()
        check(case, 'asked once, for the section by its name', said == ['md1_filter /storage/emulated/0/mdlogfilters'], said)
        choose(case, FILE)
        s = h.until(lambda s: s['filter'] == 'full', 45)
        check(case, 'full over it', s['filter'] == 'full' and s['nvram'] == 'filter' and same(case, 'sent.' + size('older-full'), 'older-full'), (s, sizes(case)))
        message = '00112233445566778899'
        sh(f"printf %s {int(size('older-full')) + 2 * (36 + 7) + 36 + len(message) // 2} > {d}/{case}/inject_size")
        reply = h.ask(cmd='nvram', dhl=14, hex=message, cnf=7760, module=7, access=90, modfilter=41, sapfilter=42, sap=4)
        check(case, 'the confirm comes', reply.get('ok') and reply.get('hex') == confirm_record().hex(), reply)
        check(case, 'the filter file is put back', same(case, 'menu/' + FILE, 'older-full'))
        h.leave()

    ONE = ['pause', 'path', 'memory', 'path', 'flush']

    def exchanging(case, *marks):
        """A Dimensity of the older generation whose filter nobody has chosen."""
        sh(f"mkdir -p {d}/{case}/log_config {d}/{case}/base; echo 15 > {d}/{case}/generation; cd {d}/{case}; touch section slow noauto exchanges {' '.join(marks)}")
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and s['nvram'] == 'memory', 25)
        check(case, 'NVRAM through the memory', s['nvram'] == 'memory' and s['filter'] == 'phone', s)
        return h

    def nvram(h):
        return h.ask(cmd='nvram', dhl=14, hex=MESSAGE, cnf=7760, module=7, access=90, modfilter=41, sapfilter=42, sap=4)

    def lying(case):
        """What lies in the shared storage besides the files to choose from."""
        return sh(f'find {d}/{case}/base -mindepth 1').split()

    def exchange(case):
        """An NVRAM exchange with nobody having chosen anything: paused, in memory, flushed, and the log goes on."""
        h = exchanging(case)
        before = h.ask(cmd='state')
        reply = nvram(h)
        check(case, 'the confirm comes', reply.get('ok') and reply.get('hex') == confirm_record().hex(), (reply, told(case), h.ask(cmd='state').get('nvram_last')))
        check(case, 'the very frames', same(case, 'given.1', 'older-nvram'))
        check(case, 'told in that order', told(case) == ['start'] + ONE, told(case))
        s = h.ask(cmd='state')
        check(case, 'nothing of the memory in the log', (s['dhl'], s['bad']) == (before['dhl'], 0), (before, s))
        reply = nvram(h)
        check(case, 'the next one follows without a recording between', reply.get('ok') and told(case) == ['start'] + ONE * 2, (reply, told(case)))
        check(case, 'the file to choose is as it was', same(case, 'menu/' + FILE, 'default'))
        s = h.until(lambda s: s['agent'] and s['records'] > before['records'] and s['folder'] == f'{d}/{case}/log', 20)
        check(case, 'the log goes on', s['agent'] and s['records'] > before['records'] and s['filter'] == 'phone' and s['nvram'] == 'memory' and not s['error'], s)
        check(case, 'after a pause, the path forgotten by then', told(case) == ['start'] + ONE * 2 + ['pause', 'start'], told(case))
        check(case, 'nothing left lying', lying(case) == [], lying(case))
        h.leave()
        check(case, 'stopped', ends(case, ['start'] + ONE * 2 + ['pause', 'start', 'stop']), told(case))

    def exchangelate(case):
        """The modem answers after the first flush."""
        h = exchanging(case, 'late')
        reply = nvram(h)
        check(case, 'flushed once more', reply.get('ok') and told(case) == ['start'] + ONE + ['path', 'flush'], (reply, told(case)))
        h.leave()

    def exchangemute(case):
        """No answer, twice: the choice is a person's again, and it works then."""
        h = exchanging(case, 'mutes')
        began = time.time()
        first, second = nvram(h), nvram(h)
        why = {'ok': False, 'error': "no answer from the modem in the logger's memory"}
        check(case, 'told why', first == why and second == why, (first, second))
        check(case, 'before the app gives up on the helper', time.time() - began < 40, time.time() - began)
        s = h.until(lambda s: s['agent'] and s['folder'] == f'{d}/{case}/log', 20)
        check(case, 'no more that way, and the log goes on', s['nvram'] == '' and s['filter'] == 'phone' and s['agent'] and not s['error'], s)
        third = nvram(h)
        check(case, 'refused at once', third == {'ok': False, 'error': "the logger's filter is not Efira's"}, third)
        choose(case, FILE)
        s = h.until(lambda s: s['nvram'] == 'filter', 45)
        check(case, 'with the filter chosen', s['nvram'] == 'filter' and s['filter'] == 'full', s)
        h.leave()

    def exchangekilled(case):
        """Killed in the midst of it: the guard stops the logger, takes the path back and leaves no frames lying."""
        h = exchanging(case)
        h.p.stdin.write((json.dumps(dict(cmd='nvram', dhl=14, hex=MESSAGE, cnf=7760, module=7, access=90, modfilter=41, sapfilter=42, sap=4), separators=(',', ':')) + '\n').encode())
        h.p.stdin.flush()
        for _ in range(40):
            if 'memory' in told(case):
                break
            time.sleep(0.1)
        sh(f"kill -9 $(pgrep -o -f '[h]elper -follow {d}/{case}/')")
        check(case, 'paused, the path back, stopped', ends(case, ['start', 'pause', 'path', 'memory', 'pause', 'path', 'stop']), told(case))
        time.sleep(1)
        check(case, 'the daemon has its own folder again', sh(f'cat {d}/{case}/quiet.path').strip() == f'{d}/{case}/log' and lying(case) == [], (sh(f'cat {d}/{case}/quiet.path'), lying(case)))
        check(case, 'the file to choose is there', same(case, 'menu/' + FILE, 'default'))

    def exchangenot(case):
        """Somebody else's recording is not paused for it."""
        sh(f'mkdir -p {d}/{case}/log_config; echo 15 > {d}/{case}/generation; cd {d}/{case}; touch section slow noauto exchanges; CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1')
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'phone' and s['agent'], 25)
        reply = nvram(h)
        check(case, 'left alone', s['nvram'] == '' and not reply['ok'] and told(case) == ['start'], (s, reply, told(case)))
        h.leave()

    def nosection(case):
        """Neither gives one, and a file cut short is none: unable, till the whole of it comes."""
        sh(f'mkdir -p {d}/{case}/log_config; echo 15 > {d}/{case}/generation; touch {d}/{case}/section {d}/{case}/part {d}/{case}/slow {d}/{case}/noauto')
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'unable', 25)
        check(case, 'told, and read on', s['filter'] == 'unable' and s['agent'] and not s['error'], s)
        check(case, 'a file cut short is not begun with', sh(f'stat -c %s {d}/{case}/menu/*_Default.bin').strip() == str(int(size('default')) // 2))
        check(case, 'the app was asked too', sh(f'cat {d}/{case}/extract.log').split() == ['extract'] and not sh(f'ls {d}/{case}/menu/{FILE} 2>/dev/null').strip())
        sh(f'cp {d}/default.bin {d}/{case}/menu/catcher_filter_1_ulwctg_n__Default.bin')
        s = h.until(lambda s: s['filter'] == 'phone', 8)
        check(case, 'to be chosen once it is there', s['filter'] == 'phone' and same(case, 'menu/' + FILE, 'default'), s)
        h.leave()

    def mute(case):
        """The modem answers nothing: the phone's own set stays in force and the log is read."""
        sh(f'touch {d}/{case}/named {d}/{case}/mute {d}/{case}/slow')
        choose(case, FILE)
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'silent', 70)
        check(case, 'told, and the log goes on', s['filter'] == 'silent' and s['agent'], s)
        h.leave()

    def retry(case):
        """The first start after the file is written gets no answer: the logger starts over, it answers, and the filter is full."""
        sh(f'touch {d}/{case}/named {d}/{case}/slow; echo 1 > {d}/{case}/miss')
        choose(case, FILE)
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 70)
        check(case, 'the logger started over and asked again', s['filter'] == 'full' and 'no answer, started over' in s['start'] and
              '4 kinds of IDs named' in s['start'] and '13 ranges taken' in s['start'] and sizes(case) == [size('named-ask'), size('named-ask'), size('named-full')],
              (s, sizes(case)))
        check(case, 'the file in force is full', same(case, 'menu/' + FILE, 'named-full'))
        h.leave()

    def retryfull(case):
        """Remembered ranges, no answer twice: start over, then ask the kinds again, and the filter is full again."""
        sh(f'touch {d}/{case}/named {d}/{case}/slow')
        choose(case, FILE)
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 45)
        check(case, 'learned its ranges', s['filter'] == 'full', s)
        h.leave()
        sh(f'echo 2 > {d}/{case}/miss; rm -f {d}/{case}/miss.count; : > {d}/{case}/filter.log')
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full' and 'no answer, asking again' in s['start'], 90)
        check(case, 'started over, asked the kinds again and came back full', s['filter'] == 'full' and 'no answer, started over' in s['start'] and
              'no answer, asking again' in s['start'] and '4 kinds of IDs named' in s['start'] and '13 ranges taken' in s['start'] and
              sizes(case) == [size('named-full'), size('named-full'), size('named-ask'), size('named-full')], (s, sizes(case)))
        h.leave()

    def other(case):
        sh(f'echo 15 > {d}/{case}/generation; touch {d}/{case}/slow')
        choose(case, 'catcher_filter_1_ulwctg_n_4_UltraSlim.bin')
        h = Helper(case)
        s = h.until(lambda s: s['agent'] and s['filter'] == 'other', 12)
        check(case, 'another file is named', (s['filter'], s['filter_name']) == ('other', '4_UltraSlim'), s)
        sh(f': > {d}/{case}/log_config/filter_config')
        s = h.until(lambda s: s['filter'] == 'unable', 25)
        check(case, 'a phone that gives out no filter', s['filter'] == 'unable', s)
        h.leave()

    def helio(case):
        """A modem without the agent: its trace read by what the database beside the log tells, kept for the next time."""
        sh(f'touch {d}/{case}/classic {d}/{case}/slow; rm -f {d}/{case}/*.layout')
        for turn in ('made', 'kept'):
            h = Helper(case)
            s = h.until(lambda s: s['layout'] in ('ready', 'missing'), 12)
            check(case, f'the layout {turn}', s['layout'] == 'ready' and s['classic'] and ('made of' in s['start']) == (turn == 'made'), s)
            if turn == 'made':
                h.p.stdin.write(b'{"cmd":"layout"}\n')
                h.p.stdin.flush()
                text = h.p.stdout.read(json.loads(h.p.stdout.readline())['bytes']).decode()
                check(case, 'as worked out by hand', all(x + '\n' in text for x in mddb.LINES) and not any(x in text for x in mddb.ABSENT), [x for x in mddb.LINES if x + '\n' not in text])
            since, got, end = 0, [], time.time() + 60
            while time.time() < end and (not got or got[-1][1] != MESSAGES - 1):
                reply = h.ask(cmd='ota', since=since)
                since = reply.get('last', since)
                got += [(m['id'], int.from_bytes(bytes.fromhex(m['hex'])[:4], 'little'), m['mod'], len(m['hex']) // 2) for m in reply['msgs']]
                time.sleep(0.2)
            first = got[0][1] if got else 0
            want = [(mddb.SIB1 if n % 4 else mddb.REQUEST, n, 667 if n % 5 == 0 else 666, 4 + n % 7) for n in range(first, MESSAGES)]
            check(case, 'every message from then on, whole and in its order', got == want and first < MESSAGES * 3 // 4, (first, len(got), len(want)))
            em = h.ask(cmd='em', ids=[mddb.STATUS])['em']
            check(case, 'and the engineering message', len(em) == 1 and em[0]['mod'] == 752 and bytes.fromhex(em[0]['hex'])[20:24] == struct.pack('<I', (MESSAGES - 1) // 25 * 25), em)
            em = [(e['mod'], len(e['hex']) // 2, bytes.fromhex(e['hex'])[24:28]) for e in h.ask(cmd='em', ids=[mddb.MEASURED])['em']]
            check(case, 'and the long one', em == [(664, 24 + mddb.LEVELS, struct.pack('<I', (MESSAGES - 1) // 25 * 25))], em)
            check(case, "no word of the agent's filter", not sh(f'cat {d}/{case}/extract.log 2>/dev/null').strip())
            h.leave()

    def lies(case):
        """What is chosen in the logger, and the files to choose from."""
        return sh(f'cat {d}/{case}/log_config/filter_config; echo; ls {d}/{case}/menu 2>/dev/null').split()

    CHOICE = '/storage/emulated/0/mdlogfilters/' + FILE

    def ordered(case):
        """A Helio whose choice this user may make: engineering messages are ordered beside the phone's filter, and it is left as it was."""
        # What a helper killed in the midst of it left behind.
        sh(f'mkdir -p {d}/{case}/log_config {d}/{case}/menu; printf %s {CHOICE} > {d}/{case}/log_config/filter_config; cp {d}/order-on.bin {d}/{case}/menu/{FILE}; touch {d}/{case}/classic {d}/{case}/slow')
        h = Helper(case, '-no-choice')
        s = h.until(lambda s: s['filter'] == 'full', 30)
        check(case, 'the reports come', s['filter'] == 'full' and same(case, 'order.1', 'order-on'), s)
        check(case, 'the file was there only for that', lies(case) == [], lies(case))
        h.leave()
        check(case, 'the order ended on leaving', same(case, 'order.2', 'order-off') and lies(case) == [] and told(case) == ['start', 'stop'], (lies(case), told(case)))

    def chosen(case):
        """One where only the logger's app chooses: the file lies there for that, later only for the moment it takes."""
        config = f'{d}/{case}/log_config/filter_config'
        sh(f'mkdir -p {d}/{case}/log_config; : > {config}; chmod 444 {config}; touch {d}/{case}/classic {d}/{case}/slow {d}/{case}/noauto')
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'phone', 30)
        check(case, 'the file lies there to be chosen', s['filter'] == 'phone' and same(case, 'menu/' + FILE, 'order-on') and lies(case) == [FILE], (s, lies(case)))
        sh(f'chmod 644 {config}; printf %s {CHOICE} > {config}; chmod 444 {config}')
        s = h.until(lambda s: s['filter'] == 'full', 20)
        check(case, 'the reports come', s['filter'] == 'full' and lies(case) == [CHOICE], (s, lies(case)))
        h.leave()
        sh(f'cp {d}/order-on.bin {d}/{case}/menu/{FILE} 2>/dev/null || {{ mkdir -p {d}/{case}/menu; cp {d}/order-on.bin {d}/{case}/menu/{FILE}; }}')
        h = Helper(case)
        s = h.until(lambda s: s['filter'] == 'full', 30)
        check(case, "begun with the phone's own filter all the same", s['filter'] == 'full' and told(case) == ['start', 'stop', 'start'], (s, told(case)))
        h.leave()
        last = sh(f'ls {d}/{case} | grep order | sort -t. -k2 -n | tail -1').strip()
        check(case, 'ended, and chosen still', same(case, last, 'order-off') and lies(case) == [CHOICE], (last, lies(case)))

    def fixed(case):
        """One whose logger has no page to choose a filter on."""
        config = f'{d}/{case}/log_config/filter_config'
        sh(f'mkdir -p {d}/{case}/log_config; : > {config}; chmod 444 {config}; touch {d}/{case}/classic {d}/{case}/slow')
        h = Helper(case, '-no-choice')
        s = h.until(lambda s: s['layout'] == 'ready' and s['filter'] == 'unable', 20)
        check(case, 'nothing is offered', s['filter'] == 'unable' and lies(case) == [], (s, lies(case)))
        h.leave()

    def deaf(case):
        """The modem sends no report all the same."""
        sh(f'mkdir -p {d}/{case}/log_config; : > {d}/{case}/log_config/filter_config; touch {d}/{case}/classic {d}/{case}/slow {d}/{case}/mute')
        h = Helper(case, '-no-choice')
        s = h.until(lambda s: s['filter'] == 'silent', 40)
        check(case, 'told, and nothing left lying', s['filter'] == 'silent' and lies(case) == [], (s, lies(case)))
        h.leave()

    def samsung(case, layout='older', logger=''):
        """Samsung's daemon: its own folder and ending; the choice lies where this user may write, so the order needs nobody."""
        conf = f'{d}/{case}/log/cp/mdlog1_config/filter_config'
        folder = f'{d}/{case}/log/cp' + ('/mdlog1' if layout == 'older' else '')
        sh(f'echo {layout} > {d}/{case}/samsung; touch {d}/{case}/classic {d}/{case}/slow')
        lies = lambda: sh(f'cat {conf}; echo; ls {d}/{case}/menu 2>/dev/null').split()
        h = Helper(case, f'-follow {d}/{case}/log/cp {logger}', 'log/cp/mdlog1')
        if logger:
            h.until(lambda s: s['no_file'], 6)
            sh(f'CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1')
        s = h.until(lambda s: s['filter'] == 'full', 30)
        check(case, 'read and ordered', s['filter'] == 'full' and s['folder'] == folder and same(case, 'order.1', 'order-on') and lies() == [], (s, lies()))
        h.leave()
        check(case, 'the order ended on leaving', same(case, 'order.2', 'order-off') and lies() == [] and told(case) == ['start'] + ([] if logger else ['stop']), (lies(), told(case)))

    def dimensity(case, generation='', layout='newer'):
        """A 5G modem there: the requests go over the phone's own set while the log goes on, and nothing stays chosen."""
        conf = f'{d}/{case}/log/cp/mdlog1_config/filter_config'
        sh(f'echo {layout} > {d}/{case}/samsung; echo {generation} > {d}/{case}/generation')
        lies = lambda: sh(f'cat {conf}; echo; ls {d}/{case}/menu 2>/dev/null').split()
        kind = 'over15' if generation else 'over'
        def helper():
            return Helper(case, f'-follow {d}/{case}/log/cp', 'log/cp/mdlog1')
        return helper(), helper, lies, kind

    def over(case, generation='', layout='newer'):
        h, helper, lies, kind = dimensity(case, generation, layout)
        s = h.until(lambda s: s['filter'] == 'full', 30)
        check(case, 'asked, then full, in the very bytes', s['filter'] == 'full' and s['agent'] and same(case, 'sent.1', f'{kind}-ask') and same(case, 'sent.2', f'{kind}-full'), s)
        check(case, 'without a new start, nothing left chosen', told(case) == ['start'] and lies() == [] and s['bad'] == 0, (told(case), lies()))
        h.leave()
        check(case, 'stopped, and nothing written at rest', ends(case, ['start', 'stop']) and lies() == [], (told(case), lies()))
        # Killed in the midst of it, a helper leaves a choice that would be all the modem gets at the next start.
        sh(f'mkdir -p {d}/{case}/menu; cp {d}/{kind}-ask.bin {d}/{case}/menu/{FILE}; printf %s {CHOICE} > {d}/{case}/log/cp/mdlog1_config/filter_config')
        h = helper()
        s = h.until(lambda s: s['filter'] == 'full', 20)
        check(case, 'no questions the second time', s['filter'] == 'full' and same(case, 'sent.3', f'{kind}-full') and 'at-start' not in told(case), (s, told(case)))
        h.leave()

    def overfifteen(case):
        """The generation without named sets needs no default one either."""
        over(case, 15, 'older')

    def overbyhand(case):
        """A 5G modem's log begun in Samsung's own menu."""
        sh(f'echo newer > {d}/{case}/samsung; touch {d}/{case}/silent')
        h = Helper(case, f'-follow {d}/{case}/log/cp -logger none', 'log/cp/mdlog1')
        h.until(lambda s: s['no_file'], 6)
        sh(f'CASE={case} setsid {d}/am -e cmd_name start </dev/null >/dev/null 2>&1 & sleep 1')
        s = h.until(lambda s: s['filter'] == 'full', 30)
        check(case, 'full all the same', s['filter'] == 'full' and same(case, 'sent.2', 'over-full') and not sh(f'cat {d}/{case}/log/cp/mdlog1_config/filter_config').strip(), s)
        h.leave()
        check(case, 'and left running', told(case) == ['start'], told(case))

    def overmute(case):
        """The modem answers nothing: its log goes on as it was."""
        sh(f'touch {d}/{case}/mute')
        h, _, lies, _ = dimensity(case)
        s = h.until(lambda s: s['filter'] == 'silent', 40)
        time.sleep(3)
        s = h.ask(cmd='state')
        check(case, 'told, read on, nothing left chosen', s['filter'] == 'silent' and s['agent'] and lies() == [] and told(case) == ['start'], (s, lies(), told(case)))
        h.leave()

    def overempty(case):
        """The file took the phone's own set away: that comes back with another recording, and the file is not tried again."""
        sh(f'touch {d}/{case}/mute {d}/{case}/empties')
        h, _, lies, _ = dimensity(case)
        s = h.until(lambda s: told(case) == ['start', 'stop', 'start'] and 0 <= s['age'] < 2000, 60)
        time.sleep(4)
        s = h.ask(cmd='state')
        check(case, 'begun anew once', s['filter'] == 'silent' and s['age'] < 2000 and told(case) == ['start', 'stop', 'start'] and lies() == [], (s, lies(), told(case)))
        h.leave()

    def overunknown(case):
        """A generation not known is left alone."""
        h, _, lies, _ = dimensity(case, 99)
        s = h.until(lambda s: s['agent'] and s['filter'] == 'unable', 15)
        check(case, 'nothing is sent', s['agent'] and s['filter'] == 'unable' and lies() == [], (s, lies()))
        h.leave()

    def newer(case):
        samsung(case, 'newer')

    def byhand(case):
        """The same begun in Samsung's own menu, where there is no app of the logger's: the daemon makes no file of the choice."""
        sh(f'touch {d}/{case}/silent')
        samsung(case, 'newer', '-logger none')

    def early(case):
        """Reports nobody ordered yet, and a logger that looks only every 2 s: the file is left to it all the same."""
        sh(f'mkdir -p {d}/{case}/log_config; : > {d}/{case}/log_config/filter_config; touch {d}/{case}/classic {d}/{case}/slow {d}/{case}/early')
        h = Helper(case, '-no-choice')
        s = h.until(lambda s: s['filter'] == 'full', 30)
        time.sleep(1)
        check(case, 'the order reached the modem', s['filter'] == 'full' and same(case, 'order.1', 'order-on') and lies(case) == [], (s, sh(f'ls {d}/{case}'), lies(case)))
        h.leave()
        check(case, 'and is ended', same(case, 'order.2', 'order-off'), sh(f'ls {d}/{case}'))

    def rest(case):
        """A phone at rest reports nothing for long: the order is repeated once, and is not said to be refused."""
        sh(f'mkdir -p {d}/{case}/log_config; : > {d}/{case}/log_config/filter_config; touch {d}/{case}/classic {d}/{case}/slow {d}/{case}/rests')
        h = Helper(case, '-no-choice')
        s = h.until(lambda s: s['filter'] == 'full', 30)
        check(case, 'the reports come', s['filter'] == 'full', s)
        said, end = set(), time.time() + 32
        while time.time() < end:
            said.add(h.ask(cmd='state')['filter'])
            time.sleep(0.5)
        check(case, 'then none, and it stays so', said == {'full'} and same(case, 'order.2', 'order-on') and not sh(f'ls {d}/{case}/order.3 2>/dev/null').strip() and lies(case) == [], (said, sh(f'ls {d}/{case}'), lies(case)))
        h.leave()

    LENT = BACK

    def lending(case, public=True):
        """A Helio whose logger has no page to choose on, its choice out of reach, and asks before it records to the public storage;
        read until the order is offered."""
        config = f'{d}/{case}/log_config/filter_config'
        if not sh(f'ls {config} 2>/dev/null').strip():
            sh(f'mkdir -p {d}/{case}/log_config {d}/{case}/shared; : > {config}; chmod 444 {config}; touch {d}/{case}/classic {d}/{case}/slow {d}/{case}/warns; '
               f'echo {"device_storage" if public else "system_data"} > {d}/{case}/storage')
        return Helper(case, f'-follow {d}/{case}/shared -no-choice -lends device_storage' + (' -public device_storage' if public else ''))

    def laid(case):
        """What is left of a public recording and of the file that made the order."""
        return sh(f'ls {d}/{case}/shared; cat {d}/{case}/shared_config/filter_config 2>/dev/null; echo; ls {d}/{case}/menu 2>/dev/null').split()

    def asked(case, h):
        s = h.until(lambda s: s['filter'] == 'once', 25)
        check(case, 'the order is offered', s['filter'] == 'once' and not s['asks'] and s['folder'] == f'{d}/{case}/log', s)
        check(case, 'and begun', h.ask(cmd='order_start') == {'ok': True} and h.ask(cmd='order_start')['ok'] in (True, False))
        s = h.until(lambda s: s['asks'], 4)
        check(case, 'told while the logger asks', s['asks'] and s['filter'] == 'asking', s)

    def lent(case, public=True):
        first = [MOVED, 'start'] if public else ['start']
        h = lending(case, public)
        asked(case, h)
        check(case, 'which it does', ends(case, first + ['stop', LENT, 'start']), told(case))
        sh(f'touch {d}/{case}/ok')
        s = h.until(lambda s: s['filter'] == 'full', 30)
        check(case, 'the reports come, on in the closed folder', s['filter'] == 'full' and not s['asks'] and s['folder'] == f'{d}/{case}/log' and same(case, 'order.1', 'order-on'), s)
        check(case, 'told in that order', told(case) == first + ['stop', LENT, 'start', MOVED, 'stop', 'start'], told(case))
        check(case, 'the public recording and the file gone', laid(case) == [], laid(case))
        h.leave()
        whole = first + ['stop', LENT, 'start', MOVED, 'stop', 'start', 'stop'] + ([BACK] if public else [])
        check(case, 'stopped, its storage given back', ends(case, whole), told(case))
        h = lending(case, public)
        s = h.until(lambda s: s['filter'] in ('full', 'once'), 20)
        check(case, 'the modem keeps the order: not offered again', s['filter'] == 'full' and told(case) == whole + first and not sh(f'ls {d}/{case}/order.2 2>/dev/null').strip(), (s, told(case)))
        h.leave()

    def lentrest(case):
        """An order made in a public log by a phone that then rests: kept in mind until the phone restarts."""
        sh(f'touch {d}/{case}/rests')
        h = lending(case)
        asked(case, h)
        sh(f'touch {d}/{case}/ok')
        s = h.until(lambda s: s['filter'] == 'full' and not s['asks'], 30)
        time.sleep(8)
        s = h.ask(cmd='state')
        check(case, 'not offered again', s['filter'] == 'full' and s['folder'] == f'{d}/{case}/log', s)
        h.leave()
        h = lending(case)
        s = h.until(lambda s: s['filter'] in ('full', 'once'), 20)
        check(case, 'nor by the next helper', s['filter'] == 'full', s)
        h.leave()
        sh(f'echo 1000 > {d}/{case}/helper.order')
        h = lending(case)
        s = h.until(lambda s: s['filter'] in ('full', 'once'), 20)
        check(case, 'but after a restart of the phone', s['filter'] == 'once', s)
        h.leave()

    def eleven(case):
        """The same where the closed folder is the logger's own choice."""
        lent(case, False)

    def unanswered(case):
        h = lending(case)
        asked(case, h)
        s = h.until(lambda s: not s['asks'] and s['filter'] == 'once', 30)
        check(case, 'read on, and offered again', s['filter'] == 'once' and not s['asks'] and s['folder'] == f'{d}/{case}/log' and not s['error'], s)
        check(case, 'without a public recording', laid(case) == [] and told(case) == [MOVED, 'start', 'stop', LENT, 'start', MOVED, 'stop', 'start'], (laid(case), told(case)))
        h.leave()

    def left(case):
        """Gone while the logger asks: its question goes too."""
        h = lending(case)
        asked(case, h)
        h.leave()
        check(case, 'nothing is begun later', ends(case, [MOVED, 'start', 'stop', LENT, 'start', 'quit', MOVED, 'stop', BACK]), told(case))

    def torn(case):
        """Gone in the midst of the public recording."""
        sh(f'touch {d}/{case}/mute')
        h = lending(case)
        asked(case, h)
        sh(f'touch {d}/{case}/ok')
        for _ in range(60):
            if same(case, 'order.1', 'order-on'):
                break
            time.sleep(0.3)
        h.leave()
        check(case, 'the order ended', same(case, 'order.1', 'order-on') and same(case, 'order.2', 'order-off'), sh(f'ls {d}/{case}'))
        check(case, 'stopped, nothing left lying', ends(case, [MOVED, 'start', 'stop', LENT, 'start', MOVED, 'stop', BACK]) and laid(case) == [], (told(case), laid(case)))

    def refused(case):
        """The modem sends no report all the same."""
        sh(f'touch {d}/{case}/mute')
        h = lending(case)
        asked(case, h)
        sh(f'touch {d}/{case}/ok')
        s = h.until(lambda s: s['filter'] == 'silent', 45)
        check(case, 'told, and read on', s['filter'] == 'silent' and s['folder'] == f'{d}/{case}/log' and not s['error'] and laid(case) == [], (s, laid(case)))
        check(case, 'not begun again', h.ask(cmd='order_start')['ok'] is False)
        h.leave()

    QUIET = ['pause', 'path', 'memory', 'pause', 'path', 'start']

    def quieting(case, *more):
        """A Helio whose choice is out of reach and whose logger hands commands on to its daemon."""
        config = f'{d}/{case}/log_config/filter_config'
        if not sh(f'ls {config} 2>/dev/null').strip():
            sh(f'mkdir -p {d}/{case}/log_config {d}/{case}/base; : > {config}; chmod 444 {config}; cd {d}/{case}; touch classic slow quiet noauto {" ".join(more)}')
        return Helper(case)

    def orders(case):
        return sorted(sh(f'cd {d}/{case}; ls | grep order[.]').split())

    def strewn(case):
        """What is left in the shared storage."""
        return sh(f'ls {d}/{case}/base; ls {d}/{case}/menu 2>/dev/null').split()

    def quiet(case):
        h = quieting(case)
        s = h.until(lambda s: s['filter'] == 'full', 40)
        check(case, 'the reports come by themselves', s['filter'] == 'full' and s['folder'] == f'{d}/{case}/log' and not s['error'] and same(case, 'order.1', 'order-on'), s)
        check(case, 'told in that order', told(case) == ['start'] + QUIET, told(case))
        check(case, 'nothing left lying', strewn(case) == [], strewn(case))
        h.leave()
        whole = ['start'] + QUIET + ['stop']
        check(case, 'stopped, the order left to the modem', ends(case, whole) and orders(case) == ['order.1'], (told(case), orders(case)))
        check(case, 'the daemon has its own folder again', sh(f'cat {d}/{case}/quiet.path').strip() == f'{d}/{case}/log' and strewn(case) == [], (sh(f'cat {d}/{case}/quiet.path'), strewn(case)))
        h = quieting(case)
        s = h.until(lambda s: s['filter'] in ('full', 'phone'), 20)
        time.sleep(2)
        check(case, 'the next helper finds it made', s['filter'] == 'full' and told(case) == whole + ['start'], (s, told(case)))
        h.leave()
        sh(f'echo 1000 > {d}/{case}/helper.order; rm -f {d}/{case}/heeded')
        h = quieting(case)
        s = h.until(lambda s: s['filter'] == 'full', 40)
        check(case, 'made again after a restart of the phone', s['filter'] == 'full' and orders(case) == ['order.1', 'order.2'] and told(case) == whole + ['start', 'stop', 'start'] + QUIET, (s, told(case)))
        h.leave()

    def quietold(case):
        """A path an earlier helper did not take back: the daemon's folders lie there."""
        h = quieting(case)
        h.until(lambda s: s['filter'] == 'full', 40)
        h.leave()
        before = told(case)
        sh(f'cd {d}/{case}; mkdir -p base/efira-mtk/mdlog1/debuglogger/mdlog1_config; : > base/efira-mtk/mdlog1/debuglogger/mdlog1_config/filter_config; printf %s {d}/{case}/base/efira-mtk/mdlog1 > quiet.path')
        h = quieting(case)
        s = h.until(lambda s: s['filter'] in ('full', 'phone'), 20)
        check(case, 'taken back at the start', s['filter'] == 'full' and told(case) == before + ['pause', 'path', 'start'] and strewn(case) == [], (s, told(case), strewn(case)))
        h.leave()
        check(case, 'and nothing made there again', ends(case, before + ['pause', 'path', 'start', 'stop']) and strewn(case) == [], (told(case), strewn(case)))

    def quietslow(case):
        """The system's log takes longer to answer than the daemon to read: that the file was read is enough."""
        h = quieting(case, 'hangs')
        s = h.until(lambda s: s['filter'] == 'full', 40)
        check(case, 'seen as it is read', s['filter'] == 'full' and 'read by the logger' in s['start'] and told(case) == ['start'] + QUIET, (s, told(case)))
        h.leave()

    def quietunread(case):
        """The daemon may not read there: the usual recording goes on all the same."""
        h = quieting(case, 'unread')
        s = h.until(lambda s: s['filter'] == 'phone', 70)
        check(case, 'told, and read on', s['filter'] == 'phone' and 'does not say it was sent' in s['start'] and s['folder'] == f'{d}/{case}/log' and not s['error'] and told(case) == ['start'] + QUIET and orders(case) == [], (s, told(case)))
        h.leave()

    def quietmute(case):
        """The modem sends no report: the choice is left to a person, and after three times nothing is interrupted."""
        h = quieting(case, 'mute')
        s = h.until(lambda s: s['filter'] == 'phone', 70)
        check(case, 'left to be chosen by hand', s['filter'] == 'phone' and told(case) == ['start'] + QUIET and same(case, 'menu/' + FILE, 'order-on'), (s, told(case)))
        kept = sh(f'cat {d}/{case}/helper.quiet').splitlines()
        check(case, 'counted', kept[1:] == ['1'], kept)
        sh(f'touch {d}/{case}/heeded')
        s = h.until(lambda s: s['filter'] == 'full', 10)
        check(case, 'reports that come later are seen', s['filter'] == 'full' and not sh(f'ls {d}/{case}/helper.quiet 2>/dev/null').strip(), s)
        h.leave()
        before = told(case)
        sh(f"cd {d}/{case}; rm -f heeded helper.order; printf '%s\n3\n' '{kept[0]}' > helper.quiet")
        h = quieting(case)
        s = h.until(lambda s: s['filter'] == 'phone', 40)
        check(case, 'not tried a fourth time', s['filter'] == 'phone' and told(case) == before + ['start'], (s, told(case)))
        h.leave()

    def quietleft(case):
        """Gone while the daemon records into memory."""
        h = quieting(case, 'unread')
        for _ in range(100):
            if 'memory' in told(case):
                break
            time.sleep(0.2)
        h.leave()
        check(case, 'stopped, nothing left lying', ends(case, ['start', 'pause', 'path', 'memory', 'pause', 'path', 'stop']) and strewn(case) == [], (told(case), strewn(case)))

    def records(case):
        h = Helper(case)
        sums, counts = h.raw(False, 25, lambda sums, counts: counts.get(0x70, 0) >= RECORDS)
        check(case, 'the raw stream has every record', counts == {0x70: RECORDS} and 'lost' not in sums, (sums, counts))
        h.leave()

    def pieces(case):
        """A log handed over piece by piece: read when the state is asked for, on across the pieces and into the next file, aged
        from the copy; and the app is called once the helper is gone."""
        log = f'{d}/{case}/log'
        size = os.path.getsize(f'{folder}/a.muxz')
        # Cut in the middle of a block.
        cut = size // 2 + 77
        ahead = int(sh('date +%s%N').strip()[:13]) - int(time.time() * 1000)

        def lay(name, command, back=0):
            to = f'{log}/active/{name}-{int(time.time() * 1000) + ahead - back}.piece'
            sh(f'{command} > {log}/part && mv {log}/part {to}')

        sh(f'mkdir {log}/active')
        lay('1n', f'head -c {cut} {d}/a.muxz')
        h = Helper(case, f'-pieces {log} -gone gone/.Receiver')
        since, total = 0, 0

        def pull():
            nonlocal since, total
            while True:
                state = h.ask(cmd='state', raw=2)
                while True:
                    head = h.ask(cmd='diag', since=since, all=True)
                    data = h.p.stdout.read(head['bytes'])
                    since = head['last']
                    check(case, 'no overrun or short reply', not head['lost'] and len(data) == head['bytes'])
                    at = 0
                    while at < len(data):
                        length = int.from_bytes(data[at + 10:at + 14], 'little')
                        total += length
                        at += 14 + length
                    if not head['more']:
                        break
                if not state.get('left'):
                    return state

        s = pull()
        check(case, 'read at once, with no filter to choose', total > 0 and s['pieces'] and s['piece'] == 1 and not s['pls'] and s['filter'] == 'unable', (total, s))
        before = total
        pull()
        check(case, 'no replay', total == before, total)
        # Two more before anybody asks again: the rest of the file, and the next one.
        lay('2', f'tail -c +{cut + 1} {d}/a.muxz')
        lay('10n', f'cat {d}/b.muxz', 3000)
        s = pull()
        check(case, 'all bytes and records across the pieces', (total, s['records'], s['bad'], s['piece']) == (made['bytes'], RECORDS, 0, 10), (total, s['records'], s['bad'], s['piece']))
        records = h.ask(cmd='records')
        now = int(time.time() * 1000) + ahead
        check(case, 'the moment is that of the copy', 2000 <= now - records['now'] <= 60000, now - records['now'])
        h.p.kill()
        called = ''
        for _ in range(20):
            called = sh(f'cat {d}/{case}/gone.log 2>/dev/null; true')
            if called:
                break
            time.sleep(0.5)
        check(case, 'the app is called when the helper is gone', '-n gone/.Receiver' in called, called)
        # The logger is the app's to stop here: nothing for a next helper to do.
        more = f'-pieces {log} -gone gone/.Receiver'
        h = Helper(case, more)
        ends_by(case, h.ask(cmd='state'))
        check(case, 'no run is noted', marks(case) == [], marks(case))
        together(case)
        said = ending(case, more)
        told = sh(f'cat {d}/{case}/am.log 2>/dev/null; true')
        check(case, 'nor left behind, and the logger is told nothing', (marks(case), said, told) == ([], '', ''), (marks(case), said, told))

    def everything(case):
        h = Helper(case)
        sums, counts = h.raw(True, 25, lambda sums, counts: sums.get(0x71, 0) >= made['bytes'])
        check(case, 'and, asked for everything, every byte', sums == {0x71: made['bytes']}, (sums, made['bytes']))
        h.leave()

    def trace(case):
        """A modem without the agent."""
        sh(f'touch {d}/{case}/classic')
        h = Helper(case)
        sums, counts = h.raw(False, 30, lambda sums, counts: counts.get(0x73, 0) >= MESSAGES // 4)
        check(case, 'the raw stream has the classic trace\'s messages', counts.get(0x73, 0) >= MESSAGES // 4 and 'lost' not in sums, (sums, counts))
        h.leave()

    def bare(case):
        """The logger left no database beside the log."""
        sh(f'touch {d}/{case}/classic {d}/{case}/slow; rm -f {d}/{case}/*.layout; : > {d}/{case}/bare')
        h = Helper(case)
        s = h.until(lambda s: s['layout'] == 'missing', 30)
        check(case, 'told why', s['layout'] == 'missing' and 'no modem database' in s['layout_why'] and not s['classic'], s)
        h.leave()

    threads = []
    for case in (over, overfifteen, overbyhand, overmute, overempty, overunknown, whole, goesback, killed, recording, again, shared, card, moved, handed, brief, shut, redirect, redirectapp, pls, plsring, plspast, plsawait, plsodd, plslost, plsleft, plsfilter, plskilled, plskept, plsunknown, bridge, bridgeauto, none, mended, memory, asks, closed, never, woken, leftbehind, leftalone, leftshared, lefttheirs, leftjoined, leftrestart, leftpruned, leftlater, leftstopped, leftothers, leftclosed, leftunseen, leftunheard, downearly, leftoff, leftdeaf, down, leftunread, besideread, beside, leftpls, leftalonepls, leftbridge, leftredirect, againpls, leftorder, leftchoice, leftjoinedchoice, leftbetween, leftquiet, leftasked, leftlent, picked, sixteen, auto, autofail, older, section, nosection, exchange, exchangelate, exchangemute, exchangekilled, exchangenot, mute, retry, retryfull, other, records, pieces, everything, helio, trace, bare, ordered, chosen, fixed, deaf, early, rest, lentrest, samsung, newer, byhand, lent, eleven, unanswered, left, torn, refused, quiet, quietold, quietslow, quietunread, quietmute, quietleft, inject):
        # CASES="early rest" runs only those.
        if os.environ.get('CASES') and case.__name__ not in os.environ['CASES'].split():
            continue
        sh(f"mkdir -p {d}/{case.__name__}/log; cp {d}/{'helper1' if case in (leftbetween, leftquiet, quiet, quietold, quietslow, quietunread, quietmute, quietleft) else 'helper0' if case in (leftorder, leftchoice, leftjoinedchoice, leftasked, leftlent, helio, trace, bare, ordered, chosen, fixed, deaf, early, rest, lentrest, samsung, newer, byhand, lent, eleven, unanswered, left, torn, refused) else 'helper'} {d}/{case.__name__}/helper")
        threads.append(threading.Thread(target=case, args=(case.__name__,)))
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    sys.exit(1 if failed else 0)


if sys.argv[1] == 'make':
    make(sys.argv[2])
else:
    run(sys.argv[2], sys.argv[3], sys.argv[4] if len(sys.argv) > 4 else None)
