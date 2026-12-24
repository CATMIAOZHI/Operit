package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.features.orbit.*
import org.json.JSONArray
import org.json.JSONObject

internal object OrbitTaskTools {
    const val NAME = "orbit_task"
    val prompt = ToolPrompt(
        name = NAME,
        description = "安排当前 Orbit 以后继续处理的事情。到点时默认在安排它的聊天里叫醒你本人处理；也可以交给后台子代理做完再把结果交回给你。可暂停、取消、查询执行记录或根据用户答复继续。",
        parametersStructured = listOf(
            ToolParameterSchema("action", description = "create/list/detail/update/pause/resume/cancel/run/dry_run/pending（列出在等用户答复、等核实、或最近一次运行失败的任务；waiting_for 是在等什么或失败原因，unverified_actions 是还没核实结果的操作）" +
                "/runs（后台子代理的运行记录，从新到旧；填 task_id 只看那个任务）/run_detail（一次运行的来龙去脉：怎么开始的、当时的说明、它和它派的子代理做了什么、交回了什么；要 run_id）/message（给正在跑的后台运行带话；要 message，加 run_id 或 task_id）"),
            ToolParameterSchema("kind", description = "ASSIST（默认；填了 watch 或 script 时默认 WATCH）：使用现有工具推进事情；URL_CHANGE：网页变化预检查；WATCH：盯通知、短信、日历、阅读或脚本；GEOFENCE：进入/离开地点时唤醒，需 location", required = false),
            ToolParameterSchema("location", description = "GEOFENCE 地点 JSON：{\"name\":\"家\",\"latitude\":31.2,\"longitude\":121.4,\"radius\":200,\"transition\":\"ENTER\"}。坐标用 WGS84，不直接用地图 GCJ02/BD09。或用 {\"name\":\"家\",\"current\":true,\"radius\":200,\"transition\":\"EXIT\"} 取当前位置。radius 100-10000米，默认200；ENTER进入/EXIT离开。ONCE一次（默认）/INTERVAL每次，不填 run_at；update 传完整 location。创建或恢复时人已在地点内只算起点，不算到达。后台监测需要精准位置和始终允许定位", required = false),
            ToolParameterSchema("watch", description = "WATCH 必填：notifications（建任务以后、每次上次检查以后新来的通知，用户已经划掉的也算；没有新的不叫醒你，notify_policy=ALWAYS 时除外）或 notifications:包名,包名（包名不确定先用 orbit_device notifications.apps 查），后面可加 ?match=词 只看含这些词的（空格=都要有，|=任一个，如 notifications:com.tencent.mm?match=快递|取件码），&skip=词 去掉含其中任一个词的（只用 skip 时写 ?skip=广告|推广）；只有命中的通知会交给你，只盯某件事时尽量加 match；sms 或 sms:发件人；calendar 或 calendar:天数（1-30，默认7）；reading（跟着正开着的书）或 reading@ 接 orbit_reading where/books 返回的 book_id 原样照抄（只管这一本，同时读几本就每本一个，如 reading@https://www.example.com/book/123）；章数写在 @ 前，如 reading:30 或 reading:30@https://www.example.com/book/123（阅读 App 伴读，默认提前准备 20 章段评，少于一半时叫醒你补满，2-50，见 docs/reading.md）；script（同时填 script）", required = false),
            ToolParameterSchema("script", description = "watch=script 时脚本全文，最多8000字符，语言看 language。没有系统沙箱：只读，不改文件、不下单、不上传私人数据，密码和密钥不写进脚本（用 vault_proxy/vault_env）。" +
                "sh：在手机 shell 跑，沿用 Orbit 当前的 shell 权限（含 root/Shizuku），25秒超时；每轮以 silent \"理由\" '{\"数据\":1}' 或 wake \"理由\" '{}' 结束。" +
                "python：在本机 Ubuntu 终端用 python3 跑（要先装终端），60秒超时；每轮调用 silent(\"理由\", {\"数据\": 1}) 或 wake(\"理由\", {})，第二个参数是 dict 或 JSON 字符串。" +
                "函数已注入，调用后立即结束。silent 不叫醒 Orbit；wake 把理由和 JSON 对象交给 Orbit。输出最多20000字符，JSON最多8000字符。" +
                "新建/换脚本后暂停，先 dry_run 看输出，核对通过再 resume；试跑时环境变量 HATCH_HOOK_DRY_RUN=1，不叫醒 Orbit", required = false),
            ToolParameterSchema("language", description = "script 的语言：sh 或 python；create 不填为 sh，update 不填沿用原来的", required = false),
            ToolParameterSchema("vault_proxy", description = "可选，脚本要调用的保险箱 API 密钥 credential_id，逗号分隔，最多8个。脚本拿到替身值 \$ORBIT_VAULT_<大写编号>，以及代理地址 \$ORBIT_VAULT_PROXY（后面接 域名/路径，如 \$ORBIT_VAULT_PROXY+api.example.com/v1/x）；把替身值放在密钥原本的位置，代理换成真值转发，只能发往这把密钥允许的网站。不用用户批准。update 时不传就沿用原来的，传 none 去掉；改了它脚本也会暂停，要重新 dry_run 再 resume", required = false),
            ToolParameterSchema("vault_env", description = "可选，只有 language=python 能用：要直接拿到真值的保险箱 credential_id（比如签名要用密钥本身），逗号分隔，最多8个；条目必须已允许在终端使用。真值在环境变量里（变量名同 orbit_vault env 的 env_name），输出里会被打码。需要用户在批准卡上同意（这把密钥设了始终允许就不用），没同意前 dry_run 会失败。能用 vault_proxy 就别用这个。update 时不传就沿用原来的，传 none 去掉；改了它脚本也会暂停，要重新 dry_run 再 resume", required = false),
            ToolParameterSchema("schedule_mode", description = "ONCE 一次执行（ASSIST默认，配 run_at 即日程提醒）；DAILY 每天；WEEKLY 每周；MONTHLY 每月；YEARLY 每年（这四种在 daily_time 执行）；INTERVAL 每隔 interval_minutes 执行（网页监控默认）；EVENT 指定任务成功后执行。update 时也能改，但只能在 INTERVAL/DAILY/WEEKLY/MONTHLY/YEARLY 之间改", required = false),
            ToolParameterSchema("run_at", description = "ONCE 的执行时间，本地时间 yyyy-MM-dd HH:mm；不填则立即执行。到点时你会被唤醒处理并提醒用户", required = false),
            ToolParameterSchema("daily_time", description = "DAILY/WEEKLY/MONTHLY/YEARLY 必填：执行的本地时间 HH:mm", required = false),
            ToolParameterSchema("repeat_on", description = "WEEKLY/MONTHLY/YEARLY 必填。WEEKLY：星期几，逗号分隔，1=周一…7=周日，如 1,3,5；MONTHLY：每月几号 1-31，如 15（小月取最后一天）；YEARLY：月-日，如 12-03（2月29日在平年取2月28日）", required = false),
            ToolParameterSchema("goal_id", description = "可选，orbit_goal 返回的当前 Orbit 目标编号", required = false),
            ToolParameterSchema("trigger_task_id", description = "EVENT 必填：成功后触发本任务的同 Orbit 任务编号", required = false),
            ToolParameterSchema("source_artifact_version_id", description = "可选，继续修改的成果版本编号，由 orbit_artifact 获取", required = false),
            ToolParameterSchema("task_id", description = "list 返回的 task_id；detail/update/pause/resume/cancel/run/dry_run 必填", required = false),
            ToolParameterSchema("cursor", description = "list/pending/runs 翻页：上次返回的 next_cursor；不填从头看", required = false),
            ToolParameterSchema("run_id", description = "run_detail 必填，message 可用：runs 返回的 run_id", required = false),
            ToolParameterSchema("message", description = "message 必填：要告诉后台运行的话，如补充要求、改方向，最多4000字符", required = false),
            ToolParameterSchema("user_note", description = "resume：用户对待办问题的答复，最多4000字符；仅转达实际答复，不代替用户授权", required = false),
            ToolParameterSchema("request_id", description = "resume 等用户回复的任务时必填：pending 给的 request_id；任务已经不在等这个问题就不会动它", required = false),
            ToolParameterSchema("title", description = "create 必填、update 可改：任务名称，最多80字符", required = false),
            ToolParameterSchema("instruction", description = "create 必填、update 可改：要做什么、关注什么变化、怎么汇报，最多4000字符", required = false),
            ToolParameterSchema("instruction_old", description = "update 时只改说明的一段：要换掉的原文，一字不差（含空格换行），在说明里只能出现一次；先 detail 看原文。配 instruction_new，不和 instruction 同传", required = false),
            ToolParameterSchema("instruction_new", description = "换上的新文字；空字符串表示删掉 instruction_old 那段", required = false),
            ToolParameterSchema("script_old", description = "update 时只改脚本的一段：要换掉的原文，规则同 instruction_old（detail 里有脚本全文）。配 script_new，不和 script 同传。改完同样暂停，要重新 dry_run 再 resume", required = false),
            ToolParameterSchema("script_new", description = "换上的新脚本文字；空字符串表示删掉 script_old 那段", required = false),
            ToolParameterSchema("url", description = "URL_CHANGE 的 http(s) 网页（create 填，update 可改），不带账号密码；仅执行 GET", required = false),
            ToolParameterSchema("interval_minutes", "integer", "检查间隔，15到10080分钟，默认60", false),
            ToolParameterSchema("notify_policy", description = "CHANGES 仅有价值变化时通知，ALWAYS 每次汇报，DIGEST 每日汇总有价值的结果", required = false),
            ToolParameterSchema("use_subagent", "boolean", "可选，默认 false：到点在聊天里叫醒你本人处理（提醒、问候、几步就能做完的事）。true：到点由后台子代理去做，做完把结果交回给你，再由你决定怎么告诉用户；适合步骤多、耗时长、不需要聊天上下文的活（如批量审查、长时间整理）", false),
            ToolParameterSchema("model", description = "只对 use_subagent=true 的后台任务有用：main 主模型、assistant 辅助模型、default 默认（辅助模型）；用户指定了就按用户的。在聊天里叫醒你的任务用那个聊天当前选的模型，不填这项（填了也不用）。create 不填用 default；update 不填保留。设了或改了以后，按返回的 effective_model 告诉用户实际用的模型；有 model_error 就请用户到设置→模型重新选。Only for use_subagent=true background runs: main/assistant/default (assistant); the user's choice comes first. Tasks that wake you in a chat use that chat's current model and ignore this. After setting it, tell the user the actual model from the returned effective_model; on model_error ask them to choose again in Settings → Models.", required = false),
            ToolParameterSchema("timeout_minutes", "integer", "use_subagent=true 时子代理单次运行时限，1到1440分钟（最多24小时），不填默认60分钟；超时会停下并暂停任务（夜间对齐复盘固定120分钟，超时会保留进度、下次接着读）", false),
            ToolParameterSchema("chat_id", description = "可选：任务在哪个聊天叫醒你、结果发到哪个聊天，用 orbit_chat list 的 chat_id（主聊天或没归档的侧聊；weixin=true 的微信频道不能指定或移入）。create 不填就用安排它的聊天（在微信频道里安排的也回到微信频道；在后台任务里安排的，跟那个任务用同一个聊天；都对不上就用主聊天）。后台任务里没有 orbit_chat，就不填或用已知的 chat_id；update 时 chat_id 要单独一次（只带 action、task_id、chat_id），把任务移过去：以后它的消息和还没发出的结果都发到新聊天，已经开始的那一次可能在原聊天收尾。在等用户回复的任务也能移。「动态更新」「每日点子」等你自己的后台任务不能移", required = false),
        ),
        details = "根据用户交代的目标安排后续工作。用户说“某天几点提醒我”用 ONCE+run_at+notify_policy=ALWAYS；" +
            "update 只改传入的字段（title、instruction、url、watch/script、schedule_mode、run_at、daily_time、repeat_on、interval_minutes、notify_policy、timeout_minutes、use_subagent、model、chat_id），没传的保持不变。" +
            "只改说明或脚本的一小段时用 instruction_old/instruction_new 或 script_old/script_new，像 edit_file 一样换掉那段，不用整篇重写。" +
            "model 只给后台任务（use_subagent=true）指定主模型或辅助模型，不填写内部配置编号；返回 model 是保存的选择（在聊天里执行的任务是 chat，表示用那个聊天当前的模型），effective_model 是实际角色、配置名和模型名，model_error 表示需用户到设置→模型重新选择。" +
            "改了时间（schedule_mode、run_at、daily_time、repeat_on、interval_minutes）或网页会重算下次运行，只改 title、notify_policy 等不动下次时间；改了说明、网页/脚本/地点、时间或执行方式会停掉正在进行的这次运行（没做完的结果作废）；只改 title、notify_policy、model、timeout_minutes 不会停掉。" +
            "改动类操作会返回任务现在的样子、changed（有没有变）和 changed_fields（变了哪些），next_run 是下次执行的本地时间（timezone 是时区，停了的任务为 null）。run 只是排队，结果做完才回来。" +
            "list 和 pending 按创建时间从新到旧分页（list 每页最多 $LIST_PAGE 项，pending 最多 $PENDING_PAGE 项，太长时更少）；next_cursor 不为空就用 cursor 接着看，要处理全部任务时先看完所有页。" +
            "每个 Orbit 最多同时 ${OrbitTaskRepository.MAX_RUNNING_TASKS} 个进行中的任务（运行中、等用户答复、等核实），暂停的不算；list 的 running 是现在的数量。" +
            "满了时，会让进行中变多的普通新建或恢复会被拒绝（新建暂停的脚本任务、你自己的内置任务不受影响），要先暂停或取消，降到 ${OrbitTaskRepository.MAX_RUNNING_TASKS} 以下。" +
            "list 里的 instruction、last_observation 只给前200字，要全文用 detail。" +
            "“每天几点”用 DAILY+daily_time；“每周几几点”用 WEEKLY+repeat_on+daily_time；“每月几号”用 MONTHLY+repeat_on+daily_time；" +
            "“每年几月几号”（生日、纪念日、续费）用 YEARLY+repeat_on+daily_time；周期提醒同样配 notify_policy=ALWAYS；" +
            "“每隔几小时”用 INTERVAL。手机关机/强停/断网时不能承诺准点。" +
            "到点时默认在安排它的聊天里给你一条隐藏的“到点了”消息，你带着完整的聊天上下文自己处理，用户只看到你说的话；提醒就直接用自己的话提醒，不需要额外设置。" +
            "只有活很重、很长时才设 use_subagent=true：子代理在后台做（默认最多60分钟，按需调整 timeout_minutes，最多1440分钟），结果交回给你后再由你告诉用户。" +
            "子代理与主聊天使用相同的现有工具和快速审核；需要技能或工具包时按需发现和加载。" +
            "「动态更新」（每12小时写一条动态）和「每日点子」（每天上午9点想点子）是你自己的后台任务，动态页和点子页靠它们更新：" +
            "只能 pause/resume/run 或用 update 改时间（schedule_mode、interval_minutes、daily_time、repeat_on）和 model，不能 cancel，也不能改标题、内容或执行方式。" +
            "用户说“点子多一点/少一点”“动态更勤/更少”时就改它们的时间，比如点子改成 INTERVAL+interval_minutes=720 就是一天两次。" +
            "任务停下等用户时，App 会用你的名义把它的问题发到聊天里，开头写着任务名。用户在聊天里回答后，先用 pending 找到对应的任务：" +
            "用户引用了那条消息时，按引用的 timestamp 对 asked_message_timestamp；没引用就按任务名和问题对。能唯一对上才调用 resume，带上它的 request_id 并转达 user_note；" +
            "对不上、或有几个任务都可能，就先问用户是在答哪一个。check_first=verify 要用户先到任务详情核对操作结果，check_first=open_page 要用户在任务详情里打开页面处理，这两种都不能直接 resume。" +
            "中断过的操作先看 detail 核实，不能盲目重做。" +
            "子代理的工具过程保存在执行记录，它的结果先交给你，由你在任务现在所在的聊天（默认是安排它的聊天，可用 chat_id 换）里告诉用户。" +
            "用户问后台做了什么、为什么这么做，先用 runs 找到那次运行，再用 run_detail 看它真正做过的事，不要凭结果猜。" +
            "后台还在跑时用户补充或改主意，用 message 带话给它，不用取消重来；它看完在结果里回答，不会直接回话。" +
            "用户说“有某某消息/短信/日程变化就告诉我”时用 WATCH+INTERVAL+notify_policy=CHANGES，间隔按急不急定（最少15分钟）。" +
            "通知、短信、日历需要用户在系统设置里给 Orbit 对应权限，没给时任务会记下原因并提醒用户一次。" +
            "现成来源不够时写一个只读的小脚本（比如 GET 公开接口、看文件），sh 或 python 都行，每轮用 silent 或 wake 给出理由和 JSON 对象。" +
            "要用保险箱里的密钥时，调接口用 vault_proxy（替身值+代理，不用用户批准）；只有签名这类必须拿真值的才用 vault_env（仅 python，要用户批准）。" +
            "脚本新建后默认暂停；先 dry_run，核对返回的 outcome、reason、payload 和 output，再明确 resume 启用。修改脚本后也要重走这两步。通知/短信/日历不用试跑。" +
            "读短信、通知必须是用户明确要求的；汇报时只说和任务有关的内容，不要照抄无关的私密消息。" +
            "用户问“还有什么在等我”时用 pending。",
    )

