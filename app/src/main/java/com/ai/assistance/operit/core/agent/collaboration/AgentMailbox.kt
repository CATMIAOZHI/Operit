package com.ai.assistance.operit.core.agent.collaboration

import kotlinx.serialization.Serializable

@Serializable
enum class AgentMessageKind { MESSAGE, NEW_TASK, FINAL_ANSWER, STATUS }

@Serializable
data class AgentMessage(
    val id: String,
    val sender: String,
    val recipient: String,
    val kind: AgentMessageKind,
    val text: String,
    /**
     * The sender's agent ID (its chat). A name can pass to a new agent once its holder is archived;
     * the ID cannot, so a reply sent to it reaches the agent that wrote, or fails if it is gone.
     */
    val senderId: String? = null,
    /** Internal send time (epoch ms); only Orbit envelopes display it. */
    val sentAt: Long? = null,
    /** The phone's time zone when it was sent, so the time reads the same however often it is rendered. */
    val sentZone: String? = null,
    /**
     * For a subagent's mail to the root: whether it may start the root's turn (false once that work
     * was stopped, and for messages to a chat that never starts turns by itself). Null for other
     * mail and for mail saved before it carried the mark.
     */
    val wakesRoot: Boolean? = null,
) {
    fun render(orbit: Boolean = false): String =
        "Message ID: $id\nMessage Type: $kind\nTask name: $recipient\n" +
            "Sender: $sender\n" + (senderId?.let { "Sender ID: $it\n" } ?: "") +
            (if (orbit) (sentAt?.let { "Sent at: ${sentAtLabel(it)}\n" } ?: "") +
                "Roles: ${roles()}\n" else "") + "Payload:\n$text" + midwayNote(kind.name, sender, recipient)

    /** Who sent it and who reads it, so an agent never mistakes itself for the main agent. */
    fun roles(): String {
        val from = when {
            sender == AgentPath.ROOT ->
                if (recipient.substringBeforeLast('/') == sender) "the main agent, your parent" else "the main agent"
            recipient.substringBeforeLast('/') == sender -> "your parent agent"
            sender.substringBeforeLast('/') == recipient -> "your subagent"
            else -> "another subagent"
        }
        val you = if (recipient == AgentPath.ROOT) "the main agent" else "a subagent"
        return "sender $sender is $from; you ($recipient) are $you"
    }

    private fun sentAtLabel(at: Long): String {
        val zone = sentZone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() } ?: java.time.ZoneId.systemDefault()
        return com.ai.assistance.operit.features.orbit.OrbitMessageTime.label(at, zone)
    }
}

/**
 * Closes a message a subagent sends up while it works, so the reader does not take it for the result;
 * empty for all other mail. It says what held when it was sent (the end may arrive along with it) and
 * whom the end is reported to, which is the parent only. What the user sees leaves it out.
 */
internal fun midwayNote(kind: String, sender: String, recipient: String): String =
    if (kind != AgentMessageKind.MESSAGE.name || !sender.startsWith("$recipient/")) "" else
        "\n\n[Midway message: subagent $sender was still running when it sent this. It has ended only once its " +
            "FINAL_ANSWER, or a STATUS saying it stopped, reaches ${sender.substringBeforeLast('/')}.]"

/**
 * Whether this unread mail may start the idle root's turn. Nothing sent up to [since] does.
 * A message does only with the mark it was sent with, so one saved before marks existed never does;
 * a report without a mark is judged by [senderStatus].
 */
internal fun AgentMessage.startsRootTurn(since: Long, senderStatus: () -> CollaborationStatus?): Boolean =
    (sentAt ?: 0L) > since && when (kind) {
        AgentMessageKind.MESSAGE -> wakesRoot == true
        AgentMessageKind.FINAL_ANSWER, AgentMessageKind.STATUS -> wakesRoot ?: senderStatus().let {
            it == CollaborationStatus.COMPLETED || it == CollaborationStatus.FAILED
        }
        AgentMessageKind.NEW_TASK -> false
    }

