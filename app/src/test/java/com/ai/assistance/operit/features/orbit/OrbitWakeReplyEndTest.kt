package com.ai.assistance.operit.features.orbit

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** When what waits for a busy chat goes: right after a reply, not right after a stop. */
@OptIn(ExperimentalCoroutinesApi::class)
class OrbitWakeReplyEndTest {
    private val replying = MutableStateFlow(true)
    private val summarizing = MutableStateFlow(false)
    private var completed = 5L

    /** Plays [events] while waiting; returns when the wait ended, in virtual milliseconds. */
    private suspend fun TestScope.endsAfter(events: suspend () -> Unit): Long {
        val wait = async {
            OrbitWake.awaitReplyEnd(combine(replying, summarizing) { r, s -> !r && !s },
                { !replying.value && !summarizing.value }, { replying.value }, { completed })
            currentTime
        }
        events()
        return wait.await()
    }

    private fun finishReply() {
        replying.value = false
        completed++
    }

    @Test fun `a finished reply is followed after a second`() = runTest {
        assertEquals(11_000L, endsAfter { delay(10_000); finishReply() })
    }

    @Test fun `a stopped reply is followed only after a minute more`() = runTest {
        assertEquals(71_000L, endsAfter { delay(10_000); replying.value = false })
    }

    @Test fun `a queued message goes first and its own stop counts`() = runTest {
        assertEquals(20_000L + 61_000L, endsAfter {
            delay(10_000); finishReply()
            delay(500); replying.value = true
            delay(9_500); replying.value = false
        })
    }

    @Test fun `a second stop within the pause starts the pause over`() = runTest {
        assertEquals(68_000L + 61_000L, endsAfter {
            delay(10_000); replying.value = false
            delay(30_000); replying.value = true
            delay(28_000); replying.value = false
        })
    }

    @Test fun `a summary after a finished reply is waited out without the longer pause`() = runTest {
        assertEquals(41_000L, endsAfter {
            delay(10_000); finishReply()
            delay(500); summarizing.value = true
            delay(29_500); summarizing.value = false
        })
    }

    @Test fun `with only a summary going on nothing was stopped, so there is no longer pause`() = runTest {
        replying.value = false
        summarizing.value = true
        assertEquals(11_000L, endsAfter { delay(10_000); summarizing.value = false })
    }
}
