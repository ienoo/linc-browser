#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成在线更新用的 version.json（给公网静态托管用）。

局域网自测不需要它 —— tools/serve.py 直接提供 /version.json。
这个脚本是发给外网时用的：把 apk 传到任意静态空间，再生成一份清单一起传上去。

用法：
    python tools/make_manifest.py --apk linc-v0.5.0-debug.apk ^
        --url https://cdn.example.com/linc/linc-v0.5.0-debug.apk ^
        --notes "· 支持在线更新" \
        --out version.json

参数省略时的默认行为：
    --apk    取工程根目录最新的一版 *-v*.apk
    --url    默认取 http://<本机局域网IP>:7680/app.apk（即 serve.py 的地址）
    --notes  读 update-notes.txt，没有就留空
    --out    version.json
"""

import argparse
import hashlib
import json
import re
import socket
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def gradle_info():
    text = (ROOT / "app" / "build.gradle").read_text(encoding="utf-8")
    vc = re.search(r"versionCode\s+(\d+)", text)
    vn = re.search(r'versionName\s+"([^"]+)"', text)
    if not vc or not vn:
        sys.exit("app/build.gradle 里读不到 versionCode / versionName")
    return vn.group(1), int(vc.group(1))


def latest_apk():
    files = [p for p in ROOT.glob("*-v*.apk") if p.is_file()]
    if not files:
        sys.exit("工程根目录没有 *-v*.apk，先编译一版")
    return max(files, key=lambda p: p.stat().st_mtime)


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def lan_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except OSError:
        return "127.0.0.1"


def main():
    parser = argparse.ArgumentParser(description="生成灵雀浏览器的 version.json")
    parser.add_argument("--apk", help="apk 路径，默认取最新一版")
    parser.add_argument("--url", help="apk 对外可访问的地址")
    parser.add_argument("--notes", help="更新说明，一段文字，换行用 \\n")
    parser.add_argument("--notes-file", help="从文件读更新说明，默认 update-notes.txt")
    parser.add_argument("--min-version", type=int, default=None, help="低于这个 versionCode 强制更新")
    parser.add_argument("--out", default="version.json", help="输出文件名")
    args = parser.parse_args()

    apk = Path(args.apk) if args.apk else latest_apk()
    if not apk.exists():
        sys.exit(f"找不到 {apk}")

    version_name, version_code = gradle_info()

    url = args.url or f"http://{lan_ip()}:7680/app.apk"

    if args.notes is not None:
        notes = args.notes.replace("\\n", "\n")
    else:
        notes_file = Path(args.notes_file) if args.notes_file else ROOT / "update-notes.txt"
        notes = notes_file.read_text(encoding="utf-8").strip() if notes_file.exists() else ""

    min_version = args.min_version
    if min_version is None:
        min_file = ROOT / "update-min.txt"
        min_version = 0
        if min_file.exists():
            try:
                min_version = int(min_file.read_text(encoding="utf-8").strip())
            except ValueError:
                min_version = 0

    manifest = {
        "versionCode": version_code,
        "versionName": version_name,
        "apkUrl": url,
        "size": apk.stat().st_size,
        "sha256": sha256_of(apk),
        "notes": notes,
        "minVersionCode": min_version,
        "builtAt": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(apk.stat().st_mtime)),
    }

    out = Path(args.out)
    out.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(f"  清单已写出  {out}")
    print(f"  版本        {version_name} ({version_code})")
    print(f"  安装包      {apk.name}  {apk.stat().st_size / 1048576:.2f} MB")
    print(f"  下载地址    {url}")
    print(f"  强制下限    {min_version if min_version else '不强制'}")
    print()
    print("  把 apk 和这个 json 一起传到静态空间，再把 json 的地址填进")
    print("  gradle.properties 的 LINC_UPDATE_MANIFEST_URL 即可。")


if __name__ == "__main__":
    main()
