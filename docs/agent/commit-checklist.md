# 提交检查清单

本手册供 Agent 在 `git commit` 前逐项确认，避免常见错误。

## 通用检查（每次提交）

### 1. 只暂存本次任务文件

```bash
git status
git diff --cached --stat
```

确认暂存的文件全部属于本次任务（构建可能碰到 ObjectBox 模型和 `.keep` 占位文件，没有实际修改就不要带上；`examples/github.js` 只在有意运行 `npm run build:examples:github` 时提交）。

### 2. 本地跑一次仓库卫生检查

提交后在干净工作区运行（`<base>` 为目标分支的 merge-base）：

```bash
python -B ci/script/check_repo_hygiene.py --base <base> --candidate HEAD
```

它和 PR 检查同一套规则，会拦下：空白错误和冲突标记、坏 JSON/XML、新增的 `local.properties`、下载依赖（`app/libs`、`jniLibs`、`assets/models`）、签名文件和 Python 字节码、新增行里的本机用户路径、只改了行尾的文件、没有英文翻译的新文案；改了其他语言的资源目录会给警告。被拦时修好再提交。行尾被拦的文件按定义没有实际内容变化，用 `git restore --source=<base> --staged --worktree -- <file>` 恢复成基线版本，再 `git commit --amend`；同一文件还有你没提交的改动时，先把它们另存（例如 `git stash`），不要用 `git checkout --`。

### 3. 机器查不出的凭据

确认暂存内容不包含 API Key、Token、Cookie、签名密码，以及 `local.properties` 里 `GITHUB_CLIENT_ID` / `GITHUB_OAUTH_BROKER_BASE_URL` 的真实值和 broker 的 `GITHUB_CLIENT_SECRET`。
## 按改动类型的额外检查

### Kotlin / Java 改动

- 运行 `.\tools\gradle.ps1 :app:compileDebugKotlin`
- 只跑相关测试：`.\tools\gradle.ps1 :app:testDebugUnitTest --tests "<相关类>"`
- 新增用户可见文字时：使用资源字符串（`values/` 简体中文 + `values-en/` 英语），不硬编码
- 改动持久化数据格式时：评估迁移和兼容性

### 资源 / 构建输入改动

- 本地提交和推送都不强制运行完整 Lint；只在用户要求、重大重构或排查静态检查问题时运行 `.\tools\gradle.ps1 -TimeoutMinutes 40 :app:lintDebug`；不要为新增错误更新 baseline 或关闭检查。
- 改动图标或应用身份时：同步检查 `app/src/debug/res/` 下的 DEV 资源
- 改动 `app/build.gradle.kts` 时：确认 `PERSONAL_DEV_UPDATE_CHANNEL` 在 `debug` 为 `true`、在 `release` 为 `false`

### CMake / 原生依赖改动

- 改动 `cmake/operit_git_source.cmake` 时：注意对 ccache 命中率的影响
- 升级原生依赖 SHA 时：更新 `cmake/NATIVE_DEPENDENCY_LOCK.md`，一次只升一个依赖
- Windows 从仓库原始长路径验证原生构建时：确认 `LongPathsEnabled=1`、CMake 为 3.31.6、Ninja 为 1.12.1，并从 AGP 生成的 `build_command_*.bat` 或 `CMakeCache.txt` 核对实际工具路径；不满足时按构建手册使用 `subst` 回退

### Web Chat / ToolPkg 改动

- Web Chat：`npm --prefix web-chat run typecheck`、`npm run build:webchat`
- ToolPkg：`npm run build:examples:github`，确认 `git diff --exit-code -- examples/github.js`

### CI / workflow 改动

- 等待 Actions 时使用至少 60 秒轮询间隔
- 不写入签名密钥或 Token 值到 workflow 文件
- dev 分支推送后由 Nightly 自动构建和发布，相关路径的 JVM 测试由 Dev Quality 独立执行；Agent 无需手动触发 Android Build

## 分支相关

### dev

- 在 `CATMIAOZHI/orbit` 开发；`dev` 是 orbit 的默认分支，直接 push 即可，不需要 PR（但禁止删除和强推）
- 可以包含开发版专属配置（包名 `.dev`、DEV 图标、Nightly 子模块等）
- 推送后 `sync-operit-mirror.yml` 把同一 commit 快进到 Operit 的 `personal/dev`，再触发 Nightly 构建并发布 APK；Dev Quality 按变更路径独立执行 JVM 单测，完整 Lint 通过 Android Build 的手动选项运行。检查结果在各自的 workflow summary 和 reports artifact 中查看

### main

- orbit 的稳定发行分支，必须通过 PR 和必需检查
- 不得包含开发版专属配置
- 晋升流程见 [dev → main 晋升操作手册](./dev-to-main-promotion.md)
- 合并后由 `sync-operit-mirror.yml` 自动将同一 commit 快进到 Operit 的 `personal/main` 和 `main`

### Operit 镜像

- `CATMIAOZHI/Operit` 是官方仓库的 fork，只做 orbit 的只读镜像：`personal/dev` 跟 orbit `dev`，`personal/main` 和 `main` 跟 orbit `main`。迁到 orbit 之前装的 App 和 Nightly 构建仍从这里读取
- `OPERIT_MIRROR_TOKEN` 存在 orbit 的 Secrets 里，必须是只授权 `CATMIAOZHI/Operit` 与 `CATMIAOZHI/OperitNightlyRelease` 的 fine-grained PAT，权限为 **Contents: read and write** 与 **Workflows: read and write**；不得改用权限不足的 `GITHUB_TOKEN`
- 不直接提交、不接受 PR、不强推；Operit 关闭了 Actions，发布、issue 和 PR 都在 orbit。同步失败时排查分叉，不得覆盖历史
- README 在两个仓库里共用，写法要两边都通顺
- orbit 发布 Release 后由 `sync-operit-release.yml` 复制到 Operit，并让 Operit 的 Latest 跟 orbit 一致
### 上游 dev

- 以最新 `upstream/dev` 为基线，为每个 PR 创建独立分支；按改动类型使用 `feat/`、`fix/`、`docs/`、`ci/`、`refactor/` 或 `test/` 前缀，例如 `fix/<topic>`，已有分支维持原名
- 贡献分支推到 Operit 这个 fork（本地远端 `operit`，例如 `git push operit fix/<topic>`），创建 PR 时显式指定官方仓库及目标：`gh pr create --repo AAswordman/Operit --base dev --head CATMIAOZHI:fix/<topic>`
- 官方 `main` 用于稳定发布和维护者执行的发布同步，不作为日常贡献目标
- 不得混入 Operit Ry 的品牌、服务路由或发布配置
- PR 流程以 `docs/doc-src/dev-core/CONTRIBUTING.md` 为准

## 提交信息格式

建议使用 Conventional Commits：

```
feat(tools): add package description
fix(chat): preserve scroll position
ci: add ccache to nightly build
docs: update native dependency docs
```

## 最后确认

```bash
git log --oneline -5          # 确认提交历史
git diff --cached              # 最终审视完整差异
```

确认无误后再推送。除非用户明确要求，不推送、关闭 PR 或执行发布操作。
