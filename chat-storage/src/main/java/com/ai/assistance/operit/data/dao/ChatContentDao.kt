package com.ai.assistance.operit.data.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import androidx.room.Transaction
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity

// Read UTF-8 as BLOB chunks: SQLite text LENGTH/SUBSTR stop at embedded U+0000, while byte chunks
// preserve the complete value and still keep every returned row well below CursorWindow size.
private const val CONTENT_CHUNK_BYTE_COUNT = 65_536

private const val MESSAGE_CONTENT_ROW_QUERY =
    """
    SELECT
        messageId,
        chatId,
        sender,
        '' AS content,
        timestamp,
        orderIndex,
        roleName,
        selectedVariantIndex,
        provider,
        modelName,
        inputTokens,
        outputTokens,
        cachedInputTokens,
        sentAt,
        outputDurationMs,
        waitDurationMs,
        completedAt,
        displayMode,
        isFavorite,
        COALESCE(
            SUBSTR(CAST(content AS BLOB), 1, $CONTENT_CHUNK_BYTE_COUNT),
            X''
        ) AS contentChunkBytes,
        LENGTH(CAST(content AS BLOB)) AS contentByteCount
    FROM messages
    """

private const val MESSAGE_VARIANT_CONTENT_ROW_QUERY =
    """
    SELECT
        variantId,
        chatId,
        messageTimestamp,
        variantIndex,
        '' AS content,
        roleName,
        provider,
        modelName,
        inputTokens,
        outputTokens,
        cachedInputTokens,
        sentAt,
        outputDurationMs,
        waitDurationMs,
        completedAt,
        COALESCE(
            SUBSTR(CAST(content AS BLOB), 1, $CONTENT_CHUNK_BYTE_COUNT),
            X''
        ) AS contentChunkBytes,
        LENGTH(CAST(content AS BLOB)) AS contentByteCount
    FROM message_variants
    """

data class MessageContentRow(
    @Embedded val message: MessageEntity,
    val contentChunkBytes: ByteArray,
    val contentByteCount: Long,
)

data class MessageVariantContentRow(
    @Embedded val variant: MessageVariantEntity,
    val contentChunkBytes: ByteArray,
    val contentByteCount: Long,
)

data class ChatRecallHit(
    val messageId: Long,
    val chatId: String,
    val chatTitle: String,
    val sender: String,
    val timestamp: Long,
    val excerpt: String,
)

data class ChatRecallSession(val chatId: String, val title: String, val updatedAt: Long, val profile: String?)

data class ChatRecallHead(val sender: String, val bytes: ByteArray)

data class ChatRecallPart(val messageId: Long, val chatId: String, val sender: String,
    val timestamp: Long, val content: String, val totalChars: Int, val containsNull: Boolean = false)

/** Who wrote a reply, without its text. */
data class ReplyModelRow(val provider: String, val modelName: String)

data class OrbitCardSourceRow(val timestamp: Long, val variantIndex: Int?, val wakeCard: Boolean = false)

/** How many saved variants a message has besides its original text. */
data class MessageVariantCountRow(val messageTimestamp: Long, val variantCount: Int)

/**
 * Who a message speaks as, without its text: the row's own sender, role name and display mode, and
 * the role name of the variant it shows (null when it shows its original text or that variant is gone).
 */
data class MessageRoleRow(
    val messageId: Long,
    val timestamp: Long,
    val sender: String,
    val roleName: String,
    val displayMode: String,
    val selectedVariantIndex: Int,
    val selectedVariantRoleName: String?,
)

/** Reads message text in bounded rows so a single large message cannot overflow CursorWindow. */
@Dao
abstract class ChatContentDao {
    @Query("SELECT COALESCE(MAX(messageId),0) FROM messages")
    abstract suspend fun memoryLearningHorizon(): Long

    @Query("""
        SELECT COALESCE(MAX(m.messageId),0) FROM messages m JOIN chats c ON c.id=m.chatId
        WHERE c.id=:chatId AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.sender IN ('user','ai')
    """)
    abstract suspend fun learningSourceHorizon(chatId: String): Long

    @Query("""
        SELECT m.messageId,m.chatId,m.sender,m.timestamp,'' AS content,0 AS totalChars,0 AS containsNull
        FROM messages m JOIN chats c ON c.id=m.chatId
        WHERE c.id=:chatId AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.sender IN ('user','ai') AND m.messageId>=:fromId AND m.messageId<=:horizon
        AND m.displayMode NOT IN ('HIDDEN_PLACEHOLDER','RECALLED')
        ORDER BY m.messageId LIMIT 1
    """)
    abstract suspend fun nextLearningSource(chatId: String, fromId: Long, horizon: Long): ChatRecallPart?

    @Query("SELECT messageId FROM messages WHERE chatId=:chatId AND timestamp=:timestamp LIMIT 1")
    abstract suspend fun learningMessageId(chatId: String, timestamp: Long): Long?

    /** When the newest summary of [chatId] was saved; the model reads the chat from it on. */
    @Query("SELECT MAX(timestamp) FROM messages WHERE chatId=:chatId AND sender='summary'")
    abstract suspend fun latestSummaryAt(chatId: String): Long?

    /** Summary timestamps precede the verbatim tail. completedAt is their real coverage end.
     * Older summaries lack it, and every subsequent summary builds on the previous one. */
    @Transaction
    open suspend fun invalidateSummariesCovering(chatId: String, timestamp: Long): Boolean {
        val first = firstAffectedSummary(chatId, timestamp) ?: return false
        deleteSummaryVariantsFrom(chatId, first)
        return deleteSummariesFrom(chatId, first) > 0
    }

    @Query("""
        SELECT MIN(timestamp) FROM messages WHERE chatId = :chatId AND sender = 'summary'
            AND (timestamp >= :timestamp OR completedAt >= :timestamp OR completedAt <= 0)
    """)
    protected abstract suspend fun firstAffectedSummary(chatId: String, timestamp: Long): Long?

