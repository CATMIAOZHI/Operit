package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.withModelProtocol
import com.ai.assistance.operit.data.model.ModelProtocol
import com.ai.assistance.operit.data.model.protocolSettingsForModel
import com.ai.assistance.operit.data.model.supportsModelProtocolOverrides

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.plugins.toolpkg.ToolPkgAiProviderRegistry
import com.ai.assistance.operit.util.AppLogger
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/**
 * A factory for creating and managing a shared OkHttpClient instance.
 * Using a shared client allows for efficient reuse of connections and resources.
 */
internal data class LlmRequestTraceContext(
    val requestId: String,
    val provider: String,
    val model: String,
    val stream: Boolean,
    val attempt: Int,
    val endpointLabel: String
)

private object LlmNetworkEventListenerFactory : EventListener.Factory {
    override fun create(call: Call): EventListener {
        return LlmNetworkEventListener(
            call.request().tag(LlmRequestTraceContext::class.java),
            call.request().tag(com.ai.assistance.operit.core.chat.LlmRequestPerf::class.java),
            call.request().tag(LlmAttempt::class.java)?.also { it.observed = true },
        )
    }
}

private class LlmNetworkEventListener(
    private val traceContext: LlmRequestTraceContext?,
    /** 这次请求的计时卡，没有就只写原来的逐条日志。 */
    private val perf: com.ai.assistance.operit.core.chat.LlmRequestPerf?,
    private val attempt: LlmAttempt?,
) : EventListener() {
    private val startedAtNs = System.nanoTime()

    /** Ends the call when its connection takes too long to be ready. */
    @Volatile private var opening: java.util.concurrent.ScheduledFuture<*>? = null

    private fun opened() {
        opening?.cancel(false)
        opening = null
    }

    private fun elapsedMs(): Long = (System.nanoTime() - startedAtNs) / 1_000_000

    private fun prefix(): String {
        val requestId = traceContext?.requestId ?: "unknown"
        val provider = traceContext?.provider ?: "unknown"
        val model = traceContext?.model ?: "unknown"
        val attempt = traceContext?.attempt ?: -1
        val stream = traceContext?.stream ?: false
        return "[req=$requestId provider=$provider model=$model attempt=$attempt stream=$stream]"
    }

    private fun log(stage: String, details: String = "") {
        perf?.network(stage)
        val suffix = if (details.isBlank()) "" else " | $details"
        AppLogger.d("AIHttpTrace", "${prefix()} +${elapsedMs()}ms $stage$suffix")
    }

    private fun logFailure(stage: String, error: IOException, details: String = "") {
        val message = buildString {
            append("${prefix()} +${elapsedMs()}ms $stage")
            if (details.isNotBlank()) {
                append(" | ")
                append(details)
            }
            append(" | ")
            append(error.javaClass.simpleName)
            append(": ")
            append(error.message ?: "no message")
        }
        AppLogger.e("AIHttpTrace", message, error)
    }

    private fun formatSocketAddress(socketAddress: InetSocketAddress): String {
        return "${socketAddress.hostString}:${socketAddress.port}"
    }

    private fun formatAddresses(addresses: List<InetAddress>): String {
        return addresses.joinToString(",") { it.hostAddress ?: it.hostName }
    }

    private fun describeRequest(request: Request): String {
        val bodyBytes = runCatching { request.body?.contentLength() ?: -1L }.getOrDefault(-1L)
        return "${request.method} ${request.url.scheme}://${request.url.host}:${request.url.port}${request.url.encodedPath}, bodyBytes=$bodyBytes"
    }

    override fun callStart(call: Call) {
        log("callStart", describeRequest(call.request()))
    }

    override fun dnsStart(call: Call, domainName: String) {
        log("dnsStart", "host=$domainName")
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        log("dnsEnd", "host=$domainName, addresses=${formatAddresses(inetAddressList)}")
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        opened()
        opening = LlmNetwork.limitOpening(call)
        log("connectStart", "target=${formatSocketAddress(inetSocketAddress)}, proxy=${proxy.type()}")
    }

    override fun secureConnectStart(call: Call) {
        log("secureConnectStart")
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        val tlsVersion = handshake?.tlsVersion?.javaName ?: "unknown"
        val cipherSuite = handshake?.cipherSuite?.javaName ?: "unknown"
        log("secureConnectEnd", "tls=$tlsVersion, cipher=$cipherSuite")
    }

    override fun connectEnd(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?
    ) {
        opened()
        log(
            "connectEnd",
            "target=${formatSocketAddress(inetSocketAddress)}, protocol=${protocol ?: "unknown"}"
        )
    }

    override fun connectFailed(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
        ioe: IOException
    ) {
        opened()
        logFailure(
            "connectFailed",
            ioe,
            "target=${formatSocketAddress(inetSocketAddress)}, proxy=${proxy.type()}, protocol=${protocol ?: "unknown"}"
        )
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        opened()
        attempt?.connected()
        val route = runCatching { formatSocketAddress(connection.route().socketAddress) }.getOrDefault("unknown")
        log("connectionAcquired", "route=$route, protocol=${connection.protocol()}")
    }

    override fun connectionReleased(call: Call, connection: Connection) {
        val route = runCatching { formatSocketAddress(connection.route().socketAddress) }.getOrDefault("unknown")
        log("connectionReleased", "route=$route, protocol=${connection.protocol()}")
    }

    override fun requestHeadersStart(call: Call) {
        log("requestHeadersStart")
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        log("requestHeadersEnd", describeRequest(request))
    }

    override fun requestBodyStart(call: Call) {
        log("requestBodyStart")
    }

    override fun requestBodyEnd(call: Call, byteCount: Long) {
        log("requestBodyEnd", "bytes=$byteCount")
    }

    override fun responseHeadersStart(call: Call) {
        log("responseHeadersStart")
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        LlmNetwork.answered(call.request().url.host)
        log("responseHeadersEnd", "code=${response.code}, message=${response.message}")
    }

    override fun responseBodyStart(call: Call) {
        log("responseBodyStart")
    }

    override fun responseBodyEnd(call: Call, byteCount: Long) {
        log("responseBodyEnd", "bytes=$byteCount")
    }

    override fun callEnd(call: Call) {
        opened()
        log("callEnd")
    }

    override fun callFailed(call: Call, ioe: IOException) {
        opened()
        logFailure("callFailed", ioe)
    }
}

