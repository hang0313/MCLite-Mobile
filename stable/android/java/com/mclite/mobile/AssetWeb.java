package com.mclite.mobile;

import android.content.res.AssetManager;

import com.mclite.launcher.Util;
import com.mclite.launcher.WebAssets;

import java.io.InputStream;

/** 从 APK 的 assets/web/ 读页面。 */
public final class AssetWeb implements WebAssets {

    private final AssetManager am;

    public AssetWeb(AssetManager am) {
        this.am = am;
    }

    @Override
    public boolean exists(String path) {
        try {
            InputStream in = am.open("web/" + path);
            in.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public byte[] read(String path) {
        try {
            InputStream in = am.open("web/" + path);
            try {
                return Util.readAll(in);
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return null;
        }
    }
}
