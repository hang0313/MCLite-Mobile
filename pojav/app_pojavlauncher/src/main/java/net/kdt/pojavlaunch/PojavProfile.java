package net.kdt.pojavlaunch;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import net.kdt.pojavlaunch.value.MinecraftAccount;

public class PojavProfile {
	private static final String PROFILE_PREF = "pojav_profile";
	private static final String PROFILE_PREF_FILE = "file";

	public static SharedPreferences getPrefs(Context ctx) {
		return ctx.getSharedPreferences(PROFILE_PREF, Context.MODE_PRIVATE);
	}

    public static MinecraftAccount getCurrentProfileContent(@NonNull Context ctx, @Nullable String profileName) {
        String name = profileName == null ? getCurrentProfileName(ctx) : profileName;
        MinecraftAccount account = MinecraftAccount.load(name);
        if (account != null) return account;
        // 跨进程 prefs 可能还没同步；直接扫描 accounts 目录取第一个账号，避免 null 崩在 getMinecraftClientArgs
        try {
            java.io.File dir = new java.io.File(net.kdt.pojavlaunch.Tools.DIR_ACCOUNT_NEW);
            java.io.File[] files = dir.listFiles();
            if (files != null) {
                for (java.io.File f : files) {
                    String fn = f.getName();
                    if (!fn.endsWith(".json")) continue;
                    String candidate = fn.substring(0, fn.length() - 5);
                    account = MinecraftAccount.load(candidate);
                    if (account != null) {
                        setCurrentProfile(ctx, candidate);
                        return account;
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    public static String getCurrentProfileName(Context ctx) {
        String name = getPrefs(ctx).getString(PROFILE_PREF_FILE, "");
        // A dirty fix
        if (!name.isEmpty() && name.startsWith(Tools.DIR_ACCOUNT_NEW) && name.endsWith(".json")) {
            name = name.substring(0, name.length() - 5).replace(Tools.DIR_ACCOUNT_NEW, "").replace(".json", "");
            setCurrentProfile(ctx, name);
        }
        return name;
    }
	
	public static void setCurrentProfile(@NonNull Context ctx, @Nullable  Object obj) {
		SharedPreferences.Editor pref = getPrefs(ctx).edit();
		
		try { if (obj instanceof String) {
                String acc = (String) obj;
				pref.putString(PROFILE_PREF_FILE, acc);
                //MinecraftAccount.clearTempAccount();
			} else if (obj == null) {
				pref.putString(PROFILE_PREF_FILE, "");
			} else {
				throw new IllegalArgumentException("Profile must be String.class or null");
			}
		} finally {
			pref.commit();
		}
	}
}
