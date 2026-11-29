#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""给 sign-share.py 注入 IM 消息通道（环信 Easemob）。

改动点：
  1. 常量与正则
  2. http_raw()：支持自定义 header / 原始 body，走中继时同样透给 worker
  3. im_* 系列：凭据 → token → 群列表 → 漫游消息 → 解析
  4. scan_all()：IM 优先、失败回退逐门课程
  5. api_state / api_sign 改调 scan_all / find_activity

由 patch_im.py 反复执行，幂等（已存在就跳过）。
"""
import io
import os

P = os.path.join(os.path.dirname(os.path.abspath(__file__)), "sign-share.py")

CONST_ANCHOR = 'RE_CODE = re.compile(r"code=\'\\+\'([0-9a-zA-Z]+)\'")'

CONST_ADD = '''# ---------------------------------------------------------------- IM（环信）通道
SSO_USER = "https://sso.chaoxing.com/apis/login/userLogin4Uname.do"
EM_TOKEN = "https://a1-vip6.easemob.com/cx-dev/cxstudy/token"
EM_GROUPS = ("https://a1-vip6.easemob.com/cx-dev/cxstudy/users/%s/joined_chatgroups"
             "?detail=true&version=v3&pagenum=1&pagesize=200")
EM_ROAM = "https://a1-vip6.easecdn.com/cx-dev/cxstudy/users/%s/messageroaming"
UA_EM = "Easemob-SDK(Android) 4.9.0.1"
RE_SIGN_URL = re.compile(r"newsign/preSign\\?courseId=(\\d+)&classId=(\\d+)&activePrimaryId=(\\d+)")
RE_IM_TITLE = re.compile(r'"title":"([^"]{0,80})"')
RE_IM_ATYPE = re.compile(r'"atype":(\\d+)')
RE_IM_SUB = re.compile(r'"subTitle":"([^"]{0,40})"')

'''

HTTPRAW_ANCHOR = "def http_get(url, cookie, referer=None):"

HTTPRAW_ADD = '''def http_raw(method, url, headers=None, body=None, timeout=20):
    """带任意 header / 原始 body 的请求；chaoxing 与环信域名都走家宽中继。"""
    headers = headers or {}
    relayable = ("chaoxing.com" in url or "aichaoxing.com" in url
                 or "easemob.com" in url or "easecdn.com" in url)
    if FETCH and relayable:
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
    opener = _opener if not False else urllib.request.build_opener()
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


'''

IM_BLOCK = '''# ---------------------------------------------------------------- 协议：IM 消息通道

_im_cache = {}
_im_lock = threading.Lock()


def _msg_time(sub):
    """消息里的 "11-27 08:18" 只有月日时分，补齐当前年份。"""
    m = re.match(r"(\\d{1,2})-(\\d{1,2})\\s+(\\d{1,2}):(\\d{1,2})", (sub or "").strip())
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


def scan_via_im(cookie):
    """IM 消息通道；不可用时返回 None（调用方回退课程扫描）。"""
    cred = im_credential(cookie)
    if not cred:
        return None
    groups = im_groups(cred)
    if not groups:
        return None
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
    for a in items[:24]:
        fill_info(cookie, a)
    return items


def scan_all(cookie):
    """返回 (items, source, count)；items 为 None 表示两条通道都没拿到东西。"""
    items = scan_via_im(cookie)
    if items is not None:
        return items, "im", len(set(i.get("courseName") for i in items))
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
    items = scan_via_im(cookie)
    if items is not None:
        for a in items:
            if a["activeId"] == active_id:
                return a
    for c in fetch_courses(cookie):
        for it in fetch_activities(cookie, c):
            if it["activeId"] == active_id:
                return fill_info(cookie, it)
    return None


'''

STATE_OLD = '''        items = []
        for c in courses:
            for a in fetch_activities(cookie, c):
                items.append(fill_info(cookie, a))
        items.sort(key=lambda x: x.get("startTime") or 0, reverse=True)'''

STATE_NEW = '''        items, source, count = scan_all(cookie)
        if items is None:
            return self._json({"error": "拿不到课程列表，登录可能已失效"}, 200)
        courses = count
        items.sort(key=lambda x: x.get("startTime") or 0, reverse=True)'''

JSON_OLD = '''            "scanned": len(courses),'''

JSON_NEW = '''            "scanned": courses,
            "source": source,'''


def main():
    s = io.open(P, encoding="utf-8").read()
    changed = []

    if "IM（环信）通道" not in s:
        assert CONST_ANCHOR in s, "const anchor missing"
        s = s.replace(CONST_ANCHOR, CONST_ADD + CONST_ANCHOR, 1)
        changed.append("consts")

    if "def http_raw(" not in s:
        assert HTTPRAW_ANCHOR in s, "http_get anchor missing"
        s = s.replace(HTTPRAW_ANCHOR, HTTPRAW_ADD + HTTPRAW_ANCHOR, 1)
        changed.append("http_raw")

    if "def scan_via_im(" not in s:
        anchor = "def fetch_name(cookie):"
        assert anchor in s, "fetch_name anchor missing"
        s = s.replace(anchor, IM_BLOCK + anchor, 1)
        changed.append("im block")

    if STATE_OLD in s:
        s = s.replace(STATE_OLD, STATE_NEW, 1)
        changed.append("api_state")

    if '"scanned": len(courses),' in s:
        s = s.replace('"scanned": len(courses),', '"scanned": courses,\n            "source": source,', 1)
        changed.append("state json")

    # api_sign 的补齐：优先 IM，避免 36 个请求
    old_fill = '''        if not a.get("courseId") or not a.get("classId"):
            # 从活动列表里补齐 courseId/classId
            for c in fetch_courses(s["cookie"]):
                for it in fetch_activities(s["cookie"], c):
                    if it["activeId"] == aid:
                        a.update({"courseId": it["courseId"], "classId": it["classId"],
                                  "otherId": it["otherId"], "ext": it["ext"],
                                  "title": it.get("title")})
                        break
                if a.get("classId"):
                    break'''
    new_fill = '''        if not a.get("courseId") or not a.get("classId"):
            # 从活动里补齐 courseId/classId（IM 优先，避免逐门课 36 个请求）
            hit = find_activity(s["cookie"], aid)
            if hit:
                a.update({"courseId": hit["courseId"], "classId": hit["classId"],
                          "otherId": hit["otherId"], "ext": hit.get("ext") or "",
                          "title": hit.get("title")})'''
    if old_fill in s:
        s = s.replace(old_fill, new_fill, 1)
        changed.append("api_sign")

    io.open(P, "w", encoding="utf-8", newline="").write(s)
    print("changed:", changed or "nothing (already patched)")


if __name__ == "__main__":
    main()