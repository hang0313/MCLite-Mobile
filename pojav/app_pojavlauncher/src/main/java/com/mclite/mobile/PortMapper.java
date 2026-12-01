package com.mclite.mobile;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * 自动在路由器上开端口（UPnP / IGD）。
 *
 * 为什么值得做：要让别人从外网连进「对局域网开放」的世界，传统做法是进路由器后台手动
 * 端口转发，多数人卡在这一步。而家用路由器大多默认开着 UPnP，应用可以直接发一条
 * AddPortMapping 让路由器自己转，用户什么都不用点。
 *
 * 流程：
 *   1. 查本机公网 IPv4（http 到几个查 IP 的服务），顺便看出是不是运营商大内网
 *   2. SSDP 组播搜 InternetGatewayDevice，拿到它的描述文件地址
 *   3. 解析描述文件，找到 WANIPConnection / WANPPPConnection 服务的 controlURL
 *   4. GetExternalIPAddress 问路由器「你以为的公网 IP 是多少」（和 1 不一致 → 双重 NAT）
 *   5. AddPortMapping 把外网端口指到本机
 *
 * 失败是常态，所以每种失败都要说清楚下一步该怎么办，而不是甩一个异常。
 */
public final class PortMapper {

    /** 查公网 IP 的源，按可访问性排序，逐个试。 */
    private static final String[] IP_SOURCES = {
            "https://4.ipw.cn",
            "https://ipv4.icanhazip.com",
            "https://api.ipify.org",
            "https://ipinfo.io/ip",
    };

    private static final String SSDP_HOST = "239.255.255.250";
    private static final int SSDP_PORT = 1900;

    private PortMapper() { }

    // ======================= 对外入口 =======================

    /** 只读检测：公网 IP 是什么、是不是运营商大内网。不改任何设置，进页面就能跑。 */
    public static JSONObject probe() {
        JSONObject out = new JSONObject();
        String ip = publicIp();
        try {
            out.put("publicIp", ip == null ? "" : ip);
            out.put("cgnat", ip != null && isCgnat(ip));
            out.put("ok", ip != null);
            if (ip == null) out.put("error", "查不到公网地址（可能没联网，或者几个查 IP 的服务都连不上）");
        } catch (Throwable ignored) { }
        return out;
    }

