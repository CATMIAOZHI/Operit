package com.ai.assistance.operit.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.ai.assistance.operit.data.model.ChatMessageLocatorPreview
import com.ai.assistance.operit.data.model.MessageEntity

data class OrbitForkSource(
    val timestamp: Long,
    val sender: String,
    val displayMode: String,
    val selectedVariantIndex: Int,
)

data class ReplyCostRow(
    val provider: String,
    val modelName: String,
    val inputTokens: Int,
    val cachedInputTokens: Int,
    val outputTokens: Int,
    val hasText: Boolean,
    val missingVariant: Boolean = false,
)

/** 消息DAO接口，定义对消息表的数据访问方法 */
@Dao
interface MessageDao {
    @Query("""
        SELECT COALESCE((SELECT instr(CASE WHEN m.selectedVariantIndex = 0 THEN m.content ELSE v.content END, :marker) > 0
            FROM messages m LEFT JOIN message_variants v ON v.chatId = m.chatId
                AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
            WHERE m.chatId = :chatId AND m.sender = 'user' ORDER BY m.timestamp, m.messageId LIMIT 1), 0)
        AND EXISTS (SELECT 1 FROM chats WHERE id = :chatId)
        AND NOT EXISTS (SELECT 1 FROM messages WHERE chatId = :chatId AND sender = 'summary')
        AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.chatId = :chatId AND m.selectedVariantIndex != 0
            AND NOT EXISTS (SELECT 1 FROM message_variants v WHERE v.chatId = m.chatId
                AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex))
    """)
    suspend fun hasIntactReviewPrompt(chatId: String, marker: String): Boolean

    @Query("""
        SELECT COALESCE(v.provider, m.provider) AS provider, COALESCE(v.modelName, m.modelName) AS modelName,
            COALESCE(v.inputTokens, m.inputTokens) AS inputTokens, COALESCE(v.cachedInputTokens, m.cachedInputTokens) AS cachedInputTokens,
            COALESCE(v.outputTokens, m.outputTokens) AS outputTokens,
            CASE WHEN COALESCE(v.inputTokens, m.inputTokens) <= 0 AND COALESCE(v.outputTokens, m.outputTokens) <= 0
                THEN trim(COALESCE(v.content, m.content), :whitespace) != '' ELSE 0 END AS hasText,
            (m.selectedVariantIndex != 0 AND v.variantId IS NULL) AS missingVariant
        FROM messages m LEFT JOIN message_variants v ON m.selectedVariantIndex != 0 AND v.chatId = m.chatId
            AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.sender = 'ai' ORDER BY m.timestamp, m.messageId
    """)
    suspend fun getReplyCosts(chatId: String, whitespace: String): List<ReplyCostRow>

    @Query("SELECT sender FROM messages WHERE chatId = :chatId AND timestamp = :timestamp LIMIT 1")
    suspend fun getMessageSender(chatId: String, timestamp: Long): String?

    /** Select source identities before reading any potentially large body or unused variants. */
    @Query("""
        SELECT timestamp, sender, displayMode, selectedVariantIndex FROM messages
        WHERE chatId = :chatId AND timestamp <= :cutoff AND
            ((sender IN ('user','ai') AND displayMode='NORMAL')
                OR (sender='ai' AND displayMode='ASSISTANT_INTERMEDIATE'))
        ORDER BY timestamp DESC LIMIT :limit
    """)
    suspend fun getOrbitForkSources(chatId: String, cutoff: Long, limit: Int): List<OrbitForkSource>

    @Query("""
        SELECT m.timestamp, m.sender, m.displayMode,
            COALESCE(v.sentAt, m.sentAt) AS sentAt,
            COALESCE(v.completedAt, m.completedAt) AS completedAt,
            COALESCE(v.waitDurationMs, m.waitDurationMs) AS waitDurationMs,
            COALESCE(v.outputDurationMs, m.outputDurationMs) AS outputDurationMs
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId ORDER BY m.timestamp ASC, m.messageId ASC
    """)
    suspend fun getProcessMetadata(chatId: String): List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>

