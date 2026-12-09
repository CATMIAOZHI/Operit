package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.api.chat.RequestInputUsage
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ParameterValueType
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.data.stats.ProviderUsageAccumulator
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.stream.StreamLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito

class ClaudeProviderPromptCacheTest {
    private val history = listOf(
        PromptTurn(PromptTurnKind.SYSTEM, "Be brief."),
        PromptTurn(PromptTurnKind.USER, "First question"),
    )
    private val tools = listOf(ToolPrompt("lookup", "Look up a word"))

    @Test
    fun twoRoundsMoveTheMessageBreakpointAndMergeSparseUsageWithinEachResponse() = withLoggingDisabled {
        val requests = mutableListOf<JSONObject>()
        val provider = provider { request ->
            requests.add(request)
            if (requests.size == 1) {
                streamUsage(
                    """{"input_tokens":5,"cache_read_input_tokens":0,"cache_creation_input_tokens":120}""",
                    """{"output_tokens":9}""",
                )
            } else {
                streamUsage("""{"input_tokens":7}""", """{"cache_read_input_tokens":110}""", """{"output_tokens":4}""")
            }
        }
        val rounds = listOf(history, history + listOf(
            PromptTurn(PromptTurnKind.ASSISTANT, "Answer"),
            PromptTurn(PromptTurnKind.USER, "Follow-up"),
        ))
        val finalCounts = mutableListOf<Triple<Int, Int, Int>>()
        val reported = mutableListOf<ProviderUsageSnapshot>()
        val actualInputs = mutableListOf<Long?>()
        for (turns in rounds) {
            val updates = mutableListOf<Triple<Int, Int, Int>>()
            val tracker = RequestInputUsage(turns, tools)
            provider.sendMessage(
                context = Mockito.mock(Context::class.java),
                chatHistory = turns,
                availableTools = tools,
                enableRetry = false,
                onTokensUpdated = { input, cached, output -> updates.add(Triple(input, cached, output)) },
                onUsageReported = { snapshot, attempt ->
                    assertEquals(1, attempt)
                    reported.add(snapshot)
                    tracker.report(snapshot, attempt)
                },
            ).collect {}
            actualInputs.add(tracker.actualInput())
            finalCounts.add(updates.last())
            assertEquals(updates.last(), Triple(provider.inputTokenCount, provider.cachedInputTokenCount, provider.outputTokenCount))
        }

        assertEquals(listOf(Triple(125, 0, 9), Triple(117, 110, 4)), finalCounts)
        assertEquals(listOf(125L, null), actualInputs)
        assertEquals(listOf(120L, null, null, null, null), reported.map { it.cacheWriteTokens })
        assertEquals(listOf(0L, null, null, 110L, null), reported.map { it.cachedInputTokens })
        assertEquals(listOf(5L, null, 7L, null, null), reported.map { it.uncachedInputTokens })
        assertEquals(listOf(null, 9L, null, null, 4L), reported.map { it.outputTokens })
        assertFalse(reported.any { it.completeSnapshot })
        assertEquals(
            listOf("tool0" to "5m", "system0" to "5m", "message0.0" to "5m"),
            breakpoints(requests[0]),
        )
        assertEquals(
            listOf("tool0" to "5m", "system0" to "5m", "message2.0" to "5m"),
            breakpoints(requests[1]),
        )
        assertEquals(requests[0].getJSONArray("tools").toString(), requests[1].getJSONArray("tools").toString())
        assertEquals(requests[0].getJSONArray("system").toString(), requests[1].getJSONArray("system").toString())
    }

