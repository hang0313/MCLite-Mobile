# -*- coding: utf-8 -*-
import json
from pathlib import Path

p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
d = json.loads(p.read_text(encoding="utf-8"))
ypos = {
    "菜单": "${screen_height} - ${margin} * 4 - ${height}",
    "攻击": "${screen_height} - ${margin} * 5 - ${height} * 3",
    "使用": "${screen_height} - ${margin} * 5 - ${height} * 3",
    "W": "${screen_height} - ${margin} * 5 - ${height} * 3",
    "A": "${screen_height} - ${margin} * 5 - ${height} * 2",
    "S": "${screen_height} - ${margin} * 4 - ${height}",
    "D": "${screen_height} - ${margin} * 5 - ${height} * 2",
    "背包": "${screen_height} - ${margin} * 4 - ${height}",
    "潜行": "${screen_height} - ${margin} * 5 - ${height} * 2",
    "跳跃": "${screen_height} - ${margin} * 4 - ${height}",
    "疾跑": "${screen_height} - ${margin} * 5 - ${height} * 2",
    "丢弃": "${screen_height} - ${margin} * 6 - ${height} * 4",
}
for c in d["mControlDataList"]:
    if c["name"] in ypos:
        c["dynamicY"] = ypos[c["name"]]
p.write_text(json.dumps(d, ensure_ascii=False, separators=(",", ":")),
             encoding="utf-8", newline="\n")
for c in d["mControlDataList"]:
    print(c["name"].encode("unicode_escape").decode(), "|", c["dynamicY"])
