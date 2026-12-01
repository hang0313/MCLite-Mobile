package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;

/**
 * 启动自检：看缺什么、能补的自己补。
 *
 * 检查顺序（也是修复顺序）：
 *   1. 存储权限：没授权就没法把游戏放到 FCL 读得到的地方 → 只提示，不自动跳设置
 *   2. Java 运行时：缺当前版本要的大版本就下载 Android 专用 JRE
 *   3. Java 版游戏：一个版本都没有就下最新正式版；有版本但文件不全就补齐
 *   4. 运行环境：没有 FCL / Pojav 就下载 FCL 安装包并拉起系统安装器
 *   5. 账号：只提示（不替用户建号）
 *
 * 所有下载都走后台任务（Tasks），前端弹窗展示进度，也可以「后台继续」。
 */
public final class SelfCheck {

    private SelfCheck() { }

    // ============================================================
    //  快速状态（不发大请求、不下载）
    // ============================================================

    public static JSONObject state() {
        Platform p = Launcher.get().platform;
        JSONObject o = new JSONObject();
        try {
            boolean storageOk = p.storageReady();
            o.put("ok", true);
            o.put("storageOk", storageOk);

            JSONArray runtimes = new JSONArray();
            boolean runtimeReady = false;
            List<JSONObject> rs = p.runtimes();
            if (rs != null) {
                for (JSONObject r : rs) {
                    runtimes.put(r);
                    if (r.optBoolean("installed", false)) runtimeReady = true;
                }
            }
            o.put("runtimes", runtimes);
            o.put("runtimeReady", runtimeReady);

            JSONArray installed = Mojang.installedVersions();
            o.put("versions", installed);
            String target = pickTarget(installed);
            o.put("targetVersion", target);

            int major = target.isEmpty() ? 21 : JavaInstall.neededFor(target);
            boolean javaReady = hasMajor(major);
            JSONObject java = new JSONObject();
            java.put("needed", major);
            java.put("ready", javaReady);
            java.put("available", majors());
            o.put("java", java);

            JSONObject game = new JSONObject();
            game.put("installed", installed.length());
            game.put("latest", latestFromCache());
            game.put("ready", !target.isEmpty() && reportOf(target).optBoolean("complete", false));
            o.put("game", game);

            o.put("accountCount", Auth.listAccounts().length());
            o.put("needRun", !runtimeReady || !javaReady || installed.length() == 0
                    || !game.optBoolean("ready", false));
        } catch (Exception e) {
            put(o, "ok", false);
            put(o, "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        return o;
    }

    // ============================================================
    //  执行修复
    // ============================================================

    public static JSONObject run(Tasks.Emitter emit) {
        Platform p = Launcher.get().platform;
        JSONObject result = new JSONObject();
        boolean storageOk = p.storageReady();
        boolean runtimeReady = runtimeInstalled(p);
        boolean runtimePending = false;
        boolean javaReady = false;
        boolean gameReady = false;
        String target = "";
        int major = 21;

        try {
            // ---------- 1. 存储 ----------
            if (!storageOk) {
                emit.log("warn", "没有「所有文件访问」权限：游戏会装进应用私有目录，"
                        + "运行环境读不到。请点弹窗里的「去授权」后重新自检。");
            } else {
                emit.log("存储权限：OK");
            }

            // ---------- 2. 首次启动：把游戏目录对到运行环境 ----------
            // 一个版本都没有时，先把目录切到 FCL 的 .minecraft（或已装运行环境的可写目录），
            // 这样自检下载完的版本 FCL 直接能看到，不用再点「接入」。
            try {
                String configured = Config.load().optString("game_dir", "").trim();
                if (storageOk && configured.isEmpty()
                        && Mojang.installedVersions().length() == 0) {
                    String dir = runtimeDir(p, storageOk);
                    if (dir != null && !dir.isEmpty()) {
                        File gd = Config.gameDir();
                        if (!gd.getCanonicalPath().equals(new File(dir).getCanonicalPath())) {
                            JSONObject patch = new JSONObject();
                            patch.put("game_dir", dir);
                            Config.save(patch);
                            p.rememberGameDir(dir);
                            new File(dir).mkdirs();
                            emit.log("首次启动：游戏目录切到 " + dir + "（运行环境能直接看到）");
                        }
                    }
                }
            } catch (Throwable ignored) { }

            // ---------- 3. 选目标版本 ----------
            JSONArray installed = Mojang.installedVersions();
            target = pickTarget(installed);
            if (target.isEmpty()) {
                emit.log("还没有任何 Java 版，准备下载最新正式版…");
                try {
                    JSONObject man = Mojang.manifest(false);
                    JSONObject latest = man.optJSONObject("latest");
                    target = latest == null ? "" : latest.optString("release", "");
                } catch (Exception e) {
                    emit.log("warn", "拉版本清单失败：" + Mojang.errMsg(e));
                }
                if (target.isEmpty()) target = "1.21.4";   // 清单拿不到时的兜底
            }
            // 手机端只提供 Java 8/17/21 的 Android 构建。若最新版已经要 Java 25，
            // 自动装的最新版会卡在 Java 上，退回一个 Java 21 能跑的稳定版本。
            try {
                if (!target.isEmpty() && !hasVersion(installed, target)
                        && JavaInstall.neededFor(target) > 21) {
                    emit.log("warn", "最新版需要 Java " + JavaInstall.neededFor(target)
                            + "，手机端暂无该运行时，自动改用 1.21.4");
                    target = "1.21.4";
                }
            } catch (Throwable ignored) { }
            emit.log("目标版本：" + target);

            // ---------- 3. Java 运行时 ----------
            major = JavaInstall.neededFor(target);
            javaReady = hasMajor(major);
            if (javaReady) {
                emit.log("Java " + major + "：已安装");
            } else {
                emit.log("缺少 Java " + major + "，开始下载 Android 专用运行时…");
                try {
                    String jp = JavaInstall.ensure(target, "", emit);
                    javaReady = jp != null && !jp.isEmpty();
                    emit.log("Java " + major + " 已就绪：" + jp);
                } catch (Exception e) {
                    emit.log("warn", "Java " + major + " 自动下载失败：" + Mojang.errMsg(e)
                            + "（稍后可在设置页重试）");
                }
            }

            // ---------- 4. Java 版游戏 ----------
            boolean hasTarget = hasVersion(installed, target);
            JSONObject report = hasTarget ? reportOf(target) : new JSONObject();
            if (hasTarget && report.optBoolean("complete", false)) {
                gameReady = true;
                emit.log("游戏文件：完整（" + target + "）");
            } else if (!storageOk) {
                emit.log("warn", "跳过游戏下载：先给存储权限，否则运行环境找不到这些文件");
            } else if (hasTarget) {
                emit.log("游戏文件不全，开始补齐 " + target + "…");
                try {
                    Mojang.install(target, emit, true, null);
                    gameReady = reportOf(target).optBoolean("complete", false);
                    if (gameReady) emit.log("补齐完成");
                    else emit.log("warn", "补齐结束，但文件仍不完整（可再自检一次）");
                } catch (Exception e) {
                    emit.log("warn", "补齐失败：" + Mojang.errMsg(e));
                }
            } else {
                emit.log("开始下载 Java 版 " + target + "（本体 + 依赖库 + 资源）…");
                try {
                    Mojang.install(target, emit, false, null);
                    gameReady = reportOf(target).optBoolean("complete", false);
                    if (gameReady) emit.log("游戏文件下载完成");
                    else emit.log("warn", "下载结束但文件仍不完整，可稍后重试");
                } catch (Exception e) {
                    emit.log("warn", "游戏下载失败：" + Mojang.errMsg(e));
                }
            }

            // ---------- 5. 运行环境 ----------
            if (runtimeReady) {
                emit.log("手机运行环境：已安装");
            } else {
                // 按产品要求：不代下、不内置运行环境软件，只做检测和提示。
                emit.log("warn", "没有检测到可用的 Java 版运行环境。"
                        + "手机版不代下运行环境，请自行安装后回到启动器点「重新自检」。");
            }

            // ---------- 6. 账号 ----------
            int accounts = Auth.listAccounts().length();
            if (accounts == 0) {
                emit.log("warn", "还没有账号：启动游戏前请到「账号」页加一个离线账号");
            }

            put(result, "storageOk", storageOk);
            put(result, "runtimeReady", runtimeReady);
            put(result, "runtimePending", runtimePending);
            put(result, "javaMajor", major);
            put(result, "javaReady", javaReady);
            put(result, "gameReady", gameReady);
            put(result, "targetVersion", target);
            put(result, "accountCount", accounts);
            put(result, "summary", summary(storageOk, runtimeReady, runtimePending,
                    javaReady, major, gameReady, target, accounts));
        } catch (Exception e) {
            emit.log("warn", "自检中断：" + e.getMessage());
            put(result, "error", e.getMessage());
        }
        return result;
    }

    private static String summary(boolean storage, boolean runtime, boolean runtimePending,
                                  boolean java, int major, boolean game, String vid,
                                  int accounts) {
        StringBuilder sb = new StringBuilder();
        sb.append(storage ? "存储 OK" : "存储未授权");
        sb.append(" · ").append(runtime ? "运行环境 OK" : (runtimePending ? "运行环境待安装" : "运行环境缺失"));
        sb.append(" · ").append(java ? "Java " + major + " OK" : "Java " + major + " 未就绪");
        sb.append(" · ").append(game ? "游戏 " + vid + " OK" : "游戏未就绪");
        if (accounts == 0) sb.append(" · 请添加账号");
        return sb.toString();
    }

    // ============================================================
    //  小工具
    // ============================================================

    private static boolean runtimeInstalled(Platform p) {
        try {
            List<JSONObject> rs = p.runtimes();
            if (rs != null) {
                for (JSONObject r : rs) {
                    if (r.optBoolean("installed", false)) return true;
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** 首次启动用哪个游戏目录：优先已装且可写的运行环境目录，否则 FCL 的默认目录。 */
    private static String runtimeDir(Platform p, boolean storageOk) {
        try {
            List<JSONObject> rs = p.runtimes();
            if (rs != null) {
                String fallback = "";
                for (JSONObject r : rs) {
                    if (!r.optBoolean("installed", false)) continue;
                    String dir = r.optString("dir", "");
                    if (dir.isEmpty()) continue;
                    if (r.optBoolean("exists", false) && r.optBoolean("writable", false)) {
                        return dir;
                    }
                }
                if (!fallback.isEmpty()) {
                    File d = new File(fallback);
                    if (d.mkdirs() || d.isDirectory()) return fallback;
                }
            }
        } catch (Throwable ignored) { }
        return "";
    }

    private static boolean hasMajor(int major) {
        // 1.17 需要 16，但 Android 端用 17 顶替
        int want = major == 16 ? 17 : major;
        try {
            List<JSONObject> list = Launcher.get().platform.javaList();
            if (list != null) {
                for (JSONObject j : list) {
                    if (j.optInt("major", 0) == want) return true;
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private static JSONArray majors() {
        JSONArray arr = new JSONArray();
        try {
            List<JSONObject> list = Launcher.get().platform.javaList();
            if (list != null) {
                for (JSONObject j : list) arr.put(j.optInt("major", 0));
            }
        } catch (Throwable ignored) { }
        return arr;
    }

    private static boolean hasVersion(JSONArray installed, String id) {
        for (int i = 0; i < installed.length(); i++) {
            JSONObject v = installed.optJSONObject(i);
            if (v != null && id.equals(v.optString("id"))) return true;
        }
        return false;
    }

    /** 优先上次启动的版本，否则取已安装列表第一个（installedVersions 已按新到旧排）。 */
    private static String pickTarget(JSONArray installed) {
        try {
            String last = Config.load().optString("last_version", "").trim();
            if (!last.isEmpty() && hasVersion(installed, last)) return last;
            if (installed.length() > 0) {
                JSONObject v = installed.optJSONObject(0);
                if (v != null) return v.optString("id", "");
            }
        } catch (Throwable ignored) { }
        return "";
    }

    private static JSONObject reportOf(String vid) {
        try {
            return Mojang.versionReport(vid);
        } catch (Throwable e) {
            return new JSONObject();
        }
    }

    /** 只读磁盘缓存，避免自检状态接口为了「最新版」去联网等 30 秒。 */
    private static String latestFromCache() {
        try {
            File f = new File(Launcher.get().dataDir(), "version_manifest.json");
            if (!f.isFile()) return "";
            JSONObject o = new JSONObject(Util.readText(f));
            JSONObject latest = o.optJSONObject("latest");
            return latest == null ? "" : latest.optString("release", "");
        } catch (Throwable e) {
            return "";
        }
    }

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        return o;
    }

    static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) { }
    }
}
