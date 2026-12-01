package com.mclite.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 从 Mojang 官方源（或国内镜像）下载 Java 版游戏文件，落成标准的 .minecraft 目录结构：
 *
 *   minecraft/versions/<id>/<id>.json      版本定义
 *   minecraft/versions/<id>/<id>.jar       客户端主程序
 *   minecraft/libraries/...                Java 依赖库
 *   minecraft/assets/indexes/<id>.json     资源索引
 *   minecraft/assets/objects/..            资源文件（可选）
 *
 * 下载交给 {@link Downloads}：镜像优先、8 线程并发、断点续传、失败重试。
 *
 * 说明：Mojang 只提供 x86_64 的 natives，arm64 手机用不了，所以这里不下 natives，
 * 交给启动器自带的 LWJGL 移植层处理。
 */
public class MojangDownloader {

    private static final String MANIFEST =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final long MANIFEST_TTL = 2 * 3600 * 1000L;

    // ------------------------------------------------------------ 清单

    /** 版本清单，带本地缓存（2 小时）。 */
    public static JSONObject manifest(File mcDir) throws Exception {
        File cache = new File(mcDir, "_manifest.json");
        if (cache.isFile() && System.currentTimeMillis() - cache.lastModified() < MANIFEST_TTL) {
            try {
                return new JSONObject(readText(cache));
            } catch (Exception ignored) { }
        }
        String body = Downloads.text(MANIFEST);
        JSONObject o = new JSONObject(body);
        mcDir.mkdirs();
        writeText(cache, body);
        return o;
    }

    /** 已下载的版本 id 列表。 */
    public static List<String> installed(File mcDir) {
        List<String> out = new ArrayList<String>();
        File dir = new File(mcDir, "versions");
        File[] subs = dir.listFiles();
        if (subs == null) return out;
        for (File d : subs) {
            if (!d.isDirectory()) continue;
            File jar = new File(d, d.getName() + ".jar");
            File json = new File(d, d.getName() + ".json");
            if (jar.isFile() && json.isFile() && jar.length() > 0) out.add(d.getName());
        }
        return out;
    }

    /** 某个版本占用的字节数。 */
    public static long versionBytes(File mcDir, String id) {
        File d = new File(new File(mcDir, "versions"), id);
        return dirSize(d);
    }

    private static long dirSize(File f) {
        if (f == null) return 0;
        if (f.isFile()) return f.length();
        File[] kids = f.listFiles();
        if (kids == null) return 0;
        long s = 0;
        for (File k : kids) s += dirSize(k);
        return s;
    }

    // ------------------------------------------------------------ 下载

