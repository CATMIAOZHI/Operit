package com.ai.assistance.operit.data.repository

import java.sql.Connection
import java.sql.DriverManager
import java.io.StringWriter
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Test

class OperitArchiveSnapshotContentTest {
    @Test
    fun blobChunkingPreservesEmbeddedNulAndSplitUtf8() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE archive_content (id INTEGER PRIMARY KEY, content TEXT NOT NULL)")
            }
            val messageContent = "m".repeat(65_535) + "你\u0000message-tail"
            val variantContent = "v".repeat(65_534) + "🙂\u0000variant-tail\n\\\""
            insertContent(connection, 1L, messageContent)
            insertContent(connection, 2L, variantContent)
            insertContent(connection, 3L, "")

            assertEquals(messageContent, readContent(connection, 1L))
            assertEquals(variantContent, readContent(connection, 2L))
            assertEquals("", readContent(connection, 3L))
        }
    }

    private fun insertContent(connection: Connection, id: Long, content: String) {
        connection.prepareStatement("INSERT INTO archive_content(id, content) VALUES (?, ?)").use {
            it.setLong(1, id)
            it.setString(2, content)
            it.executeUpdate()
        }
    }

    private fun readContent(connection: Connection, id: Long): String {
        val initial =
            connection.prepareStatement(
                "SELECT $OPERIT_ARCHIVE_CONTENT_INITIAL_PROJECTION " +
                    "FROM archive_content WHERE id = ?"
            ).use { statement ->
                statement.setLong(1, id)
                statement.executeQuery().use { result ->
                    check(result.next())
                    result.getBytes("contentChunkBytes") to result.getLong("contentByteCount")
                }
            }

        val writer = StringWriter()
        writeOperitArchiveString(
            writer = writer,
            initialChunk = initial.first,
            contentByteCount = initial.second,
        ) { startByte, byteCount ->
            connection.prepareStatement(
                "SELECT ${archiveChunkExpression("content")} " +
                    "FROM archive_content WHERE id = ?"
            ).use { statement ->
                statement.setLong(1, startByte)
                statement.setInt(2, byteCount)
                statement.setLong(3, id)
                statement.executeQuery().use { result ->
                    if (result.next()) result.getBytes(1) else null
                }
            }
        }
        return Json.decodeFromString<String>(writer.toString())
    }
}
