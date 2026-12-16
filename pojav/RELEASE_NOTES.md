# MCLite Pojav 内置版（B 方案）最终构建说明

## 产物

| 文件 | 说明 |
|:--|:--|
| `MCLite-Pojav-release.apk` | 正式签名包，包名 `com.mclite.mobile.pojav`，约 133.8 MB |
| `MCLite-Pojav-hybrid.apk` | debug 测试包 |
| `mclite-release.keystore` | 发布签名 keystore（请备份） |

- 签名：`CN=MCLite...`，SHA-256 `91949ac6...f785`
- 启动入口：`com.mclite.mobile.MainActivity`
- ABI：arm64-v8a / armeabi-v7a / x86 / x86_64

## 已实现

- **优化游戏内按键**：
  - 默认 D-pad 从 50px 加大到 76px，跳跃/攻击/使用/潜行也加大
  - 左手方向键，右手动作键，减少按键数量和重叠
  - 保留背包/聊天/ESC/菜单/键盘/丢弃
- **修复切换主题后提示文字不显示**：
  - Toast 背景改为跟随主题的 `--panel-2`，文字用 `--text`，浅色主题不再白底白字/黑底黑字
- **支持下载 Forge / NeoForge / OptiFine / Fabric**：
  - 版本下载弹窗增加四个加载器卡片
  - Fabric 走 meta 自动安装
  - Forge/NeoForge/OptiFine 下载官方 installer 并打开 Pojav 安装器
  - 自动选择当前 Minecraft 版本可用的最新加载器
- 设置页「游戏目录」支持手动输入 + 「选择文件夹」系统选择器；选完自动保存并校验可写
- **修复 MinecraftAccount 为 null 的闪退**：
  - 账号名通过 `mclite_account` Intent 直传
  - `PojavProfile.setCurrentProfile` 改为 `commit()`
  - `getCurrentProfileContent` 扫描 accounts 目录兜底
- **修复启动闪退 / Failed to autopick runtime**：
  - 启动前自动安装该版本需要的 Java 8/17/21
  - 把 Pojav profile 的 javaDir 直接绑定到 `pojav://17` / `pojav://21`，不再依赖 autopick
  - 新包 versionCode **172027** / versionName **MCLite-B-1.3.1**
- **修复 1.21.4 的 libglfw.so 闪退**：
  - Pojav 自定义 `lwjgl-glfw-classes` 排到游戏自带 stock LWJGL 前面
  - 避免加载 stock GLFW 类后去找不存在的 `libglfw.so`
- **修复 `Failed to autopick runtime!`**：
  - `PojavBridge` 启动前给 MCLite 的 `files/java/<版本>` 补齐 `release` 里的
    `JAVA_VERSION` / `OS_ARCH`
  - `MultiRTUtils.read` 在 `release` 缺失时按目录名（17/21）兜底，保证 Pojav 能选中运行时

- MCLite 页面、镜像、79 个版本、Java、账号、陶瓦
- Pojav `MainActivity`（GameActivity）+ `LauncherActivity`
- GLFW/LWJGL/JNI 原生库
- `PojavBridge`：
  - 直接创建 profile，带 `intent_version` 启动 `MainActivity`
  - 失败回退 Pojav 版本列表
  - MCLite 离线账号直传 Pojav
  - 解包 Pojav `components`（lwjgl3、caciocavallo、security、forge）
  - `java.library.path` = APK nativeLibraryDir + JRE lib
  - 补 `libawt_xawt.so` / `libpojavexec_awt.so` 到 JRE lib
- 公共游戏目录 `/storage/emulated/0/MCLite/minecraft`
- Pojav JRE 扫描 MCLite `files/java`
- 自检默认 1.20.1，quick 不完整自动完整补齐
- FCL 风格 20 键布局（W/A/S/D、攻击、使用、跳跃、潜行、疾跑、背包、聊天、丢弃、ESC、F5 等）
- provider authority 独立，可与稳定版共存

## 已验证

- release 构建、zipalign、apksigner、verify 通过
- 正式包在 x86_64 Android 34 模拟器安装、启动成功
- MCLite 页面正常；自检安装 Java 17
- **直接进入 Pojav `MainActivity`**（系统日志确认 topActivity）
- FCL 风格 20 键在 GameActivity 上显示（`emulator-game5.png`）
- **Java 17 JVM 实际启动**：`libjvm.so`/`libjava.so`/`libawt_xawt.so` 加载
- **Minecraft 1.17.1 `Main.main` 实际执行**
- **离线账号直传成功**：`Setting user: Emu`
- 最终卡在 x86_64 测试环境的 LWJGL/GLFW 原生库组合（`NoClassDefFoundError: org.lwjgl.glfw.GLFW`），
  不是启动桥/账号/MCLite 页面问题。

## 阻塞项

**没有 arm64 安卓真机/可用 arm64 模拟器**，无法验证最终 GL 渲染和按键操控。
x86_64 模拟器上内置 JRE 是 arm64；换用 x86_64 JRE 后能跑到 Minecraft 主类，
但 x86_64 JRE 与 Pojav 原生 LWJGL 库组合不完整，停在 GLFW 初始化。

## 真机验收步骤

1. 安装 `MCLite-Pojav-release.apk`；
2. 首次授予「所有文件访问」；
3. 添加离线账号；
4. 在版本页安装 1.20.1（或 1.17.1）；
5. 点「启动游戏」，应直接进 Pojav GameActivity；
6. 确认画面、FCL 按键、Java 17、离线账号。

## 安装提示

- release 包名与稳定版 3.9 不同，可共存。
- 之前装过 debug 混合包需先卸载。
- 备份 keystore。

## 3.10
- 自动检测 GitHub 最新 Release：版本号不同就弹更新提示
- 按平台选择 APK / exe 下载地址

- 新增「世界时光机」：启动前自动快照存档，指纹去重，时间线回滚，回滚前自动 safety 快照

- 新增「崩溃急救」：日志诊断 + 调内存 / 禁用模组 / 回滚存档等一键修复

- 模组市场分页加载，新增环境配方导出/导入

- 启动次数统计：每 10 次弹一次「支持正版 / 赞助 MCLite」提示

## 1.3.2
- 模组下载后自动加入当前版本 mods，自动切版本并刷新列表
- 按目标游戏版本筛选，避免装错版本
- 电脑版启动器与游戏文件分成 MCLite启动器 / MCLite游戏文件 两个文件夹

## 1.3.3
- 模组依赖自动补齐（Fabric API / Placeholder API 等）
- 模组一键检查更新 / 全部更新
- 模组体检：重复、坏 jar、已禁用

## 1.3.3.1 合并版
- 稳定版和 Pojav 版合并为单一 APK
- 包名统一为 com.mclite.mobile，versionCode 172031
- 稳定版功能 + Pojav 渲染/按键

## 1.4.0
- 自定义整合包：从当前版本挑 mods/config/resourcepacks/shaderpacks/saves 导出 PCL 风格 ZIP
- 也支持 Modrinth mrpack
- 支持导入 ZIP / mrpack
