package com.ai.assistance.operit.data.dao

import android.content.Context
import androidx.room.Room
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageProcessMetadata
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import com.ai.assistance.operit.data.stats.JdbcSQLiteDriver
import com.ai.assistance.operit.features.orbit.OrbitChatCards
import com.ai.assistance.operit.features.orbit.OrbitChatFork
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.chat.components.OrbitConfirmedCards
import com.ai.assistance.operit.ui.features.chat.components.OrbitToolCard
import com.ai.assistance.operit.ui.features.chat.components.orbitContiguousPages
import com.ai.assistance.operit.ui.features.chat.components.orbitJumpTimestamp
import com.ai.assistance.operit.ui.features.chat.components.readEarlierOrbitCards
import com.ai.assistance.operit.ui.features.chat.components.readEarlierOrbitQuote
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
    @Test fun `task cards across pages follow the final answer past steers but background cards keep their own location`() = runBlocking {
        val chat = "task-cards"
        database.chatDao().insertChat(ChatEntity(id = chat, title = chat))
        val dao = database.chatContentDao()
        suspend fun row(time: Int, sender: String, text: String, mode: String = "NORMAL", completed: Long = 0) {
            database.messageDao().insertMessage(MessageEntity(
                chatId = chat, sender = sender, content = text, timestamp = time.toLong(),
                orderIndex = time, displayMode = mode, completedAt = completed,
            ))
        }
        row(1, "user", "first")
        row(2, "ai", """<tool_result_ab12 name="orbit_task" status="success" orbit_card="task"><content>{"task_id":"a","title":"x"}</content></tool_result_ab12>""")
        row(3, "user", "report", mode = "COLLABORATION_EVENT")
        row(4, "user", "also", completed = 4)
        val independent = OrbitChatCards.backgroundTask("other", "another task")
        row(5, independent.sender, independent.content)
        row(6, "ai", "done")
        row(7, "user", "next")

        assertEquals(6L, dao.orbitCardHost(chat, 2))
        assertEquals(2L, readEarlierOrbitCards(dao, chat, 6).single().source)
        assertEquals(5L, orbitJumpTimestamp(dao, chat, 5, "card:5:0"))
        assertEquals(emptyList<OrbitToolCard>(), readEarlierOrbitCards(dao, chat, 8))

        val wake = OrbitChatCards.backgroundTask("a", "renamed", inTurn = true)
        row(8, wake.sender, wake.content)
        assertEquals(8L, dao.orbitCardHost(chat, 8))
        row(9, "ai", "renamed")
        assertEquals(9L, orbitJumpTimestamp(dao, chat, 8, null))
        assertEquals(8L, readEarlierOrbitCards(dao, chat, 9).single().source)
    }

    @Test fun `a quote left by the row before the page is read for the words of the same reply only`() = runBlocking {
        val chat = "window-quote"
        database.chatDao().insertChat(ChatEntity(id = chat, title = chat))
        val dao = database.chatContentDao()
        val quote = """<tool_result_ab12 name="orbit_quote" status="success"><content>{"quoted":{"message_id":1,"excerpt":"hi"}}</content></tool_result_ab12>"""
        suspend fun row(time: Int, sender: String, text: String, mode: String = "NORMAL", completed: Long = 0) {
            database.messageDao().insertMessage(MessageEntity(chatId = chat, sender = sender, content = text,
                timestamp = time.toLong(), orderIndex = time, displayMode = mode, completedAt = completed))
        }
        row(1, "user", "hi")
        row(2, "ai", quote, mode = "ASSISTANT_INTERMEDIATE")
        row(3, "user", "slipped in", completed = 3)
        row(4, "ai", "hello", mode = "ASSISTANT_INTERMEDIATE")
        row(5, "user", "also", completed = 5)
        row(6, "ai", quote, mode = "ASSISTANT_INTERMEDIATE")
        row(7, "user", "next")
        row(8, "ai", "words")

        fun quoted(words: String, earlier: String?) = OrbitSpeech.pieceList(OrbitSpeech.windowHistory(
            listOf(ChatMessage("ai", words, timestamp = 4)), earlierQuote = earlier).single().content, 4, true).single().quote?.excerpt
        assertEquals("hi", quoted("hello", readEarlierOrbitQuote(dao, chat, 3)))
        assertEquals("hi", quoted("hello", readEarlierOrbitQuote(dao, chat, 4)))
        // Words already stood under it, or a new turn began.
        assertEquals(null, readEarlierOrbitQuote(dao, chat, 6))
        assertEquals(null, readEarlierOrbitQuote(dao, chat, 8))
        // Work without a word between two messages slipped in leaves it open.
        row(9, "user", "third")
        row(10, "ai", quote, mode = "ASSISTANT_INTERMEDIATE")
        row(11, "user", "slipped in", completed = 11)
        row(12, "ai", "<think>work</think>", mode = "ASSISTANT_INTERMEDIATE")
        row(13, "user", "again", completed = 13)
        assertEquals("hi", quoted("hello", readEarlierOrbitQuote(dao, chat, 14)))
        // So does a card alone, or a quote that found nothing.
        row(14, "ai", """<tool_result_ab12 name="orbit_file" status="success"><content>{"orbit_card":{"kind":"file","name":"a.md"}}</content></tool_result_ab12>""",
            mode = "ASSISTANT_INTERMEDIATE")
        row(15, "user", "more", completed = 15)
        row(16, "ai", quote.replace("success", "error"), mode = "ASSISTANT_INTERMEDIATE")
        row(17, "user", "and more", completed = 17)
        assertEquals("hi", quoted("hello", readEarlierOrbitQuote(dao, chat, 18)))
    }

    @Test fun `what someone last said is found however it was spaced or marked`() = runBlocking {
        val dao = database.chatContentDao()
        listOf("said", "said-elsewhere").forEach { database.chatDao().insertChat(ChatEntity(id = it, title = it)) }
        suspend fun row(time: Int, sender: String, text: String, mode: String = "NORMAL", chat: String = "said", variant: Int = 0, completed: Long = 0) =
            database.messageDao().insertMessage(MessageEntity(chatId = chat, sender = sender, content = text,
                timestamp = time.toLong(), orderIndex = time, displayMode = mode, selectedVariantIndex = variant, completedAt = completed))
        suspend fun said(sender: String, text: String, before: Long = 99) =
            with(com.ai.assistance.operit.core.tools.OrbitQuoteTools) { dao.lastSaidAt("said", sender, bare(text), parts(text), before) }
        row(1, "user", "用 Codex\n**搜索**\u3000一\u202F下，10\u202F000 time_out 100%_好\\😀")
        row(2, "ai", "用 codex 搜索", mode = "ASSISTANT_INTERMEDIATE")
        row(3, "user", "用 codex 搜索", mode = "HIDDEN_PLACEHOLDER")
        row(4, "ai", "old", variant = 1)
        database.messageVariantDao().insertVariant(MessageVariantEntity(chatId = "said", messageTimestamp = 4,
            variantIndex = 1, content = "new words"))
        row(5, "user", "用 codex 搜索", chat = "said-elsewhere")
        row(6, "user", "next")
        row(7, "ai", "new words, being written", mode = "ASSISTANT_INTERMEDIATE")
        row(8, "user", "slipped in", completed = 8)
        row(9, "ai", "new words, being written")

        assertEquals(1L, said("user", "用Codex搜索一下"))
        assertEquals(1L, said("user", "用 **codex** 搜索"))
        assertEquals(1L, said("user", "100%_好\\😀"))
        assertEquals(1L, said("user", "10000 time_out"))
        assertEquals(null, said("user", "100好"))
        assertEquals(2L, said("ai", "用Codex搜索"))
        assertEquals(null, said("ai", "用Codex搜索", before = 2))
        // The version shown, not the one behind it, and not the reply being written.
        assertEquals(4L, said("ai", "new words"))
        assertEquals(null, said("ai", "old"))
        assertEquals(8L, said("user", ""))
        assertEquals(6L, said("user", "", before = 8))
    }

    @Test fun `Orbit cards across physical pages keep their source key and final reply`() = runBlocking {
        val chat = "window-cards"
        database.chatDao().insertChat(ChatEntity(id = chat, title = chat))
        val dao = database.chatContentDao()
        val card = """<tool_result_ab12 name="orbit_file" status="success"><content>{"orbit_card":{"kind":"file","name":"a.md"}}</content></tool_result_ab12>"""
        suspend fun row(time: Int, sender: String, text: String, mode: String = "NORMAL", variant: Int = 0) {
            database.messageDao().insertMessage(MessageEntity(chatId = chat, sender = sender, content = text,
                timestamp = time.toLong(), orderIndex = time, displayMode = mode, selectedVariantIndex = variant))
        }
        row(1, "ai", card)
        row(2, "user", "new turn")
        row(3, "ai", "old", variant = 1)
        database.messageVariantDao().insertVariant(MessageVariantEntity(chatId = chat, messageTimestamp = 3,
            variantIndex = 1, content = card))
        row(4, "ai", card, variant = 1)
        database.messageVariantDao().insertVariant(MessageVariantEntity(chatId = chat, messageTimestamp = 4,
            variantIndex = 1, content = "selected words"))
        row(5, "ai", "intro$card")
        for (time in 6..71) row(time, "ai", "<think>work</think>")
        row(72, "ai", "final")
        row(73, "ai", "collab", mode = "COLLABORATION_TASK")
        row(74, "ai", "", mode = "HIDDEN_PLACEHOLDER")
        row(75, "user", "next", mode = "HIDDEN_PLACEHOLDER")
        row(76, "ai", card)

        assertEquals(listOf(OrbitCardSourceRow(3, 1), OrbitCardSourceRow(5, null)),
            dao.orbitCardSources(chat, Long.MIN_VALUE, 70))
        val old = listOf(ChatMessage("ai", card, timestamp = 3))
        assertEquals("", OrbitSpeech.windowHistory(old, lastReplyOutside = true).single().content)
        val earlier = readEarlierOrbitCards(dao, chat, 72)
        val tail = listOf(ChatMessage("ai", "final", timestamp = 72))
        val confirmed = OrbitConfirmedCards()
        val shown = OrbitSpeech.windowHistory(tail, earlierCards = earlier, onTurnCards = { host, cards ->
            confirmed.byHost = mapOf(host to cards)
        })
        assertEquals(listOf("72", "card:3:0", "card:5:0"),
            OrbitSpeech.pieceList(shown.single().content, 72, english = true).map { it.key })
        assertEquals(72L, OrbitChatFork.pieceTimestamp(shown, "card:3:0"))
        assertEquals(72L, orbitJumpTimestamp(dao, chat, 3, null))
        assertEquals(72L, orbitJumpTimestamp(dao, chat, 5, "card:5:0"))
        assertEquals(5L, orbitJumpTimestamp(dao, chat, 5, null))
        assertEquals("final", OrbitSpeech.windowHistory(tail, busy = true, earlierCards = earlier).single().content)
        assertEquals(emptyList<OrbitToolCard>(), readEarlierOrbitCards(dao, chat, 76))

        val all = (2L..72L).map { ChatMessageProcessMetadata(it, if (it == 2L) "user" else "ai", "NORMAL", 0, 0, 0, 0) }
        assertEquals(listOf(old, tail), orbitContiguousPages(old + tail, all))
        // Page start moves in both directions before the next database read completes.
        val shifted = listOf(ChatMessage("ai", "intro$card", timestamp = 5)) + tail
        val pending = OrbitSpeech.windowHistory(shifted, earlierCards = confirmed.prefix(72, 5, all))
        assertEquals(shown.single().content, pending.last().content)
        assertEquals(listOf("card:3:0", "card:5:0"), confirmed.prefix(72, 72, all).map { it.key })
        // A newly loaded variant which no longer has a card replaces even a confirmed card.
        val edited = listOf(ChatMessage("ai", "changed", timestamp = 5, selectedVariantIndex = 1)) + tail
        val changed = OrbitSpeech.windowHistory(edited, earlierCards = confirmed.prefix(72, 5, all))
        assertEquals(listOf("72", "card:3:0"), OrbitSpeech.pieceList(changed.last().content, 72, true).map { it.key })
        val replacement = listOf(ChatMessage("ai", card.replace("a.md", "b.md"), timestamp = 5)) + tail
        val merged = OrbitSpeech.windowHistory(replacement, earlierCards = earlier)
        val mergedCards = OrbitSpeech.pieceList(merged.last().content, 72, true)
        assertEquals(listOf("72", "card:3:0", "card:5:0"), mergedCards.map { it.key })
        assertEquals(true, mergedCards.last().content.contains("b.md"))
        // Fresh SQL replaces the prefix, including a removed source and a different variant.
        database.messageDao().deleteMessageByTimestamp(chat, 3)
        database.messageDao().updateSelectedVariantIndex(chat, 4, 0)
        val fresh = readEarlierOrbitCards(dao, chat, 72)
        val updated = OrbitSpeech.windowHistory(tail, earlierCards = fresh)
        assertEquals(listOf("72", "card:4:0", "card:5:0"), OrbitSpeech.pieceList(updated.single().content, 72, true).map { it.key })
        assertEquals(listOf("card:5:0"), confirmed.prefix(72, 72, all.filterNot { it.timestamp == 3L }).map { it.key })
        assertEquals(listOf("card:5:0"), confirmed.prefix(72, 72, all.map { if (it.timestamp == 4L) it.copy(sender = "user") else it }).map { it.key })
        assertEquals(emptyList<OrbitToolCard>(), confirmed.prefix(76, 72, all))
        assertEquals(emptyList<OrbitToolCard>(), OrbitConfirmedCards().prefix(72, 72, all))
    }

    @Test fun `review continuity checks the shown first user message and rejects missing variants or summaries`() = runBlocking {
        val messages = database.messageDao()
        val variants = database.messageVariantDao()
        database.chatDao().insertChat(ChatEntity(id = "review", title = "Review"))
        fun row(time: Long, role: String, text: String) = MessageEntity(
            chatId = "review", sender = role, content = text, timestamp = time, orderIndex = time.toInt())
        messages.insertMessage(row(1, "user", "original"))
        messages.insertMessage(row(2, "user", "marker"))
        assertEquals(false, messages.hasIntactReviewPrompt("review", "marker"))
        variants.insertVariant(MessageVariantEntity(chatId = "review", messageTimestamp = 1, variantIndex = 1, content = "the marker"))
        messages.updateSelectedVariantIndex("review", 1, 1)
        assertEquals(true, messages.hasIntactReviewPrompt("review", "marker"))
        messages.updateSelectedVariantIndex("review", 2, 9)
        assertEquals(false, messages.hasIntactReviewPrompt("review", "marker"))
        messages.updateSelectedVariantIndex("review", 2, 0)
        messages.insertMessage(row(3, "summary", "cut"))
        assertEquals(false, messages.hasIntactReviewPrompt("review", "marker"))
    }

    @Test fun `cost projection uses selected usage and tests unicode whitespace without returning text`() = runBlocking {
        val messages = database.messageDao()
        database.chatDao().insertChat(ChatEntity(id = "cost", title = "Cost"))
        val base = MessageEntity(chatId = "cost", sender = "ai", content = "old", timestamp = 1,
            orderIndex = 1, provider = "base", modelName = "first", inputTokens = 1, selectedVariantIndex = 1)
        messages.insertMessage(base)
        database.messageVariantDao().insertVariant(MessageVariantEntity(chatId = "cost", messageTimestamp = 1,
            variantIndex = 1, content = "new", provider = "selected", modelName = "next", inputTokens = 9,
            cachedInputTokens = 2, outputTokens = 3))
        messages.insertMessage(base.copy(timestamp = 2, selectedVariantIndex = 0, inputTokens = 0, content = "\t\u3000"))
        messages.insertMessage(base.copy(timestamp = 3, selectedVariantIndex = 0, inputTokens = 0, content = "\u0000"))
        val costs = messages.getReplyCosts("cost", "\t\u3000")
        assertEquals(ReplyCostRow("selected", "next", 9, 2, 3, false), costs.first())
        assertEquals(listOf(false, false, true), costs.map { it.hasText })
    }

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
    fun `an edit confirmed before a newer message arrives does not replace that history`() = runBlocking {
        val chat = "edit-tail"
        database.chatDao().insertChat(ChatEntity(id = chat, title = chat))
        val dao = database.chatContentDao()
        suspend fun row(time: Int, sender: String, text: String) {
            database.messageDao().insertMessage(MessageEntity(chatId = chat, sender = sender, content = text,
                timestamp = time.toLong(), orderIndex = time))
        }
        row(5, "user", "first")
        row(10, "user", "hi")
        row(11, "ai", "reply")
        val confirmed = dao.getTailMark(chat, 10)
        row(12, "ai", "written by another window")

        var replaced = 0
        assertEquals(false, dao.replaceUserMessageIfCurrent(chat, 10, "hi", confirmed, { true }) { replaced++ })
        // An edit confirmed against the last row alone is refused once more rows follow it.
        assertEquals(false, dao.replaceUserMessageIfCurrent(chat, 10, "hi", ChatContentDao.TailMark(1, 10), { true }) { replaced++ })
        assertEquals(0, replaced)
        assertEquals(true, dao.replaceUserMessageIfCurrent(chat, 10, "hi", dao.getTailMark(chat, 10), { true }) { replaced++ })
        assertEquals(1, replaced)

        // A new version of a later reply, or switching which version shows, also changes the mark.
        val beforeVersion = dao.getTailMark(chat, 10)
        database.messageVariantDao().insertVariant(MessageVariantEntity(chatId = chat, messageTimestamp = 11,
            variantIndex = 1, content = "another reply"))
        val withVersion = dao.getTailMark(chat, 10)
        assertEquals(false, withVersion == beforeVersion)
        database.messageDao().updateSelectedVariantIndex(chat, 11, 1)
        assertEquals(false, dao.getTailMark(chat, 10) == withVersion)

        // Editing the first message counts as a first message again, so the title is made anew.
        assertEquals(false, database.messageDao().existsUserMessageBefore(chat, 5))
        assertEquals(true, database.messageDao().existsUserMessageBefore(chat, 10))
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
        assertEquals(seen.take(4), dao.getMessagesForChatPageAsc(chatId, Long.MIN_VALUE, Long.MIN_VALUE, 10, 2).map { it.content })
    }

    @Test
    fun `branch variant pages preserve equal timestamps and stop at cutoff`() = runBlocking {
        val chat = "branch-variants"
        database.chatDao().insertChat(ChatEntity(id = chat, title = chat))
        for (stamp in 1L..3L) for (index in 1..3) {
            database.messageVariantDao().insertVariant(MessageVariantEntity(chatId = chat, messageTimestamp = stamp,
                variantIndex = index, content = "$stamp/$index"))
        }
        val dao = database.chatContentDao()
        val first = dao.getVariantPage(chat, Long.MIN_VALUE, Int.MIN_VALUE, 2L, 2)
        val rest = dao.getVariantPage(chat, first.last().messageTimestamp, first.last().variantIndex, 2L, 20)
        assertEquals(listOf("1/1", "1/2", "1/3", "2/1", "2/2", "2/3"), (first + rest).map { it.content })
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
