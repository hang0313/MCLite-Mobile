package com.mclite.mobile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通用并发下载引擎：国内镜像 / 多线程并发 / 断点续传 / 失败重试 / 速度统计。
 *
 * 为什么需要它：Mojang 的库文件和资源文件加起来几千个、几百 MB，
 * 单线程从海外拉又慢又爱断。这里做了四件事：
 *   1) 镜像优先：BMCLAPI 的地址先试，失败自动回退官方源（所以记错路径也不会挂）
 *   2) 并发：默认 8 线程（按 CPU 核心数自适应）
 *   3) 续传：写到 .part，下次从断点接着下（Range 请求）
 *   4) 重试：每个文件最多 3 轮，每轮把所有候选源试一遍
 */
public final class Downloads {

    public static final String UA = "MCLite/2.0 (Android)";

    /** 镜像开关（默认开）。关掉后只用官方源。 */
    private static volatile boolean mirror = true;

    public static void setMirror(boolean on) { mirror = on; }

    public static boolean mirrorOn() { return mirror; }

    private static final String HOST_BMCL = "https://bmclapi2.bangbang93.com";

    /** 自建镜像根地址（http://192.168.x.x:8723），为空时用 BMCLAPI。 */
    private static volatile String mirrorBase = "";

    public static void setMirrorBase(String base) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        mirrorBase = b;
    }

    public static String mirrorBase() {
        return mirrorBase;
    }

    private static String base() {
        return mirrorBase.isEmpty() ? HOST_BMCL : mirrorBase;
    }

    /** 进度回调。total &lt; 0 表示按文件数（-total 为总数），&gt; 0 表示按字节。 */
    public interface Sink {
        void progress(String stage, long done, long total, long speedBps);
    }

    public interface Cancel {
        boolean cancelled();
    }

    /** 一个待下载的文件。sources 为候选地址（镜像在前、官方在后）。 */
    public static final class Task {
        public final String url;
        public final File dest;
        public final long size;
        /** 期望的 SHA1（可空）。设了就会在下载完校验，不匹配自动重下。 */
        public String sha1;
        final String[] sources;

        public Task(String url, File dest, long size) {
            this.url = url;
            this.dest = dest;
            this.size = size;
            String m = fix(url);
            this.sources = m.equals(url) ? new String[]{url} : new String[]{m, url};
        }

        /** 显式指定镜像地址（用于版本 json / 客户端 jar 这类路径规则不同的文件）。 */
        public Task(String url, File dest, long size, String mirrorUrl) {
            this.url = url;
            this.dest = dest;
            this.size = size;
            this.sources = (!mirror || mirrorUrl == null)
                    ? new String[]{url}
                    : new String[]{mirrorUrl, url};
        }

        /** 直接给一组候选地址（GitHub 上的 Java 运行时：直连 + 反代，不吃 Mojang 镜像规则）。 */
        public Task(String[] sources, File dest, long size) {
            this.url = sources[0];
            this.dest = dest;
            this.size = size;
            this.sources = sources;
        }

        Task hash(String h) { this.sha1 = h; return this; }
    }

    // ------------------------------------------------------------ 镜像映射

    /**
     * 把 Mojang 官方地址改写成镜像地址。识别不了的地址原样返回。
     * 规则来自 BMCLAPI 官方说明：
     *   launchermeta / launcher / piston-meta / piston-data → 同路径挂到镜像域名
     *   libraries.minecraft.net → /maven/<路径>
     *   resources.download.minecraft.net → /assets/<路径>
     */
    public static String fix(String url) {
        if (!mirror || url == null || url.isEmpty()) return url;
        String host = base();
        if (url.startsWith("https://libraries.minecraft.net/")) {
            return host + "/maven/" + url.substring("https://libraries.minecraft.net/".length());
        }
        if (url.startsWith("https://resources.download.minecraft.net/")) {
            return host + "/assets/" + url.substring("https://resources.download.minecraft.net/".length());
        }
        String[] samePath = {
                "https://piston-meta.mojang.com",
                "https://launchermeta.mojang.com",
                "https://launcher.mojang.com",
                "https://piston-data.mojang.com",
        };
        for (String h : samePath) {
            if (url.startsWith(h)) return host + url.substring(h.length());
        }
        return url;
    }

    /** 版本定义的镜像地址。 */
    public static String versionJsonUrl(String versionId) {
        return base() + "/version/" + versionId + "/json";
    }

    /** 客户端主程序的镜像地址。 */
    public static String clientJarUrl(String versionId) {
        return base() + "/version/" + versionId + "/client";
    }

    /** 候选源列表：镜像在前、官方在后。去重。 */
    private static String[] candidates(String url) {
        String m = fix(url);
        if (m.equals(url)) return new String[]{url};
        return new String[]{m, url};
    }

    // ------------------------------------------------------------ 并发调度

    private static int threads() {
        int n = Runtime.getRuntime().availableProcessors();
        // 手机端网络延迟高，文件又小，多开连接比单线程快很多；
        // 上限 32，避免老机器/路由器被瞬时连接数拖垮。
        return Math.max(8, Math.min(32, n * 3));
    }

    /**
     * 并发下载一批文件。
     *
     * @param label 进度里显示的任务名（如「依赖库」）
     */
    public static void run(final List<Task> tasks, final String label, final Sink sink,
                           final Cancel cancel) throws Exception {
        if (tasks == null || tasks.isEmpty()) return;
        failures.clear();

        long sum = 0;
        for (Task t : tasks) if (t.size > 0) sum += t.size;

        final AtomicLong doneBytes = new AtomicLong(0);
        final long totalBytes = sum;
        final AtomicInteger doneFiles = new AtomicInteger(0);
        final int totalFiles = tasks.size();
        final AtomicInteger cursor = new AtomicInteger(0);
        final long t0 = System.currentTimeMillis();

        // 节流：最多每 250ms 回调一次，避免刷爆 JS 桥
        final long[] lastEmit = {0L};

        Runnable emit = new Runnable() {
            public void run() {
                long now = System.currentTimeMillis();
                if (now - lastEmit[0] < 250) return;
                lastEmit[0] = now;
                long done = doneBytes.get();
                long dt = Math.max(1, now - t0);
                long speed = done * 1000L / dt;
                if (totalBytes > 0) {
                    sink.progress(label + " " + doneFiles.get() + "/" + totalFiles,
                            done, totalBytes, speed);
                } else {
                    sink.progress(label + " " + doneFiles.get() + "/" + totalFiles,
                            doneFiles.get(), -totalFiles, speed);
                }
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(threads(), totalFiles));
        List<Future<?>> futures = new ArrayList<Future<?>>();
        try {
            for (int w = 0; w < Math.min(threads(), totalFiles); w++) {
                futures.add(pool.submit(new Runnable() {
                    public void run() {
                        while (!cancel.cancelled()) {
                            int i = cursor.getAndIncrement();
                            if (i >= totalFiles) return;
                            Task t = tasks.get(i);
                            try {
                                once(t, doneBytes, cancel, emit);
                                doneFiles.incrementAndGet();
                            } catch (Exception e) {
                                // 单个文件失败不中断整批，记录到最后的失败清单
                                failures.add(t.url + " -> " + e.getMessage());
                            }
                        }
                    }
                }));
            }
            for (Future<?> f : futures) f.get();
        } finally {
            pool.shutdownNow();
        }

        if (cancel.cancelled()) throw new Exception("已取消");
        if (!failures.isEmpty()) {
            String first = failures.get(0);
            failures.clear();
            throw new Exception("文件下载失败：" + first);
        }
        // 收尾刷一次满进度
        lastEmit[0] = 0;
        if (totalBytes > 0) sink.progress(label, totalBytes, totalBytes, 0);
    }

    private static final List<String> failures =
            java.util.Collections.synchronizedList(new ArrayList<String>());

    /** 清空失败记录（每次大任务开始前调一次）。 */
    public static void resetFailures() { failures.clear(); }

    public static int failureCount() { return failures.size(); }

    // ------------------------------------------------------------ 单文件

    /** 下载单个文件，带镜像回退、续传、重试。 */
    public static void once(Task t, AtomicLong counter, Cancel cancel, Runnable emit)
            throws Exception {
        File dest = t.dest;
        File dir = dest.getParentFile();
        // 并发批次里多个线程会同时给同一个目录 mkdirs：别的线程先建好时 mkdirs 返回 false，
        // 这不代表失败，所以补一次 isDirectory 判断（整合包 mods 全落一个目录，必现）。
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建目录");
        }

        // 已下全且校验通过的直接跳过
        if (expectOk(dest, t.size) && hashOk(dest, t.sha1)) {
            if (counter != null && t.size > 0) counter.addAndGet(t.size);
            if (emit != null) emit.run();
            return;
        }
        if (dest.isFile() && t.sha1 != null && !t.sha1.isEmpty() && !hashOk(dest, t.sha1)) {
            dest.delete(); // 文件在但内容不对，重下
        }

        File part = new File(dest.getPath() + ".part");
        String[] urls = t.sources;
        Exception last = null;

        // 大文件先试多连接 Range 分段（客户端 jar / Java 运行时 / FCL 安装包）。
        // 有 .part 的不走分段，保证断点续传不被搞乱；分段失败自动退回单连接。
        if (t.size >= RANGE_THRESHOLD && !part.exists()) {
            try {
                rangeOnce(t, part, counter, cancel, emit);
                if (t.sha1 != null && !t.sha1.isEmpty() && !hashOk(part, t.sha1)) {
                    if (counter != null) counter.addAndGet(-t.size);
                    part.delete();
                    throw new IOException("SHA1 校验失败");
                }
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) throw new IOException("保存失败：" + dest.getName());
                if (emit != null) emit.run();
                return;
            } catch (Exception e) {
                if (cancel.cancelled()) throw e;
                part.delete();
            }
        }

        for (int round = 0; round < 3; round++) {
            for (String u : urls) {
                if (cancel.cancelled()) throw new Exception("已取消");
                try {
                    stream(u, part, t.size, counter, cancel, emit);
                    if (t.sha1 != null && !t.sha1.isEmpty() && !hashOk(part, t.sha1)) {
                        part.delete();
                        throw new IOException("SHA1 校验失败");
                    }
                    if (dest.exists()) dest.delete();
                    if (!part.renameTo(dest)) throw new IOException("保存失败：" + dest.getName());
                    if (emit != null) emit.run();
                    return;
                } catch (Exception e) {
                    last = e;
                }
            }
            // 一轮全失败，等一下再试（指数退避）
            try { Thread.sleep(400L * (round + 1)); } catch (InterruptedException ignored) { }
        }
        throw last != null ? last : new IOException("下载失败");
    }

    private static boolean expectOk(File f, long size) {
        if (!f.isFile()) return false;
        if (size <= 0) return f.length() > 0;
        return f.length() == size;
    }

    /** SHA1 校验；没给期望值就当作通过。 */
    static boolean hashOk(File f, String want) {
        if (want == null || want.isEmpty()) return f.isFile();
        if (!f.isFile()) return false;
        try {
            return want.equalsIgnoreCase(sha1Of(f));
        } catch (Exception e) {
            return false;
        }
    }

    static String sha1Of(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
        FileInputStream in = new FileInputStream(f);
        byte[] buf = new byte[1 << 18];
        int n;
        while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        in.close();
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /** 大文件分段阈值 / 最大段数（与 PC 版 core/net.py 保持一致）。 */
    private static final long RANGE_THRESHOLD = 8L * 1024 * 1024;
    private static final int RANGE_MAX = 6;

    /** 按字节范围并发下载到 .segN，再拼成 .part。失败时清段并退回已计字节。 */
    private static void rangeOnce(final Task t, final File part, final AtomicLong counter,
                                  final Cancel cancel, final Runnable emit) throws Exception {
        int segs = (int) Math.max(2, Math.min(RANGE_MAX, t.size / RANGE_THRESHOLD + 1));
        long step = t.size / segs;
        ExecutorService pool = Executors.newFixedThreadPool(segs);
        final java.util.List<File> segFiles = new java.util.ArrayList<File>();
        try {
            java.util.List<Future<?>> fs = new java.util.ArrayList<Future<?>>();
            for (int i = 0; i < segs; i++) {
                final int idx = i;
                final long start = i * step;
                final long end = (i == segs - 1) ? (t.size - 1) : ((i + 1) * step - 1);
                final File seg = new File(part.getPath() + ".seg" + i);
                segFiles.add(seg);
                fs.add(pool.submit(new Runnable() {
                    public void run() {
                        try {
                            rangeSegment(t, seg, start, end, counter, cancel, emit);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                }));
            }
            for (Future<?> f : fs) {
                try {
                    f.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable c = e.getCause();
                    throw (c instanceof Exception) ? (Exception) c : new IOException(String.valueOf(c));
                }
            }
            // 拼接
            FileOutputStream out = new FileOutputStream(part);
            try {
                byte[] buf = new byte[1 << 18];
                for (File seg : segFiles) {
                    FileInputStream in = new FileInputStream(seg);
                    try {
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    } finally {
                        in.close();
                    }
                }
            } finally {
                out.close();
            }
            if (part.length() != t.size) throw new IOException("拼接收到的文件大小不对");
        } catch (Exception e) {
            long total = 0;
            for (File seg : segFiles) total += seg.length();
            if (counter != null && total > 0) counter.addAndGet(-total);
            throw e;
        } finally {
            pool.shutdownNow();
            for (File seg : segFiles) seg.delete();
        }
    }

    private static void rangeSegment(Task t, File seg, long start, long end,
                                     AtomicLong counter, Cancel cancel, Runnable emit)
            throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            for (String u : t.sources) {
                if (cancel.cancelled()) throw new IOException("已取消");
                HttpURLConnection conn = null;
                FileOutputStream out = null;
                InputStream in = null;
                try {
                    conn = (HttpURLConnection) new URL(u).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(45000);
                    conn.setInstanceFollowRedirects(true);
                    conn.setRequestProperty("User-Agent", UA);
                    conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
                    int code = conn.getResponseCode();
                    if (code != 206) throw new IOException("服务器不支持 Range（HTTP " + code + "）");
                    in = conn.getInputStream();
                    out = new FileOutputStream(seg);
                    byte[] buf = new byte[1 << 18];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancel.cancelled()) throw new IOException("已取消");
                        out.write(buf, 0, n);
                        if (counter != null) counter.addAndGet(n);
                        if (emit != null) emit.run();
                    }
                    out.flush();
                    if (seg.length() != end - start + 1) {
                        throw new IOException("分段长度不对");
                    }
                    return;
                } catch (Exception e) {
                    last = e;
                    // 这一段已经写入的字节已经计入进度，删掉时退回，避免速度/百分比虚高
                    if (counter != null) {
                        long wrote = seg.length();
                        if (wrote > 0) counter.addAndGet(-wrote);
                    }
                    seg.delete();
                } finally {
                    try { if (in != null) in.close(); } catch (Exception ignored) { }
                    try { if (out != null) out.close(); } catch (Exception ignored) { }
                    if (conn != null) conn.disconnect();
                }
            }
            Thread.sleep(250L);
        }
        throw last != null ? last : new IOException("分段下载失败");
    }

    /** 真正拉流；支持 Range 续传。 */
    private static void stream(String url, File part, long expect, AtomicLong counter,
                               Cancel cancel, Runnable emit) throws Exception {
        long have = part.isFile() ? part.length() : 0;
        if (expect > 0 && have == expect) return;
        if (expect > 0 && have > expect) { part.delete(); have = 0; }

        HttpURLConnection conn = null;
        FileOutputStream out = null;
        InputStream in = null;
        boolean resumed = false;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(40000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");

            int code = conn.getResponseCode();
            if (code == 206) {
                resumed = true;
            } else if (code == 200) {
                // 服务器不支持 Range，只能从头来
                if (have > 0) {
                    if (counter != null) counter.addAndGet(-have);
                    have = 0;
                }
            } else if (code >= 400) {
                throw new IOException("HTTP " + code);
            }

            in = conn.getInputStream();
            out = new FileOutputStream(part, resumed);

            byte[] buf = new byte[1 << 18];
            int read;
            while ((read = in.read(buf)) > 0) {
                if (cancel.cancelled()) throw new IOException("已取消");
                out.write(buf, 0, read);
                if (counter != null) counter.addAndGet(read);
                if (counter != null && emit != null) emit.run();
            }
            out.flush();
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) { }
            try { if (out != null) out.close(); } catch (Exception ignored) { }
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------ 单线程拉文本

    /** 拉一段文本（JSON 之类），带镜像回退。 */
    public static String text(String url) throws Exception {
        Exception last = null;
        for (String u : candidates(url)) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(u).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(45000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", UA);
                int code = conn.getResponseCode();
                if (code >= 400) throw new IOException("HTTP " + code);
                InputStream in = conn.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1 << 15];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                return new String(bos.toByteArray(), "UTF-8");
            } catch (Exception e) {
                last = e;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw last != null ? last : new IOException("请求失败");
    }

    /** 下载单个小文件（不参与并发池，用于整合包本体）。 */
    public static void single(String url, File dest, long size, String stage, Sink sink,
                              Cancel cancel) throws Exception {
        List<Task> one = new ArrayList<Task>();
        one.add(new Task(url, dest, size));
        run(one, stage, sink, cancel);
    }

    /**
     * 多源单文件下载：按顺序逐个源试，一个断了自动换下一个。
     * 用于 GitHub 上的 Java 运行时（直连 + 反代），这类地址不适合走 Mojang 镜像规则。
     */
    public static void single(String[] sources, File dest, long size, String stage, Sink sink,
                              Cancel cancel) throws Exception {
        if (sources == null || sources.length == 0) throw new IOException("没有可用的下载源");
        List<Task> one = new ArrayList<Task>();
        one.add(new Task(sources, dest, size));
        run(one, stage, sink, cancel);
    }
}
