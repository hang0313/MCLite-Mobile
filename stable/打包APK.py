"""把 android/ 目录编译成可直接安装的 APK（不依赖 Gradle / Android Studio）。

链路：aapt2 compile -> aapt2 link -> javac -> d8 -> 合并 dex -> zipalign -> apksigner

注意：aapt2 / zipalign 是原生程序，Windows 下对中文路径支持不好，
所以全部用「相对路径 + 指定工作目录」调用；只有 Python 自己动文件时才用绝对路径。

用法：  python 打包APK.py
产物：  D:\\启动器手机版\\MCLite手机版.apk
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
ANDROID = ROOT / "android"
JNI_DIR = ANDROID / "jniLibs"
BT = ROOT / ".build" / "bt"
PLATFORM = ROOT / ".build" / "platform" / "android.jar"
WORK = ROOT / ".build" / "work"
OUT_APK = ROOT / "MCLite手机版.apk"
KEYSTORE = ROOT / ".build" / "debug.keystore"
# build-tools 自带的 d8（R8 8.2.2）在 JDK 21 下有 bug：遇到匿名内部类会 NPE。
# 优先用单独下载的新版 r8.jar，缺失时退回 build-tools 里的版本。
R8_JAR = ROOT / ".build" / "r8.jar"
# XZ 解压（org.tukaani:xz）：Java 运行时是 .tar.xz，Android 没有现成的解压器
XZ_JAR = ROOT / ".build" / "xz.jar"
# 桌面联调（desktop/）用的 org.json，不参与 APK 编译。
ORGJSON = ROOT / ".build" / "org.json.jar"
D8_JAR = R8_JAR if R8_JAR.exists() else BT / "lib" / "d8.jar"

JDK_CANDIDATES = [
    Path("D:/战雷/.tools/jdk-21.0.13+9"),
    Path("C:/Program Files/Java/jdk-21"),
    Path(os.environ.get("JAVA_HOME", "") or "."),
]

MIN_SDK = "24"
TARGET_SDK = "33"


# 版本号只认清单里那两行：以前脚本里另写一份常量，改版本时容易改一半，
# 出现「装上去显示旧版本、覆盖安装被拒」这种坑。这里直接读出来。
def _manifest_ver(tag: str, default: str) -> str:
    try:
        text = (ANDROID / "AndroidManifest.xml").read_text(encoding="utf-8")
    except OSError:
        return default
    m = re.search(r'android:%s="([^"]+)"' % tag, text)
    return m.group(1) if m else default


VERSION_CODE = _manifest_ver("versionCode", "1")
VERSION_NAME = _manifest_ver("versionName", "1.0")

# 相对 ROOT 的 ASCII 路径（喂给原生工具）
R_BT = ".build/bt"
R_RES = "android/res"
R_MANIFEST = "android/AndroidManifest.xml"
R_ASSETS = "android/assets"
R_JAR = ".build/platform/android.jar"
R_WORK = ".build/work"


def find_jdk() -> Path:
    for c in JDK_CANDIDATES:
        if c and (c / "bin" / "javac.exe").is_file():
            return c
    raise SystemExit("找不到 JDK（需要 javac）。请在 JDK_CANDIDATES 里补上路径。")


JDK = find_jdk()
JAVA = str(JDK / "bin" / "java.exe")
JAVAC = str(JDK / "bin" / "javac.exe")
KEYTOOL = str(JDK / "bin" / "keytool.exe")


def run(cmd: list, quiet: bool = False) -> str:
    args = [str(c) for c in cmd]
    # Windows 下 CreateProcess 解析「相对路径的可执行文件」用的是父进程 cwd，
    # 而不是我们传给 subprocess 的 cwd（中文路径下会直接 WinError 2）。
    # 参数保持相对路径（aapt2 对中文绝对路径不友好），只把可执行文件补成绝对路径。
    exe = args[0]
    if not os.path.isabs(exe) and ("/" in exe or "\\" in exe):
        args[0] = str((ROOT / exe).resolve())
    shown = " ".join(args)
    print("  $ " + (shown if len(shown) < 170 else shown[:167] + "..."))
    p = subprocess.run(args, cwd=str(ROOT), capture_output=True)
    out = (p.stdout + p.stderr).decode("utf-8", "replace").strip()
    if p.returncode != 0:
        print(out)
        raise SystemExit(f"命令失败（{p.returncode}）：{shown}")
    if out and not quiet:
        for line in out.splitlines()[:12]:
            print("    " + line)
    return out


def rel(p) -> str:
    """转成相对 ROOT 的 posix 路径（原生工具 / d8 对中文绝对路径不友好）。"""
    return os.path.relpath(str(p), str(ROOT)).replace("\\", "/")


def step(title: str) -> None:
    print(f"\n[{title}]")


def build_classpath() -> str:
    """编译期 classpath：直接用 android.jar，保证不会误用桌面 JDK 才有的 API。
    代码里所有 JSONObject.put 都已按 Android 的 checked JSONException 处理。"""
    parts = [str(PLATFORM)]
    if XZ_JAR.exists():
        parts.append(str(XZ_JAR))
    return os.pathsep.join(parts)


def main() -> None:
    print(f"JDK   : {JDK}")
    for need in (BT / "aapt2.exe", PLATFORM):
        if not need.exists():
            raise SystemExit(f"缺少构建组件：{need}")

    if WORK.exists():
        shutil.rmtree(WORK)
    WORK.mkdir(parents=True)

    step("1/7 编译资源")
    res_zip = f"{R_WORK}/res.zip"
    run([f"{R_BT}/aapt2.exe", "compile", "--dir", R_RES, "-o", res_zip])

    step("2/7 链接资源 + 生成 R.java + 打包 assets")
    base_apk = f"{R_WORK}/base.apk"
    run([
        f"{R_BT}/aapt2.exe", "link",
        "-o", base_apk,
        "-I", R_JAR,
        "--manifest", R_MANIFEST,
        res_zip,
        "--java", f"{R_WORK}/gen",
        "-A", R_ASSETS,
        "--min-sdk-version", MIN_SDK,
        "--target-sdk-version", TARGET_SDK,
        "--version-code", VERSION_CODE,
        "--version-name", VERSION_NAME,
        "--no-version-vectors",
    ])

    step("3/7 编译 Java 源码")
    classes = WORK / "classes"
    classes.mkdir()
    sources = sorted(str(p) for p in (ANDROID / "java").rglob("*.java"))
    sources += sorted(str(p) for p in (WORK / "gen").rglob("*.java"))
    src_list = WORK / "sources.txt"
    src_list.write_text("\n".join(sources), encoding="utf-8")

    javac_cmd = [
        JAVAC, "-encoding", "UTF-8", "-nowarn",
        "-source", "8", "-target", "8",
        "-classpath", build_classpath(),
        "-d", str(classes),
        f"@{src_list}",
    ]
    try:
        run(javac_cmd, quiet=True)
    except SystemExit:
        print("    -source 8 不被支持，改用 11 重试")
        javac_cmd = [
            JAVAC, "-encoding", "UTF-8", "-nowarn",
            "-source", "11", "-target", "11",
            "-classpath", build_classpath(),
            "-d", str(classes),
            f"@{src_list}",
        ]
        run(javac_cmd, quiet=True)

    class_files = sorted(rel(p) for p in classes.rglob("*.class"))
    print(f"    生成 {len(class_files)} 个 .class")
    if not class_files:
        raise SystemExit("没有编译出 class 文件")

    step("4/7 dex 转换（d8）")
    dex_dir = WORK / "dex"
    dex_dir.mkdir()
    run([JAVA, "-cp", rel(D8_JAR), "com.android.tools.r8.D8",
         "--release", "--min-api", MIN_SDK, "--lib", rel(PLATFORM),
         "--output", rel(dex_dir), *class_files,
         *([rel(XZ_JAR)] if XZ_JAR.exists() else [])], quiet=True)
    dex = dex_dir / "classes.dex"
    if not dex.exists():
        raise SystemExit("d8 没有产出 classes.dex")
    print(f"    classes.dex  {dex.stat().st_size / 1024:.0f} KB")

    step("5/7 合并 dex 与原生库进 APK")
    merged = WORK / "merged.apk"
    shutil.copy2(WORK / "base.apk", merged)
    with zipfile.ZipFile(merged, "a", zipfile.ZIP_DEFLATED) as z:
        z.write(dex, "classes.dex")
    # 原生库要 STORED + 对齐，系统才会从 lib 目录解压成可执行文件
    so_files = sorted(JNI_DIR.rglob("*.so")) if JNI_DIR.is_dir() else []
    if so_files:
        with zipfile.ZipFile(merged, "a", zipfile.ZIP_STORED) as z:
            for so in so_files:
                inner = so.relative_to(JNI_DIR).as_posix()
                print(f"    + lib/{inner}  {so.stat().st_size / 1024:.0f} KB")
                z.write(so, f"lib/{inner}")

    step("6/7 对齐（zipalign）")
    aligned = f"{R_WORK}/aligned.apk"
    run([f"{R_BT}/zipalign.exe", "-f", "-p", "4", f"{R_WORK}/merged.apk", aligned])

    step("7/7 签名（apksigner）")
    if not KEYSTORE.exists():
        run([KEYTOOL, "-genkeypair", "-v",
             "-keystore", rel(KEYSTORE), "-alias", "mclite",
             "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
             "-storepass", "android", "-keypass", "android",
             "-dname", "CN=MCLite, OU=Mobile, O=MCLite, L=Local, S=Local, C=CN"], quiet=True)
    signed = WORK / "signed.apk"
    run([JAVA, "-jar", str(BT / "lib" / "apksigner.jar"), "sign",
         "--ks", rel(KEYSTORE), "--ks-pass", "pass:android",
         "--key-pass", "pass:android", "--ks-key-alias", "mclite",
         "--min-sdk-version", MIN_SDK,
         "--out", rel(signed), aligned])

    step("校验签名")
    run([JAVA, "-jar", rel(BT / "lib" / "apksigner.jar"), "verify",
         "--min-sdk-version", MIN_SDK, rel(signed)])

    if OUT_APK.exists():
        OUT_APK.unlink()
    shutil.move(str(signed), str(OUT_APK))
    bagging = run([f"{R_BT}/aapt2.exe", "dump", "badging", f"{R_WORK}/base.apk"],
                  quiet=True)

    size = OUT_APK.stat().st_size / 1024 / 1024
    print(f"\n构建完成：{OUT_APK}")
    print(f"体积：{size:.2f} MB")
    for line in bagging.splitlines():
        if line.startswith(("package:", "application-label", "sdkVersion", "uses-permission")):
            print("  " + line)
    print("\n安装方式（任选一种）：")
    print("  1) 把 APK 拷到手机，点击安装（需允许「安装未知来源应用」）")
    print(f"  2) 手机开 USB 调试后：adb install -r \"{OUT_APK}\"")


if __name__ == "__main__":
    sys.exit(main())
