package com.mclite.launcher;

import android.net.Uri;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

/** 意见反馈：生成邮件草稿并交给系统邮件客户端。 */
public final class FeedbackApi implements Api.Module {

    public static final String EMAIL = "3102327602@qq.com";

    public Object get(String path, Map<String, String> q) throws Exception {
        return null;
    }

    public Object post(String path, Map<String, String> q, JSONObject body,
                       byte[] raw, Map<String, String> headers) throws Exception {
        if (!"/api/feedback".equals(path)) return null;
        if (body == null) throw new ApiException("缺少参数");
        String text = clean(body.optString("text", ""), 6000);
        if (text.isEmpty()) throw new ApiException("先写点反馈内容");
        String type = clean(body.optString("type", "其他"), 40);
        String contact = clean(body.optString("contact", ""), 120);
        boolean info = body.optBoolean("include_info", true);
        String version = clean(body.optString("version", ""), 40);
        String platform = clean(body.optString("platform", ""), 200);
        String subject = "[MCLite 反馈] " + type;
        StringBuilder mailBody = new StringBuilder(text);
        if (!contact.isEmpty()) mailBody.append("\n\n联系方式：").append(contact);
        if (info) {
            mailBody.append("\n版本：").append(version.isEmpty() ? "未知" : version);
            mailBody.append("\n环境：").append(platform.isEmpty() ? "未知" : platform);
        }
        String mailto = "mailto:" + EMAIL + "?subject=" + Uri.encode(subject)
                + "&body=" + Uri.encode(mailBody.toString());

        String saved = "";
        try {
            File dir = new File(Launcher.get().platform.dataDir(), "feedback");
            dir.mkdirs();
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File f = new File(dir, "feedback-" + stamp + ".txt");
            FileOutputStream fo = new FileOutputStream(f);
            fo.write(("收件人：" + EMAIL + "\n主题：" + subject + "\n\n" + mailBody + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            fo.close();
            saved = f.getAbsolutePath();
        } catch (Exception ignored) { }
        boolean opened = false;
        try {
            Launcher.get().platform.openUrl(mailto);
            opened = true;
        } catch (Exception ignored) { }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("opened", opened);
        o.put("email", EMAIL);
        o.put("mailto", mailto);
        o.put("saved", saved);
        o.put("message", opened ? "已生成邮件草稿" : "邮件客户端没有打开，已保存草稿");
        return o;
    }

    private static String clean(String s, int limit) {
        if (s == null) return "";
        s = s.replace("\r\n", "\n").replace("\r", "\n").trim();
        return s.length() > limit ? s.substring(0, limit) : s;
    }
}
