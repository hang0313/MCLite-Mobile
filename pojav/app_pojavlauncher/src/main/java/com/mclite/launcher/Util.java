package com.mclite.launcher;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** 纯 Java 小工具：文件、压缩包、编码、路径安全。不依赖 Android。 */
public final class Util {

    private Util() { }

    // ---------------- 文本 / 字节 ----------------

    public static byte[] readBytes(File f) throws IOException {
        if (f == null || !f.isFile()) return null;
        InputStream in = new FileInputStream(f);
        try {
            return readAll(in);
        } finally {
            close(in);
        }
    }

    public static String readText(File f) {
        try {
            byte[] b = readBytes(f);
            return b == null ? "" : new String(b, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    public static void writeText(File f, String text) throws IOException {
        writeBytes(f, text.getBytes("UTF-8"));
    }

    public static void writeBytes(File f, byte[] data) throws IOException {
        File dir = f.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) throw new IOException("无法创建目录: " + dir);
        OutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            close(out);
        }
    }

    public static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, in.available()));
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    public static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    public static void close(Object c) {
        try {
            if (c instanceof java.io.Closeable) ((java.io.Closeable) c).close();
        } catch (Exception ignored) { }
    }

    // ---------------- 目录 ----------------

    public static long dirSize(File f) {
        if (f == null) return 0;
        if (f.isFile()) return f.length();
        File[] kids = f.listFiles();
        if (kids == null) return 0;
        long s = 0;
        for (File k : kids) s += dirSize(k);
        return s;
    }

    public static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public static List<File> listFiles(File dir, final String suffix) {
        List<File> out = new ArrayList<File>();
        File[] kids = dir == null ? null : dir.listFiles();
        if (kids == null) return out;
        for (File k : kids) {
            if (!k.isFile()) continue;
            if (suffix == null || suffix.isEmpty()
                    || k.getName().toLowerCase().endsWith(suffix.toLowerCase())) {
                out.add(k);
            }
        }
        return out;
    }

    /** 去掉路径里的非法字符，防止写文件时飞出目标目录。 */
    public static String safeName(String name) {
        String n = name == null ? "file" : name.trim();
        n = n.replace('\\', '_').replace('/', '_')
                .replace(':', '_').replace('*', '_').replace('?', '_')
                .replace('"', '_').replace('<', '_').replace('>', '_')
                .replace('|', '_');
        if (n.isEmpty()) n = "file";
        if (n.length() > 120) {
            String ext = "";
            int dot = n.lastIndexOf('.');
            if (dot > 0) ext = n.substring(dot);
            n = n.substring(0, Math.max(1, 120 - ext.length())) + ext;
        }
        return n;
    }

    // ---------------- zip ----------------

    /** 解压到目录，拒绝 ../ 和绝对路径（整合包 overrides 安全）。 */
    public static void unzip(File zipFile, File destDir) throws IOException {
        ZipFile zf = new ZipFile(zipFile);
        try {
            Enumeration<? extends ZipEntry> en = zf.entries();
            String base = destDir.getCanonicalPath();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (name == null || name.isEmpty()) continue;
                File target = new File(destDir, name);
                String canon = target.getCanonicalPath();
                if (!canon.equals(base) && !canon.startsWith(base + File.separator)) {
                    throw new IOException("压缩包里有非法路径: " + name);
                }
                if (e.isDirectory()) {
                    target.mkdirs();
                    continue;
                }
                File parent = target.getParentFile();
                if (parent != null) parent.mkdirs();
                InputStream in = zf.getInputStream(e);
                OutputStream out = new FileOutputStream(target);
                try {
                    copy(in, out);
                } finally {
                    close(in);
                    close(out);
                }
            }
        } finally {
            close(zf);
        }
    }

    public static List<String> zipEntries(File zipFile) throws IOException {
        List<String> out = new ArrayList<String>();
        ZipFile zf = new ZipFile(zipFile);
        try {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) out.add(en.nextElement().getName());
        } finally {
            close(zf);
        }
        return out;
    }

    public static byte[] zipEntry(File zipFile, String entry) throws IOException {
        ZipFile zf = new ZipFile(zipFile);
        try {
            ZipEntry e = zf.getEntry(entry);
            if (e == null) return null;
            InputStream in = zf.getInputStream(e);
            try {
                return readAll(in);
            } finally {
                close(in);
            }
        } finally {
            close(zf);
        }
    }

    public static void zipDir(File dir, File out) throws IOException {
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out));
        try {
            zipInto(zos, dir, "");
        } finally {
            close(zos);
        }
    }

    private static void zipInto(ZipOutputStream zos, File dir, String prefix) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String name = prefix + k.getName();
            if (k.isDirectory()) {
                zipInto(zos, k, name + "/");
            } else {
                zos.putNextEntry(new ZipEntry(name));
                InputStream in = new FileInputStream(k);
                try {
                    copy(in, zos);
                } finally {
                    close(in);
                }
                zos.closeEntry();
            }
        }
    }

    // ---------------- 编码 ----------------

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    public static String base64Encode(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        for (int i = 0; i < data.length; i += 3) {
            int a = data[i] & 0xff;
            int b = i + 1 < data.length ? data[i + 1] & 0xff : 0;
            int c = i + 2 < data.length ? data[i + 2] & 0xff : 0;
            sb.append(B64[a >> 2]);
            sb.append(B64[((a & 3) << 4) | (b >> 4)]);
            sb.append(i + 1 < data.length ? B64[((b & 15) << 2) | (c >> 6)] : '=');
            sb.append(i + 2 < data.length ? B64[c & 63] : '=');
        }
        return sb.toString();
    }

    public static byte[] base64Decode(String s) {
        if (s == null) return new byte[0];
        s = s.replace("\n", "").replace("\r", "").trim();
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length() * 3 / 4);
        int buf = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '=') break;
            int v = decodeB64(ch);
            if (v < 0) continue;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }

    private static int decodeB64(char c) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+') return 62;
        if (c == '/') return 63;
        return -1;
    }

    /** 只解码路径里的 %XX，'+' 保持原样（和 urlparse 一致）。 */
    public static String urlDecodePath(String s) {
        if (s == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] b;
            try {
                b = String.valueOf(c).getBytes("UTF-8");
            } catch (Exception e) {
                b = new byte[]{(byte) c};
            }
            out.write(b, 0, b.length);
        }
        try {
            return new String(out.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    public static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    public static String mime(String name) {
        String n = name == null ? "" : name.toLowerCase();
        int dot = n.lastIndexOf('.');
        String ext = dot < 0 ? "" : n.substring(dot + 1);
        if (ext.equals("html") || ext.equals("htm")) return "text/html; charset=utf-8";
        if (ext.equals("js")) return "text/javascript; charset=utf-8";
        if (ext.equals("css")) return "text/css; charset=utf-8";
        if (ext.equals("json")) return "application/json; charset=utf-8";
        if (ext.equals("svg")) return "image/svg+xml";
        if (ext.equals("png")) return "image/png";
        if (ext.equals("jpg") || ext.equals("jpeg")) return "image/jpeg";
        if (ext.equals("webp")) return "image/webp";
        if (ext.equals("gif")) return "image/gif";
        if (ext.equals("ico")) return "image/x-icon";
        if (ext.equals("txt") || ext.equals("md") || ext.equals("log")) return "text/plain; charset=utf-8";
        if (ext.equals("apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }

    public static String nowSec() {
        return String.valueOf(System.currentTimeMillis() / 1000L);
    }

    public static String randomHex() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    /** 读 InputStram 的前 n 字节（图标、皮肤预览用）。 */
    public static byte[] readUpTo(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0, n;
        while (total < max && (n = in.read(buf, 0, Math.min(buf.length, max - total))) > 0) {
            out.write(buf, 0, n);
            total += n;
        }
        return out.toByteArray();
    }

    public static void writeZipEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    public static byte[] toBytes(InputStream in) throws IOException {
        return readAll(in);
    }

    public static ByteArrayInputStream stream(byte[] data) {
        return new ByteArrayInputStream(data);
    }
}
