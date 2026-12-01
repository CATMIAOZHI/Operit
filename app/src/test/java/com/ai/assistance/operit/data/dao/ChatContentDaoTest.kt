package com.ai.assistance.operit.data.dao

import android.content.Context
import androidx.room.Room
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import com.ai.assistance.operit.data.stats.JdbcSQLiteDriver
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ChatContentDaoTest {
    @Test fun `Orbit fork metadata respects cutoff visibility and selected variant`() = runBlocking {
        database.chatDao().insertChat(ChatEntity(id="fork", title="Fork"))
        database.chatDao().insertChat(ChatEntity(id="other", title="Other"))
        val rows = listOf(
            MessageEntity(chatId="fork", sender="user", content="Earlier", timestamp=1, orderIndex=0),
            MessageEntity(chatId="fork", sender="ai", content="Sealed", timestamp=2, orderIndex=1,
                displayMode="ASSISTANT_INTERMEDIATE", selectedVariantIndex=2),
            MessageEntity(chatId="fork", sender="user", content="Hidden", timestamp=3, orderIndex=2,
                displayMode="HIDDEN_PLACEHOLDER"),
            MessageEntity(chatId="fork", sender="user", content="Later", timestamp=4, orderIndex=3),
            MessageEntity(chatId="other", sender="user", content="Other chat", timestamp=2, orderIndex=0),
        )
        rows.forEach { database.messageDao().insertMessage(it) }
        val result = database.messageDao().getOrbitForkSources("fork", 3, 80)
        assertEquals(listOf(2L, 1L), result.map { it.timestamp })
        assertEquals(2, result.first().selectedVariantIndex)
        assertEquals(listOf(2L), database.messageDao().getOrbitForkSources("fork", 3, 1).map { it.timestamp })
    }

    @Test fun `learning cutoff filters before pagination and direct reads but not ordinary history`() = runBlocking {
        val dao = database.chatContentDao()
        database.chatDao().insertChat(ChatEntity(id="learning",title="Learning"))
        val old = (0..24).map { index ->
            database.messageDao().insertMessage(MessageEntity(chatId="learning",sender="user",
                content="needle old",timestamp=index.toLong(),orderIndex=index))
        }
        val fresh = database.messageDao().insertMessage(MessageEntity(chatId="learning",sender="user",
            content="needle new",timestamp=30,orderIndex=30))
        val copied = database.messageDao().insertMessage(MessageEntity(chatId="learning",sender="user",
            content="needle copied old",timestamp=5,orderIndex=31))
        val learner = com.ai.assistance.operit.data.repository.ChatRecallRepository(dao, minimumMessageId=fresh,
            minimumTimestamp=26)
        assertEquals(listOf(fresh), learner.search("needle").map { it.messageId })
        assertEquals(listOf(fresh), learner.search("needle",literal=true).map { it.messageId })
        assertEquals(listOf(fresh), learner.session("learning").map { it.messageId })
        assertEquals(listOf(fresh), learner.context(fresh).map { it.messageId })
        assertEquals(emptyList<ChatRecallHit>(), learner.context(old.first()))
        assertEquals(null, learner.message(old.first()))
        assertEquals(null, learner.message(copied))
        assertEquals(true, com.ai.assistance.operit.data.repository.ChatRecallRepository(dao).message(old.first()) != null)
        assertEquals(copied, dao.memoryLearningHorizon())
    }
    @Test fun `Orbit recall isolates every mode before pagination in both directions`() = runBlocking {
        val dao = database.chatContentDao()
        val ids = mutableMapOf<String, Long>()
        for (chat in listOf("global", "orbit-a", "orbit-b")) {
            database.chatDao().insertChat(ChatEntity(id=chat,title=chat,updatedAt=10))
            ids[chat] = database.messageDao().insertMessage(MessageEntity(chatId=chat,sender="ai",
                content="needle $chat",timestamp=10,orderIndex=0))
        }
        val a = com.ai.assistance.operit.data.repository.ChatRecallRepository(dao) { 1 to com.ai.assistance.operit.data.repository.encodeRecallScope(listOf("orbit-a")) }
        val global = com.ai.assistance.operit.data.repository.ChatRecallRepository(dao) { 2 to com.ai.assistance.operit.data.repository.encodeRecallScope(listOf("orbit-a","orbit-b")) }
        for ((repo, expected) in listOf(a to "orbit-a", global to "global")) {
            assertEquals(listOf(expected), repo.browse().map { it.chatId })
            assertEquals(listOf(expected), repo.search("needle").map { it.chatId })
            assertEquals(listOf(expected), repo.search("needle", literal=true).map { it.chatId })
            assertEquals(emptyList<ChatRecallHit>(), repo.search("needle", offset=1))
            for ((chat,id) in ids) {
                assertEquals(chat==expected, repo.session(chat).isNotEmpty())
                assertEquals(chat==expected, repo.context(id).isNotEmpty())
                assertEquals(chat==expected, repo.message(id)!=null)
                assertEquals(chat==expected, dao.readRecallMessageBytes(id,0,
                    if(expected=="global") 2 else 1,
                    com.ai.assistance.operit.data.repository.encodeRecallScope(if(expected=="global") listOf("orbit-a","orbit-b") else listOf("orbit-a")))!=null)
            }
        }
        assertEquals(emptyList<ChatRecallHit>(), com.ai.assistance.operit.data.repository.ChatRecallRepository(dao) {
            1 to ""
        }.search("needle"))
    }
    @Test fun `large recall scopes keep exact membership and filter before paging`() = runBlocking {
        val dao = database.chatContentDao()
        val unusual = "用户,😀\u0000scope"
        val scoped = (0 until 1200).map { "scope-$it" } + unusual
        val encoded = com.ai.assistance.operit.data.repository.encodeRecallScope(scoped)
        val messageIds = listOf("scope-1199", unusual, "outside", "scope-11990", "").associateWith { chat ->
            database.chatDao().insertChat(ChatEntity(id = chat, title = chat, updatedAt = 10))
            database.messageDao().insertMessage(MessageEntity(chatId = chat, sender = "user",
                content = "needle", timestamp = 10, orderIndex = 0))
        }
        for ((mode, expected) in listOf(1 to setOf("scope-1199", unusual), 2 to setOf("outside", "scope-11990", ""))) {
            val repo = com.ai.assistance.operit.data.repository.ChatRecallRepository(dao) { mode to encoded }
            assertEquals(expected, repo.search("needle").map { it.chatId }.toSet())
            assertEquals(expected, repo.search("needle", literal = true).map { it.chatId }.toSet())
            assertEquals(expected, repo.browse().map { it.chatId }.toSet())
            assertEquals(expected, expected.indices.flatMap {
                dao.browseRecallSessions("", 0, Long.MAX_VALUE, 1, it, mode, encoded)
            }.map { it.chatId }.toSet())
            assertEquals(expected, dao.searchRecallMessages("needle", 20, 0, mode, encoded).map { it.chatId }.toSet())
            for ((chat, id) in messageIds) {
                assertEquals(chat in expected, repo.session(chat).isNotEmpty())
                assertEquals(chat in expected, repo.context(id).isNotEmpty())
                assertEquals(chat in expected, repo.message(id) != null)
                assertEquals(chat in expected, dao.readRecallMessageBytes(id, 0, mode, encoded) != null)
            }
        }
        assertEquals(listOf(""), dao.browseRecallSessions("", 0, Long.MAX_VALUE, 20, 0,
            1, com.ai.assistance.operit.data.repository.encodeRecallScope(listOf(""))).map { it.chatId })
        assertEquals(emptyList<String>(), dao.browseRecallSessions("", 0, Long.MAX_VALUE, 20, 0,
            1, com.ai.assistance.operit.data.repository.encodeRecallScope(emptyList())).map { it.chatId })
    }

    private lateinit var tempDir: File
    private lateinit var database: AppDatabase

    @Before
    fun setUp() {
        tempDir = kotlin.io.path.createTempDirectory("chat-content-dao-test").toFile()
        database =
            Room.databaseBuilder(mockContext(tempDir), AppDatabase::class.java, "app_database")
                .setDriver(JdbcSQLiteDriver())
                .allowMainThreadQueries()
                .build()
    }

    @After
    fun tearDown() {
        database.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `FTS tracks edits and deletion with bounded snippets and visible filtered sessions`() = runBlocking {
        val dao = database.chatContentDao()
        database.chatDao().insertChat(ChatEntity(id="fts",title="FTS",characterCardName="work"))
        database.chatDao().insertChat(ChatEntity(id="secret",title="Hidden",isHidden=true))
        val id=database.messageDao().insertMessage(MessageEntity(chatId="fts",sender="user",
            content="needle "+"x".repeat(2_500_000),timestamp=10,orderIndex=0))
        database.messageDao().insertMessage(MessageEntity(chatId="secret",sender="user",
            content="needle secret",timestamp=10,orderIndex=0))
        val hit=dao.searchRecallIndex("\"needle\"","user","work","",0,20,20,0).single()
        assertEquals(id,hit.messageId)
        assertEquals(true,hit.excerpt.length<=2000)
        assertEquals(emptyList<ChatRecallHit>(),dao.searchRecallIndex("\"needle\"","ai","","",0,20,20,0))
        database.messageDao().updateMessageContent(id,"replacement")
        assertEquals(emptyList<ChatRecallHit>(),dao.searchRecallIndex("\"needle\"","","","",0,20,20,0))
        assertEquals(1,dao.searchRecallIndex("\"replacement\"","","","",0,20,20,0).size)
        database.messageDao().deleteAllMessagesForChat("fts")
        assertEquals(emptyList<ChatRecallHit>(),dao.searchRecallIndex("\"replacement\"","","","",0,20,20,0))
        assertEquals(listOf("fts"),dao.browseRecallSessions("work",0,Long.MAX_VALUE,20,0).map { it.chatId })
    }

    @Test
    fun `long messages with emoji can be read in complete codepoint pages`() = runBlocking {
        database.chatDao().insertChat(ChatEntity(id="pages",title="Pages"))
        val text="😀".repeat(5000)+"终点\u0000"+"word ".repeat(3000)
        val id=database.messageDao().insertMessage(MessageEntity(chatId="pages",sender="ai",content=text,orderIndex=0))
        val repo=com.ai.assistance.operit.data.repository.ChatRecallRepository(database.chatContentDao())
        var offset=0
        val collected=StringBuilder()
        while(true) {
            val page=repo.execute(mapOf("mode" to "message","message_id" to id.toString(),"char_offset" to offset.toString()))
                .getJSONObject("message")
            collected.append(page.getString("content"))
            if(page.isNull("next_char_offset")) break
            val next=page.getInt("next_char_offset")
            org.junit.Assert.assertTrue(next>offset)
            offset=next
        }
        assertEquals(text,collected.toString())
        assertEquals(listOf(id),repo.search("终点").map { it.messageId })
    }

    @Test
    fun `recall search excludes hidden and child chats and matches wildcard text literally`() = runBlocking {
        val chats = listOf(
            ChatEntity(id = "visible", title = "Visible"),
            ChatEntity(id = "hidden", title = "Hidden", isHidden = true),
            ChatEntity(id = "child", title = "Child", parentChatId = "visible")
        )
        chats.forEach { chat ->
            database.chatDao().insertChat(chat)
            database.messageDao().insertMessage(MessageEntity(chatId = chat.id, sender = "user",
                content = "prefix %_needle suffix", timestamp = 10L, orderIndex = 0))
        }
        database.messageDao().insertMessage(MessageEntity(chatId = "visible", sender = "tool",
            content = "%_needle", timestamp = 11L, orderIndex = 1))
        val dao = database.chatContentDao()
        val hits = dao.searchRecallMessages("%_NEEDLE", 20, 0)
        assertEquals(listOf("visible"), hits.map { it.chatId })
        assertEquals(listOf("visible"), dao.readRecallContext(hits.single().messageId).map { it.chatId })
        assertEquals(emptyList<ChatRecallHit>(), dao.searchRecallMessages("", 20, 0))
        assertEquals(emptyList<ChatRecallHit>(), dao.searchRecallMessages("%_needle", 20, 1))
    }

    @Test
    fun `variant counts come without any variant text`() = runBlocking {
        val chatId = "counted-variants"
        database.chatDao().insertChat(ChatEntity(id = chatId, title = "Counted"))
        for (index in 1..3) {
            database.messageVariantDao().insertVariant(MessageVariantEntity(
                chatId = chatId, messageTimestamp = 10L, variantIndex = index, content = "variant-$index",
            ))
        }
        database.messageVariantDao().insertVariant(MessageVariantEntity(
            chatId = chatId, messageTimestamp = 20L, variantIndex = 1, content = "other",
        ))
        assertEquals(
            mapOf(10L to 3, 20L to 1),
            database.chatContentDao().getVariantCountsForMessages(chatId, listOf(10L, 20L, 30L, 10L)),
        )
    }

    @Test
    fun `paging walks every row once even when timestamps tie`() = runBlocking {
        val chatId = "paged"
        database.chatDao().insertChat(ChatEntity(id = chatId, title = "Paged"))
        val stamps = listOf(1L, 2L, 2L, 2L, 3L, 4L, 4L)
        stamps.forEachIndexed { index, stamp ->
            database.messageDao().insertMessage(MessageEntity(chatId = chatId, sender = "user",
                content = "row-$index", timestamp = stamp, orderIndex = index))
        }
        val dao = database.chatContentDao()
        val seen = mutableListOf<String>()
        var afterTimestamp = Long.MIN_VALUE
        var afterId = Long.MIN_VALUE
        while (true) {
            val page = dao.getMessagesForChatPageAsc(chatId, afterTimestamp, afterId, 2)
            if (page.isEmpty()) break
            seen += page.map { it.content }
            afterTimestamp = page.last().timestamp
            afterId = page.last().messageId
        }
        assertEquals(stamps.indices.map { "row-$it" }, seen)
    }

    @Test
    fun `role rows name the selected variant's role without any text`() = runBlocking {
        val chatId = "role-rows"
        database.chatDao().insertChat(ChatEntity(id = chatId, title = "Roles"))
        listOf(
            MessageEntity(chatId = chatId, sender = "user", content = "a", timestamp = 1, orderIndex = 0),
            MessageEntity(chatId = chatId, sender = "ai", content = "b", timestamp = 2, orderIndex = 1,
                roleName = "Orbit", selectedVariantIndex = 1),
            MessageEntity(chatId = chatId, sender = "ai", content = "c", timestamp = 3, orderIndex = 2,
                roleName = "Orbit", selectedVariantIndex = 2),
        ).forEach { database.messageDao().insertMessage(it) }
        database.messageVariantDao().insertVariant(MessageVariantEntity(
            chatId = chatId, messageTimestamp = 2L, variantIndex = 1, content = "b1", roleName = "user",
        ))
        val rows = database.chatContentDao().getMessageRolesForChat(chatId)
        assertEquals(listOf(1L, 2L, 3L), rows.map { it.timestamp })
        assertEquals(listOf(null, "user", null), rows.map { it.selectedVariantRoleName })
        assertEquals(listOf("", "Orbit", "Orbit"), rows.map { it.roleName })
    }

    @Test
    fun `variant lookup handles large sparse duplicate timestamp sets in query order`() = runBlocking {
        val chatId = "many-variants"
        database.chatDao().insertChat(ChatEntity(id = chatId, title = "Variants"))
        val timestamps = (1L..1100L).map { it * 10 }
        for (timestamp in timestamps + 15L) {
            database.messageVariantDao().insertVariant(MessageVariantEntity(
                chatId = chatId, messageTimestamp = timestamp, variantIndex = 1,
                content = "variant-$timestamp",
            ))
        }
        val result = database.chatContentDao().getVariantsForMessages(
            chatId, timestamps.reversed() + timestamps.take(5),
        )
        assertEquals(timestamps, result.map { it.messageTimestamp })
        assertEquals(emptyList<MessageVariantEntity>(),
            database.chatContentDao().getVariantsForMessages(chatId, emptyList()))
    }

    @Test
    fun `process metadata follows the selected variant without loading its body`() = runBlocking {
        val chatId = "process-variant"
        database.chatDao().insertChat(ChatEntity(id = chatId, title = "Process"))
        database.messageDao().insertMessage(MessageEntity(
            chatId = chatId, sender = "ai", content = "base", timestamp = 10L,
            orderIndex = 0, selectedVariantIndex = 1, sentAt = 1L, completedAt = 2L,
        ))
        database.messageVariantDao().insertVariant(MessageVariantEntity(
            chatId = chatId, messageTimestamp = 10L, variantIndex = 1, content = "selected",
            sentAt = 3L, completedAt = 9L, waitDurationMs = 4L, outputDurationMs = 5L,
        ))
        val selected = database.messageDao().getProcessMetadata(chatId).single()
        assertEquals(3L, selected.sentAt)
        assertEquals(9L, selected.completedAt)
        assertEquals(4L, selected.waitDurationMs)
        assertEquals(5L, selected.outputDurationMs)
    }

    @Test
    fun `large message and variant content are materialized without truncation`() = runBlocking {
        val chatId = "large-content-chat"
        val timestamp = 1234L
        val messageContent = buildLargeContent("message")
        val variantContent = buildLargeContent("variant")

        database.chatDao().insertChat(ChatEntity(id = chatId, title = "Large content"))
        database.messageDao().insertMessage(
            MessageEntity(
                chatId = chatId,
                sender = "ai",
                content = messageContent,
                timestamp = timestamp,
                orderIndex = 0,
            )
        )
        database.messageVariantDao().insertVariant(
            MessageVariantEntity(
                chatId = chatId,
                messageTimestamp = timestamp,
                variantIndex = 1,
                content = variantContent,
            )
        )

        val contentDao = database.chatContentDao()
        assertEquals(messageContent, contentDao.getMessagesForChat(chatId).single().content)
        val structure = database.messageDao().getProcessMetadata(chatId).single()
        assertEquals(timestamp, structure.timestamp)
        assertEquals("ai", structure.sender)
        assertEquals("NORMAL", structure.displayMode)
        assertEquals(emptyList<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>(),
            database.messageDao().getProcessMetadata("another-chat"))
        assertEquals(messageContent, contentDao.getMessageByTimestamp(chatId, timestamp)?.content)
        assertEquals(messageContent, contentDao.getMessagesByTimestamps(chatId, listOf(timestamp)).single().content)
        assertEquals(emptyList<MessageEntity>(), contentDao.getMessagesByTimestamps("other", listOf(timestamp)))
        assertEquals(
            variantContent,
            contentDao.getVariantsForMessages(chatId, listOf(timestamp)).single().content,
        )
        assertEquals(
            variantContent,
            contentDao.getVariantForMessage(chatId, timestamp, 1)?.content,
        )
    }

    @Test
    fun `embedded NUL and split UTF-8 content are materialized without truncation`() = runBlocking {
        val chatId = "nul-content-chat"
        val timestamp = 5678L
        val messageContent = "m".repeat(65_535) + "你\u0000message-tail"
        val variantContent = "v".repeat(65_534) + "🙂\u0000variant-tail"

        database.chatDao().insertChat(ChatEntity(id = chatId, title = "NUL content"))
        database.messageDao().insertMessage(
            MessageEntity(
                chatId = chatId,
                sender = "ai",
                content = messageContent,
                timestamp = timestamp,
                orderIndex = 0,
            )
        )
        database.messageVariantDao().insertVariant(
            MessageVariantEntity(
                chatId = chatId,
                messageTimestamp = timestamp,
                variantIndex = 1,
                content = variantContent,
            )
        )

        val contentDao = database.chatContentDao()
        assertEquals(messageContent, contentDao.getMessagesForChat(chatId).single().content)
        assertEquals(messageContent, contentDao.getMessageByTimestamp(chatId, timestamp)?.content)
        assertEquals(
            variantContent,
            contentDao.getVariantsForMessages(chatId, listOf(timestamp)).single().content,
        )
        assertEquals(
            variantContent,
            contentDao.getVariantForMessage(chatId, timestamp, 1)?.content,
        )
    }

    @Test
    fun `empty message and variant content remain readable`() = runBlocking {
        val chatId = "empty-content-chat"
        val timestamp = 9012L

        database.chatDao().insertChat(ChatEntity(id = chatId, title = "Empty content"))
        database.messageDao().insertMessage(
            MessageEntity(
                chatId = chatId,
                sender = "ai",
                content = "",
                timestamp = timestamp,
                orderIndex = 0,
            )
        )
        database.messageVariantDao().insertVariant(
            MessageVariantEntity(
                chatId = chatId,
                messageTimestamp = timestamp,
                variantIndex = 1,
                content = "",
            )
        )

        val contentDao = database.chatContentDao()
        assertEquals("", contentDao.getMessagesForChat(chatId).single().content)
        assertEquals("", contentDao.getMessageByTimestamp(chatId, timestamp)?.content)
        assertEquals(
            "",
            contentDao.getVariantsForMessages(chatId, listOf(timestamp)).single().content,
        )
        assertEquals(
            "",
            contentDao.getVariantForMessage(chatId, timestamp, 1)?.content,
        )
    }

    private fun buildLargeContent(label: String): String =
        buildString {
            append("$label-start|")
            repeat(140_000) { index ->
                append(if (index % 97 == 0) "你" else "x")
            }
            append("|$label-end")
        }

    private fun mockContext(filesDir: File): Context {
        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.packageName).thenReturn("com.ai.assistance.operit")
        whenever(context.filesDir).thenReturn(filesDir)
        whenever(context.getDatabasePath(any())).thenAnswer { invocation ->
            File(filesDir, invocation.getArgument<String>(0))
        }
        return context
    }
}
