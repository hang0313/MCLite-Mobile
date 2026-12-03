package com.mclite.launcher;

import org.json.JSONObject;

import java.util.Map;

/** 环境配方接口。 */
public final class RecipeApi implements Api.Module {

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/env/export".equals(path)) {
            JSONObject r = Recipe.exportEnv(Api.q(q, "version", ""));
            if (!r.optBoolean("ok", false)) throw new ApiException(r.optString("error", "导出失败"));
            return r;
        }
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if ("/api/env/import".equals(path)) {
            JSONObject b = body == null ? new JSONObject() : body;
            JSONObject recipe = b.optJSONObject("recipe");
            if (recipe == null) throw new ApiException("配方格式不正确");
            JSONObject r = Recipe.importEnv(recipe, b.optString("target", ""));
            if (!r.optBoolean("ok", false)) throw new ApiException(r.optString("error", "导入失败"));
            return r;
        }
        return null;
    }
}
