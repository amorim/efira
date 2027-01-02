#!/usr/bin/env python3
"""
Downloads all 27 Brazilian UFs from Anatel Licenciamento, parses and aggregates
them identically to Efira's AnatelCsvParser + SpectrumAggregator, and encodes
all sites into a compact XZ-compressed binary file (`anatel-sites.bin.xz`)
plus a `anatel-manifest.json` metadata file.

Zero external dependencies (Python 3.10+ stdlib only).
"""

from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import http.cookiejar
import io
import json
import lzma
import math
import os
import re
import tempfile
import struct
import sys
import time
import unicodedata
import urllib.parse
import urllib.request
import zipfile
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Dict, Iterable, List, Optional, Tuple

BASE_URL = "https://sistemas.anatel.gov.br"
URL_EXPORT = f"{BASE_URL}/se/public/view/b/export_licenciamento.php"
USER_AGENT = "Efira-Anatel-Cache-Builder/1.0 (+https://github.com/amorim/efira)"

ALL_UFS = [
    "AC", "AL", "AM", "AP", "BA", "CE", "DF", "ES", "GO",
    "MA", "MG", "MS", "MT", "PA", "PB", "PE", "PI", "PR",
    "RJ", "RN", "RO", "RR", "RS", "SC", "SE", "SP", "TO",
]
NORTHERN_UFS = {"RR", "AP", "AM", "PA"}

TECH_ORDER = ["NR", "LTE", "WCDMA", "GSM", "CDMA"]
TECH_TO_ORD = {t: i for i, t in enumerate(TECH_ORDER)}
TECH_TO_BIT = {t: (1 << i) for i, t in enumerate(TECH_ORDER)}

TECH_PREFILTER = re.compile(r"(?<![A-Za-z0-9])(NR|LTE|WCDMA|WDCMA|GSM|5G|CDMA)(?![A-Za-z0-9])")
DIGITS_ONLY = re.compile(r"\d+")

CONTIGUOUS_EPSILON_MHZ = 0.05
SECTOR_AZIMUTH_MERGE_DEG = 3

MAGIC = b"ANATEL1\x00"
FORMAT_VERSION = 2
SEI_TRAILER_MAGIC = b"SEIX1\x00"
SEI_TRAILER_VERSION = 2


def strip_accents(text: str) -> str:
    norm = unicodedata.normalize("NFD", text)
    return "".join(c for c in norm if unicodedata.category(c) != "Mn")


def normalize_tech(raw: str) -> Optional[str]:
    u = raw.strip().upper()
    if u in ("NR", "5G"):
        return "NR"
    if u in ("LTE", "4G"):
        return "LTE"
    if u in ("WCDMA", "WDCMA", "UMTS", "3G"):
        return "WCDMA"
    if u in ("GSM", "2G"):
        return "GSM"
    if u == "CDMA":
        return "CDMA"
    return None


ENTITY_ALIASES: List[Tuple[re.Pattern[str], str]] = [
    (re.compile(r"\bTELEFONICA\b"), "Vivo"),
    (re.compile(r"\bVIVO\b"), "Vivo"),
    (re.compile(r"\bGARLIAVA\b"), "Vivo"),
    (re.compile(r"\bCLARO\b"), "Claro"),
    (re.compile(r"\bNEXTEL\b"), "Claro"),
    (re.compile(r"\bJONAVA\b"), "Claro"),
    (re.compile(r"\bTIM\b"), "TIM"),
    (re.compile(r"\bCOZANI\b"), "TIM"),
    (re.compile(r"\bALGAR\b"), "Algar"),
    (re.compile(r"\bCTBC\b"), "Algar"),
    (re.compile(r"\bBRISANET\b"), "Brisanet"),
    (re.compile(r"\bUNIFIQUE\b"), "Unifique"),
    (re.compile(r"\bAMAZONIA\b.*\bTELECOM"), "Unifique"),
    (re.compile(r"\bSERCOMTEL\b"), "Sercomtel"),
    (re.compile(r"\bIEZ\b"), "Iez! Telecom"),
    (re.compile(r"\bCLOUD2U\b"), "Iez! Telecom"),
    (re.compile(r"\bLIGGA\b"), "Ligga"),
    (re.compile(r"\bCOPEL\b"), "Ligga"),
    (re.compile(r"\bGLOBO\b"), "Globo"),
    (re.compile(r"\bWINITY\b"), "Winity"),
    (re.compile(r"\bHIGHLINE\b"), "Highline"),
    (re.compile(r"\bAMERICAN TOWER\b"), "American Tower"),
    (re.compile(r"\bVELOSO\b"), "Veloso"),
    (re.compile(r"\bSKY\b"), "Sky"),
    (re.compile(r"\bOI\s+(?:MOVEL|S\.?A\.?)\b"), "Oi"),
]


def normalize_entity(raw: str) -> str:
    trimmed = raw.strip()
    if not trimmed:
        return "Unknown"
    folded = strip_accents(trimmed).upper()
    for pattern, canonical in ENTITY_ALIASES:
        if pattern.search(folded):
            return canonical
    return trimmed.title()


def normalize_equipment_code(raw: str) -> Optional[str]:
    m = DIGITS_ONLY.search(raw)
    if not m:
        return None
    digits = m.group(0)
    if not digits or all(c == "0" for c in digits):
        return None
    return digits.zfill(12)


def parse_double(raw: str) -> Optional[float]:
    s = raw.strip().replace(",", ".")
    if not s:
        return None
    try:
        v = float(s)
        return v if math.isfinite(v) else None
    except ValueError:
        return None


def parse_emission_bw_mhz(raw: str) -> Optional[float]:
    if not raw:
        return None
    s = raw.strip().upper()
    if len(s) < 2:
        return None
    prefix = s[:4]
    unit_idx = -1
    unit_char = ""
    for i, c in enumerate(prefix):
        if c in ("H", "K", "M", "G"):
            unit_idx = i
            unit_char = c
            break
        elif not c.isdigit():
            return None
    if unit_idx < 0:
        return None
    int_part = prefix[:unit_idx]
    frac_part = ""
    for c in prefix[unit_idx + 1:]:
        if c.isdigit():
            frac_part += c
        else:
            break
    if not int_part and not frac_part:
        return None
    num_str = (int_part or "0") + (("." + frac_part) if frac_part else "")
    try:
        val = float(num_str)
    except ValueError:
        return None
    if val <= 0.0:
        return None
    if unit_char == "H":
        return val / 1_000_000.0
    if unit_char == "K":
        return val / 1_000.0
    if unit_char == "M":
        return val
    if unit_char == "G":
        return val * 1_000.0
    return None