    /**
     * 下载指定版本。
     *
     * @param sink 进度回调（stage, done, total, speedBps）
     */
    public static void download(String versionId, File mcDir, boolean withAssets,
                                Downloads.Sink sink, Downloads.Cancel c) throws Exception {
        JSONObject man = manifest(mcDir);
        JSONArray vers = man.getJSONArray("versions");
        String vurl = null;
        for (int i = 0; i < vers.length(); i++) {
            JSONObject v = vers.getJSONObject(i);
            if (versionId.equals(v.optString("id"))) {
                vurl = v.optString("url");
                break;
            }
        }
        if (vurl == null || vurl.isEmpty()) throw new Exception("清单里没有这个版本");

        JSONObject vj = versionJson(versionId, vurl);
        File vdir = new File(new File(mcDir, "versions"), versionId);
        if (!vdir.exists() && !vdir.mkdirs()) throw new Exception("无法创建版本目录");
        writeText(new File(vdir, versionId + ".json"), vj.toString(2));

        // 1) 客户端主程序
        JSONObject downloads = vj.optJSONObject("downloads");
        JSONObject client = downloads == null ? null : downloads.optJSONObject("client");
        if (client != null && !client.optString("url").isEmpty()) {
            List<Downloads.Task> one = new ArrayList<Downloads.Task>();
            one.add(new Downloads.Task(client.optString("url"),
                    new File(vdir, versionId + ".jar"),
                    client.optLong("size"),
                    Downloads.clientJarUrl(versionId))
                    .hash(client.optString("sha1")));
            Downloads.run(one, "客户端主程序", sink, c);
        }
        if (c.cancelled()) return;

        // 2) 依赖库（按 rules 过滤：Android 视作 Linux / arm64）
        JSONArray libs = vj.optJSONArray("libraries");
        List<Downloads.Task> libTasks = new ArrayList<Downloads.Task>();
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.optJSONObject(i);
                if (lib == null || !allowed(lib.optJSONArray("rules"))) continue;
                JSONObject arts = lib.optJSONObject("downloads");
                JSONObject art = arts == null ? null : arts.optJSONObject("artifact");
                if (art == null) continue;
                String u = art.optString("url");
                String path = art.optString("path");
                if (u.isEmpty() || path.isEmpty()) continue;
                File dest = new File(mcDir, "libraries/" + path);
                if (dest.isFile() && dest.length() == art.optLong("size")) continue;
                libTasks.add(new Downloads.Task(u, dest, art.optLong("size"))
                        .hash(art.optString("sha1")));
            }
        }
        Downloads.run(libTasks, "依赖库", sink, c);
        if (c.cancelled()) return;

        // 3) 资源索引
        JSONObject assetIndex = vj.optJSONObject("assetIndex");
        File indexFile = null;
        if (assetIndex != null && !assetIndex.optString("url").isEmpty()) {
            indexFile = new File(mcDir, "assets/indexes/" + versionId + ".json");
            if (!(indexFile.isFile() && indexFile.length() > 0)) {
                List<Downloads.Task> one = new ArrayList<Downloads.Task>();
                one.add(new Downloads.Task(assetIndex.optString("url"), indexFile,
                        assetIndex.optLong("size")));
                Downloads.run(one, "资源索引", sink, c);
            }
        }
        if (c.cancelled()) return;

        // 4) 资源文件（可选，几百 MB）
        if (withAssets && indexFile != null && indexFile.isFile()) {
            JSONObject idx = new JSONObject(readText(indexFile));
            JSONObject objects = idx.optJSONObject("objects");
            if (objects != null) {
                List<Downloads.Task> assetTasks = new ArrayList<Downloads.Task>();
                java.util.Iterator<String> keys = objects.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    JSONObject o = objects.optJSONObject(key);
                    if (o == null) continue;
                    String hash = o.optString("hash");
                    if (hash.length() < 4) continue;
                    File dest = new File(mcDir, "assets/objects/" + hash.substring(0, 2) + "/" + hash);
                    if (dest.isFile() && dest.length() == o.optLong("size")) continue;
                    assetTasks.add(new Downloads.Task(
                            "https://resources.download.minecraft.net/"
                                    + hash.substring(0, 2) + "/" + hash,
                            dest, o.optLong("size")));
                }
                Downloads.run(assetTasks, "资源文件", sink, c);
            }
        }

        // 收尾：标记一下，方便 UI 判断是「完整安装」还是「只下了主体」
        writeText(new File(vdir, ".mclite-installed"),
                "{\"assets\":" + withAssets + ",\"at\":" + System.currentTimeMillis() + "}");
        sink.progress("完成", 100, 100, 0);
    }

    /** 取版本定义：镜像优先，失败回退官方。 */
    private static JSONObject versionJson(String id, String officialUrl) throws Exception {
        Exception last = null;
        String[] urls = Downloads.mirrorOn()
                ? new String[]{Downloads.versionJsonUrl(id), officialUrl}
                : new String[]{officialUrl};
        for (String u : urls) {
            try {
                return new JSONObject(Downloads.text(u));
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new Exception("取版本定义失败");
    }

    // ------------------------------------------------------------ 规则

    /** 判断一条 library 是否适用于当前设备（Android 当 Linux，arm64）。 */
    private static boolean allowed(JSONArray rules) {
        if (rules == null || rules.length() == 0) return true;
        boolean allow = false;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r == null) continue;
            String action = r.optString("action");
            JSONObject os = r.optJSONObject("os");
            boolean hit = true;
            if (os != null) {
                String name = os.optString("name", "");
                if (name.equals("windows") || name.equals("osx")) hit = false;
                String arch = os.optString("arch", "");
                if (hit && !arch.isEmpty() && arch.contains("x86")) hit = false;
                String ver = os.optString("version", "");
                if (hit && !ver.isEmpty()) hit = false;
            }
            if (hit) allow = "allow".equals(action);
        }
        return allow;
    }

    // ------------------------------------------------------------ 工具

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 15];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static void writeText(File f, String s) throws Exception {
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        FileOutputStream out = new FileOutputStream(f);
        out.write(s.getBytes("UTF-8"));
        out.close();
    }
}
