package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitCloudflareBox
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitConnectorSend
import com.ai.assistance.operit.features.orbit.OrbitGitHubBox
import com.ai.assistance.operit.features.orbit.OrbitImapBox
import com.ai.assistance.operit.features.orbit.OrbitMailAccounts
import com.ai.assistance.operit.features.orbit.OrbitMemoryScope
import com.ai.assistance.operit.features.orbit.OrbitMijiaBox
import com.ai.assistance.operit.features.orbit.OrbitNotionBox
import com.ai.assistance.operit.features.orbit.OrbitWebDavBox
import kotlinx.coroutines.withContext

/**
 * Every connected connector is one more built-in package for Orbit: `use_package orbit_gmail` or
 * `use_package orbit_github` returns its tools, called as `orbit_gmail:mail`, `orbit_github:github`,
 * etc. The native tool list never changes when accounts are added or removed, preserving prompt
 * cache stability however many connectors exist.
 *
 * Read tools run directly; write/send tools ([ToolSpec.acts] = true) always produce a per-call
 * confirmation card ([OrbitConnectorSend]) and run only via [ToolSpec.runApproved] after user OK.
 * Mi Home's everyday control runs directly too, as its user expects of a light switch, and turns
 * into such a card by itself for locks, cameras, stoves and the like ([OrbitMijiaTools]).
 */
internal object OrbitConnectorPackages {
    class ToolSpec(
        val suffix: String,
        val canonical: String,
        val acts: Boolean,
        val prompt: ToolPrompt,
        val run: suspend (Context, AITool) -> ToolResult,
        val prepare: (suspend (Context, OrbitProfile, AITool) -> OrbitConnectorSend.Prepared)? = null,
        val runApproved: (suspend (Context, OrbitProfile, List<ToolParameter>) -> ToolResult)? = null,
    )

    class Alias(val connector: OrbitConnectorCatalog.Connector, val spec: ToolSpec)

    /** What use_package gives: [ok] false with the reason when it cannot be loaded here. */
    class Loaded(val ok: Boolean, val text: String)

    private val mailSpecs: List<ToolSpec> by lazy {
        listOf(
            ToolSpec("mail", OrbitMailTools.MAIL, false, OrbitMailTools.prompt, { c, t -> OrbitMailTools.run(c, t.copy(name = OrbitMailTools.MAIL)) }),
            ToolSpec("mail_send", OrbitMailTools.SEND, true, OrbitMailTools.sendPrompt, { c, t -> OrbitMailTools.runSend(c, t) },
                OrbitMailTools::prepare, OrbitMailTools::sendApproved),
            ToolSpec("calendar", OrbitCalendarTools.CALENDAR, false, OrbitCalendarTools.prompt, { c, t -> OrbitCalendarTools.run(c, t.copy(name = OrbitCalendarTools.CALENDAR)) }),
            ToolSpec("calendar_change", OrbitCalendarTools.CHANGE, true, OrbitCalendarTools.changePrompt, { c, t -> OrbitCalendarTools.runChange(c, t) },
                OrbitCalendarTools::prepare, OrbitCalendarTools::changeApproved),
        )
    }

    private val imapSpecs: List<ToolSpec> by lazy {
        listOf(
            ToolSpec("mail", OrbitImapTools.MAIL, false, OrbitImapTools.prompt, { c, t -> OrbitImapTools.run(c, t.copy(name = OrbitImapTools.MAIL)) }),
            ToolSpec("mail_send", OrbitImapTools.SEND, true, OrbitImapTools.sendPrompt, { c, t -> OrbitImapTools.runSend(c, t) },
                OrbitImapTools::prepare, OrbitImapTools::sendApproved),
        )
    }

    private val githubSpecs: List<ToolSpec> by lazy {
        listOf(
            ToolSpec("github", OrbitGitHubTools.READ, false, OrbitGitHubTools.prompt, { c, t -> OrbitGitHubTools.run(c, t.copy(name = OrbitGitHubTools.READ)) }),
            ToolSpec("github_act", OrbitGitHubTools.ACT, true, OrbitGitHubTools.actPrompt, { c, t -> OrbitGitHubTools.runAct(c, t) },
                OrbitGitHubTools::prepare, OrbitGitHubTools::runApproved),
        )
    }

