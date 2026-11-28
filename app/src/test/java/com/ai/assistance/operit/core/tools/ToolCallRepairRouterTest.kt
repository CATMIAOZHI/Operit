package com.ai.assistance.operit.core.tools

import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolInvocation
import com.ai.assistance.operit.data.model.ToolParameter
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolCallRepairRouterTest {
    @Test fun misplacedTerminalYieldIsMovedOnlyWhenUnambiguous() {
        for (value in listOf("0", "30000")) {
            val original = call("package_proxy", "tool_name" to "super_admin:terminal",
                "params" to """{"command":"echo ok"}""", "yieldMs" to value)
            val repair = ToolCallRepairRouter.route(original)!!
            assertEquals(listOf(ToolCallRepairRouter.TERMINAL_PROXY_YIELD,
                ToolCallRepairRouter.LEGACY_TERMINAL_NAME), repair.rules)
            assertEquals(AITool("terminal", listOf(ToolParameter("command", "echo ok"),
                ToolParameter("yieldMs", value))), repair.invocation.tool)
            assertNull(ToolCallRepairRouter.route(repair.invocation))
        }
        for (value in listOf("-1", "30001", "1.5", "abc")) {
            assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
                "params" to """{"command":"echo ok"}""", "yieldMs" to value)))
        }
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"yieldMs":5}""", "yieldMs" to "10")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "other:terminal",
            "params" to "{}", "yieldMs" to "10")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to "{}", "yieldMs" to "10", "yieldMs" to "10")))
        val same = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"yieldMs":10}""", "yieldMs" to "10"))!!
        assertEquals(AITool("terminal", listOf(ToolParameter("yieldMs", "10"))), same.invocation.tool)
    }
    @Test fun terminalSecondsCompatibilityConvertsAndChecksCanonicalConflict() {
        for (seconds in listOf(3,60,90,300)) {
            val result = ToolCallRepairRouter.route(call("terminal","timeout" to "$seconds"))!!.invocation
            assertEquals("${seconds*1000}",result.tool.parameters.single().value)
            assertNull(ToolCallRepairRouter.route(result))
        }
        assertNull(ToolCallRepairRouter.route(call("terminal","timeout" to "301")))
        assertNull(ToolCallRepairRouter.route(call("terminal","timeout" to "60","timeoutMs" to "60")))
        assertEquals(listOf(ToolParameter("timeoutMs","60000")),ToolCallRepairRouter.route(
            call("terminal","timeout" to "60","timeoutMs" to "60000"))!!.invocation.tool.parameters)
        val wrapped = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"timeout":90}"""))!!.invocation
        assertEquals(AITool("terminal", listOf(ToolParameter("timeoutMs", "90000"))), wrapped.tool)
    }

    @Test fun finishAliasRequiresEmptyInputAndRetainsIdentityAndTerminalSemantics() {
        val original = call("memory_learning_action","action" to "memory_learning_finish","arguments" to "{}")
        val result = ToolCallRepairRouter.route(original)!!.invocation
        assertEquals("memory_learning_finish",result.tool.name)
        assertTrue(result.tool.parameters.isEmpty())
        assertEquals(original.callId,result.callId)
        assertEquals(result.tool.name,ToolCallRepairRouter.terminalToolName(original))
        assertNull(ToolCallRepairRouter.route(result))
        for (raw in listOf("""{"name":"x"}""","null","", """{"a":1,"a":2}""")) {
            assertNull(ToolCallRepairRouter.route(call("memory_learning_action",
                "action" to "memory_learning_finish","arguments" to raw)))
        }
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action","action" to "memory_learning_finish","extra" to "x")))
        assertNull(ToolCallRepairRouter.route(call("learning_manage","action" to "memory_learning_finish","arguments" to "{}")))
    }
    private fun call(name: String, vararg params: Pair<String, String>) =
        ToolInvocation(AITool(name, params.map { ToolParameter(it.first, it.second) }),
            rawText = "original provider response", responseLocation = 4..12,
            callId = "call-7", invocationIndex = 2)

    @Test fun memoryActionWrittenInsideArgumentsMovesOut() {
        val original = call("memory_learning_action", "action" to "memory_learning_action",
            "arguments" to """{"action":"lesson_change","operation":"remove","old_text":"a \"b\"","limit":12000}""")
        val repair = ToolCallRepairRouter.route(original)!!
        assertEquals(listOf(ToolCallRepairRouter.MEMORY_ACTION_IN_ARGUMENTS), repair.rules)
        val parameters = repair.invocation.tool.parameters
        assertEquals("memory_learning_action", repair.invocation.tool.name)
        assertEquals(ToolParameter("action", "lesson_change"), parameters[0])
        val inner = JSONObject(parameters[1].value)
        assertFalse(inner.has("action"))
        assertEquals("a \"b\"", inner.getString("old_text"))
        assertEquals(12000, inner.getInt("limit"))
        assertEquals(original.callId, repair.invocation.callId)
        assertNull(ToolCallRepairRouter.route(repair.invocation))
        // No outer action at all is the same mistake.
        val bare = ToolCallRepairRouter.route(call("memory_learning_action",
            "arguments" to """{"action":"people_read","path":"LESSONS.md"}"""))!!.invocation.tool.parameters
        assertEquals(ToolParameter("action", "people_read"), bare[0])
        // Finish written inside, with nothing else, still reaches the finish tool.
        val finish = ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_learning_action",
            "arguments" to """{"action":"memory_learning_finish"}"""))!!
        assertEquals(listOf(ToolCallRepairRouter.MEMORY_ACTION_IN_ARGUMENTS, ToolCallRepairRouter.MEMORY_FINISH_ALIAS),
            finish.rules)
        assertEquals("memory_learning_finish", finish.invocation.tool.name)
        // A real action outside, extra fields, duplicates or broken JSON are left alone.
        for (params in listOf(
            arrayOf("action" to "memory_read", "arguments" to """{"action":"lesson_change"}"""),
            arrayOf("action" to "memory_learning_action", "arguments" to """{"operation":"remove"}"""),
            arrayOf("action" to "memory_learning_action", "arguments" to """{"action":"memory_learning_action"}"""),
            arrayOf("action" to "memory_learning_action", "arguments" to """{"action":7}"""),
            arrayOf("action" to "memory_learning_action", "arguments" to """{"action":"a","action":"b"}"""),
            arrayOf("action" to "memory_learning_action", "arguments" to """{"action":"lesson_change""""),
            arrayOf("action" to "memory_learning_action", "arguments" to """{"action":"lesson_change"}""", "extra" to "x"),
        )) assertNull(params.joinToString(), ToolCallRepairRouter.route(call("memory_learning_action", *params)))
        assertNull(ToolCallRepairRouter.route(call("memory_review", "action" to "memory_review",
            "arguments" to """{"action":"add"}""")))
    }

    @Test fun writeFileGivenCreateFilesNewGetsItAsContent() {
        val repair = ToolCallRepairRouter.route(call("write_file", "path" to "/a.md", "new" to "# text"))!!
        assertEquals(listOf(ToolCallRepairRouter.WRITE_FILE_NEW_ALIAS), repair.rules)
        assertEquals(listOf(ToolParameter("path", "/a.md"), ToolParameter("content", "# text")),
            repair.invocation.tool.parameters)
        assertNull(ToolCallRepairRouter.route(repair.invocation))
        assertNull(ToolCallRepairRouter.route(call("write_file", "path" to "/a.md", "new" to "x", "content" to "y")))
        assertNull(ToolCallRepairRouter.route(call("create_file", "path" to "/a.md", "new" to "x")))
    }

    @Test fun terminalTimeoutNextToToolNameMovesIntoParams() {
        // Seen on a device: timeoutMs and yieldMs both written beside tool_name.
        val repair = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"command":"ls"}""", "timeoutMs" to "60000", "yieldMs" to "15000"))!!
        assertEquals(listOf(ToolCallRepairRouter.TERMINAL_PROXY_YIELD,
            ToolCallRepairRouter.TERMINAL_PROXY_TIMEOUT, ToolCallRepairRouter.LEGACY_TERMINAL_NAME),
            repair.rules)
        assertEquals(AITool("terminal", listOf(ToolParameter("command", "ls"),
            ToolParameter("yieldMs", "15000"), ToolParameter("timeoutMs", "60000"))), repair.invocation.tool)
        assertNull(ToolCallRepairRouter.route(repair.invocation))
        for (value in listOf("0", "-5", "abc")) {
            assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
                "params" to """{"command":"ls"}""", "timeoutMs" to value)))
        }
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"command":"ls","timeoutMs":5000}""", "timeoutMs" to "60000")))
    }

    @Test fun toolNameRepeatedInsideParamsIsDroppedOnlyWhenItIsTheSame() {
        // Seen on a device: "Undeclared parameters: params.tool_name".
        val repair = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"command":"ls","tool_name":"super_admin:terminal"}"""))!!
        assertEquals(listOf(ToolCallRepairRouter.REDUNDANT_PARAMS_TOOL_NAME,
            ToolCallRepairRouter.LEGACY_TERMINAL_NAME), repair.rules)
        assertEquals(AITool("terminal", listOf(ToolParameter("command", "ls"))), repair.invocation.tool)
        val distinct = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"command":"ls","tool_name":"other:tool"}"""))!!
        assertEquals(listOf(ToolCallRepairRouter.LEGACY_TERMINAL_NAME), distinct.rules)
        assertEquals(AITool("terminal", listOf(ToolParameter("command", "ls"),
            ToolParameter("tool_name", "other:tool"))), distinct.invocation.tool)
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "pkg:tool",
            "params" to """{"tool_name":"pkg:tool"}""")))
        // Outside a proxy, a tool's own tool_name parameter is its business.
        assertNull(ToolCallRepairRouter.route(call("some_tool", "tool_name" to "some_tool")))
    }

    @Test fun actionWrittenIntoABuiltInToolNameMovesBackToItsParameter() {
        val packageNames = ToolCallRepairRules.isPackageName
        try {
            ToolCallRepairRules.isPackageName = { false }
            actionRepairCases()
            // A real package with a built-in tool's name keeps its own tools.
            ToolCallRepairRules.isPackageName = { it == "orbit_reading" }
            assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "orbit_reading:where", "params" to "{}")))
            ToolCallRepairRules.isPackageName = { error("package list unavailable") }
            assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "orbit_reading:where", "params" to "{}")))
        } finally {
            ToolCallRepairRules.isPackageName = packageNames
        }
        // Before the app says which packages exist, nothing is repaired.
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "orbit_reading:where", "params" to "{}")))
    }

    @Test fun builtInToolsCalledAsPackageToolsAreCalledDirectly() {
        val packageNames = ToolCallRepairRules.isPackageName
        try {
            ToolCallRepairRules.isPackageName = { false }
            val vault = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "orbit_vault:orbit_vault",
                "params" to """{"action":"env"}"""))!!
            assertEquals(listOf(ToolCallRepairRouter.BUILTIN_AS_PACKAGE), vault.rules)
            assertEquals(AITool("orbit_vault", listOf(ToolParameter("action", "env"))), vault.invocation.tool)
            val page = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "browser:browser_goto",
                "params" to """{"url":"https://example.com"}"""))!!
            assertEquals(AITool("browser_navigate", listOf(ToolParameter("url", "https://example.com"))), page.invocation.tool)
            // Anything beyond the url, or more than a clean proxy, is left alone.
            assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "browser:browser_goto",
                "params" to """{"url":"https://example.com","wait":"load"}""")))
            assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "browser:browser_goto",
                "params" to """{"url":"https://example.com"}""", "timeout" to "5")))
            // A real package of that name keeps its own tools.
            ToolCallRepairRules.isPackageName = { it == "browser" }
            assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "browser:browser_goto",
                "params" to """{"url":"https://example.com"}""")))
        } finally {
            ToolCallRepairRules.isPackageName = packageNames
        }
    }

    private fun actionRepairCases() {
        val where = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "orbit_reading:where",
            "params" to """{"book_id":"b1"}"""))!!
        assertEquals(listOf(ToolCallRepairRouter.ACTION_IN_TOOL_NAME), where.rules)
        assertEquals(AITool("orbit_reading", listOf(ToolParameter("action", "where"),
            ToolParameter("book_id", "b1"))), where.invocation.tool)
        assertNull(ToolCallRepairRouter.route(where.invocation))

        // A nested value keeps its JSON text when the call becomes direct.
        val wrapped = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "orbit_reading:write_comments",
            "params" to """{"chapter":3,"comments":[{"paragraph":1,"text":"hi"}]}"""))!!.invocation
        assertEquals("orbit_reading", wrapped.tool.name)
        assertEquals(listOf("action", "chapter", "comments"), wrapped.tool.parameters.map { it.name })
        assertEquals("write_comments", wrapped.tool.parameters[0].value)
        assertEquals("3", wrapped.tool.parameters[1].value)
        assertEquals("hi", org.json.JSONArray(wrapped.tool.parameters[2].value).getJSONObject(0).getString("text"))
        assertEquals("call-7", wrapped.callId)

        val direct = ToolCallRepairRouter.route(call("orbit_reading:catalog", "action" to "catalog"))!!.invocation
        assertEquals(AITool("orbit_reading", listOf(ToolParameter("action", "catalog"))), direct.tool)

        assertNull(ToolCallRepairRouter.route(call("orbit_reading:catalog", "action" to "read")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "some_package:where", "params" to "{}")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "read_file:where", "params" to "{}")))
    }

    @Test fun parameterOpenedAtTheEndOfTheOneBeforeIsRestoredOnlyInItsExactShape() {
        // The two shapes seen on a device: the next parameter opened as text, with nothing after it.
        for (tag in listOf("<parameter name=\"userMessage\">", "<parameter name=\"userMessage\" string=\"true\">")) {
            val repair = ToolCallRepairRouter.route(call("orbit_submit_monitor_result",
                "observation" to "daily 已记 2026-11-08。</observation>\n$tag", "decision" to "quiet"))!!
            assertEquals(listOf(ToolCallRepairRouter.SPILLED_PARAMETER), repair.rules)
            assertEquals(listOf(ToolParameter("observation", "daily 已记 2026-11-08。"),
                ToolParameter("userMessage", ""), ToolParameter("decision", "quiet")),
                repair.invocation.tool.parameters)
            assertEquals("call-7", repair.invocation.callId)
            assertNull(ToolCallRepairRouter.route(repair.invocation))
        }
        // Left alone: the parameter is already there, the closing tag is not the value's own, text
        // follows the opening tag, the tags are only mentioned, or the call repeats a name.
        for (params in listOf(
            listOf("observation" to "x</observation><parameter name=\"userMessage\">", "userMessage" to "hi"),
            listOf("observation" to "x</content><parameter name=\"userMessage\">"),
            listOf("observation" to "x</observation><parameter name=\"userMessage\">hello"),
            listOf("observation" to "x</observation><parameter name=\"userMessage\">hello</parameter>"),
            listOf("observation" to "x</observation><parameter name=\"userMessage\"></observation><parameter name=\"evidence\">",
                "decision" to "quiet"),
            listOf("observation" to "x</observation> and then <parameter name=\"userMessage\">"),
            listOf("observation" to "write <parameter name=\"userMessage\"> after it"),
            listOf("observation" to "x</observation><parameter name=\"bad name\">"),
            listOf("observation" to "x</observation><parameter name=\"u\">", "observation" to "y"),
        )) assertNull(ToolCallRepairRouter.route(call("orbit_submit_monitor_result", *params.toTypedArray())))
        // Any other tool keeps its values as they are: there the tags can be the content itself.
        assertNull(ToolCallRepairRouter.route(call("write_file", "path" to "/tmp/a.md",
            "content" to "<content>x</content><parameter name=\"append\">")))
        assertNull(ToolCallRepairRouter.route(call("write_file", "path" to "/tmp/a.md",
            "content" to "<content>x</content><parameter name=\"append\">true</parameter>")))
        // A value split off never needs a second pass of the earlier rules.
        val read = ToolCallRepairRouter.route(call("read_file",
            "path" to "/tmp/a.txt</path><parameter name=\"start_line\">"))
        assertNull(read)
    }

    @Test fun lineReadPreservesValuesAndProviderIdentity() {
        val original = call("read_file", "path" to "/tmp/a.txt", "environment" to "linux",
            "start_line" to "20", "end_line" to "30")
        val repaired = ToolCallRepairRouter.route(original)!!.invocation
        assertEquals("read_file_part", repaired.tool.name)
        assertEquals(original.tool.parameters, repaired.tool.parameters)
        assertEquals(original, repaired.copy(tool = original.tool))
        assertNull(ToolCallRepairRouter.route(repaired))
    }

    @Test fun eitherLineBoundarySelectsLineReaderWithoutGuessingValues() {
        for (parameter in listOf("start_line", "end_line")) {
            val original = call("read_file", "path" to "/tmp/a", parameter to "7")
            assertEquals(original.tool.parameters,
                ToolCallRepairRouter.route(original)!!.invocation.tool.parameters)
        }
    }

    @Test fun ordinaryReadsAndOtherToolsAreUnchanged() {
        assertNull(ToolCallRepairRouter.route(call("read_file", "path" to "/tmp/a")))
        assertNull(ToolCallRepairRouter.route(call("read_file_part", "start_line" to "2")))
        assertNull(ToolCallRepairRouter.route(call("other:read_file", "start_line" to "2")))
    }

    @Test fun malformedAndAmbiguousProxyCallsAreNotRepaired() {
        assertNull(ToolCallRepairRouter.route(call("package_proxy",
            "tool_name" to "super_admin:terminal", "params" to "not json")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy",
            "tool_name" to "super_admin:terminal", "tool_name" to "files_pkg:run", "params" to "{}")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy",
            "tool_name" to "super_admin:terminal")))
    }

    @Test fun repairLogDoesNotContainArgumentValuesOrRawResponse() {
        val original = call("read_file", "path" to "/secret/file", "start_line" to "42")
        val text = ToolCallRepairLogger.entry(ToolCallRepairRouter.route(original)!!, 123)
        val record = JSONObject(text)
        assertEquals("read_file", record.getString("originalToolName"))
        assertEquals("read_file_part", record.getString("targetToolName"))
        assertEquals("call-7", record.getString("callId"))
        assertEquals(ToolCallRepairRouter.READ_FILE_LINE_RANGE, record.getString("rule"))
        assertFalse(text.contains("/secret/file"))
        assertFalse(text.contains(original.rawText))
    }

    @Test fun repairedParametersAreCheckedAgainstActualToolDeclaration() {
        val original = call("read_file", "path" to "/tmp/a", "start_line" to "2", "unexpected" to "x")
        val routed = ToolCallRepairRouter.route(original)!!.invocation.tool
        val observer = ToolParameterObservation(routed, routed) { throw AssertionError(it) }
        observer.inspect(routed) { setOf("path", "environment", "start_line", "end_line") }
        assertEquals(listOf("unexpected"), observer.snapshot())
    }

    @Test fun terminalTimeoutAliasPreservesValueAndDoesNotAffectShell() {
        val original = call("terminal", "command" to "sleep 120", "timeout" to "180000")
        val repair = ToolCallRepairRouter.route(original)!!
        assertEquals("180000", repair.invocation.tool.parameters.single { it.name == "timeoutMs" }.value)
        assertEquals(original.rawText, repair.invocation.rawText)
        assertNull(ToolCallRepairRouter.route(repair.invocation))
        assertNull(ToolCallRepairRouter.route(call("super_admin:shell", "timeout" to "180000")))
        assertNull(ToolCallRepairRouter.route(call("terminal", "timeout" to "180seconds")))
    }

    @Test fun equalTimeoutAliasesAreDeduplicatedAndConflictsAreLeftAlone() {
        val same = call("terminal", "timeout" to "180000", "timeoutMs" to "180000")
        assertEquals(listOf(ToolParameter("timeoutMs", "180000")),
            ToolCallRepairRouter.route(same)!!.invocation.tool.parameters)
        assertNull(ToolCallRepairRouter.route(call("terminal",
            "timeout" to "180000", "timeoutMs" to "15000")))
        assertNull(ToolCallRepairRouter.route(call("terminal",
            "timeout" to "180000", "timeout" to "30000")))
        for (value in listOf("0", "-1", "2999", "2147483648", "null", "true", "3000.5")) {
            assertNull(value, ToolCallRepairRouter.route(call("terminal", "timeout" to value)))
        }
    }

    @Test fun composedRulesPreserveTerminalArgumentsAndAreLoggedTogether() {
        val original = call("package_proxy", "tool_name" to "super_admin::terminal",
            "package_name" to "super_admin",
            "params" to """{"command":"echo \"test\"","timeout":180000,"background":false}""")
        val repair = ToolCallRepairRouter.route(original)!!
        assertEquals(listOf(ToolCallRepairRouter.TERMINAL_SEPARATOR,
            ToolCallRepairRouter.REDUNDANT_PACKAGE_NAME, ToolCallRepairRouter.TERMINAL_TIMEOUT,
            ToolCallRepairRouter.LEGACY_TERMINAL_NAME), repair.rules)
        assertEquals(AITool("terminal", listOf(ToolParameter("command", "echo \"test\""),
            ToolParameter("timeoutMs", "180000"), ToolParameter("background", "false"))),
            repair.invocation.tool)
        assertNull(ToolCallRepairRouter.route(repair.invocation))
        val log = JSONObject(ToolCallRepairLogger.entry(repair, 123))
        assertEquals(4, log.getJSONArray("rules").length())
        assertEquals("super_admin::terminal", log.getString("originalToolName"))
        assertEquals("terminal", log.getString("targetToolName"))
        assertFalse(log.toString().contains("echo"))
    }

    @Test fun redundantPackageIsRemovedOnlyWhenExactlyMatching() {
        val target = "reading_companion:get_local_files"
        val original = call("package_proxy", "tool_name" to target,
            "package_name" to "reading_companion", "params" to "{ }")
        val repair = ToolCallRepairRouter.route(original)!!
        assertEquals(listOf(ToolCallRepairRouter.REDUNDANT_PACKAGE_NAME), repair.rules)
        assertEquals(AITool("package_proxy", listOf(ToolParameter("tool_name", target),
            ToolParameter("params", "{ }"))), repair.invocation.tool)
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to target,
            "package_name" to "another_package", "params" to "{}")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy",
            "tool_name" to "read_file", "params" to """{"start_line":1}""")))
    }

    @Test fun separatorRuleIsAnExactAllowlist() {
        for (name in listOf("super_admin::terminal", "super_admin:::terminal")) {
            assertEquals(name, "terminal",
                ToolCallRepairRouter.route(call(name))!!.invocation.tool.name)
        }
        for (name in listOf("super_admin::shell", "another::terminal",
            "super_admin::terminal_wait", "terminal")) {
            assertNull(ToolCallRepairRouter.route(call(name)))
        }
    }

    @Test fun flattenedProxyParamsRestoreTheToolNameAndItsArguments() {
        val inner = """{"command":"echo hi","timeoutMs":150000}"""
        for (params in listOf(
            """$inner, {"tool_name": "files_pkg:run"}""",
            """$inner, "tool_name": "files_pkg:run"}""",
        )) {
            val repair = ToolCallRepairRouter.route(call("package_proxy", "params" to params))!!
            assertEquals(listOf(ToolCallRepairRouter.PROXY_FLATTENED_TOOL_NAME), repair.rules)
            assertEquals("package_proxy", repair.invocation.tool.name)
            assertEquals("files_pkg:run",
                repair.invocation.tool.parameters.single { it.name == "tool_name" }.value)
            assertEquals(2, repair.invocation.tool.parameters.size)
            val args = JSONObject(repair.invocation.tool.parameters.single { it.name == "params" }.value)
            assertEquals("echo hi", args.getString("command"))
            assertEquals(150000, args.getInt("timeoutMs"))
            assertFalse(args.has("tool_name"))
            assertNull(ToolCallRepairRouter.route(repair.invocation))
            val log = JSONObject(ToolCallRepairLogger.entry(repair, 123))
            // No target was declared, so the log names the proxy tool the model actually called.
            assertEquals("package_proxy", log.getString("originalToolName"))
            assertEquals("files_pkg:run", log.getString("targetToolName"))
            assertEquals(ToolCallRepairRouter.PROXY_FLATTENED_TOOL_NAME, log.getString("rule"))
            assertFalse(log.toString().contains("echo hi"))
        }
    }

    @Test fun flattenedProxyShapeIsRejectedWhenItWouldNeedAGuess() {
        val inner = """{"command":"echo hi"}"""
        for (params in listOf(
            // Two candidate names: the first object would keep a tool_name of its own.
            """$inner, {"tool_name": "files_pkg:run"}, {"tool_name": "read_file"}""",
            // Missing separator, unseparated inside one object, and a brace inside the arguments.
            """$inner "tool_name": "files_pkg:run"}""",
            """{"command":"echo hi","tool_name":"files_pkg:run"}""",
            // An empty name cannot address anything.
            """$inner, {"tool_name": ""}""",
        )) {
            assertNull(params, ToolCallRepairRouter.route(call("package_proxy", "params" to params)))
        }
        // The recovered target must include its package.
        assertNull(ToolCallRepairRouter.route(call("package_proxy",
            "params" to """$inner, {"tool_name": "read_file"}""")))
    }

    @Test fun flattenedProxyParamsTolerateBracesInsideArguments() {
        // Braces inside the command text are common; they must not hide the shape from the rule.
        val params = """{"command":"echo ${'$'}{VAR}; awk '{print}'","timeoutMs":1}, "tool_name": "files_pkg:run"}"""
        val repair = ToolCallRepairRouter.route(call("package_proxy", "params" to params))!!
        assertEquals(listOf(ToolCallRepairRouter.PROXY_FLATTENED_TOOL_NAME), repair.rules)
        assertEquals("files_pkg:run",
            repair.invocation.tool.parameters.single { it.name == "tool_name" }.value)
        val args = JSONObject(repair.invocation.tool.parameters.single { it.name == "params" }.value)
        assertTrue(args.getString("command").contains("{VAR}"))
        assertTrue(args.getString("command").contains("'{print}'"))
        assertEquals(1, args.getInt("timeoutMs"))
        // An unclosed object stays unrepaired rather than being repaired with a truncated argument.
        assertNull(ToolCallRepairRouter.route(call("package_proxy",
            "params" to """{"command":"echo hi, "tool_name": "files_pkg:run"}""")))
    }

    @Test fun flattenedProxyRepairLeavesTheEnvelopeTheProxyParserRequires() {
        // The real gate is ToolRegistration.parseProxyInvocation, which needs an Android context and
        // is not reachable from a JVM test; this pins exactly the shape that gate accepts: one
        // non-blank tool_name, one params, a qualified target for package_proxy, and params that is
        // a JSON object.
        val repair = ToolCallRepairRouter.route(call("package_proxy",
            "params" to """{"command":"echo hi"}, {"tool_name": "files_pkg:run"}"""))!!
        val parameters = repair.invocation.tool.parameters
        assertEquals(2, parameters.size)
        assertEquals(setOf("tool_name", "params"), parameters.map { it.name }.toSet())
        val name = parameters.single { it.name == "tool_name" }.value
        assertTrue(name.isNotBlank())
        assertTrue(name.contains(':'))
        assertEquals(name, name.trim())
        assertTrue(parameters.single { it.name == "params" }.value.startsWith("{"))
    }

    @Test fun flattenedProxyTrailerToleratesWhitespaceOnBothShapes() {
        for (params in listOf(
            """{"command":"echo hi"} , "tool_name": "files_pkg:run"}""",
            """{"command":"echo hi"}, "tool_name": "files_pkg:run" }""",
            """{"command":"echo hi"}, {"tool_name": "files_pkg:run" }""",
        )) {
            assertEquals(params, "files_pkg:run",
                ToolCallRepairRouter.route(call("package_proxy", "params" to params))!!.targetToolName)
        }
        // The recovered name is trimmed; an escaped quote in it cannot be resolved and is left alone.
        assertEquals("files_pkg:run", ToolCallRepairRouter.route(call("package_proxy",
            "params" to """{"command":"echo hi"}, "tool_name": " files_pkg:run "}"""))!!.targetToolName)
        assertNull(ToolCallRepairRouter.route(call("package_proxy",
            "params" to """{"command":"echo hi"}, "tool_name": "files_pkg:r\"un"}""")))
    }

    @Test fun flattenedProxyParamsNeverOverrideADeclaredToolName() {
        val original = call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"command":"echo hi"}, {"tool_name": "files_pkg:run"}""")
        assertNull(ToolCallRepairRouter.route(original))
    }

    @Test fun flattenedProxyReplacesABlankToolNameInsteadOfDuplicatingIt() {
        for (blank in listOf("", "   ")) {
            val repair = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to blank,
                "params" to """{"command":"echo hi"}, {"tool_name": "files_pkg:run"}"""))!!
            assertEquals(listOf(ToolCallRepairRouter.PROXY_FLATTENED_TOOL_NAME), repair.rules)
            assertEquals("files_pkg:run", repair.targetToolName)
            assertEquals(listOf("tool_name", "params"),
                repair.invocation.tool.parameters.map { it.name })
            assertEquals("files_pkg:run",
                repair.invocation.tool.parameters.single { it.name == "tool_name" }.value)
            val args = JSONObject(repair.invocation.tool.parameters.single { it.name == "params" }.value)
            assertEquals("echo hi", args.getString("command"))
        }
        // A blank tool_name with nothing folded into params is a different fault and stays put.
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "",
            "params" to """{"command":"echo hi"}""")))
    }

    @Test fun memoryArgumentAliasRenamesNewTextToContent() {
        for (action in listOf("memory_change", "skill_create", "skill_write", "skill_patch",
            "skill_remove_file")) {
            val repair = ToolCallRepairRouter.route(call("memory_learning_action",
                "action" to action,
                "arguments" to """{"path":"SKILL.md","old_text":"x","new_text":"第一行\n第二行","force":true,"index":123456789012345678901234567890}"""))!!
            assertEquals(action, listOf(ToolCallRepairRouter.MEMORY_ARGUMENT_ALIAS), repair.rules)
            assertEquals("memory_learning_action", repair.invocation.tool.name)
            assertEquals(action,
                repair.invocation.tool.parameters.single { it.name == "action" }.value)
            val text = repair.invocation.tool.parameters.single { it.name == "arguments" }.value
            val args = JSONObject(text)
            // Every other value keeps its exact form: escaped text, booleans, large integers.
            assertEquals("第一行\n第二行", args.getString("content"))
            assertEquals("x", args.getString("old_text"))
            assertTrue(args.getBoolean("force"))
            assertTrue(text.contains("123456789012345678901234567890"))
            assertFalse(args.has("new_text"))
            assertNull(ToolCallRepairRouter.route(repair.invocation))
        }
    }

    @Test fun memoryArgumentAliasIsRejectedWhenAmbiguousOrAbsent() {
        // Both keys present, so renaming would have to choose between two stated values.
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_change",
            "arguments" to """{"old_text":"a","content":"b","new_text":"c"}""")))
        // Already canonical, not an object, a non-string alias, and a different tool.
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_change",
            "arguments" to """{"old_text":"a","content":"b"}""")))
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_change",
            "arguments" to "new_text=1")))
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_change",
            "arguments" to """{"new_text":7}""")))
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_change")))
        assertNull(ToolCallRepairRouter.route(call("other_tool",
            "arguments" to """{"new_text":"c"}""")))
        // A duplicate key is collapsed by a lenient parser, which would silently drop a stated edit.
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_change",
            "arguments" to """{"new_text":"a","new_text":"b"}""")))
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action", "action" to "memory_change",
            "arguments" to """{"path":"a","path":"b","new_text":"c"}""")))
    }

    @Test fun memoryArgumentAliasOnlyAppliesToActionsThatReadContent() {
        for (action in listOf("memory_read", "history", "skill_read", "skill_list", "skill_delete", "")) {
            assertNull(action, ToolCallRepairRouter.route(call("memory_learning_action",
                "action" to action, "arguments" to """{"old_text":"x","new_text":"y"}""")))
        }
        // A repeated action parameter is left alone rather than resolved to one of the two values.
        assertNull(ToolCallRepairRouter.route(call("memory_learning_action",
            "action" to "memory_change", "action" to "history",
            "arguments" to """{"old_text":"x","new_text":"y"}""")))
        // The same contract is also exposed as learning_manage; memory_review has flat parameters.
        for (tool in listOf("memory_learning_action", "learning_manage")) {
            assertEquals(tool, listOf(ToolCallRepairRouter.MEMORY_ARGUMENT_ALIAS),
                ToolCallRepairRouter.route(call(tool, "action" to "memory_change",
                    "arguments" to """{"old_text":"x","new_text":"y"}"""))!!.rules)
        }
        assertNull(ToolCallRepairRouter.route(call("memory_review", "action" to "audit",
            "arguments" to """{"new_text":"y"}""")))
    }

    @Test fun brokenOrDuplicateArgumentJsonCannotBeRewritten() {
        for (raw in listOf(
            """{"timeout":3000,"timeout":4000}""",
            """{"timeout":3000,"timeoutMs":3000,"timeoutMs":4000}""",
            """{'timeout':3000}""", """{"timeout":3000,}""", """{"timeout":3000} junk""",
            """{"timeout":3000,"background":TRUE}""",
            """{"timeout":3000,"command":unquoted}""",
            """{"timeout":3000,"extra":{"x":unquoted,"x":1}}""",
            """{"timeout":3000,"extra":[{"x":1,"x":2}]}""",
            "{\"timeout\":3000,\"command\":\"raw\ttab\"}",
            "{\"timeout\":3000,\"command\":\"raw\nnewline\"}",
            "{\"timeout\":3000,\"command\":\"raw\u0001control\"}",
        )) {
            assertNull(raw, ToolCallRepairRouter.route(call("package_proxy",
                "tool_name" to "super_admin:terminal", "params" to raw)))
        }
    }

    @Test fun ruleIdsAreUnique() {
        val ids = ToolCallRepairRules.ordered.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
    }

    @Test fun oldTerminalNamesReachTheBuiltInTerminal() {
        for (name in TerminalTools.names) {
            // A direct call keeps its arguments under the built-in name.
            val direct = ToolCallRepairRouter.route(call("super_admin:$name", "runId" to "r1"))!!
            assertEquals(listOf(ToolCallRepairRouter.LEGACY_TERMINAL_NAME), direct.rules)
            assertEquals(AITool(name, listOf(ToolParameter("runId", "r1"))), direct.invocation.tool)
            assertNull(ToolCallRepairRouter.route(direct.invocation))
            // package_proxy only takes package tools, so the built-in one is called directly.
            val wrapped = ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:$name",
                "package_name" to "super_admin", "params" to """{"runId":"r1"}"""))!!.invocation
            assertEquals(AITool(name, listOf(ToolParameter("runId", "r1"))), wrapped.tool)
        }
        // The shell stays in the package; other packages' tools of the same name are theirs.
        assertNull(ToolCallRepairRouter.route(call("super_admin:shell", "command" to "ls")))
        assertNull(ToolCallRepairRouter.route(call("other:terminal", "command" to "ls")))
        assertEquals("terminal", TerminalTools.canonical("super_admin:terminal"))
        assertEquals("super_admin:shell_wait", TerminalTools.canonical("super_admin:shell_wait"))
    }

    @Test fun oldTerminalProxyWithOtherFieldsIsLeftToTheProxy() {
        // Another package or an unknown field around the call is not dropped on the way to a direct call.
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal_wait",
            "package_name" to "files_pkg", "params" to """{"runId":"r1"}""")))
        assertNull(ToolCallRepairRouter.route(call("package_proxy", "tool_name" to "super_admin:terminal_wait",
            "extra" to "x", "params" to """{"runId":"r1"}""")))
    }

    @Test fun terminalNumbersReadLikeThePackageDid() {
        assertEquals(10_000L, TerminalTools.safeInteger("10000"))
        assertEquals(10_000L, TerminalTools.safeInteger("1e4"))
        assertEquals(10_000L, TerminalTools.safeInteger(" 10000.0 "))
        assertEquals(0L, TerminalTools.safeInteger(""))
        assertNull(TerminalTools.safeInteger("1.5"))
        assertNull(TerminalTools.safeInteger("abc"))
        assertNull(TerminalTools.safeInteger("1e300"))
        // JavaScript's own number forms, and none of the JVM's.
        assertEquals(3000L, TerminalTools.safeInteger("0xBB8"))
        assertEquals(5L, TerminalTools.safeInteger("0b101"))
        assertEquals(8L, TerminalTools.safeInteger("0o10"))
        assertNull(TerminalTools.safeInteger("-0x10"))
        assertNull(TerminalTools.safeInteger("3000d"))
        assertNull(TerminalTools.safeInteger("0x1.77p11"))
        assertNull(TerminalTools.safeInteger("Infinity"))
        assertEquals(3000L, TerminalTools.safeInteger("\uFEFF3000\u00A0"))
        assertNull(TerminalTools.safeInteger("\u001C3000"))
    }

    @Test fun renamingDoesNotRoundOtherJsonNumbers() {
        val original = call("package_proxy", "tool_name" to "super_admin:terminal",
            "params" to """{"timeout":3000,"command":"echo\nok","extra":{"large":123456789012345678901234567890,"decimal":0.12345678901234567890123456789}}""")
        val routed = ToolCallRepairRouter.route(original)!!.invocation
        assertEquals(AITool("terminal", listOf(
            ToolParameter("timeoutMs", "3000"),
            ToolParameter("command", "echo\nok"),
            ToolParameter("extra", """{"large":123456789012345678901234567890,"decimal":0.12345678901234567890123456789}"""),
        )), routed.tool)
    }
}
