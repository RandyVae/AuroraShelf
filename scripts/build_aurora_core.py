#!/usr/bin/env python3
"""
Builds AuroraCore (Rust + UniFFI + QuickJS) for Android (3 ABIs, 16 KB ELF aligned)
and iOS (device + simulator XCFramework), and emits Kotlin & Swift bindings.

Usage:
  python3 scripts/build_aurora_core.py --host
  python3 scripts/build_aurora_core.py --android
  python3 scripts/build_aurora_core.py --ios
  python3 scripts/build_aurora_core.py --all
"""
from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORE_DIR = ROOT / "core"
MANIFEST = CORE_DIR / "Cargo.toml"
TARGET_DIR = ROOT / "build.nosync" / "rust-target"

NDK_HOME = Path(os.environ.get("ANDROID_NDK_HOME", "/opt/homebrew/share/android-commandlinetools/ndk/28.2.13676358"))
NDK_BIN = NDK_HOME / "toolchains" / "llvm" / "prebuilt" / "darwin-x86_64" / "bin"

ANDROID_TARGETS = [
    ("aarch64-linux-android", "arm64-v8a", "aarch64-linux-android26-clang", True),
    ("armv7-linux-androideabi", "armeabi-v7a", "armv7a-linux-androideabi26-clang", False),
    ("x86_64-linux-android", "x86_64", "x86_64-linux-android26-clang", True),
]

IOS_TARGETS = [
    "aarch64-apple-ios",
    "aarch64-apple-ios-sim",
]

JNI_LIBS_DIR = ROOT / "app" / "src" / "main" / "jniLibs"
KOTLIN_OUT_DIR = ROOT / "app" / "src" / "main" / "java" / "com" / "aurorashelf" / "core" / "generated"
SWIFT_OUT_DIR = ROOT / "ios" / "AuroraShelf" / "Core" / "Generated"
XCFRAMEWORK_OUT = ROOT / "ios" / "Frameworks" / "AuroraCore.xcframework"


def cargo_env() -> dict[str, str]:
    env = os.environ.copy()
    cargo_bin = str(Path.home() / ".cargo" / "bin")
    if cargo_bin not in env.get("PATH", ""):
        env["PATH"] = f"{cargo_bin}:{env.get('PATH', '')}"
    env["CARGO_TARGET_DIR"] = str(TARGET_DIR)
    return env


def run(cmd: list[str], env: dict[str, str] | None = None, cwd: Path | None = None) -> None:
    print(f"+ {' '.join(cmd)}")
    subprocess.run(cmd, env=env or cargo_env(), cwd=str(cwd or CORE_DIR), check=True)


def verify_16k_alignment(so_path: Path) -> None:
    readelf = NDK_BIN / "llvm-readelf"
    proc = subprocess.run([str(readelf), "-l", str(so_path)], capture_output=True, text=True, check=True)
    aligns = []
    for line in proc.stdout.splitlines():
        stripped = line.strip()
        if stripped.startswith("LOAD "):
            parts = stripped.split()
            aligns.append(parts[-1])
        elif stripped.startswith("0x") and len(stripped.split()) == 4:
            aligns.append(stripped.split()[-1])
    bad = [a for a in aligns if a not in ("0x4000", "0x10000")]
    if not aligns or bad:
        raise RuntimeError(f"16 KB ELF alignment check FAILED for {so_path}: LOAD alignments={aligns}")
    print(f"[PASS] 16 KB ELF alignment verified for {so_path.name}: {sorted(set(aligns))}")


def build_host_and_bindgen_lib() -> Path:
    run(["cargo", "build", "--manifest-path", str(MANIFEST), "-p", "aurora-ffi", "--release"])
    dylib = TARGET_DIR / "release" / "libaurora_core.dylib"
    if not dylib.exists():
        raise FileNotFoundError(f"Expected host library at {dylib}")
    return dylib


