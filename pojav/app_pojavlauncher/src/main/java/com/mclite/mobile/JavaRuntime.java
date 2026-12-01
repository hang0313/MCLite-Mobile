package com.mclite.mobile;

import android.system.Os;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Android 版 Java 运行时：按需下载 + 解压 + 管理多个版本。
 *
 * 为什么不能用 Adoptium 的包：那些是 glibc 的 Linux 构建，Android 用的是 bionic，
 * 链接上去直接崩。Android 能跑的 JRE 必须是专门交叉编译的（Pojav / Amethyst 那套 CI 产物），
 * 所以这里的下载源固定为这几个 Android 构建，格式是 .tar.xz。
 *
 * 安装路径：files/java/<8|17|21>，必须落在应用私有目录——/storage 是 noexec，
 * 从那儿 dlopen libjvm.so 会失败。
 */
public final class JavaRuntime {

    public static final class Spec {
        public final String id;
        public final String label;
        public final String url;
        public final long size;
        public final String sha256;   // 可空
        public final String note;

        Spec(String id, String label, String url, long size, String sha256, String note) {
            this.id = id;
            this.label = label;
            this.url = url;
            this.size = size;
            this.sha256 = sha256;
            this.note = note;
        }
    }

    /** 下载源。前两个是 PojavLauncher 官方 CI 的产物，字节数已核对。 */
    private static final Spec[] SPECS = new Spec[]{
            new Spec("8", "Java 8", "https://github.com/StepanTheFlowey/Amethyst-Android/releases/download"
                    + "/build-2/jre8-android-arm64-20260101-release.tar.xz",
                    27978260L, "7a5a927c678448020c9319ef900eafede9e9cdbe8c70d8f7573e2e3f13e18a4d",
                    "Amethyst 构建 · MC 1.16 及更早"),
            new Spec("17", "Java 17", "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch"
                    + "/releases/download/jre17-ec28559/jre17-arm64-20210825-release.tar.xz",
                    38065004L, null, "Pojav 官方构建 · MC 1.18 ~ 1.20.4"),
            new Spec("21", "Java 21", "https://github.com/StepanTheFlowey/Amethyst-Android/releases/download"
                    + "/build-2/jre21-android-arm64-20260104-release.tar.xz",
                    28668544L, "5733404f1faa28fc083447bfa3f153a270baa95e9d938c81065dff066fb47cbc",
                    "Amethyst 构建 · MC 1.20.5 及以后"),
    };

    public interface Sink {
        void progress(String stage, long done, long total, long speedBps);
    }

    public interface Cancel {
        boolean cancelled();
    }

    private JavaRuntime() {
    }

    public static Spec[] specs() {
        return SPECS.clone();
    }

    public static Spec spec(String id) {
        for (Spec s : SPECS) if (s.id.equals(id)) return s;
        return null;
    }

