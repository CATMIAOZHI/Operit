package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.ModelConfigSummary
import com.ai.assistance.operit.data.model.ModelProtocol
import com.ai.assistance.operit.data.model.protocolSettingsForModel
import com.ai.assistance.operit.data.model.supportsModelProtocolOverrides
import com.ai.assistance.operit.data.model.withModelProtocol
import com.ai.assistance.operit.data.model.ParameterCategory
import com.ai.assistance.operit.data.model.ParameterValueType
import com.ai.assistance.operit.data.preferences.ApiPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

internal enum class ClaudeThinkingFormat { ADAPTIVE, ENABLED }

internal data class ClaudeThinkingFormatKey(
    val configId: String,
    val providerTypeId: String,
    val apiEndpoint: String,
    val modelName: String,
)

internal object ClaudeThinkingFormatState {
    private val mutableFormats = MutableStateFlow<Map<ClaudeThinkingFormatKey, ClaudeThinkingFormat>>(emptyMap())
    val formats: StateFlow<Map<ClaudeThinkingFormatKey, ClaudeThinkingFormat>> =
        mutableFormats.asStateFlow()

    fun key(
        configId: String,
        providerTypeId: String,
        apiEndpoint: String,
        modelName: String,
    ): ClaudeThinkingFormatKey {
        val normalizedConfigId = configId.trim()
        return ClaudeThinkingFormatKey(
            configId = normalizedConfigId,
            providerTypeId =
                providerTypeId.trim().lowercase().takeIf { normalizedConfigId.isEmpty() }.orEmpty(),
            apiEndpoint = apiEndpoint.trim().trimEnd('/'),
            modelName = modelName.trim(),
        )
    }

    fun get(key: ClaudeThinkingFormatKey): ClaudeThinkingFormat? = mutableFormats.value[key]

    fun transitionAfterFailure(
        key: ClaudeThinkingFormatKey,
        failedFormat: ClaudeThinkingFormat,
    ): ClaudeThinkingFormat {
        val fallbackFormat =
            if (failedFormat == ClaudeThinkingFormat.ADAPTIVE) {
                ClaudeThinkingFormat.ENABLED
            } else {
                ClaudeThinkingFormat.ADAPTIVE
            }
        val updatedFormats =
            mutableFormats.updateAndGet { formats ->
                val current = formats[key]
                if (current == null || current == failedFormat) {
                    formats + (key to fallbackFormat)
                } else {
                    formats
                }
            }
        return updatedFormats.getValue(key)
    }

    fun clear(key: ClaudeThinkingFormatKey) {
        mutableFormats.update { it - key }
    }
}

sealed interface ThinkingRequestSummary {
    data class Effort(val value: String) : ThinkingRequestSummary

    data class BudgetTokens(val value: Int) : ThinkingRequestSummary

    data class CustomValue(val value: String) : ThinkingRequestSummary

    data object Enabled : ThinkingRequestSummary

    data object Disabled : ThinkingRequestSummary

    data object NotSent : ThinkingRequestSummary
}

/**
 * Resolves the effective thinking control that request builders send for the active provider.
 *
 * Provider request builders use the same effort/budget helpers below. The menu uses [resolve]
 * with the same persisted model parameters, so it does not claim that every provider receives the
 * global Low/Medium/High/X-High/Max preference unchanged.
 */
object ThinkingRequestSemantics {
    private val openRouterBudgets = listOf<Int?>(null, 1_024, 16_000, 32_000, 64_000)
    private val siliconFlowBudgets = listOf<Int?>(null, 4_096, 8_192, 16_384, 32_768)