private object SharedHttpClient {
    val instance: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(LlmNetwork.CONNECT_SECONDS, TimeUnit.SECONDS)
            // A reply that is not streamed may take long to come, without a sign of life before it.
            .readTimeout(1000, TimeUnit.SECONDS)
            .writeTimeout(1000, TimeUnit.SECONDS)
            // A lost network says nothing: without these a request waits on a connection long gone,
            // and the next one is sent over it again.
            .pingInterval(LlmNetwork.PING_SECONDS, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val streamed = chain.request().tag(LlmAttempt::class.java)?.stream == true
                (if (streamed) chain.withReadTimeout(LlmNetwork.SILENCE_SECONDS.toInt(), TimeUnit.SECONDS) else chain).proceed(chain.request())
            }
            .eventListenerFactory(LlmNetworkEventListenerFactory)
            // Use a connection pool to reuse connections, improving latency and reducing resource usage.
            // Increased idle connections to 10 from the default of 5.
            .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
            // Explicitly enable HTTP/2, which is the default but good to have declared.
            // OkHttp will use HTTP/2 if the server supports it, falling back to HTTP/1.1.
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            // With Orbit Proxy on, model requests use its "model" login, so rules can route them.
            .let {
                if (com.ai.assistance.operit.features.orbit.proxy.OrbitNet.active) {
                    com.ai.assistance.operit.features.orbit.proxy.OrbitNet.attach(
                        it, com.ai.assistance.operit.features.orbit.proxy.OrbitNet.Feature.MODEL
                    )
                } else it
            }
            .build()
    }
}

internal fun parseProviderCustomHeaders(customHeadersJson: String): Map<String, String> {
    return try {
        val headers = mutableMapOf<String, String>()
        if (customHeadersJson.isNotEmpty() && customHeadersJson != "{}") {
            val jsonObject = JSONObject(customHeadersJson)
            for (key in jsonObject.keys()) {
                headers[key] = jsonObject.getString(key)
            }
        }
        headers
    } catch (e: Exception) {
        AppLogger.e("AIServiceFactory", "解析自定义请求头失败", e)
        emptyMap()
    }
}

