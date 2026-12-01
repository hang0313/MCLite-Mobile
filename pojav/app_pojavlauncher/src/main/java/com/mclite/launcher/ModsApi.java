package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.Map;

import com.mclite.mobile.MojangDownloader;

/**
 * C 表里的模组接口：/api/mods*、/api/mc-versions。
 *
 * 移植自 PC 版 launcher.py 的 api_mods_*；字段名和 core/mods.py 一致，
 * 前端 web/app.js 的模组页原样能用（本地列表 + Modrinth 下载两个页签）。
 */
public final class ModsApi implements Api.Module {

    private static final long MC_CACHE_TTL = 6 * 3600 * 1000L;
    private static volatile JSONArray mcCache;
    private static volatile long mcCacheAt = 0L;

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/mods".equals(path)) return list(q);
        if ("/api/mods/icon".equals(path)) return icon(q);
        if ("/api/mods/search".equals(path)) return search(q);
        if ("/api/mods/versions".equals(path)) return versions(q);
        if ("/api/mods/open".equals(path)) return open(q);
        if ("/api/mc-versions".equals(path)) return mcVersions();
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if ("/api/mods/toggle".equals(path)) return toggle(body);
        if ("/api/mods/delete".equals(path)) return delete(body);
        if ("/api/mods/install".equals(path)) return install(body);
        return null;
    }

    // ------------------------------------------------------------ 本地

    private Object list(Map<String, String> q) throws Exception {
        String version = Api.q(q, "version", "");
        List<JSONObject> mods = ModScanner.scan(version);
        JSONArray arr = new JSONArray();
        for (JSONObject m : mods) arr.put(m);
        JSONObject o = ok();
        o.put("mods", arr);
        o.put("dir", Launcher.get().modsDir(version).getAbsolutePath());
        return o;
    }

    private Object icon(Map<String, String> q) throws Exception {
        String path = Api.q(q, "path", "");
        String entry = Api.q(q, "entry", "");
        if (path.isEmpty() || entry.isEmpty()) throw new ApiException("缺少图标参数");
        byte[] data = ModScanner.iconBytes(new File(path), entry);
        if (data == null) throw new ApiException("这个 jar 里没有该图标");
        return new Api.Bytes(data, "image/png");
    }

    private Object open(Map<String, String> q) throws Exception {
        String version = Api.q(q, "version", "");
        File dir = Launcher.get().modsDir(version);
        dir.mkdirs();
        // 手机上系统文件管理器不一定能打开 App 私有目录，打不开也要把路径给前端显示
        try {
            Launcher.get().platform.openFolder(dir);
        } catch (Exception ignored) { }
        JSONObject o = ok();
        o.put("dir", dir.getAbsolutePath());
        return o;
    }

    private Object toggle(JSONObject body) throws Exception {
        String version = b(body, "version", "");
        String file = b(body, "file", "");
        JSONObject r = ModScanner.toggle(version, file);
        JSONObject o = ok();
        o.put("file", r.optString("file", ""));
        o.put("enabled", r.optBoolean("enabled", false));
        return o;
    }

    private Object delete(JSONObject body) throws Exception {
        ModScanner.delete(b(body, "version", ""), b(body, "file", ""));
        return ok();
    }

    // ------------------------------------------------------------ Modrinth

    private Object search(Map<String, String> q) throws Exception {
        String query = Api.q(q, "q", "");
        String loader = Api.q(q, "loader", "fabric");
        String mc = Api.q(q, "mc", "");
        int limit = Modrinth.clampLimit(Api.qi(q, "limit", 20));
        int offset = Math.max(0, Api.qi(q, "offset", 0));
        String sort = Api.q(q, "sort", "relevance");

        JSONObject r = Modrinth.searchMods(query, loader, mc, limit, offset, sort);
        JSONObject o = ok();
        o.put("hits", r.optJSONArray("hits"));
        o.put("total_hits", r.optInt("total_hits", 0));
        o.put("total", r.optInt("total", 0));
        o.put("offset", r.optInt("offset", offset));
        o.put("limit", r.optInt("limit", limit));
        return o;
    }

    private Object versions(Map<String, String> q) throws Exception {
        String project = Api.q(q, "project", "");
        if (project.isEmpty()) throw new ApiException("缺少 project");
        String loader = Api.q(q, "loader", "fabric");
        String mc = Api.q(q, "mc", "");
        JSONObject o = ok();
        o.put("versions", Modrinth.projectVersions(project, loader, mc));
        return o;
    }

    private Object install(JSONObject body) throws Exception {
        String version = b(body, "version", "");
        String project = b(body, "project", "");
        String loader = b(body, "loader", "fabric");
        if (project.isEmpty()) throw new ApiException("缺少 project");

        JSONObject r = Modrinth.installMod(version, project, loader);
        JSONObject o = ok();
        o.put("file", r.optString("file", ""));
        o.put("path", r.optString("path", ""));
        o.put("size", r.optLong("size", 0));
        o.put("name", r.optString("name", ""));
        o.put("mc_versions", r.optJSONArray("mc_versions"));
        o.put("loaders", r.optJSONArray("loaders"));
        return o;
    }

    // ------------------------------------------------------------ MC 版本列表

    /**
     * 供模组下载页的「全部版本」下拉用：不局限已安装版本。
     * PC 版失败时返回空列表，这里也一样（页面要能出来，不能因为断网整页报错）。
     */
    private Object mcVersions() throws Exception {
        JSONObject o = ok();
        o.put("versions", allMcVersions());
        return o;
    }

    /** Mojang 清单里的全部版本 id（正式版 + 快照 + 远古版），带 6 小时内存缓存。 */
    static JSONArray allMcVersions() {
        JSONArray cached = mcCache;
        long now = System.currentTimeMillis();
        if (cached != null && now - mcCacheAt < MC_CACHE_TTL) return cached;
        try {
            JSONObject man = MojangDownloader.manifest(Launcher.get().gameDir());
            JSONArray vs = man.optJSONArray("versions");
            JSONArray out = new JSONArray();
            if (vs != null) {
                for (int i = 0; i < vs.length(); i++) {
                    JSONObject v = vs.optJSONObject(i);
                    if (v == null) continue;
                    String id = v.optString("id", "");
                    if (!id.isEmpty()) out.put(id);
                }
            }
            mcCache = out;
            mcCacheAt = now;
            return out;
        } catch (Exception e) {
            // 拉不到就用上一次的结果（可能为空），不要抛给前端
            return cached == null ? new JSONArray() : cached;
        }
    }

    // ------------------------------------------------------------ 工具

    private static JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static String b(JSONObject body, String key, String def) {
        if (body == null) return def;
        String v = body.optString(key, def);
        return v == null ? def : v.trim();
    }
}