    /** Menus resolve the selected model through the same protocol mapping as the service factory. */
    fun resolve(
        config: ModelConfigSummary,
        modelName: String,
        qualityLevel: Int,
        modelParameters: List<ModelParameter<*>>,
        enableThinking: Boolean = true,
        isToolPkgProvider: Boolean = false,
    ): ThinkingRequestSummary {
        if (ApiProviderType.isRetiredId(config.apiProviderTypeId)) {
            return ThinkingRequestSummary.NotSent
        }
        val runtime = ModelConfigData(
            id = config.id,
            name = config.name,
            apiProviderType = config.apiProviderType,
            apiProviderTypeId = config.apiProviderTypeId,
            apiEndpoint = config.apiEndpoint,
            modelName = modelName,
            modelProtocolSettings = config.modelProtocolSettings,
        ).withModelProtocol()
        if (!isToolPkgProvider &&
            supportsModelProtocolOverrides(config.apiProviderTypeId) &&
            // OpenCode Go without a protocol of the model's own sends the same requests.
            (runtime.protocolSettingsForModel(modelName).protocol == ModelProtocol.CHAT_REASONING ||
                runtime.apiProviderType == ApiProviderType.OPENCODE_GO)
        ) {
            return resolveOpenAiChatReasoningEffortOverride(modelParameters)
                ?: declaredCatalogReasoningEffort(
                    if (enableThinking) ApiPreferences.thinkingQualityEffort(qualityLevel) else "none",
                    runtime.protocolSettingsForModel(modelName).reasoningEfforts,
                )?.let { if (it == "none") ThinkingRequestSummary.Disabled else textSummary(it) }
                ?: ThinkingRequestSummary.NotSent
        }
        // The Zen free tier serves both transports behind one provider type and each one carries the
        // effort in a different field: its Responses models keep reasoning.effort, its chat models a
        // flat reasoning_effort. Resolve through the transport the request builder will pick, or the
        // menu would report the chat field while the body carried the reasoning object (or the
        // automatic level) instead.
        val protocolSettings = runtime.protocolSettingsForModel(modelName)
        if (!isToolPkgProvider &&
            runtime.apiProviderType == ApiProviderType.OPENCODE_ZEN_FREE &&
            OpenCodeZenFree.usesResponses(modelName, protocolSettings.protocol)
        ) {
            // A caller-supplied effort is preserved verbatim by the Responses builder.
            resolveResponsesOverride(modelParameters)?.let { return it }
            if (!enableThinking) {
                return ThinkingRequestSummary.Disabled
            }
            val effort = defaultReasoningEffort(ApiProviderType.OPENCODE_ZEN_FREE, qualityLevel)!!
            return declaredCatalogReasoningEffort(effort, protocolSettings.reasoningEfforts)
                ?.let(::textSummary)
                ?: ThinkingRequestSummary.NotSent
        }
        val summary =
            resolve(
                providerType = runtime.apiProviderType,
                providerTypeId = runtime.apiProviderTypeId,
                isToolPkgProvider = isToolPkgProvider,
                configId = runtime.id,
                apiEndpoint = runtime.apiEndpoint,
                modelName = runtime.modelName,
                qualityLevel = qualityLevel,
                modelParameters = modelParameters,
                enableThinking = enableThinking,
            )
        val declaredEfforts = runtime.protocolSettingsForModel(modelName).reasoningEfforts
        // Providers with per-model protocol settings already clamp through them. The Zen free tier
        // has no overrides but still receives its models' catalog entries, so it clamps the same way;
        // a model the catalog does not know keeps the caller's choice, as the request builders do.
        val clampsToCatalog =
            runtime.apiProviderType in effortCatalogProviderTypes &&
                declaredEfforts != null &&
                (supportsModelProtocolOverrides(config.apiProviderTypeId) ||
                    runtime.apiProviderType == ApiProviderType.OPENCODE_ZEN_FREE)
        if (isToolPkgProvider || !clampsToCatalog) {
            return summary
        }
        return declaredCatalogEffortSummary(
            summary,
            runtime.apiProviderType,
            declaredEfforts,
            modelParameters,
        )
    }