/** AI服务工厂，根据提供商类型创建相应的AIService实例 */
object AIServiceFactory {
    /** What a configuration of a retired provider is told: the engine left the phone, or the local server went. */
    fun retiredProviderMessage(context: Context, providerType: ApiProviderType): String = context.getString(
        if (providerType == ApiProviderType.MNN || providerType == ApiProviderType.LLAMA_CPP) {
            com.ai.assistance.operit.R.string.local_llm_removed
        } else {
            com.ai.assistance.operit.R.string.local_server_provider_removed
        }
    )


    /**
     * 创建AI服务实例（统一统计记录边界）。
     *
     * 所有服务（包括连接测试器直接创建的探测服务）都在这里统一包装
     * [TokenTrackingAIService]：任何 sendMessage/testConnection 调用都会落入
     * 统计账本，业务分类由调用方通过 sendMessage 的 statsCategory 声明。
     *
     * @param config 模型配置数据
     * @param modelConfigManager 模型配置管理器，用于多API Key模式
     * @param context Android上下文
     * @return 对应的AIService实现
     */
    fun createService(
        config: ModelConfigData,
        modelConfigManager: ModelConfigManager,
        context: Context,
        allowPluginProviders: Boolean = true,
        useSnapshotApiKeys: Boolean = false,
    ): AIService {
        // Checked on the stored provider, before a model protocol or a plugin can stand in for it.
        ApiProviderType.fromProviderTypeId(config.apiProviderTypeId)?.takeIf { it.isRetired }?.let {
            error(retiredProviderMessage(context, it))
        }
        val rawService = buildService(config.withModelProtocol(), modelConfigManager, context, allowPluginProviders, useSnapshotApiKeys)
        return TokenTrackingAIService(
            delegate = rawService,
            context = context,
            configId = config.id,
        )
    }

