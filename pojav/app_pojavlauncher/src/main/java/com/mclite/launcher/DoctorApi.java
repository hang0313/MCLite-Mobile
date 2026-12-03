package com.mclite.launcher;

import org.json.JSONObject;

import java.util.Map;

/** 崩溃急救接口。 */
public final class DoctorApi implements Api.Module {

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/doctor/scan".equals(path)) {
            return Doctor.scan(Api.q(q, "version", ""));
        }
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        JSONObject b = body == null ? new JSONObject() : body;
        if ("/api/doctor/apply".equals(path)) {
            JSONObject r = Doctor.apply(b);
            if (!r.optBoolean("ok", false)) throw new ApiException(r.optString("error", "修复失败"));
            return r;
        }
        if ("/api/doctor/export".equals(path)) {
            JSONObject r = Doctor.exportReport(b.optString("report", ""));
            if (!r.optBoolean("ok", false)) throw new ApiException(r.optString("error", "导出失败"));
            return r;
        }
        return null;
    }
}
