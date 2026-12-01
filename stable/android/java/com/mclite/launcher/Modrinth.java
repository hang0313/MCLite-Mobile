package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.mclite.mobile.Downloads;

/**
 * Modrinth API（v2）封装：搜索、项目版本、版本文件选择、下载。
 *
 * 对应 PC 版 core/mods.py 的 Modrinth 部分与 core/modpack.py 的查询部分。
 * 两点和 PC 版保持一致：
 *   1) 加载器只做 facet 过滤，不强制 MC 版本（很多模组一份文件兼容多个版本）；
 *   2) 下载一律交给 Downloads（镜像回退 / 并发 / 续传 / SHA1 校验）。
 *
 * UA 用启动器名（Net.UA）：Modrinth 会按 UA 限流，不能留空。
 */
public final class Modrinth {

    public static final String API = "https://api.modrinth.com/v2";

    /** 启动器 UA；Net 发请求时统一带上，这里只补 Accept。 */
    public static final String UA = Net.UA;

    /** 支持加载器 facet 的取值；vanilla 与未知值不过滤（同 core/mods.py LOADER_FACET）。 */
    private static final String[] LOADERS = {
            "fabric", "forge", "neoforge", "quilt", "bukkit", "spigot",
            "paper", "purpur", "bungeecord", "velocity",
    };

    /** Modrinth 搜索排序只认这几个值，传错会 400。 */
    private static final String[] SORTS = {"relevance", "downloads", "follows", "newest", "updated"};

    private Modrinth() { }

    // ------------------------------------------------------------ 底层请求

    private static Map<String, String> headers() {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Accept", "application/json");
        return h;
    }

    static String text(String url) throws Exception {
        try {
            return new String(Net.getBytes(url, headers(), 25000), "UTF-8");
        } catch (java.io.IOException e) {
            // 网络问题也转成中文业务错误，前端直接 toast 这句话
            throw new ApiException("访问 Modrinth 失败：" + e.getMessage());
        }
    }

    static JSONObject json(String url) throws Exception {
        return new JSONObject(text(url));
    }

    static JSONArray array(String url) throws Exception {
        return new JSONArray(text(url));
    }

    /** 加载器 → facet 值；null 表示「不过滤」。 */
    static String loaderFacet(String loader) {
        if (loader == null) return null;
        String l = loader.trim().toLowerCase(Locale.ROOT);
        for (String x : LOADERS) {
            if (x.equals(l)) return l;
        }
        return null;
    }

    static String sortValue(String sort) {
        String s = sort == null ? "" : sort.trim().toLowerCase(Locale.ROOT);
        for (String x : SORTS) {
            if (x.equals(s)) return x;
        }
        return "relevance";
    }

    static int clampLimit(int limit) {
        if (limit < 1) return 1;
        return Math.min(limit, 100);
    }

    static JSONArray single(String value) throws Exception {
        JSONArray a = new JSONArray();
        a.put(value);
        return a;
    }

    // ------------------------------------------------------------ 搜索

    /** 模组搜索：字段对齐 core/mods.py search()，同时保留前端用的 id/icon 别名。 */
    public static JSONObject searchMods(String query, String loader, String mcVersion,
                                        int limit, int offset, String sort) throws Exception {
        JSONObject raw = searchRaw(query, "mod", loader, mcVersion, limit, offset, sort);
        JSONArray hits = new JSONArray();
        JSONArray arr = raw.optJSONArray("hits");
        int n = arr == null ? 0 : arr.length();
        for (int i = 0; i < n; i++) {
            JSONObject h = arr.optJSONObject(i);
            if (h == null) continue;
            JSONObject x = new JSONObject();
            String id = h.optString("project_id", "");
            x.put("id", id);
            x.put("project_id", id);
            x.put("slug", h.optString("slug", ""));
            x.put("title", h.optString("title", ""));
            x.put("description", h.optString("description", ""));
            String icon = h.optString("icon_url", "");
            x.put("icon", icon);
            x.put("icon_url", icon);
            x.put("downloads", h.optLong("downloads", 0));
            x.put("follows", h.optLong("follows", 0));
            x.put("author", h.optString("author", ""));
            x.put("versions", tail(h.optJSONArray("versions"), 6));
            x.put("categories", head(h.optJSONArray("categories"), 5));
            x.put("loaders", loadersOf(h));
            hits.put(x);
        }
        return hitsPack(hits, raw, limit, offset);
    }

    /** 整合包搜索：字段对齐 core/modpack.py search()。 */
    public static JSONObject searchPacks(String query, int limit) throws Exception {
        JSONObject raw = searchRaw(query, "modpack", "", "", limit, 0, "relevance");
        JSONArray hits = new JSONArray();
        JSONArray arr = raw.optJSONArray("hits");
        int n = arr == null ? 0 : arr.length();
        for (int i = 0; i < n; i++) {
            JSONObject h = arr.optJSONObject(i);
            if (h == null) continue;
            JSONObject x = new JSONObject();
            String slug = h.optString("slug", "");
            x.put("slug", slug);
            String title = h.optString("title", "");
            x.put("title", title.isEmpty() ? slug : title);
            x.put("description", h.optString("description", ""));
            x.put("icon_url", h.optString("icon_url", ""));
            x.put("downloads", h.optLong("downloads", 0));
            x.put("author", h.optString("author", ""));
            x.put("follows", h.optLong("follows", 0));
            hits.put(x);
        }
        return hitsPack(hits, raw, limit, 0);
    }

