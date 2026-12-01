package com.mclite.launcher;

import com.mclite.mobile.Downloads;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Mojang 版本清单、游戏安装与启动参数组装（core/mojang.py 的完整移植）。
 *
 * 和 PC 版刻意保持的差异（都是安卓本身的限制，不是偷懒）：
 *   1) natives 包不下：Mojang 只给 x86/x86_64 的原生库，arm64 手机用不了，
 *      原生层由运行环境（FCL/Pojav）自带的 LWJGL 移植层提供。
 *   2) 启动命令只组装不执行：安卓没法直接 fork 一个 JVM 画游戏，命令数组
 *      写进日志给用户看，真正启动交给 Platform.launchRuntime。
 *   3) 元数据超时/镜像走 Downloads（BMCLAPI 改写 + 并发 + 续传 + SHA1）。
 */
public final class Mojang {

    public static final String MANIFEST_URL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    public static final String RESOURCES = "https://resources.download.minecraft.net";

    /** 清单缓存在 dataDir，和 PC 版同名，便于排查。 */
    private static final String MANIFEST_CACHE = "version_manifest.json";

    private static final Object MANIFEST_LOCK = new Object();
    private static JSONObject manifestCache;

    private static volatile String archCache;

    private Mojang() { }

    // ============================================================
    //  小工具（JSON 在 Android 上 put 会抛受检异常，集中处理）
    // ============================================================

