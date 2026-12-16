package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.data.model.ModelConfigSummary
import com.ai.assistance.operit.data.preferences.OrbitModelRef
import com.ai.assistance.operit.data.preferences.OrbitModelSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitModelHealthTest {
    private val summaries = listOf(ModelConfigSummary("ds", "DeepSeek", modelName = "flash,pro,vl"))
    private val sees: suspend (OrbitModelRef) -> Boolean = { it.modelName == "vl" }

    @Test fun aDeletedConfigOrModelIsBrokenOnlyWhereItIsUsed() = runBlocking {
        val settings = OrbitModelSettings(
            main = OrbitModelRef("ds", "pro"),
            assistant = OrbitModelRef("ds", "lite"), // removed from the list
            overrides = mapOf("MEMORY" to OrbitModelRef("gone", "x")),
        )
        assertEquals(listOf(OrbitModelHealth.ASSISTANT), OrbitModelHealth.broken(settings, summaries, sees))
        // Overrides count only while advanced is on.
        assertEquals(listOf(OrbitModelHealth.ASSISTANT, "MEMORY"),
            OrbitModelHealth.broken(settings.copy(advanced = true), summaries, sees))
        assertEquals(emptyList<String>(),
            OrbitModelHealth.broken(settings.copy(assistant = OrbitModelRef("ds", "flash")), summaries, sees))
    }

    @Test fun theMultimodalModelCountsOnlyWhileItIsTurnedTo() = runBlocking {
        val gone = OrbitModelRef("gone", "vision")
        // The assistant cannot see images: image work turns to the multimodal model, so its loss shows.
        val blind = OrbitModelSettings(main = OrbitModelRef("ds", "pro"), assistant = OrbitModelRef("ds", "flash"), multimodal = gone)
        assertEquals(listOf(OrbitModelHealth.MULTIMODAL), OrbitModelHealth.broken(blind, summaries, sees))
        // The assistant sees images: the multimodal model is never used, so it is not reported.
        assertEquals(emptyList<String>(),
            OrbitModelHealth.broken(blind.copy(assistant = OrbitModelRef("ds", "vl")), summaries, sees))
        // Image work chosen explicitly in advanced mode does not turn to it either.
        val explicit = blind.copy(advanced = true, overrides = mapOf(
            "IMAGE_RECOGNITION" to OrbitModelRef("ds", "flash"), "UI_CONTROLLER" to OrbitModelRef("ds", "pro")))
        assertEquals(emptyList<String>(), OrbitModelHealth.broken(explicit, summaries, sees))
    }

    @Test fun aModelThatCanNoLongerSeeImagesIsReportedOnlyWhereImagesAreAskedOfIt() = runBlocking {
        // "pro" is still there but cannot see images.
        val blindMultimodal = OrbitModelSettings(main = OrbitModelRef("ds", "pro"),
            assistant = OrbitModelRef("ds", "flash"), multimodal = OrbitModelRef("ds", "pro"))
        assertEquals(listOf(OrbitModelHealth.MULTIMODAL), OrbitModelHealth.blind(blindMultimodal, summaries, sees))
        // Not turned to while the assistant sees images.
        assertEquals(emptyList<String>(),
            OrbitModelHealth.blind(blindMultimodal.copy(assistant = OrbitModelRef("ds", "vl")), summaries, sees))
        // Image work chosen explicitly in advanced mode is refused itself, and the multimodal model is
        // then not turned to; a gone model is broken, not blind.
        val explicit = blindMultimodal.copy(advanced = true, overrides = mapOf(
            "IMAGE_RECOGNITION" to OrbitModelRef("ds", "flash"), "UI_CONTROLLER" to OrbitModelRef("gone", "x")))
        assertEquals(listOf("IMAGE_RECOGNITION"), OrbitModelHealth.blind(explicit, summaries, sees))
        // The same overrides count only while advanced is on.
        assertEquals(listOf(OrbitModelHealth.MULTIMODAL), OrbitModelHealth.blind(explicit.copy(advanced = false), summaries, sees))
    }
}
