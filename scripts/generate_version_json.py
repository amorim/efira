#!/usr/bin/env python3
"""
Generates Efira Updater-compatible `version.json` for a GitHub Release APK.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import re
import subprocess
from pathlib import Path


def git_output(*args: str) -> str:
    return subprocess.check_output(["git", *args], text=True).strip()


def read_version_label(gradle_file: Path) -> str:
    text = gradle_file.read_text(encoding="utf-8")
    m = re.search(r'val\s+versionLabel\s*=\s*"([^"]+)"', text)
    return m.group(1) if m else "1.0"


def read_snapshot_build(version_props: Path) -> int:
    if not version_props.is_file():
        return 0
    for line in version_props.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped.startswith("#") or "=" not in stripped:
            continue
        k, v = stripped.split("=", 1)
        if k.strip() == "build" and v.strip().isdigit():
            return int(v.strip())
    return 0


def read_apk_version_code(apk_path: Path) -> int | None:
    """Optionally cross-checks versionCode directly from the built APK via aapt2 if available."""
    import os
    import shutil

    aapt2 = shutil.which("aapt2")
    if not aapt2:
        android_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if android_home:
            bt_dir = Path(android_home) / "build-tools"
            if bt_dir.is_dir():
                cands = sorted(bt_dir.glob("*/aapt2*"))
                if cands:
                    aapt2 = str(cands[-1])
    if not aapt2:
        return None
    try:
        out = subprocess.check_output([aapt2, "dump", "badging", str(apk_path)], text=True, stderr=subprocess.DEVNULL)
        m = re.search(r"versionCode='(\d+)'", out)
        return int(m.group(1)) if m else None
    except Exception:
        return None


def recent_notes(limit: int = 12) -> list[str]:
    try:
        prev_tag = git_output("describe", "--tags", "--abbrev=0", "--match", "v*", "HEAD~1")
        rev_range = f"{prev_tag}..HEAD"
    except subprocess.CalledProcessError:
        rev_range = f"-n {limit}"
    try:
        if rev_range.startswith("-n"):
            raw = git_output("log", "-n", str(limit), "--no-merges", "--pretty=format:%s")
        else:
            raw = git_output("log", rev_range, "--no-merges", "--pretty=format:%s")
        notes = [line.strip() for line in raw.splitlines() if line.strip()][:limit]
        return notes or ["Release build"]
    except subprocess.CalledProcessError:
        return ["Release build"]


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate version.json for Efira Updater")
    parser.add_argument("--apk", type=Path, required=True, help="Path to signed release APK")
    parser.add_argument("--out", type=Path, default=Path("version.json"), help="Output version.json path")
    parser.add_argument("--gradle", type=Path, default=Path("android/app/build.gradle.kts"))
    parser.add_argument("--version-properties", type=Path, default=Path("android/version.properties"))
    parser.add_argument("--min-sdk", type=int, default=28)
    args = parser.parse_args()

    apk_bytes = args.apk.read_bytes()
    sha256 = hashlib.sha256(apk_bytes).hexdigest()
    computed_code = read_snapshot_build(args.version_properties) + int(git_output("rev-list", "--count", "HEAD"))
    apk_code = read_apk_version_code(args.apk)
    if apk_code is not None and apk_code != computed_code:
        print(
            f"WARN: APK versionCode ({apk_code}) != computed ({computed_code}); using APK versionCode so updater matches.",
            flush=True,
        )
    version_code = apk_code if apk_code is not None else computed_code
    version_name = f"{read_version_label(args.gradle)}-anatel"
    today = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d")

    manifest = {
        "versionCode": version_code,
        "versionName": version_name,
        "file": args.apk.name,
        "size": len(apk_bytes),
        "sha256": sha256,
        "minSdk": args.min_sdk,
        "changes": [
            {
                "code": version_code,
                "name": version_name,
                "date": today,
                "notes": recent_notes(),
            }
        ],
    }

    args.out.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {args.out}: code={version_code}, name={version_name}, file={args.apk.name}, size={len(apk_bytes)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
