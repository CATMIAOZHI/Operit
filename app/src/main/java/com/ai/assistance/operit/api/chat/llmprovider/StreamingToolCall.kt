package com.ai.assistance.operit.api.chat.llmprovider

import org.json.JSONObject

/** Arguments may arrive as deltas or as a snapshot extending the current text. */
internal class StreamingToolCall {
    var name = ""
    private val arguments = StringBuilder()
    private var snapshot: String? = null
    private var parsed: Boolean? = null
    private var braces = 0
    private var inString = false
    private var escaped = false
    private var atTokenBoundary = true
    private var sawObjectEnd = false
    private var nonStandard = false
    private var sawClosingBrace = false

    fun appendArguments(incoming: String) {
        val start = if (incoming.startsWith(arguments)) arguments.length else 0
        if (start == incoming.length) return
        arguments.append(incoming, start, incoming.length)
        snapshot = null
        parsed = null
        for (index in start until incoming.length) {
            val c = incoming[index]
            if (c == '}') sawClosingBrace = true
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> {
                        if (!atTokenBoundary) nonStandard = true
                        inString = true
                    }
                    '{' -> braces++
                    '}' -> if (--braces == 0) sawObjectEnd = true
                    '\'', '/', '#', '=', ';', '\\' -> nonStandard = true
                }
                if (!c.isWhitespace()) atTokenBoundary = c in "{[:,"
            }
        }
    }

    fun argumentsText(): String = snapshot ?: arguments.toString().also { snapshot = it }

    fun isCompleteObject(): Boolean {
        // Android's JSONTokener also accepts non-standard strings and comments. Defer to
        // it on those inputs. A normal interleaved call needs no parse until its root closes.
        if (!sawObjectEnd && !(nonStandard && sawClosingBrace)) return false
        return parsed ?: runCatching { JSONObject(argumentsText()) }.isSuccess.also { parsed = it }
    }
}