    fun resolve(
        providerType: ApiProviderType,
        providerTypeId: String = providerType.name,
        isToolPkgProvider: Boolean = false,
        configId: String = "",
        apiEndpoint: String = "",
        modelName: String,
        qualityLevel: Int,
        modelParameters: List<ModelParameter<*>>,
        enableThinking: Boolean = true,
    ): ThinkingRequestSummary {
        // ToolPkg handlers receive the toggle, but each script decides whether and how to map it
        // into a downstream provider request. Without a capability contract, no request control can
        // be claimed here.
        if (isToolPkgProvider) {
            return ThinkingRequestSummary.NotSent
        }
        val effectiveProviderType = ApiProviderType.fromProviderTypeId(providerTypeId)
        if (effectiveProviderType?.isRetired == true) {
            return ThinkingRequestSummary.NotSent
        }
        if (!enableThinking) {
            val preservedOverride =
                when (effectiveProviderType) {
                    ApiProviderType.COMMAND_CODE ->
                        enabledRawTextParameter(modelParameters, "reasoning_effort")
                            ?.let { CommandCodePolicy.effort(modelName, it) }
                            ?.let(::textSummary) ?: ThinkingRequestSummary.NotSent
                    ApiProviderType.GROK_ACCOUNT ->
                        enabledRawTextParameter(modelParameters, "reasoning_effort")
                            ?.let { GrokAccountPolicy.effort(modelName, it) }
                            ?.let(::textSummary) ?: ThinkingRequestSummary.NotSent
                    ApiProviderType.OPENAI,
                    ApiProviderType.OPENAI_GENERIC,
                    ApiProviderType.OPENCODE_ZEN_FREE,
                    ApiProviderType.OPENCODE_GO ->
                        resolveOpenAiChatReasoningEffortOverride(modelParameters)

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
                    ApiProviderType.OTHER ->
                        enabledRawTextParameter(modelParameters, "reasoning_effort")
                            ?.let(::textSummary)
                            ?: ThinkingRequestSummary.NotSent

                    ApiProviderType.OPENAI_CODEX,
                    ApiProviderType.OPENAI_RESPONSES,
                    ApiProviderType.OPENAI_RESPONSES_GENERIC ->
                        resolveResponsesOverride(modelParameters)

                    ApiProviderType.OPENROUTER,
                    ApiProviderType.NOUS_PORTAL ->
                        resolveOpenRouterOverride(modelParameters)

                    ApiProviderType.DEEPSEEK ->
                        resolveDeepseekOverrideWhenThinkingDisabled(modelParameters)

                    ApiProviderType.NVIDIA ->
                        enabledRawTextParameter(modelParameters, "reasoning_effort")
                            ?.let(::textSummary)

                    ApiProviderType.ALIYUN ->
                        resolveAliyunThinkingOverride(modelParameters)

                    ApiProviderType.SILICONFLOW ->
                        resolveSiliconFlowOverrideWhenThinkingDisabled(modelName, modelParameters)

                    ApiProviderType.GOOGLE_ANTIGRAVITY -> ThinkingRequestSummary.Effort(
                        antigravityShownEffort(modelName, qualityLevel, false, modelParameters))
                    ApiProviderType.GOOGLE,
                    ApiProviderType.GEMINI_GENERIC ->
                        if (isGemini37FlashModel(modelName)) {
                            ThinkingRequestSummary.Effort("low")
                        } else {
                            resolveGeminiNativeThinkingConfigOverride(modelParameters)
                        }

                    else -> null
                }
            return preservedOverride ?: ThinkingRequestSummary.Disabled
        }
        effectiveProviderType ?: return ThinkingRequestSummary.NotSent
        return when (effectiveProviderType) {
            ApiProviderType.COMMAND_CODE ->
                CommandCodePolicy.effort(modelName,
                    enabledRawTextParameter(modelParameters, "reasoning_effort")
                        ?: ApiPreferences.thinkingQualityEffort(qualityLevel))
                    ?.let(::textSummary) ?: ThinkingRequestSummary.NotSent
            ApiProviderType.GROK_ACCOUNT ->
                GrokAccountPolicy.effort(modelName,
                    enabledRawTextParameter(modelParameters, "reasoning_effort")
                        ?: ApiPreferences.thinkingQualityEffort(qualityLevel))
                    ?.let(::textSummary) ?: ThinkingRequestSummary.NotSent
            ApiProviderType.OPENAI,
            ApiProviderType.OPENAI_GENERIC,
            ApiProviderType.OPENCODE_ZEN_FREE,
            ApiProviderType.OPENCODE_GO ->
                resolveOpenAiChatReasoningEffortOverride(modelParameters)
                    ?: ThinkingRequestSummary.Effort(
                        defaultReasoningEffort(effectiveProviderType, qualityLevel)!!,
                    )

            ApiProviderType.OPENAI_CODEX,
            ApiProviderType.OPENAI_RESPONSES,
            ApiProviderType.OPENAI_RESPONSES_GENERIC ->
                resolveResponsesOverride(modelParameters)
                    ?: ThinkingRequestSummary.Effort(
                        defaultReasoningEffort(effectiveProviderType, qualityLevel)!!,
                    )

            ApiProviderType.DEEPSEEK -> {
                when (val override = resolveThinkingObjectOverride(modelParameters)) {
                    ThinkingRequestSummary.Disabled,
                    is ThinkingRequestSummary.CustomValue -> return override
                    else -> Unit
                }
                enabledRawTextParameter(modelParameters, "reasoning_effort")
                    ?.let(::textSummary)
                    ?: ThinkingRequestSummary.Effort(
                        defaultReasoningEffort(effectiveProviderType, qualityLevel)!!,
                    )
            }

            ApiProviderType.NVIDIA ->
                enabledRawTextParameter(modelParameters, "reasoning_effort")
                    ?.let(::textSummary)
                    ?: if (modelName.contains("gpt-oss", ignoreCase = true)) {
                        ThinkingRequestSummary.Effort(
                            defaultReasoningEffort(effectiveProviderType, qualityLevel)!!,
                        )
                    } else {
                        ThinkingRequestSummary.Enabled
                    }

            ApiProviderType.SILICONFLOW -> {
                when (val override = resolveBooleanParameter(modelParameters, "enable_thinking")) {
                    ThinkingRequestSummary.Disabled,
                    is ThinkingRequestSummary.CustomValue -> return override
                    else -> Unit
                }
                enabledParameter(modelParameters, "thinking_budget")
                    ?.currentValue
                    ?.let(::valueSummary)
                    ?: defaultBudgetTokens(
                        effectiveProviderType,
                        qualityLevel,
                        enabledMaxTokens(modelParameters),
                    )?.let(ThinkingRequestSummary::BudgetTokens)
                    ?: ThinkingRequestSummary.Enabled
            }

            ApiProviderType.OPENROUTER,
            ApiProviderType.NOUS_PORTAL ->
                resolveOpenRouterOverride(modelParameters)
                    ?: defaultBudgetTokens(
                        effectiveProviderType,
                        qualityLevel,
                        enabledMaxTokens(modelParameters),
                    )?.let(ThinkingRequestSummary::BudgetTokens)
                    ?: ThinkingRequestSummary.Enabled

            ApiProviderType.ALIYUN ->
                resolveAliyunThinkingOverride(modelParameters) ?: ThinkingRequestSummary.Enabled

            ApiProviderType.ANTHROPIC,
            ApiProviderType.ANTHROPIC_GENERIC -> {
                val thinkingOverride = resolveAnthropicThinkingOverride(modelParameters)
                val runtimeFormat =
                    ClaudeThinkingFormatState.get(
                        ClaudeThinkingFormatState.key(
                            configId = configId,
                            providerTypeId = providerTypeId,
                            apiEndpoint = apiEndpoint,
                            modelName = modelName,
                        )
                    )
                when (thinkingOverride) {
                    ThinkingRequestSummary.Disabled,
                    is ThinkingRequestSummary.BudgetTokens,
                    is ThinkingRequestSummary.CustomValue -> thinkingOverride
                    else ->
                        resolveAnthropicOutputConfigOverride(modelParameters)
                            ?: thinkingOverride
                            ?: if (
                                runtimeFormat == ClaudeThinkingFormat.ADAPTIVE ||
                                    runtimeFormat == null && prefersClaudeAdaptiveThinkingModel(modelName)
                            ) {
                                ThinkingRequestSummary.Enabled
                            } else {
                                ThinkingRequestSummary.BudgetTokens(
                                    resolveClaudeThinkingBudgetTokens(
                                        modelParameters = modelParameters,
                                        maxTokens =
                                            resolveClaudeEffectiveMaxTokens(
                                                providerType = effectiveProviderType,
                                                modelName = modelName,
                                                modelParameters = modelParameters,
                                            ),
                                    )
                                )
                            }
                }
            }

            ApiProviderType.GOOGLE_ANTIGRAVITY -> ThinkingRequestSummary.Effort(
                antigravityShownEffort(modelName, qualityLevel, true, modelParameters))
            ApiProviderType.GOOGLE,
            ApiProviderType.GEMINI_GENERIC ->
                resolveGeminiNativeThinkingConfigOverride(modelParameters)
                    ?: resolveGeminiThinkingOverride(modelParameters)
                    ?: ThinkingRequestSummary.Enabled

            ApiProviderType.MOONSHOT,
            ApiProviderType.MIMO ->
                resolveKimiThinkingOverride(modelParameters) ?: ThinkingRequestSummary.Enabled

            ApiProviderType.DOUBAO ->
                enabledRawTextParameter(modelParameters, "reasoning_effort")
                    ?.let(::textSummary)
                    ?: ThinkingRequestSummary.Enabled

            else ->
                enabledRawTextParameter(modelParameters, "reasoning_effort")
                    ?.let(::textSummary)
                    ?: ThinkingRequestSummary.NotSent
        }
    }