def frequency_to_band(tech: str, freq_mhz: Optional[float]) -> str:
    if freq_mhz is None or math.isnan(freq_mhz) or freq_mhz <= 0.0:
        return "?"
    if tech == "CDMA":
        if 824.0 <= freq_mhz <= 894.0:
            return "BC0"
        if 1850.0 <= freq_mhz <= 1990.0:
            return "BC1"
        return "?"
    if tech == "GSM":
        if 869.0 <= freq_mhz <= 894.0:
            return "5"
        if 925.0 <= freq_mhz <= 960.0:
            return "8"
        if 1805.0 <= freq_mhz <= 1880.0:
            return "3"
        if 1930.0 <= freq_mhz <= 1990.0:
            return "2"
        return "?"
    if tech == "WCDMA":
        if 869.0 <= freq_mhz <= 894.0:
            return "5"
        if 925.0 <= freq_mhz <= 960.0:
            return "8"
        if 1805.0 <= freq_mhz <= 1880.0:
            return "3"
        if 1930.0 <= freq_mhz <= 1990.0:
            return "2"
        if 2110.0 <= freq_mhz <= 2170.0:
            return "1"
        return "?"
    # LTE & NR
    if 450.0 <= freq_mhz <= 470.0:
        return "31"
    if 758.0 <= freq_mhz <= 803.0:
        return "28"
    if 869.0 <= freq_mhz <= 894.0:
        return "5"
    if 925.0 <= freq_mhz <= 960.0:
        return "8"
    if 1427.0 <= freq_mhz <= 1518.0:
        return "32"
    if 1805.0 <= freq_mhz <= 1880.0:
        return "3"
    if 1930.0 <= freq_mhz <= 1990.0:
        return "2"
    if 2110.0 <= freq_mhz <= 2170.0:
        return "1"
    if 2300.0 <= freq_mhz <= 2400.0:
        return "40"
    if 2570.0 <= freq_mhz <= 2620.0:
        return "38"
    if 2620.0 <= freq_mhz <= 2690.0:
        return "7"
    if 3300.0 <= freq_mhz <= 3800.0:
        return "78"
    if 24250.0 <= freq_mhz <= 27500.0:
        return "258"
    return "?"


def parse_coordinate(raw: str, is_lat: bool, uf: str) -> Optional[float]:
    if not raw or not raw.strip():
        return None
    s = raw.strip().replace(",", ".")
    upper = s.upper()
    hemi_idx = -1
    for i, c in enumerate(upper):
        if c in ("S", "N", "W", "E"):
            hemi_idx = i
            break
    if hemi_idx >= 0:
        hemi = upper[hemi_idx]
        try:
            deg = float(upper[:hemi_idx])
        except ValueError:
            return None
        rest = "".join(c for c in upper[hemi_idx + 1:] if c.isdigit())
        if len(rest) < 4:
            return None
        try:
            minutes = float(rest[:2])
            sec_str = rest[2:]
            sec = float(f"{sec_str[:2]}.{sec_str[2:]}") if len(sec_str) > 2 else float(sec_str)
        except ValueError:
            return None
        sign = -1.0 if hemi in ("S", "W") else 1.0
        return sign * (deg + minutes / 60.0 + sec / 3600.0)

    try:
        value = float(s)
    except ValueError:
        return None
    if not math.isfinite(value):
        return None
    if not is_lat and value > 0.0:
        value = -value
    elif is_lat and value > 5.5:
        value = -value
    elif is_lat and value > 0.0 and uf not in NORTHERN_UFS:
        value = -value
    return value


def split_csv(line: str, sep: str) -> List[str]:
    out: List[str] = []
    cur: List[str] = []
    in_quotes = False
    i = 0
    n = len(line)
    while i < n:
        c = line[i]
        if c == '"':
            if in_quotes and i + 1 < n and line[i + 1] == '"':
                cur.append('"')
                i += 2
                continue
            in_quotes = not in_quotes
        elif c == sep and not in_quotes:
            out.append("".join(cur))
            cur.clear()
        else:
            cur.append(c)
        i += 1
    out.append("".join(cur))
    return out


@dataclass
class CsvHeader:
    sep: str
    col_count: int
    entity: int
    station_id: int
    address: int
    uf: int
    emission: int
    tech: int
    tech_type: int
    freq_tx: int
    freq_rx: int
    azimuth: int
    antenna_code: int
    gain: int
    beamwidth: int
    tilt: int
    height: int
    rru_code: int
    power: int
    lat: int
    lon: int
    licensing_date: int
    city: int


def parse_header(raw_line: str) -> Optional[CsvHeader]:
    clean = raw_line.replace("\ufeff", "").replace("\x00", "").strip()
    if not clean:
        return None
    sep = "|" if clean.count("|") > 5 else ","
    cols = [c.replace('"', "").strip() for c in split_csv(clean, sep)]
    if len(cols) < 30:
        return None
    lower_cols = [c.lower() for c in cols]

    def idx(*names: str) -> int:
        for name in names:
            nl = name.lower()
            if nl in lower_cols:
                return lower_cols.index(nl)
        return -1

    station_idx = idx("NumEstacao")
    tech_idx = idx("Tecnologia")
    lat_idx = idx("Latitude")
    lon_idx = idx("Longitude")
    if station_idx < 0 or tech_idx < 0 or lat_idx < 0 or lon_idx < 0:
        return None

    return CsvHeader(
        sep=sep,
        col_count=len(cols),
        entity=idx("NomeEntidade"),
        station_id=station_idx,
        address=idx("EnderecoEstacao"),
        uf=idx("SiglaUf"),
        emission=idx("DesignacaoEmissao"),
        tech=tech_idx,
        tech_type=idx("tipoTecnologia"),
        freq_tx=idx("FreqTxMHz"),
        freq_rx=idx("FreqRxMHz"),
        azimuth=idx("Azimute"),
        antenna_code=idx("CodEquipamentoAntena"),
        gain=idx("GanhoAntena"),
        beamwidth=idx("AnguloMeiaPotenciaAntena"),
        tilt=idx("AnguloElevacao"),
        height=idx("AlturaAntena"),
        rru_code=idx("CodEquipamentoTransmissor"),
        power=idx("PotenciaTransmissorWatts"),
        lat=lat_idx,
        lon=lon_idx,
        licensing_date=idx("DataLicenciamento"),
        city=idx("Municipio.NomeMunicipio", "NomeMunicipio"),
    )


def repair_extra_columns(fields: List[str], header: CsvHeader) -> Optional[List[str]]:
    extra = len(fields) - header.col_count
    if extra <= 0 or header.uf <= header.address:
        return fields
    shifted_uf = header.uf + extra
    shifted_tech = header.tech + extra
    if shifted_uf < len(fields) and shifted_tech < len(fields):
        cand_uf = fields[shifted_uf].strip()
        cand_tech = fields[shifted_tech].strip()
        if len(cand_uf) == 2 and cand_uf.isalpha() and normalize_tech(cand_tech) is not None:
            merged_addr = ", ".join(f.strip() for f in fields[header.address:header.address + 1 + extra])
            repaired = fields[:header.address] + [merged_addr] + fields[header.address + 1 + extra:]
            if len(repaired) == header.col_count:
                return repaired
    return None


