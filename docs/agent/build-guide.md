# 构建手册

本手册供 Agent 在本地或 CI 上构建 Operit 时参考。完整的开发者环境配置（JDK、SDK、NDK 安装）见 `docs/doc-src/dev-core/BUILDING.md`；此处只记录 Agent 构建时需要知道的分支选择、构建变体、前置步骤和验证命令。

## 分支与构建变体

| 分支 | 用途 | 主要构建变体 | 包名 |
|---|---|---|---|
| `dev` | 功能集成与测试 | `debug` | `com.rainy.operitry.dev` |
| `dev` | 共存测试 | `clone` | `com.rainy.operitry.clone` |
| `main` | 稳定发行 | `release` | `com.rainy.operitry` |
| `main` | Nightly | `nightly` | `com.rainy.operitry` |

构建变体定义在 `app/build.gradle.kts` 的 `buildTypes` 块中。`debug` 变体自动添加 `.dev` 包名后缀和 `-dev` 版本后缀，`clone` 变体添加 `.clone` 后缀。

> **注意**：`debug` 变体的 `.dev` 包名后缀、应用名 `Operit Ry Dev` 和 `PERSONAL_DEV_UPDATE_CHANNEL=true` 仅在 `dev` 分支存在。在 `main` 上构建 `assembleDebug` 使用稳定的 `com.rainy.operitry` 包名，**不具备**与开发版共存的能力，会覆盖已安装的 Operit Ry 稳定版（官方 Operit `com.ai.assistance.operit` 包名不同，可共存）。

## 前置步骤

### 当前工具链

使用 JDK 25、Gradle 9.7.1、AGP 9.4.0、Kotlin 2.2.20 和 Android SDK
37.1（`platforms;android-37.1`）。根构建通过 `finalizeDsl` 为所有 Android
模块统一编译 SDK，并固定 NDK 27.0.12077973；CMake 仍为 3.31.6。
`minSdk` 与 `targetSdk` 不因编译 SDK 升级而改变。

AGP 9 迁移期间保留外置 Kotlin 插件与旧 DSL：
`android.builtInKotlin=false`、`android.newDsl=false`。这是为了兼容当前
KAPT、ObjectBox 和 terminal 子模块，并非永久方案；升级到 AGP 10 前需要完成迁移。
本地与 CI 均须安装 Build Tools 37.0.0。

### 内置浏览器引擎

App 默认内置 Cefrium 浏览器引擎（见 `docs/TODO/browser_engine_roadmap/index.md`）：最低
Android 10（`minSdk 29`），APK 约大 100 MB，`BuildConfig.BROWSER_ENGINE_BUILT_IN = true`。
Cefrium 要求 Gradle 运行在 JDK 25 或更高版本上，低于 25 会直接报错提示。只发这一种 APK。

```powershell
.\tools\gradle.ps1 -TimeoutMinutes 40 :app:assembleDebug
```

`tools/gradle.ps1` 自动选用 JDK 25，把完整输出写进 `build/gradle-logs/`（stderr 在同名 `.err`），
结束后只打印末尾；超过 `-TimeoutMinutes`（默认 10）时结束本次 Gradle 客户端并返回 124，守护进程随之取消构建。
`-IdleMinutes` 默认关闭；设了以后，日志不增长且本机 Java/原生编译工具都没占 CPU 达到该分钟数也会结束
（本机其他构建也算活动，只当辅助）。
Gradle 守护进程在两次运行之间保持热缓存，一轮工作做完、确认没有别的构建在跑后运行 `.\tools\gradle.ps1 -Stop`（同版本 Gradle 的守护进程是各个 checkout 共用的）。

本地只想快速验证与浏览器无关的改动时，可加 `-PoperitBrowser=false` 打出系统 WebView
版（最低 Android 8，JDK 21 也能编）；这种包不发布。开关只认命令行的 `-P`，写进
`gradle.properties` 不生效。浏览器标签页都跑在 Cefrium 上，引擎建页失败时该标签页回退
WebView；但手机 WebView 不支持多 Profile（`MULTI_PROFILE`）时，Orbit 的标签页为了不混用
主应用的登录会直接报错打不开。启动时 Cefrium 会通过它自带的 `CefriumInitProvider` 初始化；
App 关掉了它冷启动时预读内核库（约 145 MB），第一次打开网页会稍慢一点。

