package com.ai.assistance.operit.data.repository

import androidx.room.withTransaction
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatKind
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.model.SubagentRunStatus
import java.util.UUID

internal data class ChatBranchCopyResult(
    val branch: ChatEntity,
    val copiedMessageCount: Int,
    val copiedSubagentCount: Int,
    /** Source chat ID to its copy, including the branch itself, for chat-scoped files. */
    val copiedChatIds: Map<String, String> = emptyMap(),
)

internal fun shouldCopyTodosToBranch(upToTimestampInclusive: Long?): Boolean =
    upToTimestampInclusive == null

/**
 * Copies one persisted conversation branch together with the Subagent chats referenced by the
 * copied transcript.
 *
 * Tool call IDs are scoped by parent chat, so they remain unchanged. Chat and run IDs are always
 * regenerated, and persisted task references are rewritten to keep the branch graph independent.
 */
internal class ChatBranchRepository(
    private val database: AppDatabase,
) {
    private val chatDao = database.chatDao()
    private val messageDao = database.messageDao()
    private val messageVariantDao = database.messageVariantDao()
    private val chatContentDao = database.chatContentDao()
    private val subagentRunDao = database.subagentRunDao()
    private val chatTodoDao = database.chatTodoDao()

    suspend fun copyBranch(
        sourceChatId: String,
        branch: ChatEntity,
        upToTimestampInclusive: Long?,
    ): ChatBranchCopyResult =
        database.withTransaction {
            requireNotNull(chatDao.getChatById(sourceChatId)) {
                "Source chat does not exist: $sourceChatId"
            }
            chatDao.insertChat(branch)
            if (shouldCopyTodosToBranch(upToTimestampInclusive)) {
                chatTodoDao.copyForChat(sourceChatId, branch.id)
            }

            val copiedMessageCount =
                messageDao.countMessagesForChatUpToTimestamp(
                    sourceChatId,
                    upToTimestampInclusive,
                )
            if (copiedMessageCount > 0) {
                copyMessagesAndVariants(
                    sourceChatId = sourceChatId,
                    targetChatId = branch.id,
                    upToTimestampInclusive = upToTimestampInclusive,
                )
            }
            val copiedChatIds = linkedMapOf(sourceChatId to branch.id)
            val copiedSubagentCount =
                cloneReferencedSubagentTree(
                    sourceParentChatId = sourceChatId,
                    targetParentChatId = branch.id,
                    upToTimestampInclusive = upToTimestampInclusive,
                    copiedSourceChatIds = mutableSetOf(sourceChatId),
                    copiedChatIds = copiedChatIds,
                )
            chatDao.recalculateLastMessageAt(branch.id)

            ChatBranchCopyResult(
                branch = requireNotNull(chatDao.getChatById(branch.id)),
                copiedMessageCount = copiedMessageCount,
                copiedSubagentCount = copiedSubagentCount,
                copiedChatIds = copiedChatIds,
            )
        }

    private suspend fun cloneReferencedSubagentTree(
        sourceParentChatId: String,
        targetParentChatId: String,
        upToTimestampInclusive: Long?,
        copiedSourceChatIds: MutableSet<String>,
        copiedChatIds: MutableMap<String, String>,
    ): Int {
        val matchedRunIds = findReferencedRunIds(sourceParentChatId, upToTimestampInclusive)
        if (matchedRunIds.isEmpty()) return 0
        var copiedCount = 0
        val taskIdRemap = mutableMapOf<String, String>()
        val childrenToClone = mutableListOf<Pair<String, String>>()
        for (runId in matchedRunIds) {
            val sourceRun = subagentRunDao.getById(runId) ?: continue
            val sourceChild = requireNotNull(chatDao.getChatById(sourceRun.childChatId)) {
                "Subagent child chat does not exist: ${sourceRun.childChatId}"
            }
            if (!copiedSourceChatIds.add(sourceChild.id)) {
                continue
            }

            val childCopy =
                sourceChild.copy(
                    id = UUID.randomUUID().toString(),
                    parentChatId = targetParentChatId,
                    chatKind = ChatKind.SUBAGENT.name,
                )
            chatDao.insertChat(childCopy)
            copiedChatIds[sourceChild.id] = childCopy.id
            copyMessagesAndVariants(
                sourceChatId = sourceChild.id,
                targetChatId = childCopy.id,
                upToTimestampInclusive = null,
            )
            chatDao.recalculateLastMessageAt(childCopy.id)
            val copiedRun =
                sourceRun.copyForBranch(
                    branchTaskId = UUID.randomUUID().toString(),
                    branchParentChatId = targetParentChatId,
                    branchChildChatId = childCopy.id,
                    snapshotAt = System.currentTimeMillis(),
                )
            subagentRunDao.insert(copiedRun)
            taskIdRemap[sourceRun.id] = copiedRun.id
            copiedCount++
            childrenToClone += sourceChild.id to childCopy.id
        }
        for ((sourceChildId, targetChildId) in childrenToClone) {
            copiedCount +=
                cloneReferencedSubagentTree(
                    sourceParentChatId = sourceChildId,
                    targetParentChatId = targetChildId,
                    upToTimestampInclusive = null,
                    copiedSourceChatIds = copiedSourceChatIds,
                    copiedChatIds = copiedChatIds,
                )
        }
        remapCopiedTaskIds(targetParentChatId, taskIdRemap)
        return copiedCount
    }

    private suspend fun findReferencedRunIds(chatId: String, cutoff: Long?): List<String> {
        val runs = subagentRunDao.getSummariesByParentChatId(chatId)
        val remaining = runs.mapNotNullTo(mutableSetOf()) { it.parentToolCallId?.takeIf(String::isNotBlank) }
        if (remaining.isEmpty()) return emptyList()
        val matched = mutableSetOf<String>()
        fun scan(content: String) {
            for (id in persistedToolCallIds(content)) {
                if (remaining.remove(id)) matched.add(id)
                if (remaining.isEmpty()) break
            }
        }
        visitPages(chatId, cutoff ?: Long.MAX_VALUE, remaining::isEmpty, { scan(it.content) }, { scan(it.content) })
        return runs.mapNotNull { run -> run.id.takeIf { run.parentToolCallId in matched } }
    }

    private suspend fun visitPages(
        chatId: String,
        cutoff: Long,
        done: () -> Boolean,
        onMessage: suspend (MessageEntity) -> Unit,
        onVariant: suspend (MessageVariantEntity) -> Unit,
    ) {
        var time = Long.MIN_VALUE
        var id = Long.MIN_VALUE
        val pageSize = 8
        while (!done()) {
            val page = chatContentDao.getMessagesForChatPageAsc(chatId, time, id, pageSize, cutoff)
            for (row in page) {
                onMessage(row)
                if (done()) return
            }
            if (page.size < pageSize) break
            time = page.last().timestamp
            id = page.last().messageId
        }
        time = Long.MIN_VALUE
        var index = Int.MIN_VALUE
        while (!done()) {
            val page = chatContentDao.getVariantPage(chatId, time, index, cutoff, pageSize)
            for (row in page) {
                onVariant(row)
                if (done()) return
            }
            if (page.size < pageSize) break
            time = page.last().messageTimestamp
            index = page.last().variantIndex
        }
    }

    private suspend fun remapCopiedTaskIds(
        targetChatId: String,
        taskIdRemap: Map<String, String>,
    ) {
        if (taskIdRemap.isEmpty()) return
        visitPages(targetChatId, Long.MAX_VALUE, { false }, { message ->
            val content = remapPersistedTaskIds(message.content, taskIdRemap)
            if (content != message.content) {
                messageDao.updateMessage(message.copy(content = content))
            }
        }, { variant ->
            val content = remapPersistedTaskIds(variant.content, taskIdRemap)
            if (content != variant.content) {
                messageVariantDao.updateVariant(variant.copy(content = content))
            }
        })
    }

    private suspend fun copyMessagesAndVariants(
        sourceChatId: String,
        targetChatId: String,
        upToTimestampInclusive: Long?,
    ) {
        messageDao.copyMessagesToChat(
            sourceChatId = sourceChatId,
            targetChatId = targetChatId,
            upToTimestampInclusive = upToTimestampInclusive,
        )
        messageVariantDao.copyVariantsToChat(
            sourceChatId = sourceChatId,
            targetChatId = targetChatId,
            upToTimestampInclusive = upToTimestampInclusive,
        )
    }
}