def combine_nr_modes(modes: set) -> Optional[str]:
    if not modes:
        return None
    has_sa = any(("SA" in m.upper() and m.upper() != "NSA") for m in modes)
    has_nsa = any("NSA" in m.upper() for m in modes)
    if has_sa and has_nsa:
        return "SA-NSA"
    if has_sa:
        return "SA"
    if has_nsa:
        return "NSA"
    return next(iter(modes))


def angular_distance(a: int, b: int) -> int:
    d = abs(a - b) % 360
    return min(d, 360 - d)


def merge_chunks(chunks: List[Tuple[float, Optional[float], float, Optional[str]]]) -> List[dict]:
    intervals = []
    for tx, rx, bw, nr_mode in chunks:
        if tx <= 0.0 or bw <= 0.0:
            continue
        half = bw / 2.0
        rx_off = (rx - tx) if (rx is not None and rx > 0.0) else None
        intervals.append([
            tx - half,
            tx + half,
            rx_off if rx_off is not None else 0.0,
            1 if rx_off is not None else 0,
            {nr_mode} if nr_mode else set(),
        ])
    if not intervals:
        return []
    intervals.sort(key=lambda iv: iv[0])
    merged = []
    cur = intervals[0]
    for nxt in intervals[1:]:
        if nxt[0] <= cur[1] + CONTIGUOUS_EPSILON_MHZ:
            cur[0] = min(cur[0], nxt[0])
            cur[1] = max(cur[1], nxt[1])
            cur[2] += nxt[2]
            cur[3] += nxt[3]
            cur[4].update(nxt[4])
        else:
            merged.append(cur)
            cur = nxt
    merged.append(cur)

    out = []
    for low, high, rx_sum, rx_cnt, modes in merged:
        bw = round(high - low, 3)
        center = round((low + high) / 2.0, 3)
        rx = round(center + rx_sum / rx_cnt, 3) if rx_cnt > 0 else None
        out.append({
            "tx": center,
            "bw": bw,
            "lo": round(low, 3),
            "hi": round(high, 3),
            "rx": rx,
            "nm": combine_nr_modes(modes),
        })
    return out


class BandAcc:
    __slots__ = ("band", "chunks", "power_w", "rru_code", "antenna_code", "licensing_date", "nr_modes")

    def __init__(self, band: str):
        self.band = band
        self.chunks: Dict[int, Tuple[float, Optional[float], float, Optional[str]]] = {}
        self.power_w: Optional[float] = None
        self.rru_code: Optional[str] = None
        self.antenna_code: Optional[str] = None
        self.licensing_date: Optional[str] = None
        self.nr_modes: set = set()


class SectorAcc:
    __slots__ = (
        "az_sum", "count", "bw_sum", "bw_cnt", "max_h", "tilt_sum", "tilt_cnt",
        "max_gain", "max_power", "rru_code", "antenna_code", "bands",
    )

    def __init__(self, az: int, bw: Optional[float], h: Optional[float], tilt: Optional[float],
                 gain: Optional[float], power: Optional[float], rru: Optional[str], ant: Optional[str], band: str):
        self.az_sum = float(az)
        self.count = 1
        self.bw_sum = bw or 0.0
        self.bw_cnt = 1 if bw is not None else 0
        self.max_h = h
        self.tilt_sum = tilt or 0.0
        self.tilt_cnt = 1 if tilt is not None else 0
        self.max_gain = gain
        self.max_power = power
        self.rru_code = rru
        self.antenna_code = ant
        self.bands = {band}

    @property
    def mean_az(self) -> int:
        return int(round(((self.az_sum / self.count) % 360.0 + 360.0) % 360.0)) % 360


class StationAcc:
    __slots__ = ("station_id", "uf", "city", "address", "entity", "lat", "lon", "techs")

    def __init__(self, station_id: int):
        self.station_id = station_id
        self.uf = ""
        self.city = ""
        self.address = ""
        self.entity = ""
        self.lat = 0.0
        self.lon = 0.0
        self.techs: Dict[str, Tuple[Dict[str, BandAcc], List[SectorAcc]]] = {}

    def add(self, uf: str, city: str, address: str, entity: str, lat: float, lon: float,
            tech: str, band: str, tx: Optional[float], rx: Optional[float], bw: Optional[float],
            nr_mode: Optional[str], az: Optional[int], beamwidth: Optional[float],
            height: Optional[float], tilt: Optional[float], gain: Optional[float],
            power: Optional[float], rru: Optional[str], ant: Optional[str], lic_date: Optional[str]):
        self.uf = uf
        if city:
            self.city = city
        if address:
            self.address = address
        self.entity = entity
        self.lat = lat
        self.lon = lon

        entry = self.techs.get(tech)
        if entry is None:
            entry = ({}, [])
            self.techs[tech] = entry
        bands_map, sectors_list = entry

        bacc = bands_map.get(band)
        if bacc is None:
            bacc = BandAcc(band)
            bands_map[band] = bacc

        eff_tx = tx if tx is not None else rx
        if eff_tx is not None and bw is not None and eff_tx > 0.0 and bw > 0.0:
            key = (int(round(eff_tx * 1000.0)) << 24) ^ int(round(bw * 1000.0))
            if key not in bacc.chunks:
                bacc.chunks[key] = (eff_tx, rx, bw, nr_mode)
        if power is not None and (bacc.power_w is None or power > bacc.power_w):
            bacc.power_w = power
        if bacc.rru_code is None and rru is not None:
            bacc.rru_code = rru
        if bacc.antenna_code is None and ant is not None:
            bacc.antenna_code = ant
        if lic_date is not None and (bacc.licensing_date is None or lic_date > bacc.licensing_date):
            bacc.licensing_date = lic_date
        if nr_mode is not None:
            bacc.nr_modes.add(nr_mode)

        if az is not None:
            az_norm = ((az % 360) + 360) % 360
            existing = None
            for s in sectors_list:
                if angular_distance(s.mean_az, az_norm) <= SECTOR_AZIMUTH_MERGE_DEG:
                    existing = s
                    break
            if existing is not None:
                ref = existing.az_sum / existing.count
                adj = float(az_norm)
                if adj - ref > 180.0:
                    adj -= 360.0
                if ref - adj > 180.0:
                    adj += 360.0
                existing.az_sum += adj
                existing.count += 1
                if beamwidth is not None:
                    existing.bw_sum += beamwidth
                    existing.bw_cnt += 1
                if height is not None and (existing.max_h is None or height > existing.max_h):
                    existing.max_h = height
                if tilt is not None:
                    existing.tilt_sum += tilt
                    existing.tilt_cnt += 1
                if gain is not None and (existing.max_gain is None or gain > existing.max_gain):
                    existing.max_gain = gain
                if power is not None and (existing.max_power is None or power > existing.max_power):
                    existing.max_power = power
                if existing.rru_code is None and rru is not None:
                    existing.rru_code = rru
                if existing.antenna_code is None and ant is not None:
                    existing.antenna_code = ant
                existing.bands.add(band)
            else:
                sectors_list.append(SectorAcc(az_norm, beamwidth, height, tilt, gain, power, rru, ant, band))

    def build(self) -> Optional[dict]:
        if not self.techs:
            return None
        tech_mask = 0
        tech_list = []
        for tech in TECH_ORDER:
            entry = self.techs.get(tech)
            if entry is None:
                continue
            tech_mask |= TECH_TO_BIT[tech]
            bands_map, sectors_list = entry
            sorted_bands = sorted(
                bands_map.values(),
                key=lambda b: (int(b.band) if b.band.isdigit() else 999999, b.band),
            )
            bands_out = []
            for b in sorted_bands:
                bands_out.append({
                    "b": b.band,
                    "c": merge_chunks(list(b.chunks.values())),
                    "p": b.power_w,
                    "r": b.rru_code,
                    "a": b.antenna_code,
                    "d": b.licensing_date,
                    "nm": combine_nr_modes(b.nr_modes),
                })
            sectors_out = []
            for s in sectors_list:
                sectors_out.append({
                    "az": s.mean_az,
                    "bw": round(s.bw_sum / s.bw_cnt, 1) if s.bw_cnt > 0 else None,
                    "h": round(s.max_h, 1) if s.max_h is not None else None,
                    "t": round(s.tilt_sum / s.tilt_cnt, 1) if s.tilt_cnt > 0 else None,
                    "g": round(s.max_gain, 1) if s.max_gain is not None else None,
                    "p": round(s.max_power, 1) if s.max_power is not None else None,
                    "r": s.rru_code,
                    "a": s.antenna_code,
                    "b": sorted(s.bands, key=lambda x: (int(x) if x.isdigit() else 999999, x)),
                })
            sectors_out.sort(key=lambda s: s["az"])
            tech_list.append({"t": tech, "b": bands_out, "s": sectors_out})
        if not tech_list:
            return None
        return {
            "id": self.station_id,
            "uf": self.uf,
            "city": self.city,
            "addr": self.address,
            "ent": self.entity,
            "lat": self.lat,
            "lon": self.lon,
            "mask": tech_mask,
            "techs": tech_list,
        }


