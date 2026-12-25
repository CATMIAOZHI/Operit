package com.ai.assistance.operit.data.dao

import android.content.Context
import androidx.room.Room
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.OrbitRunEntity
import com.ai.assistance.operit.data.model.OrbitTaskChatEntity
import com.ai.assistance.operit.data.model.OrbitTaskEntity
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

            // The background runs themselves: one ended, one that never got to a chat of its own, another Orbit's.
            suspend fun task(id: String, orbit: String) = db.orbitTaskDao().insertTask(OrbitTaskEntity(id = id, orbitId = orbit,
                chatId = "main", title = "Task $id", instruction = "", kind = "ASSIST", source = "", intervalMinutes = 60,
                dailyMinute = 0, notifyPolicy = "CHANGES", state = "ACTIVE", version = 1, nextRunAt = 0, lastFingerprint = "",
                lastObservation = "", createdAt = 1, updatedAt = 1, useSubagent = true))
            suspend fun taskRun(id: String, task: String, chat: String?, state: String, started: Long, ended: Long) {
                db.orbitTaskDao().insertRun(OrbitRunEntity(id = id, eventId = "$id:event", taskId = task, taskVersion = 1,
                    state = state, owner = "", generation = 1, bootId = "", leaseUntilElapsed = 0, leaseUntilWall = 0,
                    sourceText = "", fingerprint = "", hasSource = false, observation = "", error = "", startedAt = started,
                    finishedAt = ended))
                chat?.let { db.orbitTaskDao().insertBinding(OrbitTaskChatEntity(it, id, 1, it)) }
            }
            task("t1", "orbit")
            task("t2", "someone else")
            taskRun("run1", "t1", "orbit-task-1", "COMPLETED", 3, 60)
            taskRun("unchanged", "t1", null, "COMPLETED", 10, 95)
            taskRun("run2", "t2", "orbit-task-2", "RUNNING", 11, 0)

            val skipped = "orbit-task-0,orbit-task-2"
            assertEquals(setOf("orbit-task-1", "orbit-task-2"), dao.getTaskRunChatIds().toSet())
            suspend fun rows(background: Boolean?, limit: Int = 50) =
                dao.getAgentRows(chats, "orbit", skipped, "v2", "reviewer", background, limit)
            suspend fun counts(background: Boolean?) = dao.countAgentRows(chats, "orbit", skipped, "v2", "reviewer", background)
            assertEquals(listOf("queued", "task", "old", "run1", "nested", "new"), rows(null).map { it.id })
            assertEquals(listOf("queued", "task", "old"), rows(null, 3).map { it.id })
            assertEquals(listOf("queued", "task"),
                dao.getAgentRows(chats, "orbit", skipped, "v2", "reviewer", null, 50, liveOnly = true).map { it.id })
            assertEquals(SubagentRunCounts(total = 6, live = 2), counts(null))
            // What a background task did, its own run included, and what the chats sent.
            assertEquals(listOf("task", "run1"), rows(true).map { it.id })
            assertEquals(SubagentRunCounts(total = 2, live = 1), counts(true))
            assertEquals(listOf("queued", "old", "nested", "new"), rows(false).map { it.id })
            assertEquals(SubagentRunCounts(total = 4, live = 1), counts(false))
            // Each row names where its tree began: the task, by the name it has now, or the chat.
            assertEquals(listOf("main", "Task t1", "main", "Task t1", "main", "side"), rows(null).map { it.topTitle })
            assertEquals(listOf("t1"), rows(null).map { it.taskId }.filter { it.isNotEmpty() })
            assertEquals(1, db.orbitTaskDao().countLiveBackgroundRuns("someone else"))
            assertEquals(0, db.orbitTaskDao().countLiveBackgroundRuns("orbit"))
            // With no other Orbit nothing is skipped.
            assertEquals(SubagentRunCounts(total = 2, live = 2),
                dao.countAgentRows(listOf("empty"), "nobody", "", "v2", "reviewer", null))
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
