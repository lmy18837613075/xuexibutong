#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
学习不通 · 代签分享服务（Python 3.6+，只用标准库）

作用：把手机 App 里的学习通会话托管到服务器，生成一条临时链接发给朋友。
朋友在浏览器里打开链接，就能用你的账号完成签到——包括**扫码签到**：
朋友在现场拍一张投屏二维码的照片上传，页面用 jsQR 解出 enc，服务器再替你提交。

路由
  POST /api/session   App 调用：上传（混淆后的）cookie，换一个 token 与链接
  GET  /api/state     页面调用：拉当前待签列表
  POST /api/sign      页面调用：提交签到（普通/拍照/手势/位置/二维码/签到码）
  POST /api/revoke    App 调用：立刻撤销链接
  GET  /t/<token>     朋友打开的页面
  GET  /static/jsQR.js  二维码解码库

环境变量
  CXSHARE_KEY    App 与服务端共享的会话密钥（必改）
  CXSHARE_PORT   监听端口，默认 8093，只监听 127.0.0.1，由 nginx 反代出去
"""

import base64
import json
import os
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer
from socketserver import ThreadingMixIn

ROOT = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(ROOT, "data")
STATIC = os.path.join(ROOT, "static")
APP_KEY = os.environ.get("CXSHARE_KEY", "CHANGE_ME_BEFORE_DEPLOY")
OBF_KEY = b"xuexibutong-2026-cxshare"
PORT = int(os.environ.get("CXSHARE_PORT", "8093"))
FETCH = os.environ.get("CXSHARE_FETCH", "")
# 阿里云 IP 在 mobilelearn/mooc1 侧被封（返回「当前ip 已被封禁」），这几类域名必须走家宽；
# 而 sso 与环信（easemob/easecdn）机房可直连，直连快很多
RELAY_DOMAINS = ("mobilelearn.chaoxing.com", "mooc1.chaoxing.com", "mooc1-1.chaoxing.com",
                 "mooc1-api.chaoxing.com", "data-xxt.aichaoxing.com")


def needs_relay(url):
    return any(("//" + d) in (url or "") for d in RELAY_DOMAINS)
TTL_DEFAULT = 7200
TTL_MAX = 6 * 3600
WINDOW_MS = 3 * 3600 * 1000

MOBILE = "https://mobilelearn.chaoxing.com"
MOBILE_DATA = "https://data-xxt.aichaoxing.com"
PASSPORT = "https://passport2.chaoxing.com"
MOOC = "https://mooc1.chaoxing.com"

UA = ("Mozilla/5.0 (Linux; Android 14; 23127PN0CC) AppleWebKit/537.36"
      " (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")

# ---------------------------------------------------------------- IM（环信）通道
SSO_USER = "https://sso.chaoxing.com/apis/login/userLogin4Uname.do"
EM_TOKEN = "https://a1-vip6.easemob.com/cx-dev/cxstudy/token"
EM_GROUPS = ("https://a1-vip6.easemob.com/cx-dev/cxstudy/users/%s/joined_chatgroups"
             "?detail=true&version=v3&pagenum=1&pagesize=200")
EM_ROAM = "https://a1-vip6.easecdn.com/cx-dev/cxstudy/users/%s/messageroaming"
UA_EM = "Easemob-SDK(Android) 4.9.0.1"
RE_SIGN_URL = re.compile(r"newsign/preSign\?courseId=(\d+)&classId=(\d+)&activePrimaryId=(\d+)")
RE_IM_TITLE = re.compile(r'"title":"([^"]{0,80})"')
RE_IM_ATYPE = re.compile(r'"atype":(\d+)')
RE_IM_SUB = re.compile(r'"subTitle":"([^"]{0,40})"')

RE_CODE = re.compile(r"code='\+'([0-9a-zA-Z]+)'")
RE_NAME_A = re.compile(r'messageName"\s*:\s*"([^"]+)"')
RE_NAME_B = re.compile(r'id="messageName"[^>]*>([^<]{1,40})<')
RE_COURSE = re.compile(r'<a[^>]*class="courseName"[^>]*href=[\'"]([^\'"]*)[\'"][^>]*title="([^"]*)"')
RE_CID = re.compile(r"courseid=(\d+)")
RE_CLS = re.compile(r"clazzid=(\d+)")

if not os.path.isdir(DATA):
    os.makedirs(DATA, 0o700)

_lock = threading.Lock()
_hits = {}


# ---------------------------------------------------------------- 工具

def xor(data, key):
    return bytes(b ^ key[i % len(key)] for i, b in enumerate(data))


def obf(text):
    return base64.b64encode(xor(text.encode("utf-8"), OBF_KEY)).decode("ascii")


def unobf(token):
    return xor(base64.b64decode(token.encode("ascii")), OBF_KEY).decode("utf-8")


def new_token():
    raw = os.urandom(16)
    return raw.hex()


def now_ms():
    return int(time.time() * 1000)


def sess_path(token):
    return os.path.join(DATA, token + ".json")


def load_sess(token):
    if not re.match(r"^[0-9a-f]{32}$", token or ""):
        return None
    p = sess_path(token)
    if not os.path.isfile(p):
        return None
    try:
        s = json.load(open(p, encoding="utf-8"))
    except Exception:
        return None
    if s.get("expire", 0) < time.time():
        try:
            os.remove(p)
        except OSError:
            pass
        return None
    return s


def save_sess(s):
    p = sess_path(s["token"])
    tmp = p + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(s, f, ensure_ascii=False)
    os.chmod(tmp, 0o600)
    os.replace(tmp, p)


def mask(name, uid):
    if name:
        return name[0] + ("*" * max(0, len(name) - 1))
    if uid:
        return uid[:3] + "***" + uid[-2:] if len(uid) > 5 else "***"
    return "同学"


def rate_ok(ip, limit=60, window=60):
    t = time.time()
    with _lock:
        arr = [x for x in _hits.get(ip, []) if t - x < window]
        if len(arr) >= limit:
            _hits[ip] = arr
            return False
        arr.append(t)
        _hits[ip] = arr
        if len(_hits) > 4096:
            for k in list(_hits)[:1024]:
                _hits.pop(k, None)
    return True


# ---------------------------------------------------------------- HTTP 客户端

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_opener = urllib.request.build_opener(_NoRedirect)


def _via_fetch(method, url, cookie, referer, form, follow, timeout):
    payload = {
        "url": url, "method": method, "cookie": cookie or "",
        "referer": referer or "", "form": form,
        "follow": bool(follow), "timeout": timeout,
    }
    req = urllib.request.Request(FETCH, data=json.dumps(payload).encode("utf-8"), method="POST")
    req.add_header("Content-Type", "application/json")
    r = urllib.request.urlopen(req, timeout=timeout + 15)
    d = json.loads(r.read().decode("utf-8"))
    return int(d.get("code") or 0), d.get("text") or ""


def http_req(method, url, cookie, referer, form=None, follow=False, timeout=15):
    """返回 (code, text)；失败返回 (0, 错误串)。follow=True 时跟随跳转。

    配置了 CXSHARE_FETCH 时，真正的请求交给家庭宽带那台机器发（机房 IP 会被学习通 403）。
    """
    if FETCH and needs_relay(url):
        try:
            return _via_fetch(method, url, cookie, referer, form, follow, timeout)
        except Exception as e:
            return 0, "relay:" + str(e)
    data = None
    if form is not None:
        data = urllib.parse.urlencode(form).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("User-Agent", UA)
    req.add_header("Cookie", cookie or "")
    req.add_header("Referer", referer or (MOBILE + "/"))
    req.add_header("X-Requested-With", "XMLHttpRequest")
    if data is not None:
        req.add_header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
    if "aichaoxing.com" in url:
        req.add_header("Host", "mobilelearn.chaoxing.com")
    opener = urllib.request.build_opener() if follow else _opener
    try:
        r = opener.open(req, timeout=timeout)
        code = r.getcode()
        raw = r.read()
    except urllib.error.HTTPError as e:
        code = e.code
        try:
            raw = e.read()
        except Exception:
            raw = b""
    except Exception as e:
        return 0, "net:" + str(e)
    charset = "utf-8"
    text = raw.decode(charset, "replace")
    return code, text


def http_raw(method, url, headers=None, body=None, timeout=20):
    """带任意 header / 原始 body 的请求；chaoxing 与环信域名都走家宽中继。"""
    headers = headers or {}
    if FETCH and needs_relay(url):
        payload = {"url": url, "method": method, "headers": headers,
                   "body": body, "follow": False, "timeout": timeout}
        try:
            req = urllib.request.Request(FETCH, data=json.dumps(payload).encode("utf-8"),
                                         method="POST")
            req.add_header("Content-Type", "application/json")
            r = urllib.request.urlopen(req, timeout=timeout + 15)
            d = json.loads(r.read().decode("utf-8"))
            return int(d.get("code") or 0), d.get("text") or ""
        except Exception as e:
            return 0, "relay:" + str(e)
    req = urllib.request.Request(url, data=(body.encode("utf-8") if isinstance(body, str) else body),
                                 method=method)
    for k, v in headers.items():
        if k and v is not None:
            req.add_header(str(k), str(v))
    opener = _opener
    try:
        r = opener.open(req, timeout=timeout)
        return r.getcode(), r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        try:
            return e.code, e.read().decode("utf-8", "replace")
        except Exception:
            return e.code, ""
    except Exception as e:
        return 0, "net:" + str(e)


def http_get(url, cookie, referer=None):
    return http_req("GET", url, cookie, referer)


# ---------------------------------------------------------------- 协议：课程与活动

def fetch_courses(cookie):
    code, body = http_get(MOOC + "/visit/courses", cookie, MOOC + "/")
    if code != 200 or not body:
        return []
    out = []
    seen = set()
    for m in RE_COURSE.finditer(body):
        href, name = m.group(1), m.group(2)
        cid = RE_CID.search(href)
        cls = RE_CLS.search(href)
        if not cid or not cls:
            continue
        key = (cid.group(1), cls.group(1))
        if key in seen:
            continue
        seen.add(key)
        out.append({"courseId": cid.group(1), "classId": cls.group(1), "name": name.strip()})
    return out


def fetch_activities(cookie, course):
    url = (MOBILE + "/v2/apis/active/student/activelist?fid=0&showNotStartedActive=0"
           + "&courseId=" + course["courseId"] + "&classId=" + course["classId"]
           + "&_=" + str(now_ms()))
    code, body = http_get(url, cookie)
    if code != 200 or not body:
        return []
    try:
        root = json.loads(body)
    except Exception:
        return []
    data = root.get("data") or {}
    arr = data.get("activeList") or []
    ext_common = data.get("ext") or {}
    out = []
    for it in arr:
        if it.get("type") not in (2, 74):
            continue
        if it.get("status") != 1:
            continue
        start = it.get("startTime") or it.get("starttime") or 0
        try:
            start = int(start)
        except Exception:
            start = 0
        if start > 0 and now_ms() - start > WINDOW_MS:
            continue
        oid = str(it.get("otherId", "0") or "0").strip()
        if not oid.isdigit() or int(oid) < 0 or int(oid) > 5:
            continue
        aid = str(it.get("id", "") or "")
        if not aid:
            continue
        ext = it.get("ext") or ext_common
        out.append({
            "activeId": aid,
            "courseId": course["courseId"],
            "classId": course["classId"],
            "courseName": course["name"],
            "title": it.get("nameOne") or "签到",
            "otherId": oid,
            "startTime": start,
            "endTime": int(it.get("endTime") or 0),
            "ext": json.dumps(ext, ensure_ascii=False, separators=(",", ":")),
        })
    return out


def fill_info(cookie, a):
    code, body = http_get(MOBILE + "/v2/apis/active/getPPTActiveInfo?activeId=" + a["activeId"], cookie)
    if code != 200 or not body:
        return a
    try:
        data = (json.loads(body) or {}).get("data") or {}
    except Exception:
        return a
    oid = str(data.get("otherId", "") or "").strip()
    if oid:
        a["otherId"] = oid
    a["ifphoto"] = int(data.get("ifphoto") or 0) == 1
    a["ifNeedVCode"] = int(data.get("ifNeedVCode") or 0) == 1
    end = int(data.get("endtime") or data.get("endTime") or 0)
    if end > 0:
        a["endTime"] = end
    a["locLat"] = float(data.get("locationLatitude") or 0)
    a["locLon"] = float(data.get("locationLongitude") or 0)
    a["locRange"] = int(data.get("locationRange") or 0)
    if not a.get("courseId"):
        a["courseId"] = str(data.get("courseId") or "")
    if not a.get("classId"):
        a["classId"] = str(data.get("clazzid") or "")
    return a


# ---------------------------------------------------------------- 协议：IM 消息通道

_im_cache = {}
_im_lock = threading.Lock()


def _msg_time(sub):
    """消息里的 "11-27 08:18" 只有月日时分，补齐当前年份。"""
    m = re.match(r"(\d{1,2})-(\d{1,2})\s+(\d{1,2}):(\d{1,2})", (sub or "").strip())
    if not m:
        return 0
    y = time.localtime().tm_year
    try:
        t = time.mktime((y, int(m.group(1)), int(m.group(2)),
                         int(m.group(3)), int(m.group(4)), 0, 0, 0, -1))
        if t * 1000 - now_ms() > 86400000:
            t = time.mktime((y - 1, int(m.group(1)), int(m.group(2)),
                             int(m.group(3)), int(m.group(4)), 0, 0, 0, -1))
        return int(t * 1000)
    except Exception:
        return 0


def im_credential(cookie):
    """cookie → {token, uname}；失败返回 None。结果缓存 30 分钟。"""
    with _im_lock:
        c = _im_cache.get(cookie)
        if c and time.time() - c["ts"] < 1800:
            return c
    code, body = http_req("GET", SSO_USER, cookie, "https://i.chaoxing.com/")
    if code != 200 or not body:
        return None
    try:
        im_acc = ((json.loads(body) or {}).get("msg") or {}).get("accountInfo", {}).get("imAccount") or {}
    except Exception:
        return None
    uname = str(im_acc.get("username") or im_acc.get("uid") or "")
    pwd = str(im_acc.get("password") or "")
    if not uname or not pwd:
        return None
    payload = json.dumps({"grant_type": "password", "username": uname, "password": pwd})
    code, body = http_raw("POST", EM_TOKEN,
                          {"Content-Type": "application/x-www-form-urlencoded", "User-Agent": UA_EM},
                          payload)
    if code != 200 or not body:
        return None
    try:
        tok = json.loads(body) or {}
    except Exception:
        return None
    token = str(tok.get("access_token") or "")
    if not token:
        return None
    uname2 = str((tok.get("user") or {}).get("username") or uname)
    cred = {"token": token, "uname": uname2, "ts": time.time()}
    with _im_lock:
        _im_cache[cookie] = cred
    return cred


def im_groups(cred):
    code, body = http_raw("GET", EM_GROUPS % cred["uname"],
                          {"Authorization": "Bearer " + cred["token"], "User-Agent": UA_EM})
    if code != 200 or not body:
        return []
    try:
        arr = (json.loads(body) or {}).get("data") or []
    except Exception:
        return []
    out = []
    for g in arr:
        try:
            gid = str(g.get("id") or "")
            if not gid:
                continue
            name = str(g.get("name") or "")
            course = ""
            try:
                course = ((json.loads(g.get("description") or "{}") or {})
                          .get("courseInfo") or {}).get("coursename") or ""
            except Exception:
                course = ""
            out.append({"chatId": gid, "name": name, "courseName": course or name})
        except Exception:
            continue
    return out


def im_roam(cred, group):
    payload = json.dumps({"end": "-1", "queue": group["chatId"] + "@conference.easemob.com",
                          "start": "-1"})
    code, body = http_raw("POST", EM_ROAM % cred["uname"],
                          {"Authorization": "Bearer " + cred["token"], "User-Agent": UA_EM,
                           "Content-Type": "text/plain;charset=UTF-8"}, payload)
    if code != 200 or not body:
        return []
    try:
        msgs = ((json.loads(body) or {}).get("data") or {}).get("msgs") or []
    except Exception:
        return []
    out = []
    for m in msgs:
        b64 = m.get("msg") if isinstance(m, dict) else None
        if not b64:
            continue
        try:
            text = base64.b64decode(b64).decode("utf-8", "replace")
        except Exception:
            continue
        hit = RE_SIGN_URL.search(text)
        if not hit:
            continue
        t = RE_IM_TITLE.search(text)
        st = RE_IM_SUB.search(text)
        at = RE_IM_ATYPE.search(text)
        sub = st.group(1) if st else ""
        out.append({
            "courseId": hit.group(1),
            "classId": hit.group(2),
            "activeId": hit.group(3),
            "title": t.group(1) if t else "签到",
            "subTitle": sub,
            "atype": int(at.group(1)) if at else 0,
            "startTime": _msg_time(sub),
            "courseName": group.get("courseName") or "",
        })
    return out


def guess_other_id(title):
    t = title or ""
    if "二维码" in t:
        return "2"
    if "手势" in t:
        return "3"
    if "位置" in t:
        return "4"
    if "签到码" in t or "数字" in t:
        return "5"
    return "0"


def _fill_many(cookie, items):
    """窗口内的活动逐条补 otherId；并发跑，单条失败不影响其它。"""
    if not items:
        return
    try:
        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(max_workers=4) as ex:
            list(ex.map(lambda a: fill_info(cookie, a), items))
    except Exception:
        for a in items:
            fill_info(cookie, a)


def scan_via_im(cookie):
    """IM 消息通道；不可用时返回 None（调用方回退课程扫描）。"""
    cred = im_credential(cookie)
    if not cred:
        return None
    groups = im_groups(cred)
    if not groups:
        return None
    ngroups = len(groups)
    try:
        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(max_workers=6) as ex:
            results = list(ex.map(lambda g: im_roam(cred, g), groups))
    except Exception:
        results = [im_roam(cred, g) for g in groups]
    hits = []
    for r in results:
        hits.extend(r or [])
    now = now_ms()
    items = []
    seen = set()
    for h in hits:
        aid = h["activeId"]
        if aid in seen:
            continue
        seen.add(aid)
        if h["startTime"] > 0 and now - h["startTime"] > WINDOW_MS:
            continue
        items.append({
            "activeId": aid,
            "courseId": h["courseId"],
            "classId": h["classId"],
            "courseName": h["courseName"],
            "title": h["title"] or "签到",
            "otherId": guess_other_id(h["title"]),
            "startTime": h["startTime"],
            "endTime": 0,
            "ext": "",
            "subTitle": h["subTitle"],
        })
    _fill_many(cookie, items[:24])
    return items, ngroups


def scan_all(cookie):
    """返回 (items, source, count)；items 为 None 表示两条通道都没拿到东西。"""
    got = scan_via_im(cookie)
    if got is not None:
        items, ngroups = got
        return items, "im", ngroups
    courses = fetch_courses(cookie)
    if not courses:
        return None, "none", 0
    out = []
    for c in courses:
        for a in fetch_activities(cookie, c):
            out.append(fill_info(cookie, a))
    return out, "course", len(courses)


def find_activity(cookie, active_id):
    """按 activeId 补齐 courseId/classId（IM 优先）。"""
    got = scan_via_im(cookie)
    if got is not None:
        for a in got[0]:
            if a["activeId"] == active_id:
                return a
    for c in fetch_courses(cookie):
        for it in fetch_activities(cookie, c):
            if it["activeId"] == active_id:
                return fill_info(cookie, it)
    return None


def fetch_name(cookie):
    code, body = http_get(PASSPORT + "/mooc/accountManage", cookie, PASSPORT + "/")
    if code != 200 or not body:
        return ""
    m = RE_NAME_A.search(body) or RE_NAME_B.search(body)
    return m.group(1).strip() if m else ""


# ---------------------------------------------------------------- 协议：预签与提交

def presign(s, a):
    url = (MOBILE + "/newsign/preSign?courseId=" + urllib.parse.quote(a["courseId"])
           + "&classId=" + urllib.parse.quote(a["classId"])
           + "&activePrimaryId=" + urllib.parse.quote(a["activeId"])
           + "&general=1&sys=1&ls=1&appType=15&tid=&uid=" + urllib.parse.quote(s["uid"]) + "&ut=s")
    code, body = http_req("GET", url, s["cookie"], MOBILE + "/")
    ok = code == 200 and "校验失败，未查询到活动数据" not in (body or "")
    if not ok:
        url2 = (MOBILE_DATA + "/newsign/preSign?courseId=" + urllib.parse.quote(a["courseId"])
                + "&classId=" + urllib.parse.quote(a["classId"])
                + "&activePrimaryId=" + urllib.parse.quote(a["activeId"])
                + "&general=1&sys=1&ls=1&appType=15&uid=" + urllib.parse.quote(s["uid"])
                + "&isTeacherViewOpen=0")
        code, body = http_req("POST", url2, s["cookie"], MOBILE + "/", {"ext": a.get("ext") or ""})
        ok = code == 200
    if not ok:
        return "预签到失败（活动可能已结束，或账号不在该班级）"
    code, analysis = http_get(MOBILE + "/pptSign/analysis?vs=1&DB_STRATEGY=RANDOM&aid="
                              + urllib.parse.quote(a["activeId"]), s["cookie"])
    if code == 200 and analysis:
        m = RE_CODE.search(analysis)
        if m:
            http_get(MOBILE + "/pptSign/analysis2?DB_STRATEGY=RANDOM&code="
                     + urllib.parse.quote(m.group(1)), s["cookie"])
    time.sleep(0.42)
    return None


def classify(text):
    b = (text or "").strip()
    if b == "success":
        return True, "success", "签到成功"
    if "您已签到过了" in b or "已签到" in b:
        return True, "already", "已经签过了"
    if b == "success2":
        return False, "ended", "签到已结束或迟到了"
    if b == "fail-need-qrcode":
        return False, "needqr", "需要二维码里的 enc"
    if b.startswith("签到失败，请重新扫描"):
        return False, "qrexpired", "二维码已过期，请重新扫"
    if b.startswith("errorLocation"):
        d = re.sub(r"[^0-9.]", "", b.replace("errorLocation", ""))
        return False, "location", "位置超范围" + (("（约 %s 米）" % d) if d else "")
    if b.startswith("validate"):
        return False, "captcha", "需要滑块验证码，只能去学习通 App 里签"
    if b.startswith("[face]"):
        return False, "face", b[6:] or "需要人脸核验"
    if "同一设备不允许重复签到" in b:
        return False, "device", "同一设备不允许重复签到"
    if "请先登录" in b or "请重新登录" in b:
        return False, "login", "登录态失效，请回到 App 里重新登录后再分享"
    if "未查询到签到" in b:
        return False, "noactive", "服务端没找到这个签到，可能已结束"
    return False, "other", b or "无返回内容"


def do_sign(s, a, enc=None, sign_code=None, lat=None, lon=None, addr=None, object_id=None):
    form = {
        "name": s.get("name") or "",
        "activeId": a["activeId"],
        "uid": s["uid"],
        "clientip": "",
        "appType": "15",
        "fid": s.get("fid") or "0",
        "deviceCode": s.get("device") or "",
    }
    if a.get("courseId"):
        form["courseId"] = a["courseId"]
    if a.get("classId"):
        form["classId"] = a["classId"]
    if a["otherId"] == "4":
        la = "%.6f" % float(lat if lat is not None else (s.get("lat") or 0))
        lo = "%.6f" % float(lon if lon is not None else (s.get("lon") or 0))
        ad = addr if addr is not None else (s.get("addr") or "")
        form["latitude"] = la
        form["longitude"] = lo
        form["address"] = ad
        form["ifTiJiao"] = "1"
        form["locationResult"] = json.dumps(
            {"result": 1, "address": ad, "latitude": float(la), "longitude": float(lo)},
            ensure_ascii=False, separators=(",", ":"))
    else:
        form["latitude"] = "-1"
        form["longitude"] = "-1"
    if sign_code:
        form["signCode"] = sign_code
    if enc:
        form["enc"] = enc
    if object_id:
        form["objectId"] = object_id
    code, body = http_req("POST", MOBILE + "/pptSign/stuSignajax", s["cookie"],
                          MOBILE + "/newsign/preSign", form, follow=True)
    if code == 0:
        return False, "net", "网络请求失败：" + body
    if code != 200:
        return False, "http", "HTTP %d" % code
    return classify(body)


def check_code(s, a, code_val):
    url = (MOBILE + "/pptSign/checkSignCode?activeId=" + urllib.parse.quote(a["activeId"])
           + "&signCode=" + urllib.parse.quote(code_val) + "&uid=" + urllib.parse.quote(s["uid"]))
    code, body = http_get(url, s["cookie"])
    return code == 200 and (body or "").strip() in ("success", "true", "1")


# ---------------------------------------------------------------- 页面

PAGE = r"""<!doctype html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>代签到</title>
<style>
:root{--ink:#3b2a66;--ink2:#6b5b8c;--pri:#6750a4}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;font:15px/1.5 -apple-system,BlinkMacSystemFont,"Helvetica Neue","PingFang SC","Microsoft YaHei",sans-serif;
color:var(--ink);background:#f6f2fd;min-height:100vh;
background-image:radial-gradient(120% 80% at 8% 0%,#e9ddff 0,transparent 55%),
radial-gradient(110% 70% at 100% 10%,#ffe3f1 0,transparent 50%),
radial-gradient(120% 90% at 50% 100%,#dff3ff 0,transparent 55%)}
.wrap{max-width:560px;margin:0 auto;padding:18px 14px 40px}
.hero{background:rgba(255,255,255,.62);border:1px solid rgba(255,255,255,.9);
border-radius:26px;padding:16px 18px;backdrop-filter:blur(14px);
box-shadow:0 10px 30px rgba(59,42,102,.10);margin-bottom:12px}
.row{display:flex;align-items:center;gap:10px}
.big{font-size:40px;font-weight:800;line-height:1}
.sub{color:var(--ink2);font-size:12.5px;margin-top:4px}
.pill{display:inline-flex;align-items:center;justify-content:center;gap:6px;
border-radius:999px;padding:8px 14px;font-size:13px;font-weight:600;border:1px solid rgba(255,255,255,.9);
background:rgba(255,255,255,.7);color:var(--ink);cursor:pointer;user-select:none}
.pill:active{transform:scale(.97)}
.pill.pri{background:var(--pri);color:#fff;border-color:transparent}
.pill.ghost{background:rgba(255,255,255,.45)}
.card{background:rgba(255,255,255,.62);border:1px solid rgba(255,255,255,.9);border-radius:20px;
padding:14px;margin-bottom:10px;backdrop-filter:blur(12px);box-shadow:0 6px 18px rgba(59,42,102,.07)}
.tag{display:inline-block;font-size:11px;padding:2px 8px;border-radius:999px;color:#fff}
.t0{background:#6750a4}.t2{background:#b45309}.t3{background:#4f46e5}.t4{background:#0f766e}.t5{background:#9333ea}
.tphoto{background:#7c3aed}
.course{font-size:12px;color:var(--ink2)}
.title{font-size:16px;font-weight:700;margin:2px 0}
.meta{font-size:11.5px;color:#8b7fa8;margin-top:2px}
.note{font-size:12px;margin-top:6px}
.note.ok{color:#146c2e}.note.bad{color:#b3261e}
.btns{display:flex;gap:8px;margin-top:10px;flex-wrap:wrap}
.empty{text-align:center;color:var(--ink2);font-size:13px;padding:26px 10px}
#log{position:fixed;left:50%;bottom:26px;transform:translateX(-50%);max-width:88%;
background:rgba(36,28,61,.92);color:#fff;font-size:13px;padding:10px 16px;border-radius:14px;
opacity:0;pointer-events:none;transition:opacity .25s;z-index:99}
#log.on{opacity:1}
input[type=file]{display:none}
.mono{font-family:ui-monospace,Menlo,Consolas,monospace;font-size:11px;word-break:break-all;color:#8b7fa8}
</style></head>
<body><div class="wrap">
  <div class="hero">
    <div class="row" style="justify-content:space-between">
      <div>
        <div class="big" id="cnt">0</div>
        <div class="sub" id="who">正在读取…</div>
      </div>
      <div style="text-align:right">
        <div class="pill pri" onclick="loadState()">刷新</div>
      </div>
    </div>
    <div class="sub" id="tip" style="margin-top:10px"></div>
  </div>
  <div id="list"></div>
  <div class="empty" id="foot">替朋友签到专用页面 · 只转交签到结果，不显示账号信息</div>
</div>
<input type="file" id="f" accept="image/*" capture="environment">
<div id="log"></div>
<script src="/s/static/jsQR.js"></script>
<script>
var TOKEN = "__TOKEN__";
var ITEMS = [];
var QR_AID = null;

function toast(t){var l=document.getElementById('log');l.textContent=t;l.className='on';
clearTimeout(window._t);window._t=setTimeout(function(){l.className=''},2600);}

function fmt(t){if(!t)return '--:--';var d=new Date(t);
return ('0'+d.getHours()).slice(-2)+':'+('0'+d.getMinutes()).slice(-2);}

function remain(a){if(!a.endTime)return '进行中';var left=a.endTime-Date.now();
if(left<=0)return '已结束';var m=Math.floor(left/60000);
return m<=0?('剩 '+Math.max(1,Math.floor(left/1000))+' 秒'):('剩 '+m+' 分钟');}

function typeName(a){var o=a.otherId;
if(o==='2')return['二维码签到','t2'];if(o==='3')return['手势签到','t3'];
if(o==='4')return['位置签到','t4'];if(o==='5')return['签到码签到','t5'];
if(a.ifphoto)return['拍照签到','tphoto'];return['普通签到','t0'];}

function esc(s){return String(s==null?'':s).replace(/[&<>"]/g,function(c){
return {'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c];});}

function loadState(){
  document.getElementById('tip').textContent='正在扫描课程…';
  fetch('/s/api/state?token='+encodeURIComponent(TOKEN)).then(function(r){return r.json();})
  .then(function(d){
    if(d.error){document.getElementById('tip').textContent=d.error;
      document.getElementById('list').innerHTML='';
      document.getElementById('cnt').textContent='0';return;}
    ITEMS=d.items||[];
    document.getElementById('cnt').textContent=ITEMS.filter(function(a){return a.state==='todo';}).length;
    document.getElementById('who').textContent='替 '+d.account+' 签到 · 链接剩余 '+d.left+' 分钟';
    document.getElementById('tip').textContent=d.scanned?('已扫 '+d.scanned+(d.source==='im'?' 个班级群':' 门课')+' · '+fmt(d.at)+' 刷新'):'没有进行中的签到';
    render();
  }).catch(function(e){document.getElementById('tip').textContent='网络错误：'+e;});
}

function render(){
  var box=document.getElementById('list');
  if(!ITEMS.length){
    box.innerHTML='<div class="card"><div class="empty">现在没有进行中的签到。<br>老师发起后点右上「刷新」。</div></div>';
    return;
  }
  var h='';
  ITEMS.forEach(function(a,i){
    var tn=typeName(a);
    h+='<div class="card"><div class="course">'+esc(a.courseName)+'</div>'+
       '<div class="title"><span class="tag '+tn[1]+'">'+tn[0]+'</span> '+esc(a.title)+'</div>'+
       '<div class="meta">开始 '+fmt(a.startTime)+' · '+remain(a)+'</div>';
    if(a.note){h+='<div class="note '+(a.state==='signed'?'ok':'bad')+'">'+esc(a.note)+'</div>';}
    h+='<div class="btns">';
    if(a.state==='signed'){h+='<div class="pill ghost">已签</div>';}
    else if(a.otherId==='2'){
      h+='<div class="pill pri" onclick="pickQr(\''+a.activeId+'\')">拍二维码 / 上传图片</div>';
      h+='<div class="pill ghost" onclick="pasteQr(\''+a.activeId+'\')">粘贴内容</div>';
    } else if(a.otherId==='3'){
      h+='<div class="pill pri" onclick="askCode(\''+a.activeId+'\',\'手势\',\'九点阵顺序，如 12369\')">输手势码</div>';
    } else if(a.otherId==='5'){
      h+='<div class="pill pri" onclick="askCode(\''+a.activeId+'\',\'签到码\',\'老师给的签到码\')">输签到码</div>';
    } else if(a.otherId==='4'){
      h+='<div class="pill pri" onclick="signNow(\''+a.activeId+'\')">用已存坐标签到</div>';
      h+='<div class="pill ghost" onclick="askLoc(\''+a.activeId+'\')">改坐标</div>';
    } else {
      h+='<div class="pill pri" onclick="signNow(\''+a.activeId+'\')">签到</div>';
    }
    h+='</div></div>';
  });
  box.innerHTML=h;
}

function findA(aid){for(var i=0;i<ITEMS.length;i++){if(ITEMS[i].activeId===aid)return ITEMS[i];}return null;}

function setNote(aid,ok,msg){
  var a=findA(aid);if(!a)return;
  a.state=ok?'signed':'todo';a.note=(ok?'✓ ':'✗ ')+msg;
  render();
}

function signNow(aid,extra){
  var a=findA(aid);if(a){a.note='正在提交…';render();}
  var body={token:TOKEN,activeId:aid};
  if(extra)for(var k in extra)body[k]=extra[k];
  fetch('/s/api/sign',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify(body)}).then(function(r){return r.json();})
  .then(function(d){setNote(aid,d.ok,d.message);toast(d.message);})
  .catch(function(e){setNote(aid,false,'网络错误');toast('网络错误：'+e);});
}

function askCode(aid,label,hint){
  var v=prompt(hint,'');
  if(!v)return;
  signNow(aid,{code:v.trim()});
}

function askLoc(aid){
  var la=prompt('纬度 latitude（如 34.7912）','');
  if(!la)return;
  var lo=prompt('经度 longitude（如 113.6581）','');
  if(!lo)return;
  signNow(aid,{lat:la.trim(),lon:lo.trim()});
}

function parseQr(text){
  function p(k){var i=text.indexOf(k+'=');if(i<0)return '';
    var t=text.slice(i+k.length+1);var e=t.length;
    ['&','#',' ','"',"'"].forEach(function(c){var x=t.indexOf(c);if(x>=0&&x<e)e=x;});
    return t.slice(0,e);}
  var aid=p('activeId')||p('activePrimaryId')||p('aid');
  var enc=p('enc');
  return {aid:aid,enc:enc};
}

function pasteQr(aid){
  var t=prompt('粘贴二维码里的内容（链接或 SIGNIN: 开头均可）','');
  if(!t)return;
  var r=parseQr(t);
  if(!r.enc){toast('内容里没找到 enc');return;}
  signNow(aid,{enc:r.enc});
}

var fEl=document.getElementById('f');
fEl.addEventListener('change',function(){
  var f=fEl.files&&fEl.files[0];if(!f)return;
  var aid=QR_AID;QR_AID=null;
  var img=new Image();var url=URL.createObjectURL(f);
  img.onload=function(){
    var c=document.createElement('canvas');c.width=img.width;c.height=img.height;
    var ctx=c.getContext('2d');ctx.drawImage(img,0,0);
    var data=ctx.getImageData(0,0,c.width,c.height);
    var code=window.jsQR?jsQR(data.data,data.width,data.height,{inversionAttempts:'attemptBoth'}):null;
    URL.revokeObjectURL(url);
    if(!code||!code.data){toast('没识别到二维码，重拍一张清楚点的');return;}
    var r=parseQr(code.data);
    if(!r.enc){
      if(/^[0-9a-zA-Z]{6,}$/.test(code.data.trim())){
        signNow(aid,{code:code.data.trim()});return;}
      toast('二维码内容里没有 enc：'+code.data.slice(0,40));return;
    }
    toast('识别到 enc，正在提交…');
    signNow(aid,{enc:r.enc});
  };
  img.onerror=function(){toast('图片读取失败');};
  img.src=url;
});

function pickQr(aid){QR_AID=aid;fEl.click();}

loadState();
setInterval(loadState,60000);
</script></body></html>
"""


# ---------------------------------------------------------------- HTTP 服务

class Handler(BaseHTTPRequestHandler):
    server_version = "cxshare/1.0"
    protocol_version = "HTTP/1.0"

    def log_message(self, fmt, *args):
        with open(os.path.join(ROOT, "access.log"), "a", encoding="utf-8") as f:
            f.write("%s %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), fmt % args))

    # ---------- 输出
    def _send(self, code, body, ctype="application/json; charset=utf-8", extra=None):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        if extra:
            for k, v in extra.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, ensure_ascii=False))

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > 512 * 1024:
            return {}
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return {}

    def _ip(self):
        return (self.headers.get("X-Real-IP") or self.client_address[0] or "").strip()

    def _path(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        return u.path, q

    # ---------- GET
    def do_GET(self):
        path, q = self._path()
        if not rate_ok(self._ip()):
            return self._json({"error": "请求太频繁，稍等一下"}, 429)
        if path.startswith("/t/"):
            token = path[3:].strip("/")
            s = load_sess(token)
            if not s:
                return self._send(404, ERROR_PAGE, "text/html; charset=utf-8")
            return self._send(200, PAGE.replace("__TOKEN__", token), "text/html; charset=utf-8")
        if path.startswith("/static/"):
            name = os.path.basename(path[len("/static/"):])
            if not re.match(r"^[A-Za-z0-9._-]+$", name or ""):
                return self._json({"error": "bad path"}, 400)
            p = os.path.join(STATIC, name)
            if not os.path.isfile(p):
                return self._json({"error": "not found"}, 404)
            ctype = "application/octet-stream"
            if name.endswith(".js"):
                ctype = "application/javascript; charset=utf-8"
            elif name.endswith(".apk"):
                ctype = "application/vnd.android.package-archive"
            elif name.endswith(".png"):
                ctype = "image/png"
            with open(p, "rb") as f:
                return self._send(200, f.read(), ctype)
        if path == "/api/state":
            return self.api_state(q)
        if path == "/" or path == "/health":
            return self._json({"ok": True})
        return self._json({"error": "not found"}, 404)

    # ---------- POST
    def do_POST(self):
        path, q = self._path()
        if not rate_ok(self._ip()):
            return self._json({"error": "请求太频繁"}, 429)
        body = self._body()
        if path == "/api/session":
            return self.api_session(body)
        if path == "/api/sign":
            return self.api_sign(body)
        if path == "/api/revoke":
            return self.api_revoke(body)
        return self._json({"error": "not found"}, 404)

    # ---------- 接口
    def api_session(self, body):
        if self.headers.get("X-App-Key") != APP_KEY:
            return self._json({"error": "bad key"}, 403)
        cookie = unobf(body.get("c") or "") if body.get("c") else ""
        if not cookie or "UID=" not in cookie.upper():
            return self._json({"error": "cookie 无效"}, 400)
        uid = ""
        fid = "0"
        for part in cookie.split(";"):
            kv = part.strip().split("=", 1)
            if len(kv) != 2:
                continue
            if kv[0] in ("_uid", "UID"):
                uid = kv[1].strip()
            elif kv[0] == "fid":
                fid = kv[1].strip() or "0"
        if not uid:
            return self._json({"error": "cookie 里没有 _uid"}, 400)
        ttl = int(body.get("ttl") or TTL_DEFAULT)
        ttl = max(300, min(TTL_MAX, ttl))
        s = {
            "token": new_token(),
            "cookie": cookie,
            "device": body.get("d") or "",
            "name": body.get("n") or "",
            "uid": uid,
            "fid": fid,
            "lat": body.get("lat") or 0,
            "lon": body.get("lon") or 0,
            "addr": body.get("addr") or "",
            "created": time.time(),
            "expire": time.time() + ttl,
            "ttl": ttl,
        }
        save_sess(s)
        base = (body.get("base") or "").rstrip("/")
        return self._json({"token": s["token"], "url": base + "/t/" + s["token"],
                           "expire": int(s["expire"]), "ttl": ttl})

    def api_revoke(self, body):
        if self.headers.get("X-App-Key") != APP_KEY:
            return self._json({"error": "bad key"}, 403)
        token = (body.get("token") or "").strip()
        p = sess_path(token)
        if os.path.isfile(p):
            os.remove(p)
        return self._json({"ok": True})

    def api_state(self, q):
        token = (q.get("token") or [""])[0]
        s = load_sess(token)
        if not s:
            return self._json({"error": "链接已失效，让对方重新分享"}, 404)
        cookie = s["cookie"]
        courses = fetch_courses(cookie)
        if not courses:
            return self._json({"error": "拿不到课程列表，登录可能已失效"}, 200)
        items, source, count = scan_all(cookie)
        if items is None:
            return self._json({"error": "拿不到课程列表，登录可能已失效"}, 200)
        courses = count
        items.sort(key=lambda x: x.get("startTime") or 0, reverse=True)
        left = max(0, int((s["expire"] - time.time()) / 60))
        for a in items:
            a["state"] = "todo"
        return self._json({
            "account": mask(s.get("name"), s.get("uid")),
            "items": items,
            "scanned": courses,
            "source": source,
            "at": now_ms(),
            "left": left,
        })

    def api_sign(self, body):
        token = (body.get("token") or "").strip()
        s = load_sess(token)
        if not s:
            return self._json({"ok": False, "hint": "expired", "message": "链接已失效"}, 404)
        aid = str(body.get("activeId") or "")
        if not aid:
            return self._json({"ok": False, "hint": "arg", "message": "缺少 activeId"}, 400)
        a = {"activeId": aid, "courseId": str(body.get("courseId") or ""),
             "classId": str(body.get("classId") or ""), "otherId": "0", "ext": ""}
        a = fill_info(s["cookie"], a)
        if not a.get("courseId") or not a.get("classId"):
            # 从活动里补齐 courseId/classId（IM 优先，避免逐门课 36 个请求）
            hit = find_activity(s["cookie"], aid)
            if hit:
                a.update({"courseId": hit["courseId"], "classId": hit["classId"],
                          "otherId": hit["otherId"], "ext": hit.get("ext") or "",
                          "title": hit.get("title")})
        err = presign(s, a)
        if err:
            return self._json({"ok": False, "hint": "presign", "message": err})
        ok, hint, msg = do_sign(
            s, a,
            enc=(body.get("enc") or None),
            sign_code=(body.get("code") or None),
            lat=body.get("lat"), lon=body.get("lon"), addr=body.get("addr"),
            object_id=body.get("objectId"),
        )
        return self._json({"ok": ok, "hint": hint, "message": msg})


ERROR_PAGE = """<!doctype html><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<body style="font:16px/1.6 -apple-system,sans-serif;color:#3b2a66;background:#f6f2fd;padding:40px 22px">
<div style="max-width:420px;margin:60px auto;background:#fff;border-radius:20px;padding:26px">
<h3 style="margin:0 0 8px">链接已失效</h3>
<p style="color:#6b5b8c;font-size:14px;margin:0">让分享的人重新生成一条代签链接。</p>
</div></body>"""


class ThreadedHTTP(ThreadingMixIn, HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    if APP_KEY == "CHANGE_ME_BEFORE_DEPLOY":
        print("警告：CXSHARE_KEY 未设置，所有 App 请求都会被拒绝（请 export CXSHARE_KEY=...）")
    srv = ThreadedHTTP(("127.0.0.1", PORT), Handler)
    print("cxshare listening on 127.0.0.1:%d  data=%s" % (PORT, DATA))
    srv.serve_forever()


if __name__ == "__main__":
    main()