def parse_csv_stream(stream: io.TextIOBase, fallback_uf: str) -> List[dict]:
    header_line = stream.readline()
    if not header_line:
        raise ValueError(f"Empty CSV for {fallback_uf}")
    header = parse_header(header_line)
    if header is None:
        raise ValueError(f"Unrecognized Anatel CSV header for {fallback_uf}")

    stations: Dict[int, StationAcc] = {}
    sep = header.sep
    col_count = header.col_count

    for raw_line in stream:
        if not TECH_PREFILTER.search(raw_line):
            continue
        clean = raw_line.replace("\x00", "")
        fields = split_csv(clean, sep)
        if len(fields) < 30:
            continue
        if len(fields) > col_count:
            repaired = repair_extra_columns(fields, header)
            if repaired is None:
                continue
            fields = repaired

        def get(i: int) -> str:
            return fields[i].strip() if 0 <= i < len(fields) else ""

        tech = normalize_tech(get(header.tech))
        if tech is None:
            continue
        try:
            station_id = int(get(header.station_id))
        except ValueError:
            continue
        uf = get(header.uf).upper() or fallback_uf
        lat = parse_coordinate(get(header.lat), True, uf)
        lon = parse_coordinate(get(header.lon), False, uf)
        if lat is None or lon is None:
            continue
        if lat < -35.0 or lat > 6.5 or lon < -75.0 or lon > -31.0:
            continue

        freq_tx = parse_double(get(header.freq_tx))
        freq_rx = parse_double(get(header.freq_rx))
        bw_mhz = parse_emission_bw_mhz(get(header.emission))
        band = frequency_to_band(tech, freq_tx if freq_tx is not None else freq_rx)
        # Band 78 (3.5 GHz) and 258 (26 GHz) are strictly 5G NR in Brazil; Anatel occasionally mislabels them as LTE
        if band in ("78", "258") and tech == "LTE":
            tech = "NR"

        az_raw = parse_double(get(header.azimuth))
        az = (int(az_raw) % 360) if (az_raw is not None and 0.0 <= az_raw <= 360.0) else None

        raw_tt = get(header.tech_type).upper()
        nr_mode = raw_tt if (tech == "NR" and raw_tt in ("SA", "NSA", "SA-NSA")) else None

        bw_deg = parse_double(get(header.beamwidth))
        if bw_deg is not None and not (5.0 <= bw_deg <= 360.0):
            bw_deg = None
        height = parse_double(get(header.height))
        if height is not None and not (0.0 < height < 500.0):
            height = None
        tilt = parse_double(get(header.tilt))
        if tilt is not None and not (-45.0 <= tilt <= 90.0):
            tilt = None
        gain = parse_double(get(header.gain))
        if gain is not None and not (0.0 <= gain <= 60.0):
            gain = None
        power = parse_double(get(header.power))
        if power is not None and not (0.0 < power < 50000.0):
            power = None
        lic = get(header.licensing_date)[:10]
        lic_date = lic if len(lic) == 10 else None

        acc = stations.get(station_id)
        if acc is None:
            acc = StationAcc(station_id)
            stations[station_id] = acc
        acc.add(
            uf=uf,
            city=get(header.city),
            address=get(header.address),
            entity=normalize_entity(get(header.entity)),
            lat=lat,
            lon=lon,
            tech=tech,
            band=band,
            tx=freq_tx,
            rx=freq_rx,
            bw=bw_mhz,
            nr_mode=nr_mode,
            az=az,
            beamwidth=bw_deg,
            height=height,
            tilt=tilt,
            gain=gain,
            power=power,
            rru=normalize_equipment_code(get(header.rru_code)),
            ant=normalize_equipment_code(get(header.antenna_code)),
            lic_date=lic_date,
        )

    out = []
    for acc in stations.values():
        built = acc.build()
        if built is not None:
            out.append(built)
    return out


