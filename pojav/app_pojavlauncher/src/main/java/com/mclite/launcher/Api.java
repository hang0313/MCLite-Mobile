package com.mclite.launcher;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 极简 API 路由：把 /api/... 请求转给各个模块。
 *
 * 和 PC 版 launcher.py 的约定一致：返回 {"ok":true, ...}；
 * 业务错误抛 ApiException（HTTP 400，body {"ok":false,"error":...}）；
 * 二进制接口返回 Api.Bytes；流式接口（/api/launch）返回 Api.Streamer。
 */
public final class Api {

    public interface StreamEmitter {
        void emit(JSONObject event);
    }

    public interface Streamer {
        void run(StreamEmitter emit) throws Exception;
    }

    public static final class Bytes {
        public final byte[] data;
        public final String mime;

        public Bytes(byte[] data, String mime) {
            this.data = data;
            this.mime = mime;
        }
    }

    public interface Module {
        /** 未处理返回 null。 */
        Object get(String path, Map<String, String> q) throws Exception;

        Object post(String path, Map<String, String> q, JSONObject body,
                    byte[] raw, Map<String, String> headers) throws Exception;
    }

    private static final List<Module> MODULES = new ArrayList<Module>();

    private Api() { }

    public static synchronized void register(Module m) {
        if (m != null) MODULES.add(m);
    }

    public static Object get(String path, Map<String, String> q) throws Exception {
        for (Module m : MODULES) {
            Object r = m.get(path, q);
            if (r != null) return r;
        }
        return notFound(path);
    }

    public static Object post(String path, Map<String, String> q, JSONObject body,
                              byte[] raw, Map<String, String> headers) throws Exception {
        for (Module m : MODULES) {
            Object r = m.post(path, q, body, raw, headers);
            if (r != null) return r;
        }
        return notFound(path);
    }

    private static Object notFound(String path) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", "未知接口 " + path);
        } catch (Exception ignored) { }
        return o;
    }

    public static String q(Map<String, String> q, String key, String def) {
        String v = q == null ? null : q.get(key);
        return v == null || v.isEmpty() ? def : v;
    }

    public static int qi(Map<String, String> q, String key, int def) {
        try {
            return Integer.parseInt(String.valueOf(q(q, key, String.valueOf(def))).trim());
        } catch (Exception e) {
            return def;
        }
    }

    public static boolean qb(Map<String, String> q, String key, boolean def) {
        String v = q(q, key, def ? "1" : "0").toLowerCase();
        return !("0".equals(v) || "false".equals(v) || "no".equals(v));
    }
}
