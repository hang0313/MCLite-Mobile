package com.mclite.mobile;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.mclite.launcher.Config;
import com.mclite.launcher.JavaInstall;
import com.mclite.launcher.Launcher;
import com.mclite.launcher.Platform;
import com.mclite.launcher.Tasks;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Android 平台实现：目录、Intent、包管理、Java 运行时、运行环境。
 *
 * 核心后端（com.mclite.launcher）完全不认识 Android，需要系统能力时都调这里。
 */
public final class AndroidPlatform implements Platform {

    private final MainActivity act;
    private final Handler ui = new Handler(Looper.getMainLooper());

    public AndroidPlatform(MainActivity act) {
        this.act = act;
    }

    public MainActivity activity() {
        return act;
    }

    // ---------------- 目录 ----------------

    @Override
    public File dataDir() {
        return act.getFilesDir();
    }

    @Override
    public File publicRoot() {
        if (storageReady()) {
            File pub = new File(Environment.getExternalStorageDirectory(), "MCLite");
            if (!pub.exists()) pub.mkdirs();
            if (pub.isDirectory()) return pub;
        }
        File base = act.getExternalFilesDir(null);
        return base == null ? act.getFilesDir() : base;
    }

    @Override
    public File defaultGameDir() {
        String custom = null;
        try {
            custom = act.getSharedPreferences("mclite", 0).getString("mcdir", "");
        } catch (Throwable ignored) { }
        if (custom != null && !custom.isEmpty()) {
            File ext = new File(custom);
            if (ext.isDirectory() || ext.mkdirs()) return ext;
        }
        File dir = new File(publicRoot(), "minecraft");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    @Override
    public String suggestedGameDir() {
        // 不再引导到 FCL 目录；没有可写运行环境时用启动器的默认目录。
        return "";
    }

    // ---------------- 陶瓦联机（Terracotta） ----------------

    @Override
    public org.json.JSONObject terracottaStatus() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            org.json.JSONObject st = new org.json.JSONObject(
                    net.burningtnt.terracotta.TerracottaAndroidAPI.getState());
            st.put("ok", true);
            return st;
        } catch (Throwable e) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage() == null ? e : e.getMessage()));
            } catch (Exception ignored) { }
            return o;
        }
    }

    @Override
    public org.json.JSONObject terracottaStart(String player) {
        try {
            net.burningtnt.terracotta.TerracottaAndroidAPI.setScanning(null, player);
        } catch (Throwable ignored) { }
        return terracottaStatus();
    }

    @Override
    public org.json.JSONObject terracottaJoin(String room, String player) {
        try {
            if (!net.burningtnt.terracotta.TerracottaAndroidAPI.setGuesting(room, player)) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("ok", false);
                o.put("error", "邀请码无效，或当前不在待机状态");
                return o;
            }
        } catch (Throwable e) {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
                return o;
            } catch (Exception ignored) { }
        }
        return terracottaStatus();
    }

    @Override
    public org.json.JSONObject terracottaLeave() {
        try {
            net.burningtnt.terracotta.TerracottaAndroidAPI.setWaiting();
        } catch (Throwable ignored) { }
        return terracottaStatus();
    }

    @Override
    public boolean terracottaPrepare() {
        if (act instanceof MainActivity) {
            final MainActivity a = (MainActivity) act;
            a.runOnUiThread(new Runnable() {
                public void run() { a.prepareTerracottaVpn(); }
            });
        }
        return false;
    }
    /** 把 APK assets/java/jreX.tar.xz 复制到缓存；JavaRuntime 会校验后直接解压。 */
    private void copyBundledJava(int id, Tasks.Emitter emit) {
        try {
            JavaRuntime.Spec spec = JavaRuntime.spec(String.valueOf(id));
            if (spec == null) return;
            File cache = new File(JavaRuntime.root(act.getFilesDir()), ".cache");
            if (!cache.exists() && !cache.mkdirs()) return;
            File tar = new File(cache, "jre" + id + ".tar.xz");
            if (tar.isFile() && (spec.size <= 0 || tar.length() == spec.size)) return;
            InputStream in = act.getAssets().open("java/jre" + id + ".tar.xz");
            File tmp = new File(cache, "jre" + id + ".tar.xz.tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[1 << 18];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (Exception ignored) { }
                try { out.close(); } catch (Exception ignored) { }
            }
            if (tmp.length() <= 0) { tmp.delete(); return; }
            if (tar.exists()) tar.delete();
            if (!tmp.renameTo(tar)) { tmp.delete(); return; }
            emit.log("使用 APK 内置的 Java " + id + " 运行时（无需联网）");
        } catch (Throwable ignored) {
            // 没打包/复制失败就回退到镜像下载
        }
    }
    @Override
    public File addonsDir() {
        File base = act.getExternalFilesDir(null);
        if (base == null) base = act.getFilesDir();
        File dir = new File(base, "addons");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    @Override
    public File downloadsDir() {
        File base = act.getExternalFilesDir(null);
        if (base == null) base = act.getFilesDir();
        File dir = new File(base, "downloads");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    @Override
    public boolean storageReady() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return Environment.isExternalStorageManager();
            }
            return act.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void rememberGameDir(String path) {
        try {
            act.getSharedPreferences("mclite", 0).edit().putString("mcdir", path).apply();
        } catch (Throwable ignored) { }
    }

    // ---------------- 打开 / 分享 ----------------

    @Override
    public void openFolder(File dir) {
        // 安卓没有通用的「打开文件夹」Intent，尽力试一下，不行就把路径告诉用户
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse("file://" + dir.getAbsolutePath()), "resource/folder");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable t) {
            toast("目录：" + dir.getAbsolutePath());
        }
    }

    @Override
    public void openUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable t) {
            toast("打不开链接：" + url);
        }
    }

    @Override
    public void openFile(File file, String mime) {
        try {
            Uri uri = shareableUri(file);
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, mime == null || mime.isEmpty()
                    ? "application/octet-stream" : mime);
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            Intent chooser = Intent.createChooser(view, "用 Minecraft 打开并导入");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(chooser);
        } catch (Throwable t) {
            toast("打不开文件：" + t.getMessage());
        }
    }

    @Override
    public void shareFile(File file, String mime) {
        try {
            Uri uri = shareableUri(file);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            Intent chooser = Intent.createChooser(send, "保存或发送到其他应用");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(chooser);
        } catch (Throwable t) {
            toast("分享失败：" + t.getMessage());
        }
    }

    /** AddonProvider 只允许外部私有目录；不在里面的先复制到缓存。 */
    private Uri shareableUri(File f) throws Exception {
        File base = act.getExternalFilesDir(null);
        String real = f.getCanonicalPath();
        if (base != null && real.startsWith(base.getCanonicalPath())) {
            return AddonProvider.uriFor(f);
        }
        File cache = new File(act.getCacheDir(), "share");
        if (!cache.exists()) cache.mkdirs();
        File copy = new File(cache, f.getName());
        com.mclite.launcher.Util.writeBytes(copy, com.mclite.launcher.Util.readBytes(f));
        return AddonProvider.uriFor(copy);
    }

    // ---------------- 包管理 ----------------

    @Override
    public boolean isAppInstalled(String pkg) {
        try {
            return act.getPackageManager().getPackageInfo(pkg, 0) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public String appVersion(String pkg) {
        try {
            if (pkg == null || pkg.isEmpty()) pkg = act.getPackageName();
            PackageInfo pi = act.getPackageManager().getPackageInfo(pkg, 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public boolean launchApp(String pkg) {
        try {
            Intent i = act.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void openStore(String pkg) {
        try {
            Intent market = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=" + pkg));
            market.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(market);
        } catch (Throwable t) {
            openUrl("https://play.google.com/store/apps/details?id=" + pkg);
        }
    }

    @Override
    public void toast(String msg) {
        final String m = msg == null ? "" : msg;
        ui.post(new Runnable() {
            public void run() {
                try {
                    Toast.makeText(act, m, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) { }
            }
        });
    }

    @Override
    public void copyText(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("MCLite", text));
        } catch (Throwable ignored) { }
    }

    @Override
    public JSONObject deviceInfo() {
        JSONObject o = new JSONObject();
        try {
            o.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("android", Build.VERSION.RELEASE);
            o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            o.put("package", act.getPackageName());
            o.put("heap", Runtime.getRuntime().maxMemory() / 1048576L);
            o.put("cores", Runtime.getRuntime().availableProcessors());
            try {
                android.app.ActivityManager am = (android.app.ActivityManager) act.getSystemService(android.content.Context.ACTIVITY_SERVICE);
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                if (am != null) {
                    am.getMemoryInfo(mi);
                    o.put("ramMB", mi.totalMem / 1048576L);
                }
            } catch (Throwable ignored) { }
            o.put("storageOk", storageReady());
        } catch (Exception ignored) { }
        return o;
    }

    // ---------------- Java 运行时 ----------------

    @Override
    public List<JSONObject> javaList() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        try {
            JSONObject j = JavaRuntime.list(act.getFilesDir());
            JSONArray items = j.optJSONArray("items");
            if (items == null) return out;
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                if (!it.optBoolean("ready", false)) continue;
                JSONObject o = new JSONObject();
                o.put("path", it.optString("path"));
                o.put("major", Integer.parseInt(it.optString("id", "0")));
                o.put("name", it.optString("label"));
                o.put("id", it.optString("id"));
                o.put("bytes", it.optLong("bytes"));
                o.put("version", it.optString("label"));
                o.put("source", "mclite");
                out.add(o);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    @Override
    public void javaInstall(int major, final Tasks.Emitter emit) throws Exception {
        // 1.17 的元数据写的是 Java 16，但 Android 只有 8/17/21 的构建；
        // 1.17.1 在 17 上可以跑，这里把 16 落到 17。
        int actual = major == 16 ? 17 : major;
        if (actual != 8 && actual != 17 && actual != 21) {
            throw new Exception("手机端暂无 Java " + major + " 的 Android 构建（只提供 8/17/21）");
        }
        final String id = String.valueOf(actual);
        if (JavaRuntime.isReady(act.getFilesDir(), id)) {
            emit.log("Java " + id + " 已存在，直接复用");
            JavaInstall.invalidate();
            return;
        }
        copyBundledJava(actual, emit);
        emit.log("开始安装 Java " + actual + " 运行时（优先使用 APK 内置包，缺失再走镜像，约 "
                + (JavaRuntime.spec(id) == null ? 30 : JavaRuntime.spec(id).size / 1048576L) + " MB）…");
        try {
            JavaRuntime.install(act.getFilesDir(), id, new JavaRuntime.Sink() {
                public void progress(String stage, long done, long total, long speed) {
                    Double pct = total > 0 && done <= total ? done * 100.0 / total : null;
                    emit.progress(stage, done, total, "bytes", pct);
                }
            }, new JavaRuntime.Cancel() {
                public boolean cancelled() {
                    return emit.cancelled();
                }
            });
        } catch (Exception e) {
            // 换源/校验失败的细节对用户有用（能看出是网络还是架构问题）
            throw new Exception(e.getMessage() == null ? "Java 运行时安装失败" : e.getMessage());
        }
        if (emit.cancelled()) throw new Exception("已取消");
        JavaInstall.invalidate();
        if (!JavaRuntime.isReady(act.getFilesDir(), id)) {
            throw new Exception("Java " + id + " 解压完成但没找到 libjvm.so，请重试或换个版本");
        }
        emit.log("Java " + id + " 已就绪：" + JavaRuntime.dir(act.getFilesDir(), id).getAbsolutePath());
    }

    // ---------------- 运行环境 ----------------

    @Override
    public List<JSONObject> runtimes() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        try {
            JSONObject scan = RuntimeDetector.scan(act, Config.gameDir().getAbsolutePath(),
                    storageReady());
            JSONArray arr = scan.optJSONArray("runtimes");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                // 界面统一显示成 MCLite 自己的运行环境；底层仍是设备上的 FCL。
                out.add(r);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    @Override
    public boolean launchRuntime(String versionId, File gameDir) {
        String[] prefer = {
                "net.kdt.pojavlaunch", "net.kdt.pojavlaunch.debug",
                "com.movtery.zalithlauncher", "org.angelauramc.amethyst",
                "org.angelauramc.amethyst.debug",
        };
        for (String pkg : prefer) {
            if (!isAppInstalled(pkg)) continue;
            try {
                Intent i = act.getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) continue;
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // 不同启动器不认这两个 extra，但填了也不会坏事；认的就能直接定位到版本
                i.putExtra("mclite.version", versionId == null ? "" : versionId);
                i.putExtra("mclite.gameDir", gameDir == null ? "" : gameDir.getAbsolutePath());
                act.startActivity(i);
                return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    @Override
    public JSONObject mobileEnv() {
        JSONObject o = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            List<JSONObject> rs = runtimes();
            for (JSONObject r : rs) arr.put(r);
            o.put("ok", true);
            o.put("runtimes", arr);
            // 注意：不要在这里调 RuntimeInstaller.plan() —— 首页每 5 秒轮询一次，
            // 会把 GitHub API 打成筛子。只有点「安装运行环境」时才去查最新版。
            o.put("storageOk", storageReady());
            o.put("gameDir", Config.gameDir().getAbsolutePath());
            o.put("dataDir", dataDir().getAbsolutePath());
            o.put("publicRoot", publicRoot().getAbsolutePath());
            o.put("device", deviceInfo());
            o.put("pojavInstalled", isAppInstalled("net.kdt.pojavlaunch"));
        } catch (Exception ignored) { }
        return o;
    }

    @Override
    public void installRuntime(final Tasks.Emitter emit) throws Exception {
        // 按最新要求：不下载、不依赖 FCL。
        throw new Exception("本启动器不代下第三方运行环境；Java 运行时请在设置页安装（走自建镜像）");
    }

    @Override
    public void requestStorage() {
        ui.post(new Runnable() {
            public void run() {
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        Intent i = new Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + act.getPackageName()));
                        act.startActivity(i);
                    } else {
                        act.requestPermissions(
                                new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1001);
                    }
                } catch (Throwable t) {
                    try {
                        act.startActivity(new Intent(
                                android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    } catch (Throwable ignored) { }
                }
            }
        });
    }

    // ---------------- 联机辅助 ----------------

    @Override
    public JSONObject upnpProbe() {
        return PortMapper.probe();
    }

    @Override
    public JSONObject upnpOpen(int port) {
        return PortMapper.open(act, port);
    }

    @Override
    public JSONObject upnpClose(int port) {
        return PortMapper.close(act, port);
    }

    @Override
    public JSONArray tunnelApps() {
        JSONArray arr = new JSONArray();
        try {
            JSONObject o = NetShare.tunnelApps(act);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONObject item = new JSONObject();
                item.put("id", k);
                item.put("name", k);
                item.put("version", o.optString(k));
                arr.put(item);
            }
        } catch (Throwable ignored) { }
        return arr;
    }

    // ---------------- 多播锁 ----------------

    private android.net.wifi.WifiManager.MulticastLock multicastLock;

    @Override
    public void acquireMulticast() {
        try {
            if (multicastLock == null) {
                android.net.wifi.WifiManager wm =
                        (android.net.wifi.WifiManager) act.getApplicationContext()
                                .getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                multicastLock = wm.createMulticastLock("mclite-lan");
                multicastLock.setReferenceCounted(false);
            }
            if (!multicastLock.isHeld()) multicastLock.acquire();
        } catch (Throwable ignored) { }
    }

    @Override
    public void releaseMulticast() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Throwable ignored) { }
    }
}
