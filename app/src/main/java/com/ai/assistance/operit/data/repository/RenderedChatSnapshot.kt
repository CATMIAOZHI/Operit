package com.ai.assistance.operit.data.repository

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.ai.assistance.operit.data.converter.ExportFormat
import com.ai.assistance.operit.data.exporter.HtmlExporter
import com.ai.assistance.operit.data.exporter.MarkdownExporter
import com.ai.assistance.operit.data.exporter.TextExporter
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.toChatHistory
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Only displayable fields and the selected version are needed by Markdown, HTML and TXT. */
internal fun copyDisplayTables(snapshot: ChatSnapshotCopy) {
    snapshot.table("chats", "id, title, createdAt, updatedAt, folderId, pinned, displayOrder")
    snapshot.table("chat_folders", "id, name, parentFolderId")
    snapshot.table("messages", "messageId, chatId, timestamp, sender, modelName, content", """
        SELECT m.rowid AS copyId, m.messageId, m.chatId, m.timestamp, m.sender,
               CASE WHEN m.selectedVariantIndex = 0 THEN m.modelName ELSE v.modelName END AS modelName,
               CASE WHEN m.selectedVariantIndex = 0 THEN m.content ELSE v.content END AS content
        FROM messages m
        LEFT JOIN message_variants v ON m.selectedVariantIndex != 0
            AND v.chatId = m.chatId AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
    """.trimIndent())
}

internal fun indexDisplayTables(db: SQLiteDatabase) {
    db.execSQL("CREATE INDEX messages_display_order ON messages(chatId, timestamp, messageId)")
    db.execSQL("CREATE INDEX folders_display_id ON chat_folders(id)")
    db.execSQL("CREATE INDEX chats_display_order ON chats(pinned DESC, displayOrder)")
}

