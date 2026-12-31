package com.ai.assistance.operit.services.core

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.data.model.ApiKeyFormatValidator
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.CharacterCardChatModelBindingMode
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.ModelConfigDefaults
import com.ai.assistance.operit.data.model.ChatContextPolicy
import com.ai.assistance.operit.data.model.resolveChatContext
import com.ai.assistance.operit.data.preferences.ChatContextPreferences
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.FunctionalConfigManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ChatContextSettings(
    val configId: String,
    val baseContextLength: Float,
    val maxContextLength: Float,
    val enableMaxContextMode: Boolean,
    val effectiveContextLength: Float,
    val summaryTokenThreshold: Float,
    val enableSummary: Boolean,
    val enableSummaryByMessageCount: Boolean,
    val summaryMessageCountThreshold: Int
)

data class EffectiveChatConfigTarget(
    val configId: String,
    val isResolved: Boolean,
    val modelIndex: Int = 0,
)

internal fun resolveEffectiveChatConfigTarget(
    card: com.ai.assistance.operit.data.model.CharacterCard?,
    global: com.ai.assistance.operit.data.preferences.FunctionConfigMapping,
): EffectiveChatConfigTarget {
    val lockedConfigId = card?.takeIf {
        CharacterCardChatModelBindingMode.normalize(it.chatModelBindingMode) ==
            CharacterCardChatModelBindingMode.FIXED_CONFIG
    }?.chatModelConfigId?.trim()?.takeIf { it.isNotEmpty() }
    return EffectiveChatConfigTarget(
        configId = lockedConfigId ?: global.configId,
        modelIndex = if (lockedConfigId != null) requireNotNull(card).chatModelIndex.coerceAtLeast(0)
            else global.modelIndex,
        isResolved = true,
    )
}

