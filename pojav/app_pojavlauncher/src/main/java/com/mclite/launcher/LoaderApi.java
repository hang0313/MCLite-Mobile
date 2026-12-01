package com.mclite.launcher;

import android.app.Activity;
import android.content.Intent;

import net.kdt.pojavlaunch.JavaGUILauncherActivity;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.modloaders.ForgeUtils;
import net.kdt.pojavlaunch.modloaders.OFDownloadPageScraper;
import net.kdt.pojavlaunch.modloaders.OptiFineUtils;
import net.kdt.pojavlaunch.utils.DownloadUtils;

import com.mclite.mobile.AndroidPlatform;
import com.mclite.mobile.PojavBridge;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Forge / NeoForge / OptiFine 下载 + 系统安装器。
 * Fabric 由 MojangApi / FabricInstaller 处理。
 */
public final class LoaderApi implements Api.Module {

    public Object get(String path, Map<String, String> q) throws Exception {
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if (!"/api/loader/install".equals(path)) return null;
        JSONObject b = body == null ? new JSONObject() : body;
        String mc = b.optString("version", "").trim();
        String loader = b.optString("loader", "").trim().toLowerCase();
        if (mc.isEmpty()) throw new ApiException("缺少游戏版本");
        if (!(Launcher.get().platform instanceof AndroidPlatform)) {
            throw new ApiException("当前环境不能运行安装器");
        }
        Activity act = ((AndroidPlatform) Launcher.get().platform).activity();
        if (act == null) throw new ApiException("启动器页面未就绪");
        PojavBridge.ensureComponents(act);

        String message;
        if ("forge".equals(loader)) {
            message = installForge(act, mc);
        } else if ("neoforge".equals(loader)) {
            message = installNeoForge(act, mc);
        } else if ("optifine".equals(loader)) {
            message = installOptiFine(act, mc);
        } else {
            throw new ApiException("未知加载器：" + loader);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("message", message);
        return o;
    }

    private static String installForge(Activity act, String mc) throws Exception {
        List<String> versions = ForgeUtils.downloadForgeVersions();
        if (versions == null || versions.isEmpty()) throw new ApiException("Forge 版本列表获取失败");
        String picked = null;
        for (String v : versions) {
            if (v != null && v.startsWith(mc + "-")) picked = v;
        }
        if (picked == null) throw new ApiException("Forge 没有适配 " + mc + " 的版本");
        String url = ForgeUtils.getInstallerUrl(picked);
        File jar = new File(Tools.DIR_CACHE, "forge-installer-" + picked + ".jar");
        DownloadUtils.downloadFile(url, jar);
        Intent i = new Intent(act, JavaGUILauncherActivity.class);
        ForgeUtils.addAutoInstallArgs(i, jar, true);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        act.startActivity(i);
        return "Forge " + picked + " 安装器已打开";
    }

    private static String installNeoForge(Activity act, String mc) throws Exception {
        String prefix = mc.startsWith("1.") ? mc.substring(2) + "." : mc + ".";
        String xml = readText("https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml");
        Matcher m = Pattern.compile("<version>([^<]+)</version>").matcher(xml);
        String picked = null;
        while (m.find()) {
            String v = m.group(1).trim();
            if (v.startsWith(prefix) && !v.contains("beta")) picked = v;
        }
        if (picked == null) throw new ApiException("NeoForge 没有适配 " + mc + " 的版本");
        String url = "https://maven.neoforged.net/releases/net/neoforged/neoforge/"
                + picked + "/neoforge-" + picked + "-installer.jar";
        File jar = new File(Tools.DIR_CACHE, "neoforge-installer-" + picked + ".jar");
        DownloadUtils.downloadFile(url, jar);
        Intent i = new Intent(act, JavaGUILauncherActivity.class);
        // NeoForge 安装器本身支持 --installClient；Pojav 的 agent 只用于 Forge/OptiFine
        i.putExtra("javaArgs", "-jar " + jar.getAbsolutePath() + " --installClient");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        act.startActivity(i);
        return "NeoForge " + picked + " 安装器已打开";
    }

    private static String installOptiFine(Activity act, String mc) throws Exception {
        OptiFineUtils.OptiFineVersions all = OptiFineUtils.downloadOptiFineVersions();
        if (all == null || all.minecraftVersions == null) throw new ApiException("OptiFine 版本列表获取失败");
        int idx = all.minecraftVersions.indexOf(mc);
        if (idx < 0) throw new ApiException("OptiFine 没有适配 " + mc + " 的版本");
        List<OptiFineUtils.OptiFineVersion> list = all.optifineVersions.get(idx);
        if (list == null || list.isEmpty()) throw new ApiException("OptiFine 没有可下载文件");
        OptiFineUtils.OptiFineVersion of = list.get(list.size() - 1);
        String jarUrl = OFDownloadPageScraper.run(of.downloadUrl);
        if (jarUrl == null) throw new ApiException("OptiFine 下载地址解析失败");
        File jar = new File(Tools.DIR_CACHE, "optifine-installer-" + of.versionName + ".jar");
        DownloadUtils.downloadFile(jarUrl, jar);
        Intent i = new Intent(act, JavaGUILauncherActivity.class);
        OptiFineUtils.addAutoInstallArgs(i, jar);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        act.startActivity(i);
        return "OptiFine " + of.versionName + " 安装器已打开";
    }

    private static String readText(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "MCLite");
        try {
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }
}
