package com.mclite.launcher;

import org.json.JSONObject;

import java.util.Map;

/**
 * 启动自检接口：
 *   GET  /api/mobile/selfcheck      快速状态（不下载）
 *   POST /api/mobile/selfcheck/run  提交后台自检+自动补齐任务
 *
 * 前端在打开 App 时调一次 state，需要补就 run，并轮询 /api/tasks 显示进度。
 */
public final class SelfCheckApi implements Api.Module {

    @Override
    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/mobile/selfcheck".equals(path)) {
            return SelfCheck.state();
        }
        return null;
    }

    @Override
    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if (!"/api/mobile/selfcheck/run".equals(path)) return null;
        Launcher l = Launcher.get();
        Tasks.Task same = l.tasks.findActive("selfcheck", "启动自检");
        if (same != null) {
            JSONObject o = SystemApi.ok();
            o.put("task_id", same.id);
            o.put("joined", true);
            return o;
        }
        String id = l.tasks.submit("selfcheck", "启动自检", new Tasks.Fn() {
            public JSONObject run(Tasks.Emitter emit) throws Exception {
                return SelfCheck.run(emit);
            }
        });
        JSONObject o = SystemApi.ok();
        o.put("task_id", id);
        return o;
    }
}
