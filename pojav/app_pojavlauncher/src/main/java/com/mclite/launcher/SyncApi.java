package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** 手机版服务器模组同步。 */
public final class SyncApi implements Api.Module {

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/sync/open".equals(path)) return open();
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if ("/api/sync/export".equals(path)) return export(body == null ? "" : body.optString("version", ""));
        if ("/api/sync/now".equals(path)) {
            if (body == null) throw new ApiException("缺少参数");
            return sync(body.optString("version", ""), body.optString("url", ""));
        }
        return null;
    }

    private static File syncDir() {
        return new File(Launcher.get().gameDir(), "server-sync");
    }

    private static String sha1(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static String sha1(File f) throws Exception {
        InputStream in = new FileInputStream(f);
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) md.update(b, 0, n);
        in.close();
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static String safeVersion(String vid) throws Exception {
        vid = vid == null ? "" : vid.trim();
        if (vid.isEmpty()) throw new ApiException("先选择一个版本");
        if (".".equals(vid) || "..".equals(vid) || vid.contains("/") || vid.contains("\\"))
            throw new ApiException("非法的版本 ID");
        return vid;
    }

    private static File safeChild(File base, String rel) throws Exception {
        File f = new File(base, rel);
        String b = base.getCanonicalPath() + File.separator;
        if (!f.getCanonicalPath().startsWith(b)) throw new ApiException("路径越界");
        return f;
    }

    private static void copy(InputStream in, File out) throws Exception {
        File p = out.getParentFile();
        if (p != null) p.mkdirs();
        FileOutputStream fo = new FileOutputStream(out);
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) fo.write(b, 0, n);
        fo.close();
        in.close();
    }

    private Object export(String version) throws Exception {
        String vid = safeVersion(version);
        Launcher l = Launcher.get();
        File moddir = l.modsDir(vid);
        moddir.mkdirs();
        File outdir = syncDir();
        outdir.mkdirs();
        String name = vid.replaceAll("[^0-9A-Za-z_-]", "_");
        File out = new File(outdir, name + ".mclite-sync.zip");
        ZipOutputStream z = new ZipOutputStream(new FileOutputStream(out));
        JSONArray files = new JSONArray();
        int count = 0;
        try {
            File[] fs = moddir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (!f.isFile() || !f.getName().endsWith(".jar")) continue;
                    JSONObject o = new JSONObject();
                    o.put("file", f.getName());
                    o.put("sha1", sha1(f));
                    o.put("size", f.length());
                    files.put(o);
                    z.putNextEntry(new ZipEntry("mods/" + f.getName()));
                    InputStream in = new FileInputStream(f);
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) z.write(b, 0, n);
                    in.close();
                    z.closeEntry();
                    count++;
                }
            }
            File vdir = new File(l.versionsDir(), vid);
            File cfg = new File(vdir, "config");
            if (cfg.isDirectory()) zipTree(cfg, "config", z);
            for (String n : new String[]{"options.txt", "servers.dat"}) {
                File f = new File(vdir, n);
                if (f.isFile()) {
                    z.putNextEntry(new ZipEntry(n));
                    InputStream in = new FileInputStream(f);
                    byte[] b = new byte[8192];
                    int x;
                    while ((x = in.read(b)) > 0) z.write(b, 0, x);
                    in.close();
                    z.closeEntry();
                }
            }
            JSONObject manifest = new JSONObject();
            manifest.put("format", "mclite-sync/1");
            manifest.put("name", vid);
            manifest.put("mc", "");
            manifest.put("loader", "");
            manifest.put("files", files);
            manifest.put("createdAt", System.currentTimeMillis() / 1000.0);
            z.putNextEntry(new ZipEntry("sync.json"));
            z.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        } finally {
            z.close();
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("path", out.getAbsolutePath());
        o.put("file", out.getName());
        o.put("mods", count);
        o.put("size", out.length());
        return o;
    }

    private static void zipTree(File base, String prefix, ZipOutputStream z) throws Exception {
        File[] fs = base.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) zipTree(f, prefix + "/" + f.getName(), z);
            else if (f.isFile()) {
                z.putNextEntry(new ZipEntry(prefix + "/" + f.getName()));
                InputStream in = new FileInputStream(f);
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) z.write(b, 0, n);
                in.close();
                z.closeEntry();
            }
        }
    }

    private Object sync(String version, String url) throws Exception {
        String vid = safeVersion(version);
        url = url == null ? "" : url.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            throw new ApiException("同步地址要以 http:// 或 https:// 开头");
        File cache = new File(Launcher.get().gameDir(), "server-sync");
        cache.mkdirs();
        File tmp = File.createTempFile("mclite-sync", ".zip", cache);
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "MCLite/1.5");
            InputStream in = c.getInputStream();
            FileOutputStream fo = new FileOutputStream(tmp);
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) fo.write(b, 0, n);
            fo.close();
            in.close();
            return syncFile(vid, tmp);
        } finally {
            tmp.delete();
        }
    }

    private Object syncFile(String vid, File zip) throws Exception {
        Launcher l = Launcher.get();
        File moddir = l.modsDir(vid);
        moddir.mkdirs();
        ZipFile z = new ZipFile(zip);
        int added = 0, updated = 0, removed = 0;
        try {
            ZipEntry me = z.getEntry("sync.json");
            if (me == null) throw new ApiException("同步包缺少 sync.json");
            JSONObject manifest = new JSONObject(readText(z.getInputStream(me)));
            if (!"mclite-sync/1".equals(manifest.optString("format")))
                throw new ApiException("同步包格式不支持");
            JSONArray fs = manifest.optJSONArray("files");
            List<String> wanted = new ArrayList<String>();
            Map<String, String> hashes = new HashMap<String, String>();
            if (fs != null) {
                for (int i = 0; i < fs.length(); i++) {
                    JSONObject o = fs.optJSONObject(i);
                    if (o == null) continue;
                    String name = new File(o.optString("file", "")).getName();
                    if (name.isEmpty()) continue;
                    ZipEntry e = z.getEntry("mods/" + name);
                    if (e == null) continue;
                    byte[] data = readBytes(z.getInputStream(e));
                    wanted.add(name);
                    hashes.put(name, sha1(data));
                    File dest = safeChild(moddir, name);
                    boolean exists = dest.isFile();
                    if (exists && sha1(dest).equals(hashes.get(name))) continue;
                    if (exists) updated++; else added++;
                    FileOutputStream fo = new FileOutputStream(dest);
                    fo.write(data);
                    fo.close();
                }
            }
            File state = new File(moddir, ".mclite-sync-state.json");
            if (state.isFile()) {
                try {
                    JSONObject old = new JSONObject(Util.readText(state));
                    JSONArray of = old.optJSONArray("files");
                    if (of != null) {
                        for (int i = 0; i < of.length(); i++) {
                            String name = of.optString(i, "");
                            if (!wanted.contains(name)) {
                                File f = new File(moddir, new File(name).getName());
                                if (f.isFile() && f.delete()) removed++;
                            }
                        }
                    }
                } catch (Exception ignored) { }
            }
            JSONArray nf = new JSONArray();
            for (String s : wanted) nf.put(s);
            JSONObject ns = new JSONObject();
            ns.put("files", nf);
            ns.put("at", System.currentTimeMillis() / 1000.0);
            writeText(state, ns.toString(2));
            Enumeration<? extends ZipEntry> en = z.entries();
            File vdir = new File(l.versionsDir(), vid);
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String n = e.getName();
                if (n.startsWith("config/") || "options.txt".equals(n) || "servers.dat".equals(n)) {
                    File out = safeChild(vdir, n);
                    copy(z.getInputStream(e), out);
                }
            }
        } finally {
            z.close();
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("added", added);
        o.put("updated", updated);
        o.put("removed", removed);
        o.put("total", 0);
        o.put("name", manifestName(zip));
        return o;
    }

    private Object open() throws Exception {
        File d = syncDir();
        d.mkdirs();
        try { Launcher.get().platform.openFolder(d); } catch (Exception ignored) { }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("dir", d.getAbsolutePath());
        return o;
    }

    public static String tryAuto(JSONObject cfg, String vid) {
        try {
            if (!cfg.optBoolean("sync_auto", false)) return "";
            String url = cfg.optString("sync_url", "").trim();
            if (url.isEmpty()) return "";
            SyncApi api = new SyncApi();
            JSONObject r = (JSONObject) api.sync(vid, url);
            return "服务器模组同步：新增 " + r.optInt("added") + " / 更新 " + r.optInt("updated")
                    + " / 移除 " + r.optInt("removed");
        } catch (Exception e) {
            return "服务器模组同步失败，继续启动：" + e.getMessage();
        }
    }

    private static String manifestName(File zip) {
        try {
            ZipFile z = new ZipFile(zip);
            ZipEntry e = z.getEntry("sync.json");
            String n = new JSONObject(readText(z.getInputStream(e))).optString("name", "");
            z.close();
            return n;
        } catch (Exception e) {
            return "";
        }
    }

    private static String readText(InputStream in) throws Exception {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        in.close();
        return out.toByteArray();
    }

    private static void writeText(File f, String s) throws Exception {
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        FileOutputStream fo = new FileOutputStream(f);
        fo.write(s.getBytes(StandardCharsets.UTF_8));
        fo.close();
    }
}
