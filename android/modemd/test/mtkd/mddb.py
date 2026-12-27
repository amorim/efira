"""A made-up modem database (MDDB_*.EDB) of the kind mtk_mddb.h reads, for follow.py: a few types, a message, traces."""
import lzma, struct

PAGE = 0x20000
NONE = b'\xff\xff\0\0\0\0\0\0'


class Part:
    """Rows on pages: the data from the page's start, their (offset, length) pairs from its end."""
    def __init__(self, page=PAGE):
        self.page, self.pages = page, []

    def add(self, row):
        if not self.pages or 0x28 + sum(map(len, self.pages[-1])) + len(row) + 8 * len(self.pages[-1]) + 8 > self.page:
            self.pages.append([])
        self.pages[-1].append(bytes(row))
        # The address a row had where the file was made is anything.
        return struct.pack('<HHI', len(self.pages) + 1, len(self.pages[-1]) - 1, 0x5A5A5A5A)

    def bytes(self):
        out = bytearray(self.page) + struct.pack('<HHI', 1, 0xFFFF, 2).ljust(self.page, b'\0')
        out[:8] = struct.pack('<HHI', 0, 0xFFFF, 1)
        for number, rows in enumerate(self.pages, 2):
            page, at = bytearray(self.page), 0x28
            for i, row in enumerate(rows):
                page[at:at + len(row)] = row
                struct.pack_into('<II', page, self.page - 8 * (i + 1), at, len(row))
                at += len(row)
            struct.pack_into('<HHIII', page, 0, number, 0xFFFF, 3, len(rows), at)
            out += page
        return bytes(out)


VOID, CHAR, SHORT, INT, ENUM, STRUCT, UNION, TYPEDEF, UNSIGNED = 0x10000, 0x20000, 0x40000, 0x80000, 0x2000000, 0x4000000, 0x8000000, 0x10000000, 0x80000000


class Database:
    def __init__(self):
        self.parts = {}

    def part(self, table, part, page=PAGE):
        return self.parts.setdefault((table, part), Part(page))

    def text(self, table, part, value):
        return self.part(table, part).add(value.encode() + b'\0')

    def compound(self, table, name, members):
        """A structure (table 0) or union (1): members are (kind, type, name, sizes)."""
        refs = b''
        for kind, type_, own, sizes in members:
            dims = self.part(table, 6).add(b''.join(struct.pack('<I', n) for n in sizes)) if sizes else NONE
            row = struct.pack('<II', 0, kind | len(sizes) << 4) + self.text(table, 5, type_) + self.text(table, 5, own) + NONE + dims + dims + bytes(4)
            refs += self.part(table, 1).add(row)
        self.part(table, 0).add(struct.pack('<III', 0, len(members), 0) + self.part(table, 6).add(refs) + self.text(table, 5, name) + NONE + bytes(4))

    def enumeration(self, name, values):
        refs = b''.join(self.part(2, 1).add(self.text(2, 6, k) + struct.pack('<i', v)) for k, v in values)
        self.part(2, 0).add(struct.pack('<I', len(values)) + self.text(2, 6, name) + self.part(2, 7, 2 * PAGE).add(refs) + NONE + bytes(4))

    def typedef(self, name, kind, of=''):
        self.part(4, 1).add(struct.pack('<II', 0, kind) + self.text(4, 5, of) + self.text(4, 5, name) + NONE * 3 + bytes(4))

    def message(self, number, type_):
        own = self.part(5, 1).add(struct.pack('<II', 0, TYPEDEF) + self.text(5, 4, type_) + self.text(5, 4, '') + NONE * 3 + bytes(4))
        self.part(5, 0).add(struct.pack('<I', number) + own)

    def trace(self, id_, name, text, parameters):
        row = struct.pack('<II', id_, id_ >> 20) + self.text(12, 4, name) + self.text(12, 4, text) + struct.pack('<II', parameters, 1) + NONE
        self.part(12, 0).add(row.ljust(64, b'\0'))

    def bytes(self):
        heads, body = b'', b''
        begin = 12 + 4 * 64 + 64 * 0x88
        for table in range(64):
            heads += b'HEAD' + struct.pack('<I', 16)
            for part in range(16):
                p = self.parts.get((table, part))
                data = p.bytes() if p else b''
                heads += struct.pack('<II', begin + len(body), len(data))
                body += data
        whole = b'LTED' + struct.pack('<II', 2, 64) + b''.join(struct.pack('<I', 12 + 4 * 64 + 0x88 * t) for t in range(64)) + heads + body
        # Unpacked, the length is not told: the file's record has it.
        packed = lzma.compress(whole, lzma.FORMAT_ALONE, filters=[{'id': lzma.FILTER_LZMA1, 'dict_size': 1 << 22, 'preset': 1}])
        assert packed[5:13] == b'\xff' * 8
        packed = packed[:5] + packed[13:]
        head = b'CATD' + bytes(8) + b'HEAD' + bytes(44) + b'DATA' + struct.pack('<IIII', 0x28, 0x80, 4, 2) + b'\0\1' + b'DATA' + struct.pack('<IIII', 0x41, 0x84, len(packed), len(whole))
        return head.ljust(0x84, b'\0') + packed


SIB1, REQUEST, STATUS = 698351630, 705691654, 16370
# RRC's measurements: as long as real ones, and sent without being ordered, as a Helio G85 does.
MEASURED, LEVELS = 16310, 4720
# A report that comes only when ordered, and what orders one: the message, its SAP, its sender and L4C of either SIM.
ORDERED = 16390
ORDER = (16042, 64, 13, 186, 187)


