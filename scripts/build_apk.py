#!/usr/bin/env python3
"""Compile packages/gen5w.autolock/app_src into Standard and GitHub-only Timer APKs (API 19, v1 signed)."""
from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PKG_DIR = ROOT / "packages" / "gen5w.autolock"
APP_SRC = PKG_DIR / "app_src"
STD_BUILD_DIR = ROOT / "build" / "gen5w_autolock"
TIMER_BUILD_DIR = ROOT / "build" / "gen5w_autolock_timer"
STD_OUT_APK = PKG_DIR / "app" / "Gen5WAutoLock.apk"
TIMER_OUT_APK = TIMER_BUILD_DIR / "Gen5WAutoLock-timer.apk"

SDK = Path(os.environ.get("ANDROID_HOME") or os.path.join(os.environ["LOCALAPPDATA"], "Android", "Sdk"))
BT = SDK / "build-tools" / "36.0.0"
ANDROID_JAR = SDK / "platforms" / "android-36" / "android.jar"


def run(cmd: list[str]) -> None:
    print("+", " ".join(cmd))
    subprocess.run(cmd, check=True)


def read_manifest_version_name() -> str:
    txt = (APP_SRC / "AndroidManifest.xml").read_text(encoding="utf-8")
    m = re.search(r'android:versionName="([^"]+)"', txt)
    return m.group(1) if m else "1.0.0"


def ensure_keystore() -> Path:
    keystore = ROOT / "build" / "debug.p12"
    keystore.parent.mkdir(parents=True, exist_ok=True)
    if not keystore.is_file():
        run([
            "keytool", "-genkeypair",
            "-keystore", str(keystore),
            "-storetype", "pkcs12",
            "-storepass", "android",
            "-keypass", "android",
            "-alias", "gen5w",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "10000",
            "-dname", "CN=Gen5W AutoLock",
        ])
    return keystore


def build_variant(timer_enabled: bool) -> None:
    build_dir = TIMER_BUILD_DIR if timer_enabled else STD_BUILD_DIR
    out_apk = TIMER_OUT_APK if timer_enabled else STD_OUT_APK
    ver_name = read_manifest_version_name()

    if build_dir.exists():
        shutil.rmtree(build_dir)
    (build_dir / "gen" / "com" / "gen5w" / "autolock").mkdir(parents=True)
    (build_dir / "classes").mkdir(parents=True)
    (build_dir / "dex").mkdir(parents=True)
    out_apk.parent.mkdir(parents=True, exist_ok=True)

    # Generate BuildVariant.java for this variant
    suffix = "-timer (GitHub Only)" if timer_enabled else ""
    bv_src = (
        "package com.gen5w.autolock;\n\n"
        "final class BuildVariant {\n"
        f"    static final boolean TIMER_FALLBACK_ENABLED = {'true' if timer_enabled else 'false'};\n"
        f'    static final String VERSION_SUFFIX = "{suffix}";\n'
        "}\n"
    )
    (build_dir / "gen" / "com" / "gen5w" / "autolock" / "BuildVariant.java").write_text(
        bv_src, encoding="utf-8"
    )

    res_zip = build_dir / "res.zip"
    base_apk = build_dir / "base.apk"
    unsigned_apk = build_dir / "unsigned.apk"
    aligned_apk = build_dir / "aligned.apk"

    # 1. Compile resources & link base APK
    run([str(BT / "aapt2.exe"), "compile", "--dir", str(APP_SRC / "res"), "-o", str(res_zip)])
    link_cmd = [
        str(BT / "aapt2.exe"), "link",
        "-I", str(ANDROID_JAR),
        "--manifest", str(APP_SRC / "AndroidManifest.xml"),
        "--min-sdk-version", "19",
        "--target-sdk-version", "19",
        "--java", str(build_dir / "gen"),
        "-o", str(base_apk),
        str(res_zip),
    ]
    if timer_enabled:
        link_cmd.extend(["--version-name", f"{ver_name}-timer"])
    run(link_cmd)

    # 2. Compile Java sources
    java_files = [str(p) for p in (APP_SRC / "java").rglob("*.java")]
    java_files += [str(p) for p in (build_dir / "gen").rglob("*.java")]
    run([
        "javac", "--release", "8", "-Xlint:-options", "-nowarn",
        "-cp", str(ANDROID_JAR),
        "-d", str(build_dir / "classes"),
        *java_files,
    ])

    # 3. Dex for API 19 (KitKat)
    class_files = [str(p) for p in (build_dir / "classes").rglob("*.class")]
    run([
        str(BT / "d8.bat"), "--release", "--min-api", "19",
        "--lib", str(ANDROID_JAR),
        "--output", str(build_dir / "dex"),
        *class_files,
    ])

    # 4. Merge classes.dex into APK
    shutil.copy2(base_apk, unsigned_apk)
    with zipfile.ZipFile(unsigned_apk, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.write(build_dir / "dex" / "classes.dex", "classes.dex")

    # 5. Zipalign
    run([str(BT / "zipalign.exe"), "-f", "4", str(unsigned_apk), str(aligned_apk)])

    # 6. Sign with v1 (JAR) signature for Android 4.4 KitKat
    keystore = ensure_keystore()
    run([
        str(BT / "apksigner.bat"), "sign",
        "--ks", str(keystore),
        "--ks-pass", "pass:android",
        "--min-sdk-version", "19",
        "--v2-signing-enabled", "false",
        "--v3-signing-enabled", "false",
        "--out", str(out_apk),
        str(aligned_apk),
    ])
    label = "TIMER (GitHub Only)" if timer_enabled else "STANDARD (Store)"
    print(f"Built [{label}] {out_apk} ({out_apk.stat().st_size} bytes)")


def main() -> None:
    if not ANDROID_JAR.is_file():
        raise SystemExit(f"Missing android.jar at {ANDROID_JAR}")

    parser = argparse.ArgumentParser(description="Build Gen5WAutoLock APK variants.")
    parser.add_argument(
        "--variant",
        choices=("standard", "timer", "all"),
        default="all",
        help="Which APK variant(s) to build (default: all).",
    )
    args = parser.parse_args()

    if args.variant in ("standard", "all"):
        build_variant(timer_enabled=False)
    if args.variant in ("timer", "all"):
        build_variant(timer_enabled=True)


if __name__ == "__main__":
    main()
