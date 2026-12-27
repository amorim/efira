#!/usr/bin/env python3
"""
Fetches pending cell site licensing/modification proceedings from Anatel SEI,
parses their attached Planilha spreadsheets (.xlsx / .csv), merges multi-filing
SEI history chronologically, and reconciles pending SEI sites against Anatel
Licenciamento using station IDs plus multi-tier smart matching.

Zero external dependencies (Python 3.10+ stdlib only).
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import gc
import hashlib
import html
import io
import json
import lzma
import math
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

# Ensure sibling import of build_anatel_cache works regardless of cwd
_SCRIPTS_DIR = str(Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

import build_anatel_cache as bac

SEI_BASE_URL = "https://sei.anatel.gov.br/sei/modulos/pesquisa/"
SEI_SEARCH_ENDPOINT = (
    SEI_BASE_URL
    + "md_pesq_controlador_ajax_externo.php"
    + "?acao_ajax_externo=protocolo_pesquisar&id_orgao_acesso_externo=0&isPaginacao=true&inicio={inicio}&rowsSolr={rows}"
)
SEI_SEARCH_BODY = (
    "txtProtocoloPesquisa=&q=&chkSinProcessos=P&txtParticipante=&hdnIdParticipante="
    "&txtUnidade=&hdnIdUnidade=&selTipoProcedimentoPesquisa=100000776&selSeriePesquisa="
    "&txtDataInicio=&txtDataFim=&txtNumeroDocumentoPesquisa=&txtAssinante=&hdnIdAssinante="
    "&txtDescricaoPesquisa=&txtAssunto=&hdnIdAssunto=&txtSiglaUsuario1=&txtSiglaUsuario2="
    "&txtSiglaUsuario3=&txtSiglaUsuario4=&hdnSiglasUsuarios=&hdnCId="
    "&partialfields=id_uni_ger%3A110001113+AND+id_tipo_proc%3A100000776+AND+sta_prot%3AP"
    "&requiredfields=&as_q=&hdnFlagPesquisa=1"
).encode("utf-8")

SEI_USER_AGENT = "Mozilla/5.0 (compatible; Efira-Anatel-Cache-Builder/1.0; +https://github.com/amorim/efira)"
SEI_PAGE_SIZE = 50
SEI_CACHE_VERSION = 1

# Synthetic station ID range for SEI sites that do not yet have an Anatel NumEstacao.
# Real Anatel station IDs are ~10^4 .. ~1.1*10^9; 9*10^9 is safely disjoint and fits
# cleanly in signed 64-bit Long, IEEE-754 double (exact up to 2^53), and uvarint.
SEI_SYNTHETIC_ID_BASE = 9_000_000_000
SEI_SYNTHETIC_ID_SPAN = 999_000_000

SEI_KIND_NEW = 1
SEI_KIND_UPGRADE = 2

# Smart-matching distance thresholds (meters)
MATCH_SEI_PROXIMITY_M = 50.0
MATCH_SEI_EXACT_CO_LOCATED_M = 15.0
MATCH_SEI_INDICATIVE_M = 500.0
MATCH_SEI_INFRA_M = 500.0
MATCH_LIC_PROXIMITY_M = 50.0
MATCH_LIC_ADDRESS_M = 150.0

GRID_DEG = 0.001  # ~111 m latitude, ~80-111 m longitude across Brazil
MAX_SEI_AGE_DAYS = 540
OVERLAP_DAYS = 2

_PROT_RE = re.compile(
    r'data-prot="([^"]+)".*?href="(md_pesq_processo_exibir\.php[^"]+)".*?<b>Data:</b>\s*(\d{2}/\d{2}/\d{4})',
    re.S,
)
_INTERESSADO_RE = re.compile(r"<b>Interessados?:</b>\s*</td>\s*<td[^>]*>(.*?)</td>", re.S | re.I)
_TR_RE = re.compile(r"<tr\b[^>]*>(.*?)</tr>", re.S | re.I)
_PLANILHA_INPUT_RE = re.compile(r'title="[^"]*Planilha[^"]*"[^>]*value="(\d+)"', re.S | re.I)
_DOC_OPEN_RE = re.compile(r"window\.open\('(md_pesq_documento_consulta_externa\.php[^']+)'", re.S | re.I)
_INVALID_XML_RE = re.compile(rb"[\x00-\x08\x0b\x0c\x0e-\x1f]")
_CELL_TECH_BYTES_RE = re.compile(rb"(?i)>\s*(NR|LTE|WCDMA|WDCMA|GSM|5G|4G|3G|2G|UMTS|CDMA)\s*<")
_COL_LETTERS_RE = re.compile(r"([A-Z]+)")
_NON_ALNUM_RE = re.compile(r"[^A-Z0-9]+")

MAX_DOWNLOAD_BYTES = 40 * 1024 * 1024  # 40 MB safety cap per HTTP response
SEI_BATCH_SIZE = 50  # Process & merge chronologically in small batches to keep RAM flat

_GENERIC_INDICATIVES = {
    "", "NA", "N/A", "NONE", "NULL", "TESTE", "TEST", "ERB", "ESTACAO",
    "BASE", "SITE", "NOVO", "S/N", "SN", "0", "1", "INDEFINIDO",
}
_ADDRESS_STOPWORDS = {
    "RUA", "R", "AV", "AVENIDA", "ROD", "RODOVIA", "ESTRADA", "EST", "TRAVESSA",
    "TV", "ALAMEDA", "AL", "PRACA", "PC", "SN", "S/N", "SDO", "INDEFINIDO",
    "SEM", "NUMERO", "KM", "LOTE", "QD", "QUADRA", "BLOCO", "DE", "DA", "DO",
    "DAS", "DOS", "NA", "N/A",
}

_XLSX_NS = {"m": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
_XLSX_T_TAG = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}t"


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_000.0
    p1 = math.radians(lat1)
    p2 = math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp * 0.5) ** 2 + math.cos(p1) * math.cos(p2) * (math.sin(dl * 0.5) ** 2)
    return 2.0 * r * math.asin(min(1.0, math.sqrt(a)))


def parse_br_date_to_iso(ddmmyyyy: str) -> Optional[str]:
    s = ddmmyyyy.strip()
    if len(s) == 10 and s[2] == "/" and s[5] == "/":
        return f"{s[6:10]}-{s[3:5]}-{s[0:2]}"
    if len(s) == 10 and s[4] == "-" and s[7] == "-":
        return s
    return None


def norm_indicative(raw: str) -> str:
    cleaned = bac.strip_accents(raw.strip()).upper()
    compact = _NON_ALNUM_RE.sub("", cleaned)
    if len(compact) < 3 or cleaned in _GENERIC_INDICATIVES or compact in _GENERIC_INDICATIVES:
        return ""
    return compact


def norm_infra_id(raw: str) -> str:
    cleaned = bac.strip_accents(raw.strip()).upper()
    compact = _NON_ALNUM_RE.sub("", cleaned)
    if len(compact) < 4 or compact in _GENERIC_INDICATIVES:
        return ""
    return compact


def norm_address(raw: str) -> str:
    cleaned = bac.strip_accents(raw.strip()).upper()
    tokens = [t for t in _NON_ALNUM_RE.split(cleaned) if t and t not in _ADDRESS_STOPWORDS]
    joined = " ".join(tokens)
    return joined if len(joined) >= 8 else ""


def clean_indicative_display(raw: str) -> str:
    s = " ".join(raw.strip().split())
    if bac.strip_accents(s).upper() in _GENERIC_INDICATIVES:
        return ""
    return s


def make_synthetic_station_id(key: str, used_ids: Optional[Set[int]] = None) -> int:
    digest = hashlib.sha256(key.encode("utf-8")).digest()
    offset = int.from_bytes(digest[:4], "big") % SEI_SYNTHETIC_ID_SPAN
    cand = SEI_SYNTHETIC_ID_BASE + offset
    if used_ids is not None:
        while cand in used_ids:
            cand += 1
            if cand >= SEI_SYNTHETIC_ID_BASE + SEI_SYNTHETIC_ID_SPAN:
                cand = SEI_SYNTHETIC_ID_BASE
    return cand


def _http_request(
    url: str,
    data: Optional[bytes] = None,
    headers: Optional[Dict[str, str]] = None,
    timeout: int = 30,
    retries: int = 4,
    max_bytes: int = MAX_DOWNLOAD_BYTES,
    total_deadline_sec: int = 90,
) -> Tuple[bytes, Dict[str, str]]:
    hdrs = {"User-Agent": SEI_USER_AGENT}
    if headers:
        hdrs.update(headers)
    last_err: Optional[Exception] = None
    for attempt in range(1, retries + 1):
        try:
            deadline = time.monotonic() + max(timeout, total_deadline_sec)
            req = urllib.request.Request(url, data=data, headers=hdrs)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                resp_hdrs = {k.lower(): v for k, v in resp.headers.items()}
                cl = resp_hdrs.get("content-length")
                if cl and cl.isdigit() and int(cl) > max_bytes:
                    raise RuntimeError(f"Response too large ({int(cl)} bytes > {max_bytes})")
                chunks = bytearray()
                while True:
                    if time.monotonic() > deadline:
                        raise TimeoutError(f"Download exceeded {total_deadline_sec}s wall-clock deadline")
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    chunks.extend(chunk)
                    if len(chunks) > max_bytes:
                        raise RuntimeError(f"Response exceeded {max_bytes} bytes")
                return bytes(chunks), resp_hdrs
        except Exception as e:
            last_err = e
            if attempt < retries:
                time.sleep(min(15.0, 1.5 * (2 ** (attempt - 1))))
    raise RuntimeError(f"HTTP failed after {retries} retries for {url}: {last_err}")


def fetch_search_page(inicio: int, rows: int = SEI_PAGE_SIZE, retries: int = 4) -> Tuple[int, List[Tuple[str, str, str]]]:
    """Fetches one page of SEI search results. Returns (total_items, [(protocol, href, date_iso), ...])."""
    url = SEI_SEARCH_ENDPOINT.format(inicio=inicio, rows=rows)
    raw, _ = _http_request(
        url,
        data=SEI_SEARCH_BODY,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        timeout=40,
        retries=retries,
    )
    payload = json.loads(raw.decode("utf-8", errors="replace"))
    total = int(payload.get("itens", 0))
    page_html = payload.get("html", "")
    entries: List[Tuple[str, str, str]] = []
    for prot, href, dt_br in _PROT_RE.findall(page_html):
        dt_iso = parse_br_date_to_iso(dt_br) or ""
        entries.append((prot.strip(), html.unescape(href), dt_iso))
    return total, entries


def parse_proceeding_html(page_html: str) -> Tuple[str, List[Tuple[str, str]]]:
    """Extracts (normalized_entity, [(doc_id, doc_href), ...]) from a SEI proceeding page."""
    entity = "Unknown"
    m = _INTERESSADO_RE.search(page_html)
    if m:
        raw_block = m.group(1)
        # Split on <br> tags to handle multiple interested parties
        parts = re.split(r"<br\s*/?>", raw_block, flags=re.I)
        candidates = [html.unescape(re.sub(r"<[^>]+>", " ", p)).strip() for p in parts]
        candidates = [" ".join(c.split()) for c in candidates if c.strip()]
        if candidates:
            # Prefer a recognized carrier if multiple interessados exist
            chosen = candidates[0]
            known_carriers = {"Vivo", "Claro", "TIM", "Algar", "Brisanet", "Unifique", "Sercomtel", "Iez! Telecom", "Ligga", "Winity", "Oi"}
            for cand in candidates:
                if bac.normalize_entity(cand) in known_carriers:
                    chosen = cand
                    break
            entity = bac.normalize_entity(chosen)

    # Extract Planilha documents strictly within each <tr> row (so restricted Planilhas
    # without a public link never accidentally match a subsequent Relatório PDF).
    planilhas: List[Tuple[str, str]] = []
    seen_ids: Set[str] = set()
    for row_html in _TR_RE.findall(page_html):
        im = _PLANILHA_INPUT_RE.search(row_html)
        if not im:
            continue
        dm = _DOC_OPEN_RE.search(row_html)
        if not dm:
            continue
        doc_id = im.group(1)
        if doc_id not in seen_ids:
            seen_ids.add(doc_id)
            planilhas.append((doc_id, html.unescape(dm.group(1))))
    planilhas.sort(key=lambda x: int(x[0]) if x[0].isdigit() else 0)
    return entity, planilhas


def _col_ref_to_idx(ref: str) -> Optional[int]:
    m = _COL_LETTERS_RE.match(ref)
    if not m:
        return None
    idx = 0
    for ch in m.group(1):
        idx = idx * 26 + (ord(ch) - ord("A") + 1)
    return idx - 1


_XLSX_SI_TAG = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}si"
_XLSX_ROW_TAG = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}row"
_XLSX_C_TAG = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}c"
_XLSX_V_TAG = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}v"


def _read_zip_xml_until(zf: zipfile.ZipFile, member: str, end_tag: bytes, max_uncompressed: int = 80 * 1024 * 1024) -> bytes:
    """
    Streams a ZIP XML member in 64 KB chunks and stops immediately once `end_tag`
    (e.g. `</worksheet>`) is reached. Prevents Anatel SEI's un-truncated temp-file
    trailing garbage (sometimes 100s of MB uncompressed) from ever being inflated into RAM.
    """
    out = bytearray()
    tail_len = len(end_tag)
    with zf.open(member) as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            search_start = max(0, len(out) - tail_len)
            out.extend(chunk)
            idx = out.find(end_tag, search_start)
            if idx >= 0:
                del out[idx + tail_len :]
                break
            if len(out) > max_uncompressed:
                raise RuntimeError(f"Uncompressed XML {member} exceeded {max_uncompressed} bytes")
    return bytes(out)


def parse_xlsx_rows(raw_bytes: bytes) -> Optional[List[List[str]]]:
    """
    Streaming stdlib-only XLSX reader for SEI objectlist spreadsheets.
    - Stops inflating `sheet1.xml` the instant `</worksheet>` is seen (avoids giant
      trailing garbage buffers from Anatel SEI exports).
    - Prefilters bytes for cellular technologies before XML parsing.
    - Uses `ET.iterparse` with `elem.clear()` so large sheets use minimal XML memory.
    Returns None if the spreadsheet contains no cellular technology rows.
    """
    try:
        zf = zipfile.ZipFile(io.BytesIO(raw_bytes))
    except zipfile.BadZipFile:
        return None

    with zf:
        names = set(zf.namelist())
        sheet_names = sorted(n for n in names if n.startswith("xl/worksheets/sheet") and n.endswith(".xml"))
        if not sheet_names:
            return None

        sst_raw = _read_zip_xml_until(zf, "xl/sharedStrings.xml", b"</sst>") if "xl/sharedStrings.xml" in names else b""
        sheet_raw = _read_zip_xml_until(zf, sheet_names[0], b"</worksheet>")

        # Fast prefilter: skip non-cellular spreadsheets (microwave FX, PMR/DMR, etc.)
        if not (_CELL_TECH_BYTES_RE.search(sheet_raw) or (sst_raw and _CELL_TECH_BYTES_RE.search(sst_raw))):
            return None

        sst: List[str] = []
        if sst_raw:
            sst_clean = _INVALID_XML_RE.sub(b"", sst_raw) if _INVALID_XML_RE.search(sst_raw) else sst_raw
            del sst_raw
            for _ev, elem in ET.iterparse(io.BytesIO(sst_clean), events=("end",)):
                if elem.tag == _XLSX_SI_TAG:
                    sst.append("".join(t.text or "" for t in elem.iter(_XLSX_T_TAG)))
                    elem.clear()
            del sst_clean
        else:
            del sst_raw

        sheet_clean = _INVALID_XML_RE.sub(b"", sheet_raw) if _INVALID_XML_RE.search(sheet_raw) else sheet_raw
        del sheet_raw
        rows: List[List[str]] = []
        for _ev, row_el in ET.iterparse(io.BytesIO(sheet_clean), events=("end",)):
            if row_el.tag != _XLSX_ROW_TAG:
                continue
            rvals: Dict[int, str] = {}
            seq_idx = 0
            for c_el in row_el:
                if c_el.tag != _XLSX_C_TAG:
                    continue
                ref = c_el.attrib.get("r", "")
                cidx = _col_ref_to_idx(ref) if ref else seq_idx
                if cidx is None:
                    cidx = seq_idx
                seq_idx = cidx + 1
                ctype = c_el.attrib.get("t", "")
                if ctype == "s":
                    v_el = c_el.find(_XLSX_V_TAG)
                    if v_el is not None and v_el.text and v_el.text.isdigit():
                        s_idx = int(v_el.text)
                        val = sst[s_idx] if 0 <= s_idx < len(sst) else ""
                    else:
                        val = ""
                elif ctype == "inlineStr":
                    val = "".join(t.text or "" for t in c_el.iter(_XLSX_T_TAG))
                else:
                    v_el = c_el.find(_XLSX_V_TAG)
                    val = v_el.text if (v_el is not None and v_el.text is not None) else ""
                rvals[cidx] = val
            if rvals:
                max_c = max(rvals.keys())
                rows.append([rvals.get(i, "") for i in range(max_c + 1)])
            row_el.clear()
        return rows


def parse_csv_rows(raw_bytes: bytes) -> Optional[List[List[str]]]:
    """Fallback parser if a SEI Planilha is ever uploaded as plain CSV/TSV."""
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError:
        text = raw_bytes.decode("iso-8859-1", errors="replace")
    if not bac.TECH_PREFILTER.search(text):
        return None
    lines = [ln for ln in text.splitlines() if ln.strip()]
    if len(lines) < 2:
        return None
    hdr = lines[0].replace("\ufeff", "")
    sep = ";" if hdr.count(";") > 5 else ("|" if hdr.count("|") > 5 else ",")
    return [bac.split_csv(ln.replace("\x00", ""), sep) for ln in lines]


def parse_planilha_bytes(
    raw_bytes: bytes,
    entity: str,
    protocol: str,
    proc_date_iso: str,
) -> List[dict]:
    """
    Parses a SEI Planilha (.xlsx or .csv) into a list of per-site filing deltas:
    each item represents one cell site mentioned in this spreadsheet, with its
    metadata and list of channel actions (`novo`, `modificar`, `excluir`).
    """
    if raw_bytes[:2] == b"PK":
        rows = parse_xlsx_rows(raw_bytes)
    else:
        rows = parse_csv_rows(raw_bytes)
    if not rows or len(rows) < 2:
        return []

    hdr = [c.replace("\ufeff", "").strip().lower() for c in rows[0]]
    hmap = {name: i for i, name in enumerate(hdr)}

    def col(*names: str) -> int:
        for n in names:
            idx = hmap.get(n.lower(), -1)
            if idx >= 0:
                return idx
        return -1

    i_acao = col("Acao")
    i_uid = col("uid")
    i_sid = col("NumEstacao")
    i_nom = col("NomeIndicativo")
    i_infra = col("IdInfraFisica")
    i_ent = col("NomeEntidade")
    i_uf = col("SiglaUf")
    i_city = col("NomeMunicipio", "Municipio.NomeMunicipio")
    i_addr = col("EnderecoEstacao")
    i_num = col("EndNumero")
    i_lat = col("Latitude")
    i_lon = col("Longitude")
    i_tech = col("Tecnologia")
    i_tt = col("tipoTecnologia")
    i_tx = col("FreqTxMHz")
    i_rx = col("FreqRxMHz")
    i_em = col("DesignacaoEmissao")
    i_az = col("Azimute")
    i_bw_deg = col("AnguloMeiaPotenciaAntena")
    i_h = col("AlturaAntena")
    i_tilt = col("AnguloElevacao")
    i_gain = col("GanhoAntena")
    i_pwr = col("PotenciaTransmissorWatts")
    i_rru = col("CodEquipamentoTransmissor")
    i_ant = col("CodEquipamentoAntena")
    i_lic = col("DataLicenciamento")

    if i_tech < 0 or i_lat < 0 or i_lon < 0:
        return []

    grouped: Dict[Tuple, dict] = {}
    for row in rows[1:]:
        def get(idx: int) -> str:
            return row[idx].strip() if 0 <= idx < len(row) else ""

        tech = bac.normalize_tech(get(i_tech))
        if tech is None:
            continue

        uf = get(i_uf).upper()
        lat = bac.parse_coordinate(get(i_lat), True, uf)
        lon = bac.parse_coordinate(get(i_lon), False, uf)
        if lat is None or lon is None:
            continue
        if lat < -35.0 or lat > 6.5 or lon < -75.0 or lon > -31.0:
            continue

        row_ent = get(i_ent)
        eff_entity = bac.normalize_entity(row_ent) if row_ent else entity
        if eff_entity == "Unknown" and entity != "Unknown":
            eff_entity = entity

        raw_sid = get(i_sid)
        station_id: Optional[int] = None
        if raw_sid:
            # Handle Excel numeric strings like "687533201.0"
            if raw_sid.endswith(".0"):
                raw_sid = raw_sid[:-2]
            if raw_sid.isdigit():
                val = int(raw_sid)
                if val > 0:
                    station_id = val

        indicative = clean_indicative_display(get(i_nom))
        infra_id = get(i_infra).strip()
        city = get(i_city)
        addr = get(i_addr)
        end_num = get(i_num)
        if addr and end_num and end_num.upper() not in ("S/N", "SN", "0", "N/A") and end_num not in addr:
            addr = f"{addr}, {end_num}"

        acao_raw = bac.strip_accents(get(i_acao)).lower()
        if "excl" in acao_raw:
            acao = "excluir"
        elif "modif" in acao_raw:
            acao = "modificar"
        else:
            acao = "novo"

        freq_tx = bac.parse_double(get(i_tx))
        freq_rx = bac.parse_double(get(i_rx))
        bw_mhz = bac.parse_emission_bw_mhz(get(i_em))
        band = bac.frequency_to_band(tech, freq_tx if freq_tx is not None else freq_rx)

        az_raw = bac.parse_double(get(i_az))
        az = (int(az_raw) % 360) if (az_raw is not None and 0.0 <= az_raw <= 360.0) else None

        raw_tt = get(i_tt).upper()
        nr_mode = raw_tt if (tech == "NR" and raw_tt in ("SA", "NSA", "SA-NSA")) else None

        bw_deg = bac.parse_double(get(i_bw_deg))
        if bw_deg is not None and not (5.0 <= bw_deg <= 360.0):
            bw_deg = None
        height = bac.parse_double(get(i_h))
        if height is not None and not (0.0 < height < 500.0):
            height = None
        tilt = bac.parse_double(get(i_tilt))
        if tilt is not None and not (-45.0 <= tilt <= 90.0):
            tilt = None
        gain = bac.parse_double(get(i_gain))
        if gain is not None and not (0.0 <= gain <= 60.0):
            gain = None
        power = bac.parse_double(get(i_pwr))
        if power is not None and not (0.0 < power < 50000.0):
            power = None

        lic_raw = get(i_lic)[:10]
        row_date = lic_raw if (len(lic_raw) == 10 and lic_raw[4] == "-") else (proc_date_iso or None)

        # Group rows of the same site within this spreadsheet
        nom_norm = norm_indicative(indicative)
        if station_id is not None:
            gkey: Tuple = ("id", station_id)
        elif nom_norm:
            gkey = ("nom", eff_entity, nom_norm, round(lat, 3), round(lon, 3))
        else:
            gkey = ("geo", eff_entity, round(lat, 4), round(lon, 4))

        entry = grouped.get(gkey)
        if entry is None:
            entry = {
                "station_id": station_id,
                "entity": eff_entity,
                "indicative_name": indicative,
                "infra_id": infra_id,
                "uf": uf,
                "city": city,
                "address": addr,
                "lat": lat,
                "lon": lon,
                "sei_protocol": protocol,
                "sei_date": proc_date_iso,
                "rows": [],
            }
            grouped[gkey] = entry
        else:
            if not entry["indicative_name"] and indicative:
                entry["indicative_name"] = indicative
            if not entry["infra_id"] and infra_id:
                entry["infra_id"] = infra_id
            if not entry["uf"] and uf:
                entry["uf"] = uf
            if not entry["city"] and city:
                entry["city"] = city
            if not entry["address"] and addr:
                entry["address"] = addr

        entry["rows"].append({
            "acao": acao,
            "uid": get(i_uid),
            "tech": tech,
            "band": band,
            "tx": freq_tx,
            "rx": freq_rx,
            "bw": bw_mhz,
            "nr_mode": nr_mode,
            "az": az,
            "beamwidth": bw_deg,
            "height": height,
            "tilt": tilt,
            "gain": gain,
            "power": power,
            "rru": bac.normalize_equipment_code(get(i_rru)),
            "ant": bac.normalize_equipment_code(get(i_ant)),
            "date": row_date,
        })

    return list(grouped.values())


def _compact_channel(r: dict) -> dict:
    """Strips None/empty optional fields and `acao` to keep SeiSiteStore RAM & JSON small."""
    return {k: v for k, v in r.items() if k != "acao" and v is not None and v != ""}


def _channel_key(ch: dict) -> str:
    tx = ch.get("tx")
    rx = ch.get("rx")
    eff_tx = tx if tx is not None else rx
    tx_khz = int(round(eff_tx * 1000.0)) if eff_tx is not None else 0
    bw = ch.get("bw")
    bw_khz = int(round(bw * 1000.0)) if bw is not None else 0
    az = ch.get("az")
    az_i = az if az is not None else -1
    return f"{ch['tech']}|{ch['band']}|{tx_khz}|{bw_khz}|{az_i}"


class SeiSiteStore:
    """
    In-memory + serializable store of pending SEI cell sites with multi-tier
    smart-matching indices for chronological SEI-to-SEI merging.
    """

    def __init__(self, sites: Optional[List[dict]] = None):
        self.sites: Dict[str, dict] = {}
        self.by_station_id: Dict[int, str] = {}
        self.by_indicative: Dict[Tuple[str, str], Set[str]] = {}
        self.by_infra: Dict[Tuple[str, str], Set[str]] = {}
        self.spatial_grid: Dict[Tuple[str, int, int], Set[str]] = {}
        self.used_synthetic_ids: Set[int] = set()
        if sites:
            for s in sites:
                self._index_site(s)

    def _grid_cell(self, lat: float, lon: float) -> Tuple[int, int]:
        return (int(math.floor(lat / GRID_DEG)), int(math.floor(lon / GRID_DEG)))

    def _index_site(self, site: dict) -> None:
        key = site["sei_key"]
        self.sites[key] = site
        syn = site.get("synthetic_id")
        if isinstance(syn, int) and syn >= SEI_SYNTHETIC_ID_BASE:
            self.used_synthetic_ids.add(syn)
        sid = site.get("station_id")
        if sid is not None:
            self.by_station_id[int(sid)] = key
        ent = site["entity"]
        nom = norm_indicative(site.get("indicative_name", ""))
        if nom:
            self.by_indicative.setdefault((ent, nom), set()).add(key)
        inf = norm_infra_id(site.get("infra_id", ""))
        if inf:
            self.by_infra.setdefault((ent, inf), set()).add(key)
        gx, gy = self._grid_cell(site["lat"], site["lon"])
        self.spatial_grid.setdefault((ent, gx, gy), set()).add(key)

    def _unindex_site(self, site: dict) -> None:
        key = site["sei_key"]
        self.sites.pop(key, None)
        sid = site.get("station_id")
        if sid is not None and self.by_station_id.get(int(sid)) == key:
            self.by_station_id.pop(int(sid), None)
        ent = site["entity"]
        nom = norm_indicative(site.get("indicative_name", ""))
        if nom:
            bucket = self.by_indicative.get((ent, nom))
            if bucket:
                bucket.discard(key)
        inf = norm_infra_id(site.get("infra_id", ""))
        if inf:
            bucket = self.by_infra.get((ent, inf))
            if bucket:
                bucket.discard(key)
        gx, gy = self._grid_cell(site["lat"], site["lon"])
        g_bucket = self.spatial_grid.get((ent, gx, gy))
        if g_bucket:
            g_bucket.discard(key)

    def find_match(self, incoming: dict) -> Optional[dict]:
        """
        Multi-tier smart match against existing SEI sites:
        1. Exact Anatel station_id (`NumEstacao`)
        2. Same entity + normalized `NomeIndicativo` within 500 m
        3. Same entity + normalized `IdInfraFisica` within 500 m
        4. Same entity + spatial proximity <= 50 m (guarding distinct named sites > 15 m apart)
        """
        sid = incoming.get("station_id")
        if sid is not None:
            k = self.by_station_id.get(int(sid))
            if k and k in self.sites:
                return self.sites[k]

        ent = incoming["entity"]
        lat = incoming["lat"]
        lon = incoming["lon"]

        # Tier 2: Same entity + normalized NomeIndicativo within 500 m
        nom = norm_indicative(incoming.get("indicative_name", ""))
        if nom:
            best_k = None
            best_d = MATCH_SEI_INDICATIVE_M + 1.0
            for k in self.by_indicative.get((ent, nom), ()):
                cand = self.sites.get(k)
                if cand is None:
                    continue
                d = haversine_m(lat, lon, cand["lat"], cand["lon"])
                if d <= MATCH_SEI_INDICATIVE_M and d < best_d:
                    best_d = d
                    best_k = k
            if best_k is not None:
                return self.sites[best_k]

        # Tier 3: Same entity + normalized IdInfraFisica within 500 m
        inf = norm_infra_id(incoming.get("infra_id", ""))
        if inf:
            best_k = None
            best_d = MATCH_SEI_INFRA_M + 1.0
            for k in self.by_infra.get((ent, inf), ()):
                cand = self.sites.get(k)
                if cand is None:
                    continue
                d = haversine_m(lat, lon, cand["lat"], cand["lon"])
                if d <= MATCH_SEI_INFRA_M and d < best_d:
                    best_d = d
                    best_k = k
            if best_k is not None:
                return self.sites[best_k]

        # Tier 4: Same entity + spatial proximity <= 50 m
        gx, gy = self._grid_cell(lat, lon)
        best_cand = None
        best_d = MATCH_SEI_PROXIMITY_M + 1.0
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for k in self.spatial_grid.get((ent, gx + dx, gy + dy), ()):
                    cand = self.sites.get(k)
                    if cand is None:
                        continue
                    # Don't merge two sites with different known Anatel station IDs
                    if sid is not None and cand.get("station_id") is not None and int(sid) != int(cand["station_id"]):
                        continue
                    d = haversine_m(lat, lon, cand["lat"], cand["lon"])
                    if d > MATCH_SEI_PROXIMITY_M:
                        continue
                    # Guardrail: distinct non-empty NomeIndicativos > 15 m apart stay separate
                    cand_nom = norm_indicative(cand.get("indicative_name", ""))
                    if nom and cand_nom and nom != cand_nom and d > MATCH_SEI_EXACT_CO_LOCATED_M:
                        continue
                    if d < best_d:
                        best_d = d
                        best_cand = cand
        return best_cand

    def apply_filing(self, incoming: dict) -> None:
        """Applies one site delta (chronologically oldest -> newest) to the SEI store."""
        rows = incoming.get("rows", [])
        if not rows:
            return
        active_rows = [r for r in rows if r["acao"] != "excluir"]
        exclude_rows = [r for r in rows if r["acao"] == "excluir"]

        existing = self.find_match(incoming)
        if existing is None:
            # Never create a brand-new SEI site from an excluir-only filing
            if not active_rows:
                return
            ent = incoming["entity"]
            uf = incoming.get("uf", "")
            nom = norm_indicative(incoming.get("indicative_name", ""))
            raw_key = f"{ent}|{uf}|{nom or incoming.get('station_id') or ''}|{round(incoming['lat'], 4):.4f}|{round(incoming['lon'], 4):.4f}"
            sei_key = hashlib.sha1(raw_key.encode("utf-8")).hexdigest()[:16]
            while sei_key in self.sites:
                raw_key += "+"
                sei_key = hashlib.sha1(raw_key.encode("utf-8")).hexdigest()[:16]
            syn_id = make_synthetic_station_id(sei_key, self.used_synthetic_ids)
            channels: Dict[str, dict] = {}
            for r in active_rows:
                ch = _compact_channel(r)
                channels[_channel_key(ch)] = ch
            site = {
                "sei_key": sei_key,
                "synthetic_id": syn_id,
                "station_id": incoming.get("station_id"),
                "entity": ent,
                "indicative_name": incoming.get("indicative_name", ""),
                "infra_id": incoming.get("infra_id", ""),
                "uf": uf,
                "city": incoming.get("city", ""),
                "address": incoming.get("address", ""),
                "lat": incoming["lat"],
                "lon": incoming["lon"],
                "sei_protocol": incoming.get("sei_protocol", ""),
                "sei_date": incoming.get("sei_date", ""),
                "first_sei_date": incoming.get("sei_date", ""),
                "channels": channels,
            }
            self._index_site(site)
            return

        # Re-index after updating potentially indexed fields
        self._unindex_site(existing)
        channels = existing["channels"]

        # Remove excluded channels first
        for r in exclude_rows:
            ck = _channel_key(r)
            if ck in channels:
                channels.pop(ck, None)
            elif r.get("uid"):
                uid = r["uid"]
                for k in [k for k, v in channels.items() if v.get("uid") == uid]:
                    channels.pop(k, None)

        # Upsert new / modified channels
        for r in active_rows:
            ch = _compact_channel(r)
            channels[_channel_key(ch)] = ch

        # If all channels were removed by excluir, drop the SEI site entirely
        if not channels:
            return

        # Update site-level metadata with newer non-empty values
        if incoming.get("station_id") is not None:
            existing["station_id"] = incoming["station_id"]
        if incoming.get("indicative_name"):
            existing["indicative_name"] = incoming["indicative_name"]
        if incoming.get("infra_id"):
            existing["infra_id"] = incoming["infra_id"]
        if incoming.get("uf"):
            existing["uf"] = incoming["uf"]
        if incoming.get("city"):
            existing["city"] = incoming["city"]
        if incoming.get("address"):
            existing["address"] = incoming["address"]
        existing["lat"] = incoming["lat"]
        existing["lon"] = incoming["lon"]
        if incoming.get("sei_protocol"):
            existing["sei_protocol"] = incoming["sei_protocol"]
        if incoming.get("sei_date"):
            if not existing.get("first_sei_date") or incoming["sei_date"] < existing["first_sei_date"]:
                existing["first_sei_date"] = incoming["sei_date"]
            if not existing.get("sei_date") or incoming["sei_date"] >= existing["sei_date"]:
                existing["sei_date"] = incoming["sei_date"]

        self._index_site(existing)

    def prune_old(self, max_age_days: int = MAX_SEI_AGE_DAYS, ref_date: Optional[datetime.date] = None) -> int:
        if max_age_days <= 0:
            return 0
        today = ref_date or datetime.date.today()
        cutoff = (today - datetime.timedelta(days=max_age_days)).isoformat()
        removed = 0
        for s in list(self.sites.values()):
            d = s.get("sei_date", "")
            if d and d < cutoff:
                self._unindex_site(s)
                removed += 1
        return removed


def build_licenciamento_index(lic_sites: Sequence[dict]) -> Tuple[Dict[int, dict], Dict[Tuple[str, int, int], List[dict]]]:
    by_id: Dict[int, dict] = {}
    grid: Dict[Tuple[str, int, int], List[dict]] = {}
    for s in lic_sites:
        by_id[int(s["id"])] = s
        gx = int(math.floor(s["lat"] / GRID_DEG))
        gy = int(math.floor(s["lon"] / GRID_DEG))
        grid.setdefault((s["ent"], gx, gy), []).append(s)
    return by_id, grid


def matches_licenciamento(
    sei_site: dict,
    lic_by_id: Dict[int, dict],
    lic_grid: Dict[Tuple[str, int, int], List[dict]],
) -> Optional[int]:
    """
    Checks whether a pending SEI site is already present in Anatel Licenciamento:
    1. Exact `station_id` (`NumEstacao`) match
    2. Smart match: same normalized `entity` + Haversine distance <= 50 m
    3. Smart match: same normalized `entity` + Haversine distance <= 150 m + same normalized street address
    Returns the matched Licenciamento `station_id`, or None if still pending/unlicensed.
    """
    sid = sei_site.get("station_id")
    if sid is not None and int(sid) in lic_by_id:
        return int(sid)

    ent = sei_site["entity"]
    lat = sei_site["lat"]
    lon = sei_site["lon"]
    sei_addr = norm_address(sei_site.get("address", ""))

    gx = int(math.floor(lat / GRID_DEG))
    gy = int(math.floor(lon / GRID_DEG))

    best_id: Optional[int] = None
    best_dist = MATCH_LIC_PROXIMITY_M + 1.0
    addr_best_id: Optional[int] = None
    addr_best_dist = MATCH_LIC_ADDRESS_M + 1.0

    radius_cells = 2 if sei_addr else 1
    for dx in range(-radius_cells, radius_cells + 1):
        for dy in range(-radius_cells, radius_cells + 1):
            for lic in lic_grid.get((ent, gx + dx, gy + dy), ()):
                d = haversine_m(lat, lon, lic["lat"], lic["lon"])
                if d <= MATCH_LIC_PROXIMITY_M and d < best_dist:
                    best_dist = d
                    best_id = int(lic["id"])
                elif sei_addr and d <= MATCH_LIC_ADDRESS_M and d < addr_best_dist:
                    lic_addr = norm_address(lic.get("addr", ""))
                    if lic_addr and lic_addr == sei_addr:
                        addr_best_dist = d
                        addr_best_id = int(lic["id"])

    return best_id if best_id is not None else addr_best_id


def sei_site_to_anatel_dict(sei_site: dict, used_ids: Set[int]) -> Optional[dict]:
    """Converts a merged SEI site into the exact site dict shape expected by `encode_binary`."""
    sid = sei_site.get("station_id")
    if sid is not None and int(sid) not in used_ids:
        final_id = int(sid)
    else:
        syn = sei_site.get("synthetic_id")
        if isinstance(syn, int) and syn >= SEI_SYNTHETIC_ID_BASE and syn not in used_ids:
            final_id = syn
        else:
            final_id = make_synthetic_station_id(sei_site["sei_key"], used_ids)

    acc = bac.StationAcc(final_id)
    uf = sei_site.get("uf", "")
    city = sei_site.get("city", "")
    addr = sei_site.get("address", "")
    ent = sei_site["entity"]
    lat = sei_site["lat"]
    lon = sei_site["lon"]
    fallback_date = sei_site.get("sei_date") or None

    for ch in sei_site.get("channels", {}).values():
        acc.add(
            uf=uf,
            city=city,
            address=addr,
            entity=ent,
            lat=lat,
            lon=lon,
            tech=ch["tech"],
            band=ch["band"],
            tx=ch.get("tx"),
            rx=ch.get("rx"),
            bw=ch.get("bw"),
            nr_mode=ch.get("nr_mode"),
            az=ch.get("az"),
            beamwidth=ch.get("beamwidth"),
            height=ch.get("height"),
            tilt=ch.get("tilt"),
            gain=ch.get("gain"),
            power=ch.get("power"),
            rru=ch.get("rru"),
            ant=ch.get("ant"),
            lic_date=ch.get("date") or fallback_date,
        )

    built = acc.build()
    if built is None:
        return None
    used_ids.add(final_id)
    built["is_sei"] = True
    built["sei_kind"] = SEI_KIND_NEW
    built["sei_upgraded_bands"] = []
    built["indicative_name"] = sei_site.get("indicative_name", "")
    built["sei_protocol"] = sei_site.get("sei_protocol", "")
    built["sei_date"] = sei_site.get("sei_date", "")
    return built


def _band_total_bw(band_dict: dict) -> float:
    return sum(float(c.get("bw", 0.0)) for c in band_dict.get("c", []))


def _nr_mode_rank(mode: Optional[str]) -> int:
    if not mode:
        return 0
    u = mode.upper()
    if "SA" in u and "NSA" in u:
        return 3
    if "SA" in u:
        return 2
    if "NSA" in u:
        return 1
    return 0


def _merge_sectors_for_upgrade(lic_sectors: List[dict], sei_sectors: List[dict], upgraded_bands: Set[str]) -> List[dict]:
    """Overlays sectors carrying upgraded bands onto existing Licenciamento sectors."""
    merged = [
        {
            **s,
            "b": list(s.get("b", [])),
        }
        for s in lic_sectors
    ]
    for s in sei_sectors:
        s_bands = [b for b in s.get("b", []) if b in upgraded_bands]
        if not s_bands:
            continue
        az = int(s["az"]) % 360
        target = None
        for existing in merged:
            if bac.angular_distance(int(existing["az"]), az) <= bac.SECTOR_AZIMUTH_MERGE_DEG:
                target = existing
                break
        if target is not None:
            band_set = set(target["b"]) | set(s_bands)
            target["b"] = sorted(band_set, key=lambda x: (int(x) if x.isdigit() else 999999, x))
            if s.get("r"):
                target["r"] = s["r"]
            if s.get("a") and not target.get("a"):
                target["a"] = s["a"]
            if s.get("p") is not None and (target.get("p") is None or s["p"] > target["p"]):
                target["p"] = s["p"]
            if s.get("h") is not None and target.get("h") is None:
                target["h"] = s["h"]
        else:
            merged.append({
                **s,
                "b": sorted(set(s_bands), key=lambda x: (int(x) if x.isdigit() else 999999, x)),
            })
    merged.sort(key=lambda x: int(x["az"]))
    return merged


def detect_and_apply_sei_upgrade(lic_site: dict, sei_site: dict) -> List[str]:
    """
    Compares a pending SEI filing against a matched Licenciamento site.
    If the SEI filing introduces new technologies/bands or newer RF upgrades
    (wider bandwidth, SA/SA-NSA NR mode, new RRU, or new sectors) not yet reflected
    in Licenciamento, overlays those upgrades onto `lic_site` in-place while preserving
    all existing unmodified licensed bands and sectors.

    Returns the sorted list of upgraded `"TECH:BAND"` tags (empty if already reflected
    in Licenciamento, meaning the SEI filing has graduated).
    """
    sei_built = sei_site_to_anatel_dict(sei_site, set())
    if sei_built is None:
        return []

    sei_date = sei_site.get("sei_date") or ""
    lic_tech_map: Dict[str, dict] = {t["t"]: t for t in lic_site.get("techs", [])}
    lic_max_date = ""
    for t in lic_site.get("techs", []):
        for b in t.get("b", []):
            d = b.get("d") or ""
            if d > lic_max_date:
                lic_max_date = d

    upgraded_by_tech: Dict[str, Dict[str, dict]] = {}
    upgraded_tags: List[str] = []

    for sei_t in sei_built.get("techs", []):
        tech = sei_t["t"]
        lic_t = lic_tech_map.get(tech)
        lic_bands = {b["b"]: b for b in lic_t.get("b", [])} if lic_t else {}
        lic_sector_azs = [int(s["az"]) for s in (lic_t.get("s", []) if lic_t else [])]

        for sei_b in sei_t.get("b", []):
            band = sei_b["b"]
            lic_b = lic_bands.get(band)
            is_upgrade = False

            if lic_b is None:
                # Brand-new tech or band on this tower.
                # Always reflect NR/LTE additions; for legacy 2G/3G/CDMA only if SEI is newer than last licensing date
                # so older filings referencing now-sunset 2G/3G bands don't re-add removed bands.
                if tech in ("NR", "LTE") or (not lic_max_date) or (sei_date and sei_date > lic_max_date):
                    is_upgrade = True
            else:
                # Existing (tech, band): only flag as pending upgrade if SEI is strictly newer than Licenciamento's band date
                band_lic_date = lic_b.get("d") or ""
                if sei_date and (not band_lic_date or sei_date > band_lic_date):
                    sei_bw = _band_total_bw(sei_b)
                    lic_bw = _band_total_bw(lic_b)
                    if sei_bw > lic_bw + 0.5:
                        is_upgrade = True
                    elif tech == "NR" and _nr_mode_rank(sei_b.get("nm")) > _nr_mode_rank(lic_b.get("nm")):
                        is_upgrade = True
                    elif sei_b.get("r") and sei_b.get("r") != lic_b.get("r"):
                        is_upgrade = True
                    else:
                        # Check if SEI adds a genuinely new sector azimuth (>= 15 deg away) for this band
                        for s in sei_t.get("s", []):
                            if band in s.get("b", []):
                                az = int(s["az"])
                                if lic_sector_azs and all(bac.angular_distance(az, laz) >= 15 for laz in lic_sector_azs):
                                    is_upgrade = True
                                    break

            if is_upgrade:
                upgraded_by_tech.setdefault(tech, {})[band] = sei_b
                upgraded_tags.append(f"{tech}:{band}")

    if not upgraded_tags:
        return []

    # Overlay upgraded bands & sectors onto lic_site in-place
    sei_tech_map = {t["t"]: t for t in sei_built.get("techs", [])}
    new_tech_mask = int(lic_site.get("mask", 0))

    for tech, up_bands in upgraded_by_tech.items():
        new_tech_mask |= bac.TECH_TO_BIT[tech]
        sei_t = sei_tech_map[tech]
        lic_t = lic_tech_map.get(tech)
        if lic_t is None:
            lic_t = {
                "t": tech,
                "b": sorted(
                    up_bands.values(),
                    key=lambda b: (int(b["b"]) if b["b"].isdigit() else 999999, b["b"]),
                ),
                "s": list(sei_t.get("s", [])),
            }
            lic_tech_map[tech] = lic_t
        else:
            merged_bands = {b["b"]: b for b in lic_t.get("b", [])}
            for band_key, sei_b in up_bands.items():
                merged_bands[band_key] = sei_b
            lic_t["b"] = sorted(
                merged_bands.values(),
                key=lambda b: (int(b["b"]) if b["b"].isdigit() else 999999, b["b"]),
            )
            lic_t["s"] = _merge_sectors_for_upgrade(lic_t.get("s", []), sei_t.get("s", []), set(up_bands.keys()))

    lic_site["techs"] = [lic_tech_map[t] for t in bac.TECH_ORDER if t in lic_tech_map]
    lic_site["mask"] = new_tech_mask

    prev_tags = set(lic_site.get("sei_upgraded_bands", []))
    all_tags = sorted(prev_tags | set(upgraded_tags))
    lic_site["is_sei"] = True
    lic_site["sei_kind"] = SEI_KIND_UPGRADE
    lic_site["sei_upgraded_bands"] = all_tags
    if sei_site.get("indicative_name") and not lic_site.get("indicative_name"):
        lic_site["indicative_name"] = sei_site["indicative_name"]
    if sei_date >= (lic_site.get("sei_date") or ""):
        lic_site["sei_protocol"] = sei_site.get("sei_protocol", "")
        lic_site["sei_date"] = sei_date
    return all_tags


def reconcile_sei_with_licenciamento(
    store: SeiSiteStore,
    lic_sites: Sequence[dict],
    prune_matched: bool = True,
) -> Tuple[List[dict], int, int]:
    """
    Compares pending SEI sites against Anatel Licenciamento:
    - If a SEI site is NOT in Licenciamento: returned as a new pending SEI site (`sei_kind = 1`).
    - If a SEI site MATCHES a Licenciamento site AND has pending upgrades not yet in Licenciamento:
      overlays those upgrades onto the Licenciamento site in-place (`sei_kind = 2`) and retains
      the SEI entry in `store` until Anatel approves the upgrade.
    - If a SEI site MATCHES a Licenciamento site and Licenciamento already reflects all its bands/upgrades:
      Licenciamento wins cleanly and the SEI entry graduates (pruned from `store`).
    Returns `(pending_new_sei_sites, graduated_count, upgraded_count)`.
    """
    lic_by_id, lic_grid = build_licenciamento_index(lic_sites)
    used_ids: Set[int] = set(lic_by_id.keys())
    pending: List[dict] = []
    graduated = 0
    upgraded_site_ids: Set[int] = set()

    for sei_site in list(store.sites.values()):
        matched_lic_id = matches_licenciamento(sei_site, lic_by_id, lic_grid)
        if matched_lic_id is not None:
            lic_site = lic_by_id[matched_lic_id]
            up_tags = detect_and_apply_sei_upgrade(lic_site, sei_site)
            if up_tags:
                upgraded_site_ids.add(matched_lic_id)
                continue
            graduated += 1
            if prune_matched:
                store._unindex_site(sei_site)
            continue
        built = sei_site_to_anatel_dict(sei_site, used_ids)
        if built is not None:
            pending.append(built)

    return pending, graduated, len(upgraded_site_ids)


def load_sei_cache_bytes(raw_xz: bytes) -> dict:
    data = json.loads(lzma.decompress(raw_xz).decode("utf-8"))
    if not isinstance(data, dict) or "sites" not in data:
        raise ValueError("Invalid SEI cache format")
    return data


def load_sei_cache_file(path: Path) -> dict:
    return load_sei_cache_bytes(path.read_bytes())


def fetch_sei_cache_url(url: str, timeout: int = 60) -> Optional[dict]:
    if not url:
        return None
    try:
        raw, _ = _http_request(url, headers={"Cache-Control": "no-cache"}, timeout=timeout, retries=3)
        return load_sei_cache_bytes(raw)
    except Exception as e:
        print(f"[sei] Could not fetch previous SEI cache ({url}): {e}", file=sys.stderr, flush=True)
        return None


def save_sei_cache_file(path: Path, cache_obj: dict, preset: int = 6) -> int:
    raw = json.dumps(cache_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    compressed = lzma.compress(raw, format=lzma.FORMAT_XZ, preset=preset)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(compressed)
    return len(compressed)


def _fetch_and_parse_proceeding(
    prot: str,
    href: str,
    date_iso: str,
    already_seen_docs: Set[str],
    retries: int = 3,
) -> Tuple[str, str, List[str], List[dict]]:
    """Fetches one SEI proceeding page and parses any unseen Planilha spreadsheets."""
    purl = SEI_BASE_URL + href
    raw_html, resp_hdrs = _http_request(purl, timeout=30, retries=retries)
    ct = resp_hdrs.get("content-type", "")
    enc = "utf-8" if "utf-8" in ct.lower() else "iso-8859-1"
    page_html = raw_html.decode(enc, errors="replace")

    entity, planilhas = parse_proceeding_html(page_html)
    processed_doc_ids = list(already_seen_docs)
    seen_hashes: Set[str] = set()
    filings: List[dict] = []

    for doc_id, doc_href in planilhas:
        if doc_id in already_seen_docs:
            continue
        durl = SEI_BASE_URL + doc_href
        try:
            doc_bytes, _ = _http_request(durl, timeout=45, retries=retries)
        except Exception as e:
            print(f"[sei] WARN failed doc {doc_id} in {prot}: {e}", file=sys.stderr, flush=True)
            continue
        processed_doc_ids.append(doc_id)
        doc_hash = hashlib.sha256(doc_bytes).hexdigest()
        if doc_hash in seen_hashes:
            continue
        seen_hashes.add(doc_hash)
        try:
            site_deltas = parse_planilha_bytes(doc_bytes, entity, prot, date_iso)
            filings.extend(site_deltas)
        except Exception as e:
            print(f"[sei] WARN parse error doc {doc_id} in {prot}: {e}", file=sys.stderr, flush=True)

    return prot, date_iso, sorted(set(processed_doc_ids)), filings


def update_sei_cache(
    prev_cache: Optional[dict],
    backfill_days: int = 365,
    workers: int = 12,
    retries: int = 3,
    max_pages: int = 0,
    today: Optional[datetime.date] = None,
) -> Tuple[dict, SeiSiteStore, dict]:
    """
    Performs either:
    - One-time initial backfill of `backfill_days` (when `prev_cache` is None), OR
    - Fast incremental update up until the previously saved entries (with 2-day overlap).
    Returns `(new_cache_obj, store, stats)`.
    """
    t0 = time.time()
    ref_today = today or datetime.date.today()
    is_backfill = prev_cache is None

    if prev_cache is not None:
        store = SeiSiteStore(prev_cache.get("sites", []))
        seen_protocols: Dict[str, dict] = dict(prev_cache.get("seenProtocols", {}))
        high_water_date: str = str(prev_cache.get("highWaterDate", ""))
        if high_water_date:
            hw_dt = datetime.date.fromisoformat(high_water_date)
            overlap_cutoff = (hw_dt - datetime.timedelta(days=OVERLAP_DAYS)).isoformat()
            hard_stop_cutoff = (hw_dt - datetime.timedelta(days=14)).isoformat()
        else:
            overlap_cutoff = (ref_today - datetime.timedelta(days=backfill_days)).isoformat()
            hard_stop_cutoff = overlap_cutoff
        print(
            f"[sei] Incremental update from highWaterDate={high_water_date or 'none'} "
            f"(overlap >= {overlap_cutoff}, existing sites={len(store.sites)}, seen={len(seen_protocols)})",
            flush=True,
        )
    else:
        store = SeiSiteStore()
        seen_protocols = {}
        high_water_date = ""
        overlap_cutoff = (ref_today - datetime.timedelta(days=backfill_days)).isoformat()
        hard_stop_cutoff = overlap_cutoff
        print(f"[sei] Initial backfill for last {backfill_days} days (cutoff >= {overlap_cutoff})", flush=True)

    # Phase 1: Paginate SEI search results (newest -> oldest) until stop condition
    to_fetch: List[Tuple[str, str, str]] = []
    seen_in_scan: Set[str] = set()
    newest_date = high_water_date
    pages_fetched = 0
    inicio = 0
    total_reported = 0

    while True:
        if max_pages > 0 and pages_fetched >= max_pages:
            break
        total_reported, entries = fetch_search_page(inicio=inicio, rows=SEI_PAGE_SIZE, retries=retries + 1)
        pages_fetched += 1
        if not entries:
            break

        page_dates: List[str] = []
        all_already_seen = True
        for prot, href, dt_iso in entries:
            if dt_iso:
                page_dates.append(dt_iso)
                if not newest_date or dt_iso > newest_date:
                    newest_date = dt_iso
            if prot in seen_in_scan:
                continue
            seen_in_scan.add(prot)

            if is_backfill:
                if dt_iso and dt_iso < overlap_cutoff:
                    continue
                to_fetch.append((prot, href, dt_iso))
                all_already_seen = False
            else:
                if prot not in seen_protocols:
                    all_already_seen = False
                    if not dt_iso or dt_iso >= hard_stop_cutoff:
                        to_fetch.append((prot, href, dt_iso))
                elif dt_iso and dt_iso >= overlap_cutoff:
                    # Within 2-day overlap window: re-check in case a Planilha was attached later
                    to_fetch.append((prot, href, dt_iso))

        oldest_on_page = min(page_dates) if page_dates else ""
        if is_backfill:
            if oldest_on_page and oldest_on_page < overlap_cutoff:
                break
        else:
            if oldest_on_page and oldest_on_page < overlap_cutoff and all_already_seen:
                break
            if oldest_on_page and oldest_on_page < hard_stop_cutoff:
                break

        inicio += SEI_PAGE_SIZE
        if total_reported > 0 and inicio >= total_reported:
            break
        if pages_fetched % 20 == 0:
            print(
                f"[sei] Scanned {pages_fetched} pages ({inicio} entries, oldest={oldest_on_page}, queued={len(to_fetch)})",
                flush=True,
            )

    print(
        f"[sei] Search scan complete: {pages_fetched} page(s), {len(to_fetch)} proceeding(s) to inspect "
        f"(newest={newest_date}, elapsed={time.time() - t0:.1f}s)",
        flush=True,
    )

    # Phase 2 & 3: Sort oldest -> newest BEFORE fetching and process in small
    # chronological batches (SEI_BATCH_SIZE) so raw spreadsheet rows are merged into
    # SeiSiteStore and freed immediately (prevents RAM buildup during 1-year backfill).
    to_fetch.sort(key=lambda item: (item[2], item[0]))
    failed_procs = 0
    cellular_filings = 0
    done_cnt = 0
    total_to_fetch = len(to_fetch)

    if to_fetch:
        with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
            for start in range(0, total_to_fetch, SEI_BATCH_SIZE):
                batch = to_fetch[start : start + SEI_BATCH_SIZE]
                fut_map = {}
                for prot, href, dt_iso in batch:
                    prev_docs = set(seen_protocols.get(prot, {}).get("docs", []))
                    fut = pool.submit(_fetch_and_parse_proceeding, prot, href, dt_iso, prev_docs, retries)
                    fut_map[fut] = prot

                batch_results: List[Tuple[str, str, List[str], List[dict]]] = []
                for fut in concurrent.futures.as_completed(fut_map):
                    prot = fut_map[fut]
                    done_cnt += 1
                    try:
                        batch_results.append(fut.result())
                    except Exception as e:
                        failed_procs += 1
                        print(f"[sei] WARN proceeding {prot} failed: {e}", file=sys.stderr, flush=True)

                # Apply this batch chronologically and immediately release raw rows
                batch_results.sort(key=lambda r: (r[1], r[0]))
                for prot, dt_iso, doc_ids, filings in batch_results:
                    seen_protocols[prot] = {"d": dt_iso, "docs": doc_ids}
                    for delta in filings:
                        cellular_filings += 1
                        store.apply_filing(delta)
                del batch_results
                if done_cnt % 500 < SEI_BATCH_SIZE:
                    gc.collect()

                if done_cnt % 250 < SEI_BATCH_SIZE or done_cnt == total_to_fetch:
                    print(
                        f"[sei] Inspected {done_cnt}/{total_to_fetch} proceedings "
                        f"({time.time() - t0:.1f}s, sites={len(store.sites)}, failed={failed_procs})",
                        flush=True,
                    )

    # Prune very old seenProtocols (> 420 days) and stale SEI sites (> 540 days)
    seen_cutoff = (ref_today - datetime.timedelta(days=420)).isoformat()
    seen_protocols = {
        p: meta for p, meta in seen_protocols.items()
        if not meta.get("d") or meta["d"] >= seen_cutoff
    }
    pruned_old = store.prune_old(MAX_SEI_AGE_DAYS, ref_date=ref_today)

    new_cache = {
        "version": SEI_CACHE_VERSION,
        "updatedAt": int(time.time()),
        "highWaterDate": newest_date,
        "seenProtocols": seen_protocols,
        "sites": list(store.sites.values()),
    }
    stats = {
        "mode": "backfill" if is_backfill else "incremental",
        "pages": pages_fetched,
        "inspected": len(to_fetch),
        "failed": failed_procs,
        "cellularFilings": cellular_filings,
        "seiSitesBeforeLicMerge": len(store.sites),
        "prunedOld": pruned_old,
        "elapsedSec": round(time.time() - t0, 1),
    }
    print(f"[sei] Update done: {stats}", flush=True)
    return new_cache, store, stats


def main() -> int:
    parser = argparse.ArgumentParser(description="Fetch and update Anatel SEI pending cell site cache")
    parser.add_argument("--out", type=Path, default=Path("dist/sei-cache.json.xz"), help="Output sei-cache.json.xz path")
    parser.add_argument("--prev-cache", type=Path, default=None, help="Local previous sei-cache.json.xz for incremental update")
    parser.add_argument("--prev-cache-url", type=str, default="", help="Remote URL of previous sei-cache.json.xz")
    parser.add_argument("--backfill-days", type=int, default=365, help="Days to backfill when no previous cache exists")
    parser.add_argument("--force-backfill", action="store_true", help="Ignore previous cache and run full backfill")
    parser.add_argument("--workers", type=int, default=12, help="Concurrent HTTP worker threads")
    parser.add_argument("--retries", type=int, default=3, help="HTTP retries per request")
    parser.add_argument("--max-pages", type=int, default=0, help="Optional cap on search pages (for testing)")
    parser.add_argument("--preset", type=int, default=6, help="XZ compression preset (0..9)")
    args = parser.parse_args()

    prev_cache: Optional[dict] = None
    if not args.force_backfill:
        if args.prev_cache and args.prev_cache.is_file():
            prev_cache = load_sei_cache_file(args.prev_cache)
        elif args.prev_cache_url:
            prev_cache = fetch_sei_cache_url(args.prev_cache_url)

    cache_obj, _store, _stats = update_sei_cache(
        prev_cache=prev_cache,
        backfill_days=args.backfill_days,
        workers=args.workers,
        retries=args.retries,
        max_pages=args.max_pages,
    )
    size = save_sei_cache_file(args.out, cache_obj, preset=args.preset)
    print(f"[sei] Wrote {args.out} ({size / 1024:.1f} KB, {len(cache_obj['sites'])} sites)", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
