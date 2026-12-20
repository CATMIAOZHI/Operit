package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.tools.mcp.MCPManager
import com.ai.assistance.operit.core.tools.mcp.MCPToolExecutor
import com.ai.assistance.operit.core.tools.packTool.PackageManager
import com.ai.assistance.operit.data.mcp.MCPLocalServer
import com.ai.assistance.operit.data.mcp.isRuntimeActivationAllowed
import com.ai.assistance.operit.data.mcp.runWithMcpRuntimeActivationGuard
import com.ai.assistance.operit.data.mcp.plugins.MCPBridgeClient
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolInvocation
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.model.ToolValidationResult
import com.ai.assistance.operit.ui.common.displays.MessageContentParser
import com.ai.assistance.operit.ui.permissions.ToolPermissionSystem
import com.ai.assistance.operit.util.stream.splitBy
import com.ai.assistance.operit.util.stream.stream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking

/**
 * Handles the extraction and execution of AI tools from responses Supports real-time streaming
 * extraction and execution of tools
 */
class AIToolHandler private constructor(private val context: Context) {

    companion object {
        private const val TAG = "AIToolHandler"

        @Volatile private var INSTANCE: AIToolHandler? = null

        fun getInstance(context: Context): AIToolHandler {
            return INSTANCE
                    ?: synchronized(this) {
                        INSTANCE ?: AIToolHandler(context.applicationContext).also { INSTANCE = it }
                    }
        }
    }

    // Available tools registry
    private val availableTools = ConcurrentHashMap<String, ToolExecutor>()
    private val toolHooks = CopyOnWriteArrayList<AIToolHook>()

    private val defaultToolsRegistered = AtomicBoolean(false)
    private val registrationLock = Any()

    // Tool permission system
    private val toolPermissionSystem = ToolPermissionSystem.getInstance(context)

    /** Get the tool permission system for UI use */
    fun getToolPermissionSystem(): ToolPermissionSystem {
        return toolPermissionSystem
    }
    
    fun unregisterTool(toolName: String) {
        availableTools.remove(toolName)
    }

    /**
     * Registers a hook for tool call lifecycle events and pre-execution interception.
     * Hook callbacks must be lightweight.
     */
    fun addToolHook(hook: AIToolHook) {
        if (!toolHooks.contains(hook)) {
            toolHooks.add(hook)
        }
    }

    /** Removes a previously registered tool hook. */
    fun removeToolHook(hook: AIToolHook) {
        toolHooks.remove(hook)
    }

    /** Clears all registered tool hooks. */
    fun clearToolHooks() {
        toolHooks.clear()
    }

    /** Whether a registered hook may block a call by its arguments (see [AIToolHook.mayIntercept]). */
    fun hooksMayIntercept(): Boolean = toolHooks.any { it.mayIntercept }

    /** Dispatches lifecycle hook callbacks safely. */
    private inline fun notifyHooks(eventName: String, action: (AIToolHook) -> Unit) {
        toolHooks.forEach { hook ->
            try {
                action(hook)
            } catch (e: Exception) {
                AppLogger.w(TAG, "AIToolHook callback failed at $eventName", e)
            }
        }
    }

    /** Notify that a tool call request is received. */
    fun notifyToolCallRequested(tool: AITool) {
        notifyHooks("onToolCallRequested") { it.onToolCallRequested(tool) }
    }

