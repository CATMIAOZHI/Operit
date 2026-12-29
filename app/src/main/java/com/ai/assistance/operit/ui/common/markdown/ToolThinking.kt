package com.ai.assistance.operit.ui.common.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.ui.features.chat.components.LocalShowHiddenChatRows
import com.ai.assistance.operit.ui.features.chat.components.part.shouldRenderStandaloneToolResult
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.markdown.MarkdownNodeStable
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType

/**
 * Orbit's developer view draws the thinking that led to a tool call at the head of that call's own
 * line. This says which thinking belongs to which call, by the blocks' places in the message.
 */
internal class ToolThinking(
    /** Thinking drawn with a call, so it has no line of its own. */
    val merged: Set<Int>,
    /** The thinking right before each call that has some. */
    private val before: Map<Int, List<Int>>,
    /** Calls without thinking of their own, under one that has it: their names line up with its name. */
    private val aligned: Set<Int>,
) {
    fun leadOf(index: Int, nodes: List<MarkdownNodeStable>): ToolLead? =
        before[index]?.let { thoughts -> ToolLead(thoughts.mapNotNull { nodes.getOrNull(it)?.content }, thoughts) }
            ?: if (index in aligned) ToolLead(emptyList(), emptyList()) else null
}

/**
 * What stands before a tool's name on its line: its thinking, from the blocks at [nodes], or the
 * room for it when [thinking] is empty.
 */
internal data class ToolLead(val thinking: List<String>, val nodes: List<Int>) {
    /** The line takes the place of the thinking's own, already on screen, so it does not fade in. */
    val takesOver: Boolean get() = thinking.isNotEmpty()
}

/** The whole message's pairing; null outside Orbit's developer view, where thinking keeps its own line. */
internal val LocalToolThinking = compositionLocalOf<ToolThinking?> { null }

/** The lead of the block being drawn. */
internal val LocalToolLead = compositionLocalOf<ToolLead?> { null }

/** The place in its message of the block being drawn; only known in Orbit's developer view. */
internal val LocalDevNode = compositionLocalOf<Int?> { null }

/** How far a group's blocks stand in under its title; one line per call needs the width. */
@Composable
internal fun toolGroupIndent(): Dp = if (LocalShowHiddenChatRows.current) 8.dp else 24.dp

/** Draws the block at [index] with its lead; one drawn as part of another's line is left out. */
@Composable
internal fun WithToolLead(index: Int, nodes: List<MarkdownNodeStable>, content: @Composable () -> Unit) {
    val thinking = LocalToolThinking.current
    if (thinking != null && index in thinking.merged) return
    CompositionLocalProvider(
        LocalToolLead provides thinking?.leadOf(index, nodes),
        LocalDevNode provides index.takeIf { thinking != null },
        content = content,
    )
}

internal fun toolThinking(nodes: List<MarkdownNodeStable>): ToolThinking {
    val merged = HashSet<Int>()
    val before = HashMap<Int, List<Int>>()
    val aligned = HashSet<Int>()
    var waiting = ArrayList<Int>()
    var led = false
    fun endRun() {
        waiting = ArrayList()
        led = false
    }
    nodes.forEachIndexed { index, node ->
        if (node.type != MarkdownProcessorType.XML_BLOCK) {
            // Only line ends between the blocks; words end the run.
            if (node.type != MarkdownProcessorType.PLAIN_TEXT || node.content.isNotBlank()) endRun()
            return@forEachIndexed
        }
        when (ChatMarkupRegex.normalizeToolLikeTagName(ChatMarkupRegex.extractOpeningTagName(node.content))?.lowercase()) {
            "think", "thinking" -> waiting.add(index)
            "tool" -> if (waiting.isNotEmpty()) {
                before[index] = waiting
                merged.addAll(waiting)
                waiting = ArrayList()
                led = true
            } else if (led) aligned.add(index)
            // A result drawn by itself stays between the thinking and what comes after it.
            "tool_result" -> if (waiting.isNotEmpty() && shouldRenderStandaloneToolResult(node.content)) waiting = ArrayList()
            "meta" -> Unit
            else -> endRun()
        }
    }
    return ToolThinking(merged, before, aligned)
}
