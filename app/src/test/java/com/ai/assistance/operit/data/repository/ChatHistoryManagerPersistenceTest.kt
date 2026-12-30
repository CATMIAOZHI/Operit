package com.ai.assistance.operit.data.repository

import android.content.Context
import androidx.room.Room
import androidx.room.execSQL
import androidx.room.useWriterConnection
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatFolderEntity
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.EditedUserMessage
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.model.SYSTEM_UNGROUPED_FOLDER_ID
import com.ai.assistance.operit.data.stats.JdbcSQLiteDriver
import com.ai.assistance.operit.features.orbit.OrbitRecall
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ChatHistoryManagerPersistenceTest {
    @Test
    fun `developer edit invalidates summaries covering the verbatim tail and their descendants only`() = withDatabase { db ->
        insertFolderedCurrentChat(db)
        val chat = CURRENT_CHAT_ID
        suspend fun row(time: Int, sender: String, text: String, covered: Long = 0) {
            db.messageDao().insertMessage(MessageEntity(chatId = chat, sender = sender, timestamp = time.toLong(),
                content = text, orderIndex = time, completedAt = covered))
        }
        row(1, "summary", "safe", 1)
        row(2, "summary", "covers question", 4)
        row(3, "user", "original")
        row(4, "ai", "reply")
        row(5, "summary", "later", 4)
        db.messageVariantDao().insertVariant(MessageVariantEntity(chatId = chat, messageTimestamp = 2, variantIndex = 1, content = "variant"))
        val edit = EditedUserMessage(3, "original", db.chatContentDao().getTailMark(chat, 3)) { true }
        assertTrue(db.replaceEditedTail(chat, edit, ChatMessage("user", "edited", 6)) { true })
        assertEquals(listOf("safe", "edited"), db.runtimeMessageEntities(chat, null).map { it.content })
        assertEquals(0, db.messageVariantDao().countForMessage(chat, 2))
        row(7, "summary", "unknown")
        row(8, "ai", "newer answer")
        assertTrue(db.chatContentDao().invalidateSummariesCovering(chat, 8))
        assertEquals(listOf("safe", "edited", "newer answer"), db.runtimeMessageEntities(chat, null).map { it.content })
    }

    @Test
    fun `developer rollback checks active descendants and confirmed history in the write transaction`() = withDatabase { db ->
        insertEditableTurn(db)
        val chat = CURRENT_CHAT_ID
        val tail = db.chatContentDao().getTailMark(chat, 2)
        var allowed = false
        val edit = EditedUserMessage(2, "original", tail) { allowed }
        assertEquals(false, db.replaceEditedTail(chat, edit, null) { true })
        allowed = true
        for (id in listOf("child", "worker")) db.chatDao().insertChat(ChatEntity(id = id, title = id))
        val child = SubagentRunEntity("a", chat, "child", agentProfileId = "a", title = "a", status = "COMPLETED")
        val worker = child.copy(id = "b", parentChatId = "child", childChatId = "worker", status = "RUNNING")
        db.subagentRunDao().insert(child)
        db.subagentRunDao().insert(worker)
        assertEquals(false, db.replaceEditedTail(chat, edit, null) { true })
        assertEquals(tail, db.chatContentDao().getTailMark(chat, 2))
        db.subagentRunDao().update(worker.copy(status = "COMPLETED"))
        assertEquals(true, db.replaceEditedTail(chat, edit, null) { true })
        assertEquals(listOf("prefix"), db.runtimeMessageEntities(chat, null).map { it.content })
        assertEquals(1L, db.chatDao().getChatById(chat)?.lastMessageAt)
    }

    @Test
    fun `developer resend replaces the selected question and keeps hidden deliveries out of the owner role`() = withDatabase { db ->
        insertEditableTurn(db)
        val chat = CURRENT_CHAT_ID
        val dao = db.messageDao()
        val edited = ChatMessage("user", "edited", 5)
        assertEquals(2L, dao.latestReplayableQuestion(chat))
        val edit = EditedUserMessage(2, "original", db.chatContentDao().getTailMark(chat, 2)) { true }
        assertTrue(db.replaceEditedTail(chat, edit, edited) { true })
        assertEquals(listOf("prefix", "edited"), db.runtimeMessageEntities(chat, null).map { it.content })
        dao.insertMessage(MessageEntity(chatId = chat, sender = "user", content = "wake", timestamp = 6,
            orderIndex = 3, displayMode = "HIDDEN_PLACEHOLDER"))
        assertEquals(null, dao.latestReplayableQuestion(chat))
        val wake = EditedUserMessage(6, "wake", db.chatContentDao().getTailMark(chat, 6)) { true }
        assertEquals(false, db.replaceEditedTail(chat, wake, edited.copy(timestamp = 7)) { true })
        dao.insertMessage(MessageEntity(chatId = chat, sender = "user", content = "edited", timestamp = 5, orderIndex = 4))
        val duplicate = EditedUserMessage(5, "edited", db.chatContentDao().getTailMark(chat, 5)) { true }
        assertEquals(false, db.replaceEditedTail(chat, duplicate, null) { true })
        assertEquals(2, db.chatContentDao().getMessageRolesAt(chat, 5).size)
    }

    @Test
    fun `refused edit and failed replacement write keep the complete original turn`() = withDatabase { db ->
        val rows = insertEditableTurn(db)
        val edit = EditedUserMessage(2, "original")
        val replacement = ChatMessage(sender = "user", content = "edited", timestamp = 5)
        assertEquals(false, db.replaceEditedTail(CURRENT_CHAT_ID, edit, replacement) { false })
        assertEquals(false, db.replaceEditedTail(CURRENT_CHAT_ID, EditedUserMessage(2, "stale"), replacement) { true })
        db.useWriterConnection { writer ->
            writer.execSQL(
                """CREATE TRIGGER fail_edit BEFORE INSERT ON messages WHEN NEW.content = 'edited'
                   BEGIN SELECT RAISE(ABORT, 'edit write failed'); END"""
            )
        }
        val failure = runCatching { db.replaceEditedTail(CURRENT_CHAT_ID, edit, replacement) { true } }.exceptionOrNull()
        assertTrue(generateSequence(failure) { it.cause }.any { it.message.orEmpty().contains("edit write failed") })
        assertEquals(rows.map { it.content }, db.chatContentDao().getMessagesForChat(CURRENT_CHAT_ID).map { it.content })
        assertEquals("alternative", db.chatContentDao().getVariantsForMessage(CURRENT_CHAT_ID, 3).single().content)
    }

    @Test
    fun `the model reads the replacement without the old reply and summary`() = withDatabase { db ->
        insertEditableTurn(db)
        assertEquals(listOf("old summary"), db.runtimeMessageEntities(CURRENT_CHAT_ID, null).map { it.content })
        val replacement = ChatMessage(sender = "user", content = "edited", timestamp = 5)
        assertEquals(true, db.replaceEditedTail(CURRENT_CHAT_ID, EditedUserMessage(2, "original"), replacement) { true })
        assertEquals(5L, db.chatDao().getChatById(CURRENT_CHAT_ID)?.lastMessageAt)
        assertEquals(listOf("prefix", "edited"), db.runtimeMessageEntities(CURRENT_CHAT_ID, null).map { it.content })
        assertEquals(emptyList<MessageVariantEntity>(), db.chatContentDao().getVariantsForMessage(CURRENT_CHAT_ID, 3))
    }

    private suspend fun insertEditableTurn(db: AppDatabase): List<MessageEntity> {
        insertFolderedCurrentChat(db)
        val rows = listOf("user" to "prefix", "user" to "original", "ai" to "old reply", "summary" to "old summary")
            .mapIndexed { position, (sender, content) ->
                MessageEntity(chatId = CURRENT_CHAT_ID, sender = sender, content = content, orderIndex = position, timestamp = position + 1L)
            }
        db.messageDao().insertMessages(rows)
        db.messageVariantDao().insertVariant(MessageVariantEntity(chatId = CURRENT_CHAT_ID, messageTimestamp = 3, variantIndex = 1, content = "alternative"))
        return rows
    }

    @Test
    fun `a recalled message keeps its place and leaves its words nowhere in the chat`() = withDatabase { db ->
        insertFolderedCurrentChat(db)
        val chat = CURRENT_CHAT_ID
        suspend fun row(time: Long, sender: String, text: String, covered: Long = 0, mode: String = "NORMAL") =
            db.messageDao().insertMessage(MessageEntity(chatId = chat, sender = sender, timestamp = time, content = text,
                orderIndex = time.toInt(), completedAt = covered, displayMode = mode, isFavorite = sender == "user"))
        row(1, "summary", "old summary")
        row(2, "user", "earlier")
        row(3, "summary", "read the secret", 5)
        row(4, "ai", "answer")
        row(5, "user", "secret")
        row(6, "user", "a wake", mode = "HIDDEN_PLACEHOLDER")
        fun reply(words: String) = "so? <reply_to sender=\"User\" timestamp=\"5\">Replying:\"$words\"</reply_to>"
        row(7, "user", reply("secret"))
        db.messageVariantDao().insertVariant(MessageVariantEntity(chatId = chat, messageTimestamp = 5, variantIndex = 1, content = "secret too"))
        suspend fun recall(at: Long, now: Long = at) = db.recallUserMessage(chat, at, "recalled") { now }
        assertEquals(ChatHistoryManager.Recall.TOO_LATE, recall(5, OrbitRecall.WINDOW_MS + 6))
        assertEquals(null, OrbitRecall.find(chat, 5))
        for (other in listOf(4L, 6L, 99L)) assertEquals(ChatHistoryManager.Recall.GONE, recall(other))

        assertEquals(ChatHistoryManager.Recall.DONE, recall(5))
        val rows = db.chatContentDao().getMessagesForChat(chat)
        assertEquals(listOf("old summary", "earlier", "answer", "recalled", "a wake", reply("recalled")), rows.map { it.content })
        val note = rows.single { it.timestamp == 5L }
        assertEquals("RECALLED" to false, note.displayMode to note.isFavorite)
        assertEquals(0, db.messageVariantDao().countForMessage(chat, 5))
        // The turn that answered it saves it again with its counts: it stays gone.
        assertEquals("secret", OrbitRecall.find(chat, 5)?.content)
        assertEquals(true, db.chatContentDao().getMessageSlotByTimestamp(chat, 5)?.recalled)
        assertEquals(ChatHistoryManager.Recall.GONE, recall(5))
        db.messageDao().deleteMessageByTimestamp(chat, 7)
        assertEquals(null, db.messageDao().latestReplayableQuestion(chat))
        OrbitRecall.forget(chat, 5)
    }

    @Test
    fun `the reply begun to a recalled message goes unless it did something or answers something else too`() = withDatabase { db ->
        insertFolderedCurrentChat(db)
        val chat = CURRENT_CHAT_ID
        val dao = db.messageDao()
        suspend fun row(time: Long, sender: String, text: String, mode: String = "NORMAL") =
            dao.insertMessage(MessageEntity(chatId = chat, sender = sender, timestamp = time, content = text,
                orderIndex = time.toInt(), displayMode = mode))
        fun call(tool: String) = "<tool name=\"$tool\"><param name=\"text\">secret</param></tool>\n" +
            "<tool_result name=\"$tool\" status=\"success\"><content>ok</content></tool_result>"
        suspend fun texts() = db.chatContentDao().getMessagesForChat(chat).map { it.content }
        row(1, "ai", "before")
        row(2, "user", "recalled", "RECALLED")
        row(3, "ai", call("orbit_quote") + "you said")
        row(4, "user", "one more thing")
        assertTrue(db.chatContentDao().asksFrom(chat, 2))
        assertEquals(false, db.clearAfterRecall(chat, 2, replyFrom = 2))
        dao.deleteMessageByTimestamp(chat, 4)
        assertEquals(false, db.clearAfterRecall(chat, 2, replyFrom = null))
        assertEquals(true, db.clearAfterRecall(chat, 2, replyFrom = 2))
        assertEquals(listOf("before", "recalled"), texts())
        row(5, "ai", call("send_sms") + "sent")
        assertEquals(false, db.clearAfterRecall(chat, 2, replyFrom = 2))
        assertEquals(3, texts().size)
        assertEquals(false, dao.existsUserMessage(chat))
    }

    @Test
    fun `system ungrouped folder id is normalized to null`() {
        assertEquals(null, normalizeChatFolderId(SYSTEM_UNGROUPED_FOLDER_ID))
        assertEquals("regular", normalizeChatFolderId("regular"))
    }

    @Test
    fun `normal save preserves repository owned folder placement`() {
        val existing =
            ChatEntity(
                id = "chat",
                title = "before",
                folderId = "new-folder",
                displayOrder = 7,
                group = "legacy",
            )
        val staleIncoming =
            existing.copy(
                title = "after",
                folderId = null,
                displayOrder = 0,
                group = "stale-group",
            )

        val merged =
            mergePersistedChatEntity(
                incoming = staleIncoming,
                existing = existing,
                preserveStructure = true,
            )

        assertEquals("after", merged.title)
        assertEquals("new-folder", merged.folderId)
        assertEquals(7, merged.displayOrder)
        assertEquals("legacy", merged.group)
    }

    @Test
    fun `archive import may intentionally replace folder placement`() {
        val existing =
            ChatEntity(
                id = "chat",
                title = "before",
                folderId = "local-folder",
                displayOrder = 7,
                group = "legacy",
            )
        val imported =
            existing.copy(
                folderId = "archive-folder",
                displayOrder = 2,
                group = null,
            )

        val merged =
            mergePersistedChatEntity(
                incoming = imported,
                existing = existing,
                preserveStructure = false,
            )

        assertEquals("archive-folder", merged.folderId)
        assertEquals(2, merged.displayOrder)
        assertEquals("legacy", merged.group)
    }

    @Test
    fun `new chat without an inheritance source is persisted as ungrouped`() =
        withDatabase { database ->
            insertFolderedCurrentChat(database)

            val created =
                createAndPersistNewChatHistory(
                    chatDao = database.chatDao(),
                    chatFolderDao = database.chatFolderDao(),
                    folderId = null,
                    inheritGroupFromChatId = null,
                ) { resolvedFolderId ->
                    newHistory(id = "new-ungrouped", folderId = resolvedFolderId)
                }

            assertEquals(null, created.folderId)
            assertEquals(null, database.chatDao().getChatById(created.id)?.folderId)
        }

    @Test
    fun `new chat with an inheritance source keeps the current folder`() =
        withDatabase { database ->
            insertFolderedCurrentChat(database)

            val created =
                createAndPersistNewChatHistory(
                    chatDao = database.chatDao(),
                    chatFolderDao = database.chatFolderDao(),
                    folderId = null,
                    inheritGroupFromChatId = CURRENT_CHAT_ID,
                ) { resolvedFolderId ->
                    newHistory(id = "new-inherited", folderId = resolvedFolderId)
                }

            assertEquals(FOLDER_ID, created.folderId)
            assertEquals(FOLDER_ID, database.chatDao().getChatById(created.id)?.folderId)
        }

    private suspend fun insertFolderedCurrentChat(database: AppDatabase) {
        database.chatFolderDao().insertFolder(
            ChatFolderEntity(
                id = FOLDER_ID,
                name = "Folder",
                parentFolderId = null,
                displayOrder = 0,
                createdAt = 1,
            )
        )
        database.chatDao().insertChat(
            ChatEntity(
                id = CURRENT_CHAT_ID,
                title = "Current",
                folderId = FOLDER_ID,
            )
        )
    }

    private fun newHistory(id: String, folderId: String?): ChatHistory =
        ChatHistory(
            id = id,
            title = id,
            messages = emptyList(),
            folderId = folderId,
        )

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) {
        val tempDir = kotlin.io.path.createTempDirectory("new-chat-folder-test").toFile()
        val database =
            Room.databaseBuilder(mockContext(tempDir), AppDatabase::class.java, "app_database")
                .setDriver(JdbcSQLiteDriver())
                .allowMainThreadQueries()
                .build()
        try {
            runBlocking { block(database) }
        } finally {
            database.close()
            tempDir.deleteRecursively()
        }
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

    private companion object {
        const val FOLDER_ID = "folder"
        const val CURRENT_CHAT_ID = "current"
    }
}
