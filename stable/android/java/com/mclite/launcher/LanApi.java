package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 局域网联机发现：Java 版多播广播 + 基岩版 RakNet 探测（移植 core/lan.py）。
 *
 * Java 版开「对局域网开放」后会向 224.0.2.60:4445 多播一条
 * {@code [MOTD]...[/MOTD][AD]端口[/AD]}，基岩版则监听 UDP 19132，
 * 用 RakNet Unconnected Ping 就能拿到房间名、人数与版本。
 *
 * 和 PC 版的区别只在平台能力上：这里全部用 java.net 实现，不碰 Android API，
 * 这样桌面联调环境也能跑同一份代码。Android 上收多播需要 WifiManager.MulticastLock
 * （见 Platform 的说明），没有 lock 时多播收不到，但 deep 扫描仍能靠 TCP/UDP 找到房间。
 */
public final class LanApi implements Api.Module {

    public static final int JAVA_DEFAULT_PORT = 25565;
    public static final int BEDROCK_DEFAULT_PORT = 19132;

    private static final String JAVA_MULTICAST_GROUP = "224.0.2.60";
    private static final int JAVA_MULTICAST_PORT = 4445;

    private static final byte[] RAKNET_MAGIC = hex("00ffff00fefefefefdfdfdfd12345678");

    /** 1.21 的协议号；Server List Ping 里这个值只影响服务端回不回，不参与校验。 */
    private static final int PROTOCOL_VERSION = 767;

    /** 深扫线程池：255 个地址全并发会打爆路由器的 ARP 表，32 个并发足够快也不至于把网卡拖死。 */
    private static final int SWEEP_THREADS = 32;

    /** 单次扫描最多给深扫留的额外时间（多播监听结束后还要收尾）。 */
    private static final long SWEEP_GRACE_MS = 2500;

    public LanApi() { }

