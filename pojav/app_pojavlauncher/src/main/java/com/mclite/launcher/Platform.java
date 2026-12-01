package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;

/**
 * 平台能力：核心代码（com.mclite.launcher）不直接碰 Android API，
 * 需要系统交互的地方都从这里拿。Android 实现见 com.mclite.mobile.AndroidPlatform，
 * 桌面版见 desktop/DesktopPlatform（用于本地联调）。
 */
public interface Platform {

    /** 应用私有目录（配置、账号、下载的 Java 运行时）。 */
    File dataDir();

    /** 默认游戏目录（标准 .minecraft 结构）。 */
    File defaultGameDir();

    /** 首次启动时建议的游戏目录（安卓上给 FCL 的公共 .minecraft）。空串表示没有建议。 */
    String suggestedGameDir();

    /** 公共存储里的 MCLite 目录（/sdcard/MCLite），没有权限时退回私有目录。 */
    File publicRoot();

    /** 附加包 / 下载文件目录（要给 Minecraft 用的，必须走 content:// 能访问的位置）。 */
    File addonsDir();

    File downloadsDir();

    boolean storageReady();

    void openFolder(File dir);

    void openUrl(String url);

    /** 用系统应用打开文件（安装 apk / 导入 .mcaddon）。 */
    void openFile(File file, String mime);

    void shareFile(File file, String mime);

    boolean isAppInstalled(String pkg);

    String appVersion(String pkg);

    boolean launchApp(String pkg);

    void openStore(String pkg);

    void toast(String msg);

    void copyText(String text);

    /** 设备信息，用于状态页与兼容性判断。 */
    JSONObject deviceInfo();

    // ---------------- Java 运行时 ----------------

    /** 已安装的 Java 运行时列表（字段与 PC 版 java.detect() 对齐）。 */
    List<JSONObject> javaList();

    /** 安装一个 Java 大版本（8/17/21）。失败抛异常。 */
    void javaInstall(int major, Tasks.Emitter emit) throws Exception;

    /** 把游戏启动交给设备上的运行环境（FCL/Pojav），返回是否成功。 */
    boolean launchRuntime(String versionId, File gameDir);

    /** 读运行环境（FCL/Pojav）检测结果，字段见 RuntimeDetector。 */
    List<JSONObject> runtimes();

    // ---------------- 联机辅助（Android 上要 Context / WifiManager） ----------------

    /** 查公网 IP / 判断 CGNAT，字段与 wan.info() 对齐。 */
    JSONObject upnpProbe();

    JSONObject upnpOpen(int port);

    JSONObject upnpClose(int port);

    /** 装了哪些虚拟局域网工具（Tailscale / ZeroTier / playit）。 */
    JSONArray tunnelApps();

    /** Android 收 Java 局域网多播（224.0.2.60）要持 WifiManager.MulticastLock。 */
    void acquireMulticast();

    void releaseMulticast();

    // ---------------- 手机版专有 ----------------

    /** 设备 + 运行环境总览（启动页「手机运行环境」卡片用）。 */
    JSONObject mobileEnv();

    /** 一键下载并安装运行环境（FCL）。 */
    void installRuntime(Tasks.Emitter emit) throws Exception;

    // ---------------- 陶瓦联机（与 FCL / PCL CE 互通） ----------------

    default JSONObject terracottaStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", "当前平台不支持陶瓦联机");
        } catch (Exception ignored) { }
        return o;
    }

    default JSONObject terracottaStart(String player) {
        return terracottaStatus();
    }

    default JSONObject terracottaJoin(String room, String player) {
        return terracottaStatus();
    }

    default JSONObject terracottaLeave() {
        return terracottaStatus();
    }

    /** 触发 Android VPN 授权；桌面返回 false。 */
    default boolean terracottaPrepare() {
        return false;
    }

    /** 引导用户给「所有文件访问」权限。 */
    void requestStorage();

    /**
     * 设置游戏目录提示，让旧的手机版页面（SharedPreferences）也用同一个目录。
     * 桌面实现可以忽略。
     */
    void rememberGameDir(String path);
}
