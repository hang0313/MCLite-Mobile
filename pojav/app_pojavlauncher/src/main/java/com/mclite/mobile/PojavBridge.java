package com.mclite.mobile;

import android.app.Activity;
import android.content.Intent;
import android.content.res.AssetManager;
import android.os.Build;

import com.mclite.launcher.Auth;
import com.mclite.launcher.Config;

import net.kdt.pojavlaunch.LauncherActivity;
import net.kdt.pojavlaunch.MainActivity;
import net.kdt.pojavlaunch.PojavProfile;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.prefs.LauncherPreferences;
import net.kdt.pojavlaunch.value.MinecraftAccount;
import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;
import net.kdt.pojavlaunch.value.launcherprofiles.MinecraftProfile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 混合包桥：把 MCLite 当前版本直接交给 Pojav 的 GameActivity（MainActivity），
 * 跳过 Pojav 自己的版本列表。失败时退回 Pojav LauncherActivity。
 */
public final class PojavBridge {

    private static String sControlPath;

    private PojavBridge() { }

    public static boolean launchGame(Activity act, String versionId) {
        if (versionId == null || versionId.isEmpty()) return false;
        try {
            try {
                com.mclite.launcher.Backup.autoBeforeLaunch();
            } catch (Throwable ignored) { }
            int javaMajor = ensureJava(act, versionId);
            ensureComponents(act);
            String accountName = syncAccount(act, versionId);

            LauncherProfiles.load();
            MinecraftProfile p = new MinecraftProfile();
            p.name = versionId;
            p.lastVersionId = versionId;
            p.gameDir = Tools.DIR_GAME_NEW;
            // 直接绑定到 MCLite 的 JRE，避免 Pojav 在 release 元数据不完整时 autopick 失败
            p.javaDir = Tools.LAUNCHERPROFILES_RTPREFIX + javaMajor;
            // Pojav 的 LWJGL/GLFW 原生库在 APK 的 nativeLibraryDir，不在 JRE/lib；
            // 直接启动 MainActivity 时要把这个目录告诉 JVM，否则 GLFW 初始化失败。
            String nativeDir = act.getApplicationInfo().nativeLibraryDir;
            String jreLib = new File(Tools.DIR_DATA, "files/java/" + javaMajor + "/lib").getAbsolutePath();
            p.javaArgs = "-Djava.library.path=" + nativeDir + ":" + jreLib
                    + " -Dorg.lwjgl.librarypath=" + nativeDir
                    ;

            String key = LauncherProfiles.getFreeProfileKey();
            LauncherProfiles.mainProfileJson.profiles.put(key, p);
            LauncherProfiles.write();
            LauncherPreferences.DEFAULT_PREF.edit()
                    .putString(LauncherPreferences.PREF_KEY_CURRENT_PROFILE, key)
                    .commit();

            Intent i = new Intent();
            i.setClassName(act, "net.kdt.pojavlaunch.MainActivity");
            i.putExtra(MainActivity.INTENT_MINECRAFT_VERSION, versionId);
            // 跨进程竞态兜底：GameActivity 自己会在 onCreate 里先写一次这个 key
            i.putExtra("mclite_profile", key);
            if (accountName != null && !accountName.isEmpty()) {
                i.putExtra("mclite_account", accountName);
            }
            if (sControlPath != null && !sControlPath.isEmpty()) {
                i.putExtra("mclite_control", sControlPath);
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
            try { com.mclite.launcher.Config.bumpLaunchCount(); } catch (Throwable ignored) { }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 启动前确保这个版本需要的 Java 已经由 MCLite 装好（APK 内置 8/17/21）。
     * 否则 Pojav 的 pickRuntime 在只有 17、但目标版本要 21 时会报 autopick 失败。
     */
    private static int ensureJava(Activity act, String versionId) {
        int need = 17;
        try {
            need = com.mclite.launcher.JavaInstall.neededFor(versionId);
            if (need <= 0) need = 17;
            // 手机端只内置 8/17/21；26.x 需要 25，不能跑，按 21 绑定避免 autopick 直接崩
            if (need > 21) need = 21;
            if (com.mclite.mobile.JavaRuntime.isReady(
                    act.getFilesDir(), String.valueOf(need))) return need;
            new AndroidPlatform((com.mclite.mobile.MainActivity) act).javaInstall(need, new com.mclite.launcher.Tasks.Emitter() {
                public void log(String message) { }
                public void log(String level, String message) { }
                public void progress(String stage, long done, long total,
                                     String unit, Double percent) { }
                public void result(JSONObject data) { }
                public boolean cancelled() { return false; }
            });
        } catch (Throwable ignored) { }
        return need;
    }

    /** Pojav 正常首次启动会由 TestStorageActivity 解包 components；这里直接启动 MainActivity，需要补上。 */
    public static void ensureComponents(Activity act) {
        try {
            copyAssetTree(act, "components/lwjgl3",
                    new File(Tools.DIR_GAME_HOME, "lwjgl3"));
            copyAssetTree(act, "components/security",
                    new File(Tools.DIR_DATA, "security"));
            copyAssetTree(act, "components/caciocavallo",
                    new File(Tools.DIR_GAME_HOME, "caciocavallo"));
            copyAssetTree(act, "components/caciocavallo17",
                    new File(Tools.DIR_GAME_HOME, "caciocavallo17"));
            copyAssetTree(act, "components/forge_installer",
                    new File(Tools.DIR_DATA, "forge_installer"));

            copyAssetIfMissing(act, "default.json",
                    new File(Tools.CTRLMAP_PATH, "default.json"));
            // 新布局单独放一个文件并设为默认，避免升级后仍加载旧版 50px 小按键；
            // 用户自己另存的布局不会被覆盖。
            File ctrlDir = new File(Tools.CTRLMAP_PATH);
            File mcliteCtrl = new File(ctrlDir, "mclite-default.json");
            if (!ctrlDir.exists()) ctrlDir.mkdirs();
            copyAsset(act.getAssets(), "default.json", mcliteCtrl);
            sControlPath = mcliteCtrl.getAbsolutePath();
            String curCtrl = LauncherPreferences.DEFAULT_PREF.getString("defaultCtrl", "");
            if (curCtrl.isEmpty() || curCtrl.endsWith("/default.json")
                    || curCtrl.equals(Tools.CTRLDEF_FILE)) {
                LauncherPreferences.DEFAULT_PREF.edit()
                        .putString("defaultCtrl", mcliteCtrl.getAbsolutePath())
                        .commit();
            }
            copyAssetIfMissing(act, "options.txt",
                    new File(Tools.DIR_GAME_NEW, "options.txt"));
            copyAssetIfMissing(act, "launcher_profiles.json",
                    new File(Tools.DIR_GAME_NEW, "launcher_profiles.json"));

            // 部分 Pojav JRE 包里没有 libawt_xawt.so，但 APK 的 nativeLibraryDir 里有；
            // 直接启动 GameActivity 时补进 JRE lib，避免 AWT/GLFW 初始化失败。
            File nativeDir = new File(act.getApplicationInfo().nativeLibraryDir);
            File[] jreDirs = new File(act.getFilesDir(), "java").listFiles();
            if (jreDirs != null) {
                for (File jre : jreDirs) {
                    if (!jre.isDirectory()) continue;
                    File lib = new File(jre, "lib");
                    copyNativeIfMissing(new File(nativeDir, "libawt_xawt.so"),
                            new File(lib, "libawt_xawt.so"));
                    copyNativeIfMissing(new File(nativeDir, "libpojavexec_awt.so"),
                            new File(lib, "libpojavexec_awt.so"));
                }
            }

            ensureJavaReleases(act);
        } catch (Throwable ignored) { }
    }

    /**
     * MCLite 解压出来的 JRE 不一定带 Pojav 需要的 release 元数据；
     * Pojav 的 MultiRTUtils 解析不到 JAVA_VERSION 就会报 "Failed to autopick runtime!"。
     */
    private static void ensureJavaReleases(Activity act) {
        try {
            File root = new File(act.getFilesDir(), "java");
            File[] dirs = root.listFiles();
            if (dirs == null) return;
            String arch = "aarch64";
            String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
            if (abi.startsWith("arm64")) arch = "aarch64";
            else if (abi.startsWith("armeabi")) arch = "arm";
            else if (abi.startsWith("x86_64")) arch = "x86_64";
            else if (abi.startsWith("x86")) arch = "x86";

            for (File dir : dirs) {
                if (!dir.isDirectory()) continue;
                String name = dir.getName();
                int major = 0;
                try { major = Integer.parseInt(name.replaceAll("[^0-9].*$", "")); }
                catch (Throwable ignored) { }
                if (major <= 0) continue;
                File release = new File(dir, "release");
                String content = "";
                try { if (release.isFile()) content = Tools.read(release.getAbsolutePath()); }
                catch (Throwable ignored) { }
                boolean needVersion = !content.contains("JAVA_VERSION=");
                boolean needArch = !content.contains("OS_ARCH=");
                if (!needVersion && !needArch) continue;
                StringBuilder sb = new StringBuilder(content);
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                if (needVersion) sb.append("JAVA_VERSION=\"").append(major).append("\"\n");
                if (needArch) sb.append("OS_ARCH=\"").append(arch).append("\"\n");
                java.io.FileOutputStream out = new java.io.FileOutputStream(release);
                try { out.write(sb.toString().getBytes("UTF-8")); }
                finally { out.close(); }
            }
        } catch (Throwable ignored) { }
    }

    private static void copyNativeIfMissing(File src, File dst) {
        try {
            if (!src.isFile() || (dst.isFile() && dst.length() > 0)) return;
            if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            try {
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            dst.setExecutable(true, false);
        } catch (Throwable ignored) { }
    }

    private static void copyAssetIfMissing(Activity act, String asset, File dst) throws IOException {
        if (dst.isFile() && dst.length() > 0) return;
        copyAsset(act.getAssets(), asset, dst);
    }

    private static void copyAssetTree(Activity act, String assetDir, File dstDir) throws IOException {
        AssetManager am = act.getAssets();
        String[] names = am.list(assetDir);
        if (names == null || names.length == 0) return;
        if (!dstDir.exists() && !dstDir.mkdirs()) return;
        for (String name : names) {
            String child = assetDir + "/" + name;
            String[] sub = am.list(child);
            File out = new File(dstDir, name);
            if (sub != null && sub.length > 0) copyAssetTree(act, child, out);
            else if (!out.isFile() || out.length() == 0) copyAsset(am, child, out);
        }
    }

    private static void copyAsset(AssetManager am, String asset, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        InputStream in = am.open(asset);
        try {
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    private static String syncAccount(Activity act, String versionId) {
        try {
            String id = Config.load().optString("last_account", "");
            JSONObject a = id.isEmpty() ? null : Auth.getAccount(id);
            if (a == null) {
                org.json.JSONArray list = Auth.listAccounts();
                if (list.length() > 0) a = list.optJSONObject(0);
            }
            if (a == null) return null;

            String name = a.optString("name", "Player");
            name = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            if (name.isEmpty()) name = "Player";

            MinecraftAccount pa = new MinecraftAccount();
            pa.username = name;
            pa.profileId = a.optString("uuid", "00000000-0000-0000-0000-000000000000");
            pa.accessToken = "0";
            pa.clientToken = "0";
            pa.isMicrosoft = false;
            pa.selectedVersion = versionId;
            pa.save();
            PojavProfile.setCurrentProfile(act, name);
            return name;
        } catch (Throwable ignored) { }
        return null;
    }

    public static void openLauncher(Activity act) {
        try {
            Intent i = new Intent(act, LauncherActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable ignored) { }
    }
}