    fun defaultReasoningEffort(providerType: ApiProviderType, qualityLevel: Int): String? {
        val effort = ApiPreferences.thinkingQualityEffort(qualityLevel)
        return when (providerType) {
            ApiProviderType.DEEPSEEK -> normalizeDeepseekEffort(effort)
            ApiProviderType.GROK_ACCOUNT,
            ApiProviderType.COMMAND_CODE,
            ApiProviderType.OPENCODE_ZEN_FREE,
            ApiProviderType.OPENCODE_GO -> effort
            ApiProviderType.OPENAI,
            ApiProviderType.OPENAI_GENERIC,
            ApiProviderType.OPENAI_CODEX,
            ApiProviderType.OPENAI_RESPONSES,
            ApiProviderType.OPENAI_RESPONSES_GENERIC,
            ApiProviderType.NVIDIA -> effort
            else -> null
        }
    }

    /** Use declared levels when available; otherwise send the user's chosen effort unchanged. */
    fun catalogReasoningEffort(preferred: String, supported: List<String>): String? {
        if (supported.isEmpty()) return preferred
        if (preferred == "none") return "none".takeIf { it in supported }
        // "ultra" only arrives from explicit subagent requests and is a maximum ask, so it clamps
        // to the highest declared level instead of being dropped.
        val ordered = listOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra")
        val available = ordered.filter { it in supported }
        if (available.isEmpty()) return preferred
        val requested = ordered.indexOf(preferred)
        if (requested < 0) return null
        return available.firstOrNull { ordered.indexOf(it) >= requested } ?: available.lastOrNull()
    }