两种版本来回切换会让 `:app` 几乎全部重新编译（每次约 5～6 分钟），所以同一轮工作里保持同一种。
在电脑上画界面预览时也用默认的带引擎版：在 `app/src/test/.../readme/` 放一个临时预览测试（用完删掉），
加 `-PorbitReadmeShots=<输出目录>` 运行 `:app:testDebugUnitTest --tests "<预览类>"`。守护进程热着时，
改一处界面代码再出图约 50 秒，只改预览内容约 25 秒；反复调界面期间不要 `-Stop`。
聊天正文的预览还要用到 `app/build/readme-native/streamnative.dll`；新检出或清过 `app/build` 后没有它，
先照 `tools/readme/readme-shots.ps1` 里 “The chat lays out its text” 那一段编译一次。

在 x86_64 安卓模拟器上测试时再加 `-PoperitAbi=x86_64`，打出只含 x86_64 原生库的包
（arm64 的 Cefrium 在模拟器的 ARM 翻译层里会崩）。这个开关只用于模拟器，正式包仍是 arm64。
终端子模块不认这个开关，这种包里终端用不了。

```powershell
.\tools\gradle.ps1 -TimeoutMinutes 40 :app:assembleDebug -PoperitAbi=x86_64
```

两种包都输出到同一个 `app/build/outputs/apk/debug/app-debug.apk`，后打的会覆盖先打的；
要两种都用时，先打一种并装好或复制走，再打另一种，不要同时跑。原生依赖（ncnn 等）的
源码和构建目录按每个原生构建（变体 + ABI）分开，放在
`app/src/main/cpp/.cxx/operit_deps/<8 位哈希>/` 和 `quickjs/src/main/cpp/.cxx/operit_deps/<8 位哈希>/`
下的 `<依赖>-<SHA>-{src,build}`，两种 ABI 互不覆盖（每种约 80 MB 源码）。这两个
`operit_deps` 目录里名字直接以依赖开头的旧目录（如 `ncnn-<SHA>-src`、
`ncnn-<SHA>-arm64-v8a-build`）已不再使用，占空间时可在没有构建运行时删掉。

### 1. 初始化子模块

```bash
git submodule update --init --recursive terminal
```

`terminal` 是 Android 构建唯一需要初始化的子模块。仓库另有一个 `tools/hotbuild/OperitNightlyRelease` 子模块，仅由 Nightly 发布流程使用，本地构建无需关注。

### 2. 准备本地依赖

完整构建需要三个手动下载的依赖包，放置位置如下：

| 压缩包 | 解压目标 |
|---|---|
| `libs.zip` | `app/libs` |
| `models.zip` | `app/src/main/assets/models` |
| `jniLibs.zip` | `app/src/main/jniLibs` |

这些文件不得提交到 Git。下载地址见 `docs/doc-src/dev-core/BUILDING.md` 和 `README.md`。

CI 通过 `ci/script/download_android_dependencies.sh` 和 `ci/script/prepare_android_dependencies.py` 自动下载和解压。本地构建时需手动放置。

### 3. 配置 local.properties

```properties
sdk.dir=<Android SDK 路径>
```

稳定版签名需要额外配置（仅 `main` release 构建）：

```properties
RELEASE_STORE_FILE=<keystore 路径>
RELEASE_STORE_PASSWORD=<密码>
RELEASE_KEY_ALIAS=<别名>
RELEASE_KEY_PASSWORD=<密码>
```

签名材料不得写入代码或日志。

### 4. Windows 长路径与 Ninja

项目原生 Android 模块统一固定使用 SDK Manager 提供的 CMake 3.31.6；该软件包自带支持 Windows 长路径的 Ninja 1.12.1。先安装固定版本：

```powershell
sdkmanager --install "cmake;3.31.6"
```

Windows 本身也必须启用 Win32 长路径。使用 PowerShell 检查：

```powershell
Get-ItemPropertyValue `
  -Path 'HKLM:\SYSTEM\CurrentControlSet\Control\FileSystem' `
  -Name LongPathsEnabled
```

结果应为 `1`。系统设置只为支持长路径的应用放开限制，因此仍需核对实际工具版本：

```powershell
& "$env:ANDROID_HOME\cmake\3.31.6\bin\cmake.exe" --version
& "$env:ANDROID_HOME\cmake\3.31.6\bin\ninja.exe" --version
```