/** A report to the root that is news to it. One from stopped work only comes along with other mail. */
internal val AgentMessage.bringsResult: Boolean
    get() = kind != AgentMessageKind.MESSAGE && wakesRoot != false

private val legacyOrbitEnvelopeInstructions = Regex(
    """(You are the subagent /root(?:/[a-z0-9_]+)+, not the main agent /root\.)\s+""" +
        """Each agent message states when\s+it was sent \(Sent at\) and who sent it \(Roles\); """ +
        """/root is the main agent that talks\s+with the user\.""",
)

/** How send_message reaches other agents; also replaces the old wording in saved prompts. */
internal const val SEND_MESSAGE_RULE =
    "send_message reaches a running agent at its next boundary and wakes an idle one. An idle main agent is woken only in an Orbit chat " +
        "(elsewhere it reads the message on its next turn), so message it midway only about what it must know or decide before you finish; " +
        "followup_task assigns a new task."

/** The wording before messages could wake the main agent. */
private const val PREVIOUS_SEND_MESSAGE_RULE =
    "send_message reaches a running agent at its next boundary and wakes an idle subagent (never the root); followup_task assigns a new task."

/** What a message to an idle subagent costs, and what a turn messages alone started is for. */
internal const val MESSAGE_TURN_RULE =
    "A message to an idle subagent costs it a turn, so never send thanks or bare acknowledgements; use followup_task to assign new work. " +
        "A turn started by messages alone, with no NEW_TASK, is for those messages: act on them, answer a sender other than your parent with send_message, and do not redo your earlier task."

private val legacySendMessageRule =
    Regex("""send_message queues input\s+without waking idle agents; followup_task starts a new turn when idle\.""")
private val legacyIdleRecipientRule =
    Regex("""If an idle non-root recipient must do more work, use followup_task;\s+send_message alone will not wake it\.""")

/** Rewrites the old sayings about which agents messages wake, anywhere in a saved prompt, parents' parts included. */
internal fun currentCollaborationRules(prompt: String): String =
    legacyIdleRecipientRule.replace(
        legacySendMessageRule.replace(prompt, Regex.escapeReplacement(SEND_MESSAGE_RULE)),
        Regex.escapeReplacement(MESSAGE_TURN_RULE),
    ).replace(PREVIOUS_SEND_MESSAGE_RULE, SEND_MESSAGE_RULE)

/** Saved host prompts may contain both this agent's and inherited parents' old instructions. */
internal fun collaborationSystemPromptForScope(prompt: String, orbit: Boolean): String {
    val current = currentCollaborationRules(prompt)
    if (orbit) return current
    return legacyOrbitEnvelopeInstructions.replace(current) { it.groupValues[1] }
}

@Serializable
enum class CollaborationStatus { IDLE, RUNNING, COMPLETED, INTERRUPTED, FAILED }

@Serializable
data class CollaborationTurn(
    val kind: String, val content: String, val toolName: String? = null,
    val metadata: Map<String, CollaborationMetadata> = emptyMap(),
) {
    fun toPromptTurn() = com.ai.assistance.operit.core.chat.hooks.PromptTurn(
        com.ai.assistance.operit.core.chat.hooks.PromptTurnKind.valueOf(kind), content, toolName,
        metadata.mapValues { it.value.value() },
    )
}

