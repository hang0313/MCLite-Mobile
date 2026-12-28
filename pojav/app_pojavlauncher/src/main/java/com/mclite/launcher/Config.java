package com.mclite.launcher;

import org.json.JSONObject;

import java.io.File;
import java.util.Iterator;

/**
 * 全局配置，字段与 PC 版 core/config.py 保持一致（存在 data/config.json）。
 *
 * 默认值刻意和 PC 版一样，这样从电脑迁移过来的配置直接能用：
 *   game_dir / client_id / memory / jvm_args / version_type / java_path / auto_java / mirror
 */
public final class Config {

    public static final String[] KEYS = {
            "game_dir", "client_id", "memory", "jvm_args", "version_type",
            "java_path", "auto_java", "auto_backup", "launch_count", "support_popup_next",
            "mirror", "mirror_url", "last_account",
    };

    private Config() { }

    /** android.jar 的 JSONException 是 checked 异常，统一在这里吞掉（键都是字符串）。 */
    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) { }
    }

    public static File file() {
        return new File(Launcher.get().dataDir(), "config.json");
    }

    public static JSONObject defaults() {
        JSONObject o = new JSONObject();
        put(o, "game_dir", "");
        put(o, "client_id", "");
        put(o, "memory", 4096);
        put(o, "jvm_args", "");
        put(o, "version_type", "release");
        put(o, "java_path", "");
        put(o, "auto_java", true);
        put(o, "auto_backup", true);
        put(o, "launch_count", 0);
        put(o, "support_popup_next", 10);
        put(o, "mirror", "bmclapi");
        put(o, "mirror_url", "");
        put(o, "last_account", "");
        put(o, "sync_url", "");
        put(o, "sync_auto", false);
        put(o, "auto_optimize", true);
        return o;
    }

    public static JSONObject load() {
        JSONObject cfg = defaults();
        File f = file();
        if (f.isFile()) {
            try {
                JSONObject raw = new JSONObject(Util.readText(f));
                Iterator<String> it = raw.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (cfg.has(k)) put(cfg, k, raw.get(k));
                }
            } catch (Exception ignored) {
                // 配置坏了就用默认值，不要让启动器起不来
            }
        }
        return cfg;
    }

    public static synchronized JSONObject save(JSONObject patch) {
        JSONObject cfg = load();
        if (patch != null) {
            for (String k : KEYS) {
                if (patch.has(k)) put(cfg, k, patch.opt(k));
            }
        }
        try {
            File f = file();
            File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            Util.writeText(f, cfg.toString(2));
        } catch (Exception e) {
            throw new RuntimeException("保存配置失败：" + e.getMessage());
        }
        return cfg;
    }

    // ---------------- 路径快捷方法 ----------------

    public static File gameDir() {
        String p = load().optString("game_dir", "").trim();
        if (!p.isEmpty()) {
            File f = new File(p);
            if (f.isDirectory() || f.mkdirs()) return f;
        }
        File def = Launcher.get().platform.defaultGameDir();
        def.mkdirs();
        return def;
    }

    public static File versionsDir() {
        return new File(gameDir(), "versions");
    }

    public static File librariesDir() {
        return new File(gameDir(), "libraries");
    }

    public static File assetsDir() {
        return new File(gameDir(), "assets");
    }

    public static File modsDir(String versionId) {
        if (versionId != null && !versionId.isEmpty()) {
            return new File(new File(versionsDir(), versionId), "mods");
        }
        return new File(gameDir(), "mods");
    }

    // ---------------- 启动次数 / 支持提示 ----------------

    public static int launchCount() {
        return Math.max(0, load().optInt("launch_count", 0));
    }

    public static int supportNext() {
        return Math.max(1, load().optInt("support_popup_next", 10));
    }

    public static boolean supportPopup() {
        return launchCount() >= supportNext();
    }

    public static int bumpLaunchCount() {
        int n = launchCount() + 1;
        JSONObject patch = new JSONObject();
        put(patch, "launch_count", n);
        save(patch);
        return n;
    }

    public static int markSupportSeen() {
        int n = launchCount() + 10;
        JSONObject patch = new JSONObject();
        put(patch, "support_popup_next", n);
        save(patch);
        return n;
    }
}
