package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 世界时光机：启动前自动给存档留快照，支持时间线回滚。
 * 和 PC 版 core/backup.py 的目录结构、index.json 字段保持兼容。
 */
public final class Backup {

    private static final int MAX_AUTO = 12;
    private static final int MAX_TOTAL = 40;

    private Backup() { }

    public static File dir() {
        File f = new File(Launcher.get().dataDir(), "backups/saves");
        if (!f.isDirectory()) f.mkdirs();
        return f;
    }

    private static File indexFile() {
        return new File(dir(), "index.json");
    }

    private static JSONObject loadIndex() {
        try {
            File f = indexFile();
            if (f.isFile()) {
                JSONObject o = new JSONObject(Util.readText(f));
                if (o.optJSONArray("snapshots") != null) return o;
            }
        } catch (Throwable ignored) { }
        JSONObject o = new JSONObject();
        try { o.put("snapshots", new JSONArray()); } catch (Throwable ignored) { }
        return o;
    }

    private static void saveIndex(JSONObject o) throws IOException {
        File f = indexFile();
        File tmp = new File(f.getParentFile(), "index.tmp");
        String text;
        try {
            text = o.toString(2);
        } catch (Throwable t) {
            text = o.toString();
        }
        Util.writeText(tmp, text);
        if (f.exists()) f.delete();
        tmp.renameTo(f);
    }

    private static File savesDir() {
        return new File(Config.gameDir(), "saves");
    }

    private static String fingerprint(File saves) {
        if (!saves.isDirectory()) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            List<File> files = new ArrayList<File>();
            walk(saves, files);
            Collections.sort(files, new Comparator<File>() {
                public int compare(File a, File b) {
                    return a.getAbsolutePath().compareTo(b.getAbsolutePath());
                }
            });
            for (File f : files) {
                if (f.getName().equals("session.lock")) continue;
                String rel = saves.toURI().relativize(f.toURI()).getPath();
                String line = rel + "|" + f.length() + "|" + f.lastModified() + "\n";
                md.update(line.getBytes("UTF-8"));
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void walk(File f, List<File> out) {
        File[] list = f.listFiles();
        if (list == null) return;
        for (File c : list) {
            if (c.isDirectory()) walk(c, out);
            else out.add(c);
        }
    }

    private static JSONArray worlds(File saves) {
        JSONArray arr = new JSONArray();
        File[] list = saves.listFiles();
        if (list == null) return arr;
        List<String> names = new ArrayList<String>();
        for (File c : list) {
            if (c.isDirectory() && new File(c, "level.dat").isFile()) names.add(c.getName());
        }
        Collections.sort(names);
        for (String n : names) {
            try { arr.put(n); } catch (Throwable ignored) { }
        }
        return arr;
    }

    public static JSONObject list() {
        JSONObject out = new JSONObject();
        try {
            JSONObject idx = loadIndex();
            JSONArray raw = idx.optJSONArray("snapshots");
            JSONArray arr = new JSONArray();
            if (raw != null) {
                for (int i = 0; i < raw.length(); i++) {
                    JSONObject s = raw.optJSONObject(i);
                    if (s == null) continue;
                    File f = new File(dir(), s.optString("file", ""));
                    if (!f.isFile()) continue;
                    s.put("size", f.length());
                    s.put("path", f.getAbsolutePath());
                    arr.put(s);
                }
            }
            out.put("ok", true);
            out.put("snapshots", arr);
            out.put("count", arr.length());
            out.put("dir", dir().getAbsolutePath());
            out.put("savesDir", savesDir().getAbsolutePath());
            out.put("auto", Config.load().optBoolean("auto_backup", true));
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", String.valueOf(t.getMessage())); }
            catch (Throwable ignored) { }
        }
        return out;
    }

    private static JSONObject createInner(String kind, boolean force) throws Exception {
        File saves = savesDir();
        JSONObject skip = new JSONObject();
        if (!saves.isDirectory() || saves.listFiles() == null || saves.listFiles().length == 0) {
            skip.put("ok", true);
            skip.put("skipped", true);
            skip.put("reason", "还没有存档");
            return skip;
        }
        String fp = fingerprint(saves);
        JSONObject idx = loadIndex();
        JSONArray snaps = idx.optJSONArray("snapshots");
        if (snaps == null) { snaps = new JSONArray(); idx.put("snapshots", snaps); }
        JSONObject lastAuto = null;
        for (int i = 0; i < snaps.length(); i++) {
            JSONObject s = snaps.optJSONObject(i);
            if (s != null && "auto".equals(s.optString("kind"))) { lastAuto = s; break; }
        }
        if ("auto".equals(kind) && !force && lastAuto != null
                && fp.equals(lastAuto.optString("fingerprint", ""))) {
            skip.put("ok", true);
            skip.put("skipped", true);
            skip.put("reason", "存档没有变化");
            skip.put("snapshot", lastAuto);
            return skip;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA);
        String stamp = fmt.format(new Date());
        String pid = stamp + "-" + kind;
        String name = pid + ".zip";
        File dest = new File(dir(), name);
        int n = 1;
        while (dest.exists()) {
            name = pid + "-" + n + ".zip";
            dest = new File(dir(), name);
            n++;
        }
        zip(saves, dest);
        JSONObject item = new JSONObject();
        item.put("id", dest.getName().substring(0, dest.getName().length() - 4));
        item.put("file", name);
        item.put("kind", kind);
        item.put("created", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.CHINA).format(new Date()));
        item.put("createdText", new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date()));
        item.put("size", dest.length());
        item.put("worlds", worlds(saves));
        item.put("fingerprint", fp);
        snaps.put(item);
        // 保留策略
        int autoCount = 0;
        JSONArray kept = new JSONArray();
        for (int i = 0; i < snaps.length(); i++) {
            JSONObject s = snaps.optJSONObject(i);
            if (s == null) continue;
            boolean auto = "auto".equals(s.optString("kind"));
            if (auto) {
                autoCount++;
                if (autoCount > MAX_AUTO) {
                    new File(dir(), s.optString("file", "")).delete();
                    continue;
                }
            }
            if (kept.length() >= MAX_TOTAL) {
                new File(dir(), s.optString("file", "")).delete();
                continue;
            }
            kept.put(s);
        }
        idx.put("snapshots", kept);
        saveIndex(idx);
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("skipped", false);
        out.put("snapshot", item);
        return out;
    }