    /**
     * 下载源候选：GitHub release 直连，外加几个常用反代。
     * 国内直连 release-assets 经常下到一半就断，多给几个源比让用户重试有效。
     */
    static String[] sourcesOf(Spec s) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        // 自建镜像优先（预置 jre8/jre17/jre21.tar.xz），没有再走 GitHub 直连/反代
        String base = Downloads.mirrorBase();
        if (base != null && !base.isEmpty()) {
            out.add(base + "/java/jre" + s.id + ".tar.xz");
        }
        out.add(s.url);
        out.add("https://ghfast.top/" + s.url);
        out.add("https://gh-proxy.com/" + s.url);
        out.add("https://ghproxy.net/" + s.url);
        return out.toArray(new String[0]);
    }

    /** 本机 ABI。JRE 只有 arm64 构建，其它架构装了也 dlopen 不起来。 */
    private static String abi() {
        try {
            String[] a = android.os.Build.SUPPORTED_ABIS;
            if (a != null && a.length > 0 && a[0] != null) return a[0];
        } catch (Throwable ignored) { }
        return "";
    }

    private static boolean arm64() {
        try {
            for (String a : android.os.Build.SUPPORTED_ABIS) {
                if (a != null && a.contains("arm64")) return true;
            }
            return false;
        } catch (Throwable t) {
            return true;   // 读不到 ABI 时别把功能拦死，装完能跑就行
        }
    }

    private static boolean valid(File tar, Spec spec) {
        if (!tar.isFile()) return false;
        if (spec.size > 0 && tar.length() != spec.size) return false;
        if (tar.length() < 1024) return false;
        if (spec.sha256 != null) {
            try {
                return spec.sha256.equalsIgnoreCase(sha256(tar));
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    public static File root(File filesDir) {
        File dir = new File(filesDir, "java");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File dir(File filesDir, String id) {
        return new File(root(filesDir), id);
    }

    public static boolean isReady(File filesDir, String id) {
        File dir = dir(filesDir, id);
        if (!dir.isDirectory()) return false;
        return libjvm(dir) != null;
    }

    /**
     * 找 JVM 的动态库。不同构建的目录布局不一样（lib/server、lib/aarch64/server…），
     * 有的包还多套一层 jre/ 根目录，所以按几个候选路径试，再退化到「子目录里找一层」。
     */
    private static File libjvm(File dir) {
        String[] rel = {
                "lib/server/libjvm.so", "lib/arm64/server/libjvm.so",
                "lib/aarch64/server/libjvm.so", "lib/arm/server/libjvm.so",
                "jre/lib/server/libjvm.so", "jre/lib/aarch64/server/libjvm.so",
                "jre/lib/arm64/server/libjvm.so",
        };
        for (String p : rel) {
            File f = new File(dir, p);
            if (f.isFile()) return f;
        }
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (!k.isDirectory()) continue;
                for (String p : rel) {
                    File f = new File(k, p);
                    if (f.isFile()) return f;
                }
            }
        }
        return null;
    }

    /** 已装里挑一个能跑的：优先 17，其次 21，再次 8。 */
    public static String defaultId(File filesDir) {
        for (String id : new String[]{"17", "21", "8"}) {
            if (isReady(filesDir, id)) return id;
        }
        return "17";
    }

    public static JSONObject list(File filesDir) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            for (Spec s : SPECS) {
                File d = dir(filesDir, s.id);
                boolean ready = isReady(filesDir, s.id);
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("label", s.label);
                o.put("note", s.note);
                o.put("size", s.size);
                o.put("url", s.url);
                o.put("ready", ready);
                o.put("bytes", ready ? sizeOf(d) : 0);
                o.put("path", d.getAbsolutePath());
                arr.put(o);
            }
            out.put("items", arr);
            out.put("default", defaultId(filesDir));
            out.put("dir", root(filesDir).getAbsolutePath());
        } catch (Exception ignored) {
        }
        return out;
    }

    public static void remove(File filesDir, String id) {
        deleteRec(dir(filesDir, id));
        File cache = new File(root(filesDir), ".cache");
        //noinspection ResultOfMethodCallIgnored
        new File(cache, "jre" + id + ".tar.xz").delete();
    }

    /**
     * 下载 + 解压。已下完的压缩包会复用，断点由 Downloads 的 .part 机制负责。
     *
     * 失败策略：一个源断了换下一个源，整轮失败再重来一轮；包大小/SHA256 不对的
     * 直接删掉重下，绝不解压半截包（否则会得到一堆缺文件的 .so，运行时才崩）。
     */
    public static void install(File filesDir, String id, Sink sink, Cancel cancel) throws Exception {
        final Spec spec = spec(id);
        if (spec == null) throw new Exception("未知的 Java 版本：" + id);
        if (!arm64()) {
            throw new Exception("本机是 " + (abi().isEmpty() ? "非 arm64" : abi())
                    + " 架构，目前只提供 Android arm64 的 JRE 构建");
        }
        if (cancel != null && cancel.cancelled()) throw new Exception("已取消");

        File cache = new File(root(filesDir), ".cache");
        if (!cache.exists() && !cache.mkdirs()) throw new Exception("无法创建缓存目录");
        File tar = new File(cache, "jre" + id + ".tar.xz");

        final String[] sources = sourcesOf(spec);
        if (!valid(tar, spec)) {
            // 上次留下半截包时删掉重来：续传位置对不上只会一直校验失败
            //noinspection ResultOfMethodCallIgnored
            tar.delete();
            Exception last = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                if (cancel != null && cancel.cancelled()) throw new Exception("已取消");
                if (sink != null) sink.progress("下载 " + spec.label, 0, spec.size, 0);
                try {
                    Downloads.single(sources, tar, spec.size, "下载 " + spec.label,
                            new Downloads.Sink() {
                                public void progress(String stage, long done, long total, long speed) {
                                    if (sink != null) sink.progress(stage, done, total, speed);
                                }
                            }, new Downloads.Cancel() {
                                public boolean cancelled() {
                                    return cancel != null && cancel.cancelled();
                                }
                            });
                    if (valid(tar, spec)) break;
                    last = new Exception("包校验不通过（" + tar.length() + " / " + spec.size + " 字节）");
                    //noinspection ResultOfMethodCallIgnored
                    tar.delete();
                } catch (Exception e) {
                    if (cancel != null && cancel.cancelled()) throw new Exception("已取消");
                    last = e;
                }
            }
            if (!valid(tar, spec)) {
                throw new Exception("Java " + spec.label + " 下载失败（已试过 " + sources.length
                        + " 个源）：" + (last == null ? "未知原因" : last.getMessage()));
            }
        }

        if (cancel != null && cancel.cancelled()) throw new Exception("已取消");

        File tmp = new File(root(filesDir), id + ".tmp");
        deleteRec(tmp);
        if (!tmp.mkdirs()) throw new Exception("无法创建解压目录");
        extract(tar, tmp, sink, cancel);

        File target = dir(filesDir, id);
        deleteRec(target);
        // 有些包把内容套在一层根目录里（jre/…）：抹平一层，否则 isReady 找不到 libjvm
        File flat = flatten(tmp);
        if (!flat.renameTo(target)) {
            deleteRec(tmp);
            deleteRec(flat);
            throw new Exception("解压结果落盘失败");
        }
        writeText(new File(target, ".ok"), String.valueOf(System.currentTimeMillis()));
        chmodX(new File(target, "bin"));
        //noinspection ResultOfMethodCallIgnored
        tar.delete();
        if (sink != null) sink.progress("完成", 1, 1, 0);
    }

    /** 解压结果只有一层子目录时把它提到最外层，返回最终要改名的目录。 */
    private static File flatten(File tmp) {
        if (new File(tmp, "lib").isDirectory() || new File(tmp, "bin").isDirectory()) return tmp;
        File[] kids = tmp.listFiles();
        if (kids == null || kids.length != 1) return tmp;
        File only = kids[0];
        if (!only.isDirectory()) return tmp;
        if (!new File(only, "lib").isDirectory() && !new File(only, "bin").isDirectory()) return tmp;
        // 提到同级再改名（renameTo 不能把目录搬到自己里面）
        File lift = new File(tmp.getParentFile(), only.getName() + ".lift");
        deleteRec(lift);
        if (!only.renameTo(lift)) return tmp;
        deleteRec(tmp);
        return lift;
    }

    // ---------------- 解压：xz → tar ----------------

    private static void extract(File tarXz, File dest, Sink sink, Cancel cancel) throws Exception {
        InputStream raw = new BufferedInputStream(new FileInputStream(tarXz), 1 << 16);
        XZInputStream xz = new XZInputStream(raw);
        byte[] hdr = new byte[512];
        byte[] buf = new byte[1 << 16];
        long done = 0;
        long total = tarXz.length();   // 只是给进度一个参考量级
        int count = 0;

        try {
            String longName = null;
            while (true) {
                if (cancel != null && cancel.cancelled()) throw new Exception("已取消");
                if (!readFully(xz, hdr, 512)) break;
                if (isZero(hdr)) break;   // 两个全零块表示结束

                String name = str(hdr, 0, 100);
                String mode = str(hdr, 100, 8);
                long size = octal(hdr, 124, 12);
                char type = (char) hdr[156];
                String link = str(hdr, 157, 100);
                String magic = str(hdr, 257, 6);
                String prefix = "ustar".equals(magic.trim()) ? str(hdr, 345, 155) : "";

                if (prefix != null && prefix.length() > 0 && name != null && !name.startsWith("/")) {
                    name = prefix + "/" + name;
                }
                if (type == 'L') {                    // GNU 长文件名
                    byte[] nb = new byte[(int) Math.max(0, Math.min(size, 4096))];
                    readFully(xz, nb, nb.length);
                    longName = new String(nb, "UTF-8").trim();
                    skipPadding(xz, size);
                    continue;
                }
                if (type == 'x' || type == 'g' || type == 'K') {   // pax / 长链接名：跳过内容
                    skipExactly(xz, size);
                    skipPadding(xz, size);
                    continue;
                }
                if (longName != null) {
                    name = longName;
                    longName = null;
                }
                if (name == null) name = "";
                name = name.replace('\\', '/');
                while (name.startsWith("./")) name = name.substring(2);
                while (name.startsWith("/")) name = name.substring(1);
                if (name.isEmpty() || name.contains("..")) {
                    skipExactly(xz, size);
                    skipPadding(xz, size);
                    continue;
                }

                File out = new File(dest, name);
                if (!inside(dest, out)) {
                    skipExactly(xz, size);
                    skipPadding(xz, size);
                    continue;
                }

                if (type == '5') {
                    //noinspection ResultOfMethodCallIgnored
                    out.mkdirs();
                    applyMode(out, mode);
                    skipExactly(xz, size);
                    skipPadding(xz, size);
                    continue;
                }
                if (type == '2') {
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    try {
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                        Os.symlink(link, out.getAbsolutePath());
                    } catch (Throwable ignored) {
                        // 建不了软链就跳过；legal/ 里的软链不影响运行
                    }
                    skipExactly(xz, size);
                    skipPadding(xz, size);
                    continue;
                }

                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                OutputStream os = new FileOutputStream(out);
                long left = size;
                try {
                    while (left > 0) {
                        if (cancel != null && cancel.cancelled()) throw new Exception("已取消");
                        int want = (int) Math.min(buf.length, left);
                        int n = xz.read(buf, 0, want);
                        if (n <= 0) throw new Exception("压缩包损坏（" + name + "）");
                        os.write(buf, 0, n);
                        left -= n;
                        done += n;
                        if (sink != null) sink.progress("解压中", done, total, 0);
                    }
                } finally {
                    os.close();
                }
                applyMode(out, mode);
                skipPadding(xz, size);
                count++;
                if (sink != null && (count % 25 == 0)) sink.progress("解压中", done, total, 0);
            }
        } finally {
            try {
                xz.close();
            } catch (Exception ignored) {
            }
        }
        if (count == 0) throw new Exception("解压出 0 个文件，包可能不对");
    }

    private static boolean readFully(InputStream in, byte[] b, int len) throws Exception {
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static void skipExactly(InputStream in, long n) throws Exception {
        byte[] b = new byte[8192];
        long left = n;
        while (left > 0) {
            int want = (int) Math.min(b.length, left);
            int r = in.read(b, 0, want);
            if (r < 0) throw new Exception("压缩包提前结束");
            left -= r;
        }
    }

    private static void skipPadding(InputStream in, long size) throws Exception {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) skipExactly(in, pad);
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        int max = Math.min(off + len, b.length);
        while (end < max && b[end] != 0) end++;
        try {
            return new String(b, off, end - off, "UTF-8").trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static long octal(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) return 0;      // base-256：JRE 包里不会出现，忽略
        String s = str(b, off, len).trim();
        if (s.isEmpty()) return 0;
        try {
            return Long.parseLong(s, 8);
        } catch (Exception e) {
            return 0;
        }
    }

    private static void applyMode(File f, String mode) {
        try {
            if (mode == null || mode.length() < 3) return;
            int m = Integer.parseInt(mode, 8);
            if ((m & 0100) != 0) {
                //noinspection ResultOfMethodCallIgnored
                f.setExecutable(true, false);
            }
            if ((m & 0200) == 0) {
                //noinspection ResultOfMethodCallIgnored
                f.setWritable(false, false);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 工具 ----------------

    public static boolean inside(File dir, File f) {
        try {
            String base = dir.getCanonicalPath();
            String p = f.getCanonicalPath();
            return p.equals(base) || p.startsWith(base + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    public static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16);
        try {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    public static long sizeOf(File f) {
        if (f == null) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) sum += sizeOf(k);
        return sum;
    }

    public static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void chmodX(File f) {
        if (f == null || !f.exists()) return;
        if (f.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            f.setExecutable(true, false);
            return;
        }
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) chmodX(k);
    }

    private static void writeText(File f, String s) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(s.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }
}
