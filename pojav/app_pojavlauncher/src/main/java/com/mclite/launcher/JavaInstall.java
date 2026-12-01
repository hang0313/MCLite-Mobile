package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java 版本匹配（core/java.py 的移植）。
 *
 * 和 PC 版的区别只有一处：PC 会下载 Adoptium / Mojang 运行时并解压，
 * 安卓上要让运行环境（FCL / Pojav / Amethyst 的 JRE 构建）来装，
 * 所以「装」这一动作走 {@link Platform#javaInstall}，这里只负责：
 * 这个版本要哪个 Java、现有运行时里挑哪个、没有就让它装。
 */
public final class JavaInstall {

    private JavaInstall() { }

    /** 探测结果缓存（platform.javaList 要遍历运行时目录，别每次启动都扫一遍）。 */
    private static volatile List<JSONObject> cache;

    // ------------------------------------------------------------ 版本要求

    /**
     * 各 MC 版本建议的 Java 主版本。
     *
     * 和 PC 版 java.py 的 required_major 一致，唯独 1.17 这一档写成 16（java.py 里
     * 因为走元数据优先，实际也会拿到 16；只有元数据读不到时才落到这张表）。
     */
    public static int requiredMajor(String mcVersion) {
        String v = mcVersion == null ? "" : mcVersion;
        int dash = v.indexOf('-');
        if (dash > 0) v = v.substring(0, dash);

        int major = -1, minor = 0, patch = 0, n = 0;
        String[] segs = v.split("\\.");
        for (String seg : segs) {
            Matcher m = Pattern.compile("^\\d+").matcher(seg);
            if (!m.find()) break;
            int val;
            try {
                val = Integer.parseInt(m.group());
            } catch (Exception e) {
                break;
            }
            if (n == 0) major = val;
            else if (n == 1) minor = val;
            else if (n == 2) patch = val;
            n++;
            if (n >= 3) break;
        }
        if (n == 0 || major < 0) return 21;
        // 新编号体系（25.x / 26.x…）实际是 1.21 之后的版本，一律要 Java 21
        if (major >= 2) return 21;
        if (minor > 20 || (minor == 20 && patch >= 5)) return 21;
        if (minor == 17) return 16;
        if (minor >= 18) return 17;
        return 8;
    }

    /** 综合判断所需 Java 主版本：版本元数据最准，读不到才按版本号猜。 */
    public static int neededFor(String versionId) {
        Integer exact = metadataMajor(versionId);
        if (exact != null && exact.intValue() > 0) return exact.intValue();
        return requiredMajor(versionId);
    }

    /** 从版本 json（含继承链）的 javaVersion.majorVersion 读。 */
    private static Integer metadataMajor(String versionId) {
        try {
            JSONObject vj = Mojang.resolve(versionId);
            JSONObject jv = vj.optJSONObject("javaVersion");
            int m = jv == null ? 0 : jv.optInt("majorVersion", 0);
            if (m > 0) return Integer.valueOf(m);
            JSONArray chain = vj.optJSONArray("_chain");
            if (chain != null) {
                for (int i = 0; i < chain.length(); i++) {
                    JSONObject one = Mojang.versionJson(chain.optString(i, ""), false);
                    JSONObject jv2 = one == null ? null : one.optJSONObject("javaVersion");
                    int m2 = jv2 == null ? 0 : jv2.optInt("majorVersion", 0);
                    if (m2 > 0) return Integer.valueOf(m2);
                }
            }
        } catch (Exception ignored) {
            // 版本 json 还没下：按版本号规则兜底就够了
        }
        return null;
    }

    // ------------------------------------------------------------ 探测 / 挑选

    /** 已安装的运行时，按 major 降序（字段见 Platform.javaList，与 java.detect 一致）。 */
    public static List<JSONObject> detect(boolean refresh) {
        List<JSONObject> cached = cache;
        if (!refresh && cached != null) return cached;
        List<JSONObject> out = new ArrayList<JSONObject>();
        try {
            List<JSONObject> raw = Launcher.get().platform.javaList();
            if (raw != null) {
                for (JSONObject j : raw) {
                    if (j != null && j.optInt("major", 0) > 0) out.add(j);
                }
            }
        } catch (Exception ignored) {
            // 平台还没准备好：当成没装 Java，让上层给提示
        }
        Collections.sort(out, new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                return b.optInt("major", 0) - a.optInt("major", 0);
            }
        });
        cache = out;
        return out;
    }

    public static JSONArray detectJson(boolean refresh) {
        JSONArray arr = new JSONArray();
        for (JSONObject j : detect(refresh)) Mojang.add(arr, j);
        return arr;
    }

    /**
     * 挑一个能跑这个版本的 java 路径：优先精确匹配，其次最接近的更高版本，
     * 最后退回已装的最高的那个（和 java.pick_for 一样）。
     */
    public static String pickFor(String versionId, String preferred, List<JSONObject> runtimes) {
        if (preferred != null && !preferred.trim().isEmpty()
                && new File(preferred.trim()).isFile()) {
            return preferred.trim();
        }
        List<JSONObject> js = runtimes == null ? detect(false) : runtimes;
        if (js == null || js.isEmpty()) return null;
        int need;
        try {
            need = neededFor(versionId);
        } catch (Exception e) {
            need = requiredMajor(versionId);
        }
        String nearestHigher = null;
        for (JSONObject j : js) {          // 已按 major 降序，循环完 nearestHigher 是最接近的更高版本
            int m = j.optInt("major", 0);
            String path = j.optString("path", "");
            if (m == need) return path;
            if (m > need) nearestHigher = path;
        }
        if (nearestHigher != null && !nearestHigher.isEmpty()) return nearestHigher;
        return js.get(0).optString("path", "");
    }

    /** 现有运行时里有没有满足 need 的。 */
    private static boolean fits(List<JSONObject> js, int need) {
        for (JSONObject j : js) {
            int m = j.optInt("major", 0);
            if (need <= 8 ? m == need : m >= need) return true;
        }
        return false;
    }

    /**
     * 确保有能跑该版本的 Java，返回 java 路径。
     *
     * 逻辑照 java.ensure_java：先看现成的够不够，不够才自动装；
     * 装完必须重新探测（不然下次还说「没有 Java」）。
     */
    public static String ensure(String versionId, String preferred, Tasks.Emitter emit)
            throws Exception {
        final int need = neededFor(versionId);
        List<JSONObject> js = detect(false);
        String have = pickFor(versionId, preferred, js);
        if (have != null && fits(js, need)) return have;

        emit.log("未找到匹配的 Java " + need + "，正在自动下载…");
        // 安卓的运行时构建只有 8/17/21 三档；1.17 要的 16 用 17 跑（官方运行时也不再分发 16）
        final int installMajor = need == 16 ? 17 : need;
        if (installMajor != need) emit.log("1.17 用 Java 17 启动（不再分发 Java 16 运行时）");
        try {
            Launcher.get().platform.javaInstall(installMajor, emit);
        } catch (Exception e) {
            throw new Exception("Java " + installMajor + " 安装失败：" + Mojang.errMsg(e));
        }
        js = detect(true);
        String p = pickFor(versionId, "", js);
        if (p == null || p.isEmpty()) {
            throw new Exception("Java " + need + " 安装后仍未检测到，请到「设置」里手动指定 Java");
        }
        return p;
    }

    /** 运行时目录变了（刚装完）要清缓存。 */
    public static void invalidate() {
        cache = null;
    }
}
