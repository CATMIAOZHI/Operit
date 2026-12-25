package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.llmprovider.DeepseekProvider
import com.ai.assistance.operit.api.chat.llmprovider.ClaudeThinkingFormat
import com.ai.assistance.operit.api.chat.llmprovider.ClaudeThinkingFormatState
import com.ai.assistance.operit.api.chat.llmprovider.ThinkingRequestSemantics
import com.ai.assistance.operit.api.chat.llmprovider.ThinkingRequestSummary
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ModelConfigSummary
import com.ai.assistance.operit.data.model.ModelProtocol
import com.ai.assistance.operit.data.model.ModelProtocolSettings
import com.ai.assistance.operit.data.model.ParameterCategory
import com.ai.assistance.operit.data.model.ParameterValueType
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.thinkingEffortLabelRes
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.thinkingQualityLevelLabelRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 思考程度档位、provider 最终请求语义与显示标签的映射测试。
 */
class ThinkingQualityTest {
    @Test
    fun codexUsesTheSameUserSelectedEffortAsResponses() {
        for (level in 0..4) {
            assertEquals(
                ThinkingRequestSemantics.defaultReasoningEffort(ApiProviderType.OPENAI_RESPONSES, level),
                ThinkingRequestSemantics.defaultReasoningEffort(ApiProviderType.OPENAI_CODEX, level),
            )
        }
    }

    private val goConfig = ModelConfigSummary(
        id = "go", name = "Go",
        apiProviderType = ApiProviderType.OPENCODE_GO,
        apiEndpoint = "https://opencode.ai/zen/go/v1/chat/completions",
        modelProtocolSettings = mapOf(
            "deepseek" to ModelProtocolSettings(ModelProtocol.DEEPSEEK),
            "responses" to ModelProtocolSettings(ModelProtocol.RESPONSES),
            "replay" to ModelProtocolSettings(ModelProtocol.CHAT_REASONING),
        ),
    )

