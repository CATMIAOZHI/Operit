package com.ai.assistance.operit.ui.features.orbit

import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.ChatSearchIndexTables
import com.ai.assistance.operit.data.stats.JvmSupportSQLiteDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.sqlite.JDBC
import java.sql.Connection
import java.util.Properties
import kotlin.random.Random

class OrbitSearchIndexTest {
    private lateinit var connection: Connection
    private lateinit var db: SupportSQLiteDatabase

    /** A plain SQLite connection; transactions map onto JDBC's. */
    private class Db(private val connection: Connection) : SupportSQLiteDatabase by JvmSupportSQLiteDatabase(connection) {
        private var ok = false
        override fun beginTransaction() { connection.autoCommit = false; ok = false }
        override fun setTransactionSuccessful() { ok = true }
        override fun endTransaction() {
            if (ok) connection.commit() else connection.rollback()
            connection.autoCommit = true
        }
    }

    @Before fun open() {
        connection = JDBC.createConnection("jdbc:sqlite::memory:", Properties())
        db = Db(connection)
        db.execSQL("CREATE TABLE messages (messageId INTEGER PRIMARY KEY AUTOINCREMENT," +
            " chatId TEXT NOT NULL, sender TEXT NOT NULL, content TEXT NOT NULL," +
            " displayMode TEXT NOT NULL DEFAULT 'NORMAL', timestamp INTEGER NOT NULL)")
    }

    @After fun close() = connection.close()
    @Test fun everyWordFoundOnScreenIsFoundThroughTheIndex() {
        val random = Random(7)
        val alphabet = "黎曼猜想的是我你ab cdAB CDİıiIẞß1２-，。 \n😀éЁё_"
        repeat(3000) {
            val text = String(CharArray(random.nextInt(1, 40)) { alphabet[random.nextInt(alphabet.length)] })
            val start = random.nextInt(text.length)
            val end = random.nextInt(start + 1, text.length + 1)
            val needle = text.substring(start, end).map { if (random.nextBoolean()) it.uppercaseChar() else it.lowercaseChar() }
                .joinToString("")
            if (text.indexOf(needle, ignoreCase = true) < 0) return@repeat
            val pieces = OrbitSearchIndex.pieces(text)!!
            val query = OrbitSearchIndex.matchQuery(needle) ?: return@repeat
            query.split(' ').forEach { term ->
                assertTrue("'$needle' in '$text' needs $term, has $pieces", term in pieces)
            }
        }
    }

    @Test fun chineseIsCutIntoPairs() {
        assertEquals(setOf("黎曼", "曼猜", "猜想", "想", "gm", "ma", "ai", "il", "l"), OrbitSearchIndex.pieces("黎曼猜想，Gmail"))
        assertEquals("黎曼 曼猜 猜想", OrbitSearchIndex.matchQuery("黎曼猜想"))
        // A lone character narrows nothing; the search reads the old way.
        assertNull(OrbitSearchIndex.matchQuery(" 猜 a "))
        assertNull(OrbitSearchIndex.matchQuery("？！ 😀"))
        assertNull(OrbitSearchIndex.pieces("ab cd ef", limit = 4))
    }

    @Test fun writesWaitToBeIndexedAndTheConditionFindsIndexedAndWaitingMessages() {
        insert("old one", "黎曼猜想很难")
        ChatSearchIndexTables.ensure(db)
        // Fresh tables list nothing; until the index is built at a version, every message passes.
        assertEquals(emptySet<Long>(), dirty().keys)
        assertEquals(setOf(1L), find("费马"))
        ChatSearchIndexTables.reset(db, VERSION)
        assertEquals(setOf(1L), dirty().keys)
        // Indexed as the app does: the dirty row goes, the pieces go in under a new docid.
        index(1, "黎曼猜想很难", docid = 1)
        insert("new", "猜想还没索引")
        val placeholder = insert("card", "only a card")
        index(placeholder, null, docid = -placeholder)
        assertEquals(setOf(2L), dirty().keys)

        assertEquals(setOf(1L, 2L, placeholder), find("黎曼猜想"))
        assertEquals(setOf(2L, placeholder), find("费马"))
        assertEquals(setOf(1L, 2L, placeholder), find("费马", version = VERSION + 1))

        val before = dirty()
        db.execSQL("UPDATE OR IGNORE messages SET content = '改了' WHERE messageId = 2")
        assertNotEquals(before[2L], dirty()[2L])
        // Any write of the text counts, even of the same text: old and new are not compared.
        db.execSQL("UPDATE messages SET content = '黎曼猜想很难' WHERE messageId = 1")
        assertEquals(setOf(1L, 2L), dirty().keys)
        index(1, "黎曼猜想很难", docid = 2)
        db.execSQL("UPDATE messages SET timestamp = 5 WHERE messageId = 1")
        assertEquals(setOf(2L), dirty().keys)
        db.execSQL("UPDATE messages SET displayMode = 'HIDDEN_PLACEHOLDER' WHERE messageId = 1")
        assertEquals(setOf(1L, 2L), dirty().keys)

        // Deleting a message that only shows a placeholder leaves no index row behind.
        db.execSQL("DELETE FROM messages WHERE messageId = $placeholder")
        assertEquals(0L, pruned())
        index(1, "黎曼猜想很难", docid = 3)
        db.execSQL("DELETE FROM messages WHERE messageId = 1")
        assertEquals(1L, pruned())
        assertEquals(setOf(2L), dirty().keys)
        assertEquals(0L, count("SELECT COUNT(*) FROM ${ChatSearchIndexTables.DOC}"))
    }

