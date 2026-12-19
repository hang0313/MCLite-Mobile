package com.mclite.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 手机版开发工作台：工程创建、文件编辑、打包、安装。Fabric 构建需要电脑 Gradle。 */
public final class DevApi implements Api.Module {

    public Object get(String path, Map<String, String> q) throws Exception {
        if ("/api/dev/projects".equals(path)) return projects();
        if ("/api/dev/files".equals(path)) return files(q);
        if ("/api/dev/file".equals(path)) return file(q);
        if ("/api/dev/open".equals(path)) return open(q);
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if ("/api/dev/create".equals(path)) return create(body);
        if ("/api/dev/save".equals(path)) return save(body);
        if ("/api/dev/delete".equals(path)) return delete(body);
        if ("/api/dev/build".equals(path)) return build(body);
        if ("/api/dev/install".equals(path)) return install(body);
        return null;
    }

    private static File root() {
        return new File(Launcher.get().gameDir(), "dev");
    }

    private static String cleanId(String s) {
        if (s == null) s = "";
        s = s.replaceAll("[^0-9A-Za-z_.-]+", "_");
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    private static File projectDir(String id) throws Exception {
        String s = cleanId(id);
        if (s.isEmpty() || ".".equals(s) || "..".equals(s) || s.startsWith(".")) {
            throw new ApiException("非法的项目 ID");
        }
        File d = new File(root(), s);
        String base = root().getCanonicalPath() + File.separator;
        if (!d.getCanonicalPath().startsWith(base)) throw new ApiException("路径越界");
        return d;
    }

    private static JSONObject meta(File d) throws Exception {
        File f = new File(d, "project.json");
        if (!f.isFile()) return null;
        return new JSONObject(Util.readText(f));
    }

    private static void write(File f, String text) throws Exception {
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        FileOutputStream fo = new FileOutputStream(f);
        fo.write(text.getBytes(StandardCharsets.UTF_8));
        fo.close();
    }

    private Object projects() throws Exception {
        JSONArray arr = new JSONArray();
        File[] ds = root().listFiles();
        if (ds != null) {
            List<File> list = new ArrayList<File>();
            for (File d : ds) if (d.isDirectory()) list.add(d);
            Collections.sort(list, new Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareTo(b.getName()); }
            });
            for (File d : list) {
                try {
                    JSONObject m = meta(d);
                    if (m == null) continue;
                    m.put("dir", d.getAbsolutePath());
                    arr.put(m);
                } catch (Exception ignored) { }
            }
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("projects", arr);
        return o;
    }

