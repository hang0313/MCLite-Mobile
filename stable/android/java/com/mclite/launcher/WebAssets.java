package com.mclite.launcher;

/** Web 静态资源来源：Android 从 assets 读，桌面联调从目录读。 */
public interface WebAssets {
    boolean exists(String path);

    byte[] read(String path);
}
