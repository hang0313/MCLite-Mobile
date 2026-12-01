package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 账号系统：微软正版登录（Device Code Flow）、离线账号、外置登录账号与自定义皮肤。
 *
 * 账号记录存在 data/accounts.json（{@link Launcher#accountsFile()}），字段与 PC 版
 * core/auth.py 完全一致，PC 的账号文件直接拷过来就能用：
 *   microsoft: id/type/name/uuid/access_token/expires_at/ms_access/ms_refresh/xuid/skins/created
 *   offline:   id/type/name/uuid/access_token("0")/created
 *   yggdrasil: id/type/name/uuid/access_token/client_token/api_root/ygg_user/skin/cape/slim/created
 *
 * 注意：这里只做业务，不抛 HTTP 状态码；所有失败都转成 ApiException（中文），
 * 由 AuthApi 交给 HttpServer 统一回 400。
 */
public final class Auth {

    private Auth() { }

    // ---------------- 微软 OAuth ----------------

    public static final String DEVICE_CODE_URL =
            "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode";
    public static final String TOKEN_URL =
            "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";
    public static final String XBL_URL = "https://user.auth.xboxlive.com/user/authenticate";
    public static final String XSTS_URL = "https://xsts.auth.xboxlive.com/xsts/authorize";
    public static final String MC_LOGIN_URL =
            "https://api.minecraftservices.com/authentication/login_with_xbox";
    public static final String MC_PROFILE_URL = "https://api.minecraftservices.com/minecraft/profile";
    public static final String MC_ENTITLEMENTS = "https://api.minecraftservices.com/entitlements/mcstore";
    public static final String SCOPE = "XboxLive.signin offline_access";

    /** XSTS 的区域/家庭组错误码，微软文档里查得到；原样提示用户比自己猜有用。 */
    private static final Map<String, String> XERR_MSG = new HashMap<String, String>();

    static {
        XERR_MSG.put("2148916233", "该微软账号没有 Xbox 档案，请先到 xbox.com 创建档案后再登录。");
        XERR_MSG.put("2148916235", "该账号所在地区不支持 Xbox Live。");
        XERR_MSG.put("2148916236", "该账号需要完成成人验证（地区限制）。");
        XERR_MSG.put("2148916237", "该账号需要完成成人验证（地区限制）。");
        XERR_MSG.put("2148916238", "该账号被判定为未成年人，需要由家庭组中的成年人添加到家庭组后才能登录。");
    }

    public static final String CLIENT_ID_HELP =
            "正版登录需要你自己的 Azure 应用 Client ID（启用公共客户端流，"
            + "并向 Mojang 提交 AppID 白名单申请）。请到「设置 → 微软应用 Client ID」填写。";

    private static final Object LOCK = new Object();

    // ============================================================
    //  账号存储（字段与 core/auth.py 对齐）
    // ============================================================

    public static JSONArray listAccounts() {
        synchronized (LOCK) {
            return projectAll(readAccounts());
        }
    }

    public static JSONObject getAccount(String id) {
        synchronized (LOCK) {
            JSONArray arr = readAccounts();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a != null && idOf(a).equals(id == null ? "" : id)) return a;
            }
            return null;
        }
    }

    public static JSONArray addAccount(JSONObject acc) {
        synchronized (LOCK) {
            JSONArray next = new JSONArray();
            next.put(acc);
            JSONArray old = readAccounts();
            String id = idOf(acc);
            for (int i = 0; i < old.length(); i++) {
                JSONObject a = old.optJSONObject(i);
                if (a != null && !idOf(a).equals(id)) next.put(a);
            }
            saveAccounts(next);
            return projectAll(next);
        }
    }

    public static JSONArray removeAccount(String id) {
        synchronized (LOCK) {
            String target = id == null ? "" : id;
            JSONArray next = new JSONArray();
            JSONArray old = readAccounts();
            for (int i = 0; i < old.length(); i++) {
                JSONObject a = old.optJSONObject(i);
                if (a != null && !idOf(a).equals(target)) next.put(a);
            }
            saveAccounts(next);
            return projectAll(next);
        }
    }

    /** 找到同 id 账号就原地替换，找不到就插到最前面（和 PC 一致）。 */
    public static void updateAccount(JSONObject acc) {
        synchronized (LOCK) {
            JSONArray old = readAccounts();
            String id = idOf(acc);
            int idx = -1;
            for (int i = 0; i < old.length(); i++) {
                JSONObject a = old.optJSONObject(i);
                if (a != null && idOf(a).equals(id)) {
                    idx = i;
                    break;
                }
            }
            JSONArray next = new JSONArray();
            if (idx < 0) {
                next.put(acc);
                for (int i = 0; i < old.length(); i++) next.put(old.opt(i));
            } else {
                for (int i = 0; i < old.length(); i++) next.put(i == idx ? acc : old.opt(i));
            }
            saveAccounts(next);
        }
    }

    /** 前端账号列表只关心这些字段；完整令牌留在 accounts.json 里。 */
    public static JSONArray projectAll(JSONArray accounts) {
        JSONArray out = new JSONArray();
        if (accounts == null) return out;
        for (int i = 0; i < accounts.length(); i++) {
            JSONObject a = accounts.optJSONObject(i);
            if (a == null) continue;
            JSONObject o = new JSONObject();
            put(o, "id", raw(a, "id"));
            put(o, "type", raw(a, "type"));
            put(o, "name", raw(a, "name"));
            put(o, "uuid", raw(a, "uuid"));

            Object skin = a.opt("skin");
            if (skin == null || JSONObject.NULL.equals(skin)
                    || (skin instanceof String && ((String) skin).isEmpty())) {
                JSONArray skins = a.optJSONArray("skins");
                skin = skins != null && skins.length() > 0 ? skins.opt(0) : JSONObject.NULL;
            }
            put(o, "skin", skin);
            put(o, "slim", Boolean.valueOf(a.optBoolean("slim", false)));
            put(o, "api_root", a.optString("api_root", ""));
            put(o, "expires_at", raw(a, "expires_at"));
            out.put(o);
        }
        return out;
    }

    private static JSONArray readAccounts() {
        File f = Launcher.get().accountsFile();
        if (f == null || !f.isFile()) return new JSONArray();
        try {
            String text = Util.readText(f);
            if (text == null || text.trim().isEmpty()) return new JSONArray();
            return new JSONArray(text);
        } catch (Exception e) {
            // 账号文件坏了当空处理，至少还能重新添加账号
            return new JSONArray();
        }
    }

    private static void saveAccounts(JSONArray accounts) {
        try {
            File f = Launcher.get().accountsFile();
            File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            Util.writeText(f, accounts.toString(2));
        } catch (Exception e) {
            throw new RuntimeException("保存账号失败：" + msg(e));
        }
    }

    private static String idOf(JSONObject a) {
        return a == null ? "" : a.optString("id", "");
    }

    // ============================================================
    //  离线账号
    // ============================================================

    /** 与 Java 的 UUID.nameUUIDFromBytes("OfflinePlayer:" + name) 一致（version 3）。 */
    public static String offlineUuid(String name) throws ApiException {
        try {
            return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes("UTF-8")).toString();
        } catch (UnsupportedEncodingException e) {
            throw new ApiException("生成离线 UUID 失败：" + msg(e));
        }
    }

    public static JSONObject createOffline(String name) throws ApiException {
        String n = name == null ? "" : name.trim();
        if (n.length() < 3 || n.length() > 16) {
            throw new ApiException("角色名长度需为 3-16 个字符");
        }
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_') {
                throw new ApiException("角色名只能包含字母、数字和下划线");
            }
        }
        JSONObject acc = new JSONObject();
        put(acc, "id", "offline:" + n.toLowerCase(Locale.ROOT));
        put(acc, "type", "offline");
        put(acc, "name", n);
        put(acc, "uuid", offlineUuid(n));
        put(acc, "access_token", "0");
        put(acc, "created", Long.valueOf(nowSec()));
        return acc;
    }

    // ============================================================
    //  微软 Device Code Flow
    // ============================================================

    private static String clientId() throws ApiException {
        String cid = Config.load().optString("client_id", "").trim();
        if (cid.isEmpty()) throw new ApiException(CLIENT_ID_HELP);
        return cid;
    }

    /** 发起设备码登录，字段与 auth.start_device_flow 一致。 */
    public static JSONObject startDeviceFlow() throws ApiException {
        String cid = clientId();
        Map<String, String> form = new LinkedHashMap<String, String>();
        form.put("client_id", cid);
        form.put("scope", SCOPE);

        JSONObject body;
        try {
            body = Net.postForm(DEVICE_CODE_URL, form, null);
        } catch (Exception e) {
            throw new ApiException("无法发起微软登录：" + msg(e));
        }
        int code = body.optInt("__status", 0);
        if (code != 200 || !body.has("device_code")) {
            String desc = firstNonEmpty(body.optString("error_description", ""),
                    body.optString("error", ""), "HTTP " + code);
            if (desc.indexOf("AADSTS700016") >= 0) {
                throw new ApiException(
                        "Client ID 不存在或不属于可用的租户。请检查设置中的微软应用 Client ID。");
            }
            throw new ApiException("无法发起微软登录：" + firstLine(desc));
        }

        JSONObject out = new JSONObject();
        put(out, "device_code", body.optString("device_code", ""));
        put(out, "user_code", body.optString("user_code", ""));
        put(out, "verification_uri",
                firstNonEmpty(body.optString("verification_uri", ""), "", "https://microsoft.com/link"));
        put(out, "expires_in", Integer.valueOf(body.optInt("expires_in", 900)));
        put(out, "interval", Integer.valueOf(body.optInt("interval", 5)));
        put(out, "message", body.optString("message", ""));
        return out;
    }

    /**
     * 轮询一次设备码。返回 {status:"pending"} 或 {status:"ok", tokens:{...}}；
     * 真正的错误（过期/拒绝）直接抛 ApiException，前端会停止轮询并显示。
     */
    public static JSONObject pollDeviceFlow(String deviceCode) throws ApiException {
        String cid = clientId();
        Map<String, String> form = new LinkedHashMap<String, String>();
        form.put("grant_type", "urn:ietf:params:oauth:grant-type:device_code");
        form.put("client_id", cid);
        form.put("device_code", deviceCode == null ? "" : deviceCode);

        JSONObject body;
        try {
            body = Net.postForm(TOKEN_URL, form, null);
        } catch (Exception e) {
            throw new ApiException("微软登录失败：" + msg(e));
        }
        int code = body.optInt("__status", 0);
        if (code == 200 && body.optString("access_token", "").length() > 0) {
            JSONObject out = new JSONObject();
            put(out, "status", "ok");
            put(out, "tokens", body);
            return out;
        }

        String err = body.optString("error", "");
        if ("authorization_pending".equals(err) || "slow_down".equals(err)) {
            JSONObject out = new JSONObject();
            put(out, "status", "pending");
            return out;
        }
        if ("expired_token".equals(err)) {
            throw new ApiException("登录代码已过期，请重新开始。");
        }
        if ("authorization_declined".equals(err)) {
            throw new ApiException("登录被拒绝。");
        }
        String desc = firstNonEmpty(body.optString("error_description", ""), err,
                "HTTP " + code);
        throw new ApiException("微软登录失败：" + firstLine(desc));
    }

    /** 把设备码换来的微软令牌一路换成 Minecraft 账号记录。 */
    public static JSONObject finishLogin(JSONObject tokens) throws ApiException {
        String msAccess = tokens == null ? "" : tokens.optString("access_token", "");
        String msRefresh = tokens == null ? "" : tokens.optString("refresh_token", "");
        if (msAccess.isEmpty()) throw new ApiException("微软返回的令牌无效。");
        String[] xt = xboxToken(msAccess);
        return mcProfile(xt[0], xt[1], msRefresh, msAccess);
    }

    /** 返回 [XSTS Token, user hash]。XBL/XSTS 的 4xx 响应体里有 XErr，必须读出来。 */
    private static String[] xboxToken(String msAccess) throws ApiException {
        JSONObject props = new JSONObject();
        put(props, "AuthMethod", "RPS");
        put(props, "SiteName", "user.auth.xboxlive.com");
        put(props, "RpsTicket", "d=" + msAccess);
        JSONObject payload = new JSONObject();
        put(payload, "Properties", props);
        put(payload, "RelyingParty", "http://auth.xboxlive.com");
        put(payload, "TokenType", "JWT");

        Object[] r = httpJson("POST", XBL_URL, payload, null);
        int code = codeOf(r);
        JSONObject body = bodyOf(r);
        if (code != 200 || !body.has("Token")) {
            throw new ApiException("Xbox Live 认证失败（第一步），请检查网络。");
        }
        String xbl = body.optString("Token", "");
        String uhs = "";
        JSONObject dc = body.optJSONObject("DisplayClaims");
        JSONArray xui = dc == null ? null : dc.optJSONArray("xui");
        if (xui != null && xui.length() > 0) {
            JSONObject first = xui.optJSONObject(0);
            if (first != null) uhs = first.optString("uhs", "");
        }

        JSONObject xprops = new JSONObject();
        put(xprops, "SandboxId", "RETAIL");
        JSONArray userTokens = new JSONArray();
        userTokens.put(xbl);
        put(xprops, "UserTokens", userTokens);
        JSONObject xpayload = new JSONObject();
        put(xpayload, "Properties", xprops);
        put(xpayload, "RelyingParty", "rp://api.minecraftservices.com/");
        put(xpayload, "TokenType", "JWT");

        Object[] xr = httpJson("POST", XSTS_URL, xpayload, null);
        int xcode = codeOf(xr);
        JSONObject xbody = bodyOf(xr);
        if (xcode != 200 || !xbody.has("Token")) {
            String xerr = text(xbody, "XErr");
            String m = XERR_MSG.get(xerr);
            if (m == null) {
                m = "Xbox 安全令牌获取失败（XErr=" + (xerr.isEmpty() ? String.valueOf(xcode) : xerr) + "）。";
            }
            throw new ApiException(m);
        }
        return new String[]{xbody.optString("Token", ""), uhs};
    }

    private static JSONObject mcProfile(String xsts, String uhs, String msRefresh, String msAccess)
            throws ApiException {
        JSONObject payload = new JSONObject();
        put(payload, "identityToken", "XBL3.0 x=" + uhs + ";" + xsts);
        Object[] r = httpJson("POST", MC_LOGIN_URL, payload, null);
        int code = codeOf(r);
        JSONObject body = bodyOf(r);
        if (code != 200 || !body.has("access_token")) {
            String detail = firstNonEmpty(body.optString("errorMessage", ""),
                    body.optString("error", ""), "");
            String lower = detail.toLowerCase(Locale.ROOT);
            if (lower.indexOf("app registration") >= 0 || code == 403) {
                throw new ApiException(
                        "微软账号验证通过，但 Mojang 拒绝了这个应用 ID："
                        + "当前 Client ID 尚未加入 Minecraft 应用白名单。"
                        + "请到 https://aka.ms/mce-reviewappid 提交申请，审核通过后重试。");
            }
            String cut = detail.length() > 120 ? detail.substring(0, 120) : detail;
            throw new ApiException("Minecraft 服务登录失败（HTTP " + code + "）" + cut);
        }
        String mcToken = body.optString("access_token", "");
        int expiresIn = body.optInt("expires_in", 86400);

        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer " + mcToken);
        Object[] pr = httpJson("GET", MC_PROFILE_URL, null, headers);
        int pcode = codeOf(pr);
        JSONObject prof = bodyOf(pr);
        if (pcode == 404) {
            throw new ApiException("该微软账号没有购买 Minecraft: Java Edition。");
        }
        if (pcode != 200 || !prof.has("id")) {
            throw new ApiException("读取 Minecraft 档案失败（HTTP " + pcode + "）。");
        }

        String uid = prof.optString("id", "");
        JSONArray skins = new JSONArray();
        JSONArray rawSkins = prof.optJSONArray("skins");
        if (rawSkins != null) {
            for (int i = 0; i < rawSkins.length(); i++) {
                JSONObject s = rawSkins.optJSONObject(i);
                if (s == null) continue;
                String url = s.optString("url", "");
                if (!url.isEmpty()) skins.put(url);
            }
        }

        JSONObject acc = new JSONObject();
        put(acc, "id", "ms:" + uid);
        put(acc, "type", "microsoft");
        put(acc, "name", prof.optString("name", "Player"));
        put(acc, "uuid", prettyUuid(uid));
        put(acc, "access_token", mcToken);
        put(acc, "expires_at", Long.valueOf(nowSec() + expiresIn));
        put(acc, "ms_access", msAccess);
        put(acc, "ms_refresh", msRefresh);
        put(acc, "xuid", uhs);
        put(acc, "skins", skins);
        put(acc, "created", Long.valueOf(nowSec()));
        return acc;
    }

    public static JSONObject refreshAccount(JSONObject acc) throws ApiException {
        if (acc == null || !"microsoft".equals(acc.optString("type", ""))
                || acc.optString("ms_refresh", "").isEmpty()) {
            return acc;
        }
        String cid = clientId();
        Map<String, String> form = new LinkedHashMap<String, String>();
        form.put("grant_type", "refresh_token");
        form.put("client_id", cid);
        form.put("refresh_token", acc.optString("ms_refresh", ""));
        form.put("scope", SCOPE);

        JSONObject body;
        try {
            body = Net.postForm(TOKEN_URL, form, null);
        } catch (Exception e) {
            throw new ApiException("正版账号令牌已失效，请重新登录。");
        }
        int code = body.optInt("__status", 0);
        if (code != 200 || body.optString("access_token", "").isEmpty()) {
            throw new ApiException("正版账号令牌已失效，请重新登录。");
        }
        String refresh = body.optString("refresh_token", acc.optString("ms_refresh", ""));
        String access = body.optString("access_token", "");
        String[] xt = xboxToken(access);
        JSONObject fresh = mcProfile(xt[0], xt[1], refresh, access);
        put(fresh, "created", Long.valueOf(acc.optLong("created", nowSec())));
        return fresh;
    }

    /** 启动前调用：令牌快过期就静默刷新，失败时保留旧账号让用户看到真实错误。 */
    public static JSONObject ensureValid(JSONObject acc) {
        if (acc == null) return null;
        if (!"microsoft".equals(acc.optString("type", ""))) return acc;
        long exp = acc.optLong("expires_at", 0);
        if (exp - 120 > nowSec()) return acc;
        try {
            return refreshAccount(acc);
        } catch (Exception e) {
            return acc;
        }
    }

    public static JSONObject refreshYggdrasil(JSONObject acc) {
        // 外置账号令牌一般长期有效，留接口给以后扩展 validate/refresh
        return acc;
    }

    // ============================================================
    //  Yggdrasil 账号记录
    // ============================================================

    /** 把 Yggdrasil 登录结果 + 选定角色转成本启动器的账号记录。 */
    public static JSONObject createYggdrasil(JSONObject authResult, JSONObject profile)
            throws ApiException {
        String uid = profile.optString("id", "").replace("-", "");
        String pretty = uid.length() == 32 ? prettyUuid(uid) : uid;
        String api = authResult.optString("api_root", "");
        if (api.isEmpty()) api = Yggdrasil.LITTLESKIN;
        JSONObject tx = Yggdrasil.textures(api, uid);

        JSONObject acc = new JSONObject();
        put(acc, "id", "ygg:" + api + ":" + uid);
        put(acc, "type", "yggdrasil");
        put(acc, "name", profile.optString("name", "Player"));
        put(acc, "uuid", pretty);
        put(acc, "access_token", authResult.optString("access_token", ""));
        put(acc, "client_token", authResult.optString("client_token", ""));
        put(acc, "api_root", api);
        put(acc, "ygg_user", authResult.optString("username", ""));
        put(acc, "skin", tx.optString("skin", ""));
        put(acc, "cape", tx.optString("cape", ""));
        put(acc, "slim", Boolean.valueOf(tx.optBoolean("slim", false)));
        put(acc, "created", Long.valueOf(nowSec()));
        return acc;
    }

    // ============================================================
    //  自定义皮肤（本地/离线/外置账号）
    // ============================================================

    public static File skinDir() {
        File d = Launcher.get().skinDir();
        d.mkdirs();
        return d;
    }

    /** 账号 id 里可能有 : / 等字符，落盘前统一替换，和 PC 的文件名规则一致。 */
    public static File skinFile(String accId) {
        String safe = accId == null ? "" : accId.replaceAll("[^0-9A-Za-z_.-]+", "_");
        if (safe.length() > 80) safe = safe.substring(0, 80);
        return new File(skinDir(), safe + ".png");
    }

    /**
     * source 可以是 http(s) 图片地址，也可以是本机 png 文件路径（和 PC 一样不支持 base64）。
     * 皮肤会被规范化保存到 data/skins/，前端通过 /api/skin?id= 取图。
     */
    public static JSONObject setAccountSkin(String accId, String source) throws ApiException {
        JSONObject acc = getAccount(accId);
        if (acc == null) throw new ApiException("账号不存在");
        String src = source == null ? "" : source.trim();
        // PC 用 str.strip('"') 去掉用户从资源管理器复制时带上的引号
        while (src.startsWith("\"")) src = src.substring(1);
        while (src.endsWith("\"")) src = src.substring(0, src.length() - 1);
        src = src.trim();
        if (src.isEmpty()) throw new ApiException("请输入皮肤图片地址或本机路径");

        byte[] data;
        String lower = src.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            try {
                data = Net.getBytes(src);
            } catch (Exception e) {
                throw new ApiException("皮肤下载失败：" + msg(e));
            }
        } else {
            File p = expandUser(src);
            if (!p.isFile()) throw new ApiException("找不到该文件：" + p.getAbsolutePath());
            if (p.length() > 8L * 1024 * 1024) {
                throw new ApiException("文件过大（限 8 MB 以内的 PNG）");
            }
            try {
                data = Util.readBytes(p);
            } catch (Exception e) {
                throw new ApiException("读取皮肤失败：" + msg(e));
            }
        }

        if (data == null || data.length < 8 || data[0] != (byte) 0x89
                || data[1] != 'P' || data[2] != 'N' || data[3] != 'G'
                || data[4] != 0x0D || data[5] != 0x0A || data[6] != 0x1A || data[7] != 0x0A) {
            throw new ApiException("不是有效的 PNG 图片（Minecraft 皮肤必须是 PNG）");
        }

        File dest = skinFile(accId);
        try {
            Util.writeBytes(dest, data);
        } catch (Exception e) {
            throw new ApiException("保存皮肤失败：" + msg(e));
        }

        put(acc, "skin", "/api/skin?id=" + Util.urlEncode(accId) + "&t=" + nowSec());
        put(acc, "skin_custom", Boolean.TRUE);
        updateAccount(acc);

        JSONObject out = new JSONObject();
        put(out, "accounts", listAccounts());
        put(out, "skin", acc.optString("skin", ""));
        return out;
    }

    public static JSONObject clearAccountSkin(String accId) throws ApiException {
        JSONObject acc = getAccount(accId);
        if (acc == null) throw new ApiException("账号不存在");
        File f = skinFile(accId);
        if (f.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        if ("yggdrasil".equals(acc.optString("type", ""))) {
            // 外置账号回退到皮肤站同步的皮肤
            JSONObject tx = Yggdrasil.textures(acc.optString("api_root", ""),
                    acc.optString("uuid", ""));
            put(acc, "skin", tx.optString("skin", ""));
            put(acc, "cape", tx.optString("cape", ""));
            put(acc, "slim", Boolean.valueOf(tx.optBoolean("slim", false)));
        } else {
            put(acc, "skin", "");
        }
        put(acc, "skin_custom", Boolean.FALSE);
        updateAccount(acc);

        JSONObject out = new JSONObject();
        put(out, "accounts", listAccounts());
        put(out, "skin", acc.optString("skin", ""));
        return out;
    }

    public static byte[] accountSkinBytes(String accId) {
        try {
            File f = skinFile(accId);
            return f.isFile() ? Util.readBytes(f) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static File expandUser(String path) {
        if (path.startsWith("~/") || path.startsWith("~\\")) {
            String home = System.getProperty("user.home", "");
            return new File(home, path.substring(2));
        }
        return new File(path);
    }

    // ============================================================
    //  HTTP / JSON 小工具
    // ============================================================

    /**
     * 发 JSON 请求并把 4xx/5xx 的响应体也解析出来。
     * Net 的 getJsonAllowError 只支持 GET 且不能带 header，而 Xbox 认证需要
     * 自定义 Accept、Minecraft 档案需要 Authorization，所以这里单独实现一份。
     * 返回 [Integer 状态码, JSONObject]；网络异常按 PC 版约定返回 0 + {"error":...}。
     */
    private static Object[] httpJson(String method, String url, JSONObject payload,
                                     Map<String, String> headers) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", Net.UA);
            c.setRequestProperty("Accept", "application/json");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        c.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }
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

    private static int codeOf(Object[] r) {
        return r != null && r.length > 0 && r[0] instanceof Integer
                ? ((Integer) r[0]).intValue() : 0;
    }

    private static JSONObject bodyOf(Object[] r) {
        return r != null && r.length > 1 && r[1] instanceof JSONObject
                ? (JSONObject) r[1] : new JSONObject();
    }

    private static long nowSec() {
        return System.currentTimeMillis() / 1000L;
    }

    private static String prettyUuid(String raw) {
        String uid = raw == null ? "" : raw.replace("-", "");
        if (uid.length() < 32) return uid;
        return uid.substring(0, 8) + "-" + uid.substring(8, 12) + "-" + uid.substring(12, 16)
                + "-" + uid.substring(16, 20) + "-" + uid.substring(20, 32);
    }

    private static Object raw(JSONObject o, String key) {
        Object v = o == null ? null : o.opt(key);
        return v == null ? JSONObject.NULL : v;
    }

    private static String text(JSONObject o, String key) {
        if (o == null) return "";
        Object v = o.opt(key);
        if (v == null || JSONObject.NULL.equals(v)) return "";
        return String.valueOf(v);
    }

    private static String firstNonEmpty(String a, String b, String c) {
        if (a != null && !a.isEmpty()) return a;
        if (b != null && !b.isEmpty()) return b;
        return c == null ? "" : c;
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        int j = s.indexOf('\r');
        int end = -1;
        if (i >= 0 && j >= 0) end = Math.min(i, j);
        else if (i >= 0) end = i;
        else if (j >= 0) end = j;
        return (end >= 0 ? s.substring(0, end) : s).trim();
    }

    private static String msg(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    /** JSONObject.put 在 org.json / Android 里是受检异常，集中吞掉省得每处 try。 */
    private static void put(JSONObject o, String key, Object value) {
        if (o == null || key == null) return;
        try {
            o.put(key, value == null ? JSONObject.NULL : value);
        } catch (Exception ignored) { }
    }
}