    fun execute(context: Context, tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext {
        val runtime = ToolExecutionManager.currentToolRuntimeContext()
        val orbit = OrbitMemoryScope.owner(context, runtime?.callerChatId) ?: error("This tool requires an Orbit chat")
        var attachCard = false
        suspend fun onTaskSaved(id: String, title: String) {
            attachCard = !OrbitTaskRunner.postTaskCard(context, runtime?.callerChatId, id, title)
        }
        val repository = OrbitTaskRepository(context, ::onTaskSaved)
        val raw = tool.parameters.associate { it.name to it.value }
        val action = raw["action"]?.trim()?.takeIf { it.isNotEmpty() } ?: error("Missing action; use one of ${ACTIONS.joinToString("/")}")
        require(action in ACTIONS) { "Unknown action \"$action\"; use one of ${ACTIONS.joinToString("/")}" }
        // For create, an optional field sent empty counts as left out (update sorts its own fields).
        val arguments = if (action == "create") raw.filterValues { it.isNotBlank() } else raw
        val payload = when (action) {
            in OrbitTaskRunTools.ACTIONS ->
                OrbitTaskRunTools.execute(context, orbit, repository, action, arguments, runtime?.callerChatId)
            "create" -> {
                // watch or script without kind would otherwise quietly become a one-off ASSIST task.
                val kind = arguments["kind"]
                    ?: if (!arguments["watch"].isNullOrBlank() || !arguments["script"].isNullOrBlank()) OrbitWatchSources.KIND else "ASSIST"
                val mode = arguments["schedule_mode"] ?: if (kind in setOf("ASSIST", OrbitGeofence.KIND)) "ONCE" else "INTERVAL"
                val runAt = arguments["run_at"]?.takeIf { it.isNotBlank() }?.let(::parseRunAt)
                val calendar = mode in OrbitCalendarSchedule.modes
                val requestId = runtime?.callId ?: java.util.UUID.randomUUID().toString()
                val source = if (kind == OrbitGeofence.KIND) {
                    OrbitGeofence.source(context, arguments["location"] ?: error("GEOFENCE needs location"))
                } else if (kind == OrbitWatchSources.KIND) {
                    watchSource(context, orbit.id, arguments, arguments["title"].orEmpty(), requestId)
                } else arguments["url"].orEmpty()
                // Made in a side chat: its reports go back to that side chat, like Muse. Made by a
                // running task: its reports go where that task reports. A chat named here is always checked.
                val namedChat = arguments["chat_id"]?.trim()?.takeIf { it.isNotEmpty() }
                json(repository.create(orbit,
                arguments["title"] ?: error("create needs title (at most 80 characters)"),
                arguments["instruction"] ?: error("create needs instruction: what the task should do each run"),
                source, parseInterval(arguments["interval_minutes"]) ?: 60,
                // A reminder exists to reach the user, so it always reports unless told otherwise.
                arguments["notify_policy"] ?: if (runAt != null || calendar || kind == OrbitGeofence.KIND) "ALWAYS" else "CHANGES",
                requestId, kind,
                mode,
                arguments["goal_id"].orEmpty(), arguments["trigger_task_id"].orEmpty(), arguments["source_artifact_version_id"].orEmpty(),
                runAt = runAt,
                dailyMinute = arguments["daily_time"]?.takeIf { it.isNotBlank() }?.let(::parseDailyTime)
                    ?: if (mode == "DAILY" || calendar) error("$mode needs daily_time (HH:mm)") else 0,
                calendarRule = arguments["repeat_on"].orEmpty(),
                timeoutMinutes = parseTimeout(arguments["timeout_minutes"]) ?: 0,
                useSubagent = parseFlag(arguments["use_subagent"]) ?: false,
                // Only a background run has a model of its own; one woken in a chat uses the chat's.
                modelRole = arguments["model"]?.takeIf { parseFlag(arguments["use_subagent"]) == true }
                    ?.let(OrbitModels::checkedRole) ?: OrbitModels.DEFAULT,
                chatId = namedChat ?: reportChatId(context, orbit, runtime?.callerChatId),
                chosenChat = namedChat != null), context).apply {
                    if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled() ||
                        !OrbitDelivery.channelOn(context)) {
                        put("notification_permission", false)
                        put("notification_note", "The task was saved, but system notifications are disabled. " +
                            "Tell the user and call orbit_permission_card permission=notify so they can enable them. " +
                            "Do not promise a system reminder until notifications are enabled.")
                    }
                    if (!orbit.messageNotifications) {
                        put("orbit_notifications_enabled", false)
                        put("orbit_notification_note", "The task was saved, but this Orbit's message notifications are off. " +
                            "Results will stay in the chat; tell the user before promising a system reminder.")
                    }
                    if (kind == OrbitWatchSources.KIND && OrbitWatchSources.isScript(source)) {
                        put("next", "Created paused. Call dry_run with task_id, inspect the output, then call resume only if the read-only check is correct.")
                        repository.dao.task(getString("task_id"))?.let { askVault(context, orbit, it, this) }
                    }
                }
            }
            // A list is for finding a task; detail reads one in full. Pages follow the creation order, newest
            // first, which a change of state never moves, so following next_cursor neither skips nor repeats.
            "list" -> {
                val page = JSONArray()
                val next = fillPage(repository.dao, orbit.id, arguments["cursor"], LIST_PAGE, page) { summary(it, context) }
                // The cursor comes before the tasks, so it survives even if the end is ever cut.
                JSONObject().put("timezone", zone()).put("total", repository.dao.taskCount(orbit.id))
                    .put("running", repository.dao.runningTaskCount(orbit.id))
                    .put("running_limit", OrbitTaskRepository.MAX_RUNNING_TASKS)
                    .put("next_cursor", next ?: JSONObject.NULL).put("tasks", page)
                    .put("note", "instruction and last_observation are cut to $EXCERPT characters here; detail gives them in full")
            }
            "pending" -> {
                val page = JSONArray()
                val next = fillPage(repository.dao, orbit.id, arguments["cursor"], PENDING_PAGE, page) { task ->
                if (task.state == "CANCELLED") return@fillPage null
                val last = repository.dao.latestRun(task.id)
                val locationProblem = if (task.kind == OrbitGeofence.KIND) OrbitGeofence.status(context, task) else null
                // Waiting for the user, waiting to be checked, or failing (stopped, skipped this time, still retrying,
                // or handed to you in the chat where your reply failed).
                val chatFailed = last != null && com.ai.assistance.operit.features.orbit.OrbitChatDecision.failed(last.decision)
                val waiting = task.state != "CANCELLED" && (task.state in setOf("WAITING_USER", "VERIFY") ||
                    (task.state in setOf("PAUSED", "ACTIVE") && last?.state in setOf("FAILED", "INTERRUPTED")) ||
                    chatFailed || locationProblem != null)
                if (!waiting) null else summary(task, context).put("waiting_for", locationProblem
                    ?: last?.error?.takeIf { it.isNotBlank() }?.let { com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(context, it) }
                    ?: if (chatFailed) "The last run was handed to you in the chat, but the model failed while replying, so it did not get done." else "")
                    .put("unverified_actions", JSONArray(repository.dao.unresolvedActions(task.id).map { it.summary }))
                    .apply {
                        if (task.state !in setOf("WAITING_USER", "VERIFY") || last?.state != "WAITING_USER") return@apply
                        put("request_id", last.id)
                        // The message that asked the user, to match a reply that quotes it.
                        repository.dao.delivery(last.id)?.takeIf { it.messageTimestamp != null }?.let {
                            put("asked_in_chat", it.chatId).put("asked_message_timestamp", it.messageTimestamp)
                        }
                        when {
                            task.state == "VERIFY" -> put("check_first", "verify")
                            !repository.dao.input(task.id)?.requestedUrl.isNullOrBlank() -> put("check_first", "open_page")
                        }
                    }
                }
                JSONObject().put("next_cursor", next ?: JSONObject.NULL).put("tasks", page)
            }
            else -> {
                val id = arguments["task_id"]?.trim()?.takeIf { it.isNotEmpty() } ?: error("$action needs task_id; get it from list")
                val task = repository.dao.task(id)?.takeIf { it.orbitId == orbit.id }
                    ?: error("No task with task_id \"$id\"; call orbit_task with action=list to find it")
                // Every change answers with the task as it is now and what really moved; applied=false
                // means the change could not be saved (the task changed meanwhile).
                suspend fun after(applied: Boolean, force: Boolean = false, extra: suspend JSONObject.() -> Unit = {}): JSONObject {
                    val now = repository.dao.task(id) ?: task
                    val fields = changedFields(task, now)
                    return json(now, context).put("instruction", OrbitRoutines.runningInstruction(context, now)).put("applied", applied).put("changed", force || fields.isNotEmpty())
                        .put("changed_fields", JSONArray(fields)).put("timezone", zone())
                        .apply { if (!applied) put("note", "Nothing was saved because the task changed meanwhile; call detail and try again.") }
                        .apply { if (applied && !force && fields.isEmpty()) put("note", "The task was already like this; nothing changed.") }
                        .apply {
                            if (OrbitHookChecks.needed(now)) {
                                val intact = OrbitHookChecks.intact(context, now)
                                val passed = intact && OrbitHookChecks.passed(context, now)
                                put("dry_run_passed", passed)
                                if (applied && now.state == "PAUSED") put("next", when {
                                    !intact -> "The hook file was changed after it was pinned, so it will not run. " +
                                        "Update the task with the full script to pin the new text (language and vault keys stay unless given), then dry_run."
                                    passed -> "The pinned script passed dry_run. Review its output, then explicitly resume to enable."
                                    else -> "The script is paused. Call dry_run, inspect the output, then resume if correct."
                                })
                            }
                        }
                        .also { it.extra() }
                }
                when (action) {
                    "dry_run" -> {
                        // Real values the user has not allowed yet: the card (again) instead of a run that would fail.
                        val card = JSONObject()
                        if (OrbitHookChecks.needed(task)) askVault(context, orbit, task, card)
                        if (card.has(OrbitChatCards.KEY)) after(true) {
                            put("dry_run_passed", false)
                            card.keys().forEach { put(it, card.get(it)) }
                        } else {
                            val result = repository.dryRun(task)
                            after(true) {
                                put("orbit_woken", false)
                                put("outcome", result.outcome).put("reason", result.reason)
                                put("payload", JSONObject(result.payload)).put("output", result.output)
                                put("note", "The script ran once with HATCH_HOOK_DRY_RUN=1" +
                                    (if (OrbitWatchSources.hook(task.source)?.python == true) " in the Ubuntu terminal"
                                    else " using the configured shell identity") + ". It is still paused.")
                                // Changed while it ran: the answer above already says so.
                                if (optBoolean("dry_run_passed")) {
                                    put("next", "Review the output and confirm the script only reads. If correct, call resume; otherwise update the script and dry_run again.")
                                }
                            }
                        }
                    }
                    "update" -> {
                        // An optional field sent empty (or only spaces) counts as left out. The pieces are exact
                        // text: *_old only counts as left out when empty, and an empty *_new deletes its piece.
                        val given = arguments.filter { (name, value) ->
                            when (name) {
                                // An empty *_new only means something next to its *_old.
                                in PIECE_NEW -> value.isNotEmpty() || !arguments[name.removeSuffix("_new") + "_old"].isNullOrEmpty()
                                in PIECE_OLD -> value.isNotEmpty()
                                else -> value.isNotBlank()
                            }
                        }
                        // Moving is its own update, so it either happens whole or not at all.
                        require(given["chat_id"] == null || (given.keys - setOf("action", "task_id", "chat_id")).isEmpty()) {
                            "Send chat_id in an update of its own (only action, task_id and chat_id); send the other changes in a separate update"
                        }
                        val mode = given["schedule_mode"]?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: task.scheduleMode
                        val timed = mode == "DAILY" || mode in OrbitCalendarSchedule.modes
                        val wasTimed = task.scheduleMode == "DAILY" || task.scheduleMode in OrbitCalendarSchedule.modes
                        val dailyTime = given["daily_time"]?.takeIf { it.isNotBlank() }?.let(::parseDailyTime)
                        if (timed && !wasTimed && dailyTime == null) error("$mode needs daily_time (HH:mm)")
                        // A day rule belongs to its own mode: a new calendar mode needs its own.
                        val rule = given["repeat_on"]?.takeIf { it.isNotBlank() }
                            ?: if (mode == task.scheduleMode) task.calendarRule else ""
                        val instruction = if (pieceGiven(given, "instruction")) piece(given, "instruction", task.instruction)
                            else given["instruction"] ?: task.instruction
                        val hook = OrbitWatchSources.hook(task.source)
                        // Only a new language or vault keys for a script hook: its pinned script with them.
                        val hookOnly = hook != null && given["script"] == null && given["watch"] == null &&
                            listOf("language", "vault_proxy", "vault_env").any { it in given }
                        val args = if (pieceGiven(given, "script") || hookOnly) scriptArgs(context, orbit.id, task, given) else given
                        val moveTo = given["chat_id"]?.trim()?.takeIf { it != task.chatId }
                        // A move skips the edit, so it also works for a task waiting on the user.
                        val onlyMove = "chat_id" in given
                        after(if (onlyMove) moveTo == null || repository.changeChat(orbit.id, id, moveTo) else repository.edit(task,
                        given["title"] ?: task.title, instruction,
                        if (task.kind == OrbitGeofence.KIND) {
                            given["location"]?.let { OrbitGeofence.source(context, it) } ?: task.source
                        } else if (task.kind == OrbitWatchSources.KIND &&
                            (args["watch"] != null || args["script"] != null || args["url"] != null)) {
                            // A new script without language or vault keys keeps the hook's.
                            watchSource(context, orbit.id, args, task.title, runtime?.callId ?: java.util.UUID.randomUUID().toString(), keep = hook)
                        } else args["url"] ?: task.source,
                        parseInterval(given["interval_minutes"]) ?: task.intervalMinutes,
                        given["notify_policy"] ?: task.notifyPolicy,
                        given["run_at"]?.takeIf { it.isNotBlank() }?.let(::parseRunAt),
                        dailyTime ?: task.dailyMinute,
                        rule,
                        parseTimeout(given["timeout_minutes"]) ?: task.timeoutMinutes,
                        parseFlag(given["use_subagent"]) ?: task.useSubagent,
                        scheduleMode = mode,
                        // Kept as saved for a task woken in a chat: it has no model of its own to change.
                        modelRole = given["model"]?.takeIf { parseFlag(given["use_subagent"]) ?: task.useSubagent }
                            ?.let(OrbitModels::checkedRole) ?: task.modelRole)) {
                            val now = repository.dao.task(id)
                            if (now != null && now.source != task.source) askVault(context, orbit, now, this)
                        }
                    }
                    "detail" -> json(task, context).put("instruction", OrbitRoutines.runningInstruction(context, task))
                        .put("timezone", zone()).put("execution_record", repository.executionRecord(id))
                        .apply {
                            OrbitWatchSources.hook(task.source)?.let { hook ->
                                // The pinned script in full, so a small change can quote it in script_old.
                                val script = pinnedScript(context, orbit.id, hook)
                                if (OrbitHookChecks.needed(task)) put("dry_run_passed", script != null && OrbitHookChecks.passed(context, task))
                                put("language", if (hook.python) "python" else "sh")
                                    .put("vault_proxy", hook.proxy.joinToString(",")).put("vault_env", hook.env.joinToString(","))
                                if (script != null) put("script", script)
                                else put("script_note", "The hook file is missing or was changed after it was pinned; give the " +
                                    "full script in script to pin it again (language and vault keys stay unless given).")
                            }
                        }
                        .put("last_run", repository.dao.latestRun(id)?.let {
                        JSONObject().put("state", it.state).put("observation", it.observation)
                            .put("error", com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(context, it.error))
                            .put("finished_at", if (it.finishedAt > 0) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                                .format(java.util.Date(it.finishedAt)) else JSONObject.NULL)
                            .put("decision", if (OrbitChatDecision.isChat(it.decision))
                                OrbitChatDecision.describe(context, it.decision, orbit.name, maxReason = LAST_RUN_REASON)
                            else when (it.decision) {
                                OrbitRunEntity.UNCHANGED -> context.getString(com.ai.assistance.operit.R.string.orbit_decision_unchanged)
                                OrbitRunEntity.IN_CHAT -> context.getString(com.ai.assistance.operit.R.string.orbit_decision_in_chat, orbit.name.ifBlank { context.getString(com.ai.assistance.operit.R.string.nav_orbit) })
                                OrbitRunEntity.SKIPPED -> com.ai.assistance.operit.features.orbit.OrbitRoutines.skippedReason(context, task, it.observation)
                                else -> it.decision
                            })
                    })
                    "resume" -> {
                        // The answer is for the question it was matched to: once the task has moved on
                        // (answered, asking something newer, paused or ended) the answer changes nothing.
                        val asked = arguments["request_id"]?.trim()?.takeIf { it.isNotEmpty() }
                        if (asked != null || task.state == "WAITING_USER") {
                            val current = repository.dao.latestRun(task.id)
                                ?.takeIf { task.state == "WAITING_USER" && it.state == "WAITING_USER" }?.id
                            if (asked == null) error("This task waits for the user's answer; call pending, match the answer " +
                                "to its question and pass that request_id")
                            if (current != asked) error("This task is no longer waiting on request_id \"$asked\"; " +
                                "call pending again and ask the user which question their answer is for")
                        }
                        if (task.state == "WAITING_USER") {
                            OrbitBrowserHandoff.resume(context, task, arguments["user_note"].orEmpty())
                            onTaskSaved(task.id, task.title)
                            after(true, force = true) { put("user_note_passed", arguments["user_note"].orEmpty().isNotBlank()) }
                        } else after(repository.changeState(orbit.id, id, "ACTIVE"))
                    }
                    "pause", "cancel" -> after(repository.changeState(orbit.id, id, if (action == "pause") "PAUSED" else "CANCELLED"))
                    "run" -> {
                        val alreadyWaiting = task.state == "ACTIVE" && repository.dao.pendingManualCount(task.id, task.version) > 0
                        val queued = repository.dao.enqueueManual(id,
                            runtime?.callId ?: java.util.UUID.randomUUID().toString(), System.currentTimeMillis())
                        OrbitTaskScheduler.reschedule(context)
                        val reason = when {
                            queued -> JSONObject.NULL
                            task.state != "ACTIVE" -> "TASK_NOT_ACTIVE"
                            alreadyWaiting -> "ALREADY_QUEUED"
                            else -> "ALREADY_RUN_FOR_THIS_CALL"
                        }
                        after(true) {
                            put("queued", queued)
                            put("not_queued_reason", reason)
                            put("note", when {
                                queued -> "Queued to start shortly; it has not run yet. Its result comes back when it finishes."
                                task.state != "ACTIVE" -> "The task is ${task.state}, so it cannot run now. Resume it first if the user wants it to run."
                                alreadyWaiting -> "A run of this task is already waiting, so no second one was queued."
                                else -> "This same request already started a run; check detail for its result."
                            })
                        }
                    }
                    else -> error("Unknown action \"$action\"")
                }
            }
        }
        if (payload.optString("kind") == OrbitGeofence.KIND) {
            repository.dao.task(payload.getString("task_id"))?.let { saved ->
                locationStatus(payload, context, saved)
            }
        }
        taskResult(action, payload, attachCard)
    }