    @Test fun accountSummaryUsesSelectedProtocolForThinkingControls() {
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(goConfig, "deepseek", 2, emptyList()),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("medium"),
            ThinkingRequestSemantics.resolve(goConfig, "responses", 2, emptyList()),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(goConfig, "deepseek", 2, emptyList(), enableThinking = false),
        )
        assertEquals(ApiProviderType.OPENCODE_GO, goConfig.apiProviderType)
    }

    @Test fun genericReplayWithoutCatalogUsesUserEffortAndHonorsExplicitParameters() {
        // A Go model without a protocol of its own ("unlisted") sends the same requests as "replay".
        for (model in listOf("replay", "unlisted")) for (enabled in listOf(false, true)) {
            val automatic = if (enabled) ThinkingRequestSummary.Effort("max") else ThinkingRequestSummary.Disabled
            // A blank effort counts as not set.
            for (parameters in listOf(emptyList(), listOf(stringParameter("reasoning_effort", " ")))) {
                assertEquals(automatic, ThinkingRequestSemantics.resolve(goConfig, model, 5, parameters, enabled))
            }
            assertEquals(
                ThinkingRequestSummary.Effort("high"),
                ThinkingRequestSemantics.resolve(
                    goConfig, model, 5, listOf(stringParameter("reasoning_effort", "high")), enabled,
                ),
            )
        }
    }

    @Test fun goModelFollowingTheProviderIsNotShownAsDisabledWhenNothingIsSent() {
        val configured = goConfig.copy(modelProtocolSettings = mapOf(
            "deepseek-v4.1-flash" to ModelProtocolSettings(reasoningEfforts = listOf("low", "high", "max")),
        ))
        assertEquals(ThinkingRequestSummary.NotSent, ThinkingRequestSemantics.resolve(
            configured, "deepseek-v4.1-flash", 5, emptyList(), enableThinking = false))
    }

    @Test fun declaredCatalogEffortClampsAnUltraSubagentRequest() {
        assertEquals(
            "max",
            ThinkingRequestSemantics.declaredCatalogReasoningEffort("ultra", listOf("low", "high", "max")),
        )
        assertEquals("ultra", ThinkingRequestSemantics.declaredCatalogReasoningEffort("ultra", null))
        assertNull(ThinkingRequestSemantics.declaredCatalogReasoningEffort("ultra", emptyList()))
        assertEquals(
            "high",
            ThinkingRequestSemantics.declaredCatalogReasoningEffort("medium", listOf("low", "high")),
        )
    }

    @Test fun explicitEffortParameterIsReportedWithoutCatalogClamping() {
        val configured = goConfig.copy(modelProtocolSettings = mapOf(
            "deepseek-v4-flash" to ModelProtocolSettings(
                ModelProtocol.CHAT_COMPLETIONS, reasoningEfforts = listOf("low", "high", "max"),
            ),
        ))
        assertEquals(
            ThinkingRequestSummary.Effort("max"),
            ThinkingRequestSemantics.resolve(configured, "deepseek-v4-flash", 5, emptyList()),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("xhigh"),
            ThinkingRequestSemantics.resolve(
                configured, "deepseek-v4-flash", 5,
                listOf(stringParameter("reasoning_effort", "xhigh")),
            ),
        )
    }

    @Test fun genericReplayDeclaredEmptyEffortsIsNotSent() {
        val configured = goConfig.copy(modelProtocolSettings = mapOf(
            "mimo-v2.6-flash" to ModelProtocolSettings(
                ModelProtocol.CHAT_REASONING, reasoningEfforts = emptyList(),
            ),
        ))
        for (enabled in listOf(false, true)) {
            assertEquals(
                ThinkingRequestSummary.NotSent,
                ThinkingRequestSemantics.resolve(configured, "mimo-v2.6-flash", 5, emptyList(), enabled),
            )
            assertEquals(
                ThinkingRequestSummary.Effort("high"),
                ThinkingRequestSemantics.resolve(
                    configured, "mimo-v2.6-flash", 5,
                    listOf(stringParameter("reasoning_effort", "high")), enabled,
                ),
            )
        }
    }

    @Test fun genericReplayUsesOnlyCatalogDeclaredEfforts() {
        val configured = goConfig.copy(modelProtocolSettings = mapOf(
            "deepseek-v4-flash" to ModelProtocolSettings(
                ModelProtocol.CHAT_REASONING, reasoningEfforts = listOf("low", "high", "max"),
            ),
        ))
        for ((level, expected) in listOf(1 to "low", 2 to "high", 3 to "high", 4 to "max", 5 to "max")) {
            assertEquals(ThinkingRequestSummary.Effort(expected),
                ThinkingRequestSemantics.resolve(configured, "deepseek-v4-flash", level, emptyList()))
        }
        assertEquals(ThinkingRequestSummary.Effort("low"), ThinkingRequestSemantics.resolve(
            configured, "deepseek-v4-flash", 5, listOf(stringParameter("reasoning_effort", "low"))))
        assertEquals(ThinkingRequestSummary.NotSent, ThinkingRequestSemantics.resolve(
            configured, "deepseek-v4-flash", 5, emptyList(), enableThinking = false))
    }

    /**
     * The Zen free tier has no per-model protocol overrides, but the app still receives each model's
     * models.dev entry, and the request builders clamp to it. The menu has to report the same value:
     * this is the bug behind Zen models reading "not sent" while their bodies carried an effort.
     */
    @Test fun zenFreeReportsTheEffortItsCatalogEntryAllows() {
        val zenConfig = ModelConfigSummary(
            id = "zen", name = "Zen Free",
            apiProviderType = ApiProviderType.OPENCODE_ZEN_FREE,
            apiEndpoint = "https://opencode.ai/zen/v1/chat/completions",
            modelProtocolSettings = mapOf(
                "space-bunny-free" to ModelProtocolSettings(
                    ModelProtocol.CHAT_COMPLETIONS,
                    reasoningEfforts = listOf("low", "medium", "high", "xhigh", "max"),
                ),
                "muse-spark-1.3-contributor-free" to ModelProtocolSettings(
                    ModelProtocol.RESPONSES,
                    reasoningEfforts = listOf("minimal", "low", "medium", "high", "xhigh"),
                ),
                "glm-5-free" to ModelProtocolSettings(
                    ModelProtocol.CHAT_COMPLETIONS,
                    reasoningEfforts = emptyList(),
                ),
            ),
        )
        val bunny = { level: Int ->
            ThinkingRequestSemantics.resolve(zenConfig, "space-bunny-free", level, emptyList())
        }

        assertEquals(ThinkingRequestSummary.Effort("low"), bunny(1))
        assertEquals(ThinkingRequestSummary.Effort("high"), bunny(3))
        assertEquals(ThinkingRequestSummary.Effort("max"), bunny(5))
        // Muse Spark reads the same entry through the Responses request builder.
        assertEquals(
            ThinkingRequestSummary.Effort("xhigh"),
            ThinkingRequestSemantics.resolve(
                zenConfig, "muse-spark-1.3-contributor-free", 5, emptyList(),
            ),
        )
        // A declared-but-empty entry takes no effort control, so nothing is sent.
        assertEquals(
            ThinkingRequestSummary.NotSent,
            ThinkingRequestSemantics.resolve(zenConfig, "glm-5-free", 5, emptyList()),
        )
        // A model the catalog does not know keeps the caller's level, as the builders do.
        assertEquals(
            ThinkingRequestSummary.Effort("medium"),
            ThinkingRequestSemantics.resolve(zenConfig, "hy3-preview-free", 2, emptyList()),
        )
        // An explicit account parameter is reported as written, without catalog clamping.
        assertEquals(
            ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(
                zenConfig, "space-bunny-free", 5, listOf(stringParameter("reasoning_effort", "low")),
            ),
        )
        // Turning thinking off still reports the disabled control these providers send.
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(zenConfig, "space-bunny-free", 5, emptyList(), false),
        )
    }

    /**
     * Zen's Responses models keep the effort in a reasoning object, not in the flat chat field. The
     * menu has to report the field the Responses builder preserves, and clamp only the level it
     * chooses itself.
     */
    @Test fun zenFreeResponsesModelsReportTheReasoningObjectTheirBodyPreserves() {
        val model = "muse-spark-1.3-contributor-free"
        val declared = listOf("minimal", "low", "medium", "high", "xhigh")
        val config = ModelConfigSummary(
            id = "zen", name = "Zen Free",
            apiProviderType = ApiProviderType.OPENCODE_ZEN_FREE,
            apiEndpoint = "https://opencode.ai/zen/v1/chat/completions",
            modelProtocolSettings =
                mapOf(model to ModelProtocolSettings(ModelProtocol.RESPONSES, reasoningEfforts = declared)),
        )
        val noEffortControl = config.copy(
            modelProtocolSettings = mapOf(
                model to ModelProtocolSettings(ModelProtocol.RESPONSES, reasoningEfforts = emptyList()),
            ),
        )
        val explicitReasoning = listOf(objectParameter("reasoning", "{\"effort\":\"high\"}"))

        // The automatic level is clamped to the same catalog entry the Responses builder uses.
        assertEquals(ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(config, model, 1, emptyList()))
        assertEquals(ThinkingRequestSummary.Effort("xhigh"),
            ThinkingRequestSemantics.resolve(config, model, 5, emptyList()))
        // A caller-supplied reasoning object is preserved verbatim, at any slider level.
        for (enabled in listOf(false, true)) {
            assertEquals(ThinkingRequestSummary.Effort("high"),
                ThinkingRequestSemantics.resolve(config, model, 5, explicitReasoning, enabled))
        }
        // Turning thinking off sends no effort at all.
        assertEquals(ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(config, model, 3, emptyList(), enableThinking = false))
        // An entry that declares no effort takes no control, so the menu claims none either.
        assertEquals(ThinkingRequestSummary.NotSent,
            ThinkingRequestSemantics.resolve(noEffortControl, model, 5, emptyList()))
    }

    @Test fun effortMapping_coversAllLevels() {
        val expected = listOf("low", "medium", "high", "xhigh", "max")
        (ApiPreferences.MIN_THINKING_QUALITY_LEVEL..ApiPreferences.MAX_THINKING_QUALITY_LEVEL)
            .forEach { level ->
                assertEquals(expected[level - ApiPreferences.MIN_THINKING_QUALITY_LEVEL],
                    ApiPreferences.thinkingQualityEffort(level))
            }
    }

    @Test fun effortMapping_clampsOutOfRangeLevels() {
        assertEquals("low", ApiPreferences.thinkingQualityEffort(0))
        assertEquals("max", ApiPreferences.thinkingQualityEffort(6))
    }

    @Test fun labelResourceDerivesFromEffort_forAllLevels() {
        val expected = listOf(
            R.string.thinking_quality_level_low,
            R.string.thinking_quality_level_medium,
            R.string.thinking_quality_level_high,
            R.string.thinking_quality_level_xhigh,
            R.string.thinking_quality_level_max,
        )
        (ApiPreferences.MIN_THINKING_QUALITY_LEVEL..ApiPreferences.MAX_THINKING_QUALITY_LEVEL)
            .forEach { level ->
                assertEquals(expected[level - ApiPreferences.MIN_THINKING_QUALITY_LEVEL],
                    thinkingQualityLevelLabelRes(level))
            }
    }

    @Test fun labelResourceHandlesXhighSpecialCase() {
        assertEquals(R.string.thinking_quality_level_xhigh, thinkingQualityLevelLabelRes(4))
    }

    @Test fun effectiveEffortUsesLocalizedResourceMapping() {
        assertEquals(R.string.thinking_quality_level_high, thinkingEffortLabelRes("high"))
        assertEquals(R.string.thinking_quality_level_max, thinkingEffortLabelRes("max"))
    }

    @Test fun customEffectiveEffortFallsBackToRawValue() {
        assertNull(thinkingEffortLabelRes("minimal"))
        assertNull(thinkingEffortLabelRes("none"))
    }

    @Test fun deepseekNormalizesMediumToHigh() {
        assertEquals("low", DeepseekProvider.normalizeDeepseekEffort("low"))
        assertEquals("high", DeepseekProvider.normalizeDeepseekEffort("medium"))
        assertEquals("high", DeepseekProvider.normalizeDeepseekEffort("high"))
        assertEquals("max", DeepseekProvider.normalizeDeepseekEffort("xhigh"))
        assertEquals("max", DeepseekProvider.normalizeDeepseekEffort("max"))
    }
    @Test fun requestSummary_usesDeepseekEffectiveEffort() {
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.DEEPSEEK,
                modelName = "deepseek-chat",
                qualityLevel = 2,
                modelParameters = emptyList(),
            ),
        )
    }

    @Test fun requestSummary_reportsEnabledForProviderWithoutIntensity() {
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-pro",
                qualityLevel = 5,
                modelParameters = emptyList(),
            ),
        )
    }

    @Test fun requestSummary_reportsGemini37MinimumWhenThinkingToggleIsOff() {
        assertEquals(
            ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.7-flash",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        stringParameter("thinking_level", "high"),
                        objectParameter(
                            "thinkingConfig",
                            "{\"thinkingLevel\":\"high\"}",
                            ParameterCategory.GENERATION,
                        ),
                    ),
                enableThinking = false,
            ),
        )
    }

    @Test fun requestSummary_reportsGeminiConfiguredThinkingIntensity() {
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(32_768),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-pro",
                qualityLevel = 5,
                modelParameters = listOf(intParameter("thinking_budget", 32_768)),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GEMINI_GENERIC,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("thinking_level", "high")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(8_192),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-pro",
                qualityLevel = 3,
                modelParameters =
                    listOf(
                        stringParameter("thinking_level", "high"),
                        intParameter("thinking_budget", 8_192),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-flash",
                qualityLevel = 5,
                modelParameters = listOf(intParameter("thinking_budget", 0)),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-flash",
                qualityLevel = 5,
                modelParameters = listOf(intParameter("thinking_budget", -1)),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-flash",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"thinkingBudget\":-1}",
                            ParameterCategory.GENERATION,
                        )
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GEMINI_GENERIC,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 1,
                modelParameters =
                    listOf(
                        stringParameter("thinking_budget", "invalid"),
                        stringParameter("thinking_level", "low"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-flash",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        intParameter("thinking_budget", 32_768),
                        stringParameter("thinking_level", "high"),
                        objectParameter(
                            "thinkingConfig",
                            "{\"thinkingBudget\":0}",
                            ParameterCategory.GENERATION,
                        ),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("{\"thinkingBudget\":0}"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-flash",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        intParameter("thinking_budget", 32_768),
                        stringParameter("thinking_level", "high"),
                        stringParameter(
                            "thinkingConfig",
                            "{\"thinkingBudget\":0}",
                            ParameterCategory.GENERATION,
                        ),
                    ),
            ),
        )
    }

    @Test fun requestSummary_reportsAliyunConfiguredThinkingIntensity() {
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(16_384),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ALIYUN,
                modelName = "qwen3-235b-a22b-thinking-2507",
                qualityLevel = 4,
                modelParameters =
                    listOf(
                        booleanParameter("enable_thinking", true),
                        intParameter("thinking_budget", 16_384),
                        stringParameter("reasoning_effort", "max"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ALIYUN,
                modelName = "qwen3.5-plus",
                qualityLevel = 3,
                modelParameters = listOf(stringParameter("reasoning_effort", "high")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ALIYUN,
                modelName = "qwen3.5-plus",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        booleanParameter("enable_thinking", false),
                        intParameter("thinking_budget", 32_768),
                        stringParameter("reasoning_effort", "max"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("invalid"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ALIYUN,
                modelName = "qwen3-235b-a22b-thinking-2507",
                qualityLevel = 3,
                modelParameters =
                    listOf(
                        stringParameter("thinking_budget", "invalid"),
                        stringParameter("reasoning_effort", "high"),
                    ),
            ),
        )
    }

    @Test fun requestSummary_reportsAnthropicLegacyBudgetSentByClaudeProvider() {
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(1_024),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 5,
                modelParameters = emptyList(),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(2_048),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 1,
                modelParameters = listOf(intParameter("budget_tokens", 2_048)),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(512),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC_GENERIC,
                modelName = "legacy-claude-proxy",
                qualityLevel = 3,
                modelParameters = listOf(intParameter("max_tokens", 512)),
            ),
        )
    }

    @Test fun requestSummary_reportsEnabledForAnthropicAdaptiveThinking() {
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-opus-4-6",
                qualityLevel = 5,
                modelParameters = listOf(intParameter("budget_tokens", 2_048)),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("max"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-opus-4-6",
                qualityLevel = 5,
                modelParameters =
                    listOf(objectParameter("output_config", "{\"effort\":\"max\"}")),
            ),
        )
    }

    @Test fun requestSummary_respectsAnthropicExplicitThinkingObject() {
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 5,
                modelParameters = listOf(objectParameter("thinking", "{\"type\":\"disabled\"}")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(2_048),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 1,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinking",
                            "{\"type\":\"enabled\",\"budget_tokens\":2048}",
                        )
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 1,
                modelParameters = listOf(objectParameter("thinking", "{\"type\":\"adaptive\"}")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-opus-4-6",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter("thinking", "{\"type\":\"disabled\"}"),
                        objectParameter("output_config", "{\"effort\":\"max\"}"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(4_096),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 3,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinking",
                            "{\"type\":\"enabled\",\"budget_tokens\":4096}",
                        ),
                        objectParameter("output_config", "{\"effort\":\"max\"}"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("max"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-opus-4-6",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter("thinking", "{\"type\":\"adaptive\"}"),
                        objectParameter("output_config", "{\"effort\":\"max\"}"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("custom"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-opus-4-6",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter("thinking", "{\"type\":\"custom\"}"),
                        objectParameter("output_config", "{\"effort\":\"max\"}"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("\"2048\""),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 1,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinking",
                            "{\"type\":\"enabled\",\"budget_tokens\":\"2048\"}",
                        )
                    ),
            ),
        )
    }

    @Test fun requestSummary_ignoresMalformedAnthropicThinkingObjectLikeProvider() {
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(1_024),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-3-opus-20240229",
                qualityLevel = 5,
                modelParameters = listOf(objectParameter("thinking", "not-json")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ANTHROPIC,
                modelName = "claude-opus-4-6",
                qualityLevel = 5,
                modelParameters = listOf(objectParameter("output_config", "not-json")),
            ),
        )
    }

    @Test fun requestSummary_reflectsClaudeRuntimeThinkingFormatFallback() {
        val configId = "runtime-fallback-config"
        val endpoint = "https://claude-fallback.example/v1/messages"
        val modelName = "claude-opus-4-6"
        val key =
            ClaudeThinkingFormatState.key(
                configId = configId,
                providerTypeId = ApiProviderType.ANTHROPIC.name,
                apiEndpoint = endpoint,
                modelName = modelName,
            )
        try {
            assertEquals(
                ThinkingRequestSummary.Enabled,
                ThinkingRequestSemantics.resolve(
                    providerType = ApiProviderType.ANTHROPIC,
                    configId = configId,
                    apiEndpoint = endpoint,
                    modelName = modelName,
                    qualityLevel = 5,
                    modelParameters = emptyList(),
                ),
            )

            assertEquals(
                ClaudeThinkingFormat.ENABLED,
                ClaudeThinkingFormatState.transitionAfterFailure(
                    key,
                    ClaudeThinkingFormat.ADAPTIVE,
                ),
            )
            assertEquals(
                ClaudeThinkingFormat.ENABLED,
                ClaudeThinkingFormatState.transitionAfterFailure(
                    key,
                    ClaudeThinkingFormat.ADAPTIVE,
                ),
            )
            assertEquals(
                ThinkingRequestSummary.BudgetTokens(1_024),
                ThinkingRequestSemantics.resolve(
                    providerType = ApiProviderType.ANTHROPIC,
                    configId = configId,
                    apiEndpoint = endpoint,
                    modelName = modelName,
                    qualityLevel = 5,
                    modelParameters = emptyList(),
                ),
            )
        } finally {
            ClaudeThinkingFormatState.clear(key)
        }
    }

    @Test fun claudeThinkingFormatKey_preservesCaseSensitiveEndpointPathsAndModelIds() {
        val lowerCaseKey =
            ClaudeThinkingFormatState.key(
                configId = "",
                providerTypeId = "ANTHROPIC",
                apiEndpoint = "https://example.test/Claude/v1/messages",
                modelName = "Claude-Custom",
            )
        val upperCaseKey =
            ClaudeThinkingFormatState.key(
                configId = "",
                providerTypeId = "anthropic",
                apiEndpoint = "https://example.test/claude/v1/messages/",
                modelName = "claude-custom",
            )

        assertEquals("anthropic", lowerCaseKey.providerTypeId)
        assertEquals("https://example.test/Claude/v1/messages", lowerCaseKey.apiEndpoint)
        assertEquals("Claude-Custom", lowerCaseKey.modelName)
        org.junit.Assert.assertNotEquals(lowerCaseKey, upperCaseKey)
    }

    @Test fun requestSummary_preservesCustomReasoningEffort() {
        assertEquals(
            ThinkingRequestSummary.Effort("max"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI,
                modelName = "gpt-5.6",
                qualityLevel = 1,
                modelParameters = listOf(stringParameter("reasoning_effort", "max")),
            ),
        )
    }

    @Test fun requestSummary_treatsOpenAiNoneEffortAsDisabled() {
        listOf(true, false).forEach { enableThinking ->
            assertEquals(
                ThinkingRequestSummary.Disabled,
                ThinkingRequestSemantics.resolve(
                    providerType = ApiProviderType.OPENAI,
                    modelName = "gpt-5.6",
                    qualityLevel = 5,
                    modelParameters = listOf(stringParameter("reasoning_effort", "none")),
                    enableThinking = enableThinking,
                ),
            )
        }
    }

    @Test fun requestSummary_preservesProviderOverridesWhileGlobalThinkingIsOff() {
        val plainOpenAiCompatibleProviders =
            listOf(
                ApiProviderType.OLLAMA_CLOUD,
                ApiProviderType.MISTRAL,
                ApiProviderType.FOUR_ROUTER,
                ApiProviderType.BAIDU,
                ApiProviderType.XUNFEI,
                ApiProviderType.ZHIPU,
                ApiProviderType.BAICHUAN,
                ApiProviderType.IFLOW,
                ApiProviderType.INFINIAI,
                ApiProviderType.ALIPAY_BAILING,
                ApiProviderType.PPINFRA,
                ApiProviderType.NOVITA,
                ApiProviderType.OTHER,
            )
        plainOpenAiCompatibleProviders.forEach { providerType ->
            assertEquals(
                providerType.name,
                ThinkingRequestSummary.Effort("high"),
                ThinkingRequestSemantics.resolve(
                    providerType = providerType,
                    modelName = "openai-compatible-model",
                    qualityLevel = 5,
                    modelParameters = listOf(stringParameter("reasoning_effort", "high")),
                    enableThinking = false,
                ),
            )
            assertEquals(
                providerType.name,
                ThinkingRequestSummary.NotSent,
                ThinkingRequestSemantics.resolve(
                    providerType = providerType,
                    modelName = "openai-compatible-model",
                    qualityLevel = 5,
                    modelParameters = emptyList(),
                    enableThinking = false,
                ),
            )
        }
        assertEquals(
            ThinkingRequestSummary.CustomValue("   "),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OLLAMA_CLOUD,
                modelName = "openai-compatible-model",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("reasoning_effort", "   ")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(8_192),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.SILICONFLOW,
                modelName = "deepseek-ai/DeepSeek-R1",
                qualityLevel = 5,
                modelParameters = listOf(intParameter("thinking_budget", 8_192)),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.SILICONFLOW,
                modelName = "deepseek-ai/DeepSeek-V3.2",
                qualityLevel = 5,
                modelParameters = listOf(intParameter("thinking_budget", 8_192)),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI,
                modelName = "gpt-5.2",
                qualityLevel = 5,
                modelParameters = emptyList(),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("   "),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.NVIDIA,
                modelName = "openai/gpt-oss-120b",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("reasoning_effort", "   ")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-flash",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"includeThoughts\":true,\"thinkingBudget\":0}",
                            ParameterCategory.GENERATION,
                        )
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("{\"includeThoughts\":false}"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"includeThoughts\":false}",
                            ParameterCategory.GENERATION,
                        )
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.DEEPSEEK,
                modelName = "deepseek-chat",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter("thinking", "{\"type\":\"disabled\"}"),
                        stringParameter("reasoning_effort", "max"),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("custom"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.DEEPSEEK,
                modelName = "deepseek-chat",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter("thinking", "{\"type\":\"custom\"}"),
                        stringParameter("reasoning_effort", "max"),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.NVIDIA,
                modelName = "openai/gpt-oss-120b",
                qualityLevel = 1,
                modelParameters = listOf(stringParameter("reasoning_effort", "high")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.DEEPSEEK,
                modelName = "deepseek-chat",
                qualityLevel = 5,
                modelParameters = listOf(objectParameter("thinking", "{\"type\":\"enabled\"}")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ALIYUN,
                modelName = "qwen3.5-plus",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        booleanParameter("enable_thinking", false),
                        intParameter("thinking_budget", 32_768),
                        stringParameter("reasoning_effort", "max"),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("invalid"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ALIYUN,
                modelName = "qwen3.5-plus",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("enable_thinking", "invalid")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(8_192),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.SILICONFLOW,
                modelName = "deepseek-ai/DeepSeek-R1",
                qualityLevel = 1,
                modelParameters =
                    listOf(
                        booleanParameter("enable_thinking", true),
                        intParameter("thinking_budget", 8_192),
                        stringParameter("reasoning_effort", "max"),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.SILICONFLOW,
                modelName = "deepseek-ai/DeepSeek-R1",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        booleanParameter("enable_thinking", false),
                        intParameter("thinking_budget", 32_768),
                        stringParameter("reasoning_effort", "max"),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("invalid"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.SILICONFLOW,
                modelName = "deepseek-ai/DeepSeek-R1",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("enable_thinking", "invalid")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(16_384),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.ALIYUN,
                modelName = "qwen3.5-plus",
                qualityLevel = 1,
                modelParameters =
                    listOf(
                        booleanParameter("enable_thinking", true),
                        intParameter("thinking_budget", 16_384),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Enabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.SILICONFLOW,
                modelName = "deepseek-ai/DeepSeek-R1",
                qualityLevel = 1,
                modelParameters = listOf(booleanParameter("enable_thinking", true)),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 1,
                modelParameters =
                    listOf(
                        objectParameter(
                            apiName = "thinkingConfig",
                            value = "{\"includeThoughts\":true,\"thinkingLevel\":\"high\"}",
                            category = ParameterCategory.GENERATION,
                        )
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("max"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI,
                modelName = "gpt-5.2",
                qualityLevel = 1,
                modelParameters = listOf(stringParameter("reasoning_effort", "max")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(32_768),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"includeThoughts\":false,\"thinkingBudget\":32768}",
                            ParameterCategory.GENERATION,
                        )
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(8_192),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"includeThoughts\":true,\"thinkingBudget\":8192,\"thinkingLevel\":\"high\"}",
                            ParameterCategory.GENERATION,
                        )
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("not-json"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "not-json",
                            ParameterCategory.GENERATION,
                        )
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"thinkingLevel\":\"low\"}",
                            ParameterCategory.GENERATION,
                        ),
                        objectParameter(
                            "thinkingConfig",
                            "{\"thinkingLevel\":\"max\"}",
                            ParameterCategory.OTHER,
                        ),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-3.1-pro-preview",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"thinkingLevel\":\"max\"}",
                            ParameterCategory.OTHER,
                        )
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENROUTER,
                modelName = "openai/gpt-5.2",
                qualityLevel = 1,
                modelParameters = listOf(objectParameter("reasoning", "{\"effort\":\"high\"}")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.2",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter("reasoning", "{}"),
                        stringParameter("reasoning_effort", "low"),
                    ),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENROUTER,
                modelName = "openai/gpt-5.2",
                qualityLevel = 5,
                modelParameters = listOf(objectParameter("reasoning", "{}")),
                enableThinking = false,
            ),
        )
        assertEquals(
            ThinkingRequestSummary.NotSent,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI,
                isToolPkgProvider = true,
                modelName = "custom-toolpkg-model",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("reasoning_effort", "max")),
                enableThinking = false,
            ),
        )
    }

    @Test fun requestSummary_capsOpenRouterBudgetByMaxTokens() {
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(4_095),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENROUTER,
                modelName = "openrouter/auto",
                qualityLevel = 3,
                modelParameters = listOf(intParameter("max_tokens", 4_096)),
            ),
        )
    }

    @Test fun requestSummary_usesOpenRouterBudgetForNousPortal() {
        assertEquals(
            ThinkingRequestSummary.BudgetTokens(1_024),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.NOUS_PORTAL,
                modelName = "Hermes-4",
                qualityLevel = 2,
                modelParameters = emptyList(),
            ),
        )
    }

    @Test fun requestSummary_prioritizesExplicitOpenRouterDisabledState() {
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENROUTER,
                modelName = "openrouter/auto",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "reasoning",
                            "{\"enabled\":false,\"max_tokens\":0}",
                        )
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("\"false\""),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENROUTER,
                modelName = "openrouter/auto",
                qualityLevel = 5,
                modelParameters =
                    listOf(objectParameter("reasoning", "{\"enabled\":\"false\",\"effort\":\"high\"}")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("{\"enabled\":false}"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENROUTER,
                modelName = "openrouter/auto",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("reasoning", "{\"enabled\":false}")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("\"1024\""),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENROUTER,
                modelName = "openrouter/auto",
                qualityLevel = 5,
                modelParameters =
                    listOf(objectParameter("reasoning", "{\"max_tokens\":\"1024\"}")),
            ),
        )
    }

    @Test fun requestSummary_fallsBackFromBlankResponsesEffortToSelectedQuality() {
        listOf("{\"effort\":\"\"}", "{\"effort\":null}").forEach { reasoning ->
            assertEquals(
                ThinkingRequestSummary.Effort("max"),
                ThinkingRequestSemantics.resolve(
                    providerType = ApiProviderType.OPENAI_RESPONSES,
                    modelName = "gpt-5.6",
                    qualityLevel = 5,
                    modelParameters = listOf(objectParameter("reasoning", reasoning)),
                ),
            )
        }
        listOf("{}", "{\"effort\":\"\"}", "{\"effort\":null}").forEach { reasoning ->
            assertEquals(
                ThinkingRequestSummary.Effort("low"),
                ThinkingRequestSemantics.resolve(
                    providerType = ApiProviderType.OPENAI_RESPONSES,
                    modelName = "gpt-5.6",
                    qualityLevel = 5,
                    modelParameters =
                        listOf(
                            objectParameter("reasoning", reasoning),
                            stringParameter("reasoning_effort", "low"),
                        ),
                ),
            )
        }
        assertEquals(
            ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.6",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        stringParameter("reasoning", "legacy-string-value"),
                        stringParameter("reasoning_effort", "low"),
                    ),
            ),
        )
        listOf(
            listOf(objectParameter("reasoning", "{\"effort\":\"none\"}")),
            listOf(stringParameter("reasoning_effort", "none")),
            listOf(stringParameter("reasoning_effort", " none ")),
            listOf(
                objectParameter("reasoning", "{}"),
                stringParameter("reasoning_effort", "none"),
            ),
        ).forEach { parameters ->
            assertEquals(
                ThinkingRequestSummary.Disabled,
                ThinkingRequestSemantics.resolve(
                    providerType = ApiProviderType.OPENAI_RESPONSES,
                    modelName = "gpt-5.6",
                    qualityLevel = 5,
                    modelParameters = parameters,
                ),
            )
        }
        assertEquals(
            ThinkingRequestSummary.CustomValue(" none "),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.6",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter("reasoning", "{\"effort\":\" none \"}"),
                        stringParameter("reasoning_effort", "high"),
                    ),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("123"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.6",
                qualityLevel = 5,
                modelParameters = listOf(objectParameter("reasoning", "{\"effort\":123}")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.CustomValue("legacy-string-value"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.6",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("reasoning", "legacy-string-value")),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.Effort("low"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.6",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        stringParameter("reasoning", "{\"effort\":\"high\"}"),
                        stringParameter("reasoning_effort", "low"),
                    ),
            ),
        )
    }

    @Test fun requestSummary_reportsNotSentForToolPkgProviderWithoutCapabilityContract() {
        assertEquals(
            ThinkingRequestSummary.NotSent,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OTHER,
                providerTypeId = "sample_toolpkg_provider",
                isToolPkgProvider = true,
                modelName = "plugin-model",
                qualityLevel = 5,
                modelParameters = emptyList(),
            ),
        )
        assertEquals(
            ThinkingRequestSummary.NotSent,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OTHER,
                providerTypeId = "sample_toolpkg_provider",
                isToolPkgProvider = true,
                modelName = "plugin-model",
                qualityLevel = 5,
                modelParameters = emptyList(),
                enableThinking = false,
            ),
        )
    }

    @Test fun requestSummary_reportsNotSentForRetiredProviders() {
        val parameters = listOf(stringParameter("reasoning_effort", "high"))
        listOf(
            ApiProviderType.LMSTUDIO,
            ApiProviderType.OLLAMA,
            ApiProviderType.OPENAI_LOCAL,
            ApiProviderType.MNN,
            ApiProviderType.LLAMA_CPP,
        ).forEach { provider ->
            val config = ModelConfigSummary(
                id = "retired",
                name = "Retired",
                apiProviderType = provider,
                apiProviderTypeId = " ${provider.name.lowercase()} ",
            )
            for (enableThinking in listOf(true, false)) {
                assertEquals(
                    provider.name,
                    ThinkingRequestSummary.NotSent,
                    ThinkingRequestSemantics.resolve(
                        providerType = provider,
                        modelName = "legacy-model",
                        qualityLevel = 5,
                        modelParameters = parameters,
                        enableThinking = enableThinking,
                    ),
                )
                assertEquals(
                    provider.name,
                    ThinkingRequestSummary.NotSent,
                    ThinkingRequestSemantics.resolve(config, "legacy-model", 5, parameters, enableThinking),
                )
            }
        }
    }

    @Test fun requestSummary_reportsNotSentForUnknownProviderId() {
        assertEquals(
            ThinkingRequestSummary.NotSent,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OTHER,
                providerTypeId = "missing_provider",
                isToolPkgProvider = false,
                modelName = "missing-model",
                qualityLevel = 5,
                modelParameters = emptyList(),
            ),
        )
    }

    @Test fun requestSummary_reportsNotSentForBlankProviderId() {
        assertEquals(
            ThinkingRequestSummary.NotSent,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OTHER,
                providerTypeId = "",
                isToolPkgProvider = false,
                modelName = "missing-model",
                qualityLevel = 5,
                modelParameters = emptyList(),
            ),
        )
    }

    @Test fun requestSummary_respectsSiliconFlowDisabledOverride() {
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.SILICONFLOW,
                modelName = "deepseek-ai/DeepSeek-R1",
                qualityLevel = 5,
                modelParameters = listOf(booleanParameter("enable_thinking", false)),
            ),
        )
    }

    @Test fun requestSummary_respectsDeepseekThinkingObjectOverride() {
        assertEquals(
            ThinkingRequestSummary.Disabled,
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.DEEPSEEK,
                modelName = "deepseek-chat",
                qualityLevel = 5,
                modelParameters = listOf(objectParameter("thinking", "{\"type\":\"disabled\"}")),
            ),
        )
    }

    @Test fun requestSummary_preservesNonObjectThinkingParameterAsCustomValue() {
        val rawThinking = "{\"type\":\"enabled\"}"
        listOf(
            ApiProviderType.DEEPSEEK,
            ApiProviderType.MOONSHOT,
            ApiProviderType.MIMO,
        ).forEach { providerType ->
            assertEquals(
                ThinkingRequestSummary.CustomValue(rawThinking),
                ThinkingRequestSemantics.resolve(
                    providerType = providerType,
                    modelName = "custom-model",
                    qualityLevel = 5,
                    modelParameters = listOf(stringParameter("thinking", rawThinking)),
                ),
            )
        }
    }

    @Test fun requestSummary_matchesProviderSpecificTextAndBudgetSerialization() {
        val paddedEffort = " high "
        listOf(true, false).forEach { enableThinking ->
            assertEquals(
                ThinkingRequestSummary.CustomValue(paddedEffort),
                ThinkingRequestSemantics.resolve(
                    providerType = ApiProviderType.OPENAI,
                    modelName = "gpt-5.6",
                    qualityLevel = 5,
                    modelParameters = listOf(stringParameter("reasoning_effort", paddedEffort)),
                    enableThinking = enableThinking,
                ),
            )
        }
        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.6",
                qualityLevel = 5,
                modelParameters = listOf(stringParameter("reasoning_effort", paddedEffort)),
            ),
        )
        listOf(ApiProviderType.MOONSHOT, ApiProviderType.MIMO).forEach { providerType ->
            assertEquals(
                ThinkingRequestSummary.Effort("max"),
                ThinkingRequestSemantics.resolve(
                    providerType = providerType,
                    modelName = "custom-model",
                    qualityLevel = 1,
                    modelParameters =
                        listOf(
                            objectParameter("thinking", "{\"type\":\"enabled\"}"),
                            stringParameter("reasoning_effort", "max"),
                        ),
                ),
            )
            assertEquals(
                ThinkingRequestSummary.Disabled,
                ThinkingRequestSemantics.resolve(
                    providerType = providerType,
                    modelName = "custom-model",
                    qualityLevel = 5,
                    modelParameters =
                        listOf(
                            objectParameter("thinking", "{\"type\":\"disabled\"}"),
                            stringParameter("reasoning_effort", "max"),
                        ),
                ),
            )
        }

        assertEquals(
            ThinkingRequestSummary.Effort("high"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.DOUBAO,
                modelName = "doubao-seed-1-6-thinking",
                qualityLevel = 1,
                modelParameters = listOf(stringParameter("reasoning_effort", "high")),
            ),
        )

        assertEquals(
            ThinkingRequestSummary.CustomValue("\"0\""),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.GOOGLE,
                modelName = "gemini-2.5-flash",
                qualityLevel = 5,
                modelParameters =
                    listOf(
                        objectParameter(
                            "thinkingConfig",
                            "{\"thinkingBudget\":\"0\"}",
                            ParameterCategory.GENERATION,
                        )
                    ),
            ),
        )
    }

    @Test fun requestSummary_handlesNonPrimitiveReasoningField() {
        assertEquals(
            ThinkingRequestSummary.CustomValue("{\"custom\":true}"),
            ThinkingRequestSemantics.resolve(
                providerType = ApiProviderType.OPENAI_RESPONSES,
                modelName = "gpt-5.6",
                qualityLevel = 3,
                modelParameters =
                    listOf(objectParameter("reasoning", "{\"effort\":{\"custom\":true}}")),
            ),
        )
    }

    private fun stringParameter(
        apiName: String,
        value: String,
        category: ParameterCategory = ParameterCategory.OTHER,
    ) =
        ModelParameter(
            id = apiName,
            name = apiName,
            apiName = apiName,
            defaultValue = value,
            currentValue = value,
            isEnabled = true,
            valueType = ParameterValueType.STRING,
            category = category,
        )

    private fun intParameter(apiName: String, value: Int) =
        ModelParameter(
            id = apiName,
            name = apiName,
            apiName = apiName,
            defaultValue = value,
            currentValue = value,
            isEnabled = true,
            valueType = ParameterValueType.INT,
            category = ParameterCategory.OTHER,
        )

    private fun booleanParameter(apiName: String, value: Boolean) =
        ModelParameter(
            id = apiName,
            name = apiName,
            apiName = apiName,
            defaultValue = value,
            currentValue = value,
            isEnabled = true,
            valueType = ParameterValueType.BOOLEAN,
            category = ParameterCategory.OTHER,
        )

    private fun objectParameter(
        apiName: String,
        value: String,
        category: ParameterCategory = ParameterCategory.OTHER,
    ) =
        ModelParameter(
            id = apiName,
            name = apiName,
            apiName = apiName,
            defaultValue = value,
            currentValue = value,
            isEnabled = true,
            valueType = ParameterValueType.OBJECT,
            category = category,
        )
}
