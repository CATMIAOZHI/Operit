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
private const val IS_LIVE = "status IN ('CREATED', 'QUEUED', 'RUNNING')"
/**
 * The chats of the subagents sent from some chats and from the background task runs but :skippedRuns, nested ones
 * included, each with the chat its tree began in. Permission reviews and the runs other features own (reading,
 * memory) are not among them.
 * The skipped chats are one text, their ids joined by commas: older SQLite takes 999 values at most.
 */
private const val AGENT_TREE = """
    WITH RECURSIVE agents(chatId, topChatId) AS (
        SELECT childChatId, parentChatId FROM subagent_runs
            WHERE (parentChatId IN (:chatIds)
                OR (parentChatId GLOB 'orbit-task-*' AND INSTR(:skippedRuns, parentChatId) = 0))
            AND (externalOwnerType IS NULL OR externalOwnerType = :ownerType) AND agentProfileId != :reviewerId
        UNION
        SELECT r.childChatId, agents.topChatId FROM subagent_runs r JOIN agents ON r.parentChatId = agents.chatId
            WHERE (r.externalOwnerType IS NULL OR r.externalOwnerType = :ownerType) AND r.agentProfileId != :reviewerId
    )"""
/**
 * The rows of the agents page as [OrbitAgentRow] without its topTitle: the agents of [AGENT_TREE], and the background
 * runs themselves, each an agent in a hidden chat of its own (a run that never got to one, like an unchanged check,
 * is none). :background keeps only what a background task did (1) or what the chats sent (0); null keeps both.
 */
private const val AGENT_ROWS = AGENT_TREE + """, listed AS (
        SELECT r.id AS id, r.childChatId AS chatId, a.topChatId AS topChatId, r.title AS title,
            r.externalOwnerType AS ownerType, r.externalOwnerId AS ownerId, r.status AS status, r.$IS_LIVE AS live,
            r.createdAt AS createdAt, COALESCE(r.completedAt, r.startedAt, r.createdAt) AS at, '' AS taskId, 0 AS generation
            FROM agents a JOIN subagent_runs r ON r.childChatId = a.chatId
        UNION ALL
        SELECT r.id, c.chatId, c.chatId, t.title, NULL, NULL, r.state, r.state = 'RUNNING',
            r.startedAt, CASE WHEN r.finishedAt > 0 THEN r.finishedAt ELSE r.startedAt END, r.taskId, r.generation
            FROM orbit_tasks t JOIN orbit_runs r ON r.taskId = t.id
            JOIN orbit_task_chats c ON c.runId = r.id AND c.generation = r.generation AND c.chatId = c.rootChatId
            WHERE t.orbitId = :orbitId
    ), shown AS (
        SELECT * FROM listed WHERE :background IS NULL OR (topChatId GLOB 'orbit-task-*') = :background
    ) """
/** The topTitle of a row of `page`. */
private const val TOP_TITLE =
    "COALESCE((SELECT t.title FROM orbit_task_chats c JOIN orbit_runs r ON r.id = c.runId " +
        "JOIN orbit_tasks t ON t.id = r.taskId WHERE c.chatId = page.topChatId), " +
        "(SELECT title FROM chats WHERE id = page.topChatId)) AS topTitle "

/** One agent of the agents page: a subagent, or a run of a background task, which worked in a hidden chat of its own. */
data class OrbitAgentRow(
    val id: String,
    /** The chat it works in. */
    val chatId: String,
    /** The chat its tree began in: one of Orbit's chats, or a background run's own hidden chat. */
    val topChatId: String,
    /** The name [topChatId] goes by: its task's for a background run, else the chat's own title. */
    val topTitle: String?,
    val title: String,
    val ownerType: String?,
    val ownerId: String?,
    /** A [com.ai.assistance.operit.data.model.SubagentRunStatus], or a background run's state. */
    val status: String,
    val live: Boolean,
    val createdAt: Long,
    /** When it ended, else when it last started. */
    val at: Long,
    /** The task a background run belongs to; empty for a subagent. */
    val taskId: String,
    val generation: Long,
) {
    /** Whether a background task's run is where it began. */
    val fromTask: Boolean get() = topChatId.startsWith("orbit-task-")
}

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

    /**
     * The rows of the agents page: working ones first, then the latest to end; without [runs] only the subagents,
     * with [liveOnly] only those still working.
     */
    @Query(
        AGENT_ROWS + "SELECT page.*, " + TOP_TITLE +
            "FROM (SELECT * FROM shown WHERE (:runs OR taskId = '') AND (live OR NOT :liveOnly) " +
            "ORDER BY live DESC, at DESC, createdAt DESC, id DESC LIMIT :limit) AS page " +
            "ORDER BY live DESC, at DESC, createdAt DESC, id DESC"
    )
    suspend fun getAgentRows(chatIds: List<String>, orbitId: String, skippedRuns: String, ownerType: String, reviewerId: String,
        background: Boolean?, limit: Int, runs: Boolean = true, liveOnly: Boolean = false): List<OrbitAgentRow>

    /** The latest automatic permission reviews of what those chats, background runs and their agents did. */
    @Query(
        AGENT_TREE + "SELECT page.*, " + TOP_TITLE + "FROM (" +
            "SELECT r.id AS id, r.childChatId AS chatId, COALESCE(a.topChatId, r.parentChatId) AS topChatId, r.title AS title, " +
            "r.externalOwnerType AS ownerType, r.externalOwnerId AS ownerId, r.status AS status, r.$IS_LIVE AS live, " +
            "r.createdAt AS createdAt, COALESCE(r.completedAt, r.startedAt, r.createdAt) AS at, '' AS taskId, 0 AS generation " +
            "FROM subagent_runs r LEFT JOIN agents a ON a.chatId = r.parentChatId " +
            "WHERE r.agentProfileId = :reviewerId AND (a.chatId IS NOT NULL OR r.parentChatId IN (:chatIds) " +
            "OR (r.parentChatId GLOB 'orbit-task-*' AND INSTR(:skippedRuns, r.parentChatId) = 0)) " +
            "ORDER BY r.createdAt DESC, r.id DESC LIMIT :limit) AS page ORDER BY createdAt DESC, id DESC"
    )
    suspend fun getReviewRows(chatIds: List<String>, skippedRuns: String, ownerType: String, reviewerId: String,
        limit: Int): List<OrbitAgentRow>

    /** How many rows [getAgentRows] finds without a limit, and how many of them still work. */
    @Query(AGENT_ROWS + "SELECT COUNT(*) AS total, COALESCE(SUM(live), 0) AS live FROM shown")
    suspend fun countAgentRows(chatIds: List<String>, orbitId: String, skippedRuns: String, ownerType: String,
        reviewerId: String, background: Boolean?): SubagentRunCounts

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
