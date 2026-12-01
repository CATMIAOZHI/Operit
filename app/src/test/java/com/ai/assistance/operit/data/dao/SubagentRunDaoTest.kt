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

    @Test
    fun summariesPreserveMetadataAndOrderWhileFullReadsKeepTheProfile() = runBlocking {
        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.packageName).thenReturn("com.ai.assistance.operit")
        whenever(context.filesDir).thenReturn(folder.root)
        whenever(context.getDatabasePath(any())).thenAnswer { File(folder.root, it.getArgument<String>(0)) }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "summaries")
            .setDriver(JdbcSQLiteDriver()).allowMainThreadQueries().build()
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
