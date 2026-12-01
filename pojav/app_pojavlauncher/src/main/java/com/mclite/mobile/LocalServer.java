package com.mclite.mobile;

import com.mclite.launcher.ApiBootstrap;
import com.mclite.launcher.HttpServer;
import com.mclite.launcher.Launcher;

import java.io.IOException;

/**
 * 启动内嵌 HTTP 服务：PC 版页面 + /api 都由它提供，WebView 只负责显示。
 *
 * 端口用 0 让系统分配，避免和别的应用/调试端口撞车；只绑定 127.0.0.1。
 */
public final class LocalServer {

    private final HttpServer server;

    public LocalServer(MainActivity act) throws IOException {
        // MainActivity 会先把 Platform/Launcher 初始化好（读 config 需要 dataDir），
        // 这里只在没初始化时兜底，避免重复建单例。
        if (!Launcher.ready()) {
            Launcher.init(new AndroidPlatform(act));
        }
        ApiBootstrap.init();
        this.server = new HttpServer(0, new AssetWeb(act.getAssets()));
        this.server.start();
    }

    public int port() {
        return server.port();
    }

    public String url() {
        return "http://127.0.0.1:" + server.port() + "/";
    }

    public void stop() {
        server.stop();
    }
}
