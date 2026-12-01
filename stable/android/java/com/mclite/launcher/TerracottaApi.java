package com.mclite.launcher;

import org.json.JSONObject;

/**
 * 陶瓦联机统一接口：PC 版由 Python 的 core/terracotta.py 实现，手机版由
 * AndroidPlatform 调 TerracottaAndroidAPI。前端同一套 /api/terracotta/*。
 */
public final class TerracottaApi implements Api.Module {

    @Override
    public Object get(String path, java.util.Map<String, String> q) throws Exception {
        if (path.equals("/api/terracotta/status")) {
            return Launcher.get().platform.terracottaStatus();
        }
        return null;
    }

    @Override
    public Object post(String path, java.util.Map<String, String> q, JSONObject body,
                       byte[] raw, java.util.Map<String, String> headers) throws Exception {
        if (body == null) body = new JSONObject();
        Platform p = Launcher.get().platform;
        if (path.equals("/api/terracotta/prepare")) {
            JSONObject o = SystemApi.ok();
            o.put("granted", p.terracottaPrepare());
            return o;
        }
        if (path.equals("/api/terracotta/start")) {
            return p.terracottaStart(body.optString("player", ""));
        }
        if (path.equals("/api/terracotta/join")) {
            String room = body.optString("room", "").trim();
            if (room.isEmpty()) throw new ApiException("请填写陶瓦邀请码");
            return p.terracottaJoin(room, body.optString("player", ""));
        }
        if (path.equals("/api/terracotta/leave")) {
            return p.terracottaLeave();
        }
        return null;
    }
}