`local.properties` 只需配置 Android SDK。若此前为旧版长路径问题配置过 `cmake.dir`，应移除该行，避免它覆盖模块固定的 CMake 3.31.6：

```properties
sdk.dir=C\:\\AndroidSdk
```

首次构建后不能只检查安装目录，还要确认 AGP 生成的 `build_command_*.bat` 或 `CMakeCache.txt` 实际指向固定工具链：

```powershell
rg -n 'CMAKE_MAKE_PROGRAM|cmake[\\/]3\.31\.6' `
  app/.cxx quickjs/.cxx `
  app/build/intermediates/cxx quickjs/build/intermediates/cxx
```

从仓库原始长路径执行以下验证：

```powershell
.\tools\gradle.ps1 -TimeoutMinutes 60 :app:assembleDebug
```

CMake 3.31 可能针对锁定第三方依赖中的旧 `cmake_minimum_required()` 输出兼容性弃用提示，也可能输出 `CMAKE_OBJECT_PATH_MAX` 警告；只要配置和编译成功，这些警告不应被单独报告为失败。不要为了消除警告批量修改第三方依赖。

如果系统长路径未启用，或 CMake 3.31.6 / Ninja 1.12.1 仍然失败，使用短盘符作为回退：

```powershell
subst R: '<Operit 仓库绝对路径>'
Set-Location R:\
.\tools\gradle.ps1 -TimeoutMinutes 60 :app:assembleDebug
Set-Location '<原工作目录>'
subst R: /d
```

使用前确认盘符未被占用；构建命令必须从短盘符根目录执行。不要把原生工具链路径失败误报为 Kotlin 或 Lint 代码失败，也不能因此跳过验证。

### 5. 构建 WebChat 和 ToolPkg

```bash
npm install
npm --prefix web-chat install
npm run build:webchat
npm run build:examples:github
python3 ./tools/example_packages/sync_example_packages.py --no-hot-reload
```

修改 `web-chat/src` 或 `examples/` 下的脚本包后，需要重新执行对应步骤再构建 APK。

## 构建命令

下面的 `./gradlew` 示例按 Linux/macOS 写；Windows 上换成 `.\tools\gradle.ps1 -TimeoutMinutes 60 <同样的任务>`。

### 开发版（dev）

```bash
# 完整 APK：先同步内置 ToolPkg，再构建 Debug APK
./gradlew assembleDebugWithToolPkg

# 快速 Android 构建：沿用现有 assets，不同步 ToolPkg
./gradlew :app:assembleDebug
# 输出：app/build/outputs/apk/debug/app-debug.apk
# 包名：com.rainy.operitry.dev
# 版本后缀：-dev.<build>（CI 中由 OPERIT_DEV_BUILD_NUMBER 环境变量提供）
```

需要安装到真机或验证最终 APK 内容时使用 `assembleDebugWithToolPkg`。该任务按 CI
顺序执行 `build:examples:github`、`sync_example_packages.py --no-hot-reload` 和
`:app:assembleDebug`；只验证 Android 代码且确认内置包产物已是最新时，可以继续使用
`:app:assembleDebug`。

### 共存版（clone）

```bash
./gradlew :app:assembleClone
# 输出：app/build/outputs/apk/clone/app-clone.apk
# 包名：com.rainy.operitry.clone
```

### 稳定版（main）

```bash
./gradlew :app:assembleRelease
# 输出：app/build/outputs/apk/release/app-release.apk
# 包名：com.rainy.operitry
# 需要 local.properties 中配置签名
```

发布稳定版的完整流程（触发 CI release 构建、校验产物非 debuggable、打包资产与创建 Release）见 [dev → main 晋升操作手册](./dev-to-main-promotion.md) 第 9 节。`Android Build` 仅手动触发；发布必须选择 `:app:assembleRelease`，调试包不能作为发布包。

## 最小验证命令

根据改动范围选择，不要求每次都跑完整构建：

```powershell
# Kotlin 编译（Linux/macOS 用 ./gradlew，并自行加超时）
.\tools\gradle.ps1 :app:compileDebugKotlin

# 只跑与改动相关的单元测试；全量测试交给 CI
.\tools\gradle.ps1 :app:testDebugUnitTest --tests "<相关类>"

# 完整 Lint 只在用户明确要求、重大重构或排查静态检查问题时运行
# .\tools\gradle.ps1 -TimeoutMinutes 40 :app:lintDebug

# WebChat 类型检查
npm --prefix web-chat run typecheck

# ToolPkg 构建一致性
npm run build:examples:github
git diff --exit-code -- examples/github.js
```

