package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import com.ai.assistance.operit.data.model.SubagentRunEntity

/** Recycled rows share the state holder so they cannot pin an old list between recompositions. */
internal class TranscriptRunSnapshot(val chatId: String, val runs: State<List<SubagentRunEntity>>)
internal val LocalTranscriptRuns = compositionLocalOf<TranscriptRunSnapshot?> { null }

/** Shares the current subagent chat's full run record between screen chrome and header. */
internal class CurrentSubagentRunState(val childChatId: String, val run: State<SubagentRunEntity?>)
internal val LocalCurrentSubagentRun = compositionLocalOf<CurrentSubagentRunState?> { null }

/**
 * For a transcript shown outside the main chat screen (Orbit's records and developer view): the
 * chat its subagent rows belong to, and how they open a subagent's chat. Without it they read the
 * main screen's current chat and switch it to the subagent.
 */
internal class SubagentChatHost(val parentChatId: String, val open: (childChatId: String) -> Unit)
internal val LocalSubagentChatHost = compositionLocalOf<SubagentChatHost?> { null }