    private val webdavSpecs: List<ToolSpec> by lazy {
        listOf(
            ToolSpec("webdav", OrbitWebDavTools.READ, false, OrbitWebDavTools.prompt, { c, t -> OrbitWebDavTools.run(c, t.copy(name = OrbitWebDavTools.READ)) }),
            ToolSpec("webdav_write", OrbitWebDavTools.WRITE, true, OrbitWebDavTools.writePrompt, { c, t -> OrbitWebDavTools.runWrite(c, t) },
                OrbitWebDavTools::prepare, OrbitWebDavTools::runApproved),
        )
    }

    private val cloudflareSpecs: List<ToolSpec> by lazy {
        listOf(
            ToolSpec("cloudflare", OrbitCloudflareTools.READ, false, OrbitCloudflareTools.prompt, { c, t -> OrbitCloudflareTools.run(c, t.copy(name = OrbitCloudflareTools.READ)) }),
            ToolSpec("cloudflare_act", OrbitCloudflareTools.ACT, true, OrbitCloudflareTools.actPrompt, { c, t -> OrbitCloudflareTools.runAct(c, t) },
                OrbitCloudflareTools::prepare, OrbitCloudflareTools::runApproved),
        )
    }

    private val notionSpecs: List<ToolSpec> by lazy {
        listOf(
            ToolSpec("notion", OrbitNotionTools.READ, false, OrbitNotionTools.prompt, { c, t -> OrbitNotionTools.run(c, t.copy(name = OrbitNotionTools.READ)) }),
            ToolSpec("notion_write", OrbitNotionTools.WRITE, true, OrbitNotionTools.writePrompt, { c, t -> OrbitNotionTools.runWrite(c, t) },
                OrbitNotionTools::prepare, OrbitNotionTools::runApproved),
        )
    }

    private val mijiaSpecs: List<ToolSpec> by lazy {
        listOf(
            ToolSpec("home", OrbitMijiaTools.HOME, false, OrbitMijiaTools.prompt, { c, t -> OrbitMijiaTools.run(c, t) }),
            ToolSpec("control", OrbitMijiaTools.CONTROL, false, OrbitMijiaTools.controlPrompt, { c, t -> OrbitMijiaTools.runControl(c, t) }),
            ToolSpec("control_confirm", OrbitMijiaTools.CONFIRM, true, OrbitMijiaTools.confirmPrompt, { c, t -> OrbitMijiaTools.runConfirm(c, t) },
                OrbitMijiaTools::prepare, OrbitMijiaTools::runApproved),
        )
    }

    fun specsFor(connector: OrbitConnectorCatalog.Connector): List<ToolSpec> = when {
        connector.mail != null -> mailSpecs
        connector.id == OrbitImapBox.CONNECTOR_ID -> imapSpecs
        connector.id == OrbitGitHubBox.CONNECTOR_ID -> githubSpecs
        connector.id == OrbitWebDavBox.CONNECTOR_ID -> webdavSpecs
        connector.id == OrbitCloudflareBox.CONNECTOR_ID -> cloudflareSpecs
        connector.id == OrbitNotionBox.CONNECTOR_ID -> notionSpecs
        connector.id == OrbitMijiaBox.CONNECTOR_ID -> mijiaSpecs
        else -> emptyList()
    }

    private fun connectors() = OrbitConnectorCatalog.all

    private val specsByCanonical: Map<String, ToolSpec> by lazy {
        (mailSpecs + imapSpecs + githubSpecs + webdavSpecs + cloudflareSpecs + notionSpecs + mijiaSpecs).associateBy { it.canonical }
    }

    fun specForCanonical(canonicalName: String?): ToolSpec? = canonicalName?.trim()?.let { specsByCanonical[it] }