    /**
     * Effort for a models.dev catalog entry, where the entry's own silence differs from a declared
     * control surface: a null list means the entry never describes effort, so the caller's choice
     * passes through; an empty list means the entry lists no effort values (it may list another
     * control such as a toggle or budget), so no effort parameter may be sent.
     */
    fun declaredCatalogReasoningEffort(preferred: String, declared: List<String>?): String? =
        when {
            declared == null -> preferred
            declared.isEmpty() -> null
            else -> catalogReasoningEffort(preferred, declared)
        }

    /**
     * Chat and Responses builders clamp an automatically chosen effort to the catalog, so the menu
     * has to report the same value instead of the raw slider level.
     */
    private fun declaredCatalogEffortSummary(
        summary: ThinkingRequestSummary,
        providerType: ApiProviderType,
        declared: List<String>?,
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary {
        if (declared == null || providerType !in effortCatalogProviderTypes) return summary
        // Explicit parameters reach the provider unchanged, so the menu reports them as they are.
        if (explicitEffortSummary(providerType, modelParameters) != null) return summary
        val effort = (summary as? ThinkingRequestSummary.Effort)?.value ?: return summary
        return declaredCatalogReasoningEffort(effort, declared)?.let(::textSummary)
            ?: ThinkingRequestSummary.NotSent
    }

    private fun explicitEffortSummary(
        providerType: ApiProviderType,
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? =
        when (providerType) {
            ApiProviderType.OPENAI,
            ApiProviderType.OPENAI_GENERIC,
            ApiProviderType.OPENCODE_ZEN_FREE,
            ApiProviderType.OPENCODE_GO ->
                resolveOpenAiChatReasoningEffortOverride(modelParameters)
            ApiProviderType.OPENAI_RESPONSES, ApiProviderType.OPENAI_RESPONSES_GENERIC ->
                resolveResponsesOverride(modelParameters)
            else -> null
        }

    private val effortCatalogProviderTypes =
        setOf(
            ApiProviderType.OPENAI,
            ApiProviderType.OPENAI_GENERIC,
            ApiProviderType.OPENAI_RESPONSES,
            ApiProviderType.OPENAI_RESPONSES_GENERIC,
            ApiProviderType.OPENCODE_ZEN_FREE,
            ApiProviderType.OPENCODE_GO,
        )

    /** Whether [providerType]'s requests send a model's catalog thinking levels. */
    fun readsCatalogEfforts(providerType: ApiProviderType?): Boolean =
        providerType in effortCatalogProviderTypes

    fun normalizeDeepseekEffort(effort: String): String =
        when (effort) {
            "low" -> "low"
            "medium", "high" -> "high"
            "xhigh", "max" -> "max"
            else -> effort
        }

    fun defaultBudgetTokens(
        providerType: ApiProviderType,
        qualityLevel: Int,
        maxTokens: Int?,
    ): Int? {
        val budgets =
            when (providerType) {
                ApiProviderType.OPENROUTER,
                ApiProviderType.NOUS_PORTAL -> openRouterBudgets
                ApiProviderType.SILICONFLOW -> siliconFlowBudgets
                else -> return null
            }
        val index =
            qualityLevel.coerceIn(
                ApiPreferences.MIN_THINKING_QUALITY_LEVEL,
                ApiPreferences.MAX_THINKING_QUALITY_LEVEL,
            ) - ApiPreferences.MIN_THINKING_QUALITY_LEVEL
        val requestedBudget = budgets[index] ?: return null
        val cappedBudget =
            maxTokens?.takeIf { it > 1 }?.let { minOf(requestedBudget, it - 1) }
                ?: requestedBudget
        return cappedBudget.takeIf { it > 0 }
    }

    fun enabledMaxTokens(modelParameters: List<ModelParameter<*>>): Int? =
        (modelParameters.firstOrNull { it.apiName == "max_tokens" && it.isEnabled }
            ?.currentValue as? Number)
            ?.toInt()
            ?.takeIf { it > 1 }

    private fun resolveResponsesOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val separateEffort =
            enabledTextParameter(modelParameters, "reasoning_effort")
                ?.takeIf { it.isNotBlank() }
        val reasoningParameter = enabledParameter(modelParameters, "reasoning")
        if (reasoningParameter != null) {
            val raw = reasoningParameter.currentValue.toString().trim()
            if (reasoningParameter.valueType != ParameterValueType.OBJECT) {
                return separateEffort?.let(::responsesEffortSummary)
                    ?: ThinkingRequestSummary.CustomValue(raw)
            }
            val reasoningObject = parseObject(raw)
                ?: return separateEffort?.let(::responsesEffortSummary)
                    ?: ThinkingRequestSummary.CustomValue(raw)
            reasoningObject["effort"]?.let { effortElement ->
                val effortPrimitive = effortElement as? JsonPrimitive
                    ?: return ThinkingRequestSummary.CustomValue(effortElement.toString())
                val rawEffort = effortPrimitive.contentOrNull
                if (rawEffort.isNullOrBlank()) {
                    return separateEffort?.let(::responsesEffortSummary)
                }
                if (!effortPrimitive.isString) {
                    return ThinkingRequestSummary.CustomValue(effortElement.toString())
                }
                return if (rawEffort == "none") {
                    ThinkingRequestSummary.Disabled
                } else {
                    textSummary(rawEffort)
                }
            }
            return separateEffort?.let(::responsesEffortSummary)
        }

        return separateEffort?.let(::responsesEffortSummary)
    }

    private fun resolveOpenRouterOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val parameter = enabledParameter(modelParameters, "reasoning") ?: return null
        val raw = parameter.currentValue.toString().trim()
        if (parameter.valueType != ParameterValueType.OBJECT) {
            return ThinkingRequestSummary.CustomValue(raw)
        }
        val reasoningObject = parseObject(raw)
            ?: return ThinkingRequestSummary.CustomValue(raw)

        reasoningObject["enabled"]?.let { enabledElement ->
            val enabledPrimitive = enabledElement as? JsonPrimitive
            if (enabledPrimitive == null || enabledPrimitive.isString) {
                return ThinkingRequestSummary.CustomValue(enabledElement.toString())
            }
            val enabled = enabledPrimitive.booleanOrNull
            if (enabled == false) {
                return ThinkingRequestSummary.Disabled
            }
            if (enabled == null) {
                return ThinkingRequestSummary.CustomValue(enabledElement.toString())
            }
        }
        reasoningObject["effort"]?.let { effortElement ->
            val effort = (effortElement as? JsonPrimitive)?.contentOrNull?.trim()
            return if (!effort.isNullOrEmpty()) {
                ThinkingRequestSummary.Effort(effort)
            } else {
                ThinkingRequestSummary.CustomValue(effortElement.toString())
            }
        }
        reasoningObject["max_tokens"]?.let { budgetElement ->
            val budgetPrimitive = budgetElement as? JsonPrimitive
            return budgetPrimitive?.takeUnless { it.isString }?.intOrNull
                ?.let(ThinkingRequestSummary::BudgetTokens)
                ?: ThinkingRequestSummary.CustomValue(budgetElement.toString())
        }
        if (reasoningObject["enabled"] != null) {
            return ThinkingRequestSummary.Enabled
        }
        return null
    }

