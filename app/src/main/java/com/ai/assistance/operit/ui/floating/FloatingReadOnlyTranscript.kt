package com.ai.assistance.operit.ui.floating

import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatKind

/**
 * A subagent chat belongs to the agent tree, not to the user: the main chat screen shows such a
 * transcript read-only, so every other surface must treat it the same way.
 */
internal fun ChatHistory?.isReadOnlyTranscript(): Boolean =
    this?.chatKind == ChatKind.SUBAGENT.name