    /**
     * As [invalidateSummariesCovering], for a message only just sent: a summary without a coverage
     * end was written by an old version, long before it, and stays. Read from the newest back, each
     * covering no more than the one after it, so rows before the last summary are not looked at.
     */
    @Transaction
    open suspend fun invalidateSummariesOfRecent(chatId: String, timestamp: Long): Boolean {
        var first: Long? = null
        while (true) {
            val summary = lastSummaryBefore(chatId, first ?: Long.MAX_VALUE) ?: break
            if (summary.timestamp < timestamp && summary.completedAt < timestamp) break
            first = summary.timestamp
        }
        if (first == null) return false
        deleteSummaryVariantsFrom(chatId, first)
        return deleteSummariesFrom(chatId, first) > 0
    }

    data class SummarySpan(val timestamp: Long, val completedAt: Long)

    @Query("""
        SELECT timestamp, completedAt FROM messages WHERE chatId = :chatId AND sender = 'summary' AND timestamp < :before
        ORDER BY timestamp DESC LIMIT 1
    """)
    protected abstract suspend fun lastSummaryBefore(chatId: String, before: Long): SummarySpan?

    /** The later messages of [chatId] that quote the one at [timestamp]: the user's replies to it, and Orbit's quoting tool. */
    @Query("""
        SELECT timestamp FROM messages WHERE chatId = :chatId AND timestamp > :timestamp AND sender IN ('user','ai')
            AND (INSTR(content, 'timestamp="' || :timestamp || '"') > 0 OR INSTR(content, '"message_id":' || :timestamp || ',') > 0)
    """)
    abstract suspend fun quotersOf(chatId: String, timestamp: Long): List<Long>

    /** Whether anything from [from] on still asks for an answer: the user's words, or a turn the app began. */
    @Query("""
        SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND sender = 'user' AND timestamp >= :from
            AND displayMode NOT IN ('RECALLED','COLLABORATION_EVENT','COLLABORATION_TASK'))
    """)
    abstract suspend fun asksFrom(chatId: String, from: Long): Boolean

    @Query("""
        DELETE FROM message_variants WHERE chatId = :chatId AND messageTimestamp IN (
            SELECT s.timestamp FROM messages s WHERE s.chatId = :chatId AND s.sender = 'summary' AND s.timestamp >= :timestamp
                AND NOT EXISTS (SELECT 1 FROM messages kept WHERE kept.chatId = s.chatId
                    AND kept.timestamp = s.timestamp AND kept.sender != 'summary')
        )
    """)
    protected abstract suspend fun deleteSummaryVariantsFrom(chatId: String, timestamp: Long)

    @Query("DELETE FROM messages WHERE chatId = :chatId AND sender = 'summary' AND timestamp >= :timestamp")
    protected abstract suspend fun deleteSummariesFrom(chatId: String, timestamp: Long): Int

    /**
     * The models of the newest replies before [before] by any of [roleNames] (the names a role is
     * stored under), newest first, without their text, read as the chat shows them (the selected
     * variant's role, provider and model); the loaded page's first reply of that role compares
     * with these.
     */
    @Query("""
        SELECT COALESCE(v.provider,m.provider) AS provider, COALESCE(v.modelName,m.modelName) AS modelName
        FROM messages m LEFT JOIN message_variants v ON v.chatId=m.chatId
            AND v.messageTimestamp=m.timestamp AND v.variantIndex=m.selectedVariantIndex
        WHERE m.chatId=:chatId AND m.sender='ai' AND m.timestamp<:before
        AND (TRIM(COALESCE(NULLIF(TRIM(v.roleName),''),m.roleName))=:roleName OR (:orDefault AND (
            TRIM(COALESCE(NULLIF(TRIM(v.roleName),''),m.roleName))='' OR
            TRIM(COALESCE(NULLIF(TRIM(v.roleName),''),m.roleName))='operit' COLLATE NOCASE)))
        AND m.displayMode NOT IN ('HIDDEN_PLACEHOLDER','COLLABORATION_EVENT','COLLABORATION_TASK')
        AND TRIM(COALESCE(v.modelName,m.modelName))!=''
        ORDER BY m.timestamp DESC LIMIT :limit
    """)
    abstract suspend fun replyModelsBefore(chatId: String, roleName: String, orDefault: Boolean, before: Long, limit: Int): List<ReplyModelRow>

    /** How many bytes of text reading the [limit] rows before [before] loads: each row and its shown variant. */
    @Query("""
        SELECT COALESCE(SUM(COALESCE(LENGTH(CAST(m.content AS BLOB)), 0) + COALESCE(
            (SELECT LENGTH(CAST(v.content AS BLOB)) FROM message_variants v WHERE v.chatId=m.chatId
                AND v.messageTimestamp=m.timestamp AND v.variantIndex=m.selectedVariantIndex), 0)), 0)
        FROM (SELECT chatId, timestamp, selectedVariantIndex, content FROM messages
            WHERE chatId=:chatId AND timestamp<:before ORDER BY timestamp DESC LIMIT :limit) m
    """)
    abstract suspend fun contentBytesBefore(chatId: String, before: Long, limit: Int): Long

    /** Which of [chatIds] have any message at all (a task run that never reached the model has none). */
    @Query("SELECT DISTINCT chatId FROM messages WHERE chatId IN (:chatIds)")
    abstract suspend fun chatsWithMessages(chatIds: List<String>): List<String>

    /** When the next row after [timestamp] in [chatId] was written, or null when it is the last. */
    @Query("SELECT MIN(timestamp) FROM messages WHERE chatId=:chatId AND timestamp>:timestamp")
    abstract suspend fun nextMessageAt(chatId: String, timestamp: Long): Long?

    /** The reply that receives tool cards from [source], before the next user row. */
    @Query("""
        SELECT MAX(timestamp) FROM messages WHERE chatId=:chatId AND sender IN ('ai','orbit_wake_task_card')
        AND displayMode NOT IN ('HIDDEN_PLACEHOLDER','COLLABORATION_EVENT','COLLABORATION_TASK')
        AND timestamp>=:source AND timestamp<=COALESCE(
            (SELECT MIN(timestamp) FROM messages WHERE chatId=:chatId AND sender='user' AND timestamp>:source
                AND displayMode NOT IN ('COLLABORATION_EVENT','COLLABORATION_TASK')
                AND NOT (displayMode IN ('NORMAL','RECALLED') AND sentAt=0 AND completedAt>0)),
            9223372036854775807)
    """)
    abstract suspend fun orbitCardHost(chatId: String, source: Long): Long?

