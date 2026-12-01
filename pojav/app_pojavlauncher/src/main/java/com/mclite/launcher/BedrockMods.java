package com.mclite.launcher;

import com.mclite.mobile.Downloads;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.mclite.launcher.AddonStore.put;

/**
 * 基岩版附加包商店（数据源：MCModsHub，聚合 CurseForge / Modrinth）的搜索与下载。
 *
 * 移植自 core/bedrock_mods.py，要点原样保留：
 *   - 该站没有 API Key，靠公开页面里的 JSON-LD + 卡片 HTML 解析；
 *   - 15 分钟磁盘缓存（dataDir/cache），过期缓存当兜底，慢网络下不会一直转圈；
 *   - 内置一批真实附加包种子，完全离线时搜索页仍能用；
 *   - 搜索结果里带 Java 加载器徽章的条目要过滤掉（那是 Java 版 mod，不是基岩附加包）。
 */
public final class BedrockMods {

    public static final String BASE = "https://mcmodshub.com";

    /** 桌面 Chrome UA：该站对移动 UA/默认 UA 会返回精简页，卡片解析不出来。 */
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";

    private static final Map<String, String> HEADERS = new HashMap<String, String>();

    static {
        HEADERS.put("User-Agent", UA);
        HEADERS.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
        HEADERS.put("Accept-Language", "en-US,en;q=0.9,zh-CN;q=0.8");
    }

    /** 缓存 15 分钟。 */
    private static final long CACHE_TTL_MS = 15 * 60 * 1000L;

    /**
     * 单次抓取超时（连接与读取各最多这么久）。
     *
     * 为什么要这么短：MCModsHub 在国内经常连不上，20s×2 次重试×2 个搜索 URL 会让
     * 「搜索」按钮转一分钟以上。8s 快速失败后直接走离线种子，前端体验好得多。
     */
    private static final int TIMEOUT_MS = 8000;

    private static final int RETRIES = 2;

    /**
     * 一次接口调用的硬预算：搜索/详情最多花这么久在网络上。
     *
     * socket 超时是按「每次读」算的，站点卡握手或重定向时单次请求也能超过 8s，
     * 所以再用 fetchWithin() 的 join 超时兜一层，保证最坏 ~16 秒内一定返回
     * （搜索到点没结果就回离线种子，详情则报「数据源暂时不可用」）。
     */
    private static final long FETCH_BUDGET_MS = 16000L;

    /** 下载直链：.mcaddon/.mcpack/.zip，后面可能带查询串。 */
    private static final Pattern FILE_RE = Pattern.compile(
            "https://[^\"'<>\\s]+?\\.(?:mcaddon|mcpack|zip)(?:\\?[^\"'<>\\s]*)?",
            Pattern.CASE_INSENSITIVE);

    /** Java 加载器关键词：卡片的 .badges 里出现这些说明是 Java 版。 */
    private static final String[] JAVA_LOADERS = {
            "fabric", "forge", "neoforge", "quilt", "bukkit", "spigot",
            "paper", "purpur", "bungeecord", "velocity", "modloader",
    };

    // 搜索卡片：<a class="card" href="/mod/ID"> ... <h3>名</h3> ... </a>
    private static final Pattern CARD_RE = Pattern.compile(
            "<a class=\"card\" href=\"/mod/(\\d+)\">(.*?)</a>", Pattern.DOTALL);
    private static final Pattern CARD_VER_RE = Pattern.compile("class=\"b ver\"[^>]*>([^<]+)<");
    private static final Pattern CARD_BADGES_RE = Pattern.compile(
            "<div class=\"badges\">(.*?)</div>", Pattern.DOTALL);
    private static final Pattern CARD_NAME_RE = Pattern.compile("<h3>([^<]+)</h3>");
    private static final Pattern CARD_SUM_RE = Pattern.compile(
            "<p class=\"sum\">(.*?)</p>", Pattern.DOTALL);
    private static final Pattern CARD_DL_RE = Pattern.compile("<span class=\"dl\">([^<]+)</span>");
    private static final Pattern CARD_THUMB_RE = Pattern.compile("<img class=\"thumb\" src=\"([^\"]+)\"");

    /** JSON-LD 块（搜索结果与详情页都靠它）。 */
    private static final Pattern LD_RE = Pattern.compile(
            "<script[^>]*type=[\"']application/ld\\+json[\"'][^>]*>(.*?)</script>", Pattern.DOTALL);

