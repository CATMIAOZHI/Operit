package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.db.ChatSearchIndexTables
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The index that lets the search skip messages that cannot hold the words looked for. Only what a
 * person sees is indexed (the user's words and Orbit's, as the search page shows them), never
 * tool output or thinking, cut into overlapping two-character pieces ("黎曼猜想" -> 黎曼 曼猜 猜想,
 * "Gmail" -> gm ma ai il, plus each run's last character), so Chinese with no spaces is found too.
 *
 * It only narrows the search: every message it lets through is still checked word for word by
 * [OrbitTalkSearch.page], and messages written since they were indexed are always looked at, so a
 * message is never missed because of it. See [ChatSearchIndexTables] for the tables.
 */
internal object OrbitSearchIndex {
    /**
     * Raise this whenever what [indexWords] gives for a message changes, say when OrbitSpeech.words,
     * OrbitWork.userText or OrbitWork.plainText show different words: the index is then built again.
     */
    private const val WORDS_VERSION = 1L
    private const val TAG = "OrbitSearchIndex"
    /** Waiting messages taken per step. */
    private const val SCAN = 32
    /** Index text held before it is written, in characters. */
    private const val HELD_CHARS = 1 shl 20
    /** Longer messages are not indexed; they are always looked at, as before. */
    private const val MAX_INDEXED_BYTES = 1L shl 20
    /** Messages with more different pieces are not indexed either. */
    private const val MAX_PIECES = 100_000
    /** Text read per query while indexing, well below a cursor window. */
    private const val CHUNK_BYTES = 256 * 1024
    /** A pause between steps, so indexing never crowds the chat. */
    private const val PAUSE_MS = 20L
    /** Pieces of the search words looked up; more only slow the lookup, the check stays exact. */
    private const val MAX_TERMS = 8
    /**
     * While more messages than this wait to be indexed (the first build after an update), the
     * search reads the old way: looking each one up would cost more than it saves.
     */
    private const val MAX_WAITING = 2000
    /**
     * When more indexed messages than this have the words looked for, the search reads the old
     * way: words that common are found in the newest messages soon anyway, and the list of them
     * would cost more to build than it saves.
     */
    private const val MAX_CANDIDATES = 5000
    /** Unused index rows tolerated before the index is built again. */
    private const val LEFT_BEHIND_MIN = 5000L
    /** Given instead of a placeholder ("sent a card"), whose words depend on the app's language. */
    private const val PLACEHOLDER = "\uE00F"
    private const val SHOWN = "sender IN ('user','ai')" +
        " AND displayMode NOT IN ('HIDDEN_PLACEHOLDER','RECALLED','COLLABORATION_EVENT','COLLABORATION_TASK')"

    /**
     * What the index is stored under: [WORDS_VERSION], the Android version and its Unicode
     * version, which decide which characters are letters. A database restored onto another phone,
     * or kept through an Android update, is indexed again instead of trusting pieces cut otherwise.
     */
    internal val version: Long by lazy {
        val unicode = android.icu.lang.UCharacter.getUnicodeVersion()
        WORDS_VERSION * 1_000_000_000L + android.os.Build.VERSION.SDK_INT * 1_000_000L +
            unicode.major * 10_000L + unicode.minor * 100L + unicode.milli
    }

    /**
     * Met by every message that may hold the words (arguments: [version], then a [matchQuery]):
     * all of them while the index is not at [version] (being built again), else those indexed
     * under all the pieces looked up, those that are always looked at, and those written since
     * they were indexed. Checked within the one query, so it never sees an index half rebuilt.
     * Each row is looked up by its own id; only the index rows holding the pieces are listed.
     */
    internal const val CONDITION =
        "((SELECT value FROM ${ChatSearchIndexTables.STATE} WHERE name = '${ChatSearchIndexTables.VERSION_KEY}') IS NOT ?" +
            " OR EXISTS (SELECT 1 FROM ${ChatSearchIndexTables.DOC} AS d WHERE d.messageId = messages.messageId" +
            " AND (d.docid < 0 OR d.docid IN (SELECT docid FROM ${ChatSearchIndexTables.FTS} WHERE ${ChatSearchIndexTables.FTS} MATCH ?)))" +
            " OR EXISTS (SELECT 1 FROM ${ChatSearchIndexTables.DIRTY} AS w WHERE w.messageId = messages.messageId))"

    private val scope by lazy {
        val thread = Executors.newSingleThreadExecutor { r ->
            Thread(r, "orbit-search-index").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
        CoroutineScope(SupervisorJob() + thread.asCoroutineDispatcher())
    }
    private val running = AtomicBoolean(false)

    /** Indexes, in the background, the messages written since they were last indexed. */
    fun warm(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            try {
                build(AppDatabase.getDatabase(app).openHelper.writableDatabase)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // The search still finds everything, only slower; tried again on the next search.
                Log.w(TAG, "Indexing stopped", e)
            } finally {
                running.set(false)
            }
        }
    }

    /**
     * An SQL condition, with its arguments, that every message holding [needle] meets, or null
     * when the index cannot help: no two letters or digits side by side to look up, or the index
     * not built yet.
     */
    suspend fun filter(context: Context, needle: String): Pair<String, List<Any?>>? {
        val match = matchQuery(needle) ?: return null
        return withContext(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(context).openHelper.readableDatabase
            val ready = try {
                val waiting = db.query("SELECT COUNT(*) FROM (SELECT 1 FROM ${ChatSearchIndexTables.DIRTY} LIMIT ${MAX_WAITING + 1})")
                    .use { if (it.moveToFirst()) it.getInt(0) else Int.MAX_VALUE }
                waiting <= MAX_WAITING && stateValue(db, ChatSearchIndexTables.VERSION_KEY) == version &&
                    db.query(
                        "SELECT COUNT(*) FROM (SELECT 1 FROM ${ChatSearchIndexTables.FTS}" +
                            " WHERE ${ChatSearchIndexTables.FTS} MATCH ? LIMIT ${MAX_CANDIDATES + 1})",
                        arrayOf<Any>(match),
                    ).use { if (it.moveToFirst()) it.getInt(0) else Int.MAX_VALUE } <= MAX_CANDIDATES
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (ready) CONDITION to listOf<Any?>(version, match) else null
        }
    }

    /**
     * The pieces a message's words are indexed under: each two characters side by side inside a
     * run of letters and digits, and each run's last character alone. Case is folded one
     * character at a time, the way the search's ignoreCase compares them. Null past [limit].
     */
    internal fun pieces(text: String, limit: Int = Int.MAX_VALUE): Set<String>? {
        val out = HashSet<String>()
        runs(text) { run, size ->
            for (i in 0 until size) {
                out += if (i < size - 1) piece(run[i], run[i + 1]) else piece(run[i])
                if (out.size > limit) return null
            }
        }
        return out
    }

    /**
     * The FTS4 query for [needle]: pieces every message holding it has, or null when it has no two
     * letters or digits side by side (a lone character would match too much to narrow anything).
     */
    internal fun matchQuery(needle: String): String? {
        val pairs = LinkedHashSet<String>()
        runs(needle) { run, size ->
            for (i in 0 until size - 1) pairs += piece(run[i], run[i + 1])
        }
        val terms = pairs.toList()
        if (terms.isEmpty()) return null
        val chosen = if (terms.size <= MAX_TERMS) terms
            else List(MAX_TERMS) { terms[it * (terms.size - 1) / (MAX_TERMS - 1)] }.distinct()
        return chosen.joinToString(" ")
    }

    private fun piece(vararg codePoints: Int): String = String(codePoints, 0, codePoints.size)

    /** Each run of letters and digits in [text], case folded, as the first code points of a buffer. */
    private inline fun runs(text: String, each: (IntArray, Int) -> Unit) {
        val folded = CharArray(text.length) { Character.toLowerCase(Character.toUpperCase(text[it])) }
        val s = String(folded)
        var run = IntArray(64)
        var size = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) {
                if (size == run.size) run = run.copyOf(size * 2)
                run[size++] = cp
            } else if (size > 0) {
                each(run, size)
                size = 0
            }
            i += Character.charCount(cp)
        }
        if (size > 0) each(run, size)
    }

    /**
     * What a shown message is indexed under: its pieces joined by spaces, [PLACEHOLDER] when it
     * shows only a placeholder or has too many, or null when it shows no words. Same words as
     * [OrbitTalkSearch.page].
     */
    private fun indexWords(sender: String, content: String): String? {
        val said = if (sender == "ai") OrbitSpeech.words(content, PLACEHOLDER, remember = false)
            else OrbitWork.userText(content, PLACEHOLDER)
        if (said == PLACEHOLDER) return PLACEHOLDER
        val found = pieces(OrbitWork.plainText(said), MAX_PIECES) ?: return PLACEHOLDER
        return found.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun stateValue(db: SupportSQLiteDatabase, name: String): Long? =
        db.query("SELECT value FROM ${ChatSearchIndexTables.STATE} WHERE name = ?", arrayOf<Any>(name))
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    /**
     * A shown message's text, read in pieces outside any transaction so the chat can keep writing,
     * or null when it is gone, not shown, or longer than [MAX_INDEXED_BYTES]. A message written
     * meanwhile may come out mixed; its mark changed then, so what was read is thrown away.
     */
    private fun readShown(db: SupportSQLiteDatabase, id: Long): Pair<String, String?>? {
        val (sender, length) = db.query(
            "SELECT sender, COALESCE(LENGTH(CAST(content AS BLOB)), 0) FROM messages WHERE messageId = ? AND $SHOWN",
            arrayOf<Any>(id),
        ).use { if (it.moveToFirst()) it.getString(0) to it.getLong(1) else return null }
        if (length > MAX_INDEXED_BYTES) return sender to null
        val bytes = ByteArrayOutputStream(length.toInt())
        var at = 1L
        while (at <= length) {
            val chunk = db.query(
                "SELECT SUBSTR(CAST(content AS BLOB), ?, $CHUNK_BYTES) FROM messages WHERE messageId = ?",
                arrayOf<Any>(at, id),
            ).use { if (it.moveToFirst()) it.getBlob(0) else null } ?: return null
            if (chunk.isEmpty()) break
            bytes.write(chunk)
            at += chunk.size
            if (bytes.size() > MAX_INDEXED_BYTES) return sender to null
        }
        return sender to bytes.toString(Charsets.UTF_8.name())
    }

    /**
     * Goes once through the messages waiting, newest first. One written again while it is read
     * keeps waiting (its mark changed) and is done on a later pass, so a reply still being written
     * is not read over and over.
     */
    private suspend fun build(db: SupportSQLiteDatabase) {
        ChatSearchIndexTables.ensure(db)
        if (stateValue(db, ChatSearchIndexTables.VERSION_KEY) != version) {
            ChatSearchIndexTables.reset(db, version)
        }
        var below = Long.MAX_VALUE
        var wrote = false
        while (true) {
            val marks = LinkedHashMap<Long, Long>()
            db.query(
                "SELECT messageId, mark FROM ${ChatSearchIndexTables.DIRTY} WHERE messageId < ?" +
                    " ORDER BY messageId DESC LIMIT $SCAN",
                arrayOf<Any>(below),
            ).use { while (it.moveToNext()) marks[it.getLong(0)] = it.getLong(1) }
            if (marks.isEmpty()) {
                // Checked only after the index changed (a pass wrote to it, or indexed messages
                // were deleted), not on every search.
                val pruned = stateValue(db, ChatSearchIndexTables.PRUNED_KEY) == 1L
                if (!wrote && !pruned) return
                if (pruned) db.execSQL("UPDATE ${ChatSearchIndexTables.STATE} SET value = 0 WHERE name = '${ChatSearchIndexTables.PRUNED_KEY}'")
                if (!tooManyLeftBehind(db)) return
                ChatSearchIndexTables.reset(db, version)
                below = Long.MAX_VALUE
                wrote = false
                continue
            }
            below = marks.keys.last()
            val done = LinkedHashMap<Long, Long>()
            val entries = HashMap<Long, String>()
            var held = 0
            for ((id, mark) in marks) {
                val read = readShown(db, id)
                if (read != null) {
                    // Too long to read: always looked at. No words shown: never a match, not listed.
                    val words = read.second.let { if (it == null) PLACEHOLDER else indexWords(read.first, it) }
                    if (words != null) {
                        entries[id] = words
                        held += words.length
                    }
                }
                done[id] = mark
                if (held > HELD_CHARS) {
                    write(db, done, entries)
                    done.clear(); entries.clear(); held = 0
                    delay(PAUSE_MS)
                }
            }
            write(db, done, entries)
            wrote = true
            delay(PAUSE_MS)
        }
    }

    /** Stores what was read, for each message whose mark is still the one read with it. */
    private fun write(db: SupportSQLiteDatabase, marks: Map<Long, Long>, entries: Map<Long, String>) {
        if (marks.isEmpty()) return
        db.beginTransaction()
        try {
            var next = stateValue(db, ChatSearchIndexTables.NEXT_DOC_KEY) ?: 1L
            db.compileStatement("DELETE FROM ${ChatSearchIndexTables.DIRTY} WHERE messageId = ? AND mark = ?").use { clear ->
            db.compileStatement("DELETE FROM ${ChatSearchIndexTables.DOC} WHERE messageId = ?").use { drop ->
            db.compileStatement("INSERT INTO ${ChatSearchIndexTables.DOC}(docid, messageId) VALUES (?, ?)").use { addDoc ->
            db.compileStatement("INSERT INTO ${ChatSearchIndexTables.FTS}(docid, words) VALUES (?, ?)").use { addWords ->
                for ((id, mark) in marks) {
                    clear.bindLong(1, id)
                    clear.bindLong(2, mark)
                    if (clear.executeUpdateDelete() == 0) continue
                    drop.bindLong(1, id)
                    drop.executeUpdateDelete()
                    val words = entries[id] ?: continue
                    val docid = if (words == PLACEHOLDER) -id else next++
                    if (docid > 0) {
                        addWords.bindLong(1, docid)
                        addWords.bindString(2, words)
                        addWords.executeInsert()
                    }
                    addDoc.bindLong(1, docid)
                    addDoc.bindLong(2, id)
                    addDoc.executeInsert()
                }
            }
            }
            }
            }
            db.execSQL(
                "UPDATE ${ChatSearchIndexTables.STATE} SET value = ? WHERE name = ?",
                arrayOf<Any>(next, ChatSearchIndexTables.NEXT_DOC_KEY),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Whether more index rows are left behind by rewritten or deleted messages than are in use. */
    private fun tooManyLeftBehind(db: SupportSQLiteDatabase): Boolean {
        val allocated = (stateValue(db, ChatSearchIndexTables.NEXT_DOC_KEY) ?: 1L) - 1
        val live = db.query("SELECT COUNT(*) FROM ${ChatSearchIndexTables.DOC} WHERE docid > 0")
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        return allocated - live > maxOf(LEFT_BEHIND_MIN, live)
    }
}
