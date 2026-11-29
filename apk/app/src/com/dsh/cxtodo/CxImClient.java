package com.dsh.cxtodo;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 学习通「消息通知」通道（环信 Easemob IM）。
 *
 * <p>老师发起签到后，学习通会在班级 IM 群里推一条 attachmentType=15 的附件消息，
 * 消息体里直接带签到入口：
 *
 * <pre>
 * {"url":"https://mobilelearn.chaoxing.com/newsign/preSign?courseId=265946659
 *         &amp;classId=151561867&amp;activePrimaryId=4000182989529&amp;general=1&amp;sys=1&amp;ls=1&amp;appType=15&amp;",
 *  "subTitle":"11-27 08:18","title":"位置签到","toolbarType":2,"type":1,
 *  "attachmentType":15}
 * </pre>
 *
 * <p>也就是说：不需要逐门课程请求 activelist，只要拉群消息就能拿到 activeId /
 * courseId / classId / 开始时间 / 签到类型名。链路：
 *
 * <ol>
 *   <li>GET sso.chaoxing.com/apis/login/userLogin4Uname.do → accountInfo.imAccount{username,password}</li>
 *   <li>POST a1-vip6.easemob.com/cx-dev/cxstudy/token → access_token</li>
 *   <li>GET .../users/&lt;username&gt;/joined_chatgroups → 班级群列表（群名=课程名）</li>
 *   <li>POST .../users/&lt;username&gt;/messageroaming {queue:&lt;chatId&gt;@conference.easemob.com} → 消息</li>
 *   <li>消息 msg 字段 Base64 → protobuf；直接在字节流里正则取 preSign 三元组</li>
 * </ol>
 *
 * <p>IM 密码偶尔是 DES/ECB/PKCS5 密文（hex），key 为 {@link #IM_DES_KEY}；已登录时多数是明文。
 */
public final class CxImClient {

    private static final String SSO_USER = "https://sso.chaoxing.com/apis/login/userLogin4Uname.do";
    private static final String EM_TOKEN = "https://a1-vip6.easemob.com/cx-dev/cxstudy/token";
    private static final String EM_GROUPS =
            "https://a1-vip6.easemob.com/cx-dev/cxstudy/users/%s/joined_chatgroups?detail=true&version=v3&pagenum=1&pagesize=200";
    private static final String EM_ROAM =
            "https://a1-vip6.easecdn.com/cx-dev/cxstudy/users/%s/messageroaming";

    private static final String UA_EM = "Easemob-SDK(Android) 4.9.0.1";
    private static final String UA_APP =
            "Mozilla/5.0 (Linux; Android 14; 23127PN0CC) AppleWebKit/537.36"
                    + " (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";
    private static final String IM_DES_KEY = "SL2(M/eD";

    private static final Pattern SIGN_URL = Pattern.compile(
            "newsign/preSign\\?courseId=(\\d+)&classId=(\\d+)&activePrimaryId=(\\d+)");
    private static final Pattern TITLE = Pattern.compile("\"title\":\"([^\"]{0,80})\"");
    private static final Pattern ATYPE = Pattern.compile("\"atype\":(\\d+)");
    private static final Pattern SUBTITLE = Pattern.compile("\"subTitle\":\"([^\"]{0,40})\"");

    /** 单轮最多补详情的活动条数（每条一次 getPPTActiveInfo）。 */
    private static final int MAX_DETAIL = 24;
    private static final int CONCURRENCY = 6;

    private CxImClient() {
    }

    // ------------------------------------------------------------ 数据结构

    static final class Im {
        String username = "";
        String password = "";
        String token = "";
        String uid = "";
    }

    static final class Group {
        String chatId = "";
        String name = "";
        String courseName = "";
    }

    /** 一条签到消息（同一 activeId 可能被多群/多次转发，后面去重）。 */
    static final class Hit {
        String activeId = "";
        String courseId = "";
        String classId = "";
        String courseName = "";
        String title = "";
        String subTitle = "";
        int atype = 0;
        long time = 0;
        /** 按消息标题猜的签到方式，详情接口失败时兜底 */
        String otherId = "0";
    }

    // ------------------------------------------------------------ 对外入口

    /**
     * 用 IM 消息通道扫一遍签到。返回 true 表示通道可用（即使 0 条活动），
     * 调用方据此决定是否还要退回到逐课程 activelist。
     */
    static boolean scanInto(CxSignClient.Account acc, CxSignClient.ScanResult r,
                            CxSignClient.Progress p, boolean[] cancel, long windowMs) {
        if (acc == null || !acc.ready()) {
            return false;
        }
        Im im = login(acc, r.debug);
        if (im == null) {
            return false;
        }
        List<Group> groups = groups(im, r.debug);
        if (groups.isEmpty()) {
            dbg(r.debug, "im groups=0");
            return false;
        }
        r.courseCount = groups.size();
        dbg(r.debug, "im window=" + windowMs + "ms");

        List<Hit> hits = collect(im, groups, r.debug, p, cancel);
        dbg(r.debug, "im groups=" + groups.size() + " hits=" + hits.size());

        long now = System.currentTimeMillis();
        List<Hit> fresh = new ArrayList<Hit>();
        Set<String> seen = new HashSet<String>();
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            if (h.activeId.isEmpty() || !seen.add(h.activeId)) {
                continue;
            }
            // 消息时间未知（0）时保留，交给详情接口判断是否已结束
            if (windowMs > 0 && h.time > 0 && now - h.time > windowMs) {
                continue;
            }
            fresh.add(h);
        }
        dbg(r.debug, "im fresh=" + fresh.size() + "\n");

        int detail = 0;
        for (int i = 0; i < fresh.size(); i++) {
            Hit h = fresh.get(i);
            CxSignClient.Activity a = new CxSignClient.Activity();
            a.activeId = h.activeId;
            a.courseId = h.courseId;
            a.classId = h.classId;
            a.courseName = h.courseName;
            a.title = h.title;
            a.startTime = h.time;
            a.type = h.atype;
            a.otherId = h.otherId;
            a.status = 1;
            if (detail < MAX_DETAIL) {
                detail++;
                // 补 otherId / ifphoto / 位置点 / 结束时间；失败就保留消息里的信息
                CxSignClient.fillInfoFor(acc, a, r);
            }
            a.note = h.subTitle;
            r.items.add(a);
        }
        for (int i = 0; i < r.items.size(); i++) {
            CxSignClient.Activity x = r.items.get(i);
            dbg(r.debug, "active " + x.courseName + " | " + x.title + " | "
                    + x.typeLabel() + " | otherId=" + x.otherId + " | id=" + x.activeId);
        }
        r.debug.append("active-count=").append(r.items.size()).append('\n');
        return true;
    }

    // ------------------------------------------------------------ 登录 / 群 / 消息

    static Im login(CxSignClient.Account acc, StringBuilder debug) {
        String body = http("GET", SSO_USER, acc.cookie, "https://i.chaoxing.com/", null, null);
        if (body == null) {
            dbg(debug, "im sso null");
            return null;
        }
        Map<String, Object> msg = CxJson.child(CxJson.object(body), "msg");
        Map<String, Object> imAcc = CxJson.child(CxJson.child(msg, "accountInfo"), "imAccount");
        if (imAcc == null) {
            dbg(debug, "im accountInfo missing");
            return null;
        }
        Im im = new Im();
        im.username = CxJson.str(imAcc, "username", "");
        im.uid = CxJson.str(imAcc, "uid", "");
        if (im.username.isEmpty()) {
            im.username = im.uid;
        }
        im.password = resolvePassword(CxJson.str(imAcc, "password", ""));
        if (im.username.isEmpty() || im.password.isEmpty()) {
            dbg(debug, "im cred empty");
            return null;
        }
        String payload = "{\"grant_type\":\"password\",\"username\":\"" + esc(im.username)
                + "\",\"password\":\"" + esc(im.password) + "\"}";
        String tb = http("POST", EM_TOKEN, null, null, "application/x-www-form-urlencoded", payload);
        if (tb == null) {
            dbg(debug, "im token null");
            return null;
        }
        Map<String, Object> tok = CxJson.object(tb);
        im.token = CxJson.str(tok, "access_token", "");
        if (im.token.isEmpty()) {
            dbg(debug, "im token empty: " + brief(tb));
            return null;
        }
        String uname = CxJson.str(CxJson.child(tok, "user"), "username", "");
        if (!uname.isEmpty()) {
            im.username = uname;
        }
        dbg(debug, "im token ok user=" + im.username);
        return im;
    }

    static List<Group> groups(Im im, StringBuilder debug) {
        List<Group> out = new ArrayList<Group>();
        String url = String.format(Locale.US, EM_GROUPS, im.username);
        String body = http("GET", url, "Bearer " + im.token, UA_EM, null, null);
        if (body == null) {
            dbg(debug, "im groups null");
            return out;
        }
        List<Object> data = CxJson.list(CxJson.object(body), "data");
        if (data == null) {
            dbg(debug, "im groups empty body " + brief(body));
            return out;
        }
        for (int i = 0; i < data.size(); i++) {
            Map<String, Object> g = CxJson.asMap(data.get(i));
            if (g == null) {
                continue;
            }
            Group grp = new Group();
            grp.chatId = CxJson.str(g, "id", "");
            grp.name = CxJson.str(g, "name", "");
            Map<String, Object> desc = CxJson.object(CxJson.str(g, "description", ""));
            String courseName = CxJson.str(CxJson.child(desc, "courseInfo"), "coursename", "");
            grp.courseName = courseName.isEmpty() ? grp.name : courseName;
            if (!grp.chatId.isEmpty()) {
                out.add(grp);
            }
        }
        return out;
    }

    /** 并发拉所有群的漫游消息，解析成 Hit 列表。 */
    static List<Hit> collect(final Im im, List<Group> groups, StringBuilder debug,
                             final CxSignClient.Progress p, final boolean[] cancel) {
        final List<Hit> all = new ArrayList<Hit>();
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        List<Future<List<Hit>>> futures = new ArrayList<Future<List<Hit>>>();
        for (int i = 0; i < groups.size(); i++) {
            final Group g = groups.get(i);
            futures.add(pool.submit(new Callable<List<Hit>>() {
                @Override
                public List<Hit> call() {
                    if (cancel != null && cancel[0]) {
                        return new ArrayList<Hit>();
                    }
                    return roam(im, g);
                }
            }));
        }
        int done = 0;
        for (int i = 0; i < futures.size(); i++) {
            try {
                List<Hit> got = futures.get(i).get(45, TimeUnit.SECONDS);
                if (got != null && !got.isEmpty()) {
                    all.addAll(got);
                }
            } catch (Exception e) {
                dbg(debug, "im roam err " + e.getClass().getSimpleName());
            }
            done++;
            if (p != null) {
                p.step(done, futures.size(), groups.get(done - 1).courseName);
            }
        }
        pool.shutdownNow();
        return all;
    }

    static List<Hit> roam(Im im, Group g) {
        List<Hit> out = new ArrayList<Hit>();
        String url = String.format(Locale.US, EM_ROAM, im.username);
        String payload = "{\"end\":\"-1\",\"queue\":\"" + g.chatId + "@conference.easemob.com\","
                + "\"start\":\"-1\"}";
        String body = http("POST", url, "Bearer " + im.token, UA_EM,
                "text/plain;charset=UTF-8", payload);
        if (body == null) {
            return out;
        }
        List<Object> msgs = CxJson.list(CxJson.child(CxJson.object(body), "data"), "msgs");
        if (msgs == null) {
            return out;
        }
        for (int i = 0; i < msgs.size(); i++) {
            Map<String, Object> m = CxJson.asMap(msgs.get(i));
            if (m == null) {
                continue;
            }
            String b64 = CxJson.str(m, "msg", "");
            if (b64.isEmpty()) {
                continue;
            }
            byte[] raw;
            try {
                raw = Base64.decode(b64, Base64.DEFAULT);
            } catch (Exception e) {
                continue;
            }
            if (raw == null || raw.length == 0) {
                continue;
            }
            Hit h = parseHit(raw, g);
            if (h != null) {
                out.add(h);
            }
        }
        return out;
    }

    /**
     * 在 protobuf 字节流里找签到附件。
     *
     * <p>不引入 protobuf 运行时：attachment 里的 JSON 是明文 UTF-8，preSign 链接和
     * title/subTitle/atype 都能用正则直接抓，长度前缀只是变噪声，不影响匹配。
     */
    static Hit parseHit(byte[] raw, Group g) {
        String text = new String(raw, java.nio.charset.Charset.forName("UTF-8"));
        Matcher m = SIGN_URL.matcher(text);
        if (!m.find()) {
            return null;
        }
        Hit h = new Hit();
        h.courseId = m.group(1);
        h.classId = m.group(2);
        h.activeId = m.group(3);
        h.courseName = g == null ? "" : g.courseName;

        Matcher t = TITLE.matcher(text);
        if (t.find()) {
            h.title = t.group(1);
        }
        Matcher a = ATYPE.matcher(text);
        if (a.find()) {
            h.atype = parseInt(a.group(1));
        }
        Matcher s = SUBTITLE.matcher(text);
        if (s.find()) {
            h.subTitle = s.group(1);
            h.time = parseTime(s.group(1));
        }
        if (h.title.isEmpty()) {
            h.title = "签到";
        }
        h.otherId = guessOtherId(h.title);
        return h;
    }

    /** 消息标题里带签到方式，详情接口失败时用它兜底。 */
    static String guessOtherId(String title) {
        if (title == null) {
            return "0";
        }
        if (title.contains("二维码")) {
            return "2";
        }
        if (title.contains("手势")) {
            return "3";
        }
        if (title.contains("位置")) {
            return "4";
        }
        if (title.contains("签到码") || title.contains("数字")) {
            return "5";
        }
        return "0";
    }

    /**
     * "11-27 08:18" → 毫秒。
     *
     * <p>消息里只有月日时分，没有年份：SimpleDateFormat 单独解析会得到 1970 年，
     * 必须自己补当前年份，再按「未来时间算去年」修正。
     */
    static long parseTime(String s) {
        if (s == null) {
            return 0;
        }
        String t = s.trim();
        if (t.length() < 8) {
            return 0;
        }
        try {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            int year = cal.get(java.util.Calendar.YEAR);
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            Date d = f.parse(year + "-" + t);
            if (d == null) {
                return 0;
            }
            long ms = d.getTime();
            // 消息时间是开始时间；算出比现在还晚一天，说明是去年同一时刻
            if (ms - System.currentTimeMillis() > 86400000L) {
                d = f.parse((year - 1) + "-" + t);
                if (d != null) {
                    ms = d.getTime();
                }
            }
            return ms;
        } catch (Exception e) {
            return 0;
        }
    }

    // ------------------------------------------------------------ 凭据处理

    /** IM 密码可能是 DES/ECB/PKCS5 的 hex 密文，也可能是明文。 */
    static String resolvePassword(String pwd) {
        if (pwd == null) {
            return "";
        }
        String s = pwd.trim();
        if (s.length() < 16 || s.length() % 2 != 0) {
            return s;
        }
        if (!s.matches("[0-9a-fA-F]+")) {
            return s;
        }
        try {
            byte[] key = IM_DES_KEY.getBytes("UTF-8");
            javax.crypto.spec.SecretKeySpec ks =
                    new javax.crypto.spec.SecretKeySpec(key, "DES");
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("DES/ECB/PKCS5Padding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, ks);
            byte[] out = c.doFinal(hexToBytes(s));
            String plain = new String(out, "UTF-8");
            if (!plain.isEmpty()) {
                return plain;
            }
        } catch (Exception ignored) {
        }
        return s;
    }

    private static byte[] hexToBytes(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // ------------------------------------------------------------ HTTP

    /**
     * @param auth Authorization 头（可为 null）；传入 "Bearer xxx" 时按 token 请求，
     *             传 cookie 时按网页请求
     */
    static String http(String method, String url, String auth, String referer,
                       String contentType, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(false);
            boolean bearer = auth != null && auth.startsWith("Bearer ");
            if (bearer) {
                c.setRequestProperty("Authorization", auth);
            } else if (auth != null && !auth.isEmpty()) {
                c.setRequestProperty("Cookie", auth);
            }
            c.setRequestProperty("User-Agent", bearer ? UA_EM : UA_APP);
            if (referer != null && !referer.isEmpty()) {
                c.setRequestProperty("Referer", referer);
            }
            if (contentType != null) {
                c.setRequestProperty("Content-Type", contentType);
            }
            if (body != null) {
                c.setDoOutput(true);
                byte[] raw = body.getBytes("UTF-8");
                c.setRequestProperty("Content-Length", String.valueOf(raw.length));
                OutputStream os = c.getOutputStream();
                os.write(raw);
                os.flush();
                os.close();
            }
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is == null) {
                return null;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            is.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    // ------------------------------------------------------------ 小工具

    private static void dbg(StringBuilder sb, String line) {
        if (sb != null) {
            sb.append(line).append('\n');
        }
        android.util.Log.d("CxIm", line);
    }

    private static String brief(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}