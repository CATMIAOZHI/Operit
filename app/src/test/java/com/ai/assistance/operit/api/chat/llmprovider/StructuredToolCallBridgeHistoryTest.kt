package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Protocol-level regression tests for the structured message builder shared by the local-model
 * providers. Same invariant as [OpenAiToolCallHistoryTest]: a `tool` message may only answer a call
 * opened by the message right before its run. See issue #1027.
 */
class StructuredToolCallBridgeHistoryTest {
    private lateinit var logger: org.mockito.MockedStatic<com.ai.assistance.operit.util.AppLogger>

    @org.junit.Before
    fun mockLogger() {
        logger = org.mockito.Mockito.mockStatic(com.ai.assistance.operit.util.AppLogger::class.java)
    }

    @org.junit.After
    fun closeLogger() = logger.close()

    @Test
    fun `repaired ranged read keeps its original call ID beside grep`() {
        val messages = buildMessages(listOf(
            PromptTurn(kind = PromptTurnKind.USER, content = "Read and search."),
            PromptTurn(kind = PromptTurnKind.ASSISTANT,
                content = toolCall("read_file", "path" to "strings.xml", "start_line" to "395", "end_line" to "415") +
                    toolCall("grep_code", "path" to "strings.xml", "pattern" to "title")),
            PromptTurn(kind = PromptTurnKind.TOOL_RESULT,
                content = toolResult("grep_code", "GREP RESULT") + toolResult("read_file_part", "READ RESULT"))
        ))
        val calls = messages.at(1).getJSONArray("tool_calls")
        assertEquals("read_file", calls.getJSONObject(0).getJSONObject("function").getString("name"))
        assertEquals(calls.getJSONObject(1).getString("id"), messages.at(2).getString("tool_call_id"))
        assertEquals(calls.getJSONObject(0).getString("id"), messages.at(3).getString("tool_call_id"))
        assertEquals("READ RESULT", messages.at(3).getString("content"))
        assertFalse(messages.toString().contains("工具结果缺失"))
        assertToolResultsFollowTheirCalls(messages)
    }

    @Test
    fun `repair name matching shares execution rules across provider argument shapes`() {
        val args = JSONObject().put("path", "file").put("start_line", 1)
        val shapes = listOf(
            JSONObject().put("function", JSONObject().put("name", "read_file").put("arguments", args.toString())),
            JSONObject().put("name", "read_file").put("args", args),
            JSONObject().put("name", "read_file").put("input", args),
        )
        shapes.forEach { assertEquals("read_file_part", StructuredToolCallBridge.toolCallName(it)) }
        assertEquals("read_file", StructuredToolCallBridge.toolCallName(
            JSONObject().put("name", "read_file").put("args", JSONObject().put("path", "file"))))
        assertEquals("terminal", StructuredToolCallBridge.toolCallName(
            JSONObject().put("name", "super_admin::terminal").put("args", JSONObject().put("command", "pwd"))))
        val proxyArguments = JSONObject()
            .put("tool_name", "super_admin:terminal")
            .put("params", JSONObject().put("command", "pwd"))
        val proxyFunction = JSONObject()
            .put("name", "package_proxy")
            .put("arguments", proxyArguments.toString())
        assertEquals("terminal", StructuredToolCallBridge.toolCallName(JSONObject().put("function", proxyFunction)))
    }

    @Test
    fun `a terminal call saved under its old package name still gets its result`() {
        for (resultName in listOf("super_admin:terminal_wait", "terminal_wait")) {
            val messages =
                buildMessages(
                    listOf(
                        PromptTurn(kind = PromptTurnKind.USER, content = "Wait for it."),
                        PromptTurn(
                            kind = PromptTurnKind.ASSISTANT,
                            content = toolCall("super_admin:terminal_wait", "runId" to "r1")
                        ),
                        PromptTurn(kind = PromptTurnKind.TOOL_RESULT, content = toolResult(resultName, "DONE"))
                    )
                )
            val call = messages.at(1).getJSONArray("tool_calls").getJSONObject(0)
            assertEquals(call.getString("id"), messages.at(2).getString("tool_call_id"))
            assertEquals("DONE", messages.at(2).getString("content"))
            assertToolResultsFollowTheirCalls(messages)
        }
    }

