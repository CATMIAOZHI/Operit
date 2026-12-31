package com.ai.assistance.operit.data.model

import kotlinx.serialization.Serializable

/** 收藏的模型引用：绑定到具体配置ID和模型名称 */
@Serializable
data class FavoriteModelRef(
    val configId: String,
    val modelName: String,
)

/** 带版本号的模型配置备份，包含顺序、收藏和折叠状态 */
@Serializable
data class ModelConfigBackup(
    val version: Int,
    val configs: List<ModelConfigData> = emptyList(),
    val favoriteModels: List<FavoriteModelRef> = emptyList(),
    val collapsedProviderIds: List<String> = emptyList(),
    val collapsedConfigIds: List<String> = emptyList(),
)

/** API提供商类型枚举 */
@Serializable
enum class ApiProviderType {
        OPENAI, // OpenAI (GPT系列)
        OPENAI_RESPONSES, // OpenAI Responses API
        OPENAI_CODEX, // OpenAI Codex（ChatGPT OAuth）
        GROK_ACCOUNT, // Grok 账户 OAuth
        COMMAND_CODE, // Command Code 账户登录或手填 API Key
        GOOGLE_ANTIGRAVITY, // Google Antigravity 账户 OAuth
        CLAUDE_ACCOUNT, // Claude 账户 OAuth（Claude Pro/Max 订阅）
        OPENAI_RESPONSES_GENERIC, // OpenAI Responses通用（自定义端点）
        OPENAI_GENERIC, // OpenAI通用（自定义端点）
        ANTHROPIC, // Anthropic (Claude系列)
        ANTHROPIC_GENERIC, // Anthropic通用（自定义端点）
        GOOGLE, // Google (Gemini系列)
        GEMINI_GENERIC, // Gemini通用（自定义端点）
        BAIDU, // 百度 (文心一言系列)
        ALIYUN, // 阿里云 (通义千问系列)
        XUNFEI, // 讯飞 (星火认知系列)
        ZHIPU, // 智谱AI (ChatGLM系列)
        BAICHUAN, // 百川大模型
        MOONSHOT, // 月之暗面大模型
        MIMO, // Xiaomi MiMo
        DEEPSEEK, // Deepseek大模型
        MISTRAL, // Mistral AI (Codestral等)
        SILICONFLOW, // 硅基流动
        IFLOW, // iFlow
        OPENROUTER, // OpenRouter (多模型聚合)
        OPENCODE_GO, // OpenCode Go subscription
        OPENCODE_ZEN_FREE, // OpenCode Zen free models
        FOUR_ROUTER, // 4Router
        NOUS_PORTAL, // Nous Portal / Inference API
        INFINIAI, // 无问芯穹
        ALIPAY_BAILING, // 支付宝百灵大模型
        DOUBAO, // 豆包（火山模型）
        NVIDIA, // NVIDIA API Catalog / NIM
        LMSTUDIO, // Retired (local model server): kept only to read existing configurations/backups.
        OLLAMA, // Retired (local Ollama): kept only to read existing configurations/backups.
        OLLAMA_CLOUD, // Ollama 云端服务（OpenAI兼容，需要 API Key）
        OPENAI_LOCAL, // Retired (local model server): kept only to read existing configurations/backups.
        MNN, // Retired (on-device engine): kept only to read existing configurations/backups.
        LLAMA_CPP, // Retired (on-device engine): kept only to read existing configurations/backups.
        PPINFRA, // 派欧云
        NOVITA, // Novita AI
        OTHER; // 其他提供商（自定义端点）

        /** No longer offered or run; a configuration that still names one is asked to switch. */
        val isRetired: Boolean get() = this in RETIRED

        /** Not offered for a new choice for now; a configuration that already uses one keeps working. */
        val isOffered: Boolean get() = this !in RETIRED && this !in HIDDEN

        companion object {
                /** Local model support that was removed: the on-device engines and the local model servers. */
                val RETIRED: Set<ApiProviderType> = setOf(LMSTUDIO, OLLAMA, OPENAI_LOCAL, MNN, LLAMA_CPP)

                /** Hidden from the provider lists for now (OpenCode Zen Free), not removed. */
                val HIDDEN: Set<ApiProviderType> = setOf(OPENCODE_ZEN_FREE)

                /** True for a retired provider id, whatever its case (a plugin cannot take one over). */
                fun isRetiredId(providerTypeId: String): Boolean = fromProviderTypeId(providerTypeId)?.isRetired == true

                fun fromProviderTypeId(providerTypeId: String): ApiProviderType? {
                        val normalized = providerTypeId.trim()
                        if (normalized.isEmpty()) {
                                return null
                        }
                        return values().firstOrNull {
                                it.name.equals(normalized, ignoreCase = true)
                        }
                }
        }
}