    private fun buildService(
        config: ModelConfigData,
        modelConfigManager: ModelConfigManager,
        context: Context,
        allowPluginProviders: Boolean,
        useSnapshotApiKeys: Boolean,
    ): AIService {
        val providerTypeId = config.apiProviderTypeId.trim()
        ToolPkgAiProviderRegistry.get(providerTypeId)?.let { provider ->
            require(allowPluginProviders) { "Plugin providers do not support isolated prediction requests" }
            return ToolPkgJsAiProviderService(
                config = config,
                provider = provider
            )
        }

        val httpClient = SharedHttpClient.instance
        val customHeaders = parseProviderCustomHeaders(config.customHeaders)
        val providerType =
            ApiProviderType.fromProviderTypeId(providerTypeId)
                ?: throw IllegalArgumentException(
                    "AI provider type not found or not enabled: $providerTypeId"
                )
        if (providerType == ApiProviderType.OPENCODE_ZEN_FREE &&
            !OpenCodeZenFree.isFreeModel(config.modelName)) {
            throw IllegalArgumentException(context.getString(R.string.provider_opencode_zen_free_model_required))
        }

        // 根据配置决定使用单个API Key还是多API Key轮询
        val apiKeyProvider = if (providerType == ApiProviderType.OPENCODE_ZEN_FREE) {
            SingleApiKeyProvider(config.apiKey)
        } else if (config.useMultipleApiKeys) {
            if (useSnapshotApiKeys) SnapshotApiKeyProvider(config)
            else MultiApiKeyProvider(config.id, modelConfigManager)
        } else {
            SingleApiKeyProvider(config.apiKey)
        }

        // 图片处理支持标志
        val supportsVision = config.enableDirectImageProcessing
        // 音频/视频输入支持标志（OpenAI兼容的多模态content数组）
        val supportsAudio = config.enableDirectAudioProcessing
        val supportsVideo = config.enableDirectVideoProcessing
        // Tool Call支持标志
        val enableToolCall = config.enableToolCall

        if (providerType == ApiProviderType.OPENCODE_ZEN_FREE &&
            OpenCodeZenFree.usesResponses(
                config.modelName,
                config.protocolSettingsForModel(config.modelName).protocol,
            )) {
            return OpenAIResponsesProvider(
                responsesApiEndpoint = OpenCodeZenFree.RESPONSES_ENDPOINT,
                apiKeyProvider = apiKeyProvider,
                modelName = config.modelName,
                client = httpClient,
                responsesProviderType = providerType,
                supportsVision = supportsVision,
                supportsAudio = supportsAudio,
                supportsVideo = supportsVideo,
                enableToolCall = enableToolCall,
                // Muse Spark and the other Responses models of this provider receive their catalog
                // entry like every other free model, so the body clamps to it exactly as the
                // thinking menu does. Without it the menu would report a clamped level while the
                // body still carried the raw one.
                catalogReasoningEfforts =
                    config.protocolSettingsForModel(config.modelName).reasoningEfforts,
            )
        }

        /** Chat Completions that send the reasoning of earlier replies back as reasoning_content. */
        fun chatWithReasoning() = KimiProvider(
            apiEndpoint = config.apiEndpoint,
            apiKeyProvider = apiKeyProvider,
            modelName = config.modelName,
            client = httpClient,
            customHeaders = customHeaders,
            providerType = providerType,
            supportsVision = supportsVision,
            supportsAudio = supportsAudio,
            supportsVideo = supportsVideo,
            enableToolCall = enableToolCall,
            configureThinking = false,
            reasoningEfforts = config.protocolSettingsForModel(config.modelName).reasoningEfforts,
        )

        if (supportsModelProtocolOverrides(config.apiProviderTypeId) &&
            config.protocolSettingsForModel(config.modelName).protocol == ModelProtocol.CHAT_REASONING
        ) {
            return chatWithReasoning()
        }
        
        return when (providerType) {
            // Go's chat models need their reasoning back: DeepSeek requires it on every request with
            // tools. So it does not wait for the model's catalog entry; a model set to plain Chat
            // Completions has left this provider type by now (see withModelProtocol).
            ApiProviderType.OPENCODE_GO -> chatWithReasoning()

            // OpenAI格式，支持原生和兼容OpenAI API的服务
            ApiProviderType.OPENAI,
            ApiProviderType.OPENAI_GENERIC,
            ApiProviderType.OPENCODE_ZEN_FREE ->
                OpenAIProvider(
                    apiEndpoint = if (providerType == ApiProviderType.OPENCODE_ZEN_FREE)
                        OpenCodeZenFree.CHAT_ENDPOINT else config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = if (providerType == ApiProviderType.OPENCODE_ZEN_FREE)
                        emptyMap() else customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall,
                    catalogReasoningEfforts =
                        config.protocolSettingsForModel(config.modelName).reasoningEfforts,
                )

            ApiProviderType.OPENAI_RESPONSES,
            ApiProviderType.OPENAI_RESPONSES_GENERIC ->
                OpenAIResponsesProvider(
                    responsesApiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    responsesProviderType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall,
                    catalogReasoningEfforts =
                        config.protocolSettingsForModel(config.modelName).reasoningEfforts,
                )

            ApiProviderType.GROK_ACCOUNT -> {
                val manager = com.ai.assistance.operit.data.api.ProviderAccountManager.get(context,
                    com.ai.assistance.operit.data.api.AccountProvider.GROK)
                GrokAccountProvider(
                    manager, config.modelName, manager.requestClient(httpClient), customHeaders,
                    supportsVision, enableToolCall,
                )
            }

            ApiProviderType.COMMAND_CODE -> {
                val manager = com.ai.assistance.operit.data.api.ProviderAccountManager.get(context,
                    com.ai.assistance.operit.data.api.AccountProvider.COMMAND_CODE)
                CommandCodeProvider(
                    manager, config.modelName, manager.requestClient(httpClient), customHeaders,
                    supportsVision, enableToolCall,
                )
            }

            ApiProviderType.GOOGLE_ANTIGRAVITY -> {
                val manager = com.ai.assistance.operit.data.api.ProviderAccountManager.get(context,
                    com.ai.assistance.operit.data.api.AccountProvider.ANTIGRAVITY)
                val keys = AccountApiKeyProvider(manager)
                GeminiProvider(
                    apiEndpoint = com.ai.assistance.operit.data.api.ProviderAccountManager.CCA_DAILY,
                    apiKeyProvider = keys, modelName = config.modelName,
                    client = manager.requestClient(httpClient), providerType = providerType,
                    supportsVision = supportsVision, supportsAudio = supportsAudio, supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall, antigravity = AntigravityTransport(manager, config.modelName, keys),
                )
            }

            ApiProviderType.OPENAI_CODEX -> {
                val authManager = com.ai.assistance.operit.data.api.CodexAuthManager.getInstance(context)
                CodexProvider(
                    authManager = authManager,
                    modelName = config.modelName,
                    httpClient = authManager.requestClient(httpClient),
                    customHeaders = customHeaders,
                    supportsVision = supportsVision,
                    supportsAudio = false,
                    supportsVideo = false,
                    supportsFiles = supportsVision,
                    enableToolCall = enableToolCall,
                )
            }

            // Claude 订阅账户登录：令牌来自账户管理器，请求仍走 Anthropic 原生格式
            ApiProviderType.CLAUDE_ACCOUNT -> {
                val manager = com.ai.assistance.operit.data.api.ProviderAccountManager.get(
                    context,
                    com.ai.assistance.operit.data.api.AccountProvider.CLAUDE,
                )
                ClaudeProvider(
                    config.apiEndpoint,
                    AccountApiKeyProvider(manager),
                    config.modelName,
                    manager.requestClient(httpClient),
                    customHeaders,
                    providerType,
                    supportsVision,
                    enableToolCall,
                    config.enableClaude1hPromptCache,
                    config.id,
                )
            }

            // Claude格式，支持Anthropic Claude系列
            ApiProviderType.ANTHROPIC,
            ApiProviderType.ANTHROPIC_GENERIC ->
                ClaudeProvider(
                    config.apiEndpoint,
                    apiKeyProvider,
                    config.modelName,
                    httpClient,
                    customHeaders,
                    providerType,
                    supportsVision,
                    enableToolCall,
                    config.enableClaude1hPromptCache,
                    config.id,
                )

            // Gemini格式，支持Google Gemini系列及通用Gemini端点
            ApiProviderType.GOOGLE,
            ApiProviderType.GEMINI_GENERIC ->
                GeminiProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    enableGoogleSearch = config.enableGoogleSearch,
                    enableInteractions = config.enableGeminiInteractions,
                    configurationId = config.id,
                    interactionGeneration = config.geminiInteractionGeneration,
                    loadInteractionConfig = modelConfigManager::getModelConfig,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall,
                )

            // Ollama 云端使用OpenAI兼容格式
            ApiProviderType.OLLAMA_CLOUD ->
                OllamaProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )

