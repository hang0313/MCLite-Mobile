package com.mclite.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Modrinth 整合包（.mrpack）一键安装。
 *
 * .mrpack 本质是个 zip，里面有：
 *   modrinth.index.json   清单：依赖（MC 版本 / 加载器）、files[]（要下的文件及路径）
 *   overrides/            要覆盖进实例目录的文件（配置、脚本等）
 *   client-overrides/     同上，仅客户端（后解压，优先级更高）
 *
 * 安装流程：下 mrpack → 读 index → 并发下所有 files → 解压 overrides → 写元数据。
 * 每个整合包装在自己的实例目录 modpacks/&lt;slug&gt; 下，互不干扰。
 *
 * 和 PC 版 core/modpack.py 对齐的安全校验：
 *   1) files[].path 与 overrides 条目都要落在实例目录内（挡 ../ 与绝对路径）；
 *   2) files[].env.client == "unsupported" 的条目跳过（服务端专用）；
 *   3) overrides 先解压、client-overrides 后解压，后者覆盖前者；
 *   4) 带 sha1 的文件下载后校验；已下好且校验通过的直接跳过。
 */
public final class ModpackInstaller {

    private static final String API = "https://api.modrinth.com/v2";

    /** 安装日志回调（可空）；给 Tasks 用，旧 JS 桥调用时不传。 */
    public interface Log {
        void log(String level, String message);
    }

    /** 取版本信息（含下载地址与整合包元数据）。 */
    public static JSONObject version(String versionId) throws Exception {
        return new JSONObject(Downloads.text(API + "/version/" + versionId));
    }

    /** 取某个整合包的最新版本列表。 */
    public static String versions(String slug) throws Exception {
        return Downloads.text(API + "/project/" + slug + "/version");
    }

    /** 整合包实例根目录。 */
    private static File packsRoot(File mcDir) {
        return new File(mcDir, "modpacks");
    }

    /** 整合包实例目录。 */
    public static File packDir(File mcDir, String slug) {
        return new File(packsRoot(mcDir), safe(slug));
    }

    /**
     * 已装好的整合包列表（读每个实例下的 mclite-pack.json）。
     * 每条补上 dir（绝对路径）与 size（目录占用），字段和 core/modpack.py installed() 一致。
     */
    public static JSONArray installedList(File mcDir) {
        JSONArray arr = new JSONArray();
        File[] subs = packsRoot(mcDir).listFiles();
        if (subs == null) return arr;
        List<File> dirs = new ArrayList<File>();
        for (File d : subs) {
            if (d.isDirectory()) dirs.add(d);
        }
        Collections.sort(dirs, new Comparator<File>() {
            public int compare(File a, File b) {
                return a.getName().toLowerCase(Locale.ROOT)
                        .compareTo(b.getName().toLowerCase(Locale.ROOT));
            }
        });
        for (File d : dirs) {
            File meta = new File(d, "mclite-pack.json");
            if (!meta.isFile()) continue;
            try {
                JSONObject o = new JSONObject(readText(meta));
                o.put("dir", d.getAbsolutePath());
                o.put("size", dirSize(d));
                arr.put(o);
            } catch (Exception ignored) {
                // 元数据坏了就当没装过，不要让整个列表打不开
            }
        }
        return arr;
    }

    /** 旧 JS 桥用的字符串版本。 */
    public static String installed(File mcDir) {
        return installedList(mcDir).toString();
    }

    /** 删除某个整合包实例。 */
    public static void remove(File mcDir, String slug) {
        deleteTree(packDir(mcDir, slug));
    }

    // ------------------------------------------------------------ 安装

    /** 兼容旧调用：不传标题，用版本名当包名。 */
    public static JSONObject install(String versionId, File mcDir, String slug,
                                     Downloads.Sink sink, Downloads.Cancel c) throws Exception {
        return install(versionId, mcDir, slug, "", null, sink, c);
    }

    /**
     * 安装整合包。
     *
     * @param versionId Modrinth 的 version id（不是版本号）
     * @param title     搜索结果里的项目名（PC 版优先用它，别拿版本号当包名）
     * @return 元数据 JSON；被取消时返回 null
     */
    public static JSONObject install(String versionId, File mcDir, String slug, String title,
                                     Log log, Downloads.Sink sink, Downloads.Cancel c)
            throws Exception {
        Downloads.resetFailures();
        note(log, "info", "读取整合包版本 " + versionId);

        // 1) 版本信息 → 找 .mrpack
        JSONObject vj = version(versionId);
        JSONObject packFile = null;
        JSONArray files = vj.optJSONArray("files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f == null) continue;
                String fn = f.optString("filename", "");
                if (fn.endsWith(".mrpack")) {
                    packFile = f;
                    break;
                }
                if (packFile == null && f.optBoolean("primary")) packFile = f;
            }
        }
        if (packFile == null || packFile.optString("url", "").isEmpty()) {
            throw new Exception("这个版本没有 .mrpack 文件");
        }

