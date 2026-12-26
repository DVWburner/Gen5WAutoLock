#!/usr/bin/env python3
"""Build tools/diagnostics/gen5w-bcm-diag-USB.zip (read-only BCM & AutoLock USB diagnostic)."""
from __future__ import annotations

import os
import shutil
import subprocess
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
DIAG_DIR = ROOT / "tools" / "diagnostics"
SRC_DIR = DIAG_DIR / "src"
TMP_BUILD = ROOT / "build" / "bcm_diag_tmp"

SDK = Path(os.environ.get("ANDROID_HOME") or os.path.join(os.environ["LOCALAPPDATA"], "Android", "Sdk"))
BT = SDK / "build-tools" / "36.0.0"
ANDROID_JAR = SDK / "platforms" / "android-36" / "android.jar"


def run(cmd: list[str]) -> None:
    print("+", " ".join(cmd))
    subprocess.run(cmd, check=True)


def normalize_lf(path: Path) -> bytes:
    return path.read_bytes().replace(b"\r\n", b"\n").replace(b"\r", b"\n")


def main() -> None:
    if not ANDROID_JAR.is_file():
        raise SystemExit(f"Missing android.jar at {ANDROID_JAR}")

    if TMP_BUILD.exists():
        shutil.rmtree(TMP_BUILD)
    (TMP_BUILD / "classes").mkdir(parents=True)
    (TMP_BUILD / "dex").mkdir(parents=True)

    run([
        "javac", "--release", "8", "-Xlint:-options", "-nowarn",
        "-cp", str(ANDROID_JAR),
        "-d", str(TMP_BUILD / "classes"),
        str(SRC_DIR / "BcmDiagProbe.java"),
    ])

    class_files = [str(p) for p in (TMP_BUILD / "classes").rglob("*.class")]
    run([
        str(BT / "d8.bat"), "--release", "--min-api", "19",
        "--lib", str(ANDROID_JAR),
        "--output", str(TMP_BUILD / "dex"),
        *class_files,
    ])

    probe_jar = TMP_BUILD / "bcm_diag_probe.jar"
    with zipfile.ZipFile(probe_jar, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.write(TMP_BUILD / "dex" / "classes.dex", "classes.dex")

    nemesis_bytes = normalize_lf(SRC_DIR / "NEMESIS.data")
    script_bytes = normalize_lf(SRC_DIR / "bcm_diag.sh")
    (SRC_DIR / "NEMESIS.data").write_bytes(nemesis_bytes)
    (SRC_DIR / "bcm_diag.sh").write_bytes(script_bytes)

    usb_zip = DIAG_DIR / "gen5w-bcm-diag-USB.zip"
    with zipfile.ZipFile(usb_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zi_nem = zipfile.ZipInfo("NEMESIS.data")
        zi_nem.external_attr = (0o100000 | 0o644) << 16
        zf.writestr(zi_nem, nemesis_bytes, compress_type=zipfile.ZIP_DEFLATED)

        zi_sh = zipfile.ZipInfo("bcm_diag.sh")
        zi_sh.external_attr = (0o100000 | 0o755) << 16
        zf.writestr(zi_sh, script_bytes, compress_type=zipfile.ZIP_DEFLATED)

        zi_jar = zipfile.ZipInfo("bcm_diag_probe.jar")
        zi_jar.external_attr = (0o100000 | 0o644) << 16
        zf.writestr(zi_jar, probe_jar.read_bytes(), compress_type=zipfile.ZIP_DEFLATED)

    shutil.rmtree(TMP_BUILD)
    print(f"Built {usb_zip} ({usb_zip.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