    private static final Pattern BEDROCK_EDITION_RE = Pattern.compile(
            "Edition:\\s*Minecraft\\s*Bedrock", Pattern.CASE_INSENSITIVE);

    // ---------------------------------------------------------------- 离线种子
    // 真实的基岩版附加包（来自 MCModsHub 官方目录），网络不可用时用于浏览与搜索兜底。
    // 只存 id/name/关键词，图标与直链在联网后从详情页获取。
    private static final String[][] SEEDS = {
            {"64278", "Expansive Biomes", "biome world terrain 群系 地形"},
            {"64151", "Durability Armor Viewer", "armor durability tool 护甲 耐久"},
            {"64256", "More Ores [Achievement Friendly]", "ore mining 矿石 挖矿"},
            {"64147", "Project Walker - Zombie Apocalypse", "zombie mob apocalypse 僵尸 怪物"},
            {"64156", "Fast Craft & Fast Loot", "craft loot utility 合成 战利品"},
            {"72109", "Lucky Skyblock V5", "skyblock map 空岛 地图"},
            {"72093", "OP Tool Smith + Mod", "tool op 工具 武器"},
            {"72051", "Lucky Flat World V3", "flat world map 平坦世界 地图"},
            {"72198", "Part II - OP Tool Smith + Mod", "tool op 工具 武器"},
            {"72017", "One Block + [v1.0]", "oneblock map 单方块 空岛"},
            {"72022", "Lucky One Block", "oneblock map 单方块 空岛"},
            {"72021", "Tryzz's Skyblock Adventure", "skyblock adventure map 空岛 冒险"},
            {"64173", "GUNS 3D Mod and Addon Pack (Simple Arsenal)", "gun weapon pvp 枪 武器"},
            {"64167", "Mr. Nido's Guns Add-on", "gun weapon pvp 枪 武器"},
            {"65031", "Simple Guns by Four", "gun weapon pvp 枪 武器"},
            {"64206", "Arsenal | 3D Guns", "gun weapon pvp 枪 武器"},
            {"64154", "Twixxel's Stalkers - Bedrock Edition", "horror mob 恐怖 怪物"},
            {"64149", "Evil Hunter - Bedrock Edition", "horror mob 恐怖 怪物"},
            {"64246", "The Broken Script (Bedrock)", "horror mob 恐怖 怪物"},
            {"64170", "True Survival - Zombie Apocalypse", "survival zombie 生存 僵尸"},
    };

    private BedrockMods() { }

    // ---------------------------------------------------------------- 离线种子

    /** 关键词匹配种子；没匹配到就给热门前 12 个（和 Python 一致）。 */
    public static JSONArray seedHits(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<String[]> items = new ArrayList<String[]>();
        if (!q.isEmpty()) {
            for (String[] m : SEEDS) {
                if (m[1].toLowerCase(Locale.ROOT).contains(q)
                        || m[2].toLowerCase(Locale.ROOT).contains(q)) {
                    items.add(m);
                }
            }
            if (items.isEmpty()) {
                for (int i = 0; i < SEEDS.length && i < 12; i++) items.add(SEEDS[i]);
            }
        } else {
            for (String[] m : SEEDS) items.add(m);
        }

        JSONArray out = new JSONArray();
        for (String[] m : items) {
            JSONObject o = new JSONObject();
            put(o, "id", m[0]);
            put(o, "name", m[1]);
            put(o, "url", BASE + "/mod/" + m[0]);
            put(o, "icon", "https://files.mcmodshub.com/thumb/curseforge/" + m[0] + ".webp");
            put(o, "mc_version", "");
            put(o, "downloads", "");
            put(o, "seed", true);
            out.put(o);
        }
        return out;
    }

    // ---------------------------------------------------------------- 网络层