def download_uf_zip(uf: str, tmp_dir: Path, retries: int = 5) -> Tuple[Path, int]:
    """Downloads one UF ZIP sequentially (one request at a time) to a temp file."""
    last_err: Optional[Exception] = None
    for attempt in range(1, retries + 1):
        zip_path = tmp_dir / f"anatel_{uf}_{attempt}.zip"
        try:
            cj = http.cookiejar.CookieJar()
            opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))
            form = [
                ("fa_freq1", "0"), ("fa_freq2", "0"), ("fa_gsearch", "1"),
                ("fa_lat", "0"), ("fa_lon", "0"), ("fa_dist", ""),
                ("fa_uf", ""), ("skip", "0"), ("filter", "1"),
                ("rpp", "50"), ("wfid", "licencas"), ("view", "0"),
            ]
            for i in range(40):
                form.append((f"sort_{i}", "0"))
                form.append((f"fc_{i}", uf if i == 8 else ""))
            data = urllib.parse.urlencode(form).encode("utf-8")
            req = urllib.request.Request(
                URL_EXPORT,
                data=data,
                headers={"User-Agent": USER_AGENT, "Connection": "close"},
            )
            with opener.open(req, timeout=120) as resp:
                body = resp.read().decode("utf-8", errors="replace").strip()
            payload = json.loads(body)
            redirect = payload.get("redirectUrl", "").strip()
            if not redirect:
                raise RuntimeError(f"Anatel returned no redirectUrl for {uf}")
            zip_url = redirect if redirect.lower().startswith("http") else (BASE_URL + redirect)

            req2 = urllib.request.Request(
                zip_url,
                headers={"User-Agent": USER_AGENT, "Connection": "close"},
            )
            written = 0
            with opener.open(req2, timeout=300) as resp2, open(zip_path, "wb") as out_f:
                expected_len = resp2.headers.get("Content-Length")
                while True:
                    chunk = resp2.read(64 * 1024)
                    if not chunk:
                        break
                    out_f.write(chunk)
                    written += len(chunk)
                if expected_len is not None and expected_len.isdigit():
                    if written < int(expected_len):
                        raise RuntimeError(
                            f"Truncated ZIP for {uf}: got {written} of {expected_len} bytes"
                        )
            # Quick integrity check before handing off to parser
            with zipfile.ZipFile(zip_path) as zf:
                names = [n for n in zf.namelist() if not n.endswith("/")]
                if not names:
                    raise RuntimeError(f"Empty ZIP for {uf}")
            return zip_path, written
        except Exception as e:
            last_err = e
            zip_path.unlink(missing_ok=True)
            print(f"[{uf}] download attempt {attempt}/{retries} failed: {e}", file=sys.stderr, flush=True)
            if attempt < retries:
                backoff = min(60, 5 * (2 ** (attempt - 1)))
                time.sleep(backoff)
    raise RuntimeError(f"Failed to download {uf} after {retries} attempts: {last_err}")


def parse_uf_zip_file(uf: str, zip_path_str: str, zip_size: int) -> Tuple[str, List[dict]]:
    """Parses a downloaded UF ZIP file in a worker process and deletes the temp ZIP."""
    zip_path = Path(zip_path_str)
    try:
        with zipfile.ZipFile(zip_path) as zf:
            names = [n for n in zf.namelist() if not n.endswith("/")]
            if not names:
                raise RuntimeError(f"Empty ZIP for {uf}")
            with zf.open(names[0]) as raw_f:
                text_stream = io.TextIOWrapper(raw_f, encoding="utf-8", errors="replace")
                sites = parse_csv_stream(text_stream, uf)
        if not sites:
            raise RuntimeError(f"Parsed 0 sites for {uf}")
        print(f"[{uf}] OK: {len(sites)} sites (zip {zip_size / 1048576:.1f} MB)", flush=True)
        return uf, sites
    finally:
        zip_path.unlink(missing_ok=True)


def fetch_previous_uf_counts(manifest_url: str) -> Optional[Dict[str, int]]:
    """Fetches previous `ufCounts` from the currently published `anatel-manifest.json`."""
    if not manifest_url:
        return None
    try:
        req = urllib.request.Request(
            manifest_url,
            headers={"User-Agent": USER_AGENT, "Cache-Control": "no-cache"},
        )
        with urllib.request.urlopen(req, timeout=30) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        counts = data.get("ufCounts")
        if isinstance(counts, dict) and counts:
            return {str(k): int(v) for k, v in counts.items()}
    except Exception as e:
        print(f"[check] Could not fetch previous manifest ({manifest_url}): {e}", file=sys.stderr, flush=True)
    return None


def encode_uvarint(n: int) -> bytes:
    if n < 0:
        raise ValueError(f"Negative uvarint: {n}")
    out = bytearray()
    while n >= 0x80:
        out.append((n & 0x7F) | 0x80)
        n >>= 7
    out.append(n)
    return bytes(out)


def encode_svarint(n: int) -> bytes:
    # ZigZag encoding
    zz = (n << 1) ^ (n >> 63)
    return encode_uvarint(zz & 0xFFFFFFFFFFFFFFFF)


def write_string_table(buf: bytearray, items: List[str]) -> None:
    buf.extend(encode_uvarint(len(items)))
    for s in items:
        b = s.encode("utf-8")
        buf.extend(encode_uvarint(len(b)))
        buf.extend(b)


class StringTable:
    def __init__(self) -> None:
        self.items: List[str] = []
        self.index: Dict[str, int] = {}

    def intern(self, s: str) -> int:
        idx = self.index.get(s)
        if idx is None:
            idx = len(self.items)
            self.items.append(s)
            self.index[s] = idx
        return idx


def load_equipments(path: Path) -> List[dict]:
    """Loads equipments.json (Django dumpdata or flat JSON array) for bundling in the binary cache."""
    if not path.is_file():
        return []
    raw = json.loads(path.read_text(encoding="utf-8"))
    out: Dict[str, dict] = {}
    for item in raw:
        if not isinstance(item, dict):
            continue
        fields = item.get("fields") if isinstance(item.get("fields"), dict) else item
        raw_id = str(fields.get("anatel_id", "")).strip()
        if not raw_id:
            continue
        anatel_id = raw_id.zfill(12) if raw_id.isdigit() else raw_id
        vendor = str(fields.get("vendor", "")).replace("&amp;", "&").strip()
        raw_names = fields.get("names")
        names_list: List[str] = []
        if isinstance(raw_names, str):
            try:
                parsed = json.loads(raw_names)
                if isinstance(parsed, list):
                    raw_names = parsed
            except Exception:
                raw_names = []
        if isinstance(raw_names, list):
            for n in raw_names:
                s = str(n).strip()
                if s and s not in names_list:
                    names_list.append(s)
        mimo_raw = fields.get("mimo")
        mimo = str(mimo_raw).strip() if mimo_raw is not None else ""
        if mimo.lower() == "null":
            mimo = ""
        massive = bool(fields.get("massive_mimo", False))
        out[anatel_id] = {
            "id": anatel_id,
            "vendor": vendor,
            "mimo": mimo,
            "massive": massive,
            "names": names_list,
        }
    return [out[k] for k in sorted(out.keys())]


