package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 手机版内置镜像服务：在手机上监听 0.0.0.0:8723，把本机已有的游戏文件/Java 缓存
 * 共享给同一 WiFi 的其它设备；没有的文件按需从 BMCLAPI 取一次并缓存。
 *
 * 同时也让手机可以把自己当镜像源（127.0.0.1:8723），不依赖电脑。
 * 不涉及 FCL：只服务 Minecraft 版本文件、依赖库、资源、Java 运行时。
 */
public final class MirrorService {

    public static final int PORT = 8723;
    public static final int DISCOVERY_PORT = 8724;
    private static final String UP = "https://bmclapi2.bangbang93.com";
    private static final java.util.HashMap<String, Object> LOCKS = new java.util.HashMap<String, Object>();

    private static volatile boolean running = false;
    private static ServerSocket server;
    private static ExecutorService pool;
    private static String localUrl = "";

    private MirrorService() { }

    public static synchronized void start() {
        if (running) return;
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new java.net.InetSocketAddress(PORT));
            pool = Executors.newCachedThreadPool();
            running = true;
            localUrl = "http://" + lanIp() + ":" + PORT;
            Thread t = new Thread(new Runnable() {
                public void run() {
                    while (running) {
                        try {
                            final Socket s = server.accept();
                            pool.execute(new Runnable() {
                                public void run() {
                                    handle(s);
                                }
                            });
                        } catch (Exception e) {
                            if (running) try { Thread.sleep(200); } catch (Exception ignored) { }
                        }
                    }
                }
            }, "mclite-mirror-http");
            t.setDaemon(true);
            t.start();
            Thread d = new Thread(new Runnable() {
                public void run() {
                    discovery();
                }
            }, "mclite-mirror-discovery");
            d.setDaemon(true);
            d.start();
            System.out.println("[mirror] mobile " + localUrl);
        } catch (Exception e) {
            running = false;
            System.out.println("[mirror] mobile start failed: " + e);
        }
    }

    public static boolean running() {
        return running;
    }

    public static String url() {
        return running ? localUrl : "";
    }

    public static String loopbackUrl() {
        return running ? "http://127.0.0.1:" + PORT : "";
    }

    public static JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", running);
            o.put("url", url());
            o.put("port", PORT);
            File cache = cacheDir();
            o.put("versions", count(new File(cache, "versions"), ".json"));
            o.put("jars", count(new File(cache, "versions"), ".jar"));
            o.put("java", javaFiles().size());
        } catch (Exception ignored) { }
        return o;
    }

    // ============================================================
    //  HTTP
    // ============================================================

    private static void handle(Socket sock) {
        OutputStream out = null;
        try {
            sock.setSoTimeout(60000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] p = line.split(" ");
            if (p.length < 2) return;
            String method = p[0];
            String target = p[1];
            String path = target;
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String host = null;
            String range = null;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c <= 0) continue;
                String k = line.substring(0, c).trim().toLowerCase();
                String v = line.substring(c + 1).trim();
                if (k.equals("host")) host = v;
                if (k.equals("range")) range = v;
            }
            out = sock.getOutputStream();
            boolean head = "HEAD".equals(method);
            if (!"GET".equals(method) && !head) {
                sendText(out, 405, "Method Not Allowed");
                return;
            }
            if (host == null || host.isEmpty()) host = lanIp() + ":" + PORT;
            String base = "http://" + host;
            route(out, path, base, range, head);
        } catch (Exception ignored) {
        } finally {
            try { if (out != null) out.flush(); } catch (Exception ignored) { }
            try { sock.close(); } catch (Exception ignored) { }
        }
    }

    private static void route(OutputStream out, String path, String base,
                              String range, boolean head) throws Exception {
        if (path.equals("/health") || path.equals("/mirror/status")) {
            sendJson(out, 200, status());
            return;
        }
        if (path.equals("/")) {
            sendHtml(out, 200, webPage());
            return;
        }
        if (path.equals("/mc/game/version_manifest_v2.json")) {
            JSONObject raw = getJsonCached("manifest.json", UP + "/mc/game/version_manifest_v2.json");
            JSONArray arr = raw.optJSONArray("versions");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject v = arr.optJSONObject(i);
                    if (v == null) continue;
                    try {
                        v.put("url", base + "/version/" + url(v.optString("id", "")) + "/json");
                    } catch (Exception ignored) { }
                }
            }
            sendJson(out, 200, raw);
            return;
        }
        if (path.startsWith("/version/")) {
            String[] ps = path.split("/");
            // /version/<id>/<json|client>
            if (ps.length >= 4) {
                String id = dec(ps[2]);
                String kind = ps[3];
                if (kind.equals("json")) {
                    JSONObject raw = getJsonCached("versions/" + safe(id) + ".json",
                            UP + "/version/" + url(id) + "/json");
                    rewriteVersion(raw, id, base);
                    sendJson(out, 200, raw);
                    return;
                }
                if (kind.equals("client")) {
                    File local = new File(Launcher.get().versionsDir(), safe(id) + "/" + safe(id) + ".jar");
                    File cache = cache("versions/" + safe(id) + ".jar");
                    serve(out, local, cache, UP + "/version/" + url(id) + "/client",
                            "application/java-archive", range, head);
                    return;
                }
            }
        }
        if (path.startsWith("/maven/")) {
            String rel = dec(path.substring(7));
            if (!bad(rel)) {
                File local = new File(Launcher.get().librariesDir(), rel);
                File cache = cache("libraries/" + rel);
                serve(out, local, cache, UP + "/maven/" + rel,
                        "application/java-archive", range, head);
                return;
            }
        }
        if (path.startsWith("/assets/indexes/")) {
            String name = dec(path.substring(16));
            if (!bad(name) && !name.contains("/")) {
                File local = new File(Launcher.get().assetsDir(), "indexes/" + name);
                File cache = cache("assets/indexes/" + name);
                serve(out, local, cache, UP + "/assets/indexes/" + name,
                        "application/json", range, head);
                return;
            }
        }
        if (path.startsWith("/assets/")) {
            String rel = dec(path.substring(8));
            if (rel.matches("^[0-9a-f]{2}/[0-9a-f]{40}$")) {
                File local = new File(Launcher.get().assetsDir(), "objects/" + rel);
                File cache = cache("assets/objects/" + rel);
                serve(out, local, cache, UP + "/assets/" + rel,
                        "application/octet-stream", range, head);
                return;
            }
        }
        if (path.startsWith("/java/")) {
            String name = dec(path.substring(6));
            if (!bad(name) && !name.contains("/")) {
                File f = new File(javaCache(), name);
                if (!f.isFile()) {
                    String up = javaUpstream(name);
                    if (up == null) {
                        sendText(out, 404, "Not Found");
                        return;
                    }
                    fetch(up, f);
                }
                sendFile(out, f, "application/x-xz", range, head);
                return;
            }
        }
        sendText(out, 404, "Not Found");
    }

    private static void rewriteVersion(JSONObject raw, String id, String base) {
        try {
            JSONObject dl = raw.optJSONObject("downloads");
            if (dl != null) {
                JSONObject cl = dl.optJSONObject("client");
                if (cl != null) cl.put("url", base + "/version/" + url(id) + "/client");
            }
            JSONArray libs = raw.optJSONArray("libraries");
            if (libs != null) {
                for (int i = 0; i < libs.length(); i++) {
                    JSONObject lib = libs.optJSONObject(i);
                    if (lib == null) continue;
                    JSONObject ds = lib.optJSONObject("downloads");
                    if (ds == null) continue;
                    JSONObject art = ds.optJSONObject("artifact");
                    if (art != null && art.optString("path", "").length() > 0) {
                        art.put("url", base + "/maven/" + enc(art.optString("path")));
                    }
                    JSONObject cls = ds.optJSONObject("classifiers");
                    if (cls != null) {
                        java.util.Iterator<String> it = cls.keys();
                        while (it.hasNext()) {
                            JSONObject c = cls.optJSONObject(it.next());
                            if (c != null && c.optString("path", "").length() > 0) {
                                c.put("url", base + "/maven/" + enc(c.optString("path")));
                            }
                        }
                    }
                }
            }
            JSONObject ai = raw.optJSONObject("assetIndex");
            if (ai != null) {
                ai.put("url", base + "/assets/indexes/" + enc(ai.optString("id", "")) + ".json");
            }
        } catch (Exception ignored) { }
    }

    // ============================================================
    //  文件 / 缓存
    // ============================================================

    private static void serve(OutputStream out, File local, File cache, String upstream,
                              String mime, String range, boolean head) throws Exception {
        File f = local.isFile() ? local : cache;
        if (!f.isFile()) {
            fetch(upstream, cache);
            f = cache;
        }
        sendFile(out, f, mime, range, head);
    }

    private static JSONObject getJsonCached(String rel, String upstream) throws Exception {
        File f = cache(rel);
        if (!f.isFile()) fetch(upstream, f);
        String s = readText(f);
        return new JSONObject(s);
    }

    private static void fetch(String url, File dest) throws Exception {
        dest.getParentFile().mkdirs();
        Object lock;
        synchronized (LOCKS) {
            lock = LOCKS.get(dest.getPath());
            if (lock == null) {
                lock = new Object();
                LOCKS.put(dest.getPath(), lock);
            }
        }
        synchronized (lock) {
            if (dest.isFile() && dest.length() > 0) return;
            fetchLocked(url, dest);
        }
    }

    private static void fetchLocked(String url, File dest) throws Exception {
        File tmp = new File(dest.getPath() + ".tmp");
        HttpURLConnection c = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", Net.UA);
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            in = c.getInputStream();
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[1 << 18];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) { }
            try { if (out != null) out.close(); } catch (Exception ignored) { }
            if (c != null) c.disconnect();
        }
        if (tmp.length() == 0) {
            tmp.delete();
            throw new IOException("empty");
        }
        if (dest.exists()) dest.delete();
        if (!tmp.renameTo(dest)) throw new IOException("保存失败 " + dest);
    }

    private static void sendFile(OutputStream out, File f, String mime,
                                 String range, boolean head) throws Exception {
        long size = f.length();
        long start = 0, end = size - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String[] r = range.substring(6).split("-", 2);
            try {
                start = Long.parseLong(r[0]);
                if (r.length > 1 && !r[1].isEmpty()) end = Math.min(Long.parseLong(r[1]), size - 1);
                partial = true;
            } catch (Exception ignored) { }
        }
        if (start < 0 || start >= size || end < start) {
            sendText(out, 416, "Range Not Satisfiable");
            return;
        }
        long len = end - start + 1;
        StringBuilder h = new StringBuilder();
        h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(mime).append("\r\n");
        h.append("Content-Length: ").append(len).append("\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        if (partial) h.append("Content-Range: bytes ").append(start).append("-")
                .append(end).append("/").append(size).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        if (head) return;
        FileInputStream in = new FileInputStream(f);
        try {
            long skip = start;
            while (skip > 0) {
                long n = in.skip(skip);
                if (n <= 0) break;
                skip -= n;
            }
            byte[] buf = new byte[1 << 16];
            long left = len;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        } finally {
            in.close();
        }
    }

    private static void sendJson(OutputStream out, int code, JSONObject o) throws Exception {
        byte[] b = o.toString().getBytes("UTF-8");
        sendBytes(out, code, "application/json; charset=utf-8", b);
    }

    private static void sendHtml(OutputStream out, int code, String text) throws Exception {
        sendBytes(out, code, "text/html; charset=utf-8", text.getBytes("UTF-8"));
    }

    private static String webPage() {
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>MCLite 手机镜像站</title><style>"
                + "body{margin:0;background:#070d0a;color:#e6f7ec;font:14px/1.6 system-ui,sans-serif}"
                + "header{padding:24px 6vw;border-bottom:1px solid #1d3a2a}h1{margin:0;color:#6ee7a0}"
                + "main{max-width:1100px;margin:auto;padding:20px 6vw}"
                + ".c{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:10px;margin:16px 0}"
                + ".b{background:#0f1c15;border:1px solid #1d3a2a;border-radius:12px;padding:12px}"
                + ".b b{display:block;font-size:22px;color:#6ee7a0}"
                + "input{width:100%;background:#08120d;border:1px solid #1d3a2a;color:#e6f7ec;border-radius:8px;padding:9px}"
                + "a{color:#6ee7a0;text-decoration:none}table{width:100%;border-collapse:collapse;font-size:12px}"
                + "th,td{text-align:left;padding:7px;border-bottom:1px solid #14271c}th{color:#88a895}"
                + ".j{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:8px}"
                + "</style></head><body><header><h1>MCLite 手机镜像站</h1>"
                + "<div>Minecraft 版本 / 依赖 / 资源 / Java · 手机自建镜像</div></header><main>"
                + "<div class=c><div class=b>版本 JSON<b id=v>—</b></div><div class=b>客户端<b id=j>—</b></div>"
                + "<div class=b>Java<b id=ja>—</b></div></div>"
                + "<p>镜像地址：<code id=a></code></p><h3>手机版推荐</h3><div class=b><b>Minecraft 1.20.1 · 手机优化</b><p>已预置客户端/依赖/资源，可直接安装；Java 17 已内置。</p><button onclick=install('1.20.1')>安装到启动器</button></div><h3>Java 运行时</h3><div class=j id=jl></div>"
                + "<h3>游戏版本</h3><input id=q placeholder=\"搜索版本\" oninput=render()>"
                + "<div style=\"max-height:60vh;overflow:auto;border:1px solid #1d3a2a;border-radius:10px;margin-top:8px\">"
                + "<table><thead><tr><th>版本</th><th>类型</th><th>文件</th></tr></thead><tbody id=r></tbody></table></div>"
                + "<p style=\"color:#88a895;font-size:12px\">手机和电脑同一 WiFi 时，在 MCLite「设置 → 自建镜像源」填这个地址即可。</p>"
                + "<script>var all=[];function q(s){return document.querySelector(s)}"
                + "fetch('health').then(r=>r.json()).then(h=>{q('#v').textContent=h.versions||0;q('#j').textContent=h.jars||0;"
                + "q('#ja').textContent=(h.java||[]).length;q('#a').textContent=h.url||location.origin;"
                + "q('#jl').innerHTML=(h.java||[]).map(n=>'<div class=b><a href=\"java/'+encodeURIComponent(n)+'\">'+n+'</a></div>').join('')||'暂无';"
                + "return fetch('mc/game/version_manifest_v2.json')}).then(r=>r.json()).then(m=>{all=m.versions||[];render()}).catch(e=>{q('#r').innerHTML='<tr><td>加载失败 '+e+'</td></tr>'})"
                + "var qs=q('#q');function render(){var s=(qs.value||'').toLowerCase();q('#r').innerHTML=all.filter(v=>!s||v.id.toLowerCase().includes(s)).map(v=>'<tr><td><b>'+v.id+'</b></td><td>'+(v.type||'')+'</td><td><a href=\"version/'+encodeURIComponent(v.id)+'/json\">JSON</a> · <a href=\"version/'+encodeURIComponent(v.id)+'/client\">客户端</a><button data-v=\"'+v.id+'\" onclick=\"install(this.dataset.v)\">安装到启动器</button></td></tr>').join('')}"
                + "function install(id){if(window.parent!==window){window.parent.postMessage({type:'mclite-install',version:id},'*')}else{window.open('version/'+encodeURIComponent(id)+'/json','_blank')}}"
+ "</script></main></body></html>";
    }

    private static void sendText(OutputStream out, int code, String text) throws Exception {
        sendBytes(out, code, "text/plain; charset=utf-8", text.getBytes("UTF-8"));
    }

    private static void sendBytes(OutputStream out, int code, String mime, byte[] b) throws Exception {
        String h = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(h.getBytes("UTF-8"));
        out.write(b);
    }

    // ============================================================
    //  发现 / 工具
    // ============================================================

    private static void discovery() {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket(DISCOVERY_PORT);
            byte[] buf = new byte[2048];
            while (running) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String m = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (!m.startsWith("MCLITE_DISCOVER")) continue;
                String json = "{\"ok\":true,\"name\":\"MCLite 手机镜像\",\"url\":\""
                        + localUrl + "\"}";
                byte[] rb = json.getBytes("UTF-8");
                s.send(new DatagramPacket(rb, rb.length, p.getAddress(), p.getPort()));
            }
        } catch (Exception ignored) {
        } finally {
            if (s != null) s.close();
        }
    }

    private static File cacheDir() {
        File d = new File(Launcher.get().dataDir(), "mirror");
        d.mkdirs();
        return d;
    }

    private static File cache(String rel) {
        return new File(cacheDir(), rel);
    }

    private static File javaCache() {
        File d = new File(cacheDir(), "java");
        d.mkdirs();
        return d;
    }

    private static String javaUpstream(String name) {
        if ("jre8.tar.xz".equals(name)) {
            return "https://github.com/StepanTheFlowey/Amethyst-Android/releases/download"
                    + "/build-2/jre8-android-arm64-20260101-release.tar.xz";
        }
        if ("jre17.tar.xz".equals(name)) {
            return "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch"
                    + "/releases/download/jre17-ec28559/jre17-arm64-20210825-release.tar.xz";
        }
        if ("jre21.tar.xz".equals(name)) {
            return "https://github.com/StepanTheFlowey/Amethyst-Android/releases/download"
                    + "/build-2/jre21-android-arm64-20260104-release.tar.xz";
        }
        return null;
    }

    private static List<String> javaFiles() {
        List<String> out = new ArrayList<String>();
        File[] fs = javaCache().listFiles();
        if (fs != null) for (File f : fs) if (f.isFile() && !f.getName().endsWith(".tmp")) out.add(f.getName());
        return out;
    }

    private static int count(File dir, String suffix) {
        int n = 0;
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) if (f.isFile() && f.getName().endsWith(suffix)) n++;
        return n;
    }

    private static String lanIp() {
        try {
            Enumeration<NetworkInterface> is = NetworkInterface.getNetworkInterfaces();
            while (is.hasMoreElements()) {
                NetworkInterface ni = is.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return "127.0.0.1";
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 32768) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), "UTF-8");
    }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String url(String s) {
        return Net.enc(s == null ? "" : s);
    }

    private static String dec(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    private static boolean bad(String rel) {
        return rel == null || rel.isEmpty() || rel.contains("..") || rel.startsWith("/");
    }
}
