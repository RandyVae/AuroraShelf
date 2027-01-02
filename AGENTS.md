# Project

Netgrey · Android & iOS 2.22.7

# Objective

Android 客户端全面对齐 Google Android 17 (API 37) SDK 与 100% 原生 Material 3 Expressive 设计系统（`MaterialExpressiveTheme`、`MotionScheme.expressive()`、`ShortNavigationBar`、`WideNavigationRail`、`LoadingIndicator`、`LinearWavyProgressIndicator`、`PullToRefreshBox`、连接式 `ToggleButton`、`HorizontalFloatingToolbar`、`SharedTransitionLayout`、原生 `PredictiveBackHandler`、Android 17 `ACCESS_LOCAL_NETWORK` 与大屏全向自适应）。保留全部真实视频、短剧、漫画、直播、社区论坛与内置游戏能力，支持完整日间/夜间/高对比度主题与 Material You 动态取色。当前交付包可从 [GitHub Releases](https://github.com/RandyVae/AuroraShelf/releases/latest) 下载。

# Tech Stack

build.gradle.kts, Kotlin/Android

# Architecture

See the repository source tree and `.ai/DECISIONS.md`; architectural facts are recorded there only when evidenced.

# Repository Structure

app/, build.nosync/, captures/, docs/, gradle/, third_party/

# Development Rules

Preserve existing project conventions. Do not discard uncommitted work or change business code without an explicit task.

# Build

See `.ai/ENVIRONMENT.md`; only record PASS after actually running the command.

# Test

See `.ai/ENVIRONMENT.md`; only record PASS after actually running the command.

# AI Project Memory

Before work, read `.ai/PROJECT_STATE.md`, `.ai/HANDOFF.md`, `.ai/TASKS.md`, `.ai/DECISIONS.md`, and `.ai/ENVIRONMENT.md`.

# Agent Workflow

Check `git status` before editing. Update `.ai` after each meaningful stage. Record architecture changes in `DECISIONS.md`. Never delete tests to bypass errors and never overwrite uncommitted user work.

## iOS 与 Android 双端持续交付、版本发布与远端磁盘防爆规范（核心强制）

- **版本号显式更新（强制）**：完成任何新的实质性功能开发、UI 调整或缺陷修复时，**必须显式递增版本号**（包含代码层语义化版本 `versionName` / `MARKETING_VERSION` 与构建号 `versionCode` / `CURRENT_PROJECT_VERSION`），并同步更新客户端内部版本显示、分发网页（`index.html`）与安装清单（`manifest.plist`），严禁静默覆盖或版本号停滞。
- **Git 远程仓库全量同步与发布（核心强制）**：每次任务完成并验证通过后，**必须立即将所有修改与新增代码创建规范 Commit 并同步推送到 Git 远程仓库（`git push origin <branch>`）**。严禁出现「本地代码已修改或已发布安装包，但未同步推送到 Git 远程仓库」的脱节状态。发布正式版本时，必须同步创建对应版本的 Git 标签（`git tag -a vX.Y.Z -m "..."` 并 `git push origin vX.Y.Z`），并在 GitHub 对应发布 Release 与挂载交付包。
- **双端同权同发（网页 OTA 与 TestFlight 同步上线，核心强制）**：后续只要完成任何新的实质性功能开发、UI 调整、版本升级或缺陷修复（不论是 iOS 还是 Android），**必须在以下两个方向全部同步上线**，严禁单边更新或版本脱节：
  1. **网页 OTA 同步上线**：立即执行双端自动化构建与签名打包，并上传发布至 OTA 服务器：
     ```sh
     ./scripts/publish_ota.sh Release
     ```
     确保用户通过 `https://bananarey.us/app` 网页端下载到的永远是最新编译的完整安装包（`Netgrey.ipa` 与 `Netgrey.apk`）。
  2. **TestFlight 同步上线**：同步执行 iOS 归档与 App Store Connect 直传，更新 TestFlight 内部测试（`Internal` 群组）：
     ```sh
     ./scripts/publish_testflight.sh
     ```
     确保 TestFlight 测试员收到的构建与网页 OTA 保持同一版本号（`MARKETING_VERSION` / `CURRENT_PROJECT_VERSION`）。
- **服务器单版本覆盖与磁盘防爆机制**：
  1. **零历史包堆积**：服务器上严禁保留任何老版本安装包，每次发布必须执行同名原子覆盖（仅保留唯一的 `Netgrey.ipa` 与 `Netgrey.apk`）；
  2. **自动清理残留**：上传发布后必须即刻清理任何远端临时碎片、旧版本归档与备份文件（`*.tmp`、`*.bak`、`*.old` 等），防止版本迭代逐渐挤爆服务器磁盘空间；
  3. **容量水位监控**：发布流程必须包含远端磁盘容量健康核验（`df -h /`），确保可用空间维持在安全水位（>5GB）。

## iPhone 与 iPad 双端同步维护与缺陷修复规范（核心强制）

- **双端同权同质**：本项目是覆盖 iPhone 与 iPad 的 Universal 通用工程。在排查或修复任何缺陷（Bug）、调整业务逻辑或优化视觉体验时，**必须两端同步排查并同时修复**。
- **严禁割裂交付**：严禁出现「iPhone 软件修复好了、iPad 软件仍残留 bug」的脱节状态。
- **排查与修复基线**：
  1. 涉及 UI 布局与导航：同步检查 iPhone（竖屏/浮动胶囊）与 iPad（侧边栏/4~6 列自适应网格/横竖屏全向翻转/大屏黄金画幅）；
  2. 涉及数据源、播放器控制器与核心逻辑：确保核心组件在不同尺寸与设备形态（`DeviceFormFactor`）下均无异常；
  3. 验收标准：必须明确在 iPhone 与 iPad 双端形态下均通过构建与逻辑核验后，方可完成任务并执行 OTA 发布。

## 缺陷修复后全源连通性与 UI 防错位全量核验规范（核心强制）

- **全源连通性全量核验（默认纯代码零虚拟机，核心强制）**：
  任何缺陷修复（Bug Fix）、数据源网络策略调整或数据模型重构后，**严禁仅测试当前改动的单个源即草率交付**。默认**全程 0 虚拟机 / 0 模拟器**，在宿主机纯代码层执行一键全源实网刺探，覆盖全部原生视频源、黄果短剧、漫画源（含封面与正片图片字节解码）、直播源、社区论坛版块与帖子详情解析、52 个 JS 插件及双端镜像/插件一致性：
  ```sh
  ./scripts/run_headless_source_audit.sh
  ```
  1. 验证 Feed / 列表数据解析返回有效项目；
  2. 验证封面与漫画正片图片通过防盗链 / AES 解密正常解码（校验真实图片魔数）；
  3. 验证播放直链或 HLS 清单与首片正常返回且协议有效（无 SSL/TLS 阻断、无 403 跨域拦截、无超时卡死）；
  4. **严禁**为了日常测源或修源启动 iOS Simulator（`xcrun simctl`）或 Android Emulator（`emulator`）。
- **UI 多形态防错位与防截断核验（仅在涉及 UI 布局/渲染改动时执行）**：
  当任务实质修改界面布局、组件样式或原生渲染控件时，须对受影响链路进行系统性防错位与防溢出核验，覆盖多端视口断点（iPhone 标准窄屏 393pt、Duo 外屏 466×678pt、内屏 669×951pt、iPad Pro 宽屏与横竖屏翻转）。

## 模拟器核验必须与交付包一致规范（仅在 UI 重大改动或用户要求时适用）

- **适用边界**：日常源刺探、网站改版/域名迁移/防盗链/WAF/AES 解析修复、JS 插件更新与代码级发版**均不启动任何模拟器**。
- **构建一致性（启用模拟器时强制）**：
  仅当进行重大 UI 布局重构、系统原生播放器渲染控件改动，或用户明确要求模拟器视觉走查时，才启用模拟器；且**严禁使用独立无混淆的 Debug 内部工程或未签名的临时缓存进行检验**，必须采用与最终推送给用户、OTA 服务器与 GitHub Releases 相同构建级别与混淆配置的正式交付包产物（Release 模式、开启 R8/ProGuard 与正式签名规则）。

## 发布前验证硬门槛规范（默认零虚拟机，核心强制）

- **路径 1 · 数据源 / 网络协议 / 解析器 / 插件巡检与修复发版（默认路径，全程 0 虚拟机）**：
  执行任何新版本发布（`./scripts/publish_ota.sh Release`、`./scripts/publish_testflight.sh`、Git Tag / GitHub Release）前，必须在宿主机纯代码层完成以下全部检查并通过（**严禁启动 iOS Simulator 或 Android Emulator**）：
  1. `./scripts/run_headless_source_audit.sh` 全绿（双端镜像与插件 SHA-256 一致、52 个 JS 插件离线校验 + 实网探针、macOS `URLSession` 原生 TLS/HTTP2 检查、Android JVM `FullSystemSourceProbeTest` + `ForumSourcesTest` 涵盖全部 19 视频、10 免登漫画封面与正片图、2 直播、论坛列表与帖子楼层解析）；
  2. 双端宿主机离线单元测试（`./gradlew testDebugUnitTest`）通过；
  3. 双端正式签名混淆 Release 编译校验通过（Android `./gradlew lintVitalRelease assembleRelease` + `zipalign -c -P 16 4` + `apksigner verify`，iOS `./scripts/build_ios_signed.sh Release`）。
- **路径 2 · 重大 UI 布局重构 / 原生渲染控件改动 / 用户显式要求模拟器走查**：
  在完成路径 1 的基础上，按单台串行、与交付包一致的正式 Release 产物执行模拟器视觉验收，测完立即关闭并销毁临时设备。
- **诚实门禁边界**：严禁绕过任何验证码、Cloudflare Turnstile、登录墙、18+ 确认或用户自定义服务端配置门禁；仅阻断非门禁源的真实故障。

## 本地模拟器最小化与防爆盘规范（核心强制）

- **默认 0 台、按需单台串行、用完即关（核心强制）**：
  1. **日常全程 0 台常驻**：源刺探、修源、改代码、静态分析、纯编译、离线单测及代码级发版期间，严禁开机任何 iOS / Android 模拟器；
  2. **仅在 UI 走查或用户要求时串行启用（任意时刻最多 1 台在线）**：先启 `iPhone 18 Pro` 验完立即 `xcrun simctl shutdown all` → 再按需临时创建/启动 `iPad Pro 13-inch (M5)` 验完立即关闭并删除（`xcrun simctl delete <udid>`）→ 再启 `netgrey_phone` 验完立即 `adb emu kill`。严禁同时开机多台模拟器挤爆内存引发 Swap 与后台下载 `MobileAsset` / 壁纸数据；
  3. **设备数量最小化**：本机长期仅保留 **1 份 iOS Runtime** + **1 台 `iPhone 18 Pro`**（定期 `erase` 保持 `< 2 GB`）+ **1 台 `netgrey_phone` AVD**（`disk.dataPartition.size=4G`、关闭本地快照、`~/Library/Android/sdk` 软链指向 `/opt/homebrew/share/android-commandlinetools`）。
- **构建缓存单一复用（核心强制）**：
  1. **严禁新建带版本号/任务名的临时 `-derivedDataPath`**（如 `ios-v243-tests-iphone`、`sim_release_v273`）；
  2. iOS 统一复用唯一目录 `ios/build.nosync/DerivedData`，Android 统一复用 `build.nosync/app`；
  3. 每次发版验收收尾或发现本地可用磁盘 `< 25 GB` 时，**必须执行 `./scripts/cleanup_dev_disk.sh`** 回收残留模拟器、快照、构建碎片与临时截图。

## Apple UI / UX 持久规范

所有 UI 任务必须遵循本项目的 Apple HIG 产品设计基线，并完成构建、运行和视觉验收。具体规则：[docs/ui/design-system.md](docs/ui/design-system.md)；验收流程：[docs/ui/visual-qa.md](docs/ui/visual-qa.md)。现有项目规则继续有效；平台差异以目标平台原生规范和当前官方文档为准。