    /** The newest [limit] rows of [getProcessMetadata], newest first. */
    @Query("""
        SELECT m.timestamp, m.sender, m.displayMode,
            COALESCE(v.sentAt, m.sentAt) AS sentAt,
            COALESCE(v.completedAt, m.completedAt) AS completedAt,
            COALESCE(v.waitDurationMs, m.waitDurationMs) AS waitDurationMs,
            COALESCE(v.outputDurationMs, m.outputDurationMs) AS outputDurationMs
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId ORDER BY m.timestamp DESC, m.messageId DESC LIMIT :limit
    """)
    suspend fun getRecentProcessMetadata(chatId: String, limit: Int): List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>

    /** The time of the newest user message whose shown version was sent at [sentAt]. */
    @Query("""
        SELECT m.timestamp
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.sender = 'user' AND COALESCE(v.sentAt, m.sentAt) = :sentAt
        ORDER BY m.timestamp DESC, m.messageId DESC LIMIT 1
    """)
    suspend fun getLatestUserTimestampSentAt(chatId: String, sentAt: Long): Long?

    /** A hidden wake or a tool delivery must never be replayed as the owner's request. */
    @Query("""
        SELECT CASE WHEN displayMode = 'NORMAL' THEN timestamp END FROM messages
        WHERE chatId = :chatId AND sender = 'user'
            AND displayMode NOT IN ('COLLABORATION_EVENT', 'COLLABORATION_TASK')
        ORDER BY timestamp DESC LIMIT 1
    """)
    suspend fun latestReplayableQuestion(chatId: String): Long?

    @Query("""
        SELECT timestamp FROM messages WHERE chatId = :chatId AND
            (sender = 'ai' OR (sender = 'user' AND displayMode NOT IN ('COLLABORATION_EVENT', 'COLLABORATION_TASK')))
        ORDER BY timestamp DESC LIMIT 1
    """)
    suspend fun latestTurnRow(chatId: String): Long?

    /** The rows of [getProcessMetadata] from [since] on, oldest first. */
    @Query("""
        SELECT m.timestamp, m.sender, m.displayMode,
            COALESCE(v.sentAt, m.sentAt) AS sentAt,
            COALESCE(v.completedAt, m.completedAt) AS completedAt,
            COALESCE(v.waitDurationMs, m.waitDurationMs) AS waitDurationMs,
            COALESCE(v.outputDurationMs, m.outputDurationMs) AS outputDurationMs
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.timestamp >= :since ORDER BY m.timestamp ASC, m.messageId ASC
    """)
    suspend fun getProcessMetadataFrom(chatId: String, since: Long): List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>

    /** The rows of [getProcessMetadata] from [since] to [until], both included, oldest first. */
    @Query("""
        SELECT m.timestamp, m.sender, m.displayMode,
            COALESCE(v.sentAt, m.sentAt) AS sentAt,
            COALESCE(v.completedAt, m.completedAt) AS completedAt,
            COALESCE(v.waitDurationMs, m.waitDurationMs) AS waitDurationMs,
            COALESCE(v.outputDurationMs, m.outputDurationMs) AS outputDurationMs
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.timestamp >= :since AND m.timestamp <= :until ORDER BY m.timestamp ASC, m.messageId ASC
    """)
    suspend fun getProcessMetadataBetween(chatId: String, since: Long, until: Long): List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>

    /** The model behind the latest reply in [chatId] that names one. */
    @Query("""
        SELECT COALESCE(v.provider, m.provider) AS provider, COALESCE(v.modelName, m.modelName) AS modelName
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.sender = 'ai' AND COALESCE(v.modelName, m.modelName) != ''
        ORDER BY m.timestamp DESC, m.messageId DESC LIMIT 1
    """)
    suspend fun getLatestReplyModel(chatId: String): com.ai.assistance.operit.data.model.ChatReplyModel?

    /** The newest [limit] rows of [getProcessMetadata] said before [before], newest first. */
    @Query("""
        SELECT m.timestamp, m.sender, m.displayMode,
            COALESCE(v.sentAt, m.sentAt) AS sentAt,
            COALESCE(v.completedAt, m.completedAt) AS completedAt,
            COALESCE(v.waitDurationMs, m.waitDurationMs) AS waitDurationMs,
            COALESCE(v.outputDurationMs, m.outputDurationMs) AS outputDurationMs
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.timestamp < :before ORDER BY m.timestamp DESC, m.messageId DESC LIMIT :limit
    """)
    suspend fun getProcessMetadataBefore(chatId: String, before: Long, limit: Int): List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>

