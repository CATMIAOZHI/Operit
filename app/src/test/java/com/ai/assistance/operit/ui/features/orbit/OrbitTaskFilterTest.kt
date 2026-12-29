package com.ai.assistance.operit.ui.features.orbit

import com.ai.assistance.operit.data.model.OrbitTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a search leaves of the tasks page's list. */
class OrbitTaskFilterTest {
    private fun task(id: String, title: String, instruction: String = "", source: String = "", chat: String = "main") =
        OrbitTaskEntity(id, "orbit", chat, title, instruction, "ASSIST", source, 60, 0, "ALWAYS", "ACTIVE",
            1, 0, "", "", 0, 0)

    private val groups = listOf(
        TaskGroup.ACTIVE to listOf(
            task("stocks", "Check positions", "Write the result into the daily report", chat = "side"),
            task("page", "看新闻", source = "https://example.com/News"),
            task("sms", "快递", source = "sms:"),
        ),
        TaskGroup.FINISHED to listOf(task("old", "Old report")),
        TaskGroup.SYSTEM to listOf(task("feed", "动态更新", "Report news with orbit_feed")),
    )

    private fun search(query: String) = searchTasks(groups, query, { if (it == "side") "交易" else null })

    private fun left(query: String) = search(query).groups.flatMap { (_, members) -> members.map { it.id } }

    @Test
    fun everyWordIsFoundSomewhereInTheTask() {
        assertEquals(listOf("stocks", "old"), left("REPORT"))
        assertEquals(listOf("stocks"), left("daily　交易"))
        assertEquals(listOf("page"), left("example.com"))
        assertEquals(emptyList<String>(), left("report 新闻"))
    }

    /** The row shows a title and a chat already; text found elsewhere is shown with it. */
    @Test
    fun whatTheRowDoesNotShowIsQuoted() {
        assertEquals(mapOf("stocks" to "…the result into the daily report"), search("check INTO").matches)
        assertEquals(mapOf("page" to "…example.com/News"), search("news").matches)
        assertEquals(emptyMap<String, String>(), search("positions 交易").matches)
    }

    /** How a task is stored is none of what the user reads: a watch's code, or a built-in task's instructions. */
    @Test
    fun whatThePageNeverShowsIsNotSearched() {
        assertEquals(emptyList<String>(), left("sms"))
        assertEquals(emptyList<String>(), left("orbit_feed"))
        assertEquals(listOf("feed"), left("动态"))
    }
}