object ModelConfigDefaults {
        /**
         * Of a configuration. A saved one leaves this value out, so another number here would move
         * every older chat that still goes by its configuration; see [DEFAULT_CONTEXT_BUDGET].
         */
        const val DEFAULT_CONTEXT_LENGTH = 500.0f
        /** The budget a new chat starts with. */
        const val DEFAULT_CONTEXT_BUDGET = 400.0f
        const val DEFAULT_MAX_CONTEXT_LENGTH = 1000.0f
        const val DEFAULT_ENABLE_MAX_CONTEXT_MODE = false
        const val DEFAULT_SUMMARY_TOKEN_THRESHOLD = 0.90f
        const val DEFAULT_ENABLE_SUMMARY = true
        const val DEFAULT_ENABLE_SUMMARY_BY_MESSAGE_COUNT = false
        const val DEFAULT_SUMMARY_MESSAGE_COUNT_THRESHOLD = 16
}

data class SummarySectionConfig(
    val id: String,
    val enabled: Boolean = true,
    val title: String = "",
    val instruction: String = "",
)

@Serializable
data class SummarySectionOverride(
    val id: String,
    val enabled: Boolean? = null,
    val title: String? = null,
    val instruction: String? = null,
)

data class ConversationSummaryConfig(
    val globalRules: String? = null,
    val sectionOverrides: List<SummarySectionOverride> = emptyList(),
    val dialogueReviewEnabled: Boolean = true,
    val dialogueReviewTitle: String = "",
)

/** 单个模型可直接接收的多模态输入类型。 */
@Serializable
data class ModelMultimodalCapabilities(
        val image: Boolean = false,
        val audio: Boolean = false,
        val video: Boolean = false,
)

/** 合并多个接收方的能力，用于需要先持久化一份共享用户消息的场景。 */
fun Iterable<ModelMultimodalCapabilities>.unionMultimodalCapabilities(): ModelMultimodalCapabilities =
    fold(ModelMultimodalCapabilities()) { result, capabilities ->
        ModelMultimodalCapabilities(
            image = result.image || capabilities.image,
            audio = result.audio || capabilities.audio,
            video = result.video || capabilities.video,
        )
    }

// Keep the switch and its checkpoint generation together: two taps can share one debounced save.
internal data class GeminiInteractionSetting(
    val enabled: Boolean,
    val generation: String = if (enabled) java.util.UUID.randomUUID().toString() else "",
)