    private Object create(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少参数");
        String kind = body.optString("kind", "");
        String name = body.optString("name", "未命名项目").trim();
        String pid = cleanId(body.optString("id", name));
        if (pid.isEmpty()) pid = "project";
        File d = projectDir(pid);
        if (d.exists()) throw new ApiException("项目已存在，换个短名");
        d.mkdirs();
        String mc = body.optString("mc", "1.21.4");
        String version = body.optString("version", "1.0.0");
        String author = body.optString("author", "MCLite");
        JSONObject m = new JSONObject();
        m.put("id", pid);
        m.put("name", name);
        m.put("kind", kind);
        m.put("mc", mc);
        m.put("author", author);
        m.put("version", version);

        String cls = "MyMod";
        String pkg = "com.example." + pid.toLowerCase().replaceAll("[^a-z0-9]", "");
        if (pkg.endsWith(".")) pkg += "mod";
        if ("fabric".equals(kind)) {
            write(new File(d, "settings.gradle"), "pluginManagement { repositories { maven { url 'https://maven.fabricmc.net/' }; gradlePluginPortal() } }\nrootProject.name = '" + pid + "'\n");
            write(new File(d, "gradle.properties"), "minecraft_version=" + mc + "\nyarn_mappings=1.21.4+build.8\nloader_version=0.17.3\nfabric_version=0.119.4+1.21.4\nmod_version=" + version + "\nmaven_group=com.example\narchives_base_name=" + pid + "\n");
            write(new File(d, "build.gradle"), "plugins { id 'fabric-loom' version '1.9-SNAPSHOT' }\nversion = project.mod_version\ngroup = project.maven_group\nbase { archivesName = project.archives_base_name }\ndependencies {\n    minecraft \"com.mojang:minecraft:${project.minecraft_version}\"\n    mappings \"net.fabricmc:yarn:${project.yarn_mappings}:v2\"\n    modImplementation \"net.fabricmc:fabric-loader:${project.loader_version}\"\n    modImplementation \"net.fabricmc.fabric-api:fabric-api:${project.fabric_version}\"\n}\njava { withSourcesJar() }\n");
            write(new File(d, "src/main/resources/fabric.mod.json"), "{\n  \"schemaVersion\": 1,\n  \"id\": \"" + pid + "\",\n  \"version\": \"${version}\",\n  \"name\": \"" + name.replace("\"", "'") + "\",\n  \"environment\": \"*\",\n  \"entrypoints\": { \"main\": [\"" + pkg + "." + cls + "\"] },\n  \"depends\": { \"fabricloader\": \">=0.15.0\", \"minecraft\": \"~" + mc + "\", \"java\": \">=21\" }\n}\n");
            write(new File(d, "src/main/java/" + pkg.replace('.', '/') + "/" + cls + ".java"),
                    "package " + pkg + ";\n\nimport net.fabricmc.api.ModInitializer;\nimport org.slf4j.Logger;\nimport org.slf4j.LoggerFactory;\n\npublic class " + cls + " implements ModInitializer {\n    public static final String MOD_ID = \"" + pid + "\";\n    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);\n\n    @Override\n    public void onInitialize() {\n        LOGGER.info(\"{} loaded\");\n    }\n}\n");
            write(new File(d, "README.txt"), "Fabric 模组工程\n手机上可以编辑文件；构建需要在电脑上用 Gradle 生成 jar。\n");
        } else if ("resourcepack".equals(kind)) {
            write(new File(d, "pack.mcmeta"), "{\n  \"pack\": { \"pack_format\": 46, \"description\": \"" + name.replace("\"", "'") + " - " + version + "\" }\n}\n");
            write(new File(d, "assets/" + pid + "/lang/en_us.json"), "{\n  \"pack.name\": \"" + name.replace("\"", "'") + "\"\n}\n");
            write(new File(d, "README.txt"), name + "\n作者：" + author + "\n版本：" + version + "\nMC " + mc + "\n");
        } else if ("shaderpack".equals(kind)) {
            write(new File(d, "shaders/shaders.properties"), "# Iris / OptiFine shader pack\n");
            write(new File(d, "shaders/final.fsh"), "#version 120\nuniform sampler2D colortex0;\nvoid main() {\n    vec3 c = texture2D(colortex0, gl_TexCoord[0].st).rgb;\n    float g = dot(c, vec3(0.299, 0.587, 0.114));\n    gl_FragColor = vec4(mix(c, vec3(g), 0.15), 1.0);\n}\n");
            write(new File(d, "README.txt"), name + "\n光影包模板\n作者：" + author + "\n版本：" + version + "\n");
        } else if ("modpack".equals(kind)) {
            write(new File(d, ".minecraft/mods/README.txt"), "把要带上的模组放进这个目录\n");
            write(new File(d, ".minecraft/config/README.txt"), "把 config 配置放进这个目录\n");
            write(new File(d, "MCLite/pack.json"), "{\n  \"format\": \"mclite-pack/1\",\n  \"name\": \"" + name.replace("\"", "'") + "\",\n  \"version\": \"" + version + "\",\n  \"author\": \"" + author.replace("\"", "'") + "\",\n  \"mc\": \"" + mc + "\"\n}\n");
            write(new File(d, "README.txt"), name + "\n作者：" + author + "\n版本：" + version + "\nMC " + mc + "\n");
        } else {
            throw new ApiException("不支持的项目类型");
        }
        write(new File(d, "project.json"), m.toString(2));
        m.put("dir", d.getAbsolutePath());
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("project", m);
        return o;
    }

    private static boolean text(String n) {
        String s = n.toLowerCase();
        for (String e : new String[]{".java", ".kt", ".gradle", ".properties", ".json", ".mcmeta", ".fsh", ".vsh", ".glsl", ".txt", ".md", ".yml", ".yaml", ".xml", ".toml", ".cfg", ".ini"}) {
            if (s.endsWith(e)) return true;
        }
        return false;
    }