    /** Ask hooks whether the tool call should continue. */
    fun checkToolInterception(tool: AITool): AIToolHookDecision {
        val targetName = if (tool.name == "package_proxy") {
            tool.parameters.firstOrNull { it.name == "tool_name" }?.value.orEmpty().trim()
        } else tool.name
        if (ChatTodoTool.isDisabled(targetName)) {
            return AIToolHookDecision.Block(context.getString(R.string.chat_todo_tool_disabled))
        }
        com.ai.assistance.operit.core.tools.phone.PhoneControlTools.legacyBlockReason(tool)?.let {
            return AIToolHookDecision.Block(it)
        }
        toolHooks.forEach { hook ->
            val decision =
                    try {
                        hook.onToolCallIntercept(tool)
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "AIToolHook interception failed at onToolCallIntercept", e)
                        return AIToolHookDecision.Block(
                                "Tool hook callback failed at onToolCallIntercept."
                        )
                    }
            when (decision) {
                AIToolHookDecision.Allow -> Unit
                is AIToolHookDecision.Block -> return decision
            }
        }
        return AIToolHookDecision.Allow
    }

    /** Build the standard result returned when a hook blocks a tool call. */
    fun buildToolInterceptionResult(
            toolName: String,
            decision: AIToolHookDecision.Block
    ): ToolResult {
        return ToolResult(
                toolName = toolName,
                success = false,
                result = StringResultData(""),
                error = decision.reason
        )
    }

    /** Notify that permission check finished for a tool call. */
    fun notifyToolPermissionChecked(tool: AITool, granted: Boolean, reason: String? = null) {
        notifyHooks("onToolPermissionChecked") { it.onToolPermissionChecked(tool, granted, reason) }
    }

    /** Notify that actual tool execution starts. */
    fun notifyToolExecutionStarted(tool: AITool) {
        notifyHooks("onToolExecutionStarted") { it.onToolExecutionStarted(tool) }
    }

    /** Notify that a tool execution result is produced. */
    fun notifyToolExecutionResult(tool: AITool, result: ToolResult) {
        notifyHooks("onToolExecutionResult") { it.onToolExecutionResult(tool, result) }
    }

    /** Notify that tool execution throws an exception. */
    fun notifyToolExecutionError(tool: AITool, throwable: Throwable) {
        notifyHooks("onToolExecutionError") { it.onToolExecutionError(tool, throwable) }
    }

    /** Notify that a tool request lifecycle is finished. */
    fun notifyToolExecutionFinished(tool: AITool) {
        notifyHooks("onToolExecutionFinished") { it.onToolExecutionFinished(tool) }
    }

    /**
     * Get all registered tool names
     */
    fun getAllToolNames(): List<String> {
        return availableTools.keys.toList().sorted()
    }
    /**
     * Get human-readable description for a tool by name.
     * Used by the tool selector UI to help users understand each tool's purpose.
     */
    fun getToolDescription(toolName: String): String {
        return toolPermissionSystem.getOperationDescription(AITool(name = toolName))
    }



    /** Force refresh permission request state Can be called if permission dialog is not showing */
    fun refreshPermissionState(): Boolean {
        return toolPermissionSystem.refreshPermissionRequestState()
    }

    // 工具注册的唯一方法 - 提供完整信息的注册
    fun registerTool(
            name: String,
            descriptionGenerator: ((AITool) -> String)? = null,
            executor: ToolExecutor
    ) {
        availableTools[name] = executor

        // 注册描述生成器（如果提供）
        if (descriptionGenerator != null) {
            toolPermissionSystem.registerOperationDescription(name, descriptionGenerator)
        }
    }

    // 添加重载方法接受函数式接口作为executor的便捷写法
    fun registerTool(
            name: String,
            descriptionGenerator: ((AITool) -> String)? = null,
            parallel: (AITool) -> Boolean = { false },
            executor: (AITool) -> ToolResult
    ) {
        registerTool(
                name = name,
                descriptionGenerator = descriptionGenerator,
                executor =
                        object : ToolExecutor {
                            override fun invoke(tool: AITool): ToolResult {
                                return executor(tool)
                            }

                            override fun supportsParallelCalls(tool: AITool): Boolean = parallel(tool)
                        }
        )
    }

    /**
     * Registers a tool written as a suspend function. Its stream runs in the caller's coroutine,
     * so stopping the turn cancels it; plain [ToolExecutor.invoke] callers still get a blocking call.
     */
    fun registerSuspendTool(
            name: String,
            descriptionGenerator: ((AITool) -> String)? = null,
            parallel: (AITool) -> Boolean = { false },
            executor: suspend (AITool) -> ToolResult
    ) {
        registerTool(
                name = name,
                descriptionGenerator = descriptionGenerator,
                executor =
                        object : ToolExecutor {
                            override fun invoke(tool: AITool): ToolResult =
                                    runBlocking(ToolExecutionManager.toolRuntimeContextElement()) {
                                        executor(tool)
                                    }

                            override fun invokeAndStream(tool: AITool): Flow<ToolResult> =
                                    flow { emit(executor(tool)) }

                            override fun supportsParallelCalls(tool: AITool): Boolean = parallel(tool)
                        }
        )
    }

    /**
     * Registers a tool whose work blocks a thread (sleeps, latches, futures). It runs on an IO
     * thread that is interrupted when the turn stops, so those waits end at once instead of running
     * the action to its end; plain [ToolExecutor.invoke] callers still block as before.
     */
    fun registerInterruptibleTool(
            name: String,
            descriptionGenerator: ((AITool) -> String)? = null,
            executor: (AITool) -> ToolResult
    ) {
        registerTool(
                name = name,
                descriptionGenerator = descriptionGenerator,
                executor =
                        object : ToolExecutor {
                            override fun invoke(tool: AITool): ToolResult = executor(tool)

                            override fun invokeAndStream(tool: AITool): Flow<ToolResult> =
                                    flow {
                                        emit(kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                                            executor(tool)
                                        })
                                    }
                        }
        )
    }

    // Register all default tools
    fun registerDefaultTools() {
        if (defaultToolsRegistered.get()) return
        synchronized(registrationLock) {
            if (defaultToolsRegistered.get()) return
            registerAllTools(this, context)
            defaultToolsRegistered.set(true)
        }
    }

    // Package manager instance (lazy initialized)
    private var packageManagerInstance: PackageManager? = null

    /** Gets or creates the package manager instance */
    fun getOrCreatePackageManager(): PackageManager {
        return packageManagerInstance
                ?: run {
                    packageManagerInstance = PackageManager.getInstance(context, this)
                    packageManagerInstance!!
                }
    }

    /** Replace a tool invocation in the response with its result */
    private fun replaceToolInvocation(
            response: String,
            invocation: ToolInvocation,
            result: String
    ): String {
        val before = response.substring(0, invocation.responseLocation.first)
        val after = response.substring(invocation.responseLocation.last + 1)

        return "$before\n**Tool Result [${invocation.tool.name}]:** \n$result\n$after"
    }

    /**
     * Unescapes XML special characters
     * @param input The XML escaped string
     * @return Unescaped string
     */
    private fun unescapeXml(input: String): String {
        var result = input

        // 处理 CDATA 标记
        if (result.startsWith("<![CDATA[") && result.endsWith("]]>")) {
            result = result.substring(9, result.length - 3)
        }

        // 即使没有完整的 CDATA 标记，也尝试清理末尾的 ]]> 和开头的 <![CDATA[
        if (result.endsWith("]]>")) {
            result = result.substring(0, result.length - 3)
        }

        if (result.startsWith("<![CDATA[")) {
            result = result.substring(9)
        }

        return result.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
    }

    /** Reset the tool execution state */
    fun reset() {
        synchronized(registrationLock) {
            availableTools.clear()
            packageManagerInstance = null
            defaultToolsRegistered.set(false)
        }
    }

    /**
     * Get a registered tool executor by name
     * @param toolName The name of the tool
     * @return The tool executor or null if not found
     */
    fun getToolExecutor(toolName: String): ToolExecutor? {
        // The terminal's old package names ("super_admin:terminal") reach the built-in terminal.
        // A connector's reserved tool names always reach Orbit's own executors.
        if (OrbitConnectorPackages.isReserved(toolName)) return OrbitConnectorPackages.executor(toolName)
        return availableTools[toolName] ?: availableTools[TerminalTools.canonical(toolName)]
    }

    private fun isMcpServiceActive(packageName: String): Boolean {
        val localServer = MCPLocalServer.getInstance(context)
        var acquiredClient: MCPBridgeClient? = null
        return runBlocking {
            runWithMcpRuntimeActivationGuard(
                    isAllowed = { localServer.isRuntimeActivationAllowed(packageName) },
                    onRevoked = { acquiredClient?.unspawn() },
            ) {
                val client =
                        MCPManager.getInstance(context).getOrCreateClient(packageName)
                                ?: return@runWithMcpRuntimeActivationGuard false
                acquiredClient = client
                val serviceInfo = client.getServiceInfo()
                        ?: return@runWithMcpRuntimeActivationGuard false
                serviceInfo.active && serviceInfo.ready
            } ?: false
        }
    }


    /**
     * Returns a tool executor if available.
     * If missing, it will:
     * - Ensure default tools are registered (idempotent)
     * - Auto-activate a package when the name looks like 'packName:toolName'
     */
    fun getToolExecutorOrActivate(requestedName: String): ToolExecutor? {
        // The terminal's old package names ("super_admin:terminal") reach the built-in terminal.
        val toolName = TerminalTools.canonical(requestedName)
        // A connector's reserved package names only ever reach Orbit's own executors: nothing else
        // registered under that name (an MCP server, a package) runs.
        if (OrbitConnectorPackages.isReserved(toolName)) {
            if (!defaultToolsRegistered.get()) {
                try {
                    registerDefaultTools()
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Failed to register default tools before executing tool $toolName", e)
                }
            }
            return OrbitConnectorPackages.executor(toolName)
        }
        var executor = availableTools[toolName]

        if (executor == null && !defaultToolsRegistered.get()) {
            try {
                registerDefaultTools()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to register default tools before executing tool $toolName", e)
            }
            executor = availableTools[toolName]
        }

        if (executor == null && toolName.contains(':')) {
            val packageName = toolName.substringBefore(':', missingDelimiterValue = "")
            if (packageName.isNotBlank()) {
                try {
                    val packageManager = getOrCreatePackageManager()
                    val isPackageAvailable = packageManager.getAvailablePackages().containsKey(packageName)
                    val isMcpAvailable = packageManager.getAvailableServerPackages().containsKey(packageName)
                    if (isPackageAvailable || isMcpAvailable) {
                        AppLogger.d(TAG, "Auto-activating package '$packageName' for tool $toolName")
                        packageManager.usePackage(packageName)
                        executor = availableTools[toolName]
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Failed to auto-activate package '$packageName' for tool $toolName", e)
                }
            }
        }

        if (executor != null && toolName.contains(':') && executor is MCPToolExecutor) {
            val packageName = toolName.substringBefore(':', missingDelimiterValue = "")
            if (packageName.isNotBlank()) {
                try {
                    val localServer = MCPLocalServer.getInstance(context)
                    if (!localServer.isRuntimeActivationAllowed(packageName)) {
                        AppLogger.d(
                            TAG,
                            "MCP server '$packageName' is unavailable or disabled; refusing executor for $toolName"
                        )
                        return null
                    }
                    val packageManager = getOrCreatePackageManager()
                    val isMcpAvailable =
                            packageManager.getAvailableServerPackages().containsKey(packageName)
                    if (isMcpAvailable && !isMcpServiceActive(packageName)) {
                        // Phase 4 guard: never auto-reactivate an MCP server that is disabled or
                        // no longer present in the effective MCP config (for example while legacy
                        // MCP reading is off).
                        // runCatching keeps the previous behavior if the lookup fails.
                        AppLogger.d(
                                TAG,
                                "MCP service '$packageName' is inactive while resolving $toolName, auto-reactivating package"
                        )
                        packageManager.usePackage(packageName)
                        executor = availableTools[toolName]
                    }
                } catch (e: Exception) {
                    AppLogger.e(
                            TAG,
                            "Failed to auto-reactivate MCP package '$packageName' for tool $toolName",
                            e
                    )
                }
            }
        }

        return executor
    }


    /** Executes a tool directly */
    fun executeTool(tool: AITool): ToolResult {
        notifyToolCallRequested(tool)
        when (val interception = checkToolInterception(tool)) {
            AIToolHookDecision.Allow -> Unit
            is AIToolHookDecision.Block -> {
                val interceptedResult = buildToolInterceptionResult(tool.name, interception)
                notifyToolExecutionResult(tool, interceptedResult)
                notifyToolExecutionFinished(tool)
                return interceptedResult
            }
        }

        val executor = getToolExecutorOrActivate(tool.name)

        if (executor == null) {
            val notFoundResult =
                    ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = StringResultData(""),
                            error = "Tool not found: ${tool.name}"
                    )
            notifyToolExecutionResult(tool, notFoundResult)
            notifyToolExecutionFinished(tool)
            return notFoundResult
        }

        return executeResolvedTool(tool, executor)
    }

    /**
     * Executes a tool with an already-resolved executor, never re-resolving (and possibly
     * replacing) it. Performs the same request notification, interception, validation and
     * lifecycle notifications as [executeTool]. Callers that classified the executor (for
     * example a JavaScript package marker check) must invoke this overload so the classified
     * executor is the one that runs.
     */
    fun executeToolWithExecutor(tool: AITool, executor: ToolExecutor): ToolResult {
        notifyToolCallRequested(tool)
        when (val interception = checkToolInterception(tool)) {
            AIToolHookDecision.Allow -> Unit
            is AIToolHookDecision.Block -> {
                val interceptedResult = buildToolInterceptionResult(tool.name, interception)
                notifyToolExecutionResult(tool, interceptedResult)
                notifyToolExecutionFinished(tool)
                return interceptedResult
            }
        }

        return executeResolvedTool(tool, executor)
    }

    /**
     * Executes a tool whose executor was already resolved. The caller is responsible for the
     * request notification and interception steps; this helper runs validation and the
     * invocation with the full result/error/finished lifecycle.
     */
    private fun executeResolvedTool(tool: AITool, executor: ToolExecutor): ToolResult {
        ToolExecutionManager.inspectToolParameters(tool, executor)
        // Validate parameters
        val validationResult = executor.validateParameters(tool)
        if (!validationResult.valid) {
            val validationFailedResult =
                    ToolResult(
                            toolName = tool.name,
                            success = false,
                            result = StringResultData(""),
                            error = validationResult.errorMessage
                    )
            notifyToolExecutionResult(tool, validationFailedResult)
            notifyToolExecutionFinished(tool)
            return validationFailedResult
        }

        notifyToolExecutionStarted(tool)
        return try {
            val result = executor.invoke(tool)
            notifyToolExecutionResult(tool, result)
            result
        } catch (e: Exception) {
            notifyToolExecutionError(tool, e)
            throw e
        } finally {
            notifyToolExecutionFinished(tool)
        }
    }

    /**
     * As [executeToolWithExecutor], but the tool runs through its suspending entry instead of
     * blocking, so cancelling the caller (stopping the turn) stops the tool too.
     */
    suspend fun executeToolWithExecutorSuspending(tool: AITool, executor: ToolExecutor): ToolResult {
        notifyToolCallRequested(tool)
        when (val interception = checkToolInterception(tool)) {
            AIToolHookDecision.Allow -> Unit
            is AIToolHookDecision.Block -> {
                val interceptedResult = buildToolInterceptionResult(tool.name, interception)
                notifyToolExecutionResult(tool, interceptedResult)
                notifyToolExecutionFinished(tool)
                return interceptedResult
            }
        }
        ToolExecutionManager.inspectToolParameters(tool, executor)
        val validationResult = executor.validateParameters(tool)
        if (!validationResult.valid) {
            val validationFailedResult =
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = validationResult.errorMessage
                )
            notifyToolExecutionResult(tool, validationFailedResult)
            notifyToolExecutionFinished(tool)
            return validationFailedResult
        }

        notifyToolExecutionStarted(tool)
        return try {
            // The last item of the stream is the final result.
            val result = executor.invokeAndStream(tool).last()
            notifyToolExecutionResult(tool, result)
            result
        } catch (e: Exception) {
            notifyToolExecutionError(tool, e)
            throw e
        } finally {
            notifyToolExecutionFinished(tool)
        }
    }

    /** Executes a tool and preserves intermediate streaming results when supported by the executor. */
    fun executeToolAndStream(tool: AITool): Flow<ToolResult> = flow {
        notifyToolCallRequested(tool)
        when (val interception = checkToolInterception(tool)) {
            AIToolHookDecision.Allow -> Unit
            is AIToolHookDecision.Block -> {
                val interceptedResult = buildToolInterceptionResult(tool.name, interception)
                notifyToolExecutionResult(tool, interceptedResult)
                notifyToolExecutionFinished(tool)
                emit(interceptedResult)
                return@flow
            }
        }

        val executor = getToolExecutorOrActivate(tool.name)

        if (executor == null) {
            val notFoundResult =
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = "Tool not found: ${tool.name}"
                )
            notifyToolExecutionResult(tool, notFoundResult)
            notifyToolExecutionFinished(tool)
            emit(notFoundResult)
            return@flow
        }

        ToolExecutionManager.inspectToolParameters(tool, executor)
        val validationResult = executor.validateParameters(tool)
        if (!validationResult.valid) {
            val validationFailedResult =
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = validationResult.errorMessage
                )
            notifyToolExecutionResult(tool, validationFailedResult)
            notifyToolExecutionFinished(tool)
            emit(validationFailedResult)
            return@flow
        }

        notifyToolExecutionStarted(tool)
        try {
            executor.invokeAndStream(tool).collect { result ->
                notifyToolExecutionResult(tool, result)
                emit(result)
            }
        } catch (e: Exception) {
            notifyToolExecutionError(tool, e)
            throw e
        } finally {
            notifyToolExecutionFinished(tool)
        }
    }
}