def build_android(include_x86_64: bool = False) -> None:
    if not NDK_BIN.exists():
        raise FileNotFoundError(f"Android NDK LLVM bin not found: {NDK_BIN}")
    host_dylib = build_host_and_bindgen_lib()

    if KOTLIN_OUT_DIR.exists():
        shutil.rmtree(KOTLIN_OUT_DIR)
    KOTLIN_OUT_DIR.mkdir(parents=True, exist_ok=True)
    run([
        "cargo", "run", "--manifest-path", str(MANIFEST), "-p", "aurora-ffi", "--bin", "uniffi-bindgen",
        "--", "generate", "--library", str(host_dylib), "--language", "kotlin",
        "--config", str(CORE_DIR / "aurora-ffi" / "uniffi.toml"),
        "--out-dir", str(KOTLIN_OUT_DIR),
    ])

    selected_targets = [
        t for t in ANDROID_TARGETS if include_x86_64 or t[1] != "x86_64"
    ]
    if not include_x86_64:
        stale_x86_64 = JNI_LIBS_DIR / "x86_64"
        if stale_x86_64.exists():
            shutil.rmtree(stale_x86_64)
            print("[OK] Removed stale app/src/main/jniLibs/x86_64/")

    for triple, abi, clang_name, check_16k in selected_targets:
        env = cargo_env()
        clang = str(NDK_BIN / clang_name)
        ar = str(NDK_BIN / "llvm-ar")
        env_key = triple.upper().replace("-", "_")
        env[f"CC_{triple}"] = clang
        env[f"AR_{triple}"] = ar
        env[f"CARGO_TARGET_{env_key}_LINKER"] = clang
        env[f"CARGO_TARGET_{env_key}_AR"] = ar
        env["BINDGEN_EXTRA_CLANG_ARGS"] = f"--sysroot={NDK_BIN.parent / 'sysroot'}"
        if check_16k:
            env["RUSTFLAGS"] = "-C link-arg=-Wl,-z,max-page-size=16384"
        run(["cargo", "build", "--manifest-path", str(MANIFEST), "-p", "aurora-ffi", "--release", "--target", triple], env=env)

        src_so = TARGET_DIR / triple / "release" / "libaurora_core.so"
        dst_dir = JNI_LIBS_DIR / abi
        dst_dir.mkdir(parents=True, exist_ok=True)
        dst_so = dst_dir / "libaurora_core.so"
        shutil.copy2(src_so, dst_so)
        if check_16k:
            verify_16k_alignment(dst_so)
        size_mb = dst_so.stat().st_size / (1024 * 1024)
        print(f"[OK] Android {abi}: {dst_so.relative_to(ROOT)} ({size_mb:.2f} MiB)")


def build_ios() -> None:
    host_dylib = build_host_and_bindgen_lib()
    if SWIFT_OUT_DIR.exists():
        shutil.rmtree(SWIFT_OUT_DIR)
    SWIFT_OUT_DIR.mkdir(parents=True, exist_ok=True)

    header_staging = TARGET_DIR / "ios-headers"
    if header_staging.exists():
        shutil.rmtree(header_staging)
    header_staging.mkdir(parents=True, exist_ok=True)

    run([
        "cargo", "run", "--manifest-path", str(MANIFEST), "-p", "aurora-ffi", "--bin", "uniffi-bindgen",
        "--", "generate", "--library", str(host_dylib), "--language", "swift",
        "--out-dir", str(SWIFT_OUT_DIR),
    ])

    for f in list(SWIFT_OUT_DIR.glob("*.h")) + list(SWIFT_OUT_DIR.glob("*.modulemap")):
        shutil.copy2(f, header_staging / f.name)
        f.unlink()
    # Rename modulemap to standard module.modulemap inside headers dir
    for mm in list(header_staging.glob("*.modulemap")):
        mm.rename(header_staging / "module.modulemap")

    env = cargo_env()
    env["IPHONEOS_DEPLOYMENT_TARGET"] = "26.0"
    for triple in IOS_TARGETS:
        run(["cargo", "build", "--manifest-path", str(MANIFEST), "-p", "aurora-ffi", "--release", "--target", triple], env=env)

    device_lib = TARGET_DIR / "aarch64-apple-ios" / "release" / "libaurora_core.a"
    sim_lib = TARGET_DIR / "aarch64-apple-ios-sim" / "release" / "libaurora_core.a"
    if XCFRAMEWORK_OUT.exists():
        shutil.rmtree(XCFRAMEWORK_OUT)
    XCFRAMEWORK_OUT.parent.mkdir(parents=True, exist_ok=True)
    run([
        "xcodebuild", "-create-xcframework",
        "-library", str(device_lib), "-headers", str(header_staging),
        "-library", str(sim_lib), "-headers", str(header_staging),
        "-output", str(XCFRAMEWORK_OUT),
    ])
    for label, p in [("device", device_lib), ("sim", sim_lib)]:
        print(f"[OK] iOS {label}: {p.stat().st_size / (1024 * 1024):.2f} MiB")
    print(f"[OK] XCFramework: {XCFRAMEWORK_OUT.relative_to(ROOT)}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", action="store_true")
    parser.add_argument("--android", action="store_true")
    parser.add_argument("--ios", action="store_true")
    parser.add_argument("--all", action="store_true")
    parser.add_argument("--include-x86-64", action="store_true")
    args = parser.parse_args()
    if args.host:
        build_host_and_bindgen_lib()
    if args.android or args.all:
        build_android(include_x86_64=args.include_x86_64)
    if args.ios or args.all:
        build_ios()
    if not (args.host or args.android or args.ios or args.all):
        parser.print_help()
        sys.exit(1)


if __name__ == "__main__":
    main()
