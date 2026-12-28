# MCLite 手机版 3.9

把 `D:\启动器` 的 PC 版 MCLite 完整搬到 Android：**同一套九个页面、同一套 `/api`**，
前端直接复用 PC 的 `web/`（只加了一层 `mobile.css` / `mobile.js`），
后端用 Java 重写了 PC 的 Python 核心，跑在 App 内置的 HTTP 服务上。

| | |
|:--|:--|
| 安装包 | `MCLite手机版.apk`（约 103 MB，versionCode 19 / versionName 3.9，横屏） |
| 系统要求 | Android 7.0+（minSdk 24），arm64，横屏 |
| 使用说明 | [`使用说明.txt`](使用说明.txt) |
| 界面预览 | [`预览图/`](预览图) |

## 九个页面

启动 / 版本 / 基岩版 / 模组 / 整合包 / 转换器 / 联机 / 账号 / 设置。
功能和 PC 版一一对应：版本下载与补齐、Fabric、Modrinth 模组、整合包、
Java⇄基岩转换、局域网/跨网/UPnP、离线/微软/Yggdrasil 账号、深色浅色主题。

手机专属：
- **3.9 修复**：离线账号添加、主题切换（启动时镜像弹窗初始化导致事件未绑定）
- **79 个手机可玩正式版**：1.7.2~1.21.11 客户端/依赖/资源已进镜像
- **游戏目录可自选**：设置页「选择文件夹」调用系统目录选择器，选完自动保存
- **手机版推荐游戏**：镜像站预置 Minecraft 1.20.1（客户端/依赖/资源），一键安装
- **内置 Java 8/17/21**：APK 自带约 90 MB 运行时，首次安装本地解压、不联网
- **镜像站**：版本页内置镜像站窗口，可直接安装；浏览器打开 http://电脑IP:8723/ 搜索版本、下载 JSON/客户端/Java
- **自建镜像源**：PC 和手机版都内置镜像，同 WiFi 自动发现/手动填地址，版本、依赖、资源、Java 都优先走局域网；找不到自动回退 BMCLAPI
- **9 套主题**：深色 / 浅色 / 午夜蓝 / 森林 / 暖阳 / 樱花 / 深海 / 紫晶 / 沙丘；新图标
- **陶瓦联机**：与 FCL / PCL CE / HMCL 邀请码互通（Terracotta），手机内置 VPN 组网
- **固定横屏**：左侧 PC 式导航栏 + 右侧内容，横屏下就是 PC 布局
- **启动自检**：打开 App 自动检查存储 / 运行环境 / Java / 游戏文件 / 账号，
  缺什么补什么（自动下载 Java 运行时、最新 Java 版游戏、补齐残缺版本；运行环境只检测、不代下）
- 首页「手机运行环境」卡片：检测设备上已装的运行环境，接入它的 `.minecraft`；本应用不附带、不下载运行环境软件
- 存储权限引导（Android 11 的「所有文件访问」）
- **下载加速**：批量并发最多 32 线程，8 MB 以上文件自动 2~6 段并发，拼好后再 SHA1 校验
- **转换器自动归档**：结果自动保存到 `MCLite/converted/<模组名>/`，一个模组一个文件夹，可一键打开
- Java 运行时换成 Android arm64 专用构建（Amethyst / Pojav），不再是 Adoptium
- 基岩版游戏本体改成「检测 + 跳应用商店」，不代下付费应用

## 架构

```
WebView  ──HTTP──▶  App 内置 HttpServer（127.0.0.1:随机端口）
                      ├─ 静态资源：android/assets/web/（PC 原版 + mobile.css/js）
                      └─ /api/*：com.mclite.launcher.*（Java 移植）
                                    ├─ Mojang 清单/下载/校验/修复/Fabric
                                    ├─ 账号（离线/微软 Device Code/Yggdrasil）
                                    ├─ Modrinth 模组/整合包、MCModsHub 附加包
                                    ├─ Java⇄基岩转换器、LAN/WAN/UPnP
                                    └─ Tasks 后台任务 + 进度
```

`com.mclite.launcher` 是纯 Java（不 import android.*），
所以同一套后端也能在电脑上跑（`desktop/DesktopMain.java`）做联调和接口测试。
Android 相关能力全部收在 `com.mclite.mobile.AndroidPlatform`。

## 构建

```powershell
python 打包APK.py
# 产物：MCLite手机版.apk
```

