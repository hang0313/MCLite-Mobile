package com.mclite.launcher;

import com.mclite.mobile.Downloads;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 基岩版附加包（.mcaddon / .mcpack / .zip）目录管理。
 *
 * 与 PC 版 core/bedrock.py 对齐：
 *   - 附加包放 Launcher.addonsDir()（公共存储 /sdcard/MCLite/addons，没权限时退回私有目录）；
 *   - 包内可以有任意层 manifest.json（.mcaddon 里通常就是一串 .mcpack），
 *     每个 manifest 的 header 给出 name/version/uuid，modules 的 type 决定是行为包还是资源包；
 *   - 导入游戏不是解压，而是把文件本身用 content:// 交给 Minecraft（Platform.openFile），
 *     由游戏自己弹出导入提示。
 *
 * 为什么不在启动器里解压安装：安卓版 Minecraft 只认它自己的导入流程，
 * 手动把包塞进 Android/data 反而会因版本/存储权限问题失败。
 */
public final class AddonStore {

    /** 认作附加包的扩展名（.zip 也接受，从网上下载的包经常是 zip）。 */
    private static final String[] EXTS = {".mcaddon", ".mcpack", ".zip"};

    /** manifest.json 最大读取量，防御畸形包。 */
    private static final int MAX_MANIFEST = 4 * 1024 * 1024;

    /** 导入时小于这个字节数的文件直接忽略（多半是还没下完的临时文件）。 */
    private static final long MIN_IMPORT_SIZE = 100;

    private static final Downloads.Sink QUIET = new Downloads.Sink() {
        public void progress(String stage, long done, long total, long speed) {
            // 单次同步下载不显示进度，前端这里只有「下载中…」文案
        }
    };

    private static final Downloads.Cancel NEVER = new Downloads.Cancel() {
        public boolean cancelled() {
            return false;
        }
    };

    private AddonStore() { }