    internal fun taskResult(action: String, payload: JSONObject, saved: Boolean): ToolResult {
        val changed = when (action) {
            "create" -> true
            "update", "pause", "resume", "cancel" -> payload.optBoolean("applied") && payload.optBoolean("changed")
            else -> false
        }
        return ToolResult(NAME, true, StringResultData(payload.toString()), orbitTaskChanged = saved && changed)
    }

    private val ACTIONS = listOf("create", "list", "detail", "update", "pause", "resume", "cancel", "run", "dry_run", "pending") +
        OrbitTaskRunTools.ACTIONS
    /** The pieces' new text, whose empty value means something: the piece is deleted. */
    private val PIECE_NEW = setOf("instruction_new", "script_new")
    /** The pieces' old text, which may be only spaces or line breaks. */
    private val PIECE_OLD = setOf("instruction_old", "script_old")
    private const val EXCERPT = 200
    /** Orbit's reason for the last run, as detail returns it; the run keeps it whole. */
    private const val LAST_RUN_REASON = 1000
    private const val LIST_PAGE = 40
    private const val PENDING_PAGE = 20
    /** A page's items together stay well under the tool result limit; one long task still fits alone. */
    private const val PAGE_CHARS = 40_000
    /** What an item too long for a page keeps: enough to find the task and answer it. */
    private val SHORT_FIELDS = listOf("task_id", "title", "state", "next_run", "waiting_for", "request_id",
        "asked_in_chat", "asked_message_timestamp", "check_first")

