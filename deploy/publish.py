#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""灵雀浏览器 · 一键发布到在线更新服务器。

做四件事：出包 → 上传 apk → 生成并上传 version.json → 回读校验。
手工 scp 的问题不是麻烦，是容易漏：apk 传了清单没更新、清单指向旧文件名、
sha256 和实际文件对不上 —— 每一样都会让用户端更新失败，而且失败信息很含糊。

用法：
    python deploy/publish.py                 # 重新出包并发布
    python deploy/publish.py --skip-build    # 复用现有 apk（只发布）
    python deploy/publish.py --notes "..."   # 临时指定更新说明（默认读 update-notes.txt）

前置：
  1. 本机能免密 ssh 到发布机（ssh 别名在 ~/.ssh/config 里配好）；
  2. 容器 linc-update 已运行；
  3. deploy/local/publish.env 已填好三项地址参数
     （参考同目录 publish.env.example；该文件与 deploy/local/ 整个目录都不入库，
      仓库里不会出现任何真实主机名、内网 IP 或域名）。
"""

import argparse
import hashlib
import os
import json
import re
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENV_FILE = Path(__file__).resolve().parent / "local" / "publish.env"
KEEP_APK = 3  # 服务器上保留几个历史包，多余的回滚点没意义，还占盘


def load_env(path):
    """读 KEY=VALUE 形式的本地配置。没有这个文件就不发布 ——
    宁可报错也不内置默认地址，内置了迟早会漏进仓库。"""
    if not path.exists():
        sys.exit(
            f"  缺少 {path.relative_to(ROOT)}\n"
            f"  复制 {path.parent.name}/publish.env.example 为 publish.env 并填好地址"
        )

    cfg = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep:
            continue
        value = value.strip().strip('"').strip("'")
        cfg[key.strip()] = value
    return cfg


ENV = {}
HOST = ""
REMOTE_ROOT = ""
PUBLIC_BASE = ""


def require_config():
    """加载本地配置并校验，缺项直接退出。放在 main 里调用，
    这样 --help 不会被配置缺失挡住。"""
    global ENV, HOST, REMOTE_ROOT, PUBLIC_BASE
    ENV = load_env(ENV_FILE)
    HOST = ENV.get("LINC_SSH_HOST", "").strip()
    REMOTE_ROOT = ENV.get("LINC_REMOTE_ROOT", "").strip()
    PUBLIC_BASE = ENV.get("LINC_PUBLIC_BASE", "").strip().rstrip("/")

    missing = [
        k for k, v in {
            "LINC_SSH_HOST": HOST,
            "LINC_REMOTE_ROOT": REMOTE_ROOT,
            "LINC_PUBLIC_BASE": PUBLIC_BASE,
        }.items() if not v
    ]
    if missing:
        sys.exit(f"  {ENV_FILE.name} 缺少配置：{'、'.join(missing)}")


def sh(cmd, extra_env=None):
    """跑命令；失败直接退出，不让半截流程继续往下走"""
    env = None
    if extra_env:
        # 必须合并到现有环境上：整个替换会丢 PATH，scp/ssh 就找不到了
        env = {**os.environ, **extra_env}
    result = subprocess.run(
        cmd, shell=True, capture_output=True, text=True, errors="replace", env=env
    )
    if result.returncode != 0:
        sys.exit(f"  命令失败：{cmd}\n  {result.stderr.strip() or result.stdout.strip()}")
    return result.stdout.strip()


def min_version_code():
    """低于这个 versionCode 强制更新；没配就是 0"""
    path = ROOT / "update-min.txt"
    if not path.exists():
        return 0
    try:
        return int(path.read_text(encoding="utf-8").strip() or 0)
    except ValueError:
        return 0


def probe_apk(url):
    """发一个 Range 请求确认 apk 可下载，并看前 4 字节是不是 zip 头"""
    import urllib.error
    import urllib.request

    req = urllib.request.Request(url, headers={"Range": "bytes=0-3"})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            return resp.status, resp.read(4)
    except urllib.error.HTTPError as e:
        return e.code, b""
    except Exception:
        return 0, b""


def probe_site(url):
    """取首页并确认内容真的是官网，不是 nginx 的 404 页"""
    import urllib.error
    import urllib.request

    try:
        with urllib.request.urlopen(url, timeout=20) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, ""
    except Exception:
        return 0, ""


def sync_site():
    """同步官网静态文件。只有 35KB，每次带上，省得改了页面忘传。"""
    site = ROOT / "deploy" / "site"
    files = [site / "index.html", site / "icon.png"]
    missing = [f.name for f in files if not f.exists()]
    if missing:
        sys.exit("  官网文件缺失：" + "、".join(missing))

    quoted = " ".join(f'"{f}"' for f in files)
    # 同 scp 远程路径的老问题：Git Bash 会改写盘符
    sh(f"scp {quoted} {HOST}:{REMOTE_ROOT}/", extra_env={"MSYS_NO_PATHCONV": "1"})


def gradle_info():
    text = (ROOT / "app" / "build.gradle").read_text(encoding="utf-8")
    vc = re.search(r"versionCode\s+(\d+)", text)
    vn = re.search(r'versionName\s+"([^"]+)"', text)
    if not vc or not vn:
        sys.exit("app/build.gradle 里读不到 versionCode / versionName")
    return vn.group(1), int(vc.group(1))


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def build():
    gradlew = ROOT / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    print("  [1/5] 出包…")
    result = subprocess.run(
        [str(gradlew), ":app:assembleDebug", "--console=plain"],
        cwd=ROOT, capture_output=True, text=True
    )
    if result.returncode != 0 or "BUILD SUCCESSFUL" not in result.stdout:
        tail = "\n  ".join(result.stdout.splitlines()[-15:])
        sys.exit(f"  构建失败：\n  {tail}")


def main():
    parser = argparse.ArgumentParser(description="发布灵雀浏览器在线更新")
    parser.add_argument("--skip-build", action="store_true", help="复用已有 apk，不重新编译")
    parser.add_argument("--notes", help="更新说明，默认读 update-notes.txt")
    args = parser.parse_args()

    require_config()

    version_name, version_code = gradle_info()
    print(f"  版本 {version_name} ({version_code})")

    if not args.skip_build:
        build()
    else:
        print("  [1/5] 跳过构建")

    src_apk = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
    if not src_apk.exists():
        sys.exit("  没有 app-debug.apk，去掉 --skip-build 重新出包")

    # 本地留一份带版本号的，方便回滚和发给别人
    local_apk = ROOT / f"linc-v{version_name}-debug.apk"
    local_apk.write_bytes(src_apk.read_bytes())
    remote_name = local_apk.name
    size = local_apk.stat().st_size
    digest = sha256_of(local_apk)
    print(f"  [2/5] 产物 {remote_name}  {size / 1048576:.2f} MB  sha256 {digest[:16]}…")

    notes = args.notes
    if notes is None:
        notes_file = ROOT / "update-notes.txt"
        notes = notes_file.read_text(encoding="utf-8").strip() if notes_file.exists() else ""

    manifest = {
        "versionCode": version_code,
        "versionName": version_name,
        "apkUrl": f"{PUBLIC_BASE}/apk/{remote_name}",
        "size": size,
        "sha256": digest,
        "notes": notes,
        "minVersionCode": min_version_code(),
        "builtAt": time.strftime("%Y-%m-%d %H:%M:%S"),
    }

    manifest_path = ROOT / "deploy" / "version.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print("  [3/5] 上传 apk 与清单…")
    # MSYS_NO_PATHCONV=1：Git Bash 会把远程路径改写成 Windows 盘符路径
    no_pathconv = {"MSYS_NO_PATHCONV": "1"}
    sh(f'scp "{local_apk}" {HOST}:{REMOTE_ROOT}/apk/', extra_env=no_pathconv)
    sh(f'scp "{manifest_path}" {HOST}:{REMOTE_ROOT}/version.json', extra_env=no_pathconv)

    # 清旧包：只留最近 KEEP_APK 个
    sh(
        f"ssh {HOST} \"cd {REMOTE_ROOT}/apk && ls -1t *.apk 2>/dev/null | tail -n +{KEEP_APK + 1} | xargs -r rm -f\""
    )

    print("  [4/5] 同步官网…")
    sync_site()

    print("  [5/5] 回读校验…")
    got = json.loads(sh(f"curl -s -m 15 {PUBLIC_BASE}/version.json"))
    checks = [
        ("versionCode", got.get("versionCode"), version_code),
        ("versionName", got.get("versionName"), version_name),
        ("size", got.get("size"), size),
        ("sha256", got.get("sha256"), digest),
    ]
    failed = [f"{k}: 期望 {want} 实际 {have}" for k, have, want in checks if have != want]
    if failed:
        sys.exit("  线上清单与本次产物不一致：\n  " + "\n  ".join(failed))

    # 探测 apk 用 urllib 不用 curl：curl 的 -o /dev/null 在 Git Bash 下会被 MSYS
    # 改写成盘符路径，7MB 二进制全灌进 stdout，当场解码失败
    probe_code, head_bytes = probe_apk(manifest["apkUrl"])
    print(f"  线上 apk 探测：HTTP {probe_code}，前 4 字节 {head_bytes!r}")
    if probe_code not in (200, 206):
        sys.exit("  apk 地址不可下载")
    if head_bytes != b"PK\x03\x04":
        sys.exit("  下载回来的不是 zip/apk")

    home_code, home_html = probe_site(f"{PUBLIC_BASE}/")
    print(f"  官网探测：HTTP {home_code}，{len(home_html)} 字符")
    if home_code != 200:
        sys.exit("  官网首页不可访问")
    if "灵雀浏览器" not in home_html:
        sys.exit("  首页内容不对，可能被 404 页顶掉了")

    # 清单里的 apkUrl 是公网绝对地址；首页 JS 会把它换成同源相对路径，
    # 这里确认那个相对路径也确实能下，否则手机上点下载会 404
    rel = manifest["apkUrl"].rsplit("/", 1)[-1]
    rel_code, rel_head = probe_apk(f"{PUBLIC_BASE}/apk/{rel}")
    print(f"  官网下载路径：HTTP {rel_code}，前 4 字节 {rel_head!r}")
    if rel_code not in (200, 206) or rel_head != b"PK\x03\x04":
        sys.exit("  首页那个相对下载路径不可用，用户点按钮会下到 404")

    print()
    print(f"  已发布 {version_name} ({version_code})")
    print(f"  清单 {PUBLIC_BASE}/version.json")
    print(f"  安装包 {manifest['apkUrl']}")
    print(f"  官网   {PUBLIC_BASE}/")
    print("  校验：versionCode / size / sha256 全对")

    old = version_code - 1
    print()
    print(f"  回滚：把 /data/linc-update/html/version.json 换回上一版（versionCode {old}）")
    print(f"        再把 apk 目录里对应文件留着即可；服务器保留最近 {KEEP_APK} 个包")


if __name__ == "__main__":
    main()
