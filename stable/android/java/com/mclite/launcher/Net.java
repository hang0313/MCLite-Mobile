package com.mclite.launcher;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.Map;

/** 网络请求（JSON / 表单 / 单文件下载），不依赖 Android。 */
public final class Net {

    public static final String UA = "MCLite/3.0 (Android; +https://mclite.local)";
    public static final int TIMEOUT = 30000;

    private Net() { }

    public static String getText(String url) throws IOException {
        return new String(getBytes(url, null, TIMEOUT), "UTF-8");
    }

    public static JSONObject getJson(String url) throws IOException {
        return parseJson(getText(url));
    }

    /** android.jar 的 JSONException 是 checked；统一转成 IOException，调用方只处理一种异常。 */
    private static JSONObject parseJson(String text) throws IOException {
        try {
            return text == null || text.isEmpty() ? new JSONObject() : new JSONObject(text);
        } catch (Exception e) {
            throw new IOException("返回内容不是 JSON：" + snippet(text));
        }
    }

    /** 允许 4xx/5xx：返回 [HTTP 状态码, JSON]，错误响应体也解析出来（Yggdrasil 要读错误信息）。 */
    public static Object[] getJsonAllowError(String url) throws IOException {
        HttpURLConnection c = open(url, "GET", null);
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(Util.readAll(in), "UTF-8");
            JSONObject o;
            try {
                o = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (Exception e) {
                o = new JSONObject();
                try {
                    o.put("error", text);
                } catch (Exception ignored) { }
            }
            return new Object[]{code, o};
        } finally {
            c.disconnect();
        }
    }

    public static byte[] getBytes(String url) throws IOException {
        return getBytes(url, null, TIMEOUT);
    }

    public static byte[] getBytes(String url, Map<String, String> headers, int timeout) throws IOException {
        HttpURLConnection c = open(url, "GET", headers, timeout);
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (code >= 400) {
                String msg = in == null ? "" : new String(Util.readAll(in), "UTF-8");
                throw new IOException("HTTP " + code + (msg.isEmpty() ? "" : "：" + snippet(msg)));
            }
            if (in == null) throw new IOException("服务器没有返回内容");
            try {
                return Util.readAll(in);
            } finally {
                Util.close(in);
            }
        } finally {
            c.disconnect();
        }
    }

    public static JSONObject postJson(String url, JSONObject body, Map<String, String> headers)
            throws IOException {
        byte[] data = body == null ? new byte[0] : body.toString().getBytes("UTF-8");
        HttpURLConnection c = open(url, "POST", headers, TIMEOUT);
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "application/json");
            OutputStream out = c.getOutputStream();
            try {
                out.write(data);
            } finally {
                Util.close(out);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(Util.readAll(in), "UTF-8");
            if (code >= 400) throw new IOException("HTTP " + code + "：" + snippet(text));
            return parseJson(text);
        } finally {
            c.disconnect();
        }
    }

    /** application/x-www-form-urlencoded（微软 OAuth 用）。 */
    public static JSONObject postForm(String url, Map<String, String> form,
                                      Map<String, String> headers) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        byte[] data = sb.toString().getBytes("UTF-8");
        HttpURLConnection c = open(url, "POST", headers, TIMEOUT);
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            OutputStream out = c.getOutputStream();
            try {
                out.write(data);
            } finally {
                Util.close(out);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(Util.readAll(in), "UTF-8");
            JSONObject o = parseJson(text);
            try {
                o.put("__status", code);
            } catch (Exception ignored) { }
            return o;
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String method, Map<String, String> headers)
            throws IOException {
        return open(url, method, headers, TIMEOUT);
    }

    private static HttpURLConnection open(String url, String method, Map<String, String> headers,
                                         int timeout) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(Math.min(15000, timeout));
        c.setReadTimeout(timeout);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "*/*");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
        }
        return c;
    }

    public static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    private static String snippet(String s) {
        s = s == null ? "" : s.replace('\n', ' ').trim();
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    // ---------------- 校验 ----------------

    public static String sha1(File f) throws IOException {
        return digest("SHA-1", f);
    }

    public static String sha1(byte[] data) throws IOException {
        return digest("SHA-1", data);
    }

    public static String sha256(File f) throws IOException {
        return digest("SHA-256", f);
    }

    private static String digest(String alg, File f) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance(alg);
        } catch (Exception e) {
            throw new IOException(e.getMessage());
        }
        InputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally {
            Util.close(in);
        }
        return hex(md.digest());
    }

    private static String digest(String alg, byte[] data) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance(alg);
            return hex(md.digest(data));
        } catch (Exception e) {
            throw new IOException(e.getMessage());
        }
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 15, 16));
            sb.append(Character.forDigit(x & 15, 16));
        }
        return sb.toString();
    }

    /** 单文件下载（不续传；用于皮肤、组件、安装包这类小文件）。 */
    public static void download(String url, File dest) throws IOException {
        File dir = dest.getParentFile();
        if (dir != null) dir.mkdirs();
        HttpURLConnection c = open(url, "GET", null);
        try {
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            OutputStream out = new FileOutputStream(dest);
            try {
                Util.copy(in, out);
            } finally {
                Util.close(in);
                Util.close(out);
            }
        } finally {
            c.disconnect();
        }
    }

    public static JSONObject headersToJson(Map<String, String> h) {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, String> e : h.entrySet()) {
            try {
                o.put(e.getKey(), e.getValue());
            } catch (Exception ignored) { }
        }
        return o;
    }

    public static void copyHeaders(JSONObject src, Map<String, String> dst) {
        Iterator<String> it = src.keys();
        while (it.hasNext()) {
            String k = it.next();
            dst.put(k, src.optString(k));
        }
    }
}
