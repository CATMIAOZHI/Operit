package com.ai.assistance.operit.api.chat.llmprovider

import java.io.IOException
import android.content.Context
import com.ai.assistance.operit.R
import okhttp3.Response

internal object LlmRetryPolicy {
    const val MAX_RETRY_ATTEMPTS = 5
    private const val RETRY_BASE_DELAY_MS = 1000L
    private const val MAX_SERVER_WAIT_MS = 120_000L

    private class ServerWait(val waitMs: Long, val header: String, override val statusCode: Int, cause: IOException) :
        IOException(cause.message, cause), HttpStatusCodeException

    fun withRetryAfter(response: Response, error: IOException, nowMs: Long = System.currentTimeMillis()): IOException {
        if (response.code != 429 && response.code !in 500..599) return error
        val value = response.header("Retry-After")?.trim()?.takeIf { it.isNotEmpty() } ?: return error
        val wait = if (value.all { it in '0'..'9' }) {
            val seconds = value.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE
            seconds.coerceAtMost(MAX_SERVER_WAIT_MS / 1000 + 1) * 1000
        } else {
            val at = response.headers.getDate("Retry-After")?.time ?: return error
            (at - nowMs).coerceAtLeast(0)
        }
        return ServerWait(wait, value, response.code, error)
    }

    fun notice(context: Context, error: Exception, delayMs: Long, attempt: Int, fallback: () -> String): String =
        if (error is ServerWait) context.getString(R.string.provider_server_retry_wait, (delayMs + 999) / 1000, attempt)
        else fallback()

    /** Called after account switching. A server asking for a longer wait ends this request. */
    fun nextDelayMs(retryAttempt: Int, error: Exception, context: Context? = null): Long {
        val server = error as? ServerWait ?: return nextDelayMs(retryAttempt)
        if (server.waitMs > MAX_SERVER_WAIT_MS) {
            if (context == null) throw server
            throw IOException(context.getString(R.string.provider_server_retry_later, server.header.take(80), server.message), server)
        }
        return maxOf(nextDelayMs(retryAttempt), server.waitMs)
    }

    fun nextDelayMs(retryAttempt: Int): Long {
        val normalizedAttempt = retryAttempt.coerceAtLeast(1)
        return RETRY_BASE_DELAY_MS * (1L shl (normalizedAttempt - 1))
    }
}