            ApiProviderType.LMSTUDIO, ApiProviderType.OLLAMA, ApiProviderType.OPENAI_LOCAL,
            ApiProviderType.MNN, ApiProviderType.LLAMA_CPP ->
                error(retiredProviderMessage(context, providerType))

            // 阿里云（通义千问）使用QwenProvider
            ApiProviderType.ALIYUN ->
                QwenAIProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    qwenProviderType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )

            // 其他中文服务商，当前使用OpenAI Provider (大多数兼容OpenAI格式)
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
                OpenAIProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )

            ApiProviderType.MOONSHOT ->
                KimiProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.MIMO ->
                MimoProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.DEEPSEEK ->
                DeepseekProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.MISTRAL ->
                MistralProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.SILICONFLOW ->
                QwenAIProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    qwenProviderType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.OPENROUTER ->
                OpenRouterProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.FOUR_ROUTER ->
                FourRouterProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.NOUS_PORTAL ->
                NousPortalProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.DOUBAO ->
                DoubaoAIProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
            ApiProviderType.NVIDIA ->
                NvidiaAIProvider(
                    apiEndpoint = config.apiEndpoint,
                    apiKeyProvider = apiKeyProvider,
                    modelName = config.modelName,
                    client = httpClient,
                    customHeaders = customHeaders,
                    providerType = providerType,
                    supportsVision = supportsVision,
                    supportsAudio = supportsAudio,
                    supportsVideo = supportsVideo,
                    enableToolCall = enableToolCall
                )
        }
    }
}
