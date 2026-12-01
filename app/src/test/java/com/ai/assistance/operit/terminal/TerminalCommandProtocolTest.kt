package com.ai.assistance.operit.terminal

import android.graphics.Color
import android.util.Log
import com.ai.assistance.operit.terminal.data.SessionInitState
import com.ai.assistance.operit.terminal.data.CommandHistoryItem
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import com.ai.assistance.operit.terminal.view.domain.OutputProcessor
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class TerminalCommandProtocolTest {
    @Test fun `filtered echo and overwritten progress contribute no gap and ANSI keeps the real gap position`() {
        mockStatic(Log::class.java).use {
            mockStatic(Color::class.java).use {
                val manager = SessionManager(mock(TerminalManager::class.java))
                val original = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
                manager.updateSession(original.id) { it.copy(initState = SessionInitState.READY) }
                val session = manager.getSession(original.id)!!
                session.currentExecutingCommand = CommandHistoryItem("id", "$ ", "compile", "", true)
                session.commandLifecycle.protocol.ready = true
                session.commandLifecycle.protocol.command("compile")
                val token = session.commandLifecycle.protocol.activeToken
                val events = mutableListOf<CommandExecutionEvent>()
                val processor = OutputProcessor(events::add)
                fun output(text: String) = processor.processOutput(session.id, text, manager)
                output("echo".repeat(17_000) + "\n")
                output("\u001b]633;OperitStart;$token\u0007")
                output("progress".repeat(10_000) + "\r")
                output("saved\r\n")
                val tail = "s".repeat(48_000)
                val ansiHead = "\u001b]0;" + "t".repeat(15_995) + "\u0007"
                output(ansiHead + "hidden!" + tail + "\n")
                output("\u001b]633;Operit;$token;0\u0007")
                val live = events.single { !it.isCompleted && it.outputCut }
                assertEquals(0, live.noticeStart)
                val final = events.single { it.isCompleted }
                assertEquals(6, final.noticeStart)
                assertEquals(48_013L, final.originalOutputChars)
                assertEquals("saved\n\n[… 7 characters omitted …]\n$tail", final.outputChunk)
            }
        }
    }

    @Test fun `a bounded final event keeps both ends and counts the omitted text`() {
        mockStatic(Log::class.java).use {
            mockStatic(Color::class.java).use {
                val manager = SessionManager(mock(TerminalManager::class.java))
                val original = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
                manager.updateSession(original.id) { it.copy(initState = SessionInitState.READY) }
                val session = manager.getSession(original.id)!!
                val item = CommandHistoryItem("long", "$ ", "compile", "", true)
                session.currentExecutingCommand = item
                val protocol = session.commandLifecycle.protocol
                protocol.ready = true
                protocol.command("compile")
                val token = protocol.activeToken!!
                var end: CommandExecutionEvent? = null
                var clippedLine: CommandExecutionEvent? = null
                val processor = OutputProcessor({
                    if (it.isCompleted) end = it else if (it.outputCut) clippedLine = it
                }, omissionNotice = { "省略 $it 个字符" })
                processor.processOutput(session.id, "\u001b]633;OperitStart;$token\u0007", manager)
                val longLine = "start" + "x".repeat(75_000)
                longLine.chunked(4096).forEach { processor.processOutput(session.id, it, manager) }
                assertEquals(64_000, session.rawBuffer.length)
                processor.processOutput(session.id, "\r\n", manager)
                val live = requireNotNull(clippedLine)
                assertEquals(longLine.length.toLong(), live.originalOutputChars)
                assertTrue(live.outputChunk.contains("${longLine.length - 64_000} characters omitted"))
                val lines = (1..400).map { "$it ${"log".repeat(60)}\r\n" }
                lines.chunked(5).forEach { processor.processOutput(session.id, it.joinToString(""), manager) }
                processor.processOutput(session.id, "\u001b]633;Operit;$token;7\u0007", manager)
                val final = requireNotNull(end)
                assertTrue(final.outputCut)
                assertEquals(7, final.exitCode)
                assertTrue(final.outputChunk.length < 65_000)
                val normalized = longLine + "\n" + lines.joinToString("\n") { it.trimEnd() }
                assertEquals(normalized.length.toLong(), final.originalOutputChars)
                assertTrue(final.outputChunk.startsWith(normalized.take(16_000)))
                assertTrue(final.outputChunk.endsWith(normalized.takeLast(48_000)))
                assertTrue(final.outputChunk.contains("${normalized.length - 64_000} characters omitted"))
                assertFalse(final.outputChunk.contains("省略"))
                assertTrue(item.output.contains("省略 ${normalized.length - 64_000} 个字符"))
                assertEquals(0, item.completedOutput.length)
            }
        }
    }
    @Test fun `split control sequences preserve output and require the matching completion token`() {
        mockStatic(Log::class.java).use {
            mockStatic(Color::class.java).use {
                val manager = SessionManager(mock(TerminalManager::class.java))
                val original = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
                manager.updateSession(original.id) { it.copy(initState = SessionInitState.READY) }
                val session = manager.getSession(original.id)!!
                val events = mutableListOf<CommandExecutionEvent>()
                var advanced = 0
                val processor = OutputProcessor(events::add, onCommandCompleted = { advanced++ })
                session.currentExecutingCommand = CommandHistoryItem("run", "$ ", "watch; sleep 3; false", "", true)
                session.commandLifecycle.protocol.ready = true
                session.commandLifecycle.protocol.command("watch; sleep 3; false")
                val token = session.commandLifecycle.protocol.activeToken!!
                fun output(text: String) = processor.processOutput(session.id, text, manager)

                // A multi-line command echoes over several lines and PS2 prompts before it starts.
                output("__operit_start_x '$token'; builtin eval -- 'watch\r\n> sleep 3; '\\''q'\\''\r\n> ")
                output("false'; __operit_result_x \"\$?\" '$token'\r\n")
                output("\u001b]633;OperitStart;$token\u0007")
                output("before")
                output("\u001b[?104")
                output("9h\u001b[2J\u001b[Hbuilding")
                assertTrue(events.any { it.screen?.contains("building") == true })
                assertTrue(events.last { it.screen?.contains("building") == true }.screenFullscreen)
                assertFalse(events.any { it.isCompleted })
                output("\u001b[?1049l")
                output("not done #\n")
                assertEquals(0, advanced)
                output("value #\r")
                output("\u001b]633;Operit;deadbeef;0\u0007")
                assertEquals(0, advanced)
                output("\u001b]633;Operit;$token;")
                output("1\u0007")
                val end = events.single { it.isCompleted }
                assertEquals(1, end.exitCode)
                assertNull(end.sessionExitCode)
                assertFalse(end.outputChunk.contains('\u001b'))
                assertTrue(end.outputChunk.contains("before"))
                assertTrue(end.outputChunk.contains("value #"))
                assertFalse(end.outputChunk, end.outputChunk.contains("builtin eval"))
                assertFalse(end.outputChunk, end.outputChunk.contains("sleep 3"))
                assertFalse(end.screenFullscreen)
                assertEquals(1, advanced)
            }
        }
    }

    @Test fun `CR and unterminated output publish a replaceable screen during execution`() {
        mockStatic(Log::class.java).use {
            mockStatic(Color::class.java).use {
                val manager = SessionManager(mock(TerminalManager::class.java))
                val original = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
                manager.updateSession(original.id) { it.copy(initState = SessionInitState.READY) }
                val session = manager.getSession(original.id)!!
                session.currentExecutingCommand = CommandHistoryItem("run", "$ ", "progress", "", true)
                val events = mutableListOf<CommandExecutionEvent>()
                val processor = OutputProcessor(events::add)
                processor.processOutput(session.id, "10%\r", manager)
                processor.processOutput(session.id, "\u001b[2K20%", manager)
                assertTrue(events.last().screen.orEmpty().contains("20%"))
                assertFalse(events.last().screen.orEmpty().contains("10%"))
                assertFalse(events.any { it.isCompleted })
                session.commandLifecycle.protocol.ready = true
                session.commandLifecycle.protocol.command("progress")
                val token = session.commandLifecycle.protocol.activeToken
                processor.processOutput(session.id, "\r\u001b[2K30%\r\u001b]633;Operit;$token;0\u0007", manager)
                assertTrue(events.last { it.isCompleted }.screen.orEmpty().contains("30%"))
            }
        }
    }
}