    /**
     * 完整流程：找路由器 → 问公网 IP → 建映射。
     *
     * @param port 要开的内网端口（基岩版 19132，Java 版是游戏里那个随机端口）
     */
    public static JSONObject open(Context ctx, int port) {
        JSONObject out = new JSONObject();
        try {
            out.put("port", port);

            String publicIp = publicIp();
            out.put("publicIp", publicIp == null ? "" : publicIp);

            Gateway gw = discover(ctx);
            if (gw == null) {
                out.put("ok", false);
                out.put("stage", "discover");
                out.put("error", "没找到支持 UPnP 的路由器");
                out.put("hint", "路由器后台把 UPnP 关了，或者这台设备走的是移动数据（移动数据后面没有你自己的路由器）。"
                        + "进路由器后台手动把 " + port + " 转发到本机，或者改用 IPv6 / 虚拟局域网。");
                return out;
            }
            out.put("gateway", gw.host);
            out.put("friendly", gw.friendly);

            String ext = gw.externalIp();
            out.put("externalIp", ext == null ? "" : ext);
            if (ext != null && publicIp != null && !ext.equals(publicIp)) {
                // 路由器看到的是一个地址，外面查到的又是另一个：中间还套了一层 NAT
                out.put("doubleNat", true);
            }
            if (ext != null && isCgnat(ext)) {
                out.put("cgnat", true);
                out.put("ok", false);
                out.put("stage", "cgnat");
                out.put("error", "路由器拿到的也是运营商共享地址（" + ext + "），开洞没用");
                out.put("hint", "这是运营商的大内网（CGNAT），端口映射到不了公网。"
                        + "要么用 IPv6（见上面的地址列表），要么走 Tailscale 这类虚拟局域网，要么找运营商要公网 IP。");
                return out;
            }

            String lanIp = localIp();
            out.put("internalIp", lanIp == null ? "" : lanIp);
            if (lanIp == null) {
                out.put("ok", false);
                out.put("stage", "local");
                out.put("error", "没读到本机内网地址");
                out.put("hint", "先连上 WiFi（移动数据下没有可以映射的内网地址）。");
                return out;
            }

            String err = null;
            for (String proto : new String[]{"UDP", "TCP"}) {
                // 先删旧规则：有的路由器对同一端口重复添加会直接报 718，删一次最省事
                gw.removeMapping(port, proto);
                String e = gw.addMapping(port, proto, lanIp);
                if (e != null && err == null) err = e;
            }
            if (err != null) {
                out.put("ok", false);
                out.put("stage", "map");
                out.put("error", err);
                out.put("hint", "路由器拒绝了这条映射。有些型号要关掉「UPnP 仅限管理」之类的选项，"
                        + "或者直接在后台手动转发 " + port + "。");
                return out;
            }

            String shown = ext != null && !ext.isEmpty() ? ext : (publicIp == null ? "" : publicIp);
            out.put("ok", true);
            out.put("stage", "done");
            out.put("addr", shown);
            out.put("note", "已经在路由器上建好 " + port + "/TCP+UDP 的转发，路由器重启前一直有效（没设租期）。");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("stage", "crash");
                out.put("error", t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " " + t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /** 收工：把刚才建的映射删掉（退出前调用，别给路由器留垃圾规则）。 */
    public static JSONObject close(Context ctx, int port) {
        JSONObject out = new JSONObject();
        try {
            Gateway gw = discover(ctx);
            if (gw == null) {
                out.put("ok", false);
                out.put("error", "没找到路由器");
                return out;
            }
            for (String proto : new String[]{"UDP", "TCP"}) gw.removeMapping(port, proto);
            out.put("ok", true);
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", String.valueOf(t.getMessage())); } catch (Throwable ignored) { }
        }
        return out;
    }

    // ======================= 公网 IP =======================

    static String publicIp() {
        for (String url : IP_SOURCES) {
            try {
                String t = httpGetText(url, 4000, 6000);
                String ip = pickIp(t);
                if (ip != null) return ip;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    /** 有的服务返回纯 IP，有的返回整段 HTML，从里面挑第一个像 IPv4 的串。 */
    static String pickIp(String body) {
        if (body == null) return null;
        String s = body.trim();
        if (isIpv4(s)) return s;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})\\b").matcher(s);
        while (m.find()) {
            String c = m.group(1);
            if (isIpv4(c) && !c.startsWith("127.") && !c.startsWith("0.")) return c;
        }
        return null;
    }

    static boolean isIpv4(String s) {
        String[] p = s.split("\\.");
        if (p.length != 4) return false;
        for (String x : p) {
            try {
                int v = Integer.parseInt(x);
                if (v < 0 || v > 255) return false;
            } catch (Throwable t) {
                return false;
            }
        }
        return true;
    }

    /** 100.64.0.0/10：运营商级 NAT，这种地址再怎么映射也到不了公网。 */
    static boolean isCgnat(String ip) {
        if (ip == null || !isIpv4(ip)) return false;
        String[] p = ip.split("\\.");
        int a = Integer.parseInt(p[0]);
        int b = Integer.parseInt(p[1]);
        return a == 100 && b >= 64 && b <= 127;
    }

    static String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName() == null ? "" : ni.getName().toLowerCase();
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        // 优先 WiFi，VPN/虚拟网卡放到后面
                        if (!n.contains("tun") && !n.contains("ppp")) return a.getHostAddress();
                    }
                }
            }
            // 上面没命中（可能只有 tun 上有内网地址），再放宽一次
            java.util.Enumeration<java.net.NetworkInterface> ifs2 =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (ifs2 != null && ifs2.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs2.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    // ======================= SSDP 发现 =======================

    static final class Gateway {
        String host = "";
        String friendly = "";
        String controlUrl = "";
        String serviceType = "";

        /** 路由器的控制地址可能和描述文件不同源，这里统一按 base 拼一遍。 */
        static Gateway from(String location, String xml) throws Exception {
            Gateway g = new Gateway();
            URL loc = new URL(location);
            g.host = loc.getHost();

            Document doc = parse(xml);
            String urlBase = firstText(doc, "URLBase");
            String base = (urlBase != null && urlBase.startsWith("http")) ? urlBase
                    : (loc.getProtocol() + "://" + loc.getHost() + (loc.getPort() > 0 ? ":" + loc.getPort() : ""));

            String friendly = firstText(doc, "friendlyName");
            if (friendly != null) g.friendly = friendly.trim();

            NodeList list = doc.getElementsByTagName("service");
            for (int i = 0; i < list.getLength(); i++) {
                org.w3c.dom.Node svc = list.item(i);
                String type = childText(svc, "serviceType");
                String ctrl = childText(svc, "controlURL");
                if (type == null || ctrl == null) continue;
                if (type.contains("WANIPConnection") || type.contains("WANPPPConnection")) {
                    g.serviceType = type.trim();
                    g.controlUrl = ctrl.trim();
                    if (!g.controlUrl.startsWith("http")) {
                        g.controlUrl = new URL(new URL(base), g.controlUrl).toString();
                    }
                    return g;
                }
            }
            throw new Exception("描述文件里没有 WAN 连接服务");
        }

        String externalIp() {
            try {
                String r = soap("GetExternalIPAddress", "");
                return tag(r, "NewExternalIPAddress");
            } catch (Throwable t) {
                return null;
            }
        }

        /** 返回 null 表示成功，否则是给用户看的错误。 */
        String addMapping(int port, String proto, String lanIp) {
            String inner = "<NewRemoteHost></NewRemoteHost>"
                    + "<NewExternalPort>" + port + "</NewExternalPort>"
                    + "<NewProtocol>" + proto + "</NewProtocol>"
                    + "<NewInternalPort>" + port + "</NewInternalPort>"
                    + "<NewInternalClient>" + lanIp + "</NewInternalClient>"
                    + "<NewEnabled>1</NewEnabled>"
                    + "<NewPortMappingDescription>MCLite</NewPortMappingDescription>"
                    + "<NewLeaseDuration>0</NewLeaseDuration>";
            try {
                soap("AddPortMapping", inner);
                return null;
            } catch (SoapError e) {
                if (e.code == 718) return null;     // 端口已存在，多半是上一条规则，能用
                if (e.code == 725) return null;     // 只支持永久租期，也当成功
                if (e.code == 606) return "路由器不允许这个应用改端口转发（606）";
                if (e.code == 501) return "路由器拒绝了这条规则（501 ActionFailed）";
                return "路由器返回错误 " + e.code + (e.detail.isEmpty() ? "" : "：" + e.detail);
            } catch (Throwable t) {
                return "和路由器通讯失败：" + t.getClass().getSimpleName();
            }
        }

        void removeMapping(int port, String proto) {
            String inner = "<NewRemoteHost></NewRemoteHost>"
                    + "<NewExternalPort>" + port + "</NewExternalPort>"
                    + "<NewProtocol>" + proto + "</NewProtocol>";
            try { soap("DeletePortMapping", inner); } catch (Throwable ignored) { }
        }

        String soap(String action, String inner) throws Exception {
            String body = "<?xml version=\"1.0\"?>"
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                    + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                    + "<u:" + action + " xmlns:u=\"" + serviceType + "\">" + inner + "</u:" + action + ">"
                    + "</s:Body></s:Envelope>";

            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(controlUrl).openConnection();
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(4000);
                c.setReadTimeout(6000);
                c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
                c.setRequestProperty("SOAPAction", "\"" + serviceType + "#" + action + "\"");
                c.setRequestProperty("Connection", "close");
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes("UTF-8"));
                os.close();

                int code = c.getResponseCode();
                String resp = read(c, code >= 400);

                if (code >= 400) {
                    int ec = 0;
                    String t = tag(resp, "errorCode");
                    try { ec = Integer.parseInt(t.trim()); } catch (Throwable ignored) { }
                    throw new SoapError(ec, tag(resp, "errorDescription"));
                }
                return resp;
            } finally {
                if (c != null) c.disconnect();
            }
        }
    }