    /** Only possible card sources within the given part of the user turn containing [through]. */
    @Query("""
        SELECT m.timestamp, v.variantIndex AS variantIndex, m.sender='orbit_wake_task_card' AS wakeCard FROM messages m
        LEFT JOIN message_variants v ON v.chatId=m.chatId AND v.messageTimestamp=m.timestamp
            AND v.variantIndex=m.selectedVariantIndex AND m.selectedVariantIndex!=0
        WHERE m.chatId=:chatId AND m.sender IN ('ai','orbit_wake_task_card')
        AND m.displayMode NOT IN ('HIDDEN_PLACEHOLDER','COLLABORATION_EVENT','COLLABORATION_TASK')
        AND m.timestamp BETWEEN MAX(:from,COALESCE(
            (SELECT MAX(timestamp) FROM messages WHERE chatId=:chatId AND sender='user' AND timestamp<=:through
                AND displayMode NOT IN ('COLLABORATION_EVENT','COLLABORATION_TASK')
                AND NOT (displayMode IN ('NORMAL','RECALLED') AND sentAt=0 AND completedAt>0)),
            -9223372036854775808)) AND :through
        AND (m.sender='orbit_wake_task_card' OR INSTR(CASE WHEN m.selectedVariantIndex=0 THEN m.content ELSE v.content END,'orbit_card')>0)
        ORDER BY m.timestamp
    """)
    abstract suspend fun orbitCardSources(chatId: String, from: Long, through: Long): List<OrbitCardSourceRow>

    /**
     * The rows before [before] of the reply it is in, newest first, back to the first that quotes a message;
     * none when no row does. Only a row closed by a message slipped into the reply can leave its quote open.
     */
    @Query("""
        SELECT m.timestamp, CASE WHEN m.selectedVariantIndex=0 THEN NULL ELSE m.selectedVariantIndex END AS variantIndex, 0 AS wakeCard
        FROM messages m WHERE m.chatId=:chatId AND m.sender='ai'
        AND m.displayMode NOT IN ('HIDDEN_PLACEHOLDER','COLLABORATION_EVENT','COLLABORATION_TASK')
        AND m.timestamp<:before AND m.timestamp>=(
            SELECT MIN(q.timestamp) FROM messages q
            LEFT JOIN message_variants v ON v.chatId=q.chatId AND v.messageTimestamp=q.timestamp
                AND v.variantIndex=q.selectedVariantIndex AND q.selectedVariantIndex!=0
            WHERE q.chatId=:chatId AND q.sender='ai' AND q.displayMode='ASSISTANT_INTERMEDIATE'
            AND q.timestamp<:before AND q.timestamp>COALESCE(
                (SELECT MAX(timestamp) FROM messages WHERE chatId=:chatId AND sender='user' AND timestamp<:before
                    AND displayMode NOT IN ('COLLABORATION_EVENT','COLLABORATION_TASK')
                    AND NOT (displayMode IN ('NORMAL','RECALLED') AND sentAt=0 AND completedAt>0)),
                -9223372036854775808)
            AND INSTR(CASE WHEN q.selectedVariantIndex=0 THEN q.content ELSE v.content END,'name="orbit_quote"')>0)
        ORDER BY m.timestamp DESC
    """)
    abstract suspend fun orbitQuoteRows(chatId: String, before: Long): List<OrbitCardSourceRow>

    /**
     * When the newest message of [sender] in [chatId] before [before] whose text has [words] was written, of
     * those the chat shows, and of the replies only those before the turn going on. A reply's tool calls and
     * thinking are part of its text here. The text is read without the spaces and marks that OrbitQuoteTools
     * takes out of [words], once it is LIKE [parts], theirs in order: that costs a long text far less.
     */
    @Query("""
        SELECT m.timestamp FROM messages m
        LEFT JOIN message_variants v ON v.chatId=m.chatId AND v.messageTimestamp=m.timestamp
            AND v.variantIndex=m.selectedVariantIndex AND m.selectedVariantIndex!=0
        WHERE m.chatId=:chatId AND m.timestamp<:before AND m.sender=:sender
        AND (m.displayMode='NORMAL' OR (m.sender='ai' AND m.displayMode='ASSISTANT_INTERMEDIATE'))
        AND (m.sender='user' OR m.timestamp<(SELECT MAX(timestamp) FROM messages WHERE chatId=:chatId AND sender='user'
            AND displayMode NOT IN ('COLLABORATION_EVENT','COLLABORATION_TASK')
            AND NOT (displayMode IN ('NORMAL','RECALLED') AND sentAt=0 AND completedAt>0)))
        AND COALESCE(v.content,m.content) LIKE :parts ESCAPE '\'
        AND (:words='' OR INSTR(LOWER(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(
            COALESCE(v.content,m.content),' ',''),CHAR(10),''),CHAR(13),''),CHAR(9),''),CHAR(160),''),CHAR(8239),''),CHAR(12288),''),
            '*',''),'_',''),'`',''),'~','')),LOWER(:words))>0)
        ORDER BY m.timestamp DESC LIMIT 1
    """)
    abstract suspend fun lastSaidAt(chatId: String, sender: String, words: String, parts: String, before: Long): Long?

    @Query("""
        SELECT SUBSTR(CAST(COALESCE(v.content,m.content) AS BLOB),:byteOffset+1,32768)
        FROM messages m JOIN chats c ON c.id=m.chatId
        LEFT JOIN message_variants v ON v.chatId=m.chatId AND v.messageTimestamp=m.timestamp
            AND v.variantIndex=m.selectedVariantIndex
        WHERE m.messageId=:id AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.sender IN ('user','ai')
    """)
    abstract suspend fun readLearningMessageBytes(id: Long, byteOffset: Long): ByteArray?

