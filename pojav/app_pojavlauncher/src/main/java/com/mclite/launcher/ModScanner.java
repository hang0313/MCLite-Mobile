package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 本地模组扫描：读 jar 里的元数据、启停（.disabled）、删除、抽图标。
 *
 * 对应 PC 版 core/mods.py 的「本地模组解析」部分，字段名逐个对齐
 * （file/size/name/id/version/description/loader/authors/mc_version/icon/icon_zip），
 * 因为前端 web/app.js 直接读这些字段拼列表和图标地址。
 *
 * 手机上没有 TOML 库，mods.toml 用一个够用的行级解析器读，读不出来再退回正则，
 * 和 core/mods.py 里「tomllib 失败就 re.search」的兜底思路一致。
 */
public final class ModScanner {

    /** 禁用后缀：PC 版就是把 .jar 改名成 .jar.disabled。 */
    public static final String DISABLED = ".disabled";

    private static final String[] ICON_CANDIDATES = {"icon.png", "pack.png", "assets/icon.png"};

    private ModScanner() { }

    // ------------------------------------------------------------ 扫描

    /**
     * 扫描某个版本的 mods 目录（有版本用 versions/&lt;id&gt;/mods，否则 gameDir/mods）。
     */
    public static List<JSONObject> scan(String versionId) throws Exception {
        File dir = Launcher.get().modsDir(versionId);
        List<JSONObject> out = new ArrayList<JSONObject>();
        File[] kids = dir.listFiles();
        if (kids == null) return out;

        List<File> jars = new ArrayList<File>();
        for (File f : kids) {
            if (!f.isFile()) continue;
            String low = f.getName().toLowerCase(Locale.ROOT);
            if (low.endsWith(".jar") || low.endsWith(".jar" + DISABLED)) jars.add(f);
        }
        // 和 Python sorted(d.iterdir()) 一样按文件名排序，保证列表顺序稳定
        Collections.sort(jars, new Comparator<File>() {
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });

        for (File f : jars) {
            JSONObject m = readJarMeta(f);
            m.put("enabled", f.getName().toLowerCase(Locale.ROOT).endsWith(".jar"));
            out.add(m);
        }
        return out;
    }

    /** 读单个 jar 的元数据；坏包只记 error，不抛异常（不然一个坏文件整页白屏）。 */
    public static JSONObject readJarMeta(File path) throws Exception {
        String base = baseName(path.getName());
        JSONObject meta = new JSONObject();
        meta.put("file", path.getName());
        meta.put("size", path.isFile() ? path.length() : 0);
        meta.put("name", base);
        meta.put("id", "");
        meta.put("version", "");
        meta.put("description", "");
        meta.put("loader", "unknown");
        meta.put("authors", new JSONArray());
        meta.put("mc_version", "");
        meta.put("icon", JSONObject.NULL);
        meta.put("icon_zip", path.getAbsolutePath());

        ZipFile zip = null;
        try {
            zip = new ZipFile(path);
            Set<String> names = new HashSet<String>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n != null) names.add(n);
            }
            readLoader(zip, names, meta, base);

