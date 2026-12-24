package com.ai.assistance.operit.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.ai.assistance.operit.data.model.SubagentRunEntity
import kotlinx.coroutines.flow.Flow

// List and card queries never need the serialized agent configuration kept for restoring a run.
private const val SELECT_SUMMARY =
    "SELECT id, parentChatId, childChatId, parentToolCallId, agentProfileId, title, status, " +
        "createdAt, startedAt, completedAt, error, NULL AS agentConfigSnapshot, modelConfigIdSnapshot, " +
        "modelIndexSnapshot, toolInvocationCount, externalOwnerType, externalOwnerId, modelRoundCount, archivedAt " +
        "FROM subagent_runs "
private const val SUMMARIES_BY_PARENT =
    SELECT_SUMMARY + "WHERE parentChatId = :parentChatId ORDER BY createdAt ASC, id ASC"
// The agents sent from some chats and from the background task runs but :skippedRuns, nested ones
// included. Permission reviews and the runs other features own (reading, memory) are not among them.
// The skipped chats are one text, their ids joined by commas: older SQLite takes 999 values at most.
private const val AGENT_TREE = """
    WITH RECURSIVE agents(chatId) AS (
        SELECT childChatId FROM subagent_runs
            WHERE (parentChatId IN (:chatIds)
                OR (parentChatId GLOB 'orbit-task-*' AND INSTR(:skippedRuns, parentChatId) = 0))
            AND (externalOwnerType IS NULL OR externalOwnerType = :ownerType) AND agentProfileId != :reviewerId
        UNION
        SELECT r.childChatId FROM subagent_runs r JOIN agents ON r.parentChatId = agents.chatId
            WHERE (r.externalOwnerType IS NULL OR r.externalOwnerType = :ownerType) AND r.agentProfileId != :reviewerId
    ) """
private const val IS_LIVE = "status IN ('CREATED', 'QUEUED', 'RUNNING')"

data class SubagentRunIdentifiers(val id: String, val parentToolCallId: String?)

data class SubagentRunCounts(val total: Int, val live: Int)

