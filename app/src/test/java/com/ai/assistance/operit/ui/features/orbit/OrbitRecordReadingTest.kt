package com.ai.assistance.operit.ui.features.orbit

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.features.orbit.OrbitTaskRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a record shows of each tool call, and who it says sent a message stored as the user's. */
class OrbitRecordReadingTest {
    private fun result(name: String, index: Int, body: String, status: String = "success") =
        """<tool_result_Ab1 name="$name" status="$status" call_id="c$index" invocation_index="$index" duration_ms="120" """ +
            """execution_state="completed" final="true"><content>$body</content></tool_result_Ab1>"""

    private fun terminal(command: String) =
        """<tool_x1 name="terminal"><param name="command">$command</param><param name="background">false</param></tool_x1>"""

    @Test
    fun eachCommandIsShownWithItsOwnResult() {
        val steps = OrbitSteps.of(
            terminal("ls /sdcard") + terminal("grep a &lt; b.txt &amp;&amp; echo &quot;x&quot;") +
                result("terminal", 1, """{"__type":"T","command":"grep","output":"","exitCode":1}""") +
                result("terminal", 0, """{"__type":"T","command":"ls","output":"\nDCIM\nMusic","exitCode":0}"""),
            whole = true,
        ).steps
        assertEquals(listOf("ls /sdcard", "grep a < b.txt && echo \"x\""), steps.map { it.ask })
        assertEquals("DCIM", steps[0].line)
        assertNull(steps[0].exitCode)
        assertEquals(1, steps[1].exitCode)
        assertEquals("command: ls /sdcard\nbackground: false", steps[0].input)
        assertEquals("DCIM\nMusic", steps[0].output)
        assertEquals(120L, steps[0].durationMs)
    }

    /** An audit must never show another call's command, so a quoted or unfinished call gives none. */
    @Test
    fun aCallThatNeverRanLeavesTheOthersTheirOwnCommands() {
        val steps = OrbitSteps.of(
            "<think>maybe ${terminal("rm -rf /")}</think>" + terminal("pwd") + result("terminal", 0, "a ${terminal("evil")} b") +
                terminal("first") + terminal("second") + result("terminal", 1, "ok") +
                terminal("last") + result("terminal", 2, "done"),
            whole = false,
        ).steps
        assertEquals(listOf("pwd", "", "last"), steps.map { it.ask })
        assertEquals("", steps[0].input)
    }

    @Test
    fun aProxiedCallReadsAsTheToolItReached() {
        val call = """<tool name="package_proxy"><param name="tool_name">browser:open</param>""" +
            """<param name="params">{"action":"open","url":"https://a.b"}</param></tool>"""
        val step = OrbitSteps.of(call + result("browser:open", 0, "<error>No page</error>", status = "error"), whole = true).steps.single()
        assertEquals("open · https://a.b", step.ask)
        assertEquals("No page", step.line)
        assertEquals("No page", step.output)
    }

    /** An example the model only quoted is no call, even right before a real one written another way. */
    @Test
    fun aQuotedExampleIsNeverTakenForTheCommandThatRan() {
        val fence = "```"
        val step = OrbitSteps.of(
            "Like this:\n$fence\n${terminal("example")}\n$fence\n<tool name='terminal'><param name='command'>real</param></tool>" +
                result("terminal", 0, "ok $fence unclosed") + "\n" + terminal("next") + result("terminal", 1, "ok"),
            whole = false,
        ).steps
        assertEquals(listOf("real", "next"), step.map { it.ask })
    }

    /** A quoted result must not cut the code block around it open, which would turn the example into a call. */
    @Test
    fun aQuotedResultIsNoEndOfTheCallsBeforeIt() {
        val fence = "```"
        val step = OrbitSteps.of(
            "$fence\n<tool_result>example</tool_result>\n${terminal("example")}\n$fence\n" + terminal("real") + result("terminal", 0, "ok"),
            whole = false,
        ).steps.single()
        assertEquals("real", step.ask)
    }

    /** A quoted result with the app's own marks cannot be told from a saved one, so no command is claimed. */
    @Test
    fun aWholeQuotedResultGivesNoCommandRatherThanAWrongOne() {
        val fence = "```"
        val quoted = result("terminal", 0, "example")
        listOf(
            "$fence\n$quoted\n${terminal("example")}\n$fence\n" + terminal("real") + result("terminal", 0, "ok"),
            "`$quoted${terminal("example")}` " + terminal("real") + result("terminal", 0, "ok"),
            terminal("a") + result("terminal", 1, "example") + terminal("b") +
                result("terminal", 0, "ok") + result("terminal", 1, "ok"),
        ).forEach { content ->
            val asks = OrbitSteps.of(content, whole = false).steps.map { it.ask }
            assertTrue(content, asks.isNotEmpty() && asks.all { it.isEmpty() })
        }
    }