    public static synchronized JSONObject create(String kind, boolean force) {
        try {
            return createInner(kind, force);
        } catch (Throwable t) {
            JSONObject o = new JSONObject();
            try { o.put("ok", false); o.put("error", String.valueOf(t.getMessage())); }
            catch (Throwable ignored) { }
            return o;
        }
    }

    public static JSONObject autoBeforeLaunch() {
        if (!Config.load().optBoolean("auto_backup", true)) {
            JSONObject o = new JSONObject();
            try { o.put("ok", true); o.put("skipped", true); o.put("reason", "自动快照已关闭"); }
            catch (Throwable ignored) { }
            return o;
        }
        return create("auto", false);
    }

    public static synchronized JSONObject restore(String id) {
        JSONObject out = new JSONObject();
        try {
            JSONObject item = null;
            JSONObject idx = loadIndex();
            JSONArray snaps = idx.optJSONArray("snapshots");
            if (snaps != null) {
                for (int i = 0; i < snaps.length(); i++) {
                    JSONObject s = snaps.optJSONObject(i);
                    if (s != null && id.equals(s.optString("id"))) { item = s; break; }
                }
            }
            if (item == null) throw new Exception("快照不存在");
            File src = new File(dir(), item.optString("file", ""));
            if (!src.isFile()) throw new Exception("快照文件已丢失");
            create("before-restore", true);
            File saves = savesDir();
            File parent = saves.getParentFile();
            if (parent != null) parent.mkdirs();
            File tmp = new File(dir(), ".restore-" + System.currentTimeMillis());
            File old = new File(dir(), ".old-" + System.currentTimeMillis());
            unzip(src, tmp);
            File extracted = new File(tmp, "saves");
            if (!extracted.isDirectory()) throw new Exception("快照结构不正确");
            if (saves.exists()) {
                if (!saves.renameTo(old)) throw new Exception("无法移动当前存档");
            }
            if (!extracted.renameTo(saves)) {
                if (old.exists()) old.renameTo(saves);
                throw new Exception("无法写入存档目录");
            }
            delete(tmp);
            delete(old);
            out.put("ok", true);
            out.put("restored", item);
            out.put("worlds", worlds(saves));
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", String.valueOf(t.getMessage())); }
            catch (Throwable ignored) { }
        }
        return out;
    }

    public static synchronized JSONObject delete(String id) {
        JSONObject out = new JSONObject();
        try {
            JSONObject idx = loadIndex();
            JSONArray snaps = idx.optJSONArray("snapshots");
            JSONArray kept = new JSONArray();
            boolean found = false;
            if (snaps != null) {
                for (int i = 0; i < snaps.length(); i++) {
                    JSONObject s = snaps.optJSONObject(i);
                    if (s == null) continue;
                    if (id.equals(s.optString("id"))) {
                        found = true;
                        new File(dir(), s.optString("file", "")).delete();
                    } else {
                        kept.put(s);
                    }
                }
            }
            if (!found) throw new Exception("快照不存在");
            idx.put("snapshots", kept);
            saveIndex(idx);
            out.put("ok", true);
            out.put("deleted", id);
        } catch (Throwable t) {
            try { out.put("ok", false); out.put("error", String.valueOf(t.getMessage())); }
            catch (Throwable ignored) { }
        }
        return out;
    }

    public static void openDir() {
        Launcher.get().platform.openFolder(dir());
    }

    private static void zip(File saves, File dest) throws IOException {
        File tmp = new File(dest.getParentFile(), dest.getName() + ".part");
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmp));
        try {
            List<File> files = new ArrayList<File>();
            walk(saves, files);
            for (File f : files) {
                String rel = saves.toURI().relativize(f.toURI()).getPath();
                ZipEntry e = new ZipEntry("saves/" + rel);
                zos.putNextEntry(e);
                InputStream in = new FileInputStream(f);
                try { Util.copy(in, zos); } finally { in.close(); }
                zos.closeEntry();
            }
        } finally {
            zos.close();
        }
        if (dest.exists()) dest.delete();
        if (!tmp.renameTo(dest)) throw new IOException("无法写入快照文件");
    }

    private static void unzip(File zip, File out) throws IOException {
        delete(out);
        out.mkdirs();
        String root = out.getCanonicalPath() + File.separator;
        ZipInputStream zis = new ZipInputStream(new FileInputStream(zip));
        try {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zis.getNextEntry()) != null) {
                File target = new File(out, e.getName());
                String path = target.getCanonicalPath();
                if (!path.startsWith(root)) throw new IOException("快照包含非法路径");
                if (e.isDirectory()) {
                    target.mkdirs();
                } else {
                    File parent = target.getParentFile();
                    if (parent != null) parent.mkdirs();
                    OutputStream os = new FileOutputStream(target);
                    try {
                        int n;
                        while ((n = zis.read(buf)) > 0) os.write(buf, 0, n);
                    } finally {
                        os.close();
                    }
                }
                zis.closeEntry();
            }
        } finally {
            zis.close();
        }
    }

    private static void delete(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] list = f.listFiles();
            if (list != null) for (File c : list) delete(c);
        }
        f.delete();
    }
}