def encode_binary(sites: List[dict], generated_at: int, equipments: Optional[List[dict]] = None) -> bytes:
    """Encodes sites + bundled equipment catalog into ANATEL1 v2 binary format (uncompressed bytes)."""
    # Deduplicate by station_id (last wins) and sort ascending for delta encoding + better LZMA2 ratio.
    by_id: Dict[int, dict] = {s["id"]: s for s in sites}
    ordered = [by_id[k] for k in sorted(by_id.keys())]

    ufs = StringTable()
    entities = StringTable()
    cities = StringTable()
    bands = StringTable()
    rrus = StringTable()
    ants = StringTable()
    dates = StringTable()
    nr_modes = StringTable()
    nr_modes.intern("")  # index 0 = None / empty

    # Pre-populate string tables
    for s in ordered:
        ufs.intern(s["uf"])
        entities.intern(s["ent"])
        cities.intern(s["city"])
        for t in s["techs"]:
            for b in t["b"]:
                bands.intern(b["b"])
                if b["r"]:
                    rrus.intern(b["r"])
                if b["a"]:
                    ants.intern(b["a"])
                if b["d"]:
                    dates.intern(b["d"])
                if b["nm"]:
                    nr_modes.intern(b["nm"])
                for c in b["c"]:
                    if c["nm"]:
                        nr_modes.intern(c["nm"])
            for sec in t["s"]:
                if sec["r"]:
                    rrus.intern(sec["r"])
                if sec["a"]:
                    ants.intern(sec["a"])
                for sb in sec["b"]:
                    bands.intern(sb)

    buf = bytearray()
    buf.extend(MAGIC)
    buf.extend(struct.pack("<HQI", FORMAT_VERSION, generated_at, len(ordered)))

    write_string_table(buf, ufs.items)
    write_string_table(buf, entities.items)
    write_string_table(buf, cities.items)
    write_string_table(buf, bands.items)
    write_string_table(buf, rrus.items)
    write_string_table(buf, ants.items)
    write_string_table(buf, dates.items)
    write_string_table(buf, nr_modes.items)

    # Embedded equipment catalog (FORMAT_VERSION >= 2)
    eq_list = equipments or []
    buf.extend(encode_uvarint(len(eq_list)))
    for eq in eq_list:
        for s_val in (eq["id"], eq["vendor"], eq["mimo"]):
            b = s_val.encode("utf-8")
            buf.extend(encode_uvarint(len(b)))
            buf.extend(b)
        buf.append(1 if eq["massive"] else 0)
        names = eq["names"]
        buf.extend(encode_uvarint(len(names)))
        for name in names:
            nb = name.encode("utf-8")
            buf.extend(encode_uvarint(len(nb)))
            buf.extend(nb)

    prev_id = 0
    for s in ordered:
        sid = s["id"]
        buf.extend(encode_uvarint(sid - prev_id))
        prev_id = sid

        buf.extend(encode_uvarint(ufs.index[s["uf"]]))
        buf.extend(encode_uvarint(entities.index[s["ent"]]))
        buf.extend(encode_uvarint(cities.index[s["city"]]))

        addr_b = s["addr"].encode("utf-8")
        buf.extend(encode_uvarint(len(addr_b)))
        buf.extend(addr_b)

        lat_e6 = int(round(s["lat"] * 1_000_000.0))
        lon_e6 = int(round(s["lon"] * 1_000_000.0))
        buf.extend(struct.pack("<ii", lat_e6, lon_e6))

        buf.append(s["mask"] & 0xFF)
        techs = s["techs"]
        buf.append(len(techs) & 0xFF)

        for t in techs:
            buf.append(TECH_TO_ORD[t["t"]] & 0xFF)
            b_list = t["b"]
            buf.append(len(b_list) & 0xFF)
            for b in b_list:
                buf.extend(encode_uvarint(bands.index[b["b"]]))
                bflags = 0
                if b["p"] is not None:
                    bflags |= 1 << 0
                if b["r"] is not None:
                    bflags |= 1 << 1
                if b["a"] is not None:
                    bflags |= 1 << 2
                if b["d"] is not None:
                    bflags |= 1 << 3
                if b["nm"] is not None:
                    bflags |= 1 << 4
                buf.append(bflags)
                if b["p"] is not None:
                    buf.extend(encode_uvarint(int(round(b["p"] * 10.0))))
                if b["r"] is not None:
                    buf.extend(encode_uvarint(rrus.index[b["r"]]))
                if b["a"] is not None:
                    buf.extend(encode_uvarint(ants.index[b["a"]]))
                if b["d"] is not None:
                    buf.extend(encode_uvarint(dates.index[b["d"]]))
                if b["nm"] is not None:
                    buf.extend(encode_uvarint(nr_modes.index[b["nm"]]))

                carriers = b["c"]
                buf.append(len(carriers) & 0xFF)
                for c in carriers:
                    buf.extend(encode_uvarint(int(round(c["tx"] * 1000.0))))
                    buf.extend(encode_uvarint(int(round(c["bw"] * 1000.0))))
                    buf.extend(encode_uvarint(int(round(c["lo"] * 1000.0))))
                    buf.extend(encode_uvarint(int(round(c["hi"] * 1000.0))))
                    nm_idx = nr_modes.index[c["nm"]] if c["nm"] else 0
                    cflags = (1 if c["rx"] is not None else 0) | ((nm_idx & 0x7F) << 1)
                    buf.append(cflags)
                    if c["rx"] is not None:
                        buf.extend(encode_uvarint(int(round(c["rx"] * 1000.0))))

            s_list = t["s"]
            buf.append(len(s_list) & 0xFF)
            for sec in s_list:
                buf.extend(struct.pack("<H", sec["az"] & 0xFFFF))
                sflags = 0
                if sec["bw"] is not None:
                    sflags |= 1 << 0
                if sec["h"] is not None:
                    sflags |= 1 << 1
                if sec["t"] is not None:
                    sflags |= 1 << 2
                if sec["g"] is not None:
                    sflags |= 1 << 3
                if sec["p"] is not None:
                    sflags |= 1 << 4
                if sec["r"] is not None:
                    sflags |= 1 << 5
                if sec["a"] is not None:
                    sflags |= 1 << 6
                buf.append(sflags)
                if sec["bw"] is not None:
                    buf.extend(encode_uvarint(int(round(sec["bw"] * 10.0))))
                if sec["h"] is not None:
                    buf.extend(encode_uvarint(int(round(sec["h"] * 10.0))))
                if sec["t"] is not None:
                    buf.extend(encode_svarint(int(round(sec["t"] * 10.0))))
                if sec["g"] is not None:
                    buf.extend(encode_uvarint(int(round(sec["g"] * 10.0))))
                if sec["p"] is not None:
                    buf.extend(encode_uvarint(int(round(sec["p"] * 10.0))))
                if sec["r"] is not None:
                    buf.extend(encode_uvarint(rrus.index[sec["r"]]))
                if sec["a"] is not None:
                    buf.extend(encode_uvarint(ants.index[sec["a"]]))
                sbands = sec["b"]
                buf.append(len(sbands) & 0xFF)
                for sb in sbands:
                    buf.extend(encode_uvarint(bands.index[sb]))

    # Optional backwards-compatible SEI metadata trailer (`SEIX1\0` v2).
    # Existing ANATEL1 v2 readers stop after the `siteCount`-th site and ignore trailing bytes.
    sei_entries = [s for s in ordered if s.get("is_sei")]
    if sei_entries:
        buf.extend(SEI_TRAILER_MAGIC)
        buf.append(SEI_TRAILER_VERSION)
        buf.extend(encode_uvarint(len(sei_entries)))
        prev_sei_id = 0
        for s in sei_entries:
            sid = s["id"]
            buf.extend(encode_uvarint(sid - prev_sei_id))
            prev_sei_id = sid
            buf.append(int(s.get("sei_kind", 1)) & 0xFF)
            upgraded_csv = ",".join(s.get("sei_upgraded_bands") or ())
            for s_val in (
                s.get("indicative_name") or "",
                s.get("sei_protocol") or "",
                s.get("sei_date") or "",
                upgraded_csv,
            ):
                b = s_val.encode("utf-8")
                buf.extend(encode_uvarint(len(b)))
                buf.extend(b)

    return bytes(buf)


