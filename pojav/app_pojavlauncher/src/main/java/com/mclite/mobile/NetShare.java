package com.mclite.mobile;

import android.content.Context;
import android.content.pm.PackageInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

/**
 * 跨网络联机用的网络工具。
 *
 * 用途：让「开房间的那台设备」直接当主机，朋友不在同一个 WiFi 也能连。
 * 这件事本身不需要 MCLite 转发流量——游戏的「对局域网开放」就是一个正常的
 * TCP/UDP 监听端口，只要对方能访问到这个端口就行。难点在于：
 *   1) 主机得知道「别人该填哪个地址」——家里 WiFi 的 192.168.x.x 出了路由器就没了
 *   2) 中间隔着 NAT，除非有公网 IPv6 或者有人帮忙打洞
 *   3) 端口没开、地址打错、运营商封 80/443 之外的常用口……失败原因太多
 *
 * 所以这里不假装能「一键联机」，而是把能自动判断的都判断掉：
 *   scan()            列出所有网卡地址，标出哪些是"只有同一个 WiFi 能连"、哪些是"外网真能连"
 *   listening(csv)    这些端口本机在不在听（= 世界/服务端开没开）
 *   probe(host,port)  从本机反连一次，把"到底通不通"变成确定结论
 *   tunnelApps(ctx)   看看装没装 Tailscale / ZeroTier 这类把两台设备拉进同一虚拟网段的工具
 */
public final class NetShare {

    private NetShare() { }

    // ===================== 地址枚举 =====================