    private static JSONObject hitsPack(JSONArray hits, JSONObject raw, int limit, int offset)
            throws Exception {
        JSONObject out = new JSONObject();
        int total = raw.optInt("total_hits", hits.length());
        out.put("hits", hits);
        out.put("total_hits", total);
        out.put("total", total);            // PC 版旧字段名，前端两种都在用
        out.put("offset", raw.optInt("offset", offset));
        out.put("limit", raw.optInt("limit", limit));
        return out;
    }

    private static JSONObject searchRaw(String query, String projectType, String loader,
                                        String mcVersion, int limit, int offset, String sort)
            throws Exception {
        JSONArray facets = new JSONArray();
        facets.put(single("project_type:" + projectType));
        String lf = loaderFacet(loader);
        if (lf != null) facets.put(single("categories:" + lf));
        if (mcVersion != null && !mcVersion.trim().isEmpty()) {
            facets.put(single("versions:" + mcVersion.trim()));
        }
        StringBuilder url = new StringBuilder(API).append("/search");
        url.append("?query=").append(Util.urlEncode(query == null ? "" : query));
        url.append("&facets=").append(Util.urlEncode(facets.toString()));
        url.append("&limit=").append(clampLimit(limit));
        url.append("&offset=").append(Math.max(0, offset));
        url.append("&index=").append(sortValue(sort));
        return json(url.toString());
    }

    // ------------------------------------------------------------ 版本

    /**
     * 项目的模组版本列表：字段对齐 core/mods.py project_versions()。
     * 每个条目只保留主文件，前端点「安装」直接用 file.url / file.sha1。
     */
    public static JSONArray projectVersions(String project, String loader, String mcVersion)
            throws Exception {
        StringBuilder url = new StringBuilder(API)
                .append("/project/").append(Util.urlEncode(project)).append("/version");
        List<String> params = new ArrayList<String>();
        if (mcVersion != null && !mcVersion.trim().isEmpty()) {
            params.add("game_versions=" + Util.urlEncode(single(mcVersion.trim()).toString()));
        }
        String lf = loaderFacet(loader);
        if (lf != null) params.add("loaders=" + Util.urlEncode(single(lf).toString()));
        for (int i = 0; i < params.size(); i++) {
            url.append(i == 0 ? "?" : "&").append(params.get(i));
        }
        JSONArray data = array(url.toString());
        JSONArray out = new JSONArray();
        for (int i = 0; i < data.length(); i++) {
            JSONObject v = data.optJSONObject(i);
            if (v == null) continue;
            JSONObject f = pickFile(v);
            if (f == null) continue;
            JSONObject x = new JSONObject();
            x.put("version_id", v.optString("id", ""));
            x.put("name", v.optString("name", ""));
            x.put("number", v.optString("version_number", ""));
            x.put("game_versions", nonNull(v.optJSONArray("game_versions")));
            x.put("loaders", nonNull(v.optJSONArray("loaders")));
            x.put("date", v.optString("date_published", ""));
            x.put("downloads", v.optLong("downloads", 0));
            x.put("file", fileInfo(f));
            out.put(x);
        }
        return out;
    }

    /** 整合包的版本列表：字段对齐 core/modpack.py versions()。 */
    public static JSONArray packVersions(String slug) throws Exception {
        JSONArray data = array(API + "/project/" + Util.urlEncode(slug) + "/version");
        JSONArray out = new JSONArray();
        for (int i = 0; i < data.length(); i++) {
            JSONObject v = data.optJSONObject(i);
            if (v == null) continue;
            JSONObject x = new JSONObject();
            x.put("id", v.optString("id", ""));
            String name = v.optString("name", "");
            if (name.isEmpty()) name = v.optString("version_number", "");
            x.put("name", name);
            x.put("version_number", v.optString("version_number", ""));
            x.put("game_versions", nonNull(v.optJSONArray("game_versions")));
            x.put("loaders", nonNull(v.optJSONArray("loaders")));
            x.put("date", head(v.optString("date_published", ""), 10));
            x.put("downloads", v.optLong("downloads", 0));
            out.put(x);
        }
        return out;
    }

    /** 版本详情（含 files[]）。 */
    public static JSONObject version(String versionId) throws Exception {
        return json(API + "/version/" + Util.urlEncode(versionId));
    }

