package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.data.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelSwitchNoticeTest {
    private fun switches(vararg replies: Pair<String, String>) = modelSwitchesIn(replies.mapIndexed { index, (provider, model) ->
        ChatMessage("ai", "words", timestamp = index + 1L, provider = provider, modelName = model)
    })

    @Test
    fun aModelIsNamedWithTheConfigItCameFrom() {
        assertEquals("Ollma / deepseek-v4.1-flash:1214", ReplyModel("DEEPSEEK/Ollma", "deepseek-v4.1-flash:1214").label)
        assertEquals("work/home / gpt", ReplyModel("OPENAI/work/home", "gpt").label)
        // Older replies know only the type, or nothing; none makes up a config.
        assertEquals("DEEPSEEK / chat", ReplyModel("DEEPSEEK", "chat").label)
        assertEquals("DEEPSEEK / chat", ReplyModel("DEEPSEEK/", "chat").label)
        assertEquals("chat", ReplyModel("", "chat").label)
    }

    @Test
    fun aSwitchTellsBothSidesApart() {
        assertEquals(mapOf(1 to ModelSwitch("Mine / a", "Mine / b")), switches("OPENAI/Mine" to "a", "OPENAI/Mine" to "b"))
        // One name for the configs of two providers: only the provider differs.
        assertEquals(mapOf(1 to ModelSwitch("OPENAI/Mine / a", "DEEPSEEK/Mine / a")),
            switches("OPENAI/Mine" to "a", "DEEPSEEK/Mine" to "a"))
        // A renamed config is no switch.
        assertEquals(emptyMap<Int, ModelSwitch>(), switches("OPENAI/Mine" to "a", "OPENAI/Yours" to "a"))
    }
}