    @Test
    fun sparseNativeAndCompatibleUsageReachTheLedgerAndContextBaseline() = withLoggingDisabled {
        val streams = listOf(
            streamUsage("""{"input_tokens":7}""", """{"cache_read_input_tokens":110}""",
                """{"cache_creation_input_tokens":0}""", """{"output_tokens":0}"""),
            streamUsage("""{"prompt_tokens":120}""", """{"cached_tokens":100}""",
                """{"cache_creation_input_tokens":3}""", """{"output_tokens":4}"""),
            streamUsage("""{"input_tokens":8}""", """{"output_tokens":1}"""),
            """data: {"type":"message_start","message":{"usage":{"input_tokens":18}}}""",
        ).iterator()
        val provider = provider { streams.next() }
        val totals = mutableListOf<List<Long?>>()
        val uncached = mutableListOf<List<Long?>>()
        val merged = mutableListOf<ProviderUsageSnapshot>()
        repeat(4) {
            val tracker = RequestInputUsage(history, null)
            val ledger = ProviderUsageAccumulator()
            val baseline = mutableListOf<Long?>()
            val uncachedReports = mutableListOf<Long?>()
            provider.sendMessage(
                context = Mockito.mock(Context::class.java),
                chatHistory = history,
                enableRetry = false,
                onUsageReported = { snapshot, attempt ->
                    tracker.report(snapshot, attempt)
                    ledger.onUsage(snapshot, attempt)
                    baseline.add(tracker.actualInput())
                    uncachedReports.add(snapshot.uncachedInputTokens)
                    assertFalse(snapshot.completeSnapshot)
                    if (snapshot.outputTokens != null) assertNull(snapshot.totalInputTokens)
                },
            ).collect {}
            totals.add(baseline)
            uncached.add(uncachedReports)
            merged.add(requireNotNull(ledger.aggregatedUsage()))
        }
        assertEquals(listOf(null, null, 117L, 117L), totals[0])
        assertEquals(listOf(null, null, 123L, 123L), totals[1])
        assertEquals(listOf(null, null, 8L), totals[2])
        assertEquals(listOf(null), totals[3])
        assertEquals(listOf(null, 20L, null, null), uncached[1])
        assertEquals(listOf(117L, 123L, 8L, null), merged.map { it.totalInputTokens })
        assertEquals(listOf(7L, 20L, 8L, 18L), merged.map { it.uncachedInputTokens })
        assertEquals(listOf(110L, 100L, null, null), merged.map { it.cachedInputTokens })
        assertEquals(listOf(0L, 3L, null, null), merged.map { it.cacheWriteTokens })
        assertEquals(listOf(0L, 4L, 1L, null), merged.map { it.outputTokens })
    }

    @Test
    fun compatiblePromptTotalWaitsForCacheWriteOrAnUnsplitCompleteResponse() = withLoggingDisabled {
        val promptOnly = """{"prompt_tokens":120,"output_tokens":4}"""
        val withRead = """{"prompt_tokens":120,"cached_tokens":100,"output_tokens":4}"""
        suspend fun check(usage: String, streaming: Boolean, truncated: Boolean, expected: Long?) {
            val payload = if (streaming) {
                val sse = streamUsage(usage)
                if (truncated) sse.substringBefore("""data: {"type":"message_stop"}""") else sse
            } else {
                """{"content":[{"type":"text","text":"OK"}],"usage":$usage}"""
            }
            val mime = if (streaming) "text/event-stream" else "application/json"
            val tracker = RequestInputUsage(history, null)
            val ledger = ProviderUsageAccumulator()
            provider(mediaType = mime) { payload }.sendMessage(
                context = Mockito.mock(Context::class.java),
                chatHistory = history,
                stream = streaming,
                enableRetry = false,
                onUsageReported = { snapshot, attempt ->
                    tracker.report(snapshot, attempt)
                    ledger.onUsage(snapshot, attempt)
                },
            ).collect {}
            assertEquals(expected, tracker.actualInput())
            val merged = requireNotNull(ledger.aggregatedUsage())
            assertEquals(expected, merged.totalInputTokens)
            assertNull(merged.cacheWriteTokens)
        }
        check(promptOnly, streaming = true, truncated = true, expected = null)
        check(promptOnly, streaming = true, truncated = false, expected = 120L)
        check(promptOnly, streaming = false, truncated = false, expected = 120L)
        check(withRead, streaming = true, truncated = true, expected = null)
        check(withRead, streaming = true, truncated = false, expected = null)
        check(withRead, streaming = false, truncated = false, expected = null)
    }

