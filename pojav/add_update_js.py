from pathlib import Path

block = r'''
  // ---------- 自动更新检查 ----------
  (function checkUpdate() {
    const modal = $("#updateModal");
    if (!modal) return;
    const close = () => { modal.hidden = true; };
    $("#updateClose").addEventListener("click", close);
    $("#updateLater").addEventListener("click", close);
    modal.addEventListener("click", (e) => { if (e.target === modal) close(); });

    setTimeout(async () => {
      try {
        const d = await api("/api/update");
        if (!d || !d.ok || !d.has_update) return;
        $("#updateLatest").textContent = "v" + d.latest;
        $("#updateCurrent").textContent = d.current || "?";
        $("#updateNotes").textContent = d.notes || "有新版本可用，建议更新到最新版。";
        $("#updateGo").onclick = () => {
          const url = d.url || d.page;
          if (!url) return;
          try {
            if (typeof Android !== "undefined" && Android.openUrl) Android.openUrl(url);
            else window.open(url, "_blank");
          } catch (e) { window.open(url, "_blank"); }
        };
        modal.hidden = false;
      } catch (e) { /* 离线或 GitHub 限流时静默 */ }
    }, 1800);
  })();

'''

anchor = "  // ---------- 初始化 ----------"
for p in [
    Path(r"D:\启动器\web\app.js"),
    Path(r"D:\启动器手机版\android\assets\web\app.js"),
    Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\web\app.js"),
]:
    t = p.read_text(encoding="utf-8")
    if "自动更新检查" not in t:
        if anchor not in t:
            raise SystemExit(f"anchor missing {p}")
        t = t.replace(anchor, block + anchor, 1)
        p.write_text(t, encoding="utf-8", newline="\n")
    print("ok", p)
