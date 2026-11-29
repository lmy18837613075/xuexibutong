package com.dsh.cxtodo;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * 「发给朋友代签」的客户端：把本机会话交给自建服务（server/sign-share.py），
 * 换一条临时链接，朋友在浏览器里打开就能替你签，包括拍二维码照片代扫。
 *
 * cookie 上传前做 XOR+Base64 混淆（不是加密，只挡明文抓包）；
 * 服务端只存 token → 会话，链接到期或撤销即失效。
 */
public final class CxShare {

    /** 自建服务地址（nginx /s/ → 127.0.0.1:8093） */
    public static final String BASE = "http://47.105.119.112/s";
    /** 与服务端 CXSHARE_KEY 一致 */
    private static final String APP_KEY = "d4b5db5b84cf6ff9f2fdf0f702c6fccadc0182d6942c372a";
    /** 与服务端 OBF_KEY 一致 */
    private static final byte[] OBF = "xuexibutong-2026-cxshare".getBytes();

    private CxShare() {
    }

    /** 建链接。成功返回 URL，失败返回 null 并把原因写进 err[0]。 */
    public static String create(String cookie, String device, String name,
                                double lat, double lon, String addr,
                                int ttlSec, StringBuilder debug, String[] err) {
        if (cookie == null || cookie.isEmpty()) {
            err[0] = "还没登录";
            return null;
        }
        String body = "{\"c\":\"" + esc(obf(cookie)) + "\""
                + ",\"d\":\"" + esc(device == null ? "" : device) + "\""
                + ",\"n\":\"" + esc(name == null ? "" : name) + "\""
                + ",\"base\":\"" + esc(BASE) + "\""
                + ",\"ttl\":" + ttlSec
                + ",\"lat\":" + fmt(lat) + ",\"lon\":" + fmt(lon)
                + ",\"addr\":\"" + esc(addr == null ? "" : addr) + "\"}";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE + "/api/session").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("X-App-Key", APP_KEY);
            c.setRequestProperty("User-Agent", "cxtodo-share/1.0");
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();
            int code = c.getResponseCode();
            String text = read(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (debug != null) {
                debug.append("share http=").append(code).append('\n');
            }
            if (code != 200) {
                err[0] = "服务端 " + code + (text == null || text.isEmpty() ? "" : ("：" + text));
                return null;
            }
            String url = pick(text, "url");
            if (url.isEmpty()) {
                err[0] = "服务端没返回链接";
                return null;
            }
            if (debug != null) {
                debug.append("share url=").append(url).append('\n');
            }
            return url;
        } catch (Throwable t) {
            err[0] = "连接失败：" + t.getClass().getSimpleName();
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** 撤销一条链接（服务端删会话文件）。 */
    public static boolean revoke(String token) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE + "/api/revoke").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("X-App-Key", APP_KEY);
            OutputStream os = c.getOutputStream();
            os.write(("{\"token\":\"" + esc(token) + "\"}").getBytes("UTF-8"));
            os.flush();
            os.close();
            return c.getResponseCode() == 200;
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    // ------------------------------------------------------------ 工具

    private static String obf(String s) {
        try {
            byte[] raw = s.getBytes("UTF-8");
            byte[] out = new byte[raw.length];
            for (int i = 0; i < raw.length; i++) {
                out[i] = (byte) (raw[i] ^ OBF[i % OBF.length]);
            }
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.6f", v);
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"' || ch == '\\') {
                b.append('\\').append(ch);
            } else if (ch == '\n') {
                b.append("\\n");
            } else if (ch == '\r') {
                b.append("\\r");
            } else if (ch < 0x20) {
                b.append(' ');
            } else {
                b.append(ch);
            }
        }
        return b.toString();
    }

    /** 极简取值：找 "key":"value" 或 "key":value。 */
    private static String pick(String json, String key) {
        if (json == null) {
            return "";
        }
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) {
            return "";
        }
        i = json.indexOf(':', i + key.length() + 2);
        if (i < 0) {
            return "";
        }
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length()) {
            return "";
        }
        if (json.charAt(i) == '"') {
            int j = i + 1;
            StringBuilder b = new StringBuilder();
            while (j < json.length()) {
                char ch = json.charAt(j);
                if (ch == '\\' && j + 1 < json.length()) {
                    b.append(json.charAt(j + 1));
                    j += 2;
                    continue;
                }
                if (ch == '"') {
                    break;
                }
                b.append(ch);
                j++;
            }
            return b.toString();
        }
        int j = i;
        while (j < json.length() && ",}\n\r ".indexOf(json.charAt(j)) < 0) {
            j++;
        }
        return json.substring(i, j).trim();
    }

    private static String read(InputStream in) {
        if (in == null) {
            return "";
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }
}