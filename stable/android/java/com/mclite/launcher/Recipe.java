package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 环境配方：版本 + 加载器 + 模组列表，朋友可一键复刻。 */
public final class Recipe {

    private Recipe() { }

    private static JSONObject versionJson(String vid) {
        try {
            File f = new File(new File(Config.versionsDir(), vid), vid + ".json");
            if (f.isFile()) return new JSONObject(Util.readText(f));
        } catch (Throwable ignored) { }
        return new JSONObject();
    }

    private static String detectLoader(String vid, JSONObject data) {
        String low = vid.toLowerCase();
        JSONArray libs = data.optJSONArray("libraries");
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject l = libs.optJSONObject(i);
                if (l != null) low += " " + l.optString("name", "").toLowerCase();
            }
        }
        if (low.contains("fabric-loader") || low.contains("net.fabricmc:fabric-loader")) return "fabric";
        if (low.contains("neoforge")) return "neoforge";
        if (low.contains("forge")) return "forge";
        if (low.contains("optifine")) return "optifine";
        return "vanilla";
    }

    private static String baseVersion(String vid, JSONObject data) {
        String inherit = data.optString("inheritsFrom", "").trim();
        if (!inherit.isEmpty()) return inherit;
        Matcher m = Pattern.compile("(1\\.\\d+(?:\\.\\d+)?)").matcher(vid);
        if (m.find()) return m.group(1);
        return vid;
    }

    public static JSONObject exportEnv(String versionId) {
        JSONObject out = new JSONObject();
        try {
            String vid = versionId == null ? "" : versionId.trim();
            if (vid.isEmpty()) vid = Config.load().optString("last_version", "");
            if (vid.isEmpty()) throw new Exception("还没有选择版本");
            File vf = new File(new File(Config.versionsDir(), vid), vid + ".json");
            if (!vf.isFile()) throw new Exception("版本 " + vid + " 未安装");
            JSONObject data = versionJson(vid);
            String loader = detectLoader(vid, data);
            JSONArray mods = new JSONArray();
            List<JSONObject> list = ModScanner.scan(vid);
            for (JSONObject m : list) {
                JSONObject x = new JSONObject();
                x.put("name", m.optString("name", m.optString("file", "")));
                x.put("file", m.optString("file", ""));
                x.put("id", m.optString("id", ""));
                x.put("version", m.optString("version", ""));
                x.put("enabled", m.optBoolean("enabled", true));
                mods.put(x);
            }
            JSONObject r = new JSONObject();
            r.put("format", "mclite-env");
            r.put("formatVersion", 1);
            r.put("created", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date()));
            r.put("name", baseVersion(vid, data) + " · " + loader);
            r.put("versionId", vid);
            r.put("gameVersion", baseVersion(vid, data));
            r.put("loader", loader);
            r.put("loaderVersion", "");
            r.put("memory", Config.load().optInt("memory", 4096));
            r.put("mods", mods);
            r.put("note", "导入方需要先安装对应的 Minecraft 版本；自动下载只支持带 Modrinth project id 的模组。");
            String text;
            try { text = r.toString(2); } catch (Throwable t) { text = r.toString(); }
            out.put("ok", true);
            out.put("recipe", r);
            out.put("text", text);
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", String.valueOf(t.getMessage())); }
            catch (Throwable ignored) { }
        }
        return out;
    }

    public static JSONObject importEnv(JSONObject recipe, String targetVersion) {
        JSONObject out = new JSONObject();
        try {
            if (recipe == null || !"mclite-env".equals(recipe.optString("format"))) {
                throw new Exception("不是 MCLite 环境配方");
            }
            String game = recipe.optString("gameVersion", "").trim();
            String target = targetVersion == null ? "" : targetVersion.trim();
            if (target.isEmpty()) target = game;
            if (target.isEmpty()) throw new Exception("配方里没有游戏版本");
            File vf = new File(new File(Config.versionsDir(), target), target + ".json");
            if (!vf.isFile()) throw new Exception("请先安装 Minecraft " + target + "，再导入这个配方");
            String loader = recipe.optString("loader", "vanilla").toLowerCase();
            JSONArray mods = recipe.optJSONArray("mods");
            JSONArray installed = new JSONArray();
            JSONArray skipped = new JSONArray();
            if (mods != null) {
                for (int i = 0; i < mods.length(); i++) {
                    JSONObject m = mods.optJSONObject(i);
                    if (m == null) continue;
                    String project = m.optString("id", "").trim();
                    if (project.isEmpty()) {
                        JSONObject s = new JSONObject();
                        s.put("name", m.optString("name", m.optString("file", "")));
                        s.put("reason", "没有 Modrinth ID");
                        skipped.put(s);
                        continue;
                    }
                    try {
                        JSONObject r = Modrinth.installMod(target, project, loader);
                        JSONObject x = new JSONObject();
                        x.put("name", m.optString("name", r.optString("name", project)));
                        x.put("file", r.optString("file", ""));
                        installed.put(x);
                    } catch (Throwable t) {
                        JSONObject s = new JSONObject();
                        s.put("name", m.optString("name", project));
                        s.put("reason", String.valueOf(t.getMessage()));
                        skipped.put(s);
                    }
                }
            }
            out.put("ok", true);
            out.put("target", target);
            out.put("loader", loader);
            out.put("installed", installed);
            out.put("skipped", skipped);
            out.put("message", "已安装 " + installed.length() + " 个模组，跳过 " + skipped.length() + " 个");
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", String.valueOf(t.getMessage())); }
            catch (Throwable ignored) { }
        }
        return out;
    }
}
