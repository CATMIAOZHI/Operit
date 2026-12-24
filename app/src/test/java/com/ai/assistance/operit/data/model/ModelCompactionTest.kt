package com.ai.assistance.operit.data.model

import com.ai.assistance.operit.features.orbit.OrbitContextSettings
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelCompactionTest {
    private val config = ModelConfigData(id = "c", name = "c", modelName = "gpt-6.3-astra,deepseek-v4", maxContextLength = 1000f)

    private fun compactAt(config: ModelConfigData, model: String?, policy: ChatContextPolicy = ChatContextPolicy(windowK = 500f)) =
        resolveChatContext(policy, config, model).compactAtK

    @Test fun everyAstraNameCompactsAt300K() {
        listOf("gpt-6-astra", "gpt-6.3-astra", "openai/gpt-astra-latest", "gpt-6-2-astra", "openai/gpt-6.2-astra-healthcare",
            "gpt-6.2-astra@eu", "infer/gpt-6-astra:low-cost", "GPT-6.3 Astra", "gpt-6-astra-pro").forEach {
            assertEquals(it, 300f, defaultCompactAtK(it))
        }
        listOf("gpt-6.2-sol", "deepseek-v4.1-flash", "castrate-7b", "astral-8b", "").forEach { assertNull(it, defaultCompactAtK(it)) }
    }

    @Test fun eachModelInAConfigurationUsesItsOwn() {
        assertEquals(300f, compactAt(config, "gpt-6.3-astra"), 0f)
        assertEquals(450f, compactAt(config, "deepseek-v4"), 0f)
        val set = config.copy(modelCompactAtK = mapOf("gpt-6.3-astra" to 400f, "deepseek-v4" to 120f))
        assertEquals(400f, compactAt(set, "gpt-6.3-astra"), 0f)
        assertEquals(120f, compactAt(set, "deepseek-v4"), 0f)
        // Several models and none named: only the budget decides.
        assertEquals(450f, compactAt(set, null), 0f)
        assertEquals(300f, compactAt(config.copy(modelName = "gpt-6.3-astra"), null), 0f)
    }

    @Test fun theBudgetStillCapsItAndTheChatComesFirst() {
        assertEquals(180f, compactAt(config, "gpt-6.3-astra", ChatContextPolicy(windowK = 200f)), 0.01f)
        assertEquals(300f, compactAt(config, "gpt-6.3-astra", ChatContextPolicy(maxMode = true)), 0f)
        val chat = ChatContextPolicy(windowK = 500f, compactAtK = 420f)
        assertEquals(420f, compactAt(config, "gpt-6.3-astra", chat), 0f)
        // Orbit's chats drop their own threshold but keep the model's.
        assertEquals(300f, compactAt(config, "gpt-6.3-astra", OrbitContextSettings.fixed(chat)), 0f)
    }

    @Test fun aThresholdThatMakesNoSenseIsIgnored() {
        assertEquals(300f, compactAt(config.copy(modelCompactAtK = mapOf("gpt-6.3-astra" to 0f)), "gpt-6.3-astra"), 0f)
        assertEquals(450f, compactAt(config.copy(modelCompactAtK = mapOf("deepseek-v4" to Float.NaN)), "deepseek-v4"), 0f)
    }

    @Test fun itIsSavedWithTheConfigurationAndLeavesWithTheModel() {
        val json = Json { ignoreUnknownKeys = true }
        val set = config.copy(modelCompactAtK = mapOf("gpt-6.3-astra" to 400f, "deepseek-v4" to 120f))
        assertEquals(set, json.decodeFromString(ModelConfigData.serializer(), json.encodeToString(ModelConfigData.serializer(), set)))
        assertEquals(mapOf("deepseek-v4" to 120f), set.withModelNames("deepseek-v4").modelCompactAtK)
    }

    @Test fun pageEditsKeepWhatWasSavedMeanwhile() {
        val base = ModelAutoFields.of(config.copy(modelCompactAtK = mapOf("gpt-6.3-astra" to 400f)))
        // On the page: the model goes back to its default. Saved meanwhile: the other model's threshold.
        val mine = base.copy(compactAtK = emptyMap())
        val stored = config.copy(modelCompactAtK = mapOf("gpt-6.3-astra" to 400f, "deepseek-v4" to 120f))
        val merged = stored.withAutoFields(ModelAutoFields.of(stored).withEdits(base, mine))
        assertEquals(mapOf("deepseek-v4" to 120f), merged.modelCompactAtK)
    }
}
