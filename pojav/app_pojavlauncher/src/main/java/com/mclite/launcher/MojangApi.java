package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;

/**
 * SPEC A 表：Mojang 版本清单 / 安装 / Fabric / 启动（launcher.py 对应路由的移植）。
 *
 * 分工说明：/api/java、/api/java/install 在 SPEC 里同时出现在 A 表和 G 表（SystemApi），
 * 这里按 A 表的语义实现（java.detect 的字段 + platform.javaInstall），谁先注册谁先命中，
 * 两条实现行为一致所以不会冲突。
 */
public final class MojangApi implements Api.Module {

    /** 装配用：MainActivity / WebAssets 初始化时调一次。 */
    public static void register() {
        Api.register(new MojangApi());
    }

    // ============================================================
    //  GET
    // ============================================================

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/versions".equals(path)) return versions(q);
        if ("/api/installed".equals(path)) {
            JSONObject o = ok();
            Mojang.put(o, "versions", Mojang.installedVersions());
            return o;
        }
        if ("/api/version/check".equals(path)) return versionCheck(q);
        if ("/api/mc-versions".equals(path)) return mcVersions();
        if ("/api/java".equals(path)) {
            JSONObject o = ok();
            Mojang.put(o, "java", JavaInstall.detectJson(true));
            return o;
        }
        return null;
    }

    private Object versions(Map<String, String> q) throws ApiException {
        String kind = Api.q(q, "type", "release");
        boolean refresh = Api.qb(q, "refresh", false);
        JSONObject o = ok();
        try {
            JSONObject data = Mojang.manifest(refresh);
            Mojang.put(o, "versions", Mojang.listVersions(kind));
            JSONObject latest = data.optJSONObject("latest");
            Mojang.put(o, "latest", latest == null ? new JSONObject() : latest);
        } catch (Exception e) {
            throw new ApiException("获取版本列表失败：" + Mojang.errMsg(e));
        }
        return o;
    }

    /** 启动按钮先问一次：缺什么、要下多少，前端据此把按钮改成「补齐并启动」。 */
    private Object versionCheck(Map<String, String> q) throws ApiException {
        String vid = Api.q(q, "version", "").trim();
        if (vid.isEmpty()) throw new ApiException("缺少 version");
        JSONObject o = ok();
        Mojang.put(o, "report", Mojang.versionReport(vid));
        return o;
    }

    /** 模组页的下拉列表要全部 MC 版本 id（等价 mods.all_mc_versions）。 */
    private Object mcVersions() throws ApiException {
        JSONArray out = new JSONArray();
        try {
            JSONArray all = Mojang.listVersions("all");
            for (int i = 0; i < all.length(); i++) {
                JSONObject v = all.optJSONObject(i);
                if (v != null) Mojang.add(out, v.optString("id", ""));
            }
        } catch (Exception e) {
            throw new ApiException("获取版本列表失败：" + Mojang.errMsg(e));
        }
        JSONObject o = ok();
        Mojang.put(o, "versions", out);
        return o;
    }

    // ============================================================
    //  POST
    // ============================================================

    public Object post(String path, Map<String, String> q, JSONObject body, byte[] raw,
                       Map<String, String> headers) throws Exception {
        JSONObject b = body == null ? new JSONObject() : body;
        if ("/api/install".equals(path)) return install(b);
        if ("/api/fabric/install".equals(path)) return fabricInstall(b);
        if ("/api/java/install".equals(path)) return javaInstall(b);
        if ("/api/launch".equals(path)) return launch(b);
        return null;
    }

    /** 同 PC：同标题的任务还在跑就返回 joined，两个人点同一个版本不会并发写同一批文件。 */
    private Object install(JSONObject body) throws ApiException {
        final String vid = body.optString("version", "").trim();
        if (vid.isEmpty()) throw new ApiException("未指定版本");
        final boolean withFabric = body.optBoolean("fabric", false);
        final boolean quick = body.optBoolean("quick", false);
        final String title = vid + (withFabric ? " + Fabric" : "");

        Tasks tasks = Launcher.get().tasks;
        Tasks.Task same = tasks.findActive("game", title);
        if (same != null) {
            JSONObject o = ok();
            Mojang.put(o, "task_id", same.id);
            Mojang.put(o, "joined", true);
            return o;
        }
        // Fabric 用 "1" 作占位：真的 loader 版本在安装阶段按 MC 版本查 meta 后挑
        final String fabric = withFabric ? "1" : null;
        String id = tasks.submit("game", title, new Tasks.Fn() {
            public JSONObject run(Tasks.Emitter emit) throws Exception {
                Mojang.install(vid, emit, quick, fabric);
                JSONObject r = ok();
                Mojang.put(r, "version", vid);
                return r;
            }
        });
        JSONObject o = ok();
        Mojang.put(o, "task_id", id);
        return o;
    }

    private Object fabricInstall(JSONObject body) throws ApiException {
        final String vid = body.optString("version", "").trim();
        if (vid.isEmpty()) throw new ApiException("缺少 version");
        String id = Launcher.get().tasks.submit("fabric", "Fabric · " + vid, new Tasks.Fn() {
            public JSONObject run(Tasks.Emitter emit) throws Exception {
                JSONArray loaders = FabricInstaller.loaders(vid);
                if (loaders.length() == 0) throw new ApiException("该版本没有可用的 Fabric 加载器");
                String lv = FabricInstaller.pick(loaders);
                if (lv == null || lv.isEmpty()) throw new ApiException("该版本没有可用的 Fabric 加载器");
                emit.log("安装 Fabric " + lv + " for " + vid);
                return FabricInstaller.install(vid, lv, emit);
            }
        });
        JSONObject o = ok();
        Mojang.put(o, "task_id", id);
        return o;
    }

    private Object javaInstall(JSONObject body) throws ApiException {
        final int major = body.optInt("major", 21);
        String id = Launcher.get().tasks.submit("java", "Java " + major, new Tasks.Fn() {
            public JSONObject run(Tasks.Emitter emit) throws Exception {
                Launcher.get().platform.javaInstall(major, emit);
                JavaInstall.invalidate();
                JSONObject r = ok();
                Mojang.put(r, "major", major);
                Mojang.put(r, "java", JavaInstall.detectJson(true));
                return r;
            }
        });
        JSONObject o = ok();
        Mojang.put(o, "task_id", id);
        return o;
    }

    // ============================================================
    //  启动（流式 NDJSON，事件顺序照 launcher.py api_launch）
    // ============================================================

    private Object launch(JSONObject body) {
        final JSONObject b = body == null ? new JSONObject() : body;
        return new Api.Streamer() {
            public void run(Api.StreamEmitter emit) throws Exception {
                doLaunch(b, emit);
            }
        };
    }

    private void doLaunch(JSONObject body, Api.StreamEmitter emit) throws Exception {
        Launcher l = Launcher.get();
        String vid = body.optString("version", "").trim();
        if (vid.isEmpty()) throw new ApiException("未选择版本");

        JSONObject cfg = Config.load();
        String accId = body.optString("account", "").trim();
        if (accId.isEmpty()) accId = cfg.optString("last_account", "").trim();
        if (accId.isEmpty()) throw new ApiException("请先选择一个账号");
        JSONObject acc = Auth.getAccount(accId);
        if (acc == null) throw new ApiException("账号不存在，请重新选择");

        log(emit, "校验账号令牌…");
        acc = Auth.ensureValid(acc);
        if (acc == null) throw new ApiException("账号令牌已失效，请重新登录");
        Auth.updateAccount(acc);

        String syncMsg = SyncApi.tryAuto(cfg, vid);
        if (!syncMsg.isEmpty()) log(emit, syncMsg);

        if (cfg.optBoolean("auto_optimize", true)) {
            try {
                log(emit, GameOptimizer.apply(l.gameDir()));
            } catch (Throwable t) {
                log(emit, "自动优化失败，跳过：" + t.getMessage());
            }
        }

        log(emit, "检查手机运行环境…");
        // 安卓上画面由 FCL / Pojav 渲染，它们自带 Java 运行时。
        // 没有运行环境，下多少 Java 都画不出画面，所以先检查、别白下 JRE。
        boolean hasRuntime = false;
        try {
            for (JSONObject r : l.platform.runtimes()) {
                if (r != null && r.optBoolean("installed", false)) {
                    hasRuntime = true;
                    break;
                }
            }
        } catch (Throwable ignored) { }
        if (!hasRuntime) {
            throw new ApiException("没有找到可用的 MCLite 运行环境。"
                    + "请先在首页「手机运行环境」里安装，装好后点「接入」再启动。");
        }
        log(emit, "检测到手机运行环境，Java 由它提供（跳过本机 Java 校验）");
        String jpath = "（由运行环境提供）";

        int mem = body.optInt("memory", 0);
        if (mem <= 0) mem = cfg.optInt("memory", 4096);
        log(emit, "组装启动参数（" + mem + " MB 内存）…");
        JSONArray cmd;
        try {
            cmd = Mojang.buildCommand(vid, acc, jpath, mem,
                    body.optString("jvmArgs", cfg.optString("jvm_args", "")),
                    body.optInt("width", 0), body.optInt("height", 0),
                    body.optString("server", ""), body.optInt("serverPort", 0));
        } catch (Exception e) {
            // build_command 的报错里已经写明缺什么、要下多少，直接透给前端
            throw new ApiException(Mojang.errMsg(e));
        }
        StringBuilder head = new StringBuilder();
        for (int i = 0; i < Math.min(4, cmd.length()); i++) {
            if (i > 0) head.append(' ');
            head.append(cmd.optString(i, ""));
        }
        log(emit, "命令: " + head + " … (共 " + cmd.length() + " 参数)");
        log(emit, "安卓不能直接跑 JVM：命令交给设备上的 MCLite 运行环境执行，画面由它渲染");

        l.modsDir(vid).mkdirs();
        l.gameDir().mkdirs();
        emitEvent(emit, "launching", "正在启动 Minecraft…", null);

        try {
            JSONObject bb = Backup.autoBeforeLaunch();
            if (!bb.optBoolean("skipped", false)) {
                String names = "";
                JSONArray ws = bb.optJSONObject("snapshot") == null
                        ? null : bb.optJSONObject("snapshot").optJSONArray("worlds");
                if (ws != null) {
                    for (int i = 0; i < ws.length(); i++) {
                        if (i > 0) names += "、";
                        names += ws.optString(i);
                    }
                }
                log(emit, "世界时光机：已为 " + (names.isEmpty() ? "存档" : names) + " 留档");
            }
        } catch (Throwable t) {
            log(emit, "世界时光机：本次快照失败，已跳过（" + t.getMessage() + "）");
        }

        boolean okRuntime;
        try {
            okRuntime = l.platform.launchRuntime(vid, l.gameDir());
        } catch (Exception e) {
            throw new ApiException("调起运行环境失败：" + Mojang.errMsg(e));
        }
        if (!okRuntime) {
            throw new ApiException("没有找到可用的 MCLite 运行环境。"
                    + "请先在首页「手机运行环境」里安装，并把游戏目录指向本启动器，然后重试。");
        }
        try { Config.bumpLaunchCount(); } catch (Throwable ignored) { }

        // 游戏进程不归我们管，pid 固定 0；前端只拿 started 事件去后台补资源文件
        JSONObject started = new JSONObject();
        Mojang.put(started, "kind", "started");
        Mojang.put(started, "pid", 0);
        emit.emit(started);

        JSONObject exit = new JSONObject();
        Mojang.put(exit, "kind", "exit");
        Mojang.put(exit, "code", 0);
        Mojang.put(exit, "message", "已交给运行环境，游戏画面在 MCLite 运行环境中显示");
        emit.emit(exit);
    }

    // ============================================================
    //  小工具
    // ============================================================

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        Mojang.put(o, "ok", true);
        return o;
    }

    private static void log(Api.StreamEmitter emit, String message) {
        emitEvent(emit, "log", message, "info");
    }

    private static void emitEvent(Api.StreamEmitter emit, String kind, String message, String level) {
        JSONObject ev = new JSONObject();
        Mojang.put(ev, "kind", kind);
        if (message != null) Mojang.put(ev, "message", message);
        if (level != null) Mojang.put(ev, "level", level);
        emit.emit(ev);
    }

    /**
     * Tasks.Emitter → 流事件。
     *
     * 启动流里前端只认 log / launching / started / game-log / exit，
     * 所以进度事件不发（发了也只是噪声）。
     */
    private static final class StreamTasks implements Tasks.Emitter {

        private final Api.StreamEmitter out;

        StreamTasks(Api.StreamEmitter out) {
            this.out = out;
        }

        public void log(String message) {
            log("info", message);
        }

        public void log(String level, String message) {
            emitEvent(out, "log", message, level == null || level.isEmpty() ? "info" : level);
        }

        public void progress(String stage, long done, long total, String unit, Double percent) {
            // 启动阶段不显示进度条
        }

        public void result(JSONObject data) {
            // 启动流没有结构化结果
        }

        public boolean cancelled() {
            return false;
        }
    }
}
