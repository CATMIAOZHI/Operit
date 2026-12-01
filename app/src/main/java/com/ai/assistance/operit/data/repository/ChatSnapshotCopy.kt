package com.ai.assistance.operit.data.repository

import android.database.Cursor
import android.database.CursorWindow
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.os.Build
import com.ai.assistance.operit.data.db.AppDatabase
import java.io.File

internal fun copyChatSnapshot(room: AppDatabase, sourceFile: File, destination: SQLiteDatabase, checkActive: () -> Unit,
    copy: (ChatSnapshotCopy) -> Unit) {
    val live = room.openHelper.readableDatabase
    val wal = live.query("PRAGMA journal_mode").use { check(it.moveToFirst()); it.getString(0).equals("wal", true) }
    writeSnapshot(destination) {
        if (!wal) {
            // Both transactions stay on the calling I/O thread. Return Room's connection as
            // soon as the last source row is copied, before cleaning up or committing the cache.
            room.runInTransaction {
                copy(ChatSnapshotCopy(live::query, destination, checkActive))
            }
            return@writeSnapshot
        }
        // The framework's default corruption handler may delete even a read-only database.
        SQLiteDatabase.openDatabase(sourceFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY) {
            throw SQLiteDatabaseCorruptException("Cannot read the chat database for export")
        }.use { source ->
            readSnapshot(source) { copy(ChatSnapshotCopy(source::rawQuery, destination, checkActive)) }
        }
    }
}

private inline fun writeSnapshot(destination: SQLiteDatabase, copy: () -> Unit) {
    destination.beginTransaction()
    try {
        destination.execSQL("CREATE TABLE snapshot_parts(field INTEGER, part INTEGER, data BLOB, PRIMARY KEY(field, part))")
        copy()
        destination.execSQL("DROP TABLE snapshot_parts")
        destination.setTransactionSuccessful()
    } finally {
        destination.endTransaction()
    }
}

private inline fun readSnapshot(source: SQLiteDatabase, copy: () -> Unit) {
    // API 26–34 have no framework read transaction API. This private read-only handle is
    // opened without the WAL pool flag, has one connection, and is used on this thread only.
    // An outermost SAVEPOINT starts a native DEFERRED transaction (raw BEGIN is intercepted
    // and rewritten to EXCLUSIVE by the Android framework on these releases).
    if (Build.VERSION.SDK_INT >= 35) source.beginTransactionReadOnly()
    else source.execSQL("SAVEPOINT chat_export_read")
    try {
        copy()
    } finally {
        if (Build.VERSION.SDK_INT >= 35) source.endTransaction()
        else source.execSQL("RELEASE chat_export_read")
    }
}

