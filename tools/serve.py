#!/usr/bin/env python3
"""doing手机浏览器 · 局域网下载页

手机和电脑在同一个局域网时，浏览器打开提示的地址就能下最新 APK，扫二维码也行。

用法：
    python tools/serve.py
    PORT=9000 python tools/serve.py     # 换端口

不需要 pip 安装任何东西：qrcode 已经放在 tools/libs。
"""

import hashlib
import html
import http.server
import os
import re
import socket
import socketserver
import sys
import time
from pathlib import Path
from urllib.parse import urlparse

BASE = Path(__file__).resolve().parent
ROOT = BASE.parent
sys.path.insert(0, str(BASE / "libs"))

import qrcode  # noqa: E402
import qrcode.image.svg  # noqa: E402

PORT = int(os.environ.get("PORT", "7680"))
APK_ROUTE = "/app.apk"

# 优先借用防火墙里「所有网络位置都放行」的端口，免得为了一个下载页去提权改防火墙。
# 7680 Delivery Optimization / 554 媒体 / 7250 无线显示 都是 Any 配置且平时空闲；
# 5357 只在 Private 生效；8077 是自定义端口，必须管理员放行后才能用。
PORT_CANDIDATES = [PORT, 7680, 8554, 554, 7250, 10246, 5357, 8077]

CHOSEN_PORT = PORT

_sha_cache = {}


def latest_apk():
    files = [p for p in ROOT.glob("doing-v*.apk") if p.is_file()]
    if not files:
        return None
    return max(files, key=lambda p: p.stat().st_mtime)


def gradle_info():
    """版本号从 build.gradle 读，避免和文件名不一致"""
    try:
        text = (ROOT / "app" / "build.gradle").read_text(encoding="utf-8")
    except OSError:
        return ("?", 0)
    vc = re.search(r"versionCode\s+(\d+)", text)
    vn = re.search(r'versionName\s+"([^"]+)"', text)
    return (vn.group(1) if vn else "?", int(vc.group(1)) if vc else 0)


def sha256_of(path):
    key = (str(path), path.stat().st_mtime, path.stat().st_size)
    if key in _sha_cache:
        return _sha_cache[key]
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    value = digest.hexdigest()
    _sha_cache[key] = value
    return value


def human_size(num):
    for unit in ("B", "KB", "MB", "GB"):
        if num < 1024 or unit == "GB":
            return f"{num:.0f} {unit}" if unit == "B" else f"{num:.1f} {unit}"
        num /= 1024


def qr_svg(url):
    qr = qrcode.QRCode(box_size=10, border=1)
    qr.add_data(url)
    qr.make(fit=True)
    img = qr.make_image(image_factory=qrcode.image.svg.SvgPathImage)
    return img.to_string().decode("utf-8")


