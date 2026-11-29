package com.dsh.cxtodo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON 读取器：只为签到接口（activelist / getPPTActiveInfo）的响应服务。
 *
 * 工程约定零第三方依赖，作业抓取走 HTML 正则；签到接口是 JSON，正则分不清嵌套，
 * 所以这里手写一个递归下降解析器，只做「读」不做「写」：
 *   Map&lt;String,Object&gt; / List&lt;Object&gt; / String / Double / Boolean / null
 * 解析失败一律返回 null，让调用方退化成「没有数据」，绝不抛到 UI 线程。
 */
public final class CxJson {

    private final String src;
    private int pos;

    private CxJson(String s) {
        this.src = s;
        this.pos = 0;
    }

    public static Object parse(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        CxJson p = new CxJson(text);
        try {
            p.ws();
            Object v = p.value();
            return v;
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(String text) {
        Object o = parse(text);
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object o) {
        return o instanceof List ? (List<Object>) o : null;
    }

    public static Map<String, Object> child(Object o, String key) {
        Map<String, Object> m = asMap(o);
        return m == null ? null : asMap(m.get(key));
    }

    public static List<Object> list(Object o, String key) {
        Map<String, Object> m = asMap(o);
        return m == null ? null : asList(m.get(key));
    }

    public static String str(Object o, String key) {
        Map<String, Object> m = asMap(o);
        if (m == null) {
            return "";
        }
        Object v = m.get(key);
        if (v == null) {
            return "";
        }
        // id / otherId / classId 在接口里有时是数字：不要吐成 "123456.0"
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                return String.valueOf((long) d);
            }
            return String.valueOf(d);
        }
        return String.valueOf(v);
    }

    public static String str(Object o, String key, String dft) {
        String v = str(o, key);
        return v.isEmpty() ? dft : v;
    }

    public static long num(Object o, String key, long dft) {
        Map<String, Object> m = asMap(o);
        if (m == null) {
            return dft;
        }
        Object v = m.get(key);
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (Throwable ignored) {
                return dft;
            }
        }
        return dft;
    }

    public static int intOf(Object o, String key, int dft) {
        long v = num(o, key, dft);
        return (int) v;
    }

    public static double dbl(Object o, String key, double dft) {
        Map<String, Object> m = asMap(o);
        if (m == null) {
            return dft;
        }
        Object v = m.get(key);
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim());
            } catch (Throwable ignored) {
                return dft;
            }
        }
        return dft;
    }

    // ------------------------------------------------------------ 解析

    private Object value() {
        char c = peek();
        if (c == '{') {
            return obj();
        }
        if (c == '[') {
            return arr();
        }
        if (c == '"') {
            return string();
        }
        if (c == 't' && src.startsWith("true", pos)) {
            pos += 4;
            return Boolean.TRUE;
        }
        if (c == 'f' && src.startsWith("false", pos)) {
            pos += 5;
            return Boolean.FALSE;
        }
        if (c == 'n' && src.startsWith("null", pos)) {
            pos += 4;
            return null;
        }
        return number();
    }

    private Map<String, Object> obj() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        pos++; // {
        ws();
        if (peek() == '}') {
            pos++;
            return m;
        }
        while (pos < src.length()) {
            ws();
            String k = string();
            ws();
            if (peek() == ':') {
                pos++;
            }
            ws();
            m.put(k, value());
            ws();
            char c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == '}') {
                pos++;
                break;
            }
            break;
        }
        return m;
    }

    private List<Object> arr() {
        List<Object> l = new ArrayList<Object>();
        pos++; // [
        ws();
        if (peek() == ']') {
            pos++;
            return l;
        }
        while (pos < src.length()) {
            ws();
            l.add(value());
            ws();
            char c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == ']') {
                pos++;
                break;
            }
            break;
        }
        return l;
    }

    private String string() {
        if (peek() != '"') {
            return "";
        }
        pos++;
        StringBuilder sb = new StringBuilder();
        while (pos < src.length()) {
            char c = src.charAt(pos++);
            if (c == '"') {
                break;
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (pos >= src.length()) {
                break;
            }
            char e = src.charAt(pos++);
            switch (e) {
                case 'n':
                    sb.append('\n');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case 'u':
                    if (pos + 4 <= src.length()) {
                        try {
                            sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                        } catch (Throwable ignored) {
                        }
                        pos += 4;
                    }
                    break;
                default:
                    sb.append(e);
            }
        }
        return sb.toString();
    }

    private Object number() {
        int start = pos;
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                pos++;
            } else {
                break;
            }
        }
        if (start == pos) {
            pos++;
            return null;
        }
        try {
            return Double.valueOf(src.substring(start, pos));
        } catch (Throwable t) {
            return null;
        }
    }

    private char peek() {
        return pos < src.length() ? src.charAt(pos) : '\0';
    }

    private void ws() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\uFEFF') {
                pos++;
            } else {
                break;
            }
        }
    }
}