"""准备内置运行环境：把 Android arm64 的 JRE 打成 assets/jre.zip，
再把自检类编成 probe.jar，最后用 NDK 编出 libmclitejvm.so。

用法：python 准备运行环境.py
依赖：.build/jre17b.tar.xz（Pojav 的 Android arm64 JRE）、.build/ndk/android-ndk-r27c
"""
from __future__ import annotations

import lzma
import os
import shutil
import struct
import subprocess
import sys
import tarfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / ".build"
TARBALL = BUILD / "jre17b.tar.xz"
JRE_DIR = BUILD / "jre17"
ASSETS = ROOT / "android" / "assets"
JNI_DIR = ROOT / "android" / "jniLibs" / "arm64-v8a"
NDK = BUILD / "android-ndk-r27c"
JDK = Path("D:/战雷/.tools/jdk-21.0.13+9")

# 打 JRE 时丢掉的东西（不影响运行，能省十几 MB）
SKIP_PREFIX = ("legal/", "man/", "demo/", "sample/")
SKIP_FILE = ("src.zip", "LICENSE", "ASSEMBLY_EXCEPTION", "THIRDPARTYLICENSEREADME.txt")


def step(t: str) -> None:
    print(f"\n[{t}]")


def is_elf_arm64(path: Path) -> bool:
    with open(path, "rb") as f:
        head = f.read(20)
    if len(head) < 20 or head[:4] != b"\x7fELF":
        return False
    return struct.unpack("<H", head[18:20])[0] == 0xB7  # EM_AARCH64


def extract_jre() -> None:
    step("1/4 解压 JRE")
    if JRE_DIR.exists():
        shutil.rmtree(JRE_DIR)
    JRE_DIR.mkdir(parents=True)
    n = 0
    with lzma.open(TARBALL) as f, tarfile.open(fileobj=f) as t:
        for m in t.getmembers():
            name = m.name
            while name.startswith("./"):
                name = name[2:]
            if not name or name == ".":
                continue
            if name.startswith(SKIP_PREFIX) or name.endswith(SKIP_FILE):
                continue
            m.name = name
            t.extract(m, JRE_DIR)
            n += 1
    size = sum(p.stat().st_size for p in JRE_DIR.rglob("*") if p.is_file())
    print(f"    {n} 个文件，{size / 1048576:.1f} MB")

    libjvm = JRE_DIR / "lib" / "server" / "libjvm.so"
    if not libjvm.is_file():
        raise SystemExit("JRE 里没有 lib/server/libjvm.so，包不对")
    if not is_elf_arm64(libjvm):
        raise SystemExit("libjvm.so 不是 arm64 ELF，包不对")
    print(f"    libjvm.so 校验通过（arm64 ELF，{libjvm.stat().st_size / 1048576:.1f} MB）")


def pack_jre() -> None:
    step("2/4 打包 assets/jre.zip")
    out = ASSETS / "jre.zip"
    ASSETS.mkdir(parents=True, exist_ok=True)
    files = [p for p in JRE_DIR.rglob("*") if p.is_file()]
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for p in files:
            z.write(p, str(p.relative_to(JRE_DIR)).replace("\\", "/"))
    print(f"    {out.name}: {len(files)} 个文件，{out.stat().st_size / 1048576:.1f} MB")


def build_probe() -> None:
    step("3/4 编译自检类 probe.jar")
    src = ROOT / "android" / "probe" / "org" / "mclite" / "Probe.java"
    cls = BUILD / "probe_classes"
    if cls.exists():
        shutil.rmtree(cls)
    cls.mkdir(parents=True)
    javac = JDK / "bin" / "javac.exe"
    jar = JDK / "bin" / "jar.exe"
    subprocess.run([str(javac), "-encoding", "UTF-8", "-source", "8", "-target", "8",
                    "-nowarn", "-d", str(cls), str(src)], check=True)
    out = ASSETS / "probe.jar"
    if out.exists():
        out.unlink()
    subprocess.run([str(jar), "cf", str(out), "-C", str(cls), "."], check=True)
    print(f"    {out.name}: {out.stat().st_size} 字节")


def build_native() -> None:
    step("4/4 编译 libmclitejvm.so（NDK）")
    if not NDK.is_dir():
        raise SystemExit(f"NDK 不在 {NDK}")
    clang = NDK / "toolchains" / "llvm" / "prebuilt" / "windows-x86_64" / "bin" / \
        "aarch64-linux-android24-clang.cmd"
    if not clang.is_file():
        raise SystemExit(f"找不到 clang：{clang}")
    JNI_DIR.mkdir(parents=True, exist_ok=True)
    out = JNI_DIR / "libmclitejvm.so"
    cmd = [str(clang), "--target=aarch64-linux-android24", "-shared", "-fPIC",
           "-O2", "-Wall", "-Wno-unused-parameter",
           "-o", str(out), str(ROOT / "android" / "cpp" / "jvm_launcher.c"),
           "-llog", "-ldl"]
    print("    $ " + " ".join(cmd))
    p = subprocess.run(cmd, capture_output=True)
    msg = (p.stdout + p.stderr).decode("utf-8", "replace").strip()
    if p.returncode != 0:
        print(msg)
        raise SystemExit("编译失败")
    if msg:
        print(msg)
    print(f"    {out.name}: {out.stat().st_size / 1024:.0f} KB")
    if not is_elf_arm64(out):
        raise SystemExit("产出的 .so 不是 arm64 ELF")


def main() -> None:
    print(f"JRE 包: {TARBALL}")
    if not TARBALL.is_file():
        raise SystemExit("缺少 JRE 压缩包")
    extract_jre()
    pack_jre()
    build_probe()
    build_native()
    print("\n完成。接下来运行 python 打包APK.py")


if __name__ == "__main__":
    sys.exit(main())
