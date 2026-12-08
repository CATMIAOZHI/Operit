package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.core.chat.AuditChatNavigation
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.preferences.MemoryExtractionLog
import org.junit.Assert.*
import org.junit.Test

class MemoryExtractionAuditRepositoryTest {
    private val log = MemoryExtractionLog(id="log",sourceChatId="parent",graph=false,notes=true,skills=true)
    private val run = SubagentRunEntity(id="run",parentChatId="parent",childChatId="child",
        agentProfileId="memory-learning",title="Learning",externalOwnerType="memory-learning",externalOwnerId="log")
    private val chat = ChatEntity(id="child",title="Learning",parentChatId="parent",chatKind="SUBAGENT",
        isHidden=true,hiddenReason="MEMORY_LEARNING")

    @Test fun `old and new logs resolve only their actual hidden subagent`() {
        assertTrue(isAuthorizedMemoryAuditChat(log,run,chat))
        assertTrue(isAuthorizedMemoryAuditChat(log.copy(runId="run",childChatId="child"),run,chat))
        assertFalse(isAuthorizedMemoryAuditChat(log.copy(runId="other"),run,chat))
        assertFalse(isAuthorizedMemoryAuditChat(log.copy(childChatId="other"),run,chat))
        assertFalse(isAuthorizedMemoryAuditChat(log,run.copy(externalOwnerId="other"),chat))
        assertFalse(isAuthorizedMemoryAuditChat(log,run.copy(externalOwnerType="other"),chat))
        assertFalse(isAuthorizedMemoryAuditChat(log,run,chat.copy(parentChatId="other")))
        assertFalse(isAuthorizedMemoryAuditChat(log,run,chat.copy(isHidden=false)))
        assertFalse(isAuthorizedMemoryAuditChat(log,run,chat.copy(hiddenReason="other")))
        assertFalse(isAuthorizedMemoryAuditChat(log,run,chat.copy(chatKind="NORMAL")))
        assertFalse(isAuthorizedMemoryAuditChat(log,run,null))
    }

    @Test fun `native audit navigation carries the visible return point across sibling switches`() {
        AuditChatNavigation.rememberReturnChat("child","visible")
        assertTrue(AuditChatNavigation.hasPendingReturnFor("child"))
        assertNull(AuditChatNavigation.takeReturnChat("unrelated"))
        AuditChatNavigation.carryReturnChat("child","sibling")
        assertFalse(AuditChatNavigation.hasPendingReturnFor("child"))
        assertEquals("visible",AuditChatNavigation.takeReturnChat("sibling"))
        assertFalse(AuditChatNavigation.hasPendingReturnFor(null))
        assertNull(AuditChatNavigation.takeReturnChat("sibling"))
    }

    @Test fun `the record page lets in only the opening made for it, once`() {
        val routes = mutableListOf<Pair<String, Map<String, Any?>>>()
        com.ai.assistance.operit.ui.main.navigation.AppRouterGateway.install(
            handler = { id, args, _ -> routes += id to args },
            reset = { _, _, _ -> },
        )
        try {
            val source = com.ai.assistance.operit.ui.main.navigation.RouteEntrySource.SCRIPT
            AuditChatNavigation.open("child", "visible", source)
            val (route, args) = routes.single()
            assertEquals(AuditChatNavigation.ROUTE_ID, route)
            assertEquals("child", args["chatId"])
            val token = args["opening"] as String
            // A bare route (a script or a widget naming the page) has no token, or a wrong one.
            assertNull(AuditChatNavigation.takeOpening("child", null))
            assertNull(AuditChatNavigation.takeOpening("child", "guess"))
            assertNull(AuditChatNavigation.takeOpening("other", token))
            assertEquals(AuditChatNavigation.Opening("child", "visible", token), AuditChatNavigation.takeOpening("child", token))
            assertNull(AuditChatNavigation.takeOpening("child", token))
            // Opening the same record again makes a page of its own; the record is never its own way back.
            AuditChatNavigation.open("child", "child", source)
            val again = routes.last().second["opening"] as String
            assertNotEquals(token, again)
            assertEquals(AuditChatNavigation.Opening("child", null, again), AuditChatNavigation.takeOpening("child", again))
        } finally {
            com.ai.assistance.operit.ui.main.navigation.AppRouterGateway.clear()
        }
    }
}
