# -*- coding: utf-8 -*-
"""用 UTF-8 重新写 GitHub Release 说明，修掉 PowerShell 造成的问号乱码。"""
import json
import os
import urllib.request

TOKEN = os.environ["GH_TOKEN"]
BASE = "https://api.github.com/repos/hang0313/MCLite/releases"

releases = {
    464695738: {
        "name": "MCLite v2.6 — 爱发电赞助页 & 陶瓦联机修复",
        "body": """## MCLite v2.6

这次更新把赞助入口正式接上了，另外补了陶瓦联机和手机端按键的几处问题。

### 赞助 MCLite

如果这个启动器帮你省下了折腾的时间，欢迎在爱发电支持一下：

https://afdian.com/a/hang0313

启动器侧边栏的「赞助」页里也能直接扫码，感谢每一份支持。

### 这次改了什么

- 赞助页改成 PCL 风格，接入爱发电二维码和跳转
- 修复陶瓦联机在 Android 上没有待处理 VPN 请求时崩溃的问题
- 游戏内菜单新增「陶瓦联机」，不用退出游戏就能打开联机页
- W/A/S/D 改成左侧 170px 摇杆，动作键重新排布
- 修复切换主题后提示文字看不清
- 保留 Forge / NeoForge / Fabric / OptiFine 下载

### 下载

- Android 内置 Pojav 版：`MCLite-Pojav-2.6.apk`
- Android 稳定版：`MCLite-Android-3.9.apk`
- PC 版：`MCLite.exe`
- 源码：`MCLite-v3.9-source.zip`

覆盖安装即可，账号和存档不会丢。遇到问题请带上 `latestlog.txt` 反馈。
""",
    },
    464649901: {
        "name": "MCLite v2.5 — PCL 风格赞助页",
        "body": """## MCLite v2.5

把原来的邮箱赞助提示改成了独立的「赞助」页面，布局参考 PCL。

### 这次改了什么

- 侧边栏新增「赞助」页
- 爱发电入口 + 邮箱二维码
- 赞助说明和感谢名单区域
- B 版同步更新摇杆、陶瓦 VPN 修复和游戏内陶瓦菜单

### 下载

- Android 内置 Pojav 版：`MCLite-Pojav-2.5.apk`
- Android 稳定版：`MCLite-Android-3.9.apk`
- PC 版：`MCLite.exe`
- 源码：`MCLite-v3.9-source.zip`
""",
    },
    464576991: {
        "name": "MCLite v2.4 — 陶瓦联机修复",
        "body": """## MCLite v2.4

这次主要修陶瓦联机，以及把游戏内菜单补全。

### 修复内容

- 修复 Android 在没有待处理 VPN 请求时拉起 `TerracottaVpnService` 导致的闪退
- 游戏内菜单新增「陶瓦联机」，点击直接打开 MCLite 联机页
- 同步提交摇杆布局和最新的主题修复

### 下载

- Android 内置 Pojav 版：`MCLite-Pojav-2.4.apk`
- Android 稳定版：`MCLite-Android-3.9-vpnfix.apk`
- PC 版：`MCLite.exe`

赞助、定制或服务器支持可以发邮件到 3102327602@qq.com。
""",
    },
    464491690: {
        "name": "MCLite v2.3 — 赞助渠道与源码归档",
        "body": """## MCLite v2.3

第一个整理好的公开版本，包含 PC、Android 稳定版和内置 Pojav 版源码。

### 包含内容

- PC 启动器源码与 Windows 可执行文件
- Android 稳定版源码和 APK
- 内置 Pojav 渲染器的 Android 版本
- 手机预览图和使用说明

赞助、定制或服务器支持可以发邮件到 3102327602@qq.com。
""",
    },
}

for release_id, data in releases.items():
    req = urllib.request.Request(
        f"{BASE}/{release_id}",
        data=json.dumps(data, ensure_ascii=False).encode("utf-8"),
        method="PATCH",
        headers={
            "Authorization": f"Bearer {TOKEN}",
            "User-Agent": "MCLite",
            "Accept": "application/vnd.github+json",
            "Content-Type": "application/json; charset=utf-8",
        },
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        result = json.load(resp)
        print(release_id, result["name"], "OK")