internal class RenderedChatSnapshot(
    private val db: SQLiteDatabase,
    private val context: Context,
    private val checkActive: () -> Unit,
) {
    private val folderPaths = mutableMapOf<String, String>()

    fun write(file: File, format: ExportFormat): Int =
        if (format == ExportFormat.MARKDOWN) writeMarkdown(file) else writeText(file, format == ExportFormat.HTML)

    private fun writeMarkdown(file: File): Int {
        val usedNames = mutableSetOf<String>()
        return ZipOutputStream(file.outputStream().buffered()).use { zip ->
            val writer = zip.bufferedWriter()
            eachChat { _, chat, count, path ->
                val title = chat.title.take(50).replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
                var name = "$title.md"
                var suffix = 1
                while (!usedNames.add(name)) name = "$title (${suffix++}).md"
                zip.putNextEntry(ZipEntry(name))
                MarkdownExporter.writeHeader(writer, context, chat, path, count)
                eachMessage(chat.id) { _, message, row ->
                    MarkdownExporter.appendMessage(writer, message) {
                        readText(row, "messages", "content") { writer.write(it) }
                    }
                }
                writer.flush()
                zip.closeEntry()
            }
        }
    }

    private fun writeText(file: File, html: Boolean): Int = file.bufferedWriter().use { writer ->
        val chatCount = count("SELECT COUNT(*) FROM chats")
        val total = count("SELECT COUNT(*) FROM messages WHERE chatId IN (SELECT id FROM chats)")
        if (html) HtmlExporter.writeMultipleHeader(context, chatCount, total, writer)
        else TextExporter.writeMultipleHeader(context, chatCount, total, writer)
        val written = eachChat { index, chat, count, path ->
            if (html) {
                HtmlExporter.writeConversationSeparator(writer, index)
                HtmlExporter.writeConversationHeader(context, writer, chat, count, path)
            } else {
                TextExporter.writeConversationSeparator(writer, index)
                TextExporter.writeConversationHeader(context, chat, writer, count, path)
            }
            eachMessage(chat.id) { position, message, row ->
                message.content = buildString { readText(row, "messages", "content") { append(it) } }
                if (html) HtmlExporter.appendMessageHtml(context, writer, message) { checkActive() }
                else {
                    if (position > 0) writer.appendLine()
                    TextExporter.writeMessage(context, writer, message) { checkActive() }
                }
            }
            if (html) HtmlExporter.writeConversationFooter(writer) else TextExporter.writeConversationFooter(writer)
        }
        if (html) HtmlExporter.writeMultipleFooter(context, writer) else TextExporter.writeMultipleFooter(context, writer)
        written
    }

    private fun count(sql: String): Int = db.rawQuery(sql, emptyArray()).use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private fun eachChat(accept: (Int, ChatHistory, Int, String?) -> Unit): Int {
        val sql = """
            SELECT rowid, id, createdAt, updatedAt, folderId, ${archiveTextProjection("title")},
                   (SELECT COUNT(*) FROM messages m WHERE m.chatId = c.id) AS messageCount
            FROM chats c ORDER BY pinned DESC, displayOrder ASC
        """.trimIndent()
        return db.rawQuery(sql, emptyArray()).use { row ->
            var written = 0
            while (row.moveToNext()) {
                checkActive()
                val folderId = normalizeChatFolderId(row.getString(row.getColumnIndexOrThrow("folderId")))
                val chat = ChatEntity(id = row.getString(1),
                    title = buildString { readText(row, "chats", "title") { append(it) } },
                    createdAt = row.getLong(2), updatedAt = row.getLong(3), folderId = folderId)
                accept(written, chat.toChatHistory(emptyList()), row.getInt(row.getColumnIndexOrThrow("messageCount")),
                    folderId?.let { folderPath(it, mutableSetOf()) })
                written++
            }
            written
        }
    }

    private fun folderPath(id: String, visiting: MutableSet<String>): String? {
        folderPaths[id]?.let { return it }
        if (!visiting.add(id)) return null
        val sql = "SELECT rowid, parentFolderId, ${archiveTextProjection("name")} FROM chat_folders WHERE id = ?"
        val folder = db.rawQuery(sql, arrayOf(id)).use { row ->
            if (!row.moveToFirst()) return null
            row.getString(1) to buildString { readText(row, "chat_folders", "name") { append(it) } }
        }
        val parent = folder.first?.let { folderPath(it, visiting) }
        return (if (parent.isNullOrBlank()) folder.second else "$parent / ${folder.second}").also { folderPaths[id] = it }
    }

    private fun eachMessage(chatId: String, accept: (Int, ChatMessage, Cursor) -> Unit) {
        var timestamp = Long.MIN_VALUE
        var messageId = Long.MIN_VALUE
        var index = 0
        do {
            var pageSize = 0
            db.rawQuery("""
                SELECT rowid, messageId, timestamp, sender, modelName, $OPERIT_ARCHIVE_CONTENT_INITIAL_PROJECTION
                FROM messages WHERE chatId = ? AND timestamp >= ?
                AND (timestamp > ? OR messageId > ?) ORDER BY timestamp, messageId LIMIT 32
            """.trimIndent(), arrayOf(chatId, timestamp.toString(), timestamp.toString(), messageId.toString())).use { row ->
                while (row.moveToNext()) {
                    checkActive()
                    messageId = row.getLong(1)
                    timestamp = row.getLong(2)
                    check(!row.isNull(row.getColumnIndexOrThrow("contentByteCount"))) {
                        "Selected message version missing for chat $chatId at $timestamp"
                    }
                    accept(index++, ChatMessage(sender = row.getString(3), modelName = row.getString(4), timestamp = timestamp), row)
                    pageSize++
                }
            }
        } while (pageSize == 32)
    }

    private fun readText(row: Cursor, table: String, column: String, consume: (String) -> Unit) {
        val id = row.getLong(0).toString()
        val initial = row.getBlob(row.getColumnIndexOrThrow("${column}ChunkBytes"))
        val size = row.getLong(row.getColumnIndexOrThrow("${column}ByteCount"))
        forEachArchiveTextChunk(initial, size, { start, length ->
            checkActive()
            db.rawQuery("SELECT ${archiveChunkExpression(column)} FROM $table WHERE rowid = ?",
                arrayOf(start.toString(), length.toString(), id)).use { chunk ->
                check(chunk.moveToFirst())
                chunk.getBlob(0)
            }
        }, consume)
    }
}