    /** "orbit_gmail:mail_send", "orbit_github:github_act", etc., or null for any other tool. */
    fun alias(toolName: String?): Alias? {
        val name = toolName?.trim() ?: return null
        val pkg = name.substringBefore(':', "")
        if (pkg.isEmpty()) return null
        val connector = connectors().firstOrNull { it.packageName == pkg } ?: return null
        val spec = specsFor(connector).firstOrNull { it.suffix == name.substringAfter(':') } ?: return null
        return Alias(connector, spec)
    }

    /** The canonical tool name [toolName] stands for, or [toolName] itself. */
    fun canonical(toolName: String): String = alias(toolName)?.spec?.canonical ?: toolName

    /** A connector tool that only reads or tidies the user's own service data (no card). */
    fun isReadTool(toolName: String): Boolean = alias(toolName)?.spec?.acts == false

    fun isPackage(name: String?): Boolean = name != null && connectors().any { it.packageName == name.trim() }

    /** Runs [block] with only [alias]'s service's accounts in reach (for mail OAuth providers). */
    suspend fun <T> scoped(alias: Alias, block: suspend () -> T): T =
        alias.connector.mail?.let { provider -> withContext(OrbitMailAccounts.Scope(provider)) { block() } } ?: block()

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
        connectors().flatMap { c -> specsFor(c).map { "${c.packageName}:${it.suffix}" } }
    }

    /** Builds the connector tools once; each call reads its Orbit and accounts when it runs. */
    fun register(context: Context) {
        if (executors.isNotEmpty()) return
        val app = context.applicationContext
        executors = connectors().flatMap { connector ->
            specsFor(connector).map { spec ->
                val alias = Alias(connector, spec)
                "${connector.packageName}:${spec.suffix}" to object : ToolExecutor {
                    override fun invoke(tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext { run(app, alias, tool) }
                    // Collected in the tool call's coroutine, so stopping the chat stops the wait.
                    override fun invokeAndStream(tool: AITool): kotlinx.coroutines.flow.Flow<ToolResult> =
                        kotlinx.coroutines.flow.flow { emit(run(app, alias, tool)) }
                }
            }
        }.toMap()
    }

    private suspend fun run(context: Context, alias: Alias, tool: AITool): ToolResult {
        val result = scoped(alias) { alias.spec.run(context, tool) }
        return if (result.toolName == tool.name) result else result.copy(toolName = tool.name)
    }

    /** What use_package returns for [packageName], or null when it is not a connector package. */
    suspend fun use(context: Context, packageName: String, callerChatId: String?): Loaded? {
        val connector = connectors().firstOrNull { it.packageName == packageName.trim() } ?: return null
        val orbit = OrbitMemoryScope.owner(context, callerChatId)
            ?: return Loaded(false, "Package '${connector.packageName}' is a connector and only works in an Orbit's chats.")
        val accounts = connector.accounts(context, orbit.id)
        if (accounts.isEmpty()) {
            return Loaded(false, "${connector.name} is not connected. Place its card with orbit_connectors " +
                "action=request_connect connector=${connector.id}, so the user signs in.")
        }
        val pkg = connector.packageName
        val names = Regex("\\borbit_(mail_send|calendar_change|mail|calendar)\\b")
        fun rename(text: String) = if (connector.mail != null) text.replace(names) { "$pkg:${it.groupValues[1]}" } else text
        val text = buildString {
            appendLine("Using package: $pkg")
            appendLine("Description: ${connector.name} connector. ${connector.summary}")
            appendLine("Accounts: " + accounts.joinToString { if (it.needsSignIn) "${it.email} (needs signing in again)" else it.email })
            connector.mail?.let { provider ->
                OrbitMailAccounts.list(context, orbit.id).filter { it.provider == provider && it.aliases.isNotEmpty() }
                    .forEach { appendLine("Aliases of ${it.email}: ${it.aliases.joinToString()}") }
            }
            appendLine()
            appendLine("Available tools in this package:")
            specsFor(connector).forEach { spec ->
                val p = spec.prompt
                appendLine(p.copy(
                    name = "$pkg:${spec.suffix}",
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
