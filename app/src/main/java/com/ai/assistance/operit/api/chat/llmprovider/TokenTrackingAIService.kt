package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.data.model.ModelOption
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.data.stats.TokenStatCategory
import com.ai.assistance.operit.data.stats.TokenStatIdentityResolver
import com.ai.assistance.operit.data.stats.TokenStatRequestContext
import com.ai.assistance.operit.data.stats.TokenStatSpool
import com.ai.assistance.operit.data.stats.TokenStatStatus
import com.ai.assistance.operit.data.stats.TokenStatsLedger
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.stream.RevisableTextStream
import com.ai.assistance.operit.util.stream.SharedStream
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.stream.StreamCollector
import com.ai.assistance.operit.util.stream.TextStreamEvent
import com.ai.assistance.operit.util.stream.TextStreamEventCarrier
import com.ai.assistance.operit.util.stream.TimeoutException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException as JavaTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking

/** A successful model call cannot hide loss of its accepted usage event. */
class TokenStatsPersistenceException(message: String, cause: Throwable? = null) :
    java.io.IOException(message, cause)

/**
 * 统一 usage 记录边界（阶段 2）：包装任意 [AIService]，在逻辑请求级别记录统计事件，
 * 覆盖普通响应、流式响应、正常结束、用户取消、超时与失败。
 *
 * 边界语义（稳定且可解释）：
 * - 一次 sendMessage 调用 = 一个事件。provider 内部重试不产生独立事件；不同 attempt
 *   的 usage 按分量累加（同一 attempt 重复上报按“最新非空字段”合并），最终只落一个
 *   事件，状态为最终结果。eventId 在请求开始时生成一次，配合 DAO 的 IGNORE 插入
 *   幂等防重。
 * - 首个真实内容 chunk（非空，含仅空白 chunk）到达时设置首 token 时间；
 *   空字符串 chunk 不记录；无内容响应保持 null。
 * - 取消（[CancellationException]）不吞掉：先落 CANCELLED 事件再原样重抛。
 * - 超时按异常类型识别：coroutine [TimeoutCancellationException] /
 *   [TimeoutException] / [SocketTimeoutException] / java timeout → TIMEOUT；
 *   [InterruptedIOException] 只有消息明确含 "timeout"（OkHttp 整调用超时）才算，
 *   线程中断等普通中断不算。明确的非超时取消（用户取消/协程取消）优先于 cause
 *   链中的 timeout 信号，避免 UserCancellationException(cause=InterruptedIOException)
 *   被误判为 TIMEOUT。
 * - 请求收尾同步解析价格并 fsync 完整事件到 TokenStatSpool，后台 writer 只做 Room
 *   insert。价格读取失败写 UNKNOWN；磁盘 append 失败会使成功调用明确失败。模型本身
 *   已失败/取消时，持久化故障作为 suppressed 异常保留，不覆盖原异常。
 * - 调用者 usage observer（外部回调）与 provider 业务隔离：非取消异常只记录日志，
 *   不改变账本/请求结果；取消遵循协程取消语义向上传播。
 */