internal class ChatSnapshotCopy(private val query: (String, Array<String>) -> Cursor, private val destination: SQLiteDatabase,
    private val checkActive: () -> Unit) {
    private val maxFieldBytes = if (Build.VERSION.SDK_INT >= 28) 16L * MIB else MIB
    private data class Column(val name: String, val type: String) {
        val quoted = "\"$name\""
        val text = type == "TEXT"
    }

    /** Columns in the optional join project the same types as their counterparts in the base table. */
    fun table(table: String, columnNames: String, select: String? = null) {
        checkActive()
        val types = query("PRAGMA table_info($table)", emptyArray()).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getString(1), cursor.getString(2).uppercase())
            }
        }
        val columns = columnNames.split(',').map { name ->
            val key = name.trim().trim('`')
            Column(key, types.getValue(key)).also { check(it.type == "INTEGER" || it.text) }
        }
        val schema = columns.joinToString { "${it.quoted} ${it.type}" }
        destination.execSQL("CREATE TABLE $table ($schema)")
        val names = columns.joinToString { it.quoted }
        val from = select ?: "SELECT rowid AS copyId, $names FROM $table"
        val fields = columns.joinToString { column ->
            val key = column.quoted
            // Keep ordinary short values inline. Multiple large fields in one row must never
            // compete for the same CursorWindow.
            if (column.text) "length(CAST($key AS BLOB)), " +
                "CASE WHEN length(CAST($key AS BLOB)) <= 4096 THEN CAST($key AS BLOB) END"
            else key
        }
        val bindings = columns.map { if (it.text) "CAST(? AS TEXT)" else "?" }
        val insert = "INSERT INTO $table VALUES (${bindings.joinToString()})"
        var lastId: Long? = null
        do {
            val after = if (lastId == null) "" else "WHERE copyId > ?"
            val args = lastId?.let { arrayOf(it.toString()) } ?: emptyArray()
            var pageSize = 0
            query("SELECT copyId, $fields FROM ($from) $after ORDER BY copyId LIMIT 128", args).use { row ->
                while (row.moveToNext()) {
                    checkActive()
                    lastId = row.getLong(0)
                    var position = 1
                    val values = arrayOfNulls<Any>(columns.size)
                    var largeBindings: MutableList<String>? = null
                    var retainedBytes = 0L
                    columns.forEachIndexed { field, column ->
                        if (column.text) {
                            if (!row.isNull(position)) {
                                val length = row.getLong(position)
                                if (!row.isNull(position + 1)) values[field] = row.getBlob(position + 1)
                                else if (length <= maxFieldBytes - retainedBytes) {
                                    checkActive()
                                    values[field] = readWholeField(from, column, row.getLong(0), length)
                                    retainedBytes += length
                                } else {
                                    val slots = largeBindings ?: bindings.toMutableList().also { largeBindings = it }
                                    // Reassemble the original bytes in SQLite. No unbounded TEXT enters a CursorWindow.
                                    if (length <= maxFieldBytes) {
                                        slots[field] = "(SELECT CAST(data AS TEXT) FROM snapshot_parts WHERE field = ? AND part = 0)"
                                        val bytes = readWholeField(from, column, row.getLong(0), length)
                                        destination.execSQL("INSERT INTO snapshot_parts VALUES (?, 0, ?)", arrayOf(field, bytes))
                                    } else {
                                        slots[field] = "(SELECT group_concat(data, '') FROM " +
                                            "(SELECT data FROM snapshot_parts WHERE field = ? ORDER BY part))"
                                        copyLargeField(from, column, row.getLong(0), field, length)
                                    }
                                    values[field] = field
                                }
                            }
                            position += 2
                        } else {
                            values[field] = if (row.isNull(position)) null else row.getLong(position)
                            position++
                        }
                    }
                    val slots = largeBindings
                    if (slots == null) destination.execSQL(insert, values)
                    else {
                        destination.execSQL("INSERT INTO $table VALUES (${slots.joinToString()})", values)
                        destination.execSQL("DELETE FROM snapshot_parts")
                    }
                    pageSize++
                }
            }
        } while (pageSize == 128)
    }

    private fun readWholeField(from: String, column: Column, rowId: Long, length: Long): ByteArray {
        val sql = "SELECT CAST(${column.quoted} AS BLOB) FROM ($from) WHERE copyId = ?"
        return readFieldBytes(sql, arrayOf(rowId.toString()), length)
    }

    private fun readFieldBytes(sql: String, args: Array<String>, length: Long): ByteArray {
        checkActive()
        return query(sql, args).use { cursor ->
            if (length > MIB && Build.VERSION.SDK_INT >= 28 && cursor is SQLiteCursor) {
                // SQLiteCursor owns and closes the window. Assign it before the first window fill.
                cursor.setWindow(CursorWindow("chat snapshot", length + 64 * 1024))
            }
            check(cursor.moveToFirst())
            cursor.getBlob(0).also { check(it.size.toLong() == length) }
        }
    }

    private fun copyLargeField(from: String, column: Column, rowId: Long, field: Int, length: Long) {
        // Above 16 MiB (1 MiB on API 26–27), SQLite can materialize the whole TEXT again
        // for each SUBSTR. The bounded windows keep these exceptional rows exportable.
        val sql = "SELECT ${archiveChunkExpression(column.quoted)} FROM ($from) WHERE copyId = ?"
        val insert = "INSERT INTO snapshot_parts VALUES (?, ?, ?)"
        var offset = 0L
        while (offset < length) {
            val size = minOf(maxFieldBytes, length - offset)
            val args = arrayOf((offset + 1).toString(), size.toString(), rowId.toString())
            val bytes = readFieldBytes(sql, args, size)
            destination.execSQL(insert, arrayOf(field, offset, bytes))
            offset += bytes.size
        }
    }
}

private const val MIB = 1024L * 1024
