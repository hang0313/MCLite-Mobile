# -*- coding: utf-8 -*-
import json
from pathlib import Path
p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
d = json.loads(p.read_text(encoding="utf-8"))
for c in d["mControlDataList"]:
    y = c.get("dynamicY", "")
    y = y.replace("${screen_height} - ${margin} * 3 - ${height}",
                  "${screen_height} - ${margin} * 7 - ${height}")
    y = y.replace("${screen_height} - ${margin} * 4 - ${height} * 2",
                  "${screen_height} - ${margin} * 8 - ${height} * 2")
    y = y.replace("${screen_height} - ${margin} * 5 - ${height} * 3",
                  "${screen_height} - ${margin} * 9 - ${height} * 3")
    c["dynamicY"] = y
p.write_text(json.dumps(d, ensure_ascii=False, separators=(",", ":")),
             encoding="utf-8", newline="\n")
for c in d["mControlDataList"][:5]:
    print(c["name"].encode("unicode_escape").decode(), c["dynamicY"])
