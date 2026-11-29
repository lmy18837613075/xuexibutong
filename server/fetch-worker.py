#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
学习不通 · 学习通出口中继（在家庭宽带的机器上跑）

阿里云那种机房 IP 访问 mooc1.chaoxing.com 会直接被 403（页面里会打印你的 IP），
所以把「对学习通的实际请求」放在家里这台机器上发出，VPS 只做页面与调度：

    VPS sign-share.py ──POST /fetch──> nginx /fetch/ ──frp──> 本机 127.0.0.1:8094

只允许访问 chaoxing 域名（白名单），不做开放代理。

请求体：{"url": "...", "method": "GET|POST", "cookie": "...", "referer": "...",
        "form": {"k":"v"} 或 null, "follow": false}
响应体：{"code": 200, "text": "..."}；失败 code=0 并在 text 里写原因。
"""

import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer
from socketserver import ThreadingMixIn

PORT = int(os.environ.get("CXFETCH_PORT", "8094"))
UA = ("Mozilla/5.0 (Linux; Android 14; 23127PN0CC) AppleWebKit/537.36"
      " (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")
ALLOW = re.compile(
    r"^https://([a-z0-9-]+\.)*(chaoxing\.com|aichaoxing\.com|easemob\.com|easecdn\.com)(/|$)",
    re.I)


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_opener = urllib.request.build_opener(_NoRedirect)


def do_fetch(body):
    url = body.get("url") or ""
    if not ALLOW.match(url):
        return {"code": 0, "text": "blocked: url not in allowlist"}
    data = None
    form = body.get("form")
    raw = body.get("body")
    if form:
        data = urllib.parse.urlencode(form).encode("utf-8")
    elif isinstance(raw, str):
        data = raw.encode("utf-8")
    method = (body.get("method") or "GET").upper()
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("User-Agent", UA)
    req.add_header("Cookie", body.get("cookie") or "")
    req.add_header("Referer", body.get("referer") or "https://mobilelearn.chaoxing.com/")
    req.add_header("X-Requested-With", "XMLHttpRequest")
    if data is not None and form:
        req.add_header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
    if "aichaoxing.com" in url:
        req.add_header("Host", "mobilelearn.chaoxing.com")
    # 中继调用方可以覆盖任意头（IM 通道要 Bearer token / Easemob UA）
    for k, v in (body.get("headers") or {}).items():
        if k and v is not None:
            req.add_header(str(k), str(v))
    opener = urllib.request.build_opener() if body.get("follow") else _opener
    try:
        r = opener.open(req, timeout=int(body.get("timeout") or 20))
        code = r.getcode()
        raw = r.read()
    except urllib.error.HTTPError as e:
        code = e.code
        try:
            raw = e.read()
        except Exception:
            raw = b""
    except Exception as e:
        return {"code": 0, "text": "net:" + str(e)}
    return {"code": code, "text": raw.decode("utf-8", "replace")}


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, fmt, *args):
        print("%s %s" % (self.address_string(), fmt % args), flush=True)

    def _send(self, obj, code=200):
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        if self.path.startswith("/health"):
            return self._send({"ok": True})
        self._send({"error": "post only"}, 405)

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > 2 * 1024 * 1024:
            return self._send({"error": "bad body"}, 400)
        try:
            body = json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return self._send({"error": "bad json"}, 400)
        self._send(do_fetch(body))


class T(ThreadingMixIn, HTTPServer):
    daemon_threads = True


if __name__ == "__main__":
    print("cxfetch worker on 127.0.0.1:%d" % PORT, flush=True)
    T(("127.0.0.1", PORT), H).serve_forever()