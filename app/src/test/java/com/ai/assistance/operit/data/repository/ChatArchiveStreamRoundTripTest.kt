package com.ai.assistance.operit.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.database.CursorWindow
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import com.ai.assistance.operit.data.converter.ChatFormat
import com.ai.assistance.operit.data.converter.ExportFormat
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatTodoEntity
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import com.ai.assistance.operit.data.model.OperitChatArchive
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.stats.JdbcSQLiteDriver
import com.ai.assistance.operit.data.stats.JvmSupportSQLiteDatabase
import java.io.File
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.sqlite.JDBC

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatArchiveStreamRoundTripTest {
    @Test fun `snapshot reads a 16 MiB field once and preserves UTF8 across its window cap`() {
        val root = kotlin.io.path.createTempDirectory("orbit-window-").toFile()
        val source = File(root, "source.db")
        val cached = File(root, "cache.db")
        val cap = 16 * 1024 * 1024
        val medium = "a".repeat(cap)
        val large = "x".repeat(cap - 1) + "🙂\u0000end"
        try {
            ArchiveJdbcDatabase(source).use { writer ->
                writer.execSQL("CREATE TABLE messages(chatId TEXT, content TEXT)")
                listOf("short", medium, large).forEach { writer.execSQL("INSERT INTO messages VALUES ('parent', ?)", arrayOf(it)) }
                var wholeReads = 0
                var chunkReads = 0
                val windows = mutableListOf<Long>()
                snapshotDatabase(cached).use { destination ->
                    destination.execSQL("CREATE TABLE snapshot_parts(field INTEGER, part INTEGER, data BLOB, PRIMARY KEY(field, part))")
                    val copy = ChatSnapshotCopy({ sql, args ->
                        val cursor = writer.query(sql, args)
                        when {
                            sql.startsWith("SELECT CAST(\"content\" AS BLOB) FROM") -> {
                                wholeReads++
                                asFieldCursor(cursor, needsWindow = true)
                            }
                            sql.startsWith("SELECT SUBSTR(CAST(\"content\" AS BLOB)") -> {
                                chunkReads++
                                asFieldCursor(cursor, needsWindow = args[1].toLong() > 1024 * 1024)
                            }
                            else -> cursor
                        }
                    }, destination, {})
                    Mockito.mockConstruction(CursorWindow::class.java) { _, construction ->
                        windows.add(construction.arguments()[1] as Long)
                    }.use { copy.table("messages", "chatId, content") }
                }
                assertEquals(1, wholeReads)
                assertEquals(2, chunkReads)
                assertEquals(listOf(cap + 65536L, cap + 65536L), windows)
            }
            ArchiveJdbcDatabase(cached).use { snapshot ->
                snapshot.query("SELECT content FROM messages ORDER BY rowid").use {
                    for (value in listOf("short", medium, large)) check(it.moveToNext() && it.getString(0) == value)
                    check(!it.moveToNext())
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** JDBC provides the real bytes; check the Android window is installed before a cursor fill. */
    private fun asFieldCursor(cursor: Cursor, needsWindow: Boolean): SQLiteCursor {
        var installed = false
        return Mockito.mock(SQLiteCursor::class.java) { call ->
            when (call.method.name) {
                "setWindow" -> { installed = true; null }
                "moveToFirst" -> { check(installed == needsWindow); cursor.moveToFirst() }
                "getBlob" -> cursor.getBlob(call.getArgument<Int>(0))
                "close" -> { cursor.close(); null }
                else -> throw UnsupportedOperationException(call.method.name)
            }
        }
    }

    @Test fun `concurrent JDBC transactions keep independent commit and rollback scopes`() {
        val file = kotlin.io.path.createTempFile("orbit-jdbc", ".db").toFile()
        val worker = Executors.newSingleThreadExecutor()
        try {
            ArchiveJdbcDatabase(file).use { db ->
                db.execSQL("CREATE TABLE items(value INTEGER)")
                db.beginTransaction()
                val sawOuterTransaction = worker.submit<Boolean> { db.inTransaction() }
                val insertion = worker.submit {
                    db.beginTransaction()
                    try {
                        db.execSQL("INSERT INTO items VALUES (2)")
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                try {
                    check(!sawOuterTransaction.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    db.execSQL("INSERT INTO items VALUES (1)")
                } finally {
                    db.endTransaction()
                }
                insertion.get(5, java.util.concurrent.TimeUnit.SECONDS)
                db.query("SELECT value FROM items").use { check(it.moveToFirst() && it.getInt(0) == 2 && !it.moveToNext()) }
            }
        } finally {
            worker.shutdownNow()
            file.delete()
        }
    }

    @Test fun `snapshot output restores base text selected variant todo and run configuration`() = runBlocking(Dispatchers.IO) {
        withArchiveRoom("wal", ::checkRoundTrip)
    }

    @Test fun `truncate queues a Room write during copy and commits it before the cache flush`() = runBlocking(Dispatchers.IO) {
        withArchiveRoom("truncate") { context, db ->
            db.chatDao().insertChat(ChatEntity(id = "old", title = "Old"))
            val copying = CompletableDeferred<Unit>()
            val queued = java.util.concurrent.CountDownLatch(1)
            val committed = java.util.concurrent.CountDownLatch(1)
            coroutineScope {
                val writer = async(Dispatchers.IO) {
                    copying.await()
                    val transaction = async(start = CoroutineStart.UNDISPATCHED) {
                        db.withTransaction { db.chatDao().insertChat(ChatEntity(id = "new", title = "New")) }
                    }
                    try {
                        check(!transaction.isCompleted)
                    } finally {
                        queued.countDown()
                    }
                    transaction.await()
                    committed.countDown()
                }
                val cached = File(context.cacheDir, "truncate-snapshot.db")
                snapshotDatabase(cached, beforeCommit = {
                    check(!db.inTransaction())
                    check(committed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }).use { destination ->
                    copyChatSnapshot(db, context.getDatabasePath("app_database"), destination, {}) { snapshot ->
                        check(db.inTransaction())
                        copying.complete(Unit)
                        check(queued.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        snapshot.table("chats", "id, title")
                    }
                }
                writer.await()
                check(db.chatDao().getChatById("new") != null)
                ArchiveJdbcDatabase(cached).use { snapshot ->
                    snapshot.query("SELECT id FROM chats").use { check(it.moveToFirst() && it.getString(0) == "old" && !it.moveToNext()) }
                }
            }
        }
    }

    private suspend fun withArchiveRoom(journal: String, block: suspend (Context, AppDatabase) -> Unit) {
        val root = kotlin.io.path.createTempDirectory("orbit-archive-").toFile()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getCacheDir(): File = root
        }
        val filename = "app_database"
        // Create the actual Room schema with the same JDBC driver as the DAO tests. The importer
        // also uses Room's legacy withTransaction/openHelper API to check FKs before commit.
        val schema = Room.databaseBuilder(context, AppDatabase::class.java, filename)
            .setDriver(JdbcSQLiteDriver.forRobolectric()).setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries().build()
        try {
            schema.messageDao().existsAnyMessage("parent")
        } finally {
            schema.close()
        }
        val executor = Executors.newSingleThreadExecutor()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, filename)
            .openHelperFactory(object : SupportSQLiteOpenHelper.Factory {
                override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
                    ArchiveOpenHelper(context.getDatabasePath(filename), configuration.callback, journal)
            })
            .setQueryExecutor(executor).setTransactionExecutor(executor)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE).allowMainThreadQueries().build()
        val singletons = listOf(AppDatabase::class.java, SubagentRunRepository::class.java, ChatHistoryManager::class.java)
            .map { it.getDeclaredField("INSTANCE").apply { isAccessible = true } }
        val previous = singletons.map { it.get(null) }
        singletons.forEach { it.set(null, null) }
        singletons.first().set(null, db)
        try {
            block(context, db)
        } finally {
            singletons.forEachIndexed { index, field -> field.set(null, previous[index]) }
            db.close()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    private suspend fun checkRoundTrip(context: Context, db: AppDatabase) {
        val history = ChatHistoryManager.getInstance(context)
        db.chatDao().insertChat(ChatEntity(id = "parent", title = "Parent"))
        db.chatDao().insertChat(ChatEntity(id = "child", title = "Child", parentChatId = "parent", chatKind = "SUBAGENT"))
        val body = "a".repeat(65_535) + "你\u0000🙂\\\""
        val variant = "v".repeat(65_534) + "🙂\nend"
        db.messageDao().insertMessage(MessageEntity(chatId = "parent", sender = "ai", content = body,
            timestamp = 12, orderIndex = 0, selectedVariantIndex = 1))
        db.messageVariantDao().insertVariant(MessageVariantEntity(chatId = "parent", messageTimestamp = 12,
            variantIndex = 1, content = variant, modelName = "alternative"))
        val todo = ChatTodoEntity("parent", 0, "check\u0000tomorrow", "PENDING", "HIGH")
        db.chatTodoDao().insertAll(listOf(todo))
        val config = """{"systemPrompt":"${"p".repeat(2_200_000)}界"}"""
        val run = SubagentRunEntity(id = "run", parentChatId = "parent", childChatId = "child",
            agentProfileId = "custom", title = "Run", status = "COMPLETED", agentConfigSnapshot = config)
        db.subagentRunDao().insert(run)

        val file = File(context.cacheDir, "archive-round-trip.json")
        withSnapshotJdbc { history.exportOperitArchiveJsonStream(file) }
        val archive = Json.decodeFromString<OperitChatArchive>(file.readText())
        val message = archive.chats.single { it.id == "parent" }.messages.single()
        assertEquals(body, message.baseMessage.content)
        assertEquals(1, message.baseMessage.selectedVariantIndex)
        assertEquals(2, message.baseMessage.variantCount)
        assertEquals(variant, message.variants.single().content)
        assertEquals(config, archive.subagentRuns.single().agentConfigSnapshot)

        db.chatDao().deleteChat("child")
        db.chatDao().deleteChat("parent")
        val imported = history.importChatHistoriesFromUri(Uri.fromFile(file), ChatFormat.OPERIT)
        assertEquals(2, imported.new)
        assertEquals(todo, db.chatTodoDao().getByChatId("parent").single())
        assertEquals(body, db.chatContentDao().getMessageByTimestamp("parent", 12)?.content)
        assertEquals(variant, db.chatContentDao().getVariantForMessage("parent", 12, 1)?.content)
        // Reading the archive again also checks an oversized snapshot without asking a CursorWindow
        // for a whole run row.
        withSnapshotJdbc { history.exportOperitArchiveJsonStream(file) }
        assertEquals(config, Json.decodeFromString<OperitChatArchive>(file.readText()).subagentRuns.single().agentConfigSnapshot)

        repeat(35) { index ->
            db.messageDao().insertMessage(MessageEntity(chatId = "parent", sender = "user", content = "page-$index",
                timestamp = 20L + index, orderIndex = index + 1))
        }
        val zip = File(context.cacheDir, "markdown.zip")
        var committedDuringCopy = false
        val count = withSnapshotJdbc(onQuery = { file, sql ->
            // The chat table has been copied, but the same read transaction has not read messages yet.
            if (file.name == "app_database" && sql == "PRAGMA table_info(messages)") {
                check(!zip.exists())
                ArchiveJdbcDatabase(file).use {
                    it.execSQL("UPDATE chats SET title = 'Parent live' WHERE id = 'parent'")
                    it.execSQL("UPDATE message_variants SET modelName = 'live-alternative' WHERE chatId = 'parent'")
                }
                committedDuringCopy = true
            }
        }) { history.exportChatBackup(zip, ExportFormat.MARKDOWN) }
        check(committedDuringCopy)
        assertEquals(2, count)
        java.util.zip.ZipFile(zip).use { archiveZip ->
            assertEquals(setOf("Parent.md", "Child.md"), archiveZip.entries().asSequence().map { it.name }.toSet())
            val markdown = archiveZip.getInputStream(archiveZip.getEntry("Parent.md")).bufferedReader().use { it.readText() }
            check(variant in markdown && body !in markdown && "messages: 36" in markdown)
            check("model=alternative" in markdown && "live-alternative" !in markdown)
            check(markdown.indexOf("page-31") < markdown.indexOf("page-34") && "page-31" in markdown)
        }
        for (format in listOf(ExportFormat.HTML, ExportFormat.TXT)) {
            val rendered = File(context.cacheDir, "rendered.${format.name.lowercase()}")
            assertEquals(2, withSnapshotJdbc { history.exportChatBackup(rendered, format) })
            val text = rendered.readText()
            check("Parent live" in text && "page-34" in text && "v".repeat(100) in text && "a".repeat(100) !in text)
        }
        val cancelledFile = File(context.cacheDir, "cancelled.json")
        var chunksRead = 0
        coroutineScope {
            val export = launch(start = CoroutineStart.UNDISPATCHED) {
                withSnapshotJdbc(onQuery = { file, sql ->
                    if (file.name != "app_database" && sql.startsWith("SELECT SUBSTR(CAST(agentConfigSnapshot")) {
                        chunksRead++
                        cancel()
                    }
                }) { history.exportChatBackup(cancelledFile, ExportFormat.JSON) }
            }
            export.join()
            check(export.isCancelled)
        }
        assertEquals(1, chunksRead)
        check(!cancelledFile.exists())
        // A missing selected version fails after some output has been written to staging.
        db.messageDao().insertMessage(MessageEntity(chatId = "parent", sender = "ai", content = "base",
            timestamp = 100, orderIndex = 36, selectedVariantIndex = 2))
        val original = zip.readBytes()
        val failure = runCatching { withSnapshotJdbc { history.exportChatBackup(zip, ExportFormat.MARKDOWN) } }.exceptionOrNull()
        check(failure is IllegalStateException && failure.message.orEmpty().contains("Selected message version missing"))
        check(original.contentEquals(zip.readBytes()))
        check(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith(".chat_backup_") || it.name.startsWith("operit_chat_export_") })
    }

    private suspend fun <T> withSnapshotJdbc(onQuery: (File, String) -> Unit = { _, _ -> }, block: suspend () -> T): T =
        Mockito.mockStatic(SQLiteDatabase::class.java).use { platform ->
            platform.`when`<SQLiteDatabase> { SQLiteDatabase.openOrCreateDatabase(any<File>(), isNull()) }
                .thenAnswer { snapshotDatabase(it.getArgument(0)) }
            platform.`when`<SQLiteDatabase> { SQLiteDatabase.openDatabase(any<String>(), isNull(), eq(SQLiteDatabase.OPEN_READONLY)) }
                .thenAnswer {
                    snapshotDatabase(File(it.getArgument<String>(0)), readOnly = true, onQuery = onQuery)
                }
            platform.`when`<SQLiteDatabase> {
                SQLiteDatabase.openDatabase(any<String>(), isNull(), eq(SQLiteDatabase.OPEN_READONLY), any<android.database.DatabaseErrorHandler>())
            }.thenAnswer { snapshotDatabase(File(it.getArgument<String>(0)), readOnly = true, onQuery = onQuery) }
            block()
        }

    private fun snapshotDatabase(file: File, readOnly: Boolean = false, onQuery: (File, String) -> Unit = { _, _ -> },
        beforeCommit: () -> Unit = {}): SQLiteDatabase {
        val db = ArchiveJdbcDatabase(file, readOnly)
        return Mockito.mock(SQLiteDatabase::class.java) { call ->
            if (call.method.name == "rawQuery") {
                onQuery(file, call.getArgument(0))
                return@mock db.query(call.getArgument<String>(0), call.getArgument<Array<out Any?>>(1))
            }
            when (call.method.name) {
                "execSQL" -> if (call.arguments.size == 1) db.execSQL(call.getArgument(0))
                    else db.execSQL(call.getArgument(0), call.getArgument<Array<out Any?>>(1))
                "beginTransaction" -> db.beginTransaction()
                "setTransactionSuccessful" -> db.setTransactionSuccessful()
                "endTransaction" -> try { beforeCommit() } finally { db.endTransaction() }
                "close" -> db.close()
                else -> throw UnsupportedOperationException(call.method.name)
            }
            null
        }
    }
}

/** Exposes the JDBC-created database to Room's Android transaction API on one test executor. */
private class ArchiveOpenHelper(
    private val file: File,
    private val callback: SupportSQLiteOpenHelper.Callback,
    private val journal: String,
) : SupportSQLiteOpenHelper {
    private val opened = lazy {
        ArchiveJdbcDatabase(file).also { db ->
            db.query("PRAGMA journal_mode=$journal").use { check(it.moveToFirst() && it.getString(0) == journal) }
            db.execSQL("PRAGMA busy_timeout=0")
            db.execSQL("PRAGMA foreign_keys = ON")
            callback.onConfigure(db)
            callback.onOpen(db)
        }
    }
    override val databaseName: String get() = file.name
    override val writableDatabase: SupportSQLiteDatabase get() = opened.value
    override val readableDatabase: SupportSQLiteDatabase get() = writableDatabase
    override fun setWriteAheadLoggingEnabled(enabled: Boolean) { check(!enabled) }
    override fun close() { if (opened.isInitialized()) opened.value.close() }
}

private class ArchiveJdbcDatabase(private val connection: Connection) :
    SupportSQLiteDatabase by JvmSupportSQLiteDatabase(connection) {
    constructor(file: File, readOnly: Boolean = false) : this(JDBC.createConnection("jdbc:sqlite:${file.absolutePath}",
        org.sqlite.SQLiteConfig().apply { setReadOnly(readOnly) }.toProperties()))

    private val transactions = ArrayDeque<Boolean>()
    // Room can refresh invalidations on a different thread while a DAO call uses this handle.
    // Serialize the shared JDBC connection's transaction scopes, preserving same-thread nesting.
    private val transactionLock = ReentrantLock()
    private var rollback = false
    override var version: Int
        get() = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA user_version").use { it.next(); it.getInt(1) }
        }
        set(value) { execSQL("PRAGMA user_version = $value") }
    override val isWriteAheadLoggingEnabled: Boolean get() = false
    override val isDbLockedByCurrentThread: Boolean get() = transactionLock.isHeldByCurrentThread
    override fun inTransaction(): Boolean = transactionLock.isHeldByCurrentThread
    override fun beginTransactionNonExclusive() = beginTransaction()
    override fun beginTransaction() {
        transactionLock.lock()
        try {
            if (transactions.isEmpty()) {
                connection.autoCommit = false
                rollback = false
            }
            transactions.addLast(false)
        } catch (failure: Throwable) {
            transactionLock.unlock()
            throw failure
        }
    }
    override fun setTransactionSuccessful() {
        check(transactionLock.isHeldByCurrentThread)
        transactions[transactions.lastIndex] = true
    }
    override fun endTransaction() {
        check(transactionLock.isHeldByCurrentThread)
        try {
            if (!transactions.removeLast()) rollback = true
            if (transactions.isEmpty()) {
                if (rollback) connection.rollback() else connection.commit()
                connection.autoCommit = true
            }
        } finally {
            transactionLock.unlock()
        }
    }
    override fun compileStatement(sql: String): SupportSQLiteStatement =
        ArchiveStatement(connection.prepareStatement(sql))
}

private class ArchiveStatement(private val statement: PreparedStatement) : SupportSQLiteStatement {
    override fun bindNull(index: Int) = statement.setObject(index, null)
    override fun bindLong(index: Int, value: Long) = statement.setLong(index, value)
    override fun bindDouble(index: Int, value: Double) = statement.setDouble(index, value)
    override fun bindString(index: Int, value: String) = statement.setString(index, value)
    override fun bindBlob(index: Int, value: ByteArray) = statement.setBytes(index, value)
    override fun clearBindings() = statement.clearParameters()
    override fun close() = statement.close()
    override fun execute() { statement.execute() }
    override fun executeUpdateDelete(): Int = statement.executeUpdate()
    override fun executeInsert(): Long {
        if (statement.executeUpdate() == 0) return -1
        return statement.connection.createStatement().use { query ->
            query.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) }
        }
    }
    override fun simpleQueryForLong(): Long = statement.executeQuery().use { it.next(); it.getLong(1) }
    override fun simpleQueryForString(): String? = statement.executeQuery().use { it.next(); it.getString(1) }
}