    /** 缓存放 dataDir/cache/bedrock-mods，按 URL 的 SHA1 命名，重启应用也能命中。 */
    private static File cacheDir() {
        File d = new File(new File(Launcher.get().dataDir(), "cache"), "bedrock-mods");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private static File cacheFile(String url) {
        String hash;
        try {
            hash = Net.sha1(url.getBytes("UTF-8"));
        } catch (Exception e) {
            hash = Integer.toHexString(url.hashCode());
        }
        return new File(cacheDir(), hash + ".html");
    }

    private static String cacheRead(File f) {
        if (!f.isFile()) return null;
        String t = Util.readText(f);
        return t == null || t.isEmpty() ? null : t;
    }

    private static boolean cacheFresh(File f) {
        return f.isFile() && System.currentTimeMillis() - f.lastModified() < CACHE_TTL_MS;
    }

    /**
     * 抓页面：先看缓存，再短超时重试 2 次，全失败则用过期缓存兜底。
     * 只在「连过期缓存都没有」时才报错，这样弱网下页面不会一片空白。
     */
    public static String fetch(String url) throws ApiException {
        File cf = cacheFile(url);
        if (cacheFresh(cf)) {
            String t = cacheRead(cf);
            if (t != null && t.length() > 200) return t;
        }
        String stale = cacheRead(cf);
        Exception last = null;
        for (int i = 0; i < RETRIES; i++) {
            try {
                byte[] raw = Net.getBytes(url, HEADERS, TIMEOUT_MS);
                String text = new String(raw, "UTF-8");
                // 太短的响应多半是错误页，不写缓存
                if (text.length() > 200) {
                    try {
                        Util.writeText(cf, text);
                    } catch (Exception ignored) {
                        // 缓存写失败不影响本次结果（比如存储满了）
                    }
                }
                return text;
            } catch (Exception e) {
                last = e;
                if (i < RETRIES - 1) {
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        if (stale != null) return stale;
        throw new ApiException("数据源暂时不可用：" + AddonStore.msg(last));
    }

    /**
     * 在后台线程里 fetch，最多等 budgetMs，超时返回 null。
     *
     * 为什么不只靠 socket 超时：HttpURLConnection 的超时是「每次读」的，
     * 站点卡在握手/重定向时单次请求也能拖到十几秒，2 次重试就奔着一分钟去了。
     * 这里用硬墙（join 超时）保证接口一定在预算内返回，慢请求留给后台线程
     * 自己跑完 —— 它会把页面写进缓存，下一次搜索反而秒开。
     */
    private static String fetchWithin(final String url, long budgetMs) {
        final String[] ref = new String[1];
        Thread worker = new Thread(new Runnable() {
            public void run() {
                try {
                    ref[0] = fetch(url);
                } catch (Throwable ignored) {
                    // 失败/超时由调用方走兜底
                }
            }
        }, "mclite-bedrock-fetch");
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(Math.max(1000L, budgetMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ref[0];
    }

    // ---------------------------------------------------------------- 解析

    /** 页面里的所有 JSON-LD 块（可能是对象也可能是数组）。 */
    static List<JSONObject> ldBlocks(String html) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        Matcher m = LD_RE.matcher(html);
        while (m.find()) {
            String text = m.group(1) == null ? "" : m.group(1).trim();
            if (text.isEmpty()) continue;
            try {
                Object v = new JSONTokener(text).nextValue();
                if (v instanceof JSONArray) {
                    JSONArray a = (JSONArray) v;
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o != null) out.add(o);
                    }
                } else if (v instanceof JSONObject) {
                    out.add((JSONObject) v);
                }
            } catch (Exception ignored) {
                // 单个块格式不对就跳过
            }
        }
        return out;
    }

    /** 从搜索/目录页解析模组卡片，并过滤掉 Java 版（带加载器徽章的）。 */
    static JSONArray parseCards(String html) {
        JSONArray hits = new JSONArray();
        Set<String> seen = new HashSet<String>();
        Matcher m = CARD_RE.matcher(html);
        while (m.find()) {
            String mid = m.group(1);
            String body = m.group(2) == null ? "" : m.group(2);
            if (mid == null || seen.contains(mid)) continue;
            // 判断加载器徽章：badges 区域里除版本号外若含 Java 加载器词，跳过
            Matcher bm = CARD_BADGES_RE.matcher(body);
            String badge = bm.find() && bm.group(1) != null
                    ? bm.group(1).toLowerCase(Locale.ROOT) : "";
            boolean isJava = false;
            for (String loader : JAVA_LOADERS) {
                if (badge.contains(loader)) {
                    isJava = true;
                    break;
                }
            }
            if (isJava) continue;

            Matcher nameM = CARD_NAME_RE.matcher(body);
            Matcher verM = CARD_VER_RE.matcher(body);
            Matcher sumM = CARD_SUM_RE.matcher(body);
            Matcher dlM = CARD_DL_RE.matcher(body);
            Matcher thumbM = CARD_THUMB_RE.matcher(body);

            seen.add(mid);
            JSONObject o = new JSONObject();
            put(o, "id", mid);
            put(o, "name", nameM.find() ? nameM.group(1).trim() : mid);
            put(o, "url", BASE + "/mod/" + mid);
            put(o, "icon", thumbM.find() && thumbM.group(1) != null && !thumbM.group(1).isEmpty()
                    ? thumbM.group(1)
                    : "https://files.mcmodshub.com/thumb/curseforge/" + mid + ".webp");
            put(o, "mc_version", verM.find() ? verM.group(1).trim() : "");
            put(o, "description", sumM.find() ? collapse(sumM.group(1)) : "");
            put(o, "downloads", dlM.find() ? dlM.group(1).trim() : "");
            put(o, "seed", false);
            hits.put(o);
        }
        return hits;
    }

    private static String collapse(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }

    // ---------------------------------------------------------------- 对外接口

    /**
     * 搜索基岩版模组。返回 {total,hits,offline,query}。
     * 网络失败时静默回退到离线种子 —— 这个方法不抛异常，和 PC 版一致。
     */
    public static JSONObject search(String query, int page, int limit) {
        String q = query == null ? "" : query.trim();
        if (page < 1) page = 1;
        if (limit < 1) limit = 24;
        if (limit > 60) limit = 60;

        JSONArray hits = new JSONArray();
        try {
            List<String> urls = new ArrayList<String>();
            if (q.isEmpty()) {
                urls.add(BASE + "/bedrock");
            } else {
                urls.add(BASE + "/search?q=" + Util.urlEncode(q));
                urls.add(BASE + "/bedrock?q=" + Util.urlEncode(q));
            }
            // 整体预算：站点被墙时单次请求也可能拖很久，这里用硬超时兜住，
            // 时间一到就用已有结果/种子返回，前端不会一直转圈。
            long t0 = System.currentTimeMillis();
            for (String url : urls) {
                long left = FETCH_BUDGET_MS - (System.currentTimeMillis() - t0);
                if (left < 1500) break; // 剩余时间不够发一次像样的请求
                String html = fetchWithin(url, left);
                if (html == null) continue;
                hits = parseCards(html);
                if (hits.length() > 0) break;
            }
            if (hits.length() > 0) {
                JSONObject out = new JSONObject();
                put(out, "total", hits.length());
                put(out, "hits", slice(hits, (page - 1) * limit, limit));
                put(out, "offline", false);
                put(out, "query", q.isEmpty() ? "热门基岩附加包" : q);
                return out;
            }
        } catch (Exception ignored) {
            // 解析异常也走离线兜底
        }

        JSONArray seeds = seedHits(q);
        JSONObject out = new JSONObject();
        put(out, "total", seeds.length());
        put(out, "hits", slice(seeds, 0, limit));
        put(out, "offline", true);
        put(out, "query", q.isEmpty() ? "热门基岩附加包" : q);
        return out;
    }

    private static JSONArray slice(JSONArray src, int start, int count) {
        JSONArray out = new JSONArray();
        if (start < 0) start = 0;
        for (int i = start; i < src.length() && out.length() < count; i++) {
            out.put(src.opt(i));
        }
        return out;
    }

    /** 详情与下载直链：字段与 bedrock_mods.detail 完全一致。 */
    public static JSONObject detail(String modId) throws ApiException {
        String id = modId == null ? "" : modId.trim();
        if (!isDigits(id)) throw new ApiException("无效的模组 ID");
        String url = BASE + "/mod/" + id;
        // 详情页同样用硬预算，避免「加入下载队列」在弱网下卡半分钟
        String html = fetchWithin(url, FETCH_BUDGET_MS);
        if (html == null) throw new ApiException("数据源暂时不可用，请稍后再试");

        String name = "";
        String description = "";
        Object icon = JSONObject.NULL;
        String size = "";
        String mcVersion = "";
        String updated = "";
        for (JSONObject b : ldBlocks(html)) {
            if (!"SoftwareApplication".equals(b.optString("@type", ""))) continue;
            name = b.optString("name", name);
            description = truncate(b.optString("description", description), 600);
            Object img = b.opt("image");
            if (img instanceof JSONArray) {
                JSONArray a = (JSONArray) img;
                if (a.length() > 0) icon = String.valueOf(a.opt(0));
            } else if (img instanceof String) {
                icon = img;
            }
            size = str(b, "fileSize");
            mcVersion = str(b, "softwareRequirements");
            updated = str(b, "dateModified");
        }

        // 版本/版本类型兜底：正文里的 "Edition: Minecraft Bedrock"
        String edition = BEDROCK_EDITION_RE.matcher(html).find() ? "Bedrock" : "";

        // 直链：优先 .mcaddon/.mcpack，zip 最后；排除缩略图 CDN
        List<String> urls = new ArrayList<String>();
        Matcher fm = FILE_RE.matcher(html);
        while (fm.find()) {
            String u = fm.group().replace("&amp;", "&");
            if (u.contains("files.mcmodshub.com")) continue;
            urls.add(u);
        }
        String best = null;
        for (String u : urls) {
            String low = u.toLowerCase(Locale.ROOT);
            if (low.endsWith(".mcaddon") || low.endsWith(".mcpack")) {
                best = u;
                break;
            }
        }
        if (best == null && !urls.isEmpty()) best = urls.get(0);

        String fileName = "";
        if (best != null) {
            String s = best;
            int qm = s.indexOf('?');
            if (qm >= 0) s = s.substring(0, qm);
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            int slash = s.lastIndexOf('/');
            fileName = Util.urlDecodePath(slash >= 0 ? s.substring(slash + 1) : s);
        }

        JSONObject info = new JSONObject();
        put(info, "id", id);
        put(info, "url", url);
        put(info, "name", name);
        put(info, "description", description);
        put(info, "icon", icon);
        put(info, "file", best == null ? JSONObject.NULL : best);
        put(info, "filename", fileName);
        put(info, "size", size);
        put(info, "mc_version", mcVersion);
        put(info, "updated", updated);
        put(info, "edition", edition);
        if (best == null) {
            throw new ApiException("该模组详情页没有找到直链（可能仅支持应用内下载），请改用「应用内商店」方式");
        }
        return info;
    }

    /**
     * 下载模组到附加包目录（后台任务里调，带进度）。
     * 返回 {id,name,file,path,mc_version,size}，字段与 bedrock_mods.download 一致。
     */
    public static JSONObject download(String modId, File destDir, Tasks.Emitter emit)
            throws ApiException {
        if (emit != null) emit.log("解析模组 " + modId + " 的下载信息…");
        JSONObject d = detail(modId);
        String name = d.optString("name", "");
        String size = d.optString("size", "");
        if (emit != null) {
            emit.log("下载 " + (name.isEmpty() ? modId : name)
                    + "（" + (size.isEmpty() ? "未知大小" : size) + "）…");
        }

        String fileUrl = d.optString("file", "");
        if (fileUrl.isEmpty()) throw new ApiException("没有可用的下载直链");

        String raw = d.optString("filename", "");
        String fileName = AddonStore.safeFilename(raw);
        if (fileName.isEmpty()) fileName = modId + ".mcpack";
        if (!AddonStore.isAddon(fileName)) fileName = fileName + ".mcpack";

        File dir = destDir == null ? AddonStore.dir() : destDir;
        if (!dir.isDirectory()) dir.mkdirs();
        File dest = AddonStore.uniqueFile(dir, fileName);
        fetchTo(fileUrl, dest, emit);

        JSONObject out = new JSONObject();
        put(out, "id", d.optString("id", modId));
        JSONObject info = AddonStore.parse(dest);
        put(out, "name", name.isEmpty() ? info.optString("name", "") : name);
        put(out, "file", info);
        put(out, "path", dest.getAbsolutePath());
        put(out, "mc_version", d.optString("mc_version", ""));
        put(out, "size", size);
        return out;
    }

    private static void fetchTo(String url, final File dest, final Tasks.Emitter emit)
            throws ApiException {
        Downloads.Sink sink = new Downloads.Sink() {
            public void progress(String stage, long done, long total, long speed) {
                if (emit != null) emit.progress("下载附加包", done, total, "B", null);
            }
        };
        Downloads.Cancel cancel = new Downloads.Cancel() {
            public boolean cancelled() {
                return emit != null && emit.cancelled();
            }
        };
        try {
            Downloads.single(url, dest, 0, "附加包", sink, cancel);
        } catch (Exception e) {
            File part = new File(dest.getPath() + ".part");
            if (part.isFile()) part.delete();
            throw new ApiException("下载失败：" + AddonStore.msg(e));
        }
        if (!dest.isFile() || dest.length() == 0) {
            if (dest.isFile()) dest.delete();
            throw new ApiException("下载失败：服务器没有返回内容");
        }
        if (emit != null) emit.progress("下载附加包", 1, 1, "file", 100.0);
    }

    /** 取 JSON-LD 里的标量字段，缺值/null 都当空串（Python 里是 str(d.get(k, ""))）。 */
    private static String str(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        return String.valueOf(v);
    }

    private static boolean isDigits(String s) {        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
