---
title: Orbit 对标 Muse 功能清单
fork: https://github.com/CATMIAOZHI/Operit
branch: personal/dev
status: in-progress
---

# Orbit 对标 Muse 功能清单

对照 Muse 完整系统提示词（`muse-orbit-reference/system-prompt.md`）里写到的功能，记录 Orbit 现在有什么、以后要做什么、哪些做不了。

## 规则

- Orbit 的系统提示词（`app/src/main/java/com/ai/assistance/operit/features/orbit/OrbitPromptDefaults.kt`）只写**已经能用**的功能。
- 还没做的功能只写在这份清单里，不写进提示词，免得 Orbit 去调不存在的工具或向用户承诺做不到的事。
- 某项功能做好后：
  1. 在提示词的中文版和英文版里同时补上它的用法；
  2. 把本清单里那一项移到「已有」，在后面写上 `[DONE]` 和提交号。

## 已有（已写进提示词）

| 功能 | Orbit 里的实现 |
| - | - |
| 人格和身份文件 | SOUL.md、IDENTITY.md，`orbit_soul` 读写，`orbit_set_name` 改名；Soul 只保留当前内容，已移除历史版本与恢复入口 [DONE] |
| 工作手册 | PROMPT.md，可在 Orbit 设置里查看和编辑 |
| 用户资料和长期笔记 | user.md、memory.md，`memory_review` 工具包 |
| user.md 查看编辑入口 | Orbit 详情页「身份」里的 USER 卡片，或提示词分层页点 user.md；用户保存走 saveUserEdit 并留审核记录 [DONE b541e2e25] |
| 记忆文件夹 | 像 Muse 一样只有 memory.md，没有记忆图谱；memory.md 和它的改动记录放在 `orbit/<UUID>/memory/`，技能放在 `orbit/<UUID>/skills/`，图谱工具对 Orbit 一律拒绝 [DONE] |
| 记忆隔离 | 每个 Orbit 只读写自己的记忆，用户要求时才读别处 |
| 找回聊天原话 | `memory_review` 工具包的 `history` |
| 技能按需加载 | `orbit_skills` 查目录，再加载正文 |
| 沉淀新技能 | `memory_review` 工具包的 `manage`（action=skill_create） |
| 提醒、每日、每周、每月、每年、间隔、接力任务 | `orbit_task`（ONCE / DAILY / WEEKLY / MONTHLY / YEARLY / INTERVAL / EVENT）[DONE 5414eec65] |
| 任务执行时限 | `orbit_task` 的 `timeout_minutes`（1–1440 分钟，默认 5，和 Muse 一样最多 24 小时；只对 `use_subagent=true` 的子代理任务生效，叫醒主聊天的任务用固定等待；后台任务都在 Operit 的保活服务里跑，没有系统 10 分钟上限；超过 8 分钟的任务走单独的队列，提醒不会被长任务耽误；夜间对齐复盘固定 2 小时，一次读完）[DONE edaf27ee7, ca6626aaf] |
| 网页变化监测 | `orbit_task` 的 `kind=URL_CHANGE` |
| 汇报方式 | `notify_policy`：有变化才说 / 每次都说 / 每日汇总 |
| 运行记录、暂停、取消、继续 | `orbit_task` 的 detail / pause / resume / cancel |
| 长期目标 | `orbit_goal` |
| 成果版本 | `orbit_artifact` |
| 子代理 | `spawn_agent`（v2 协作） |
| 待办清单 | `todowrite` 暂时停用，已有清单保留。开关为 `ChatTodoTool.ENABLED`。 |
| 浏览器和人工接管 | `browser_*` 工具 |
| 审批 | 固定「自动审核快速」权限，审批卡由系统弹出 |
| 头像和名字 | 头像用户可换（相册 / 角色卡 / 宠物），名字只能 Orbit 自己改 |
| 人物和群组笔记 | `orbit_file` 写 `memory/people/`、`memory/groups/`，应用自动维护 INDEX.md；详情页「身份 → 文件」可看可改 [DONE batch1] |
| 每日流水 | `orbit_file` 的 daily，后台任务结果自动记一行 [DONE batch1] |
| 经验本、主动消息偏好、时区、对齐总结、设备 | LESSONS.md、PROACTIVE_PREFERENCES.md（后台任务会读）、ALIGNMENT_SYNTHESIS.md、DEVICES.md（每次聊天带上，后台整理维护）[DONE batch1]；时区改记 user.md 和人物笔记，timezones.yaml 已退役 |
| 生成的文件 | `files/` 目录，构建页和文件页都能打开、分享、删除 [DONE batch1] |
| 回收站 | 已取消：删除就是永久删除，旧版本留下的回收站在启动时清掉 |
| 系统提示词副本 | `orbit_file` 的 prompt_copy，存 Orbit 部分的副本到 `files/` [DONE batch1] |
| 技能管理 | 详情页「技能与学习」里查看、编辑、删除 Orbit 自己的技能 [DONE] |
| 富格式成果 | `orbit_file` 的 export，把 `files/` 里的 Markdown 导出成网页、Word、PDF；import 把应用里别处的文件收进 `files/` [DONE batch2] |
| 多音色播客 / 语音消息 | `orbit_voice` 支持手机自带与云端语音（含 MiMo 音色设计/克隆与表演标签），微信式语音气泡可长按转文字，存在 `files/voice/` [DONE batch2，云端与语音条 3737f1c49 / 3036a681a / 4c003fced / bd5d1cda7] |
| Hook 轻量脚本 / 跨来源推送 | `orbit_task` 的 `kind=WATCH`：盯通知、短信、日历或 `files/hooks/` 里按哈希钉住的只读脚本，内容没变不叫醒 Orbit；缺权限时任务详情有「去打开权限」。新脚本默认停用，`dry_run` 试跑看输出，核对后 `resume` 启用，换脚本要重新试跑；每轮以 silent 或 wake 结束，silent 不叫醒、不触发后续任务 [DONE batch3a，试跑流程 batch8] |
| 主动消息逐条决定 | 每次后台运行都记下 `decision`（发 / 不发和理由），任务详情显示「为什么」；叫醒主聊天的普通任务也按那一回合记下开口 / 静默 / 未确认和理由 [DONE batch3a，主聊天任务 batch8] |
| 位置提醒 | `orbit_task` 的 `kind=GEOFENCE`：到家、离开公司这类到达 / 离开提醒，一次或每次；用系统定位（不依赖 GMS），双半径加约 60 秒确认防抖；缺后台定位权限时任务保留，详情页有「去打开权限」[DONE batch8，待 HyperOS 真机验证] |
| 后台并行浏览器 | 每个子代理有自己的浏览器页，最多同时 3 个任务、每个任务最多 2 页；每个任务一张卡片，可查看、接管、停止，结束自动回收，结果走子代理通道回到主聊天 [DONE batch8] |
| OAuth 登录卡 | `orbit_vault` 的 `request_oauth`：聊天里放登录卡，PKCE + 一次性 state，令牌加密存进保险箱，`http_request` 只发往登记主机并自动刷新；只支持公开客户端 [DONE batch8，待真实服务验证] |
| 从主聊天分出侧聊 | 长按消息「从这里分出侧聊」或 `orbit_chat` 的 fork；侧聊只记来源位置，按需带入最多 6 条原话，不复制历史；来源条点一下跳回原消息 [DONE batch8] |
| 保活引导和受阻提醒 | 起名之后 Orbit 用自己的口吻提一次后台保活；任务被系统拦下不再弹通知，用户回到 Operit 时给 Orbit 一条隐藏消息，由它按 PROACTIVE_PREFERENCES.md 决定说不说；`orbit_permission_card` 放保活权限卡（后台保活、忽略电池优化、以后别提醒），「别提醒」由 Orbit 写进偏好文件 [DONE batch8]；权限卡又加了发送通知、读取通知、短信、通讯录、日历、位置，能弹系统授权框的先弹，弹不了的跳设置页 [DONE] |
| 待审批 / 等待中的任务 | `orbit_task` 的 `pending`：等用户答复、等核实、失败后停下的任务 [DONE batch3a] |
| 目标简报和进展记录 | `orbit_goal_note`：log 记进展，后台「目标简报」任务每天早上给每个进行中的目标写一封简报，显示在目标页；没有进行中的目标时自动跳过 [DONE batch3b] |
| 后台自我提升 | 任务列表里的「夜间自我整理」：有新对话的夜里整理记忆、人物笔记、经验本、对齐总结，检查技能，合适时提点子；对话没变就不唤醒模型 [DONE batch3b] |
| 媒体库 | 构建页下方的媒体库：按图片、音频、文档筛选，图片有缩略图，长按置顶、分享、删除 [DONE batch3b] |
| 设备命令族 | `orbit_device`：describe 列出命令和授权情况，invoke 读通讯录、日历、短信、位置；没授权时当场弹框请用户批准 [DONE batch3b] |
| 数据导出 | 详情页「身份」里的「导出数据」：把 Orbit 文件夹、任务、目标、运行记录和聊天打成一个 zip 交给分享面板 [DONE batch3b] |
| 选项卡片、地图卡片 | 用现有 dynamic_ui 工具包：选项用按钮 + ai_submit 把选择交回，地点用 Map 标出；提示词写了用法 [DONE batch4] |
| 表情回应 | `orbit_react` 给用户最新的消息点一个表情，存在 `orbit/<UUID>/reactions.json`，显示在消息气泡右下角 [DONE batch4] |
| 侧聊 | 顶部右边的「聊天」按钮里新建、切换、重命名、删除侧聊；`orbit_chat` list / create / read；在侧聊里安排的任务结果回到那个侧聊，侧聊删掉后回到主聊天 [DONE batch4] |
| 起名卡片 | 新 Orbit 的主聊天前几轮，提示词里带一段「第一次相处」，让 Orbit 用 dynamic_ui 做起名和气质卡片，用户选好后 `orbit_set_name` 改名、写进 IDENTITY.md [DONE batch4] |
| 密码凭据保险箱 | `orbit_vault`：request_login / request_api_key 在聊天里放一张安全卡片并立即返回；用户点卡片在弹层里填，值直接加密存进保险箱，保存后隐藏通知 Orbit 接着做，关掉卡片什么都不发；Orbit 只看到网站和打码用户名；fill 只填进同站 https 网页，http_request 只发往登记的主机；设置「隐私与数据」里可查看、删除 [DONE batch5，卡片流程 batch7] |
| 发图片和文件 | `orbit_file` 的 send：把 `files/` 里的文件像真人一样发进聊天，图片点一下存相册，其他文件先在 Orbit 内展示文件页（名称、大小、分享、用别的应用打开）；Orbit 读图时的「已查看 N 张图像」在 Orbit 聊天里不显示 [DONE batch7，文件页 ae0e14f4f] |
| 「忘掉」 | 已简化：去掉 `orbit_forget` 专用流程。用户说忘掉某件事，Orbit 用平常改记忆、人物页、笔记的工具删掉相关条目，并告诉用户聊天里的原话还在、可自己删；`files/` 里的文档只列出来不改；批准删除记忆后，已结束的修改记录里也抹掉被删的那几行 |
| 记忆溯源 | `orbit_memory_origin`：说明一条记忆来自哪次聊天、什么时候、谁批准、替换了几行，不返回旧正文 [DONE batch5] |
| 发送前检查 | `orbit_presend_check`：对外发消息前核对草稿已定稿、没有密码和已忘内容、收件人明确、用户看过并同意 [DONE batch5] |
| 从别的 AI 导入记忆 | 设置「隐私与数据」→ 复制提示词给别的 AI，粘贴回答后交给 Orbit 整理进记忆 [DONE batch5] |
| 自己申请工具包和模型 | `orbit_packages` 的 request_import 一次申请导入多个主程序包或文件夹里的包，`orbit_models` 的 request_create 申请新建模型配置；都弹批准卡片，用户同意后 App 直接执行并把结果隐藏通知给 Orbit；模型密钥在卡片里填。包要的 API 密钥用 `orbit_vault` 的 request_api_key + package_name 存进保险箱，只给该包运行时读；codex_draw 用 request_chatgpt_login 放 ChatGPT 登录卡 [DONE] |
| 分享到 Operit | 从别的 App 分享文字或文件时可选「发给 Orbit」，文件存进 `files/shared/`；Orbit 通知点开直接进 Orbit 聊天 [DONE batch5] |
| 消息频道（微信） | 对应 Muse 的 WhatsApp：设置「消息频道 → 微信」扫码连一个专属微信机器人；在抽屉里单独成只读「频道」，屏蔽直接发消息与表情回应，回复请回微信，Orbit 在那里说的话、图片和文件自动发回微信，分段逐条发；只收绑定用户的消息，读不到其他微信聊天；`orbit_channel` 查看状态；微信太久没互动时消息先存着，用户下次说话后补发 [DONE 7d322e6f8，频道只读 06b3dcedf] |
| 专项技能 | 预装 10 个技能（替用户发消息、约时间、管理邮件、购物、机票、酒店、出行交通、语音消息、目标引导七类、行程规划），按 Operit 真实工具改写，付款一律交给用户；整个技能目录（含参考文件）一起装；新版本只更新没被改过的文件，用户改过的保留，删掉的文件和技能不装回 [DONE batch5，补充包 4] |
| 后台任务输出契约 | 按补充包 4 的投递枚举和可观测结构：主动消息五种呈现格式、拒绝过的提议不再提、不写内部 id；夜间复盘 `PROGRESSION_HISTORY.yaml` 用 `outcomes`，对齐总结只写相处方式；点子带三项评分（可行性 / 个人契合 / 新颖度）、理由和来源，过往点子标明下架原因；人物与圈子只为用户明确提到的建档 [DONE 补充包 4] |
| Tracking / Feed / Ideas | Tracking 跟踪预订、快递、承诺并显示在目标页；Feed 后台生成短文章信息流；Ideas 主动提议卡片（点开始可引用原提议）[DONE 25d778e8c，c36db1978] |
| 单 Orbit 与每周额度 | 只能有 1 个 Orbit（新建前先删旧的）；每周额度支持按花费（美元）或按 token 统计与限制 [DONE 0e87fec13，8757f81b2] |
| 连接器（Gmail / Outlook） | 本地直连 Google 与 Microsoft 官方接口，支持邮件、日历、通讯录、多账号；按连接器拆分独立工具包，支持连接器搜索、聊天内连接卡片，登录可选内置或系统浏览器并在成功后自动通知 Orbit [DONE 3ac26674e，00955a4fe，6b47d34a3，fc2f3806c，64a33b630] |
| 安卓 16 实时更新（灵动岛） | Orbit 后台执行任务或等待用户接手时通过系统实时更新通知展示状态 [DONE 370dc7752] |
| 崩溃续接与日志暂存 | 崩溃日志本地暂存 7 天并随应用日志导出，重启进入 Orbit 后通知其检查中断的子代理与终端任务；开发者模式下近满堆时自动保存内存快照 [DONE 8589b35e9，70379496b，998e05143] |
| 每日更新检查 | 可开关的每日检查更新，有新版本时每天通知 Orbit 一次 [DONE e4289368d] |

