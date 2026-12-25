package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.dao.OrbitAgentRow
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitSideChat
import com.ai.assistance.operit.ui.features.orbit.OrbitSubagents.Filter
import com.ai.assistance.operit.ui.features.orbit.OrbitSubagents.Kind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** What the agents page leaves of the list for a kind and a search. */
class OrbitAgentFilterTest {
    private val context = mock<Context>().also {
        whenever(it.getString(R.string.orbit_agents_background_task)).thenReturn("后台任务")
        whenever(it.getString(R.string.orbit_chats_main)).thenReturn("主聊天")
        whenever(it.getString(eq(R.string.orbit_agents_from_task), any())).thenAnswer { call -> "后台任务「${call.arguments[1]}」" }
        whenever(it.getString(eq(R.string.orbit_dev_chats_from), any())).thenAnswer { call -> "来自「${call.arguments[1]}」" }
    }
    private val orbit = OrbitProfile("orbit", "", "main", "Orbit", sideChats = listOf(OrbitSideChat("side", "交易", 1)))

    private fun row(id: String, top: String, topTitle: String?, status: String, title: String = "v2 /root/$id",
        owner: String? = "/root/$id", task: String = "") = OrbitAgentRow(id, "chat-$id", top, topTitle, title,
        if (owner == null) null else "v2", owner, status, status == "RUNNING", 1, 1, task, 1)

    private val rows = listOf(
        row("read_issue", "main", "whatever it is stored as", "RUNNING"),
        row("patrol", "side", "旧名字", "COMPLETED"),
        row("helper", "orbit-task-1", "动态更新", "FAILED"),
        row("run", "orbit-task-1", "动态更新", "WAITING_USER", title = "动态更新", owner = null, task = "t1"),
        row("run2", "orbit-task-2", "动态更新", "COMPLETED", title = "动态更新", owner = null, task = "t1"),
    )

    private fun left(kind: Kind, words: String = "") =
        OrbitSubagents.matching(context, orbit, rows, Filter(kind, words)).map { it.id }

    @Test
    fun aKindLeavesOnlyItsOwn() {
        assertEquals(listOf("read_issue"), left(Kind.WORKING))
        assertEquals(listOf("helper", "run"), left(Kind.UNFINISHED))
    }

    /** The words are looked for in the names the rows show: the worded one, the chat's present one, the task's. */
    @Test
    fun aSearchFindsTheNamesTheRowsShow() {
        assertEquals(listOf("read_issue"), left(Kind.ALL, "read ISSUE"))
        assertEquals(listOf("read_issue"), left(Kind.ALL, "主聊天"))
        assertEquals(listOf("patrol"), left(Kind.ALL, "交易"))
        assertEquals(emptyList<String>(), left(Kind.ALL, "旧名字"))
        // The words around a name are none of it.
        assertEquals(emptyList<String>(), left(Kind.ALL, "来自"))
        assertEquals(listOf("helper", "run", "run2"), left(Kind.ALL, "动态"))
        assertEquals(listOf("helper", "run"), left(Kind.UNFINISHED, "动态"))
    }

    @Test
    fun aRowSaysWhereItCameFrom() {
        assertEquals(listOf("来自「主聊天」", "来自「交易」", "后台任务「动态更新」", "后台任务", "后台任务"),
            rows.map { OrbitSubagents.sourceOf(context, orbit, it) })
    }
}
