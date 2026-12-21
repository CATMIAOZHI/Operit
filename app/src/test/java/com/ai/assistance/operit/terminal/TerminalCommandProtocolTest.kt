package com.ai.assistance.operit.terminal

import android.graphics.Color
import android.util.Log
import com.ai.assistance.operit.core.tools.system.Terminal
import com.ai.assistance.operit.core.tools.system.TerminalTaskRegistry
import com.ai.assistance.operit.terminal.data.SessionInitState
import com.ai.assistance.operit.terminal.data.CommandHistoryItem
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import com.ai.assistance.operit.terminal.view.domain.OutputProcessor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import kotlin.system.measureNanoTime

class TerminalCommandProtocolTest {
    @Test fun `a display burst can scroll past history but keeps exact transcript omission counts`() {
        mockStatic(Log::class.java).use {
            val manager = SessionManager(mock(TerminalManager::class.java))
            val original = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
            manager.updateSession(original.id) { it.copy(initState = SessionInitState.READY) }
            val session = requireNotNull(manager.getSession(original.id))
            val item = CommandHistoryItem("task", "$ ", "compile", "", true)
            session.currentExecutingCommand = item
            val protocol = session.commandLifecycle.protocol
            protocol.ready = true
            protocol.command("compile")
            val live = BoundedTerminalOutput()
            var final: CommandExecutionEvent? = null
            val processor = OutputProcessor({
                if (it.isCompleted) final = it else live.append(it, separator = "\n")
            })
            fun send(text: String) = processor.processOutput(session.id, text, manager)
            val lines = List(28_000) { "r${it % 100}" }
            val transcript = lines.joinToString("\n")
            runBlocking {
                CommandProtocol.withLineBatches(item.id) {
                    send("\u001b]633;OperitStart;${protocol.activeToken}\u0007")
                    lines.chunked(800).forEach { send(it.joinToString("\r\n", postfix = "\r\n")) }
                    send("\u001b]633;Operit;${protocol.activeToken};0\u0007")
                }
            }
            val result = requireNotNull(final)
            assertEquals(200, session.ansiParser.getHistorySize())
            assertEquals(lines.takeLast(59).joinToString("\n"), result.screen)
            assertEquals(transcript.length.toLong(), result.originalOutputChars)
            assertEquals(transcript.length.toLong(), live.total)
            assertEquals(transcript.length - 64_000L, live.omitted)
            assertEquals(live.preview(), result.outputChunk)
        }
    }

    /** Lossless delivery of a burst below the 4096-event queue limit. Same JVM, alternating paths. */
    @Test fun liveDeliveryThroughput() = runBlocking {
        mockStatic(Log::class.java).use {
            val engine = mock(TerminalManager::class.java)
            val sessions = SessionManager(engine)
            val stream = MutableSharedFlow<CommandExecutionEvent>()
            `when`(engine.commandExecutionEvents).thenReturn(stream)
            `when`(engine.terminalState).thenReturn(sessions.state)
            val terminal = Terminal(engine)
            val tasks = TerminalTaskRegistry(this)
            val session = sessions.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
            sessions.updateSession(session.id) { it.copy(initState = SessionInitState.READY) }
            val protocol = session.commandLifecycle.protocol
            protocol.ready = true
            val chunks = "ok\r\n".repeat(2048).chunked(4096)
            suspend fun sample(batch: Boolean): Long {
                val events = ArrayList<CommandExecutionEvent>()
                val output = OutputProcessor(events::add)
                val runId = tasks.start(null, session.id, 30_000L) { id ->
                    // A different id exercises the legacy, one-event-per-line subscription.
                    terminal.executeCommandFlow(session.id, "compile", if (batch) id else "legacy")
                }
                withTimeout(10_000L) { stream.subscriptionCount.first { it == 1 } }
                val current = requireNotNull(sessions.getSession(session.id))
                current.currentExecutingCommand = CommandHistoryItem(if (batch) runId else "legacy", "$ ", "compile", "", true)
                current.currentOutputLineCount = 0
                protocol.command("compile")
                val token = protocol.activeToken
                output.processOutput(session.id, "\u001b]633;OperitStart;$token\u0007", sessions)
                val start = System.nanoTime()
                chunks.forEach { output.processOutput(session.id, it, sessions) }
                output.processOutput(session.id, "\u001b]633;Operit;$token;0\u0007", sessions)
                for (event in events) stream.emit(event)
                val result = tasks.poll(null, runId, 10_000L)
                val elapsed = System.nanoTime() - start
                assertEquals("completed", result.status)
                assertEquals(2048, result.output.lines().size)
                return elapsed
            }
            repeat(3) { sample(false); sample(true) }
            val legacy = mutableListOf<Long>()
            val batched = mutableListOf<Long>()
            repeat(7) {
                if (it % 2 == 0) { legacy += sample(false); batched += sample(true) }
                else { batched += sample(true); legacy += sample(false) }
            }
            println("terminal live lines=2048 legacyNs=${legacy.sorted()[3]} batchNs=${batched.sorted()[3]}")
        }
    }

