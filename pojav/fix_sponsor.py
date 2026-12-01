from pathlib import Path
for p in [
    Path(r"D:\启动器\web\app.js"),
    Path(r"D:\启动器手机版\android\assets\web\app.js"),
    Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\web\app.js"),
]:
    t = p.read_text(encoding="utf-8")
    t = t.replace("'  const sponsorCopy", "  const sponsorCopy")
    t = t.replace('$("#btnSaveGameDir").addEventListener("click", async () => {\'',
                  '$("#btnSaveGameDir").addEventListener("click", async () => {')
    p.write_text(t, encoding="utf-8", newline="\n")
    print("fixed", p)