    /** Words after the calls of a round do not cost it its commands. */
    @Test
    fun wordsAfterACallLeaveItItsCommand() {
        val steps = OrbitSteps.of(
            "<think>first</think>\n" + terminal("one") + "\nLet me see" + result("terminal", 0, "ok") + "\nThen:\n" +
                terminal("two") + "\n" + result("terminal", 1, "ok"),
            whole = false,
        ).steps
        assertEquals(listOf("one", "two"), steps.map { it.ask })
    }

    @Test
    fun aLogThatMentionsAnErrorTagIsKeptWhole() {
        val step = OrbitSteps.of(
            terminal("cat a.xml") + result("terminal", 0, """{"output":"start\n<error>x</error>\nend","exitCode":2}"""), whole = true,
        ).steps.single()
        assertEquals("start\n<error>x</error>\nend", step.output)
        assertEquals(2, step.exitCode)
    }

    @Test
    fun aKeyTypedInTheTerminalCanBeSeen() {
        val call = "<tool name=\"terminal_input\"><param name=\"input\">\n</param></tool>"
        assertEquals("\"\\n\"", OrbitSteps.of(call + result("terminal_input", 0, "ok"), whole = true).steps.single().input)
    }

    @Test
    fun aLongLogKeepsItsEndAndOnlyTheLastStepsAreRead() {
        val log = "a".repeat(9_000) + " failed at last"
        val content = (0..9).joinToString("") { terminal("run $it") + result("terminal", it, log) }
        val read = OrbitSteps.of(content, whole = true, count = 2)
        assertEquals(10, read.total)
        assertEquals(listOf("run 8", "run 9"), read.steps.map { it.ask })
        assertTrue(read.steps[0].cut && read.steps[0].output.endsWith("failed at last") && read.steps[0].output.length < 3_100)
    }

    private fun row(content: String, mode: ChatMessageDisplayMode) = ChatMessage(sender = "user", content = content, displayMode = mode)

    private val prompt = """
                Perform this Orbit task: 动态更新
                Time limit for this run: 60 minutes.
                User goal: 写一条新短文
1. 先看最近写过的
                Reporting policy: CHANGES. CHANGES means stay quiet unless there is useful new information.
                More for the model."""

    @Test
    fun aBackgroundTasksPromptIsNotTheUserSpeaking() {
        val said = OrbitSaid.of(row(prompt, ChatMessageDisplayMode.TOOL_DELIVERED), assigned = false).single()
        assertEquals(OrbitSaid(OrbitSaid.By.TASK, "动态更新", "", "写一条新短文\n1. 先看最近写过的"), said)
        // The same words typed by the user stay the user's.
        assertEquals(OrbitSaid.By.USER, OrbitSaid.of(row(prompt, ChatMessageDisplayMode.NORMAL), assigned = false).single().by)
        assertEquals(OrbitSaid.By.APP, OrbitSaid.of(row("Read this", ChatMessageDisplayMode.TOOL_DELIVERED), assigned = false).single().by)
    }

    @Test
    fun anAgentsMessageIsItsWordsWithoutTheEnvelope() {
        val task = "Message ID: 1362be65-5bd0-49eb-8cae-9bc52d5b1387\nMessage Type: NEW_TASK\nTask name: /root/wake_test\n" +
            "Sender: /root\nSender ID: e16a8d76\nSent at: [2026-12-21 Mon 06:05:08 UTC+08:00 Asia/Shanghai]\n" +
            "Roles: sender /root is the main agent, your parent; you (/root/wake_test) are a subagent\nPayload:\nReply once."
        assertEquals(listOf(OrbitSaid(OrbitSaid.By.AGENT, "/root", "NEW_TASK", "Reply once.")),
            OrbitSaid.of(row(task, ChatMessageDisplayMode.COLLABORATION_TASK), assigned = true))
        val fromChat = OrbitTaskRunner.chatMessage("Skip the ads")
        assertEquals(listOf(OrbitSaid(OrbitSaid.By.AGENT, OrbitTaskRunner.CHAT_SENDER, "MESSAGE", "Skip the ads")),
            OrbitSaid.of(row(fromChat, ChatMessageDisplayMode.COLLABORATION_EVENT), assigned = false))
    }
}
