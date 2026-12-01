# -*- coding: utf-8 -*-
"""把 Pojav 默认按键改成 MCLite 的 FCL 风格布局。"""
import json
from pathlib import Path

p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
data = json.loads(p.read_text(encoding="utf-8"))
rename = {
    "PRI": "攻击", "SEC": "使用",
    "Chat": "聊天", "Inv": "背包",
    "▲": "W", "◀": "A", "▼": "S", "▶": "D",
    "◇": "潜行", "⬛": "跳跃",
    "Keyboard": "键盘", "GUI": "菜单", "Mouse": "鼠标",
}
for c in data.get("mControlDataList", []):
    name = c.get("name")
    if name in rename:
        c["name"] = rename[name]

# 追加 FCL 风格常用键
def add(name, key, x, y, w=50, h=50, toggle=False):
    data["mControlDataList"].append({
        "bgColor": 1291845632,
        "cornerRadius": 0,
        "dynamicX": x,
        "dynamicY": y,
        "height": h,
        "isDynamicBtn": False,
        "isHideable": True,
        "isSwipeable": False,
        "isToggle": toggle,
        "keycodes": [key, 0, 0, 0],
        "name": name,
        "opacity": 1,
        "passThruEnabled": False,
        "strokeColor": -1,
        "strokeWidth": 0,
        "width": w,
    })

names = {c["name"] for c in data["mControlDataList"]}
if "疾跑" not in names:
    add("疾跑", 341,
        "${right} - ${margin} * 4 - ${width} * 2",
        "${bottom} - ${margin} * 3 - ${height} * 2")
if "丢弃" not in names:
    add("丢弃", 81,
        "${margin}",
        "${bottom} - ${margin} * 3 - ${height} * 3")
if "ESC" not in names:
    add("ESC", 256,
        "${right} - ${margin} * 2 - ${width}",
        "${margin}")
if "F5" not in names:
    add("F5", 294,
        "${right} - ${margin} * 3 - ${width} * 2",
        "${margin}")

p.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")),
             encoding="utf-8", newline="\n")
print("controls", len(data["mControlDataList"]), "names", [c["name"] for c in data["mControlDataList"]])