@Dao
interface SubagentRunDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(run: SubagentRunEntity)

    @Update
    suspend fun update(run: SubagentRunEntity)

    @Query("SELECT * FROM subagent_runs WHERE id = :taskId")
    suspend fun getById(taskId: String): SubagentRunEntity?

    @Query("SELECT * FROM subagent_runs WHERE id = :taskId")
    fun observeById(taskId: String): Flow<SubagentRunEntity?>

    @Query("SELECT id, parentToolCallId FROM subagent_runs")
    suspend fun getAllIdentifiers(): List<SubagentRunIdentifiers>

    @Query("SELECT * FROM subagent_runs WHERE childChatId = :childChatId")
    suspend fun getByChildChatId(childChatId: String): SubagentRunEntity?

    @Query("SELECT * FROM subagent_runs WHERE childChatId = :childChatId")
    fun observeByChildChatId(childChatId: String): Flow<SubagentRunEntity?>

    @Query(SELECT_SUMMARY + "WHERE childChatId = :childChatId")
    suspend fun getSummaryByChildChatId(childChatId: String): SubagentRunEntity?

    @Query(SELECT_SUMMARY + "WHERE id = :taskId")
    suspend fun getSummaryById(taskId: String): SubagentRunEntity?

    @Query(SELECT_SUMMARY + "WHERE id = :taskId")
    fun observeSummaryById(taskId: String): Flow<SubagentRunEntity?>

    @Query(
        SELECT_SUMMARY +
            "WHERE parentChatId = :parentChatId AND parentToolCallId = :callId " +
            "AND agentProfileId != :excludedAgentProfileId " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1"
    )
    fun observeSummaryByParentToolCallId(
        parentChatId: String,
        callId: String,
        excludedAgentProfileId: String,
    ): Flow<SubagentRunEntity?>

    @Query(
        "SELECT * FROM subagent_runs WHERE parentChatId = :parentChatId " +
            "ORDER BY createdAt ASC, id ASC"
    )
    fun observeByParentChatId(parentChatId: String): Flow<List<SubagentRunEntity>>

    @Query(
        "SELECT * FROM subagent_runs WHERE parentChatId = :parentChatId " +
            "ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getByParentChatId(parentChatId: String): List<SubagentRunEntity>

    @Query(SUMMARIES_BY_PARENT)
    fun observeSummariesByParentChatId(parentChatId: String): Flow<List<SubagentRunEntity>>

    @Query(SUMMARIES_BY_PARENT)
    suspend fun getSummariesByParentChatId(parentChatId: String): List<SubagentRunEntity>

    /** A worker may outlive its parent turn. Walk up from active workers, including nested ones. */
    @Query("""
        WITH RECURSIVE owners(chatId) AS (
            SELECT parentChatId FROM subagent_runs WHERE status IN ('CREATED', 'QUEUED', 'RUNNING')
            UNION
            SELECT r.parentChatId FROM subagent_runs r JOIN owners ON r.childChatId = owners.chatId
        )
        SELECT EXISTS(SELECT 1 FROM owners WHERE chatId = :chatId)
    """)
    suspend fun hasActiveDescendant(chatId: String): Boolean

    @Query(SELECT_SUMMARY + "WHERE status IN (:statuses) ORDER BY createdAt ASC, id ASC")
    suspend fun getSummariesByStatuses(statuses: List<String>): List<SubagentRunEntity>

    /** The chats of the background task runs that sent agents. */
    @Query("SELECT DISTINCT parentChatId FROM subagent_runs WHERE parentChatId GLOB 'orbit-task-*'")
    suspend fun getTaskRunChatIds(): List<String>

    /** The agents of the tree: working ones first, then the latest to end. */
    @Query(
        AGENT_TREE + SELECT_SUMMARY + "WHERE childChatId IN (SELECT chatId FROM agents) " +
            "ORDER BY $IS_LIVE DESC, COALESCE(completedAt, startedAt, createdAt) DESC, createdAt DESC, id DESC LIMIT :limit"
    )
    suspend fun getAgentTree(chatIds: List<String>, skippedRuns: String, ownerType: String, reviewerId: String,
        limit: Int): List<SubagentRunEntity>

    /** How many agents [getAgentTree] finds without a limit, and how many of them still work. */
    @Query(
        AGENT_TREE + "SELECT COUNT(*) AS total, COALESCE(SUM($IS_LIVE), 0) AS live FROM subagent_runs " +
            "WHERE childChatId IN (SELECT chatId FROM agents)"
    )
    suspend fun countAgentTree(chatIds: List<String>, skippedRuns: String, ownerType: String,
        reviewerId: String): SubagentRunCounts

    @Query("SELECT childChatId FROM subagent_runs WHERE parentChatId = :parentChatId")
    suspend fun getChildChatIds(parentChatId: String): List<String>

    @Query("SELECT COUNT(*) FROM subagent_runs WHERE parentChatId = :parentChatId")
    suspend fun countByParentChatId(parentChatId: String): Int

    @Query(
        """
        UPDATE subagent_runs
        SET toolInvocationCount = toolInvocationCount + 1
        WHERE childChatId = :childChatId
        """
    )
    suspend fun incrementToolInvocationCountByChildChatId(childChatId: String): Int

    @Query(
        """
        UPDATE subagent_runs
        SET modelRoundCount = modelRoundCount + 1
        WHERE childChatId = :childChatId
        """
    )
    suspend fun incrementModelRoundCountByChildChatId(childChatId: String): Int

    @Query(
        "SELECT * FROM subagent_runs WHERE externalOwnerType = :ownerType " +
            "AND externalOwnerId = :ownerId ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getByExternalOwner(ownerType: String, ownerId: String): List<SubagentRunEntity>

    @Query(
        "SELECT * FROM subagent_runs WHERE externalOwnerType = :ownerType " +
            "ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getByExternalOwnerType(ownerType: String): List<SubagentRunEntity>

    @Query(
        SELECT_SUMMARY + "WHERE externalOwnerType = :ownerType AND status IN (:statuses) " +
            "ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getSummariesByExternalOwnerTypeAndStatuses(
        ownerType: String,
        statuses: List<String>,
    ): List<SubagentRunEntity>

    @Query(
        """
        UPDATE subagent_runs
        SET externalOwnerType = NULL, externalOwnerId = NULL
        WHERE externalOwnerType = :ownerType AND externalOwnerId = :ownerId
        """
    )
    suspend fun clearExternalOwner(ownerType: String, ownerId: String): Int

    @Query("UPDATE subagent_runs SET archivedAt = :archivedAt WHERE id = :taskId")
    suspend fun updateArchivedAt(taskId: String, archivedAt: Long?): Int

    @Query(
        """
        UPDATE subagent_runs
        SET status = :status,
            startedAt = COALESCE(:startedAt, startedAt),
            completedAt = :completedAt,
            error = :error
        WHERE id = :taskId AND status IN (:allowedFromStatuses)
        """
    )
    suspend fun updateStatus(
        taskId: String,
        allowedFromStatuses: List<String>,
        status: String,
        startedAt: Long? = null,
        completedAt: Long? = null,
        error: String? = null,
    ): Int

    @Query(
        """
        UPDATE subagent_runs
        SET status = :interruptedStatus,
            completedAt = :completedAt,
            error = :error
        WHERE status IN (:incompleteStatuses) AND createdAt <= :createdBeforeOrAt
        """
    )
    suspend fun markIncompleteAsInterrupted(
        incompleteStatuses: List<String>,
        createdBeforeOrAt: Long,
        interruptedStatus: String,
        completedAt: Long,
        error: String,
    ): Int

    @Query("DELETE FROM subagent_runs WHERE id = :taskId")
    suspend fun deleteById(taskId: String): Int
}
