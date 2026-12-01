package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Iterator;
import java.util.Map;

/**
 * 账号相关 HTTP 接口（SPEC B 表）：
 *   GET  /api/accounts                 账号列表 + 当前账号
 *   POST /api/accounts/offline         添加离线账号
 *   POST /api/accounts/login/start     微软设备码
 *   POST /api/accounts/login/poll      轮询设备码
 *   POST /api/accounts/remove          删除账号
 *   POST /api/accounts/select          切换当前账号
 *   POST /api/accounts/skin            设置/清除自定义皮肤
 *   GET  /api/skin                     取自定义皮肤 PNG
 *   GET  /api/ygg/status               外置登录组件状态
 *   POST /api/ygg/profiles             校验凭据并返回角色列表
 *   POST /api/ygg/login                外置账号登录
 *   POST /api/ygg/install              后台下载 authlib-injector
 *
 * 字段必须与 PC 版 launcher.py 一致，PC 前端（web/app.js）不改。
 */
public final class AuthApi implements Api.Module {

    private static boolean registered;

    /** 由 ApiBootstrap 调用；重复调用不会重复注册。 */
    public static synchronized void register() {
        if (registered) return;
        Api.register(new AuthApi());
        registered = true;
    }

    public AuthApi() {
        // ApiBootstrap 直接 new 本类；也允许外部再调 register()，这里标记一下避免重复
        registered = true;
    }

    @Override
    public Object get(String path, Map<String, String> q) throws Exception {
        if (path.equals("/api/accounts")) return accounts();
        if (path.equals("/api/ygg/status")) return yggStatus();
        if (path.equals("/api/skin")) return skin(q);
        return null;
    }

    @Override
    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if (body == null) body = new JSONObject();