def made():
    d = Database()
    for name, kind in (('kal_uint8', CHAR | UNSIGNED), ('kal_uint16', SHORT | UNSIGNED), ('kal_uint32', INT | UNSIGNED)):
        d.typedef(name, kind)
    d.typedef('EARFCN', TYPEDEF, 'kal_uint32')
    d.typedef('rat_enum', ENUM, 'enum_1')
    d.typedef('cell_struct', STRUCT, 'struct_1')
    d.typedef('status_struct', STRUCT, 'struct_2')
    d.typedef('measured_struct', STRUCT, 'struct_3')
    d.typedef('msg_type', ENUM, 'msg_type')
    d.typedef('module_type', ENUM, 'module_type')
    d.typedef('sap_type', ENUM, 'sap_type')
    d.enumeration('enum_1', [('RAT_A', 0), ('RAT_B', 300)])
    # As long as a real one: its list does not fit in a page of the usual size, so the lists' pages are twice that.
    d.enumeration('msg_type', [('MSG_ID_FILLER_%d' % i, i) for i in range(501, 15000)] + [('MSG_ID_EM_EL1_STATUS_IND', STATUS), ('MSG_ID_EM_ERRC_MOB_MEAS_INTRARAT_INFO_IND', MEASURED), ('MSG_ID_EM_RAC_INFO_IND', ORDERED), ('MSG_ID_DHLL4C_EM_UPDATE_REQ', ORDER[0])] + [('MSG_ID_LATER_%d' % i, i) for i in range(17000, 20000)])
    d.enumeration('module_type', [('MOD_ERRC', 666), ('MOD_ERRC_2', 667), ('MOD_EL1_2', 753), ('MOD_DHL_READER', ORDER[2]), ('MOD_L4C', ORDER[3]), ('MOD_L4C_2', ORDER[4])])
    d.enumeration('sap_type', [('INVALID_SAP', 0), ('EM_PS_SAP', ORDER[1])])
    d.enumeration('enum_2', [('PROTOCOL_SECTION__LTE_RRC_BCCH_DL_SCH', 701)])
    d.compound(0, 'struct_1', [(TYPEDEF, 'kal_uint8', 'band', ()), (TYPEDEF, 'kal_uint16', 'pci', ()), (TYPEDEF, 'EARFCN', 'earfcn', ()),
                               (TYPEDEF, 'kal_uint8', 'ant', (2, 3)), (VOID | 1, '', 'next', ())])
    d.compound(1, 'union_1', [(TYPEDEF, 'kal_uint32', 'whole', ()), (TYPEDEF, 'kal_uint8', 'part', (6,))])
    d.compound(0, 'struct_2', [(TYPEDEF, 'kal_uint8', 'ref_count', ()), (TYPEDEF, 'kal_uint8', 'lp_reserved', ()), (TYPEDEF, 'kal_uint16', 'msg_len', ()),
                               (TYPEDEF, 'kal_uint8', 'count', ()), (TYPEDEF, 'cell_struct', 'cell_info', (2,)), (TYPEDEF, 'rat_enum', 'rat', ()), (UNION, 'union_1', 'more', ())])
    d.compound(0, 'struct_3', [(TYPEDEF, 'kal_uint8', 'ref_count', ()), (TYPEDEF, 'kal_uint8', 'lp_reserved', ()), (TYPEDEF, 'kal_uint16', 'msg_len', ()),
                               (TYPEDEF, 'kal_uint8', 'levels', (LEVELS,))])
    d.message(501, '')
    d.message(STATUS, 'status_struct')
    d.message(MEASURED, 'measured_struct')
    d.message(ORDERED, 'status_struct')
    d.trace(SIB1, 'ERRC_SYS_SIB1_PEER', '[NW->MS]SystemInformationBlockType1', 0)
    d.trace(SIB1 + 1, 'ERRC_SYS_STATE', 'state %', 1)
    d.trace(REQUEST, 'ERRC_MSG_RRC_CONN_REQ', '[MS->NW] RRCConnectionRequest(EARFCN[%], PCI[%])', 6)
    return d.bytes()


# What the helper has to make of it: worked out by hand from the types above.
LINES = [f'ERRC_SYS_SIB1_PEER({SIB1}), OTA_MSG_OFFSET, 12', f'ERRC_MSG_RRC_CONN_REQ({REQUEST}), OTA_MSG_OFFSET, 18', 'PROTOCOL_SECTION__LTE_RRC_BCCH_DL_SCH(701)', '667', '753',
         '#EM_ORDER\n' + ' '.join(map(str, ORDER))] + [
    f'MSG_ID_EM_EL1_STATUS_IND({STATUS}), {line}' for line in (
        'count, 24, 1', 'cell_info[0], 28, 20', 'cell_info[0].band, 28, 1', 'cell_info[0].pci, 30, 2', 'cell_info[0].earfcn, 32, 4', 'cell_info[0].ant[0][0], 36, 1',
        'cell_info[1].pci, 50, 2', 'cell_info[1].ant[1][2], 61, 1', 'cell_info[1].next, 64, 4', 'rat, 68, 2', 'more, 72, 8', 'more.whole, 72, 4', 'more.part[5], 77, 1',
        'PEER_OFFSET, 88')]
LINES.append(f'MSG_ID_EM_ERRC_MOB_MEAS_INTRARAT_INFO_IND({MEASURED}), levels[{LEVELS - 1}], {24 + LEVELS - 1}, 1')
ABSENT = ['ERRC_SYS_STATE', 'MSG_ID_FILLER', '\n666\n']