/** 表示完整的模型配置，包括API设置和模型参数 */
@Serializable
data class ModelConfigData(
        val id: String,
        val name: String,

        // API设置
        val apiKey: String = "",
        val apiEndpoint: String = "",
        val modelName: String = "",
        val apiProviderType: ApiProviderType = ApiProviderType.DEEPSEEK,
        val apiProviderTypeId: String = apiProviderType.name,

        // 多API Key支持
        val useMultipleApiKeys: Boolean = false, // 是否启用多API Key模式
        val apiKeyPool: List<ApiKeyInfo> = emptyList(), // API Key池
        val currentKeyIndex: Int = 0, // 当前使用的Key索引
        val keyRotationMode: String = "ROUND_ROBIN", // 轮询模式: ROUND_ROBIN / RANDOM

        // 是否包含自定义参数
        val hasCustomParameters: Boolean = false,

        // 模型参数的enabled状态
        val maxTokensEnabled: Boolean = false,
        val temperatureEnabled: Boolean = false,
        val topPEnabled: Boolean = false,
        val topKEnabled: Boolean = false,
        val presencePenaltyEnabled: Boolean = false,
        val frequencyPenaltyEnabled: Boolean = false,
        val repetitionPenaltyEnabled: Boolean = false,

        // 模型参数值
        val maxTokens: Int = 4096,
        val temperature: Float = 1.0f,
        val topP: Float = 1.0f,
        val topK: Int = 0,
        val presencePenalty: Float = 0.0f,
        val frequencyPenalty: Float = 0.0f,
        val repetitionPenalty: Float = 1.0f,

        // 自定义参数JSON字符串
        val customParameters: String = "[]",

        // 自定义请求头JSON字符串
        val customHeaders: String = "{}",

        // 上下文/总结配置
        val contextLength: Float = ModelConfigDefaults.DEFAULT_CONTEXT_LENGTH,
        val maxContextLength: Float = ModelConfigDefaults.DEFAULT_MAX_CONTEXT_LENGTH,
        val enableMaxContextMode: Boolean = ModelConfigDefaults.DEFAULT_ENABLE_MAX_CONTEXT_MODE,
        val summaryTokenThreshold: Float = ModelConfigDefaults.DEFAULT_SUMMARY_TOKEN_THRESHOLD,
        val enableSummary: Boolean = ModelConfigDefaults.DEFAULT_ENABLE_SUMMARY,
        val enableSummaryByMessageCount: Boolean =
                ModelConfigDefaults.DEFAULT_ENABLE_SUMMARY_BY_MESSAGE_COUNT,
        val summaryMessageCountThreshold: Int =
                ModelConfigDefaults.DEFAULT_SUMMARY_MESSAGE_COUNT_THRESHOLD,
        // 自定义总结规则
        val summaryCustomRules: String = "",
        val summarySectionOverrides: List<SummarySectionOverride> = emptyList(),
        val enableSummaryDialogueReview: Boolean = true,
        val summaryDialogueReviewTitle: String = "",

        // 旧版配置级多模态开关；没有单模型配置时继续作为兼容回退值
        val enableDirectImageProcessing: Boolean = false, // 是否启用直接图片处理
        val enableDirectAudioProcessing: Boolean = false, // 是否启用直接音频处理
        val enableDirectVideoProcessing: Boolean = false, // 是否启用直接视频处理
        val modelMultimodalCapabilities: Map<String, ModelMultimodalCapabilities> = emptyMap(),
        val modelProtocolSettings: Map<String, ModelProtocolSettings> = emptyMap(),
        /** Each model's context window and longest reply; see [ModelLimits]. */
        val modelLimits: Map<String, ModelLimits> = emptyMap(),
        /**
         * Where each model's chats compact, in K (1024 tokens), as the user set it; a model without
         * an entry uses its default. See [compactAtKFor].
         */
        val modelCompactAtK: Map<String, Float> = emptyMap(),
        /**
         * Models whose picture, audio and video switches are settled, by the catalog or by hand;
         * automatic matching leaves them alone. Null for a configuration saved before this was
         * kept; see [settledModels].
         */
        val settledCapabilityModels: Set<String>? = null,

        // Gemini特定配置
        val enableGoogleSearch: Boolean = false, // 是否启用Google Search Grounding (仅Gemini支持)
        val enableGeminiInteractions: Boolean = false,
        val geminiInteractionGeneration: String = "",

        // Claude特定配置
        val enableClaude1hPromptCache: Boolean = false, // 是否启用1小时提示缓存TTL (仅Claude支持)

        // Tool Call配置
        val enableToolCall: Boolean = true, // 是否启用Tool Call接口调用工具（使用模型原生工具调用而非XML格式）

        // 请求频率限制配置
        val requestLimitPerMinute: Int = 0, // 每分钟最大请求次数，0表示不限流
        val maxConcurrentRequests: Int = 0 // 最大并发请求数，0表示不限制
) {
    internal val geminiInteractions
        get() = GeminiInteractionSetting(enableGeminiInteractions, geminiInteractionGeneration)

    internal fun withGeminiInteractions(setting: GeminiInteractionSetting) = copy(
        enableGeminiInteractions = setting.enabled,
        geminiInteractionGeneration = setting.generation,
    )

    internal fun renewGeminiInteractions() =
        if (enableGeminiInteractions) withGeminiInteractions(GeminiInteractionSetting(true)) else this
}

/** 简化版的模型配置数据，用于列表显示 */
@Serializable
data class ModelConfigSummary(
        val id: String,
        val name: String,
        val modelName: String = "",
        val apiEndpoint: String = "",
        val apiProviderType: ApiProviderType = ApiProviderType.DEEPSEEK,
        val apiProviderTypeId: String = apiProviderType.name,
        val modelIndex: Int = 0, // 当modelName包含多个模型（逗号分隔）时，选择第几个模型（从0开始）
        val modelProtocolSettings: Map<String, ModelProtocolSettings> = emptyMap(),
        val modelCompactAtK: Map<String, Float> = emptyMap(),
)

