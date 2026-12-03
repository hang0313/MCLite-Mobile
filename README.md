# MCLite 手机版

MCLite 的 Android 版本，和电脑版分开维护、分开开源。

> 当前版本：**1.3.1**
>
> 电脑版仓库：[MCLite-PC](https://github.com/hang0313/MCLite-PC)

## 两个手机版本

| 目录 | 说明 |
|:--|:--|
| `stable/` | Android 稳定版。WebView + 内置 Java HTTP 后端，通过设备上的运行环境启动游戏 |
| `pojav/` | 内置 Pojav 渲染器的版本。带游戏内按键、摇杆、陶瓦联机和 Forge/NeoForge/Fabric/OptiFine 安装 |

两个版本可以同时安装，包名不同：

- 稳定版：`com.mclite.mobile`
- Pojav 版：`com.mclite.mobile.pojav`

## 构建

### 稳定版

需要 JDK 17+ 和 Android SDK。

```powershell
cd stable
python 打包APK.py
```

`stable/android/assets/java` 里的 JRE 压缩包体积较大，仓库里没有提交，打包前需要按 `stable/README.md` 放回。

### 内置 Pojav 版

需要 JDK 21、Android SDK、NDK 和 Gradle。

```powershell
cd pojav
gradle :app_pojavlauncher:assembleRelease
```

Pojav 部分基于 PojavLauncher，遵循 GPLv3，许可证见 `pojav/LICENSE`。

## 自动更新

启动器会读取本仓库最新 Release：

```text
https://api.github.com/repos/hang0313/MCLite-Mobile/releases/latest
```

发现版本号和当前不一致就弹出更新提示，按包名选择稳定版或 Pojav 版 APK。

## 赞助

- 爱发电：https://afdian.com/a/hang0313
- 邮箱：3102327602@qq.com

## 许可证

- 稳定版：MIT，见 `stable/LICENSE`
- 内置 Pojav 版：GPLv3，见 `pojav/LICENSE`