PAGE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="theme-color" content="#0F1520">
<title>doing手机浏览器 {version}</title>
<style>
  * {{ box-sizing: border-box; margin: 0; padding: 0; }}
  body {{
    min-height: 100vh; background: #0F1520; color: #E8ECF3;
    font: 15px/1.6 "PingFang SC", "Noto Sans SC", "Microsoft YaHei", system-ui, sans-serif;
    display: flex; align-items: center; justify-content: center;
    padding: 28px 20px 40px;
    -webkit-font-smoothing: antialiased;
  }}
  .card {{
    width: 100%; max-width: 372px; background: #FFF; color: #11151C;
    border-radius: 22px; padding: 26px 22px 20px;
    box-shadow: 0 20px 48px rgba(0,0,0,.45);
  }}
  .head {{ display: flex; align-items: center; gap: 12px; }}
  .logo {{
    width: 46px; height: 46px; border-radius: 13px; flex: 0 0 46px;
    background: #262239; display: grid; place-items: center; overflow: hidden;
  }}
  .logo img {{ width: 100%; height: 100%; object-fit: cover; display: block; }}
  .name {{ font-size: 17px; font-weight: 700; letter-spacing: -.2px; }}
  .ver {{ font-size: 12.5px; color: #7A8494; margin-top: 2px; }}
  .qrbox {{
    margin: 22px auto 6px; width: 190px; height: 190px; padding: 12px;
    background: #F6F7F9; border-radius: 16px; display: grid; place-items: center;
  }}
  .qrbox svg {{ width: 100%; height: 100%; display: block; }}
  .qrtip {{ text-align: center; font-size: 12px; color: #9AA0AA; margin-bottom: 16px; }}
  .btn {{
    display: block; text-align: center; text-decoration: none;
    background: #1F6FEB; color: #fff; font-weight: 600; font-size: 15.5px;
    border-radius: 14px; padding: 14px; letter-spacing: .2px;
  }}
  .btn:active {{ background: #1A5ECB; }}
  .meta {{
    margin-top: 14px; font-size: 11.5px; color: #9AA0AA; line-height: 1.75;
    word-break: break-all;
  }}
  .meta b {{ color: #5F6773; font-weight: 600; }}
  .warn {{
    margin-top: 14px; padding: 11px 13px; border-radius: 11px;
    background: #FFF7E8; color: #8A6212; font-size: 12px; line-height: 1.65;
  }}
  .foot {{ margin-top: 16px; text-align: center; font-size: 11px; color: #C2C8D0; }}
</style>
</head>
<body>
<div class="card">
  <div class="head">
    <div class="logo"><img src="/icon.png" alt="doing"></div>
    <div>
      <div class="name">doing手机浏览器</div>
      <div class="ver">版本 {version} · 更新于 {built}</div>
    </div>
  </div>

  <div class="qrbox">{qr}</div>
  <div class="qrtip">用另一台设备扫码，或直接点下面按钮</div>

  <a class="btn" href="{apk_route}">下载并安装</a>

  <div class="meta">
    <div><b>文件</b> {filename}</div>
    <div><b>大小</b> {size}</div>
    <div><b>SHA256</b> {sha}</div>
  </div>

  <div class="warn">
    第一次安装时，手机会提示「未知来源应用」。在提示里允许一次即可，之后升级不会再问。
  </div>

  <div class="foot">地址 {addr}</div>
</div>
</body>
</html>
"""


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "doing-update/0.1"
    protocol_version = "HTTP/1.1"

    # ---------------------------------------------------------------- 路由

    def do_HEAD(self):
        self.route(head=True)

    def do_GET(self):
        self.route(head=False)

    def route(self, head):
        path = urlparse(self.path).path
        if path in ("/", "/index.html"):
            self.page(head)
        elif path == APK_ROUTE:
            self.send_apk(head)
        elif path == "/version.json":
            self.send_version(head)
        elif path == "/icon.png":
            self.send_icon(head)
        else:
            self.send_text(404, "not found", head)

    # ---------------------------------------------------------------- 响应

    def page(self, head):
        apk = latest_apk()
        if apk is None:
            self.send_text(404, "工程里没有 doing-v*.apk，先编译一版", head)
            return

        host = self.headers.get("Host") or f"127.0.0.1:{CHOSEN_PORT}"
        addr = f"http://{host}"
        version, _ = gradle_info()
        content = PAGE.format(
            version=html.escape(version),
            built=time.strftime("%m-%d %H:%M", time.localtime(apk.stat().st_mtime)),
            qr=qr_svg(addr),
            apk_route=APK_ROUTE,
            filename=html.escape(apk.name),
            size=human_size(apk.stat().st_size),
            sha=sha256_of(apk)[:32],
            addr=html.escape(addr),
        ).encode("utf-8")
        self.respond(200, "text/html; charset=utf-8", content, head)

    def send_apk(self, head):
        apk = latest_apk()
        if apk is None:
            self.send_text(404, "no apk", head)
            return
        size = apk.stat().st_size
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(size))
        # 文件名用 ASCII，避免部分浏览器对中文名处理异常
        self.send_header("Content-Disposition", f'attachment; filename="{apk.name}"')
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if head:
            return
        with open(apk, "rb") as f:
            while True:
                chunk = f.read(1 << 16)
                if not chunk:
                    break
                try:
                    self.wfile.write(chunk)
                except (BrokenPipeError, ConnectionResetError):
                    return

    def send_version(self, head):
        import json

        apk = latest_apk()
        if apk is None:
            self.send_text(404, "no apk", head)
            return
        version, version_code = gradle_info()
        body = json.dumps(
            {
                "name": "doing手机浏览器",
                "version": version,
                "versionCode": version_code,
                "file": APK_ROUTE,
                "size": apk.stat().st_size,
                "sha256": sha256_of(apk),
                "builtAt": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(apk.stat().st_mtime)),
            },
            ensure_ascii=False,
            indent=2,
        ).encode("utf-8")
        self.respond(200, "application/json; charset=utf-8", body, head)

    def send_icon(self, head):
        icon = ROOT / "design" / "icon-source.png"
        if not icon.exists():
            self.send_text(404, "no icon", head)
            return
        data = icon.read_bytes()
        self.respond(200, "image/png", data, head)

    def respond(self, code, ctype, body, head):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if not head:
            self.wfile.write(body)

    def send_text(self, code, message, head):
        self.respond(code, "text/plain; charset=utf-8", message.encode("utf-8"), head)

    def log_message(self, fmt, *args):
        client = self.client_address[0]
        sys.stdout.write(f"  [{time.strftime('%H:%M:%S')}] {client}  {fmt % args}\n")
        sys.stdout.flush()


def local_ips():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    # 用手机网段探一下出口地址，跨 VLAN 时这个最准
    for probe in ("192.168.10.101", "8.8.8.8"):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect((probe, 80))
            ips.add(s.getsockname()[0])
            s.close()
        except OSError:
            pass
    return sorted(i for i in ips if not i.startswith("127."))


def main():
    global CHOSEN_PORT

    apk = latest_apk()
    if apk is None:
        print("工程目录里没有 doing-v*.apk，先编译一版再来。")
        return

    socketserver.ThreadingTCPServer.allow_reuse_address = True
    httpd = None
    tried = []
    for port in dict.fromkeys(PORT_CANDIDATES):
        try:
            httpd = socketserver.ThreadingTCPServer(("0.0.0.0", port), Handler)
            CHOSEN_PORT = port
            break
        except OSError:
            tried.append(port)
    if httpd is None:
        print(f"端口都被占用（试过 {tried}），用 PORT=xxxx 指定一个。")
        return

    version, version_code = gradle_info()
    print()
    print("  doing手机浏览器 · 更新下载页")
    print("  " + "-" * 46)
    print(f"  包名  {apk.name}")
    print(f"  版本  {version}  (versionCode {version_code})")
    print(f"  大小  {human_size(apk.stat().st_size)}")
    print(f"  时间  {time.strftime('%Y-%m-%d %H:%M', time.localtime(apk.stat().st_mtime))}")
    print("  " + "-" * 46)
    for ip in local_ips():
        print(f"  手机打开   http://{ip}:{CHOSEN_PORT}")
    if CHOSEN_PORT == 8077:
        print("  注意   8077 需要防火墙放行，手机连不上就换回默认端口")
    print("  " + "-" * 46)
    print("  Ctrl+C 停止")
    print()

    httpd.daemon_threads = True
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n  已停止")
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
