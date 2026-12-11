package com.ai.assistance.operit.core.agent.collaboration

/** Mutations are serialized by the coordinator. Prediction readers never acquire its I/O lock. */
internal class ComposerPredictionCollaborationGate(agents: List<CollaborationAgent>) {
    private data class AgentBlockers(val children: Set<String>, val busyRoots: Set<String>, val runningRoots: Set<String>) {
        fun blocks(chatId: String) = chatId in children || chatId in busyRoots
    }

    private data class Snapshot(
        val committed: AgentBlockers,
        val pending: AgentBlockers? = null,
        val runtime: Set<String> = emptySet(),
    )

    @Volatile private var snapshot = Snapshot(blockedChats(agents, emptySet()))

    fun blocks(chatId: String): Boolean {
        val gate = snapshot
        return gate.committed.blocks(chatId) || gate.pending?.blocks(chatId) == true || chatId in gate.runtime
    }

    /** Undelivered mail alone must not lock the developer editor. */
    fun hasActiveWorkers(chatId: String): Boolean {
        val gate = snapshot
        return chatId in gate.runtime || chatId in gate.committed.runningRoots ||
            gate.pending?.runningRoots?.contains(chatId) == true
    }

    private fun blockedChats(agents: List<CollaborationAgent>, previousChildren: Set<String>): AgentBlockers {
        var childCount = 0
        var newChild = false
        val busyRoots = mutableSetOf<String>()
        val runningRoots = mutableSetOf<String>()
        for (agent in agents) {
            if (agent.path != AgentPath.ROOT) {
                childCount++
                if (!newChild && agent.chatId !in previousChildren) newChild = true
            }
            if (!agent.archived && (agent.status == CollaborationStatus.RUNNING || agent.messages.isNotEmpty())) {
                busyRoots.add(agent.rootChatId)
                if (agent.path != AgentPath.ROOT && agent.status == CollaborationStatus.RUNNING) runningRoots.add(agent.rootChatId)
            }
        }
        // Ordinary mail/status changes reuse the child-ID set, including all archived chats.
        val children = if (!newChild && childCount == previousChildren.size) previousChildren else buildSet {
            agents.forEach { if (it.path != AgentPath.ROOT) add(it.chatId) }
        }
        return AgentBlockers(children, busyRoots, runningRoots)
    }

    fun updateRuntime(jobKeys: Set<String>, reservations: Set<String>, deleting: Set<String>, stopping: Set<String>) {
        val blocked = buildSet {
            addAll(deleting)
            addAll(stopping)
            // Agent paths cannot contain ':'. Chat IDs may contain it.
            jobKeys.forEach { add(it.substringBeforeLast(':')) }
            reservations.forEach { add(it.substringBeforeLast(':')) }
        }
        snapshot = snapshot.copy(runtime = blocked)
    }

    fun <T> duringCommit(agents: List<CollaborationAgent>, save: () -> T): T {
        val before = snapshot
        val next = blockedChats(agents, before.committed.children)
        if (next == before.committed) return save()
        val confirmed = before.copy(committed = next)
        // A new blocker applies immediately. An existing blocker may clear only after durability.
        snapshot = before.copy(pending = next)
        try {
            val result = save()
            snapshot = confirmed
            return result
        } catch (error: Throwable) {
            snapshot = before
            throw error
        }
    }
}