    @Test
    fun explicitCachePoliciesPreserveTheirBreakpointsAndTtls() = withLoggingDisabled {
        val requests = mutableListOf<JSONObject>()
        val provider = provider(oneHour = true) { request ->
            requests.add(request)
            streamUsage("""{"input_tokens":1}""")
        }
        val markedTools = JSONArray()
        repeat(4) { index ->
            markedTools.put(JSONObject("""{"name":"t$index","input_schema":{"type":"object"},"cache_control":{"type":"ephemeral"}}"""))
        }
        val cases = listOf(
            objectParameter("tools", markedTools.toString()),
            objectParameter("cache_control", """{"type":"ephemeral","ttl":"5m"}"""),
            objectParameter("system", """[{"type":"text","text":"System","cache_control":{"type":"ephemeral"}}]"""),
        )
        for (parameter in cases) {
            provider.sendMessage(
                context = Mockito.mock(Context::class.java),
                chatHistory = if (parameter.apiName == "system") history.drop(1) else history,
                modelParameters = listOf(parameter),
                availableTools = if (parameter.apiName == "tools") null else tools,
                enableRetry = false,
            ).collect {}
        }
        assertEquals((0..3).map { "tool$it" to "5m" }, breakpoints(requests[0]))
        assertEquals(listOf("request" to "5m"), breakpoints(requests[1]))
        assertEquals(listOf("system0" to "5m"), breakpoints(requests[2]))
    }

    private fun breakpoints(request: JSONObject): List<Pair<String, String>> = buildList {
        fun record(name: String, block: JSONObject) {
            block.optJSONObject("cache_control")?.let { control ->
                assertEquals("ephemeral", control.getString("type"))
                add(name to control.optString("ttl", "5m"))
            }
        }
        fun recordArray(name: String, blocks: JSONArray) {
            for (index in 0 until blocks.length()) record("$name$index", blocks.getJSONObject(index))
        }
        record("request", request)
        recordArray("tool", request.getJSONArray("tools"))
        recordArray("system", request.getJSONArray("system"))
        val messages = request.getJSONArray("messages")
        for (index in 0 until messages.length()) {
            recordArray("message$index.", messages.getJSONObject(index).getJSONArray("content"))
        }
    }

    private fun provider(oneHour: Boolean = false, mediaType: String = "text/event-stream", respond: (JSONObject) -> String): ClaudeProvider {
        val mime = mediaType.toMediaType()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            requireNotNull(chain.request().body).writeTo(buffer)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", mime.toString())
                .body(respond(JSONObject(buffer.readUtf8())).toResponseBody(mime)).build()
        }.build()
        return ClaudeProvider(
            apiEndpoint = "https://example.test/v1/messages",
            apiKeyProvider = SingleApiKeyProvider("test"),
            modelName = "test-model",
            client = client,
            enableToolCall = true,
            enableClaude1hPromptCache = oneHour,
        )
    }

    private fun streamUsage(start: String, vararg deltas: String): String = buildString {
        appendLine("""data: {"type":"message_start","message":{"usage":$start}}""")
        appendLine()
        for (delta in deltas) {
            appendLine("""data: {"type":"message_delta","usage":$delta}""")
            appendLine()
        }
        appendLine("""data: {"type":"message_stop"}""")
        appendLine()
    }

    private fun objectParameter(name: String, json: String) = ModelParameter(
        id = name, name = name, apiName = name, defaultValue = json, currentValue = json,
        isEnabled = true, valueType = ParameterValueType.OBJECT,
    )

    private fun withLoggingDisabled(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) {
        Mockito.mockStatic(AppLogger::class.java).use {
            val previous = StreamLogger.isEnabled
            try {
                StreamLogger.setEnabled(false)
                block()
            } finally {
                StreamLogger.setEnabled(previous)
            }
        }
    }
}
