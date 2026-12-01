# -*- coding: utf-8 -*-
"""生成更易用的 MCLite FCL 风格默认按键：左手方向键，右手动作键，按钮加大。"""
import json
from pathlib import Path

BG = 1291845632  # 0x4D000000
W = 76
H = 76
UW = 66
UH = 44


def ctrl(name, key, x, y, w=W, h=H, toggle=False, hideable=True):
    return {
        "bgColor": BG,
        "cornerRadius": 8,
        "dynamicX": x,
        "dynamicY": y,
        "height": h,
        "isDynamicBtn": False,
        "isHideable": hideable,
        "isSwipeable": False,
        "isToggle": toggle,
        "keycodes": [key, 0, 0, 0],
        "name": name,
        "opacity": 1,
        "passThruEnabled": False,
        "strokeColor": -1,
        "strokeWidth": 0,
        "width": w,
    }


items = []
# 左手 D-pad，按钮 76
items.append(ctrl("W", 87, "${margin} * 2 + ${width}", "${screen_height} - ${margin} * 5 - ${height} * 3"))
items.append(ctrl("A", 65, "${margin}", "${screen_height} - ${margin} * 4 - ${height} * 2"))
items.append(ctrl("S", 83, "${margin} * 2 + ${width}", "${screen_height} - ${margin} * 3 - ${height}"))
items.append(ctrl("D", 68, "${margin} * 3 + ${width} * 2", "${screen_height} - ${margin} * 4 - ${height} * 2"))

# 右手动作区，按钮 76
items.append(ctrl("跳跃", 32, "${screen_width} - ${margin} * 2 - ${width}", "${screen_height} - ${margin} * 3 - ${height}"))
items.append(ctrl("使用", -4, "${screen_width} - ${margin} * 3 - ${width} * 2", "${screen_height} - ${margin} * 3 - ${height}"))
items.append(ctrl("攻击", -3, "${screen_width} - ${margin} * 2 - ${width}", "${screen_height} - ${margin} * 4 - ${height} * 2"))
items.append(ctrl("潜行", 340, "${screen_width} - ${margin} * 3 - ${width} * 2", "${screen_height} - ${margin} * 4 - ${height} * 2", toggle=True))
items.append(ctrl("疾跑", 341, "${screen_width} - ${margin} * 4 - ${width} * 3", "${screen_height} - ${margin} * 3 - ${height}", toggle=True))

# 功能键，小一点，放在上边/右侧
items.append(ctrl("背包", 69, "${screen_width} - ${margin} * 6 - ${width} * 5", "${screen_height} - ${margin} * 3 - ${height}", UW, UH))
items.append(ctrl("聊天", 84, "${screen_width} - ${margin} * 2 - ${width}", "${margin}", UW, UH))
items.append(ctrl("ESC", 256, "${screen_width} - ${margin} - ${width}", "${margin}", UW, UH))
items.append(ctrl("菜单", -2, "${margin}", "${margin}", UW, UH))
items.append(ctrl("键盘", -1, "${margin} * 2 + ${width}", "${margin}", UW, UH))
items.append(ctrl("丢弃", 81, "${margin}", "${margin} * 2 + ${height}", UW, UH))

data = {"mControlDataList": items, "mDrawerDataList": [], "scaledAt": 100, "version": 4}
p = Path(r"D:\MCLitePojav\work\app_pojavlauncher\src\main\assets\default.json")
p.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), encoding="utf-8", newline="\n")
print("controls", len(items))