        String name = title == null ? "" : title.trim();
        if (name.isEmpty()) name = vj.optString("name", "");
        if (name.isEmpty()) name = slug;

        File dir = packDir(mcDir, slug);
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建实例目录");

        // 2) 下整合包本体（带 sha1 校验）
        File pack = new File(dir, ".pack.mrpack");
        Downloads.Task packTask = new Downloads.Task(packFile.optString("url"),
                pack, packFile.optLong("size", 0));
        JSONObject ph = packFile.optJSONObject("hashes");
        packTask.sha1 = ph == null ? "" : ph.optString("sha1", "");
        List<Downloads.Task> one = new ArrayList<Downloads.Task>();
        one.add(packTask);
        try {
            Downloads.run(one, "整合包本体", sink, c);
        } catch (Exception e) {
            if (c.cancelled()) return null;
            throw new Exception("整合包本体下载失败：" + e.getMessage());
        }
        if (c.cancelled()) return null;
        note(log, "info", "整合包本体已下载 " + (pack.length() / 1024) + " KB");

        // 3) 读 index
        JSONObject idx;
        JSONObject deps;
        List<String> overrides = new ArrayList<String>(); // overrides/ 优先于 client-overrides/
        ZipFile zip = null;
        try {
            zip = new ZipFile(pack);
            ZipEntry ie = zip.getEntry("modrinth.index.json");
            if (ie == null) throw new Exception("不是有效的 mrpack：缺 modrinth.index.json");
            idx = new JSONObject(readStream(zip.getInputStream(ie)));
            deps = idx.optJSONObject("dependencies");

            String loaderName = loaderOf(deps);
            String loaderVer = loaderVersionOf(deps);
            note(log, "info", "目标：MC " + (deps == null ? "?" : deps.optString("minecraft", "?"))
                    + " / " + (loaderName.isEmpty() ? "vanilla" : loaderName)
                    + (loaderVer.isEmpty() ? "" : " " + loaderVer));

            // 先记下 overrides 条目，后面分两轮解压（顺序决定谁能覆盖谁）
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (e.isDirectory()) continue;
                if (n.startsWith("overrides/") || n.startsWith("client-overrides/")) {
                    overrides.add(n);
                }
            }

            // 4) 组装 files[] 下载任务
            List<Downloads.Task> tasks = new ArrayList<Downloads.Task>();
            int skipped = 0;
            long totalBytes = 0;
            JSONArray fs = idx.optJSONArray("files");
            if (fs != null) {
                for (int i = 0; i < fs.length(); i++) {
                    JSONObject f = fs.optJSONObject(i);
                    if (f == null) continue;
                    JSONObject env = f.optJSONObject("env");
                    if (env != null && "unsupported".equals(env.optString("client"))) {
                        skipped++;             // 仅服务端条目，客户端装了反而会崩
                        continue;
                    }
                    String rel = f.optString("path", "");
                    JSONArray dl = f.optJSONArray("downloads");
                    if (rel.isEmpty() || dl == null || dl.length() == 0) continue;
                    String url = dl.optString(0, "");
                    if (url.isEmpty()) continue;
                    File dest = new File(dir, rel);
                    if (!isInside(dir, dest)) {
                        skipped++;
                        note(log, "warn", "跳过越界路径 " + rel);
                        continue;
                    }
                    // 先把目录建好：并发下载时多个线程抢同一个目录会互相干扰
                    File parent = dest.getParentFile();
                    if (parent != null) parent.mkdirs();
                    long size = f.optLong("fileSize", 0);
                    JSONObject hashes = f.optJSONObject("hashes");
                    String sha1 = hashes == null ? "" : hashes.optString("sha1", "");
                    // 已下好且 sha1 对得上就不再重下（重装/续装很快）
                    if (dest.isFile() && !sha1.isEmpty() && sha1.equalsIgnoreCase(sha1Of(dest))) {
                        continue;
                    }
                    String alt = dl.length() > 1 ? dl.optString(1, "") : "";
                    Downloads.Task task = alt.isEmpty()
                            ? new Downloads.Task(url, dest, size)
                            : new Downloads.Task(url, dest, size, alt);
                    task.sha1 = sha1;
                    tasks.add(task);
                    totalBytes += Math.max(0, size);
                }
            }
            note(log, "info", "需要下载 " + tasks.size() + " 个文件（跳过 " + skipped
                    + " 个仅服务端/越界条目），共 " + fmtMB(totalBytes) + " MB");

