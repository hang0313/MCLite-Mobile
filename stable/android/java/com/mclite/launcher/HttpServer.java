package com.mclite.launcher;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 内嵌 HTTP 服务：只监听 127.0.0.1，给 WebView 提供 PC 版页面 + 同款 /api。
 *
 * 为什么不是 file:// + JS 桥：PC 版前端（app.js）大量用到 fetch、流式读取、
 * img src、任务轮询，走标准 HTTP 可以原样复用，不用重写一套前端逻辑。
 */
public final class HttpServer {

    // 手机堆内存有限：转换器上传的是整个 jar 到内存，160MB 会直接把 App 顶掉。
    // 96MB 足够覆盖绝大多数模组/整合包文件，超大文件请到电脑版转换。
    private static final int MAX_BODY = 96 * 1024 * 1024;

    private final ServerSocket server;
    private final WebAssets assets;
    private volatile boolean running = true;
    private Thread acceptThread;

    public HttpServer(int port, WebAssets assets) throws IOException {
        this.assets = assets;
        this.server = new ServerSocket();
        this.server.setReuseAddress(true);
        this.server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 32);
    }

    public int port() {
        return server.getLocalPort();
    }

    public void start() {
        acceptThread = new Thread(new Runnable() {
            public void run() {
                acceptLoop();
            }
        }, "mclite-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try {
            server.close();
        } catch (Exception ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            Socket s = null;
            try {
                s = server.accept();
            } catch (Exception e) {
                if (!running) return;
                continue;
            }
            final Socket sock = s;
            Thread t = new Thread(new Runnable() {
                public void run() {
                    handle(sock);
                }
            }, "mclite-http-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    // ============================================================
    //  单个连接
    // ============================================================

    private void handle(Socket sock) {
        OutputStream out = null;
        try {
            sock.setSoTimeout(60000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 1 << 16);
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String rawPath = parts[1];

            Map<String, String> headers = new LinkedHashMap<String, String>();
            String line;
            int headerBytes = 0;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                headerBytes += line.length();
                if (headerBytes > 64 * 1024) return;
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT),
                            line.substring(idx + 1).trim());
                }
            }

            int qIdx = rawPath.indexOf('?');
            String path = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;
            String query = qIdx >= 0 ? rawPath.substring(qIdx + 1) : "";
            path = Util.urlDecodePath(path);
            Map<String, String> qmap = parseQuery(query);

            byte[] body = new byte[0];
            String cl = headers.get("content-length");
            if (cl != null) {
                long n;
                try {
                    n = Long.parseLong(cl.trim());
                } catch (Exception e) {
                    n = 0;
                }
                if (n > MAX_BODY) {
                    JSONObject tooBig = error("文件太大（超过 96 MB）。手机内存有限，"
                            + "请到电脑版转换，或先用压缩包拆小。");
                    writeJson(sock.getOutputStream(), 413, tooBig);
                    return;
                }
                body = readN(in, (int) n);
            } else if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
                body = readChunked(in);
            }

            out = new BufferedOutputStream(sock.getOutputStream(), 1 << 16);

            if (path.startsWith("/api/")) {
                Object result;
                try {
                    if ("POST".equals(method)) {
                        JSONObject json = null;
                        String ct = headers.get("content-type");
                        if (ct != null && ct.toLowerCase(Locale.ROOT).contains("application/json")
                                && body.length > 0) {
                            try {
                                json = new JSONObject(new String(body, "UTF-8"));
                            } catch (Exception e) {
                                throw new ApiException("请求体不是合法 JSON");
                            }
                        }
                        result = Api.post(path, qmap, json, body, headers);
                    } else {
                        result = Api.get(path, qmap);
                    }
                } catch (ApiException e) {
                    writeJson(out, 400, error(e.getMessage()));
                    return;
                } catch (Throwable e) {
                    e.printStackTrace();
                    writeJson(out, 500, error(e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
                    return;
                }
                writeResult(out, result);
                return;
            }

            // ---------------- 静态资源 ----------------
            if (!"GET".equals(method)) {
                writeText(sock, 405, "text/plain; charset=utf-8", "Method Not Allowed");
                return;
            }
            String rel = path.startsWith("/") ? path.substring(1) : path;
            if (rel.isEmpty()) rel = "index.html";
            if (rel.contains("..")) {
                writeText(sock, 403, "text/plain; charset=utf-8", "Forbidden");
                return;
            }
            byte[] data = assets == null ? null : assets.read(rel);
            if (data == null) {
                writeText(sock, 404, "text/plain; charset=utf-8", "Not Found");
                return;
            }
            // 手机/桌面联调统一在 index.html 末尾注入移动层，避免复制 PC 资源时把
            // mobile.css / mobile.js 的引用覆盖掉（PC 版 Python 服务不走这里，不受影响）。
            if ("index.html".equals(rel)) {
                String html = new String(data, "UTF-8");
                if (!html.contains("mobile.css")) {
                    html = html.replace("</head>",
                            "<link rel=\"stylesheet\" href=\"mobile.css\">\n</head>");
                }
                if (!html.contains("mobile.js")) {
                    html = html.replace("</body>",
                            "<script src=\"mobile.js\"></script>\n</body>");
                }
                data = html.getBytes("UTF-8");
            }
            writeBytes(out, 200, Util.mime(rel), data);
        } catch (SocketException ignored) {
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            try {
                if (out != null) out.flush();
            } catch (Exception ignored) { }
            try {
                sock.close();
            } catch (Exception ignored) { }
        }
    }

    // ============================================================
    //  响应
    // ============================================================

    private void writeResult(OutputStream out, Object result) throws IOException {
        if (result == null) {
            writeJson(out, 200, error("空响应"));
        } else if (result instanceof Api.Bytes) {
            Api.Bytes b = (Api.Bytes) result;
            writeBytes(out, 200, b.mime, b.data);
        } else if (result instanceof Api.Streamer) {
            writeStream(out, (Api.Streamer) result);
        } else if (result instanceof JSONObject) {
            writeJson(out, 200, (JSONObject) result);
        } else if (result instanceof String) {
            writeBytes(out, 200, "text/plain; charset=utf-8",
                    ((String) result).getBytes("UTF-8"));
        } else if (result instanceof byte[]) {
            writeBytes(out, 200, "application/octet-stream", (byte[]) result);
        } else {
            // 未知返回类型：别让 JSONException 把连接打断
            writeJson(out, 200, error(String.valueOf(result)));
        }
    }

    private void writeJson(OutputStream out, int status, JSONObject obj) throws IOException {
        writeBytes(out, status, "application/json; charset=utf-8",
                obj.toString().getBytes("UTF-8"));
    }

    private void writeBytes(OutputStream out, int status, String mime, byte[] data)
            throws IOException {
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    private void writeText(Socket sock, int status, String mime, String text) throws IOException {
        OutputStream o = sock.getOutputStream();
        writeBytes(o, status, mime, text.getBytes("UTF-8"));
    }

    /** 流式 NDJSON：和 PC 版 /api/launch 一样，一行一个事件，最后补 done。 */
    private void writeStream(OutputStream out, Api.Streamer streamer) throws IOException {
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/x-ndjson; charset=utf-8\r\n"
                + "Cache-Control: no-cache\r\n"
                + "X-Accel-Buffering: no\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.flush();
        final OutputStream target = out;
        try {
            streamer.run(new Api.StreamEmitter() {
                public void emit(JSONObject event) {
                    if (event == null) return;
                    try {
                        target.write((event.toString() + "\n").getBytes("UTF-8"));
                        target.flush();
                    } catch (IOException ignored) { }
                }
            });
            writeLine(out, new JSONObject().put("kind", "done"));
        } catch (Throwable e) {
            JSONObject err = new JSONObject();
            try {
                err.put("kind", "error");
                err.put("message", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } catch (Exception ignored) { }
            writeLine(out, err);
        }
    }

    private void writeLine(OutputStream out, JSONObject o) {
        try {
            out.write((o.toString() + "\n").getBytes("UTF-8"));
            out.flush();
        } catch (IOException ignored) { }
    }

    private static JSONObject error(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "未知错误" : msg);
        } catch (Exception ignored) { }
        return o;
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 413: return "Payload Too Large";
            case 500: return "Internal Server Error";
            default: return "OK";
        }
    }

    // ============================================================
    //  请求读取
    // ============================================================

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
            if (buf.size() > 32768) break;
        }
        if (c < 0 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), "UTF-8");
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        if (off == n) return buf;
        byte[] small = new byte[off];
        System.arraycopy(buf, 0, small, 0, off);
        return small;
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String line = readLine(in);
            if (line == null) break;
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            int n;
            try {
                n = Integer.parseInt(line.trim(), 16);
            } catch (Exception e) {
                break;
            }
            if (n == 0) {
                while (true) {
                    String t = readLine(in);
                    if (t == null || t.isEmpty()) break;
                }
                break;
            }
            out.write(readN(in, n));
            readLine(in);
        }
        return out.toByteArray();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<String, String>();
        if (query == null || query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                k = java.net.URLDecoder.decode(k, "UTF-8");
                v = java.net.URLDecoder.decode(v, "UTF-8");
            } catch (Exception ignored) { }
            if (!out.containsKey(k)) out.put(k, v);
        }
        return out;
    }
}