## CI 构建（Nightly）

Nightly 构建由 `OperitNightlyRelease` 仓库的 `personal-dev-update.yml` workflow 执行。orbit 的 `dev` 每次 push 后，`sync-operit-mirror.yml` 先把同一 commit 快进到 `CATMIAOZHI/Operit` 的 `personal/dev`，成功后发送 `repository_dispatch` 事件，Nightly 再从这个镜像检出构建；需要重跑时在 orbit 手动运行 `trigger-nightly-build.yml`，不依赖定时轮询。

Nightly 负责 dev 分支的**构建与发布**：

- `assembleDebug`（硬门控，失败不发布）
- 包名验证、签名验证、差分更新发布

JVM 单测由本仓库的 `Dev Quality` 在 Android 源码、资源及构建输入变化时独立执行，报告上传为 `operit-dev-quality-reports-<run>`（保留 14 天），不阻塞 Nightly 发布。完整 Android Lint 通过 `Android Build` 的手动选项按需执行。

Agent 推送 `dev` 后**直接结束**，无需手动触发 Android Build 或等待 Nightly。检查结果在 workflow run summary 和 reports artifact 中查看。

Android Build workflow（`android-build.yml`）仍可手动触发用于 release、clone 或独立验证，但 dev 日常迭代不需要。

关键配置：

- **NDK 版本**：`27.0.12077973`
- **CMake 版本**：`3.31.6`
- **JDK**：25（`tools/shower` 自带的 Gradle 8.13 跑不了 JDK 25，CodeQL 用运行器自带的 JDK 21 编它）
- **ccache**：`CCACHE_COMPILERCHECK=content`、2G 滚动缓存，加速原生编译
- **签名**：使用 Actions Secrets 中配置的 Operit Ry 发布签名，构建前和构建后双重校验证书 SHA-256

Agent 等待 Actions 时使用至少 60 秒轮询间隔：

```bash
gh run watch <run-id> --exit-status --interval 60 >/dev/null 2>&1
# Windows PowerShell: gh run watch <run-id> --exit-status --interval 60 *> $null
```

## 原生依赖

原生第三方依赖已固定到具体 commit SHA，锁定清单见 `cmake/NATIVE_DEPENDENCY_LOCK.md`。CMake 配置时自动下载对应 GitHub archive，不需要手动获取。

升级依赖时：

1. 用 `git ls-remote` 解析新 SHA。
2. 更新对应 `CMakeLists.txt` 中的 SHA。
3. 更新 `cmake/NATIVE_DEPENDENCY_LOCK.md`。
4. 一次只升级一个依赖，构建验证后再升级下一个。

`OPERIT_*_GIT_REF` 命令行参数覆盖已不再生效（`operit_git_source.cmake` 使用 `CACHE ... FORCE`）。

## 常见问题

| 问题 | 解决方法 |
|---|---|
| `NDK not found` | 确认安装了 `ndk;27.0.12077973` |
| `Missing web-chat/dist` | 先执行 `npm run build:webchat` |
| `ERROR: prebuild step failed` | 先在项目根目录执行 `npm install`，确认 `pnpm` 可用 |
| Ninja `Filename longer than 260 characters` | 确认 Windows `LongPathsEnabled=1`，安装 SDK Manager 的 CMake 3.31.6，并核对实际使用 Ninja 1.12.1；`subst` 仅作为回退 |
| CMake `Unable to resolve ref` | 确认 `operit_git_source.cmake` 的 SHA 检测逻辑未被改动；CMake regex 不支持 `{n}` 量词 |
| 构建产物体积异常 | 检查是否意外打包了多个 ABI；默认只打 `arm64-v8a`，`x86_64` 仅用于模拟器测试（终端不可用） |
| ObjectBox 模型文件被修改 | 提交前用 `git status` 检查，恢复无关生成物 |
| Robolectric 测试报找不到 `android-all-instrumented-*.jar` | 测试离线读 Gradle 缓存里的框架 jar。升级 `gradle/libs.versions.toml` 的 `robolectric` 后，要同步改 `app/build.gradle.kts` 里 `android-all-instrumented` 的版本 |