@Serializable
data class CollaborationAgent(
    val rootChatId: String,
    val path: String,
    val chatId: String,
    val runId: String? = null,
    val parentPath: String? = null,
    val profileId: String = "general",
    val systemPrompt: String = "",
    val modelConfigId: String? = null,
    val modelIndex: Int? = null,
    val status: CollaborationStatus = CollaborationStatus.IDLE,
    val messages: List<AgentMessage> = emptyList(),
    val lastError: String? = null,
    val inheritedHistory: List<CollaborationTurn> = emptyList(),
    val reasoningEffort: String? = null,
    val historyCutoff: Long? = null,
    val roleCardId: String? = null,
    val finalAnswer: String? = null,
    /**
     * Archived after it fell out of the most recent agents of its tree: it is no longer listed,
     * addressed or counted for names, so its name can be used again; its chat stays known.
     */
    val archived: Boolean = false,
    /**
     * When the main agent last asked for the work this agent is doing: the time /root spawned or
     * followed it up, or, for work a subagent passed on, the time of that subagent's own request.
     * Lets a running agent count toward the main chat's turn that set it going.
     */
    val workSince: Long? = null,
    /**
     * The parent's system prompt this agent's own [systemPrompt] follows, kept apart so the agents
     * of one parent can share one copy of it. Empty for agents saved before it was kept apart: their
     * [systemPrompt] still holds both parts.
     */
    val inheritedSystem: String = "",
    /** Content-addressed context and answer in a v4 store. Legacy projections use their tree name. */
    internal val detailFile: String? = null,
    internal val answerFile: String? = null,
) {
    /** The whole system prompt: the inherited part, then the agent's own. */
    fun fullSystemPrompt(): String = CollaborationPromptHistory.withInheritedSystem(inheritedSystem, systemPrompt)
}

/**
 * Durable input remains queued until the model loop acknowledges its history handoff.
 * Runtime delivery reservations belong to the coordinator, never to this persisted state.
 */
@Serializable
data class CollaborationState(
    val version: Int = 1,
    val agents: List<CollaborationAgent> = emptyList(),
) {
    /** The live agent at [path]; archived ones no longer hold their names. */
    fun find(rootChatId: String, path: String): CollaborationAgent? =
        agents.firstOrNull { it.rootChatId == rootChatId && it.path == path && !it.archived }

    /** Replaces the live agent at the same path and moves it last, so the order runs from least to most recently active. */
    fun update(agent: CollaborationAgent): CollaborationState {
        require(!agent.archived) { "Archived agents cannot change" }
        return copy(agents = agents.filterNot {
            it.rootChatId == agent.rootChatId && it.path == agent.path && !it.archived
        } + agent)
    }

    /**
     * Archives the live agents with these chats. An archived agent keeps only who it was (its tree,
     * path and chat); its prompt, inherited history, mail and answer are dropped, since nothing can
     * run or address it again and its own chat already holds what it did.
     */
    fun archive(chatIds: Set<String>): CollaborationState =
        copy(agents = agents.map {
            if (it.chatId in chatIds && !it.archived) it.copy(
                archived = true, messages = emptyList(), systemPrompt = "", inheritedSystem = "", inheritedHistory = emptyList(),
                finalAnswer = null, lastError = null, detailFile = null, answerFile = null,
            ) else it
        })

    fun enqueue(rootChatId: String, message: AgentMessage): CollaborationState {
        val receiver = requireNotNull(find(rootChatId, message.recipient)) {
            "Unknown agent: ${message.recipient}"
        }
        require(find(rootChatId, message.sender) != null) { "Unknown sender" }
        require(message.text.isNotBlank()) { "Empty message cannot be sent" }
        require(message.kind != AgentMessageKind.NEW_TASK || receiver.path != AgentPath.ROOT) {
            "Follow-up tasks cannot target the root agent"
        }
        require(receiver.messages.none { it.id == message.id }) { "Duplicate message ID" }
        return update(receiver.copy(messages = receiver.messages + message))
    }

    fun acknowledge(rootChatId: String, path: String, ids: Set<String>): CollaborationState {
        val agent = requireNotNull(find(rootChatId, path))
        return update(agent.copy(messages = agent.messages.filterNot { it.id in ids }))
    }

    /**
     * The root's unread mail no longer starts its turn: all of it once the user stopped the tree, or
     * only the midway messages of the subagent whose chat is [from] once that one was stopped. The
     * mail stays for the root's next turn. Returns this same state when nothing changes.
     */
    fun withoutRootWake(rootChatId: String, from: String? = null): CollaborationState {
        val root = find(rootChatId, AgentPath.ROOT) ?: return this
        fun loses(message: AgentMessage) = message.wakesRoot != false &&
            (from == null || (message.kind == AgentMessageKind.MESSAGE && message.senderId == from))
        if (root.messages.none(::loses)) return this
        return update(root.copy(messages = root.messages.map { if (loses(it)) it.copy(wakesRoot = false) else it }))
    }
}
