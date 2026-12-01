package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 模组转换器：Java(jar) ⇄ 基岩版(mcaddon/mcpack)，行为对齐 PC 版 core/convert.py。
 *
 * 设计原则（和 PC 版一致，不要为了「一键成功」而假装能翻译逻辑）：
 * - 资源层（贴图/语言/音效/模型）与声明层（物品/方块定义）可以自动转换；
 * - 逻辑层（Java 字节码 / Mixin  ⇄  基岩版 JS 脚本）在语法和运行时上不可自动等价翻译，
 *   所以只生成移植工程骨架 + 逐项清单，把工作量变成可执行的 TODO。
 *
 * 写文件用的都是内存 zip：转换是同步接口，产物随后放进内存表给下载接口取，
 * 不落盘（手机存储权限要留给用户自己的文件）。
 */
public final class Converter {

    public static final String DIR_JAVA_TO_BEDROCK = "java→bedrock";
    public static final String DIR_BEDROCK_TO_JAVA = "bedrock→java";

    /** 固定命名空间，保证同一个模组每次转换出来的 manifest uuid 一样（PC 版同值）。 */
    private static final String NS_UUID = "6f6d2d63-1a2b-4c3d-9e8f-0a1b2c3d4e5f";

    private static final byte[] PNG_SIG = {
            (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    // ---------------- Java 模组里的资源路径（和 convert.py 的正则一一对应） ----------------

    private static final Pattern P_LANG = Pattern.compile("assets/[^/]+/lang/en_us\\.json");
    private static final Pattern P_TEXTURE =
            Pattern.compile("assets/[^/]+/textures/(item|items|block|blocks|entity|gui)/(.+)\\.png");
    private static final Pattern P_SOUND = Pattern.compile("assets/[^/]+/sounds/.+\\.(ogg|wav|fsb)");
    private static final Pattern P_MODEL = Pattern.compile("assets/[^/]+/models/.+\\.json");
    private static final Pattern P_BLOCKSTATE = Pattern.compile("assets/[^/]+/blockstates/.+\\.json");
    private static final Pattern P_MIXIN = Pattern.compile(".*mixins?.*\\.json");
    private static final Pattern P_RECIPE = Pattern.compile("data/[^/]+/recipes?/.+\\.json");

    // ---------------- 基岩版包里的资源路径 ----------------

    private static final Pattern P_B_TEX = Pattern.compile("textures/(items|blocks|entity)/.+\\.png");
    private static final Pattern P_B_LANG = Pattern.compile("texts/[a-zA-Z_]+\\.lang");
    private static final Pattern P_B_SCRIPT = Pattern.compile("scripts/.+\\.js");
    private static final Pattern P_B_ENTITY = Pattern.compile("entities/.+\\.json");
    private static final Pattern P_B_ITEM = Pattern.compile("items/.+\\.json");
    private static final Pattern P_B_RECIPE = Pattern.compile("recipes/.+\\.json");
    private static final Pattern P_B_SOUND = Pattern.compile("/sounds/.+\\.(ogg|wav)");

    private Converter() { }

    /** 转换结果：报告 + 主产物（+ 反向转换时的第二产物）。 */
    public static final class Result {
        public final JSONObject report;
        public final byte[] bytes;
        public final String filename;
        public final byte[] extraBytes;
        public final String extraFilename;

        Result(JSONObject report, byte[] bytes, String filename,
               byte[] extraBytes, String extraFilename) {
            this.report = report;
            this.bytes = bytes;
            this.filename = filename;
            this.extraBytes = extraBytes;
            this.extraFilename = extraFilename;
        }
    }

    // =========================================================
    //  Java 模组  →  基岩版 addon
    // =========================================================

    public static Result javaToBedrock(byte[] data, String filename) throws Exception {
        if (data == null || data.length == 0) throw new ApiException("文件为空或损坏");
        ZipIn z = new ZipIn(data);
        List<String> names = z.names();

        JSONObject report = baseReport(DIR_JAVA_TO_BEDROCK, filename);
        JSONObject meta = parseJavaMeta(z, names);

        String modid = jsonStr(meta, "id");
        if (modid.isEmpty()) modid = stem(filename);
        modid = modid.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        if (modid.isEmpty()) modid = "mod";
        report.put("mod", meta);

        String name = jsonStr(meta, "name");
        if (name.isEmpty()) name = modid;
        String version = jsonStr(meta, "version");
        String desc = jsonStr(meta, "description");
        if (desc.length() > 200) desc = desc.substring(0, 200);

        // ---- 扫描资源：先列清单再决定怎么搬，报告里的统计就是这一步的数 ----
        List<TexEntry> textures = new ArrayList<TexEntry>();
        for (String n : names) {
            Matcher m = P_TEXTURE.matcher(n);
            if (!m.matches()) continue;
            String slot = m.group(1);
            String rel = m.group(2);
            if (slot.equals("item") || slot.equals("items")) slot = "items";
            else if (slot.equals("block") || slot.equals("blocks")) slot = "blocks";
            try {
                byte[] png = z.read(n);
                if (png == null) continue;
                TexEntry t = new TexEntry(slot, rel, png);
                textures.add(t);
            } catch (Exception ignored) {
                // 单个坏条目不该毁掉整次转换（PC 版同样 continue）
            }
        }
        LinkedHashMap<String, String> lang = javaLang(z, names);

        List<String> sounds = new ArrayList<String>();
        List<String> models = new ArrayList<String>();
        List<String> blockstates = new ArrayList<String>();
        List<String> classes = new ArrayList<String>();
        List<String> mixins = new ArrayList<String>();
        List<String> recipes = new ArrayList<String>();
        for (String n : names) {
            if (P_SOUND.matcher(n).matches()) sounds.add(n);
            if (P_MODEL.matcher(n).matches()) models.add(n);
            if (P_BLOCKSTATE.matcher(n).matches()) blockstates.add(n);
            if (n.endsWith(".class")) classes.add(n);
            if (P_MIXIN.matcher(n).matches()) mixins.add(n);
            if (P_RECIPE.matcher(n).matches()) recipes.add(n);
        }

        JSONObject stats = new JSONObject();
        stats.put("textures", textures.size());
        stats.put("sounds", sounds.size());
        stats.put("models", models.size());
        stats.put("blockstates", blockstates.size());
        stats.put("classes", classes.size());
        stats.put("mixins", mixins.size());
        stats.put("recipes", recipes.size());
        stats.put("lang_entries", lang.size());
        report.put("stats", stats);

        // 资源包阶段顺手记下物品贴图与语言行，行为包阶段还要用（PC 版也是复用这两个变量）
        LinkedHashMap<String, LinkedHashMap<String, String>> itemTextures =
                new LinkedHashMap<String, LinkedHashMap<String, String>>();
        List<String> langLines = new ArrayList<String>();

        // ---- 资源包 ----
        ByteArrayOutputStream rpBuf = new ByteArrayOutputStream();
        ZipOutputStream rp = new ZipOutputStream(rpBuf);
        try {
            putJson(rp, "manifest.json", mcmetaManifest(name, modid, desc, "rp", version));
            putBytes(rp, "pack_icon.png", pngIcon());
            JSONArray languages = new JSONArray();
            languages.put("en_US");
            putJsonArray(rp, "texts/languages.json", languages);

            for (TexEntry t : textures) {
                String base = basename(t.rel);
                if (t.slot.equals("items") || t.slot.equals("blocks")) {
                    String tname = modid + "_" + safe(base);
                    putBytes(rp, "textures/" + t.slot + "/" + tname + ".png", t.png);
                    itemSlot(itemTextures, t.slot).put(tname, "textures/" + t.slot + "/" + tname);
                    converted(report, "纹理 " + t.slot + "/" + t.rel + ".png → textures/"
                            + t.slot + "/" + tname + ".png");
                    // 语言键：Java 的 item.mod:ruby=红宝石 里通常含贴图短名，取第一条做显示名
                    for (Map.Entry<String, String> e : lang.entrySet()) {
                        if (e.getKey().contains(base)) {
                            langLines.add("item." + modid + ":" + safe(base) + "=" + e.getValue());
                            break;
                        }
                    }
                } else if (t.slot.equals("entity")) {
                    putBytes(rp, "textures/entity/" + t.rel + ".png", t.png);
                    converted(report, "实体纹理 entity/" + t.rel + ".png");
                } else {
                    // gui 贴图对不上基岩版的任何图集，只能原样搬过去当素材
                    putBytes(rp, "textures/gui/" + t.rel + ".png", t.png);
                }
            }

            if (!itemTextures.isEmpty()) {
                putJson(rp, "textures/item_texture.json",
                        atlasJson(modid, "atlas.items", itemTextures.get("items"), false));
                putJson(rp, "textures/terrain_texture.json",
                        atlasJson(modid, "atlas.terrain", itemTextures.get("blocks"), true));
            }

            for (String n : sounds) {
                int idx = n.indexOf("/sounds/");
                if (idx < 0) continue;
                String rel = n.substring(idx + "/sounds/".length());
                try {
                    byte[] b = z.read(n);
                    if (b != null) putBytes(rp, "sounds/" + rel, b);
                } catch (Exception ignored) { }
            }
            if (!sounds.isEmpty()) converted(report, "音效文件 ×" + sounds.size() + " → sounds/");

            // 去重并排序：lang 里同一贴图可能有多条命中，只保留一套
            LinkedHashSet<String> uniq = new LinkedHashSet<String>(langLines);
            List<String> sorted = new ArrayList<String>(uniq);
            java.util.Collections.sort(sorted);
            if (!sorted.isEmpty()) {
                putText(rp, "texts/en_US.lang", join(sorted, "\n"));
                converted(report, "语言条目 ×" + uniq.size() + " → texts/en_US.lang");
            } else {
                putText(rp, "texts/en_US.lang", "pack.name=" + name + "\n");
            }
        } finally {
            close(rp);
        }

        // ---- 行为包：为每个物品贴图生成一个能直接进游戏的基础物品定义 ----
        ByteArrayOutputStream bpBuf = new ByteArrayOutputStream();
        ZipOutputStream bp = new ZipOutputStream(bpBuf);
        int generated = 0;
        try {
            putJson(bp, "manifest.json", mcmetaManifest(name, modid, desc, "bp", version));
            putBytes(bp, "pack_icon.png", pngIcon());

            LinkedHashMap<String, String> itemTex = itemTextures.get("items");
            if (itemTex == null) itemTex = new LinkedHashMap<String, String>();
            for (Map.Entry<String, String> e : itemTex.entrySet()) {
                String tname = e.getKey();
                String shortName = replaceFirst(tname, modid + "_", "");
                String display = shortName;
                for (String line : langLines) {
                    if (line.contains(shortName)) {
                        int eq = line.indexOf('=');
                        if (eq >= 0) display = line.substring(eq + 1);
                        break;
                    }
                }
                JSONObject itemDef = new JSONObject();
                itemDef.put("format_version", "1.20.50");
                JSONObject mcItem = new JSONObject();
                JSONObject d = new JSONObject();
                d.put("identifier", modid + ":" + safe(shortName));
                JSONObject menu = new JSONObject();
                menu.put("category", "items");
                menu.put("group", shortName.contains("food")
                        ? "itemGroup.name.miscFood" : "itemGroup.name.items");
                d.put("menu_category", menu);
                JSONObject comps = new JSONObject();
                JSONObject icon = new JSONObject();
                icon.put("texture", tname);
                comps.put("minecraft:icon", icon);
                JSONObject dn = new JSONObject();
                dn.put("value", display);
                comps.put("minecraft:display_name", dn);
                comps.put("minecraft:max_stack_size", 64);
                mcItem.put("description", d);
                mcItem.put("components", comps);
                itemDef.put("minecraft:item", mcItem);
                putJson(bp, "items/" + modid + "_" + safe(shortName) + ".json", itemDef);
                generated++;
            }
        } finally {
            close(bp);
        }
        if (generated > 0) {
            converted(report, "自动生成基岩版物品定义 ×" + generated + "（可在 items/ 下调整）");
        }

        // ---- 合成 mcaddon：外层只有两个目录，和 PC 版结构一致 ----
        ByteArrayOutputStream addonBuf = new ByteArrayOutputStream();
        ZipOutputStream az = new ZipOutputStream(addonBuf);
        try {
            az.putNextEntry(new ZipEntry(modid + "_RP/"));
            az.closeEntry();
            copyZip(rpBuf.toByteArray(), az, modid + "_RP/");
            az.putNextEntry(new ZipEntry(modid + "_BP/"));
            az.closeEntry();
            copyZip(bpBuf.toByteArray(), az, modid + "_BP/");
        } finally {
            close(az);
        }

        addJavaManual(report, classes, mixins, models, blockstates, recipes);

        byte[] addon = addonBuf.toByteArray();
        String addonName = modid + "_bedrock.mcaddon";
        JSONObject output = new JSONObject();
        output.put("name", addonName);
        output.put("size", addon.length);
        report.put("output", output);
        return new Result(report, addon, addonName, null, null);
    }

    // =========================================================
    //  基岩版 addon  →  Java 资源包 + Fabric 模组骨架
    // =========================================================

    public static Result bedrockToJava(byte[] data, String filename) throws Exception {
        if (data == null || data.length == 0) throw new ApiException("文件为空或损坏");
        ZipIn z = new ZipIn(data);
        List<String> names = z.names();

        JSONObject report = baseReport(DIR_BEDROCK_TO_JAVA, filename);

        // 包根：可能是单个 RP/BP，也可能是 mcaddon 里含多级目录
        Set<String> rootSet = new TreeSet<String>();
        for (String n : names) {
            int s = n.indexOf('/');
            if (s > 0) rootSet.add(n.substring(0, s));
        }
        List<String> roots = new ArrayList<String>();
        roots.add("");
        roots.addAll(rootSet);

        List<Pack> packs = new ArrayList<Pack>();
        for (String r : roots) {
            JSONObject m = bedrockManifest(z, r);
            if (m != null) packs.add(new Pack(r, m));
        }
        if (packs.isEmpty()) {
            throw new ApiException("这不是有效的基岩版整合包：找不到 manifest.json");
        }

        JSONObject header = packs.get(0).manifest.optJSONObject("header");
        String name = header == null ? "" : jsonStr(header, "name");
        if (name.isEmpty()) name = stem(filename);
        String ns = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        if (ns.isEmpty()) ns = "addon";
        String version = header == null ? "1.0.0" : versionText(header);

        JSONObject mod = new JSONObject();
        mod.put("name", name);
        mod.put("version", version);
        mod.put("namespace", ns);
        mod.put("packs", packs.size());
        report.put("mod", mod);

        // ---- 逐包收集资源 ----
        List<TexEntry> textures = new ArrayList<TexEntry>();
        LinkedHashMap<String, LinkedHashMap<String, String>> langs =
                new LinkedHashMap<String, LinkedHashMap<String, String>>();
        List<String> scripts = new ArrayList<String>();
        List<String[]> entities = new ArrayList<String[]>();
        List<String[]> itemsJson = new ArrayList<String[]>();
        List<String[]> recipes = new ArrayList<String[]>();

        for (Pack pk : packs) {
            String pre = pk.base.isEmpty() ? "" : pk.base + "/";
            for (String n : names) {
                if (!n.startsWith(pre)) continue;
                String rel = n.substring(pre.length());
                if (P_B_TEX.matcher(rel).matches()) {
                    try {
                        byte[] png = z.read(n);
                        if (png != null) textures.add(new TexEntry(null, rel, png));
                    } catch (Exception ignored) { }
                } else if (P_B_LANG.matcher(rel).matches()) {
                    if (!langs.containsKey(rel)) {
                        LinkedHashMap<String, String> lang = bedrockLang(z, pk.base);
                        if (!lang.isEmpty()) langs.put(rel, lang);
                    }
                } else if (P_B_SCRIPT.matcher(rel).matches()) {
                    scripts.add(rel);
                } else if (P_B_ENTITY.matcher(rel).matches()) {
                    entities.add(new String[]{rel, n});
                } else if (P_B_ITEM.matcher(rel).matches()) {
                    itemsJson.add(new String[]{rel, n});
                } else if (P_B_RECIPE.matcher(rel).matches()) {
                    recipes.add(new String[]{rel, n});
                }
            }
        }

        JSONObject stats = new JSONObject();
        stats.put("textures", textures.size());
        stats.put("langs", langs.size());
        stats.put("scripts", scripts.size());
        stats.put("entities", entities.size());
        stats.put("items", itemsJson.size());
        stats.put("recipes", recipes.size());
        report.put("stats", stats);

        // ---- Java 资源包 ----
        List<String[]> itemIds = new ArrayList<String[]>();
        ByteArrayOutputStream rpBuf = new ByteArrayOutputStream();
        ZipOutputStream rp = new ZipOutputStream(rpBuf);
        try {
            JSONObject pack = new JSONObject();
            pack.put("pack_format", 15);
            pack.put("description", name + " — converted from Bedrock addon");
            JSONObject mcmeta = new JSONObject();
            mcmeta.put("pack", pack);
            putJson(rp, "pack.mcmeta", mcmeta);
            putBytes(rp, "pack.png", pngIcon());

            for (TexEntry t : textures) {
                String[] seg = t.rel.split("/");
                String slot = seg.length > 1 ? seg[1] : "";
                String jslot = slot.equals("items") ? "item" : (slot.equals("blocks") ? "block" : slot);
                String base = replaceAll(stem(t.rel), ns + "_", "");
                putBytes(rp, "assets/" + ns + "/textures/" + jslot + "/" + base + ".png", t.png);
                converted(report, t.rel + " → assets/" + ns + "/textures/" + jslot + "/" + base + ".png");
            }

            // 语言：基岩版 item.ns:ruby=名  →  Java 的 item.ns.ruby
            for (Map.Entry<String, LinkedHashMap<String, String>> le : langs.entrySet()) {
                String loc = stem(le.getKey());
                JSONObject mapped = new JSONObject();
                for (Map.Entry<String, String> e : le.getValue().entrySet()) {
                    String k = e.getKey();
                    if (k.startsWith("pack.") || k.contains("=")) continue;
                    if (k.contains(":") && k.contains(".")) {
                        int dot = k.indexOf('.');
                        String nsPart = k.substring(0, dot);
                        String rest = k.substring(dot + 1).replace(":", ".");
                        mapped.put(nsPart + "." + rest, e.getValue());
                    } else {
                        mapped.put(k, e.getValue());
                    }
                }
                putJson(rp, "assets/" + ns + "/lang/" + loc.toLowerCase(Locale.ROOT) + ".json", mapped);
                converted(report, le.getKey() + " → assets/" + ns + "/lang/"
                        + loc.toLowerCase(Locale.ROOT) + ".json (" + mapped.length() + " 条)");
            }

            // 物品：生成 Java 物品模型（真正的注册代码在骨架里）
            for (String[] it : itemsJson) {
                JSONObject d;
                try {
                    d = jsonObj(z.read(it[1]));
                } catch (Exception e) {
                    continue;
                }
                JSONObject mcItem = d.optJSONObject("minecraft:item");
                JSONObject desc = mcItem == null ? null : mcItem.optJSONObject("description");
                String ident = desc == null ? "" : jsonStr(desc, "identifier");
                if (ident.isEmpty()) ident = ns + ":" + stem(it[0]);
                String tex = "";
                if (mcItem != null) {
                    JSONObject comps = mcItem.optJSONObject("components");
                    JSONObject icon = comps == null ? null : comps.optJSONObject("minecraft:icon");
                    if (icon != null) tex = jsonStr(icon, "texture");
                }
                if (tex.isEmpty()) {
                    int c = ident.lastIndexOf(':');
                    tex = c >= 0 ? ident.substring(c + 1) : ident;
                }
                String shortName = replaceAll(tex, ns + "_", "");
                itemIds.add(new String[]{ident, shortName});
                putJson(rp, "assets/" + ns + "/models/item/" + shortName + ".json",
                        javaItemModel(ns, shortName));
                converted(report, "物品 " + ident + " → Java 物品模型 item/" + shortName + ".json");
            }

            // 音效（注意：这里是整个 zip 里所有 /sounds/ 下的 ogg/wav）
            int soundCount = 0;
            for (String n : names) {
                // 用 find 而不是 matches：PC 版是 re.search，路径前面有包根目录
                if (!P_B_SOUND.matcher(n).find()) continue;
                int idx = n.indexOf("/sounds/");
                if (idx < 0) continue;
                String rel = n.substring(idx + "/sounds/".length());
                try {
                    byte[] b = z.read(n);
                    if (b != null) putBytes(rp, "assets/" + ns + "/sounds/" + rel, b);
                    soundCount++;
                } catch (Exception ignored) { }
            }
            if (soundCount > 0) converted(report, "音效 ×" + soundCount + " → assets/" + ns + "/sounds/");
        } finally {
            close(rp);
        }

        // ---- 人工清单（要在写 PORTING.md 之前准备好） ----
        // PC 版是先写 PORTING.md 再追加 manual，导致文档里的「待人工实现」永远是空的；
        // 这里调换顺序，让 PORTING.md 真的能当迁移清单用（JSON 报告的字段不变）。
        if (!scripts.isEmpty()) {
            manual(report, "行为包脚本 " + scripts.size() + " 个 JavaScript 文件",
                    "基岩版 Script API（world/player/entity 事件）与 Java 的注册式 API 完全不同。",
                    "在骨架的 onInitialize() 中改写为 Registry.register(...) / UseBlockCallback 等 Fabric 事件。");
        }
        if (!entities.isEmpty()) {
            manual(report, "自定义实体 " + entities.size() + " 个",
                    "基岩版实体定义（entities/*.json + 几何体 + 动画控制器）没有 Java 等价格式。",
                    "Java 实体需要 EntityType + 渲染器 + EntityModel 代码，建议参考 Fabric 官方实体示例重写。");
        }
        if (!recipes.isEmpty()) {
            manual(report, "配方 " + recipes.size() + " 条",
                    "基岩版配方字段（tags/priority/unlock）与 Java 版不同。",
                    "转为 data/" + ns + "/recipes/*.json，把 minecraft:recipe_shaped 改为 minecraft:crafting_shaped。");
        }
        manual(report, "资源包已可直接使用",
                "贴图、语言、物品模型已按 Java 版结构生成。",
                "把 " + ns + "_resourcepack.zip 放入 resourcepacks/ 即可加载；模组骨架在 "
                        + ns + "_fabric_skeleton.zip。");

        // ---- Fabric 工程骨架（PORTING.md 里带上上面整理好的清单） ----
        String className = camelClass(ns);
        StringBuilder itemTodos = new StringBuilder();
        for (int i = 0; i < Math.min(40, itemIds.size()); i++) {
            itemTodos.append("        // - 物品 ").append(itemIds.get(i)[0]).append(" 需要注册\n");
        }

        ByteArrayOutputStream skelBuf = new ByteArrayOutputStream();
        ZipOutputStream skel = new ZipOutputStream(skelBuf);
        try {
            putJson(skel, "fabric.mod.json", fabricModJson(ns, version, name, filename, className));
            putText(skel, "build.gradle", buildGradle(ns, version));
            putText(skel, "src/main/java/com/" + ns + "/" + className + ".java",
                    mainClassSource(ns, className, itemTodos.toString()));
            for (String[] it : itemIds) {
                putJson(skel, "src/main/resources/assets/" + ns + "/models/item/"
                        + it[1] + ".json", javaItemModel(ns, it[1]));
            }
            putText(skel, "PORTING.md", portingMd(report, itemIds, scripts));
        } finally {
            close(skel);
        }

        byte[] rpBytes = rpBuf.toByteArray();
        byte[] skelBytes = skelBuf.toByteArray();
        JSONObject rpOut = new JSONObject();
        rpOut.put("name", ns + "_resourcepack.zip");
        rpOut.put("size", rpBytes.length);
        JSONObject skelOut = new JSONObject();
        skelOut.put("name", ns + "_fabric_skeleton.zip");
        skelOut.put("size", skelBytes.length);
        JSONObject output = new JSONObject();
        output.put("resourcepack", rpOut);
        output.put("skeleton", skelOut);
        report.put("output", output);

        return new Result(report, rpBytes, ns + "_resourcepack.zip",
                skelBytes, ns + "_fabric_skeleton.zip");
    }

    // =========================================================
    //  Java 模组元信息
    // =========================================================

    private static JSONObject parseJavaMeta(ZipIn z, List<String> names) {
        JSONObject info = new JSONObject();
        try {
            info.put("id", "");
            info.put("name", "");
            info.put("version", "");
            info.put("description", "");
            info.put("loader", "unknown");
            info.put("authors", new JSONArray());
        } catch (Exception ignored) { }

        Set<String> set = new LinkedHashSet<String>(names);
        try {
            if (set.contains("fabric.mod.json")) {
                JSONObject d = jsonObj(z.read("fabric.mod.json"));
                String id = jsonStr(d, "id");
                String nm = jsonStr(d, "name");
                if (nm.isEmpty()) nm = id;
                info.put("id", id);
                info.put("name", nm);
                info.put("version", jsonStr(d, "version"));
                info.put("description", jsonStr(d, "description"));
                info.put("loader", "fabric");
                JSONArray authors = new JSONArray();
                JSONArray a = d.optJSONArray("authors");
                if (a != null) {
                    for (int i = 0; i < a.length() && authors.length() < 5; i++) {
                        Object o = a.opt(i);
                        if (o instanceof JSONObject) {
                            authors.put(((JSONObject) o).optString("name", ""));
                        } else if (o != null && o != JSONObject.NULL) {
                            authors.put(String.valueOf(o));
                        }
                    }
                }
                info.put("authors", authors);
            } else if (set.contains("META-INF/mods.toml")
                    || set.contains("META-INF/neoforge.mods.toml")) {
                String f = set.contains("META-INF/neoforge.mods.toml")
                        ? "META-INF/neoforge.mods.toml" : "META-INF/mods.toml";
                String raw = text(z.read(f));
                boolean neoforge = f.contains("neoforge");
                Map<String, String> t = parseTomlMods(raw);
                if (t != null) {
                    info.put("id", nz(t.get("modId")));
                    info.put("name", nz(t.get("displayName")).isEmpty()
                            ? nz(t.get("modId")) : nz(t.get("displayName")));
                    info.put("version", nz(t.get("version")));
                    info.put("description", nz(t.get("description")));
                    info.put("loader", neoforge ? "neoforge" : "forge");
                } else {
                    // 没有 tomllib 时的兜底：和 PC 版一样用正则抠字段
                    info.put("id", tomlGrep(raw, "modId"));
                    String dn = tomlGrep(raw, "displayName");
                    info.put("name", dn.isEmpty() ? tomlGrep(raw, "modId") : dn);
                    info.put("version", tomlGrep(raw, "version"));
                    info.put("description", tomlGrep(raw, "description"));
                    info.put("loader", "forge");
                }
            }
        } catch (Exception ignored) {
            // 元信息解析失败不该让转换失败，用空值兜底（PC 版同样吞掉异常）
        }
        return info;
    }

    private static String tomlGrep(String raw, String key) {
        Matcher m = Pattern.compile(key + "\\s*=\\s*\"([^\"]*)\"").matcher(raw);
        return m.find() ? m.group(1) : "";
    }

    /**
     * 只解析 [[mods]] 的第一段（Forge/NeoForge 的 mods.toml 可能有多个 mod，
     * PC 版也是取 [0]）。解析不了返回 null，让调用方退回正则。
     */
    private static Map<String, String> parseTomlMods(String raw) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        String[] lines = raw.split("\r?\n", -1);
        boolean inMods = false;
        boolean done = false;
        for (int i = 0; i < lines.length && !done; i++) {
            String t = lines[i].trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.startsWith("[")) {
                if (t.equals("[[mods]]")) {
                    if (inMods) break;
                    inMods = true;
                    continue;
                }
                if (inMods) break;      // 第一个 [[mods]] 结束
                continue;
            }
            if (!inMods) continue;
            int eq = t.indexOf('=');
            if (eq < 0) continue;
            String key = t.substring(0, eq).trim();
            String val = t.substring(eq + 1).trim();
            int hash = commentStart(val);
            if (hash >= 0) val = val.substring(0, hash).trim();
            if (val.startsWith("\"\"\"") || val.startsWith("'''")) {
                String q3 = val.substring(0, 3);
                String body = val.substring(3);
                int close = body.indexOf(q3);
                if (close >= 0) {
                    body = body.substring(0, close);
                } else {
                    StringBuilder sb = new StringBuilder(body);
                    for (i++; i < lines.length; i++) {
                        int c2 = lines[i].indexOf(q3);
                        if (c2 >= 0) {
                            sb.append('\n').append(lines[i], 0, c2);
                            break;
                        }
                        sb.append('\n').append(lines[i]);
                    }
                    body = sb.toString();
                }
                out.put(key, trimMultiline(body));
            } else {
                out.put(key, unquoteToml(val));
            }
        }
        return inMods ? out : null;
    }

