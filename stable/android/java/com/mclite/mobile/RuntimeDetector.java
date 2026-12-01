package com.mclite.mobile;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * 检测设备上已装的 Java 版运行环境（那些带 LWJGL/EGL 移植层、能真正渲染游戏的启动器）。
 *
 * MCLite 自己只跑得动 JVM，跑不动画面：Java 版要出画面必须有 LWJGL + GLFW + OpenGL→GLES
 * 的移植层，那是几万行 C/Java 的活。所以这里的策略是——MCLite 负责下载、校验、装整合包、
 * 装模组，画面交给设备上已有的运行环境。只要把 .minecraft 目录指到它那里，它就认得我们下的东西。
 *
 * 注意 Android 11+ 的分区存储：即使拿到「所有文件访问」，也写不进别的应用的
 * Android/data/<pkg>/ 目录。所以 FCL（/storage/emulated/0/FCL/.minecraft）这类
 * 放在公共目录的运行环境可用，Pojav 在 Android 10+ 的目录不可写，需要如实告诉用户。
 */
public final class RuntimeDetector {

    private static final String EXT = Environment.getExternalStorageDirectory().getAbsolutePath();

    private static final class Known {
        final String pkg;      // 可能为空：只按目录识别
        final String name;
        final String dir;
        final String home;     // 官网/下载页，未安装时给用户去装

        Known(String pkg, String name, String dir, String home) {
            this.pkg = pkg;
            this.name = name;
            this.dir = dir;
            this.home = home;
        }
    }

    private static Known[] known() {
        return new Known[]{
                new Known("com.movtery.zalithlauncher", "Zalith Launcher",
                        EXT + "/Android/data/com.movtery.zalithlauncher/files/.minecraft",
                        "https://github.com/ZalithLauncher/ZalithLauncher2/releases"),
                new Known("net.kdt.pojavlaunch", "PojavLauncher",
                        EXT + "/Android/data/net.kdt.pojavlaunch/files/.minecraft",
                        "https://github.com/PojavLauncherTeam/PojavLauncher/releases"),
                new Known("net.kdt.pojavlaunch.debug", "PojavLauncher (debug)",
                        EXT + "/Android/data/net.kdt.pojavlaunch.debug/files/.minecraft",
                        "https://github.com/PojavLauncherTeam/PojavLauncher/releases"),
                new Known("org.angelauramc.amethyst", "Amethyst",
                        EXT + "/Android/data/org.angelauramc.amethyst/files/.minecraft",
                        "https://github.com/AngelAuraMC/Amethyst-Android/releases"),
                new Known("org.angelauramc.amethyst.debug", "Amethyst (debug)",
                        EXT + "/Android/data/org.angelauramc.amethyst.debug/files/.minecraft",
                        "https://github.com/AngelAuraMC/Amethyst-Android/releases"),
                new Known("", "澪 Ultimate",
                        EXT + "/MioLauncher/.minecraft",
                        "https://github.com/AllenTodx/MioLauncher"),
                new Known("", "HMCL-PE",
                        EXT + "/HMCLPE/.minecraft",
                        "https://github.com/HMCL-PE/HMCL-PE"),
                new Known("", "PojavLauncher（Android 9 目录）",
                        EXT + "/games/PojavLauncher/.minecraft",
                        "https://github.com/PojavLauncherTeam/PojavLauncher/releases"),
        };
    }

    private RuntimeDetector() {
    }

    /** 已装的版本数量：versions/ 下有几个带 json 的目录。 */
    private static int countVersions(File dir) {
        try {
            File vdir = new File(dir, "versions");
            File[] subs = vdir.listFiles();
            if (subs == null) return 0;
            int n = 0;
            for (File s : subs) {
                if (!s.isDirectory()) continue;
                File[] inner = s.listFiles();
                if (inner == null) continue;
                for (File f : inner) {
                    if (f.getName().endsWith(".json")) {
                        n++;
                        break;
                    }
                }
            }
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 真写一个临时文件再删掉，别信 File.canWrite()。 */
    static boolean writable(File dir) {
        try {
            if (!dir.exists() && !dir.mkdirs()) return false;
            if (!dir.isDirectory()) return false;
            File probe = new File(dir, ".mclite-probe");
            if (probe.exists() && !probe.delete()) return false;
            if (!probe.createNewFile()) return false;
            return probe.delete() || probe.exists();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean installed(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(pkg, 0);
            return pi != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String versionName(Context ctx, String pkg) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(pkg, 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 返回给页面的结构：
     * {
     *   "current": "当前游戏目录", "currentWritable": true,
     *   "sdk": 33,
     *   "runtimes": [ {pkg,name,dir,installed,exists,writable,versions,versionName,home,current} ]
     * }
     */
    public static JSONObject scan(Context ctx, String currentDir, boolean storageOk) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            File cur = new File(currentDir);
            out.put("current", cur.getAbsolutePath());
            out.put("currentWritable", writable(cur));
            out.put("sdk", Build.VERSION.SDK_INT);
            out.put("storageOk", storageOk);

            String curPath = cur.getAbsolutePath();

            for (Known k : known()) {
                File dir = new File(k.dir);
                boolean inst = installed(ctx, k.pkg);
                boolean exists = dir.isDirectory();
                // 没装也没目录的就不必探测，免得乱建目录
                if (!inst && !exists) continue;

                boolean canWrite = exists ? writable(dir) : (inst ? writable(dir) : false);
                JSONObject o = new JSONObject();
                o.put("pkg", k.pkg == null ? "" : k.pkg);
                o.put("name", k.name);
                o.put("dir", dir.getAbsolutePath());
                o.put("installed", inst);
                o.put("exists", exists);
                o.put("writable", canWrite);
                o.put("versions", exists ? countVersions(dir) : 0);
                o.put("versionName", versionName(ctx, k.pkg));
                o.put("home", k.home);
                o.put("current", dir.getAbsolutePath().equals(curPath));
                arr.put(o);
            }
            out.put("runtimes", arr);
        } catch (Throwable t) {
            try {
                out.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 什么都不装时推荐的第一个：FCL 的下载页。 */
    public static String recommendHome() {
        return "";
    }
}
