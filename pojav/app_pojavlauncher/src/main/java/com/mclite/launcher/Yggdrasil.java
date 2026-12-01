package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Yggdrasil 外置登录（authlib-injector）支持。
 *
 * 这是 Mojang 正版鉴权机制的通用实现，LittleSkin 等皮肤站提供兼容服务端。
 * 登录走第三方认证源，启动游戏时注入 authlib-injector javaagent 把 Mojang 的
 * 鉴权地址替换成该认证源，从而加载皮肤/披风并在信任该源的服务器上鉴权。
 *
 * 注意：
 * - 这不是"把离线账号伪装成正版"，而是标准的第三方认证账号，需要用户自己在
 *   认证站注册账号并拥有角色；无法登录采用 Mojang 正版验证的服务器。
 * - 只支持 HTTPS 认证服务器（authlib-injector 要求），默认 LittleSkin。
 */
public final class Yggdrasil {

    private Yggdrasil() { }

    public static final String LITTLESKIN = "https://littleskin.cn/api/yggdrasil";

    /** 用户只输入 littleskin.cn 时自动补全成完整 API 根地址。 */
    private static final Map<String, String> ALI_KNOWN = new HashMap<String, String>();

    static {
        ALI_KNOWN.put("littleskin.cn", LITTLESKIN);
        ALI_KNOWN.put("www.littleskin.cn", LITTLESKIN);
        ALI_KNOWN.put("littleskin.cn/api/yggdrasil", LITTLESKIN);
    }

    /** authlib-injector 官方分发（固定版本 + SHA-256 校验）。 */
    public static final String INJECTOR_URL =
            "https://authlib-injector.yushi.moe/artifact/56/authlib-injector-1.2.8.jar";
    public static final String INJECTOR_SHA256 =
            "9c7f4343e6c82034958ffb48c14a2cb0c85928be7283103ce17da00c6d5a7b10";

    public static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";

    // ============================================================
    //  认证
    // ============================================================

    /** 把用户输入的地址 normalize 成完整的 Yggdrasil API 根地址。 */
    public static String normalizeServer(String server) {
        String s = server == null ? "" : server.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return LITTLESKIN;
        String known = ALI_KNOWN.get(s);
        if (known != null) return known;
        // 已带完整 API 路径
        if (s.endsWith("/api/yggdrasil")) return s;
        if (s.startsWith("http://") || s.startsWith("https://")) {
            String host = hostOf(s).toLowerCase(Locale.ROOT);
            known = ALI_KNOWN.get(host);
            return known != null ? known : s;
        }
        // 裸域名
        known = ALI_KNOWN.get(s.toLowerCase(Locale.ROOT));
        return known != null ? known : "https://" + s;
    }

