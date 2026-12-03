package com.ai.assistance.operit.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The tables behind the fast chat search: the words people can see in each message, cut into
 * pieces the database can look up, so a search no longer reads every message's whole text.
 *
 * The words themselves are worked out by the app (what a message shows depends on how it is drawn),
 * so this only keeps the tables and a list of messages whose words are not looked at yet:
 * - [FTS]: an FTS4 index with no stored text, one row per indexed message under its own [DOC] id.
 * - [DOC]: which message each index row is for. A message whose words change gets a new row and
 *   its old index row is left behind unused (FTS4 cannot drop a row it does not store); the app
 *   rebuilds the index when too many pile up. A message that shows only a placeholder ("sent a
 *   card") is listed with `docid = -messageId`: it is always looked at, since the placeholder
 *   text depends on the app's language.
 * - [DIRTY]: the messages written since their words were indexed, with a random mark that changes
 *   on every write. A search looks at these the slow way, so nothing is missed while they wait.
 * - [STATE]: the version of the app's way of picking words ([VERSION_KEY]) and the next index id.
 *   A fresh set of tables has version 0, which no app version uses: the app then fills the index
 *   from the start ([reset]), and searches the slow way until it is ready.
 *
 * Kept outside Room's entities (Room cannot describe an FTS4 table without stored text), and made
 * on every open when missing, so a fresh install, an old database and a rebuilt one all get them.
 */
object ChatSearchIndexTables {
    const val FTS = "chat_search_fts"
    const val DOC = "chat_search_doc"
    const val DIRTY = "chat_search_dirty"
    const val STATE = "chat_search_state"
    const val VERSION_KEY = "words_version"
    const val NEXT_DOC_KEY = "next_docid"
    /** 1 once an indexed message is deleted, leaving its index row unused; the app then checks. */
    const val PRUNED_KEY = "pruned"

    private const val ON_INSERT = "chat_search_on_insert"
    private const val ON_UPDATE = "chat_search_on_update"
    private const val ON_DELETE = "chat_search_on_delete"
    private val tables = listOf(FTS, DOC, DIRTY, STATE)
    private val triggers = listOf(ON_INSERT, ON_UPDATE, ON_DELETE)

    // UPDATE then INSERT-if-missing, never a conflict clause: a trigger takes the conflict rule of
    // the statement that fired it, so an "OR IGNORE" write could otherwise keep an old mark.
    private fun markDirty(row: String) =
        "UPDATE $DIRTY SET mark = random() WHERE messageId = $row.messageId; " +
            "INSERT INTO $DIRTY(messageId, mark) SELECT $row.messageId, random() " +
            "WHERE NOT EXISTS (SELECT 1 FROM $DIRTY WHERE messageId = $row.messageId);"

    /**
     * Makes the tables and triggers if any is missing, at version 0 so the app starts the index
     * over. Cheap: no message is read or listed here.
     */
    fun ensure(db: SupportSQLiteDatabase) {
        val tableNames = tables.joinToString(",") { "'$it'" }
        val triggerNames = triggers.joinToString(",") { "'$it'" }
        // A trigger still counts only on the messages table: a migration that renames the table
        // takes the triggers along to the old one.
        val present = db.query(
            "SELECT COUNT(*) FROM sqlite_master WHERE (type = 'table' AND name IN ($tableNames))" +
                " OR (type = 'trigger' AND name IN ($triggerNames) AND tbl_name = 'messages')"
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        if (present == tables.size + triggers.size) return
        db.beginTransaction()
        try {
            triggers.forEach { db.execSQL("DROP TRIGGER IF EXISTS $it") }
            tables.forEach { db.execSQL("DROP TABLE IF EXISTS $it") }
            db.execSQL("CREATE VIRTUAL TABLE $FTS USING fts4(content=\"\", words, tokenize=simple)")
            db.execSQL("CREATE TABLE $DOC (docid INTEGER PRIMARY KEY, messageId INTEGER NOT NULL UNIQUE)")
            db.execSQL("CREATE TABLE $DIRTY (messageId INTEGER PRIMARY KEY, mark INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE $STATE (name TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            db.execSQL("INSERT INTO $STATE(name, value) VALUES ('$VERSION_KEY', 0), ('$NEXT_DOC_KEY', 1), ('$PRUNED_KEY', 0)")
            db.execSQL("CREATE TRIGGER $ON_INSERT AFTER INSERT ON messages BEGIN ${markDirty("new")} END")
            db.execSQL(
                // Any write of these columns, changed or not: comparing old and new text would read
                // a long reply back in full on each save while it streams.
                "CREATE TRIGGER $ON_UPDATE AFTER UPDATE OF content, sender, displayMode ON messages " +
                    "BEGIN ${markDirty("new")} END"
            )
            db.execSQL(
                "CREATE TRIGGER $ON_DELETE AFTER DELETE ON messages BEGIN " +
                    "DELETE FROM $DIRTY WHERE messageId = old.messageId; " +
                    "UPDATE $STATE SET value = 1 WHERE name = '$PRUNED_KEY' AND value = 0 AND EXISTS " +
                    "(SELECT 1 FROM $DOC WHERE messageId = old.messageId AND docid > 0); " +
                    "DELETE FROM $DOC WHERE messageId = old.messageId; END"
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Starts the index over under [version]: no index rows, every message waiting. The version is
     * 0 meanwhile, so searches read the old way; the messages are listed a range at a time, so a
     * large database never holds the write lock long. Stopped midway, it starts again next time.
     */
    fun reset(db: SupportSQLiteDatabase, version: Long) {
        transaction(db) {
            db.execSQL("UPDATE $STATE SET value = 0 WHERE name = '$VERSION_KEY'")
            // A table with no stored text cannot have its rows deleted; it is made again empty.
            db.execSQL("DROP TABLE IF EXISTS $FTS")
            db.execSQL("CREATE VIRTUAL TABLE $FTS USING fts4(content=\"\", words, tokenize=simple)")
            db.execSQL("DELETE FROM $DOC")
            db.execSQL("UPDATE $STATE SET value = 1 WHERE name = '$NEXT_DOC_KEY'")
            db.execSQL("UPDATE $STATE SET value = 0 WHERE name = '$PRUNED_KEY'")
        }
        // Ranges of real messages, newest first, so ids left empty by deleted history cost nothing.
        var top: Long? = db.query("SELECT MAX(messageId) FROM messages")
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        while (top != null) {
            val upTo: Long = top
            val from = db.query(
                "SELECT MIN(messageId) FROM (SELECT messageId FROM messages WHERE messageId <= ?" +
                    " ORDER BY messageId DESC LIMIT $RESET_RANGE)",
                arrayOf<Any>(upTo),
            ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null } ?: break
            transaction(db) {
                db.execSQL(
                    "INSERT OR REPLACE INTO $DIRTY(messageId, mark) SELECT messageId, random() FROM messages" +
                        " WHERE messageId >= ? AND messageId <= ?",
                    arrayOf<Any>(from, upTo),
                )
            }
            top = db.query("SELECT MAX(messageId) FROM messages WHERE messageId < ?", arrayOf<Any>(from))
                .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        }
        transaction(db) { db.execSQL("UPDATE $STATE SET value = $version WHERE name = '$VERSION_KEY'") }
    }

    /** Message ids listed per write while starting over. */
    private const val RESET_RANGE = 20_000

    private inline fun transaction(db: SupportSQLiteDatabase, block: () -> Unit) {
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}