private val ACTIVE_SUBAGENT_RUN_STATUS_NAMES =
    setOf(
        SubagentRunStatus.CREATED.name,
        SubagentRunStatus.QUEUED.name,
        SubagentRunStatus.RUNNING.name,
    )

internal fun SubagentRunEntity.copyForBranch(
    branchTaskId: String,
    branchParentChatId: String,
    branchChildChatId: String,
    snapshotAt: Long,
): SubagentRunEntity {
    val activeSnapshot = status in ACTIVE_SUBAGENT_RUN_STATUS_NAMES
    return copy(
        id = branchTaskId,
        parentChatId = branchParentChatId,
        childChatId = branchChildChatId,
        status = if (activeSnapshot) SubagentRunStatus.INTERRUPTED.name else status,
        completedAt = if (activeSnapshot) snapshotAt else completedAt,
        error = if (activeSnapshot) SubagentInterruption.CHAT_BRANCH else error,
    )
}

private val persistedToolCallIdAttribute =
    Regex(
        """\bcall_id\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )

internal fun persistedToolCallIds(content: String): Sequence<String> =
    persistedToolCallIdAttribute.findAll(content).map { it.groupValues[1] }.filter(String::isNotBlank)

internal fun remapPersistedTaskIds(
    content: String,
    taskIdRemap: Map<String, String>,
): String =
    taskIdRemap.entries.fold(content) { current, (oldTaskId, newTaskId) ->
        val escapedTaskId = Regex.escape(oldTaskId)
        val taskResultRemapped =
            Regex(
                """(<task\b[^>]*\bid\s*=\s*["'])$escapedTaskId(["'])""",
                RegexOption.IGNORE_CASE,
            ).replace(current) { match ->
                match.groupValues[1] + newTaskId + match.groupValues[2]
            }
        Regex(
            """(<param\s+name\s*=\s*["']task_id["']\s*>\s*)$escapedTaskId(\s*</param\s*>)""",
            RegexOption.IGNORE_CASE,
        ).replace(taskResultRemapped) { match ->
            match.groupValues[1] + newTaskId + match.groupValues[2]
        }
    }