            if (!tasks.isEmpty()) {
                try {
                    Downloads.run(tasks, "整合包文件", sink, c);
                } catch (Exception e) {
                    if (c.cancelled()) return null;
                    throw new Exception("整合包文件下载失败（重试会跳过已下好的）：" + e.getMessage());
                }
            }
            if (c.cancelled()) return null;

            // 5) 解压 overrides：先 overrides/ 再 client-overrides/（后者覆盖前者）
            int n1 = unzipOverrides(zip, dir, "overrides/", c);
            if (c.cancelled()) return null;
            if (n1 > 0) note(log, "info", "overrides 已覆盖 " + n1 + " 个文件");
            int n2 = unzipOverrides(zip, dir, "client-overrides/", c);
            if (c.cancelled()) return null;
            if (n2 > 0) note(log, "info", "client-overrides 已覆盖 " + n2 + " 个文件");
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Exception ignored) { }
            }
        }

        // 6) 元数据（installedAt 用秒，和 PC 版 time.time() 一致）
        JSONObject meta = new JSONObject();
        meta.put("slug", slug);
        meta.put("name", name);
        meta.put("versionId", versionId);
        meta.put("versionName", vj.optString("version_number", ""));
        meta.put("mc", deps == null ? "" : deps.optString("minecraft", ""));
        meta.put("loader", loaderOf(deps));
        meta.put("loaderVersion", loaderVersionOf(deps));
        meta.put("installedAt", System.currentTimeMillis() / 1000L);
        meta.put("dir", dir.getAbsolutePath());
        writeText(new File(dir, "mclite-pack.json"), meta.toString(2));
        meta.put("size", dirSize(dir));

        pack.delete(); // 本体留着只占地方，装完就删（PC 版也这样）
        note(log, "info", "安装完成：" + name);
        sink.progress("完成", 1, 1, 0);
        return meta;
    }

    /** 解压某一类 overrides，返回写入文件数；越界条目直接跳过。 */
    private static int unzipOverrides(ZipFile zip, File dir, String prefix, Downloads.Cancel c)
            throws Exception {
        int count = 0;
        Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            if (c.cancelled()) return count;
            ZipEntry e = en.nextElement();
            String n = e.getName();
            if (e.isDirectory() || !n.startsWith(prefix)) continue;
            String rel = n.substring(prefix.length());
            if (rel.isEmpty()) continue;
            File out = new File(dir, rel);
            if (!isInside(dir, out)) continue;
            File parent = out.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) continue;
            InputStream in = zip.getInputStream(e);
            FileOutputStream os = new FileOutputStream(out);
            try {
                byte[] buf = new byte[1 << 15];
                int read;
                while ((read = in.read(buf)) > 0) os.write(buf, 0, read);
            } finally {
                try {
                    in.close();
                } catch (Exception ignored) { }
                os.close();
            }
            count++;
        }
        return count;
    }

    // ------------------------------------------------------------ 依赖名

    /** 加载器名；没有依赖返回空串（PC 版 _loader_name 的行为，前端会显示 vanilla）。 */
    private static String loaderOf(JSONObject deps) {
        if (deps == null) return "";
        if (deps.has("fabric-loader")) return "fabric";
        if (deps.has("quilt-loader")) return "quilt";
        if (deps.has("forge")) return "forge";
        if (deps.has("neoforge")) return "neoforge";
        return "";
    }

    private static String loaderVersionOf(JSONObject deps) {
        if (deps == null) return "";
        String[] keys = {"fabric-loader", "quilt-loader", "forge", "neoforge"};
        for (String k : keys) {
            if (deps.has(k)) return deps.optString(k, "");
        }
        return "";
    }

    // ------------------------------------------------------------ 工具

    private static void note(Log log, String level, String message) {
        if (log != null) log.log(level, message);
    }

    private static String fmtMB(long bytes) {
        return String.valueOf(Math.round(bytes / 1048576.0 * 10.0) / 10.0);
    }

    private static String sha1Of(File f) {
        try {
            return Downloads.sha1Of(f);
        } catch (Exception e) {
            return "";
        }
    }

    /** 目标路径必须落在实例目录内，挡住 ../ 与绝对路径逃逸。 */
    private static boolean isInside(File dir, File f) {
        try {
            String base = dir.getCanonicalPath();
            String p = f.getCanonicalPath();
            return p.equals(base) || p.startsWith(base + File.separator);
        } catch (Exception e) {
            return false;
        }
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

    private static String readStream(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 15];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 15];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    static void writeText(File f, String s) throws Exception {
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        FileOutputStream out = new FileOutputStream(f);
        out.write(s.getBytes("UTF-8"));
        out.close();
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    private static String safe(String s) {
        if (s == null || s.isEmpty()) return "pack";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '-' || ch == '_' || ch == '.') b.append(ch);
            else b.append('_');
        }
        return b.toString();
    }
}
