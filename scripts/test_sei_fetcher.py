#!/usr/bin/env python3
"""Unit tests for SEI fetching, XLSX/CSV parsing, smart matching, reconciliation, and SEIX1 binary trailer."""

from __future__ import annotations

import datetime
import io
import lzma
import struct
import sys
import unittest
import zipfile
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import build_anatel_cache as bac
import sei_fetcher as sf


def _make_xlsx(rows: list[list[str]], trailing_junk: bytes = b"", use_inline: bool = True) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr(
            "[Content_Types].xml",
            '<?xml version="1.0" encoding="UTF-8"?>'
            '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"></Types>',
        )
        sheet_lines = [
            '<?xml version="1.0" encoding="UTF-8"?>',
            '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>',
        ]
        for r_idx, row in enumerate(rows, start=1):
            cells = []
            for c_idx, val in enumerate(row):
                col = ""
                n = c_idx + 1
                while n > 0:
                    n, rem = divmod(n - 1, 26)
                    col = chr(ord("A") + rem) + col
                esc = val.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                if use_inline:
                    cells.append(f'<c r="{col}{r_idx}" t="inlineStr"><is><t>{esc}</t></is></c>')
                else:
                    cells.append(f'<c r="{col}{r_idx}"><v>{esc}</v></c>')
            sheet_lines.append(f'<row r="{r_idx}">{"".join(cells)}</row>')
        sheet_lines.append("</sheetData></worksheet>")
        sheet_bytes = "\n".join(sheet_lines).encode("utf-8") + trailing_junk
        zf.writestr("xl/worksheets/sheet1.xml", sheet_bytes)
    return buf.getvalue()


HEADER = [
    "Acao", "uid", "NumEstacao", "NomeIndicativo", "IdInfraFisica",
    "SiglaUf", "NomeMunicipio", "EnderecoEstacao", "EndNumero",
    "Latitude", "Longitude", "Tecnologia", "tipoTecnologia",
    "FreqTxMHz", "FreqRxMHz", "DesignacaoEmissao", "Azimute",
    "AnguloMeiaPotenciaAntena", "AlturaAntena", "AnguloElevacao",
    "GanhoAntena", "PotenciaTransmissorWatts",
    "CodEquipamentoTransmissor", "CodEquipamentoAntena", "DataLicenciamento",
]