    /** Same 4 KiB input and live consumer on both revisions. Excludes PTY IO and Flow scheduling. */
    @Test fun processorThroughput() {
        mockStatic(Log::class.java).use {
            val manager = SessionManager(mock(TerminalManager::class.java))
            val session = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
            manager.updateSession(session.id) { it.copy(initState = SessionInitState.READY) }
            val protocol = session.commandLifecycle.protocol
            protocol.ready = true
            fun measure(name: String, line: String) {
                val chunks = line.repeat(256 * 1024 / line.length).chunked(4096)
                val chars = chunks.sumOf { it.length }
                fun run(): Long {
                    val live = BoundedTerminalOutput()
                    var complete = false
                    val processor = OutputProcessor({
                        live.append(it, separator = "\n")
                        complete = it.isCompleted
                    })
                    val current = requireNotNull(manager.getSession(session.id))
                    current.currentExecutingCommand = CommandHistoryItem("run", "$ ", "compile", "", true)
                    current.currentOutputLineCount = 0
                    protocol.command("compile")
                    val token = protocol.activeToken
                    processor.processOutput(session.id, "\u001b]633;OperitStart;$token\u0007", manager)
                    val elapsed = measureNanoTime {
                        chunks.forEach { processor.processOutput(session.id, it, manager) }
                        processor.processOutput(session.id, "done\u001b]633;Operit;$token;0\u0007", manager)
                    }
                    assertTrue(complete)
                    assertTrue(live.preview().endsWith("done"))
                    return elapsed
                }
                repeat(2) { run() }
                val median = List(5) { run() }.sorted()[2]
                println("processor $name chars=$chars ns=$median charsPerSec=${chars * 1_000_000_000L / median}")
            }
            runBlocking {
                CommandProtocol.withLineBatches("run") {
                    measure("plain", "building module 0123456789 abcdefghijklmnopqrstuvwxyz\r\n")
                    measure("short", "ok\r\n")
                    measure("styled", "\u001b[1mcompile\u001b[0m package \u001b[4m123456789\u001b[0m\r\n")
                }
            }
        }
    }

    @Test fun `task batches preserve line stream and snapshots at each read`() {
        mockStatic(Log::class.java).use {
            val manager = SessionManager(mock(TerminalManager::class.java))
            fun run(id: String): List<CommandExecutionEvent> {
                val original = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
                manager.updateSession(original.id) { it.copy(initState = SessionInitState.READY) }
                val session = requireNotNull(manager.getSession(original.id))
                val protocol = session.commandLifecycle.protocol
                protocol.ready = true
                protocol.command("compile")
                val token = protocol.activeToken
                val item = CommandHistoryItem(id, "$ ", "compile", "", true)
                session.currentExecutingCommand = item
                val events = mutableListOf<CommandExecutionEvent>()
                val processor = OutputProcessor(events::add)
                fun send(text: String) = processor.processOutput(session.id, text, manager)
                send("echo\r\n\u001b]633;OperitSta")
                send("rt;$token\u0007compile\r\none\r\ntwo\r\nthree\r\n")
                assertEquals("one\ntwo\nthree", item.output)
                send("start")
                send("ed\r\n${"a\r\n\r\nb\n".repeat(4)}44%\r100%\r\nplain\nnext\n")
                send("\u001b[31mhello\u001b[0m\r\n\u001b[1mworld\u001b[0m\r\n\u001b[0m\r\n")
                send("mid\u001b[3")
                send("4mblue\u001b[0m\r\n\u001b[1mname #\u001b[0m\r\n")
                send("\u001b[31;1mred\u001b[0m\n\u001b[?1049h\u001b[2Jother")
                send("\u001b[?1049l${"more\n".repeat(31)}tail\u001b]633;Operit;$token;")
                assertFalse(events.any { it.isCompleted })
                send("5\u001b")
                send("\\")
                assertTrue(events.last().isCompleted)
                return events.map { it.copy(commandId = "", sessionId = "") }
            }
            val ordinary = run("legacy")
            val batched = runBlocking { CommandProtocol.withLineBatches("task") { run("task") } }
            assertTrue(batched.size < ordinary.size)
            fun expand(events: List<CommandExecutionEvent>) = events.flatMap { event ->
                if (event.isCompleted || event.screen != null) listOf(event)
                else event.outputChunk.split('\n').map { event.copy(outputChunk = it, originalOutputChars = it.length.toLong()) }
            }
            assertEquals(ordinary, expand(batched))
            assertEquals(ordinary, run("task"))
        }
    }

    @Test fun `busy PTY skips repeated style probes and a prompt after it still waits for input`() {
        mockStatic(Log::class.java).use {
            val manager = SessionManager(mock(TerminalManager::class.java))
            val original = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true)
            val pty = mock(Pty::class.java)
            `when`(pty.getPtyMode()).thenReturn(PtyMode(true, true, true, true, 100))
            manager.updateSession(original.id) { it.copy(initState = SessionInitState.READY, pty = pty) }
            val session = requireNotNull(manager.getSession(original.id))
            session.currentExecutingCommand = CommandHistoryItem("task", "$ ", "run", "", true)
            val protocol = session.commandLifecycle.protocol
            protocol.ready = true
            protocol.command("run")
            val processor = OutputProcessor()
            fun send(text: String) = processor.processOutput(session.id, text, manager)
            runBlocking {
                CommandProtocol.withLineBatches("task") {
                    send("\u001b]633;OperitStart;${protocol.activeToken}\u0007")
                    send("\u001b[31mhello\u001b[0m\r\n".repeat(100))
                    verify(pty, times(1)).getPtyMode()
                    `when`(pty.getPtyMode()).thenReturn(PtyMode(true, true, true, true, 0))
                    send("log\r\n\u001b[0mContinue?")
                    val waiting = requireNotNull(manager.getSession(session.id))
                    assertTrue(waiting.isWaitingForInteractiveInput)
                    assertEquals("Continue?", waiting.lastInteractivePrompt)
                }
            }
        }
    }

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
