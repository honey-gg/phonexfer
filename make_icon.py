#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成「手机互传」图标 —— 肥鸟叼信（源图 assets/bird_source.png）

一路源图，两处产出：
  assets/icon_1024.png / AppIcon.iconset/ / AppIcon.icns   → macOS .app
  android/res/mipmap-*/ic_launcher.png                     → Android APK

做法：4× 超采样画圆角卡片，把源图裁掉多余白边、按白点归一化
（原图底色是 #F6F6F8 左右的灰白，直接贴到纯白卡片上会留一道方框），
再等比缩放居中贴上去，最后 LANCZOS 缩回目标尺寸。

用法：
    python3 make_icon.py             # 同时出 macOS 和 Android 图标
    python3 make_icon.py --mac       # 只出 macOS
    python3 make_icon.py --android   # 只出 Android
"""

import os
import subprocess
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "assets")
SOURCE = os.path.join(ASSETS, "bird_source.png")
ANDROID_RES = os.path.join(HERE, "android", "res")

S = 4  # 超采样倍数


# ---------------------------------------------------------------- 源图处理

def load_art():
    """读源图，裁白边，把底色拉到纯白，返回 RGBA。"""
    im = Image.open(SOURCE).convert("RGBA")
    w, h = im.size

    # 四个角取样当底色（原图是带一点点渐变的灰白，取中位数更稳）
    corners = [im.getpixel(p)[:3] for p in (
        (0, 0), (w - 1, 0), (0, h - 1), (w - 1, h - 1))]
    bg = np.median(np.array(corners, dtype=np.float32), axis=0)
    bg = np.maximum(bg, 1.0)

    arr = np.asarray(im).astype(np.float32)
    arr[..., :3] = np.clip(arr[..., :3] * (255.0 / bg), 0.0, 255.0)  # 白点归一化
    flat = Image.fromarray(arr.round().astype(np.uint8), "RGBA")

    # 跟底色差得够多才算内容，避免把极浅的灰噪点当成边缘
    diff = np.abs(arr[..., :3] - 255.0).max(axis=2)
    ys, xs = np.where(diff > 12)
    if len(xs) == 0:
        return flat
    pad = 6
    box = (max(0, xs.min() - pad), max(0, ys.min() - pad),
           min(w, xs.max() + 1 + pad), min(h, ys.max() + 1 + pad))
    return flat.crop(box)


def card(art, base, inset, radius, padding):
    """画一块圆角卡片，把 art 等比缩放居中贴进去，返回 base×base RGBA。"""
    cw = base - 2 * inset                      # 卡片边长
    W = base * S
    canvas = Image.new("RGBA", (W, W), (0, 0, 0, 0))
    d = ImageDraw.Draw(canvas)
    d.rounded_rectangle([inset * S, inset * S, W - inset * S, W - inset * S],
                        radius=radius * S, fill=(255, 255, 255, 255))

    inner = cw * (1 - 2 * padding)              # 留白后的可用边长
    aw, ah = art.size
    scale = min(inner / aw, inner / ah)
    tw, th = max(1, round(aw * scale * S)), max(1, round(ah * scale * S))
    piece = art.resize((tw, th), Image.LANCZOS)
    x = (W - tw) // 2
    y = (W - th) // 2
    canvas.alpha_composite(piece, (x, y))
    return canvas.resize((base, base), Image.LANCZOS)


# ---------------------------------------------------------------- macOS

ICONSET = [
    (16, "icon_16x16.png"), (32, "icon_16x16@2x.png"),
    (32, "icon_32x32.png"), (64, "icon_32x32@2x.png"),
    (128, "icon_128x128.png"), (256, "icon_128x128@2x.png"),
    (256, "icon_256x256.png"), (512, "icon_256x256@2x.png"),
    (512, "icon_512x512.png"), (1024, "icon_512x512@2x.png"),
]


def build_mac(art):
    master = card(art, 1024, inset=56, radius=212, padding=0.08)
    master.save(os.path.join(ASSETS, "icon_1024.png"))

    iconset = os.path.join(ASSETS, "AppIcon.iconset")
    os.makedirs(iconset, exist_ok=True)
    for px, name in ICONSET:
        master.resize((px, px), Image.LANCZOS).save(os.path.join(iconset, name))

    icns = os.path.join(ASSETS, "AppIcon.icns")
    subprocess.run(["iconutil", "-c", "icns", iconset, "-o", icns], check=True)
    print("macOS 图标：%s（iconset 共 %d 个尺寸）" % (icns, len(ICONSET)))


# ---------------------------------------------------------------- Android

# 各密度启动器图标的标准边长
ANDROID_DENSITIES = [
    ("mdpi", 48), ("hdpi", 72), ("xhdpi", 96),
    ("xxhdpi", 144), ("xxxhdpi", 192),
]


def build_android(art):
    master = card(art, 512, inset=18, radius=96, padding=0.09)
    for name, px in ANDROID_DENSITIES:
        out = os.path.join(ANDROID_RES, "mipmap-" + name)
        os.makedirs(out, exist_ok=True)
        master.resize((px, px), Image.LANCZOS).save(
            os.path.join(out, "ic_launcher.png"))
        print("Android 图标：mipmap-%-7s %d×%d" % (name, px, px))


def main():
    flags = set(sys.argv[1:])
    do_mac = "--android" not in flags
    do_android = "--mac" not in flags
    if not os.path.exists(SOURCE):
        raise SystemExit("缺源图：%s" % SOURCE)

    art = load_art()
    if do_mac:
        build_mac(art)
    if do_android:
        build_android(art)


if __name__ == "__main__":
    main()
