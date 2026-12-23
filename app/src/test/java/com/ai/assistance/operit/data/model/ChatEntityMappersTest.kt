package com.ai.assistance.operit.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ChatEntityMappersTest {
    // A database read makes new texts every time, equal ones included.
    private fun row(id: String, title: String = "chat $id") = ChatEntity(
        id = String(id.toCharArray()),
        title = title,
        createdAt = 1_000L,
        updatedAt = 2_000L,
        parentChatId = String("parent".toCharArray()),
        folderId = String("ungrouped".toCharArray()),
    )

    private fun List<ChatEntity>.read(previous: List<ChatHistory> = emptyList()) =
        toChatHistories(previous) { id -> id.takeUnless { it == "ungrouped" } }

    @Test
    fun `a list read again keeps unchanged rows and follows the new order and content`() {
        val first = listOf(row("a"), row("b"), row("c")).read()
        val second = listOf(row("c"), row("a", title = "renamed"), row("d")).read(first)

        assertEquals(listOf("c", "a", "d"), second.map { it.id })
        assertSame(first[2], second[0])
        assertNotSame(first[0], second[1])
        assertEquals("renamed", second[1].title)
        assertEquals(null, second[2].folderId)
        // New rows hold the same parent text as the ones that stayed.
        assertSame(first[0].parentChatId, second[2].parentChatId)
    }
}
