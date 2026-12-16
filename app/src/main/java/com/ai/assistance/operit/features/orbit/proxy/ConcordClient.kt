package com.ai.assistance.operit.features.orbit.proxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/** One JSON-RPC session with Concord, opened through the bridge. */
class ConcordClient private constructor() {
    class CallException(val kind: String?, message: String) : Exception(message)

    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonElement>>()
    @Volatile private var session = 0L
    @Volatile private var token = 0L
    @Volatile var closed = false
        private set

    fun call(method: String, params: JsonElement? = null, timeoutMs: Long = 30_000): JsonElement {
        val (id, future) = begin(method, params)
        return await(id, future, method, timeoutMs)
    }

    /**
     * The first answer of a stream method (`engine.state`, `proxy.watch`...): its snapshot. The
     * stream is cancelled right after, so the core sends nothing more for it.
     */
    fun snapshot(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 15_000): JsonElement {
        val (id, future) = begin(method, JsonObject(params + ("credit" to JsonPrimitive(0))))
        try {
            return await(id, future, method, timeoutMs)
        } finally {
            notify("\$/cancel", buildJsonObject { put("id", id) })
        }
    }

    private fun notify(method: String, params: JsonElement) {
        if (closed) return
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }.toString().encodeToByteArray()
        ConcordNative.nativeSend(session, frame)
    }

    private fun begin(method: String, params: JsonElement?): Pair<Long, CompletableFuture<JsonElement>> {
        if (closed) throw CallException("unavailable", "The proxy core session ended")
        val id = ids.incrementAndGet()
        val future = CompletableFuture<JsonElement>()
        pending[id] = future
        val frame = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            if (params != null) put("params", params)
        }.toString().encodeToByteArray()
        if (!ConcordNative.nativeSend(session, frame)) {
            pending.remove(id)
            end()
            throw CallException("unavailable", "The proxy core refused the call")
        }
        return id to future
    }

    private fun await(id: Long, future: CompletableFuture<JsonElement>, method: String, timeoutMs: Long): JsonElement {
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause as? CallException ?: CallException(null, e.cause?.message ?: "failed")
        } catch (e: TimeoutException) {
            throw CallException("timeout", "$method did not answer in $timeoutMs ms")
        } finally {
            pending.remove(id)
        }
    }

    fun close() {
        if (session != 0L) ConcordNative.nativeClose(session)
        end()
    }

    private fun onFrame(bytes: ByteArray) {
        val message = runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull() ?: return
        val id = (message["id"] as? JsonPrimitive)?.longOrNull ?: return
        val future = pending[id] ?: return
        val error = message["error"]
        if (error != null && error !is JsonNull) {
            val obj = error as? JsonObject
            val kind = ((obj?.get("data") as? JsonObject)?.get("kind") as? JsonPrimitive)?.content
            future.completeExceptionally(CallException(kind, obj?.get("message")?.jsonPrimitive?.content ?: error.toString()))
        } else {
            future.complete(message["result"] ?: JsonNull)
        }
    }

    private fun end() {
        if (closed) return
        closed = true
        ConcordNative.unregister(token)
        pending.values.forEach { it.completeExceptionally(CallException("unavailable", "The proxy core session ended")) }
        pending.clear()
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        const val PROTOCOL = 1

        /** Opens a session and greets the core; throws when it does not answer. */
        fun open(clientVersion: String): ConcordClient {
            val client = ConcordClient()
            client.token = ConcordNative.register(ConcordNative.Receiver(client::onFrame) { client.end() })
            client.session = ConcordNative.nativeOpen(client.token)
            if (client.session == 0L) {
                client.end()
                throw CallException("not_running", "The proxy core is not running")
            }
            try {
                client.call("core.hello", buildJsonObject {
                    put("protocol", buildJsonObject { put("min", PROTOCOL); put("max", PROTOCOL) })
                    put("client", buildJsonObject { put("name", "orbit"); put("version", clientVersion) })
                }, 15_000)
            } catch (e: Throwable) {
                client.close()
                throw e
            }
            return client
        }
    }
}