    private static String hostOf(String url) {
        try {
            String h = new URI(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 用邮箱/密码登录，返回账号信息（含角色列表）。
     * 字段与 yggdrasil.authenticate 一致：access_token/client_token/api_root/
     * username/profiles/selected。
     */
    public static JSONObject authenticate(String server, String username, String password,
                                          String clientToken) throws ApiException {
        String api = normalizeServer(server);
        String user = username == null ? "" : username.trim();
        if (user.isEmpty() || password == null || password.isEmpty()) {
            throw new ApiException("请输入邮箱和密码");
        }
        String ct = clientToken == null || clientToken.isEmpty() ? Util.randomHex() : clientToken;

        JSONObject agent = new JSONObject();
        put(agent, "name", "Minecraft");
        put(agent, "version", Integer.valueOf(1));
        JSONObject payload = new JSONObject();
        put(payload, "agent", agent);
        put(payload, "username", user);
        put(payload, "password", password);
        put(payload, "clientToken", ct);
        put(payload, "requestUser", Boolean.FALSE);

        Object[] r = httpJson("POST", api + "/authserver/authenticate", payload);
        int code = codeOf(r);
        JSONObject body = bodyOf(r);
        if (code != 200 || !body.has("accessToken")) {
            throw new ApiException(errMsg(body, code));
        }

        JSONArray rawProfiles = body.optJSONArray("availableProfiles");
        JSONArray profiles = new JSONArray();
        JSONObject selected = body.optJSONObject("selectedProfile");
        if (rawProfiles != null) {
            for (int i = 0; i < rawProfiles.length(); i++) {
                JSONObject p = rawProfiles.optJSONObject(i);
                if (p == null) continue;
                JSONObject one = new JSONObject();
                put(one, "id", p.optString("id", ""));
                put(one, "name", p.optString("name", ""));
                profiles.put(one);
            }
            if (selected == null && profiles.length() > 0) {
                selected = profiles.optJSONObject(0);
            }
        }
        if (profiles.length() == 0 && selected == null) {
            throw new ApiException("登录成功，但该账号下没有游戏角色。请先到皮肤站创建角色。");
        }

        JSONObject sel = new JSONObject();
        if (selected != null) {
            put(sel, "id", selected.optString("id", ""));
            put(sel, "name", selected.optString("name", ""));
        }

        JSONObject out = new JSONObject();
        put(out, "access_token", body.optString("accessToken", ""));
        put(out, "client_token", body.optString("clientToken", ct));
        put(out, "api_root", api);
        put(out, "username", user);
        put(out, "profiles", profiles);
        put(out, "selected", sel);
        return out;
    }

    public static JSONObject authenticate(String server, String username, String password)
            throws ApiException {
        return authenticate(server, username, password, null);
    }

    public static boolean validate(String apiRoot, String accessToken, String clientToken) {
        JSONObject payload = new JSONObject();
        put(payload, "accessToken", accessToken == null ? "" : accessToken);
        if (clientToken != null && !clientToken.isEmpty()) {
            put(payload, "clientToken", clientToken);
        }
        Object[] r = httpJson("POST", normalizeServer(apiRoot) + "/authserver/validate", payload);
        return codeOf(r) == 204;
    }

    public static void invalidate(String apiRoot, String accessToken, String clientToken) {
        JSONObject payload = new JSONObject();
        put(payload, "accessToken", accessToken == null ? "" : accessToken);
        if (clientToken != null && !clientToken.isEmpty()) {
            put(payload, "clientToken", clientToken);
        }
        httpJson("POST", normalizeServer(apiRoot) + "/authserver/invalidate", payload);
    }

    /** 取角色皮肤/披风。返回 {skin, cape, slim}，URL 或空；失败不抛异常（皮肤不是关键路径）。 */
    public static JSONObject textures(String apiRoot, String uuid) {
        JSONObject out = new JSONObject();
        put(out, "skin", "");
        put(out, "cape", "");
        put(out, "slim", Boolean.FALSE);
        try {
            String u = uuid == null ? "" : uuid.replace("-", "");
            String url = normalizeServer(apiRoot)
                    + "/sessionserver/session/minecraft/profile/" + Util.urlEncode(u)
                    + "?unsigned=false";
            Object[] r = httpJson("GET", url, null);
            if (codeOf(r) != 200) return out;
            JSONObject body = bodyOf(r);
            JSONArray props = body.optJSONArray("properties");
            if (props == null) return out;
            for (int i = 0; i < props.length(); i++) {
                JSONObject p = props.optJSONObject(i);
                if (p == null || !"textures".equals(p.optString("name", ""))) continue;
                String value = p.optString("value", "");
                if (value.isEmpty()) continue;
                String raw = new String(Util.base64Decode(value + "==="), "UTF-8");
                JSONObject data = new JSONObject(raw);
                JSONObject tx = data.optJSONObject("textures");
                if (tx == null) continue;
                JSONObject skin = tx.optJSONObject("SKIN");
                JSONObject cape = tx.optJSONObject("CAPE");
                String skinUrl = skin == null ? "" : skin.optString("url", "");
                String capeUrl = cape == null ? "" : cape.optString("url", "");
                boolean slim = false;
                if (skin != null) {
                    JSONObject meta = skin.optJSONObject("metadata");
                    slim = meta != null && "slim".equals(meta.optString("model", ""));
                }
                put(out, "skin", skinUrl);
                put(out, "cape", capeUrl);
                put(out, "slim", Boolean.valueOf(slim));
                return out;
            }
        } catch (Exception ignored) {
            // 皮肤站抽风时退回默认皮肤，不能影响登录
        }
        return out;
    }

    // ============================================================
    //  authlib-injector
    // ============================================================

    public static File injectorDir() {
        File d = new File(Launcher.get().dataDir(), "authlib");
        d.mkdirs();
        return d;
    }

    /** 确保 authlib-injector jar 存在且校验通过，必要时重新下载。 */
    public static File ensureInjector(boolean force) throws ApiException {
        File dest = new File(injectorDir(), "authlib-injector.jar");
        if (dest.isFile() && !force) {
            try {
                if (INJECTOR_SHA256.equalsIgnoreCase(Net.sha256(dest))) return dest;
            } catch (IOException ignored) {
                // 校验失败按需要重下处理
            }
        }
        try {
            Net.download(INJECTOR_URL, dest);
        } catch (Exception e) {
            throw new ApiException("authlib-injector 下载失败：" + msg(e));
        }
        String sha;
        try {
            sha = Net.sha256(dest);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            throw new ApiException("authlib-injector 校验失败，请重试或更换网络。");
        }
        if (!INJECTOR_SHA256.equalsIgnoreCase(sha)) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            throw new ApiException("authlib-injector 校验失败，请重试或更换网络。");
        }
        return dest;
    }

    public static File ensureInjector() throws ApiException {
        return ensureInjector(false);
    }

    public static File injectorPath() {
        File p = new File(injectorDir(), "authlib-injector.jar");
        return p.isFile() ? p : null;
    }

    public static String javaagentArg(File jar, String apiRoot) {
        File use = jar != null ? jar : injectorPath();
        if (use == null) use = new File(injectorDir(), "authlib-injector.jar");
        String j = use.getAbsolutePath();
        // Windows 路径含空格时用引号包裹（PC 版行为；安卓路径一般没有空格）
        if (j.indexOf(' ') >= 0) j = "\"" + j + "\"";
        String api = apiRoot == null || apiRoot.isEmpty() ? LITTLESKIN : apiRoot;
        return "-javaagent:" + j + "=" + api;
    }

    public static String javaagentArg() {
        return javaagentArg(null, LITTLESKIN);
    }

    // ============================================================
    //  HTTP / JSON 小工具
    // ============================================================

    /** Yggdrasil 的 4xx 响应体里有 errorMessage，必须解析出来；网络异常按 code=0 处理。 */
    private static Object[] httpJson(String method, String url, JSONObject payload) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "application/json");
            if (payload != null) {
                byte[] data = payload.toString().getBytes("UTF-8");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                OutputStream out = c.getOutputStream();
                try {
                    out.write(data);
                } finally {
                    Util.close(out);
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(Util.readAll(in), "UTF-8");
            JSONObject body;
            try {
                body = text.trim().isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (Exception e) {
                body = new JSONObject();
                put(body, "error", text);
            }
            return new Object[]{Integer.valueOf(code), body};
        } catch (Exception e) {
            JSONObject body = new JSONObject();
            put(body, "error", msg(e));
            return new Object[]{Integer.valueOf(0), body};
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) { }
            }
        }
    }