    private Object files(Map<String, String> q) throws Exception {
        File d = projectDir(Api.q(q, "project", ""));
        if (!d.isDirectory()) throw new ApiException("项目不存在");
        List<File> all = new ArrayList<File>();
        walk(d, all);
        JSONArray arr = new JSONArray();
        for (File f : all) {
            String rel = d.toURI().relativize(f.toURI()).getPath();
            JSONObject o = new JSONObject();
            o.put("path", rel);
            o.put("size", f.length());
            o.put("text", text(f.getName()));
            arr.put(o);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("files", arr);
        o.put("meta", meta(d));
        o.put("root", d.getAbsolutePath());
        return o;
    }

    private static void walk(File d, List<File> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) walk(f, out);
            else {
                String p = f.getPath().replace('\\', '/');
                if (p.endsWith("/project.json") || p.contains("/build/")) continue;
                out.add(f);
            }
        }
    }

    private static File safeFile(File d, String rel) throws Exception {
        if (rel == null || rel.isEmpty()) throw new ApiException("路径为空");
        File f = new File(d, rel);
        String base = d.getCanonicalPath() + File.separator;
        if (!f.getCanonicalPath().startsWith(base)) throw new ApiException("路径越界");
        return f;
    }

    private Object file(Map<String, String> q) throws Exception {
        File d = projectDir(Api.q(q, "project", ""));
        File f = safeFile(d, Api.q(q, "path", ""));
        if (!f.isFile()) throw new ApiException("文件不存在");
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("text", Util.readText(f));
        return o;
    }

    private Object save(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少参数");
        File d = projectDir(body.optString("project", ""));
        File f = safeFile(d, body.optString("path", ""));
        write(f, body.optString("text", ""));
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private Object delete(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少参数");
        File d = projectDir(body.optString("project", ""));
        File f = safeFile(d, body.optString("path", ""));
        if (f.isFile()) f.delete();
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private Object open(Map<String, String> q) throws Exception {
        File d = projectDir(Api.q(q, "project", ""));
        if (!d.isDirectory()) throw new ApiException("项目不存在");
        try { Launcher.get().platform.openFolder(d); } catch (Exception ignored) { }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("dir", d.getAbsolutePath());
        return o;
    }

    private Object build(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少参数");
        File d = projectDir(body.optString("project", ""));
        JSONObject m = meta(d);
        if (m == null) throw new ApiException("项目不存在");
        String kind = m.optString("kind", "");
        if ("fabric".equals(kind)) {
            throw new ApiException("手机版可以编辑 Fabric 工程文件；生成 jar 请在电脑上用 Gradle 构建。");
        }
        File out = new File(d, "build/" + d.getName() + ".zip");
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        zipDir(d, out);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("output", "");
        o.put("message", "已打包：" + out.getName());
        JSONArray arts = new JSONArray();
        arts.put(out.getAbsolutePath());
        o.put("artifacts", arts);
        o.put("kind", kind);
        return o;
    }

    private static void zipDir(File d, File out) throws Exception {
        ZipOutputStream z = new ZipOutputStream(new FileOutputStream(out));
        try {
            doZip(d, d, z);
        } finally {
            z.close();
        }
    }

    private static void doZip(File base, File d, ZipOutputStream z) throws Exception {
        File[] fs = d.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String rel = base.toURI().relativize(f.toURI()).getPath();
            if ("project.json".equals(rel) || rel.startsWith("build/")) continue;
            if (f.isDirectory()) {
                doZip(base, f, z);
                continue;
            }
            z.putNextEntry(new ZipEntry(rel));
            InputStream in = new FileInputStream(f);
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) z.write(b, 0, n);
            in.close();
            z.closeEntry();
        }
    }

    private Object install(JSONObject body) throws Exception {
        if (body == null) throw new ApiException("缺少参数");
        File d = projectDir(body.optString("project", ""));
        JSONObject m = meta(d);
        if (m == null) throw new ApiException("项目不存在");
        String kind = m.optString("kind", "");
        if ("fabric".equals(kind)) throw new ApiException("手机版不直接构建 Fabric 模组，请在电脑构建 jar。");
        build(body);
        File art = new File(d, "build/" + d.getName() + ".zip");
        File dest;
        if ("resourcepack".equals(kind)) dest = new File(Launcher.get().gameDir(), "resourcepacks/" + art.getName());
        else if ("shaderpack".equals(kind)) dest = new File(Launcher.get().gameDir(), "shaderpacks/" + art.getName());
        else dest = new File(Launcher.get().gameDir(), "custom-packs/" + art.getName());
        File parent = dest.getParentFile();
        if (parent != null) parent.mkdirs();
        copy(art, dest);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("installed", dest.getAbsolutePath());
        o.put("message", "已安装：" + dest.getName());
        return o;
    }

    private static void copy(File a, File b) throws Exception {
        InputStream in = new FileInputStream(a);
        FileOutputStream out = new FileOutputStream(b);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.close();
        in.close();
    }
}
