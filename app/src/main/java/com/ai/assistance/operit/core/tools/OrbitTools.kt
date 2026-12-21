package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.SystemToolPromptCategory
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitSettings

/** Tools that only an Orbit can use, in its own chat. */
internal object OrbitTools {
    const val SET_NAME = "orbit_set_name"

    val categoryEn =
        SystemToolPromptCategory(
            categoryName = "Orbit",
            tools =
                OrbitProductTools.prompts + OrbitBoardTools.prompts + OrbitExtraTools.prompts + listOf(OrbitSkillTools.prompt, OrbitSoulTools.prompt, OrbitTaskTools.prompt,
                    ToolPrompt(
                        name = SET_NAME,
                        description = "Change your own name as the user's Orbit. The new name shows at the top of this chat.",
                        parametersStructured =
                            listOf(
                                ToolParameterSchema(
                                    name = "name",
                                    type = "string",
                                    description = "your new name, at most ${OrbitSettings.MAX_NAME_LENGTH} characters",
                                    required = true,
                                )
                            ),
                        details = """
  - Use it when the user asks you to take a new name, or when you two agree on one.
  - The name is yours: the user cannot edit it directly, so only you can change it.
""",
                    )
                ),
        )

    val categoryCn =
        SystemToolPromptCategory(
            categoryName = "Orbit",
            tools =
                OrbitProductTools.prompts + OrbitBoardTools.prompts + OrbitExtraTools.prompts + listOf(OrbitSkillTools.prompt, OrbitSoulTools.prompt, OrbitTaskTools.prompt,
                    ToolPrompt(
                        name = SET_NAME,
                        description = "修改你作为用户 Orbit 的名字，新名字会显示在这个聊天顶部。",
                        parametersStructured =
                            listOf(
                                ToolParameterSchema(
                                    name = "name",
                                    type = "string",
                                    description = "新名字，最多 ${OrbitSettings.MAX_NAME_LENGTH} 个字符",
                                    required = true,
                                )
                            ),
                        details = """
  - 用户请你换名字，或你们商量好一个名字时使用。
  - 名字属于你自己：用户不能直接修改，只能由你调用这个工具改。
""",
                    )
                ),
        )

