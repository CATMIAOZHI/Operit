package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.features.orbit.OrbitChatCards
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

class OrbitChatTimeRowsTest {
    private val minute = 60_000L
    private val said = { time: Long -> ChatMessage("ai", "hi", time) }

    @Test fun aTimeShowsOnTheFirstMessageAndAfterAPause() {
        val rows = listOf(
            "a" to said(0),
            "a2" to said(0), // a second row of the same message
            "b" to said(2 * minute),
            "hidden" to null, // a row without a message
            "c" to said(8 * minute), // 6 minutes after b
            "d" to said(8 * minute + 5), // a split reply, saved right after
        )
        assertEquals(mapOf("a" to 0L, "c" to 8 * minute), orbitChatTimeRows(rows))
    }

    /** The chat as shown, and the time line above each of its messages, by place. */
    private fun shown(vararg messages: ChatMessage): Pair<List<ChatMessage>, Map<String, Long>> {
        val rows = OrbitSpeech.history(messages.toList())
        return rows to orbitChatTimeRows(rows.mapIndexed { i, m -> "$i" to m.takeUnless(OrbitSpeech::hidden) })
    }

    private fun reply(words: String, start: Long, done: Long): ChatMessage {
        val card = OrbitChatCards.task("a", "提醒")
        return ChatMessage("ai", "$words<tool_result name=\"orbit_task\" status=\"success\"><content>" +
            org.json.JSONObject().put(OrbitChatCards.KEY, card) + "</content></tool_result>", start, completedAt = done)
    }

    @Test fun cardsOfALongReplyShowWhenTheyWereSent() {
        val ask = ChatMessage("user", "改一下", 0)
        val later = ChatMessage("user", "好", 16 * minute)
        // The words keep the reply's time, the card has its own, and the next message counts from it.
        val (rows, lines) = shown(ask, reply("我看看", 1, 15 * minute), later)
        assertEquals(15 * minute, rows[1].orbitCardsAt)
        assertEquals(mapOf("0" to 0L), lines)
        // Without words above it, the card's time goes above the whole message.
        assertEquals(mapOf("0" to 0L, "1" to 15 * minute), shown(ask, reply("", 1, 15 * minute), later).second)
        // A short reply and its card belong together.
        assertEquals(0L, shown(ask, reply("改好了", 1, 2 * minute)).first[1].orbitCardsAt)
        // An old reply written again: its new time would come before an earlier message.
        assertEquals(0L, shown(ask, reply("改好了", 1, 60 * minute), later).first[1].orbitCardsAt)
        // The same when the next message is on a page not loaded yet.
        val page = listOf(ask, reply("改好了", 1, 60 * minute))
        assertEquals(0L, OrbitSpeech.windowHistory(page, nextTurnAt = 16 * minute)[1].orbitCardsAt)
        // A long reply shared in parts: the part with only the card has the card's time.
        val part = rows[1].copy(content = "\n\n" + rows[1].content.substring(rows[1].content.indexOf("```")))
        assertEquals(15 * minute, part.orbitShownFrom)
    }

    @Test fun aCardSentFromTheBackgroundShowsItsTimeSoonAfterAMessage() {
        fun card(time: Long) = OrbitChatCards.backgroundTask("a", "提醒").copy(timestamp = time)
        val (_, lines) = shown(ChatMessage("ai", "早", 0), card(30_000), card(3 * minute), ChatMessage("ai", "嗯", 4 * minute))
        assertEquals(mapOf("0" to 0L, "2" to 3 * minute), lines)
        // Come in while a long reply was being written: that reply's card and this one each show their own time.
        val (rows, both) = shown(ChatMessage("user", "改一下", 0), reply("我看看", 1, 15 * minute), card(2 * minute))
        assertEquals(15 * minute, rows[1].orbitCardsAt)
        assertEquals(mapOf("0" to 0L, "2" to 2 * minute), both)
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

    @Test fun onlyTheOtherSideSitsFurtherAway() {
        val user = { time: Long -> ChatMessage("user", "hi", time) }
        assertEquals(true, orbitTurnPasses(user(0), said(minute)))
        assertEquals(true, orbitTurnPasses(said(0), user(minute)))
        assertEquals(false, orbitTurnPasses(user(0), user(minute)))
        assertEquals(false, orbitTurnPasses(said(0), said(minute)))
        // The time line after a pause keeps them apart already.
        assertEquals(false, orbitTurnPasses(user(0), said(6 * minute)))
        // Orbit's cards after the user's message count as Orbit's.
        assertEquals(false, orbitTurnPasses(user(0), said(minute), cardsBetween = true))
        assertEquals(true, orbitTurnPasses(user(0), user(minute), cardsBetween = true))
    }
}
