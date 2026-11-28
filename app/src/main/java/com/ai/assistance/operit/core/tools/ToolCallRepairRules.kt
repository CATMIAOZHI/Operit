package com.ai.assistance.operit.core.tools

import com.ai.assistance.operit.data.model.ToolParameter
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class ToolRepairArgument(val name: String, val value: JsonElement)

internal data class ToolRepairCall(
    val targetName: String,
    val arguments: List<ToolRepairArgument>,
    val proxyParameters: List<ToolParameter>? = null,
)

/** Rules are pure: no IO, permission decisions, model calls or mutation of the input. */
internal data class ToolCallRepairRule(
    val id: String,
    val apply: (ToolRepairCall) -> ToolRepairCall?,
)

internal object ToolCallRepairRules {
    private val repeatedTerminalSeparator = Regex("""^super_admin::+terminal$""")
    /** The terminal's run tool, by its built-in name or its old super_admin one. */
    internal val TERMINAL_RUN_NAMES = setOf(TerminalTools.RUN, TerminalTools.legacyName(TerminalTools.RUN))
    private val actionSuffix = Regex("""^([a-z][a-z0-9_]*):([a-z][a-z0-9_]*)$""")

    /**
     * Built-in tools that take an `action`. A model that reads "orbit_reading: where" writes
     * `orbit_reading:where`, which then looks like a package tool. Only repaired when no package
     * or MCP server has that name ([isPackageName]); the tool itself still checks the action.
     */
    private val actionTools: Set<String> by lazy {
        runCatching {
            com.ai.assistance.operit.core.config.SystemToolPrompts
                .getAllCategoriesEn(includeSubagentTools = false)
                .flatMap { it.tools }
                .filter { tool -> tool.parametersStructured.orEmpty().any { it.name == "action" } }
                .mapTo(hashSetOf()) { it.name }
        }.getOrDefault(emptySet())
    }

    /**
     * Whether a JS package or MCP server (installed, active or not) is called this, so its
     * `name:tool` is real. Set by the app once tools are registered; unset, nothing is repaired.
     */
    @Volatile
    internal var isPackageName: (String) -> Boolean = { true }

    /**
     * Built-in tools a model called as package tools, seen on a device: the built-in each one meant,
     * and the arguments it may carry (null: any). Only repaired when no package or MCP server has
     * that name and the proxy carried nothing but the tool name and params.
     */
    private val builtinAsPackage = mapOf(
        "orbit_vault:orbit_vault" to ("orbit_vault" to null),
        "browser:browser_goto" to ("browser_navigate" to setOf("url")),
    )

    /**
     * A tool name as saved history pairs calls with results: a call read again may now be repaired
     * to the built-in name ([builtinAsPackage]) while its saved result kept the name it ran under,
     * or the other way round once a package of that name is installed. Both sides map to one name.
     */
    fun historyName(name: String): String = builtinAsPackage[name]?.first ?: name

