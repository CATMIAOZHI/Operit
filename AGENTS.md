# AGENTS.md

Operit 仓库（个人发行版 Orbit / Operit Ry）。代码、Gradle 配置和 `ci/` 检查是事实来源；能被检查拦住的规则不再写在这里。操作手册在 `docs/agent/`：构建 `build-guide.md`，提交前 `commit-checklist.md`，晋升 `dev-to-main-promotion.md`，上游审查 `upstream-release-review.md`。

## 构建与验证

- 本地 Gradle 一律用 `.\tools\gradle.ps1 <任务>`：自动选 JDK 25、完整日志、硬超时，确认没有别的构建在跑后用 `-Stop` 收尾。其他可能长时间运行的命令也要设硬超时，到时结束整个进程树。首次构建先 `git submodule update --init --recursive terminal`；缺 `libs.zip` 等本地依赖见 `ci/README.md`。新 worktree 不带这些被忽略的输入，只在 worktree 里报缺依赖时先补输入，不要改源码。
- 只做最小充分验证：先编译，再只跑与改动直接相关的测试；没有相关测试就只编译。全量 `testDebugUnitTest` 只在用户明确要求或合并、PR 最终验证时跑；完整 `:app:lintDebug` 只在用户明确要求、重大重构或排查静态检查问题时跑；`assembleRelease` 和原生依赖升级的验证交给 CI。不为规避新增 Lint 错误更新 baseline 或关闭检查。
- 等 GitHub Actions 用 `gh run watch <id> --exit-status --interval 60 *> $null`，结束后 `gh run view` 看一次结果。

## 修改注意

- 持久化数据、公开接口、配置格式或已发布行为变化时，评估兼容和迁移；未发布的内部方案不留无用旧路径。不用静默降级掩盖确定的错误。
- 不改第三方子模块绕问题；推送引用了新 `terminal` 子模块提交的分支前，先把该提交推到 `CATMIAOZHI/OperitTerminalCore`。
- 修改应用身份（包名、应用名、图标）时同步核对 `app/src/debug/res/`。

## 分支与 Git

- `origin` = `CATMIAOZHI/orbit`（`dev` 集成测试，`main` 稳定发布，只走 PR）。`operit` = `CATMIAOZHI/Operit`，是 orbit 的只读镜像和向上游提 PR 的 fork，不直接提交、合并或强推。`upstream` = 官方仓库。
- 新功能先进 `dev` 并实测，再经用户同意晋升到 `main`；晋升 PR 不带开发版专属配置。
- 除非用户要求，不拉取、对比或兼容 `upstream/main`。上游贡献以 `upstream/dev` 为基线，分支用 `feat/`、`fix/`、`docs/`、`ci/`、`refactor/`、`test/` 前缀，不混入 Operit Ry 的品牌、服务或发布配置。
- 只暂存本次任务的文件；不用 `git reset --hard`、`git checkout --` 清理工作区。
- 修复 PR review 后，完成必要验证并由独立代理只读审计最终差异；结论 CLEAN 后才把本轮真正修好的 review 线程标为 resolved（这不授权提交、推送或合并）。
