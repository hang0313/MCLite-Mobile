package com.mclite.launcher;

import com.mclite.mobile.Downloads;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Fabric 加载器安装（core/mods.py 里 fabric_loaders / install_fabric 的移植）。
 *
 * 做法和 PC 版一样：不去跑 Fabric 的安装器，而是从 meta.fabricmc.net 取 profile json
 * （它本身就是一份 inheritsFrom 原版的版本定义），落地成 versions/fabric-loader-x-y/，
 * 再把 profile 里列的 maven 依赖下到 libraries/。
 */
public final class FabricInstaller {

    private static final String META = "https://meta.fabricmc.net/v2";
    private static final String MAVEN = "https://maven.fabricmc.net/";

    private FabricInstaller() { }

    /** fabric-loader-<loader>-<mc>，和 PC 版一致（前端与已安装列表都靠它认）。 */
    public static String versionId(String loaderVersion, String mcVersion) {
        return "fabric-loader-" + loaderVersion + "-" + mcVersion;
    }

    /**
     * 该 MC 版本可用的 loader 列表（前 20 个，PC 版同样截断）。
     * 网络失败返回空数组——调用方据此给「该版本没有可用的 Fabric 加载器」的提示。
     */
    public static JSONArray loaders(String mcVersion) {
        JSONArray out = new JSONArray();
        if (mcVersion == null || mcVersion.trim().isEmpty()) return out;
        Mojang.syncMirror();
        JSONArray data;
        try {
            data = new JSONArray(Downloads.text(META + "/versions/loader/" + mcVersion.trim()));
        } catch (Exception e) {
            return out;
        }
        for (int i = 0; i < data.length() && i < 20; i++) {
            JSONObject x = data.optJSONObject(i);
            if (x == null) continue;
            JSONObject lo = x.optJSONObject("loader");
            if (lo == null) continue;
            JSONObject row = new JSONObject();
            Mojang.put(row, "version", lo.optString("version", ""));
            Mojang.put(row, "stable", lo.optBoolean("stable", false));
            Mojang.add(out, row);
        }
        return out;
    }

    /** 挑一个 loader：优先稳定版，没有就第一个（同 launcher.py）。 */
    public static String pick(JSONArray loaders) {
        if (loaders == null || loaders.length() == 0) return null;
        for (int i = 0; i < loaders.length(); i++) {
            JSONObject x = loaders.optJSONObject(i);
            if (x != null && x.optBoolean("stable", false)) return x.optString("version", "");
        }
        JSONObject first = loaders.optJSONObject(0);
        return first == null ? null : first.optString("version", "");
    }

    /**
     * 安装 Fabric（install_fabric）。
     *
     * @return {version: fabric-loader-x-y, loader: x, libraries: n}
     */
    public static JSONObject install(String mcVersion, String loaderVersion, Tasks.Emitter emit)
            throws Exception {
        if (mcVersion == null || mcVersion.trim().isEmpty()) throw new Exception("缺少游戏版本");
        if (loaderVersion == null || loaderVersion.trim().isEmpty()) throw new Exception("缺少 Fabric 版本");
        final String mc = mcVersion.trim();
        final String lv = loaderVersion.trim();
        final String vid = versionId(lv, mc);
        Mojang.syncMirror();

        emit.log("获取 Fabric " + lv + " / MC " + mc + " 配置");
        JSONObject profile;
        try {
            profile = new JSONObject(Downloads.text(
                    META + "/versions/loader/" + mc + "/" + lv + "/profile/json"));
        } catch (Exception e) {
            throw new Exception("获取 Fabric 配置失败：" + Mojang.errMsg(e));
        }
        Mojang.put(profile, "id", vid);
        Mojang.put(profile, "inheritsFrom", mc);

        File vdir = new File(Launcher.get().versionsDir(), vid);
        if (!vdir.exists() && !vdir.mkdirs()) throw new Exception("无法创建版本目录：" + vdir.getPath());
        try {
            Util.writeText(new File(vdir, vid + ".json"), profile.toString(2));
        } catch (Exception e) {
            throw new Exception("写入 Fabric 版本描述失败：" + Mojang.errMsg(e));
        }

        // profile 里只有 maven 坐标（group:artifact:version），下载地址要自己拼
        List<Downloads.Task> tasks = new ArrayList<Downloads.Task>();
        JSONArray libs = profile.optJSONArray("libraries");
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.optJSONObject(i);
                if (lib == null) continue;
                String name = lib.optString("name", "");
                if (name.isEmpty()) continue;
                String[] parts = name.split(":");
                if (parts.length < 3) continue;
                String rel = parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2]
                        + "/" + parts[1] + "-" + parts[2] + ".jar";
                String base = lib.optString("url", MAVEN);
                if (base.isEmpty()) base = MAVEN;
                if (!base.endsWith("/")) base = base + "/";
                File dest = new File(Launcher.get().librariesDir(), rel);
                tasks.add(new Downloads.Task(base + rel, dest, 0));
            }
        }
        emit.log("下载 " + tasks.size() + " 个 Fabric 依赖");
        if (!tasks.isEmpty()) {
            try {
                Downloads.run(tasks, "fabric", Mojang.sink(emit, "fabric"), Mojang.cancel(emit));
            } catch (Exception e) {
                // 依赖缺一个游戏就起不来，但这属于「可以再点一次」的错误，不整单失败
                if (emit.cancelled()) throw new Exception("已取消");
                emit.log("warn", "Fabric 依赖有文件下载失败：" + Mojang.errMsg(e));
            }
        }

        JSONObject res = new JSONObject();
        Mojang.put(res, "version", vid);
        Mojang.put(res, "loader", lv);
        Mojang.put(res, "libraries", tasks.size());
        return res;
    }

    /**
     * 给 run_install 用：传入的可能是具体 loader 版本，也可能是 "1"/"fabric"/"stable"
     * 这类「自动挑稳定版」的占位值。没有可用 loader 时返回 null（调用方记一条警告）。
     */
    public static JSONObject installFor(String mcVersion, String want, Tasks.Emitter emit)
            throws Exception {
        JSONArray loaders = loaders(mcVersion);
        String lv = null;
        if (want != null) {
            String w = want.trim();
            boolean auto = w.isEmpty() || "1".equals(w) || "true".equalsIgnoreCase(w)
                    || "fabric".equalsIgnoreCase(w) || "stable".equalsIgnoreCase(w)
                    || "auto".equalsIgnoreCase(w);
            if (!auto) {
                // 明确指定了 loader 版本：列表里有就用，没有也照装（列表可能是网络失败取空）
                for (int i = 0; i < loaders.length(); i++) {
                    JSONObject x = loaders.optJSONObject(i);
                    if (x != null && w.equals(x.optString("version", ""))) {
                        lv = w;
                        break;
                    }
                }
                if (lv == null && loaders.length() == 0) lv = w;
            }
        }
        if (lv == null) lv = pick(loaders);
        if (lv == null) return null;
        return install(mcVersion, lv, emit);
    }
}
