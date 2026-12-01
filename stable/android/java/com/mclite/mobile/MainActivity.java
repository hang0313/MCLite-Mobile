package com.mclite.mobile;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.graphics.Color;
import android.net.Uri;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.mclite.launcher.Config;
import com.mclite.launcher.Launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCLite 手机版：在手机上独立运行的启动器（不依赖电脑）。
 *
 * 页面跑在 WebView 里，通过异步桥取数据，避免阻塞界面：
 *   httpGet(url, id)          → window.__mcliteResolve(id, ok, data)
 *   download(url, name, id)   → 进度 window.onMcliteProgress(done,total,name)
 *                             完成 window.__mcliteResolve(id, ok, path)
 *   scanLan(id)               → 局域网 RakNet 扫描结果（JSON 数组）
 *   openAddon(path)           → content:// 拉起 Minecraft 导入
 *   shareFile(path)           → 系统分享，便于交给其他启动器/文件管理器
 */
public class MainActivity extends Activity {
    private static final int REQ_VPN = 7001;
    public static volatile boolean terracottaReady = false;
    public static volatile String terracottaError = "";

    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LocalServer server;
    private AndroidPlatform platform;
    private ValueCallback<Uri[]> fileCallback;
    private static final int REQ_FILE = 1002;
    private static final int REQ_DIR = 1003;
    private volatile boolean mcRunning = false;
    private volatile boolean mcCancelled = false;
    private volatile boolean envInstalling = false;
    private volatile boolean javaInstalling = false;
    private volatile boolean javaCancelled = false;
    private volatile boolean jvmStarted = false;
    private volatile boolean rtDownloading = false;
    private volatile boolean rtCancelled = false;
    private volatile boolean jarRunning = false;
    private volatile int jarLastRc = 0;
    private volatile String jarLogPath = "";
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0d1014"));

        // 必须先初始化平台/数据目录，后面读 config.json 和启动内嵌服务都要用
        platform = new AndroidPlatform(this);
        Launcher.init(platform);

        // 镜像服务合进手机版：本机 0.0.0.0:8723 + UDP 8724，可给自己/同 WiFi 设备用
        try {
            com.mclite.launcher.MirrorService.start();
        } catch (Throwable ignored) { }

        // 陶瓦联机：初始化原生库，VPN 回调由系统授权页处理
        try {
            net.burningtnt.terracotta.TerracottaAndroidAPI.initialize(this,
                    new net.burningtnt.terracotta.TerracottaAndroidAPI.VpnServiceCallback() {
                        public void onStartVpnService() {
                            runOnUiThread(new Runnable() {
                                public void run() { prepareTerracottaVpn(); }
                            });
                        }
                    });
            terracottaReady = true;
        } catch (Throwable t) {
            terracottaReady = false;
            terracottaError = String.valueOf(t.getMessage() == null ? t : t.getMessage());
        }

        // 下载偏好：以 config.json 为准（PC 页面设置里改的就是它）
        org.json.JSONObject cfg0 = Config.load();
        Downloads.setMirror(!"mojang".equals(cfg0.optString("mirror", "bmclapi")));
        Downloads.setMirrorBase("mojang".equals(cfg0.optString("mirror", "bmclapi"))
                ? "" : cfg0.optString("mirror_url", ""));

        // 没有手填镜像地址时，后台在局域网里找 MCLite 镜像源（UDP 8724）；
        // 找到就用它；找不到就用手机自己的镜像，不依赖电脑。
        if (!"mojang".equals(cfg0.optString("mirror", "bmclapi"))
                && cfg0.optString("mirror_url", "").isEmpty()) {
            Thread md = new Thread(new Runnable() {
                public void run() {
                    try {
                        String u = com.mclite.launcher.MirrorDiscovery.discover(1600);
                        if (u != null && !u.isEmpty()) {
                            Downloads.setMirrorBase(u);
                            try {
                                org.json.JSONObject patch = new org.json.JSONObject();
                                patch.put("mirror_url", u);
                                Config.save(patch);
                            } catch (Exception ignored) { }
                        } else if (com.mclite.launcher.MirrorService.running()) {
                            // 只有手机时，用本机镜像（127.0.0.1:8723）
                            Downloads.setMirrorBase(com.mclite.launcher.MirrorService.loopbackUrl());
                        }
                    } catch (Throwable ignored) { }
                }
            }, "mclite-mirror-discovery");
            md.setDaemon(true);
            md.start();
        }

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUserAgentString(UA);
        // 覆盖安装后必须拿到包里的新页面，不能被旧缓存顶掉
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.clearCache(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleExternal(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // PC 页面里的 window.open / target=_blank 统一交给系统浏览器
                view.evaluateJavascript(
                        "window.open=function(u){try{Android.openUrl(u)}catch(e){}return null;};",
                        null);
                if ("multiplayer".equals(getIntent().getStringExtra("mclite_page"))) {
                    view.evaluateJavascript(
                            "window.mcliteOpenPage&&window.mcliteOpenPage('multiplayer')", null);
                }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                                             ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
                    startActivityForResult(Intent.createChooser(i, "选择模组文件"), REQ_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }
        });

