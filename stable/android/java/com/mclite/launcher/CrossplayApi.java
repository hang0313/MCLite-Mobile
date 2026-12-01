package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;

/**
 * Java ↔ 基岩版互通联机（core/crossplay.py 的手机版占位实现）。
 *
 * PC 版的做法是：在同一台机器上跑官方 Java 服务端 + Geyser 独立版，
 * Java 玩家走 TCP 25565、基岩玩家走 UDP 19132，由 Geyser 把基岩协议翻译成 Java 协议。
 * 这需要能起 JVM 进程、能装 Java 17+ 并能常驻后台——安卓上这些都不成立，
 * 所以手机版不假装能开房：状态接口返回一个结构完整的 idle，让前端页面正常显示；
 * prepare/start/stop 明确抛 ApiException，前端会 toast 出可读的中文提示而不是崩掉。
 */
public final class CrossplayApi implements Api.Module {

    /** 和 PC 版 api_crossplay_* 一致的提示，前端直接显示。 */
    static final String UNSUPPORTED =
            "互通房间需要 Java 服务端与 Geyser 插件，手机版暂不支持；请在电脑版开房间，手机加入";

    private static final int JAVA_PORT = 25565;
    private static final int BEDROCK_PORT = 19132;

    public CrossplayApi() { }

    // ======================= 路由 =======================

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/crossplay/status".equals(path)) return status();
        if ("/api/crossplay/share".equals(path)) {
            JSONObject st = status();
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("text", shareText(st));
            out.put("status", st);
            return out;
        }
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        // 三个动作都走同一个结论：手机上开不了，给出下一步该怎么做
        if ("/api/crossplay/prepare".equals(path)
                || "/api/crossplay/start".equals(path)
                || "/api/crossplay/stop".equals(path)) {
            throw new ApiException(UNSUPPORTED);
        }
        return null;
    }

    // ======================= 状态 =======================

    /**
     * 结构对齐 crossplay.status()，但手机版永远是 idle。
     *
     * 同时给 state 和 phase：PC 前端读 state，SPEC 里写的是 phase。
     * java_addr / bedrock_addr 用本机局域网地址，前端「分享」按钮和房间地址框直接就能用。
     */
    public static JSONObject status() throws Exception {
        String ip = LanApi.primaryIp();

        JSONObject ports = new JSONObject();
        ports.put("java", JAVA_PORT);
        ports.put("bedrock", BEDROCK_PORT);

        JSONObject st = new JSONObject();
        st.put("ok", true);
        st.put("running", false);
        st.put("state", "idle");
        st.put("phase", "idle");
        st.put("version", "");
        st.put("memory", 0);
        st.put("java_port", JAVA_PORT);
        st.put("bedrock_port", BEDROCK_PORT);
        st.put("ports", ports);
        st.put("lan_ip", ip);
        st.put("java_addr", LanApi.joinAddr(ip, JAVA_PORT));
        st.put("bedrock_addr", LanApi.joinAddr(ip, BEDROCK_PORT));
        st.put("localhost_java", "127.0.0.1:" + JAVA_PORT);
        st.put("localhost_bedrock", "127.0.0.1:" + BEDROCK_PORT);
        // 手机版没有本地服务端/Geyser，这两个下载标记永远是 false
        st.put("server_downloaded", false);
        st.put("geyser_downloaded", false);
        st.put("started_at", 0);
        st.put("error", "手机版请用电脑开互通房间");
        st.put("note", UNSUPPORTED);
        st.put("logs", new JSONArray());
        return st;
    }

    private static String shareText(JSONObject st) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== MCLite 互通联机房间 ===\n");
        sb.append("Java 版：").append(st.optString("java_addr")).append('\n');
        sb.append("基岩版：").append(st.optString("bedrock_addr")).append('\n');
        sb.append("同一 WiFi 下可直接用上面的地址加入；跨网络需要把这两个端口映射出去。");
        return sb.toString();
    }
}
