package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Map;

import static com.mclite.launcher.AddonStore.put;

/**
 * 基岩版模块的 HTTP 接口：/api/bedrock/* 与 /api/bedrock-mods/*。
 *
 * 与 PC 版（launcher.py 的 api_bedrock_*）的差异只有「游戏本体」这一块：
 * PC 靠 winget 调 Microsoft Store 下载 MSIX，安卓上根本没有这种通道，
 * 基岩版是上架的付费应用，启动器不能代下、也不能静默安装，只能
 *   - 检测是否已安装（PackageManager）
 *   - 打开应用商店让用户自己买/装（Platform.openStore）
 * 其余附加包功能（下载/列表/导入/删除/商店搜索）是完整可用的。
 */
public final class BedrockApi implements Api.Module {

    /** 安卓包名（PC 版是 Store 产品 ID 9NBLGGH2JHXJ，安卓上没有意义）。 */
    public static final String PKG = "com.mojang.minecraftpe";
    public static final String STORE_URL = "market://details?id=" + PKG;
    public static final String STORE_WEB = "https://play.google.com/store/apps/details?id=" + PKG;

    /** 手机版不能代下付费应用时的统一提示。 */
    private static final String NO_DIRECT_INSTALL =
            "手机版不能由启动器代下付费应用，请从应用商店安装 Minecraft";

    /** 附加包来源入口（字段与 core/bedrock.py 的 SOURCES 一致）。 */
    private static final String[][] SOURCES = {
            {"CurseForge · Bedrock", "https://www.curseforge.com/minecraft-bedrock/addons",
                    "最大的附加包库，部分文件需登录下载"},
            {"MCPEDL", "https://mcpedl.com/", "老牌基岩版资源站，直接提供 .mcaddon 下载"},
            {"Minecraft 官方市场", "https://www.minecraft.net/en-us/marketplace",
                    "官方付费内容（需正版账号）"},
    };