def parse_uf_drop_overrides(raw: str) -> Dict[str, int]:
    """Parses comma-separated per-UF drop threshold overrides, e.g. 'SP=1000,MG=500'."""
    overrides: Dict[str, int] = {}
    if not raw:
        return overrides
    for part in raw.split(","):
        item = part.strip()
        if not item:
            continue
        if "=" not in item:
            raise ValueError(f"Invalid --max-uf-drop-override entry '{item}' (expected UF=COUNT)")
        uf_raw, count_raw = item.split("=", 1)
        uf = uf_raw.strip().upper()
        if len(uf) != 2 or not uf.isalpha():
            raise ValueError(f"Invalid UF '{uf_raw}' in --max-uf-drop-override")
        try:
            threshold = int(count_raw.strip())
        except ValueError as exc:
            raise ValueError(f"Invalid threshold '{count_raw}' for {uf} in --max-uf-drop-override") from exc
        if threshold < 0:
            raise ValueError(f"Threshold for {uf} must be >= 0, got {threshold}")
        overrides[uf] = threshold
    return overrides


def find_suspicious_uf_drops(
    uf_counts: Dict[str, int],
    prev_uf_counts: Dict[str, int],
    default_max_drop: int,
    overrides: Optional[Dict[str, int]] = None,
) -> List[Tuple[str, int, int, int, int]]:
    """Returns [(uf, prev_cnt, new_cnt, drop, threshold)] for UFs meeting/exceeding their drop limit."""
    ov = overrides or {}
    drops: List[Tuple[str, int, int, int, int]] = []
    for uf, new_cnt in sorted(uf_counts.items()):
        prev_cnt = prev_uf_counts.get(uf)
        if prev_cnt is None:
            continue
        threshold = ov.get(uf, default_max_drop)
        if threshold > 0 and (prev_cnt - new_cnt) >= threshold:
            drops.append((uf, prev_cnt, new_cnt, prev_cnt - new_cnt, threshold))
    return drops


