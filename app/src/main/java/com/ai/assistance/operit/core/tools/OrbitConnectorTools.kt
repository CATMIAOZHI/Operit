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
        description = "搜索可连接的外部服务（连接器，如 Gmail、Outlook、IMAP/SMTP 邮箱、GitHub、WebDAV 网盘、Cloudflare、Notion、米家智能家居等），看哪些已经连上；放一张某个连接器的卡片，让用户去连接。",
        parametersStructured = listOf(
            ToolParameterSchema("action", description = "search / request_connect", required = true),
            ToolParameterSchema("query", description = "search：服务名或要做的事，例如 gmail、qq邮箱、github、webdav、cloudflare、notion、米家、日历；不填列出全部", required = false),
            ToolParameterSchema("limit", "integer", "search：最多几个，1-$MAX_LIMIT，默认$DEFAULT_LIMIT", false),
            ToolParameterSchema("connector", description = "request_connect：要连接的连接器 id（来自 search）", required = false),
            ToolParameterSchema("account", description = "request_connect：要重新登录的账号（search 里标着 needs_sign_in 的账号）；连新账号不填", required = false),
        ),
        details = """
  - 已经清楚要用哪个服务时不用 search，直接 use_package：orbit_mijia（家里的灯和电器）、orbit_gmail、orbit_outlook、orbit_imap、orbit_github、orbit_webdav、orbit_cloudflare、orbit_notion；没连上时它会告诉你怎么请用户连接。
  - 不清楚用哪个（比如邮件、日历、通讯录可能在几个服务里），或上面没有的外部服务，先用 search 按名字或用途找。
  - 每个连接器就是一个工具包：connected=true 的，用 use_package 加载结果里的 package，再按它给的说明调用里面的工具。同一轮对话里加载过就不用再加载。
  - 账号标着 needs_sign_in 的要用户重新登录：用 request_connect 并填 account，卡片会请用户登录这个账号。
  - 没连上而用户想用时，用 request_connect 放这个连接器的卡片，用户点它直接开始登录授权，你不能替他登录。不确定用户要哪个服务（比如只说「连邮箱」）就先问一句。放完用一句话结束这一轮。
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
                            .put("accounts", JSONArray().apply {
                                accounts.forEach { a ->
                                    put(JSONObject()
                                        .put("account", a.email)
                                        .apply {
                                            if (c.mail != null || c.id == "imap") put("email", a.email)
                                            if (a.subtitle.isNotEmpty()) put("subtitle", a.subtitle)
                                            if (a.needsSignIn) put("needs_sign_in", true)
                                        })
                                }
                            })
                            .put("package", c.packageName))
                    }
                    val result = JSONObject().put("connectors", list).put("matched", found.size)
                        .put("catalog_size", OrbitConnectorCatalog.all.size)
                    if (found.isEmpty()) result.put("note", "No connector matches; try another name or what it is for.")
                    ToolResult(tool.name, true, StringResultData(result.toString()))
                }
                "request_connect" -> {
                    check(com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current()
                        .orbitForChat(caller)?.id == orbit.id) { "Cards only work in a chat with the user" }
                    val id = param("connector").orEmpty()
                    require(id.isNotEmpty()) { "connector is required: the id of one connector from search" }
                    val connector = requireNotNull(OrbitConnectorCatalog.byId(id)) { "Unknown connector \"$id\"; use an id from search" }
                    val account = param("account")?.takeIf { it.isNotEmpty() }?.let { wanted ->
                        val match = connector.accounts(context, orbit.id).firstOrNull { it.email.equals(wanted, ignoreCase = true) }
                        requireNotNull(match) { "$wanted is not a ${connector.name} account here; leave account empty to connect a new one" }
                        require(match.needsSignIn) { "$wanted is connected and working; it does not need signing in again" }
                        match
                    }
                    val result = JSONObject().put("card", "placed")
                        .put("note", "A card to ${if (account != null) "sign in to ${account.email} again" else "connect ${connector.name}"} " +
                            "is now in the chat; the user signs in from it. " +
                            "You get a note here once they have signed in from it; nothing if they skip it. " +
                            "End this turn with one short line.")
                        .put(OrbitChatCards.KEY, OrbitChatCards.openPage(orbit.id, OrbitChatCards.PAGE_CONNECTORS)
                            .put("connector", connector.id).apply {
                                account?.let {
                                    put("account", it.email)
                                    if (it.id.isNotEmpty()) put("account_id", it.id)
                                }
                            })
                    ToolResult(tool.name, true, StringResultData(result.toString()))
                }
                else -> error("Unknown action \"${param("action").orEmpty()}\". Use search or request_connect.")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(tool.name, false, StringResultData(""), error = e.message ?: e.toString())
        }
    }
}