    // ======================= 路由 =======================

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/lan/info".equals(path)) return info();
        if ("/api/lan/scan".equals(path)) {
            boolean deep = Api.qb(q, "deep", true);
            double duration = 3.0;
            try {
                duration = Double.parseDouble(Api.q(q, "duration", "3").trim());
            } catch (Exception ignored) { }
            // 前端会一直等这个请求，duration 必须夹住：太短听不到广播，太长界面像卡死
            duration = Math.max(1.0, Math.min(duration, 8.0));
            // Android 上收 224.0.2.60 组播要持 MulticastLock，否则 WiFi 驱动直接丢包
            Launcher.get().platform.acquireMulticast();
            try {
                return scan(duration, deep);
            } finally {
                Launcher.get().platform.releaseMulticast();
            }
        }
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        return null;
    }

    // ======================= /api/lan/info =======================

    /** 本机联机信息，字段对齐 launcher.py api_lan_info。 */
    public static JSONObject info() throws Exception {
        String ip = primaryIp();
        JSONArray ips = new JSONArray();
        for (JSONObject item : localIps()) ips.put(item);

        // PC 版只列 IPv4；手机常常已经拿到公网 IPv6，单独放一组给前端备用（不改变原有字段）
        JSONArray ips6 = new JSONArray();
        List<String> v6list = localIpv6();
        for (String s : v6list) ips6.put(s);

        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("ip", ip);
        o.put("ips", ips);
        o.put("ip6", ips6.length() > 0 ? ips6.optString(0) : "");
        o.put("ips6", ips6);
        o.put("java_port", JAVA_DEFAULT_PORT);
        o.put("bedrock_port", BEDROCK_DEFAULT_PORT);
        o.put("java_addr", joinAddr(ip, JAVA_DEFAULT_PORT));
        o.put("bedrock_addr", joinAddr(ip, BEDROCK_DEFAULT_PORT));
        return o;
    }

    // ======================= 本机地址 =======================

    /** 默认出口那张网卡的 IPv4 地址（不真的发包）。 */
    public static String primaryIp() throws Exception {
        List<JSONObject> list = localIps();
        return list.isEmpty() ? "127.0.0.1" : list.get(0).optString("ip", "127.0.0.1");
    }

    /** 默认出口网卡的接口名；用来判断该不该扫这个网段（移动数据网段不该扫）。 */
    public static String primaryIface() throws Exception {
        String ip = primaryIp();
        for (JSONObject it : localIps()) {
            if (ip.equals(it.optString("ip"))) return it.optString("iface", "");
        }
        return "";
    }

    private static String primaryCandidate() {
        // UDP connect 不会真的发包，但内核会选好默认路由的源地址——这才是「别人该填的那个」。
        // 虚拟机网卡、Docker、Hyper-V 也可能有 172.x，只按网段排会挑错。
        String[] probes = {"223.5.5.5", "8.8.8.8"};
        for (String probe : probes) {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket();
                s.connect(InetAddress.getByName(probe), 53);
                String ip = s.getLocalAddress().getHostAddress();
                int pct = ip.indexOf('%');
                if (pct > 0) ip = ip.substring(0, pct);
                if (!ip.isEmpty() && !ip.startsWith("127.")) return ip;
            } catch (Throwable ignored) {
            } finally {
                close(s);
            }
        }
        return "";
    }

    /** 本机所有 IPv4 地址（局域网优先），每项 {ip, loopback, iface, primary}。 */
    public static List<JSONObject> localIps() throws Exception {
        String primary = primaryCandidate();
        List<JSONObject> all = new ArrayList<JSONObject>();
        Set<String> seen = new HashSet<String>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                boolean up;
                try {
                    up = ni.isUp();
                } catch (Throwable t) {
                    up = false;
                }
                if (!up || ni.isLoopback()) continue;
                String iname = ni.getName() == null ? "" : ni.getName();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    int pct = ip.indexOf('%');
                    if (pct > 0) ip = ip.substring(0, pct);
                    // 169.254 是自分配地址，发给朋友也连不上
                    if (ip.isEmpty() || ip.startsWith("169.254.") || !seen.add(ip)) continue;
                    JSONObject o = new JSONObject();
                    o.put("ip", ip);
                    o.put("loopback", false);
                    o.put("iface", iname);
                    o.put("primary", ip.equals(primary));
                    all.add(o);
                }
            }
        } catch (Throwable ignored) {
        }

        if (!primary.isEmpty() && seen.add(primary)) {
            JSONObject o = new JSONObject();
            o.put("ip", primary);
            o.put("loopback", false);
            o.put("iface", "");
            o.put("primary", true);
            all.add(o);
        }

        Collections.sort(all, new Comparator<JSONObject>() {
            public int compare(JSONObject x, JSONObject y) {
                String a = x.optString("ip");
                String b = y.optString("ip");
                int pa = x.optBoolean("primary") ? 0 : 1;
                int pb = y.optBoolean("primary") ? 0 : 1;
                if (pa != pb) return pa - pb;
                int sa = isSiteLocal(a) ? 0 : 1;
                int sb = isSiteLocal(b) ? 0 : 1;
                if (sa != sb) return sa - sb;
                return a.compareTo(b);
            }
        });

        if (all.isEmpty()) {
            JSONObject o = new JSONObject();
            o.put("ip", "127.0.0.1");
            o.put("loopback", true);
            o.put("iface", "lo");
            o.put("primary", true);
            all.add(o);
        }
        return all;
    }

    /** 全局 / ULA IPv6 地址（链路本地不列，列了只会让人挑错地址）。 */
    public static List<String> localIpv6() {
        List<String> out = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                boolean up;
                try {
                    up = ni.isUp();
                } catch (Throwable t) {
                    up = false;
                }
                if (!up || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet6Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    int pct = ip.indexOf('%');
                    if (pct > 0) ip = ip.substring(0, pct);
                    String low = ip.toLowerCase();
                    if (low.isEmpty() || low.startsWith("fe80") || "::1".equals(low)) continue;
                    if (!out.contains(ip)) out.add(ip);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    // ======================= /api/lan/scan =======================

    /**
     * 扫描局域网内的 Java / 基岩版世界。
     *
     * 多播监听和网段深扫同时进行：多播要等满 duration，如果串行做深扫，前端会以为卡死。
     * 两者都用同一个截止时间，最后合并去重。深扫避开蜂窝网卡，
     * 移动数据下的 /24 是运营商网段，扫了纯属浪费。
     */
    public static JSONObject scan(double durationSec, boolean deep) throws Exception {
        final long durationMs = (long) (Math.max(1.0, Math.min(durationSec, 8.0)) * 1000);
        final long started = System.currentTimeMillis();
        final long listenEnd = started + durationMs;
        final long sweepEnd = listenEnd + SWEEP_GRACE_MS;

        final List<JSONObject> java = Collections.synchronizedList(new ArrayList<JSONObject>());
        final List<JSONObject> bedrock = Collections.synchronizedList(new ArrayList<JSONObject>());
        final Set<String> seenJ = Collections.synchronizedSet(new HashSet<String>());
        final Set<String> seenB = Collections.synchronizedSet(new HashSet<String>());

        final String primary = primaryIp();
        final String iface = primaryIface();
        final List<String> targets = (deep && lanIface(iface) && isSiteLocal(primary))
                ? subnetHosts(primary) : new ArrayList<String>();

        ExecutorService pool = Executors.newFixedThreadPool(SWEEP_THREADS, new ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "mclite-lan-sweep");
                t.setDaemon(true);
                return t;
            }
        });

        try {
            // 先排快的：本机端口（自己开的服）和基岩批量探测
            pool.submit(new Runnable() {
                public void run() {
                    try {
                        probeLocalJava(JAVA_DEFAULT_PORT, java, seenJ);
                    } catch (Throwable ignored) { }
                }
            });
            pool.submit(new Runnable() {
                public void run() {
                    try {
                        probeLocalJava(25566, java, seenJ);
                    } catch (Throwable ignored) { }
                }
            });
            pool.submit(new Runnable() {
                public void run() {
                    try {
                        probeLocalBedrock(bedrock, seenB);
                    } catch (Throwable ignored) { }
                }
            });
            if (!targets.isEmpty()) {
                // 基岩用单个 UDP socket 批量发/收，比 254 个线程各等 350ms 快一个数量级
                pool.submit(new Runnable() {
                    public void run() {
                        sweepBedrock(targets, sweepEnd, bedrock, seenB);
                    }
                });
                for (final String host : targets) {
                    pool.submit(new Runnable() {
                        public void run() {
                            sweepJava(host, sweepEnd, java, seenJ);
                        }
                    });
                }
            }

            // 主线程专心听 224.0.2.60:4445，听满 duration 为止
            for (JSONObject item : listenJavaLan(durationMs)) {
                JSONObject room = item;
                room.put("edition", "java");
                room.put("source", "lan-multicast");
                if (!addRoom(java, seenJ, room)) continue;
                // 广播里的 MOTD 不一定准，回连一次拿人数/版本。
                // 这里同步做：广播条目通常只有一两条，放线程池反而会和排序抢同一批列表。
                JSONObject info = pingJava(room.optString("host"),
                        room.optInt("port", JAVA_DEFAULT_PORT), 1200);
                if (info != null) merge(room, info);
            }
        } finally {
            pool.shutdown();
            long left = sweepEnd - System.currentTimeMillis();
            try {
                if (left > 0) pool.awaitTermination(left, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (!pool.isTerminated()) pool.shutdownNow();
        }

        sortRooms(java);
        sortRooms(bedrock);

        JSONArray javaArr = new JSONArray();
        JSONArray bedArr = new JSONArray();
        JSONArray rooms = new JSONArray();
        // 线程池如果没在截止时间内收完，可能还有深扫结果在往列表里加；快照时锁住列表
        synchronized (java) {
            for (int i = 0; i < java.size() && i < 24; i++) javaArr.put(java.get(i));
        }
        synchronized (bedrock) {
            for (int i = 0; i < bedrock.size() && i < 24; i++) bedArr.put(bedrock.get(i));
        }

        // SPEC 里 /api/lan/scan 写的是 rooms；PC 前端读的是 java/bedrock。
        // 两个都给：rooms 额外补 name/addr 别名，前端不用改。
        for (int i = 0; i < javaArr.length(); i++) rooms.put(roomAlias(javaArr.getJSONObject(i)));
        for (int i = 0; i < bedArr.length(); i++) rooms.put(roomAlias(bedArr.getJSONObject(i)));

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("java", javaArr);
        out.put("bedrock", bedArr);
        out.put("rooms", rooms);
        out.put("scanned_at", System.currentTimeMillis() / 1000);
        out.put("duration", durationMs / 1000.0);
        out.put("deep", deep);
        out.put("swept", !targets.isEmpty());
        return out;
    }

    private static JSONObject roomAlias(JSONObject room) throws Exception {
        JSONObject o = new JSONObject(room.toString());
        String motd = o.optString("motd", "Minecraft 世界");
        o.put("name", motd);
        o.put("addr", o.optString("host"));
        return o;
    }

    private static void sortRooms(List<JSONObject> list) {
        Comparator<JSONObject> cmp = new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                String ha = a.optString("host");
                String hb = b.optString("host");
                boolean la = "127.0.0.1".equals(ha);
                boolean lb = "127.0.0.1".equals(hb);
                if (la != lb) return la ? -1 : 1;
                return ha.compareTo(hb);
            }
        };
        synchronized (list) {
            Collections.sort(list, cmp);
        }
    }

    private static void probeLocalJava(int port, List<JSONObject> java, Set<String> seenJ)
            throws Exception {
        JSONObject info = pingJava("127.0.0.1", port, 700);
        if (info == null) return;
        JSONObject room = new JSONObject();
        room.put("host", "127.0.0.1");
        room.put("port", port);
        room.put("edition", "java");
        room.put("source", "local");
        merge(room, info);
        addRoom(java, seenJ, room);
    }

    private static void probeLocalBedrock(List<JSONObject> bedrock, Set<String> seenB)
            throws Exception {
        JSONObject room = pingBedrock("127.0.0.1", BEDROCK_DEFAULT_PORT, 900);
        if (room == null) return;
        room.put("edition", "bedrock");
        room.put("source", "local");
        addRoom(bedrock, seenB, room);
    }

    // ======================= Java 版：多播监听 =======================

    /** 监听 224.0.2.60:4445，收集局域网内开放的世界。 */
    public static List<JSONObject> listenJavaLan(long durationMs) throws Exception {
        List<JSONObject> found = new ArrayList<JSONObject>();
        MulticastSocket sock = null;
        try {
            sock = new MulticastSocket(null);
            sock.setReuseAddress(true);
            // 显式绑 0.0.0.0：IPv6 通配 socket 再 join IPv4 组播，部分机型收不到
            sock.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), JAVA_MULTICAST_PORT));
            sock.setSoTimeout(300);
            try {
                sock.joinGroup(InetAddress.getByName(JAVA_MULTICAST_GROUP));
            } catch (Throwable ignored) {
                // 没有组播能力的网卡（移动数据、部分 WiFi 驱动）就只听单播，别把整个扫描拖垮
            }

            long deadline = System.currentTimeMillis() + durationMs;
            byte[] buf = new byte[4096];
            Set<String> seen = new HashSet<String>();
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (SocketTimeoutException te) {
                    continue;
                } catch (Throwable t) {
                    break;
                }
                String text = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (text.indexOf("[MOTD]") < 0) continue;
                String motd = between(text, "[MOTD]", "[/MOTD]");
                int port = JAVA_DEFAULT_PORT;
                if (text.indexOf("[AD]") >= 0) {
                    try {
                        port = Integer.parseInt(between(text, "[AD]", "[/AD]").trim());
                    } catch (Exception ignored) { }
                }
                String host = p.getAddress() == null ? "" : p.getAddress().getHostAddress();
                int pct = host.indexOf('%');
                if (pct > 0) host = host.substring(0, pct);
                if (host.isEmpty() || !seen.add(host + ":" + port)) continue;

                JSONObject o = new JSONObject();
                o.put("host", host);
                o.put("port", port);
                o.put("motd", motd);
                found.add(o);
            }
        } catch (Throwable ignored) {
            // 端口被别的应用占了 / 没有组播权限：当没听到广播处理
        } finally {
            close(sock);
        }
        return found;
    }

    private static String between(String text, String open, String close) {
        int a = text.indexOf(open);
        if (a < 0) return "";
        a += open.length();
        int b = text.indexOf(close, a);
        if (b < 0) b = text.length();
        return text.substring(a, b);
    }

    // ======================= Java 版：服务器列表 ping =======================

    /**
     * Server List Ping，返回 {motd, version, players, max, icon, ping}；连不上返回 null。
     * 协议：VarInt 长度 + 包 ID 0 + 协议号 + 地址 + 端口 + 下一状态(1)，再发状态请求。
     */
    public static JSONObject pingJava(String host, int port, int timeoutMs) {
        Socket sock = null;
        long started = System.currentTimeMillis();
        try {
            sock = new Socket();
            sock.connect(new InetSocketAddress(host, port), timeoutMs);
            sock.setSoTimeout(timeoutMs);

            OutputStream out = sock.getOutputStream();
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            payload.write(0);                       // 包 ID 0x00（握手）
            writeVarInt(payload, PROTOCOL_VERSION);
            byte[] hostBytes = host.getBytes("UTF-8");
            writeVarInt(payload, hostBytes.length);
            payload.write(hostBytes);
            payload.write((port >> 8) & 0xFF);      // 端口是无符号 short，大端
            payload.write(port & 0xFF);
            writeVarInt(payload, 1);                // 下一状态：1=status
            byte[] pkt = payload.toByteArray();
            writeVarInt(out, pkt.length);
            out.write(pkt);
            out.write(new byte[]{1, 0});            // 状态请求：长度 1，包 ID 0
            out.flush();

            InputStream in = sock.getInputStream();
            readVarInt(in);                         // 包长度
            readVarInt(in);                         // 包 ID
            int len = readVarInt(in);               // JSON 字符串长度
            if (len <= 0 || len > 4 * 1024 * 1024) return null;
            byte[] buf = readN(in, len);
            JSONObject data = new JSONObject(new String(buf, "UTF-8"));

            String motd = flattenChat(data.opt("description"));
            if (motd.trim().isEmpty()) motd = "Minecraft 服务器";
            JSONObject version = data.optJSONObject("version");
            JSONObject players = data.optJSONObject("players");
            String favicon = data.optString("favicon", "");

            JSONObject o = new JSONObject();
            o.put("motd", motd.trim());
            o.put("version", version == null ? "" : version.optString("name", ""));
            o.put("players", players == null ? 0 : players.optInt("online", 0));
            o.put("max", players == null ? 0 : players.optInt("max", 0));
            o.put("icon", favicon.startsWith("data:image"));
            o.put("ping", (int) (System.currentTimeMillis() - started));
            return o;
        } catch (Throwable t) {
            return null;
        } finally {
            close(sock);
        }
    }

    /** 把聊天组件（含 extra 数组）拼成纯文本。 */
    private static String flattenChat(Object node) {
        if (node == null) return "";
        if (node instanceof String) return (String) node;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            StringBuilder sb = new StringBuilder(o.optString("text", ""));
            JSONArray extra = o.optJSONArray("extra");
            if (extra != null) {
                for (int i = 0; i < extra.length(); i++) sb.append(flattenChat(extra.opt(i)));
            }
            return sb.toString();
        }
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) sb.append(flattenChat(arr.opt(i)));
            return sb.toString();
        }
        return "";
    }

    // ======================= 基岩版：RakNet Unconnected Ping =======================

    /** 发送 RakNet unconnected ping，解析 pong 里的房间信息；没回音返回 null。 */
    public static JSONObject pingBedrock(String host, int port, int timeoutMs) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setSoTimeout(timeoutMs);
            InetAddress target = InetAddress.getByName(host);
            byte[] pkt = raknetPingPacket();
            sock.send(new DatagramPacket(pkt, pkt.length, target, port));

            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(r);
                } catch (SocketTimeoutException te) {
                    return null;
                } catch (Throwable t) {
                    return null;
                }
                String from = r.getAddress() == null ? host : r.getAddress().getHostAddress();
                int pct = from.indexOf('%');
                if (pct > 0) from = from.substring(0, pct);
                JSONObject o = parseBedrockPong(r.getData(), r.getLength(), from, port);
                if (o != null) return o;
            }
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            close(sock);
        }
    }

    /** 解析 unconnected pong：id(1) + time(8) + guid(8) + magic(16) + len(2) + payload。 */
    static JSONObject parseBedrockPong(byte[] d, int n, String host, int port) throws Exception {
        if (d == null || n < 35 || d[0] != 0x1C) return null;
        int len = ((d[33] & 0xFF) << 8) | (d[34] & 0xFF);
        len = Math.min(len, n - 35);
        if (len <= 0) return null;
        String payload = new String(d, 35, len, "UTF-8");
        String[] parts = payload.split(";", -1);

        JSONObject o = new JSONObject();
        o.put("host", host);
        o.put("port", port);
        o.put("motd", parts.length > 1 && !parts[1].isEmpty() ? parts[1] : "基岩版世界");
        o.put("version", parts.length > 3 ? parts[3] : "");
        o.put("players", parts.length > 4 ? intOr(parts[4], 0) : 0);
        o.put("max", parts.length > 5 ? intOr(parts[5], 0) : 0);
        return o;
    }

    /** RakNet ping 包：0x01 + 时间(8) + magic(16) + guid(8)。 */
    static byte[] raknetPingPacket() {
        long now = System.currentTimeMillis();
        byte[] pkt = new byte[1 + 8 + 16 + 8];
        pkt[0] = 0x01;
        for (int i = 0; i < 8; i++) pkt[1 + i] = (byte) (now >> (8 * (7 - i)));
        System.arraycopy(RAKNET_MAGIC, 0, pkt, 9, 16);
        for (int i = 0; i < 8; i++) pkt[25 + i] = (byte) (i + 1);
        return pkt;
    }

    // ======================= 网段深扫 =======================

    private static void sweepJava(String host, long deadline, List<JSONObject> java, Set<String> seenJ) {
        if (System.currentTimeMillis() > deadline) return;
        try {
            JSONObject info = pingJava(host, JAVA_DEFAULT_PORT, 450);
            if (info == null) return;
            JSONObject room = new JSONObject();
            room.put("host", host);
            room.put("port", JAVA_DEFAULT_PORT);
            room.put("edition", "java");
            room.put("source", "subnet");
            merge(room, info);
            addRoom(java, seenJ, room);
        } catch (Throwable ignored) { }
    }

    private static void sweepBedrock(List<String> hosts, long deadline,
                                     List<JSONObject> bedrock, Set<String> seenB) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            try {
                sock.setBroadcast(true);
            } catch (Throwable ignored) { }
            byte[] pkt = raknetPingPacket();
            // 先发广播（最快命中），再逐台单播
            try {
                sock.send(new DatagramPacket(pkt, pkt.length,
                        InetAddress.getByName("255.255.255.255"), BEDROCK_DEFAULT_PORT));
            } catch (Throwable ignored) { }
            for (String h : hosts) {
                if (System.currentTimeMillis() > deadline) break;
                try {
                    sock.send(new DatagramPacket(pkt, pkt.length,
                            InetAddress.getByName(h), BEDROCK_DEFAULT_PORT));
                } catch (Throwable ignored) { }
            }

            long recvEnd = Math.min(deadline, System.currentTimeMillis() + 1300);
            sock.setSoTimeout(200);
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < recvEnd) {
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(r);
                } catch (SocketTimeoutException te) {
                    continue;
                } catch (Throwable t) {
                    break;
                }
                String host = r.getAddress() == null ? "" : r.getAddress().getHostAddress();
                int pct = host.indexOf('%');
                if (pct > 0) host = host.substring(0, pct);
                JSONObject room = parseBedrockPong(r.getData(), r.getLength(), host, BEDROCK_DEFAULT_PORT);
                if (room == null) continue;
                room.put("edition", "bedrock");
                room.put("source", "subnet");
                addRoom(bedrock, seenB, room);
            }
        } catch (Throwable ignored) {
        } finally {
            close(sock);
        }
    }

    /** 根据本机地址推断同网段主机（只覆盖常见 /24）。 */
    public static List<String> subnetHosts(String ip) {
        List<String> hosts = new ArrayList<String>();
        if (ip == null) return hosts;
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return hosts;
        String base = parts[0] + "." + parts[1] + "." + parts[2] + ".";
        for (int i = 1; i < 255; i++) hosts.add(base + i);
        return hosts;
    }

    /**
     * 该不该扫这个网段：只排除明确的蜂窝网卡。
     *
     * 不能只认 wlan0/eth0——桌面联调时网卡名是 wireless_32768 这类，
     * 白名单会把能扫的网段漏掉；黑名单最多少扫一个运营商网段。
     */
    private static boolean lanIface(String name) {
        if (name == null || name.isEmpty()) return true;
        String s = name.toLowerCase();
        if (s.contains("rmnet") || s.contains("ccmni") || s.contains("wwan")
                || s.contains("clat") || s.contains("pdp") || s.contains("cell")) return false;
        return true;
    }

    // ======================= 小工具 =======================

    public static boolean isSiteLocal(String ip) {
        if (ip == null) return false;
        if (ip.startsWith("192.168.") || ip.startsWith("10.")) return true;
        if (ip.startsWith("172.")) {
            int dot = ip.indexOf('.', 4);
            if (dot > 0) {
                try {
                    int b = Integer.parseInt(ip.substring(4, dot));
                    return b >= 16 && b <= 31;
                } catch (Exception ignored) { }
            }
        }
        return false;
    }

    private static boolean addRoom(List<JSONObject> list, Set<String> seen, JSONObject room) {
        String key = room.optString("host") + ":" + room.optInt("port");
        synchronized (seen) {
            if (!seen.add(key)) return false;
        }
        list.add(room);
        return true;
    }

    private static void merge(JSONObject dst, JSONObject src) {
        java.util.Iterator<String> it = src.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = src.opt(k);
            if (v == null) continue;
            try {
                dst.put(k, v);
            } catch (Exception ignored) { }
        }
    }

    /** 地址里带冒号（IPv6）时显示成 [addr]:port。 */
    public static String joinAddr(String addr, int port) {
        boolean v6 = addr != null && addr.indexOf(':') >= 0;
        return (v6 ? "[" + addr + "]" : addr) + ":" + port;
    }

    private static void writeVarInt(OutputStream out, int value) throws IOException {
        while (true) {
            int b = value & 0x7F;
            value >>>= 7;
            if (value != 0) {
                out.write(b | 0x80);
            } else {
                out.write(b);
                return;
            }
        }
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        while (true) {
            int b = value & 0x7F;
            value >>>= 7;
            if (value != 0) {
                out.write(b | 0x80);
            } else {
                out.write(b);
                return;
            }
        }
    }

    private static int readVarInt(InputStream in) throws IOException {
        int num = 0;
        for (int i = 0; i < 5; i++) {
            int b = in.read();
            if (b < 0) throw new IOException("连接提前关闭");
            num |= (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) return num;
        }
        throw new IOException("VarInt 过长");
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        if (off == n) return buf;
        byte[] small = new byte[off];
        System.arraycopy(buf, 0, small, 0, off);
        return small;
    }

    private static int intOr(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static void close(Object c) {
        try {
            if (c instanceof java.io.Closeable) ((java.io.Closeable) c).close();
        } catch (Exception ignored) { }
    }

    private static byte[] hex(String s) {
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return b;
    }
}
