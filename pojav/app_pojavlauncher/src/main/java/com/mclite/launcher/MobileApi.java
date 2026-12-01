package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import com.mclite.mobile.Downloads;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * 手机版专有接口（PC 前端没有这些页面，由 mobile.js 调）：
 *   运行环境检测/一键安装、存储授权、把下载目录切到运行环境的 .minecraft、
 *   交给设备上的运行环境启动。
 *
 * 手机和电脑的物理差异集中在这一个文件里，PC 版接口保持原样。
 */
public final class MobileApi implements Api.Module {

    @Override
    public Object get(String path, Map<String, String> q) throws Exception {
        if (path.equals("/api/mobile/env")) return Launcher.get().platform.mobileEnv();
        if (path.equals("/api/mobile/device")) return Launcher.get().platform.deviceInfo();
        if (path.equals("/api/mobile/mirror")) return mirrorStatus();
        if (path.equals("/api/mirror/site")) {
            JSONObject o = SystemApi.ok();
            String u = Downloads.mirrorBase();
            if (u == null || u.isEmpty()) {
                u = MirrorService.running() ? MirrorService.url() : "http://127.0.0.1:8723";
            }
            o.put("url", u);
            return o;
        }
        return null;
    }

    @Override
    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if (body == null) body = new JSONObject();
        final Launcher l = Launcher.get();

        if (path.equals("/api/mirror/use")) {
            String url = normalizeBase(body.optString("url", ""));
            if (url.isEmpty()) throw new ApiException("镜像站地址为空");
            JSONObject patch = new JSONObject();
            patch.put("mirror_url", url);
            patch.put("mirror", "bmclapi");
            Config.save(patch);
            Downloads.setMirror(true);
            Downloads.setMirrorBase(url);
            JSONObject o = SystemApi.ok();
            o.put("url", url);
            return o;
        }

        if (path.equals("/api/mobile/install-runtime")) {
            // 按最新要求：不下载任何第三方运行环境软件。
            throw new ApiException("本启动器不代下第三方运行环境；Java 运行时请在设置页安装（走自建镜像）");
        }

        if (path.equals("/api/mobile/request-storage")) {
            l.platform.requestStorage();
            return SystemApi.ok();
        }

        if (path.equals("/api/mobile/use-runtime")) {
            String dir = body.optString("dir", "").trim();
            if (dir.isEmpty()) throw new ApiException("缺少目录");
            File d = new File(dir);
            if (!d.isDirectory()) throw new ApiException("目录不存在：" + dir);
            JSONObject patch = new JSONObject();
            patch.put("game_dir", d.getAbsolutePath());
            Config.save(patch);
            l.platform.rememberGameDir(d.getAbsolutePath());
            l.ensureDirs();
            JSONObject o = SystemApi.ok();
            o.put("config", Config.load());
            o.put("env", l.platform.mobileEnv());
            return o;
        }

        if (path.equals("/api/mobile/open-runtime")) {
            String pkg = body.optString("pkg", "");
            boolean ok = l.platform.launchApp(pkg);
            if (!ok) throw new ApiException("没有找到这个应用，可能还没安装");
            return SystemApi.ok();
        }

        if (path.equals("/api/mobile/launch")) {
            String version = body.optString("version", "");
            boolean ok = l.platform.launchRuntime(version, Config.gameDir());
            if (!ok) throw new ApiException("没有检测到可启动的运行环境");
            return SystemApi.ok();
        }

        if (path.equals("/api/mobile/exit")) {
            // 给页面一个「退出启动器」的动作；真正退出由 MainActivity 决定
            return SystemApi.ok();
        }
        return null;
    }

    // ---------------- 自建镜像 ----------------

    private static String normalizeBase(String raw) {
        String u = raw == null ? "" : raw.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (!u.isEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) {
            u = "http://" + u;
        }
        return u;
    }

    private static JSONObject health(String base) {
        JSONObject out = new JSONObject();
        try {
            if (base == null || base.isEmpty()) {
                out.put("ok", false);
                out.put("error", "未配置镜像地址");
                return out;
            }
            byte[] raw = Net.getBytes(base + "/health", null, 3000);
            JSONObject o = new JSONObject(new String(raw, "UTF-8"));
            o.put("ok", o.optBoolean("ok", true));
            return o;
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getClass().getSimpleName() + " " + e.getMessage());
            } catch (Exception ignored) { }
            return out;
        }
    }

    private static JSONObject mirrorStatus() {
        JSONObject o = SystemApi.ok();
        try {
            JSONObject cfg = Config.load();
            String base = Downloads.mirrorBase();
            o.put("url", base);
            o.put("mirror", cfg.optString("mirror", "bmclapi"));
            o.put("mirror_url", cfg.optString("mirror_url", ""));
            o.put("local", MirrorService.status());
            o.put("health", base.isEmpty() ? null : health(base));
        } catch (Exception ignored) { }
        return o;
    }

    /** 供 PC 页面里的「手机运行环境」卡片使用。 */
    static JSONArray runtimesArray(Platform p) {
        JSONArray arr = new JSONArray();
        List<JSONObject> rs = p.runtimes();
        if (rs != null) for (JSONObject r : rs) arr.put(r);
        return arr;
    }
}
