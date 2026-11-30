#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 desktop 打成一个能双击运行的 macOS .app

    python3 desktop/bundle.py                # 编译 + 打包
    python3 desktop/bundle.py --skip-build   # 只打包（复用已有的 release 二进制）

产物：dist/Lan Mirror.app
      拖进 /Applications 就能用；依赖的 SDL2 / FFmpeg 动态库全部塞进
      Contents/Frameworks，换一台没装 Homebrew 的 Mac 也能跑。

做法：
  1. 用 otool -L 递归找齐所有非系统动态库（含 ffmpeg 依赖的 x264/x265/opus 等）
  2. 拷进 Frameworks，用 install_name_tool 把引用改成
     @executable_path/../Frameworks/<名字>，消除对 /opt/homebrew 的依赖
  3. 逐个 ad-hoc 签名（Apple Silicon 上改动过 Mach-O 不重签会被直接 kill）
"""

from __future__ import annotations

import argparse
import os
import plistlib
import shutil
import subprocess
import sys
from pathlib import Path

DESKTOP = Path(__file__).resolve().parent
ROOT = DESKTOP.parent
BIN = DESKTOP / "target" / "release" / "lan-mirror-desktop"
APP_NAME = "Lan Mirror"
APP = ROOT / "dist" / f"{APP_NAME}.app"
STAGE = DESKTOP / "target" / "app-stage"
EXE_NAME = "lan-mirror-desktop"
BUNDLE_ID = "com.sleepeveryday.lan-mirror"
VERSION = "0.1.0"

# 这些是系统自带的，不用打包
SYSTEM_PREFIXES = ("/usr/lib/", "/System/", "/Library/Apple/")
FW_REF = "@executable_path/../Frameworks"


def run(cmd, **kw):
    print("  $ " + " ".join(str(c) for c in cmd))
    return subprocess.run([str(c) for c in cmd], check=True, **kw)


def otool_deps(path: Path):
    """otool -L 的依赖列表；返回的第一项对 dylib 来说是它自己的 install name"""
    out = subprocess.run(
        ["otool", "-L", str(path)], capture_output=True, text=True, check=True
    ).stdout
    deps = []
    for line in out.splitlines()[1:]:
        line = line.strip()
        if not line:
            continue
        deps.append(line.split(" (compatibility")[0].strip())
    return deps


def is_system(ref: str) -> bool:
    return (
        ref.startswith(SYSTEM_PREFIXES)
        or ref.startswith("@executable_path")
        or ref.startswith("@rpath")
        or ref.startswith("@loader_path")
    )


def collect(binary: Path):
    """递归收集依赖，返回 {真实路径: 打包后的文件名}"""
    files: dict[Path, str] = {}
    missing: list[str] = []
    queue = [d for d in otool_deps(binary) if not is_system(d)]

    while queue:
        ref = queue.pop()
        real = Path(os.path.realpath(ref))
        if not real.exists():
            missing.append(ref)
            continue
        if real in files:
            continue
        files[real] = real.name
        # 第 0 行是它自己的 id，从第 1 行开始才是依赖
        for dep in otool_deps(real)[1:]:
            if is_system(dep):
                continue
            if Path(os.path.realpath(dep)) not in files:
                queue.append(dep)

    return files, missing


# Homebrew 的 libSDL2-2.0.0.dylib 是 sdl2-compat：一个转调 SDL3 的壳。
# 它编译期只链系统框架，运行期用 dlopen 去找 SDL3，所以 otool 里根本看不到这条依赖，
# 漏掉就会在双击后弹出 "Failed loading SDL3 library"。
# 它自己按 @loader_path/libSDL3.dylib → @executable_path/libSDL3.dylib → 裸名 的顺序找，
# 把 SDL3 原样放到壳旁边命名成 libSDL3.dylib 就能命中第一个候选。
RUNTIME_PROBES = [
    (
        "Failed loading SDL3 library.",
        "libSDL3.dylib",
        [
            "/opt/homebrew/opt/sdl3/lib/libSDL3.dylib",
            "/usr/local/opt/sdl3/lib/libSDL3.dylib",
            "/opt/homebrew/lib/libSDL3.dylib",
            "/usr/local/lib/libSDL3.dylib",
        ],
    ),
]


def find_runtime_libs(files: dict[Path, str]) -> dict[Path, str]:
    """补上 otool 看不见的 dlopen 依赖"""
    extra: dict[Path, str] = {}
    for real in list(files):
        blob = subprocess.run(
            ["strings", "-a", str(real)], capture_output=True, text=True
        ).stdout
        for marker, want_name, probes in RUNTIME_PROBES:
            if marker not in blob:
                continue
            hit = next((Path(p) for p in probes if Path(p).exists()), None)
            if hit is None:
                sys.exit(
                    f"{real.name} 运行期要加载 {want_name}，"
                    f"但这些位置都没有：{', '.join(probes)}\n先 brew install sdl3"
                )
            key = Path(os.path.realpath(hit))
            extra[key] = want_name
            print(f"   + 运行期依赖（otool 看不见）{want_name} <- {key}")
    return extra


def rewrite_links(path: Path, files: dict[Path, str]):
    """把 path 里所有指向 Homebrew 的引用改成 @executable_path/../Frameworks/xxx"""
    for ref in otool_deps(path):
        if is_system(ref):
            continue
        name = files.get(Path(os.path.realpath(ref)))
        if not name:
            print(f"    ! 跳过未打包的依赖 {ref}")
            continue
        run(["install_name_tool", "-change", ref, f"{FW_REF}/{name}", path])

    if path.suffix == ".dylib":
        run(["install_name_tool", "-id", f"{FW_REF}/{path.name}", path])


def make_icon(resources: Path):
    """用 PIL 画一个图标；没有 PIL 就跳过（不影响运行）"""
    try:
        from PIL import Image, ImageDraw
    except ImportError:
        print("  ! 没装 Pillow，跳过图标")
        return

    size = 1024
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    # 底板：竖向渐变的深色圆角方块
    top, bottom = (0x16, 0x1E, 0x2C), (0x08, 0x0B, 0x11)
    for y in range(size):
        t = y / (size - 1)
        d.line(
            [(0, y), (size, y)],
            fill=tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3)) + (255,),
        )
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1], radius=225, fill=255)
    img.putalpha(mask)

    # 手机轮廓
    phone = [318, 176, 706, 848]
    d.rounded_rectangle(phone, radius=72, outline=(0xE8, 0xEF, 0xF8, 255), width=26)
    # 屏幕：青蓝渐变
    screen = [366, 240, 658, 784]
    grad = Image.new("RGBA", (screen[2] - screen[0], screen[3] - screen[1]))
    gd = ImageDraw.Draw(grad)
    c1, c2 = (0x2F, 0x81, 0xF7), (0x1F, 0xC8, 0xB0)
    for y in range(grad.height):
        t = y / max(1, grad.height - 1)
        gd.line(
            [(0, y), (grad.width, y)],
            fill=tuple(int(c1[i] + (c2[i] - c1[i]) * t) for i in range(3)) + (255,),
        )
    smask = Image.new("L", grad.size, 0)
    ImageDraw.Draw(smask).rounded_rectangle(
        [0, 0, grad.width - 1, grad.height - 1], radius=22, fill=255
    )
    img.paste(grad, (screen[0], screen[1]), smask)

    # 投屏信号：两道弧线（圆心往左收一点，半径留够，别被圆角裁掉）
    for r, w in ((140, 17), (215, 17)):
        d.arc(
            [770 - r, 322 - r, 770 + r, 322 + r],
            start=290,
            end=20,
            fill=(0x9E, 0xD8, 0xFF, 255),
            width=w,
        )
    d.ellipse([755, 307, 785, 337], fill=(0x9E, 0xD8, 0xFF, 255))

    iconset = resources / "AppIcon.iconset"
    iconset.mkdir(parents=True, exist_ok=True)
    for base in (16, 32, 128, 256, 512):
        for scale in (1, 2):
            px = base * scale
            suffix = "" if scale == 1 else "@2x"
            img.resize((px, px), Image.LANCZOS).save(iconset / f"icon_{base}x{base}{suffix}.png")
    run(["iconutil", "-c", "icns", "-o", resources / "AppIcon.icns", iconset])
    shutil.rmtree(iconset)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--skip-build", action="store_true", help="不跑 cargo build")
    ap.add_argument("--install", action="store_true", help="顺便覆盖 /Applications 里的副本")
    args = ap.parse_args()

    if not args.skip_build:
        print("== 1/6 编译 release")
        run(["cargo", "build", "--release"], cwd=DESKTOP)

    if not BIN.exists():
        sys.exit(f"找不到 {BIN}，先跑一次 cargo build --release")

    print("== 2/6 解析依赖")
    files, missing = collect(BIN)
    if missing:
        sys.exit("有依赖解析不到（库被删了？）：\n  " + "\n  ".join(missing))
    files.update(find_runtime_libs(files))
    total = sum(p.stat().st_size for p in files)
    print(f"   {len(files)} 个动态库，共 {total / 1024 / 1024:.1f} MB")
    for real, name in sorted(files.items(), key=lambda kv: kv[1]):
        print(f"   - {name}  ({real.stat().st_size / 1024 / 1024:.1f} MB)")

    print("== 3/6 组装 bundle")
    if STAGE.exists():
        shutil.rmtree(STAGE)
    contents = STAGE / "Contents"
    macos = contents / "MacOS"
    frameworks = contents / "Frameworks"
    resources = contents / "Resources"
    for d in (macos, frameworks, resources):
        d.mkdir(parents=True)

    exe = macos / EXE_NAME
    shutil.copy2(BIN, exe)
    os.chmod(exe, 0o755)
    for real, name in files.items():
        dst = frameworks / name
        shutil.copy2(real, dst)
        os.chmod(dst, 0o755)

    (contents / "PkgInfo").write_bytes(b"APPL????")

    plist = {
        "CFBundleDevelopmentRegion": "zh_CN",
        "CFBundleExecutable": EXE_NAME,
        "CFBundleName": APP_NAME,
        "CFBundleDisplayName": APP_NAME,
        "CFBundleIdentifier": BUNDLE_ID,
        "CFBundleIconFile": "AppIcon",
        "CFBundleInfoDictionaryVersion": "6.0",
        "CFBundlePackageType": "APPL",
        "CFBundleShortVersionString": VERSION,
        "CFBundleVersion": VERSION,
        "LSMinimumSystemVersion": "12.0",
        "LSApplicationCategoryType": "public.app-category.utilities",
        "NSHighResolutionCapable": True,
        "NSSupportsAutomaticGraphicsSwitching": True,
        "NSHumanReadableCopyright": "lan-mirror · 局域网安卓投屏",
    }
    with open(contents / "Info.plist", "wb") as f:
        plistlib.dump(plist, f)

    print("== 4/6 改动态库引用 + 出图标")
    make_icon(resources)
    rewrite_links(exe, files)
    for name in sorted(set(files.values())):
        rewrite_links(frameworks / name, files)

    print("== 5/6 ad-hoc 签名")
    # 改过 Mach-O 之后原签名必然失效，Apple Silicon 会直接 kill 掉进程，必须重签
    for name in sorted(set(files.values())):
        run(["codesign", "--force", "--sign", "-", "--timestamp=none", frameworks / name])
    run(["codesign", "--force", "--sign", "-", "--timestamp=none", exe])

    print("== 6/6 落地到 dist")
    APP.parent.mkdir(parents=True, exist_ok=True)
    if APP.exists():
        shutil.rmtree(APP)
    run(["ditto", STAGE, APP])
    run(["codesign", "--force", "--deep", "--sign", "-", "--timestamp=none", APP])
    subprocess.run(["xattr", "-cr", str(APP)], check=False)
    run(["codesign", "--verify", "--deep", "--strict", "--verbose=2", APP])

    size = sum(p.stat().st_size for p in APP.rglob("*") if p.is_file())
    print(f"\n完成：{APP}")
    print(f"体积：{size / 1024 / 1024:.1f} MB")

    if args.install:
        target = Path("/Applications") / APP.name
        if target.exists():
            shutil.rmtree(target)
        run(["ditto", APP, target])
        print(f"已安装：{target}")
    else:
        print("双击运行，或 `python3 desktop/bundle.py --install` 装进 /Applications")


if __name__ == "__main__":
    main()