        if (path.equals("/api/accounts/offline")) return offline(body);
        if (path.equals("/api/accounts/login/start")) return loginStart();
        if (path.equals("/api/accounts/login/poll")) return loginPoll(body);
        if (path.equals("/api/accounts/remove")) return remove(body);
        if (path.equals("/api/accounts/select")) return select(body);
        if (path.equals("/api/accounts/skin")) return accountSkin(body);
        if (path.equals("/api/ygg/profiles")) return yggProfiles(body);
        if (path.equals("/api/ygg/login")) return yggLogin(body);
        if (path.equals("/api/ygg/install")) return yggInstall();
        return null;
    }

    // ---------------- 账号 ----------------

    private JSONObject accounts() throws Exception {
        JSONObject o = ok();
        o.put("accounts", Auth.listAccounts());
        o.put("current", lastAccount());
        return o;
    }

    private JSONObject offline(JSONObject body) throws Exception {
        JSONObject acc = Auth.createOffline(body.optString("name", ""));
        JSONArray list = Auth.addAccount(acc);
        setLastAccount(acc.optString("id", ""));
        JSONObject o = ok();
        o.put("accounts", list);
        o.put("account", acc);
        return o;
    }

    private JSONObject loginStart() throws Exception {
        JSONObject d = Auth.startDeviceFlow();
        JSONObject o = ok();
        copy(o, d);
        return o;
    }

    private JSONObject loginPoll(JSONObject body) throws Exception {
        String deviceCode = body.optString("device_code", "");
        if (deviceCode.isEmpty()) throw new ApiException("缺少 device_code");

        JSONObject r = Auth.pollDeviceFlow(deviceCode);
        if ("pending".equals(r.optString("status", ""))) {
            JSONObject o = ok();
            o.put("status", "pending");
            return o;
        }

        JSONObject acc = Auth.finishLogin(r.optJSONObject("tokens"));
        JSONArray list = Auth.addAccount(acc);
        setLastAccount(acc.optString("id", ""));

        JSONObject mini = new JSONObject();
        mini.put("id", acc.optString("id", ""));
        mini.put("name", acc.optString("name", ""));
        mini.put("uuid", acc.optString("uuid", ""));
        mini.put("type", acc.optString("type", ""));

        JSONObject o = ok();
        o.put("status", "ok");
        o.put("account", mini);
        o.put("accounts", list);
        return o;
    }

    private JSONObject remove(JSONObject body) throws Exception {
        JSONObject o = ok();
        o.put("accounts", Auth.removeAccount(body.optString("id", "")));
        return o;
    }

    private JSONObject select(JSONObject body) throws Exception {
        setLastAccount(body.optString("id", ""));
        return ok();
    }

    /** source 为空表示清除自定义皮肤（和 PC 的 api_account_skin 一致）。 */
    private JSONObject accountSkin(JSONObject body) throws Exception {
        String id = body.optString("id", "");
        if (id.isEmpty()) throw new ApiException("缺少账号 ID");
        String source = body.optString("source", "").trim();

        JSONObject r;
        if (source.isEmpty()) {
            r = Auth.clearAccountSkin(id);
            JSONObject o = ok();
            o.put("cleared", true);
            copy(o, r);
            return o;
        }
        r = Auth.setAccountSkin(id, source);
        JSONObject o = ok();
        copy(o, r);
        return o;
    }

    private Api.Bytes skin(Map<String, String> q) throws Exception {
        String id = Api.q(q, "id", "");
        byte[] data = id.isEmpty() ? null : Auth.accountSkinBytes(id);
        if (data == null) throw new ApiException("没有自定义皮肤");
        return new Api.Bytes(data, "image/png");
    }

    // ---------------- Yggdrasil ----------------

    private JSONObject yggStatus() throws Exception {
        File jar = Yggdrasil.injectorPath();
        JSONObject o = ok();
        o.put("installed", jar != null);
        o.put("path", jar == null ? "" : jar.getAbsolutePath());
        o.put("default_server", Yggdrasil.LITTLESKIN);
        return o;
    }

    private JSONObject yggProfiles(JSONObject body) throws Exception {
        JSONObject result = Yggdrasil.authenticate(body.optString("server", ""),
                body.optString("username", ""), body.optString("password", ""));
        JSONObject selected = result.optJSONObject("selected");
        JSONObject o = ok();
        o.put("profiles", result.optJSONArray("profiles"));
        o.put("default", selected == null ? "" : selected.optString("id", ""));
        o.put("api_root", result.optString("api_root", ""));
        return o;
    }

    private JSONObject yggLogin(JSONObject body) throws Exception {
        JSONObject result = Yggdrasil.authenticate(body.optString("server", ""),
                body.optString("username", ""), body.optString("password", ""));

        JSONArray profiles = result.optJSONArray("profiles");
        String want = body.optString("profile", "");
        JSONObject profile = null;
        if (!want.isEmpty() && profiles != null) {
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject p = profiles.optJSONObject(i);
                if (p != null && want.equals(p.optString("id", ""))) {
                    profile = p;
                    break;
                }
            }
        }
        if (profile == null) profile = result.optJSONObject("selected");
        if (profile == null || profile.optString("id", "").isEmpty()) {
            if (profiles != null && profiles.length() > 0) profile = profiles.optJSONObject(0);
        }
        if (profile == null || profile.optString("id", "").isEmpty()) {
            throw new ApiException("该账号没有可用的游戏角色");
        }

        JSONObject acc = Auth.createYggdrasil(result, profile);
        JSONArray list = Auth.addAccount(acc);
        setLastAccount(acc.optString("id", ""));

        JSONObject mini = new JSONObject();
        mini.put("id", acc.optString("id", ""));
        mini.put("name", acc.optString("name", ""));
        mini.put("uuid", acc.optString("uuid", ""));
        mini.put("type", acc.optString("type", ""));
        mini.put("skin", acc.optString("skin", ""));

        JSONObject o = ok();
        o.put("accounts", list);
        o.put("account", mini);
        return o;
    }

    private JSONObject yggInstall() throws Exception {
        final String taskId = Launcher.get().tasks.submit("ygg", "安装外置登录组件",
                new Tasks.Fn() {
                    public JSONObject run(Tasks.Emitter emit) throws Exception {
                        emit.log("下载 authlib-injector 组件…");
                        File p = Yggdrasil.ensureInjector(false);
                        emit.log("组件就绪：" + p.getAbsolutePath());
                        JSONObject r = new JSONObject();
                        r.put("ok", true);
                        r.put("path", p.getAbsolutePath());
                        return r;
                    }
                });
        JSONObject o = ok();
        o.put("task_id", taskId);
        return o;
    }

    // ---------------- 当前账号（config.last_account） ----------------

    /**
     * Config.load()/save() 只认 Config.KEYS 里的字段，会把 last_account 丢掉；
     * 但 PC 版前端和 SPEC 都要求 config.last_account，所以这里直接读写原文件，
     * 顺带保留其它模块写进去的字段。
     */
    private static synchronized String lastAccount() {
        JSONObject cfg = rawConfig();
        return cfg == null ? "" : cfg.optString("last_account", "");
    }

    private static synchronized void setLastAccount(String id) throws ApiException {
        JSONObject cfg = rawConfig();
        if (cfg == null) cfg = new JSONObject();
        try {
            cfg.put("last_account", id == null ? "" : id);
            Util.writeText(Config.file(), cfg.toString(2));
        } catch (Exception e) {
            throw new ApiException("保存当前账号失败：" + e.getMessage());
        }
    }

    private static JSONObject rawConfig() {
        File f = Config.file();
        if (f == null || !f.isFile()) return new JSONObject();
        try {
            String text = Util.readText(f);
            if (text == null || text.trim().isEmpty()) return new JSONObject();
            return new JSONObject(text);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // ---------------- 工具 ----------------

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
        } catch (Exception ignored) { }
        return o;
    }

    private static void copy(JSONObject dst, JSONObject src) {
        if (src == null) return;
        Iterator<String> it = src.keys();
        while (it.hasNext()) {
            String k = it.next();
            try {
                dst.put(k, src.get(k));
            } catch (Exception ignored) { }
        }
    }
}
