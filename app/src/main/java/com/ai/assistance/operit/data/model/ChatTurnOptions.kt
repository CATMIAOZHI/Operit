package com.ai.assistance.operit.data.model

/**
 * The user row an accepted edit replaces together with the replies that followed it.
 * [tail] is what the history looked like from that row on when the user confirmed the edit.
 */
class EditedUserMessage(
    val timestamp: Long,
    val originalContent: String,
    val tail: com.ai.assistance.operit.data.dao.ChatContentDao.TailMark? = null,
    /** Rechecked inside the write transaction after the Orbit model has been prepared. */
    internal val orbitDeveloperAdmission: (() -> Boolean)? = null,
) {
    internal val stored = kotlinx.coroutines.CompletableDeferred<Boolean>()
}

data class ChatTurnOptions(
    val persistTurn: Boolean = true,
    val notifyReply: Boolean? = null,
    val hideUserMessage: Boolean = false,
    /** Floating composers can share a runtime without consuming the main screen's reply selection. */
    val useComposerReply: Boolean = true,
    val disableWarning: Boolean = false,
    /** Stable in-process identity for callers that need the terminal result of this exact turn. */
    val turnId: String? = null,
    val isSubTask: Boolean = false,
    /** Host-owned v2 collaboration turns accept mailbox steering without enabling it for v1. */
    val isCollaborationAgent: Boolean = false,
    /**
     * True when this turn is delivered by the app rather than typed by the owner: a tool that sends
     * a message into a chat, or the host that starts a subagent turn. The turn still runs normally
     * in the target chat; only the permission reviewer treats it as evidence instead of the user's
     * own request.
     */
    val deliveredByTool: Boolean = false,
    val collaborationHistory: List<com.ai.assistance.operit.core.chat.hooks.PromptTurn> = emptyList(),
    val collaborationHistoryCutoff: Long? = null,
    /** Runtime model-function route. Internal turns can use a functional model without becoming CHAT. */
    val functionType: FunctionType = FunctionType.CHAT,
    /** Host-only per-turn role for a scheduled Orbit wake; never changes the chat's saved selection. */
    val orbitModelRole: String? = null,
    /**
     * Host-only reasoning level for a turn that runs Orbit's background work on the assistant model.
     * Null keeps the chat's own thinking setting.
     */
    val chatReasoningLevel: Int? = null,
    /**
     * The provider conversation this turn belongs to, when that is not the chat the turn runs in.
     * An internal turn whose conversation outlives any single chat pins it here so a provider that
     * caches prompt prefixes keeps reusing the prefix a sibling turn already warmed.
     */
    val providerSessionId: String? = null,
    /**
     * Keeps this turn's chat out of the automatic history summary. A turn whose chat is continued by
     * a later turn needs the earlier prompt to still be in the conversation verbatim, because that
     * prompt is the part a provider caches and the part the next turn does not resend.
     */
    val disableSummary: Boolean = false,
    /** Per-turn hard gate. False hides tool schemas and ignores tool-call markup in the response. */
    val toolsEnabled: Boolean = true,
    /** When set, exposes only these tools and bypasses the ordinary global/tool-selector list. */
    val isolatedToolPrompts: List<ToolPrompt>? = null,
    /**
     * Tools that finish the turn once their result is persisted. A failed call saved nothing, so
     * its error goes back to the model, which may call the tool again a few times before the turn
     * ends anyway.
     */
    val terminalToolNames: Set<String> = emptySet(),
    /** False isolates internal turns from every global prompt/history composition hook. */
    val promptHooksEnabled: Boolean = true,
    /** Request-only system role content. It is never persisted as a user transcript message. */
    val systemPromptOverride: String? = null,
    /** Optional transcript-only role label for the persisted prompt sender. */
    val userRoleNameOverride: String? = null,
    /** Optional transcript-only role label for the persisted assistant response. */
    val assistantRoleNameOverride: String? = null,
    /**
     * The stored user turn is a collaboration report (a subagent's answer) shown as one, the same
     * way a report steered into a running turn is shown.
     */
    val collaborationEvent: Boolean = false,
    /**
     * The timestamp the stored user row gets, when the caller needs to find exactly that row later
     * (a message relayed from another app confirms it was saved this way). Taken from
     * [ChatMessageTimestampAllocator] just before the send, so it still sorts after earlier rows.
     */
    val userMessageTimestamp: Long? = null,
    /**
     * The turn takes up the work of the one before it again, as when a subagent's own model could not
     * answer and another goes on: its stored user row gets a completedAt, as one slipped into a
     * running reply has, which tells it from a new task.
     */
    val goesOnWithTask: Boolean = false,
    /**
     * Orbit sends a failed message again: the turn saves it as the latest message, then drops the
     * old copy with this timestamp. The old copy stays until the new one is saved.
     */
    val resendsMessageTimestamp: Long? = null,
    /** In-process only: when the send entry took this message, for the request timing log (LlmPerf). */
    val perfStartMs: Long? = null,
    val replacedUserMessage: EditedUserMessage? = null,
)

/**
 * The display mode of the user turn this turn stores.
 *
 * The mode is the only record of where a stored user turn came from, so a caller that delivers a
 * turn rather than answering the owner has to mark it here: the permission reviewer reads the
 * modes of [TOOL_DELIVERED][ChatMessageDisplayMode.TOOL_DELIVERED] and the collaboration ones as
 * evidence instead of the owner's own request, and reads everything else as the owner speaking.
 *
 * A hidden turn wins over the other two: the chat does not show it at all, which is a stronger
 * statement than who delivered it.
 *
 * @param hidden whether the chat hides this turn, which is `hideUserMessage` once the caller has
 *   decided that the turn is persisted at all.
 */
internal fun ChatTurnOptions.userTurnDisplayMode(hidden: Boolean): ChatMessageDisplayMode =
    when {
        hidden -> ChatMessageDisplayMode.HIDDEN_PLACEHOLDER
        isCollaborationAgent -> ChatMessageDisplayMode.COLLABORATION_TASK
        collaborationEvent -> ChatMessageDisplayMode.COLLABORATION_EVENT
        deliveredByTool -> ChatMessageDisplayMode.TOOL_DELIVERED
        else -> ChatMessageDisplayMode.NORMAL
    }
