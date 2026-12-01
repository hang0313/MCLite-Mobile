# -*- coding: utf-8 -*-
import json
from pathlib import Path
p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
d = json.loads(p.read_text(encoding="utf-8"))
for c in d.get("mControlDataList", []):
    if c.get("name") == "聊天":
        c["dynamicX"] = "${screen_width} - ${margin} * 2 - ${width} * 2"
p.write_text(json.dumps(d, ensure_ascii=False, separators=(",", ":")),
             encoding="utf-8", newline="\n")
for c in d.get("mControlDataList", []):
    if c.get("name") == "聊天":
        print(repr(c["dynamicX"]))