    /**
     * 选下载文件：优先 primary，其次第一个。
     * 和 core/mods.py 的 `[f for f in files if f.primary] or files` 等价。
     */
    public static JSONObject pickFile(JSONObject version) {
        if (version == null) return null;
        JSONArray files = version.optJSONArray("files");
        if (files == null || files.length() == 0) return null;
        JSONObject first = null;
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f == null) continue;
            if (first == null) first = f;
            if (f.optBoolean("primary")) return f;
        }
        return first;
    }

    /** 把 Modrinth 的 file 对象压成前端要的字段。 */
    static JSONObject fileInfo(JSONObject f) throws Exception {
        JSONObject x = new JSONObject();
        x.put("url", f.optString("url", ""));
        x.put("filename", f.optString("filename", ""));
        x.put("size", f.optLong("size", 0));
        JSONObject h = f.optJSONObject("hashes");
        x.put("sha1", h == null ? "" : h.optString("sha1", ""));
        return x;
    }

    static String sha1Of(JSONObject file) {
        if (file == null) return "";
        JSONObject h = file.optJSONObject("hashes");
        return h == null ? "" : h.optString("sha1", "");
    }

    // ------------------------------------------------------------ 下载

    /**
     * 下载一个版本文件到目标路径（走 Downloads：镜像/续传/SHA1 校验）。
     */
    public static void download(JSONObject file, File dest, String stage) throws Exception {
        String url = file == null ? "" : file.optString("url", "");
        if (url.isEmpty()) throw new ApiException("文件没有下载地址");
        long size = file.optLong("size", 0);
        Downloads.Task t = new Downloads.Task(url, dest, size);
        t.sha1 = sha1Of(file);
        List<Downloads.Task> one = new ArrayList<Downloads.Task>();
        one.add(t);
        try {
            Downloads.run(one, stage == null || stage.isEmpty() ? "下载文件" : stage,
                    new Downloads.Sink() {
                        public void progress(String s, long done, long total, long speed) { }
                    },
                    new Downloads.Cancel() {
                        public boolean cancelled() { return false; }
                    });
        } catch (Exception e) {
            throw new ApiException("下载失败：" + e.getMessage());
        }
    }

    /**
     * 安装模组到 mods 目录：字段对齐 core/mods.py install_from_modrinth()。
     * 只按加载器过滤；没有结果时退回不过滤（很多模组没填 MC 版本）。
     */
    public static JSONObject installMod(String versionIdMc, String project, String loader)
            throws Exception {
        if (project == null || project.trim().isEmpty()) throw new ApiException("缺少 project");
        JSONArray vers = projectVersions(project, loader, "");
        if (vers.length() == 0) vers = projectVersions(project, "", "");
        if (vers.length() == 0) throw new ApiException("没有找到适配该加载器的文件");

        JSONObject v = vers.getJSONObject(0);
        JSONObject file = v.optJSONObject("file");
        if (file == null) throw new ApiException("版本里没有可下载的文件");

        File dir = Launcher.get().modsDir(versionIdMc);
        if (!dir.exists() && !dir.mkdirs()) throw new ApiException("无法创建模组目录");
        String filename = Util.safeName(file.optString("filename", project + ".jar"));
        File dest = new File(dir, filename);

        download(file, dest, "下载模组");

        JSONObject out = new JSONObject();
        out.put("file", dest.getName());
        out.put("path", dest.getAbsolutePath());
        out.put("size", dest.length());
        String name = v.optString("name", "");
        out.put("name", name.isEmpty() ? dest.getName() : name);
        out.put("mc_versions", nonNull(v.optJSONArray("game_versions")));
        out.put("loaders", nonNull(v.optJSONArray("loaders")));
        return out;
    }

    // ------------------------------------------------------------ 小工具

    private static JSONArray nonNull(JSONArray a) {
        return a == null ? new JSONArray() : a;
    }

    private static JSONArray head(JSONArray a, int n) throws Exception {
        JSONArray out = new JSONArray();
        if (a == null) return out;
        for (int i = 0; i < Math.min(n, a.length()); i++) out.put(a.get(i));
        return out;
    }

    /** 取最后 n 个（PC 版搜索结果显示最近的游戏版本）。 */
    private static JSONArray tail(JSONArray a, int n) throws Exception {
        JSONArray out = new JSONArray();
        if (a == null) return out;
        int from = Math.max(0, a.length() - n);
        for (int i = from; i < a.length(); i++) out.put(a.get(i));
        return out;
    }

    private static String head(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    /** 搜索结果的加载器标签：优先用接口给的 loaders，没有就从 categories 里挑。 */
    private static JSONArray loadersOf(JSONObject hit) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray given = hit.optJSONArray("loaders");
        if (given != null && given.length() > 0) {
            for (int i = 0; i < given.length(); i++) {
                String s = given.optString(i, "");
                if (!s.isEmpty()) out.put(s);
            }
            return out;
        }
        JSONArray cats = hit.optJSONArray("categories");
        if (cats != null) {
            for (int i = 0; i < cats.length(); i++) {
                String c = cats.optString(i, "").toLowerCase(Locale.ROOT);
                for (String l : LOADERS) {
                    if (l.equals(c)) out.put(l);
                }
            }
        }
        return out;
    }
}