    /** The oldest [limit] rows of [getProcessMetadata] said after [after], oldest first. */
    @Query("""
        SELECT m.timestamp, m.sender, m.displayMode,
            COALESCE(v.sentAt, m.sentAt) AS sentAt,
            COALESCE(v.completedAt, m.completedAt) AS completedAt,
            COALESCE(v.waitDurationMs, m.waitDurationMs) AS waitDurationMs,
            COALESCE(v.outputDurationMs, m.outputDurationMs) AS outputDurationMs
        FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.timestamp > :after ORDER BY m.timestamp ASC, m.messageId ASC LIMIT :limit
    """)
    suspend fun getProcessMetadataAfter(chatId: String, after: Long, limit: Int): List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>

    /**
     * Replies in which the assistant called tools or thought first; both are stored as markup
     * (`<tool…>`, `<think…>`). A text search also finds quoted markup, so callers check the body.
     */
    @Query("""
        SELECT timestamp FROM messages
        WHERE chatId = :chatId AND sender = 'ai' AND displayMode = 'NORMAL'
            AND (instr(content, '<tool') > 0 OR instr(content, '<think') > 0)
        ORDER BY timestamp ASC
    """)
    suspend fun getWorkReplyTimestamps(chatId: String): List<Long>

    /** When the user next wrote in [chatId] after [afterTimestamp] (not a hidden notice); null if not yet. */
    @Query("""
        SELECT timestamp FROM messages
        WHERE chatId = :chatId AND sender = 'user' AND displayMode = 'NORMAL' AND timestamp > :afterTimestamp
        ORDER BY timestamp ASC LIMIT 1
    """)
    suspend fun getNextTypedUserTimestamp(chatId: String, afterTimestamp: Long): Long?

    /**
     * Of [timestamps], the assistant rows (final or intermediate) whose shown version may hold a
     * tool call: the selected variant when there is one, the row itself otherwise. Only the given
     * rows are searched. A text search also finds quoted markup, so callers check the body.
     */
    @Query("""
        SELECT m.timestamp FROM messages m LEFT JOIN message_variants v
          ON m.selectedVariantIndex > 0 AND v.chatId = m.chatId
          AND v.messageTimestamp = m.timestamp AND v.variantIndex = m.selectedVariantIndex
        WHERE m.chatId = :chatId AND m.timestamp IN (:timestamps) AND m.sender = 'ai'
          AND instr(COALESCE(v.content, m.content), '<tool') > 0
    """)
    suspend fun getToolReplyTimestamps(chatId: String, timestamps: List<Long>): List<Long>

    /** Repair repeated persistence of sealed AI segments; differing content or metadata survives. */
    @Query("""
        WITH candidates AS (
            SELECT timestamp FROM messages
            WHERE chatId = :chatId AND sender = 'ai' AND displayMode = 'ASSISTANT_INTERMEDIATE'
            GROUP BY timestamp HAVING COUNT(*) > 1
        )
        DELETE FROM messages
        WHERE chatId = :chatId AND sender = 'ai' AND displayMode = 'ASSISTANT_INTERMEDIATE'
          AND timestamp IN (SELECT timestamp FROM candidates)
          AND messageId NOT IN (
            SELECT MIN(messageId) FROM messages
            WHERE chatId = :chatId AND sender = 'ai' AND displayMode = 'ASSISTANT_INTERMEDIATE'
              AND timestamp IN (SELECT timestamp FROM candidates)
            GROUP BY chatId, sender, content, timestamp, roleName, selectedVariantIndex,
                provider, modelName, inputTokens, outputTokens, cachedInputTokens,
                sentAt, outputDurationMs, waitDurationMs, completedAt, displayMode, isFavorite
          )
    """)
    suspend fun deleteExactDuplicateIntermediateMessages(chatId: String): Int

    /** 获取消息总数 */
    @Query("SELECT COUNT(*) FROM messages")
    suspend fun getTotalMessageCount(): Int

    @Query("SELECT COUNT(*) FROM messages WHERE chatId = :chatId AND sender = :sender")
    suspend fun countMessagesBySender(chatId: String, sender: String): Int