    @Test fun resetStartsOverWithEveryMessageWaiting() {
        ChatSearchIndexTables.ensure(db)
        insert("a", "黎曼猜想")
        index(1, "黎曼猜想", docid = 1)
        // Ids with gaps, as deleted history leaves them, are all listed.
        db.execSQL("INSERT INTO messages(messageId, chatId, sender, content, timestamp) VALUES (90000, 'a', 'ai', 'z', 1)")
        ChatSearchIndexTables.reset(db, 3)
        assertEquals(setOf(1L, 90000L), dirty().keys)
        db.execSQL("DELETE FROM messages WHERE messageId = 90000")
        assertEquals(0L, count("SELECT COUNT(*) FROM ${ChatSearchIndexTables.DOC}"))
        assertEquals(0L, count("SELECT COUNT(*) FROM ${ChatSearchIndexTables.FTS} WHERE ${ChatSearchIndexTables.FTS} MATCH '黎曼'"))
        assertEquals(3L, count("SELECT value FROM ${ChatSearchIndexTables.STATE} WHERE name = '${ChatSearchIndexTables.VERSION_KEY}'"))
        // Tables that went missing are made again, at version 0.
        db.execSQL("DROP TRIGGER chat_search_on_insert")
        ChatSearchIndexTables.ensure(db)
        assertEquals(0L, count("SELECT value FROM ${ChatSearchIndexTables.STATE} WHERE name = '${ChatSearchIndexTables.VERSION_KEY}'"))
        val b = insert("b", "x")
        assertEquals(setOf(b), dirty().keys)
        // Triggers carried off to a renamed table do not count.
        db.execSQL("ALTER TABLE messages RENAME TO messages_old")
        db.execSQL("CREATE TABLE messages (messageId INTEGER PRIMARY KEY AUTOINCREMENT, chatId TEXT NOT NULL," +
            " sender TEXT NOT NULL, content TEXT NOT NULL, displayMode TEXT NOT NULL DEFAULT 'NORMAL', timestamp INTEGER NOT NULL)")
        ChatSearchIndexTables.ensure(db)
        insert("c", "y")
        assertEquals(setOf(1L), dirty().keys)
    }

    private fun insert(chat: String, content: String): Long {
        db.execSQL("INSERT INTO messages(chatId, sender, content, timestamp) VALUES (?, 'ai', ?, 1)", arrayOf(chat, content))
        return count("SELECT MAX(messageId) FROM messages")
    }

    private fun index(id: Long, words: String?, docid: Long) {
        db.execSQL("DELETE FROM ${ChatSearchIndexTables.DIRTY} WHERE messageId = ?", arrayOf(id))
        db.execSQL("DELETE FROM ${ChatSearchIndexTables.DOC} WHERE messageId = ?", arrayOf(id))
        if (words != null) {
            db.execSQL("INSERT INTO ${ChatSearchIndexTables.FTS}(docid, words) VALUES (?, ?)",
                arrayOf(docid, OrbitSearchIndex.pieces(words)!!.joinToString(" ")))
        }
        db.execSQL("INSERT INTO ${ChatSearchIndexTables.DOC}(docid, messageId) VALUES (?, ?)", arrayOf(docid, id))
    }

    private fun find(needle: String, version: Long = VERSION): Set<Long> =
        db.query("SELECT messageId FROM messages WHERE ${OrbitSearchIndex.CONDITION}",
            arrayOf(version, OrbitSearchIndex.matchQuery(needle)))
            .use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }

    private fun dirty(): Map<Long, Long> =
        db.query("SELECT messageId, mark FROM ${ChatSearchIndexTables.DIRTY}")
            .use { c -> buildMap { while (c.moveToNext()) put(c.getLong(0), c.getLong(1)) } }

    private fun pruned(): Long =
        count("SELECT value FROM ${ChatSearchIndexTables.STATE} WHERE name = '${ChatSearchIndexTables.PRUNED_KEY}'")

    private fun count(sql: String): Long = db.query(sql).use { it.moveToFirst(); it.getLong(0) }

    private companion object {
        const val VERSION = 7L
    }
}