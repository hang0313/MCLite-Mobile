# -*- coding: utf-8 -*-
import json
from pathlib import Path

p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
d = json.loads(p.read_text(encoding="utf-8"))
xpos = {
    "跳跃": "${screen_width} - ${margin} * 2 - ${width}",
    "疾跑": "${screen_width} - ${margin} * 3 - ${width} * 2",
    "ESC": "${screen_width} - ${margin} * 2 - ${width}",
    "F5": "${screen_width} - ${margin} * 3 - ${width} * 2",
    "鼠标": "${screen_width} - ${margin} * 2 - ${width}",
}
for c in d["mControlDataList"]:
    if c["name"] in xpos:
        c["dynamicX"] = xpos[c["name"]]
p.write_text(json.dumps(d, ensure_ascii=False, separators=(",", ":")),
             encoding="utf-8", newline="\n")
print("done")
