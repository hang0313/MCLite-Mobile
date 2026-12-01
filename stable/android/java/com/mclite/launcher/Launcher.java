package com.mclite.launcher;

import java.io.File;

/**
 * 全局单例：平台能力 + 数据目录 + 任务队列。
 *
 * 只有它持有 Platform，其他核心类都通过 Launcher.get() 拿目录，
 * 这样同一套后端代码在 Android 和桌面联调环境里都能跑。
 */
public final class Launcher {

    private static volatile Launcher INSTANCE;

    public final Platform platform;
    public final Tasks tasks = new Tasks();

    private Launcher(Platform p) {
        this.platform = p;
    }

    public static void init(Platform p) {
        INSTANCE = new Launcher(p);
        p.dataDir().mkdirs();
    }

    public static Launcher get() {
        Launcher l = INSTANCE;
        if (l == null) throw new IllegalStateException("Launcher 还没初始化");
        return l;
    }

    public static boolean ready() {
        return INSTANCE != null;
    }

    // ---------------- 目录 ----------------

    public File dataDir() {
        return platform.dataDir();
    }

    public File gameDir() {
        return Config.gameDir();
    }

    public File versionsDir() {
        return Config.versionsDir();
    }

    public File librariesDir() {
        return Config.librariesDir();
    }

    public File assetsDir() {
        return Config.assetsDir();
    }

    public File modsDir(String versionId) {
        return Config.modsDir(versionId);
    }

    public File modpacksDir() {
        return new File(gameDir(), "modpacks");
    }

    public File addonsDir() {
        return platform.addonsDir();
    }

    public File downloadsDir() {
        return platform.downloadsDir();
    }

    public File runtimesDir() {
        return new File(dataDir(), "runtimes");
    }

    public File configDir() {
        return dataDir();
    }

    public File accountsFile() {
        return new File(dataDir(), "accounts.json");
    }

    public File skinDir() {
        return new File(dataDir(), "skins");
    }

    /** 确保游戏相关目录存在。 */
    public void ensureDirs() {
        dataDir().mkdirs();
        gameDir().mkdirs();
        versionsDir().mkdirs();
        librariesDir().mkdirs();
        assetsDir().mkdirs();
        new File(gameDir(), "mods").mkdirs();
    }
}
