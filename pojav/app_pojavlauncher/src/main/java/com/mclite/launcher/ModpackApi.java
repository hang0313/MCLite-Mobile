package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.mclite.mobile.Downloads;
import com.mclite.mobile.ModpackInstaller;

/**
 * C 表里的整合包接口：/api/modpack*。
 *
 * 移植自 PC 版 launcher.py 的 api_modpack_* 与 core/modpack.py：
 * 搜索 / 版本列表 / 已安装 / 安装（后台任务）/ 删除 / 打开目录。
 * 实例目录固定为 Launcher.modpacksDir()/&lt;slug&gt;，和 PC 版一样互不干扰。
 */
public final class ModpackApi implements Api.Module {

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/modpack/search".equals(path)) return search(q);
        if ("/api/modpack/versions".equals(path)) return versions(q);
        if ("/api/modpack/installed".equals(path)) return installed();
        if ("/api/modpack/open".equals(path)) return open(q);
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if ("/api/modpack/install".equals(path)) return install(body);
        if ("/api/modpack/remove".equals(path)) return remove(body);
        if ("/api/modpack/custom/build".equals(path)) return buildCustom(body);
        if ("/api/modpack/import".equals(path)) return importPack(q, raw);
        return null;
    }

    // ------------------------------------------------------------ 查询

    private Object search(Map<String, String> q) throws Exception {
        String query = Api.q(q, "q", "");
        int limit = Modrinth.clampLimit(Api.qi(q, "limit", 20));
        JSONObject r = Modrinth.searchPacks(query, limit);
        JSONObject o = ok();
        o.put("hits", r.optJSONArray("hits"));
        o.put("total_hits", r.optInt("total_hits", 0));
        o.put("total", r.optInt("total", 0));
        o.put("offset", 0);
        o.put("limit", limit);
        return o;
    }

    private Object versions(Map<String, String> q) throws Exception {
        String slug = Api.q(q, "slug", "");
        if (slug.isEmpty()) throw new ApiException("缺少 slug");
        JSONObject o = ok();
        o.put("versions", Modrinth.packVersions(slug));
        return o;
    }

    private Object installed() throws Exception {
        JSONObject o = ok();
        o.put("packs", ModpackInstaller.installedList(Launcher.get().gameDir()));
        return o;
    }

    private Object open(Map<String, String> q) throws Exception {
        String slug = Api.q(q, "slug", "");
        File dir;
        if ("1".equals(Api.q(q, "custom", ""))) {
            dir = ModpackInstaller.customDir(Launcher.get().gameDir());
        } else {
            dir = slug.isEmpty()
                    ? Launcher.get().modpacksDir()
                    : ModpackInstaller.packDir(Launcher.get().gameDir(), slug);
        }
        dir.mkdirs();
        // 手机上的文件管理器不一定能进 App 私有目录，打不开也要把路径给前端显示
        try {
            Launcher.get().platform.openFolder(dir);
        } catch (Exception ignored) { }
        JSONObject o = ok();
        o.put("dir", dir.getAbsolutePath());
        return o;
    }

    // ------------------------------------------------------------ 自定义导出 / 导入

    private Object buildCustom(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少参数");
        List<String> mods = new ArrayList<String>();
        JSONArray arr = body.optJSONArray("mods");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) mods.add(arr.optString(i, ""));
        }
        JSONObject meta = ModpackInstaller.buildCustom(
                Launcher.get().gameDir(),
                body.optString("version", ""),
                body.optString("name", "自定义整合包"),
                body.optString("pack_version", "1.0.0"),
                body.optString("author", ""),
                body.optString("description", ""),
                mods,
                body.optBoolean("include_config", true),
                body.optBoolean("include_options", true),
                body.optBoolean("include_resourcepacks", true),
                body.optBoolean("include_shaderpacks", true),
                body.optBoolean("include_saves", false),
                body.optBoolean("include_game", true),
                body.optString("format", "zip"));
        JSONObject o = ok();
        o.put("pack", meta);
        return o;
    }

    private Object importPack(Map<String, String> q, byte[] raw) throws Exception {
        if (raw == null || raw.length == 0) throw new ApiException("没有收到文件");
        String hint = Api.q(q, "name", "");
        File dir = ModpackInstaller.customDir(Launcher.get().gameDir());
        if (!dir.exists() && !dir.mkdirs()) throw new ApiException("无法创建导出目录");
        File tmp = new File(dir, ".import-" + System.nanoTime() + ".mrpack");
        try {
            FileOutputStream fo = new FileOutputStream(tmp);
            fo.write(raw);
            fo.close();
            JSONObject meta = ModpackInstaller.importCustom(tmp, Launcher.get().gameDir(), hint);
            JSONObject o = ok();
            o.put("pack", meta);
            return o;
        } finally {
            tmp.delete();
        }
    }

    // ------------------------------------------------------------ 安装 / 删除

    private Object install(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少 version 或 slug");
        final String versionId = body.optString("version", "").trim();
        final String slug = body.optString("slug", "").trim();
        if (versionId.isEmpty() || slug.isEmpty()) throw new ApiException("缺少 version 或 slug");

        final String name = body.optString("name", "").trim();
        final String title = name.isEmpty() ? slug : name;
        final String mc = body.optString("mc", "").trim();
        // 任务标题和 PC 版一致：整合包 · 名字 (MC 1.20.1)
        String label = "整合包 · " + title + (mc.isEmpty() ? "" : " (MC " + mc + ")");

        final Launcher launcher = Launcher.get();
        String taskId = launcher.tasks.submit("pack", label, new Tasks.Fn() {
            public JSONObject run(final Tasks.Emitter emit) throws Exception {
                JSONObject meta = ModpackInstaller.install(versionId, launcher.gameDir(), slug,
                        title,
                        new ModpackInstaller.Log() {
                            public void log(String level, String message) {
                                emit.log(level, message);
                            }
                        },
                        new Downloads.Sink() {
                            public void progress(String stage, long done, long total, long speed) {
                                // Downloads 的 total<0 表示「按文件数」，这里翻成正数再转成任务进度
                                long d = done;
                                long t = total;
                                String unit = "bytes";
                                if (t < 0) {
                                    t = -t;
                                    unit = "item";
                                }
                                Double percent = t > 0
                                        ? Double.valueOf(Math.min(100.0, d * 100.0 / t))
                                        : null;
                                emit.progress(cleanStage(stage), d, t, unit, percent);
                            }
                        },
                        new Downloads.Cancel() {
                            public boolean cancelled() {
                                return emit.cancelled();
                            }
                        });
                if (meta == null) throw new Exception("已取消");
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("pack", meta);
                return out;
            }
        });

        JSONObject o = ok();
        o.put("task_id", taskId);
        return o;
    }

    private Object remove(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少 slug");
        String slug = body.optString("slug", "").trim();
        if (slug.isEmpty()) throw new ApiException("缺少 slug");
        ModpackInstaller.remove(Launcher.get().gameDir(), slug);
        return ok();
    }

    // ------------------------------------------------------------ 工具

    /** 去掉 Downloads 加的 "3/40" 尾巴，任务面板里的阶段名才稳定（不会一直刷新）。 */
    static String cleanStage(String stage) {
        if (stage == null || stage.isEmpty()) return "";
        int sp = stage.lastIndexOf(' ');
        if (sp <= 0) return stage;
        String tail = stage.substring(sp + 1);
        int slash = tail.indexOf('/');
        if (slash <= 0 || slash == tail.length() - 1) return stage;
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c != '/' && (c < '0' || c > '9')) return stage;
        }
        return stage.substring(0, sp);
    }

    private static JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }
}
