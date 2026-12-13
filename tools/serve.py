#!/usr/bin/env python3
"""灵雀浏览器 · 局域网更新页

手机和电脑在同一个局域网时：
  - 浏览器打开提示的地址，能扫码/点按钮下最新 APK；
  - 装了新版浏览器的设备，访问 /version.json 就能走应用内的「在线更新」。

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
    files = [p for p in ROOT.glob("*-v*.apk") if p.is_file()]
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


def update_notes():
    """更新说明：有 update-notes.txt 就读它，没有就给一句占位"""
    try:
        text = (ROOT / "update-notes.txt").read_text(encoding="utf-8").strip()
    except OSError:
        text = ""
    return text or "本版没有写更新说明。"


def min_version_code():
    """低于这个 versionCode 强制更新；没配就是 0（不强制）"""
    try:
        raw = (ROOT / "update-min.txt").read_text(encoding="utf-8").strip()
        return int(raw)
    except (OSError, ValueError):
        return 0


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
<title>灵雀浏览器 {version}</title>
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
    <div class="logo"><img src="/icon.png" alt="Linc"></div>
    <div>
      <div class="name">灵雀浏览器</div>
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
    server_version = "linc-update/0.1"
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

    def public_host(self):
        """
        清单里的绝对地址要用对方真能连上的 host。

        手机通过 192.168.x.x 进来时 Host 就是它，直接采用；
        本机自己 curl 时 Host 是 127.0.0.1，换成局域网地址才对手机有意义。
        """
        host = self.headers.get("Host") or ""
        if not host or host.startswith("127.") or host.startswith("localhost"):
            ips = local_ips()
            host = f"{ips[0] if ips else '127.0.0.1'}:{CHOSEN_PORT}"
        return host

    def page(self, head):
        apk = latest_apk()
        if apk is None:
            self.send_text(404, "工程里没有 *-v*.apk，先编译一版", head)
            return

        addr = f"http://{self.public_host()}"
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
        """给应用内「在线更新」用的清单，字段要和 Updater.kt 对齐"""
        import json

        apk = latest_apk()
        if apk is None:
            self.send_text(404, "no apk", head)
            return
        host = self.public_host()
        version, version_code = gradle_info()
        body = json.dumps(
            {
                "versionCode": version_code,
                "versionName": version,
                "apkUrl": f"http://{host}{APK_ROUTE}",
                "size": apk.stat().st_size,
                "sha256": sha256_of(apk),
                "notes": update_notes(),
                "minVersionCode": min_version_code(),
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
    """
    本机所有可用的 IPv4，出口地址排第一个。

    顺序很关键：装过 VMware/Hyper-V 的机器会有 192.168.x.1 这类虚拟网卡，
    手机根本连不上。用一次 UDP 探测拿到实际出口地址，把它顶到最前面，
    清单里自动填的 apkUrl 才不会指向一张连不通的网卡。

    探测目标用公网地址即可 —— UDP connect 不会真的发包，只是借路由表问出本机出口 IP。
    """
    egress = None
    for probe in ("1.1.1.1", "8.8.8.8"):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect((probe, 80))
            ip = s.getsockname()[0]
            s.close()
            if egress is None and not ip.startswith("127."):
                egress = ip
        except OSError:
            pass

    found = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            found.add(info[4][0])
    except OSError:
        pass
    found = {ip for ip in found if not ip.startswith("127.")}

    return ([egress] if egress else []) + sorted(found - {egress})


def main():
    global CHOSEN_PORT

    apk = latest_apk()
    if apk is None:
        print("工程目录里没有 *-v*.apk，先编译一版再来。")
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
    print("  灵雀浏览器 · 局域网更新页")
    print("  " + "-" * 46)
    print(f"  包名  {apk.name}")
    print(f"  版本  {version}  (versionCode {version_code})")
    print(f"  大小  {human_size(apk.stat().st_size)}")
    print(f"  时间  {time.strftime('%Y-%m-%d %H:%M', time.localtime(apk.stat().st_mtime))}")
    print("  " + "-" * 46)
    ips = local_ips()
    for ip in ips:
        print(f"  手机打开   http://{ip}:{CHOSEN_PORT}")
    if ips:
        print()
        print("  应用内更新清单（填进 gradle.properties）")
        print(f"  LINC_UPDATE_MANIFEST_URL=http://{ips[0]}:{CHOSEN_PORT}/version.json")
    if CHOSEN_PORT == 8077:
        print("  注意   8077 需要防火墙放行，手机连不上就换回默认端口")
    print("  " + "-" * 46)
    print("  强制更新  在 update-min.txt 里写最低 versionCode")
    print("  更新说明  写 update-notes.txt，会原样显示在更新弹窗里")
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