    /**
     * Whether a learning source message has no text at all (a reply that was cut off or only ended
     * quietly); null when the message is gone. SQLite hands an empty text back as no bytes, which
     * [readLearningMessageBytes] cannot tell apart from a missing message.
     */
    @Query("""
        SELECT COALESCE(LENGTH(COALESCE(v.content,m.content)),0)=0
        FROM messages m JOIN chats c ON c.id=m.chatId
        LEFT JOIN message_variants v ON v.chatId=m.chatId AND v.messageTimestamp=m.timestamp
            AND v.variantIndex=m.selectedVariantIndex
        WHERE m.messageId=:id AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.sender IN ('user','ai')
    """)
    abstract suspend fun learningMessageIsEmpty(id: Long): Boolean?

    @Query("""
        SELECT c.id AS chatId, c.title, c.updatedAt, c.characterCardName AS profile
        FROM chats c WHERE c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND (:profile='' OR c.characterCardName=:profile)
        AND c.updatedAt >= :after AND c.updatedAt <= :before
        AND (:minimumMessageId=0 AND :minimumTimestamp=0 OR EXISTS(SELECT 1 FROM messages m
            WHERE m.chatId=c.id AND m.messageId>=:minimumMessageId AND m.timestamp>=:minimumTimestamp))
        AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
        ORDER BY c.updatedAt DESC, c.id LIMIT :limit OFFSET :offset
    """)
    abstract suspend fun browseRecallSessions(profile: String, after: Long, before: Long, limit: Int, offset: Int,
        scopeMode: Int = 0, scopeIds: String = "", minimumMessageId: Long = 0,
        minimumTimestamp: Long = 0): List<ChatRecallSession>

    @Query("""
        SELECT m.messageId, m.chatId, c.title AS chatTitle, m.sender, m.timestamp,
        SUBSTR(snippet(chat_recall_fts, '[', ']', '…', 0, 40),1,2000) AS excerpt
        FROM chat_recall_fts INNER JOIN messages m ON m.messageId=chat_recall_fts.rowid
        INNER JOIN chats c ON c.id=m.chatId
        WHERE chat_recall_fts MATCH :query AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.messageId>=:minimumMessageId
        AND m.sender IN ('user','ai') AND (:role='' OR m.sender=:role)
        AND (:chatId='' OR c.id=:chatId) AND (:profile='' OR c.characterCardName=:profile)
        AND m.timestamp >= :after AND m.timestamp <= :before
        AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
        ORDER BY LENGTH(offsets(chat_recall_fts)) DESC, m.timestamp DESC, m.messageId DESC LIMIT :limit OFFSET :offset
    """)
    abstract suspend fun searchRecallIndex(query: String, role: String, profile: String, chatId: String,
        after: Long, before: Long, limit: Int, offset: Int,
        scopeMode: Int = 0, scopeIds: String = "", minimumMessageId: Long = 0): List<ChatRecallHit>

    @Query("""
        SELECT m.messageId, m.chatId, c.title AS chatTitle, m.sender, m.timestamp,
        SUBSTR(m.content, MAX(1, INSTR(LOWER(m.content),LOWER(:query))-120),800) AS excerpt
        FROM messages m JOIN chats c ON c.id=m.chatId
        WHERE c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.sender IN ('user','ai') AND (:role='' OR m.sender=:role)
        AND (:chatId='' OR c.id=:chatId) AND (:profile='' OR c.characterCardName=:profile)
        AND m.timestamp >= :after AND m.timestamp <= :before AND INSTR(LOWER(m.content),LOWER(:query))>0
        AND m.messageId>=:minimumMessageId
        AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
        ORDER BY m.timestamp DESC,m.messageId DESC LIMIT :limit OFFSET :offset
    """)
    abstract suspend fun searchRecallLiteral(query: String, role: String, profile: String, chatId: String,
        after: Long, before: Long, limit: Int, offset: Int,
        scopeMode: Int = 0, scopeIds: String = "", minimumMessageId: Long = 0): List<ChatRecallHit>

    @Query("""
        SELECT m.messageId, m.chatId, m.sender, m.timestamp,
        SUBSTR(m.content,1,2000) AS content, LENGTH(m.content) AS totalChars,
        INSTR(m.content,CHAR(0))>0 AS containsNull FROM messages m JOIN chats c ON c.id=m.chatId
        WHERE c.id=:chatId AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.messageId>=:minimumMessageId
        AND m.sender IN ('user','ai') AND (:role='' OR m.sender=:role)
        AND m.timestamp >= :after AND m.timestamp <= :before
        AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
        ORDER BY m.orderIndex,m.timestamp,m.messageId LIMIT :limit OFFSET :offset
    """)
    abstract suspend fun readRecallSession(chatId: String, role: String, after: Long, before: Long,
        limit: Int, offset: Int, scopeMode: Int = 0, scopeIds: String = "", minimumMessageId: Long = 0): List<ChatRecallPart>

    @Query("""
        SELECT m.messageId,m.chatId,m.sender,m.timestamp,
        SUBSTR(m.content,:charOffset+1,:limit) AS content, LENGTH(m.content) AS totalChars,
        INSTR(m.content,CHAR(0))>0 AS containsNull FROM messages m JOIN chats c ON c.id=m.chatId
        WHERE m.messageId=:id AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.sender IN ('user','ai')
        AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
    """)
    abstract suspend fun readRecallMessagePart(id: Long, charOffset: Int, limit: Int,
        scopeMode: Int = 0, scopeIds: String = ""): ChatRecallPart?

    @Query("""
        SELECT SUBSTR(CAST(m.content AS BLOB),:byteOffset+1,32768)
        FROM messages m JOIN chats c ON c.id=m.chatId
        WHERE m.messageId=:id AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL
        AND m.sender IN ('user','ai')
        AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
    """)
    abstract suspend fun readRecallMessageBytes(id: Long, byteOffset: Long,
        scopeMode: Int = 0, scopeIds: String = ""): ByteArray?

