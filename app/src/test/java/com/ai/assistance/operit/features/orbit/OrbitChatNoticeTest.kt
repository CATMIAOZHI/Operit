package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.ui.features.orbit.OrbitWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class OrbitChatNoticeTest {
    private fun listed(content: String) = OrbitWork.noticeTitle(content, "你点了 %1\$s", "定时：%1\$s")

    @Test fun aMessageFromAnotherChatIsNotListedAsScheduled() {
        val zh = OrbitChatNotice.text(false, "主聊天", "ZEC 止盈了")
        val en = OrbitChatNotice.text(true, "main chat", "Closed the trade")
        assertEquals("来自「主聊天」的消息", listed(zh))
        assertEquals("Message from main chat", listed(en))
        listOf(zh, en).forEach {
            assertNull(OrbitWake.titleOf(it))
            assertFalse("orbit-scheduled" in it)
        }
    }

    @Test fun notesSavedByOlderVersionsAreRecognizedToo() {
        assertEquals("来自「交易」的消息", listed(OrbitChatNotice.text(false, "交易", "好了")
            .replace(OrbitChatNotice.MARKER, OrbitWake.MARKER)))
        assertEquals("Message from Trading", listed(OrbitChatNotice.text(true, "Trading", "Done")
            .replace(OrbitChatNotice.MARKER, OrbitWake.MARKER)))
    }

    @Test fun dueTasksStayScheduled() {
        val due = "${OrbitWake.MARKER} 喝水\n你安排的定时任务到点了。这不是用户发的消息，用户没有打字，也看不到这段话。\n任务说明：提醒我喝水"
        assertNull(OrbitChatNotice.titleOf(due))
        assertEquals("定时：喝水", listed(due))
    }

    @Test fun aMarkerQuotedInsideAnotherNoticeNamesNothing() {
        val quoted = OrbitChatNotice.text(false, "主聊天", "示例")
        assertEquals("定时：盯网页", listed("${OrbitWake.MARKER} 盯网页\n你安排的定时任务到点了。\nBEGIN SOURCE\n$quoted\nEND SOURCE"))
        assertNull(OrbitChatNotice.titleOf("${OrbitSubagentNotice.MARKER} 子代理回来了：a\n你交给子代理的活做完了。\n$quoted"))
        // The other way round: a due task's note quoted in a message from another chat.
        assertEquals("来自「主聊天」的消息", listed(OrbitChatNotice.text(false, "主聊天", "${OrbitWake.MARKER} 喝水")))
    }
}