/** 委托类，负责管理用户偏好配置和API密钥 */
class ApiConfigDelegate(
        private val context: Context,
        private val coroutineScope: CoroutineScope,
        private val onConfigChanged: (EnhancedAIService) -> Unit
) {
    companion object {
        private const val TAG = "ApiConfigDelegate"
    }

    // Preferences
    private val apiPreferences = ApiPreferences.getInstance(context)
    private val modelConfigManager = ModelConfigManager(context)
    private val functionalConfigManager = FunctionalConfigManager(context)
    private val characterCardManager = CharacterCardManager.getInstance(context)
    private val activePromptManager = ActivePromptManager.getInstance(context)
    private val configScope =
            CoroutineScope(SupervisorJob(coroutineScope.coroutineContext[Job]) + Dispatchers.IO)
    private val contextPreferences = ChatContextPreferences(context)
    private val contextChatId = MutableStateFlow<String?>(null)

    fun setContextChatId(chatId: String?) { contextChatId.value = chatId }

    // State flows
    private val _isConfigured = MutableStateFlow(true) // 默认已配置
    val isConfigured: StateFlow<Boolean> = _isConfigured.asStateFlow()

    private val _featureToggles = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val featureToggles: StateFlow<Map<String, Boolean>> = _featureToggles.asStateFlow()

    private val _keepScreenOn = MutableStateFlow(ApiPreferences.DEFAULT_KEEP_SCREEN_ON)
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn.asStateFlow()

    private val _enableThinkingMode = MutableStateFlow(ApiPreferences.DEFAULT_ENABLE_THINKING_MODE)
    val enableThinkingMode: StateFlow<Boolean> = _enableThinkingMode.asStateFlow()

    private val _thinkingQualityLevel =
            MutableStateFlow(ApiPreferences.DEFAULT_THINKING_QUALITY_LEVEL)
    val thinkingQualityLevel: StateFlow<Int> = _thinkingQualityLevel.asStateFlow()

    private val _enableMemoryAutoUpdate =
            MutableStateFlow(ApiPreferences.DEFAULT_ENABLE_MEMORY_AUTO_UPDATE)
    val enableMemoryAutoUpdate: StateFlow<Boolean> = _enableMemoryAutoUpdate.asStateFlow()

    private val _enableAutoRead =
            MutableStateFlow(ApiPreferences.DEFAULT_ENABLE_AUTO_READ)
    val enableAutoRead: StateFlow<Boolean> = _enableAutoRead.asStateFlow()

    private val _contextLength = MutableStateFlow(ModelConfigDefaults.DEFAULT_CONTEXT_LENGTH)
    val baseContextLength: StateFlow<Float> = _contextLength.asStateFlow()
    private val _maxContextLength =
            MutableStateFlow(ModelConfigDefaults.DEFAULT_MAX_CONTEXT_LENGTH)
    val maxContextLengthSetting: StateFlow<Float> = _maxContextLength.asStateFlow()
    private val _enableMaxContextMode =
            MutableStateFlow(ModelConfigDefaults.DEFAULT_ENABLE_MAX_CONTEXT_MODE)
    val enableMaxContextMode: StateFlow<Boolean> = _enableMaxContextMode.asStateFlow()

    val contextLength: StateFlow<Float> = combine(
        _enableMaxContextMode,
        _contextLength,
        _maxContextLength
    ) { isMaxMode, normalLength, maxLength ->
        if (isMaxMode) maxLength else normalLength
    }.stateIn(
            configScope,
            kotlinx.coroutines.flow.SharingStarted.Eagerly,
            ModelConfigDefaults.DEFAULT_CONTEXT_LENGTH
    )

    private val _summaryTokenThreshold =
            MutableStateFlow(ModelConfigDefaults.DEFAULT_SUMMARY_TOKEN_THRESHOLD)
    val summaryTokenThreshold: StateFlow<Float> = _summaryTokenThreshold.asStateFlow()

    private val _enableSummary = MutableStateFlow(ModelConfigDefaults.DEFAULT_ENABLE_SUMMARY)
    val enableSummary: StateFlow<Boolean> = _enableSummary.asStateFlow()

    private val _enableSummaryByMessageCount =
            MutableStateFlow(ModelConfigDefaults.DEFAULT_ENABLE_SUMMARY_BY_MESSAGE_COUNT)
    val enableSummaryByMessageCount: StateFlow<Boolean> = _enableSummaryByMessageCount.asStateFlow()

    private val _summaryMessageCountThreshold =
            MutableStateFlow(ModelConfigDefaults.DEFAULT_SUMMARY_MESSAGE_COUNT_THRESHOLD)
    val summaryMessageCountThreshold: StateFlow<Int> = _summaryMessageCountThreshold.asStateFlow()

    private val _enableTools = MutableStateFlow(ApiPreferences.DEFAULT_ENABLE_TOOLS)
    val enableTools: StateFlow<Boolean> = _enableTools.asStateFlow()

    private val _toolPromptVisibility = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val toolPromptVisibility: StateFlow<Map<String, Boolean>> = _toolPromptVisibility.asStateFlow()

    private val _toolPromptOrder = MutableStateFlow<List<String>>(emptyList())
    val toolPromptOrder: StateFlow<List<String>> = _toolPromptOrder.asStateFlow()

    private val _disableStreamOutput = MutableStateFlow(ApiPreferences.DEFAULT_DISABLE_STREAM_OUTPUT)
    val disableStreamOutput: StateFlow<Boolean> = _disableStreamOutput.asStateFlow()

    private val _disableUserPreferenceDescription =
            MutableStateFlow(ApiPreferences.DEFAULT_DISABLE_USER_PREFERENCE_DESCRIPTION)
    val disableUserPreferenceDescription: StateFlow<Boolean> =
            _disableUserPreferenceDescription.asStateFlow()

    // 为了兼容现有代码，添加API密钥状态流
    private val _apiKey = MutableStateFlow("")
    val apiKey: StateFlow<String> = _apiKey.asStateFlow()

    private val _apiEndpoint = MutableStateFlow("")
    val apiEndpoint: StateFlow<String> = _apiEndpoint.asStateFlow()

    private val _modelName = MutableStateFlow("")
    val modelName: StateFlow<String> = _modelName.asStateFlow()

    private val _apiProviderType = MutableStateFlow(ApiProviderType.DEEPSEEK)
    val apiProviderType: StateFlow<ApiProviderType> = _apiProviderType.asStateFlow()

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val _activeConfigId =
            MutableStateFlow(FunctionalConfigManager.DEFAULT_CONFIG_ID)
    val activeConfigId: StateFlow<String> = _activeConfigId.asStateFlow()
    private val _functionalConfigInitialized = MutableStateFlow(false)

    private val _activeChatModelConfig = MutableStateFlow<ModelConfigData?>(null)
    val activeChatModelConfig: StateFlow<ModelConfigData?> =
            _activeChatModelConfig.asStateFlow()

    /** The open chat's quick-switch choice, unresolved; resolved once against the summaries below. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val chatModelChoiceRef: kotlinx.coroutines.flow.Flow<com.ai.assistance.operit.data.preferences.OrbitModelRef?> =
            contextChatId.flatMapLatest { chatId ->
                com.ai.assistance.operit.data.preferences.ChatModelSelections.getInstance(context).observe(chatId)
            }

    /** The model summaries, read once for both the Orbit main model and the quick switch below. */
    private val configSummaries = modelConfigManager.configSummariesFlow
        .shareIn(configScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(), replay = 1)

    /** The main app's chat model: the role card's, else the chat function's. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val mainChatConfigTarget: kotlinx.coroutines.flow.Flow<EffectiveChatConfigTarget> =
            activePromptManager.activePromptFlow
                .flatMapLatest { prompt ->
                    val globalMapping = functionalConfigManager.functionConfigMappingWithIndexFlow.map {
                        it[FunctionType.CHAT] ?: com.ai.assistance.operit.data.preferences.FunctionConfigMapping()
                    }
                    combine(
                        characterCardManager.getCharacterCardFlow(prompt.id), globalMapping,
                    ) { card, mapping -> resolveEffectiveChatConfigTarget(card, mapping) }
                }

    /**
     * An Orbit chat's model: the one its task's role names in a task chat (as its turns use),
     * else the Orbit's main model. Followed as the task's role or the Orbit's models change.
     */
    private fun orbitChatConfigTarget(chatId: String?, orbitId: String): kotlinx.coroutines.flow.Flow<EffectiveChatConfigTarget> {
        val orbitModels = com.ai.assistance.operit.data.preferences.OrbitModelPreferences(context)
        val role = if (chatId == null) kotlinx.coroutines.flow.flowOf(null)
            else com.ai.assistance.operit.features.orbit.OrbitModels.observeChatTaskRole(context, chatId)
        val settings = flow {
            emit(orbitModels.current(orbitId))
            emitAll(orbitModels.observe(orbitId).filterNotNull())
        }
        return combine(role, settings, configSummaries) { taskRole, orbit, configs ->
            val ref = if (taskRole == com.ai.assistance.operit.features.orbit.OrbitModels.ASSISTANT) orbit.assistant
                else orbit.main
            val config = configs.firstOrNull { it.id == ref?.configId }
            val index = if (ref != null && config != null)
                ref.resolveIndex(config.modelName, config.apiProviderTypeId) else -1
            EffectiveChatConfigTarget(ref?.configId.orEmpty(), index >= 0, index)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val effectiveChatConfigTarget: StateFlow<EffectiveChatConfigTarget> =
            combine(contextChatId,
                com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).settingsFlow
            ) { chatId, settings -> settings.ownerForChat(chatId)?.id?.let { chatId to it } }
                // Every other chat shares the main app's target, so switching between them keeps it.
                .distinctUntilChanged()
                // An Orbit chat does not follow the main app's model choice at all.
                .flatMapLatest { orbitChat ->
                    if (orbitChat == null) mainChatConfigTarget
                    else orbitChatConfigTarget(orbitChat.first, orbitChat.second)
                }
                // The chat's own quick switch wins over the role card and the configured main model.
                .combine(chatModelChoiceRef.combine(configSummaries) { ref, configs ->
                    com.ai.assistance.operit.data.preferences.ChatModelSelections.resolve(ref, configs)
                }) { target, chosen ->
                    chosen?.let { EffectiveChatConfigTarget(it.configId, true, it.modelIndex) } ?: target
                }
                .stateIn(
                    configScope,
                    kotlinx.coroutines.flow.SharingStarted.Eagerly,
                    EffectiveChatConfigTarget(
                        configId = FunctionalConfigManager.DEFAULT_CONFIG_ID,
                        isResolved = false,
                    ),
                )

    private val effectiveChatConfigId: StateFlow<String> =
            effectiveChatConfigTarget
                .map { target: EffectiveChatConfigTarget -> target.configId }
                .stateIn(
                    configScope,
                    kotlinx.coroutines.flow.SharingStarted.Eagerly,
                    FunctionalConfigManager.DEFAULT_CONFIG_ID
                )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val effectiveChatConfig: StateFlow<ModelConfigData> =
            effectiveChatConfigId
                .flatMapLatest { configId -> modelConfigManager.getModelConfigFlow(configId) }
                .stateIn(
                    configScope,
                    kotlinx.coroutines.flow.SharingStarted.Eagerly,
                    ModelConfigData(
                        id = FunctionalConfigManager.DEFAULT_CONFIG_ID,
                        name = FunctionalConfigManager.DEFAULT_CONFIG_ID
                    )
                )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val conversationPolicy = contextChatId.flatMapLatest { chatId ->
        if (chatId == null) contextPreferences.defaults.map { (it as ChatContextPolicy?) to false }
        else policyOf(chatId)
    }

    /**
     * The policy and whether the chat is an Orbit's; an Orbit's rules apply after any fallback. Its
     * subagents and background runs go by the budget of its main chat.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun policyOf(chatId: String): kotlinx.coroutines.flow.Flow<Pair<ChatContextPolicy?, Boolean>> =
        orbitSettings.map { it.contextBudgetChatOf(chatId) to (it.ownerForChat(chatId) != null) }.distinctUntilChanged()
            .flatMapLatest { (budgetChatId, orbit) ->
                val own = contextPreferences.observe(chatId)
                val stored = if (budgetChatId == null) own
                    else contextPreferences.observe(budgetChatId).combine(own) { main, kept -> main ?: kept }
                stored.map { it?.let(ChatContextPolicy::decode) to orbit }
            }

    private val orbitSettings get() =
        com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).settingsFlow

    /**
     * An Orbit chat (its main chat, side chats and the chats it owns) never uses the model's full
     * window, always compacts on its own and lets the app pick where; only the budget is kept, and
     * its subagents and background runs take that from the main chat.
     */
    private suspend fun policyFor(chatId: String?, config: ModelConfigData): ChatContextPolicy {
        val settings = chatId?.let { com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current() }
        val policy = settings?.contextBudgetChatOf(chatId)?.let { contextPreferences.stored(it) }
            ?: contextPreferences.resolve(chatId, config)
        return if (settings?.ownerForChat(chatId) != null)
            com.ai.assistance.operit.features.orbit.OrbitContextSettings.fixed(policy)
        else policy
    }

    val effectiveResolvedContext = combine(effectiveChatConfig, conversationPolicy, effectiveChatConfigTarget) { config, policy, target ->
        val model = target.takeIf { it.isResolved && it.configId == config.id }
            ?.let { selectedModel(config, it.modelIndex) }
        resolve(policy, config, model)
    }.stateIn(configScope, kotlinx.coroutines.flow.SharingStarted.Eagerly,
        resolveChatContext(ChatContextPolicy(), ModelConfigData(id = "", name = "")))

    private fun resolve(policyOf: Pair<ChatContextPolicy?, Boolean>, config: ModelConfigData, model: String?) =
        policyOf.let { (policy, orbit) ->
            val base = policy ?: ChatContextPolicy.fromLegacy(config)
            resolveChatContext(if (orbit) com.ai.assistance.operit.features.orbit.OrbitContextSettings.fixed(base) else base,
                config, model)
        }

    /** The model a subagent's turn went to instead of its own, which could not be used. */
    private val fallbackModels = MutableStateFlow<Map<String, Pair<String, Int>>>(emptyMap())

    /** [model]: configuration and index; null when the turn goes to the subagent's own again. */
    fun setSubagentFallback(chatId: String, model: Pair<String, Int>?) =
        fallbackModels.update { if (model != null) it + (chatId to model) else if (chatId in it) it - chatId else it }

    /**
     * What the turns of [chatId], the open chat, are held to. A subagent's go to its own model, not
     * to the one its Orbit uses. Null while that model's configuration is gone.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeTurnContext(chatId: String): kotlinx.coroutines.flow.Flow<com.ai.assistance.operit.data.model.ResolvedChatContext?> =
        com.ai.assistance.operit.data.repository.SubagentRunRepository.getInstance(context).observeByChildChatId(chatId)
            .map { run -> run?.modelConfigIdSnapshot?.takeIf { it.isNotBlank() }?.let { it to (run.modelIndexSnapshot ?: 0) } }
            .combine(fallbackModels) { own, fallbacks -> fallbacks[chatId] ?: own }
            .distinctUntilChanged()
            .flatMapLatest { own ->
                if (own == null) effectiveResolvedContext
                else combine(policyOf(chatId), modelConfigManager.observeStoredConfig(own.first)) { policy, config ->
                    config?.let { resolve(policy, it, selectedModel(it, own.second)) }
                }
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    private fun selectedModel(config: ModelConfigData, index: Int?): String? = index?.let {
        com.ai.assistance.operit.data.model.getModelByIndex(
            config.modelName, com.ai.assistance.operit.data.model.getValidModelIndex(config.modelName, it),
        ).takeIf { model -> model.isNotBlank() }
    }

    private fun <T> contextValue(initial: T, read: (com.ai.assistance.operit.data.model.ResolvedChatContext) -> T) =
        effectiveResolvedContext.map(read).stateIn(configScope,
            kotlinx.coroutines.flow.SharingStarted.Eagerly, initial)

    val effectiveBaseContextLength = contextValue(ModelConfigDefaults.DEFAULT_CONTEXT_LENGTH) { it.policy.windowK }
    val effectiveMaxContextLengthSetting = contextValue(ModelConfigDefaults.DEFAULT_MAX_CONTEXT_LENGTH) { it.capacityK }
    val effectiveEnableMaxContextMode = contextValue(false) { it.policy.maxMode }
    val effectiveContextLength = contextValue(ModelConfigDefaults.DEFAULT_CONTEXT_LENGTH) { it.windowK }
    val effectiveSummaryTokenThreshold = contextValue(0.9f) { it.compactRatio }
    val effectiveEnableSummary = contextValue(true) { it.policy.autoCompact }
    val effectiveEnableSummaryByMessageCount = contextValue(false) { it.policy.compactEveryUserTurns != null }
    val effectiveSummaryMessageCountThreshold = contextValue(16) { it.policy.compactEveryUserTurns ?: 16 }

    init {
        configScope.launch {
            try {
                modelConfigManager.initializeIfNeeded()
                functionalConfigManager.initializeIfNeeded()

                functionalConfigManager.functionConfigMappingFlow.collect { mapping ->
                    val chatConfigId =
                            mapping[FunctionType.CHAT] ?: FunctionalConfigManager.DEFAULT_CONFIG_ID
                    if (_activeConfigId.value != chatConfigId) {
                        _isInitialized.value = false
                    }
                    _activeConfigId.value = chatConfigId
                    _functionalConfigInitialized.value = true

                    _activeChatModelConfig.value
                        ?.takeIf { config -> config.id == chatConfigId }
                        ?.let { config ->
                            updateStateFromConfig(config)
                            _isInitialized.value = true
                        }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                AppLogger.d(TAG, "初始化功能配置映射监听已取消")
            } catch (e: Exception) {
                AppLogger.e(TAG, "初始化功能配置映射时出错", e)
            }
        }

        configScope.launch {
            try {
                modelConfigManager.initializeIfNeeded()

                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                _activeConfigId
                    .flatMapLatest { configId -> modelConfigManager.getModelConfigFlow(configId) }
                    .collect { config ->
                        _activeChatModelConfig.value = config
                        if (
                            _functionalConfigInitialized.value &&
                                config.id == _activeConfigId.value
                        ) {
                            updateStateFromConfig(config)
                            _isInitialized.value = true
                        }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                AppLogger.d(TAG, "模型配置收集监听已取消")
                _isInitialized.value = true
            } catch (e: Exception) {
                AppLogger.e(TAG, "收集模型配置时出错", e)
                _isInitialized.value = true
            }
        }

        // 加载用户偏好设置
        initializeSettingsCollection()

        // 异步创建AI服务实例，避免在主线程上执行阻塞操作
        configScope.launch {
            AppLogger.d(TAG, "开始在后台线程创建EnhancedAIService")
            val enhancedAiService = EnhancedAIService.getInstance(context)
            AppLogger.d(TAG, "EnhancedAIService创建完成")
            withContext(Dispatchers.Main) {
                onConfigChanged(enhancedAiService)
            }
        }
    }

    private fun updateStateFromConfig(config: ModelConfigData) {
        _apiKey.value = config.apiKey
        _apiEndpoint.value = config.apiEndpoint
        _modelName.value = config.modelName
        _apiProviderType.value = config.apiProviderType
        _contextLength.value = config.contextLength
        _maxContextLength.value = config.maxContextLength
        _enableMaxContextMode.value = config.enableMaxContextMode
        _summaryTokenThreshold.value = config.summaryTokenThreshold
        _enableSummary.value = config.enableSummary
        _enableSummaryByMessageCount.value = config.enableSummaryByMessageCount
        _summaryMessageCountThreshold.value = config.summaryMessageCountThreshold
    }

    /**
     * [modelIndexOverride] is the model in [configIdOverride] the turn sends to; without an
     * override the chat's own routing (its Orbit's model, else the chat function's) names it.
     */
    suspend fun resolveChatContextSettings(
        configIdOverride: String? = null,
        chatId: String? = contextChatId.value,
        modelIndexOverride: Int? = null,
    ): ChatContextSettings {
        modelConfigManager.initializeIfNeeded()
        val override = configIdOverride?.trim()?.takeIf { it.isNotEmpty() }
        // The configuration read while routing, so it is not read twice.
        var read: ModelConfigData? = null
        val routed = if (override != null) null
            else com.ai.assistance.operit.features.orbit.OrbitModels.mapping(context, FunctionType.CHAT, chatId)
                ?: functionalConfigManager.getConfigMappingForFunction(FunctionType.CHAT) { id ->
                    modelConfigManager.getModelConfig(id).also { read = it }?.modelName
                }
        val configId = override ?: checkNotNull(routed).configId
        val modelIndex = if (override != null) modelIndexOverride else routed?.modelIndex
        val config = requireNotNull(read?.takeIf { it.id == configId } ?: modelConfigManager.getModelConfig(configId)) {
            "Model config not found: $configId"
        }
        val resolved = resolveChatContext(policyFor(chatId, config), config, selectedModel(config, modelIndex))
        return ChatContextSettings(configId, resolved.policy.windowK, resolved.capacityK,
            resolved.policy.maxMode, resolved.windowK, resolved.compactRatio,
            resolved.policy.autoCompact, resolved.policy.compactEveryUserTurns != null,
            resolved.policy.compactEveryUserTurns ?: 16)
    }

    suspend fun updateChatContextPolicy(chatId: String, configId: String = effectiveChatConfigId.value, transform: (ChatContextPolicy) -> ChatContextPolicy) {
        val config = requireNotNull(modelConfigManager.getModelConfig(configId))
        val orbit = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context)
            .current().ownerForChat(chatId) != null
        contextPreferences.update(chatId, config) { policy ->
            transform(policy).let { if (orbit) com.ai.assistance.operit.features.orbit.OrbitContextSettings.fixed(it) else it }
        }
    }

    suspend fun loadChatContext(chatId: String, configId: String, modelIndex: Int? = null): com.ai.assistance.operit.data.model.ResolvedChatContext {
        val config = requireNotNull(modelConfigManager.getModelConfig(configId))
        return resolveChatContext(policyFor(chatId, config), config, selectedModel(config, modelIndex))
    }

    private fun updateCurrentPolicy(transform: (ChatContextPolicy) -> ChatContextPolicy) {
        val chatId = contextChatId.value ?: return
        val configId = effectiveChatConfigId.value
        configScope.launch {
            updateChatContextPolicy(chatId, configId, transform)
        }
    }

    private suspend fun resolveEditableChatConfigId(): String {
        modelConfigManager.initializeIfNeeded()
        return effectiveChatConfigId.value
    }

    private fun initializeSettingsCollection() {
        // Collect feature toggle settings
        configScope.launch {
            apiPreferences.featureTogglesFlow.collect { toggles ->
                _featureToggles.value = toggles
            }
        }

        // Collect thinking mode setting
        configScope.launch {
            apiPreferences.enableThinkingModeFlow.collect { enabled ->
                _enableThinkingMode.value = enabled
            }
        }

        configScope.launch {
            apiPreferences.thinkingQualityLevelFlow.collect { level ->
                _thinkingQualityLevel.value = level
            }
        }

        // Collect memory auto update setting
        configScope.launch {
            apiPreferences.enableMemoryAutoUpdateFlow.collect { enabled ->
                _enableMemoryAutoUpdate.value = enabled
            }
        }

        // Collect auto read setting
        configScope.launch {
            apiPreferences.enableAutoReadFlow.collect { enabled ->
                _enableAutoRead.value = enabled
            }
        }

        // Collect keep screen on setting
        configScope.launch {
            apiPreferences.keepScreenOnFlow.collect { enabled ->
                _keepScreenOn.value = enabled
            }
        }

        // Collect enable tools setting
        configScope.launch {
            apiPreferences.enableToolsFlow.collect { enabled ->
                _enableTools.value = enabled
            }
        }

        // Collect tool prompt visibility setting
        configScope.launch {
            apiPreferences.toolPromptVisibilityFlow.collect { visibility ->
                _toolPromptVisibility.value = visibility
            }
        }

        // Collect tool prompt order setting
        configScope.launch {
            apiPreferences.toolPromptOrderFlow.collect { order ->
                _toolPromptOrder.value = order
            }
        }

        // Collect disable stream output setting
        configScope.launch {
            apiPreferences.disableStreamOutputFlow.collect { disabled ->
                _disableStreamOutput.value = disabled
            }
        }

        // Collect disable user preference description setting
        configScope.launch {
            apiPreferences.disableUserPreferenceDescriptionFlow.collect { disabled ->
                _disableUserPreferenceDescription.value = disabled
            }
        }

    }

    /**
     * 使用默认配置继续
     * @return 总是返回true，因为无需特定配置
     */
    fun useDefaultConfig(): Boolean {
        // 异步创建服务，避免阻塞
        configScope.launch {
            AppLogger.d(TAG, "使用默认配置初始化服务")
            val enhancedAiService = EnhancedAIService.getInstance(context)
            withContext(Dispatchers.Main) {
                // 通知ViewModel配置已更改
                onConfigChanged(enhancedAiService)
            }
        }
        return true
    }

    /** 更新API密钥 */
    fun updateApiKey(key: String) {
        _apiKey.value = key
    }

    /** 更新API端点 */
    fun updateApiEndpoint(endpoint: String) {
        _apiEndpoint.value = endpoint
    }

    /** 更新模型名称 */
    fun updateModelName(modelName: String) {
        _modelName.value = modelName
    }

    /** 更新API提供商类型 */
    fun updateApiProviderType(providerType: ApiProviderType) {
        _apiProviderType.value = providerType
    }

    /** 保存API设置 */
    fun saveApiSettings() {
        configScope.launch {
            try {
                persistApiSettings(
                    apiKey = _apiKey.value,
                    apiEndpoint = _apiEndpoint.value,
                    modelName = _modelName.value,
                    providerType = _apiProviderType.value
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "保存API密钥失败: ${e.message}", e)
            }
        }
    }

    suspend fun saveDeepSeekConfiguration(expectedConfigId: String, apiKey: String) {
        try {
            val normalizedApiKey = ApiKeyFormatValidator.normalize(apiKey)
            require(ApiKeyFormatValidator.isValid(normalizedApiKey)) {
                "DeepSeek API Key format is invalid"
            }
            check(_activeConfigId.value == expectedConfigId) {
                "Active chat configuration changed while saving"
            }
            val targetConfig = checkNotNull(modelConfigManager.getModelConfig(expectedConfigId)) {
                "Active chat configuration no longer exists"
            }
            check(
                ApiProviderType.fromProviderTypeId(targetConfig.apiProviderTypeId) ==
                    ApiProviderType.DEEPSEEK
            ) {
                "Active chat configuration is not a DeepSeek configuration"
            }
            modelConfigManager.updateSingleApiKey(expectedConfigId, normalizedApiKey)
            check(_activeConfigId.value == expectedConfigId) {
                "Active chat configuration changed while saving"
            }
            val enhancedAiService =
                withContext(Dispatchers.IO) {
                    EnhancedAIService.refreshServiceForFunction(context, FunctionType.CHAT)
                    EnhancedAIService.getInstance(context)
                }
            withContext(Dispatchers.Main) { onConfigChanged(enhancedAiService) }
            _isConfigured.value = true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "保存 DeepSeek 配置失败: ${e.message}", e)
            throw e
        }
    }

    private suspend fun persistApiSettings(
        apiKey: String,
        apiEndpoint: String,
        modelName: String,
        providerType: ApiProviderType
    ) {
        val configId = _activeConfigId.value
        modelConfigManager.updateModelConfig(
            configId,
            apiKey,
            apiEndpoint,
            modelName,
            providerType
        )
        AppLogger.d(TAG, "API配置已保存到ModelConfigManager")

        val enhancedAiService =
            withContext(Dispatchers.IO) { EnhancedAIService.getInstance(context) }
        withContext(Dispatchers.Main) { onConfigChanged(enhancedAiService) }
        _isConfigured.value = true
    }

    fun toggleFeature(featureKey: String) {
        configScope.launch {
            val normalizedKey = featureKey.trim()
            if (normalizedKey.isEmpty()) {
                return@launch
            }
            val currentValue =
                _featureToggles.value[normalizedKey] ?: ApiPreferences.DEFAULT_FEATURE_TOGGLE_STATE
            val newValue = !currentValue
            apiPreferences.saveFeatureToggle(normalizedKey, newValue)
            _featureToggles.value = _featureToggles.value + (normalizedKey to newValue)
        }
    }

    /** 切换思考模式 */
    fun toggleThinkingMode() {
        configScope.launch {
            val newValue = !_enableThinkingMode.value
            apiPreferences.updateThinkingSettings(enableThinkingMode = newValue)
            _enableThinkingMode.value = newValue
        }
    }

    /**
     * 直接设定思考模式。幂等：重复设定同一个值不会重复落盘，避免并发调用时互相取反。
     */
    fun setThinkingMode(enabled: Boolean) {
        if (_enableThinkingMode.value == enabled) return
        _enableThinkingMode.value = enabled
        configScope.launch { apiPreferences.updateThinkingSettings(enableThinkingMode = enabled) }
    }

    fun updateThinkingQualityLevel(level: Int) {
        val clampedRequest = level.coerceIn(
            ApiPreferences.MIN_THINKING_QUALITY_LEVEL,
            ApiPreferences.MAX_THINKING_QUALITY_LEVEL
        )
        // 幂等：档位没变就不落盘，避免拖动/防抖重复写入同一份偏好
        if (_thinkingQualityLevel.value == clampedRequest) return
        configScope.launch {
            apiPreferences.saveThinkingQualityLevel(clampedRequest)
            _thinkingQualityLevel.value = clampedRequest
        }
    }

    /** 切换记忆自动更新 */
    fun toggleMemoryAutoUpdate() {
        configScope.launch {
            val newValue = !_enableMemoryAutoUpdate.value
            apiPreferences.saveEnableMemoryAutoUpdate(newValue)
            _enableMemoryAutoUpdate.value = newValue
        }
    }

    /** 切换自动朗读 */
    fun toggleAutoRead() {
        configScope.launch {
            val newValue = !_enableAutoRead.value
            apiPreferences.saveEnableAutoRead(newValue)
            _enableAutoRead.value = newValue
        }
    }

    /** 切换禁用流式输出 */
    fun toggleDisableStreamOutput() {
        configScope.launch {
            val newValue = !_disableStreamOutput.value
            apiPreferences.saveDisableStreamOutput(newValue)
            _disableStreamOutput.value = newValue
        }
    }

    /** 切换禁用用户偏好描述 */
    fun toggleDisableUserPreferenceDescription() {
        configScope.launch {
            val newValue = !_disableUserPreferenceDescription.value
            apiPreferences.saveDisableUserPreferenceDescription(newValue)
            _disableUserPreferenceDescription.value = newValue
        }
    }

    /** These controls now edit only the selected conversation. */
    fun updateContextLength(length: Float) = updateCurrentPolicy { it.copy(windowK = length) }
    fun updateSummaryTokenThreshold(threshold: Float) {
        val window = effectiveContextLength.value
        updateCurrentPolicy { it.copy(compactAtK = (window * threshold).coerceAtLeast(1f)) }
    }
    fun updateMaxContextLength(length: Float) {
        val configId = effectiveChatConfigId.value
        configScope.launch {
            val config = modelConfigManager.getModelConfig(configId) ?: return@launch
            modelConfigManager.updateContextSettings(configId, config.contextLength, length, config.enableMaxContextMode)
        }
    }
    fun toggleEnableMaxContextMode() = updateCurrentPolicy { it.copy(maxMode = !it.maxMode) }
    fun toggleEnableSummary() = updateCurrentPolicy { it.copy(autoCompact = !it.autoCompact) }
    fun toggleEnableSummaryByMessageCount() = updateCurrentPolicy {
        it.copy(compactEveryUserTurns = if (it.compactEveryUserTurns == null) 16 else null)
    }
    fun updateSummaryMessageCountThreshold(threshold: Int) = updateCurrentPolicy {
        it.copy(compactEveryUserTurns = threshold)
    }

    /** 切换工具启用/禁用 */
    fun toggleTools() {
        configScope.launch {
            val newValue = !_enableTools.value
            apiPreferences.saveEnableTools(newValue)
            _enableTools.value = newValue
        }
    }

    fun saveToolPromptVisibility(toolName: String, isVisible: Boolean) {
        configScope.launch {
            apiPreferences.saveToolPromptVisibility(toolName, isVisible)
            _toolPromptVisibility.value = _toolPromptVisibility.value + (toolName to isVisible)
        }
    }

    fun saveToolPromptVisibilityMap(visibilityMap: Map<String, Boolean>) {
        configScope.launch {
            apiPreferences.saveToolPromptVisibilityMap(visibilityMap)
            _toolPromptVisibility.value = visibilityMap
        }
    }

    fun saveToolPromptOrder(order: List<String>) {
        configScope.launch {
            apiPreferences.saveToolPromptOrder(order)
            _toolPromptOrder.value = order
        }
    }
}