class TokenTrackingAIService(
    private val delegate: AIService,
    private val context: Context,
    private val configId: String,
) : AIService {

    private val appContext: Context = context.applicationContext
    private val mediaBudget = when (delegate) {
        is OpenAIProvider -> delegate.mediaBudget
        is ClaudeProvider -> delegate.mediaBudget
        is GeminiProvider -> delegate.mediaBudget
        else -> null
    }

    override val inputTokenCount: Int get() = delegate.inputTokenCount
    override val cachedInputTokenCount: Int get() = delegate.cachedInputTokenCount
    override val outputTokenCount: Int get() = delegate.outputTokenCount
    override val providerModel: String get() = delegate.providerModel
    override val acceptsToolResultAudio: Boolean get() = delegate.acceptsToolResultAudio

    override fun resetTokenCounts() = delegate.resetTokenCounts()
    override fun cancelStreaming() = delegate.cancelStreaming()
    override suspend fun getModelsList(context: Context): Result<List<ModelOption>> =
        delegate.getModelsList(context)

    override suspend fun prepareInputHistory(history: List<PromptTurn>): List<PromptTurn> {
        val budget = mediaBudget ?: return history
        if (history is MediaRequestBudget.Prepared && history.owner === budget) return history
        return withContext(kotlinx.coroutines.Dispatchers.IO) { budget.prepare(history) }
    }
    override suspend fun calculateInputTokens(
        chatHistory: List<PromptTurn>,
        availableTools: List<ToolPrompt>?,
    ): Int {
        val sent = prepareInputHistory(chatHistory)
        val prepared = sent as? MediaRequestBudget.Prepared
        val text = delegate.calculateInputTokens(prepared?.measuredHistory ?: sent, availableTools)
        return (text.toLong() + (prepared?.extraTokens ?: 0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    override fun release() = delegate.release()

    override suspend fun sendMessage(
        context: Context,
        chatHistory: List<PromptTurn>,
        modelParameters: List<ModelParameter<*>>,
        enableThinking: Boolean,
        stream: Boolean,
        availableTools: List<ToolPrompt>?,
        preserveThinkInHistory: Boolean,
        onTokensUpdated: suspend (input: Int, cachedInput: Int, output: Int) -> Unit,
        onUsageReported: (suspend (ProviderUsageSnapshot, attempt: Int) -> Unit)?,
        onNonFatalError: suspend (error: String) -> Unit,
        enableRetry: Boolean,
        statsCategory: TokenStatCategory?,
    ): Stream<String> {
        // An Orbit's call is held to its token allowance before anything is sent, and counted after.
        val orbitTag = currentCoroutineContext()[com.ai.assistance.operit.features.orbit.OrbitUsageTag]
        if (orbitTag != null) {
            com.ai.assistance.operit.features.orbit.OrbitQuota.checkAllowed(appContext, orbitTag)
        }
        val sentHistory = prepareInputHistory(chatHistory)
        val meter = orbitTag?.let { OrbitMeter(sentHistory, availableTools) }
        val request = newRequest(statsCategory)
        meter?.let { m -> request.meteredInputTokens = { m.input } }
        val delegateStream =
            delegate.sendMessage(
                context = context,
                chatHistory = sentHistory,
                modelParameters = modelParameters,
                enableThinking = enableThinking,
                stream = stream,
                availableTools = availableTools,
                preserveThinkInHistory = preserveThinkInHistory,
                onTokensUpdated = onTokensUpdated,
                // 组合内部记录与调用者 callback：内部按 attempt 记账，调用者回调
                // 原样转发（每次上报都转发，不吞不重）；外部 observer 的异常与
                // provider 业务隔离（非取消只日志，取消仍传播）。
                onUsageReported = { usage, attempt ->
                    request.onUsage(usage, attempt)
                    forwardUsageObserver(onUsageReported, usage, attempt)
                },
                onNonFatalError = onNonFatalError,
                enableRetry = enableRetry,
                statsCategory = statsCategory,
            )
        return wrapStream(delegateStream, request, orbitTag, meter)
    }

    override suspend fun testConnection(
        context: Context,
        onUsageReported: (suspend (ProviderUsageSnapshot, attempt: Int) -> Unit)?,
    ): Result<String> {
        val request = newRequest(TokenStatCategory.CONNECTION_TEST)
        return try {
            val result =
                delegate.testConnection(context) { usage, attempt ->
                    request.onUsage(usage, attempt)
                    forwardUsageObserver(onUsageReported, usage, attempt)
                }
            // 失败 Result 也按统一 cause 分类（timeout/取消语义不丢），
            // 与抛出的异常走同一 classify。
            request.finish(
                result.exceptionOrNull()?.let { classify(it) } ?: TokenStatStatus.COMPLETED
            )
            val persistenceFailure = persistAndCapture(appContext, request, result.exceptionOrNull())
            when {
                result.isFailure -> result
                persistenceFailure != null -> Result.failure(persistenceFailure)
                else -> result
            }
        } catch (e: CancellationException) {
            request.finish(TokenStatStatus.CANCELLED)
            persistAndCapture(appContext, request, e)
            throw e
        } catch (e: Exception) {
            request.finish(classify(e))
            persistAndCapture(appContext, request, e)
            Result.failure(e)
        }
    }

    /**
     * 转发外部 usage observer 并隔离异常：调用者 callback 的非取消异常只记录日志，
     * 不进入 provider 解析/重试控制流，也不改变账本与请求结果；取消（调用者协程
     * 取消）原样向上传播，遵循协程取消语义。
     */
    private suspend fun forwardUsageObserver(
        observer: (suspend (ProviderUsageSnapshot, Int) -> Unit)?,
        usage: ProviderUsageSnapshot,
        attempt: Int,
    ) {
        val callback = observer ?: return
        try {
            callback(usage, attempt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "调用者 usage observer 异常，不影响请求与账本", e)
        }
    }

    private suspend fun newRequest(category: TokenStatCategory?): TokenStatRequestContext {
        val (provider, model) = resolveTokenStatIdentity(delegate)
        // 请求接受边界同时与两个线性化点串行：Room 事务中建身份+取
        // generation，且整个事务持有 spool restore lifecycle 锁。因此 raw restore
        // 不可能在“已判定接受”之后、身份事务进入 Room 之前关闭/替换数据库。
        val (acceptedGeneration, sessionEpoch) = TokenStatSpool.withRequestAdmission {
            TokenStatsLedger.ensureIdentityAndCaptureGeneration(
                appContext,
                configId,
                provider,
                model,
            )
        }
        return TokenStatRequestContext(
            eventId = "evt_${UUID.randomUUID().toString().replace("-", "")}",
            category = category ?: TokenStatCategory.OTHER,
            configId = configId,
            provider = provider,
            model = model,
            startedAtMs = System.currentTimeMillis(),
            acceptedGeneration = acceptedGeneration,
            // epoch 与上述 Room 身份事务在同一 restore lifecycle 临界区内捕获。
            sessionEpoch = sessionEpoch,
        )
    }

    /** 保持修订流语义：内部流带 eventChannel 时返回同接口的包装流。 */
    private fun wrapStream(
        delegateStream: Stream<String>,
        request: TokenStatRequestContext,
        orbitTag: com.ai.assistance.operit.features.orbit.OrbitUsageTag?,
        meter: OrbitMeter?,
    ): Stream<String> {
        val onFinished: (suspend () -> Unit)? = if (orbitTag == null || meter == null) null else {
            suspend { recordOrbitUsage(appContext, orbitTag, request, meter) }
        }
        return if (delegateStream is TextStreamEventCarrier) {
            TrackingRevisableStream(
                inner = delegateStream,
                eventChannel = delegateStream.eventChannel,
                request = request,
                appContext = appContext,
                meter = meter,
                onFinished = onFinished,
            )
        } else {
            TrackingStream(inner = delegateStream, request = request, appContext = appContext, meter = meter,
                onFinished = onFinished)
        }
    }

    /**
     * This Orbit call's own estimate, for whatever the provider does not report: what was sent, and
     * what came back so far. It never reads the service's running counters (some keep earlier calls'
     * numbers), so a call that fails, times out or is stopped still counts only itself.
     */
    private class OrbitMeter(private val sent: List<PromptTurn>, private val tools: List<ToolPrompt>?) {
        // Counted by kind of character and estimated once, so many short chunks do not each round down.
        @Volatile private var cjk = 0L
        @Volatile private var other = 0L

        fun onChunk(value: String) {
            if (value.isEmpty()) return
            val c = value.count { it.code in 0x4E00..0x9FFF }
            cjk += c
            other += value.length - c
        }

        /** Counted once, when first asked: the pricing and the allowance both use it. */
        val input: Long by lazy {
            sent.sumOf { com.ai.assistance.operit.util.ChatUtils.estimateTokenCount(it.content).toLong() } +
                (tools?.sumOf { com.ai.assistance.operit.util.ChatUtils.estimateTokenCount(it.toString()).toLong() } ?: 0L)
        }

        fun output(): Long = kotlin.math.ceil(cjk * 1.5 + other * 0.25).toLong()
    }

    private class TrackingStream(
        private val inner: Stream<String>,
        private val request: TokenStatRequestContext,
        private val appContext: Context,
        private val meter: OrbitMeter?,
        private val onFinished: (suspend () -> Unit)?,
    ) : Stream<String> {
        override val isLocked: Boolean get() = inner.isLocked
        override val bufferedCount: Int get() = inner.bufferedCount
        override suspend fun lock() = inner.lock()
        override suspend fun unlock() = inner.unlock()
        override fun clearBuffer() = inner.clearBuffer()

        override suspend fun collect(collector: StreamCollector<String>) {
            var sawFirstToken = false
            try {
                inner.collect { value ->
                    // 仅空白 chunk 也是真实输出内容（首空格/换行 token），
                    // 只有空字符串 chunk 不记录首 token。
                    if (!sawFirstToken && value.isNotEmpty()) {
                        sawFirstToken = true
                        request.onFirstToken()
                    }
                    meter?.onChunk(value)
                    collector.emit(value)
                }
            } catch (t: Throwable) {
                request.finish(classify(t))
                persistAndCapture(appContext, request, t, onFinished)
                throw t
            }
            request.finish(TokenStatStatus.COMPLETED)
            // The ledger prices the call first, so Orbit's own count can keep what it cost.
            recordSafely(appContext, request, onFinished)
        }
    }

    private class TrackingRevisableStream(
        private val inner: Stream<String>,
        override val eventChannel: SharedStream<TextStreamEvent>,
        private val request: TokenStatRequestContext,
        private val appContext: Context,
        private val meter: OrbitMeter?,
        private val onFinished: (suspend () -> Unit)?,
    ) : RevisableTextStream {
        override val isLocked: Boolean get() = inner.isLocked
        override val bufferedCount: Int get() = inner.bufferedCount
        override suspend fun lock() = inner.lock()
        override suspend fun unlock() = inner.unlock()
        override fun clearBuffer() = inner.clearBuffer()

        override suspend fun collect(collector: StreamCollector<String>) {
            var sawFirstToken = false
            try {
                inner.collect { value ->
                    if (!sawFirstToken && value.isNotEmpty()) {
                        sawFirstToken = true
                        request.onFirstToken()
                    }
                    meter?.onChunk(value)
                    collector.emit(value)
                }
            } catch (t: Throwable) {
                request.finish(classify(t))
                persistAndCapture(appContext, request, t, onFinished)
                throw t
            }
            request.finish(TokenStatStatus.COMPLETED)
            recordSafely(appContext, request, onFinished)
        }
    }

    companion object {
        private const val TAG = "TokenTrackingAIService"

        /**
         * Counts an ended Orbit call against its allowance, whether it finished, failed or was
         * stopped: what the provider reported, and this call's own count for whatever it did not
         * report, so neither a provider without usage reports nor a call cut short spends for free.
         * What the ledger priced the call at comes along for the usage page. Counting never fails
         * the call.
         */
        private suspend fun recordOrbitUsage(
            appContext: Context,
            tag: com.ai.assistance.operit.features.orbit.OrbitUsageTag,
            request: TokenStatRequestContext,
            meter: OrbitMeter,
        ) {
            try {
                val usage = request.aggregatedUsage()
                val input = usage?.let {
                    it.totalInputTokens
                        ?: listOfNotNull(it.uncachedInputTokens, it.cachedInputTokens, it.cacheWriteTokens)
                            .takeIf { parts -> parts.isNotEmpty() }?.sum()
                } ?: meter.input
                val output = usage?.let {
                    it.outputTokens?.plus(if (it.reasoningIncludedInOutput == false) it.reasoningTokens ?: 0L else 0L)
                } ?: meter.output()
                val frozen = request.frozenPricing
                // The ledger keeps only an exact cost. When it has none (no usage reported, or input
                // without its cache split), the money allowance goes by the tokens counted above at the
                // price already found for this call, in that price's currency, all as uncached input.
                // No second price lookup here: a price that could not be found stays unpriced, and the
                // allowance card asks for it.
                // A tiered price unknown for want of a reported length has its tier picked by this call's count.
                val priced = if (frozen?.cost != null) frozen.pricing
                    else frozen?.pricing?.takeIf { it.known } ?: frozen?.estimatePricing
                val allowanceCost = frozen?.cost ?: priced?.let {
                        com.ai.assistance.operit.data.stats.TokenCostCalculator.computeCost(
                            com.ai.assistance.operit.data.stats.TokenUsageInput(
                                uncachedInputTokens = input, cachedInputTokens = 0L, cacheWriteTokens = 0L,
                                outputTokens = output, reasoningIncludedInOutput = true, cacheWriteSeparateBilling = false,
                            ), it).amount
                    }
                val bill = com.ai.assistance.operit.features.orbit.OrbitQuota.Bill(
                    model = request.model,
                    // Cache reads count only when the whole input they are part of is known too.
                    cached = usage?.cachedInputTokens?.takeIf {
                        usage.totalInputTokens != null || (usage.uncachedInputTokens != null && usage.cacheWriteTokens != null)
                    },
                    cost = frozen?.cost,
                    // The currency of whichever price the amounts were worked out at.
                    currency = (priced ?: frozen?.pricing)?.currency ?: com.ai.assistance.operit.data.collects.PricingCurrency.CNY,
                    allowanceCost = allowanceCost,
                )
                com.ai.assistance.operit.features.orbit.OrbitQuota.record(appContext, tag, input, output, bill,
                    at = request.endedAtMs)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Orbit 用量记录失败，不影响请求", e)
            }
        }

        /** 单次统计落账的有界等待时长；测试可缩短以验证超时只日志不阻塞业务。 */
        internal var recordTimeoutMs: Long = 5_000L

        /**
         * 单次落账结果（评审 P1-1/P1-4：进程死亡边界必须向调用方暴露统计失败
         * 状态，不能伪装已记录）：
         * [DURABLE] means the complete event has been fsynced. Non-durable outcomes throw.
         */
        internal enum class RecordOutcome {
            DURABLE,
        }

        /**
         * 可靠、独立、持久落账（companion 版本，供嵌套流类使用）：
         * - 在请求收尾边界有界解析并冻结价格，随后同步 fsync 完整事件；
         * - 价格超时/失败形成 UNKNOWN 事件，append 失败抛明确持久化故障；
         * - [recordTimeoutMs] 只等待可选的 Room 可见性，不参与 durable 判定；
         * - 进程重启后由 OperitApplication 主动 [com.ai.assistance.operit.data.stats.TokenStatSpool.replay]
         *   重放（幂等 eventId IGNORE）。
         */
        internal suspend fun recordSafely(
            appContext: Context,
            request: TokenStatRequestContext,
            /**
             * Runs once the call's price is frozen (or could not be), before the event is written
             * and before waiting for Room; it still runs if writing fails.
             */
            afterPriced: (suspend () -> Unit)? = null,
        ): RecordOutcome {
            return withContext(NonCancellable) {
                var notified = false
                suspend fun notifyPriced() {
                    if (notified) return
                    notified = true
                    afterPriced?.invoke()
                }
                try {
                    val baseJson = request.toSpoolBaseJson()
                    val line =
                        try {
                            prepareLineBounded(appContext, request)
                        } catch (e: JavaTimeoutException) {
                            TokenStatsLedger.prepareUnresolvedEventLine(
                                request,
                                baseJson,
                                "pricing_read_timeout",
                            )
                        } catch (e: Exception) {
                            TokenStatsLedger.prepareUnresolvedEventLine(
                                request,
                                baseJson,
                                "pricing_read_failed:${e.javaClass.simpleName}",
                            )
                        }
                    notifyPriced()
                    if (!TokenStatSpool.append(appContext, line, request.eventId, request.sessionEpoch)) {
                        throw TokenStatsPersistenceException(
                            "Token statistics could not be durably persisted for ${request.eventId}",
                        )
                    }
                    TokenStatSpool.awaitRoomVisibility(request.eventId, recordTimeoutMs)
                    RecordOutcome.DURABLE
                } finally {
                    notifyPriced()
                }
            }
        }

        /**
         * Bounded pricing worker (P2-1): one daemon thread plus one queue slot. A wedged price
         * resolution cannot spawn unbounded threads; queue saturation immediately reports UNKNOWN
         * instead of starting more work.
         */
        private var pricingExecutor: ThreadPoolExecutor = newPricingExecutor()

        private fun newPricingExecutor() =
            ThreadPoolExecutor(
                1,
                1,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(1),
            ) { runnable -> Thread(runnable, "operit-token-stats-price").apply { isDaemon = true } }

        /** Discard a wedged pricing worker (interrupt-ignoring resolution) between tests. */
        internal fun resetPricingExecutorForTest() {
            pricingExecutor.shutdownNow()
            pricingExecutor = newPricingExecutor()
        }

        /**
         * Pricing resolution with a genuinely bounded lifecycle. The worker builds its own line
         * from a fresh base JSON via [com.ai.assistance.operit.data.stats.TokenStatsLedger.prepareEventLineDetached]
         * and never mutates [request] or any shared serialization object, so a timed-out task can
         * never race the caller's UNKNOWN fallback on the same objects (P2-1).
         */
        private fun prepareLineBounded(
            appContext: Context,
            request: TokenStatRequestContext,
        ): String {
            val task = FutureTask {
                runBlocking { TokenStatsLedger.prepareEventLineDetached(appContext, request) }
            }
            try {
                pricingExecutor.execute(task)
            } catch (e: RejectedExecutionException) {
                // Saturation (a previous resolution still wedged): report UNKNOWN immediately,
                // never start additional threads or queue unbounded work.
                throw JavaTimeoutException("pricing executor saturated")
            }
            return try {
                val result = task.get(TokenStatSpool.prepareTimeoutMs, TimeUnit.MILLISECONDS)
                // Apply the frozen snapshot on the caller thread only after success; the worker
                // never touches request, so these assignments cannot race a discarded task.
                request.frozenPricing = result.frozenPricing
                request.pricingResolutionDiagnostic = result.diagnostic
                result.line
            } catch (e: JavaTimeoutException) {
                task.cancel(true)
                throw e
            } catch (e: ExecutionException) {
                throw (e.cause ?: e)
            }
        }

        /** Keep the model error primary; persistence failure remains observable as suppressed. */
        private suspend fun persistAndCapture(
            appContext: Context,
            request: TokenStatRequestContext,
            original: Throwable?,
            afterPriced: (suspend () -> Unit)? = null,
        ): TokenStatsPersistenceException? =
            try {
                recordSafely(appContext, request, afterPriced)
                null
            } catch (e: TokenStatsPersistenceException) {
                original?.addSuppressed(e)
                e
            }

        /**
         * 结束状态分类。明确的非超时取消（用户取消/协程取消）优先：其 cause 链里
         * 可能带 InterruptedIOException（如 OkHttp 中断），不能误判为超时；只有
         * [TimeoutCancellationException] 才是超时。随后沿 cause chain 识别 provider
         * 重试耗尽时把超时包装成 IOException 的情况；[InterruptedIOException]
         * 只有消息明确含 "timeout"（OkHttp 整调用超时）才算超时，线程中断等不算。
         */
        internal fun classify(t: Throwable): TokenStatStatus = when {
            isExplicitCancellation(t) -> TokenStatStatus.CANCELLED
            isTimeout(t) -> TokenStatStatus.TIMEOUT
            else -> TokenStatStatus.FAILED
        }

        private fun isExplicitCancellation(t: Throwable): Boolean =
            t is CancellationException && t !is TimeoutCancellationException

        private fun isTimeout(t: Throwable): Boolean {
            var current: Throwable? = t
            var depth = 0
            while (current != null && depth < MAX_CAUSE_DEPTH) {
                when {
                    current is TimeoutCancellationException ||
                        current is TimeoutException ||
                        current is java.util.concurrent.TimeoutException ||
                        current is SocketTimeoutException ||
                        (current is InterruptedIOException &&
                            current.message?.contains("timeout", ignoreCase = true) == true)
                    -> return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        private const val MAX_CAUSE_DEPTH = 8
    }
}

internal fun resolveTokenStatIdentity(service: AIService): Pair<String, String> =
    if (service is TokenStatIdentitySource) {
        service.tokenStatProvider to service.tokenStatModel
    } else {
        TokenStatIdentityResolver.splitProviderModel(service.providerModel)
    }
