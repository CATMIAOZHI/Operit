package com.ai.assistance.operit.ui.features.chat.components

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

class OrbitChatTimeRowsTest {
    private val minute = 60_000L

    @Test fun aTimeShowsOnTheFirstMessageAndAfterAPause() {
        val rows = listOf(
            "a" to 0L,
            "a2" to 0L, // a second row of the same message
            "b" to 2 * minute,
            "hidden" to null, // a row without a message
            "c" to 8 * minute, // 6 minutes after b
            "d" to 8 * minute + 5, // a split reply, saved right after
        )
        assertEquals(mapOf("a" to 0L, "c" to 8 * minute), orbitChatTimeRows(rows))
    }

    @Test fun dayWindowHandlesMidnightSpringForwardDst() {
        val previous = TimeZone.getDefault()
        try {
            val santiago = TimeZone.getTimeZone("America/Santiago")
            TimeZone.setDefault(santiago)
            val zone = santiago.toZoneId()
            val noon = LocalDate.of(2024, 9, 8).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val window = OrbitChatDay.computeWindow(noon)
            assertEquals(LocalDate.of(2024, 9, 8).atStartOfDay(zone).toInstant().toEpochMilli(), window.todayStart)
            assertEquals(LocalDate.of(2024, 9, 7).atStartOfDay(zone).toInstant().toEpochMilli(), window.yesterdayStart)
            assertEquals(LocalDate.of(2024, 9, 2).atStartOfDay(zone).toInstant().toEpochMilli(), window.sixDaysAgoStart)
            assertEquals(LocalDate.of(2024, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli(), window.yearStart)
            // 00:30 on 2024-09-07 must fall inside "yesterday", not be pushed into "two days ago".
            val prevEarlyMorning = LocalDate.of(2024, 9, 7).atTime(0, 30).atZone(zone).toInstant().toEpochMilli()
            assertEquals(true, prevEarlyMorning >= window.yesterdayStart && prevEarlyMorning < window.todayStart)
        } finally {
            TimeZone.setDefault(previous)
        }
    }
}