    /** Recheck visibility and read the first chunk and its current role in one snapshot. */
    @Query("""
        SELECT m.sender, SUBSTR(CAST(m.content AS BLOB),1,32768) AS bytes
        FROM messages m JOIN chats c ON c.id=m.chatId
        WHERE m.messageId=:id AND m.timestamp>=:minimumTimestamp
        AND c.isHidden=0 AND c.chatKind='NORMAL' AND c.parentChatId IS NULL AND m.sender IN ('user','ai')
        AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
    """)
    abstract suspend fun readRecallHead(id: Long, minimumTimestamp: Long, scopeMode: Int, scopeIds: String): ChatRecallHead?

    /** Bounded projections keep even very large archived tool outputs out of CursorWindow. */
    @Query("""
        SELECT m.messageId, m.chatId, c.title AS chatTitle, m.sender, m.timestamp,
            SUBSTR(m.content, MAX(1, INSTR(LOWER(m.content), LOWER(:query)) - 120), 800) AS excerpt
        FROM messages m INNER JOIN chats c ON c.id = m.chatId
        WHERE c.isHidden = 0 AND c.chatKind = 'NORMAL' AND c.parentChatId IS NULL
            AND m.sender IN ('user', 'ai') AND LENGTH(:query) > 0
            AND INSTR(LOWER(m.content), LOWER(:query)) > 0
            AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
        ORDER BY m.timestamp DESC, m.messageId DESC LIMIT :limit OFFSET :offset
    """)
    abstract suspend fun searchRecallMessages(query: String, limit: Int, offset: Int,
        scopeMode: Int = 0, scopeIds: String = ""): List<ChatRecallHit>

    @Query("""
        SELECT m.messageId, m.chatId, c.title AS chatTitle, m.sender, m.timestamp,
            SUBSTR(m.content, 1, 2000) AS excerpt
        FROM messages a INNER JOIN chats c ON c.id = a.chatId
            INNER JOIN messages m ON m.chatId = a.chatId
        WHERE a.messageId = :anchorMessageId AND c.isHidden = 0
            AND a.messageId>=:minimumMessageId AND m.messageId>=:minimumMessageId
            AND a.timestamp>=:minimumTimestamp AND m.timestamp>=:minimumTimestamp
            AND c.chatKind = 'NORMAL' AND c.parentChatId IS NULL AND m.sender IN ('user', 'ai')
            AND (:scopeMode=0 OR (:scopeMode=1 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')>0) OR (:scopeMode=2 AND INSTR(:scopeIds, ',' || HEX(c.id) || ',')=0))
        ORDER BY ABS(m.orderIndex - a.orderIndex), m.messageId LIMIT :limit
    """)
    abstract suspend fun readRecallContext(anchorMessageId: Long, limit: Int = 11,
        scopeMode: Int = 0, scopeIds: String = "", minimumMessageId: Long = 0,
        minimumTimestamp: Long = 0): List<ChatRecallHit>

