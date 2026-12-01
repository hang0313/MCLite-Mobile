from pathlib import Path
for p in [Path(r"D:\启动器\README.md"), Path(r"D:\启动器手机版\README.md")]:
    t = p.read_text(encoding="utf-8")
    t = t.replace("https://afdian.com/a/hang0313`r`n- 邮箱",
                  "https://afdian.com/a/hang0313\n- 邮箱")
    t = t.replace("https://afdian.com/a/hang0313`r`n邮箱",
                  "https://afdian.com/a/hang0313\n邮箱")
    p.write_text(t, encoding="utf-8", newline="\n")
    print(p)