## 部分有，需要接进 Orbit

- [ ] 深度研究（Muse 的 `browser.deep_research`）——暂不做
- [ ] 图片生成工具接进 Orbit（已有 `features/draw/CodexDrawBridge.kt`）——暂缓

## 还没做，可以做

- [ ] 文件分享链接：上传文件生成有效期链接——不做
- [ ] Tailscale 等内网设备连接——暂缓

## 做不了（及原因）

| 功能 | 原因 |
| - | - |
| 支付、钱包、退款 | 需要支付牌照和支付平台商户接入，个人 App 接不了 |
| 订阅、邀请返利 | 依赖 Muse 的账号和计费后台，Operit 没有 |
| WhatsApp 等海外官方消息渠道 | 需要平台官方商业接口和审核；国内用微信频道代替（见「已有」） |
| 7×24 云端常驻（systemd 服务） | Orbit 跑在手机上，会被系统回收、断网、关机 |
| 视频生成 | 需要云端视频模型服务 |
| 实时语音通话 | 需要实时语音模型和通话后台 |
| HomeKit、健康数据、Home Link、Mac 配对 | 依赖苹果生态或 Muse 自家硬件 |
| 锁价、预订占位（holds） | 依赖 Muse 和商家的合作接口 |

## 参考资料

参考包都由用户从 Muse 导出：