    @Test
    fun `unanswered calls are closed before the trailing tool result text`() {
        val messages =
            buildMessages(
                listOf(
                    PromptTurn(kind = PromptTurnKind.USER, content = "Read both files."),
                    PromptTurn(
                        kind = PromptTurnKind.ASSISTANT,
                        content = toolCall("read_file", "path" to "a.txt") +
                            toolCall("read_file_part", "path" to "b.txt")
                    ),
                    PromptTurn(
                        kind = PromptTurnKind.TOOL_RESULT,
                        content = toolResult("read_file", "alpha") + "\nThe second read was skipped."
                    )
                )
            )

        assertEquals(listOf("user", "assistant", "tool", "tool", "user"), messages.roles())
        val placeholder = messages.at(3).getString("content")
        assertEquals(
            StructuredToolCallBridge.unmatchedToolResultContent(
                "tool_result_partial_batch",
                "read_file_part"
            ),
            placeholder
        )
        assertFalse(placeholder.contains("用户取消"))
        assertEquals("The second read was skipped.", messages.at(4).getString("content"))
        assertToolResultsFollowTheirCalls(messages)
    }

    @Test
    fun `tool results are paired by tool name when they come back out of order`() {
        val messages =
            buildMessages(
                listOf(
                    PromptTurn(kind = PromptTurnKind.USER, content = "Do both."),
                    PromptTurn(
                        kind = PromptTurnKind.ASSISTANT,
                        content = toolCall("list_files", "path" to ".") +
                            toolCall("calculate", "expression" to "1+1")
                    ),
                    PromptTurn(
                        kind = PromptTurnKind.TOOL_RESULT,
                        content = toolResult("calculate", "2") + toolResult("list_files", "a.txt")
                    )
                )
            )

        val toolCalls = messages.at(1).getJSONArray("tool_calls")
        assertEquals(
            toolCalls.getJSONObject(1).getString("id"),
            messages.at(2).getString("tool_call_id")
        )
        assertEquals(
            toolCalls.getJSONObject(0).getString("id"),
            messages.at(3).getString("tool_call_id")
        )
        assertToolResultsFollowTheirCalls(messages)
    }

    @Test
    fun `unmatched result does not consume an unrelated open call`() {
        val openToolCalls =
            mutableListOf(
                StructuredToolCallBridge.OpenToolCall("first-id", "first"),
                StructuredToolCallBridge.OpenToolCall("second-id", "second")
            )

        val matched =
            StructuredToolCallBridge.consumeMatchingToolCalls(
                openToolCalls,
                listOf("missing", "first")
            )

        assertEquals(listOf(1), matched.map { it.resultIndex })
        assertEquals(listOf("first-id"), matched.map { it.call.id })
        assertEquals(listOf("second"), openToolCalls.map { it.matchingName })
    }

    @Test
    fun `a call read again under its built-in name still pairs with the result saved under the package-style name`() {
        val openToolCalls = mutableListOf(
            StructuredToolCallBridge.OpenToolCall("call-1", "browser_navigate"),
            StructuredToolCallBridge.OpenToolCall("call-2", "orbit_vault:orbit_vault"),
        )
        val matched = StructuredToolCallBridge.consumeMatchingToolCalls(openToolCalls,
            listOf("browser:browser_goto", "orbit_vault"))
        assertEquals(listOf("call-1", "call-2"), matched.map { it.call.id })
        assertTrue(openToolCalls.isEmpty())
    }

    @Test
    fun `a real package tool keeps its own result next to the built-in of the folded name`() {
        val openToolCalls = mutableListOf(
            StructuredToolCallBridge.OpenToolCall("builtin", "browser_navigate"),
            StructuredToolCallBridge.OpenToolCall("package", "browser:browser_goto"),
        )
        val matched = StructuredToolCallBridge.consumeMatchingToolCalls(openToolCalls, listOf("browser:browser_goto"))
        assertEquals(listOf("package"), matched.map { it.call.id })
        assertEquals(listOf("builtin"), openToolCalls.map { it.id })
    }