依赖 `.build/` 下的构建组件：`bt/aapt2.exe`、`bt/zipalign.exe`、`platform/android.jar`、
`r8.jar`、`xz.jar`、`debug.keystore`。Java 用 `D:\战雷\.tools\jdk-21.0.13+9`。
编译走 **android.jar 优先** 的 classpath，保证不会误用桌面 JDK 才有的 API。

## 桌面联调

```powershell
# 编译见 .build/javac_desktop.log 对应命令；然后：
java -cp ".build/desktop-classes;.build/org.json.jar" desktop.DesktopMain 8898
# http://127.0.0.1:8898/ 就是手机上那套页面 + 真实接口
```

## 验证

- `javac` 全项目 android.jar 优先编译：**0 error / 173 class**
- APK：aapt2 badging 正常、apksigner 验签通过、dex 内含全部模块与 xz 解压类
- 桌面端到端实测：版本清单/版本安装(1.8.9 quick)/版本报告、Modrinth 搜索与模组下载、
  整合包搜索、Java 模组→基岩转换（344 KB / 52 条目）/保存到 addons、离线账号+皮肤、
  基岩附加包解析、LAN/WAN 端口探测、任务队列、API 全量 GET 探测
- 9 个页面在 844×390 横屏视口（Chrome CDP 真机视口模拟）逐页截图，无 JS 报错
- 启动自检后端在桌面联调环境实测：状态接口、自动补齐任务、任务结果/日志都正常

## 已知限制（平台物理限制，不是缺功能）

1. 不能在 App 内直接渲染 Minecraft Java 版：需要 MCLite 运行环境 / Pojav 提供 LWJGL +
   OpenGL→GLES 移植层；MCLite 负责下载/安装/校验，点启动会交给运行环境。
2. 基岩版是付费应用，只能从应用商店安装，启动器只做检测与跳转。
3. 「互通房间」需要本机跑 Java 服务端 + Geyser，手机版不提供，用电脑版开房间。
4. 转换器上传上限 96 MB（手机堆内存）。
5. 微软正版登录同样需要自己的 Azure Client ID（Mojang 白名单要求）。
6. 手机端只有 Java 8/17/21 的 Android 构建；自检遇到需要 Java 25 的最新版会自动改用 1.21.4。
6. 手机端只有 Java 8/17/21 的 Android 构建；自检遇到需要 Java 25 的最新版会自动改用 1.21.4。

详见 [`使用说明.txt`](使用说明.txt) 第六、七节。

---

## 赞助 MCLite

爱发电：https://afdian.com/a/hang0313
邮箱：**3102327602@qq.com**（赞助/定制/服务器支持，标题备注 MCLite 赞助）

- **世界时光机**：启动前自动备份存档，时间线回滚。

- **崩溃急救**：读日志识别常见崩溃，并给出调内存、禁用模组、回滚存档等一键修复。

- **环境配方**：导出当前版本+加载器+模组列表，朋友导入后自动复刻。
- **模组市场 2.0**：分页加载，不再只显示前 20 个结果。

- **启动次数提示**：每累计启动 10 次，弹一次支持正版 / 赞助提示。

- **模组自动入列**：下载后自动放进当前版本 mods，并刷新本地列表。

- **依赖自动补齐**：装模组时自动补齐 required 前置（Fabric API / Placeholder API 等）。
- **模组一键更新**：检查 Modrinth 最新兼容版本，全部更新自动替换旧 jar。
- **模组体检**：检查重复模组、坏 jar、已禁用模组。

## 1.3.3.1 合并版

- 原来的稳定版和 Pojav 版合并成一个 APK
- 包名 com.mclite.mobile，可直接覆盖原稳定版（versionCode 172031）
- 保留全部 PC 同款功能 + 内置 Pojav 渲染核心和屏幕按键
- 手机版只保留 MCLite-Android-1.3.3.1.apk 一个安装包

## 1.4.0

- 自定义整合包：PCL 风格 ZIP / Modrinth mrpack，支持导入
- 手机合并版保持单 APK，包名 com.mclite.mobile，versionCode 172032

## 1.5.0

- 开发工作台（资源包/光影包/整合包可编辑构建；Fabric 工程可编辑，jar 用电脑 Gradle 构建）
- 服务器模组同步 + 启动前自动同步
- 安全修复：路径越界检查、请求类型限制

## 1.5.0.1

- 界面重画，修复部分页面导航不可见。

## 1.5.0.2

- 意见反馈页：发送到 3102327602@qq.com，支持系统邮件客户端和复制内容。

## 1.5.0.3

- 星夜主题：星空玻璃 UI，手机底部导航同步适配。

## 1.5.0.4

- 启动前自动中文，并按手机内存/核心数优化画质。