    /** An item that alone would not fit a page, cut to [SHORT_FIELDS]; detail still gives it whole. */
    private fun bounded(item: JSONObject): JSONObject {
        if (item.toString().length <= PAGE_CHARS) return item
        val short = JSONObject()
        SHORT_FIELDS.forEach { key ->
            item.opt(key)?.let { short.put(key, if (it is String) it.take(EXCERPT) else it) }
        }
        return short.put("cut", true).put("note", "Too long to list; call detail with task_id")
    }

    /**
     * Puts the items of this Orbit's tasks after [raw] (a next_cursor; newest first, ties by id, an order
     * no change of state moves) into [page], null skipping a task, until [max] items or [PAGE_CHARS].
     * Returns the cursor to go on from, or null when every task was seen.
     */
    private suspend fun fillPage(dao: com.ai.assistance.operit.data.dao.OrbitTaskDao, orbitId: String, raw: String?,
                                 max: Int, page: JSONArray, item: suspend (OrbitTaskEntity) -> JSONObject?): String? {
        val cursor = raw?.trim()?.takeIf { it.isNotEmpty() }
        val at = cursor?.substringBefore(':')?.toLongOrNull() ?: Long.MAX_VALUE
        val after = cursor?.substringAfter(':', "").orEmpty()
        require(cursor == null || (cursor.substringBefore(':').toLongOrNull() != null && after.isNotEmpty())) {
            "cursor must be a next_cursor returned by list or pending"
        }
        var used = 0
        var seen: String? = null
        for (key in dao.taskKeysAfter(orbitId, at, after)) {
            if (page.length() >= max) return seen
            // Gone meanwhile: nothing to show, and the cursor simply moves past it.
            val json = dao.task(key.id)?.let { item(it) }?.let(::bounded)
            if (json != null) {
                val size = json.toString().length
                if (page.length() > 0 && used + size > PAGE_CHARS) return seen
                page.put(json)
                used += size
            }
            seen = "${key.createdAt}:${key.id}"
        }
        return null
    }