    @Query(
        "SELECT COUNT(*) FROM messages WHERE chatId = :chatId AND (:upToTimestampInclusive IS NULL OR timestamp <= :upToTimestampInclusive)"
    )
    suspend fun countMessagesForChatUpToTimestamp(
        chatId: String,
        upToTimestampInclusive: Long?,
    ): Int

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId LIMIT 1)")
    suspend fun existsAnyMessage(chatId: String): Boolean

    /** The chat's newest message time, found at the end of its time index. */
    @Query("SELECT MAX(timestamp) FROM messages WHERE chatId = :chatId")
    suspend fun newestTimestamp(chatId: String): Long?

    @Query("SELECT MAX(timestamp) FROM messages WHERE chatId = :chatId")
    fun observeNewestTimestamp(chatId: String): kotlinx.coroutines.flow.Flow<Long?>

    @Query(
        """
        SELECT
            NULL AS messageIndex,
            timestamp AS timestamp,
            sender AS sender,
            CASE
                WHEN sender = 'user' AND displayMode = 'HIDDEN_PLACEHOLDER' THEN ''
                ELSE SUBSTR(content, 1, :previewCharCount)
            END AS previewContent,
            CASE
                WHEN sender = 'user' AND displayMode = 'HIDDEN_PLACEHOLDER' THEN 0
                ELSE LENGTH(content)
            END AS contentLength,
            displayMode AS displayMode,
            isFavorite AS isFavorite
        FROM messages
        WHERE chatId = :chatId
        ORDER BY timestamp ASC
        """
    )
    suspend fun getLocatorPreviewsForChatUnranked(
        chatId: String,
        previewCharCount: Int,
    ): List<ChatMessageLocatorPreview>

    /**
     * Every message's preview with its place in the chat: how many messages come before it in time
     * (rows sharing a time share a place). Counted in one pass over the time-ordered rows; asking
     * SQLite to count the earlier rows for each row grew with the square of the chat's length.
     */
    suspend fun getLocatorPreviewsForChat(
        chatId: String,
        previewCharCount: Int,
    ): List<ChatMessageLocatorPreview> {
        val rows = getLocatorPreviewsForChatUnranked(chatId, previewCharCount)
        var place = 0
        var placeTime = Long.MIN_VALUE
        return rows.mapIndexed { index, row ->
            if (index == 0 || row.timestamp != placeTime) {
                place = index
                placeTime = row.timestamp
            }
            row.copy(messageIndex = place)
        }
    }

    @Query(
        """
        SELECT
            (
                SELECT COUNT(*)
                FROM messages AS earlier
                WHERE earlier.chatId = messages.chatId
                    AND earlier.timestamp < messages.timestamp
            ) AS messageIndex,
            timestamp AS timestamp,
            sender AS sender,
            SUBSTR(
                content,
                MAX(1, INSTR(LOWER(content), LOWER(:query)) - (:previewCharCount / 2)),
                :previewCharCount
            ) AS previewContent,
            LENGTH(content) AS contentLength,
            displayMode AS displayMode,
            isFavorite AS isFavorite
        FROM messages
        WHERE chatId = :chatId
            AND NOT (sender = 'user' AND displayMode = 'HIDDEN_PLACEHOLDER')
            AND INSTR(LOWER(content), LOWER(:query)) > 0
        ORDER BY timestamp ASC
        """
    )
    suspend fun searchLocatorPreviewsForChat(
        chatId: String,
        query: String,
        previewCharCount: Int,
    ): List<ChatMessageLocatorPreview>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND timestamp < :beforeTimestampExclusive LIMIT 1)"
    )
    suspend fun existsMessagesBeforeTimestamp(
        chatId: String,
        beforeTimestampExclusive: Long,
    ): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND timestamp > :afterTimestampExclusive LIMIT 1)"
    )
    suspend fun existsMessagesAfterTimestamp(
        chatId: String,
        afterTimestampExclusive: Long,
    ): Boolean

    @Query(
        "SELECT timestamp FROM messages WHERE chatId = :chatId AND sender = 'summary' ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLatestSummaryTimestamp(chatId: String): Long?

    @Query(
        "SELECT timestamp FROM messages WHERE chatId = :chatId AND sender = 'summary' AND timestamp < :beforeTimestampExclusive ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLatestSummaryTimestampBefore(
        chatId: String,
        beforeTimestampExclusive: Long,
    ): Long?

    @Query(
        "SELECT timestamp FROM messages WHERE chatId = :chatId AND sender = 'summary' AND timestamp <= :upToTimestampInclusive ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLatestSummaryTimestampUpTo(
        chatId: String,
        upToTimestampInclusive: Long,
    ): Long?

    /** Whether the user wrote something in [chatId]; what they took back is as never written. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND sender = 'user' AND displayMode != 'RECALLED' LIMIT 1)"
    )
    suspend fun existsUserMessage(chatId: String): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND sender = 'user' AND displayMode != 'RECALLED' AND timestamp < :beforeTimestamp LIMIT 1)"
    )
    suspend fun existsUserMessageBefore(chatId: String, beforeTimestamp: Long): Boolean

    /** True when the user wrote a visible message in [chatId] after [afterTimestamp]. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM messages WHERE chatId = :chatId AND sender = 'user' AND displayMode = 'NORMAL' AND timestamp > :afterTimestamp LIMIT 1)"
    )
    suspend fun existsUserMessageAfter(chatId: String, afterTimestamp: Long): Boolean

    @Query("SELECT chatId AS chatId, COUNT(*) AS count FROM messages GROUP BY chatId")
    suspend fun getMessageCountsByChatId(): List<ChatMessageCount>

    /** 插入单条消息并返回消息ID */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: MessageEntity): Long

    /** 批量插入消息 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessages(messages: List<MessageEntity>)

    @Query(
        """
        INSERT INTO messages (
            chatId,
            sender,
            content,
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
            isFavorite
        )
        SELECT
            :targetChatId,
            sender,
            content,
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
            isFavorite
        FROM messages
        WHERE chatId = :sourceChatId
            AND (:upToTimestampInclusive IS NULL OR timestamp <= :upToTimestampInclusive)
        """
    )
    suspend fun copyMessagesToChat(
        sourceChatId: String,
        targetChatId: String,
        upToTimestampInclusive: Long?,
    )

    /** 更新消息内容 */
    @Query("UPDATE messages SET content = :content WHERE messageId = :messageId")
    suspend fun updateMessageContent(messageId: Long, content: String)

    /** 更新整条消息 */
    @Update
    suspend fun updateMessage(message: MessageEntity)

    /** 获取指定聊天中最大的序号 */
    @Query("SELECT MAX(orderIndex) FROM messages WHERE chatId = :chatId")
    suspend fun getMaxOrderIndex(chatId: String): Int?

    /** 删除指定聊天的所有消息 */
    @Query("DELETE FROM messages WHERE chatId = :chatId")
    suspend fun deleteAllMessagesForChat(chatId: String)

    /** 删除指定聊天中从某个时间戳开始的所有消息 */
    @Query("DELETE FROM messages WHERE chatId = :chatId AND timestamp >= :timestamp")
    suspend fun deleteMessagesFrom(chatId: String, timestamp: Long)

    @Query("DELETE FROM messages WHERE chatId = :chatId AND timestamp = :timestamp")
    suspend fun deleteMessageByTimestamp(chatId: String, timestamp: Long)

    @Query(
        "UPDATE messages SET selectedVariantIndex = :selectedVariantIndex WHERE chatId = :chatId AND timestamp = :timestamp"
    )
    suspend fun updateSelectedVariantIndex(
        chatId: String,
        timestamp: Long,
        selectedVariantIndex: Int,
    )

    @Query(
        "UPDATE messages SET isFavorite = :isFavorite WHERE chatId = :chatId AND timestamp = :timestamp"
    )
    suspend fun updateMessageFavorite(
        chatId: String,
        timestamp: Long,
        isFavorite: Boolean,
    )

    /** 查找包含特定关键词的聊天ID列表（不重复） */
    @Query("""
        SELECT c.id FROM chats c WHERE c.chatKind != 'SUBAGENT' AND c.isHidden = 0
          AND EXISTS (SELECT 1 FROM messages m WHERE m.chatId = c.id
            AND m.content LIKE '%' || :query || '%' ESCAPE '\' COLLATE NOCASE)
    """)
    suspend fun searchChatIdsByContent(query: String): List<String>

    /** 批量重命名消息中的角色名 */
    @Query("UPDATE messages SET roleName = :newName WHERE roleName = :oldName")
    suspend fun renameRoleName(oldName: String, newName: String): Int
}
