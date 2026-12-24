package com.ai.assistance.operit.data.dao

import android.content.Context
import androidx.room.Room
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.stats.JdbcSQLiteDriver
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class SubagentRunDaoTest {
    @get:Rule val folder = TemporaryFolder()

    private fun database(name: String): AppDatabase {
        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.packageName).thenReturn("com.ai.assistance.operit")
        whenever(context.filesDir).thenReturn(folder.root)
        whenever(context.getDatabasePath(any())).thenAnswer { File(folder.root, it.getArgument<String>(0)) }
        return Room.databaseBuilder(context, AppDatabase::class.java, name)
            .setDriver(JdbcSQLiteDriver()).allowMainThreadQueries().build()
    }

    @Test
    fun theAgentListHoldsTheWholeTreeWorkingOnesFirstThenTheLatestToEnd() = runBlocking {
        val db = database("agents")
        try {
            val dao = db.subagentRunDao()
            fun run(id: String, parent: String, status: String, created: Long, ended: Long? = null, owner: String? = "v2",
                profile: String = "worker") = SubagentRunEntity(id = id, parentChatId = parent, childChatId = "chat-$id",
                agentProfileId = profile, title = id, status = status, createdAt = created, completedAt = ended,
                externalOwnerType = owner, agentConfigSnapshot = "profile")
            val runs = listOf(
                run("old", "main", "COMPLETED", 1, 90),
                run("new", "side", "FAILED", 2, 20, owner = null),
                // Under another agent, and under a background run.
                run("nested", "chat-old", "CANCELLED", 3, 50),
                run("task", "orbit-task-1", "RUNNING", 4),
                run("queued", "main", "QUEUED", 5),
                // Not Orbit's agents: a permission review, another feature's run, another chat's agent.
                run("review", "main", "COMPLETED", 6, 99, profile = "reviewer"),
                run("reading", "main", "RUNNING", 7, owner = "reading"),
                run("other", "elsewhere", "RUNNING", 8),
                // A background run of an Orbit that is not the one shown.
                run("foreign", "orbit-task-2", "RUNNING", 9),
            )
            runs.flatMap { listOf(it.parentChatId, it.childChatId) }.distinct().forEach {
                db.chatDao().insertChat(ChatEntity(id = it, title = it))
            }
            runs.forEach { dao.insert(it) }
            val chats = listOf("main", "side")

            val skipped = "orbit-task-0,orbit-task-2"
            assertEquals(setOf("orbit-task-1", "orbit-task-2"), dao.getTaskRunChatIds().toSet())
            val all = dao.getAgentTree(chats, skipped, "v2", "reviewer", 50)
            assertEquals(listOf("queued", "task", "old", "nested", "new"), all.map { it.id })
            assertEquals(listOf(null), all.map { it.agentConfigSnapshot }.distinct())
            assertEquals(listOf("queued", "task", "old"), dao.getAgentTree(chats, skipped, "v2", "reviewer", 3).map { it.id })
            assertEquals(SubagentRunCounts(total = 5, live = 2), dao.countAgentTree(chats, skipped, "v2", "reviewer"))
            // With no other Orbit nothing is skipped.
            assertEquals(SubagentRunCounts(total = 2, live = 2), dao.countAgentTree(listOf("empty"), "", "v2", "reviewer"))
        } finally {
            db.close()
        }
    }

    @Test
    fun summariesPreserveMetadataAndOrderWhileFullReadsKeepTheProfile() = runBlocking {
        val db = database("summaries")
        try {
            val first = SubagentRunEntity(
                id = "a", parentChatId = "parent", childChatId = "one", parentToolCallId = "call",
                agentProfileId = "worker", title = "First", status = "FAILED", createdAt = 1,
                startedAt = 2, completedAt = 3, error = "error", agentConfigSnapshot = "profile".repeat(2048),
                modelConfigIdSnapshot = "model", modelIndexSnapshot = 2, toolInvocationCount = 4,
                externalOwnerType = "owner", externalOwnerId = "owner-id", modelRoundCount = 5, archivedAt = 4,
            )
            val second = first.copy(id = "b", childChatId = "two", title = "Second", status = "RUNNING")
            val other = second.copy(id = "c", parentChatId = "other", childChatId = "three", externalOwnerType = null)
            val reviewer = second.copy(id = "d", childChatId = "four", agentProfileId = "reviewer")
            val dao = db.subagentRunDao()
            val allRuns = listOf(reviewer, other, second, first)
            allRuns.flatMap { listOf(it.parentChatId, it.childChatId) }.distinct().forEach {
                db.chatDao().insertChat(ChatEntity(id = it, title = it))
            }
            allRuns.forEach { dao.insert(it) }

            val parent = listOf(first, second, reviewer)
            fun summary(run: SubagentRunEntity) = run.copy(agentConfigSnapshot = null)
            assertEquals(parent.map(::summary), dao.getSummariesByParentChatId("parent"))
            assertEquals(parent.map(::summary), dao.observeSummariesByParentChatId("parent").first())
            assertEquals(summary(second), dao.observeSummaryByParentToolCallId("parent", "call", "reviewer").first())
            assertEquals(summary(first), dao.getSummaryById(first.id))
            assertEquals(summary(second), dao.observeSummaryById(second.id).first())
            assertEquals(summary(first), dao.getSummaryByChildChatId(first.childChatId))
            assertEquals(listOf(second, other, reviewer).map(::summary), dao.getSummariesByStatuses(listOf("RUNNING")))
            assertEquals(listOf(second, reviewer).map(::summary),
                dao.getSummariesByExternalOwnerTypeAndStatuses("owner", listOf("RUNNING")))
            assertEquals(parent, dao.getByParentChatId("parent"))
            assertEquals(parent, dao.observeByParentChatId("parent").first())
            assertEquals(first, dao.getByChildChatId(first.childChatId))
            assertEquals(allRuns.map { SubagentRunIdentifiers(it.id, it.parentToolCallId) }.toSet(),
                dao.getAllIdentifiers().toSet())
        } finally {
            db.close()
        }
    }
}