    private fun resolveDeepseekOverrideWhenThinkingDisabled(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val thinkingOverride = resolveThinkingObjectOverride(modelParameters) ?: return null
        return when (thinkingOverride) {
            ThinkingRequestSummary.Enabled,
            is ThinkingRequestSummary.BudgetTokens ->
                enabledRawTextParameter(modelParameters, "reasoning_effort")
                    ?.let(::textSummary)
                    ?: thinkingOverride

            else -> thinkingOverride
        }
    }

    private fun resolveSiliconFlowOverrideWhenThinkingDisabled(
        modelName: String,
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val enabledOverride = resolveBooleanParameter(modelParameters, "enable_thinking")
        return when {
            enabledOverride == null && siliconFlowSupportsThinkingToggle(modelName) -> null
            enabledOverride == null ->
                enabledParameter(modelParameters, "thinking_budget")
                    ?.currentValue
                    ?.let(::valueSummary)
                    ?: enabledRawTextParameter(modelParameters, "reasoning_effort")
                        ?.let(::textSummary)

            enabledOverride == ThinkingRequestSummary.Enabled ->
                enabledParameter(modelParameters, "thinking_budget")
                    ?.currentValue
                    ?.let(::valueSummary)
                    ?: enabledRawTextParameter(modelParameters, "reasoning_effort")
                        ?.let(::textSummary)
                    ?: ThinkingRequestSummary.Enabled

            else -> enabledOverride
        }
    }

    private fun resolveGeminiNativeThinkingConfigOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val parameter =
            modelParameters.lastOrNull {
                it.apiName == "thinkingConfig" &&
                    it.isEnabled &&
                    it.category != ParameterCategory.OTHER
                }
                ?: return null
        val raw = parameter.currentValue.toString().trim()
        if (parameter.valueType != ParameterValueType.OBJECT) {
            return ThinkingRequestSummary.CustomValue(raw)
        }
        val thinkingConfig = parseObject(raw)
            ?: return ThinkingRequestSummary.CustomValue(raw)

        thinkingConfig["thinkingBudget"]?.let { budgetElement ->
            val budgetPrimitive = budgetElement as? JsonPrimitive
            val budget = budgetPrimitive?.takeUnless { it.isString }?.intOrNull
                ?: return ThinkingRequestSummary.CustomValue(budgetElement.toString())
            return geminiBudgetSummary(budget)
        }
        thinkingConfig["thinkingLevel"]?.let { levelElement ->
            val level = (levelElement as? JsonPrimitive)?.contentOrNull?.trim()
            return if (!level.isNullOrEmpty()) {
                ThinkingRequestSummary.Effort(level)
            } else {
                ThinkingRequestSummary.CustomValue(levelElement.toString())
            }
        }
        return ThinkingRequestSummary.CustomValue(raw)
    }

    private fun resolveThinkingObjectOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val parameter = enabledParameter(modelParameters, "thinking") ?: return null
        val raw = parameter.currentValue.toString().trim()
        if (parameter.valueType != ParameterValueType.OBJECT) {
            return ThinkingRequestSummary.CustomValue(raw)
        }
        val thinkingObject = parseObject(raw)
            ?: return ThinkingRequestSummary.CustomValue(raw)
        val typeElement = thinkingObject["type"]
            ?: return ThinkingRequestSummary.CustomValue(raw)
        val type = (typeElement as? JsonPrimitive)?.contentOrNull?.trim()
            ?: return ThinkingRequestSummary.CustomValue(typeElement.toString())
        return when (type.lowercase()) {
            "enabled" -> ThinkingRequestSummary.Enabled
            "disabled" -> ThinkingRequestSummary.Disabled
            else -> ThinkingRequestSummary.CustomValue(type)
        }
    }

    private fun resolveKimiThinkingOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val thinkingOverride = resolveThinkingObjectOverride(modelParameters)
        when (thinkingOverride) {
            ThinkingRequestSummary.Disabled,
            is ThinkingRequestSummary.CustomValue -> return thinkingOverride
            else -> Unit
        }
        return enabledRawTextParameter(modelParameters, "reasoning_effort")
            ?.let(::textSummary)
            ?: thinkingOverride
    }

    private fun resolveAnthropicThinkingOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val parameter = enabledParameter(modelParameters, "thinking") ?: return null
        val raw = parameter.currentValue.toString().trim()
        val thinkingObject = parseObject(raw) ?: return null
        val typeElement = thinkingObject["type"]
            ?: return ThinkingRequestSummary.CustomValue(raw)
        val type = (typeElement as? JsonPrimitive)?.contentOrNull?.trim()
            ?: return ThinkingRequestSummary.CustomValue(typeElement.toString())
        return when (type.lowercase()) {
            "disabled" -> ThinkingRequestSummary.Disabled
            "adaptive" -> ThinkingRequestSummary.Enabled
            "enabled" -> {
                val budgetElement = thinkingObject["budget_tokens"]
                    ?: return ThinkingRequestSummary.Enabled
                val budgetPrimitive = budgetElement as? JsonPrimitive
                budgetPrimitive?.takeUnless { it.isString }?.intOrNull
                    ?.let(ThinkingRequestSummary::BudgetTokens)
                    ?: ThinkingRequestSummary.CustomValue(budgetElement.toString())
            }
            else -> ThinkingRequestSummary.CustomValue(type)
        }
    }

    private fun resolveAnthropicOutputConfigOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val parameter = enabledParameter(modelParameters, "output_config") ?: return null
        val outputConfig = parseObject(parameter.currentValue.toString().trim()) ?: return null
        val effortElement = outputConfig["effort"] ?: return null
        val effort = (effortElement as? JsonPrimitive)?.contentOrNull?.trim()
        return if (!effort.isNullOrEmpty()) {
            ThinkingRequestSummary.Effort(effort)
        } else {
            ThinkingRequestSummary.CustomValue(effortElement.toString())
        }
    }

    private fun resolveAliyunThinkingOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val enabledOverride = resolveBooleanParameter(modelParameters, "enable_thinking")
        when (enabledOverride) {
            ThinkingRequestSummary.Disabled,
            is ThinkingRequestSummary.CustomValue -> return enabledOverride
            else -> Unit
        }
        return enabledParameter(modelParameters, "thinking_budget")
            ?.currentValue
            ?.let(::valueSummary)
            ?: enabledRawTextParameter(modelParameters, "reasoning_effort")?.let(::textSummary)
            ?: enabledOverride
    }

    private fun resolveGeminiThinkingOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val budget =
            (enabledParameter(modelParameters, "thinking_budget")?.currentValue as? Number)
                ?.toInt()
        if (budget != null) {
            return geminiBudgetSummary(budget)
        }
        return enabledTextParameter(modelParameters, "thinking_level")
            ?.takeIf { it.isNotBlank() }
            ?.let(ThinkingRequestSummary::Effort)
    }

    private fun resolveBooleanParameter(
        modelParameters: List<ModelParameter<*>>,
        apiName: String,
    ): ThinkingRequestSummary? {
        val value = enabledParameter(modelParameters, apiName)?.currentValue ?: return null
        return booleanSummary(value)
    }

    private fun responsesEffortSummary(effort: String): ThinkingRequestSummary =
        if (effort == "none") {
            ThinkingRequestSummary.Disabled
        } else {
            ThinkingRequestSummary.Effort(effort)
        }

    private fun geminiBudgetSummary(budget: Int): ThinkingRequestSummary =
        when (budget) {
            -1 -> ThinkingRequestSummary.Enabled
            0 -> ThinkingRequestSummary.Disabled
            else -> ThinkingRequestSummary.BudgetTokens(budget)
        }

    private fun parseObject(raw: String) =
        runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()

    private fun enabledParameter(
        modelParameters: List<ModelParameter<*>>,
        apiName: String,
    ): ModelParameter<*>? =
        modelParameters.lastOrNull { it.apiName == apiName && it.isEnabled }

    private fun enabledTextParameter(
        modelParameters: List<ModelParameter<*>>,
        apiName: String,
    ): String? = enabledParameter(modelParameters, apiName)?.currentValue?.toString()?.trim()

    private fun enabledRawTextParameter(
        modelParameters: List<ModelParameter<*>>,
        apiName: String,
    ): String? = enabledParameter(modelParameters, apiName)?.currentValue?.toString()

    private fun resolveOpenAiChatReasoningEffortOverride(
        modelParameters: List<ModelParameter<*>>,
    ): ThinkingRequestSummary? {
        val effort =
            enabledRawTextParameter(modelParameters, "reasoning_effort")
                ?.takeIf { it.isNotBlank() }
                ?: return null
        return if (effort == "none") {
            ThinkingRequestSummary.Disabled
        } else {
            textSummary(effort)
        }
    }

    private fun valueSummary(value: Any): ThinkingRequestSummary =
        (value as? Number)?.toInt()?.let(ThinkingRequestSummary::BudgetTokens)
            ?: ThinkingRequestSummary.CustomValue(value.toString())

    private fun booleanSummary(value: Any): ThinkingRequestSummary =
        when (value) {
            true -> ThinkingRequestSummary.Enabled
            false -> ThinkingRequestSummary.Disabled
            else -> ThinkingRequestSummary.CustomValue(value.toString())
        }

    private fun textSummary(value: String): ThinkingRequestSummary =
        value.takeIf { it.isNotBlank() && it == it.trim() }
            ?.let(ThinkingRequestSummary::Effort)
            ?: ThinkingRequestSummary.CustomValue(value)
}
