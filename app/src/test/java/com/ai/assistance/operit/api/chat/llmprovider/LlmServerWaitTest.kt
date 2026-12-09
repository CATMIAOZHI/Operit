package com.ai.assistance.operit.api.chat.llmprovider

import java.io.IOException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test

class LlmServerWaitTest {
    private val failure = IOException("provider error")
    private fun received(header: String?, code: Int = 429): IOException {
        val response = Response.Builder().request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1).message("busy").code(code)
        if (header != null) response.header("Retry-After", header)
        return LlmRetryPolicy.withRetryAfter(response.build(), failure, nowMs = 0)
    }

    @Test fun `honors server minimum but retains the normal backoff`() {
        assertEquals(12000L, LlmRetryPolicy.nextDelayMs(1, received("12")))
        assertEquals(12000L, LlmRetryPolicy.nextDelayMs(1, received("Thu, 01 Jan 1970 00:00:12 GMT", 503)))
        assertEquals(12000L, LlmRetryPolicy.nextDelayMs(1, received("Thu Jan 1 00:00:12 1970", 503)))
        assertEquals(4000L, LlmRetryPolicy.nextDelayMs(3, received("1")))
        assertSame(failure, received(null))
        assertSame(failure, received("n/a"))
        assertSame(failure, received("12", 403))
    }

    @Test fun `long waits retain the status for account switching before giving up`() {
        val error = received("121")
        assertEquals(429, (error as HttpStatusCodeException).statusCode)
        assertSame(error, assertThrows(IOException::class.java) { LlmRetryPolicy.nextDelayMs(1, error) })
    }
}
