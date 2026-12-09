package com.ai.assistance.operit.data.mcp.plugins

import org.json.JSONObject

/** A lost reply does not establish whether the server acted. Only the helper can attest to an expired session. */
internal suspend fun recoverMcpCall(
    service: String,
    repeatable: Boolean,
    send: suspend (onWriting: () -> Unit) -> JSONObject?,
    reconnect: suspend () -> Boolean,
    unavailable: String,
    unknown: String,
    invalidate: () -> Unit = {},
): JSONObject {
    fun failure(message: String) = JSONObject().put("success", false)
        .put("error", JSONObject().put("code", -1).put("message", message))
    var retried = false
    while (true) {
        var written = false
        val response = send { written = true }
        if (response?.optBoolean("success") == true) return response
        val error = response?.optJSONObject("error")
        val message = error?.optString("message").orEmpty()
        val delivery = error?.optString("delivery")
        if (delivery == "answered" || (delivery.isNullOrEmpty() && error?.optInt("code") == -32000)) return response!!
        val expired = delivery == "session-rejected"
        val rejected = expired || delivery == "not-sent" ||
            (error?.optInt("code") == -32603 && message == "Service '$service' is not active")
        // Older deployed helpers prefix SDK/transport exceptions this way. Their app-level
        // isError replies use code -32000 and have already returned above.
        val interrupted = response == null || delivery == "unknown" || message.startsWith("Tool call failed:") ||
            listOf("not available", "not connected", "connection closed", "timed out", "timeout")
                .any { message.contains(it, ignoreCase = true) }
        if (!rejected && !interrupted) return response ?: failure(unavailable)
        val uncertain = written && !rejected
        if (!expired) invalidate()
        if (uncertain && !repeatable) return failure(unknown)
        val connected = !retried && (expired || reconnect())
        if (!connected) return if (uncertain) failure(unknown) else response ?: failure(unavailable)
        retried = true
    }
}
