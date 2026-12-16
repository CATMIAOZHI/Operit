package com.ai.assistance.operit.ui.features.orbit

import com.ai.assistance.operit.data.dao.OrbitActivityRow
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitActivityHistoryTest {
    private fun history(
        zone: String = "Asia/Taipei",
        runs: List<OrbitActivityRow> = emptyList(),
        turns: List<OrbitChatTurn> = emptyList(),
    ) = orbitActivityHistory(runs, OrbitChatTurns(turns, false), emptyList(), emptyList(), listOf("chat"), ZoneId.of(zone))

    private fun turn(at: String): OrbitChatTurn {
        val time = Instant.parse(at).toEpochMilli()
        return OrbitChatTurn(OrbitProcess.ChatTurn("chat", listOf(time), "Question", time), "Reply")
    }

    @Test
    fun emptyHistoryHasNoGroups() {
        val empty = history()
        assertTrue(empty.days.isEmpty())
        assertFalse(empty.running)
        assertFalse(empty.hasEarlier)
        assertTrue(orbitUserSchedules(emptyList(), emptySet()).isEmpty())
    }

    @Test
    fun showEarlierAppearsOnlyWhenRowsArePastTheLimit() {
        val turns = (0 until 5).map { turn("2026-12-0${it + 1}T03:00:00Z") }
        val chat = OrbitChatTurns(turns, false)
        fun read(limit: Int) =
            orbitActivityHistory(emptyList(), chat, emptyList(), emptyList(), listOf("chat"), ZoneId.of("UTC"), limit)
        val short = read(3)
        assertTrue(short.hasEarlier)
        assertEquals(3, short.days.values.flatten().size)
        assertEquals(LocalDate.of(2026, 12, 3), short.days.keys.last())
        assertFalse(read(5).hasEarlier)
        val time = Instant.parse("2026-12-01T03:00:00Z").toEpochMilli()
        val run = OrbitActivityRow("r", "task", "Title", "ASSIST", "COMPLETED", "", "", time, time, 1)
        // Exactly a full page is not "earlier": only the probe row past the page is.
        val fullPage = orbitActivityHistory(listOf(run), null, emptyList(), emptyList(), listOf("chat"), ZoneId.of("UTC"), 1)
        assertFalse(fullPage.hasEarlier)
        val older = run.copy(id = "older", startedAt = time - 60_000, finishedAt = time - 60_000)
        val probed = orbitActivityHistory(listOf(run, older), null, emptyList(), emptyList(), listOf("chat"), ZoneId.of("UTC"), 1)
        assertTrue(probed.hasEarlier)
        assertEquals(listOf<OrbitWorkRow>(OrbitWorkRow.Run(run)), probed.days.values.flatten())
    }

    @Test
    fun aChatCutShortHidesRowsOlderThanItsOldestReadTurn() {
        val newest = turn("2026-12-05T03:00:00Z")
        val oldestRead = turn("2026-12-04T03:00:00Z")
        val runTime = Instant.parse("2026-12-01T03:00:00Z").toEpochMilli()
        // An old run would otherwise show below a gap in the chat's turns.
        val oldRun = OrbitActivityRow("old", "task", "Title", "ASSIST", "COMPLETED", "", "", runTime, runTime, 1)
        val chat = OrbitChatTurns(listOf(newest, oldestRead), false, coveredFrom = oldestRead.process.time)
        val result =
            orbitActivityHistory(listOf(oldRun), chat, emptyList(), emptyList(), listOf("chat"), ZoneId.of("UTC"), 200)
        assertTrue(result.hasEarlier)
        assertFalse(result.days.values.flatten().any { it is OrbitWorkRow.Run })
    }

    @Test
    fun nextAfterFindsTheFirstLaterStart() {
        val starts = listOf(10L, 20L, 30L)
        assertEquals(10L, OrbitWork.nextAfter(starts, 5))
        assertEquals(30L, OrbitWork.nextAfter(starts, 20))
        assertEquals(30L, OrbitWork.nextAfter(starts, 25))
        assertEquals(null, OrbitWork.nextAfter(starts, 30))
        assertEquals(null, OrbitWork.nextAfter(emptyList(), 1))
    }

    @Test
    fun localNewYearSeparatesTalkOnlyWhereMidnightPassed() {
        val before = turn("2025-12-31T15:59:59Z")
        val after = turn("2025-12-31T16:00:00Z")
        val turns = listOf(before, after)
        val taipei = history(turns = turns).days
        assertEquals(listOf(LocalDate.of(2026, 1, 1), LocalDate.of(2025, 12, 31)), taipei.keys.toList())
        assertEquals(listOf(OrbitWorkRow.Turn(after), OrbitWorkRow.Turn(before)), taipei.values.flatten())
        val utc = history("UTC", turns = turns).days
        assertEquals(OrbitWorkRow.Talk(listOf(after, before)), utc.values.single().single())
    }

    @Test
    fun repeatedHourBelongsToOneLocalDay() {
        val first = turn("2026-11-01T05:30:00Z")
        val second = turn("2026-11-01T06:30:00Z")
        val days = history("America/New_York", turns = listOf(first, second)).days
        assertEquals(LocalDate.of(2026, 11, 1), days.keys.single())
        assertEquals(OrbitWorkRow.Talk(listOf(second, first)), days.values.single().single())
    }

    @Test
    fun completedRunStaysOnItsStartDayAndActiveRunStaysPinned() {
        val time = Instant.parse("2026-12-09T15:59:59Z").toEpochMilli()
        val completed = OrbitActivityRow("done", "task", "Title", "ASSIST", "COMPLETED", "", "", time, time + 5000, 1)
        val active = completed.copy(id = "active", state = "RUNNING")
        val result = history(runs = listOf(active, completed))
        assertEquals(listOf(active), result.runningRuns)
        assertEquals(mapOf(LocalDate.of(2026, 12, 9) to listOf(OrbitWorkRow.Run(completed))), result.days)
    }

    @Test
    fun datesIncludeTheYearOnlyWhenItDiffers() {
        val today = LocalDate.of(2026, 12, 11)
        val day = LocalDate.of(2026, 12, 9)
        val previous = day.minusYears(1)
        assertEquals("12月9日", orbitActivityDate(day, today, Locale.CHINA))
        assertEquals("Dec 09", orbitActivityDate(day, today, Locale.US))
        assertEquals("2025年12月9日", orbitActivityDate(previous, today, Locale.CHINA))
        assertEquals("Dec 09, 2025", orbitActivityDate(previous, today, Locale.US))
    }

    @Test
    fun schedulesMatchProfileTabIncludingOneTimeRemindersButExcludingInternalCheckIns() {
        val reminder = OrbitTaskEntity(
            id = "reminder", orbitId = "orbit", chatId = "chat", title = "Reminder", instruction = "",
            kind = "ASSIST", source = "", intervalMinutes = 15, dailyMinute = 0, notifyPolicy = "ALWAYS",
            state = "ACTIVE", version = 1, nextRunAt = 1, lastObservation = "", lastFingerprint = "",
            createdAt = 0, updatedAt = 0, scheduleMode = "ONCE",
        )
        val paused = reminder.copy(id = "paused", state = "PAUSED", scheduleMode = "DAILY")
        val tasks = listOf(
            reminder, paused, reminder.copy(id = "system"), reminder.copy(id = "internal", kind = "ONCE"),
            reminder.copy(id = "done", state = "DONE"), reminder.copy(id = "cancelled", state = "CANCELLED"),
        )
        assertEquals(listOf(reminder, paused), orbitUserSchedules(tasks, setOf("system")))
    }
}
