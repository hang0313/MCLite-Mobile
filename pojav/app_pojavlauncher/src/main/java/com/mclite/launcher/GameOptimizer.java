package com.mclite.launcher;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 启动前自动中文 + 按设备选择流畅档位。 */
public final class GameOptimizer {

    private static final Map<String, String[]> PROFILES = new LinkedHashMap<String, String[]>();
    static {
        PROFILES.put("low", new String[]{"renderDistance", "4", "simulationDistance", "4",
                "graphicsMode", "0", "renderClouds", "\"false\"", "particles", "2",
                "maxFps", "60", "entityDistanceScaling", "0.5", "mipmapLevels", "0",
                "biomeBlendRadius", "0", "ao", "false", "entityShadows", "false", "enableVsync", "false"});
        PROFILES.put("mid", new String[]{"renderDistance", "6", "simulationDistance", "5",
                "graphicsMode", "1", "renderClouds", "\"true\"", "particles", "1",
                "maxFps", "60", "entityDistanceScaling", "0.75", "mipmapLevels", "2",
                "biomeBlendRadius", "1", "ao", "true", "entityShadows", "true", "enableVsync", "false"});
        PROFILES.put("high", new String[]{"renderDistance", "8", "simulationDistance", "6",
                "graphicsMode", "1", "renderClouds", "\"true\"", "particles", "0",
                "maxFps", "90", "entityDistanceScaling", "1.0", "mipmapLevels", "4",
                "biomeBlendRadius", "2", "ao", "true", "entityShadows", "true", "enableVsync", "false"});
    }

    public static String apply(File gameDir) throws Exception {
        JSONObject info = new JSONObject();
        try { info = Launcher.get().platform.deviceInfo(); } catch (Throwable ignored) { }
        int cores = info.optInt("cores", 4);
        long ram = info.optLong("ramMB", 0);
        String tier = (ram >= 6144 && cores >= 8) ? "high"
                : ((ram >= 4096 && cores >= 6) || (ram == 0 && cores >= 8)) ? "mid" : "low";
        Map<String, String> values = new LinkedHashMap<String, String>();
        values.put("lang", "zh_cn");
        String[] arr = PROFILES.get(tier);
        for (int i = 0; i + 1 < arr.length; i += 2) values.put(arr[i], arr[i + 1]);

        File f = new File(gameDir, "options.txt");
        String old = "";
        if (f.isFile()) {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) Math.min(f.length(), 4 * 1024 * 1024)];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            in.close();
            old = new String(b, 0, off, StandardCharsets.UTF_8);
        }
        StringBuilder out = new StringBuilder();
        Map<String, Boolean> seen = new LinkedHashMap<String, Boolean>();
        for (String line : old.replace("\r\n", "\n").replace("\r", "\n").split("\n")) {
            int pos = line.indexOf(':');
            String key = pos >= 0 ? line.substring(0, pos) : "";
            if (values.containsKey(key)) {
                out.append(key).append(':').append(values.get(key)).append('\n');
                seen.put(key, true);
            } else {
                out.append(line).append('\n');
            }
        }
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (!seen.containsKey(e.getKey())) out.append(e.getKey()).append(':').append(e.getValue()).append('\n');
        }
        File tmp = new File(gameDir, "options.txt.tmp");
        FileOutputStream fo = new FileOutputStream(tmp);
        fo.write(out.toString().getBytes(StandardCharsets.UTF_8));
        fo.close();
        if (f.exists()) f.delete();
        tmp.renameTo(f);
        String label = "low".equals(tier) ? "省电流畅" : ("mid".equals(tier) ? "均衡" : "高画质");
        return "自动优化：中文 + " + label + "画质（渲染距离 " + values.get("renderDistance")
                + "，模拟距离 " + values.get("simulationDistance") + "）";
    }
}
