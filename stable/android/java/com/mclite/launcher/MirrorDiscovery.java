package com.mclite.launcher;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * 局域网发现 MCLite 镜像源：向 UDP 8724 发 MCLITE_DISCOVER，
 * 镜像服务会回它自己的 http://IP:8723 地址。
 *
 * 手机和电脑在同一个 WiFi 时，App 启动后会自动切到自建镜像；
 * 找不到就继续用 BMCLAPI，不影响原有下载。
 */
public final class MirrorDiscovery {

    public static final int PORT = 8724;
    private static final String MAGIC = "MCLITE_DISCOVER";

    private MirrorDiscovery() { }

    /** 返回镜像根地址；超时/没有服务返回空串。 */
    public static String discover(int timeoutMs) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(220);
            byte[] msg = MAGIC.getBytes("UTF-8");

            for (String target : broadcastTargets()) {
                try {
                    sock.send(new DatagramPacket(msg, msg.length,
                            InetAddress.getByName(target), PORT));
                } catch (Exception ignored) { }
            }

            long deadline = System.currentTimeMillis() + Math.max(300, timeoutMs);
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    sock.receive(p);
                    String text = new String(p.getData(), 0, p.getLength(), "UTF-8").trim();
                    JSONObject o = new JSONObject(text);
                    String url = o.optString("url", "").trim();
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
                    }
                } catch (Exception ignored) {
                    // 超时就继续等到 deadline
                }
            }
        } catch (Exception ignored) {
            // 没有网络/权限时直接放弃
        } finally {
            try {
                if (sock != null) sock.close();
            } catch (Exception ignored) { }
        }
        return "";
    }

    private static List<String> broadcastTargets() {
        List<String> out = new ArrayList<String>();
        out.add("255.255.255.255");
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                } catch (Exception ignored) {
                    continue;
                }
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null) out.add(b.getHostAddress());
                }
            }
        } catch (Exception ignored) { }
        return out;
    }
}
