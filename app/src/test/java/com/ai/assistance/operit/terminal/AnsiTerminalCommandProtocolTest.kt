package com.ai.assistance.operit.terminal

import android.util.Log
import com.ai.assistance.operit.terminal.data.CommandHistoryItem
import com.ai.assistance.operit.terminal.data.SessionInitState
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import com.ai.assistance.operit.terminal.view.domain.OutputProcessor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** An empty PTY read queue can occur between any two writes, including inside a coloured line. */
class AnsiTerminalCommandProtocolTest {
    private val prefix = "-rwxr-xr-x  1 root root 454 Nov 17  2020 "
    private val name = "c99-gcc"

    private class Shell(available: Int = 0) {
        val manager = SessionManager(mock(TerminalManager::class.java))
        val sessionId = manager.createNewSession(terminalType = TerminalType.LOCAL, automation = true).id
        val session get() = requireNotNull(manager.getSession(sessionId))
        val events = mutableListOf<CommandExecutionEvent>()
        val processor = OutputProcessor(events::add)
        val protocol = session.commandLifecycle.protocol

        init {
            val pty = mock(Pty::class.java)
            `when`(pty.getPtyMode()).thenReturn(PtyMode(true, true, true, true, available))
            manager.updateSession(sessionId) { it.copy(initState = SessionInitState.READY, pty = pty) }
            protocol.ready = true
        }

        fun start() {
            events.clear()
            val command = "ls -la /usr/bin | grep c99-gcc"
            session.currentExecutingCommand = CommandHistoryItem("test", "$ ", command, "", true)
            session.currentOutputLineCount = 0
            protocol.command(command)
            send("\u001b]633;OperitSta")
            send("rt;${protocol.activeToken}\u0007")
        }

        fun send(text: String) = processor.processOutput(sessionId, text, manager)

        fun complete(): String {
            send("\u001b]633;Operit;${protocol.activeToken};0")
            send("\u0007")
            return events.single { it.isCompleted }.outputChunk
        }
    }

    @Test fun sgrFrames() = checkLine("$prefix\u001b[01;32m$name\u001b[0m\r\n")

    @Test fun grepHighlight() = checkLine("$prefix\u001b[01;31m\u001b[K$name\u001b[m\u001b[K\r\n")

    @Test fun grepWhileMoreBytesAreQueued() =
        checkLine("$prefix\u001b[01;31m\u001b[K$name\u001b[m\u001b[K\r\n", available = 100)

    @Test fun plainWrites() = checkLine("$prefix$name\r\n")

    @Test fun `a shell exit before the end marker preserves the partial last line`() {
        mockStatic(Log::class.java).use {
            val shell = Shell()
            shell.start()
            shell.send("first\r\n$prefix\u001b[31m$name\u001b[0m")
            shell.processor.finishClosedSession(shell.session, "closed")
            assertEquals("first\n$prefix$name\nclosed", shell.events.single { it.isCompleted }.outputChunk)
        }
    }

    @Test fun `a progress row never replaces a completed line before it`() {
        mockStatic(Log::class.java).use {
            val shell = Shell()
            shell.start()
            shell.send("first\r\n10%\r")
            shell.send("\u001b[K20%\r\n")
            assertEquals("first\n20%", shell.complete())
        }
    }

    @Test fun `prompt wakes a subscriber once even when the screen was already shown`() {
        mockStatic(Log::class.java).use {
            val shell = Shell()
            shell.start()
            // Read stops within SGR. The prompt is visible before we can detect the pause.
            shell.send("before\r\nname? \u001b[")
            assertFalse(shell.session.isWaitingForInteractiveInput)
            val screen = requireNotNull(shell.events.last().screen)
            assertTrue(screen.endsWith("name?"))
            val before = shell.events.size
            shell.send("0m")
            assertTrue(shell.session.isWaitingForInteractiveInput)
            assertEquals("name? ", shell.session.lastInteractivePrompt)
            assertEquals(CommandExecutionEvent("test", shell.sessionId, "", false, screen = screen, inputPrompt = "name? "),
                shell.events.drop(before).single())
            shell.send("\u001b[")
            shell.send("0m")
            assertEquals(before + 1, shell.events.size)
            shell.send("Ada\r\n")
            assertEquals("before\nname? Ada", shell.complete())
            assertEquals(listOf("before", "name? Ada"), shell.events
                .filter { !it.isCompleted && it.outputChunk.isNotEmpty() }.map { it.outputChunk })
        }
    }

    @Test fun `live screen shows interactive prompts without committing a partial line`() {
        mockStatic(Log::class.java).use {
            val shell = Shell()
            for (prompt in listOf("name? ", "[sudo] password for user: ", "Continue [y/n] ")) {
                shell.start()
                shell.send("before\r\n\u001b[32m${prompt.take(3)}")
                shell.send("${prompt.drop(3)}\u001b[0m")
                assertTrue(shell.session.isWaitingForInteractiveInput)
                assertEquals(prompt, shell.session.lastInteractivePrompt)
                assertTrue(shell.events.last().screen.orEmpty().endsWith(prompt.trimEnd()))
                assertEquals("before", shell.session.currentCommandOutput.toString())
                shell.send("yes\r")
                shell.send("\n")
                assertFalse(shell.session.isWaitingForInteractiveInput)
                assertEquals("before\n${prompt}yes", shell.complete())
            }
        }
    }

    @Test fun `task output retains highlighted names and unterminated tails in a reused shell`() {
        mockStatic(Log::class.java).use {
            val shell = Shell()
            runBlocking {
                CommandProtocol.withLineBatches("test") {
                    shell.start()
                    shell.send("first\r\n$prefix\u001b[01;32m$name\u001b[0m\r\n")
                    shell.send("$prefix\u001b[01;31m\u001b[K")
                    shell.send("$name\u001b[m\u001b[K\r")
                    shell.send("\nlast #")
                    shell.send(" still here")
                    val expected = "first\n$prefix$name\n$prefix$name\nlast # still here"
                    assertEquals(expected, shell.complete())
                    assertEquals(expected, shell.events.filter { !it.isCompleted && it.outputChunk.isNotEmpty() }
                        .joinToString("\n") { it.outputChunk })
                }
            }
        }
    }

    private fun checkLine(bytes: String, available: Int = 0) {
        mockStatic(Log::class.java).use {
            mockStatic(android.graphics.Color::class.java).use {
                val shell = Shell(available)
                // All bytes are ASCII. Exercise a single read and every possible two-read split,
                // including a boundary in an escape sequence and between CR and LF.
                for (i in 0..bytes.length) {
                    shell.start()
                    if (i > 0) shell.send(bytes.take(i))
                    if (i < bytes.length) shell.send(bytes.drop(i))
                    assertEquals("split=$i", prefix + name, shell.complete())
                }
            }
        }
    }
}
