package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 转换器接口：POST /api/convert、GET /api/convert/download、POST /api/bedrock/save-converted。
 *
 * 产物放在内存表里而不是立刻落盘：
 * - 用户可能只是下载看看，没必要占存储；
 * - 真正「送入基岩版目录」时前端再调 save-converted，这时才写 addons/。
 * 令牌 1 小时过期，命中一次也不删（前端可能同时点下载和保存）。
 */
public final class ConvertApi implements Api.Module {

    /** 和 PC 版 launcher.py api_convert 一致：100 字节以下视为坏文件，200MB 以上要求拆分。 */
    private static final int MIN_BYTES = 100;
    private static final int MAX_BYTES = 200 * 1024 * 1024;
    private static final long TTL_MS = 3600L * 1000L;

    private static final LinkedHashMap<String, Item> KEEP = new LinkedHashMap<String, Item>();
    private static final Object LOCK = new Object();

    private static final class Item {
        final byte[] data;
        final String name;
        final long time;

        Item(byte[] data, String name, long time) {
            this.data = data;
            this.name = name;
            this.time = time;
        }
    }

    /** 由 ApiBootstrap 注册（new ConvertApi()）。 */

    // ============================================================
    //  路由
    // ============================================================

    @Override
    public Object get(String path, Map<String, String> q) throws Exception {
        if (path.equals("/api/convert/download")) {
            String token = Api.q(q, "token", "");
            Item it = peek(token);
            if (it == null) throw new ApiException("文件已过期，请重新转换");
            // HttpServer 不支持自定义响应头，文件名由前端自己处理，这里只给二进制
            return new Api.Bytes(it.data, "application/octet-stream");
        }
        if (path.equals("/api/convert/open")) {
            return openDir(Api.q(q, "dir", ""));
        }
        return null;
    }

    @Override
    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if (path.equals("/api/convert")) return convert(raw, headers);
        if (path.equals("/api/bedrock/save-converted")) {
            return saveConverted(body == null ? new JSONObject() : body);
        }
        return null;
    }

    // ============================================================
    //  POST /api/convert
    // ============================================================

    private Object convert(byte[] raw, Map<String, String> headers) throws Exception {
        String filename = header(headers, "x-filename");
        if (filename.isEmpty()) filename = "upload.jar";
        filename = Util.urlDecodePath(filename);

        String direction = header(headers, "x-direction").trim().toLowerCase(Locale.ROOT);
        if (direction.isEmpty()) direction = "auto";

        byte[] data = raw == null ? new byte[0] : raw;
        if (data.length < MIN_BYTES) throw new ApiException("文件为空或损坏");
        if (data.length > MAX_BYTES) throw new ApiException("文件超过 200 MB，请拆分后重试");

        // 前端已按扩展名猜过一次方向，这里再兜一次底（PC 版同逻辑）
        if (direction.equals("auto")) {
            String low = filename.toLowerCase(Locale.ROOT);
            boolean zipLike = low.endsWith(".jar") || low.endsWith(".zip");
            boolean bedrockLike = low.endsWith(".mcaddon") || low.endsWith(".mcpack");
            direction = (zipLike && !bedrockLike) ? "java" : "bedrock";
        }

        Converter.Result res;
        try {
            res = direction.equals("java")
                    ? Converter.javaToBedrock(data, filename)
                    : Converter.bedrockToJava(data, filename);
        } catch (ApiException e) {
            throw e;
        } catch (Throwable e) {
            String msg = e.getMessage();
            throw new ApiException("转换失败：" + (msg == null || msg.isEmpty()
                    ? e.getClass().getSimpleName() : msg));
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("report", res.report);

        // 每个转换结果自动落到 <公共目录>/converted/<模组名>/，一个模组一个文件夹。
        // 写失败也不影响转换结果的下载（files 里仍有 token）。
        String dirPath = "";
        File dir = null;
        try {
            String modName = "";
            JSONObject mod = res.report.optJSONObject("mod");
            if (mod != null) modName = mod.optString("name", "");
            if (modName.isEmpty()) {
                int dot = filename.lastIndexOf('.');
                modName = dot > 0 ? filename.substring(0, dot) : filename;
            }
            File base = new File(Launcher.get().platform.publicRoot(), "converted");
            dir = new File(base, Util.safeName(modName));
            Util.deleteRecursive(dir);
            if (dir.mkdirs() || dir.isDirectory()) {
                dirPath = dir.getAbsolutePath();
            } else {
                dir = null;
            }
        } catch (Throwable ignored) {
            dir = null;
        }

        JSONArray files = new JSONArray();
        files.put(fileEntry(res.filename, res.bytes, dir));
        if (res.extraBytes != null) files.put(fileEntry(res.extraFilename, res.extraBytes, dir));
        out.put("files", files);
        out.put("dir", dirPath);
        return out;
    }

    private JSONObject fileEntry(String name, byte[] data, File dir) throws Exception {
        JSONObject f = new JSONObject();
        f.put("name", name);
        f.put("token", keep(data, name));
        f.put("size", data.length);
        if (dir != null) {
            try {
                File target = new File(dir, name);
                Util.writeBytes(target, data);
                f.put("path", target.getAbsolutePath());
            } catch (Exception ignored) { }
        }
        return f;
    }

    /** 打开转换产物目录（必须在 publicRoot/converted 下）。 */
    private Object openDir(String raw) throws Exception {
        File root = new File(Launcher.get().platform.publicRoot(), "converted");
        File target = raw == null || raw.trim().isEmpty() ? root : new File(raw.trim());
        String canonRoot = root.getCanonicalPath();
        String canon = target.getCanonicalPath();
        if (!canon.equals(canonRoot) && !canon.startsWith(canonRoot + File.separator)) {
            throw new ApiException("目录不在转换目录内");
        }
        target.mkdirs();
        Launcher.get().platform.openFolder(target);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("dir", target.getAbsolutePath());
        return o;
    }

    // ============================================================
    //  POST /api/bedrock/save-converted
    // ============================================================

    private Object saveConverted(JSONObject body) throws Exception {
        String token = body.optString("token", "");
        Item it = peek(token);
        if (it == null) throw new ApiException("转换结果已过期，请重新转换");
        // 落盘/重名处理/包信息解析都交给基岩版模块的 AddonStore，保证和附加包列表
        // 用同一套字段（PC 版也是调 bedrock.save_bytes）。
        JSONObject saved = AddonStore.saveBytes(it.name, it.data);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("path", saved.optString("path", ""));
        o.put("file", saved.optJSONObject("file"));
        return o;
    }

    // ============================================================
    //  内存产物表
    // ============================================================

    private String keep(byte[] data, String name) {
        String token = Util.randomHex();
        synchronized (LOCK) {
            purge();
            KEEP.put(token, new Item(data, name, System.currentTimeMillis()));
        }
        return token;
    }

    private Item peek(String token) {
        if (token == null || token.isEmpty()) return null;
        synchronized (LOCK) {
            purge();
            return KEEP.get(token);
        }
    }

    private void purge() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Item>> it = KEEP.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Item> e = it.next();
            if (now - e.getValue().time > TTL_MS) it.remove();
        }
    }

    // ============================================================
    //  小工具
    // ============================================================

    /** HttpServer 把 header 名统一小写了，这里兼容一下大小写，避免以后换实现踩坑。 */
    private static String header(Map<String, String> headers, String name) {
        if (headers == null) return "";
        String v = headers.get(name);
        if (v == null) v = headers.get(name.toUpperCase(Locale.ROOT));
        return v == null ? "" : v;
    }
}