        // 「转换器」结果里的下载链接：交给系统下载器
        web.setDownloadListener(new android.webkit.DownloadListener() {
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                try {
                    DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                    req.setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    String name = "MCLite-" + System.currentTimeMillis()
                            + (mimetype != null && mimetype.contains("zip") ? ".zip" : ".bin");
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                    req.addRequestHeader("User-Agent", UA);
                    ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(req);
                    toastText("已开始下载到系统「下载」目录");
                } catch (Throwable t) {
                    toastText("下载失败：" + t.getMessage());
                }
            }
        });

        web.addJavascriptInterface(new Bridge(this), "Android");
        setContentView(web);

        try {
            server = new LocalServer(this);
            web.loadUrl(server.url());
        } catch (Exception e) {
            // 服务起不来时给个明确的错误页，而不是白屏
            web.loadDataWithBaseURL(null, "<meta charset='utf-8'><body style='background:#0d1014;"
                    + "color:#e8eef6;font-family:sans-serif;padding:24px'>"
                    + "<h3>启动器后端启动失败</h3><p>" + e + "</p></body>", "text/html", "utf-8", null);
        }
    }

    /** 非本机页面的链接（官网/商店/注册页）都丢给系统浏览器。 */
    private boolean handleExternal(String url) {
        try {
            if (url == null) return false;
            String local = server == null ? "" : server.url();
            if (url.startsWith("http://127.0.0.1") || url.startsWith("about:")
                    || url.startsWith("javascript:") || url.startsWith("data:")) {
                return false;
            }
            if (url.startsWith("mclite-external:")) return true;
            if (local.startsWith("http") && url.startsWith(local)) return false;
            if (platform != null) platform.openUrl(url);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void toastText(final String msg) {
        ui.post(new Runnable() {
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                startService(new Intent(this, TerracottaVpnService.class));
            } else {
                try {
                    net.burningtnt.terracotta.TerracottaAndroidAPI.VpnServiceRequest r =
                            net.burningtnt.terracotta.TerracottaAndroidAPI.getPendingVpnServiceRequest();
                    if (r != null) r.reject();
                } catch (Throwable ignored) { }
            }
            return;
        }
        if (requestCode == REQ_DIR) {
            String path = "";
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                path = pathFromTree(data.getData());
            }
            final String picked = path;
            if (web != null) {
                web.post(new Runnable() {
                    public void run() {
                        web.evaluateJavascript(
                                "window.onGameDirPicked&&window.onGameDirPicked("
                                        + JSONObject.quote(picked) + ")", null);
                    }
                });
            }
            return;
        }
        if (requestCode == REQ_FILE) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int i = 0; i < n; i++) result[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            if (fileCallback != null) {
                fileCallback.onReceiveValue(result);
                fileCallback = null;
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        super.onDestroy();
    }

    /** SAF tree URI -> 可写的绝对路径；主存储映射到 /storage/emulated/0。 */
    private static String pathFromTree(Uri uri) {
        try {
            String id = DocumentsContract.getTreeDocumentId(uri);
            if (id == null) return "";
            int colon = id.indexOf(':');
            if (colon < 0) return "";
            String volume = id.substring(0, colon);
            String rel = id.substring(colon + 1);
            File base;
            if ("primary".equalsIgnoreCase(volume)) {
                base = Environment.getExternalStorageDirectory();
            } else {
                base = new File("/storage/" + volume);
            }
            return new File(base, rel).getAbsolutePath();
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ================= 页面桥 =================

    public static class Bridge {

        private final MainActivity host;

        Bridge(MainActivity host) {
            this.host = host;
        }


        @JavascriptInterface
        public void httpGet(final String url, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    String body = host.httpGetInternal(url);
                    boolean ok = !body.startsWith("__ERR__:");
                    String payload = ok ? body : body.substring(7);
                    host.resolve(id, ok, payload);
                }
            }).start();
        }

        @JavascriptInterface
        public void download(final String url, final String filename, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    String[] r = host.downloadInternal(url, filename);
                    host.resolve(id, "OK".equals(r[0]), r[1]);
                }
            }).start();
        }

        @JavascriptInterface
        public void scanLan(final int id) {
            new Thread(new Runnable() {
                public void run() {
                    host.resolve(id, true, host.scanLanInternal());
                }
            }).start();
        }

        /** 本机所有地址，标出哪些外网能连。 */
        @JavascriptInterface
        public void netScan(final int id) {
            new Thread(new Runnable() {
                public void run() {
                    host.resolve(id, true, NetShare.scan().toString());
                }
            }).start();
        }

        /** 这些端口本机在不在听（世界开没开）。 */
        @JavascriptInterface
        public void netPorts(final String csv, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    host.resolve(id, true, NetShare.listening(csv).toString());
                }
            }).start();
        }

        /** 从本机反连一次对方的地址。 */
        @JavascriptInterface
        public void netProbe(final String hostName, final int port, final String kind, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    host.resolve(id, true, NetShare.probe(hostName, port, kind).toString());
                }
            }).start();
        }

        /** 装了哪些把两台设备拉进同一网段的工具。 */
        @JavascriptInterface
        public String netTunnel() {
            return NetShare.tunnelApps(host).toString();
        }

        /** 只读：查公网 IP、看是不是运营商大内网。 */
        @JavascriptInterface
        public void upnpProbe(final int id) {
            new Thread(new Runnable() {
                public void run() {
                    host.resolve(id, true, PortMapper.probe().toString());
                }
            }).start();
        }

        /** 让路由器自己开端口（UPnP），成功后外网就能直接连。 */
        @JavascriptInterface
        public void upnpOpen(final int port, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    host.resolve(id, true, PortMapper.open(host, port).toString());
                }
            }).start();
        }

        /** 把刚才建的转发规则删掉。 */
        @JavascriptInterface
        public void upnpClose(final int port, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    host.resolve(id, true, PortMapper.close(host, port).toString());
                }
            }).start();
        }

        /** 复制到剪贴板（WebView 里 navigator.clipboard 在 file:// 下不可靠）。 */
        @JavascriptInterface
        public String copyText(final String text) {
            if (text == null) return "__ERR__:空";
            try {
                final String t = text;
                host.ui.post(new Runnable() {
                    public void run() {
                        try {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager) host.getSystemService(
                                            android.content.Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("MCLite", t));
                            Toast.makeText(host, "已复制", Toast.LENGTH_SHORT).show();
                        } catch (Throwable ignored) { }
                    }
                });
                return "OK";
            } catch (Throwable t) {
                return "__ERR__:" + t.getClass().getSimpleName();
            }
        }

        @JavascriptInterface
        public String openAddon(String path) {
            try {
                File f = new File(path);
                if (!f.isFile()) return "__ERR__:文件不存在";
                Uri uri = AddonProvider.uriFor(f);
                Intent view = new Intent(Intent.ACTION_VIEW);
                view.setDataAndType(uri, "application/octet-stream");
                view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                Intent chooser = Intent.createChooser(view, "用 Minecraft 打开并导入");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                host.startActivity(chooser);
                return "OK";
            } catch (Exception e) {
                return "__ERR__:" + e.getMessage();
            }
        }

        @JavascriptInterface
        public String shareFile(String path) {
            try {
                File f = new File(path);
                if (!f.isFile()) return "__ERR__:文件不存在";
                Uri uri = AddonProvider.uriFor(f);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("application/octet-stream");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                Intent chooser = Intent.createChooser(send, "保存或发送到其他应用");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                host.startActivity(chooser);
                return "OK";
            } catch (Exception e) {
                return "__ERR__:" + e.getMessage();
            }
        }

        /** 已下载文件列表（JSON 数组）。 */
        @JavascriptInterface
        public String listFiles() {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            try {
                File base = host.getExternalFilesDir(null);
                if (base != null) {
                    File[] dirs = {new File(base, "addons"), new File(base, "downloads")};
                    for (File dir : dirs) {
                        File[] fs = dir.listFiles();
                        if (fs == null) continue;
                        sortByNewest(fs);
                        for (File f : fs) {
                            if (!f.isFile() || f.length() <= 0) continue;
                            if (!first) sb.append(',');
                            first = false;
                            sb.append("{\"name\":").append(JSONObject.quote(f.getName()))
                              .append(",\"path\":").append(JSONObject.quote(f.getAbsolutePath()))
                              .append(",\"size\":").append(f.length())
                              .append(",\"time\":").append(JSONObject.quote(stamp(f.lastModified())))
                              .append('}');
                        }
                    }
                }
            } catch (Exception ignored) { }
            return sb.append(']').toString();
        }

        @JavascriptInterface
        public String filesDir() {
            File base = host.getExternalFilesDir(null);
            return base == null ? "应用私有目录" : base.getAbsolutePath();
        }

        /** 系统文件夹选择器：选完通过 window.onGameDirPicked(path) 回填。 */
        @JavascriptInterface
        public void pickGameDir() {
            host.ui.post(new Runnable() {
                public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        host.startActivityForResult(i, REQ_DIR);
                    } catch (Throwable t) {
                        Toast.makeText(host, "打不开文件夹选择器：" + t.getMessage(),
                                Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public String deleteFile(String path) {
            try {
                File f = new File(path);
                File base = host.getExternalFilesDir(null);
                if (base == null || !f.getAbsolutePath().startsWith(base.getAbsolutePath())) {
                    return "__ERR__:路径不在允许范围内";
                }
                if (!f.isFile()) return "__ERR__:文件不存在";
                return f.delete() ? "OK" : "__ERR__:删除失败";
            } catch (Exception e) {
                return "__ERR__:" + e.getMessage();
            }
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            host.ui.post(new Runnable() {
                public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        host.startActivity(i);
                    } catch (Exception e) {
                        Toast.makeText(host, "打不开链接", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        /** 游戏与启动器的安装状态（版本名，未安装为空串）。 */
        @JavascriptInterface
        public String appsInfo() {            JSONObject o = new JSONObject();
            try {
                o.put("bedrock", versionOf("com.mojang.minecraftpe"));
                o.put("pojav", versionOf("net.kdt.pojavlaunch"));
            } catch (Exception ignored) { }
            return o.toString();
        }

        /** 按包名启动已安装的应用。 */
        @JavascriptInterface
        public String launchApp(String pkg) {
            try {
                Intent i = host.getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) return "__ERR__:没有找到这个应用";
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                host.startActivity(i);
                return "OK";
            } catch (Exception e) {
                return "__ERR__:" + e.getClass().getSimpleName();
            }
        }

        /** 打开应用商店详情页；没有商店就用 Play 网页兜底。 */
        @JavascriptInterface
        public String openStore(final String pkg) {
            try {
                Intent market = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg));
                market.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                host.startActivity(market);
                return "OK";
            } catch (Exception e) {
                try {
                    Intent web = new Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=" + pkg));
                    web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    host.startActivity(web);
                    return "OK";
                } catch (Exception e2) {
                    return "__ERR__:没有可用的应用商店";
                }
            }
        }

        // ---------------- Java 版游戏下载 ----------------

        /** 版本清单（Mojang 官方，带 2 小时缓存）。 */
        @JavascriptInterface
        public void mcManifest(final int id) {
            new Thread(new Runnable() {
                public void run() {
                    try {
                        JSONObject m = MojangDownloader.manifest(host.mcDir());
                        host.resolve(id, true, m.toString());
                    } catch (Exception e) {
                        host.resolve(id, false, msgOf(e));
                    }
                }
            }).start();
        }

        /** 下载指定版本；进度通过 window.onMcProgress(stage, done, total) 回传。 */
        @JavascriptInterface
        public void mcDownload(final String versionId, final boolean withAssets, final int id) {
            if (host.mcRunning) {
                host.resolve(id, false, "已经有一个下载任务在跑了");
                return;
            }
            host.mcRunning = true;
            host.mcCancelled = false;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        MojangDownloader.download(versionId, host.mcDir(), withAssets,
                                new Downloads.Sink() {
                                    public void progress(String stage, long done, long total, long speed) {
                                        host.emitMcProgress(stage, done, total, speed);
                                    }
                                },
                                new Downloads.Cancel() {
                                    public boolean cancelled() {
                                        return host.mcCancelled;
                                    }
                                });
                        host.resolve(id, true, host.mcDir().getAbsolutePath());
                    } catch (Exception e) {
                        host.resolve(id, false, msgOf(e));
                    } finally {
                        host.mcRunning = false;
                        host.mcCancelled = false;
                    }
                }
            }).start();
        }

        @JavascriptInterface
        public void mcAbort() {
            host.mcCancelled = true;
        }

        @JavascriptInterface
        public String mcInstalled() {
            JSONArray arr = new JSONArray();
            for (String v : MojangDownloader.installed(host.mcDir())) arr.put(v);
            return arr.toString();
        }

        @JavascriptInterface
        public String mcDirPath() {
            return host.mcDir().getAbsolutePath();
        }

        /** {path, public}：public=false 表示 FCL 读不到，需要授权。 */
        @JavascriptInterface
        public String mcDirInfo() {
            JSONObject o = new JSONObject();
            try {
                o.put("path", host.mcDir().getAbsolutePath());
                o.put("public", host.hasStorageAccess());
            } catch (Exception ignored) { }
            return o.toString();
        }

        /** 跳系统设置授予「所有文件访问」，或弹传统存储权限。 */
        @JavascriptInterface
        public void requestStorage() {
            host.ui.post(new Runnable() {
                public void run() {
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            Intent i = new Intent(
                                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + host.getPackageName()));
                            host.startActivity(i);
                        } else {
                            host.requestPermissions(
                                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1001);
                        }
                    } catch (Exception e) {
                        try {
                            Intent i = new Intent(
                                    android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                            host.startActivity(i);
                        } catch (Exception ignored) { }
                    }
                }
            });
        }

        private String msgOf(Exception e) {
            String m = e.getMessage();
            return (m == null || m.length() == 0) ? e.getClass().getSimpleName() : m;
        }

        // ---------------- 加速与镜像 ----------------

        /** {mirror, abi, cores} —— 下载设置与设备信息。 */
        @JavascriptInterface
        public String dlInfo() {
            JSONObject o = new JSONObject();
            try {
                o.put("mirror", Downloads.mirrorOn());
                o.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
                o.put("cores", Runtime.getRuntime().availableProcessors());
                o.put("heap", Runtime.getRuntime().maxMemory() / 1048576L);
            } catch (Exception ignored) { }
            return o.toString();
        }

        /** 开关国内镜像；返回新状态。 */
        @JavascriptInterface
        public boolean setMirror(boolean on) {
            Downloads.setMirror(on);
            host.getSharedPreferences("mclite", 0).edit().putBoolean("mirror", on).apply();
            return on;
        }

        // ---------------- 整合包 ----------------

        /** 某个整合包的可用版本列表（Modrinth 原始 JSON）。 */
        @JavascriptInterface
        public void packVersions(final String slug, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    try {
                        host.resolve(id, true, ModpackInstaller.versions(slug));
                    } catch (Exception e) {
                        host.resolve(id, false, msgOf(e));
                    }
                }
            }).start();
        }

        /** 一键安装整合包；进度同样走 window.onMcProgress。 */
        @JavascriptInterface
        public void packInstall(final String versionId, final String slug, final int id) {
            if (host.mcRunning) {
                host.resolve(id, false, "已经有任务在跑了");
                return;
            }
            host.mcRunning = true;
            host.mcCancelled = false;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        JSONObject meta = ModpackInstaller.install(versionId, host.mcDir(), slug,
                                new Downloads.Sink() {
                                    public void progress(String stage, long done, long total, long speed) {
                                        host.emitMcProgress(stage, done, total, speed);
                                    }
                                },
                                new Downloads.Cancel() {
                                    public boolean cancelled() {
                                        return host.mcCancelled;
                                    }
                                });
                        host.resolve(id, true, meta == null ? "{}" : meta.toString());
                    } catch (Exception e) {
                        host.resolve(id, false, msgOf(e));
                    } finally {
                        host.mcRunning = false;
                        host.mcCancelled = false;
                    }
                }
            }).start();
        }

        @JavascriptInterface
        public String packInstalled() {
            return ModpackInstaller.installed(host.mcDir());
        }

        @JavascriptInterface
        public void packRemove(final String slug, final int id) {
            new Thread(new Runnable() {
                public void run() {
                    try {
                        ModpackInstaller.remove(host.mcDir(), slug);
                        host.resolve(id, true, "OK");
                    } catch (Exception e) {
                        host.resolve(id, false, msgOf(e));
                    }
                }
            }).start();
        }

        // ---------------- 模组直装 ----------------

        /**
         * 把文件直接下到游戏目录的某个子目录里（mods / resourcepacks / shaderpacks）。
         * 这样下完就能用，不用再手动搬。
         */
        @JavascriptInterface
        public void modInstall(final String url, final String fileName, final String sub, final int id) {
            if (host.mcRunning) {
                host.resolve(id, false, "已经有任务在跑了");
                return;
            }
            host.mcRunning = true;
            host.mcCancelled = false;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        String folder = (sub == null || sub.isEmpty()) ? "mods" : sub;
                        File dir = new File(host.mcDir(), folder);
                        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建目录");
                        File dest = new File(dir, sanitize(fileName));
                        List<Downloads.Task> one = new ArrayList<Downloads.Task>();
                        one.add(new Downloads.Task(url, dest, 0));
                        Downloads.run(one, "下载 " + dest.getName(), new Downloads.Sink() {
                            public void progress(String stage, long done, long total, long speed) {
                                host.emitMcProgress(stage, done, total, speed);
                            }
                        }, new Downloads.Cancel() {
                            public boolean cancelled() {
                                return host.mcCancelled;
                            }
                        });
                        host.resolve(id, true, dest.getAbsolutePath());
                    } catch (Exception e) {
                        host.resolve(id, false, msgOf(e));
                    } finally {
                        host.mcRunning = false;
                        host.mcCancelled = false;
                    }
                }
            }).start();
        }

        /** 某个子目录里已经有多少文件（mods / resourcepacks / shaderpacks）。 */
        @JavascriptInterface
        public String modsInfo() {
            JSONObject o = new JSONObject();
            try {
                String[] subs = {"mods", "resourcepacks", "shaderpacks"};
                for (String s : subs) {
                    File d = new File(host.mcDir(), s);
                    File[] fs = d.listFiles();
                    int n = 0;
                    long bytes = 0;
                    if (fs != null) {
                        for (File f : fs) {
                            if (f.isFile() && f.getName().endsWith(".jar")) {
                                n++;
                                bytes += f.length();
                            }
                        }
                    }
                    o.put(s, n);
                    o.put(s + "Bytes", bytes);
                }
                o.put("dir", host.mcDir().getAbsolutePath());
            } catch (Exception ignored) { }
            return o.toString();
        }

        // ---------------- 运行环境对接 ----------------

        /** 扫描设备上能真正渲染游戏的运行环境（FCL / Zalith / Pojav / Amethyst / 澪 …）。 */
        @JavascriptInterface
        public String runtimes() {
            return RuntimeDetector.scan(host, host.mcDir().getAbsolutePath(),
                    host.hasStorageAccess()).toString();
        }

        /** 把下载目录切到该运行环境的 .minecraft，之后下什么它都认得。 */
        @JavascriptInterface
        public String setGameDir(String path) {
            JSONObject o = new JSONObject();
            try {
                File dir = new File(path);
                boolean ok = RuntimeDetector.writable(dir);
                if (ok) {
                    host.getSharedPreferences("mclite", 0).edit()
                            .putString("mcdir", dir.getAbsolutePath()).apply();
                }
                o.put("ok", ok);
                o.put("dir", ok ? dir.getAbsolutePath() : "");
                o.put("error", ok ? ""
                        : "写不进去：Android 11 起，就算给了「所有文件访问」也进不了别的应用的 Android/data 目录");
            } catch (Exception e) {
                try {
                    o.put("ok", false);
                    o.put("error", msgOf(e));
                } catch (Exception ignored) { }
            }
            return o.toString();
        }

        /** 恢复成 MCLite 自己的目录。 */
        @JavascriptInterface
        public String resetGameDir() {
            try {
                host.getSharedPreferences("mclite", 0).edit().remove("mcdir").apply();
            } catch (Exception ignored) { }
            return host.mcDir().getAbsolutePath();
        }

        /** 拉起运行环境（它自己会显示版本列表）。返回空串表示成功。 */
        @JavascriptInterface
        public String launchRuntime(String pkg) {
            try {
                if (pkg == null || pkg.isEmpty()) {
                    return "这个运行环境没登记包名，请自己从桌面打开";
                }
                Intent i = host.getPackageManager().getLaunchIntentForPackage(pkg);
                if (i == null) return "装是装了，但没有可直接启动的界面";
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                host.startActivity(i);
                return "";
            } catch (Exception e) {
                return msgOf(e);
            }
        }

        /** 一个都没装时，给个能装的地址。 */
        @JavascriptInterface
        public String runtimeHome() {
            return RuntimeDetector.recommendHome();
        }

        // ---------------- Java 运行时（按需下载） ----------------

        /** 8 / 17 / 21 三个大版本的安装状态、大小、路径。 */
        @JavascriptInterface
        public String javaList() {
            return JavaRuntime.list(host.getFilesDir()).toString();
        }

        /** 取消正在进行的下载/解压。 */
        @JavascriptInterface
        public void javaCancel() {
            host.javaCancelled = true;
        }

        /** 下载并安装某个大版本，进度走 window.onJavaProgress(id, stage, done, total, speed)。 */
        @JavascriptInterface
        public void javaInstall(final String id, final int reqId) {
            if (host.javaInstalling) {
                host.resolve(reqId, false, "正在下载/解压，请稍等");
                return;
            }
            host.javaInstalling = true;
            host.javaCancelled = false;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        JavaRuntime.install(host.getFilesDir(), id,
                                new JavaRuntime.Sink() {
                                    public void progress(String stage, long done, long total, long speed) {
                                        host.emitJavaProgress(id, stage, done, total, speed);
                                    }
                                },
                                new JavaRuntime.Cancel() {
                                    public boolean cancelled() {
                                        return host.javaCancelled;
                                    }
                                });
                        host.resolve(reqId, true, id);
                    } catch (Exception e) {
                        host.resolve(reqId, false, msgOf(e));
                    } finally {
                        host.javaInstalling = false;
                        host.javaCancelled = false;
                    }
                }
            }).start();
        }

        /** 删掉某个版本的运行时，返回最新的列表。 */
        @JavascriptInterface
        public String javaRemove(String id) {
            JavaRuntime.remove(host.getFilesDir(), id);
            return JavaRuntime.list(host.getFilesDir()).toString();
        }

        /** 有任何一个能用的运行时吗（下载游戏前判断要不要自动下一个）。 */
        @JavascriptInterface
        public boolean javaReady() {
            return JreInstaller.isReady(host.getFilesDir());
        }

        // ---------------- 自动下载安装运行环境 ----------------

        /** 查 FCL 最新版并挑好本机架构的包。联网，别在主线程调。 */
        @JavascriptInterface
        public void runtimePlan(final int reqId) {
            new Thread(new Runnable() {
                public void run() {
                    try {
                        host.resolve(reqId, true, RuntimeInstaller.plan(host).toString());
                    } catch (Exception e) {
                        host.resolve(reqId, false, msgOf(e));
                    }
                }
            }).start();
        }

        /** 下载运行环境 apk，进度走 window.onRtProgress(done,total,speed)。 */
        @JavascriptInterface
        public void runtimeDownload(final String url, final String name, final long size,
                                    final String sha256, final int reqId) {
            if (host.rtDownloading) {
                host.resolve(reqId, false, "已经在下了");
                return;
            }
            host.rtDownloading = true;
            host.rtCancelled = false;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        JSONObject plan = new JSONObject();
                        plan.put("url", url);
                        plan.put("name", name);
                        plan.put("size", size);
                        plan.put("sha256", sha256 == null ? "" : sha256);
                        File apk = RuntimeInstaller.download(host, plan,
                                new Downloads.Sink() {
                                    public void progress(String stage, long done, long total, long speed) {
                                        host.emitRtProgress(done, total, speed);
                                    }
                                },
                                new Downloads.Cancel() {
                                    public boolean cancelled() {
                                        return host.rtCancelled;
                                    }
                                });
                        host.resolve(reqId, true, apk.getAbsolutePath());
                    } catch (Exception e) {
                        host.resolve(reqId, false, msgOf(e));
                    } finally {
                        host.rtDownloading = false;
                    }
                }
            }).start();
        }

        @JavascriptInterface
        public void runtimeCancel() {
            host.rtCancelled = true;
        }

        /** 拉起系统安装器；返回空串表示已拉起。 */
        @JavascriptInterface
        public String runtimeInstall(String path) {
            return RuntimeInstaller.install(host, new File(path));
        }

        @JavascriptInterface
        public boolean runtimeCanInstall() {
            return RuntimeInstaller.canInstall(host);
        }

        @JavascriptInterface
        public void runtimeInstallSettings() {
            RuntimeInstaller.openInstallSettings(host);
        }

        // ---------------- 用下载的 Java 跑 jar ----------------

        /** 扫一遍可运行的 jar（私有 run 目录、公共 drop 目录、游戏目录）。 */
        @JavascriptInterface
        public String runScan() {
            JSONObject o = new JSONObject();
            try {
                JSONArray jars = new JSONArray();
                List<File> dirs = new ArrayList<File>();
                dirs.add(new File(host.getFilesDir(), "run"));
                dirs.add(new File(Environment.getExternalStorageDirectory(), "MCLite/drop"));
                dirs.add(host.mcDir());
                for (File d : dirs) {
                    File[] fs = d.listFiles();
                    if (fs == null) continue;
                    for (File f : fs) {
                        if (!f.isFile() || !f.getName().toLowerCase().endsWith(".jar")) continue;
                        JSONObject j = new JSONObject();
                        j.put("path", f.getAbsolutePath());
                        j.put("name", f.getName());
                        j.put("size", f.length());
                        j.put("main", mainClassOf(f));
                        j.put("dir", d.getAbsolutePath());
                        jars.put(j);
                    }
                }
                o.put("jars", jars);
                o.put("runDir", new File(host.getFilesDir(), "run").getAbsolutePath());
                o.put("gameDir", host.mcDir().getAbsolutePath());
                o.put("jvmAlive", JvmBridge.nativeVmAlive());
                o.put("running", host.jarRunning);
                o.put("log", host.jarLogPath);
                o.put("rc", host.jarLastRc);
            } catch (Exception e) {
                try {
                    o.put("error", msgOf(e));
                } catch (Exception ignored) { }
            }
            return o.toString();
        }

        /**
         * 用装好的 Java 跑一个 jar。立刻返回日志路径（服务器这类 main 不会返回），
         * 之后页面轮询 runStatus() 拿日志和状态。
         */
        @JavascriptInterface
        public void runStart(String jarPath, String mainClass, String args, String javaId,
                             String workDir, int memMb, final int reqId) {
            if (host.jarRunning) {
                host.resolve(reqId, false, "已经在跑了");
                return;
            }
            if (JvmBridge.nativeVmAlive()) {
                host.resolve(reqId, false, "JVM 已经启动过，需要重启应用才能再跑一个新的");
                return;
            }
            try {
                File jar = new File(jarPath);
                if (!jar.isFile()) {
                    host.resolve(reqId, false, "jar 不存在：" + jarPath);
                    return;
                }
                File jre = JavaRuntime.dir(host.getFilesDir(), javaId);
                if (!JavaRuntime.isReady(host.getFilesDir(), javaId)) {
                    host.resolve(reqId, false, "Java " + javaId + " 还没装好");
                    return;
                }
                File wd = new File(workDir == null || workDir.isEmpty()
                        ? new File(host.getFilesDir(), "run").getAbsolutePath() : workDir);
                if (!wd.exists() && !wd.mkdirs()) {
                    host.resolve(reqId, false, "工作目录建不出来：" + wd);
                    return;
                }
                if (!host.allowedWorkDir(wd)) {
                    host.resolve(reqId, false, "工作目录只能放在 MCLite 目录或应用私有目录下");
                    return;
                }

                String mc = (mainClass == null || mainClass.trim().isEmpty())
                        ? mainClassOf(jar) : mainClass.trim();
                if (mc == null || mc.isEmpty()) {
                    host.resolve(reqId, false, "这个 jar 没有 Main-Class，请手动填主类");
                    return;
                }

                File logs = new File(host.getFilesDir(), "logs");
                logs.mkdirs();
                final String log = new File(logs, "run-" + System.currentTimeMillis() + ".log")
                        .getAbsolutePath();

                final String[] jvmOpts = new String[]{
                        "-Xmx" + Math.max(256, Math.min(4096, memMb)) + "M",
                        "-Djava.awt.headless=true",
                        "-Dfml.ignoreInvalidMinecraftCertificates=true",
                };
                final String[] mainArgs = splitArgs(args);

                host.jarRunning = true;
                host.jvmStarted = true;          // 同一个进程只能有一个 JVM，别让测试按钮再点
                host.jarLogPath = log;
                host.jarLastRc = 0;
                host.resolve(reqId, true, log);

                final String cp = jar.getAbsolutePath();
                final String main = mc;
                final String wdp = wd.getAbsolutePath();
                final String jrep = jre.getAbsolutePath();
                new Thread(new Runnable() {
                    public void run() {
                        try {
                            int rc = JvmBridge.nativeStart(jrep, cp, main, jvmOpts, mainArgs,
                                    wdp, log);
                            host.jarLastRc = rc;
                        } catch (Throwable t) {
                            host.jarLastRc = -99;
                        } finally {
                            host.jarRunning = false;
                        }
                    }
                }).start();
            } catch (Exception e) {
                host.resolve(reqId, false, msgOf(e));
            }
        }

        @JavascriptInterface
        public String runStatus() {
            JSONObject o = new JSONObject();
            try {
                o.put("running", host.jarRunning);
                o.put("alive", JvmBridge.nativeVmAlive());
                o.put("log", host.jarLogPath);
                o.put("rc", host.jarLastRc);
            } catch (Exception ignored) { }
            return o.toString();
        }

        // ---------------- 内置 JVM（实验） ----------------

        /** 当前安装的版本名 + versionCode，用来核对装的是哪一版。 */
        @JavascriptInterface
        public String appVersion() {
            try {
                PackageInfo pi = host.getPackageManager().getPackageInfo(host.getPackageName(), 0);
                String vn = pi.versionName == null ? "?" : pi.versionName;
                return vn + " (" + pi.versionCode + ")";
            } catch (Exception e) {
                return "?";
            }
        }

        /** 运行环境状态。 */
        @JavascriptInterface
        public String envStatus() {
            JSONObject o = new JSONObject();
            try {
                File files = host.getFilesDir();
                o.put("ready", JreInstaller.isReady(files));
                o.put("bytes", JreInstaller.usedBytes(files));
                o.put("jre", JreInstaller.jreDir(files).getAbsolutePath());
                String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
                o.put("abi", abi);
                o.put("jvmStarted", host.jvmStarted);
            } catch (Exception ignored) { }
            return o.toString();
        }

        /** 解压内置 JRE（进度走 window.onEnvProgress(bytes, name)）。 */
        @JavascriptInterface
        public void envInstall(final int id) {
            if (host.envInstalling) {
                host.resolve(id, false, "正在解压，请稍等");
                return;
            }
            host.envInstalling = true;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        JreInstaller.install(host.getAssets(), host.getFilesDir(),
                                new JreInstaller.Progress() {
                                    public void on(long bytes, String name) {
                                        host.emitEnvProgress(bytes, name);
                                    }
                                });
                        host.resolve(id, true, "OK");
                    } catch (Exception e) {
                        host.resolve(id, false, msgOf(e));
                    } finally {
                        host.envInstalling = false;
                    }
                }
            }).start();
        }

        /** 启动 JVM 跑自检类，返回 "rc|日志路径"。 */
        @JavascriptInterface
        public void jvmTest(final int id) {
            new Thread(new Runnable() {
                public void run() {
                    try {
                        File files = host.getFilesDir();
                        if (!JreInstaller.isReady(files)) {
                            host.resolve(id, false, "运行环境还没初始化");
                            return;
                        }
                        if (host.jvmStarted || JvmBridge.nativeVmAlive()) {
                            host.resolve(id, false, "JVM 已在本进程启动过，重启应用才能再试");
                            return;
                        }
                        File jar = new File(files, "probe.jar");
                        JreInstaller.copyAsset(host.getAssets(), "probe.jar", jar);
                        File log = new File(files, "jvm.log");
                        host.jvmStarted = true;
                        int rc = JvmBridge.nativeStart(
                                JreInstaller.jreDir(files).getAbsolutePath(),
                                jar.getAbsolutePath(),
                                "org.mclite.Probe",
                                new String[]{"-Xmx512M", "-XX:+UseSerialGC"},
                                log.getAbsolutePath());
                        // 返回码 < 0 表示 VM 根本没建起来，允许再试一次
                        if (rc < 0) host.jvmStarted = false;
                        host.resolve(id, true, rc + "|" + log.getAbsolutePath());
                    } catch (Throwable t) {
                        host.jvmStarted = false;
                        host.resolve(id, false, String.valueOf(t));
                    }
                }
            }).start();
        }

        /** 读取文本文件（日志用，最多 64KB）。 */
        @JavascriptInterface
        public String readText(String path) {
            try {
                File f = new File(path);
                if (!f.isFile()) return "";
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] buf = new byte[(int) Math.min(f.length(), 65536)];
                int n = in.read(buf);
                in.close();
                return n <= 0 ? "" : new String(buf, 0, n, "UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String localIp() {
            String ip = localIpInternal();
            return ip == null ? "" : ip;
        }

        /** 已安装则返回版本名，未安装返回空串。 */
        private String versionOf(String pkg) {
            try {
                PackageInfo pi = host.getPackageManager().getPackageInfo(pkg, 0);
                return pi.versionName == null ? "已安装" : pi.versionName;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void toast(final String msg) {
            host.ui.post(new Runnable() {
                public void run() {
                    Toast.makeText(host, msg, Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    // ================= 网络 =================

    private String httpGetInternal(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(45000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept",
                    "text/html,application/json,application/xhtml+xml,*/*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) return "__ERR__:HTTP " + code;
            return new String(readAll(in), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "__ERR__:" + e.getClass().getSimpleName();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String[] downloadInternal(String url, String filename) {
        HttpURLConnection conn = null;
        FileOutputStream out = null;
        try {
            String safe = sanitize(filename);
            String lower = safe.toLowerCase();
            boolean addon = lower.endsWith(".mcaddon") || lower.endsWith(".mcpack")
                    || lower.endsWith(".mcworld") || lower.endsWith(".mctemplate")
                    || lower.endsWith(".zip");
            File base = getExternalFilesDir(null);
            if (base == null) base = getFilesDir();
            File dir = new File(base, addon ? "addons" : "downloads");
            if (!dir.exists() && !dir.mkdirs()) return new String[]{"ERR", "无法创建下载目录"};
            File dest = new File(dir, safe);

            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            int code = conn.getResponseCode();
            if (code >= 400) return new String[]{"ERR", "HTTP " + code};

            int total = conn.getContentLength();
            InputStream in = conn.getInputStream();
            out = new FileOutputStream(dest);
            byte[] buf = new byte[1 << 16];
            int done = 0, n;
            int step = Math.max(total / 40, 1 << 16);
            int mark = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (done - mark >= step) {
                    mark = done;
                    emitProgress(safe, done, total);
                }
            }
            out.flush();
            out.close();
            out = null;
            in.close();
            emitProgress(safe, done, total > 0 ? total : done);
            return new String[]{"OK", dest.getAbsolutePath()};
        } catch (Exception e) {
            return new String[]{"ERR", e.getClass().getSimpleName() + " " + e.getMessage()};
        } finally {
            try { if (out != null) out.close(); } catch (Exception ignored) { }
            if (conn != null) conn.disconnect();
        }
    }

    // ================= 局域网扫描 =================

    private String scanLanInternal() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(350);

            long now = System.currentTimeMillis();
            byte[] magic = hex("00ffff00fefefefefdfdfdfd12345678");
            byte[] pkt = new byte[1 + 8 + 16 + 8];
            pkt[0] = 0x01;
            for (int i = 0; i < 8; i++) pkt[1 + i] = (byte) (now >> (8 * (7 - i)));
            System.arraycopy(magic, 0, pkt, 9, 16);
            for (int i = 0; i < 8; i++) pkt[25 + i] = (byte) (i + 1);

            List<InetAddress> targets = new ArrayList<>();
            try { targets.add(InetAddress.getByName("255.255.255.255")); }
            catch (Exception ignored) { }
            String ip = localIpInternal();
            if (ip != null) {
                String base = ip.substring(0, ip.lastIndexOf('.') + 1);
                for (int i = 1; i < 255; i++) {
                    try { targets.add(InetAddress.getByName(base + i)); }
                    catch (Exception ignored) { }
                }
            }
            for (InetAddress a : targets) {
                try { sock.send(new DatagramPacket(pkt, pkt.length, a, 19132)); }
                catch (Exception ignored) { }
            }

            long deadline = System.currentTimeMillis() + 2600;
            byte[] buf = new byte[2048];
            Map<String, String> seen = new LinkedHashMap<>();
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(r);
                } catch (SocketTimeoutException te) {
                    continue;
                } catch (Exception e) {
                    break;
                }
                byte[] d = r.getData();
                int n = r.getLength();
                if (n < 35 || d[0] != 0x1C) continue;
                int len = ((d[33] & 0xFF) << 8) | (d[34] & 0xFF);
                len = Math.min(len, n - 35);
                if (len <= 0) continue;
                String payload = new String(d, 35, len, StandardCharsets.UTF_8);
                String[] parts = payload.split(";");
                String host = r.getAddress().getHostAddress();
                if (seen.containsKey(host)) continue;
                JSONObject o = new JSONObject();
                o.put("host", host);
                o.put("port", 19132);
                o.put("motd", parts.length > 1 ? parts[1] : "基岩版世界");
                o.put("version", parts.length > 3 ? parts[3] : "");
                o.put("players", parts.length > 4 ? parts[4] : "?");
                o.put("max", parts.length > 5 ? parts[5] : "?");
                seen.put(host, o.toString());
            }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (String v : seen.values()) {
                if (!first) sb.append(',');
                sb.append(v);
                first = false;
            }
            return sb.append(']').toString();
        } catch (Exception e) {
            return "[]";
        } finally {
            if (sock != null) sock.close();
        }
    }


    /** 从 jar 的 MANIFEST 里读 Main-Class。 */
    static String mainClassOf(File jar) {
        java.util.jar.JarFile jf = null;
        try {
            jf = new java.util.jar.JarFile(jar, false);
            java.util.jar.Manifest mf = jf.getManifest();
            if (mf == null) return "";
            String mc = mf.getMainAttributes().getValue("Main-Class");
            return mc == null ? "" : mc.trim();
        } catch (Throwable t) {
            return "";
        } finally {
            try {
                if (jf != null) jf.close();
            } catch (Throwable ignored) { }
        }
    }

    /** 工作目录白名单：应用私有目录 + 公共 MCLite 目录。 */
    private boolean allowedWorkDir(File dir) {
        try {
            String p = dir.getCanonicalPath();
            String files = getFilesDir().getCanonicalPath();
            String pub = new File(Environment.getExternalStorageDirectory(), "MCLite")
                    .getCanonicalPath();
            return p.equals(files) || p.startsWith(files + File.separator)
                    || p.equals(pub) || p.startsWith(pub + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    /** 按空白拆参数，支持双引号包住一段。 */
    static String[] splitArgs(String s) {
        if (s == null || s.trim().isEmpty()) return new String[0];
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                quote = !quote;
                continue;
            }
            if (!quote && Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                continue;
            }
            cur.append(c);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    // ================= 工具 =================

    /** 把 Promise 的结果送回页面。 */
    private void resolve(final int id, final boolean ok, final String payload) {
        final String js = "window.__mcliteResolve(" + id + "," + ok + ","
                + JSONObject.quote(payload) + ")";
        ui.post(new Runnable() {
            public void run() {
                try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    /** 有存储权限时用公共目录，否则退回应用私有目录。 */
    private File mcRoot() {
        File pub = new File(Environment.getExternalStorageDirectory(), "MCLite");
        if (hasStorageAccess()) {
            if (!pub.exists()) pub.mkdirs();
            if (pub.isDirectory()) return pub;
        }
        File base = getExternalFilesDir(null);
        if (base == null) base = getFilesDir();
        return base;
    }

    private boolean hasStorageAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return Environment.isExternalStorageManager();
            }
            return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Java 版游戏文件目录（标准 .minecraft 结构）。切到运行环境后就用它的目录。 */
    private File mcDir() {
        String custom = null;
        try {
            custom = getSharedPreferences("mclite", 0).getString("mcdir", "");
        } catch (Throwable ignored) { }
        if (custom != null && !custom.isEmpty()) {
            File ext = new File(custom);
            if (ext.isDirectory() || ext.mkdirs()) return ext;
        }
        File dir = new File(mcRoot(), "minecraft");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void emitRtProgress(long done, long total, long speed) {
        final String js = "window.onRtProgress&&window.onRtProgress("
                + done + "," + total + "," + speed + ")";
        ui.post(new Runnable() {
            public void run() {
                try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    private void emitJavaProgress(String id, String stage, long done, long total, long speed) {
        final String js = "window.onJavaProgress&&window.onJavaProgress("
                + JSONObject.quote(id) + "," + JSONObject.quote(stage) + ","
                + done + "," + total + "," + speed + ")";
        ui.post(new Runnable() {
            public void run() {
                try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    private void emitEnvProgress(long bytes, String name) {        final String js = "window.onEnvProgress&&window.onEnvProgress("
                + bytes + "," + JSONObject.quote(name) + ")";
        ui.post(new Runnable() {
            public void run() {
                try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    private void emitMcProgress(String stage, long done, long total, long speed) {
        final String js = "window.onMcProgress&&window.onMcProgress("
                + JSONObject.quote(stage) + "," + done + "," + total + "," + speed + ")";
        ui.post(new Runnable() {
            public void run() {
                try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    private void emitProgress(String name, int done, int total) {
        final String js = "window.onMcliteProgress&&window.onMcliteProgress("
                + done + "," + total + "," + JSONObject.quote(name) + ")";
        ui.post(new Runnable() {
            public void run() {
                try { web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            }
        });
    }

    private static String sanitize(String name) {
        String n = name == null ? "file" : name.trim();
        n = n.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (n.length() > 120) {
            String ext = "";
            int dot = n.lastIndexOf('.');
            if (dot > 0) ext = n.substring(dot);
            n = n.substring(0, Math.max(1, 120 - ext.length())) + ext;
        }
        return n.isEmpty() ? "file" : n;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 15];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }

    private static byte[] hex(String s) {
        int len = s.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) Integer.parseInt(s.substring(i, i + 2), 16);
        }
        return out;
    }

    /** 按修改时间倒序（手写插入排序：文件数量很少，且避免泛型匿名类）。 */
    private static void sortByNewest(File[] fs) {
        for (int i = 1; i < fs.length; i++) {
            File cur = fs[i];
            long t = cur.lastModified();
            int j = i - 1;
            while (j >= 0 && fs[j].lastModified() < t) {
                fs[j + 1] = fs[j];
                j--;
            }
            fs[j + 1] = cur;
        }
    }

    private static String stamp(long ms) {        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA);
        return f.format(new java.util.Date(ms));
    }

    /** 由陶瓦回调/接口触发：申请 VPN 授权并启动 TUN 服务。 */
    public boolean prepareTerracottaVpn() {
        try {
            Intent intent = VpnService.prepare(this);
            if (intent != null) {
                startActivityForResult(intent, REQ_VPN);
                return false;
            }
            startService(new Intent(this, TerracottaVpnService.class));
            return true;
        } catch (Throwable t) {
            terracottaError = String.valueOf(t.getMessage() == null ? t : t.getMessage());
            return false;
        }
    }

    private static String localIpInternal() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }
}