    private fun zone(): String = java.util.TimeZone.getDefault().id

    private fun excerpt(text: String) = if (text.length <= EXCERPT) text else text.take(EXCERPT) + "…"

    /** Whether update was given [field]_old or [field]_new, to change one piece of [field]; both empty count as left out. */
    private fun pieceGiven(args: Map<String, String>, field: String) =
        !args["${field}_old"].isNullOrEmpty() || !args["${field}_new"].isNullOrEmpty()

    /** [current] with the piece in [field]_old replaced by [field]_new, the way edit_file changes a file. */
    private fun piece(args: Map<String, String>, field: String, current: String): String {
        require(args[field].isNullOrEmpty()) { "Give either $field (the whole text) or ${field}_old with ${field}_new, not both" }
        val old = args["${field}_old"] ?: error("${field}_new needs ${field}_old: the exact text it replaces")
        val new = args["${field}_new"]
            ?: error("${field}_old needs ${field}_new: the text to put there (an empty string deletes it)")
        return replaceOnce(current, old, new, field)
    }

    /** [text] with the one place [old] appears replaced by [new]; [field] names the text in errors. */
    internal fun replaceOnce(text: String, old: String, new: String, field: String): String {
        require(old.isNotEmpty()) { "${field}_old is empty; give the exact text to change" }
        val at = text.indexOf(old)
        require(at >= 0) {
            "${field}_old was not found in the current $field; nothing changed. Read it with detail and copy the text exactly, spaces and line breaks too"
        }
        require(text.indexOf(old, at + 1) < 0) {
            "${field}_old appears more than once in the $field; nothing changed. Add the words around it so it matches one place"
        }
        return text.substring(0, at) + new + text.substring(at + old.length)
    }