            for (String cand : ICON_CANDIDATES) {
                if (names.contains(cand)) {
                    meta.put("icon", cand);
                    break;
                }
            }
            meta.put("iconEntry", meta.opt("icon"));
            meta.put("entries", names.size());
            boolean hasClasses = false, hasAssets = false;
            for (String n : names) {
                if (n.endsWith(".class")) hasClasses = true;
                if (n.startsWith("assets/")) hasAssets = true;
            }
            meta.put("has_classes", hasClasses);
            meta.put("has_assets", hasAssets);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            meta.put("error", msg);
        } finally {
            Util.close(zip);
        }
        return meta;
    }

    /** 按 PC 版的判断顺序识别加载器：fabric → quilt → neo/forge → mcmod.info → 资源包。 */
    private static void readLoader(ZipFile zip, Set<String> names, JSONObject meta, String base)
            throws Exception {
        if (names.contains("fabric.mod.json")) {
            JSONObject d = readJson(zip, "fabric.mod.json");
            if (d == null) d = new JSONObject();
            meta.put("loader", "fabric");
            meta.put("id", d.optString("id", ""));
            String name = d.optString("name", "");
            if (name.isEmpty()) name = d.optString("id", "");
            if (name.isEmpty()) name = base;
            meta.put("name", name);
            meta.put("version", str(d.opt("version")));
            meta.put("description", d.optString("description", "").trim());
            meta.put("authors", authorsOf(d.optJSONArray("authors"), 4));
            JSONObject dep = d.optJSONObject("depends");
            if (dep != null && dep.opt("minecraft") instanceof String) {
                meta.put("mc_version", dep.optString("minecraft", ""));
            }
            return;
        }
        if (names.contains("quilt.mod.json")) {
            JSONObject d = readJson(zip, "quilt.mod.json");
            JSONObject ql = d == null ? null : d.optJSONObject("quilt_loader");
            JSONObject md = ql == null ? null : ql.optJSONObject("metadata");
            meta.put("loader", "quilt");
            meta.put("id", ql == null ? "" : ql.optString("id", ""));
            String name = md == null ? "" : md.optString("name", "");
            if (name.isEmpty()) name = ql == null ? "" : ql.optString("id", "");
            if (name.isEmpty()) name = base;
            meta.put("name", name);
            meta.put("version", ql == null ? "" : str(ql.opt("version")));
            meta.put("description", md == null ? "" : md.optString("description", "").trim());
            return;
        }
        boolean neo = names.contains("META-INF/neoforge.mods.toml");
        String toml = neo ? "META-INF/neoforge.mods.toml"
                : (names.contains("META-INF/mods.toml") ? "META-INF/mods.toml" : null);
        if (toml != null) {
            byte[] raw = readEntry(zip, toml);
            JSONObject d = parseForgeToml(raw == null ? "" : new String(raw, "UTF-8"));
            meta.put("loader", neo ? "neoforge" : "forge");
            meta.put("id", d.optString("modId", ""));
            String name = d.optString("displayName", "");
            if (name.isEmpty()) name = d.optString("modId", "");
            if (name.isEmpty()) name = base;
            meta.put("name", name);
            meta.put("version", d.optString("version", ""));
            meta.put("description", d.optString("description", "").trim());
            Object au = d.opt("authors");
            JSONArray authors = new JSONArray();
            if (au instanceof String && !((String) au).isEmpty()) authors.put((String) au);
            meta.put("authors", authors);
            return;
        }
        if (names.contains("mcmod.info")) {
            JSONObject d = readMcmodInfo(zip, "mcmod.info");
            meta.put("loader", "forge");
            meta.put("id", d.optString("modid", ""));
            String name = d.optString("name", "");
            if (name.isEmpty()) name = base;
            meta.put("name", name);
            meta.put("version", str(d.opt("version")));
            meta.put("description", d.optString("description", ""));
            JSONArray authors = new JSONArray();
            Object au = d.opt("authorList");
            if (au instanceof JSONArray) {
                JSONArray a = (JSONArray) au;
                for (int i = 0; i < a.length(); i++) {
                    String s = a.optString(i, "");
                    if (!s.isEmpty()) authors.put(s);
                }
            } else if (au instanceof String && !((String) au).isEmpty()) {
                authors.put((String) au);
            }
            meta.put("authors", authors);
            return;
        }
        if (names.contains("pack.mcmeta")) meta.put("loader", "resourcepack");
    }

    // ------------------------------------------------------------ 启停 / 删除 / 图标

    /** 启用 ⇄ 禁用：改后缀 .disabled。返回新的文件名与启用状态。 */
    public static JSONObject toggle(String versionId, String fileName) throws Exception {
        File dir = Launcher.get().modsDir(versionId);
        File p = resolve(dir, fileName);
        if (!p.isFile()) throw new ApiException("找不到模组文件：" + fileName);

        File target;
        String name = p.getName();
        if (name.toLowerCase(Locale.ROOT).endsWith(DISABLED)) {
            target = new File(dir, name.substring(0, name.length() - DISABLED.length()));
        } else {
            target = new File(dir, name + DISABLED);
        }
        if (!p.renameTo(target)) throw new ApiException("改名失败：" + name);
        JSONObject out = new JSONObject();
        out.put("file", target.getName());
        out.put("enabled", target.getName().toLowerCase(Locale.ROOT).endsWith(".jar"));
        return out;
    }

    public static void delete(String versionId, String fileName) throws Exception {
        File dir = Launcher.get().modsDir(versionId);
        File p = resolve(dir, fileName);
        if (!p.exists()) return;
        if (!p.delete()) throw new ApiException("删除失败：" + fileName);
    }

    /**
     * 从 jar 里抽一个条目（图标）。
     *
     * path 来自前端 URL，必须挡住任意文件读取：只允许游戏目录里的 .jar。
     */
    public static byte[] iconBytes(File jar, String entry) throws Exception {
        if (jar == null || !jar.isFile()) throw new ApiException("模组文件不存在");
        if (!insideGameDir(jar)) throw new ApiException("不允许读取该路径");
        String name = jar.getName().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".jar") && !name.endsWith(".jar" + DISABLED)) {
            throw new ApiException("不是模组文件");
        }
        if (entry == null || entry.trim().isEmpty()) throw new ApiException("缺少图标路径");

        ZipFile zip = null;
        try {
            zip = new ZipFile(jar);
            ZipEntry e = zip.getEntry(entry);
            if (e == null || e.isDirectory()) return null;
            InputStream in = zip.getInputStream(e);
            try {
                return Util.readAll(in);
            } finally {
                Util.close(in);
            }
        } finally {
            Util.close(zip);
        }
    }

    // ------------------------------------------------------------ 工具

    /** 只允许操作 mods 目录里的普通 .jar 文件名，挡住 ../ 逃逸。 */
    static File resolve(File dir, String fileName) throws ApiException {
        String name = fileName == null ? "" : fileName.trim();
        if (name.isEmpty()) throw new ApiException("缺少文件名");
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf("..") >= 0) {
            throw new ApiException("文件名不合法");
        }
        String low = name.toLowerCase(Locale.ROOT);
        if (!low.endsWith(".jar") && !low.endsWith(".jar" + DISABLED)) {
            throw new ApiException("只能操作 .jar 模组文件");
        }
        return new File(dir, name);
    }

    private static boolean insideGameDir(File f) {
        try {
            String base = Launcher.get().gameDir().getCanonicalPath();
            String p = f.getCanonicalPath();
            return p.equals(base) || p.startsWith(base + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    /** "xxx.jar.disabled" → "xxx"（和 Path.stem + replace(".jar","") 的效果一致）。 */
    static String baseName(String fileName) {
        String n = fileName == null ? "" : fileName;
        if (n.toLowerCase(Locale.ROOT).endsWith(DISABLED)) {
            n = n.substring(0, n.length() - DISABLED.length());
        }
        if (n.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            n = n.substring(0, n.length() - 4);
        }
        return n.replace(".jar", "");
    }

    private static String str(Object v) {
        if (v == null || v == JSONObject.NULL) return "";
        return String.valueOf(v);
    }

    private static JSONArray authorsOf(JSONArray a, int max) throws Exception {
        JSONArray out = new JSONArray();
        if (a == null) return out;
        for (int i = 0; i < a.length() && out.length() < max; i++) {
            Object x = a.opt(i);
            if (x instanceof JSONObject) {
                String name = ((JSONObject) x).optString("name", "");
                if (!name.isEmpty()) out.put(name);
            } else if (x != null && x != JSONObject.NULL) {
                String s = String.valueOf(x);
                if (!s.isEmpty()) out.put(s);
            }
        }
        return out;
    }

    private static JSONObject readJson(ZipFile zip, String name) {
        try {
            byte[] b = readEntry(zip, name);
            if (b == null) return null;
            return new JSONObject(stripBom(new String(b, "UTF-8")));
        } catch (Exception e) {
            return null;
        }
    }

    /** mcmod.info 可能是数组（老格式）或对象（新格式）。 */
    private static JSONObject readMcmodInfo(ZipFile zip, String name) {
        try {
            byte[] b = readEntry(zip, name);
            if (b == null) return new JSONObject();
            String text = stripBom(new String(b, "UTF-8")).trim();
            if (text.startsWith("[")) {
                JSONArray arr = new JSONArray(text);
                if (arr.length() > 0 && arr.optJSONObject(0) != null) return arr.getJSONObject(0);
                return new JSONObject();
            }
            return new JSONObject(text);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String stripBom(String s) {
        if (s != null && s.length() > 0 && s.charAt(0) == '\uFEFF') return s.substring(1);
        return s == null ? "" : s;
    }

    static byte[] readEntry(ZipFile zip, String name) throws Exception {
        ZipEntry e = zip.getEntry(name);
        if (e == null) return null;
        InputStream in = zip.getInputStream(e);
        try {
            return Util.readAll(in);
        } finally {
            Util.close(in);
        }
    }

    // ------------------------------------------------------------ mods.toml

    /**
     * 够用的 mods.toml 解析：只取第一个 [[mods]]（或 [[mod]]）表里的标量键。
     * 没有 [[mods]] 表的怪文件退回按顶层键收集，再不行按 PC 版那样正则兜底。
     */
    static JSONObject parseForgeToml(String raw) throws Exception {
        JSONObject out = new JSONObject();
        String[] lines = raw.split("\n", -1);
        boolean sawEntry = false;
        boolean inEntry = false;
        boolean done = false;

        for (int i = 0; i < lines.length && !done; i++) {
            String line = lines[i];
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("[")) {
                if (t.startsWith("[[mods]]") || t.startsWith("[[mod]]")) {
                    if (sawEntry) {
                        done = true;          // 第一个条目读完
                    } else {
                        sawEntry = true;
                        inEntry = true;
                    }
                } else if (sawEntry) {
                    done = true;              // 进了别的表，第一个条目结束
                } else {
                    inEntry = false;          // 顶层其它表（[dependencies] 之类）
                }
                continue;
            }
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String key = t.substring(0, eq).trim();
            String val = t.substring(eq + 1).trim();
            if (!sawEntry) inEntry = true;    // 没有 [[mods]] 表：顶层键当模组信息
            if (!inEntry) continue;
            if (out.has(key)) continue;
            if (val.startsWith("\"\"\"") || val.startsWith("'''")) {
                String q = val.substring(0, 3);
                StringBuilder sb = new StringBuilder(val.substring(3));
                while (!endsWith(sb, q) && i + 1 < lines.length) {
                    i++;
                    sb.append('\n').append(lines[i]);
                }
                String s = sb.toString();
                if (s.endsWith(q)) s = s.substring(0, s.length() - q.length());
                out.put(key, s);
                continue;
            }
            out.put(key, unquote(val));
        }

        if (out.optString("modId", "").isEmpty()) {
            String[][] fallback = {
                    {"modId", "modId\\s*=\\s*\"([^\"]+)\""},
                    {"version", "version\\s*=\\s*\"([^\"]+)\""},
                    {"displayName", "displayName\\s*=\\s*\"([^\"]+)\""},
                    {"description", "description\\s*=\\s*\"([^\"]+)\""},
            };
            for (String[] f : fallback) {
                if (!out.optString(f[0], "").isEmpty()) continue;
                String v = regexFirst(raw, f[1]);
                if (!v.isEmpty()) out.put(f[0], v);
            }
        }
        return out;
    }

    private static boolean endsWith(StringBuilder sb, String q) {
        int n = sb.length();
        if (n < q.length()) return false;
        return sb.substring(n - q.length()).equals(q);
    }

    private static String unquote(String v) {
        String s = v.trim();
        if (s.length() >= 2) {
            char q = s.charAt(0);
            if (q == '"' || q == '\'') {
                int end = -1;
                for (int i = 1; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (q == '"' && c == '\\') {
                        i++;
                        continue;
                    }
                    if (c == q) {
                        end = i;
                        break;
                    }
                }
                if (end > 0) {
                    String inner = s.substring(1, end);
                    if (q == '"') {
                        inner = inner.replace("\\n", "\n")
                                .replace("\\t", "\t")
                                .replace("\\\"", "\"")
                                .replace("\\\\", "\\");
                    }
                    return inner;
                }
            }
        }
        return s;
    }

    private static String regexFirst(String raw, String pattern) {
        try {
            Matcher m = Pattern.compile(pattern).matcher(raw);
            if (m.find()) return m.group(1);
        } catch (Exception ignored) { }
        return "";
    }
}