- `muse-orbit-reference.zip`：完整系统提示词 `system-prompt.md`、导读和 `docs/` 下 29 份子系统文档。
- `muse-orbit-reference-supplement.zip`：工具参数、技能原文、运行时文件样例、记忆库和调度结构、实战案例。
- `muse-orbit-reference-supplement2.zip`：对齐系统（夜间复盘流程、ALIGNMENT_SYNTHESIS 章节、ALIGNMENT_STATE 结构）、主动推送管线、上下文压缩、客户端呈现协议（分段、表情回传、安全卡片）。
- `muse-orbit-reference-supplement3.zip`：一次主动推送的完整实战案例。
- `muse-orbit-reference-supplement4.zip`：技能附属文件、goals 和 trip-planning 等技能全文、主动推送投递枚举、五个后台任务的可观测结构（没有后台提示词原文）。

做某一项之前，先读对应资料：

| 待办 | 补充包里的资料 | 要点 |
| - | - | - |
| Hook、更多定时方式、任务时限 | `tools/10`、`22-调度数据结构.md` | 时间触发和条件触发分开；hook 脚本每轮只能以一个 `silent` 或 `wake` 结束，新 hook 默认停用，试跑通过再启用 |
| Tracking、目标简报 | `tools/11` | Tracking 是「替用户扛的事」，目标是「用户自己的目标」，两者分开；只有进行中和已完成两种状态 |
| 主动消息偏好、主动消息逐条决定 | `tools/11`、`runtime-samples/20` | 偏好文件分「要说 / 别说 / 什么时间 / 怎么说」四块；默认不打扰 |
| 侧聊、聊天渠道 | `tools/12`、`23-聊天渠道.md` | 侧聊是和用户的一对一聊天；定时结果回到创建它的那个聊天 |
| 设备命令族 | `tools/12`、`24-设备命令.md`、`skills/device-data` | 先列设备、再查命令、再调用，命令表不写死；没授权的命令在调用时弹框让用户批准；离线读缓存必须告诉用户是缓存 |
| 密码凭据保险箱 | `tools/12`、`skills/00-凭证注入模式.md` | 录入卡片直接把值存进保险箱，助手只看到站点和字段名；脚本拿不到明文，只能向白名单主机发带凭证的请求 |
| 富格式成果、动态 UI 卡片 | `tools/13` | 成果创建时就定好归属，之后不搬；改成果时传用户原话 |
| Feed | `31-Feed提示词与unit结构.md` | Feed 只由一段文字提示词决定；每条内容必须写一句「为什么给你看」 |
| Ideas、图片生成、起名卡片 | `tools/13` | 回收站和「忘掉」专用流程已取消，见上表 |
| 人物和群组记忆、每日流水日志 | `21-记忆库结构.md` | 人物页只记用户亲口说的关系；按需读取，不整个塞进提示词 |
| 经验本、对齐总结、用户资料格式 | `runtime-samples/20` | USER 的固定三项是名字、称呼、时区 |
| 专项技能 | `skills/*`、`skills/muse_db/references` | 可改写成 Orbit 技能包 |
| 定时任务写法 | `cases/30-实战案例全文.md` | 用水位文件去重，无新增就静默；对外发帖只由主代理统一发，子代理只起草 |

## 还缺的参考资料

补充包 4 已补齐技能附属文件和未打包的技能。flight-booking 的 `browser-booking.md`、`checkout.md` 和 shopping 的 `marketplace.md` 实际不存在，不要按名字凭空写。
不打算做的：本地播客（generate_podcast）、二手交易（marketplaces）、穿戴通信（wearables-comms）；「接入新服务」（custom-connector-setup）放到最后。
还缺、而且导不出来的：后台任务的提示词原文（夜间复盘、对齐总结、人物关系整理、点子生成、主动消息准备）。它们是服务端任务定义，现在的提示词按补充包 2、3 的流程和补充包 4 的输出结构自己写；以后能导出时再对照。