    public static JSONObject scan() {
        JSONObject out = new JSONObject();
        JSONArray list = new JSONArray();
        // 一台手机可能同时挂着 WiFi、移动数据、VPN、热点，好几个网卡都有地址。
        // 「分享给谁」要看名字挑：WiFi 的地址给同 WiFi 的人，VPN 的地址给同一个虚拟网段的人。
        // 先全部收下来，最后按网卡种类挑一个当主推荐。
        String lan4 = "", wan6 = "", real4 = "";
        int lan4Score = 99, wan4Score = 99, wan6Score = 99;
        boolean hasWan6 = false;
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                boolean up;
                try { up = ni.isUp(); } catch (Throwable t) { up = false; }
                if (!up || ni.isLoopback()) continue;
                String iname = ni.getName() == null ? "" : ni.getName();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a == null || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    int pct = ip.indexOf('%');
                    if (pct > 0) ip = ip.substring(0, pct);
                    if (ip.isEmpty()) continue;

                    int score = ifaceScore(iname);
                    String kind, note;
                    if (a instanceof Inet4Address) {
                        if (a.isSiteLocalAddress()) {
                            kind = "lan4"; note = "只有同一 WiFi 能连";
                            if (score < lan4Score) { lan4Score = score; lan4 = ip; }
                        } else if (a.isLinkLocalAddress()) {
                            kind = "ll"; note = "自分配地址，别人连不上";
                        } else {
                            kind = "wan4"; note = "外网能连，不限 WiFi";
                            if (score < wan4Score) { wan4Score = score; real4 = ip; }
                        }
                    } else if (a instanceof Inet6Address) {
                        if (a.isLinkLocalAddress()) {
                            kind = "ll6"; note = "链路本地，出不了本机";
                        } else if (isGlobalV6((Inet6Address) a)) {
                            kind = "wan6"; note = "外网能连，不限 WiFi";
                            hasWan6 = true;
                            if (score < wan6Score) { wan6Score = score; wan6 = ip; }
                        } else {
                            kind = "ula6"; note = "内网 IPv6，同一个局域网用";
                        }
                    } else {
                        continue;
                    }

                    JSONObject o = new JSONObject();
                    o.put("iface", iname);
                    o.put("where", ifaceWhere(iname));
                    o.put("addr", ip);
                    o.put("kind", kind);
                    o.put("note", note);
                    o.put("v6", a instanceof Inet6Address);
                    list.put(o);
                }
            }
        } catch (Throwable ignored) { }

        try {
            out.put("addrs", list);
            out.put("lan4", lan4);
            out.put("wan4", real4);
            out.put("wan6", wan6);
            out.put("hasWan6", hasWan6);
        } catch (Throwable ignored) { }
        return out;
    }

    /** 2000::/3 是全球单播。fe80 链路本地 / fc00 内网已经被前面的分支挡掉了。 */
    private static boolean isGlobalV6(Inet6Address a) {
        byte[] b = a.getAddress();
        if (b == null || b.length != 16) return false;
        if ((b[0] & 0xE0) != 0x20) return false;
        // 2001:db8::/32 是文档示例地址，不该出现在真实网卡上，混进来会误导
        if ((b[0] & 0xFF) == 0x20 && (b[1] & 0xFF) == 0x01
                && (b[2] & 0xFF) == 0x0d && (b[3] & 0xFF) == 0xb8) return false;
        return true;
    }

    private static String ifaceWhere(String n) {
        String s = n.toLowerCase();
        if (s.contains("wlan") || s.contains("wireless") || s.contains("wifi")) return "WiFi";
        if (s.startsWith("ap") || s.contains("softap") || s.contains("p2p") || s.contains("swlan")) return "个人热点";
        if (s.contains("rmnet") || s.contains("ccmni") || s.contains("pdp")
                || s.contains("wwan") || s.contains("clat") || s.contains("cell")) return "移动数据";
        if (s.contains("tun") || s.contains("ppp") || s.contains("utun") || s.contains("tap")) return "VPN / 虚拟局域网";
        if (s.contains("eth") || s.contains("enp")) return "有线网卡";
        if (s.contains("rndis") || s.contains("usb")) return "USB 共享";
        return n;
    }

    /** 越小越优先：分享地址时优先给 WiFi，其次热点/有线，最后才轮到 VPN 之类。 */
    private static int ifaceScore(String n) {
        String s = n.toLowerCase();
        if (s.contains("wlan") || s.contains("wireless") || s.contains("wifi")) return 0;
        if (s.contains("rndis") || s.contains("usb")) return 1;
        if (s.startsWith("ap") || s.contains("softap") || s.contains("p2p")) return 1;
        if (s.contains("eth") || s.contains("enp")) return 2;
        if (s.contains("rmnet") || s.contains("ccmni") || s.contains("wwan")
                || s.contains("clat") || s.contains("cell")) return 3;
        if (s.contains("tun") || s.contains("ppp") || s.contains("utun") || s.contains("tap")) return 8;
        return 5;
    }

    // ===================== 端口在不在听 =====================

    /**
     * csv 形如 "19132,25565"，返回 {"19132":{"tcp":false,"udp":true},"25565":{...}}
     *
     * 判断走两条路：先看 /proc/net/{tcp,udp}（能读到就是权威答案），
     * 再试着自己 bind 一次（Android 9 起 /proc/net 可能只给看自己的 socket，
     * 读不到时靠 EADDRINUSE 兜底）。两条路任意一条说"占用"就算占用——
     * 把"其实开着"误判成"没开"会让人白折腾，反过来只是多试一次。
     */
    public static JSONObject listening(String csv) {
        JSONObject out = new JSONObject();
        Set<Integer> tcpSet = procPorts("tcp");
        Set<Integer> udpSet = procPorts("udp");
        if (csv == null) csv = "";
        for (String s : csv.split(",")) {
            int port = toInt(s.trim());
            if (port <= 0 || port > 65535) continue;
            boolean tcp = tcpSet.contains(port) || tcpBusy(port);
            boolean udp = udpSet.contains(port) || udpBusy(port);
            try {
                JSONObject o = new JSONObject();
                o.put("tcp", tcp);
                o.put("udp", udp);
                out.put(String.valueOf(port), o);
            } catch (Throwable ignored) { }
        }
        return out;
    }

    private static Set<Integer> procPorts(String proto) {
        Set<Integer> set = new HashSet<Integer>();
        String[] files = {"/proc/net/" + proto, "/proc/net/" + proto + "6"};
        for (String f : files) {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                String line = r.readLine();     // 表头
                while ((line = r.readLine()) != null) {
                    String[] c = line.trim().split("\\s+");
                    if (c.length < 4) continue;
                    if ("tcp".equals(proto) && !"0A".equalsIgnoreCase(c[3])) continue;  // 只要 LISTEN
                    String[] lp = c[1].split(":");
                    if (lp.length != 2) continue;
                    set.add(Integer.parseInt(lp[1], 16));
                }
            } catch (Throwable ignored) {
            } finally {
                try { if (r != null) r.close(); } catch (Throwable ignored) { }
            }
        }
        return set;
    }

    private static boolean tcpBusy(int port) {
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(false);
            ss.bind(new InetSocketAddress(port));
            return false;
        } catch (Throwable t) {
            return true;
        } finally {
            try { if (ss != null) ss.close(); } catch (Throwable ignored) { }
        }
    }

    private static boolean udpBusy(int port) {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(false);
            ds.bind(new InetSocketAddress(port));
            return false;
        } catch (Throwable t) {
            return true;
        } finally {
            try { if (ds != null) ds.close(); } catch (Throwable ignored) { }
        }
    }

    // ===================== 反连测试 =====================

    /**
     * kind: "bedrock" 走 RakNet 探测包，其余走 TCP 握手。
     * 不指定 kind 时按端口猜（19132 = 基岩版）。
     */
    public static JSONObject probe(String host, int port, String kind) {
        String h = host == null ? "" : host.trim();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        try {
            if (h.isEmpty()) return fail("地址是空的");
            if (port <= 0 || port > 65535) return fail("端口不对，应该是 1~65535");
            boolean bedrock = "bedrock".equals(kind)
                    || ((kind == null || kind.isEmpty()) && port == 19132);
            return bedrock ? pingBedrock(h, port, 2500) : tcpProbe(h, port, 4500);
        } catch (Throwable t) {
            return fail(t.getClass().getSimpleName() + " " + t.getMessage());
        }
    }

    private static JSONObject fail(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Throwable ignored) { }
        return o;
    }

    /** RakNet unconnected ping：基岩版世界只要开着就会回一个 0x1C。 */
    private static JSONObject pingBedrock(String host, int port, int timeoutMs) {
        DatagramSocket sock = null;
        long t0 = System.currentTimeMillis();
        try {
            InetAddress target = InetAddress.getByName(host);
            sock = new DatagramSocket();
            sock.setSoTimeout(timeoutMs);

            long now = System.currentTimeMillis();
            byte[] magic = hex("00ffff00fefefefefdfdfdfd12345678");
            byte[] pkt = new byte[1 + 8 + 16 + 8];
            pkt[0] = 0x01;
            for (int i = 0; i < 8; i++) pkt[1 + i] = (byte) (now >> (8 * (7 - i)));
            System.arraycopy(magic, 0, pkt, 9, 16);
            for (int i = 0; i < 8; i++) pkt[25 + i] = (byte) (i + 1);

            sock.send(new DatagramPacket(pkt, pkt.length, target, port));

            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(r);
                } catch (Throwable te) {
                    break;
                }
                byte[] d = r.getData();
                int n = r.getLength();
                if (n < 35 || d[0] != 0x1C) continue;
                int len = ((d[33] & 0xFF) << 8) | (d[34] & 0xFF);
                len = Math.min(len, n - 35);
                if (len <= 0) continue;
                String payload = new String(d, 35, len, "UTF-8");
                String[] parts = payload.split(";");
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("type", "bedrock");
                o.put("ms", (int) (System.currentTimeMillis() - t0));
                o.put("motd", parts.length > 1 ? parts[1] : "基岩版世界");
                o.put("version", parts.length > 3 ? parts[3] : "");
                o.put("players", parts.length > 4 ? parts[4] : "?");
                o.put("max", parts.length > 5 ? parts[5] : "?");
                return o;
            }
            return fail("没有回音。端口没开、地址不对，或者这是 Java 版（Java 版要按端口测）");
        } catch (Throwable e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (m.contains("Unable to resolve")) return fail("解析不了这个地址");
            return fail("连不上：" + e.getClass().getSimpleName());
        } finally {
            try { if (sock != null) sock.close(); } catch (Throwable ignored) { }
        }
    }

    private static JSONObject tcpProbe(String host, int port, int timeoutMs) {
        Socket s = null;
        long t0 = System.currentTimeMillis();
        try {
            InetAddress target = InetAddress.getByName(host);
            s = new Socket();
            s.connect(new InetSocketAddress(target, port), timeoutMs);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("type", "tcp");
            o.put("ms", (int) (System.currentTimeMillis() - t0));
            o.put("remote", target.getHostAddress());
            return o;
        } catch (Throwable e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            String cls = e.getClass().getSimpleName();
            String why;
            if (cls.contains("UnknownHost")) why = "解析不了这个地址，检查有没有打错";
            else if (cls.contains("Timeout")) why = "连接超时（" + timeoutMs + " ms）。地址不通，或者对端防火墙挡住了";
            else if (cls.contains("Refused")) why = "端口开着但没人接（Connection refused）。游戏里那个世界可能已经关了";
            else if (cls.contains("Unreachable")) why = "网络不可达。可能这台设备没有 IPv6，而对方的地址是 IPv6";
            else why = cls + (m.isEmpty() ? "" : " " + m);
            return fail(why);
        } finally {
            try { if (s != null) s.close(); } catch (Throwable ignored) { }
        }
    }

    // ===================== 穿透工具检测 =====================

    /** 装了哪些能把两台设备拉进同一网段的工具（有的话就不必折腾端口映射）。 */
    public static JSONObject tunnelApps(Context ctx) {
        JSONObject out = new JSONObject();
        String[][] cand = {
                {"tailscale", "com.tailscale.ipn"},
                {"zerotier", "com.zerotier.one"},
                {"playit", "gg.playit.app"},
        };
        for (String[] c : cand) {
            String ver = "";
            try {
                PackageInfo pi = ctx.getPackageManager().getPackageInfo(c[1], 0);
                ver = pi.versionName == null ? "已安装" : pi.versionName;
            } catch (Throwable ignored) { }
            try { out.put(c[0], ver); } catch (Throwable ignored) { }
        }
        return out;
    }

    // ===================== 小工具 =====================

    private static int toInt(String s) {
        try { return Integer.parseInt(s); } catch (Throwable t) { return -1; }
    }

    private static byte[] hex(String s) {
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return b;
    }

    /** 给前端用的：一条可以直接发朋友的文本。 */
    public static String shareText(String addr, int port, String edition, String note) {
        StringBuilder sb = new StringBuilder();
        sb.append("Minecraft ").append("bedrock".equals(edition) ? "基岩版" : "Java 版").append(" 加入方式\n");
        sb.append("地址：").append(addr).append('\n');
        sb.append("端口：").append(port).append('\n');
        if (note != null && !note.isEmpty()) sb.append(note).append('\n');
        sb.append("（游戏里「好友 / 多人游戏」→ 添加服务器，地址和端口分开填）");
        return sb.toString();
    }

    /** 地址里带冒号（IPv6）时显示成 [addr]:port，可以直接粘进大多数客户端。 */
    public static String join(String addr, int port) {
        boolean v6 = addr != null && addr.indexOf(':') >= 0;
        return (v6 ? "[" + addr + "]" : addr) + ":" + port;
    }
}
