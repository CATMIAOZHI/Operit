package com.ai.assistance.operit.core.tools.system

import com.ai.assistance.operit.terminal.CommandExecutionEvent
import com.ai.assistance.operit.core.tools.TerminalTaskResultData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test

class TerminalTaskRegistryTest {
    private companion object { const val CHAT = "chat" }

    @Test fun `new input yields wait without cancelling background command`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope)
            val finish = CompletableDeferred<Unit>()
            val input = CompletableDeferred<Unit>()
            val id = registry.start(CHAT, "session", 10_000) { id -> flow {
                finish.await()
                emit(event(id, "done", true))
            } }
            val waiter = async { registry.poll(CHAT, id, 30_000) { input.await() } }
            input.complete(Unit)
            assertEquals("running", withTimeout(1_000) { waiter.await() }.status)
            finish.complete(Unit)
            assertEquals("completed", registry.poll(CHAT, id, 1_000).status)
        } finally { scope.cancel() }
    }
    private fun event(id: String, text: String, done: Boolean = false) =
        CommandExecutionEvent(id, "session", text, done)

    @Test fun `a prompt wakes the stream without adding a line to the running task`() = runBlocking {
        val registry = TerminalTaskRegistry(this)
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val id = registry.start(CHAT, "session", 10_000) { id -> flow {
            emit(event(id, "one\ntwo"))
            emit(event(id, "").copy(screen = "one\ntwo\nname?"))
            waiting.complete(Unit)
            resume.await()
            emit(event(id, "one\ntwo\nname? Ada", true))
        } }
        waiting.await()
        val live = registry.poll(CHAT, id, 0)
        assertEquals("running", live.status)
        assertEquals("one\ntwo", live.output)
        assertEquals("one\ntwo\nname?", live.screen)
        assertFalse(live.outputTruncated)
        resume.complete(Unit)
        assertEquals("one\ntwo\nname? Ada", registry.poll(CHAT, id, 1_000).output)
    }

    @Test fun `running and timed out previews count upstream and local omissions once`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope, outputLimit = 8)
            val ready = CompletableDeferred<Unit>()
            val id = registry.start(CHAT, "session", 500) { id -> flow {
                val notice = "\n[… 100 characters omitted …]\n"
                emit(event(id, "ab${notice}cdefgh").copy(outputCut = true,
                    originalOutputChars = 108, noticeStart = 2, noticeLength = notice.length))
                emit(event(id, "xy"))
                ready.complete(Unit)
                awaitCancellation()
            } }
            ready.await()
            val live = registry.poll(CHAT, id, 0)
            assertEquals("running", live.status)
            assertEquals("ab\n[… 103 characters omitted …]\nfgh\nxy", live.output)
            val timedOut = registry.poll(CHAT, id, 2000)
            assertEquals("timed_out", timedOut.status)
            assertEquals(live.output, timedOut.output)
            assertTrue(timedOut.outputTruncated)
        } finally { scope.cancel() }
    }

    @Test fun `bridge JSON preserves timeout and output semantics`() {
        val result = TerminalTaskResultData("run", "session", "timed_out", "tail", false,
            "execution_timeout", "head_tail_snapshot", true, null, null, null)
        val json = Json.parseToJsonElement(result.toJson()).jsonObject
        assertEquals("true", json.getValue("timedOut").jsonPrimitive.content)
        assertEquals("head_tail_snapshot", json.getValue("outputMode").jsonPrimitive.content)
        assertEquals("null", json.getValue("exitCode").toString())
    }

    @Test fun `dynamic screens replace each other without polluting log or hiding nonzero exit`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope)
            val id = registry.start(CHAT, "session", 1000) { id -> flow {
                emit(event(id, "log"))
                emit(event(id, "").copy(screen = "10%"))
                emit(event(id, "").copy(screen = "20%"))
                emit(event(id, "log", true).copy(exitCode = 2))
            } }
            val result = registry.poll(CHAT, id, 1000)
            assertEquals("log", result.output)
            assertEquals("20%", result.screen)
            assertEquals("completed", result.status)
            assertEquals(2, result.exitCode)
            assertNull(result.sessionExitCode)
        } finally { scope.cancel() }
    }

    @Test fun `yield and cancelled poll leave collector alive and final result is repeatable`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope)
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var collectorCancelled = false
            val id = registry.start(CHAT, "session", 10_000) { id -> flow {
                try {
                    emit(event(id, "working"))
                    emit(event(id, "second line"))
                    started.complete(Unit)
                    finish.await()
                    emit(event(id, "finished", true))
                } finally { collectorCancelled = true }
            } }
            started.await()
            assertEquals("running", registry.poll(CHAT, id, 5).status)
            assertEquals("working\nsecond line", registry.poll(CHAT, id, 0).output)
            val poller = launch { registry.poll(CHAT, id, 30_000) }
            yield()
            poller.cancelAndJoin()
            assertFalse(collectorCancelled)
            finish.complete(Unit)
            val result = registry.poll(CHAT, id, 1_000)
            assertEquals("completed", result.status)
            assertEquals("finished", result.output)
            assertEquals(result, registry.poll(CHAT, id, 0))
        } finally { scope.cancel() }
    }

    @Test fun `cancel targets only requested run and waits for collector cleanup`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope)
            val started = CompletableDeferred<Unit>()
            val cleaned = CompletableDeferred<Unit>()
            val a = registry.start(CHAT, "session", 10_000) { flow {
                try { started.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { delay(10); cleaned.complete(Unit) } }
            } }
            val b = registry.start(CHAT, "session", 10_000) { flow { awaitCancellation() } }
            started.await()
            assertEquals("cancelled", registry.cancel(CHAT, a).status)
            assertTrue(cleaned.isCompleted)
            assertEquals("running", registry.poll(CHAT, b, 0).status)
        } finally { scope.cancel() }
    }

    @Test fun `execution deadline survives yield and reports timeout`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope)
            val id = registry.start(CHAT, "session", 30) { flow { awaitCancellation() } }
            assertEquals("timed_out", registry.poll(CHAT, id, 1_000).status)
        } finally { scope.cancel() }
    }

    @Test fun `bounded output and registry evict only finished tasks`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope, capacity = 1, outputLimit = 8)
            val id = registry.start(CHAT, "session", 10_000) { id -> flow {
                emit(event(id, "0123456789", true))
            } }
            val result = registry.poll(CHAT, id, 1_000)
            assertEquals("01\n[… 2 characters omitted …]\n456789", result.output)
            assertTrue(result.outputTruncated)
            val active = registry.start(CHAT, "session", 10_000) { flow { awaitCancellation() } }
            assertEquals(active, registry.latest(CHAT, "session"))
            try {
                registry.start(CHAT, "session", 10_000) { flow { awaitCancellation() } }
                fail("Must not evict active tasks")
            } catch (_: IllegalStateException) { }
            assertEquals("running", registry.poll(CHAT, active, 0).status)
        } finally { scope.cancel() }
    }

    @Test fun `cancelled owner scope does not leave a permanently running entry`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.cancel()
        val registry = TerminalTaskRegistry(scope)
        val id = registry.start(CHAT, "session", 1000) { flow { awaitCancellation() } }
        assertEquals("cancelled", registry.poll(CHAT, id, 1000).status)
    }

    @Test fun `a run belongs to the chat that started it`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registry = TerminalTaskRegistry(scope)
            val id = registry.start(CHAT, "session", 10_000) { flow { awaitCancellation() } }
            assertNull(registry.latest("other", "session"))
            try {
                registry.poll("other", id, 0)
                fail("Another chat must not see this run")
            } catch (_: IllegalStateException) { }
            try {
                registry.cancel("other", id)
                fail("Another chat must not cancel this run")
            } catch (_: IllegalStateException) { }
            assertEquals("running", registry.poll(CHAT, id, 0).status)
        } finally { scope.cancel() }
    }
}
