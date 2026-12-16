package com.ai.assistance.operit.features.orbit

import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitIntervalScheduleTest {
    private val minute = 60_000L
    private val step = 15 * minute

    @Test fun `a run's own length does not push the next turn back`() {
        // Due 06:24:32, done 06:26:14: the next turn is 06:39:32, not 06:41:14.
        val due = 1_000_000L
        assertEquals(due + step, OrbitTaskRepository.intervalNext(due, step, due + 102_000L))
    }

    @Test fun `turns missed by a long run are skipped`() {
        val due = 1_000_000L
        assertEquals(due + 3 * step, OrbitTaskRepository.intervalNext(due, step, due + 2 * step))
        assertEquals(due + 3 * step, OrbitTaskRepository.intervalNext(due, step, due + 2 * step + minute))
    }

    @Test fun `a run before its time starts a fresh beat`() {
        val now = 1_000_000L
        assertEquals(now + step, OrbitTaskRepository.intervalNext(now + 5 * minute, step, now))
        assertEquals(now + step, OrbitTaskRepository.intervalNext(0, step, now))
    }

    @Test fun `a run started early by hand starts a fresh beat even when it ends after its time`() {
        // Due 06:30, run by hand at 06:29, done 06:44:59: the next turn is 15 minutes after that.
        val due = 1_000_000L
        val started = due - minute
        val done = due + 15 * minute - 1_000L
        assertEquals(done + step, OrbitTaskRepository.intervalNext(due, step, done, started))
    }
}