/** Configs that can still serve requests; retired local providers stay listed only for editing. */
fun List<ModelConfigSummary>.selectableForBinding(): List<ModelConfigSummary> =
    filterNot { ApiProviderType.isRetiredId(it.apiProviderTypeId) }

/** 从逗号分隔的模型名称字符串中根据索引获取具体模型 */
fun getModelByIndex(modelName: String, index: Int): String {
    if (modelName.isEmpty()) return ""
    val models = modelName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    return if (index >= 0 && index < models.size) models[index] else models.getOrNull(0) ?: ""
}

/** 获取模型列表 */
fun getModelList(modelName: String): List<String> {
    if (modelName.isEmpty()) return emptyList()
    return modelName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

/** 
 * 计算有效的模型索引（处理越界情况）
 * 如果索引超出范围，自动返回0（第一个模型）
 * @param modelName 逗号分隔的模型名称字符串
 * @param requestedIndex 请求的索引
 * @return 有效的索引值（0到模型数量-1之间）
 */
fun getValidModelIndex(modelName: String, requestedIndex: Int): Int {
    val modelList = getModelList(modelName)
    return if (requestedIndex >= 0 && requestedIndex < modelList.size) {
        requestedIndex
    } else {
        0 // 索引越界时使用第一个
    }
}

/**
 * 返回指定模型的有效多模态能力。
 *
 * 完全没有单模型配置时继承旧的三个配置级开关，确保已有配置升级后行为不变。
 * 一旦进入单模型配置模式，未明确配置的新模型三项能力均默认关闭。
 */
fun ModelConfigData.multimodalCapabilitiesForModel(modelName: String): ModelMultimodalCapabilities {
    val normalizedModelName = modelName.trim()
    return modelMultimodalCapabilities[normalizedModelName]
        ?: if (modelMultimodalCapabilities.isEmpty()) {
            ModelMultimodalCapabilities(
                image = enableDirectImageProcessing,
                audio = enableDirectAudioProcessing,
                video = enableDirectVideoProcessing,
            )
        } else {
            ModelMultimodalCapabilities()
        }
}

/** 返回模型列表中指定位置的有效多模态能力。 */
fun ModelConfigData.multimodalCapabilitiesForModel(modelIndex: Int): ModelMultimodalCapabilities {
    val actualModelIndex = getValidModelIndex(modelName, modelIndex)
    return multimodalCapabilitiesForModel(getModelByIndex(modelName, actualModelIndex))
}

fun ModelConfigData.isDirectImageProcessingEnabledForModel(modelIndex: Int): Boolean =
    multimodalCapabilitiesForModel(modelIndex).image

fun ModelConfigData.isDirectAudioProcessingEnabledForModel(modelIndex: Int): Boolean =
    multimodalCapabilitiesForModel(modelIndex).audio

fun ModelConfigData.isDirectVideoProcessingEnabledForModel(modelIndex: Int): Boolean =
    multimodalCapabilitiesForModel(modelIndex).video

/**
 * 生成只包含所选模型的运行时配置，并把模型级多模态设置折叠到现有能力字段中。
 */
fun ModelConfigData.forSelectedModel(modelIndex: Int): ModelConfigData {
    val actualModelIndex = getValidModelIndex(modelName, modelIndex)
    val selectedModelName = getModelByIndex(modelName, actualModelIndex)
    val capabilities = multimodalCapabilitiesForModel(selectedModelName)
    return copy(
        modelName = selectedModelName,
        enableDirectImageProcessing = capabilities.image,
        enableDirectAudioProcessing = capabilities.audio,
        enableDirectVideoProcessing = capabilities.video,
    ).withModelProtocol()
}

/** 更新模型列表，并让新增模型的图片、音频、视频能力默认关闭。 */
fun ModelConfigData.withModelNames(updatedModelNames: String): ModelConfigData {
    val existingModelNames = getModelList(modelName).toSet()
    val updatedList = getModelList(updatedModelNames)
    val updatedSet = updatedList.toSet()
    val updatedCapabilities =
        updatedList.associateWith { updatedModelName ->
            if (updatedModelName in existingModelNames) {
                multimodalCapabilitiesForModel(updatedModelName)
            } else {
                ModelMultimodalCapabilities()
            }
        }
    return copy(
        modelName = updatedModelNames,
        modelMultimodalCapabilities = updatedCapabilities,
        modelProtocolSettings = modelProtocolSettings.filterKeys { it in updatedSet },
        modelLimits = modelLimits.filterKeys { it in updatedSet },
        modelCompactAtK = modelCompactAtK.filterKeys { it in updatedSet },
        settledCapabilityModels = settledModels().filterTo(mutableSetOf()) { it in updatedSet },
    )
}

/**
 * The models whose inputs automatic matching leaves alone; see
 * [ModelConfigData.settledCapabilityModels]. A configuration saved before these were kept counts
 * every model with its own inputs as settled, or all of them while it only has the old
 * configuration-wide switches.
 */
fun ModelConfigData.settledModels(): Set<String> =
    settledCapabilityModels
        ?: if (modelMultimodalCapabilities.isEmpty()) getModelList(modelName).toSet()
        else modelMultimodalCapabilities.keys

fun ModelConfigData.capabilitiesSettled(model: String): Boolean = model.trim() in settledModels()

private fun ModelConfigData.updateAllModelMultimodalCapabilities(
    transform: (ModelMultimodalCapabilities) -> ModelMultimodalCapabilities,
): Map<String, ModelMultimodalCapabilities> {
    if (modelMultimodalCapabilities.isEmpty()) return emptyMap()
    return getModelList(modelName).associateWith { modelName ->
        transform(multimodalCapabilitiesForModel(modelName))
    }
}

/** 兼容旧调用方：把配置级图片开关应用到当前配置内的全部模型。 */
fun ModelConfigData.withDirectImageProcessingForAllModels(enabled: Boolean): ModelConfigData =
    copy(
        enableDirectImageProcessing = enabled,
        modelMultimodalCapabilities =
            updateAllModelMultimodalCapabilities { it.copy(image = enabled) },
        // Set by hand for every model, so automatic matching leaves them alone.
        settledCapabilityModels = getModelList(modelName).toSet(),
    )

/** 兼容旧调用方：把配置级音频开关应用到当前配置内的全部模型。 */
fun ModelConfigData.withDirectAudioProcessingForAllModels(enabled: Boolean): ModelConfigData =
    copy(
        enableDirectAudioProcessing = enabled,
        modelMultimodalCapabilities =
            updateAllModelMultimodalCapabilities { it.copy(audio = enabled) },
        // Set by hand for every model, so automatic matching leaves them alone.
        settledCapabilityModels = getModelList(modelName).toSet(),
    )

/** 兼容旧调用方：把配置级视频开关应用到当前配置内的全部模型。 */
fun ModelConfigData.withDirectVideoProcessingForAllModels(enabled: Boolean): ModelConfigData =
    copy(
        enableDirectVideoProcessing = enabled,
        modelMultimodalCapabilities =
            updateAllModelMultimodalCapabilities { it.copy(video = enabled) },
        // Set by hand for every model, so automatic matching leaves them alone.
        settledCapabilityModels = getModelList(modelName).toSet(),
    )

/** 规范化 provider ID：trim + 小写 */
fun normalizeProviderId(providerTypeId: String): String =
    providerTypeId.trim().lowercase()

/**
 * 在给定的 configSummaries 中解析收藏引用对应的模型索引。
 * 返回 null 表示无法解析（配置不存在或模型中无此模型名）。
 */
fun resolveFavoriteModelIndex(
    configSummaries: List<ModelConfigSummary>,
    favorite: FavoriteModelRef,
): Int? {
    val config = configSummaries.find { it.id == favorite.configId } ?: return null
    val models = getModelList(config.modelName)
    val index = models.indexOfFirst { it.equals(favorite.modelName, ignoreCase = true) }
    return if (index >= 0) index else null
}

/**
 * 过滤出在给定 configSummaries 中可解析的有效收藏引用，
 * 保留原有相对顺序，去重。
 */
fun resolveValidFavorites(
    configSummaries: List<ModelConfigSummary>,
    favorites: List<FavoriteModelRef>,
): List<FavoriteModelRef> {
    val seen = mutableSetOf<Pair<String, String>>()
    return favorites.filter { fav ->
        val key = fav.configId to fav.modelName
        if (key in seen) return@filter false
        seen.add(key)
        resolveFavoriteModelIndex(configSummaries, fav) != null
    }
}

/**
 * 将配置列表按折叠配置 ID 分区。
 * Pair.first = 正常配置, Pair.second = 折叠配置。
 * 各区内部保持原顺序。config ID 使用精确匹配。
 */
fun partitionConfigsByCollapsedIds(
    configSummaries: List<ModelConfigSummary>,
    collapsedConfigIds: Set<String>,
): Pair<List<ModelConfigSummary>, List<ModelConfigSummary>> {
    val normal = mutableListOf<ModelConfigSummary>()
    val collapsed = mutableListOf<ModelConfigSummary>()
    for (summary in configSummaries) {
        if (summary.id in collapsedConfigIds) {
            collapsed.add(summary)
        } else {
            normal.add(summary)
        }
    }
    return normal to collapsed
}

/**
 * 将配置列表按提供商折叠状态分区。
 * 已废弃：请用 partitionConfigsByCollapsedIds 代替。
 * Pair.first = 正常配置, Pair.second = 折叠配置。
 * 各区内部保持原顺序。
 */
@Deprecated("Use partitionConfigsByCollapsedIds for config-level collapse", ReplaceWith("partitionConfigsByCollapsedIds(configSummaries, collapsedConfigIds)"))
fun partitionConfigsByCollapsed(
    configSummaries: List<ModelConfigSummary>,
    collapsedProviderIds: Set<String>,
): Pair<List<ModelConfigSummary>, List<ModelConfigSummary>> {
    val normal = mutableListOf<ModelConfigSummary>()
    val collapsed = mutableListOf<ModelConfigSummary>()
    for (summary in configSummaries) {
        val normalizedId = normalizeProviderId(summary.apiProviderTypeId)
        if (normalizedId.isNotEmpty() && collapsedProviderIds.contains(normalizedId)) {
            collapsed.add(summary)
        } else {
            normal.add(summary)
        }
    }
    return normal to collapsed
}

/**
 * 合并本地与备份的配置折叠 ID。
 * 本地集合与备份集合取并集，然后过滤掉不在 mergedConfigIds 中的幽灵 ID。
 *
 * @param localIds 本地当前有效的折叠 config ID
 * @param backupIds 备份中的折叠 config ID（v1 导入时传空集合）
 * @param mergedConfigIds 合并后存在的所有 config ID
 * @return 合并过滤后的折叠 config ID 集合
 */
fun mergeCollapsedConfigIds(
    localIds: Set<String>,
    backupIds: Collection<String>,
    mergedConfigIds: Collection<String>,
): Set<String> {
    val mergedSet = mergedConfigIds.toSet()
    return (localIds + backupIds).filter { it in mergedSet }.toSet()
}

/**
 * 归一化配置ID顺序。
 * 1. 对请求 ID 去重并保持请求顺序。
 * 2. 忽略已不存在的配置 ID（不在 allCurrentIds 中）。
 * 3. 将当前存在但请求中缺失的 ID 追加到末尾。
 * 4. 每个当前配置 ID 恰好保留一次。
 * 5. 空请求保留全部当前 ID。
 *
 * @param requestedOrder 请求的配置 ID 顺序
 * @param allCurrentIds 当前存在的所有配置 ID（顺序无关，用于去重和补全）
 * @return 归一化后的配置 ID 列表
 */
fun normalizeConfigOrder(
    requestedOrder: List<String>,
    allCurrentIds: List<String>,
): List<String> {
    if (requestedOrder.isEmpty()) return allCurrentIds.toList()
    val currentSet = allCurrentIds.toSet()
    // 去重并保持请求顺序，忽略已不存在的 ID
    val seen = mutableSetOf<String>()
    val result = requestedOrder
        .filter { it in currentSet }
        .filter { seen.add(it) }
        .toMutableList()
    // 追加请求中缺失的当前 ID
    for (id in allCurrentIds) {
        if (id !in seen) {
            result.add(id)
            seen.add(id)
        }
    }
    return result
}

/**
 * 替代当前排除键比较，使用规范化 provider ID 避免大小写不一致。
 */
fun isProviderCollapsed(
    providerTypeId: String,
    collapsedProviderIds: Set<String>,
): Boolean {
    val normalized = normalizeProviderId(providerTypeId)
    return normalized.isNotEmpty() && collapsedProviderIds.contains(normalized)
}
