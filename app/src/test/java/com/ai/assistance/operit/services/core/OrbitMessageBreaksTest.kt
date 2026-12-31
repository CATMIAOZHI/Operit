package com.ai.assistance.operit.services.core

import com.ai.assistance.operit.data.model.ChatMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitMessageBreaksTest {
    private fun reply(content: String, timestamp: Long = 100L) = ChatMessage(
        sender = "ai", content = content, timestamp = timestamp,
        inputTokens = 50, outputTokens = 20, sentAt = 90L, completedAt = 99L,
    )

    @Test fun splitPartsGoBackToTheModelWithTheirBreaks() = runBlocking {
        val rows = OrbitMessageBreaks.split(reply("一<message_break/>二\n<message_break/>\n三")) { emptyMap() }
        assertEquals(listOf("一", "二", "三"), rows.map { it.content })

        val joined = OrbitMessageBreaks.rejoin(listOf(ChatMessage("user", "hi", timestamp = 50L)) + rows)
        assertEquals(2, joined.size)
        assertEquals("一\n<message_break/>\n二\n<message_break/>\n三", joined[1].content)
        assertEquals(100L, joined[1].timestamp)
    }

    @Test fun aBreakRightAfterAQuoteKeepsTheQuoteWithItsWords() = runBlocking {
        suspend fun rows(content: String) = OrbitMessageBreaks.split(reply(content)) { emptyMap() }.map { it.content }
        fun quote(status: String) = "<tool name=\"orbit_quote\"></tool><tool_result name=\"orbit_quote\" status=\"$status\">" +
            "<content>{\"quoted\":{\"message_id\":5,\"excerpt\":\"几点了\"}}</content></tool_result>\n"
        val made = quote("success")
        assertEquals(listOf("$made<message_break/>一", "二"), rows("$made<message_break/>一<message_break/>二"))
        val thought = "$made<think>想</think><message_break/><message_break/>一"
        assertEquals(listOf(thought), rows(thought))
        // With nothing quoted, or words already under it, a break is a cut as ever.
        assertEquals(listOf("甲${quote("error").trimEnd()}", "乙"), rows("甲${quote("error")}<message_break/>乙"))
        assertEquals(listOf("${made}一", "二"), rows("${made}一<message_break/>二"))
    }

    @Test fun separateRepliesStaySeparate() {
        val first = reply("早上好")
        val second = reply("还在吗", timestamp = 200L).copy(sentAt = 190L, completedAt = 199L)
        assertEquals(listOf(first, second), OrbitMessageBreaks.rejoin(listOf(first, second)))
    }
}
