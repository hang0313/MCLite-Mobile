# MCLite 手机版 · 内置 Pojav 渲染器

这个目录是 MCLite 的 Pojav 整合版源码，包名 `com.mclite.mobile.pojav`。

- Android 层：`app_pojavlauncher/src/main/java/com/mclite/mobile`
- MCLite 后端：`app_pojavlauncher/src/main/java/com/mclite/launcher`
- 游戏界面：PojavLauncher `net.kdt.pojavlaunch`
- 默认按键布局：`app_pojavlauncher/src/main/assets/default.json`

## 构建

需要 JDK 21、Android SDK、NDK 25 和 Gradle 8.13。

```powershell
gradle :app_pojavlauncher:assembleRelease
```

## 特性

- 游戏内真实按键和 170px 摇杆
- 陶瓦联机菜单
- Forge / NeoForge / Fabric / OptiFine 下载
- 自动更新检查
- 赞助页

## 许可证

PojavLauncher 部分遵循 GPLv3，见 `LICENSE`。