class SeiFetcherTests(unittest.TestCase):
    def test_xlsx_trailing_junk_and_control_chars(self) -> None:
        rows = [
            HEADER,
            [
                "novo", "u1", "", "CE_KAX_01\x0b", "INF123",
                "CE", "Crateus", "Rua SDO", "S/N",
                "-5.186758", "-40.828901", "LTE", "",
                "788.0", "733.0", "10M0G7W", "10.0",
                "70.0", "30.0", "0.0", "13.8", "40.0",
                "103952403257", "0", "",
            ],
        ]
        junk = b"\n<row r='9999'><c r='A9999'><v>CORRUPT_TAIL</v></c></row>"
        xlsx = _make_xlsx(rows, trailing_junk=junk)
        deltas = sf.parse_planilha_bytes(xlsx, "Vivo", "53500.170107/2026-97", "2026-12-23")
        self.assertEqual(len(deltas), 1)
        d = deltas[0]
        self.assertEqual(d["entity"], "Vivo")
        self.assertEqual(d["indicative_name"], "CE_KAX_01")
        self.assertEqual(d["uf"], "CE")
        self.assertEqual(len(d["rows"]), 1)
        self.assertEqual(d["rows"][0]["tech"], "LTE")
        self.assertEqual(d["rows"][0]["band"], "28")
        self.assertEqual(d["rows"][0]["date"], "2026-12-23")

    def test_xlsx_non_cellular_prefilter_skips(self) -> None:
        rows = [
            HEADER,
            [
                "excluir", "u1", "687442630", "RDP CS", "",
                "SP", "Rio das Pedras", "Rua Campestre", "S/N",
                "-22.7997", "-47.6619", "", "",
                "14721.0", "15141.5", "3M00G7W", "142.0",
                "2.4", "20.0", "1.1", "36.5", "126.0",
                "004030301882", "007980201705", "2020-04-06",
            ],
        ]
        xlsx = _make_xlsx(rows)
        self.assertIsNone(sf.parse_xlsx_rows(xlsx))

    def test_proceeding_html_parser(self) -> None:
        sample_html = """
        <tr><td><b>Interessados:</b></td><td>Empresa Terceira<br />Telefonica Brasil S.a.<br /></td></tr>
        <tr><td><input title="Planilha" value="18559800"/><span>Acesso Restrito</span></td></tr>
        <tr><td><input title="Relatório" value="18559801"/><a onclick="window.open('md_pesq_documento_consulta_externa.php?pdf=1')"></a></td></tr>
        <tr><td><input title="Planilha" value="18559825"/><a onclick="window.open('md_pesq_documento_consulta_externa.php?a=2')"></a></td></tr>
        <tr><td><input title="Planilha" value="18559811"/><a onclick="window.open('md_pesq_documento_consulta_externa.php?a=1')"></a></td></tr>
        """
        entity, planilhas = sf.parse_proceeding_html(sample_html)
        self.assertEqual(entity, "Vivo")
        # Restricted Planilha 18559800 must NOT steal Relatorio 18559801's window.open link
        self.assertEqual([p[0] for p in planilhas], ["18559811", "18559825"])

    def test_chronological_sei_merge_and_smart_matching(self) -> None:
        store = sf.SeiSiteStore()

        # Filing 1: novo without station_id (LTE B28)
        f1 = {
            "station_id": None, "entity": "TIM", "indicative_name": "PRIOR_0225", "infra_id": "PRBPR004",
            "uf": "PR", "city": "Ibipora", "address": "Rua Pr-090", "lat": -23.197578, "lon": -51.020795,
            "sei_protocol": "53500.010000/2026-01", "sei_date": "2026-03-01",
            "rows": [
                {"acao": "novo", "uid": "a1", "tech": "LTE", "band": "28", "tx": 778.0, "rx": 723.0, "bw": 10.0,
                 "nr_mode": None, "az": 0, "beamwidth": 74.0, "height": 30.0, "tilt": 0.0, "gain": 12.0,
                 "power": 40.0, "rru": "085672001350", "ant": None, "date": "2026-03-01"},
            ],
        }
        store.apply_filing(f1)
        self.assertEqual(len(store.sites), 1)
        syn_id_1 = next(iter(store.sites.values()))["synthetic_id"]

        # Filing 2: modificar with slightly shifted coords (200m) but same NomeIndicativo adds NR n78 + assigns station_id
        f2 = {
            "station_id": 1018123456, "entity": "TIM", "indicative_name": "PRIOR-0225", "infra_id": "",
            "uf": "PR", "city": "Ibipora", "address": "Rua Pr-090 Km 385", "lat": -23.199000, "lon": -51.020795,
            "sei_protocol": "53500.090000/2026-02", "sei_date": "2026-08-15",
            "rows": [
                {"acao": "novo", "uid": "a2", "tech": "NR", "band": "78", "tx": 3550.0, "rx": 3550.0, "bw": 100.0,
                 "nr_mode": "SA-NSA", "az": 0, "beamwidth": 65.0, "height": 32.0, "tilt": 2.0, "gain": 24.0,
                 "power": 200.0, "rru": "116672103257", "ant": None, "date": "2026-08-15"},
            ],
        }
        store.apply_filing(f2)
        self.assertEqual(len(store.sites), 1)
        merged = next(iter(store.sites.values()))
        self.assertEqual(merged["synthetic_id"], syn_id_1)
        self.assertEqual(merged["station_id"], 1018123456)
        self.assertEqual(len(merged["channels"]), 2)
        self.assertEqual(merged["sei_protocol"], "53500.090000/2026-02")

        # Filing 3: excluir removes LTE channel, leaves NR channel
        f3 = {
            "station_id": 1018123456, "entity": "TIM", "indicative_name": "PRIOR_0225", "infra_id": "",
            "uf": "PR", "city": "Ibipora", "address": "", "lat": -23.199000, "lon": -51.020795,
            "sei_protocol": "53500.120000/2026-03", "sei_date": "2026-10-01",
            "rows": [
                {"acao": "excluir", "uid": "a1", "tech": "LTE", "band": "28", "tx": 778.0, "rx": 723.0, "bw": 10.0,
                 "nr_mode": None, "az": 0, "beamwidth": None, "height": None, "tilt": None, "gain": None,
                 "power": None, "rru": None, "ant": None, "date": "2026-10-01"},
            ],
        }
        store.apply_filing(f3)
        self.assertEqual(len(store.sites), 1)
        self.assertEqual(len(next(iter(store.sites.values()))["channels"]), 1)

        # Excluir-only filing for unknown site should NOT create a site
        f_excl = dict(f3, station_id=9999999, indicative_name="GHOST_01", lat=-10.0, lon=-40.0)
        store.apply_filing(f_excl)
        self.assertEqual(len(store.sites), 1)

        # Distinct named site 30 m away must NOT merge (guardrail > 15 m)
        f_other_named = dict(
            f1,
            indicative_name="PRIOR_9999",
            infra_id="",
            lat=-23.199270,  # ~30 m south of merged
            lon=-51.020795,
        )
        store.apply_filing(f_other_named)
        self.assertEqual(len(store.sites), 2)

    def test_reconcile_sei_with_licenciamento_and_binary_trailer(self) -> None:
        store = sf.SeiSiteStore()

        # Site A: has station_id matching Licenciamento -> should graduate
        store.apply_filing({
            "station_id": 5001, "entity": "Vivo", "indicative_name": "VIVO_A", "infra_id": "",
            "uf": "SP", "city": "Sao Paulo", "address": "Av Paulista 1000", "lat": -23.5614, "lon": -46.6558,
            "sei_protocol": "53500.001/2026-01", "sei_date": "2026-11-01",
            "rows": [{"acao": "novo", "uid": "1", "tech": "LTE", "band": "7", "tx": 2660.0, "rx": 2540.0, "bw": 20.0,
                      "nr_mode": None, "az": 0, "beamwidth": 65.0, "height": 30.0, "tilt": 0.0, "gain": 18.0,
                      "power": 40.0, "rru": None, "ant": None, "date": "2026-11-01"}],
        })
        # Site B: no station_id, within 25 m of Claro Licenciamento site -> smart match -> graduate
        store.apply_filing({
            "station_id": None, "entity": "Claro", "indicative_name": "CLARO_B", "infra_id": "",
            "uf": "SP", "city": "Sao Paulo", "address": "Rua Augusta 500", "lat": -23.55520, "lon": -46.66000,
            "sei_protocol": "53500.002/2026-02", "sei_date": "2026-11-02",
            "rows": [{"acao": "novo", "uid": "2", "tech": "NR", "band": "78", "tx": 3550.0, "rx": 3550.0, "bw": 100.0,
                      "nr_mode": "SA", "az": 120, "beamwidth": 65.0, "height": 35.0, "tilt": 2.0, "gain": 24.0,
                      "power": 200.0, "rru": None, "ant": None, "date": "2026-11-02"}],
        })
        # Site C: same exact coordinates as Claro Licenciamento, but carrier is TIM (tower sharing) -> MUST STAY PENDING!
        store.apply_filing({
            "station_id": None, "entity": "TIM", "indicative_name": "TIM_SHARED_C", "infra_id": "",
            "uf": "SP", "city": "Sao Paulo", "address": "Rua Augusta 500", "lat": -23.55500, "lon": -46.66000,
            "sei_protocol": "53500.003/2026-03", "sei_date": "2026-12-20",
            "rows": [{"acao": "novo", "uid": "3", "tech": "NR", "band": "78", "tx": 3450.0, "rx": 3450.0, "bw": 100.0,
                      "nr_mode": "SA-NSA", "az": 240, "beamwidth": 65.0, "height": 38.0, "tilt": 1.0, "gain": 24.0,
                      "power": 200.0, "rru": None, "ant": None, "date": "2026-12-20"}],
        })

        lic_sites = [
            {
                "id": 5001, "uf": "SP", "city": "Sao Paulo", "addr": "Av Paulista 1000", "ent": "Vivo",
                "lat": -23.5614, "lon": -46.6558, "mask": bac.TECH_TO_BIT["LTE"],
                "techs": [{"t": "LTE", "b": [{"b": "7", "c": [], "p": 40.0, "r": None, "a": None, "d": "2026-12-01", "nm": None}], "s": []}],
            },
            {
                "id": 5002, "uf": "SP", "city": "Sao Paulo", "addr": "Rua Augusta 500", "ent": "Claro",
                "lat": -23.55500, "lon": -46.66000, "mask": bac.TECH_TO_BIT["NR"],
                "techs": [{"t": "NR", "b": [{"b": "78", "c": [], "p": 200.0, "r": None, "a": None, "d": "2026-12-01", "nm": "SA"}], "s": []}],
            },
        ]

        pending, graduated, upgraded = sf.reconcile_sei_with_licenciamento(store, lic_sites, prune_matched=True)
        self.assertEqual(graduated, 2)
        self.assertEqual(upgraded, 0)
        self.assertEqual(len(pending), 1)
        self.assertEqual(len(store.sites), 1)
        sei_c = pending[0]
        self.assertTrue(sei_c["is_sei"])
        self.assertEqual(sei_c["sei_kind"], sf.SEI_KIND_NEW)
        self.assertEqual(sei_c["indicative_name"], "TIM_SHARED_C")
        self.assertEqual(sei_c["sei_protocol"], "53500.003/2026-03")
        self.assertGreaterEqual(sei_c["id"], sf.SEI_SYNTHETIC_ID_BASE)

        # Verify backwards-compatible ANATEL1 v2 binary encoding + SEIX1 v2 trailer
        raw = bac.encode_binary(lic_sites + pending, generated_at=1798340000, equipments=[])
        self.assertEqual(raw[:8], b"ANATEL1\x00")
        ver, gen_at, count = struct.unpack_from("<HQI", raw, 8)
        self.assertEqual(ver, 2)
        self.assertEqual(gen_at, 1798340000)
        self.assertEqual(count, 3)
        self.assertIn(b"SEIX1\x00\x02", raw)
        self.assertIn(b"TIM_SHARED_C", raw)
        self.assertIn(b"53500.003/2026-03", raw)

        # Verify SEI cache XZ round-trip
        cache_obj = {
            "version": 1, "updatedAt": 1798340000, "highWaterDate": "2026-12-20",
            "seenProtocols": {"53500.003/2026-03": {"d": "2026-12-20", "docs": ["1"]}},
            "sites": list(store.sites.values()),
        }
        xz = lzma.compress(sf.json.dumps(cache_obj).encode("utf-8"), format=lzma.FORMAT_XZ)
        reloaded = sf.load_sei_cache_bytes(xz)
        self.assertEqual(len(reloaded["sites"]), 1)

    def test_sei_upgrade_overlays_existing_licenciamento_site_and_graduates_when_approved(self) -> None:
        store = sf.SeiSiteStore()
        # Existing Vivo site #8486 gets a SEI modificar adding 5G NR n78 + new LTE B7,
        # while widening already-licensed LTE B3 (10->20 MHz) + changing RRU + adding sector 140°.
        store.apply_filing({
            "station_id": 8486, "entity": "Vivo", "indicative_name": "SP_AGUDOS_01", "infra_id": "",
            "uf": "SP", "city": "Agudos", "address": "Av Belgrado", "lat": -22.4719, "lon": -48.9655,
            "sei_protocol": "53500.170999/2026-44", "sei_date": "2026-12-23",
            "rows": [
                {"acao": "novo", "uid": "u1", "tech": "NR", "band": "78", "tx": 3550.0, "rx": 3550.0, "bw": 100.0,
                 "nr_mode": "SA-NSA", "az": 20, "beamwidth": 65.0, "height": 40.0, "tilt": 2.0, "gain": 24.0,
                 "power": 200.0, "rru": "116672103257", "ant": None, "date": "2026-12-23"},
                # Widening already-licensed LTE B3 + new RRU + new sector azimuth must NOT count as a SEI upgrade
                {"acao": "modificar", "uid": "u2", "tech": "LTE", "band": "3", "tx": 1820.0, "rx": 1725.0, "bw": 20.0,
                 "nr_mode": None, "az": 140, "beamwidth": 65.0, "height": 40.0, "tilt": 2.0, "gain": 18.0,
                 "power": 40.0, "rru": "999999999999", "ant": None, "date": "2026-12-23"},
                # Brand-new LTE B7 band MUST count as a SEI upgrade
                {"acao": "novo", "uid": "u3", "tech": "LTE", "band": "7", "tx": 2655.0, "rx": 2535.0, "bw": 20.0,
                 "nr_mode": None, "az": 20, "beamwidth": 65.0, "height": 40.0, "tilt": 2.0, "gain": 18.0,
                 "power": 40.0, "rru": "058221803257", "ant": None, "date": "2026-12-23"},
            ],
        })

        lic_sites = [
            {
                "id": 8486, "uf": "SP", "city": "Agudos", "addr": "Av Belgrado", "ent": "Vivo",
                "lat": -22.4719, "lon": -48.9655, "mask": bac.TECH_TO_BIT["LTE"],
                "techs": [{
                    "t": "LTE",
                    "b": [
                        {"b": "3", "c": [{"tx": 1820.0, "bw": 10.0, "lo": 1815.0, "hi": 1825.0, "rx": 1725.0, "nm": None}],
                         "p": 40.0, "r": "058221803257", "a": None, "d": "2023-09-26", "nm": None},
                        {"b": "28", "c": [{"tx": 788.0, "bw": 10.0, "lo": 783.0, "hi": 793.0, "rx": 733.0, "nm": None}],
                         "p": 40.0, "r": "058221803257", "a": None, "d": "2023-09-26", "nm": None},
                    ],
                    "s": [{"az": 20, "bw": 60.0, "h": 40.0, "t": 2.0, "g": 16.0, "p": 40.0, "r": "058221803257", "a": None, "b": ["3", "28"]}],
                }],
            },
        ]

        pending, graduated, upgraded = sf.reconcile_sei_with_licenciamento(store, lic_sites, prune_matched=True)
        self.assertEqual(len(pending), 0)
        self.assertEqual(graduated, 0)
        self.assertEqual(upgraded, 1)
        # SEI entry must remain in store until Anatel approves the upgrade
        self.assertEqual(len(store.sites), 1)

        lic = lic_sites[0]
        self.assertTrue(lic["is_sei"])
        self.assertEqual(lic["sei_kind"], sf.SEI_KIND_UPGRADE)
        # Only new tech (NR:78) and new band (LTE:7) are flagged — NOT BW/RRU/sector changes on existing LTE:3!
        self.assertEqual(lic["sei_upgraded_bands"], ["LTE:7", "NR:78"])
        self.assertEqual(lic["mask"], bac.TECH_TO_BIT["NR"] | bac.TECH_TO_BIT["LTE"])
        tech_map = {t["t"]: t for t in lic["techs"]}
        self.assertIn("NR", tech_map)
        self.assertEqual(tech_map["NR"]["b"][0]["b"], "78")
        lte_bands = {b["b"]: b for b in tech_map["LTE"]["b"]}
        # Unmodified licensed bands B28 & B3 preserved untouched (B3 stays 10 MHz), new band B7 added
        self.assertIn("28", lte_bands)
        self.assertIn("7", lte_bands)
        self.assertAlmostEqual(lte_bands["3"]["c"][0]["bw"], 10.0, places=2)

        # Once Licenciamento has NR n78 (even with NSA mode / narrower BW) and LTE B7, SEI graduates and prunes!
        lic_approved = [
            {
                "id": 8486, "uf": "SP", "city": "Agudos", "addr": "Av Belgrado", "ent": "Vivo",
                "lat": -22.4719, "lon": -48.9655, "mask": bac.TECH_TO_BIT["NR"] | bac.TECH_TO_BIT["LTE"],
                "techs": [
                    {
                        "t": "NR",
                        "b": [{"b": "78", "c": [{"tx": 3525.0, "bw": 50.0, "lo": 3500.0, "hi": 3550.0, "rx": 3525.0, "nm": "NSA"}],
                               "p": 200.0, "r": "116672103257", "a": None, "d": "2025-01-15", "nm": "NSA"}],
                        "s": [{"az": 20, "bw": 65.0, "h": 40.0, "t": 2.0, "g": 24.0, "p": 200.0, "r": "116672103257", "a": None, "b": ["78"]}],
                    },
                    {
                        "t": "LTE",
                        "b": [
                            {"b": "3", "c": [{"tx": 1820.0, "bw": 10.0, "lo": 1815.0, "hi": 1825.0, "rx": 1725.0, "nm": None}],
                             "p": 40.0, "r": "058221803257", "a": None, "d": "2025-01-15", "nm": None},
                            {"b": "7", "c": [{"tx": 2655.0, "bw": 20.0, "lo": 2645.0, "hi": 2665.0, "rx": 2535.0, "nm": None}],
                             "p": 40.0, "r": "058221803257", "a": None, "d": "2025-01-15", "nm": None},
                        ],
                        "s": [{"az": 20, "bw": 65.0, "h": 40.0, "t": 2.0, "g": 18.0, "p": 40.0, "r": "058221803257", "a": None, "b": ["3", "7"]}],
                    },
                ],
            },
        ]
        pending2, graduated2, upgraded2 = sf.reconcile_sei_with_licenciamento(store, lic_approved, prune_matched=True)
        self.assertEqual(len(pending2), 0)
        self.assertEqual(upgraded2, 0)
        self.assertEqual(graduated2, 1)
        self.assertEqual(len(store.sites), 0)
        self.assertFalse(lic_approved[0].get("is_sei", False))

    def test_sei_existing_band_only_modification_does_not_flag_upgrade(self) -> None:
        store = sf.SeiSiteStore()
        store.apply_filing({
            "station_id": 9001, "entity": "Claro", "indicative_name": "SP_MOD_01", "infra_id": "",
            "uf": "SP", "city": "Sao Paulo", "address": "Av Paulista", "lat": -23.5614, "lon": -46.6558,
            "sei_protocol": "53500.180001/2026-11", "sei_date": "2026-12-25",
            "rows": [
                {"acao": "modificar", "uid": "m1", "tech": "NR", "band": "78", "tx": 3450.0, "rx": 3450.0, "bw": 100.0,
                 "nr_mode": "SA-NSA", "az": 120, "beamwidth": 65.0, "height": 35.0, "tilt": 2.0, "gain": 24.0,
                 "power": 200.0, "rru": "999999999999", "ant": None, "date": "2026-12-25"},
            ],
        })
        lic_sites = [
            {
                "id": 9001, "uf": "SP", "city": "Sao Paulo", "addr": "Av Paulista", "ent": "Claro",
                "lat": -23.5614, "lon": -46.6558, "mask": bac.TECH_TO_BIT["NR"],
                "techs": [{
                    "t": "NR",
                    "b": [{"b": "78", "c": [{"tx": 3450.0, "bw": 60.0, "lo": 3420.0, "hi": 3480.0, "rx": 3450.0, "nm": "NSA"}],
                           "p": 120.0, "r": "116672103257", "a": None, "d": "2024-01-01", "nm": "NSA"}],
                    "s": [{"az": 0, "bw": 65.0, "h": 35.0, "t": 2.0, "g": 24.0, "p": 120.0, "r": "116672103257", "a": None, "b": ["78"]}],
                }],
            },
        ]
        pending, graduated, upgraded = sf.reconcile_sei_with_licenciamento(store, lic_sites, prune_matched=True)
        self.assertEqual(len(pending), 0)
        self.assertEqual(upgraded, 0)
        self.assertEqual(graduated, 1)
        self.assertEqual(len(store.sites), 0)
        self.assertFalse(lic_sites[0].get("is_sei", False))

    def test_uf_drop_overrides(self) -> None:
        overrides = bac.parse_uf_drop_overrides("SP=1000, mg=400")
        self.assertEqual(overrides, {"SP": 1000, "MG": 400})

        prev = {"SP": 26572, "RJ": 10822, "MG": 14341}
        # SP drop of 383 passes with SP=1000; RJ drop of 150 passes with default 200
        curr_ok = {"SP": 26189, "RJ": 10672, "MG": 14000}
        self.assertEqual(bac.find_suspicious_uf_drops(curr_ok, prev, 200, overrides), [])

        # SP drop of 1000 triggers override; RJ drop of 200 triggers default
        curr_bad = {"SP": 25572, "RJ": 10622, "MG": 14341}
        drops = bac.find_suspicious_uf_drops(curr_bad, prev, 200, overrides)
        self.assertEqual(
            drops,
            [("RJ", 10822, 10622, 200, 200), ("SP", 26572, 25572, 1000, 1000)],
        )

    def test_entity_normalization_and_band_coercion_refinements(self) -> None:
        # Strict word-boundary matching: substrings inside unrelated names must NOT false-match
        self.assertEqual(bac.normalize_entity("TECSOIL ENGENHARIA LTDA"), "Tecsoil Engenharia Ltda")
        self.assertEqual(bac.normalize_entity("PREFEITURA DE MONTES CLAROS"), "Prefeitura De Montes Claros")
        self.assertEqual(bac.normalize_entity("OTIM SERVICOS LTDA"), "Otim Servicos Ltda")
        # Canonical carrier aliases from celltowermap
        self.assertEqual(bac.normalize_entity("AMAZONIA SERVICOS DIGITAIS E TELECOMUNICACOES S.A."), "Unifique")
        self.assertEqual(bac.normalize_entity("NEXTEL TELECOMUNICACOES LTDA"), "Claro")
        self.assertEqual(bac.normalize_entity("CLOUD2U INDUSTRIA E COMERCIO"), "Iez! Telecom")
        self.assertEqual(bac.normalize_entity("COPEL TELECOMUNICACOES S.A."), "Ligga")
        self.assertEqual(bac.normalize_entity("CTBC CELULAR S.A."), "Algar")
        self.assertEqual(bac.normalize_entity("OI MOVEL S.A."), "Oi")
        self.assertEqual(bac.normalize_entity("OI S.A."), "Oi")
        self.assertEqual(bac.normalize_entity("HIGHLINE DO BRASIL II"), "Highline")
        self.assertEqual(bac.normalize_entity("AMERICAN TOWER DO BRASIL"), "American Tower")

        # Tech-aware frequency_to_band with strict bounds (B2, B32, out-of-band -> "?")
        self.assertEqual(bac.frequency_to_band("LTE", 1950.0), "2")
        self.assertEqual(bac.frequency_to_band("LTE", 1450.0), "32")
        self.assertEqual(bac.frequency_to_band("LTE", 10000.0), "?")
        self.assertEqual(bac.frequency_to_band("GSM", 2140.0), "?")

        # Band 78 / 258 mislabeled as LTE in SEI Planilha must be coerced to NR
        rows = [
            HEADER,
            [
                "novo", "u1", "", "NR_MISLABELED", "",
                "SP", "Sao Paulo", "Av Paulista", "100",
                "-23.5614", "-46.6558", "LTE", "",
                "3550.0", "3550.0", "100MG7W", "0.0",
                "65.0", "30.0", "0.0", "24.0", "200.0",
                "116672103257", "0", "",
            ],
        ]
        deltas = sf.parse_planilha_bytes(_make_xlsx(rows), "AMAZONIA TELECOM", "53500.200001/2026-01", "2026-12-28")
        self.assertEqual(len(deltas), 1)
        self.assertEqual(deltas[0]["entity"], "Unifique")
        self.assertEqual(deltas[0]["rows"][0]["tech"], "NR")
        self.assertEqual(deltas[0]["rows"][0]["band"], "78")

    def test_sei_reconcile_deterministic_colocated_tie_breaking_and_entity_reload(self) -> None:
        # Cached SEI site with old un-normalized entity name ("AMAZONIA TELECOM") re-normalizes on load
        cached_site = {
            "sei_key": "k_coloc",
            "synthetic_id": sf.SEI_SYNTHETIC_ID_BASE + 123,
            "station_id": None,
            "entity": "AMAZONIA TELECOM",
            "indicative_name": "SC_JOIN_01",
            "infra_id": "",
            "uf": "SC",
            "city": "Joinville",
            "address": "Rua XV",
            "lat": -26.30,
            "lon": -48.84,
            "sei_protocol": "53500.200002/2026-01",
            "sei_date": "2026-12-28",
            "first_sei_date": "2026-12-28",
            "channels": {
                "c1": {"tech": "LTE", "band": "78", "tx": 3550.0, "rx": 3550.0, "bw": 100.0, "az": 0},
            },
        }
        lic_a = {
            "id": 1015000001, "uf": "SC", "city": "Joinville", "addr": "Rua XV", "ent": "Unifique",
            "lat": -26.30, "lon": -48.84, "mask": bac.TECH_TO_BIT["LTE"],
            "techs": [{"t": "LTE", "b": [{"b": "7", "c": [], "p": 40.0, "r": None, "a": None, "d": "2025-01-01", "nm": None}], "s": []}],
        }
        lic_b = {**lic_a, "id": 1015000002, "techs": [{"t": "LTE", "b": [{"b": "7", "c": [], "p": 40.0, "r": None, "a": None, "d": "2025-01-01", "nm": None}], "s": []}]}

        # Match order must be deterministic regardless of whether lic_a or lic_b appears first
        s1 = sf.SeiSiteStore([cached_site])
        l1_ab = [dict(lic_a, techs=[dict(lic_a["techs"][0])]), dict(lic_b, techs=[dict(lic_b["techs"][0])])]
        sf.reconcile_sei_with_licenciamento(s1, l1_ab, prune_matched=False)
        self.assertTrue(l1_ab[0].get("is_sei"))
        self.assertFalse(l1_ab[1].get("is_sei", False))
        # Mislabeled cached LTE:78 must also coerce to NR:78
        self.assertEqual(l1_ab[0]["sei_upgraded_bands"], ["NR:78"])

        s2 = sf.SeiSiteStore([cached_site])
        l2_ba = [dict(lic_b, techs=[dict(lic_b["techs"][0])]), dict(lic_a, techs=[dict(lic_a["techs"][0])])]
        sf.reconcile_sei_with_licenciamento(s2, l2_ba, prune_matched=False)
        self.assertFalse(l2_ba[0].get("is_sei", False))
        self.assertTrue(l2_ba[1].get("is_sei"))
        self.assertEqual(l2_ba[1]["id"], 1015000001)


if __name__ == "__main__":
    unittest.main()
