package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 崩溃急救：读日志，返回可执行修复。和 PC 版 core/doctor.py 对齐。 */
public final class Doctor {

    private Doctor() { }

    private static String tail(File f) {
        if (f == null || !f.isFile()) return "";
        try {
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                long len = raf.length();
                long start = Math.max(0, len - 600000);
                raf.seek(start);
                byte[] buf = new byte[(int) (len - start)];
                raf.readFully(buf);
                return new String(buf, "UTF-8");
            } finally {
                raf.close();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    private static File latestLog() {
        File game = Config.gameDir();
        List<File> files = new ArrayList<File>();
        File logs = new File(game, "logs");
        File latest = new File(logs, "latest.log");
        File debug = new File(logs, "debug.log");
        if (latest.isFile()) files.add(latest);
        if (debug.isFile()) files.add(debug);
        File crash = new File(game, "crash-reports");
        File[] list = crash.listFiles();
        if (list != null) {
            for (File f : list) if (f.isFile() && f.getName().startsWith("crash-")) files.add(f);
        }
        if (files.isEmpty()) return null;
        Collections.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return files.get(0);
    }

    private static List<JSONObject> duplicateMods(String version) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        try {
            List<JSONObject> mods = ModScanner.scan(version);
            Map<String, List<JSONObject>> groups = new HashMap<String, List<JSONObject>>();
            for (JSONObject m : mods) {
                if (!m.optBoolean("enabled", true)) continue;
                String key = m.optString("id", "");
                if (key.isEmpty()) {
                    key = m.optString("name", "").replaceAll("[-_ ]?\\d[\\w.\\-+]*$", "");
                }
                key = key.toLowerCase();
                if (key.isEmpty()) continue;
                if (!groups.containsKey(key)) groups.put(key, new ArrayList<JSONObject>());
                groups.get(key).add(m);
            }
            for (Map.Entry<String, List<JSONObject>> e : groups.entrySet()) {
                if (e.getValue().size() < 2) continue;
                JSONObject item = new JSONObject();
                item.put("key", e.getKey());
                JSONArray arr = new JSONArray();
                for (JSONObject m : e.getValue()) arr.put(m.optString("file", ""));
                item.put("files", arr);
                out.add(item);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private static JSONArray snippet(String text, String needle) {
        JSONArray arr = new JSONArray();
        if (text == null || text.isEmpty()) return arr;
        String[] lines = text.split("\\r?\\n");
        String lowNeedle = needle == null ? "" : needle.toLowerCase();
        for (int i = 0; i < lines.length; i++) {
            if (lowNeedle.isEmpty() || lines[i].toLowerCase().contains(lowNeedle)) {
                for (int j = Math.max(0, i - 2); j < Math.min(lines.length, i + 3); j++) {
                    try { arr.put(lines[j]); } catch (Throwable ignored) { }
                }
                break;
            }
        }
        return arr;
    }

    private static JSONObject issue(String id, String severity, String title, String detail,
                                    String action, Object value, String label, JSONArray snip) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("severity", severity);
            o.put("title", title);
            o.put("detail", detail);
            o.put("snippet", snip == null ? new JSONArray() : snip);
            if (action != null) {
                JSONObject fix = new JSONObject();
                fix.put("action", action);
                if (value != null) fix.put("value", value);
                fix.put("label", label);
                o.put("fix", fix);
            }
            o.put("files", new JSONArray());
        } catch (Throwable ignored) { }
        return o;
    }

    public static JSONObject scan(String version) {
        JSONObject out = new JSONObject();
        try {
            File log = latestLog();
            String text = tail(log);
            String low = text.toLowerCase();
            List<JSONObject> mods = new ArrayList<JSONObject>();
            try { mods = ModScanner.scan(version); } catch (Throwable ignored) { }
            int enabled = 0;
            for (JSONObject m : mods) if (m.optBoolean("enabled", true)) enabled++;
            int mem = Config.load().optInt("memory", 4096);
            JSONObject latestSnap = null;
            JSONArray snaps = Backup.list().optJSONArray("snapshots");
            if (snaps != null && snaps.length() > 0) latestSnap = snaps.optJSONObject(0);

            JSONArray issues = new JSONArray();
            JSONObject restoreFix = null;
            if (latestSnap != null) {
                restoreFix = new JSONObject();
                restoreFix.put("action", "restore");
                restoreFix.put("value", latestSnap.optString("id"));
                restoreFix.put("label", "回到上一份存档快照");
            }

            if (low.contains("outofmemoryerror") || low.contains("java heap space")) {
                int target = Math.min(16384, Math.max(4096, mem * 2));
                issues.put(issue("oom", "error", "内存不够，游戏被 Java 杀掉了",
                        "日志里有 OutOfMemoryError。当前分配 " + mem + " MB，建议先调到 " + target
                                + " MB；如果还炸，再检查模组是否吃内存。",
                        "memory", target, "内存调到 " + target + " MB",
                        snippet(text, "OutOfMemoryError")));
            }
            if (low.contains("unsupportedclassversionerror") || low.contains("classformaterror")) {
                issues.put(issue("java_version", "error", "Java 版本不对",
                        "游戏或某个模组要求的 Java 版本和当前不一致。1.8.9 用 Java 8，1.17+ 用 Java 17/21。",
                        null, null, null, snippet(text, "UnsupportedClassVersionError")));
            }
            for (JSONObject d : duplicateMods(version)) {
                JSONArray files = d.optJSONArray("files");
                if (files == null || files.length() < 2) continue;
                JSONArray rest = new JSONArray();
                for (int i = 1; i < files.length(); i++) rest.put(files.optString(i));
                JSONObject it = issue("duplicate_" + d.optString("key"), "warning",
                        "同一个模组装了两份：" + d.optString("key"),
                        "重复模组很容易让 Mixin / 注册表炸掉。建议只保留一个版本，其余禁用。",
                        "disable_many", rest, "禁用多余的 " + rest.length() + " 个",
                        new JSONArray());
                it.put("files", files);
                issues.put(it);
            }
            if (low.contains("net/fabricmc/api") || (low.contains("fabric-api") && low.contains("noclassdeffounderror"))) {
                issues.put(issue("fabric_api", "error", "缺少 Fabric API",
                        "模组在找 net.fabricmc.api，但 mods 目录里没有 Fabric API。去 Modrinth 下载对应游戏版本的 Fabric API。",
                        "open_url", "https://modrinth.com/mod/fabric-api", "打开 Fabric API 下载页",
                        new JSONArray()));
            }
            Matcher m = Pattern.compile("(?:Mod File|Suspected Mod)\\s*[:\\-]?\\s*([^\\r\\n]+\\.jar)",
                    Pattern.CASE_INSENSITIVE).matcher(text);
            String suspect = m.find() ? m.group(1).trim() : "";
            String suspectName = suspect.isEmpty() ? "" : new File(suspect.replace("\\", "/")).getName();
            if (!suspectName.isEmpty() && (low.contains("mixin") || low.contains("noclassdeffounderror")
                    || low.contains("nosuchmethoderror"))) {
                issues.put(issue("suspect_mod", "error", "疑似模组冲突：" + suspectName,
                        "崩溃堆栈指向这个模组。可以先禁用它再启动；如果游戏正常，再逐个排查它的依赖。",
                        "disable", suspectName, "禁用 " + suspectName, snippet(text, suspectName)));
            }
            if (low.contains("mixin") && (low.contains("apply failed") || low.contains("mixintransformererror"))) {
                issues.put(issue("mixin", "error", "Mixin 注入失败",
                        "通常是模组版本和游戏/加载器不匹配，或两个模组改了同一个类。先禁用最近加的模组，再检查加载器版本。",
                        null, null, null, snippet(text, "mixin")));
            }
            if (low.contains("glfw error") || low.contains("failed to create window")
                    || (low.contains("opengl") && low.contains("error"))) {
                issues.put(issue("graphics", "warning", "图形 / GLFW 初始化失败",
                        "不一定是模组问题。更新显卡驱动；双显卡设备强制独显；或换渲染方式再试。",
                        null, null, null, snippet(text, "GLFW")));
            }
            if (low.contains("zip end header not found") || low.contains("not a valid mod file")
                    || low.contains("invalid mod file")) {
                issues.put(issue("corrupt_jar", "error", "有模组 jar 损坏 / 下载不完整",
                        "某个 .jar 不是完整 zip。删掉最近下载的模组重新下载，或用启动自检补齐版本文件。",
                        "open_mods", null, "打开 mods 目录", new JSONArray()));
            }
            if (issues.length() == 0 && !text.isEmpty()
                    && (low.contains("crash") || low.contains("exception") || low.contains("error"))) {
                JSONObject it = issue("generic_crash", "warning", "游戏异常退出",
                        "日志里有报错，但没有命中已知规则。可以先回到上一份存档快照，再禁用最近新增的模组。",
                        null, null, null, snippet(text, "Exception"));
                if (restoreFix != null) it.put("fix", restoreFix);
                issues.put(it);
            }
            if (issues.length() > 0 && restoreFix != null
                    && !"restore".equals(issues.optJSONObject(0).optJSONObject("fix") == null ? ""
                    : issues.optJSONObject(0).optJSONObject("fix").optString("action"))) {
                issues.put(issue("restore", "info", "先保住存档",
                        "不管是什么原因，先把世界回滚到上一份快照，再排查模组/Java，至少不会丢进度。",
                        "restore", latestSnap.optString("id"), "回到上一份存档快照", new JSONArray()));
            }

            StringBuilder report = new StringBuilder();
            if (log != null) report.append("日志：").append(log.getAbsolutePath()).append('\n');
            report.append("版本：").append(version == null || version.isEmpty() ? "未指定" : version).append('\n');
            report.append("内存：").append(mem).append(" MB\n");
            report.append("模组：").append(mods.size()).append(" 个（启用 ").append(enabled).append("）\n");
            if (latestSnap != null) report.append("最近快照：").append(latestSnap.optString("createdText")).append('\n');
            for (int i = 0; i < issues.length(); i++) {
                JSONObject it = issues.optJSONObject(i);
                if (it == null) continue;
                report.append("[").append(it.optString("severity")).append("] ")
                        .append(it.optString("title")).append("：").append(it.optString("detail")).append('\n');
            }
            String[] lines = text.split("\\r?\\n");
            if (lines.length > 0) {
                report.append("\n日志末尾：\n");
                for (int i = Math.max(0, lines.length - 30); i < lines.length; i++) {
                    report.append(lines[i]).append('\n');
                }
            }
            out.put("ok", true);
            out.put("source", log == null ? "" : log.getName());
            out.put("logPath", log == null ? "" : log.getAbsolutePath());
            out.put("logTime", log == null ? "" : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                    java.util.Locale.CHINA).format(new java.util.Date(log.lastModified())));
            out.put("memory", mem);
            out.put("mods", mods.size());
            out.put("modsEnabled", enabled);
            out.put("latestSnapshot", latestSnap == null ? JSONObject.NULL : latestSnap);
            out.put("issues", issues);
            out.put("summary", issues.length() == 0 ? "没有发现明显的崩溃原因" : "发现 " + issues.length() + " 个问题");
            out.put("report", report.toString());
            out.put("hasCrash", !text.isEmpty() && (low.contains("crash") || low.contains("exception") || low.contains("error")));
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return out;
    }

    public static JSONObject apply(JSONObject body) {
        JSONObject out = new JSONObject();
        try {
            String action = body.optString("action", "");
            String version = body.optString("version", "");
            Object value = body.opt("value");
            if ("memory".equals(action)) {
                int target = Math.max(1024, Math.min(32768, body.optInt("value", 4096)));
                JSONObject patch = new JSONObject();
                patch.put("memory", target);
                Config.save(patch);
                out.put("ok", true);
                out.put("message", "内存已调到 " + target + " MB，下次启动生效");
                out.put("memory", target);
                return out;
            }
            if ("restore".equals(action)) {
                String id = value == null ? "" : String.valueOf(value);
                if (id.isEmpty()) {
                    JSONArray snaps = Backup.list().optJSONArray("snapshots");
                    if (snaps != null && snaps.length() > 0) id = snaps.optJSONObject(0).optString("id");
                }
                JSONObject r = Backup.restore(id);
                if (!r.optBoolean("ok", false)) throw new Exception(r.optString("error", "恢复失败"));
                return r;
            }
            if ("disable".equals(action) || "disable_many".equals(action)) {
                File dir = Config.modsDir(version.isEmpty() ? null : version);
                JSONArray names;
                if (value instanceof JSONArray) names = (JSONArray) value;
                else {
                    names = new JSONArray();
                    if (value != null) names.put(String.valueOf(value));
                }
                int n = 0;
                for (int i = 0; i < names.length(); i++) {
                    String name = new File(names.optString(i)).getName();
                    File f = new File(dir, name);
                    if (!f.isFile() || name.endsWith(".disabled")) continue;
                    File target = new File(dir, name + ".disabled");
                    if (f.renameTo(target)) n++;
                }
                out.put("ok", true);
                out.put("message", "已禁用 " + n + " 个模组");
                return out;
            }
            if ("open_url".equals(action)) {
                Launcher.get().platform.openUrl(String.valueOf(value));
                out.put("ok", true);
                return out;
            }
            if ("open_mods".equals(action)) {
                Launcher.get().platform.openFolder(Config.modsDir(version.isEmpty() ? null : version));
                out.put("ok", true);
                return out;
            }
            if ("open_log".equals(action)) {
                File log = latestLog();
                if (log != null) Launcher.get().platform.openFile(log, "text/plain");
                out.put("ok", true);
                return out;
            }
            throw new Exception("未知修复动作：" + action);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Throwable ignored) { }
        }
        return out;
    }

    public static JSONObject exportReport(String report) {
        JSONObject out = new JSONObject();
        try {
            File dir = new File(Launcher.get().dataDir(), "doctor");
            if (!dir.isDirectory()) dir.mkdirs();
            String name = "MCLite-急救报告-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
                    java.util.Locale.CHINA).format(new java.util.Date()) + ".md";
            File f = new File(dir, name);
            Util.writeText(f, report == null ? "" : report);
            out.put("ok", true);
            out.put("path", f.getAbsolutePath());
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", String.valueOf(t.getMessage())); }
            catch (Throwable ignored) { }
        }
        return out;
    }
}
