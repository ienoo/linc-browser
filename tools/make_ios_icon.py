#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 iOS AppIcon（1024x1024，无 alpha 通道）。

约束与取舍：
- iOS 要求 AppIcon 不带 alpha，带透明的 PNG 会被 App Store 校验拒绝 → 最后统一转 RGB。
- 底色取 Android 定稿的浅米白 #F2F6F5（colors.xml 的 ic_launcher_background）。
- 源图最高只有 512（Android 的 adaptive icon 前景层），1024 必然要放大。
  Android 桌面上系统会把前景按 108/72 放大显示，所以 PNG 里的鸟看着偏小；
  iOS 不裁切，因此这里先按 alpha 包围盒裁掉透明留白，再放大到画面 82%，
  让两端观感接近（这是放大而非重绘，边缘仍会略软，属已知代价）。
- 只读源图，产物写进 ios/，不回收修改 design/ 下的任何文件。

用法：python tools/make_ios_icon.py
"""

import os
from PIL import Image, ImageFilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app", "src", "main", "res", "drawable-nodpi", "ic_launcher_bird.png")
OUT_DIR = os.path.join(ROOT, "ios", "Linc", "Resources", "Assets.xcassets", "AppIcon.appiconset")
OUT = os.path.join(OUT_DIR, "icon-1024.png")

BG = (0xF2, 0xF6, 0xF5)  # #F2F6F5
SIZE = 1024
FILL = 0.74              # 图形占画面比例（iOS 圆角会切四周，留足边距）


def main():
    if not os.path.exists(SRC):
        raise SystemExit("找不到源图: %s" % SRC)

    src = Image.open(SRC).convert("RGBA")

    bbox = src.split()[3].getbbox()  # alpha 包围盒
    if not bbox:
        raise SystemExit("源图全透明，无法定位图形")
    bird = src.crop(bbox)
    print("source=%s crop_bbox=%s cropped=%s" % (src.size, bbox, bird.size))

    # 等比缩放到目标占位
    target = int(SIZE * FILL)
    w, h = bird.size
    scale = min(target / w, target / h)
    new_size = (max(1, int(w * scale)), max(1, int(h * scale)))
    bird = bird.resize(new_size, Image.LANCZOS)
    # 源图只有 300px 的内容，放到 750+ 后硬边会显锯齿；一次 3x3 平滑压掉台阶，
    # 扁平色块下几乎无损，比留着锯齿更耐看
    bird = bird.filter(ImageFilter.SMOOTH)
    print("scaled=%s (fill=%.2f)" % (new_size, FILL))

    canvas = Image.new("RGB", (SIZE, SIZE), BG)
    pos = ((SIZE - new_size[0]) // 2, (SIZE - new_size[1]) // 2)
    canvas.paste(bird, pos, bird)  # alpha 蒙版合成

    os.makedirs(OUT_DIR, exist_ok=True)
    canvas.save(OUT, "PNG", optimize=True)

    chk = Image.open(OUT)
    print("written: %s" % OUT)
    print("size=%s mode=%s bytes=%d" % (chk.size, chk.mode, os.path.getsize(OUT)))
    if chk.mode != "RGB":
        raise SystemExit("输出仍带 alpha，iOS 会拒绝")


if __name__ == "__main__":
    main()
