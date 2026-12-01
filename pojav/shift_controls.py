# -*- coding: utf-8 -*-
"""把控制布局整体上移，避开手势导航条。"""
import json
from pathlib import Path

p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
data = json.loads(p.read_text(encoding="utf-8"))
for c in data.get("mControlDataList", []):
    y = c.get("dynamicY", "")
    if "${bottom}" not in y:
        continue
    y = y.replace("${bottom}", "${screen_height}")
    # 每个 ${margin} 行整体再上移 2 个 margin
    if y == "${screen_height} - ${margin} - ${height}":
        y = "${screen_height} - ${margin} * 3 - ${height}"
    elif y == "${screen_height} - ${margin} * 2 - ${height}":
        y = "${screen_height} - ${margin} * 4 - ${height}"
    elif y == "${screen_height} - ${margin} * 3 - ${height} * 2":
        y = "${screen_height} - ${margin} * 5 - ${height} * 2"
    elif y == "${screen_height} - ${margin} * 3 - ${height} * 3":
        y = "${screen_height} - ${margin} * 6 - ${height} * 3"
    c["dynamicY"] = y

p.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")),
             encoding="utf-8", newline="\n")
for c in data["mControlDataList"]:
    if c["name"] in ("S", "A", "D", "W", "跳跃", "潜行", "菜单", "背包", "攻击", "使用", "疾跑", "丢弃"):
        print(c["name"], c["dynamicX"], c["dynamicY"])