    /** 模组页的站点入口（字段与 launcher.py 的 BEDROCK_BROWSER_SITES 一致）。 */
    private static final String[][] SITES = {
            {"CurseForge · Bedrock Addons", "https://www.curseforge.com/minecraft-bedrock/addons",
                    "全球最大基岩版附加包库"},
            {"MCPEDL", "https://mcpedl.com/addons/", "老牌基岩版模组站"},
            {"mc-addons.com", "https://mc-addons.com/mods/", "基岩版附加包下载站"},
    };

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        return o;
    }

    // ============================================================
    //  GET
    // ============================================================

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/bedrock/status".equals(path)) return status();
        if ("/api/bedrock/game/status".equals(path)) return gameStatus();
        if ("/api/bedrock/addons".equals(path)) return addons();
        if ("/api/bedrock/sites".equals(path)) return sites();
        if ("/api/bedrock/addon/icon".equals(path)) return addonIcon(q);
        if ("/api/bedrock-mods/search".equals(path)) return modsSearch(q);
        if ("/api/bedrock-mods/detail".equals(path)) return modsDetail(q);
        return null;
    }

    // ============================================================
    //  POST
    // ============================================================

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if ("/api/bedrock/download".equals(path)) return download(body);
        if ("/api/bedrock/import".equals(path)) return importAddon(body);
        if ("/api/bedrock/delete".equals(path)) return delete(body);
        if ("/api/bedrock/import-downloads".equals(path)) return importDownloads(body);
        if ("/api/bedrock/opendir".equals(path)) return openDir();
        if ("/api/bedrock/open-downloads".equals(path)) return openDownloads();
        if ("/api/bedrock/openstore".equals(path)) return openStore(body);
        if ("/api/bedrock/game/open-store".equals(path)) return gameOpenStore(body);
        if ("/api/bedrock/game/install".equals(path)) throw new ApiException(NO_DIRECT_INSTALL);
        if ("/api/bedrock/game/download-installer".equals(path)) {
            throw new ApiException("手机版没有可用的桌面安装器，请直接在应用商店搜索 Minecraft 安装");
        }
        if ("/api/bedrock/game/launch-installer".equals(path)) return launchInstalled();
        if ("/api/bedrock-mods/download".equals(path)) return modsDownload(body);
        return null;
    }

    // ============================================================
    //  状态
    // ============================================================

    /** 设备上是否装了基岩版（字段在 PC 版基础上适配安卓：包名/商店链接）。 */
    private JSONObject status() {
        Platform p = Launcher.get().platform;
        boolean installed = safeInstalled(p);
        String version = installed ? appVersion(p) : "";
        JSONObject o = ok();
        put(o, "installed", installed);
        put(o, "version", version);
        // PC 版给的是 MSIX 包目录；安卓上应用私有目录不可读，给包名即可
        put(o, "paths", installed ? new JSONArray().put(PKG) : new JSONArray());
        put(o, "store_id", PKG);
        put(o, "store_url", STORE_URL);
        put(o, "store_web", STORE_WEB);
        put(o, "addon_dir", AddonStore.dir().getAbsolutePath());
        put(o, "sources", sources());
        return o;
    }

    /**
     * 游戏本体下载环境状态。
     * can_install/can_download 恒为 false：安卓没有 winget 那种官方命令行通道，
     * 前端据此禁用「下载并安装」按钮，改为引导用户去商店。
     */
    private JSONObject gameStatus() {
        Platform p = Launcher.get().platform;
        boolean installed = safeInstalled(p);
        String version = installed ? appVersion(p) : "";
        JSONObject o = ok();
        put(o, "installed", installed);
        put(o, "version", version);
        put(o, "can_install", false);
        put(o, "can_download", false);
        put(o, "reason", NO_DIRECT_INSTALL);
        // PC 前端还会读 winget 字段，这里固定 false 让它走「打开商店」分支
        put(o, "winget", false);
        put(o, "winget_path", "");
        put(o, "winget_version", JSONObject.NULL);
        put(o, "store_id", PKG);
        put(o, "store_url", STORE_URL);
        put(o, "store_web", STORE_WEB);
        put(o, "installer_url", "");
        return o;
    }

    private static boolean safeInstalled(Platform p) {
        try {
            return p.isAppInstalled(PKG);
        } catch (Exception e) {
            return false;
        }
    }

    private static String appVersion(Platform p) {
        try {
            String v = p.appVersion(PKG);
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    private static JSONArray sources() {
        JSONArray arr = new JSONArray();
        for (String[] s : SOURCES) {
            JSONObject o = new JSONObject();
            put(o, "name", s[0]);
            put(o, "url", s[1]);
            put(o, "note", s[2]);
            arr.put(o);
        }
        return arr;
    }

    private JSONObject sites() {
        JSONArray arr = new JSONArray();
        for (String[] s : SITES) {
            JSONObject o = new JSONObject();
            put(o, "name", s[0]);
            put(o, "url", s[1]);
            put(o, "note", s[2]);
            arr.put(o);
        }
        JSONObject o = ok();
        put(o, "sites", arr);
        return o;
    }

    // ============================================================
    //  附加包
    // ============================================================

    private JSONObject addons() {
        JSONObject o = ok();
        put(o, "addons", AddonStore.list());
        put(o, "dir", AddonStore.dir().getAbsolutePath());
        return o;
    }

    /** 下载 .mcaddon/.mcpack/.zip 到附加包目录（同步，前端等结果）。 */
    private JSONObject download(JSONObject body) throws Exception {
        String url = body == null ? "" : body.optString("url", "");
        String name = body == null ? "" : body.optString("name", "");
        if (url == null || url.trim().isEmpty()) throw new ApiException("请提供下载链接");
        JSONObject r = AddonStore.download(url, name);
        JSONObject o = ok();
        put(o, "file", r.opt("file"));
        put(o, "path", r.optString("path", ""));
        return o;
    }

    /** 让系统用 Minecraft 打开（content://），触发游戏内导入。 */
    private JSONObject importAddon(JSONObject body) throws Exception {
        String file = body == null ? "" : body.optString("file", "");
        AddonStore.importAddon(file);
        JSONObject o = ok();
        put(o, "file", file);
        put(o, "message", "已交给 Minecraft 导入，请在游戏内确认");
        return o;
    }

    private JSONObject delete(JSONObject body) throws Exception {
        String file = body == null ? "" : body.optString("file", "");
        AddonStore.delete(file);
        JSONObject o = ok();
        put(o, "file", file);
        return o;
    }

    private JSONObject importDownloads(JSONObject body) throws Exception {
        String source = body == null ? "" : body.optString("source", "");
        JSONObject o = ok();
        put(o, "imported", AddonStore.importFromDownloads(source));
        return o;
    }

    private JSONObject openDir() {
        File dir = AddonStore.dir();
        try {
            Launcher.get().platform.openFolder(dir);
        } catch (Exception ignored) {
            // 手机上没有文件管理器能可靠打开应用私有目录，前端只 toast 路径
        }
        JSONObject o = ok();
        put(o, "dir", dir.getAbsolutePath());
        return o;
    }

    private JSONObject openDownloads() {
        File dir = AddonStore.downloadsDir();
        try {
            Launcher.get().platform.openFolder(dir);
        } catch (Exception ignored) {
            // 同上
        }
        JSONObject o = ok();
        put(o, "dir", dir.getAbsolutePath());
        return o;
    }

    /** /api/bedrock/openstore：只是打开商店，不是安装。 */
    private JSONObject openStore(JSONObject body) throws Exception {
        boolean web = body != null && body.optBoolean("web", false);
        openStorePage(web);
        JSONObject o = ok();
        put(o, "url", web ? STORE_WEB : STORE_URL);
        return o;
    }

    private void openStorePage(boolean web) throws ApiException {
        Platform p = Launcher.get().platform;
        try {
            if (web) {
                p.openUrl(STORE_WEB);
            } else {
                p.openStore(PKG);
            }
        } catch (Exception e) {
            throw new ApiException("无法打开应用商店：" + AddonStore.msg(e));
        }
    }

    // ============================================================
    //  游戏本体（安卓语义）
    // ============================================================

    private JSONObject gameOpenStore(JSONObject body) throws Exception {
        boolean web = body != null && body.optBoolean("web", false);
        openStorePage(web);
        JSONObject o = ok();
        put(o, "url", web ? STORE_WEB : STORE_URL);
        put(o, "store_id", PKG);
        return o;
    }

    /**
     * PC 的 launch-installer 是运行已下载的 exe；安卓上等价动作就是启动游戏本身，
     * 没装则明确告知先去商店。
     */
    private JSONObject launchInstalled() throws Exception {
        Platform p = Launcher.get().platform;
        if (!safeInstalled(p)) throw new ApiException("还没有安装基岩版，请先在应用商店安装");
        boolean launched;
        try {
            launched = p.launchApp(PKG);
        } catch (Exception e) {
            throw new ApiException("无法启动 Minecraft 基岩版：" + AddonStore.msg(e));
        }
        if (!launched) throw new ApiException("无法启动 Minecraft 基岩版，请手动点开游戏");
        JSONObject o = ok();
        put(o, "launched", true);
        return o;
    }

    // ============================================================
    //  商店（MCModsHub）
    // ============================================================

    private JSONObject modsSearch(Map<String, String> q) throws Exception {
        String query = Api.q(q, "q", "");
        int page = Math.max(1, Api.qi(q, "page", 1));
        int limit = Math.max(1, Math.min(60, Api.qi(q, "limit", 24)));
        JSONObject r = BedrockMods.search(query, page, limit);
        JSONObject o = ok();
        put(o, "total", r.optInt("total", 0));
        JSONArray hits = r.optJSONArray("hits");
        put(o, "hits", hits == null ? new JSONArray() : hits);
        put(o, "offline", r.optBoolean("offline", false));
        put(o, "query", r.optString("query", ""));
        return o;
    }

    private JSONObject modsDetail(Map<String, String> q) throws Exception {
        String id = Api.q(q, "id", "");
        if (id.isEmpty()) throw new ApiException("缺少模组 ID");
        JSONObject o = ok();
        put(o, "mod", BedrockMods.detail(id));
        return o;
    }

    /** 提交后台任务（kind=bedrock，标题「附加包 · 名称」），前端轮询 /api/tasks 看进度。 */
    private JSONObject modsDownload(JSONObject body) throws Exception {
        final String id = body == null ? "" : body.optString("id", "");
        String name = body == null ? "" : body.optString("name", "");
        if (id == null || id.trim().isEmpty()) throw new ApiException("缺少模组 ID");
        final String title = name == null || name.trim().isEmpty() ? id.trim() : name.trim();

        String tid = Launcher.get().tasks.submit("bedrock", "附加包 · " + title,
                new Tasks.Fn() {
                    public JSONObject run(Tasks.Emitter emit) throws Exception {
                        JSONObject res = BedrockMods.download(id.trim(), AddonStore.dir(), emit);
                        emit.log("已保存到 " + res.optString("path", ""));
                        return res;
                    }
                });

        JSONObject o = ok();
        put(o, "task_id", tid);
        put(o, "title", "附加包 · " + title);
        return o;
    }

    // ============================================================
    //  图标
    // ============================================================

    private Object addonIcon(Map<String, String> q) throws Exception {
        String path = Api.q(q, "path", "");
        String entry = Api.q(q, "entry", "");
        byte[] data = AddonStore.iconBytes(path, entry);
        if (data == null) throw new ApiException("没有找到包图标");
        return new Api.Bytes(data, AddonStore.iconMime(entry));
    }
}
