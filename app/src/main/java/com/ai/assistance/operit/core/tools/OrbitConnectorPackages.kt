package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitMailAccounts
import com.ai.assistance.operit.features.orbit.OrbitMemoryScope
import kotlinx.coroutines.withContext

/**
 * A connected connector is one more package for Orbit: `use_package orbit_gmail` gives its tools'
 * descriptions, and they are called through package_proxy as `orbit_gmail:mail` and so on. The
 * native tool list never changes when an account is connected or removed, so the prompt (and its
 * cache) stays the same however many connectors there are.
 *
 * The tools are the mail and calendar tools, run with only that service's accounts in reach
 * ([OrbitMailAccounts.Scope]). Sending a mail or changing the calendar still only makes a card
 * ([com.ai.assistance.operit.features.orbit.OrbitConnectorSend]), stored under the native tool's name.
 */
internal object OrbitConnectorPackages {
    enum class Kind(val suffix: String, val canonical: String, val acts: Boolean) {
        MAIL("mail", OrbitMailTools.MAIL, false),
        SEND("mail_send", OrbitMailTools.SEND, true),
        CALENDAR("calendar", OrbitCalendarTools.CALENDAR, false),
        CHANGE("calendar_change", OrbitCalendarTools.CHANGE, true),
    }

    class Alias(val connector: OrbitConnectorCatalog.Connector, val kind: Kind)

    /** What use_package gives: [ok] false with the reason when it cannot be loaded here. */
    class Loaded(val ok: Boolean, val text: String)

    private fun prompt(kind: Kind): ToolPrompt = when (kind) {
        Kind.MAIL -> OrbitMailTools.prompt
        Kind.SEND -> OrbitMailTools.sendPrompt
        Kind.CALENDAR -> OrbitCalendarTools.prompt
        Kind.CHANGE -> OrbitCalendarTools.changePrompt
    }

    private fun connectors() = OrbitConnectorCatalog.all.filter { it.mail != null }

    /** "orbit_gmail:mail_send" and the like, or null for any other tool. */
    fun alias(toolName: String?): Alias? {
        val name = toolName?.trim() ?: return null
        val pkg = name.substringBefore(':', "")
        if (pkg.isEmpty()) return null
        val connector = connectors().firstOrNull { it.packageName == pkg } ?: return null
        val kind = Kind.entries.firstOrNull { it.suffix == name.substringAfter(':') } ?: return null
        return Alias(connector, kind)
    }

    /** The mail or calendar tool [toolName] stands for, or [toolName] itself. */
    fun canonical(toolName: String): String = alias(toolName)?.kind?.canonical ?: toolName

    /** A connector tool that only reads or tidies the user's own mailbox and calendar (no card). */
    fun isReadTool(toolName: String): Boolean = alias(toolName)?.kind?.acts == false

    fun isPackage(name: String?): Boolean = name != null && connectors().any { it.packageName == name.trim() }

    /** Runs [block] with only [alias]'s service's accounts in reach. */
    suspend fun <T> scoped(alias: Alias, block: suspend () -> T): T =
        withContext(OrbitMailAccounts.Scope(requireNotNull(alias.connector.mail))) { block() }

    /**
     * The connector tools' executors, by name. They are looked up here before the shared tool
     * registry ([executor]), so the reserved names always run Orbit's own code: an MCP server or
     * package that takes the same name can neither replace nor remove them.
     */
    @Volatile private var executors: Map<String, ToolExecutor> = emptyMap()

    fun executor(toolName: String): ToolExecutor? = executors[toolName.trim()]

    /** A tool under a connector's reserved package name ("orbit_gmail:…"), declared or not. */
    fun isReserved(toolName: String): Boolean =
        isPackage(toolName.trim().substringBefore(':', "").takeIf { it.isNotEmpty() })

    /** Every connector tool name, for Orbit's tool permission list. */
    val toolNames: List<String> by lazy {
        connectors().flatMap { c -> Kind.entries.map { "${c.packageName}:${it.suffix}" } }
    }

    /** Builds the connector tools once; each call reads its Orbit and accounts when it runs. */
    fun register(context: Context) {
        if (executors.isNotEmpty()) return
        val app = context.applicationContext
        executors = connectors().flatMap { connector ->
            Kind.entries.map { kind ->
                val alias = Alias(connector, kind)
                "${connector.packageName}:${kind.suffix}" to object : ToolExecutor {
                    override fun invoke(tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext { run(app, alias, tool) }
                    // Collected in the tool call's coroutine, so stopping the chat stops the wait.
                    override fun invokeAndStream(tool: AITool): kotlinx.coroutines.flow.Flow<ToolResult> =
                        kotlinx.coroutines.flow.flow { emit(run(app, alias, tool)) }
                }
            }
        }.toMap()
    }

    private suspend fun run(context: Context, alias: Alias, tool: AITool): ToolResult {
        val native = tool.copy(name = alias.kind.canonical)
        val result = scoped(alias) {
            when (alias.kind) {
                Kind.MAIL -> OrbitMailTools.run(context, native)
                // These two only ever make a card; the card reads the package name to keep the service.
                Kind.SEND -> OrbitMailTools.runSend(context, tool)
                Kind.CALENDAR -> OrbitCalendarTools.run(context, native)
                Kind.CHANGE -> OrbitCalendarTools.runChange(context, tool)
            }
        }
        return if (result.toolName == tool.name) result else result.copy(toolName = tool.name)
    }

    /** What use_package returns for [packageName], or null when it is not a connector package. */
    suspend fun use(context: Context, packageName: String, callerChatId: String?): Loaded? {
        val connector = connectors().firstOrNull { it.packageName == packageName.trim() } ?: return null
        val orbit = OrbitMemoryScope.owner(context, callerChatId)
            ?: return Loaded(false, "Package '${connector.packageName}' is a connector and only works in an Orbit's chats.")
        val accounts = withContext(OrbitMailAccounts.Scope(requireNotNull(connector.mail))) {
            OrbitMailAccounts.list(context, orbit.id)
        }
        if (accounts.isEmpty()) {
            return Loaded(false, "${connector.name} is not connected. Place its card with orbit_connectors " +
                "action=request_connect connector=${connector.id}, so the user signs in.")
        }
        val pkg = connector.packageName
        val names = Regex("\\borbit_(mail_send|calendar_change|mail|calendar)\\b")
        fun rename(text: String) = text.replace(names) { "$pkg:${it.groupValues[1]}" }
        val text = buildString {
            appendLine("Using package: $pkg")
            appendLine("Description: ${connector.name} connector. ${connector.summary}")
            appendLine("Accounts: " + accounts.joinToString { if (it.needsSignIn) "${it.email} (needs signing in again)" else it.email })
            appendLine()
            appendLine("Available tools in this package:")
            Kind.entries.forEach { kind ->
                val p = prompt(kind)
                appendLine(p.copy(
                    name = "$pkg:${kind.suffix}",
                    description = rename(p.description),
                    parametersStructured = p.parametersStructured?.map { it.copy(description = rename(it.description)) },
                    details = rename(p.details),
                    notes = rename(p.notes),
                ).toString())
            }
        }
        return Loaded(true, text.trimEnd())
    }

    /** [use] for callers that cannot suspend. */
    fun useBlocking(context: Context, packageName: String, callerChatId: String?): Loaded? =
        if (!isPackage(packageName)) null
        else kotlinx.coroutines.runBlocking { use(context, packageName, callerChatId) }
}
