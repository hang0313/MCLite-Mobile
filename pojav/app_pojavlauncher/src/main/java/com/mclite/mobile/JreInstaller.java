package com.mclite.mobile;

import android.content.res.AssetManager;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * JRE 目录与旧接口的兼容层。
 *
 * 2.2 起 JRE 不再打进 apk（那会把安装包撑到 57 MB），改成按需下载由 {@link JavaRuntime} 管理。
 * 这里保留原方法签名，内部转给 JavaRuntime，老代码（jvmTest / envStatus）不用改。
 */
public final class JreInstaller {

    public interface Progress {
        void on(long bytes, String name);
    }

    private JreInstaller() { }

    /** 当前默认运行环境目录：装了 17 就用 17，否则挑一个能跑的。 */
    public static File jreDir(File filesDir) {
        File legacy = new File(filesDir, "jre");
        if (new File(legacy, ".ok").isFile()) return legacy;      // 老版本留下的
        return JavaRuntime.dir(filesDir, JavaRuntime.defaultId(filesDir));
    }

    public static boolean isReady(File filesDir) {
        if (new File(jreDir(filesDir), ".ok").isFile()) {
            for (String p : new String[]{"lib/server/libjvm.so", "lib/arm64/server/libjvm.so",
                    "lib/aarch64/server/libjvm.so"}) {
                if (new File(jreDir(filesDir), p).isFile()) return true;
            }
        }
        return false;
    }

    /** 已占用的字节数（用于界面显示）。 */
    public static long usedBytes(File filesDir) {
        long sum = 0;
        for (String id : new String[]{"8", "17", "21"}) {
            if (JavaRuntime.isReady(filesDir, id)) sum += JavaRuntime.sizeOf(JavaRuntime.dir(filesDir, id));
        }
        if (sum == 0) sum = sizeOf(jreDir(filesDir));
        return sum;
    }

    private static long sizeOf(File f) {
        if (f == null) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) sum += sizeOf(k);
        return sum;
    }

    /** 下载并安装指定大版本（"8" / "17" / "21"）。 */
    public static void install(AssetManager am, File filesDir, Progress p) throws Exception {
        install(filesDir, "17", p);
    }

    public static void install(File filesDir, String id, final Progress p) throws Exception {
        JavaRuntime.install(filesDir, id, new JavaRuntime.Sink() {
            public void progress(String stage, long done, long total, long speed) {
                if (p != null) p.on(done, stage);
            }
        }, new JavaRuntime.Cancel() {
            public boolean cancelled() {
                return false;
            }
        });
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

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void writeText(File f, String s) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        out.write(s.getBytes("UTF-8"));
        out.close();
    }

    /** 读 asset 里的小文件（probe.jar 等）。 */
    public static void copyAsset(AssetManager am, String name, File dest) throws Exception {
        InputStream in = am.open(name);
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream out = new FileOutputStream(dest);
        byte[] buf = new byte[1 << 15];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.close();
        in.close();
    }
}