    @Test
    fun `a whole batch of one tool pairs in call order whichever of its names each side reads as`() {
        // Calls as read today, results as saved; a call reads as the package-style name or the
        // built-in depending on today's packages and rules, not on what it ran as.
        fun pair(calls: List<String>, results: List<String>) =
            StructuredToolCallBridge.consumeMatchingToolCalls(
                calls.mapIndexed { i, name -> StructuredToolCallBridge.OpenToolCall("call-$i", name) }.toMutableList(),
                results,
            ).map { it.resultIndex to it.call.id }
        val inOrder = listOf(0 to "call-0", 1 to "call-1")
        // The package was removed after the first call ran as it.
        assertEquals(inOrder, pair(listOf("browser_navigate", "browser_navigate"), listOf("browser:browser_goto", "browser_navigate")))
        // Only the first of two package-style calls is repaired today.
        assertEquals(inOrder, pair(listOf("browser_navigate", "browser:browser_goto"), listOf("browser_navigate", "browser:browser_goto")))
        // Both ran as the package-style name before the repair existed.
        assertEquals(inOrder, pair(listOf("browser_navigate", "browser:browser_goto"), listOf("browser:browser_goto", "browser:browser_goto")))
        // Both ran as the built-in; a package of that name was installed later.
        assertEquals(inOrder, pair(listOf("browser:browser_goto", "browser_navigate"), listOf("browser_navigate", "browser_navigate")))
        // An older version saved the denied package call's result first; the names still tell them apart.
        assertEquals(listOf(0 to "call-1", 1 to "call-0"),
            pair(listOf("browser_navigate", "browser:browser_goto"), listOf("browser:browser_goto", "browser_navigate")))
    }

    @Test
    fun `Gemini package proxy result matches concrete tool and retains proxy identity`() {
        val geminiFunctionCall =
            JSONObject().apply {
                put("name", "package_proxy")
                put(
                    "args",
                    JSONObject().apply {
                        put("tool_name", "extended_http_tools:http_request")
                    }
                )
            }
        val openToolCalls =
            mutableListOf(
                StructuredToolCallBridge.OpenToolCall(
                    id = geminiFunctionCall.getString("name"),
                    matchingName = StructuredToolCallBridge.toolCallName(geminiFunctionCall),
                )
            )

        val matched =
            StructuredToolCallBridge.consumeMatchingToolCalls(
                openToolCalls,
                listOf("extended_http_tools:http_request")
            )

        assertEquals(1, matched.size)
        assertEquals("package_proxy", matched.single().call.id)
        assertTrue(openToolCalls.isEmpty())
    }

    @Test
    fun `Claude package proxy result matches concrete tool from input`() {
        val claudeToolUse =
            JSONObject().apply {
                put("type", "tool_use")
                put("name", "package_proxy")
                put(
                    "input",
                    JSONObject().apply {
                        put("tool_name", "extended_http_tools:http_request")
                    }
                )
            }

        val openToolCalls =
            mutableListOf(
                StructuredToolCallBridge.OpenToolCall(
                    id = "claude-tool-use-id",
                    matchingName = StructuredToolCallBridge.toolCallName(claudeToolUse),
                )
            )
        val matched =
            StructuredToolCallBridge.consumeMatchingToolCalls(
                openToolCalls,
                listOf("extended_http_tools:http_request")
            )

        assertEquals(1, matched.size)
        assertEquals("claude-tool-use-id", matched.single().call.id)
        assertTrue(openToolCalls.isEmpty())
    }

    @Test
    fun `OpenAI package proxy result matches concrete target from arguments`() {
        val openAiProxyCall =
            JSONObject().apply {
                put("id", "openai-package-proxy-id")
                put(
                    "function",
                    JSONObject().apply {
                        put("name", "package_proxy")
                        put(
                            "arguments",
                            JSONObject().apply {
                                put("tool_name", "files_pkg:read")
                                put("params", JSONObject().apply { put("path", "a.txt") }.toString())
                            }.toString()
                        )
                    }
                )
            }
        val openToolCalls =
            mutableListOf(
                StructuredToolCallBridge.OpenToolCall(
                    id = openAiProxyCall.getString("id"),
                    matchingName = StructuredToolCallBridge.toolCallName(openAiProxyCall),
                )
            )

        val matched =
            StructuredToolCallBridge.consumeMatchingToolCalls(
                openToolCalls,
                listOf("files_pkg:read")
            )

        assertEquals(1, matched.size)
        assertEquals("openai-package-proxy-id", matched.single().call.id)
        assertTrue(openToolCalls.isEmpty())
    }

