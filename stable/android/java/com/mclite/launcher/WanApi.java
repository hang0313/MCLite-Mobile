package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 跨网络联机：不用同一个局域网也能让朋友连进来（移植 core/wan.py）。
 *
 * 负责四件事：
 *   wan_addrs()   本机地址分类：内网 v4 / 公网 v6，哪条能用在哪
 *   listening()   这些端口本机在不在听（房间/服务端开没开）
 *   probe()       反连一次对方的地址，把「通不通」变成确定结论
 *   upnp_open()   让路由器自己开端口（交给 Platform，Android 那边需要 WifiManager / Context）
 *   public_ipv4() 查公网地址，顺便判断是不是运营商大内网（CGNAT）
 *
 * 为什么不直接让用户做端口映射：多数人卡在最后一步。家用路由器大多默认开 UPnP，
 * 程序发一条 AddPortMapping 就能自己搞定，这才是「不用局域网」的默认路径。
 */
public final class WanApi implements Api.Module {

    private static final String[] IP_SOURCES = {
            "https://4.ipw.cn",
            "https://ipv4.icanhazip.com",
            "https://api.ipify.org",
            "https://ipinfo.io/ip",
    };

    private static final String CGNAT_TIP =
            "运营商大内网（CGNAT）：路由器拿到的也是共享地址，端口映射到不了公网。"
                    + "改用 IPv6、Tailscale / ZeroTier 这类虚拟局域网，或者找运营商要公网 IP。";

    /** 查公网 IP 的总预算：4 个源逐个试，别让联机页一直转圈。 */
    private static final long PUBLIC_IP_BUDGET_MS = 8000;

    public WanApi() { }

