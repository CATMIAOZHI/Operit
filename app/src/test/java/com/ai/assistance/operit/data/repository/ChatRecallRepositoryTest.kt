package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.data.dao.ChatContentDao
import com.ai.assistance.operit.data.dao.ChatRecallHit
import com.ai.assistance.operit.data.dao.ChatRecallHead
import com.ai.assistance.operit.data.dao.ChatRecallPart
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.*

class ChatRecallRepositoryTest {
    @Test fun filteredSearchReadsEachShortHitWithoutASeparateRoleQuery() = runBlocking {
        val dao = mock<ChatContentDao>()
        val hits = listOf(ChatRecallHit(1,"chat","T","ai",1,"q"), ChatRecallHit(2,"chat","T","user",2,"q"))
        whenever(dao.searchRecallIndex(any(),any(),any(),any(),any(),any(),any(),any(),eq(0),eq(""),eq(0L))).thenReturn(hits)
        for (hit in hits) {
            val source = if (hit.sender == "ai") "<think>secret</think>q" else "q"
            whenever(dao.readRecallHead(hit.messageId, 0, 0, ""))
                .thenReturn(ChatRecallHead(hit.sender, source.toByteArray()))
            whenever(dao.readRecallMessageBytes(eq(hit.messageId), any(), eq(0), eq(""))).thenAnswer {
                if (it.getArgument<Long>(1) == 0L) source.toByteArray() else byteArrayOf()
            }
        }
        val rows = ChatRecallRepository(dao).execute(mapOf("query" to "q"), true).getJSONArray("messages")
        assertEquals(listOf("q","q"), (0 until rows.length()).map { rows.getJSONObject(it).getString("excerpt") })
        // Previously measured 7: one search, plus one role and two byte reads per hit.
        // Each hit now reads its role and first bytes together, then checks for another chunk.
        assertEquals(5, mockingDetails(dao).invocations.size)
    }

    @Test fun learningSearchAndReadUseTheSameCleanedCoordinatesBeyond128k() = runBlocking {
        val dao=mock<ChatContentDao>()
        val text="<think>private</think>"+"x".repeat(160000)+" actualInputTokens "+"z".repeat(10000)
        val bytes=text.toByteArray()
        whenever(dao.readRecallHead(1,0,0,"")).thenReturn(ChatRecallHead("ai", bytes.copyOfRange(0,32768)))
        whenever(dao.readRecallMessagePart(eq(1L),any(),any(),eq(0),eq(""))).thenReturn(
            ChatRecallPart(1,"chat","ai",1,"",text.length))
        whenever(dao.readRecallMessageBytes(eq(1L),any(),eq(0),eq(""))).thenAnswer {
            val from=it.getArgument<Long>(1).toInt()
            bytes.copyOfRange(from,minOf(from+32768,bytes.size))
        }
        whenever(dao.searchRecallIndex(any(),any(),any(),any(),any(),any(),any(),any(),eq(0),eq(""),eq(0L))).thenReturn(
            listOf(ChatRecallHit(1,"chat","Title","ai",1,"[actualInputTokens]")))
        val repo=ChatRecallRepository(dao)
        val found=repo.execute(mapOf("query" to "actualInputTokens"),true)
            .getJSONArray("messages").getJSONObject(0)
        assertTrue(found.getString("excerpt").contains("actualInputTokens"))
        assertTrue(found.getInt("char_offset")>150000)
        assertFalse(found.getBoolean("source_truncated"))
        val read=repo.execute(mapOf("mode" to "message","message_id" to "1",
            "char_offset" to found.getInt("char_offset").toString()),true).getJSONObject("message")
        assertTrue(read.getString("content").startsWith(found.getString("excerpt")))
        assertEquals(160000+" actualInputTokens ".length+10000,read.getInt("total_chars"))
    }
}
