package com.mclite.launcher;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 后台任务队列，行为与 PC 版 core/tasks.py 对齐：
 *   queued / running / success / error / canceled
 *   percent 只增不减（多阶段任务串成一条），speed 按 done 增量算。
 *
 * 前端每秒轮询 /api/tasks，任务列表最多保留 80 个。
 */
public final class Tasks {

    /** 任务回调：log/progress/result。 */
    public interface Emitter {
        void log(String message);
        void log(String level, String message);
        void progress(String stage, long done, long total, String unit, Double percent);
        void result(JSONObject data);
        boolean cancelled();
    }

    public interface Fn {
        JSONObject run(Emitter emit) throws Exception;
    }

    public static final class Task {
        public String id = UUID.randomUUID().toString().replace("-", "");
        public String kind;
        public String title;
        public String status = "queued";
        public String stage = "准备中";
        public double percent = 0;
        public long done = 0;
        public long total = 0;
        public double speed = 0;
        public String unit = "item";
        public String current = "";
        public String error = "";
        public long created = System.currentTimeMillis() / 1000L;
        public long started = 0;
        public long finished = 0;
        public final List<String> logs = Collections.synchronizedList(new ArrayList<String>());
        public final JSONObject result = new JSONObject();

        private long lastDone = 0;
        private long lastTime = 0;
        private double floor = 0;

        public synchronized JSONObject asDict() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("kind", kind);
                o.put("title", title);
                o.put("status", status);
                o.put("stage", stage);
                o.put("percent", Math.round(percent * 10) / 10.0);
                o.put("done", done);
                o.put("total", total);
                o.put("speed", Math.round(speed * 10) / 10.0);
                o.put("unit", unit);
                o.put("current", current);
                o.put("error", error);
                o.put("created", created);
                o.put("started", started);
                o.put("finished", finished);
                long st = started > 0 ? started : 0;
                o.put("elapsed", st > 0
                        ? Math.round(((finished > 0 ? finished : System.currentTimeMillis() / 1000L) - st) * 10) / 10.0
                        : 0);
                org.json.JSONArray arr = new org.json.JSONArray();
                synchronized (logs) {
                    int from = Math.max(0, logs.size() - 40);
                    for (int i = from; i < logs.size(); i++) arr.put(logs.get(i));
                }
                o.put("logs", arr);
                o.put("result", result);
            } catch (Exception ignored) { }
            return o;
        }
    }

    private final List<Task> list = new ArrayList<Task>();
    private final List<Object[]> pending = new ArrayList<Object[]>();
    private int running = 0;
    private final int maxParallel = 2;

    public synchronized String submit(String kind, String title, Fn fn) {
        Task t = new Task();
        t.kind = kind;
        t.title = title;
        list.add(0, t);
        pending.add(new Object[]{t, fn});
        pump();
        return t.id;
    }

    private synchronized void pump() {
        while (running < maxParallel && !pending.isEmpty()) {
            Object[] pair = pending.remove(0);
            final Task t = (Task) pair[0];
            final Fn fn = (Fn) pair[1];
            running++;
            t.status = "running";
            t.started = System.currentTimeMillis() / 1000L;
            t.lastTime = System.currentTimeMillis();
            Thread th = new Thread(new Runnable() {
                public void run() {
                    runOne(t, fn);
                }
            }, "mclite-task-" + t.kind);
            th.setDaemon(true);
            th.start();
        }
    }

    private void runOne(final Task task, Fn fn) {
        Emitter emit = new Emitter() {
            public void log(String message) {
                log("info", message);
            }

            public void log(String level, String message) {
                synchronized (task) {
                    task.logs.add("info".equals(level) ? message : "[" + level + "] " + message);
                    task.current = message;
                }
            }

            public void progress(String stage, long done, long total, String unit, Double percent) {
                synchronized (task) {
                    String st = stage == null || stage.isEmpty() ? task.stage : stage;
                    if (!st.equals(task.stage)) {
                        if (!task.stage.isEmpty()) {
                            task.floor = Math.max(task.floor, Math.min(task.percent, 96.0));
                        }
                        task.stage = st;
                        task.lastDone = 0;
                        task.lastTime = System.currentTimeMillis();
                    }
                    if (unit != null && !unit.isEmpty()) task.unit = unit;
                    task.done = done;
                    task.total = total;
                    double pct = percent != null ? percent : (total > 0 ? done * 100.0 / total : 0);
                    double raw = Math.max(0, pct);
                    double span = Math.max(0, 100 - task.floor);
                    task.percent = Math.min(99.9, task.floor + raw * span / 100.0);
                    long now = System.currentTimeMillis();
                    if (now - task.lastTime >= 700) {
                        long delta = done - task.lastDone;
                        task.speed = Math.max(0, delta * 1000.0 / (now - task.lastTime));
                        task.lastDone = done;
                        task.lastTime = now;
                    }
                }
            }

            public void result(JSONObject data) {
                if (data == null) return;
                synchronized (task) {
                    java.util.Iterator<String> it = data.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        try {
                            task.result.put(k, data.get(k));
                        } catch (Exception ignored) { }
                    }
                }
            }

            public boolean cancelled() {
                return "canceled".equals(task.status);
            }
        };

        try {
            JSONObject res = fn.run(emit);
            synchronized (task) {
                if (res != null) {
                    java.util.Iterator<String> it = res.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        try {
                            task.result.put(k, res.get(k));
                        } catch (Exception ignored) { }
                    }
                }
                if (!"canceled".equals(task.status)) {
                    task.status = "success";
                    task.percent = 100.0;
                    task.stage = "完成";
                    task.logs.add("✔ 任务完成");
                }
                task.finished = System.currentTimeMillis() / 1000L;
                task.speed = 0;
            }
        } catch (Exception e) {
            synchronized (task) {
                if (!"canceled".equals(task.status)) {
                    task.status = "error";
                    task.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    task.logs.add("✘ 失败：" + task.error);
                }
                task.finished = System.currentTimeMillis() / 1000L;
                task.speed = 0;
            }
        } finally {
            synchronized (this) {
                running--;
            }
            pump();
        }
    }

    public synchronized List<JSONObject> list() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        for (int i = 0; i < Math.min(80, list.size()); i++) out.add(list.get(i).asDict());
        return out;
    }

    public synchronized Task get(String id) {
        for (Task t : list) if (t.id.equals(id)) return t;
        return null;
    }

    public synchronized Task findActive(String kind, String title) {
        for (Task t : list) {
            if (t.kind.equals(kind) && t.title.equals(title)
                    && ("queued".equals(t.status) || "running".equals(t.status))) return t;
        }
        return null;
    }

    public synchronized int clearFinished() {
        int before = list.size();
        List<Task> keep = new ArrayList<Task>();
        for (Task t : list) {
            if ("queued".equals(t.status) || "running".equals(t.status)) keep.add(t);
        }
        list.clear();
        list.addAll(keep);
        return before - keep.size();
    }

    public synchronized boolean cancel(String id) {
        Task t = get(id);
        if (t == null) return false;
        synchronized (t) {
            if (!"queued".equals(t.status) && !"running".equals(t.status)) return false;
            t.status = "canceled";
            t.finished = System.currentTimeMillis() / 1000L;
        }
        return true;
    }
}
