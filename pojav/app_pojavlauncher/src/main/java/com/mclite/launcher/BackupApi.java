package com.mclite.launcher;

import org.json.JSONObject;

import java.util.Map;

/** 世界时光机接口。 */
public final class BackupApi implements Api.Module {

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/backup/list".equals(path)) return Backup.list();
        if ("/api/backup/open".equals(path)) {
            Backup.openDir();
            JSONObject o = new JSONObject();
            o.put("ok", true);
            return o;
        }
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        JSONObject b = body == null ? new JSONObject() : body;
        if ("/api/backup/create".equals(path)) return Backup.create("manual", true);
        if ("/api/backup/restore".equals(path)) {
            String id = b.optString("id", "").trim();
            if (id.isEmpty()) throw new ApiException("缺少快照 id");
            JSONObject r = Backup.restore(id);
            if (!r.optBoolean("ok", false)) throw new ApiException(r.optString("error", "恢复失败"));
            return r;
        }
        if ("/api/backup/delete".equals(path)) {
            String id = b.optString("id", "").trim();
            if (id.isEmpty()) throw new ApiException("缺少快照 id");
            JSONObject r = Backup.delete(id);
            if (!r.optBoolean("ok", false)) throw new ApiException(r.optString("error", "删除失败"));
            return r;
        }
        return null;
    }
}