    static final class SoapError extends Exception {
        final int code;
        final String detail;

        SoapError(int code, String detail) {
            super("SOAP " + code + " " + detail);
            this.code = code;
            this.detail = detail == null ? "" : detail;
        }
    }

    /** 组播搜网关。要在 WiFi 下，并且得先拿 MulticastLock，否则很多机型收不到回包。 */
    static Gateway discover(Context ctx) {
        WifiManager.MulticastLock lock = null;
        DatagramSocket sock = null;
        try {
            if (ctx != null) {
                WifiManager wm = (WifiManager) ctx.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    lock = wm.createMulticastLock("mclite-ssdp");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
            }

            sock = new DatagramSocket();
            sock.setSoTimeout(600);
            sock.setBroadcast(true);

            InetAddress group = InetAddress.getByName(SSDP_HOST);
            String[] targets = {
                    "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
                    "urn:schemas-upnp-org:service:WANIPConnection:1",
                    "urn:schemas-upnp-org:service:WANPPPConnection:1",
                    "ssdp:all",
            };

            Set<String> locations = new LinkedHashSet<String>();
            long deadline = System.currentTimeMillis() + 2600;
            byte[] buf = new byte[4096];

            for (String st : targets) {
                String req = "M-SEARCH * HTTP/1.1\r\n"
                        + "HOST: " + SSDP_HOST + ":" + SSDP_PORT + "\r\n"
                        + "MAN: \"ssdp:discover\"\r\n"
                        + "MX: 2\r\n"
                        + "ST: " + st + "\r\n\r\n";
                byte[] data = req.getBytes("UTF-8");
                for (int i = 0; i < 2; i++) {
                    try { sock.send(new DatagramPacket(data, data.length, group, SSDP_PORT)); }
                    catch (Throwable ignored) { }
                }
            }

            while (System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (Throwable te) {
                    continue;   // 超时就继续等，直到总 deadline
                }
                String resp = new String(p.getData(), 0, p.getLength(), "UTF-8");
                String loc = header(resp, "LOCATION");
                if (loc != null) locations.add(loc.trim());
            }

            for (String loc : locations) {
                try {
                    String xml = httpGetText(loc, 3500, 6000);
                    Gateway g = Gateway.from(loc, xml);
                    if (g.controlUrl != null && !g.controlUrl.isEmpty()) return g;
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) {
        } finally {
            if (sock != null) try { sock.close(); } catch (Throwable ignored) { }
            if (lock != null) try { lock.release(); } catch (Throwable ignored) { }
        }
        return null;
    }

    // ======================= 小工具 =======================

    static String httpGetText(String url, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "MCLite/2.6 (Android)");
            int code = c.getResponseCode();
            if (code >= 400) throw new java.io.IOException("HTTP " + code);
            return read(c, false);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static String read(HttpURLConnection c, boolean error) throws Exception {
        InputStream in = error ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    /** 从 SSDP 响应里取一行头，头名不区分大小写。 */
    static String header(String resp, String name) {
        if (resp == null) return null;
        for (String line : resp.split("\r?\n")) {
            int i = line.indexOf(':');
            if (i <= 0) continue;
            if (line.substring(0, i).trim().equalsIgnoreCase(name)) return line.substring(i + 1).trim();
        }
        return null;
    }

    static Document parse(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        f.setExpandEntityReferences(false);
        try {
            // 关掉外部实体，免得解析路由器给的东西时被带去乱连
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        } catch (Throwable ignored) { }
        return f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }

    static String firstText(Document doc, String tagName) {
        NodeList l = doc.getElementsByTagName(tagName);
        if (l == null || l.getLength() == 0) return null;
        String t = l.item(0).getTextContent();
        return t == null ? null : t.trim();
    }

    static String childText(org.w3c.dom.Node node, String name) {
        if (node == null || node.getChildNodes() == null) return null;
        NodeList kids = node.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            org.w3c.dom.Node k = kids.item(i);
            if (k.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) continue;
            String n = k.getNodeName();
            if (n != null && (n.equals(name) || n.endsWith(":" + name))) return k.getTextContent();
        }
        return null;
    }

    /** 从 XML 片段里取标签文本（不解析整棵树，够用就好）。 */
    static String tag(String xml, String name) {
        if (xml == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<" + name + ">([\\s\\S]*?)</" + name + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : "";
    }
}