def main() -> int:
    parser = argparse.ArgumentParser(description="Build compressed Anatel binary cache for Efira")
    parser.add_argument("--out-dir", type=Path, default=Path("dist"), help="Output directory")
    parser.add_argument("--ufs", nargs="*", default=ALL_UFS, help="UFs to fetch (default: all 27)")
    parser.add_argument("--parse-workers", type=int, default=os.cpu_count() or 4, help="Parallel CSV parsing workers")
    parser.add_argument("--retries", type=int, default=5, help="Retries per UF on transient errors")
    parser.add_argument("--min-sites", type=int, default=50000, help="Minimum expected total site count")
    parser.add_argument("--max-uf-drop", type=int, default=200, help="Abort if any UF drops by >= this many sites vs previous manifest")
    parser.add_argument(
        "--max-uf-drop-override",
        type=str,
        default="",
        help="Comma-separated per-UF drop threshold overrides, e.g. 'SP=1000,MG=400'",
    )
    parser.add_argument(
        "--prev-manifest-url",
        type=str,
        default="https://github.com/amorim/efira/releases/download/anatel-data/anatel-manifest.json",
        help="Previous anatel-manifest.json URL for per-UF drop validation (empty to disable)",
    )
    parser.add_argument("--preset", type=int, default=6, help="XZ compression preset (0..9)")
    parser.add_argument(
        "--equipments",
        type=Path,
        default=Path(__file__).resolve().parent / "data" / "equipments.json",
        help="Path to equipments.json to bundle inside the binary cache",
    )
    parser.add_argument("--no-sei", action="store_true", help="Disable fetching and merging SEI pending cell sites")
    parser.add_argument(
        "--sei-prev-cache-url",
        type=str,
        default="https://github.com/amorim/efira/releases/download/anatel-data/sei-cache.json.xz",
        help="Previous sei-cache.json.xz URL for incremental SEI updates (empty to disable remote fetch)",
    )
    parser.add_argument("--sei-prev-cache", type=Path, default=None, help="Local previous sei-cache.json.xz path")
    parser.add_argument("--sei-backfill-days", type=int, default=365, help="Initial SEI backfill window in days when no prior cache exists")
    parser.add_argument("--sei-force-backfill", action="store_true", help="Ignore previous SEI cache and re-run full backfill")
    parser.add_argument("--sei-workers", type=int, default=12, help="Concurrent HTTP workers for SEI fetching")
    parser.add_argument("--sei-max-pages", type=int, default=0, help="Optional cap on SEI search pages (0 = unlimited)")
    parser.add_argument("--strict-sei", action="store_true", help="Abort build if SEI update fails (default: fall back to prior SEI cache)")
    args = parser.parse_args()

    t0 = time.time()
    uf_drop_overrides = parse_uf_drop_overrides(args.max_uf_drop_override)
    prev_uf_counts = fetch_previous_uf_counts(args.prev_manifest_url)
    if prev_uf_counts:
        print(f"[check] Loaded previous manifest baseline ({sum(prev_uf_counts.values())} sites across {len(prev_uf_counts)} UFs)", flush=True)

    all_sites: List[dict] = []
    uf_counts: Dict[str, int] = {}
    failed_ufs: Dict[str, str] = {}

    # Download strictly one UF at a time (gentle on Anatel's server), while offloading
    # CPU-heavy CSV parsing to a multi-process pool in parallel.
    with tempfile.TemporaryDirectory(prefix="anatel_dl_") as tmp_name, \
            concurrent.futures.ProcessPoolExecutor(max_workers=max(1, args.parse_workers)) as pool:
        tmp_dir = Path(tmp_name)
        parse_futures: Dict[concurrent.futures.Future, str] = {}

        for uf in args.ufs:
            try:
                zip_path, zip_size = download_uf_zip(uf, tmp_dir, args.retries)
                fut = pool.submit(parse_uf_zip_file, uf, str(zip_path), zip_size)
                parse_futures[fut] = uf
            except Exception as e:
                failed_ufs[uf] = str(e)

        for fut in concurrent.futures.as_completed(parse_futures):
            uf = parse_futures[fut]
            try:
                _, sites = fut.result()
                uf_counts[uf] = len(sites)
                all_sites.extend(sites)
            except Exception as e:
                failed_ufs[uf] = str(e)

    if failed_ufs or len(uf_counts) != len(args.ufs):
        print(
            f"ERROR: Aborting cache publish — {len(failed_ufs)} UF(s) failed after {args.retries} retries: "
            + ", ".join(f"{k} ({v})" for k, v in sorted(failed_ufs.items())),
            file=sys.stderr,
        )
        return 1

    zero_ufs = [uf for uf, cnt in uf_counts.items() if cnt <= 0]
    if zero_ufs:
        print(f"ERROR: Aborting cache publish — 0 sites parsed for UFs: {', '.join(sorted(zero_ufs))}", file=sys.stderr)
        return 1

    if prev_uf_counts and (args.max_uf_drop > 0 or uf_drop_overrides):
        drops = find_suspicious_uf_drops(uf_counts, prev_uf_counts, args.max_uf_drop, uf_drop_overrides)
        if drops:
            print(
                "ERROR: Aborting cache publish — suspicious site drop detected (likely incomplete Anatel CSV):",
                file=sys.stderr,
            )
            for uf, prev_cnt, new_cnt, diff, threshold in drops:
                print(f"  - {uf}: {prev_cnt} -> {new_cnt} (-{diff} sites, limit {threshold})", file=sys.stderr)
            return 1

    unique_lic_ids = {s["id"] for s in all_sites}
    print(f"Total unique Licenciamento sites: {len(unique_lic_ids)} across {len(uf_counts)} UFs in {time.time() - t0:.1f}s", flush=True)

    if len(unique_lic_ids) < args.min_sites:
        print(f"ERROR: site count {len(unique_lic_ids)} < minimum {args.min_sites}", file=sys.stderr)
        return 1

    args.out_dir.mkdir(parents=True, exist_ok=True)

    # Fetch / incrementally update SEI pending cell sites and reconcile against Licenciamento
    pending_sei_sites: List[dict] = []
    sei_graduated = 0
    sei_upgraded = 0
    sei_high_water_date = ""
    if not args.no_sei:
        import sei_fetcher

        prev_sei_cache: Optional[dict] = None
        if not args.sei_force_backfill:
            if args.sei_prev_cache and args.sei_prev_cache.is_file():
                prev_sei_cache = sei_fetcher.load_sei_cache_file(args.sei_prev_cache)
            elif args.sei_prev_cache_url:
                prev_sei_cache = sei_fetcher.fetch_sei_cache_url(args.sei_prev_cache_url)

        sei_cache_obj: Optional[dict] = None
        sei_store: Optional[sei_fetcher.SeiSiteStore] = None
        try:
            sei_cache_obj, sei_store, _sei_stats = sei_fetcher.update_sei_cache(
                prev_cache=prev_sei_cache,
                backfill_days=args.sei_backfill_days,
                workers=args.sei_workers,
                retries=min(args.retries, 4),
                max_pages=args.sei_max_pages,
            )
        except Exception as e:
            if args.strict_sei:
                print(f"ERROR: SEI update failed (--strict-sei): {e}", file=sys.stderr)
                return 1
            print(f"[sei] WARN: SEI update failed ({e}); falling back to previous SEI cache", file=sys.stderr, flush=True)
            if prev_sei_cache is not None:
                sei_cache_obj = prev_sei_cache
                sei_store = sei_fetcher.SeiSiteStore(prev_sei_cache.get("sites", []))

        if sei_store is not None and sei_cache_obj is not None:
            pending_sei_sites, sei_graduated, sei_upgraded = sei_fetcher.reconcile_sei_with_licenciamento(
                sei_store, all_sites, prune_matched=True
            )
            sei_cache_obj["sites"] = list(sei_store.sites.values())
            sei_high_water_date = str(sei_cache_obj.get("highWaterDate", ""))
            sei_out_path = args.out_dir / "sei-cache.json.xz"
            sei_size = sei_fetcher.save_sei_cache_file(sei_out_path, sei_cache_obj, preset=args.preset)
            print(
                f"[sei] Reconciled: {len(pending_sei_sites)} new SEI sites, {sei_upgraded} Licenciamento upgrades, "
                f"{sei_graduated} graduated; saved {sei_out_path} ({sei_size / 1024:.1f} KB)",
                flush=True,
            )

    combined_sites = all_sites + pending_sei_sites
    unique_ids = {s["id"] for s in combined_sites}

    equipments = load_equipments(args.equipments)
    print(f"[equipments] Bundling {len(equipments)} equipment records from {args.equipments}", flush=True)

    generated_at = int(time.time())
    raw_bin = encode_binary(combined_sites, generated_at, equipments=equipments)
    compressed = lzma.compress(raw_bin, format=lzma.FORMAT_XZ, preset=args.preset)
    sha256 = hashlib.sha256(compressed).hexdigest()

    bin_name = "anatel-sites.bin.xz"
    bin_path = args.out_dir / bin_name
    bin_path.write_bytes(compressed)

    manifest = {
        "formatVersion": FORMAT_VERSION,
        "generatedAt": generated_at,
        "siteCount": len(unique_ids),
        "licenciamentoSiteCount": len(unique_lic_ids),
        "seiSiteCount": len(pending_sei_sites),
        "seiUpgradedSiteCount": sei_upgraded,
        "seiGraduatedCount": sei_graduated,
        "seiHighWaterDate": sei_high_water_date,
        "equipmentCount": len(equipments),
        "ufCount": len(uf_counts),
        "ufCounts": dict(sorted(uf_counts.items())),
        "file": bin_name,
        "size": len(compressed),
        "uncompressedSize": len(raw_bin),
        "sha256": sha256,
    }
    manifest_path = args.out_dir / "anatel-manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

    print(
        f"Wrote {bin_path} ({len(compressed) / 1048576:.2f} MB compressed, "
        f"{len(raw_bin) / 1048576:.2f} MB raw, sha256={sha256[:12]}…)",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
