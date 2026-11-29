package com.dsh.cxtodo;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 学习通代签到协议层（不依赖无障碍、不依赖学习通 App）。
 *
 * 链路（与 cxOrz/chaoxing-signin 的 server 端、aquamarine5/ChaoxingSignFaker 的 signer 一致）：
 *
 *   GET /v2/apis/active/student/activelist?courseId=&classId=      → 课程内活动列表（JSON）
 *   GET /v2/apis/active/getPPTActiveInfo?activeId=                 → 单个活动详情（类型/位置点/验证码）
 *   GET /newsign/preSign?courseId=&classId=&activePrimaryId=&...    → 预签到（写一条签到记录）
 *   GET /pptSign/analysis?aid=                                     → 取本次签到的 code
 *   GET /pptSign/analysis2?code=                                   → 回填 code（设备指纹校验一环）
 *   POST /pptSign/stuSignajax                                      → 正式签到（form）
 *
 * 类型（otherId）：
 *   0 普通签到（ifphoto==1 时是拍照签到）  2 二维码签到  3 手势签到  4 位置签到  5 签到码签到
 *
 * 正式签到返回体是裸文本，语义见 {@link #parseSignResult}：
 *   success / success2 / 您已签到过了 / fail-need-qrcode / errorLocation_xx / validate_xxx / [face]...
 */
public class CxSignClient {

    public static final String MOOC = "https://mooc1.chaoxing.com";
    public static final String MOBILE = "https://mobilelearn.chaoxing.com";
    public static final String MOBILE_DATA = "https://data-xxt.aichaoxing.com";
    public static final String PASSPORT = "https://passport2.chaoxing.com";

    private static final String UA = "Mozilla/5.0 (Linux; Android 14; 23127PN0CC) AppleWebKit/537.36"
            + " (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    private static final Pattern CODE_PATTERN =
            Pattern.compile("code='\\+'([0-9a-zA-Z]+)'");
    private static final Pattern NAME_A =
            Pattern.compile("messageName\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern NAME_B =
            Pattern.compile("id=\"messageName\"[^>]*>([^<]{1,40})<");

    private CxSignClient() {
    }

    // ------------------------------------------------------------ 模型

    /** 签到身份：cookie 里的 _uid / fid，加上 accountManage 里的姓名与本地 deviceCode。 */
    public static final class Account {
        public String cookie = "";
        public String uid = "";
        public String fid = "0";
        public String name = "";
        public String deviceCode = "";

        public boolean ready() {
            return !cookie.isEmpty() && !uid.isEmpty();
        }
    }

    /** 一条进行中的签到活动。 */
    public static final class Activity {
        public String activeId = "";
        public String courseId = "";
        public String classId = "";
        public String courseName = "";
        public String title = "";
        public String otherId = "0";
        public int type = 0;
        public int status = 0;
        public long startTime = 0;
        public long endTime = 0;
        public boolean ifphoto = false;
        public boolean ifopenAddress = false;
        public boolean ifNeedVCode = false;
        public double locLat = 0;
        public double locLon = 0;
        public int locRange = 0;
        public String extJson = "";
        /** todo / signing / signed / failed */
        public String state = "todo";
        public String note = "";

        public String typeLabel() {
            if ("2".equals(otherId)) {
                return "二维码签到";
            }
            if ("3".equals(otherId)) {
                return "手势签到";
            }
            if ("4".equals(otherId)) {
                return "位置签到";
            }
            if ("5".equals(otherId)) {
                return "签到码签到";
            }
            return ifphoto ? "拍照签到" : "普通签到";
        }

        /** 是否只能由用户补一个码（手势/签到码/二维码）。 */
        public boolean needsCode() {
            return "2".equals(otherId) || "3".equals(otherId) || "5".equals(otherId);
        }
    }

    public static final class ScanResult {
        public final List<Activity> items = new ArrayList<Activity>();
        /** 本次用到的课程列表，调用方可缓存给下次轮询复用。 */
        public List<CxClient.Course> courses = new ArrayList<CxClient.Course>();
        public int courseCount;
        public int scanned;
        public String error;
        public final StringBuilder debug = new StringBuilder();
    }

    public interface Progress {
        void step(int done, int total, String course);
    }

    /** 签到结果：ok + 归类后的 hint + 服务端原文。 */
    public static final class SignResult {
        public boolean ok = false;
        public String hint = "other";
        public String message = "";
        public double distance = -1;

        static SignResult of(boolean ok, String hint, String message) {
            SignResult r = new SignResult();
            r.ok = ok;
            r.hint = hint;
            r.message = message;
            return r;
        }
    }

    // ------------------------------------------------------------ 身份

    /** 从 cookie 串解析 uid / fid，并补一个持久化的 deviceCode。 */
    public static Account account(String cookie, String deviceCode) {
        Account a = new Account();
        a.cookie = cookie == null ? "" : cookie;
        a.deviceCode = (deviceCode == null || deviceCode.isEmpty())
                ? UUID.randomUUID().toString().replace("-", "")
                : deviceCode;
        String[] parts = a.cookie.split(";");
        for (int i = 0; i < parts.length; i++) {
            String[] kv = parts[i].trim().split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            if ("_uid".equals(kv[0]) || "UID".equals(kv[0])) {
                a.uid = kv[1].trim();
            } else if ("fid".equals(kv[0])) {
                a.fid = kv[1].trim();
            }
        }
        if (a.fid.isEmpty()) {
            a.fid = "0";
        }
        return a;
    }

    /**账号姓名：accountManage 页面里抓 messageName；拿不到就留空（签到接口多数容错）。 */
    public static void fillName(Account acc, StringBuilder debug) {
        if (!acc.name.isEmpty()) {
            return;
        }
        String body = httpGet(PASSPORT + "/mooc/accountManage", acc.cookie, PASSPORT + "/", debug);
        if (body == null) {
            return;
        }
        Matcher a = NAME_A.matcher(body);
        if (a.find()) {
            acc.name = CxClient.clean(a.group(1));
        } else {
            Matcher b = NAME_B.matcher(body);
            if (b.find()) {
                acc.name = CxClient.clean(b.group(1));
            }
        }
        if (debug != null) {
            debug.append("name=").append(acc.name.isEmpty() ? "(空)" : acc.name).append('\n');
        }
    }

    // ------------------------------------------------------------ 扫描进行中的签到

    /**
     * 遍历课程查进行中的签到活动。
     *
     * @param windowMs 活动开始后多久内仍算「可签」，默认 3 小时（老师拖堂/手机晚看都覆盖）
     */
    public static ScanResult scan(Account acc, Progress p, boolean[] cancel, long windowMs) {
        return scan(acc, null, p, cancel, windowMs);
    }

    /**
     * @param cached 上次拿到的课程列表；非空时不再请求 /visit/courses（自动轮询用，省 1 个请求）
     */
    public static ScanResult scan(Account acc, List<CxClient.Course> cached, Progress p,
                                  boolean[] cancel, long windowMs) {
        ScanResult r = new ScanResult();
        // 首选消息通道：读班级群 IM 消息，直接拿到 activeId，不必逐门课程请求 activelist
        if (CxImClient.scanInto(acc, r, p, cancel, windowMs)) {
            return r;
        }
        r.items.clear();
        r.debug.append("im 不可用，回退逐课程扫描\n");
        List<CxClient.Course> courses = (cached != null && !cached.isEmpty())
                ? cached : CxClient.fetchCourses(acc.cookie, r.debug);
        r.courses = courses;
        r.courseCount = courses.size();
        if (courses.isEmpty()) {
            r.error = "没拿到课程列表，登录可能已失效";
            return r;
        }
        long now = System.currentTimeMillis();
        int scanned = 0;
        for (int i = 0; i < courses.size(); i++) {
            if (cancel != null && cancel[0]) {
                r.error = "已取消";
                break;
            }
            CxClient.Course c = courses.get(i);
            scanned++;
            if (p != null) {
                p.step(scanned, courses.size(), c.name);
            }
            List<Activity> got = scanCourse(acc, c, now, windowMs, r);
            if (!got.isEmpty()) {
                for (int k = 0; k < got.size(); k++) {
                    if (indexOf(r.items, got.get(k).activeId) < 0) {
                        r.items.add(got.get(k));
                    }
                }
            }
            try {
                Thread.sleep(180);
            } catch (InterruptedException ignored) {
            }
        }
        r.scanned = scanned;
        for (int i = 0; i < r.items.size(); i++) {
            r.debug.append("active ").append(r.items.get(i).courseName).append(' ')
                    .append(r.items.get(i).typeLabel()).append(" id=")
                    .append(r.items.get(i).activeId).append('\n');
        }
        r.debug.append("active-count=").append(r.items.size()).append('\n');
        return r;
    }

    private static int indexOf(List<Activity> list, String activeId) {
        for (int i = 0; i < list.size(); i++) {
            if (activeId.equals(list.get(i).activeId)) {
                return i;
            }
        }
        return -1;
    }

    private static List<Activity> scanCourse(Account acc, CxClient.Course c, long now,
                                             long windowMs, ScanResult r) {
        List<Activity> out = new ArrayList<Activity>();
        String url = MOBILE + "/v2/apis/active/student/activelist?fid=0&showNotStartedActive=0"
                + "&courseId=" + c.courseId + "&classId=" + c.classId + "&_=" + now;
        String body = httpGet(url, acc.cookie, MOBILE + "/", r == null ? null : r.debug);
        if (body == null) {
            return out;
        }
        Map<String, Object> root = CxJson.object(body);
        Map<String, Object> data = CxJson.child(root, "data");
        List<Object> arr = CxJson.list(data, "activeList");
        if (arr == null) {
            String err = CxJson.str(root, "errorMsg", "");
            r.debug.append("no-list ").append(c.name)
                    .append(err.isEmpty() ? "" : " ").append(err).append('\n');
            return out;
        }
        for (int i = 0; i < arr.size(); i++) {
            Object item = arr.get(i);
            int type = CxJson.intOf(item, "type", 0);
            int status = CxJson.intOf(item, "status", 0);
            if (type != 2 && type != 74) {
                continue;
            }
            if (status != 1) {
                continue;
            }
            long start = CxJson.num(item, "startTime", 0);
            if (start <= 0) {
                start = CxJson.num(item, "starttime", 0);
            }
            if (start > 0 && now - start > windowMs) {
                continue;
            }
            String otherId = CxJson.str(item, "otherId", "0");
            if ("".equals(otherId)) {
                otherId = "0";
            }
            try {
                int oid = Integer.parseInt(otherId.trim());
                if (oid < 0 || oid > 5) {
                    continue;
                }
            } catch (Throwable t) {
                continue;
            }
            Activity a = new Activity();
            a.activeId = CxJson.str(item, "id", "");
            if (a.activeId.isEmpty()) {
                continue;
            }
            a.courseId = c.courseId;
            a.classId = c.classId;
            a.courseName = c.name;
            a.title = CxJson.str(item, "nameOne", "签到");
            a.otherId = otherId.trim();
            a.type = type;
            a.status = status;
            a.startTime = start;
            a.endTime = CxJson.num(item, "endTime", 0);
            Map<String, Object> ext = CxJson.child(data, "ext");
            Map<String, Object> itemExt = CxJson.child(item, "ext");
            a.extJson = toJson(itemExt != null ? itemExt : ext);
            fillInfo(acc, a, r);
            out.add(a);
        }
        return out;
    }

    /** 给 IM 通道复用：用消息里的 activeId 补 otherId/位置/结束时间。 */
    static void fillInfoFor(Account acc, Activity a, ScanResult r) {
        fillInfo(acc, a, r);
    }

    /** 活动详情：补 otherId/ifphoto/位置点/验证码/结束时间。失败保留 activelist 里的值。 */
    private static void fillInfo(Account acc, Activity a, ScanResult r) {
        String body = httpGet(MOBILE + "/v2/apis/active/getPPTActiveInfo?activeId=" + a.activeId,
                acc.cookie, MOBILE + "/", r == null ? null : r.debug);
        if (body == null) {
            return;
        }
        Map<String, Object> data = CxJson.child(CxJson.object(body), "data");
        if (data == null) {
            return;
        }
        String oid = CxJson.str(data, "otherId", "");
        if (!oid.isEmpty()) {
            a.otherId = oid;
        }
        a.ifphoto = CxJson.intOf(data, "ifphoto", 0) == 1;
        a.ifopenAddress = CxJson.intOf(data, "ifopenAddress", 0) == 1;
        a.ifNeedVCode = CxJson.intOf(data, "ifNeedVCode", 0) == 1;
        long end = CxJson.num(data, "endtime", 0);
        if (end <= 0) {
            end = CxJson.num(data, "endTime", 0);
        }
        if (end > 0) {
            a.endTime = end;
        }
        a.locLat = CxJson.dbl(data, "locationLatitude", 0);
        a.locLon = CxJson.dbl(data, "locationLongitude", 0);
        a.locRange = CxJson.intOf(data, "locationRange", 0);
        if (a.courseId.isEmpty()) {
            a.courseId = CxJson.str(data, "courseId", "");
        }
        if (a.classId.isEmpty()) {
            a.classId = CxJson.str(data, "clazzid", "");
        }
    }

    /** 手输 activeId 时构建活动（二维码内容里只有 id/enc 的情况）。 */
    public static Activity activityOf(Account acc, String activeId, StringBuilder debug) {
        Activity a = new Activity();
        a.activeId = activeId;
        fillInfo(acc, a, null);
        if (debug != null) {
            debug.append("info ").append(activeId).append(" otherId=").append(a.otherId)
                    .append(" course=").append(a.courseId).append('/').append(a.classId).append('\n');
        }
        return a;
    }

    // ------------------------------------------------------------ 预签

    /** 预签到 + analysis/analysis2。返回 null 表示可以正式签，否则是错误文案。 */
    public static String preSign(Account acc, Activity a, StringBuilder debug) {
        String url = MOBILE + "/newsign/preSign?courseId=" + enc(a.courseId)
                + "&classId=" + enc(a.classId)
                + "&activePrimaryId=" + enc(a.activeId)
                + "&general=1&sys=1&ls=1&appType=15&tid=&uid=" + enc(acc.uid) + "&ut=s";
        Resp resp = request("GET", url, acc.cookie, MOBILE + "/", null, false, debug);
        boolean ok = resp != null && resp.code == 200
                && !resp.body.contains("校验失败，未查询到活动数据");
        if (!ok) {
            // 新域名 + 旧 Host 的 POST 版本（ChaoxingSignFaker 主用这条）
            String url2 = MOBILE_DATA + "/newsign/preSign?courseId=" + enc(a.courseId)
                    + "&classId=" + enc(a.classId) + "&activePrimaryId=" + enc(a.activeId)
                    + "&general=1&sys=1&ls=1&appType=15&uid=" + enc(acc.uid)
                    + "&isTeacherViewOpen=0";
            Map<String, String> form = new LinkedHashMap<String, String>();
            form.put("ext", a.extJson == null ? "" : a.extJson);
            Resp r2 = request("POST", url2, acc.cookie, MOBILE + "/", form, true, debug);
            ok = r2 != null && r2.code == 200;
            resp = r2;
        }
        if (!ok) {
            if (debug != null) {
                debug.append("presign-fail code=").append(resp == null ? -1 : resp.code).append('\n');
            }
            return "预签到失败（活动可能已结束、或账号不在该班级）";
        }
        // analysis → code
        String analysis = httpGet(MOBILE + "/pptSign/analysis?vs=1&DB_STRATEGY=RANDOM&aid="
                + enc(a.activeId), acc.cookie, MOBILE + "/", debug);
        if (analysis != null) {
            Matcher m = CODE_PATTERN.matcher(analysis);
            if (m.find()) {
                httpGet(MOBILE + "/pptSign/analysis2?DB_STRATEGY=RANDOM&code=" + enc(m.group(1)),
                        acc.cookie, MOBILE + "/", debug);
            } else if (debug != null) {
                debug.append("analysis-no-code len=").append(analysis.length()).append('\n');
            }
        }
        try {
            Thread.sleep(420);
        } catch (InterruptedException ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------ 正式签到

    /**
     * 提交签到。
     *
     * @param signCode 手势顺序码（如 12369）或 4 位签到码；不需要时传 null
     * @param enc      二维码里的 enc；不需要时传 null
     * @param objectId 拍照签到的图片 objectId；可为 null（无图直签）
     * @param lat/lon  位置签到的坐标；非位置签到忽略
     */
    public static SignResult sign(Account acc, Activity a, String signCode, String enc,
                                  String objectId, double lat, double lon, String address,
                                  StringBuilder debug) {
        Map<String, String> f = new LinkedHashMap<String, String>();
        boolean loc = "4".equals(a.otherId);
        f.put("name", acc.name);
        f.put("activeId", a.activeId);
        if (!a.courseId.isEmpty()) {
            f.put("courseId", a.courseId);
        }
        if (!a.classId.isEmpty()) {
            f.put("classId", a.classId);
        }
        f.put("uid", acc.uid);
        f.put("clientip", "");
        f.put("appType", "15");
        f.put("fid", acc.fid);
        f.put("deviceCode", acc.deviceCode);
        if (loc) {
            String la = fmt(lat);
            String lo = fmt(lon);
            f.put("latitude", la);
            f.put("longitude", lo);
            f.put("address", address == null ? "" : address);
            f.put("ifTiJiao", "1");
            f.put("locationResult", "{\"result\":1,\"address\":" + jsonStr(address == null ? "" : address)
                    + ",\"latitude\":" + la + ",\"longitude\":" + lo + "}");
        } else {
            f.put("latitude", "-1");
            f.put("longitude", "-1");
        }
        if (signCode != null && !signCode.isEmpty()) {
            f.put("signCode", signCode);
        }
        if (enc != null && !enc.isEmpty()) {
            f.put("enc", enc);
        }
        if (objectId != null && !objectId.isEmpty()) {
            f.put("objectId", objectId);
        }
        Resp resp = request("POST", MOBILE + "/pptSign/stuSignajax", acc.cookie,
                MOBILE + "/newsign/preSign", f, true, debug);
        if (resp == null) {
            return SignResult.of(false, "net", "网络请求失败");
        }
        if (resp.code != 200) {
            return SignResult.of(false, "http", "HTTP " + resp.code);
        }
        return parseSignResult(resp.body.trim());
    }

    /** 服务端返回体 → 归类结果。语义与 ChaoxingSignFaker 的 checkSignResult 一致。 */
    static SignResult parseSignResult(String body) {
        if (body == null) {
            return SignResult.of(false, "other", "空响应");
        }
        String b = body.trim();
        if ("success".equals(b)) {
            return SignResult.of(true, "success", "签到成功");
        }
        if (b.contains("您已签到过了") || b.contains("已签到")) {
            return SignResult.of(true, "already", "已经签过了");
        }
        if ("success2".equals(b)) {
            return SignResult.of(false, "ended", "签到已结束或迟到了");
        }
        if ("fail-need-qrcode".equals(b)) {
            return SignResult.of(false, "needqr", "需要二维码里的 enc");
        }
        if ("签到失败，请重新扫描。".equals(b)) {
            return SignResult.of(false, "qrexpired", "二维码已过期，请重新扫");
        }
        if (b.startsWith("errorLocation")) {
            SignResult r = SignResult.of(false, "location", "位置不在范围内");
            String d = b.replace("errorLocation", "").replace("_", "").trim();
            try {
                r.distance = Double.parseDouble(d.replaceAll("[^0-9.]", ""));
            } catch (Throwable ignored) {
            }
            return r;
        }
        if (b.startsWith("validate")) {
            return SignResult.of(false, "captcha", "服务端要求滑块验证码");
        }
        if (b.startsWith("[face]")) {
            return SignResult.of(false, "face", b.substring(6));
        }
        if (b.contains("同一设备不允许重复签到")) {
            return SignResult.of(false, "device", "同一设备不允许重复签到");
        }
        if (b.contains("请先登录") || b.contains("请重新登录")) {
            return SignResult.of(false, "login", "登录态失效，回上一页重新登录");
        }
        if (b.contains("未查询到签到")) {
            return SignResult.of(false, "noactive", b);
        }
        return SignResult.of(false, "other", b.isEmpty() ? "无返回内容" : b);
    }

    /** 校验手势/签到码（checkSignCode），返回 true 表示这个码对。 */
    public static boolean checkCode(Account acc, Activity a, String code, StringBuilder debug) {
        String body = httpGet(MOBILE + "/widget/sign/pcStuSignController/checkSignCode?activeId="
                        + enc(a.activeId) + "&signCode=" + enc(code),
                acc.cookie, MOBILE + "/", debug);
        if (body == null) {
            return false;
        }
        Map<String, Object> o = CxJson.object(body);
        return CxJson.intOf(o, "result", 0) == 1;
    }

    // ------------------------------------------------------------ HTTP

    private static final class Resp {
        int code;
        String body = "";
        String location = "";
        String host = MOBILE;
    }

    private static String httpGet(String url, String cookie, String referer, StringBuilder debug) {
        Resp r = request("GET", url, cookie, referer, null, true, debug);
        return r == null ? null : r.body;
    }

    private static Resp request(String method, String rawUrl, String cookie, String referer,
                                Map<String, String> form, boolean follow, StringBuilder debug) {
        HttpURLConnection c = null;
        try {
            String url = rawUrl;
            byte[] payload = null;
            if (form != null) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : form.entrySet()) {
                    if (sb.length() > 0) {
                        sb.append('&');
                    }
                    sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
                }
                payload = sb.toString().getBytes("UTF-8");
            }
            URL u = new URL(url);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(18000);
            c.setRequestMethod(method);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Cookie", cookie == null ? "" : cookie);
            // data-xxt.aichaoxing.com 是 mobilelearn 的新入口，服务端只认老 Host
            if (url.contains("aichaoxing.com")) {
                c.setRequestProperty("Host", "mobilelearn.chaoxing.com");
            }
            c.setRequestProperty("Referer", referer == null ? MOBILE + "/" : referer);
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            c.setRequestProperty("X-Requested-With", "XMLHttpRequest");
            c.setInstanceFollowRedirects(follow);
            if (payload != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type",
                        "application/x-www-form-urlencoded; charset=UTF-8");
                c.setFixedLengthStreamingMode(payload.length);
                OutputStream os = c.getOutputStream();
                os.write(payload);
                os.flush();
                os.close();
            }
            Resp r = new Resp();
            r.code = c.getResponseCode();
            r.location = c.getHeaderField("Location") == null ? "" : c.getHeaderField("Location");
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                in.close();
                r.body = new String(bos.toByteArray(), "UTF-8");
            }
            if (debug != null && r.code != 200) {
                debug.append("HTTP ").append(r.code).append(' ').append(tail(url)).append('\n');
            }
            return r;
        } catch (Throwable t) {
            if (debug != null) {
                debug.append("EX ").append(t.getClass().getSimpleName()).append(' ')
                        .append(tail(rawUrl)).append('\n');
            }
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String tail(String url) {
        if (url == null) {
            return "";
        }
        return url.length() > 80 ? url.substring(url.length() - 80) : url;
    }

    static String enc(String s) {
        if (s == null) {
            return "";
        }
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.6f", v);
    }

    private static String jsonStr(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"' || ch == '\\') {
                sb.append('\\');
            }
            sb.append(ch == '\n' ? ' ' : ch);
        }
        return sb.append('"').toString();
    }

    /** 把 ext 对象重新序列化（preSign 的 POST 版本要原样回传）。 */
    @SuppressWarnings("unchecked")
    static String toJson(Object o) {
        if (o == null) {
            return "";
        }
        if (o instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            Map<String, Object> m = (Map<String, Object>) o;
            boolean first = true;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(jsonStr(e.getKey())).append(':').append(toJson(e.getValue()));
            }
            return sb.append('}').toString();
        }
        if (o instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            List<Object> l = (List<Object>) o;
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(toJson(l.get(i)));
            }
            return sb.append(']').toString();
        }
        if (o instanceof String) {
            return jsonStr((String) o);
        }
        if (o instanceof Boolean) {
            return String.valueOf(o);
        }
        if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                return String.valueOf(((Number) o).longValue());
            }
            return String.valueOf(d);
        }
        return "null";
    }
}