    @Test
    fun `old CLI mode proxy call still matches the result saved under its target`() {
        val legacyProxyCall = JSONObject()
            .put("id", "cli-proxy-id")
            .put("function", JSONObject().put("name", "proxy").put("arguments",
                JSONObject().put("tool_name", "list_files").put("params", JSONObject().put("path", "/sdcard").toString()).toString()))
        val openToolCalls = mutableListOf(
            StructuredToolCallBridge.OpenToolCall(
                id = "cli-proxy-id",
                matchingName = StructuredToolCallBridge.toolCallName(legacyProxyCall),
            )
        )

        val matched = StructuredToolCallBridge.consumeMatchingToolCalls(openToolCalls, listOf("list_files"))

        assertEquals("cli-proxy-id", matched.single().call.id)
        assertTrue(openToolCalls.isEmpty())

        // Execution repaired it to read_file_part and saved the result under that name.
        val repaired = JSONObject().put("function", JSONObject().put("name", "proxy").put("arguments",
            JSONObject().put("tool_name", "read_file")
                .put("params", JSONObject().put("path", "a.txt").put("start_line", 3).toString()).toString()))
        assertEquals("read_file_part", StructuredToolCallBridge.toolCallName(repaired))

        // The target written at the end of params instead of as tool_name, which execution recovered.
        val flattened = JSONObject().put("function", JSONObject().put("name", "proxy").put("arguments",
            JSONObject().put("params", "{\"path\":\"a.txt\"}, {\"tool_name\":\"read_file\"}").toString()))
        assertEquals("read_file", StructuredToolCallBridge.toolCallName(flattened))

        // Loose params the old execution still accepted keep their declared target.
        val loose = JSONObject().put("function", JSONObject().put("name", "proxy").put("arguments",
            JSONObject().put("tool_name", "read_file").put("params", "{path:'a.txt'}").toString()))
        assertEquals("read_file", StructuredToolCallBridge.toolCallName(loose))
    }

    @Test
    fun `built-in tool channel compiles tool turns into plain roles`() {
        val compiled =
            StructuredToolCallBridge.compileHistoryForProvider(
                listOf(
                    PromptTurn(kind = PromptTurnKind.SYSTEM, content = "You are a helpful assistant."),
                    PromptTurn(kind = PromptTurnKind.USER, content = "Use the package."),
                    PromptTurn(
                        kind = PromptTurnKind.TOOL_CALL,
                        content = toolCall("use_package", "package_name" to "qwen_draw")
                    ),
                    PromptTurn(
                        kind = PromptTurnKind.TOOL_RESULT,
                        content = toolResult("use_package", "activated")
                    )
                ),
                useToolCall = false
            )

        assertEquals(
            listOf(
                PromptTurnKind.SYSTEM,
                PromptTurnKind.USER,
                PromptTurnKind.ASSISTANT,
                PromptTurnKind.USER
            ),
            compiled.map { it.kind }
        )
    }

    private fun buildMessages(history: List<PromptTurn>): JSONArray =
        JSONArray(
            StructuredToolCallBridge.buildMessagesJson(history, preserveThinkInHistory = false)
        )

    private fun toolCall(name: String, vararg params: Pair<String, String>): String {
        val body = params.joinToString("") { (key, value) ->
            "<param name=\"$key\">$value</param>"
        }
        return "<tool name=\"$name\">$body</tool>"
    }

    private fun toolResult(name: String, content: String): String =
        "<tool_result name=\"$name\" status=\"success\"><content>$content</content></tool_result>"

    private fun JSONArray.at(index: Int): JSONObject = getJSONObject(index)

    private fun JSONArray.roles(): List<String> =
        (0 until length()).map { at(it).getString("role") }

    private fun assertToolResultsFollowTheirCalls(messages: JSONArray) {
        val pendingCallIds = mutableSetOf<String>()
        for (index in 0 until messages.length()) {
            val message = messages.at(index)
            when (message.getString("role")) {
                "tool" ->
                    assertTrue(
                        "message $index answers a call that was never opened before it",
                        pendingCallIds.remove(message.getString("tool_call_id"))
                    )

                "assistant" -> {
                    assertTrue(
                        "message $index leaves calls $pendingCallIds unanswered",
                        pendingCallIds.isEmpty()
                    )
                    val toolCalls = message.optJSONArray("tool_calls") ?: JSONArray()
                    for (callIndex in 0 until toolCalls.length()) {
                        pendingCallIds.add(toolCalls.getJSONObject(callIndex).getString("id"))
                    }
                }

                else ->
                    assertTrue(
                        "message $index leaves calls $pendingCallIds unanswered",
                        pendingCallIds.isEmpty()
                    )
            }
        }
        assertTrue("history ends with unanswered calls $pendingCallIds", pendingCallIds.isEmpty())
    }
}