    // ======================= 路由 =======================

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/wan/info".equals(path)) {
            boolean check = Api.qb(q, "public", true);
            return info(check);
        }
        if ("/api/wan/ports".equals(path)) {
            return ports(Api.q(q, "ports", "19132,25565"));
        }
        if ("/api/wan/probe".equals(path)) {
            String host = Api.q(q, "host", "").trim();
            int port = toPort(Api.q(q, "port", "19132"));
            String kind = Api.q(q, "kind", "").trim();
            JSONObject out = new JSONObject();
            out.put("ok", true);
            // 失败结论放 result：铺平会让前端的 api() 把「连不上」当成接口错误
            out.put("result", probe(host, port, kind));
            return out;
        }
        if ("/api/wan/share".equals(path)) {
            String host = Api.q(q, "host", "").trim();
            int port = toPort(Api.q(q, "port", "19132"));
            String edition = Api.q(q, "edition", "java");
            String note = Api.q(q, "note", "");
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("text", shareText(host, port, edition, note));
            return out;
        }
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if ("/api/wan/upnp".equals(path)) {
            String action = body == null ? "open" : body.optString("action", "open").trim();
            int port;
            if (body != null && (body.has("port") || body.has("externalPort"))) {
                port = toPort(body.has("port") ? body.optString("port") : body.optString("externalPort"));
            } else {
                port = toPort(Api.q(q, "port", "19132"));
            }
            if (port < 1 || port > 65535) throw new ApiException("端口必须在 1-65535 之间");
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("result", upnp(action, port));
            return out;
        }
        return null;
    }

    private static int toPort(String s) throws ApiException {
        try {
            return Integer.parseInt(s == null ? "" : s.trim());
        } catch (Exception e) {
            throw new ApiException("端口不是数字");
        }
    }

    // ======================= /api/wan/info =======================

    /** 跨网络联机要用的本机情况：地址清单 + 公网 IP + 是不是 CGNAT。 */
    public static JSONObject info(boolean checkPublic) throws Exception {
        String lan4 = LanApi.primaryIp();
        String wan6 = outboundIpv6();
        List<JSONObject> addrs = new ArrayList<JSONObject>();

        if (wan6 != null && !wan6.isEmpty()) {
            addrs.add(addrsItem(wan6, "wan6", true, "公网 v6", "外网能连，不限网络", true));
        }
        if (lan4 != null && !lan4.isEmpty() && !lan4.startsWith("127.")) {
            boolean site = LanApi.isSiteLocal(lan4);
            addrs.add(addrsItem(lan4, site ? "lan4" : "wan4", false,
                    site ? "内网 v4" : "公网 v4",
                    site ? "只有同一个局域网能连" : "外网能连", true));
        }

        JSONArray arr = new JSONArray();
        for (JSONObject a : addrs) arr.put(a);

        String pub = checkPublic ? publicIpv4() : null;
        if (checkPublic && pub == null) {
            // 直连几个查 IP 的服务都失败时，退到平台实现（PortMapper.probe）
            String alt = platformPublicIp();
            if (!alt.isEmpty()) pub = alt;
        }
        boolean cgnat = isCgnat(pub);

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("lan4", lan4 == null ? "" : lan4);
        out.put("wan6", wan6 == null ? "" : wan6);
        out.put("has_wan6", wan6 != null && !wan6.isEmpty());
        out.put("addrs", arr);
        out.put("ipv4_public", "");
        out.put("public_v4", pub == null ? "" : pub);
        out.put("public_ip", pub == null ? "" : pub);
        out.put("cgnat", cgnat);
        out.put("is_cgnat", cgnat);
        out.put("cgnat_tip", cgnat ? CGNAT_TIP : "");
        out.put("tunnel", platformTunnel());
        return out;
    }

    private static JSONObject addrsItem(String addr, String kind, boolean v6, String label,
                                        String note, boolean usable) throws Exception {
        JSONObject o = new JSONObject();
        o.put("addr", addr);
        o.put("kind", kind);
        o.put("v6", v6);
        o.put("label", label);
        o.put("note", note);
        // usable = 这条地址能交给别人填（链路本地/回环不进这个列表）。跨网络仍然要看 NAT。
        o.put("usable", usable);
        return o;
    }

    private static JSONArray platformTunnel() {
        try {
            if (!Launcher.ready()) return new JSONArray();
            JSONArray a = Launcher.get().platform.tunnelApps();
            return a == null ? new JSONArray() : a;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static String platformPublicIp() {
        try {
            if (!Launcher.ready()) return "";
            JSONObject p = Launcher.get().platform.upnpProbe();
            if (p == null) return "";
            return first(p, "public_ip", "publicIp", "ip", "public_ipv4");
        } catch (Throwable t) {
            return "";
        }
    }

    // ======================= 地址 =======================

    /** 有 IPv6 出网能力才拿得到地址——这比「网卡上有 v6」更接近「别人能不能连」。 */
    public static String outboundIpv6() {
        String[] targets = {"2400:3200::1", "2400:3200:baba::1", "2001:4860:4860::8888"};
        for (String target : targets) {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket();
                s.connect(InetAddress.getByName(target), 53);
                String ip = s.getLocalAddress().getHostAddress();
                int pct = ip.indexOf('%');
                if (pct > 0) ip = ip.substring(0, pct);
                String low = ip.toLowerCase();
                if (!ip.isEmpty() && !"::".equals(ip) && !low.startsWith("0:")
                        && !low.startsWith("fe80") && !"::1".equals(low)) {
                    return ip;
                }
            } catch (Throwable ignored) {
            } finally {
                close(s);
            }
        }
        return null;
    }

    /** 有的服务返回纯 IP，有的返回整段 HTML，挑第一个像 IPv4 的串。 */
    public static String pickIp(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (isIpv4(s)) return s;
        Matcher m = Pattern.compile("\\b(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})\\b").matcher(s);
        while (m.find()) {
            String ip = m.group(1);
            if (isIpv4(ip) && !ip.startsWith("127.") && !ip.startsWith("0.")) return ip;
        }
        return null;
    }

    public static boolean isIpv4(String s) {
        if (s == null) return false;
        String[] p = s.split("\\.");
        if (p.length != 4) return false;
        for (String x : p) {
            try {
                int v = Integer.parseInt(x);
                if (v < 0 || v > 255) return false;
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    /** 100.64.0.0/10：运营商级 NAT，这种地址再怎么映射也到不了公网。 */
    public static boolean isCgnat(String ip) {
        if (ip == null || !isIpv4(ip)) return false;
        String[] p = ip.split("\\.");
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (Exception e) {
            return false;
        }
    }

    /** 多源回退查公网 IPv4；全都失败返回 null。 */
    public static String publicIpv4() {
        long deadline = System.currentTimeMillis() + PUBLIC_IP_BUDGET_MS;
        for (String url : IP_SOURCES) {
            long left = deadline - System.currentTimeMillis();
            if (left < 500) break;
            try {
                int timeout = (int) Math.min(4000, left);
                byte[] data = Net.getBytes(url, null, timeout);
                String ip = pickIp(new String(data, "UTF-8"));
                if (ip != null) return ip;
            } catch (Throwable ignored) {
                // 换下一个源
            }
        }
        return null;
    }

    // ======================= 端口 =======================

    /** 这些端口本机在不在听：{"19132":{"tcp":false,"udp":true}, ...}。 */
    public static JSONObject ports(String csv) throws Exception {
        JSONObject out = new JSONObject();
        JSONObject ports = new JSONObject();
        int n = 0;
        if (csv != null) {
            for (String part : csv.split(",")) {
                String s = part.trim();
                if (s.isEmpty()) continue;
                int p;
                try {
                    p = Integer.parseInt(s);
                } catch (Exception e) {
                    continue;
                }
                if (p <= 0 || p > 65535) continue;
                if (n++ >= 8) break;
                JSONObject o = new JSONObject();
                o.put("tcp", tcpBusy(p));
                o.put("udp", udpBusy(p));
                ports.put(String.valueOf(p), o);
            }
        }
        out.put("ok", true);
        out.put("ports", ports);
        return out;
    }

    /** 先试连自己：服务端监听 0.0.0.0 时 127.0.0.1 一定连得上，比 bind 判断更可靠。 */
    private static boolean tcpBusy(int port) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", port), 350);
            return true;
        } catch (Throwable ignored) {
        } finally {
            close(s);
        }
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(false);
            ss.bind(new InetSocketAddress(port));
            return false;
        } catch (Throwable t) {
            return true;
        } finally {
            close(ss);
        }
    }

    private static boolean udpBusy(int port) {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(false);
            s.bind(new InetSocketAddress(port));
            return false;
        } catch (Throwable t) {
            return true;
        } finally {
            close(s);
        }
    }

    // ======================= 反连测试 =======================

    /** 结论里自带 ok/error；调用方把它放进 result，接口本身仍然 ok:true。 */
    public static JSONObject probe(String host, int port, String kind) {
        String h = host == null ? "" : host.trim();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.isEmpty()) return fail("地址是空的");
        if (port <= 0 || port > 65535) return fail("端口不对，应该是 1~65535");
        boolean bedrock = "bedrock".equals(kind)
                || ((kind == null || kind.isEmpty()) && port == 19132);
        return bedrock ? raknetProbe(h, port, 3000) : tcpProbe(h, port, 4000);
    }

    private static JSONObject raknetProbe(String host, int port, int timeoutMs) {
        DatagramSocket sock = null;
        long started = System.currentTimeMillis();
        try {
            sock = new DatagramSocket();
            sock.setSoTimeout(timeoutMs);
            InetAddress target = InetAddress.getByName(host);
            byte[] pkt = LanApi.raknetPingPacket();
            sock.send(new DatagramPacket(pkt, pkt.length, target, port));

            long deadline = started + timeoutMs;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(r);
                } catch (SocketTimeoutException te) {
                    break;
                } catch (Throwable t) {
                    break;
                }
                if (r.getLength() < 35 || r.getData()[0] != 0x1C) continue;
                int len = ((r.getData()[33] & 0xFF) << 8) | (r.getData()[34] & 0xFF);
                len = Math.min(len, r.getLength() - 35);
                if (len <= 0) continue;
                String payload = new String(r.getData(), 35, len, "UTF-8");
                String[] parts = payload.split(";", -1);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("type", "bedrock");
                o.put("ms", (int) (System.currentTimeMillis() - started));
                o.put("motd", parts.length > 1 ? parts[1] : "基岩版世界");
                o.put("version", parts.length > 3 ? parts[3] : "");
                o.put("players", parts.length > 4 ? parts[4] : "?");
                o.put("max", parts.length > 5 ? parts[5] : "?");
                return o;
            }
            return fail("没有回音。端口没开、地址不对，或者这是 Java 版（按端口测）");
        } catch (Throwable t) {
            if (t instanceof java.net.UnknownHostException) {
                return fail("解析不了这个地址，检查有没有打错");
            }
            return fail("连不上：" + describe(t));
        } finally {
            close(sock);
        }
    }

    private static JSONObject tcpProbe(String host, int port, int timeoutMs) {
        Socket sock = new Socket();
        long started = System.currentTimeMillis();
        try {
            sock.connect(new InetSocketAddress(host, port), timeoutMs);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("type", "tcp");
            o.put("ms", (int) (System.currentTimeMillis() - started));
            try {
                o.put("remote", sock.getInetAddress().getHostAddress());
            } catch (Throwable ignored) { }
            return o;
        } catch (Throwable t) {
            String cls = t.getClass().getSimpleName();
            String msg = t.getMessage() == null ? "" : t.getMessage();
            String low = msg.toLowerCase();
            if (t instanceof java.net.UnknownHostException
                    || low.contains("unable to resolve") || low.contains("unknownhost")) {
                return fail("解析不了这个地址，检查有没有打错");
            }
            if (t instanceof SocketTimeoutException
                    || low.contains("timed out") || low.contains("timeout")) {
                return fail("连接超时（" + Math.max(1, timeoutMs / 1000)
                        + " 秒）。地址不通，或者对端防火墙挡住了");
            }
            // 有的实现把「没有路由」包成 ConnectException，先按消息判断再退回类型
            if (t instanceof java.net.NoRouteToHostException
                    || low.contains("unreachable") || low.contains("no route")) {
                return fail("网络不可达。可能这台设备没有 IPv6，而对方的地址是 IPv6");
            }
            if (t instanceof java.net.ConnectException
                    || low.contains("refused") || low.contains("econnrefused")) {
                return fail("端口开着但没人接（Connection refused）。那个世界/服务端可能已经关了");
            }
            return fail("连不上：" + (msg.isEmpty() ? cls : msg));
        } finally {
            close(sock);
        }
    }

    private static String describe(Throwable t) {
        String msg = t.getMessage();
        return msg == null || msg.isEmpty() ? t.getClass().getSimpleName() : msg;
    }

    private static JSONObject fail(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Exception ignored) { }
        return o;
    }

    // ======================= 分享文本 =======================

    /** 一条可以直接发朋友的文本，逐字对齐 wan.share_text。 */
    public static String shareText(String addr, int port, String edition, String note) {
        String host = addr != null && addr.indexOf(':') >= 0 ? "[" + addr + "]" : (addr == null ? "" : addr);
        StringBuilder sb = new StringBuilder();
        sb.append("Minecraft ").append("bedrock".equals(edition) ? "基岩版" : "Java 版").append(" 加入方式\n");
        sb.append("地址：").append(host).append('\n');
        sb.append("端口：").append(port).append('\n');
        if (note != null && !note.isEmpty()) sb.append(note).append('\n');
        sb.append("游戏里「多人游戏 / 服务器」→ 添加服务器，地址和端口分开填。");
        return sb.toString();
    }

    // ======================= UPnP =======================

    /**
     * 开/关端口。真正的 SOAP 交互在 Platform 里（Android 需要 Context / WifiManager），
     * 这里只把结果整理成前端认识的字段：ok/badge/text/control/gateway/public_ip/
     * port/external_ip/error（同时保留 PC 前端用的 addr/hint/stage/note）。
     */
    public static JSONObject upnp(String action, int port) throws Exception {
        boolean close = "close".equalsIgnoreCase(action);
        JSONObject src;
        try {
            if (!Launcher.ready()) {
                return normalizeUpnp(new JSONObject(), port, close,
                        "启动器还没初始化完成");
            }
            Platform p = Launcher.get().platform;
            src = close ? p.upnpClose(port) : p.upnpOpen(port);
        } catch (Throwable t) {
            return normalizeUpnp(new JSONObject(), port, close,
                    "调用路由器接口失败：" + describe(t));
        }
        return normalizeUpnp(src == null ? new JSONObject() : src, port, close, "");
    }

    private static JSONObject normalizeUpnp(JSONObject src, int port, boolean close,
                                            String fallbackError) throws Exception {
        JSONObject r = new JSONObject();
        Iterator<String> keys = src.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            Object v = src.opt(k);
            if (v != null) r.put(k, v);
        }

        boolean ok = src.optBoolean("ok", false) && fallbackError.isEmpty();
        String pub = first(src, "public_ip", "publicIp", "public_ipv4");
        String ext = first(src, "external_ip", "externalIp");
        String gw = first(src, "friendly", "gateway", "router");
        String control = first(src, "control", "controlUrl", "control_url");
        String stage = src.optString("stage", "");
        String note = src.optString("note", "");
        String err = first(src, "error");
        if (err.isEmpty()) err = fallbackError;
        String hint = first(src, "hint");
        String addr = first(src, "addr", "address");
        if (addr.isEmpty()) addr = !ext.isEmpty() ? ext : pub;

        String badge = first(src, "badge");
        if (badge.isEmpty()) {
            if (close) {
                badge = ok ? "已关门" : "关门失败";
            } else if (ok) {
                badge = gw.isEmpty() ? "已开门" : "已开门 · " + gw;
            } else {
                badge = "cgnat".equals(stage) ? "运营商大内网" : "没开成";
            }
        }

        String text = first(src, "text");
        if (text.isEmpty()) {
            if (ok) {
                text = close ? "已经从路由器上删掉 " + port + " 的端口转发"
                        : (note.isEmpty()
                        ? "已经在路由器上建好 " + port + "/TCP+UDP 的转发"
                        + (addr.isEmpty() ? "" : "，外网地址 " + addr)
                        : note);
            } else {
                text = err + (hint.isEmpty() ? "" : "；" + hint);
            }
        }

        r.put("ok", ok);
        r.put("port", src.optInt("port", port));
        r.put("public_ip", pub);
        r.put("external_ip", ext);
        r.put("control", control);
        r.put("gateway", gw);
        r.put("error", ok ? "" : err);
        r.put("badge", badge);
        r.put("text", text);
        r.put("addr", addr);
        return r;
    }

    // ======================= 小工具 =======================

    private static String first(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            if (!o.has(k)) continue;
            String v = o.optString(k, "");
            if (v != null && !v.isEmpty() && !"null".equals(v)) return v;
        }
        return "";
    }

    private static void close(Object c) {
        try {
            if (c instanceof java.io.Closeable) ((java.io.Closeable) c).close();
        } catch (Exception ignored) { }
    }
}
