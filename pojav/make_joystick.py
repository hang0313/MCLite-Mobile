# -*- coding: utf-8 -*-
"""把 W/A/S/D 四个方向键替换成一个 170px 虚拟摇杆。"""
import json
from pathlib import Path

p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
d = json.loads(p.read_text(encoding="utf-8"))
d["mControlDataList"] = [
    c for c in d.get("mControlDataList", [])
    if c.get("name") not in ("W", "A", "S", "D")
]
joystick = {
    "bgColor": 1291845632,
    "cornerRadius": 100,
    "dynamicX": "${margin} * 2",
    "dynamicY": "${screen_height} - ${margin} * 7 - ${height}",
    "height": 170,
    "isDynamicBtn": False,
    "isHideable": True,
    "isSwipeable": False,
    "isToggle": False,
    "keycodes": [0, 0, 0, 0],
    "name": "移动",
    "opacity": 0.85,
    "passThruEnabled": False,
    "strokeColor": -1,
    "strokeWidth": 1,
    "width": 170,
    "forwardLock": False,
    "absolute": False,
}
d["mJoystickDataList"] = [joystick]
d.setdefault("mDrawerDataList", [])
p.write_text(json.dumps(d, ensure_ascii=False, separators=(",", ":")),
             encoding="utf-8", newline="\n")
print("buttons", [c["name"] for c in d["mControlDataList"]])
print("joysticks", len(d["mJoystickDataList"]))