    /**
     * 统一的 JSONObject.put 包装（整个模块都走它）。
     *
     * 为什么需要：android.jar 里的 org.json.JSONException 是 checked（extends Exception），
     * 而桌面联调用的 org.json.jar 里是 unchecked —— 直接 o.put(...) 在真实 APK 的
     * classpath 上会报「未报告的异常 JSONException」。put 只在 key 为 null 时才抛，
     * 我们传的都是常量 key（值用 JSONObject.NULL 表示空），不可能失败，吞掉即可。
     */
    static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Exception ignored) {
            // 见上：只有非法 key 会抛
        }
    }

    // ------------------------------------------------------------ 目录

    /** 附加包目录（会自动创建）。 */
    public static File dir() {
        File d = Launcher.get().addonsDir();
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    /** 公共下载目录，用于「从下载目录导入」。 */
    public static File downloadsDir() {
        File d = Launcher.get().downloadsDir();
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    public static boolean isAddon(String name) {
        if (name == null) return false;
        String low = name.toLowerCase(Locale.ROOT);
        for (String e : EXTS) {
            if (low.endsWith(e)) return true;
        }
        return false;
    }

    /** 按文件名排序的附加包列表（字段与 bedrock.list_addons 一致）。 */
    public static JSONArray list() {
        JSONArray out = new JSONArray();
        List<File> files = new ArrayList<File>();
        for (File f : Util.listFiles(dir(), null)) {
            if (isAddon(f.getName())) files.add(f);
        }
        // 和 Python 的 sorted() 一样按文件名排序，列表顺序稳定
        Collections.sort(files, new Comparator<File>() {
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (File f : files) out.put(parse(f));
        return out;
    }

    // ------------------------------------------------------------ 解析

    /**
     * 解析一个附加包：{file,size,name,version,uuid,packs,icon,icon_zip,error}。
     * 解析失败不抛异常，把原因写进 error —— 列表页要能把坏包也显示出来让用户删掉。
     */
    public static JSONObject parse(File path) {
        String fileName = path.getName();
        String stem = stemOf(fileName);
        String name = stem;
        String version = "";
        String uuid = "";
        JSONArray packs = new JSONArray();
        String error = null;
        List<String> names = new ArrayList<String>();

        ZipFile zf = null;
        try {
            zf = new ZipFile(path);
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n != null && !n.isEmpty()) names.add(n);
            }
            for (String n : names) {
                if (!n.toLowerCase(Locale.ROOT).endsWith("manifest.json")) continue;
                JSONObject d;
                try {
                    byte[] raw = readEntry(zf, n);
                    if (raw == null) continue;
                    d = new JSONObject(new String(raw, "UTF-8"));
                } catch (Exception e) {
                    continue; // 单个 manifest 坏了不影响其它包
                }
                JSONObject h = d.optJSONObject("header");
                if (h == null) h = new JSONObject();
                List<String> types = new ArrayList<String>();
                JSONArray mods = d.optJSONArray("modules");
                if (mods != null) {
                    for (int i = 0; i < mods.length(); i++) {
                        JSONObject m = mods.optJSONObject(i);
                        if (m != null) types.add(m.optString("type", ""));
                    }
                }
                String hname = h.optString("name", "");
                if (!hname.isEmpty() && name.equals(stem)) name = hname;
                String hv = versionOf(h);
                if (version.isEmpty()) version = hv;
                if (uuid.isEmpty()) uuid = h.optString("uuid", "");
                JSONObject p = new JSONObject();
                put(p, "path", n);
                put(p, "name", hname);
                put(p, "type", packType(types));
                put(p, "version", hv);
                packs.put(p);
            }
        } catch (Exception e) {
            error = "无法解析：" + msg(e);
        } finally {
            Util.close(zf);
        }

        if (error == null && packs.length() == 0) error = "包内没有找到 manifest.json";

        String icon = null;
        for (String n : names) {
            if (n.toLowerCase(Locale.ROOT).endsWith("pack_icon.png")) {
                icon = n;
                break;
            }
        }

        JSONObject info = new JSONObject();
        put(info, "file", fileName);
        put(info, "size", path.isFile() ? path.length() : 0L);
        put(info, "name", name);
        put(info, "version", version);
        put(info, "uuid", uuid);
        put(info, "packs", packs);
        put(info, "icon", icon == null ? JSONObject.NULL : icon);
        // 图标接口要按「路径 + 包内条目」取图，所以这里给绝对路径
        put(info, "icon_zip", path.getAbsolutePath());
        put(info, "error", error == null ? JSONObject.NULL : error);
        return info;
    }

    private static byte[] readEntry(ZipFile zf, String name) {
        try {
            ZipEntry e = zf.getEntry(name);
            if (e == null) return null;
            InputStream in = zf.getInputStream(e);
            try {
                return Util.readUpTo(in, MAX_MANIFEST);
            } finally {
                Util.close(in);
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** 把 header.version 的数组拼成 "1.2.3"（Python 里是 ".".join(...)）。 */
    private static String versionOf(JSONObject header) {
        JSONArray v = header.optJSONArray("version");
        if (v == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length(); i++) {
            if (sb.length() > 0) sb.append('.');
            sb.append(String.valueOf(v.opt(i)));
        }
        return sb.toString();
    }

    /** modules 的 type 决定包类型，和 PC 版判断顺序一致。 */
    private static String packType(List<String> types) {
        for (String t : types) if ("data".equals(t)) return "行为包";
        for (String t : types) if ("resources".equals(t)) return "资源包";
        return "附加包";
    }

    private static String stemOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    // ------------------------------------------------------------ 文件名

    /**
     * 清洗文件名：替换 Windows/Unix 都不允许的字符，限长 120。
     * 名字来自网络（URL 或页面标题），必须挡住 ../ 之类的路径穿越。
     */
    public static String safeFilename(String name) {
        String n = name == null ? "" : name.trim();
        StringBuilder sb = new StringBuilder(n.length());
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c < 0x20 || "<>:|?*\"\\/".indexOf(c) >= 0) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        n = sb.toString().trim();
        if (n.length() > 120) n = n.substring(0, 120);
        return n;
    }

    /**
     * 目录里已有的同名文件不覆盖，改成 "名字(1).扩展名"。
     * 返回一个可写的新文件路径（不创建文件本身）。
     */
    public static File uniqueFile(File dir, String fileName) {
        File dest = new File(dir, fileName);
        if (!dest.exists()) return dest;
        String stem = stemOf(fileName);
        String ext = fileName.substring(stem.length());
        int i = 1;
        while (dest.exists()) {
            dest = new File(dir, stem + "(" + i + ")" + ext);
            i++;
            if (i > 9999) break; // 防止病态情况下死循环
        }
        return dest;
    }

    /** 按文件名找到附加包目录里的文件；不存在返回 null（文件名已清洗，不会飞出目录）。 */
    public static File fileByName(String fileName) {
        String safe = safeFilename(fileName);
        if (safe.isEmpty()) return null;
        File f = new File(dir(), safe);
        return f.isFile() ? f : null;
    }

    // ------------------------------------------------------------ 下载 / 保存

    /**
     * 从 URL 下载到附加包目录（同步，前端这里是「下载并安装」按钮）。
     * 走 Downloads 引擎：断点续传 + 失败重试，比裸 HttpURLConnection 稳。
     */
    public static JSONObject download(String url, String suggested) throws ApiException {
        String u = url == null ? "" : url.trim();
        String low = u.toLowerCase(Locale.ROOT);
        if (!low.startsWith("http://") && !low.startsWith("https://")) {
            throw new ApiException("只支持 http:// 或 https:// 下载链接");
        }
        String raw = suggested == null ? "" : suggested.trim();
        if (raw.isEmpty()) raw = fileNameFromUrl(u);
        String fileName = safeFilename(raw);
        if (fileName.isEmpty()) fileName = "addon.mcaddon";
        if (!isAddon(fileName)) fileName = fileName + ".mcaddon";

        File dest = uniqueFile(dir(), fileName);
        fetch(u, dest);
        JSONObject info = parse(dest);
        JSONObject out = new JSONObject();
        put(out, "file", info);
        put(out, "path", dest.getAbsolutePath());
        return out;
    }

    /**
     * 保存一段转换器产出的附加包（写进 addons 目录并解析）。
     *
     * 注意：/api/bedrock/save-converted 这个接口由 ConvertApi 实现，这里只提供
     * 「重名不覆盖 + 解析」这段公共逻辑，供其它模块复用，不参与路由。
     */
    public static JSONObject saveBytes(String fileName, byte[] data) throws ApiException {
        if (data == null || data.length == 0) throw new ApiException("文件为空");
        String name = safeFilename(fileName);
        if (name.isEmpty()) name = "addon.mcaddon";
        if (!isAddon(name)) name = name + ".mcaddon";
        File dest = uniqueFile(dir(), name);
        try {
            Util.writeBytes(dest, data);
        } catch (IOException e) {
            throw new ApiException("保存失败：" + msg(e));
        }
        JSONObject out = new JSONObject();
        put(out, "file", parse(dest));
        put(out, "path", dest.getAbsolutePath());
        return out;
    }

    private static void fetch(String url, File dest) throws ApiException {
        try {
            Downloads.single(url, dest, 0, "附加包", QUIET, NEVER);
        } catch (Exception e) {
            // 失败时清掉半截 .part，否则 addons 目录里会攒一堆没法续传的碎片
            File part = new File(dest.getPath() + ".part");
            if (part.isFile()) part.delete();
            throw new ApiException("下载失败：" + msg(e));
        }
        if (!dest.isFile() || dest.length() == 0) {
            // 下到空文件就删掉，免得列表里多一个坏包
            if (dest.isFile()) dest.delete();
            throw new ApiException("下载失败：服务器没有返回内容");
        }
    }

    /** 从 URL 猜文件名（去查询串、取最后一段、解码 %XX）。 */
    private static String fileNameFromUrl(String url) {
        String s = url;
        int qm = s.indexOf('?');
        if (qm >= 0) s = s.substring(0, qm);
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        int slash = s.lastIndexOf('/');
        return Util.urlDecodePath(slash >= 0 ? s.substring(slash + 1) : s);
    }

    // ------------------------------------------------------------ 导入 / 删除

    /**
     * 交给系统用 Minecraft 打开（content://），由游戏弹出导入提示。
     *
     * mime 说明：.mcaddon/.mcpack 在安卓上没有注册的标准类型，Minecraft 注册的是
     * application/octet-stream；.zip 用 application/zip 让系统能列出候选应用。
     */
    public static void importAddon(String fileName) throws ApiException {
        File f = fileByName(fileName);
        if (f == null) throw new ApiException("附加包不存在：" + (fileName == null ? "" : fileName));
        try {
            Launcher.get().platform.openFile(f, importMime(f.getName()));
        } catch (Exception e) {
            throw new ApiException("无法交给 Minecraft 打开：" + msg(e));
        }
    }

    public static String importMime(String fileName) {
        String low = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (low.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    /** 删除附加包（不存在时不报错，和 PC 版一致）。 */
    public static void delete(String fileName) throws ApiException {
        String safe = safeFilename(fileName);
        if (safe.isEmpty()) throw new ApiException("缺少文件名");
        File f = new File(dir(), safe);
        if (!f.exists()) return;
        if (!f.delete()) throw new ApiException("删除失败：" + safe);
    }

    /**
     * 从下载目录（或指定目录）导入 .mcaddon/.mcpack/.zip。
     * 跳过已存在的同名包、跳过明显没下完的小文件，避免把半截文件导进来。
     */
    public static JSONArray importFromDownloads(String source) throws ApiException {
        File src;
        String s = source == null ? "" : source.trim();
        if (s.isEmpty()) {
            src = downloadsDir();
        } else {
            src = new File(s);
        }
        if (!src.isDirectory()) throw new ApiException("目录不存在：" + src.getAbsolutePath());

        List<File> files = new ArrayList<File>();
        for (File f : Util.listFiles(src, null)) {
            if (isAddon(f.getName())) files.add(f);
        }
        Collections.sort(files, new Comparator<File>() {
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });

        JSONArray imported = new JSONArray();
        for (File f : files) {
            File dest = new File(dir(), f.getName());
            if (dest.exists()) continue;
            if (f.length() < MIN_IMPORT_SIZE) continue;
            if (!copy(f, dest)) continue;
            imported.put(parse(dest));
        }
        return imported;
    }

    private static boolean copy(File src, File dest) {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dest);
            Util.copy(in, out);
            return true;
        } catch (Exception e) {
            if (dest.isFile()) dest.delete();
            return false;
        } finally {
            Util.close(in);
            Util.close(out);
        }
    }

    // ------------------------------------------------------------ 图标

    /**
     * 抽包内的 pack_icon.png。
     * 只允许读 addons 目录里的文件 —— 这个接口的 path 参数来自前端，不能当任意文件读取器。
     */
    public static byte[] iconBytes(String path, String entry) {
        if (path == null || path.isEmpty() || entry == null || entry.isEmpty()) return null;
        String low = entry.toLowerCase(Locale.ROOT);
        if (!low.endsWith(".png") && !low.endsWith(".jpg") && !low.endsWith(".jpeg")) return null;
        File f = new File(path);
        if (!inside(f, dir())) return null;
        try {
            byte[] data = Util.zipEntry(f, entry);
            return data == null || data.length == 0 ? null : data;
        } catch (Exception e) {
            return null;
        }
    }

    /** 图标 mime，跟着包内条目扩展名走。 */
    public static String iconMime(String entry) {
        String low = entry == null ? "" : entry.toLowerCase(Locale.ROOT);
        if (low.endsWith(".jpg") || low.endsWith(".jpeg")) return "image/jpeg";
        return "image/png";
    }

    private static boolean inside(File f, File dir) {
        try {
            String base = dir.getCanonicalPath();
            String real = f.getCanonicalPath();
            if (real.equals(base)) return false;
            return real.startsWith(base + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    // ------------------------------------------------------------ 杂项

    static String msg(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return m == null || m.trim().isEmpty() ? e.getClass().getSimpleName() : m.trim();
    }
}