    @Query(MESSAGE_CONTENT_ROW_QUERY + " WHERE chatId = :chatId ORDER BY timestamp ASC")
    protected abstract suspend fun queryMessagesForChat(chatId: String): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND timestamp >= :startTimestampInclusive ORDER BY timestamp ASC"
    )
    protected abstract suspend fun queryMessagesForChatFromTimestampAsc(
        chatId: String,
        startTimestampInclusive: Long,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND timestamp >= :startTimestampInclusive" +
            " AND timestamp <= :endTimestampInclusive ORDER BY timestamp ASC"
    )
    protected abstract suspend fun queryMessagesForChatWindowAsc(
        chatId: String,
        startTimestampInclusive: Long,
        endTimestampInclusive: Long,
    ): List<MessageContentRow>

    @Query(MESSAGE_CONTENT_ROW_QUERY + " WHERE chatId = :chatId ORDER BY timestamp ASC LIMIT :limit")
    protected abstract suspend fun queryMessagesForChatAsc(
        chatId: String,
        limit: Int,
    ): List<MessageContentRow>

    @Query(MESSAGE_CONTENT_ROW_QUERY + " WHERE chatId = :chatId ORDER BY timestamp DESC LIMIT :limit")
    protected abstract suspend fun queryMessagesForChatDesc(
        chatId: String,
        limit: Int,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId ORDER BY timestamp ASC LIMIT :limit OFFSET :offset"
    )
    protected abstract suspend fun queryMessagesForChatAscRange(
        chatId: String,
        offset: Int,
        limit: Int,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId ORDER BY timestamp DESC LIMIT :limit OFFSET :offset"
    )
    protected abstract suspend fun queryMessagesForChatDescRange(
        chatId: String,
        offset: Int,
        limit: Int,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND timestamp > :afterTimestampExclusive" +
            " ORDER BY timestamp ASC LIMIT :limit"
    )
    protected abstract suspend fun queryMessagesForChatAfterTimestampExclusiveAsc(
        chatId: String,
        afterTimestampExclusive: Long,
        limit: Int,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId" +
            " AND (:afterTimestampExclusive IS NULL OR timestamp > :afterTimestampExclusive)" +
            " AND (:beforeTimestampExclusive IS NULL OR timestamp < :beforeTimestampExclusive)" +
            " AND (:upToTimestampInclusive IS NULL OR timestamp <= :upToTimestampInclusive)" +
            " ORDER BY timestamp ASC"
    )
    protected abstract suspend fun queryMessagesForChatInRangeAsc(
        chatId: String,
        afterTimestampExclusive: Long?,
        beforeTimestampExclusive: Long?,
        upToTimestampInclusive: Long?,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND timestamp <= :maxTimestamp" +
            " ORDER BY timestamp DESC LIMIT :limit"
    )
    protected abstract suspend fun queryMessagesForChatBeforeTimestampDesc(
        chatId: String,
        maxTimestamp: Long,
        limit: Int,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND timestamp < :beforeTimestampExclusive" +
            " ORDER BY timestamp DESC LIMIT :limit"
    )
    protected abstract suspend fun queryMessagesForChatBeforeTimestampExclusiveDesc(
        chatId: String,
        beforeTimestampExclusive: Long,
        limit: Int,
    ): List<MessageContentRow>

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND timestamp = :timestamp LIMIT 1"
    )
    protected abstract suspend fun queryMessageByTimestamp(
        chatId: String,
        timestamp: Long,
    ): MessageContentRow?

    @Query(MESSAGE_CONTENT_ROW_QUERY + " WHERE chatId = :chatId AND timestamp IN (:timestamps) ORDER BY timestamp ASC")
    protected abstract suspend fun queryMessagesByTimestamps(
        chatId: String,
        timestamps: List<Long>,
    ): List<MessageContentRow>

    @Transaction
    open suspend fun getMessagesByTimestamps(chatId: String, timestamps: List<Long>): List<MessageEntity> =
        materializeMessages(queryMessagesByTimestamps(chatId, timestamps))

    @Query(
        MESSAGE_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId" +
            " AND timestamp BETWEEN :afterTimestamp AND :cutoff" +
            " AND (timestamp > :afterTimestamp OR (timestamp = :afterTimestamp AND messageId > :afterMessageId))" +
            " ORDER BY timestamp ASC, messageId ASC LIMIT :limit"
    )
    protected abstract suspend fun queryMessagesForChatPageAsc(
        chatId: String,
        afterTimestamp: Long,
        afterMessageId: Long,
        limit: Int,
        cutoff: Long,
    ): List<MessageContentRow>

    /**
     * One page of a chat, oldest first, strictly after the row at ([afterTimestamp], [afterMessageId]).
     * The message id breaks timestamp ties, so paging never skips or repeats a row.
     */
    @Transaction
    open suspend fun getMessagesForChatPageAsc(
        chatId: String,
        afterTimestamp: Long,
        afterMessageId: Long,
        limit: Int,
        cutoff: Long = Long.MAX_VALUE,
    ): List<MessageEntity> =
        materializeMessages(queryMessagesForChatPageAsc(chatId, afterTimestamp, afterMessageId, limit, cutoff))

    @Query(
        "SELECT m.messageId, m.timestamp, m.sender, m.roleName, m.displayMode, m.selectedVariantIndex," +
            " (SELECT v.roleName FROM message_variants v WHERE v.chatId = m.chatId" +
            " AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex LIMIT 1)" +
            " AS selectedVariantRoleName" +
            " FROM messages m WHERE m.chatId = :chatId ORDER BY m.timestamp ASC, m.messageId ASC"
    )
    abstract suspend fun getMessageRolesForChat(chatId: String): List<MessageRoleRow>

    @Query(
        "SELECT m.messageId, m.timestamp, m.sender, m.roleName, m.displayMode, m.selectedVariantIndex," +
            " (SELECT v.roleName FROM message_variants v WHERE v.chatId = m.chatId" +
            " AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex LIMIT 1)" +
            " AS selectedVariantRoleName" +
            " FROM messages m WHERE m.chatId = :chatId AND m.timestamp = :timestamp ORDER BY m.messageId ASC"
    )
    abstract suspend fun getMessageRolesAt(chatId: String, timestamp: Long): List<MessageRoleRow>

    @Query(MESSAGE_CONTENT_ROW_QUERY + " WHERE messageId IN (:messageIds)")
    protected abstract suspend fun queryMessagesByIds(messageIds: List<Long>): List<MessageContentRow>

    /** The messages with [messageIds], each with its whole text however long, in no set order. */
    @Transaction
    open suspend fun getMessagesByIds(messageIds: List<Long>): List<MessageEntity> =
        if (messageIds.isEmpty()) emptyList() else materializeMessages(queryMessagesByIds(messageIds))

    @Query(
        "SELECT SUBSTR(CAST(content AS BLOB), :startByte, :byteCount)" +
            " FROM messages WHERE messageId = :messageId"
    )
    protected abstract suspend fun queryMessageContentChunk(
        messageId: Long,
        startByte: Long,
        byteCount: Int,
    ): ByteArray?

    @Query(
        MESSAGE_VARIANT_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId ORDER BY messageTimestamp ASC, variantIndex ASC"
    )
    protected abstract suspend fun queryVariantsForChat(chatId: String): List<MessageVariantContentRow>

    @Query(
        MESSAGE_VARIANT_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND messageTimestamp BETWEEN :afterTimestamp AND :cutoff" +
            " AND (messageTimestamp > :afterTimestamp OR variantIndex > :afterIndex)" +
            " ORDER BY messageTimestamp, variantIndex LIMIT :limit"
    )
    protected abstract suspend fun queryVariantPage(chatId: String, afterTimestamp: Long,
        afterIndex: Int, cutoff: Long, limit: Int): List<MessageVariantContentRow>

    @Query(
        MESSAGE_VARIANT_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND messageTimestamp IN (:messageTimestamps)" +
            " ORDER BY messageTimestamp ASC, variantIndex ASC"
    )
    protected abstract suspend fun queryVariantsForMessages(
        chatId: String,
        messageTimestamps: List<Long>,
    ): List<MessageVariantContentRow>

    @Query(
        MESSAGE_VARIANT_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND messageTimestamp = :messageTimestamp" +
            " ORDER BY variantIndex ASC"
    )
    protected abstract suspend fun queryVariantsForMessage(
        chatId: String,
        messageTimestamp: Long,
    ): List<MessageVariantContentRow>

    @Query(
        MESSAGE_VARIANT_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND messageTimestamp IN (:messageTimestamps)" +
            " AND variantIndex = (SELECT m.selectedVariantIndex FROM messages m" +
            " WHERE m.chatId = message_variants.chatId AND m.timestamp = message_variants.messageTimestamp LIMIT 1)"
    )
    protected abstract suspend fun querySelectedVariantsForMessages(
        chatId: String,
        messageTimestamps: List<Long>,
    ): List<MessageVariantContentRow>

    /** Only the variant each of these messages shows, not every saved variant. */
    @Transaction
    open suspend fun getSelectedVariantsForMessages(
        chatId: String,
        messageTimestamps: List<Long>,
    ): List<MessageVariantEntity> =
        messageTimestamps.distinct().chunked(900).flatMap { timestamps ->
            materializeVariants(querySelectedVariantsForMessages(chatId, timestamps))
        }

    @Query(
        "SELECT messageTimestamp, COUNT(*) AS variantCount FROM message_variants" +
            " WHERE chatId = :chatId AND messageTimestamp IN (:messageTimestamps)" +
            " GROUP BY messageTimestamp"
    )
    protected abstract suspend fun queryVariantCountsForMessages(
        chatId: String,
        messageTimestamps: List<Long>,
    ): List<MessageVariantCountRow>

    /** How many saved variants each of these messages has, without reading any variant's text. */
    open suspend fun getVariantCountsForMessages(
        chatId: String,
        messageTimestamps: List<Long>,
    ): Map<Long, Int> =
        messageTimestamps.distinct().chunked(900).flatMap { timestamps ->
            queryVariantCountsForMessages(chatId, timestamps)
        }.associate { row -> row.messageTimestamp to row.variantCount }

    @Query(
        MESSAGE_VARIANT_CONTENT_ROW_QUERY +
            " WHERE chatId = :chatId AND messageTimestamp = :messageTimestamp" +
            " AND variantIndex = :variantIndex LIMIT 1"
    )
    protected abstract suspend fun queryVariantForMessage(
        chatId: String,
        messageTimestamp: Long,
        variantIndex: Int,
    ): MessageVariantContentRow?

    @Query(
        "SELECT SUBSTR(CAST(content AS BLOB), :startByte, :byteCount)" +
            " FROM message_variants WHERE variantId = :variantId"
    )
    protected abstract suspend fun queryMessageVariantContentChunk(
        variantId: Long,
        startByte: Long,
        byteCount: Int,
    ): ByteArray?

    @Transaction
    open suspend fun getMessagesForChat(chatId: String): List<MessageEntity> =
        materializeMessages(queryMessagesForChat(chatId))

    @Transaction
    open suspend fun getMessagesForChatFromTimestampAsc(
        chatId: String,
        startTimestampInclusive: Long,
    ): List<MessageEntity> =
        materializeMessages(queryMessagesForChatFromTimestampAsc(chatId, startTimestampInclusive))

    @Transaction
    open suspend fun getMessagesForChatWindowAsc(
        chatId: String,
        startTimestampInclusive: Long,
        endTimestampInclusive: Long,
    ): List<MessageEntity> =
        materializeMessages(
            queryMessagesForChatWindowAsc(chatId, startTimestampInclusive, endTimestampInclusive)
        )

    @Transaction
    open suspend fun getMessagesForChatAsc(chatId: String, limit: Int): List<MessageEntity> =
        materializeMessages(queryMessagesForChatAsc(chatId, limit))

    @Transaction
    open suspend fun getMessagesForChatDesc(chatId: String, limit: Int): List<MessageEntity> =
        materializeMessages(queryMessagesForChatDesc(chatId, limit))

    @Transaction
    open suspend fun getMessagesForChatAscRange(
        chatId: String,
        offset: Int,
        limit: Int,
    ): List<MessageEntity> = materializeMessages(queryMessagesForChatAscRange(chatId, offset, limit))

    @Transaction
    open suspend fun getMessagesForChatDescRange(
        chatId: String,
        offset: Int,
        limit: Int,
    ): List<MessageEntity> = materializeMessages(queryMessagesForChatDescRange(chatId, offset, limit))

    @Transaction
    open suspend fun getMessagesForChatAfterTimestampExclusiveAsc(
        chatId: String,
        afterTimestampExclusive: Long,
        limit: Int,
    ): List<MessageEntity> =
        materializeMessages(
            queryMessagesForChatAfterTimestampExclusiveAsc(chatId, afterTimestampExclusive, limit)
        )

    @Transaction
    open suspend fun getMessagesForChatInRangeAsc(
        chatId: String,
        afterTimestampExclusive: Long?,
        beforeTimestampExclusive: Long?,
        upToTimestampInclusive: Long?,
    ): List<MessageEntity> =
        materializeMessages(
            queryMessagesForChatInRangeAsc(
                chatId,
                afterTimestampExclusive,
                beforeTimestampExclusive,
                upToTimestampInclusive,
            )
        )

    @Transaction
    open suspend fun getMessagesForChatBeforeTimestampDesc(
        chatId: String,
        maxTimestamp: Long,
        limit: Int,
    ): List<MessageEntity> =
        materializeMessages(queryMessagesForChatBeforeTimestampDesc(chatId, maxTimestamp, limit))

    @Transaction
    open suspend fun getMessagesForChatBeforeTimestampExclusiveDesc(
        chatId: String,
        beforeTimestampExclusive: Long,
        limit: Int,
    ): List<MessageEntity> =
        materializeMessages(
            queryMessagesForChatBeforeTimestampExclusiveDesc(chatId, beforeTimestampExclusive, limit)
        )

    @Transaction
    open suspend fun getMessageByTimestamp(chatId: String, timestamp: Long): MessageEntity? =
        queryMessageByTimestamp(chatId, timestamp)?.let { materializeMessage(it) }

    /** Runs [work], of this and other DAOs, as one transaction. */
    @Transaction
    open suspend fun inTransaction(work: suspend () -> Unit) = work()

    @Transaction
    open suspend fun replaceUserMessageIfCurrent(
        chatId: String,
        timestamp: Long,
        originalContent: String,
        expectedTail: TailMark?,
        admit: suspend () -> Boolean,
        requireTyped: Boolean = false,
        replaceTail: suspend () -> Unit,
    ): Boolean {
        val source = queryMessageByTimestamp(chatId, timestamp) ?: return false
        if (requireTyped && source.message.displayMode != "NORMAL") return false
        if (source.message.sender != "user" || materializeMessage(source).content != originalContent) return false
        // A message written after the user confirmed the edit must not be deleted with the old tail.
        if (expectedTail != null && getTailMark(chatId, timestamp) != expectedTail) return false
        // Last, after every read: a stop that came while they ran still keeps the old history.
        if (!admit()) return false
        replaceTail()
        return true
    }

    /**
     * How many rows start at [timestamp], the newest one, how many other versions they have and
     * which ones are selected: enough to notice a later message, version or version switch.
     * The selection is a weighted sum, so moving a selection between two rows also changes it.
     * It starts from the versions table, so only rows that have versions are looked up for it.
     */
    data class TailMark(
        val rowCount: Int,
        val lastTimestamp: Long?,
        val variantCount: Int = 0,
        val selectionSum: Long = 0,
    )

    @Query(
        "SELECT COUNT(*) AS rowCount, MAX(timestamp) AS lastTimestamp, " +
            "(SELECT COUNT(*) FROM message_variants v WHERE v.chatId = :chatId AND v.messageTimestamp >= :timestamp) " +
            "AS variantCount, " +
            "COALESCE((SELECT SUM(m.selectedVariantIndex * ((m.timestamp % 1000003) + 1)) FROM " +
            "(SELECT DISTINCT messageTimestamp AS ts FROM message_variants " +
            "WHERE chatId = :chatId AND messageTimestamp >= :timestamp) v " +
            "CROSS JOIN messages m WHERE m.chatId = :chatId AND m.timestamp = v.ts), 0) AS selectionSum " +
            "FROM messages WHERE chatId = :chatId AND timestamp >= :timestamp"
    )
    abstract suspend fun getTailMark(chatId: String, timestamp: Long): TailMark

    /** Where a stored message sits, without its text: what saving a newer copy of it needs. */
    data class MessageSlot(
        val messageId: Long, val orderIndex: Int, val contentEmpty: Boolean,
        /** The user took it back: no copy of it from before may be saved over the note. */
        val recalled: Boolean,
    )

    @Query(
        "SELECT messageId, orderIndex, (content IS NULL OR content = '') AS contentEmpty, " +
            "(displayMode = 'RECALLED') AS recalled FROM messages " +
            "WHERE chatId = :chatId AND timestamp = :timestamp LIMIT 1"
    )
    abstract suspend fun getMessageSlotByTimestamp(chatId: String, timestamp: Long): MessageSlot?

    @Transaction
    open suspend fun getVariantsForChat(chatId: String): List<MessageVariantEntity> =
        materializeVariants(queryVariantsForChat(chatId))

    @Transaction
    open suspend fun getVariantPage(chatId: String, afterTimestamp: Long,
        afterIndex: Int, cutoff: Long, limit: Int): List<MessageVariantEntity> =
        materializeVariants(queryVariantPage(chatId, afterTimestamp, afterIndex, cutoff, limit))

    @Transaction
    open suspend fun getVariantsForMessages(
        chatId: String,
        messageTimestamps: List<Long>,
    ): List<MessageVariantEntity> {
        // Leave room for chatId under SQLite's oldest supported 999-variable limit.
        // Sorting distinct timestamps preserves the original query's global ordering.
        return messageTimestamps.distinct().sorted().chunked(900).flatMap { timestamps ->
            materializeVariants(queryVariantsForMessages(chatId, timestamps))
        }
    }

    @Transaction
    open suspend fun getVariantsForMessage(
        chatId: String,
        messageTimestamp: Long,
    ): List<MessageVariantEntity> =
        materializeVariants(queryVariantsForMessage(chatId, messageTimestamp))

    @Transaction
    open suspend fun getVariantForMessage(
        chatId: String,
        messageTimestamp: Long,
        variantIndex: Int,
    ): MessageVariantEntity? =
        queryVariantForMessage(chatId, messageTimestamp, variantIndex)?.let {
            materializeVariant(it)
        }

    private suspend fun materializeMessages(rows: List<MessageContentRow>): List<MessageEntity> =
        rows.map { materializeMessage(it) }

    private suspend fun materializeMessage(row: MessageContentRow): MessageEntity {
        val messageId = row.message.messageId
        val content = materializeUtf8Content(
            initialChunk = row.contentChunkBytes,
            contentByteCount = row.contentByteCount,
            missingMessage = "Message disappeared while reading content: messageId=$messageId",
            truncatedMessage = "Message content ended before its recorded length: messageId=$messageId",
        ) { startByte ->
            queryMessageContentChunk(messageId, startByte, CONTENT_CHUNK_BYTE_COUNT)
        }
        return row.message.copy(content = content)
    }

    private suspend fun materializeVariants(
        rows: List<MessageVariantContentRow>
    ): List<MessageVariantEntity> = rows.map { materializeVariant(it) }

    private suspend fun materializeVariant(row: MessageVariantContentRow): MessageVariantEntity {
        val variantId = row.variant.variantId
        val content = materializeUtf8Content(
            initialChunk = row.contentChunkBytes,
            contentByteCount = row.contentByteCount,
            missingMessage = "Message variant disappeared while reading content: variantId=$variantId",
            truncatedMessage = "Message variant content ended before its recorded length: variantId=$variantId",
        ) { startByte ->
            queryMessageVariantContentChunk(variantId, startByte, CONTENT_CHUNK_BYTE_COUNT)
        }
        return row.variant.copy(content = content)
    }

    private suspend fun materializeUtf8Content(
        initialChunk: ByteArray,
        contentByteCount: Long,
        missingMessage: String,
        truncatedMessage: String,
        readChunk: suspend (startByte: Long) -> ByteArray?,
    ): String {
        if (contentByteCount <= initialChunk.size.toLong()) {
            return initialChunk.toString(Charsets.UTF_8)
        }

        check(contentByteCount <= Int.MAX_VALUE) { truncatedMessage }
        val content = ByteArray(contentByteCount.toInt())
        initialChunk.copyInto(content)
        var position = initialChunk.size
        while (position < content.size) {
            val chunk = checkNotNull(readChunk(position.toLong() + 1)) { missingMessage }
            check(chunk.isNotEmpty() && chunk.size <= content.size - position) { truncatedMessage }
            chunk.copyInto(content, position)
            position += chunk.size
        }
        return content.toString(Charsets.UTF_8)
    }
}