    /** 填字段；值 null 写成 JSON null，省掉满屏 try。 */
    static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value == null ? JSONObject.NULL : value);
        } catch (Exception ignored) { }
    }

    static void add(JSONArray a, Object value) {
        try {
            a.put(value == null ? JSONObject.NULL : value);
        } catch (Exception ignored) { }
    }

    /** 异常文案：不要「java.io.IOException: xxx」这种前缀，用户看不懂。 */
    static String errMsg(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        if (m == null || m.trim().isEmpty()) {
            m = e.getClass().getSimpleName();
        }
        return m;
    }

    /** 路径的最后一段（Python 的 Path(x).name）。 */
    static String fileNameOf(String path) {
        if (path == null) return "";
        String p = path.replace('\\', '/');
        int i = p.lastIndexOf('/');
        return i >= 0 ? p.substring(i + 1) : p;
    }

    /** 把 Config 里的镜像开关同步给下载引擎（别的模块可能改过这个全局开关）。 */
    static void syncMirror() {
        String m = Config.load().optString("mirror", "bmclapi");
        Downloads.setMirror(!"mojang".equalsIgnoreCase(m));
    }

    /**
     * Downloads 的进度回调 → Tasks 进度（total&gt;0 按字节，&lt;0 按文件数）。
     *
     * stage 故意用固定的阶段名：Downloads 给的 stage 带「已完成/总数」后缀，
     * 直接透传会让 Tasks 把每一次计数变化都当成新阶段，百分比被 floor 顶到 96% 就不动了。
     */
    static Downloads.Sink sink(final Tasks.Emitter emit, final String stage) {
        return new Downloads.Sink() {
            public void progress(String ignoredStage, long done, long total, long speedBps) {
                if (total > 0) {
                    emit.progress(stage, done, total, "bytes", done * 100.0 / total);
                } else if (total < 0) {
                    long files = -total;
                    emit.progress(stage, done, files, "item",
                            files > 0 ? done * 100.0 / files : 0);
                }
            }
        };
    }

    static Downloads.Cancel cancel(final Tasks.Emitter emit) {
        return new Downloads.Cancel() {
            public boolean cancelled() {
                return emit.cancelled();
            }
        };
    }

    private static Downloads.Task task(String url, File dest, long size, String sha1) {
        Downloads.Task t = new Downloads.Task(url, dest, size);
        if (sha1 != null && !sha1.isEmpty()) t.sha1 = sha1;
        return t;
    }

    /**
     * 跑一批下载。
     *
     * @param soft true 表示这批文件缺了也能玩（贴图/音效），失败只记警告不中断安装
     */
    private static void download(List<Downloads.Task> tasks, String label, Tasks.Emitter emit,
                                 boolean soft) throws Exception {
        if (tasks == null || tasks.isEmpty()) return;
        try {
            Downloads.run(tasks, label, sink(emit, label), cancel(emit));
        } catch (Exception e) {
            if (emit.cancelled()) throw new Exception("已取消");
            if (soft) {
                emit.log("warn", label + " 有文件没下完（" + errMsg(e)
                        + "），游戏仍可启动，下次启动会自动补齐");
                return;
            }
            throw new Exception(label + "失败：" + errMsg(e) + "，请重试或到「设置」里切换下载源");
        }
    }

    // ============================================================
    //  版本清单
    // ============================================================

    /** 版本清单，带内存 + 文件缓存；refresh=true 强制重拉。 */
    public static JSONObject manifest(boolean refresh) throws Exception {
        syncMirror();
        synchronized (MANIFEST_LOCK) {
            File cache = new File(Launcher.get().dataDir(), MANIFEST_CACHE);
            if (!refresh && manifestCache != null
                    && manifestCache.optJSONArray("versions") != null) {
                return manifestCache;
            }
            if (!refresh && cache.isFile()) {
                try {
                    JSONObject o = new JSONObject(Util.readText(cache));
                    if (o.optJSONArray("versions") != null) {
                        manifestCache = o;
                        return o;
                    }
                } catch (Exception ignored) {
                    // 缓存坏了就当没有，重新拉
                }
            }
            String body;
            try {
                body = Downloads.text(MANIFEST_URL);
            } catch (Exception e) {
                throw new Exception("获取版本清单失败：" + errMsg(e));
            }
            JSONObject o = new JSONObject(body);
            try {
                Util.writeText(cache, o.toString());
            } catch (Exception ignored) {
                // 写缓存失败不影响本次安装
            }
            manifestCache = o;
            return o;
        }
    }

    /**
     * 版本列表。
     *
     * @param kind release / snapshot / old（Alpha+Beta）/ all
     */
    public static JSONArray listVersions(String kind) throws Exception {
        String k = (kind == null || kind.trim().isEmpty()) ? "release" : kind.trim();
        JSONObject data = manifest(false);
        JSONArray all = data.optJSONArray("versions");
        JSONArray out = new JSONArray();
        if (all == null) return out;
        for (int i = 0; i < all.length(); i++) {
            JSONObject v = all.optJSONObject(i);
            if (v == null) continue;
            String t = v.optString("type", "");
            if ("old".equals(k)) {
                if (!("old_alpha".equals(t) || "old_beta".equals(t))) continue;
            } else if (!"all".equals(k) && !k.equals(t)) {
                continue;
            }
            JSONObject row = new JSONObject();
            put(row, "id", v.optString("id", ""));
            put(row, "type", t);
            put(row, "url", v.optString("url", ""));
            put(row, "time", v.optString("time", ""));
            put(row, "releaseTime", v.optString("releaseTime", ""));
            add(out, row);
        }
        return out;
    }

    /** 清单里找一条版本记录。 */
    private static JSONObject manifestEntry(String versionId) throws Exception {
        JSONArray all = manifest(false).optJSONArray("versions");
        if (all == null) return null;
        for (int i = 0; i < all.length(); i++) {
            JSONObject v = all.optJSONObject(i);
            if (v != null && versionId.equals(v.optString("id", ""))) return v;
        }
        return null;
    }

    /**
     * 取版本定义：本地有就直接用（force=true 强制重下），否则从清单地址拉。
     * 拉到的会落盘，下次启动/校验都免网络。
     */
    public static JSONObject versionJson(String versionId, boolean force) throws Exception {
        if (versionId == null || versionId.trim().isEmpty()) throw new Exception("版本号为空");
        syncMirror();
        File vdir = new File(Launcher.get().versionsDir(), versionId);
        File jf = new File(vdir, versionId + ".json");
        if (jf.isFile() && !force) {
            try {
                return new JSONObject(Util.readText(jf));
            } catch (Exception ignored) {
                // 文件坏了，下面重新下
            }
        }
        JSONObject entry = manifestEntry(versionId);
        if (entry == null) throw new Exception("版本清单中找不到 " + versionId);
        String url = entry.optString("url", "");
        if (url.isEmpty()) throw new Exception("版本 " + versionId + " 没有下载地址");
        JSONObject data;
        try {
            data = new JSONObject(Downloads.text(url));
        } catch (Exception e) {
            throw new Exception("下载版本描述失败：" + errMsg(e));
        }
        try {
            Util.writeText(jf, data.toString());
        } catch (Exception ignored) {
            // 磁盘满/无权限时先不管，安装阶段还会再写一次
        }
        return data;
    }

    // ============================================================
    //  规则 / 继承
    // ============================================================

    /** 安卓就是 Linux；原生库由运行环境提供，所以这里只影响普通库的取舍。 */
    public static String osName() {
        return "linux";
    }

    /** 设备 CPU 架构：arm64 / x86 / x64（从 deviceInfo 读 ABI，读不到按 arm64）。 */
    public static String arch() {
        String cached = archCache;
        if (cached != null) return cached;
        String out = "arm64";
        try {
            JSONObject d = Launcher.get().platform.deviceInfo();
            if (d != null) {
                String abi = (d.optString("abi", "") + " " + d.optString("arch", ""))
                        .toLowerCase();
                if (abi.contains("arm64") || abi.contains("aarch64")) out = "arm64";
                else if (abi.contains("x86_64") || abi.contains("x86-64")) out = "x64";
                else if (abi.contains("x86") || abi.contains("i686")) out = "x86";
            }
        } catch (Exception ignored) {
            // 平台没实现 deviceInfo：按绝大多数手机是 arm64 处理
        }
        archCache = out;
        return out;
    }

    /** 启动器不开演示模式 / 快捷方式这类功能，对应 PC 的 features 全空。 */
    private static boolean featureOn(String name) {
        return false;
    }

    /** 一条 rules 是否允许当前设备（照 mojang.rule_allows）。 */
    public static boolean ruleAllows(JSONArray rules) {
        if (rules == null || rules.length() == 0) return true;
        boolean allowed = false;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject r = rules.optJSONObject(i);
            if (r == null) continue;
            String action = r.optString("action", "");
            boolean ok = true;
            JSONObject os = r.optJSONObject("os");
            if (os != null) {
                String name = os.optString("name", "");
                if (!name.isEmpty() && !name.equals(osName())) ok = false;
                String osArch = os.optString("arch", "");
                if (ok && !osArch.isEmpty() && !osArch.equals(arch())) ok = false;
                // os.version 是内核版本正则，安卓上拿不到可靠值：按「不匹配」处理，
                // 和 PC 上匹配不上时的结果一致（宁可少加参数，也不要加错）
                if (ok && !os.optString("version", "").isEmpty()) ok = false;
            }
            JSONObject feats = r.optJSONObject("features");
            if (ok && feats != null) {
                Iterator<String> it = feats.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (feats.optBoolean(k, false) != featureOn(k)) {
                        ok = false;
                        break;
                    }
                }
            }
            if (ok) allowed = "allow".equals(action);
        }
        return allowed;
    }

    /** 这个库是不是原生库（natives/twitch 这类，安卓上不下）。 */
    static boolean isNativeArtifact(String path) {
        return path != null && path.toLowerCase().indexOf("natives") >= 0;
    }

    /** 处理 inheritsFrom：把父版本内容合并进来，保留 _chain / _version_id。 */
    public static JSONObject resolve(String versionId) throws Exception {
        return resolve(versionId, 0);
    }

    private static JSONObject resolve(String versionId, int depth) throws Exception {
        JSONObject data = versionJson(versionId, false);
        String parentId = data.optString("inheritsFrom", "");
        if (parentId.isEmpty() || depth > 5) {
            if (!data.has("_chain")) {
                JSONArray chain = new JSONArray();
                add(chain, versionId);
                put(data, "_chain", chain);
            }
            return data;
        }
        JSONObject parent = resolve(parentId, depth + 1);

        // 先复制父版本（浅拷贝，下面会整体替换 libraries/arguments）
        JSONObject merged = new JSONObject();
        Iterator<String> pkeys = parent.keys();
        while (pkeys.hasNext()) {
            String k = pkeys.next();
            put(merged, k, parent.opt(k));
        }

        Iterator<String> keys = data.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            Object v = data.opt(k);
            if ("libraries".equals(k)) {
                JSONArray arr = new JSONArray();
                appendAll(arr, parent.optJSONArray("libraries"));
                appendAll(arr, data.optJSONArray("libraries"));
                put(merged, "libraries", arr);
            } else if ("arguments".equals(k)) {
                JSONObject pa = parent.optJSONObject("arguments");
                JSONObject ca = data.optJSONObject("arguments");
                JSONObject args = new JSONObject();
                put(args, "game", concat(pa == null ? null : pa.optJSONArray("game"),
                        ca == null ? null : ca.optJSONArray("game")));
                put(args, "jvm", concat(pa == null ? null : pa.optJSONArray("jvm"),
                        ca == null ? null : ca.optJSONArray("jvm")));
                put(merged, "arguments", args);
            } else {
                put(merged, k, v);
            }
        }

        JSONArray chain = new JSONArray();
        appendAll(chain, parent.optJSONArray("_chain"));
        add(chain, versionId);
        put(merged, "_chain", chain);
        put(merged, "_version_id", versionId);
        return merged;
    }

    private static void appendAll(JSONArray dst, JSONArray src) {
        if (src == null) return;
        for (int i = 0; i < src.length(); i++) add(dst, src.opt(i));
    }

    private static JSONArray concat(JSONArray a, JSONArray b) {
        JSONArray out = new JSONArray();
        appendAll(out, a);
        appendAll(out, b);
        return out;
    }

    // ============================================================
    //  完整性报告
    // ============================================================

    /**
     * 这个版本在本地到底缺什么。
     *
     * 只查「点了补齐就能修好」的三样：client.jar、依赖库、资源索引；再加上
     * 散装资源对象（贴图/音效）的缺口数——它只决定「进游戏后要不要后台补」。
     * 前端拿 complete/missing/need_bytes 决定按钮写「启动游戏」还是「补齐并启动」。
     */
    public static JSONObject versionReport(String versionId) {
        JSONObject rep = new JSONObject();
        put(rep, "version", versionId);
        put(rep, "has_json", false);
        put(rep, "complete", false);
        put(rep, "jar", false);
        put(rep, "jar_need", 0);
        put(rep, "jar_path", "");
        put(rep, "libs_total", 0);
        put(rep, "libs_missing", 0);
        put(rep, "libs_need", 0);
        put(rep, "index", false);
        put(rep, "index_need", 0);
        put(rep, "missing", new JSONArray());
        put(rep, "need_bytes", 0);
        put(rep, "assets_missing", 0);

        Launcher l;
        try {
            l = Launcher.get();
        } catch (Exception e) {
            put(rep, "error", "启动器还没初始化");
            return rep;
        }

        File vdir = new File(l.versionsDir(), versionId);
        File jf = new File(vdir, versionId + ".json");
        JSONArray missing = new JSONArray();
        if (!jf.isFile()) {
            add(missing, "版本描述文件");
            put(rep, "missing", missing);
            return rep;
        }
        put(rep, "has_json", true);

        JSONObject data;
        try {
            data = resolve(versionId);
        } catch (Exception e) {
            put(rep, "error", "读不到版本信息：" + errMsg(e));
            return rep;
        }

        // 1) client.jar —— 继承版本时 jar 落在链头的父版本目录
        JSONArray chainArr = data.optJSONArray("_chain");
        String root = versionId;
        if (chainArr != null && chainArr.length() > 0) {
            String r = chainArr.optString(0, "");
            if (!r.isEmpty()) root = r;
        }
        File jar = new File(new File(l.versionsDir(), root), root + ".jar");
        JSONObject downloads = data.optJSONObject("downloads");
        JSONObject client = downloads == null ? null : downloads.optJSONObject("client");
        long want = client == null ? 0 : client.optLong("size", 0);
        long jarNeed = 0;
        boolean jarOk = false;
        put(rep, "jar_path", jar.getPath());
        if (jar.isFile() && jar.length() > 0) {
            long got = jar.length();
            if (want > 0 && got != want) {
                // 大小对不上多半是断在中间，按缺的字节算，别让用户重下整个包
                jarNeed = Math.max(want - got, 0);
                add(missing, "客户端 jar 不完整（" + (got / 1024) + " KB / 需要 "
                        + (want / 1024) + " KB）");
            } else {
                jarOk = true;
            }
        } else {
            jarNeed = want;
            add(missing, "客户端 jar" + (want > 0 ? "（" + (want / 1048576) + " MB）" : ""));
        }
        put(rep, "jar", jarOk);
        put(rep, "jar_need", jarNeed);

        // 2) 依赖库（原生库不算：安卓上本来就不下，由运行环境提供）
        int libsTotal = 0, libsMissing = 0;
        long libsNeed = 0;
        JSONArray libs = data.optJSONArray("libraries");
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.optJSONObject(i);
                if (lib == null || !ruleAllows(lib.optJSONArray("rules"))) continue;
                JSONObject dl = lib.optJSONObject("downloads");
                JSONObject art = dl == null ? null : dl.optJSONObject("artifact");
                if (art == null) continue;
                String path = art.optString("path", "");
                if (path.isEmpty() || isNativeArtifact(path)) continue;
                libsTotal++;
                File fp = new File(l.librariesDir(), path);
                if (fp.isFile() && fp.length() > 0) continue;
                libsMissing++;
                libsNeed += art.optLong("size", 0);
            }
        }
        put(rep, "libs_total", libsTotal);
        put(rep, "libs_missing", libsMissing);
        put(rep, "libs_need", libsNeed);
        if (libsMissing > 0) {
            add(missing, "依赖库 " + libsMissing + " 个（" + (libsNeed / 1048576) + " MB）");
        }

        // 3) 资源索引（真正的那几百上千个资源对象在下面单独数）
        String assetsName = data.optString("assets", "legacy");
        File idx = new File(new File(l.assetsDir(), "indexes"), assetsName + ".json");
        boolean hasIndex = idx.isFile() && idx.length() > 0;
        put(rep, "index", hasIndex);
        long indexNeed = 0;
        if (!hasIndex) {
            JSONObject assetIndex = data.optJSONObject("assetIndex");
            indexNeed = assetIndex == null ? 0 : assetIndex.optLong("size", 0);
            add(missing, "资源索引");
        }
        put(rep, "index_need", indexNeed);

        long needBytes = jarNeed + libsNeed + indexNeed;
        put(rep, "need_bytes", needBytes);
        put(rep, "missing", missing);
        put(rep, "complete", jarOk && libsMissing == 0 && hasIndex);

        // 4) 散装资源对象：缺了照样能进游戏，只用来决定「要不要后台补」
        int assetsMissing = 0;
        if (hasIndex) {
            try {
                JSONObject aidx = new JSONObject(Util.readText(idx));
                JSONObject objects = aidx.optJSONObject("objects");
                if (objects != null) {
                    File obase = new File(l.assetsDir(), "objects");
                    Iterator<String> it = objects.keys();
                    while (it.hasNext()) {
                        JSONObject o = objects.optJSONObject(it.next());
                        if (o == null) continue;
                        String h = o.optString("hash", "");
                        if (h.length() < 2) continue;
                        File f = new File(new File(obase, h.substring(0, 2)), h);
                        if (!f.isFile()) assetsMissing++;
                    }
                }
            } catch (Exception ignored) {
                assetsMissing = 0;
            }
        }
        put(rep, "assets_missing", assetsMissing);
        return rep;
    }

    // ============================================================
    //  已安装版本 / 加载器识别
    // ============================================================

    /** 已安装的版本（有 json，且有 client.jar 或继承链上有）。 */
    public static JSONArray installedVersions() {
        JSONArray out = new JSONArray();
        Launcher l;
        try {
            l = Launcher.get();
        } catch (Exception e) {
            return out;
        }
        File vdir = l.versionsDir();
        File[] dirs = vdir.listFiles();
        if (dirs == null) return out;
        List<File> list = new ArrayList<File>();
        for (File d : dirs) if (d.isDirectory()) list.add(d);
        // PC 版是 sorted(..., reverse=True)：新的版本号排前面
        java.util.Collections.sort(list, new java.util.Comparator<File>() {
            public int compare(File a, File b) {
                return b.getName().compareToIgnoreCase(a.getName());
            }
        });

        File libs = l.librariesDir();
        boolean hasLibs = false;
        File[] libKids = libs.listFiles();
        if (libKids != null && libKids.length > 0) hasLibs = true;

        for (File d : list) {
            File jf = new File(d, d.getName() + ".json");
            if (!jf.isFile()) continue;
            JSONObject data;
            try {
                data = new JSONObject(Util.readText(jf));
            } catch (Exception ignored) {
                continue;
            }
            File jar = new File(d, d.getName() + ".jar");
            // 继承版本（Fabric 之类）的 jar 在父版本目录里，只查自己目录会误判「缺文件」
            if (!jar.isFile() && !data.optString("inheritsFrom", "").isEmpty()) {
                String root = data.optString("inheritsFrom", d.getName());
                jar = new File(new File(vdir, root), root + ".jar");
            }
            boolean hasJar = jar.isFile() && jar.length() > 0;
            JSONObject row = new JSONObject();
            put(row, "id", d.getName());
            put(row, "type", data.optString("type", "unknown"));
            put(row, "inheritsFrom", data.has("inheritsFrom")
                    ? data.optString("inheritsFrom", "") : null);
            put(row, "hasJar", hasJar);
            put(row, "complete", hasJar && hasLibs);
            put(row, "loader", detectLoader(data));
            put(row, "time", jf.lastModified() / 1000L);
            add(out, row);
        }
        return out;
    }

    /** 从 mainClass / id 认加载器（照 mojang.detect_loader）。 */
    public static String detectLoader(JSONObject vjson) {
        if (vjson == null) return "vanilla";
        String mid = vjson.optString("mainClass", "").toLowerCase();
        String lid = vjson.optString("id", "").toLowerCase();
        if (mid.indexOf("fabric") >= 0 || lid.indexOf("fabric") >= 0) return "fabric";
        if (mid.indexOf("quilt") >= 0) return "quilt";
        if (mid.indexOf("neoforge") >= 0 || lid.indexOf("neoforge") >= 0) return "neoforge";
        if (mid.indexOf("forge") >= 0 || lid.indexOf("forge") >= 0
                || mid.indexOf("bootstraplauncher") >= 0) return "forge";
        if (lid.indexOf("optifine") >= 0) return "optifine";
        return "vanilla";
    }

    // ============================================================
    //  安装
    // ============================================================

    /**
     * 安装一个版本（launcher.py 的 run_install）。
     *
     * @param emit              任务进度
     * @param quick             true = 只补「不进游戏就报错」的东西（本体/依赖/索引），不下贴图音效
     * @param fabricVersionOrNull null = 不装 Fabric；否则装，值可以是具体 loader 版本，
     *                            也可以填 "1"/"stable"/"fabric" 表示自动挑稳定版
     */
    public static void install(String versionId, Tasks.Emitter emit, boolean quick,
                               String fabricVersionOrNull) throws Exception {
        if (versionId == null || versionId.trim().isEmpty()) throw new Exception("未指定版本");
        final String vid = versionId.trim();
        syncMirror();
        Launcher.get().ensureDirs();

        // 1) 继承版本先把父版本装好：Fabric 的 json 只带差异，本体在父版本目录里
        try {
            JSONObject data = resolve(vid);
            String parent = data.optString("inheritsFrom", "");
            if (!parent.isEmpty()) {
                File pdir = new File(Launcher.get().versionsDir(), parent);
                if (!new File(pdir, parent + ".jar").exists()) {
                    emit.log("先安装父版本 " + parent);
                    runInstaller(parent, emit, !quick);
                }
            }
        } catch (Exception e) {
            emit.log("error", "依赖检查失败：" + errMsg(e));
        }

        JSONObject res = runInstaller(vid, emit, !quick);

        // 2) 自动 Java：安卓上让运行环境装（Amethyst/Pojav 的构建），规则照 java.py
        if (Config.load().optBoolean("auto_java", true)) {
            try {
                String jp = JavaInstall.ensure(vid, "", emit);
                int need = JavaInstall.neededFor(vid);
                emit.log("Java " + need + " 已就绪: " + jp);
                put(res, "java", jp);
            } catch (Exception e) {
                emit.log("warn", "Java 自动下载失败：" + errMsg(e)
                        + "（游戏仍可手动装好 Java 后启动）");
            }
        }

        // 3) 可选 Fabric：装完原版再叠加载器
        if (fabricVersionOrNull != null && !fabricVersionOrNull.trim().isEmpty()) {
            JSONObject f = FabricInstaller.installFor(vid, fabricVersionOrNull.trim(), emit);
            if (f == null) {
                emit.log("warn", "未找到适配的 Fabric 版本");
            } else {
                emit.log("Fabric 已就绪: " + f.optString("version", ""));
                put(res, "fabric", f.optString("version", ""));
            }
        }
    }

    /** 真正的 Installer：客户端主程序、依赖库、资源索引、资源对象。 */
    private static JSONObject runInstaller(String versionId, Tasks.Emitter emit,
                                           boolean fetchAssets) throws Exception {
        Launcher l = Launcher.get();
        emit.log("解析版本 " + versionId);
        JSONObject data = resolve(versionId);
        JSONArray chainArr = data.optJSONArray("_chain");
        String root = versionId;
        if (chainArr != null && chainArr.length() > 0) {
            String r = chainArr.optString(0, "");
            if (!r.isEmpty()) root = r;
        }
        File vdir = new File(l.versionsDir(), versionId);
        if (!vdir.exists() && !vdir.mkdirs()) throw new Exception("无法创建版本目录：" + vdir.getPath());

        List<Downloads.Task> base = new ArrayList<Downloads.Task>();

        // 1) client.jar：继承版本的 jar 属于链头的父版本，落到父版本目录
        JSONObject downloads = data.optJSONObject("downloads");
        JSONObject client = downloads == null ? null : downloads.optJSONObject("client");
        if (client != null && !client.optString("url", "").isEmpty()) {
            File jar = new File(new File(l.versionsDir(), root), root + ".jar");
            base.add(task(client.optString("url", ""), jar, client.optLong("size", 0),
                    client.optString("sha1", "")));
        }

        // 2) log4j 配置：启动参数里要带它的绝对路径，所以装的时候就落在 dataDir/log4j
        JSONObject logging = data.optJSONObject("logging");
        JSONObject logClient = logging == null ? null : logging.optJSONObject("client");
        JSONObject logFile = logClient == null ? null : logClient.optJSONObject("file");
        if (logFile != null && !logFile.optString("url", "").isEmpty()) {
            String name = fileNameOf(logFile.optString("id", "client") + ".xml");
            File dest = new File(new File(l.dataDir(), "log4j"), name);
            base.add(task(logFile.optString("url", ""), dest, logFile.optLong("size", 0),
                    logFile.optString("sha1", "")));
        }

        // 3) 依赖库：原生库跳过（arm64 用不了 x86 原生库，交给运行环境）
        int natives = 0;
        JSONArray libs = data.optJSONArray("libraries");
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.optJSONObject(i);
                if (lib == null || !ruleAllows(lib.optJSONArray("rules"))) continue;
                JSONObject dl = lib.optJSONObject("downloads");
                JSONObject art = dl == null ? null : dl.optJSONObject("artifact");
                if (lib.optJSONObject("natives") != null) natives++;
                if (art == null) continue;
                String path = art.optString("path", "");
                String url = art.optString("url", "");
                if (path.isEmpty() || url.isEmpty()) continue;
                if (isNativeArtifact(path)) {
                    natives++;
                    continue;
                }
                base.add(task(url, new File(l.librariesDir(), path), art.optLong("size", 0),
                        art.optString("sha1", "")));
            }
        }
        if (natives > 0) {
            emit.log("跳过 " + natives + " 个 natives 包：安卓 arm64 用不了 x86 原生库，"
                    + "原生层由运行环境自带的移植层提供");
        }

        // 4) 资源索引：文件名用 assets 字段（legacy/5/9…），不是版本号
        String assetsName = data.optString("assets", "legacy");
        JSONObject assetIndex = data.optJSONObject("assetIndex");
        File indexFile = new File(new File(l.assetsDir(), "indexes"), assetsName + ".json");
        if (assetIndex != null && !assetIndex.optString("url", "").isEmpty()) {
            base.add(task(assetIndex.optString("url", ""), indexFile,
                    assetIndex.optLong("size", 0), assetIndex.optString("sha1", "")));
        }

        emit.log("需要下载 " + base.size() + " 个文件（游戏本体/依赖/索引）");
        download(base, "下载文件", emit, false);

        // 5) 散装资源对象（几百 MB 的贴图音效）
        JSONObject idx = null;
        if (indexFile.isFile() && indexFile.length() > 0) {
            try {
                idx = new JSONObject(Util.readText(indexFile));
            } catch (Exception e) {
                emit.log("warn", "资源索引读不出来（" + errMsg(e) + "），稍后自动重下一次");
            }
        }
        if (!fetchAssets) {
            emit.log("跳过资源文件（不影响启动，进游戏后会自动补齐）");
        } else if (idx != null) {
            JSONObject objects = idx.optJSONObject("objects");
            if (objects != null && objects.length() > 0) {
                List<Downloads.Task> atasks = new ArrayList<Downloads.Task>();
                int total = 0;
                Iterator<String> keys = objects.keys();
                while (keys.hasNext()) {
                    JSONObject o = objects.optJSONObject(keys.next());
                    if (o == null) continue;
                    String h = o.optString("hash", "");
                    if (h.length() < 4) continue;
                    total++;
                    long size = o.optLong("size", 0);
                    File dest = new File(new File(l.assetsDir(), "objects"),
                            h.substring(0, 2) + "/" + h);
                    if (dest.isFile() && (size <= 0 || dest.length() == size)) continue;
                    atasks.add(task(RESOURCES + "/" + h.substring(0, 2) + "/" + h, dest, size, h));
                }
                emit.log("资源文件待下载 " + atasks.size() + " / 共 " + total);
                if (!atasks.isEmpty()) download(atasks, "资源文件", emit, true);
            }
            // legacy 索引要求按原路径平铺一份（1.6 及更早的版本按文件名找贴图）
            copyLegacyAssets(idx, emit);
        }

        // 6) 写回版本 json（resolve 时可能只是临时读的父版本）
        File vj = new File(vdir, versionId + ".json");
        if (!vj.isFile()) {
            try {
                Util.writeText(vj, versionJson(versionId, false).toString());
            } catch (Exception e) {
                emit.log("warn", "写入版本描述失败：" + errMsg(e));
            }
        }

        emit.progress("done", 1, 1, null, 100.0);
        emit.log("✔ " + versionId + " 安装完成");
        JSONObject res = new JSONObject();
        put(res, "version", versionId);
        put(res, "dir", vdir.getPath());
        return res;
    }

    /** legacy 资源目录：virtual=true → gameDir/resources，virtual="x" → assets/x。 */
    private static void copyLegacyAssets(JSONObject idx, Tasks.Emitter emit) {
        JSONObject objects = idx.optJSONObject("objects");
        if (objects == null || objects.length() == 0) return;
        Object virt = idx.opt("virtual");
        if (virt == null || virt == JSONObject.NULL) virt = idx.opt("map_to_resources");
        if (virt == null || virt == JSONObject.NULL) return;

        Launcher l = Launcher.get();
        File vroot = null;
        if (virt instanceof Boolean) {
            if (((Boolean) virt).booleanValue()) vroot = new File(l.gameDir(), "resources");
        } else if (virt instanceof String) {
            String s = (String) virt;
            if ("true".equalsIgnoreCase(s) || "map_to_resources".equals(s)) {
                vroot = new File(l.gameDir(), "resources");
            } else if (!s.isEmpty() && !"false".equalsIgnoreCase(s)) {
                vroot = new File(l.assetsDir(), s);
            }
        }
        if (vroot == null) return;
        if (!vroot.exists() && !vroot.mkdirs()) return;

        int copied = 0;
        Iterator<String> names = objects.keys();
        while (names.hasNext()) {
            String name = names.next();
            JSONObject o = objects.optJSONObject(name);
            if (o == null) continue;
            String h = o.optString("hash", "");
            if (h.length() < 4) continue;
            File src = new File(new File(l.assetsDir(), "objects"), h.substring(0, 2) + "/" + h);
            File dst = new File(vroot, name);
            if (!src.isFile() || dst.exists()) continue;
            try {
                Util.writeBytes(dst, Util.readBytes(src));
                copied++;
            } catch (Exception ignored) {
                // 单个文件拷不动不影响启动
            }
        }
        if (copied > 0) emit.log("已生成 legacy 资源目录 " + vroot.getPath() + "（" + copied + " 个文件）");
    }

    // ============================================================
    //  启动参数
    // ============================================================

    public static JSONArray buildCommand(String versionId, JSONObject account, String javaPath,
                                         int memoryMb) throws Exception {
        return buildCommand(versionId, account, javaPath, memoryMb, "", 0, 0, "", 0);
    }

    /**
     * 组装启动命令（照 mojang.build_command）。
     *
     * 安卓不会真的执行这个数组：命令会写进启动日志让用户看见（排查「为什么游戏起不来」
     * 时有用），真正启动交给 Platform.launchRuntime。
     *
     * @return 参数数组，[0] 是 java 路径
     */
    public static JSONArray buildCommand(String versionId, JSONObject account, String javaPath,
                                         int memoryMb, String extraJvm, int width, int height,
                                         String server, int serverPort) throws Exception {
        Launcher l = Launcher.get();
        JSONObject data = resolve(versionId);
        JSONArray chain = data.optJSONArray("_chain");
        boolean modern = data.optJSONObject("arguments") != null;

        File vdir = new File(l.versionsDir(), versionId);
        File nativesDir = new File(vdir, "natives");
        if (!nativesDir.exists()) nativesDir.mkdirs();

        // classpath：先依赖库（原生库不进 classpath），再继承链上的 jar
        StringBuilder cp = new StringBuilder();
        JSONArray libs = data.optJSONArray("libraries");
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.optJSONObject(i);
                if (lib == null || !ruleAllows(lib.optJSONArray("rules"))) continue;
                JSONObject dl = lib.optJSONObject("downloads");
                JSONObject art = dl == null ? null : dl.optJSONObject("artifact");
                if (art == null) continue;
                String path = art.optString("path", "");
                if (path.isEmpty() || isNativeArtifact(path)) continue;
                File f = new File(l.librariesDir(), path);
                if (f.isFile()) appendToPath(cp, f.getPath());
            }
        }
        int jars = 0;
        if (chain != null) {
            for (int i = 0; i < chain.length(); i++) {
                String cid = chain.optString(i, "");
                if (cid.isEmpty()) continue;
                File j = new File(new File(l.versionsDir(), cid), cid + ".jar");
                if (j.isFile() && j.length() > 0) {
                    appendToPath(cp, j.getPath());
                    jars++;
                }
            }
        }
        if (jars == 0) {
            // 说清楚「缺什么」，别只丢一句「重新安装该版本」——那句话会被当成要重下整个包
            String detail = "客户端文件";
            long size = 0;
            try {
                JSONObject rep = versionReport(versionId);
                JSONArray missing = rep.optJSONArray("missing");
                if (missing != null && missing.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < missing.length(); i++) {
                        if (sb.length() > 0) sb.append("、");
                        sb.append(missing.optString(i, ""));
                    }
                    if (sb.length() > 0) detail = sb.toString();
                }
                size = rep.optLong("need_bytes", 0);
            } catch (Exception ignored) {
                detail = "客户端文件";
            }
            String extra = size > 0
                    ? "，约 " + Math.max(1, Math.round(size / 1048576.0)) + " MB" : "";
            throw new Exception("这个版本没有装全：缺 " + detail + extra
                    + "。回首页点「补齐并启动」会自动补上");
        }
        String classpath = cp.toString();
        String sep = ":";
        int w = width > 0 ? width : 854;
        int h = height > 0 ? height : 480;
        int mem = memoryMb > 0 ? memoryMb : 4096;

        Map<String, String> ctx = commandContext(data, account, versionId, classpath, sep,
                nativesDir, w, h);

        // log4j 参数：目录里捡一个 xml（安装时下过就有）
        String log4jLine = null;
        JSONObject logging = data.optJSONObject("logging");
        JSONObject logClient = logging == null ? null : logging.optJSONObject("client");
        JSONObject logFile = logClient == null ? null : logClient.optJSONObject("file");
        if (logFile != null && !logFile.optString("url", "").isEmpty()) {
            List<File> cands = Util.listFiles(new File(l.dataDir(), "log4j"), ".xml");
            if (!cands.isEmpty()) {
                String arg = logClient.optString("argument", "");
                log4jLine = arg.replace("${path}", cands.get(0).getPath());
            }
        }

        List<String> cmd = new ArrayList<String>();
        String java = (javaPath == null || javaPath.trim().isEmpty()) ? "java" : javaPath.trim();
        cmd.add(java);
        cmd.add("-Xmx" + mem + "M");
        cmd.add("-Xms" + Math.min(mem, 1024) + "M");
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");

        if (modern) {
            JSONObject args = data.optJSONObject("arguments");
            appendArgs(cmd, args == null ? null : args.optJSONArray("jvm"), ctx);
        } else {
            cmd.add("-Djava.library.path=" + nativesDir.getPath());
            cmd.add("-cp");
            cmd.add(classpath);
        }

        // 外置登录的 authlib-injector 由账号模块提供，安卓这里不注入（启动交给运行环境）
        if (log4jLine != null && !log4jLine.isEmpty()) cmd.add(expand(log4jLine, ctx));
        if (extraJvm != null && !extraJvm.trim().isEmpty()) {
            cmd.addAll(splitArgs(extraJvm));
        }

        cmd.add(data.optString("mainClass", "net.minecraft.client.main.Main"));

        if (modern) {
            JSONObject args = data.optJSONObject("arguments");
            appendArgs(cmd, args == null ? null : args.optJSONArray("game"), ctx);
        } else {
            for (String a : splitArgs(data.optString("minecraftArguments", ""))) {
                cmd.add(expand(a, ctx));
            }
        }

        // 联机：直连指定服务器
        if (server != null && !server.trim().isEmpty()) {
            cmd.add("--server");
            cmd.add(server.trim());
            cmd.add("--port");
            cmd.add(String.valueOf(serverPort > 0 ? serverPort : 25565));
        }

        JSONArray out = new JSONArray();
        for (String a : cmd) add(out, a);
        return out;
    }

    private static void appendToPath(StringBuilder sb, String path) {
        if (sb.length() > 0) sb.append(File.pathSeparatorChar);
        sb.append(path);
    }

    private static Map<String, String> commandContext(JSONObject data, JSONObject account,
                                                      String versionId, String classpath,
                                                      String sep, File nativesDir,
                                                      int width, int height) {
        Launcher l = Launcher.get();
        Map<String, String> ctx = new HashMap<String, String>();
        String uuid = account == null ? "" : account.optString("uuid", "");
        String token = account == null ? "" : account.optString("access_token", "");
        if (token.isEmpty()) token = "0";
        String accType = account == null ? "" : account.optString("type", "");
        // Yggdrasil 外置登录在 agent 里改写鉴权端点，user_type 用 msa（同 PC）
        String userType = ("microsoft".equals(accType) || "yggdrasil".equals(accType))
                ? "msa" : "legacy";

        ctx.put("auth_player_name", account == null ? "Player"
                : account.optString("name", "Player"));
        ctx.put("version_name", versionId);
        ctx.put("game_directory", l.gameDir().getPath());
        ctx.put("assets_root", l.assetsDir().getPath());
        ctx.put("assets_index_name", data.optString("assets", "legacy"));
        ctx.put("auth_uuid", uuid.replace("-", ""));
        ctx.put("auth_access_token", token);
        ctx.put("auth_session", "token:" + token + ":" + uuid.replace("-", ""));
        ctx.put("clientid", account == null ? "" : account.optString("client_id", ""));
        ctx.put("auth_xuid", account == null ? "" : account.optString("xuid", ""));
        ctx.put("user_type", userType);
        ctx.put("version_type", data.optString("type", "release"));
        ctx.put("natives_directory", nativesDir.getPath());
        ctx.put("launcher_name", "MCLite");
        ctx.put("launcher_version", "3.0");
        ctx.put("classpath", classpath);
        ctx.put("classpath_separator", sep);
        ctx.put("library_directory", l.librariesDir().getPath());
        ctx.put("resolution_width", String.valueOf(width));
        ctx.put("resolution_height", String.valueOf(height));
        ctx.put("user_properties", "{}");
        ctx.put("game_assets", new File(new File(l.assetsDir(), "virtual"), "legacy").getPath());
        return ctx;
    }

    /** arguments 里既能有字符串，也能有带 rules 的对象。 */
    private static void appendArgs(List<String> cmd, JSONArray args, Map<String, String> ctx) {
        if (args == null) return;
        for (int i = 0; i < args.length(); i++) {
            Object o = args.opt(i);
            if (o instanceof String) {
                cmd.add(expand((String) o, ctx));
            } else if (o instanceof JSONObject) {
                JSONObject a = (JSONObject) o;
                if (!ruleAllows(a.optJSONArray("rules"))) continue;
                Object v = a.opt("value");
                if (v instanceof JSONArray) {
                    JSONArray arr = (JSONArray) v;
                    for (int k = 0; k < arr.length(); k++) {
                        Object x = arr.opt(k);
                        if (x instanceof String && !((String) x).isEmpty()) {
                            cmd.add(expand((String) x, ctx));
                        }
                    }
                } else if (v instanceof String && !((String) v).isEmpty()) {
                    cmd.add(expand((String) v, ctx));
                }
            }
        }
    }

    private static String expand(String arg, Map<String, String> ctx) {
        if (arg == null) return "";
        String out = arg;
        for (Map.Entry<String, String> e : ctx.entrySet()) {
            String key = "${" + e.getKey() + "}";
            if (out.indexOf(key) >= 0) {
                out = out.replace(key, e.getValue() == null ? "" : e.getValue());
            }
        }
        return out;
    }

    /** 按空白切分，支持引号（用于 extraJvm / minecraftArguments，等价 shlex.split 的常用部分）。 */
    static List<String> splitArgs(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null || s.isEmpty()) return out;
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == quote) inQuote = false;
                else cur.append(c);
            } else if (c == '"' || c == '\'') {
                inQuote = true;
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }
}