    /**
     * Hides Orbit tools everywhere except in a chat that belongs to an Orbit. Suspends: it reads
     * settings and the database, and is reached from the main thread when a chat is opened.
     */
    suspend fun visibility(context: Context, chatId: String?): Map<String, Boolean> =
        visibility(context, chatId, com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId))

    /** [visibility] with the Orbit that owns [chatId] already looked up ([owner], null for none). */
    suspend fun visibility(
        context: Context, chatId: String?, owner: com.ai.assistance.operit.data.preferences.OrbitProfile?,
    ): Map<String, Boolean> {
        val isOrbitChat = OrbitPreferences.getInstance(context).current().orbitForChat(chatId) != null
        val hasOrbitSkills = owner != null
        val isTaskRoot = chatId?.let {
            com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).orbitTaskDao().binding(it)
        }?.let { it.chatId == it.rootChatId } == true
        // Any other chat the Orbit owns is one its agents opened: a subagent of the chat or a task.
        val isOrbitSubagent = hasOrbitSkills && !isOrbitChat && !isTaskRoot
        return visibilityFor(isOrbitChat, hasOrbitSkills, isTaskRoot, isOrbitSubagent)
    }

    private fun visibilityFor(
        isOrbitChat: Boolean, hasOrbitSkills: Boolean, isTaskRoot: Boolean, isOrbitSubagent: Boolean,
    ): Map<String, Boolean> =
        mapOf(SET_NAME to isOrbitChat, OrbitSkillTools.NAME to hasOrbitSkills,
            OrbitTaskTools.NAME to (isOrbitChat || isTaskRoot), OrbitSoulTools.NAME to (isOrbitChat || isTaskRoot),
            // A task root gets the background version of the goal tool from its task prompts; it may still
            // call the tool, it just must not also see the chat version.
            OrbitProductTools.GOAL to isOrbitChat, OrbitProductTools.ARTIFACT to isOrbitChat,
            OrbitBoardTools.FEED to (isOrbitChat || isTaskRoot), OrbitBoardTools.IDEA to (isOrbitChat || isTaskRoot),
            OrbitBoardTools.TRACKING to (isOrbitChat || isTaskRoot),
            com.ai.assistance.operit.features.orbit.OrbitTaskRunner.FINISH to false) +
            OrbitExtraTools.visibility(isOrbitChat, isTaskRoot, isOrbitSubagent) +
            // Browsing is mostly left to subagents, and they are the ones who meet a password page.
            mapOf(OrbitBrowserHandoffTools.NAME to hasOrbitSkills, OrbitBrowserShowTools.NAME to hasOrbitSkills)

    private val toolNames: Set<String> by lazy { categoryEn.tools.mapTo(hashSetOf()) { it.name } }

    /**
     * Why an Orbit's subagent may not call this Orbit tool, or null when it may (or it is not an
     * Orbit tool, or the caller is not such a subagent). Subagents carry the Orbit's prompt and so
     * know every Orbit tool; the ones not shown to them stay with the main agent.
     */
    suspend fun subagentDenial(context: Context, chatId: String?, toolName: String): String? {
        // A connector's tools work only in an Orbit's chats. Its mail or calendar change needs the
        // user's OK on a card, so only the main Orbit chat makes it; the Orbit's subagents and tasks
        // hand it back, as with its own tools. Refused here, before any permission prompt.
        val connectorTool = OrbitConnectorPackages.alias(toolName)
        if (connectorTool != null) {
            if (OrbitPreferences.getInstance(context).current().orbitForChat(chatId) != null) return null
            val owner = runCatching { com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
            return when {
                owner == null -> "$toolName is part of an Orbit connector and only works in an Orbit's chats."
                !connectorTool.spec.acts -> null
                else -> "$toolName needs the user's OK on a card in the main Orbit chat; a subagent or background " +
                    "task cannot use it. Say exactly what to send or change in your result, and the main agent will do it."
            }
        }
        if (toolName !in toolNames) return null
        if (OrbitPreferences.getInstance(context).current().orbitForChat(chatId) != null) return null
        val owner = runCatching { com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
        if (owner == null) return null
        val binding = chatId?.let {
            com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).orbitTaskDao().binding(it)
        }
        // A task's chats get their tools from the task (OrbitTaskExecution), not from this rule.
        if (binding != null) return null
        // What [visibility] gives a chat the Orbit owns that is neither its own nor a task's.
        if (visibilityFor(isOrbitChat = false, hasOrbitSkills = true, isTaskRoot = false, isOrbitSubagent = true)[toolName] != false) return null
        return "$toolName is the main Orbit's own tool; a subagent cannot use it. " +
            "Say what you need from it in your result, and the main agent will do it."
    }

    /**
     * True in a chat that belongs to an Orbit. Orbit always has its tools under the fixed fast
     * auto-review permission, so the global tools switch does not turn them off there.
     */
    suspend fun isOrbitChat(context: Context, chatId: String?): Boolean =
        com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId) != null

    /**
     * Orbit's parts of the system prompt, in its own chat; null in any other chat. They are placed
     * apart so the prompt runs from what rarely changes to what changes often: [handbook] (PROMPT.md)
     * comes before the app's system prompt; [runtime], [identity], [soul], [alignment] and [lessons]
     * come after it, followed by memory.md and user.md. [alignment] is the alignment synthesis, read in
     * full in every chat (Muse injects it rather than leaving it to a search); empty while it is a
     * template. [lessons] is LESSONS.md, carried the same way so a correction is not repeated, and
     * [devices] is DEVICES.md, the user's devices Orbit can reach; both empty while nothing is written.
     */
    class PromptParts(val handbook: String, val runtime: String, val identity: String, val soul: String,
        val alignment: String = "", val lessons: String = "", val devices: String = "") {
        /** All parts in prompt order, for a copy the user can read. */
        val all: String get() = listOf(handbook, runtime, identity, soul, alignment, lessons, devices)
            .filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    suspend fun promptParts(context: Context, chatId: String?, useEnglish: Boolean, useToolCallApi: Boolean = false): PromptParts? {
        val orbit = preparePromptOwner(context, chatId, useEnglish) ?: return null
        return promptParts(context, chatId, orbit, useEnglish, useToolCallApi)
    }

    /** Tool-accessible docs and templates also need initialization when using a saved model prefix. */
    suspend fun preparePromptOwner(context: Context, chatId: String?, useEnglish: Boolean): OrbitProfile? {
        val orbit = com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId) ?: return null
        com.ai.assistance.operit.features.orbit.OrbitDocs.ensure(context, orbit.id, useEnglish)
        com.ai.assistance.operit.features.orbit.OrbitFiles.ensureTemplatesOnce(context, orbit.id)
        return orbit
    }

    suspend fun promptParts(context: Context, chatId: String?, orbit: OrbitProfile, useEnglish: Boolean, useToolCallApi: Boolean): PromptParts {
        val name = orbit.name.replace("<", "").replace(">", "").trim()
        val body =
            if (useEnglish) {
                "This chat is your Orbit space: here you are the user's long-term companion, in " +
                    "one conversation that keeps going." +
                    (if (name.isNotEmpty()) " Your name is \"$name\"." else "") +
                    " Only you can change your name, with $SET_NAME; the user cannot edit it." +
                    " Your profile, notes, history and learned skills belong to this Orbit. By default," +
                    " read and update only your own memory; do not search other Orbits or global memory." +
                    " If the user explicitly asks you to read another memory source, you may use available" +
                    " command or file tools under the normal permission review. Read only the requested" +
                    " content; do not automatically import it into your own memory."
            } else {
                "这个聊天是你的 Orbit 空间：你在这里是用户的长期伙伴，这段对话会一直延续。" +
                    (if (name.isNotEmpty()) "你的名字是「$name」。" else "") +
                    "名字只能由你调用 $SET_NAME 修改，用户不能直接改。" +
                    "你的用户资料、笔记、历史和积累的技能属于当前 Orbit。默认只读取和更新自己的记忆，" +
                    "不要主动检索其他 Orbit 或全局记忆。用户明确要求读取其他记忆来源时，可以在正常权限" +
                    "审核下使用现有命令或文件工具，仅读取用户要求的内容，不要自动导入自己的记忆。"
            }
        val controls = com.ai.assistance.operit.features.orbit.OrbitTaskExecution.additionalPrompts(context, chatId)
        // Native definitions already include descriptions, details and parameters. Notes are the
        // only supplement not carried by the providers' tool schemas.
        val controlPrompt = if (useToolCallApi) {
            controls.mapNotNull { tool -> tool.notes.takeIf { it.isNotBlank() }?.let { "${tool.name}:\n$it" } }
                .joinToString("\n")
        } else controls.joinToString("\n")
        val files = com.ai.assistance.operit.features.orbit.OrbitPromptFiles
        // File text is data inside our tags, so escape it the way memory notes are escaped.
        fun escape(text: String) = text.trim().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val handbook = "<orbit_handbook source=\"PROMPT.md\">\n${escape(files.prompt(context, orbit.id))}\n</orbit_handbook>"
        val identity = "<orbit_identity source=\"IDENTITY.md\">\n" +
            escape(files.identity(context, orbit.id)) +
            "\n</orbit_identity>"
        val soul = OrbitPreferences.getInstance(context).readSoul(orbit.id).takeIf { it.isNotBlank() }
            ?.let { "<orbit_soul source=\"SOUL.md\">\n${escape(it)}\n</orbit_soul>" }.orEmpty()
        val alignmentFile = com.ai.assistance.operit.features.orbit.OrbitFiles
        val alignment = runCatching { alignmentFile.of(context, orbit.id).read(alignmentFile.ALIGNMENT) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull()?.let { alignmentFile.alignmentForPrompt(it) }
            ?.let { "<orbit_alignment source=\"ALIGNMENT_SYNTHESIS.md\">\n${escape(it)}\n</orbit_alignment>" }.orEmpty()
        val lessons = runCatching { alignmentFile.of(context, orbit.id).lessonsHead() }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull()?.let { alignmentFile.lessonsForPrompt(it, useEnglish) }
            ?.let { "<orbit_lessons source=\"LESSONS.md\">\n${escape(it)}\n</orbit_lessons>" }.orEmpty()
        val devices = runCatching { alignmentFile.of(context, orbit.id).devicesHead() }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull()?.let { alignmentFile.devicesForPrompt(it, useEnglish) }
            ?.let { "<orbit_devices source=\"DEVICES.md\">\n${escape(it)}\n</orbit_devices>" }.orEmpty()
        // A side chat is its own thread; work started here reports back here.
        val side = orbit.sideChats.firstOrNull { it.chatId == chatId }
        val sideNote = side?.let {
            val title = escape(it.title)
            if (useEnglish) "\nThis is a side chat titled \"$title\", separate from the main chat. It keeps its own history; " +
                "reminders and tasks made here report back here unless the user asks for another chat (orbit_task chat_id)."
            else "\n这是一个侧聊，标题是「$title」，和主聊天分开，有自己的记录。在这里安排的提醒和任务，结果回到这里，除非用户要求发到别的聊天（用 orbit_task 的 chat_id）。"
        }.orEmpty()
        val forkReference = side?.forkOrigin?.takeIf { it.chatId in orbit.talkChatIds }?.let {
            com.ai.assistance.operit.features.orbit.OrbitChatFork.prompt(context, it, useEnglish)
        }.orEmpty()
        val runtime = "<orbit>\n$body$sideNote\n${folderLine(context, orbit.id, useEnglish)}\n$controlPrompt\n</orbit>$forkReference"
        return PromptParts(handbook, runtime, identity, soul, alignment, lessons, devices)
    }

    /**
     * Where this Orbit's folder is on the phone, so the app's file tools and the local terminal reach
     * its files. The same for every chat of the Orbit, so it never breaks the prompt cache.
     */
    private fun folderLine(context: Context, orbitId: String, useEnglish: Boolean): String {
        val root = OrbitPreferences.getInstance(context).orbitDir(orbitId).absolutePath
        return if (useEnglish) {
            "Your Orbit folder is at $root. A short path such as files/a.md is $root/files/a.md. Refer to files by " +
                "short path; use the full path with the app's file tools (environment=android: read_file, read_file_part, " +
                "edit_file, write_file, delete_file, grep_code) and the local terminal. orbit_file takes either."
        } else {
            "你的 Orbit 文件夹在 $root。短路径 files/a.md 就是 $root/files/a.md。引用文件用短路径；" +
                "用应用的文件工具（environment=android：read_file、read_file_part、edit_file、write_file、delete_file、grep_code）" +
                "或本地终端时用完整路径。orbit_file 两种都接受。"
        }
    }

    /**
     * For a subagent working for an Orbit: only the folder line, wrapped in its own tag. Subagents do
     * not get the Orbit's private prompt, but they work on its files too. Null outside an Orbit.
     */
    suspend fun subagentFolderNote(context: Context, chatId: String?, useEnglish: Boolean): String? {
        val orbit = runCatching { com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() ?: return null
        return "<orbit_folder>\n${folderLine(context, orbit.id, useEnglish)}\n</orbit_folder>"
    }

    fun executeSetName(context: Context, tool: AITool): ToolResult {
        val chatId = ToolExecutionManager.currentToolRuntimeContext()?.callerChatId
        val name =
            tool.parameters.firstOrNull { it.name == "name" }?.value
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                .orEmpty()
        if (name.isBlank()) return failure(context.getString(R.string.orbit_tool_name_missing))
        if (name.length > OrbitSettings.MAX_NAME_LENGTH) {
            return failure(
                context.getString(R.string.orbit_tool_name_too_long, OrbitSettings.MAX_NAME_LENGTH)
            )
        }
        val preferences = OrbitPreferences.getInstance(context)
        return runBlockingIoPreservingToolRuntimeContext {
            val orbit =
                preferences.current().orbitForChat(chatId)
                    ?: return@runBlockingIoPreservingToolRuntimeContext failure(
                        context.getString(R.string.orbit_tool_not_orbit_chat)
                    )
            preferences.setName(orbit.id, name)
            runCatching { com.ai.assistance.operit.features.orbit.OrbitPromptFiles.syncIdentityName(context, orbit.id, name) }
            // Keep the chat list and notifications in step with the new name.
            runCatching {
                com.ai.assistance.operit.api.chat.ChatRuntimeHolder.getInstance(context.applicationContext)
                    .getCore(com.ai.assistance.operit.api.chat.ChatRuntimeSlot.MAIN)
                    .getChatHistoryDelegate()
                    .updateChatTitleAndWait(orbit.chatId, context.getString(R.string.orbit_chat_title, name))
            }
            ToolResult(
                toolName = SET_NAME,
                success = true,
                result = StringResultData(context.getString(R.string.orbit_tool_name_set, name)),
            )
        }
    }

    private fun failure(message: String): ToolResult =
        ToolResult(
            toolName = SET_NAME,
            success = false,
            result = StringResultData(message),
            error = message,
        )
}
