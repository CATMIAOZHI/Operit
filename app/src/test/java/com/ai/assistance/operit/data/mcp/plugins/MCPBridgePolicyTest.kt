package com.ai.assistance.operit.data.mcp.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class MCPBridgePolicyTest {
    @Test
    fun `a write with a lost acknowledgement invalidates without delaying or executing again`() = runBlocking {
        var calls = 0
        var invalidations = 0
        val answer = recoverMcpCall("calendar", false, { writing ->
            writing()
            calls++
            null
        }, { error("do not hold an unknown write for reconnection") }, "unavailable", "check the calendar first",
            invalidate = { invalidations++ })
        assertEquals(1, calls)
        assertEquals(1, invalidations)
        assertEquals(false, answer.getBoolean("success"))
        assertEquals("check the calendar first", answer.getJSONObject("error").getString("message"))
    }

    @Test
    fun `a rejected session or a declared read can be retried once`() = runBlocking {
        for (expired in listOf(false, true)) {
            var calls = 0
            val answer = recoverMcpCall("calendar", repeatable = !expired, send = { writing ->
                writing()
                if (++calls == 2) JSONObject().put("success", true)
                else JSONObject().put("error", JSONObject().put("message", "timeout")
                    .put("delivery", if (expired) "session-rejected" else "unknown"))
            }, reconnect = { assertEquals(false, expired); true }, unavailable = "offline", unknown = "unknown")
            assertEquals(2, calls)
            assertEquals(true, answer.getBoolean("success"))
        }
    }

    @Test fun `a tool reporting a business timeout is not resent`() = runBlocking {
        val error = JSONObject().put("code", -32000).put("message", "timeout recording").put("delivery", "answered")
        val answer = recoverMcpCall("calendar", true, { written ->
            written(); JSONObject().put("success", false).put("error", error)
        }, { error("unexpected reconnect") }, "unavailable", "unknown")
        assertEquals("timeout recording", answer.getJSONObject("error").getString("message"))
    }

    @Test
    fun `port selection prefers the direct bridge port before the SSH forwarded port`() {
        assertEquals(
            8752,
            selectBridgePort(
                primaryAvailable = lazyOf(true),
                fallbackAvailable = lazyOf(true),
                primaryPort = 8752,
                fallbackPort = 8751,
            ),
        )
        assertEquals(
            8752,
            selectBridgePort(
                primaryAvailable = lazyOf(true),
                fallbackAvailable = lazyOf(false),
                primaryPort = 8752,
                fallbackPort = 8751,
            ),
        )
        assertEquals(
            8751,
            selectBridgePort(
                primaryAvailable = lazyOf(false),
                fallbackAvailable = lazyOf(true),
                primaryPort = 8752,
                fallbackPort = 8751,
            ),
        )
    }

    @Test
    fun `port selection short circuits the fallback probe when the primary port is available`() {
        assertEquals(
            8752,
            selectBridgePort(
                primaryAvailable = lazyOf(true),
                fallbackAvailable =
                    lazy { error("fallback must not be probed when the primary port is available") },
                primaryPort = 8752,
                fallbackPort = 8751,
            ),
        )
    }

    @Test
    fun `port selection reports no listener when both ports are closed`() {
        assertNull(
            selectBridgePort(
                primaryAvailable = lazyOf(false),
                fallbackAvailable = lazyOf(false),
                primaryPort = 8752,
                fallbackPort = 8751,
            ),
        )
    }
}