    /** 把认证站返回的错误翻成能直接给用户看的中文（和 yggdrasil._err_msg 一致）。 */
    private static String errMsg(JSONObject body, int code) {
        String msg = firstNonEmpty(body.optString("errorMessage", ""),
                body.optString("error", ""), "");
        if (msg.indexOf("ForbiddenOperation") >= 0 || msg.indexOf("Invalid") >= 0 || code == 403) {
            return "邮箱或密码错误，或该账号被限制登录。";
        }
        if (code == 0) {
            String net = body.optString("error", "网络错误");
            return "无法连接认证服务器：" + (net.isEmpty() ? "网络错误" : net);
        }
        if (msg.length() > 200) msg = msg.substring(0, 200);
        return msg.isEmpty() ? "认证失败（HTTP " + code + "）" : msg;
    }

    private static int codeOf(Object[] r) {
        return r != null && r.length > 0 && r[0] instanceof Integer
                ? ((Integer) r[0]).intValue() : 0;
    }

    private static JSONObject bodyOf(Object[] r) {
        return r != null && r.length > 1 && r[1] instanceof JSONObject
                ? (JSONObject) r[1] : new JSONObject();
    }

    private static String firstNonEmpty(String a, String b, String c) {
        if (a != null && !a.isEmpty()) return a;
        if (b != null && !b.isEmpty()) return b;
        return c == null ? "" : c;
    }

    private static String msg(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private static void put(JSONObject o, String key, Object value) {
        if (o == null || key == null) return;
        try {
            o.put(key, value == null ? JSONObject.NULL : value);
        } catch (Exception ignored) { }
    }
}
