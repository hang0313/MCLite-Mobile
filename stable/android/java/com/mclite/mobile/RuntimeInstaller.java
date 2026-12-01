package com.mclite.mobile;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * 运行环境安装入口（按最新要求不再下载 FCL，仅保留错误提示）。
 *
 * 为什么是 FCL 而不是 Pojav：Android 11 起分区存储，别的应用写不进 Pojav 的
 * Android/data 目录，而 FCL 把 .minecraft 放在 /storage/emulated/0/FCL，MCLite 能写。
 *
 * 安装这一步没法静默：Android 要求用户点确认，而且「安装未知应用」得先授权。
 * 所以流程是：下到私有目录 → 用自带 ContentProvider 以 content:// 交给系统安装器。
 */
public final class RuntimeInstaller {

    private RuntimeInstaller() {
    }

    public static File apkDir(Context ctx) {
        File dir = new File(ctx.getExternalFilesDir(null), "apk");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /** 按设备主 ABI 挑资产名里的架构后缀。 */
    private static String abiSuffix() {
        String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
        if (abi.startsWith("arm64")) return "arm64-v8a";
        if (abi.startsWith("armeabi")) return "armeabi-v7a";
        if (abi.equals("x86_64")) return "x86_64";
        if (abi.equals("x86")) return "x86";
        return "all";
    }

    /**
     * 查最新版并挑好要下的包。
     * 返回 {ok, version, name, url, size, sha256, abi, installed, error}
     */
    public static JSONObject plan(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            out.put("abi", abiSuffix());
            out.put("ok", false);
            out.put("error", "本启动器不代下第三方运行环境；Java 运行时请在设置页安装（走自建镜像）");
        } catch (Exception ignored) { }
        return out;
    }

    /**
     * 下载 apk 到私有目录。已下完且大小对得上就跳过（断点续传交给 Downloads 的 .part）。
     */
    public static File download(Context ctx, JSONObject plan, Downloads.Sink sink,
                                Downloads.Cancel cancel) throws Exception {
        String name = plan.optString("name", "fcl.apk");
        String url = plan.optString("url", "");
        long size = plan.optLong("size", 0);
        String sha = plan.optString("sha256", "");
        if (url.isEmpty()) throw new Exception("没有下载地址");

        File dest = new File(apkDir(ctx), name);
        if (dest.isFile() && (size <= 0 || dest.length() == size)) return dest;

        Downloads.single(url, dest, size, "下载运行环境", sink, cancel);

        if (size > 0 && dest.length() != size) {
            throw new Exception("下载不完整：" + dest.length() + " / " + size);
        }
        if (!sha.isEmpty()) {
            String got = JavaRuntime.sha256(dest);
            if (!sha.equalsIgnoreCase(got)) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
                throw new Exception("SHA256 校验不通过，已删掉，请重试");
            }
        }
        return dest;
    }

    /** 有没有「安装未知应用」的权限。 */
    public static boolean canInstall(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                return ctx.getPackageManager().canRequestPackageInstalls();
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 跳去给本应用开「安装未知应用」。 */
    public static void openInstallSettings(Context ctx) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            i.setData(Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Settings.ACTION_SECURITY_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } catch (Throwable ignored) { }
        }
    }

    /** 拉起系统安装器。返回空串表示已拉起。 */
    public static String install(Context ctx, File apk) {
        try {
            if (apk == null || !apk.isFile()) return "apk 文件不在了";
            if (!canInstall(ctx)) {
                openInstallSettings(ctx);
                return "已打开「安装未知应用」设置，允许后回来再点一次安装";
            }
            Uri uri = AddonProvider.uriFor(apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(i);
            return "";
        } catch (Throwable t) {
            return "拉不起安装器：" + t;
        }
    }
}
