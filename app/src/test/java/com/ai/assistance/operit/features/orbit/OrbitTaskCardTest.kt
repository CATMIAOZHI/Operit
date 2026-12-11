package com.ai.assistance.operit.features.orbit

import android.os.SystemClock
import com.ai.assistance.operit.api.chat.enhance.ConversationMarkupManager
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.api.chat.enhance.stripToolExecutionMetadataFromToolResults
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.tools.OrbitTaskTools
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.chat.components.orbitReplyStarted
import com.ai.assistance.operit.util.AppLogger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito

class OrbitTaskCardTest {
    private fun result(action: String, id: String = "a", title: String = "提醒", applied: Boolean = true,
        changed: Boolean = true, approval: Boolean = false, saved: Boolean = true): String {
        val body = JSONObject().put("task_id", id).put("title", title).put("instruction", "private")
        if (action != "create") body.put("applied", applied).put("changed", changed)
        if (approval) body.put(OrbitChatCards.KEY, JSONObject().put("kind", OrbitChatCards.APPROVAL))
        val original = OrbitTaskTools.taskResult(action, body, saved)
        val collected = ToolExecutionManager.BoundedToolResultAccumulator().apply { add(original) }
        return ConversationMarkupManager.formatToolResultForMessage(
            original.copy(orbitTaskChanged = collected.orbitTaskChanged))
    }

    private fun cards(shown: String) = OrbitSpeech.splitCards(shown).second.map { JSONObject(it) }

    @Test fun onlySavedTaskChangesSendCardsAndMetadataStaysOffTheWire() {
        for (action in listOf("create", "update", "pause", "resume", "cancel")) {
            val raw = result(action)
            val card = cards(OrbitSpeech.of(raw)).single()
            assertEquals(OrbitChatCards.TASK, card.getString("kind"))
            assertFalse(card.has("instruction"))
            val model = stripToolExecutionMetadataFromToolResults(raw)
            assertFalse(model.contains("orbit_card"))
            assertTrue(model.contains("private"))
            assertEquals(1, Regex("task_id").findAll(model).count())
        }
        for (action in listOf("list", "detail", "pending", "run", "dry_run")) {
            assertTrue(cards(OrbitSpeech.of(result(action))).isEmpty())
        }
        assertTrue(cards(OrbitSpeech.of(result("update", applied = false))).isEmpty())
        assertTrue(cards(OrbitSpeech.of(result("create", saved = false))).isEmpty())
        assertTrue(cards(OrbitSpeech.of(result("pause", saved = false))).isEmpty())
        assertTrue(cards(OrbitSpeech.of(result("pause", changed = false))).isEmpty())
        assertTrue(cards(OrbitSpeech.of(result("create").replace("status=\"success\"", "status=\"error\""))).isEmpty())
    }

    @Test fun finalTaskPerTurnFollowsWordsAcrossPagesAndPreservesApproval() {
        val first = result("create", approval = true)
        val earlier = OrbitSpeech.keyedCards(1, OrbitSpeech.splitCards(OrbitSpeech.of(first)).second)
        val finalTitle = "改到 20:05 `晚间` <提醒>"
        val rows = listOf(
            ChatMessage("ai", result("create", "b", "喝水") + result("update", title = finalTitle), 2),
            ChatMessage("ai", "定好了", 3),
        )
        val busy = OrbitSpeech.windowHistory(rows, busy = true, earlierCards = earlier)
        assertTrue(busy.all { cards(it.content).isEmpty() })
        val shown = OrbitSpeech.windowHistory(rows + ChatMessage("user", "暂停", 4) +
            ChatMessage("ai", result("pause"), 5), earlierCards = earlier)
        assertTrue(shown.first().content.isEmpty())
        assertEquals("定好了", OrbitSpeech.splitCards(shown[1].content).first)
        val batch = cards(shown[1].content)
        assertEquals(listOf("approval", "task", "task"), batch.map { it.getString("kind") })
        assertEquals(listOf(finalTitle, "喝水"), batch.drop(1).map { it.getString("title") })
        assertEquals("card:2:1", batch[1].getString(OrbitChatCards.PIECE_KEY))
        assertEquals("a", cards(shown.last().content).single().getString("task_id"))
    }

    @Test fun steeredMessagesDoNotEndTheTurnOrReleaseCardsEarly() {
        val rows = listOf(
            ChatMessage("ai", result("create"), 1, displayMode = ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE),
            ChatMessage("user", "改到周末", 2, completedAt = 2),
            ChatMessage("user", "agent", 3, displayMode = ChatMessageDisplayMode.COLLABORATION_EVENT),
            ChatMessage("ai", result("update", title = "周末") + "改好了", 4),
        )
        assertTrue(OrbitSpeech.history(rows, busy = true).all { cards(it.content).isEmpty() })
        assertEquals("周末", OrbitSpeech.history(rows).flatMap { cards(it.content) }.single().getString("title"))
    }

    @Test fun backgroundCardsAreIndependentOfTheChatTurnAndExcludedFromHistoryForTheModel() {
        val saved = listOf(OrbitChatCards.backgroundTask("a", "喝水"), OrbitChatCards.backgroundTask("b", "散步"))
        assertFalse(saved.orbitReplyStarted(1))
        val shown = OrbitSpeech.history(saved, busy = true)
        assertTrue(shown.all { it.sender == "ai" && it.isOrbitBackgroundCard })
        assertEquals(listOf("喝水", "散步"), shown.flatMap { cards(it.content) }.map { it.getString("title") })
        Mockito.mockStatic(SystemClock::class.java).use {
            Mockito.mockStatic(AppLogger::class.java).use {
                val wake = OrbitChatCards.backgroundTask("a", "重排", inTurn = true)
                assertTrue(AIMessageManager.getMemoryFromMessages(saved + wake).isEmpty())
            }
        }
    }

    @Test fun aChatWakeCanStopItselfOrFinishSpeakingAfterTheCardWasSaved() {
        // A normal reply keeps the timestamp allocated before the tool. The new row then
        // displays its card just below that reply. A later message break can add a newer host.
        val reply = ChatMessage("ai", "已改名" + result("create", id = "b", title = "另一个任务"))
        val wake = OrbitChatCards.backgroundTask("a", "重排", inTurn = true)
        val rows = listOf(reply, wake)
        assertTrue(OrbitSpeech.history(rows, busy = true).all { cards(it.content).isEmpty() })
        assertEquals("重排", cards(OrbitSpeech.history(listOf(wake)).single().content).single().getString("title"))
        val shown = OrbitSpeech.history(rows)
        assertEquals("已改名", shown.first().content)
        assertEquals(listOf("b", "a"), cards(shown.last().content).map { it.getString("task_id") })
        val split = OrbitSpeech.history(rows + ChatMessage("ai", "改好了"))
        assertTrue(split[1].content.isBlank())
        assertEquals("改好了", OrbitSpeech.splitCards(split.last().content).first)
        assertEquals(listOf("b", "a"), cards(split.last().content).map { it.getString("task_id") })
    }
}