    /** The text of the script [hook] pinned, or null when the file is gone or no longer that script. */
    private suspend fun pinnedScript(context: Context, orbitId: String, hook: OrbitWatchSources.Hook): String? = try {
        OrbitFiles.of(context, orbitId).read(hook.path).takeIf { OrbitWatchSources.hash(it) == hook.hash }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * The update's arguments with script_old/script_new (if given) applied to the pinned script: the
     * whole new script in script (its language and vault keys stay unless given, as for any new script).
     * When the script, its language and its vault keys all stay as they are, the hook stays pinned.
     */
    private suspend fun scriptArgs(context: Context, orbitId: String, task: OrbitTaskEntity,
        args: Map<String, String>): Map<String, String> {
        val hook = OrbitWatchSources.hook(task.source)
            ?: error("script_old and script_new change the script of a script hook; this task has none")
        require(args["watch"].isNullOrBlank() || args["watch"]?.trim() == "script") {
            "script_old and script_new only change a script hook; leave watch out"
        }
        val current = pinnedScript(context, orbitId, hook) ?: error("The hook file is missing or was changed after it was " +
            "pinned, so it cannot be changed piece by piece; give the full script in script")
        val script = if (pieceGiven(args, "script")) piece(args, "script", current) else current
        fun sameKeys(name: String, kept: List<String>) = args[name]?.trim()?.let { text ->
            if (text.equals("none", ignoreCase = true)) kept.isEmpty()
            else text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct() == kept
        } ?: true
        val sameLanguage = args["language"]?.trim()?.lowercase()?.let {
            if (hook.python) it in setOf("python", "py", "python3") else it in setOf("sh", "shell")
        } ?: true
        if (script == current && sameLanguage && sameKeys("vault_proxy", hook.proxy) && sameKeys("vault_env", hook.env)) {
            return args - setOf("watch", "script", "url", "language", "vault_proxy", "vault_env")
        }
        return args + mapOf("watch" to "script", "script" to script)
    }

    /** One task in a list: how to find it and what it is doing, with long texts cut. */
    private suspend fun summary(task: OrbitTaskEntity, context: Context) = json(task, context).apply {
        locationStatus(this, context, task)
        val instruction = OrbitRoutines.runningInstruction(context, task)
        put("instruction", excerpt(instruction))
        put("last_observation", excerpt(task.lastObservation))
        if (instruction.length > EXCERPT || task.lastObservation.length > EXCERPT) put("cut", true)
    }

    private fun locationStatus(json: JSONObject, context: Context, task: OrbitTaskEntity) {
        if (task.kind != OrbitGeofence.KIND) return
        val problem = OrbitGeofence.status(context, task)
        json.put("monitoring", task.state == "ACTIVE" && problem == null)
            .put("monitoring_problem", problem ?: JSONObject.NULL)
            .put("next", if (task.state != "ACTIVE") "Saved; the task is ${task.state} and is not monitoring location."
                else problem ?: "Saved. Wait for the next location transition; ONCE finishes after one trigger, INTERVAL stays armed. Already being there does not trigger it. Android may delay detection.")
    }

    /** The fields of a task that differ between [before] and [after], by their tool names. */
    private fun changedFields(before: OrbitTaskEntity, after: OrbitTaskEntity): List<String> = buildList {
        if (before.title != after.title) add("title")
        if (before.instruction != after.instruction) add("instruction")
        if (before.source != after.source) add("source")
        if (before.state != after.state) add("state")
        if (before.scheduleMode != after.scheduleMode) add("schedule_mode")
        if (before.intervalMinutes != after.intervalMinutes) add("interval_minutes")
        if (before.dailyMinute != after.dailyMinute) add("daily_time")
        if (before.calendarRule != after.calendarRule) add("repeat_on")
        if (before.notifyPolicy != after.notifyPolicy) add("notify_policy")
        if (before.timeoutMinutes != after.timeoutMinutes) add("timeout_minutes")
        if (before.useSubagent != after.useSubagent) add("use_subagent")
        if (before.modelRole != after.modelRole) add("model")
        if (before.chatId != after.chatId) add("chat_id")
        if (before.nextRunAt != after.nextRunAt) add("next_run")
    }

    /** Null when the model left it out; anything but a whole number of minutes is rejected. */
    private fun parseInterval(value: String?): Int? {
        val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return text.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toInt()
            ?: error("interval_minutes must be a whole number of minutes from 15 to 10080; got \"$text\"")
    }

    private fun parseRunAt(value: String): Long {
        val text = value.trim().replace('T', ' ')
        val zone = java.time.ZoneId.systemDefault()
        val local = runCatching {
            java.time.LocalDateTime.parse(text, java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd H:mm"))
        }.getOrNull() ?: runCatching {
            java.time.LocalDate.parse(text).atTime(9, 0)
        }.getOrNull()
        val millis = local?.atZone(zone)?.toInstant()?.toEpochMilli()
            ?: runCatching { java.time.OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli() }.getOrNull()
            ?: error("run_at must look like 2026-12-03 18:30")
        require(millis > System.currentTimeMillis() - 60_000) { "run_at is already in the past" }
        return millis
    }

    /**
     * The source of a WATCH task. A script is saved in files/hooks/ and pinned by its hash, so the
     * script that was reviewed with this call is the only one the background check will run. A new
     * script for the hook [keep] keeps its language and vault keys unless given ("none" drops the keys).
     */
    private suspend fun watchSource(context: Context, orbitId: String, args: Map<String, String>,
        title: String, requestId: String, keep: OrbitWatchSources.Hook? = null): String {
        val watch = args["watch"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (!args["script"].isNullOrBlank()) "script" else error("WATCH needs watch")
        // A script is only ever pinned here, from the text given in this call.
        require(!watch.startsWith("script:")) { "Give the script text in script and set watch=script" }
        if (watch != "script") {
            require(args["script"].isNullOrBlank()) { "script only goes with watch=script" }
            require(args["language"].isNullOrBlank() && args["vault_proxy"].isNullOrBlank() && args["vault_env"].isNullOrBlank()) {
                "language, vault_proxy and vault_env only go with watch=script"
            }
            OrbitWatchSources.validate(watch)
            return watch
        }
        val script = args["script"]?.takeIf { it.isNotBlank() } ?: error("watch=script needs the script text in script")
        require(script.length <= 8000) { "script is longer than 8000 characters" }
        val python = when (args["language"]?.trim()?.lowercase().orEmpty()) {
            "" -> keep?.python == true
            "sh", "shell" -> false
            "python", "py", "python3" -> true
            else -> error("language must be sh or python")
        }
        require(!python || com.ai.assistance.operit.util.OnDemandResources.terminalInstalled(context)) {
            "Python hooks run in the Ubuntu terminal, which is not installed; ask with orbit_components first or write a sh hook"
        }
        val entries = OrbitVault.entries(context, orbitId)
        fun ids(name: String, kept: List<String>): List<String> {
            val text = args[name]?.trim().orEmpty()
            val list = when {
                text.isEmpty() -> kept
                text.equals("none", ignoreCase = true) -> emptyList()
                else -> text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            }
            require(list.size <= 8) { "$name takes at most 8 credential_ids" }
            return list
        }
        fun entry(name: String, id: String) = entries.firstOrNull { it.id == id }
            ?: error("$name: no vault entry with credential_id \"$id\"; use orbit_vault list")
        val proxy = ids("vault_proxy", keep?.proxy.orEmpty()).onEach { id ->
            val e = entry("vault_proxy", id)
            require(e.kind == OrbitVault.API_KEY && e.apiHosts.isNotEmpty()) {
                "vault_proxy: ${e.site} is not an API key with allowed sites, so the proxy cannot use it"
            }
        }
        val env = ids("vault_env", keep?.env.orEmpty()).onEach { id ->
            val e = entry("vault_env", id)
            require(python) { "vault_env only works with language=python; sh hooks can use vault_proxy" }
            OrbitVault.requireUsable(e)
            require((e.kind == OrbitVault.API_KEY || e.kind == OrbitVault.LOGIN) && e.envName.isNotEmpty() &&
                e.secret.length >= OrbitVault.MIN_ENV_SECRET) {
                "vault_env: the user has not allowed ${e.site} in the terminal; use vault_proxy, " +
                    "or ask with orbit_vault request_update first"
            }
        }
        val slug = title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "-").trim('-').take(40).ifEmpty { "watch" }
        val path = "files/hooks/$slug-${OrbitWatchSources.hash(requestId).take(8)}." + if (python) "py" else "sh"
        OrbitFiles.of(context, orbitId).write(path, script)
        return OrbitWatchSources.scriptSource(path, OrbitWatchSources.hash(script), proxy, env)
    }

    /** Puts the approval card in the chat when the hook loads real values the user has not allowed yet. */
    private suspend fun askVault(context: Context, orbit: com.ai.assistance.operit.data.preferences.OrbitProfile,
        task: OrbitTaskEntity, out: JSONObject) {
        val approval = OrbitHookVault.ask(context, orbit, task.chatId.ifBlank { orbit.chatId }, task) ?: return
        out.put("vault_env_approval_id", approval.id)
            .put("next", "An approval card for vault_env is now in the chat and the script stays paused. End this " +
                "turn with one short line. Once the user approves you get a hidden note; then dry_run and resume.")
            .put(OrbitChatCards.KEY, OrbitChatCards.approval(orbit.id, approval))
    }

    private fun parseDailyTime(value: String): Int {
        val match = Regex("""^\s*(\d{1,2})[:：](\d{2})\s*$""").find(value) ?: error("daily_time must look like 08:30")
        val hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        require(hour in 0..23 && minute in 0..59) { "daily_time must look like 08:30" }
        return hour * 60 + minute
    }

    /**
     * The chat a new task reports to: the chat it was made in, or, when a running task made it
     * from its own work chat, the chat that task reports to. Anything else goes to the main chat.
     */
    private suspend fun reportChatId(context: Context, orbit: com.ai.assistance.operit.data.preferences.OrbitProfile, caller: String?): String {
        caller?.takeIf { it in orbit.talkChatIds }?.let { return it }
        val running = try {
            OrbitTaskExecution.resolve(context, caller)?.task
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return running?.chatId?.takeIf { it in orbit.talkChatIds } ?: orbit.chatId
    }

    /** Null when the model left it out; a value outside 1..MAX_TIMEOUT_MINUTES is rejected. */
    private fun parseTimeout(value: String?): Int? {
        val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val number = text.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }
            ?: error("timeout_minutes must be a whole number of minutes from 1 to ${OrbitTaskRepository.MAX_TIMEOUT_MINUTES}")
        require(number in 1.0..OrbitTaskRepository.MAX_TIMEOUT_MINUTES.toDouble()) {
            "timeout_minutes must be 1 to ${OrbitTaskRepository.MAX_TIMEOUT_MINUTES} (24 hours)"
        }
        return number.toInt()
    }

    /** Null when the model left it out; anything but true/false is rejected. */
    private fun parseFlag(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
        null, "" -> null
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> error("use_subagent must be true or false")
    }

    private suspend fun json(task: OrbitTaskEntity, context: Context) = JSONObject().put("task_id", task.id).put("title", task.title)
        .put("kind", task.kind)
        .put("use_subagent", task.useSubagent)
        .apply {
            // Woken in a chat, it answers with that chat's current model: no model of its own.
            if (!task.useSubagent) {
                put("model", "chat")
                return@apply
            }
            put("model", task.modelRole.lowercase(java.util.Locale.ROOT))
            val role = OrbitModels.taskRole(task)
            val effective = JSONObject().put("role", role.lowercase(java.util.Locale.ROOT))
            try {
                val mapping = OrbitModels.mappingForOrbit(context, task.orbitId, FunctionType.CHAT, role)
                val config = com.ai.assistance.operit.data.preferences.ModelConfigManager(context).getModelConfig(mapping.configId)
                // Names the user typed can be any length; cut so they never crowd out the rest of a task.
                effective.put("configuration", config?.name?.take(EXCERPT)).put("model",
                    (mapping.modelName ?: context.getString(com.ai.assistance.operit.R.string.orbit_model_plugin_default)).take(EXCERPT))
                    .put("plugin_default", mapping.modelName == null)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { put("model_error", e.message) }
            put("effective_model", effective)
        }
        // The Feed and Ideas routines: pause or reschedule only.
        .put("can_cancel", !OrbitRoutines.isProtected(task))
        .put("schedule_mode", task.scheduleMode).put("goal_id", task.goalId).put("trigger_task_id", task.triggerTaskId)
        .put("state", task.state).put("url", task.source).put("instruction", task.instruction)
        .put("interval_minutes", task.intervalMinutes).put("notify_policy", task.notifyPolicy)
        .put("timeout_minutes", OrbitTaskRepository.timeoutMinutes(task))
        .put("chat_id", task.chatId)
        .apply {
            if (task.kind == OrbitGeofence.KIND) {
                remove("url")
                remove("interval_minutes")
                put("location", OrbitGeofenceDefinition.parse(task.source).json())
            }
            if (task.scheduleMode == "DAILY" || task.scheduleMode in OrbitCalendarSchedule.modes)
                put("daily_time", String.format(java.util.Locale.ROOT, "%02d:%02d", task.dailyMinute / 60, task.dailyMinute % 60))
            if (task.calendarRule.isNotEmpty()) put("repeat_on", task.calendarRule)
        }
        // A stopped task has no next run, whatever time is left in the row.
        .put("next_run", if (task.state == "ACTIVE" && task.nextRunAt > 0)
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date(task.nextRunAt)) else JSONObject.NULL)
        .put("last_observation", task.lastObservation)
}