/** Interface for tool executors */
interface ToolExecutor {
    /** Optional declaration for diagnostics, tied to this executor instance. */
    fun parameterNames(tool: AITool): Set<String>? = null

    fun invoke(tool: AITool): ToolResult

    fun invokeAndStream(tool: AITool): Flow<ToolResult> = flow {
        emit(kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { invoke(tool) })
    }

    /**
     * Whether this call may run side by side with the other parallel calls of the same model turn.
     * Read in the calling chat's tool context, so an answer may depend on who calls. Only calls
     * that read things or touch nothing but their own state say yes; anything that writes, drives
     * the screen or a shared browser, or asks the user stays serial (the default).
     */
    fun supportsParallelCalls(tool: AITool): Boolean = false

    /**
     * Validates the parameters of a tool before execution Default implementation always returns
     * valid
     */
    fun validateParameters(tool: AITool): ToolValidationResult {
        return ToolValidationResult(valid = true)
    }
}

/**
 * Marks executors that run real JavaScript package (ToolPkg) tools. MCP tools and system tools
 * never implement this marker. The marker allows callers to distinguish an actual package tool
 * from an MCP tool that shares the same "server:tool" namespace without querying the package
 * catalog.
 */
interface JsPackageToolExecutorMarker {
    /** Whether the script this executor runs came from a built-in package when it was registered. */
    val registeredFromBuiltIn: Boolean get() = false
}
