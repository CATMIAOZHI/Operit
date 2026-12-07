package com.ai.assistance.operit.core.chat.hooks

enum class PromptTurnKind {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL_CALL,
    TOOL_RESULT,
    SUMMARY;

    companion object {
        fun fromRole(role: String): PromptTurnKind {
            return when (role.trim().lowercase()) {
                "system" -> SYSTEM
                "user" -> USER
                "assistant", "ai" -> ASSISTANT
                "tool", "tool_result" -> TOOL_RESULT
                "tool_call", "tool_use" -> TOOL_CALL
                "summary" -> SUMMARY
                else -> USER
            }
        }
    }
}

data class PromptTurn(
    val kind: PromptTurnKind,
    val content: String,
    val toolName: String? = null,
    val metadata: Map<String, Any?> = emptyMap()
) {
    val role: String
        get() =
            when (kind) {
                PromptTurnKind.SYSTEM -> "system"
                PromptTurnKind.USER -> "user"
                PromptTurnKind.ASSISTANT -> "assistant"
                PromptTurnKind.TOOL_CALL -> "tool_call"
                PromptTurnKind.TOOL_RESULT -> "tool_result"
                PromptTurnKind.SUMMARY -> "summary"
            }

    companion object {
        fun fromRole(
            role: String,
            content: String,
            toolName: String? = null,
            metadata: Map<String, Any?> = emptyMap()
        ): PromptTurn {
            return PromptTurn(
                kind = PromptTurnKind.fromRole(role),
                content = content,
                toolName = toolName,
                metadata = metadata
            )
        }
    }
}

fun PromptTurn.withContent(newContent: String): PromptTurn {
    return if (newContent == content) this else copy(content = newContent)
}

/**
 * Metadata naming the chat rows a turn was made from: their timestamps, comma-separated. A turn
 * split from a row keeps it; turns merged together carry all of their rows.
 */
const val PROMPT_SOURCE_ROWS = "source_rows"

/** The chat rows this turn was made from; null when it was not made from saved rows or any of them cannot be read. */
fun PromptTurn.sourceRows(): List<Long>? {
    val text = metadata[PROMPT_SOURCE_ROWS] as? String ?: return null
    val rows = text.split(',').map { it.trim().toLongOrNull() ?: return null }
    return rows.takeIf { it.isNotEmpty() }
}

/** Turn metadata without [PROMPT_SOURCE_ROWS]: where a turn came from is the app's own bookkeeping, not part of the request. */
fun Map<String, Any?>.withoutPromptSource(): Map<String, Any?> =
    when {
        PROMPT_SOURCE_ROWS !in this -> this
        size == 1 -> emptyMap()
        else -> this - PROMPT_SOURCE_ROWS
    }

/** This metadata equals [plain] (metadata without a source) once its own source is left out; copies nothing. */
fun Map<String, Any?>.sameWithoutPromptSource(plain: Map<String, Any?>): Boolean {
    if (PROMPT_SOURCE_ROWS !in this) return this == plain
    if (size - 1 != plain.size) return false
    for ((key, value) in this) {
        if (key == PROMPT_SOURCE_ROWS) continue
        if (plain[key] != value || (value == null && key !in plain)) return false
    }
    return true
}

/**
 * These turns, handed back by a hook that was [given] some, where a turn keeps its source rows only
 * when it is one of the given turns with them, unchanged: one a hook rewrote no longer is just
 * what those rows hold.
 */
fun List<PromptTurn>.keepingSourcesOf(given: List<PromptTurn>): List<PromptTurn> {
    if (none { PROMPT_SOURCE_ROWS in it.metadata }) return this
    val unchanged = HashSet<PromptTurn>()
    for (turn in given) if (PROMPT_SOURCE_ROWS in turn.metadata) unchanged.add(turn.sayingAndSource())
    return map { turn ->
        if (PROMPT_SOURCE_ROWS !in turn.metadata || turn.sayingAndSource() in unchanged) turn
        else turn.copy(metadata = turn.metadata - PROMPT_SOURCE_ROWS)
    }
}

/** What a turn says and where it came from, nothing else: [keepingSourcesOf] compares these. */
private fun PromptTurn.sayingAndSource(): PromptTurn =
    copy(metadata = mapOf(PROMPT_SOURCE_ROWS to metadata[PROMPT_SOURCE_ROWS]))

/**
 * [previous]'s metadata with [current]'s over it, except that their source rows are joined; when
 * only one of them came from saved rows, the merged turn's source is unknown.
 */
private fun mergedMetadata(previous: PromptTurn, current: PromptTurn): Map<String, Any?> {
    val previousRows = previous.metadata[PROMPT_SOURCE_ROWS] as? String
    val currentRows = current.metadata[PROMPT_SOURCE_ROWS] as? String
    val merged = if (current.metadata.isEmpty()) previous.metadata else previous.metadata + current.metadata
    return when {
        previousRows == null && currentRows == null -> merged
        previousRows == null || currentRows == null -> merged - PROMPT_SOURCE_ROWS
        previousRows == currentRows -> merged
        else -> merged + (PROMPT_SOURCE_ROWS to "$previousRows,$currentRows")
    }
}

fun List<PromptTurn>.appendUserTurnIfMissing(message: String): List<PromptTurn> {
    if (message.isBlank()) {
        return this
    }
    val lastTurn = lastOrNull()
    return if (lastTurn?.kind == PromptTurnKind.USER && lastTurn.content == message) {
        this
    } else {
        this + PromptTurn(kind = PromptTurnKind.USER, content = message)
    }
}

fun List<PromptTurn>.mergeAdjacentTurns(
    shouldMerge: (PromptTurn, PromptTurn) -> Boolean = { previous, current ->
        previous.kind == current.kind &&
            previous.kind !in setOf(PromptTurnKind.SYSTEM, PromptTurnKind.TOOL_CALL, PromptTurnKind.TOOL_RESULT) &&
            previous.toolName == current.toolName
    }
): List<PromptTurn> {
    if (size <= 1) {
        return this
    }

    val merged = mutableListOf<PromptTurn>()
    for (turn in this) {
        val previous = merged.lastOrNull()
        if (previous != null && shouldMerge(previous, turn)) {
            merged[merged.lastIndex] =
                previous.copy(
                    content = previous.content + "\n" + turn.content,
                    metadata = mergedMetadata(previous, turn)
                )
        } else {
            merged.add(turn)
        }
    }
    return merged
}

fun List<Pair<String, String>>.toPromptTurns(): List<PromptTurn> {
    return map { (role, content) ->
        PromptTurn.fromRole(role = role, content = content)
    }
}

fun List<PromptTurn>.toRoleContentPairs(): List<Pair<String, String>> {
    return map { turn ->
        turn.role to turn.content
    }
}
