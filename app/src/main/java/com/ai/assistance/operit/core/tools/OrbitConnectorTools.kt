package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.features.orbit.OrbitChatCards
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitMemoryScope
import org.json.JSONArray
import org.json.JSONObject

/** Finds connectors (Gmail, Outlook, and more later) and puts a card that takes the user to connect one. */
internal object OrbitConnectorTools {
    const val NAME = "orbit_connectors"
    private const val DEFAULT_LIMIT = 8
    private const val MAX_LIMIT = 20

    val prompt = ToolPrompt(
        name = NAME,
        description = "搜索可连接的外部服务（连接器，例如 Gmail、Outlook 的邮件、日历、通讯录），看哪些已经连上；放一张卡片带用户去连接。",
        parametersStructured = listOf(
            ToolParameterSchema("action", description = "search / open_page", required = true),
            ToolParameterSchema("query", description = "search：服务名或要做的事，例如 gmail、邮件、日历、通讯录；不填列出全部", required = false),
            ToolParameterSchema("limit", "integer", "search：最多几个，1-$MAX_LIMIT，默认$DEFAULT_LIMIT", false),
            ToolParameterSchema("connector", description = "open_page：要连接的连接器 id（来自 search），可不填", required = false),
        ),
        details = """
  - 连接器很多，不会都列在这里；用户提到邮件、日历、通讯录或其他外部服务时，先用 search 按名字或用途找。
  - 结果里 connected=true 的，用 tools 列出的工具直接做事；没连上的，这些工具你看不到。
  - 没连上而用户想用时，用 open_page 放一张卡片，用户点它进入连接器页，自己登录授权。你不能替他登录。放完用一句话结束这一轮；连上后下一轮就能看到对应工具。
""",
    )

    fun execute(context: Context, tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext {
        try {
            val caller = ToolExecutionManager.currentToolRuntimeContext()?.callerChatId
            val orbit = checkNotNull(OrbitMemoryScope.owner(context, caller)) { "This is not an Orbit chat" }
            fun param(name: String) = tool.parameters.firstOrNull { it.name == name }?.value?.trim()
            when (param("action")) {
                "search" -> {
                    val limit = param("limit")?.toIntOrNull()?.coerceIn(1, MAX_LIMIT) ?: DEFAULT_LIMIT
                    val found = OrbitConnectorCatalog.search(param("query").orEmpty())
                    val list = JSONArray()
                    found.take(limit).forEach { c ->
                        val accounts = c.accounts(context, orbit.id)
                        list.put(JSONObject().put("id", c.id).put("name", c.name).put("summary", c.summary)
                            .put("capabilities", JSONArray(c.capabilities))
                            .put("connected", accounts.isNotEmpty())
                            .put("accounts", JSONArray(accounts))
                            .put("tools", JSONArray(c.tools)))
                    }
                    val result = JSONObject().put("connectors", list).put("matched", found.size)
                        .put("catalog_size", OrbitConnectorCatalog.all.size)
                    if (found.isEmpty()) result.put("note", "No connector matches; try another name or what it is for.")
                    ToolResult(tool.name, true, StringResultData(result.toString()))
                }
                "open_page" -> {
                    check(com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current()
                        .orbitForChat(caller) != null) { "Cards only work in a chat with the user" }
                    val connector = param("connector")?.takeIf { it.isNotEmpty() }?.let { id ->
                        requireNotNull(OrbitConnectorCatalog.byId(id)) { "Unknown connector \"$id\"; use an id from search" }
                    }
                    val result = JSONObject().put("card", "placed")
                        .put("note", "A card that opens the connectors page is now in the chat; the user signs in there. " +
                            "End this turn with one short line.")
                        .put(OrbitChatCards.KEY, OrbitChatCards.openPage(orbit.id, OrbitChatCards.PAGE_CONNECTORS)
                            .apply { connector?.let { put("connector", it.id) } })
                    ToolResult(tool.name, true, StringResultData(result.toString()))
                }
                else -> error("Unknown action \"${param("action").orEmpty()}\". Use search or open_page.")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(tool.name, false, StringResultData(""), error = e.message ?: e.toString())
        }
    }
}
