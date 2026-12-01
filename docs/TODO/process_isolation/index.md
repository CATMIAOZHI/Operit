---
For_Agent: 把子代理或终端拆到独立进程的路线图（未开工）
---

# 子代理 / 终端独立进程

## 旧状况

- 聊天界面、子代理、终端都跑在同一个 App 进程里，共用一份 Java 堆。崩溃日志里那台手机开了 `largeHeap` 后上限是 512MB，不同手机的上限不同。
- 长聊天、多个子代理和后台终端同时跑时，任何一处占满堆都会让整个 App 崩溃，聊天界面和正在跑的任务一起没了。
- 2026-12 的几次崩溃都是 Java 堆满（原生内存约 460MB，正常）。已做的缓解：权限审核不再整段读聊天、子代理共享继承文本、后台终端跑完自动关、终端输出事件有界、每轮少读整段历史。

## 意图

把最吃内存、又能和界面分开的部分放到独立进程（`android:process`），每个进程各有一份自己的 Java 堆（上限和主进程相同）：

1. 先拆终端：终端本来就是独立的会话管理，接口少，拆出去最容易。
2. 再考虑子代理：子代理一轮要读自己的聊天、拼请求、跑工具，内存占用大；拆出去后子代理崩了只丢这一个子代理，主聊天不受影响。

## 收益

- 堆上限按进程算：终端或子代理用的内存不再挤占聊天界面那一份。手机整体内存紧张时，系统仍可能回收后台进程，所以这不等于可用内存翻倍。
- 崩溃隔离：后台进程被杀或崩溃，聊天界面还在，可以提示「子代理/终端中断了」，由 Orbit 决定是否重跑。

## 代价与风险

- 进程间通信（AIDL、Messenger 或绑定服务）要重新设计，现在很多地方直接调用单例（`TerminalManager`、`CollaborationCoordinator`、`ChatHistoryManager`）。
- 状态同步：Room 数据库、DataStore、偏好设置要支持多进程访问（Room 需开 `enableMultiInstanceInvalidation`；现在的 DataStore 都是单进程实例，多进程读写同一文件要改用 `MultiProcessDataStoreFactory`（当前依赖 1.1.7 已带））。
- 两个进程都常驻时总内存更大，系统内存紧张时更容易被杀，需要前台服务保活。
- 改动面大，要分阶段做，每阶段单独审计和真机验证。

## 作用域（初步）

- `terminal` 模块：`TerminalManager`、`SessionManager`、终端前台服务
- 调用终端的工具（`TerminalTools.kt` 等）
- `app/src/main/java/com/ai/assistance/operit/core/agent/collaboration/`（第二阶段）
- `AndroidManifest.xml`（`android:process`）

## 状态

未开工。先观察「每轮少读整段历史」等优化上线后的崩溃频率，再决定是否启动。