    private static int commentStart(String s) {
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"') i++;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '#') {
                return i;
            }
        }
        return -1;
    }

    private static String unquoteToml(String v) {
        if (v.length() >= 2) {
            char q = v.charAt(0);
            if ((q == '"' || q == '\'') && v.charAt(v.length() - 1) == q) {
                String body = v.substring(1, v.length() - 1);
                if (q == '\'') return body;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < body.length(); i++) {
                    char c = body.charAt(i);
                    if (c == '\\' && i + 1 < body.length()) {
                        char n = body.charAt(++i);
                        if (n == 'n') sb.append('\n');
                        else if (n == 't') sb.append('\t');
                        else if (n == 'r') sb.append('\r');
                        else sb.append(n);
                    } else {
                        sb.append(c);
                    }
                }
                return sb.toString();
            }
        }
        return v;
    }

    private static String trimMultiline(String s) {
        int start = 0;
        while (start < s.length() && (s.charAt(start) == '\n' || s.charAt(start) == '\r')) start++;
        int end = s.length();
        while (end > start && Character.isWhitespace(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    private static LinkedHashMap<String, String> javaLang(ZipIn z, List<String> names) {
        LinkedHashMap<String, String> merged = new LinkedHashMap<String, String>();
        for (String n : names) {
            if (!P_LANG.matcher(n).matches()) continue;
            try {
                JSONObject d = jsonObj(z.read(n));
                Iterator<String> it = d.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = d.opt(k);
                    if (v instanceof String) merged.put(k, (String) v);
                    else if (v != null && v != JSONObject.NULL) merged.put(k, String.valueOf(v));
                }
            } catch (Exception ignored) { }
        }
        return merged;
    }

    // =========================================================
    //  基岩版包读取
    // =========================================================

    private static JSONObject bedrockManifest(ZipIn z, String base) {
        String p = base.isEmpty() ? "manifest.json" : base + "/manifest.json";
        try {
            byte[] b = z.read(p);
            return b == null ? null : jsonObj(b);
        } catch (Exception e) {
            return null;
        }
    }

    private static LinkedHashMap<String, String> bedrockLang(ZipIn z, String base) {
        LinkedHashMap<String, String> out = new LinkedHashMap<String, String>();
        List<String> cands = new ArrayList<String>();
        // 和 PC 版一样直接拼 base（base 为空时是 "/texts/..."，读不到就换下一个）
        cands.add(base + "/texts/en_US.lang");
        cands.add(base + "/texts/en_GB.lang");
        cands.add("texts/en_US.lang");
        for (String c : cands) {
            byte[] b = null;
            try {
                b = z.read(c);
            } catch (Exception ignored) { }
            if (b == null) continue;
            for (String line : text(b).split("\r?\n", -1)) {
                if (line.contains("=") && !line.trim().startsWith("#")) {
                    int eq = line.indexOf('=');
                    out.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
            }
            if (!out.isEmpty()) break;
        }
        return out;
    }

    // =========================================================
    //  生成的 JSON / 代码模板
    // =========================================================

    /** 基岩版 manifest：uuid 必须是确定的，否则每次转换都会让游戏当成新包。 */
    private static JSONObject mcmetaManifest(String name, String modid, String desc,
                                             String kind, String version) throws Exception {
        int[] ver = parseVersion(version);
        JSONObject header = new JSONObject();
        header.put("name", name);
        header.put("description", desc == null || desc.isEmpty()
                ? "Converted from Java mod: " + modid : desc);
        header.put("uuid", detUuid(modid, kind, "header"));
        header.put("version", intArray(ver));
        JSONArray minEngine = new JSONArray();
        minEngine.put(1);
        minEngine.put(20);
        minEngine.put(50);
        header.put("min_engine_version", minEngine);

        JSONObject module = new JSONObject();
        module.put("type", "bp".equals(kind) ? "data" : "resources");
        module.put("uuid", detUuid(modid, kind, "module"));
        module.put("version", intArray(ver));
        JSONArray modules = new JSONArray();
        modules.put(module);

        JSONObject m = new JSONObject();
        m.put("format_version", 2);
        m.put("header", header);
        m.put("modules", modules);
        return m;
    }

    private static JSONObject atlasJson(String modid, String atlas,
                                        LinkedHashMap<String, String> data, boolean terrain)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("resource_pack_name", modid);
        o.put("texture_name", atlas);
        if (terrain) {
            o.put("padding", 8);
            o.put("num_mip_levels", 4);
        }
        JSONObject td = new JSONObject();
        if (data != null) {
            for (Map.Entry<String, String> e : data.entrySet()) {
                JSONObject v = new JSONObject();
                v.put("textures", e.getValue());
                td.put(e.getKey(), v);
            }
        }
        o.put("texture_data", td);
        return o;
    }

    private static JSONObject javaItemModel(String ns, String shortName) throws Exception {
        JSONObject o = new JSONObject();
        o.put("parent", "item/generated");
        JSONObject tex = new JSONObject();
        tex.put("layer0", ns + ":item/" + shortName);
        o.put("textures", tex);
        return o;
    }

    private static JSONObject fabricModJson(String ns, String version, String name,
                                            String filename, String className) throws Exception {
        JSONObject o = new JSONObject();
        o.put("schemaVersion", 1);
        o.put("id", ns);
        o.put("version", version);
        o.put("name", name);
        o.put("description", "由 " + basename(filename) + " 转换生成的移植工程骨架");
        JSONArray authors = new JSONArray();
        authors.put("converted-by-MCLite");
        o.put("authors", authors);
        o.put("license", "MIT");
        o.put("environment", "*");
        JSONObject entry = new JSONObject();
        JSONArray main = new JSONArray();
        main.put("com." + ns + "." + className);
        entry.put("main", main);
        o.put("entrypoints", entry);
        JSONObject depends = new JSONObject();
        depends.put("fabricloader", ">=0.15.0");
        depends.put("minecraft", ">=1.20");
        depends.put("java", ">=17");
        o.put("depends", depends);
        return o;
    }

    private static String buildGradle(String ns, String version) {
        return "plugins {\n"
                + "    id 'fabric-loom' version '1.6-SNAPSHOT'\n"
                + "    id 'maven-publish'\n"
                + "}\n"
                + "version = '" + version + "'\n"
                + "group = 'com." + ns + "'\n"
                + "base { archivesName = '" + ns + "' }\n"
                + "repositories { mavenCentral() }\n"
                + "dependencies {\n"
                + "    minecraft \"com.mojang:minecraft:1.20.1\"\n"
                + "    mappings \"net.fabricmc:yarn:1.20.1+build.10:v2\"\n"
                + "    modImplementation \"net.fabricmc:fabric-loader:0.15.11\"\n"
                + "    modImplementation \"net.fabricmc.fabric-api:fabric-api:0.92.2+1.20.1\"\n"
                + "}\n"
                + "processResources {\n"
                + "    inputs.property \"version\", project.version\n"
                + "    filesMatching(\"fabric.mod.json\") { expand \"version\": project.version }\n"
                + "}\n";
    }

    private static String mainClassSource(String ns, String className, String itemTodos) {
        return "package com." + ns + ";\n"
                + "\n"
                + "import net.fabricmc.api.ModInitializer;\n"
                + "import org.slf4j.Logger;\n"
                + "import org.slf4j.LoggerFactory;\n"
                + "\n"
                + "public class " + className + " implements ModInitializer {\n"
                + "    public static final String MOD_ID = \"" + ns + "\";\n"
                + "    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);\n"
                + "\n"
                + "    @Override\n"
                + "    public void onInitialize() {\n"
                + "        LOGGER.info(\"[" + ns + "] 移植工程已加载\");\n"
                + "        // TODO: 按「移植清单」把基岩版行为逐项补上\n"
                + itemTodos
                + "    }\n"
                + "}\n";
    }

    private static String portingMd(JSONObject report, List<String[]> items, List<String> scripts)
            throws Exception {
        JSONObject mod = report.optJSONObject("mod");
        String name = mod == null ? "" : jsonStr(mod, "name");
        String ns = mod == null ? "" : jsonStr(mod, "namespace");
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(name).append(" 移植工程\n");
        sb.append("\n");
        sb.append("来源：").append(report.optString("source", "")).append("\n");
        sb.append("命名空间：`").append(ns).append("`\n");
        sb.append("\n");
        sb.append("## 已自动完成\n");
        sb.append("\n");
        JSONArray converted = report.optJSONArray("converted");
        int max = converted == null ? 0 : Math.min(60, converted.length());
        for (int i = 0; i < max; i++) sb.append("- ").append(converted.optString(i)).append("\n");
        sb.append("\n");
        sb.append("## 待人工实现\n");
        sb.append("\n");
        JSONArray manualList = report.optJSONArray("manual");
        if (manualList != null) {
            for (int i = 0; i < manualList.length(); i++) {
                JSONObject m = manualList.optJSONObject(i);
                if (m == null) continue;
                sb.append("### ").append(jsonStr(m, "item")).append("\n");
                sb.append("- 原因：").append(jsonStr(m, "why")).append("\n");
                sb.append("- 做法：").append(jsonStr(m, "how")).append("\n");
                sb.append("\n");
            }
        }
        if (!items.isEmpty()) {
            sb.append("## 物品注册清单\n");
            sb.append("\n");
            sb.append("```java\n");
            for (String[] it : items) {
                int c = it[0].lastIndexOf(':');
                String idPart = c >= 0 ? it[0].substring(c + 1) : it[0];
                String cls = camelClass(idPart.replace(':', '_')).toUpperCase(Locale.ROOT);
                sb.append("public static final Item ").append(cls)
                        .append(" = Registry.register(Registries.ITEM, new Identifier(\"")
                        .append(it[0]).append("\"), new Item(new Item.Settings()));\n");
            }
            sb.append("```\n");
            sb.append("\n");
        }
        if (!scripts.isEmpty()) {
            sb.append("## 脚本文件对照\n");
            sb.append("\n");
            for (String s : scripts) sb.append("- `").append(s).append("` → 需在 Java 侧改写\n");
        }
        sb.append("\n");
        sb.append("---\n");
        sb.append("本文件由 MCLite 模组转换器自动生成。");
        return sb.toString();
    }

    // =========================================================
    //  PNG / UUID
    // =========================================================

    /**
     * 64x64 紫绿格子占位图标。自己拼 PNG 而不是用 ImageIO：
     * 安卓上 ImageIO 不存在，而这里只需要一张合法可解码的图。
     */
    public static byte[] pngIcon() {
        int w = 64;
        int h = 64;
        byte[] raw = new byte[(w * 4 + 1) * h];
        int p = 0;
        for (int y = 0; y < h; y++) {
            raw[p++] = 0;
            for (int x = 0; x < w; x++) {
                boolean green = ((x / 8 + y / 8) % 2) == 0;
                raw[p++] = (byte) (green ? 86 : 40);
                raw[p++] = (byte) (green ? 198 : 44);
                raw[p++] = (byte) (green ? 122 : 58);
                raw[p++] = (byte) 255;
            }
        }
        byte[] ihdr = new byte[13];
        putIntBE(ihdr, 0, w);
        putIntBE(ihdr, 4, h);
        ihdr[8] = 8;     // bit depth
        ihdr[9] = 6;     // color type: RGBA
        ihdr[10] = 0;
        ihdr[11] = 0;
        ihdr[12] = 0;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(PNG_SIG, 0, PNG_SIG.length);
        byte[] idat = deflate(raw, 9);
        byte[] c1 = chunk("IHDR", ihdr);
        byte[] c2 = chunk("IDAT", idat);
        byte[] c3 = chunk("IEND", new byte[0]);
        out.write(c1, 0, c1.length);
        out.write(c2, 0, c2.length);
        out.write(c3, 0, c3.length);
        return out.toByteArray();
    }

    private static byte[] chunk(String tag, byte[] data) {
        byte[] tagBytes = tag.getBytes();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] len = new byte[4];
        putIntBE(len, 0, data.length);
        out.write(len, 0, 4);
        out.write(tagBytes, 0, tagBytes.length);
        out.write(data, 0, data.length);
        CRC32 crc = new CRC32();
        crc.update(tagBytes);
        crc.update(data);
        byte[] c = new byte[4];
        putIntBE(c, 0, (int) crc.getValue());
        out.write(c, 0, 4);
        return out.toByteArray();
    }

    private static byte[] deflate(byte[] data, int level) {
        Deflater d = new Deflater(level);
        try {
            d.setInput(data);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2 + 64);
            byte[] buf = new byte[8192];
            while (!d.finished()) {
                int n = d.deflate(buf);
                if (n > 0) out.write(buf, 0, n);
                else if (d.needsInput()) break;
            }
            return out.toByteArray();
        } finally {
            d.end();
        }
    }

    private static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    /**
     * UUID v5（SHA-1 命名空间），和 Python uuid.uuid5 完全一致。
     * 单独暴露出来是为了能自测（用 DNS 命名空间的已知样例）。
     */
    public static String uuid5(String namespaceUuid, String name) {
        try {
            byte[] ns = hexBytes(namespaceUuid.replace("-", ""));
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(ns);
            md.update(name.getBytes("UTF-8"));
            byte[] h = md.digest();
            h[6] = (byte) ((h[6] & 0x0f) | 0x50);
            h[8] = (byte) ((h[8] & 0x3f) | 0x80);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-');
                sb.append(HEX[(h[i] >> 4) & 0x0f]).append(HEX[h[i] & 0x0f]);
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("生成 uuid 失败：" + e.getMessage());
        }
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static byte[] hexBytes(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) ((Character.digit(s.charAt(i * 2), 16) << 4)
                    | Character.digit(s.charAt(i * 2 + 1), 16));
        }
        return out;
    }

    /** 固定命名空间 + 有序参数 → 同一个模组每次转换 uuid 相同。 */
    private static String detUuid(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('|');
            sb.append(parts[i]);
        }
        return uuid5(NS_UUID, sb.toString());
    }

    // =========================================================
    //  小工具
    // =========================================================

    private static JSONObject baseReport(String direction, String filename) {
        JSONObject r = new JSONObject();
        try {
            r.put("direction", direction);
            r.put("source", filename);
            r.put("mod", new JSONObject());
            r.put("converted", new JSONArray());
            r.put("manual", new JSONArray());
            r.put("stats", new JSONObject());
        } catch (Exception ignored) { }
        return r;
    }

    private static void converted(JSONObject report, String msg) {
        try {
            report.getJSONArray("converted").put(msg);
        } catch (Exception ignored) { }
    }

    private static void manual(JSONObject report, String item, String why, String how) {
        try {
            JSONObject m = new JSONObject();
            m.put("item", item);
            m.put("why", why);
            m.put("how", how);
            report.getJSONArray("manual").put(m);
        } catch (Exception ignored) { }
    }

    private static void addJavaManual(JSONObject report, List<String> classes, List<String> mixins,
                                      List<String> models, List<String> blockstates,
                                      List<String> recipes) {
        if (!classes.isEmpty()) {
            manual(report, "Java 逻辑代码 " + classes.size() + " 个 .class",
                    "字节码无法翻译为基岩版脚本，基岩版使用 JavaScript(Script API) 且有完全不同的 API。",
                    "在 BP/scripts/ 下重写：方块/物品交互用 @minecraft/server 的 world.beforeEvents，"
                            + "GUI 用 @minecraft/server-ui 重做。");
        }
        if (!mixins.isEmpty()) {
            manual(report, "Mixin 注入 " + mixins.size() + " 处",
                    "Mixin 修改的是 JVM 字节码，基岩版无对应机制。",
                    "改用事件监听 / 组件覆写（item/block components）实现同等效果。");
        }
        if (!models.isEmpty()) {
            manual(report, "物品/方块模型 " + models.size() + " 个",
                    "Java 的 JSON 模型格式（elements/faces）与基岩版 geometry 格式不兼容。",
                    "用 Blockbench 打开 Java 模型，导出为基岩版 geometry；或改用扁平 2D 贴图（textures/items）。");
        }
        if (!blockstates.isEmpty()) {
            manual(report, "blockstates " + blockstates.size() + " 个",
                    "基岩版方块状态通过 blocks/*.json 的 components 与 permutations 定义。",
                    "按 blocks/<id>.json 重写 states 与 permutations。");
        }
        if (!recipes.isEmpty()) {
            manual(report, "合成配方 " + recipes.size() + " 条",
                    "Java 配方 JSON 与基岩版 recipe 格式字段不同。",
                    "转为 BP/recipes/*.json，pattern/keys 结构改为基岩版格式。");
        }
    }

    private static LinkedHashMap<String, String> itemSlot(
            LinkedHashMap<String, LinkedHashMap<String, String>> map, String slot) {
        LinkedHashMap<String, String> m = map.get(slot);
        if (m == null) {
            m = new LinkedHashMap<String, String>();
            map.put(slot, m);
        }
        return m;
    }

    private static String versionText(JSONObject header) {
        JSONArray a = header.optJSONArray("version");
        if (a != null) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                if (i > 0) sb.append('.');
                sb.append(String.valueOf(a.opt(i)));
            }
            return sb.toString();
        }
        String s = jsonStr(header, "version");
        return s.isEmpty() ? "1.0.0" : s;
    }

    private static int[] parseVersion(String v) {
        List<Integer> nums = new ArrayList<Integer>();
        Matcher m = Pattern.compile("\\d+").matcher(v == null ? "" : v);
        while (m.find() && nums.size() < 3) nums.add(Integer.valueOf(Integer.parseInt(m.group())));
        if (nums.isEmpty()) return new int[]{1, 0, 0};
        while (nums.size() < 3) nums.add(Integer.valueOf(0));
        return new int[]{nums.get(0).intValue(), nums.get(1).intValue(), nums.get(2).intValue()};
    }

    private static JSONArray intArray(int[] v) {
        JSONArray a = new JSONArray();
        for (int x : v) a.put(x);
        return a;
    }

    private static String jsonStr(JSONObject o, String key) {
        if (o == null) return "";
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        return v instanceof String ? (String) v : String.valueOf(v);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 同 Python 的 re.sub(r"[^a-zA-Z0-9_.-]", "_", name)。 */
    private static String safe(String name) {
        return (name == null ? "" : name).replaceAll("[^a-zA-Z0-9_.-]", "_");
    }

    private static String basename(String path) {
        if (path == null) return "";
        int a = path.lastIndexOf('/');
        int b = path.lastIndexOf('\\');
        return path.substring(Math.max(a, b) + 1);
    }

    private static String stem(String path) {
        String b = basename(path);
        int dot = b.lastIndexOf('.');
        return dot > 0 ? b.substring(0, dot) : b;
    }

    /** 只替换第一处（Python 的 str.replace(..., 1)）。 */
    private static String replaceFirst(String s, String find, String rep) {
        if (find.isEmpty()) return s;
        int i = s.indexOf(find);
        if (i < 0) return s;
        return s.substring(0, i) + rep + s.substring(i + find.length());
    }

    /** 替换所有（Python 的 str.replace，无 count 参数时）。 */
    private static String replaceAll(String s, String find, String rep) {
        if (find.isEmpty()) return s;
        return s.replace(find, rep);
    }

    private static String camelClass(String raw) {
        StringBuilder sb = new StringBuilder();
        for (String p : raw.split("[_\\-\\s]+")) {
            if (p.isEmpty()) continue;
            sb.append(Character.toUpperCase(p.charAt(0)));
            if (p.length() > 1) sb.append(p.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.length() == 0 ? "Addon" : sb.toString();
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static String text(byte[] b) {
        if (b == null) return "";
        try {
            return new String(b, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static JSONObject jsonObj(byte[] b) throws Exception {
        return new JSONObject(text(b));
    }

    private static void putJson(ZipOutputStream zos, String name, JSONObject o) throws Exception {
        putBytes(zos, name, o.toString(2).getBytes("UTF-8"));
    }

    private static void putJsonArray(ZipOutputStream zos, String name, JSONArray a) throws Exception {
        putBytes(zos, name, a.toString(2).getBytes("UTF-8"));
    }

    private static void putText(ZipOutputStream zos, String name, String s) throws Exception {
        putBytes(zos, name, s.getBytes("UTF-8"));
    }

    private static void putBytes(ZipOutputStream zos, String name, byte[] data) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static void close(ZipOutputStream zos) {
        try {
            zos.close();
        } catch (Exception ignored) { }
    }

    /** 把一个内存 zip 的内容整体挪到另一个 zip 的指定前缀下（合成 mcaddon 用）。 */
    private static void copyZip(byte[] src, ZipOutputStream dst, String prefix) throws Exception {
        ZipIn in = new ZipIn(src);
        for (String n : in.names()) {
            if (n.endsWith("/")) continue;
            byte[] b = in.read(n);
            if (b == null) continue;
            putBytes(dst, prefix + n, b);
        }
    }

    /**
     * 扫描结果里的一张图。
     * Java→基岩：slot 是目标图集（items/blocks/entity/gui），rel 是去掉 .png 的原相对路径；
     * 基岩→Java：rel 是包内完整相对路径（含 textures/…png），slot 不用。
     */
    private static final class TexEntry {
        final String slot;
        final String rel;
        final byte[] png;

        TexEntry(String slot, String rel, byte[] png) {
            this.slot = slot;
            this.rel = rel;
            this.png = png;
        }
    }

    private static final class Pack {
        final String base;
        final JSONObject manifest;

        Pack(String base, JSONObject manifest) {
            this.base = base;
            this.manifest = manifest;
        }
    }

    // =========================================================
    //  内存 zip 读取：中央目录 + 随机访问
    // =========================================================

    /**
     * 为什么不直接用 ZipInputStream：转换要先列全量文件、再按名字回读，
     * 流式解压做不到随机访问；也不想像 PC 版那样把整个 zip 全解到内存
     * （安卓上 200MB 的包很容易 OOM）。所以只解析中央目录，读哪个解哪个。
     */
    static final class ZipIn {

        private static final class Ent {
            String name;
            int method;
            long csize;
            long usize;
            long offset;
            boolean dir;
        }

        private final byte[] data;
        private final LinkedHashMap<String, Ent> entries = new LinkedHashMap<String, Ent>();

        ZipIn(byte[] data) throws ApiException {
            this.data = data == null ? new byte[0] : data;
            parse();
        }

        private void parse() throws ApiException {
            int eocd = -1;
            int min = Math.max(0, data.length - 65557);
            for (int i = data.length - 22; i >= min; i--) {
                if (u32(i) == 0x06054b50L) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) throw new ApiException("不是有效的压缩包（jar / zip / mcaddon）");

            long total = u16(eocd + 10);
            long cdOff = u32(eocd + 16);
            if (total == 0xFFFFL || cdOff == 0xFFFFFFFFL) {
                // zip64：EOCD 前面有一个定位器，指向 zip64 EOCD
                int loc = eocd - 20;
                if (loc >= 0 && u32(loc) == 0x07064b50L) {
                    long z64 = u64(loc + 8);
                    if (z64 >= 0 && z64 + 56 <= data.length && u32((int) z64) == 0x06064b50L) {
                        total = u64((int) z64 + 32);
                        cdOff = u64((int) z64 + 48);
                    }
                }
            }
            if (cdOff < 0 || cdOff >= data.length) {
                throw new ApiException("压缩包目录损坏，无法读取");
            }

            int p = (int) cdOff;
            for (long k = 0; k < total; k++) {
                if (p + 46 > data.length || u32(p) != 0x02014b50L) break;
                int method = u16(p + 10);
                long csize = u32(p + 20);
                long usize = u32(p + 24);
                int nameLen = u16(p + 28);
                int extraLen = u16(p + 30);
                int commentLen = u16(p + 32);
                long lho = u32(p + 42);
                if (p + 46 + nameLen > data.length) break;
                String name = new String(data, p + 46, nameLen, utf8());

                int extra = p + 46 + nameLen;
                if (csize == 0xFFFFFFFFL || usize == 0xFFFFFFFFL || lho == 0xFFFFFFFFL) {
                    // zip64 扩展字段 0x0001：只记录被标成 0xFFFFFFFF 的那几个，顺序 usize/csize/offset
                    int q = extra;
                    while (q + 4 <= extra + extraLen) {
                        int id = u16(q);
                        int len = u16(q + 2);
                        int d = q + 4;
                        if (id == 0x0001) {
                            int o = d;
                            if (usize == 0xFFFFFFFFL && o + 8 <= d + len) {
                                usize = u64(o);
                                o += 8;
                            }
                            if (csize == 0xFFFFFFFFL && o + 8 <= d + len) {
                                csize = u64(o);
                                o += 8;
                            }
                            if (lho == 0xFFFFFFFFL && o + 8 <= d + len) {
                                lho = u64(o);
                                o += 8;
                            }
                            break;
                        }
                        q = d + len;
                    }
                }

                Ent e = new Ent();
                e.name = name;
                e.method = method;
                e.csize = csize;
                e.usize = usize;
                e.offset = lho;
                e.dir = name.endsWith("/");
                entries.put(name, e);
                p = extra + extraLen + commentLen;
            }
            // 空 zip 是合法的（PC 版 zipfile 也接受），交给上层判断「找不到 manifest」
        }

        List<String> names() {
            return new ArrayList<String>(entries.keySet());
        }

        byte[] read(String name) throws IOException {
            Ent e = entries.get(name);
            if (e == null) return null;
            if (e.dir) return new byte[0];
            if (e.offset < 0 || e.offset + 30 > data.length) {
                throw new IOException("压缩包条目损坏：" + name);
            }
            int p = (int) e.offset;
            if (u32(p) != 0x04034b50L) throw new IOException("压缩包条目损坏：" + name);
            int nameLen = u16(p + 26);
            int extraLen = u16(p + 28);
            long startL = (long) p + 30 + nameLen + extraLen;
            if (startL < 0 || startL + e.csize > data.length) {
                throw new IOException("压缩包条目越界：" + name);
            }
            int start = (int) startL;
            int len = (int) e.csize;

            if (e.method == 0) {
                byte[] out = new byte[len];
                System.arraycopy(data, start, out, 0, len);
                return out;
            }
            if (e.method != 8) throw new IOException("不支持的压缩方式 " + e.method + "：" + name);

            int size = (int) Math.max(0L, Math.min(e.usize, Integer.MAX_VALUE - 8L));
            if (size == 0) size = Math.max(len * 4, 256);
            byte[] out = new byte[size];
            Inflater inf = new Inflater(true);
            try {
                inf.setInput(data, start, len);
                int off = 0;
                while (!inf.finished()) {
                    if (off == out.length) {
                        int grow = Math.max(out.length / 2, 1024);
                        byte[] bigger = new byte[out.length + grow];
                        System.arraycopy(out, 0, bigger, 0, out.length);
                        out = bigger;
                    }
                    int n = inf.inflate(out, off, out.length - off);
                    if (n == 0) {
                        if (inf.needsInput() || inf.needsDictionary()) break;
                    }
                    off += n;
                }
                if (off == out.length) return out;
                byte[] exact = new byte[off];
                System.arraycopy(out, 0, exact, 0, off);
                return exact;
            } catch (java.util.zip.DataFormatException dfe) {
                throw new IOException("压缩包条目解压失败：" + name + "（" + dfe.getMessage() + "）");
            } finally {
                inf.end();
            }
        }

        private java.nio.charset.Charset utf8() {
            return java.nio.charset.Charset.forName("UTF-8");
        }

        private int u16(int off) {
            if (off < 0 || off + 2 > data.length) return 0;
            return (data[off] & 0xff) | ((data[off + 1] & 0xff) << 8);
        }

        private long u32(int off) {
            if (off < 0 || off + 4 > data.length) return -1L;
            return ((long) (data[off] & 0xff))
                    | ((long) (data[off + 1] & 0xff) << 8)
                    | ((long) (data[off + 2] & 0xff) << 16)
                    | ((long) (data[off + 3] & 0xff) << 24);
        }

        private long u64(int off) {
            long v = u32(off);
            if (v < 0) return -1L;
            long hi = u32(off + 4);
            if (hi < 0) return -1L;
            return (hi << 32) | v;
        }
    }
}