    // Name normalization precedes canonical-name rules. One pass, no retry loop.
    val ordered = listOf(
        ToolCallRepairRule(ToolCallRepairRouter.SPILLED_PARAMETER) { call -> splitSpilledParameter(call) },
        // Before the action rule, which would read the second half as an action.
        ToolCallRepairRule(ToolCallRepairRouter.BUILTIN_AS_PACKAGE) { call ->
            val (target, allowed) = builtinAsPackage[call.targetName] ?: return@ToolCallRepairRule null
            if (runCatching { isPackageName(call.targetName.substringBefore(':')) }.getOrDefault(true))
                return@ToolCallRepairRule null
            if (call.proxyParameters?.any { it.name != "tool_name" && it.name != "params" } == true)
                return@ToolCallRepairRule null
            if (allowed != null && call.arguments.any { it.name !in allowed }) return@ToolCallRepairRule null
            call.copy(targetName = target)
        },
        ToolCallRepairRule(ToolCallRepairRouter.ACTION_IN_TOOL_NAME) { call ->
            val match = actionSuffix.matchEntire(call.targetName) ?: return@ToolCallRepairRule null
            val (tool, action) = match.destructured
            if (tool !in actionTools) return@ToolCallRepairRule null
            if (runCatching { isPackageName(tool) }.getOrDefault(true)) return@ToolCallRepairRule null
            val given = call.arguments.filter { it.name == "action" }
            when {
                given.isEmpty() -> call.copy(targetName = tool,
                    arguments = listOf(ToolRepairArgument("action", JsonPrimitive(action))) + call.arguments)
                given.size == 1 && (given.single().value as? JsonPrimitive)?.content == action ->
                    call.copy(targetName = tool)
                else -> null
            }
        },
        // Before the finish alias, which then reads the action this moves out.
        ToolCallRepairRule(ToolCallRepairRouter.MEMORY_ACTION_IN_ARGUMENTS) { call -> liftNestedMemoryAction(call) },
        ToolCallRepairRule(ToolCallRepairRouter.MEMORY_FINISH_ALIAS) { call ->
            if (call.targetName != "memory_learning_action" || call.proxyParameters != null ||
                call.arguments.any { it.name !in setOf("action","arguments") } ||
                call.arguments.groupBy { it.name }.any { it.value.size != 1 } ||
                (call.arguments.singleOrNull { it.name == "action" }?.value as? JsonPrimitive)?.content != "memory_learning_finish")
                return@ToolCallRepairRule null
            val field = call.arguments.singleOrNull { it.name == "arguments" }
            if (field != null) {
                val raw = (field.value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return@ToolCallRepairRule null
                if (ToolCallRepairRouter.parseStrictJsonObject(raw)?.isEmpty() != true)
                    return@ToolCallRepairRule null
            }
            call.copy(targetName = "memory_learning_finish", arguments = emptyList())
        },
        ToolCallRepairRule(ToolCallRepairRouter.TERMINAL_SEPARATOR) { call ->
            // Any run of separators is the same typo; every other name stays untouched.
            if (repeatedTerminalSeparator.matches(call.targetName))
                call.copy(targetName = TerminalTools.legacyName(TerminalTools.RUN)) else null
        },
        ToolCallRepairRule(ToolCallRepairRouter.REDUNDANT_PACKAGE_NAME) { call ->
            val outer = call.proxyParameters
            val packageName = outer?.singleOrNull { it.name == "package_name" }?.value
            if (packageName != null && ':' in call.targetName &&
                packageName == call.targetName.substringBefore(':')) {
                call.copy(proxyParameters = checkNotNull(outer).filterNot { it.name == "package_name" })
            } else null
        },
        ToolCallRepairRule(ToolCallRepairRouter.READ_FILE_LINE_RANGE) { call ->
            if (call.targetName == "read_file" &&
                call.arguments.any { it.name == "start_line" || it.name == "end_line" })
                call.copy(targetName = "read_file_part") else null
        },
        ToolCallRepairRule(ToolCallRepairRouter.WRITE_FILE_NEW_ALIAS) { call ->
            // Seen on a device: write_file given create_file's `new`; without content it would
            // have written nothing (now refused), so the text is moved to where it is read.
            if (call.targetName != "write_file" || call.arguments.any { it.name == "content" })
                return@ToolCallRepairRule null
            if (call.arguments.count { it.name == "new" } != 1) return@ToolCallRepairRule null
            call.copy(arguments = call.arguments.map { if (it.name == "new") it.copy(name = "content") else it })
        },
        ToolCallRepairRule(ToolCallRepairRouter.TERMINAL_PROXY_YIELD) { call ->
            moveTerminalProxyNumber(call, "yieldMs", 0L..30_000L)
        },
        ToolCallRepairRule(ToolCallRepairRouter.TERMINAL_PROXY_TIMEOUT) { call ->
            // The terminal checks the value itself; this only puts it where it is read.
            moveTerminalProxyNumber(call, "timeoutMs", 1L..Long.MAX_VALUE)
        },
        ToolCallRepairRule(ToolCallRepairRouter.REDUNDANT_PARAMS_TOOL_NAME) { call ->
            // params repeating the proxy's own tool_name, seen as `params.tool_name` undeclared on
            // the terminal. Other package tools may take a tool_name of their own, so only this one.
            if (call.proxyParameters == null || call.targetName !in TERMINAL_RUN_NAMES) return@ToolCallRepairRule null
            val inner = call.arguments.filter { it.name == "tool_name" }
            if (inner.size != 1 || (inner.single().value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    != call.targetName) return@ToolCallRepairRule null
            call.copy(arguments = call.arguments.filterNot { it.name == "tool_name" })
        },
        ToolCallRepairRule(ToolCallRepairRouter.TERMINAL_TIMEOUT) { call ->
            if (call.targetName !in TERMINAL_RUN_NAMES) return@ToolCallRepairRule null
            val alias = call.arguments.singleOrNull { it.name == "timeout" }
                ?: return@ToolCallRepairRule null
            val rawTimeout = (alias.value as? JsonPrimitive)?.content?.toLongOrNull()
                ?: return@ToolCallRepairRule null
            // Legacy millisecond aliases remain unchanged. Small integral values have an explicit
            // seconds compatibility range; the ambiguous gap is deliberately not guessed.
            val timeout = when (rawTimeout) {
                in 3..300 -> rawTimeout * 1_000
                in 3_000..Int.MAX_VALUE.toLong() -> rawTimeout
                else -> return@ToolCallRepairRule null
            }
            val canonical = call.arguments.filter { it.name == "timeoutMs" }
            if (canonical.size > 1 || (canonical.size == 1 &&
                (canonical.single().value as? JsonPrimitive)?.content?.toLongOrNull() != timeout)) {
                return@ToolCallRepairRule null
            }
            call.copy(arguments = if (canonical.isEmpty()) {
                call.arguments.map {
                    if (it.name != "timeout") it else it.copy(name = "timeoutMs",
                        value = if (rawTimeout == timeout) it.value
                            else if ((it.value as JsonPrimitive).isString) JsonPrimitive(timeout.toString())
                            else JsonPrimitive(timeout))
                }
            } else {
                call.arguments.filterNot { it.name == "timeout" }
            })
        },
        ToolCallRepairRule(ToolCallRepairRouter.MEMORY_ARGUMENT_ALIAS) { call ->
            if (call.targetName !in MEMORY_REVIEW_TOOLS) return@ToolCallRepairRule null
            val action = (call.arguments.singleOrNull { it.name == MEMORY_ACTION_FIELD }?.value
                as? JsonPrimitive)?.content
            if (action == null || action !in MEMORY_CONTENT_ACTIONS) return@ToolCallRepairRule null
            val field = call.arguments.singleOrNull { it.name == MEMORY_ARGUMENT_FIELD }
                ?: return@ToolCallRepairRule null
            val raw = (field.value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return@ToolCallRepairRule null
            val renamed = renameMemoryArgumentAlias(raw) ?: return@ToolCallRepairRule null
            call.copy(arguments = call.arguments.map {
                if (it.name == MEMORY_ARGUMENT_FIELD) it.copy(value = JsonPrimitive(renamed)) else it
            })
        },
        // Last, after the fixes above read the old name: the terminal tools are built in now.
        ToolCallRepairRule(ToolCallRepairRouter.LEGACY_TERMINAL_NAME) { call ->
            val canonical = TerminalTools.canonical(call.targetName)
            if (canonical !in TerminalTools.names) return@ToolCallRepairRule null
            // A proxy that also names the old package keeps no package for a built-in tool.
            val outer = call.proxyParameters
            val strayPackage = outer?.filter { it.name == "package_name" }
                ?.takeIf { it.isNotEmpty() && it.all { p -> p.value.trim() == "super_admin" } }
            // Any other field around the call (another package, an unknown key) is left for the proxy
            // to refuse as before: package_proxy would otherwise drop it on the way to a direct call.
            if (outer != null && outer.any { it.name !in setOf("tool_name", "params", "package_name") ||
                    (it.name == "package_name" && strayPackage == null) }) return@ToolCallRepairRule null
            if (canonical == call.targetName && strayPackage == null) return@ToolCallRepairRule null
            call.copy(targetName = canonical,
                proxyParameters = if (strayPackage == null) outer else outer?.filterNot { it.name == "package_name" })
        },
    )
}

/**
 * A terminal option written next to tool_name instead of inside params moves into params, when
 * it is a whole number in [range] and params does not already say something else.
 */
private fun moveTerminalProxyNumber(call: ToolRepairCall, name: String, range: LongRange): ToolRepairCall? {
    if (call.targetName !in ToolCallRepairRules.TERMINAL_RUN_NAMES) return null
    val outer = call.proxyParameters ?: return null
    val misplaced = outer.singleOrNull { it.name == name } ?: return null
    val value = misplaced.value.toLongOrNull()?.takeIf { it in range } ?: return null
    val existing = call.arguments.filter { it.name == name }
    if (existing.size > 1 || existing.any {
        (it.value as? JsonPrimitive)?.content?.toLongOrNull() != value
    }) return null
    return call.copy(
        proxyParameters = outer.filterNot { it.name == name },
        arguments = if (existing.isNotEmpty()) call.arguments else
            call.arguments + ToolRepairArgument(name, JsonPrimitive(value)),
    )
}

/**
 * Tools this was seen on. Their values are short notes written by the model, never file content
 * or commands, where such tags can be the text itself. Add a tool only with the same evidence.
 */
private val SPILLED_PARAMETER_TOOLS = setOf("orbit_submit_monitor_result")

/** The value's own closing tag, then the next parameter opened, and nothing after it. */
private fun spilledParameterTail(name: String) = Regex(
    "</" + Regex.escape(name) + ">\\s*<parameter\\s+name=\"([A-Za-z_][A-Za-z0-9_]{0,63})\"" +
        "(?:\\s+[A-Za-z_][A-Za-z0-9_-]*=\"[^\"<>]*\")*\\s*>\\s*\\z")

/**
 * A model that loses the call format at the end of a long value closes the value itself and opens
 * the next parameter as text: `...</observation>\n<parameter name="userMessage">`. That parameter
 * then never arrives. Only this exact end is repaired: the tags come off the value, and the
 * parameter they name, which must not be in the call, is added empty, as it arrived. Text after
 * the opening tag, the tags anywhere else in a value, or the same end twice over is left alone.
 */
private fun splitSpilledParameter(call: ToolRepairCall): ToolRepairCall? {
    if (call.targetName !in SPILLED_PARAMETER_TOOLS) return null
    if (call.arguments.groupBy { it.name }.any { it.value.size != 1 }) return null
    val names = call.arguments.mapTo(hashSetOf()) { it.name }
    val arguments = ArrayList<ToolRepairArgument>(call.arguments.size + 1)
    for (argument in call.arguments) {
        val text = (argument.value as? JsonPrimitive)?.takeIf { it.isString }?.content
        // Nearly every value stops at the first check, before a pattern is built for it.
        val pattern = text?.takeIf { "<parameter" in it }?.let { spilledParameterTail(argument.name) }
        val tail = pattern?.find(checkNotNull(text))
        val head = tail?.let { checkNotNull(text).substring(0, it.range.first).trimEnd() }
        // One repair leaves nothing for a second one: a value that would still end this way is not touched.
        if (tail == null || head == null || pattern.find(head) != null || !names.add(tail.groupValues[1])) {
            arguments += argument
            continue
        }
        arguments += argument.copy(value = JsonPrimitive(head))
        arguments += ToolRepairArgument(tail.groupValues[1], JsonPrimitive(""))
    }
    return if (arguments.size == call.arguments.size) null else call.copy(arguments = arguments)
}

private const val MEMORY_ACTION_FIELD = "action"
private const val MEMORY_ARGUMENT_FIELD = "arguments"
private const val MEMORY_ALIASED_KEY = "new_text"
private const val MEMORY_CANONICAL_KEY = "content"

/**
 * Both model-visible entry points carry the same contract: `action` plus one opaque `arguments`
 * object, executed by the same [com.ai.assistance.operit.api.chat.library.MemoryLearningActions].
 * `memory_review` is deliberately absent: its parameters are flat, with no `arguments` object.
 */
private val MEMORY_REVIEW_TOOLS = setOf("memory_learning_action", "learning_manage")

/**
 * Seen on a device: the action written inside `arguments`, with the tool's own name (or nothing)
 * as the action, e.g. action=memory_learning_action, arguments={"action":"lesson_change",...}.
 * The tool then refused an unknown action. Only that shape moves the inner action out; a real
 * action outside, any other field, a proxy call or a duplicate key leaves the call alone.
 */
private fun liftNestedMemoryAction(call: ToolRepairCall): ToolRepairCall? {
    if (call.targetName !in MEMORY_REVIEW_TOOLS || call.proxyParameters != null) return null
    if (call.arguments.any { it.name != MEMORY_ACTION_FIELD && it.name != MEMORY_ARGUMENT_FIELD }) return null
    if (call.arguments.groupBy { it.name }.any { it.value.size != 1 }) return null
    val outer = call.arguments.singleOrNull { it.name == MEMORY_ACTION_FIELD }
    if (outer != null && (outer.value as? JsonPrimitive)?.content?.trim() != call.targetName) return null
    val field = call.arguments.singleOrNull { it.name == MEMORY_ARGUMENT_FIELD } ?: return null
    val raw = (field.value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val inner = ToolCallRepairRouter.parseStrictJsonObject(raw) ?: return null
    val action = (inner[MEMORY_ACTION_FIELD] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
    if (action.isNullOrEmpty() || action in MEMORY_REVIEW_TOOLS) return null
    return call.copy(arguments = listOf(
        ToolRepairArgument(MEMORY_ACTION_FIELD, JsonPrimitive(action)),
        ToolRepairArgument(MEMORY_ARGUMENT_FIELD, JsonPrimitive(JsonObject(inner - MEMORY_ACTION_FIELD).toString())),
    ))
}

/** Only these actions read the argument object's `content`, so only these gain from the rename. */
private val MEMORY_CONTENT_ACTIONS = setOf(
    "memory_change", "skill_create", "skill_write", "skill_patch", "skill_remove_file",
)

/**
 * The review tool takes one opaque argument object, so a model can reach for the old_text/new_text
 * pair that diff-style editors use. `content` is the only key the tool reads, and an edit sent as
 * `new_text` is applied as an empty replacement, which deletes the matched text instead of
 * rewriting it. Sending both keys is ambiguous, so nothing is rewritten in that case, and the same
 * strict object parse the proxy path uses rejects duplicate keys instead of collapsing them.
 */
private fun renameMemoryArgumentAlias(raw: String): String? {
    val target = ToolCallRepairRouter.parseStrictJsonObject(raw) ?: return null
    if (target.containsKey(MEMORY_CANONICAL_KEY)) return null
    val alias = target[MEMORY_ALIASED_KEY] as? JsonPrimitive ?: return null
    if (!alias.isString) return null
    return JsonObject(target.map { (key, value) ->
        if (key == MEMORY_ALIASED_KEY) MEMORY_CANONICAL_KEY to value else key to value
    }.toMap()).toString()
}
