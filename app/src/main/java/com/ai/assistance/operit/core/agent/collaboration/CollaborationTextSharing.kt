package com.ai.assistance.operit.core.agent.collaboration

/**
 * The agents of one tree often hold equal long texts: the parent's system prompt and the turns they
 * inherited. In memory each such text is kept once and shared. On disk every agent keeps its whole
 * system prompt in one piece, as before, so an older app still reads it unchanged.
 */
internal object CollaborationTextSharing {
    /** Texts shorter than this are not worth sharing. */
    private const val MIN_SHARED = 256

    /** [agent] as saved: its whole system prompt in [CollaborationAgent.systemPrompt]. */
    fun forDisk(agent: CollaborationAgent): CollaborationAgent =
        if (agent.inheritedSystem.isEmpty()) agent
        else agent.copy(systemPrompt = agent.fullSystemPrompt(), inheritedSystem = "")

    /**
     * [agents] as read from disk: the parent's part split off each system prompt (joining the
     * parts gives the same prompt back), and equal long texts of one tree shared.
     */
    fun fromDisk(agents: List<CollaborationAgent>): List<CollaborationAgent> {
        val pools = HashMap<String, MutableMap<String, String>>()
        return agents.map { agent ->
            if (agent.archived) return@map agent
            val split = if (agent.inheritedSystem.isNotEmpty()) agent else {
                val (inherited, own) = CollaborationPromptHistory.splitInheritedSystem(agent.systemPrompt)
                if (inherited.isNullOrBlank()) agent else agent.copy(inheritedSystem = inherited, systemPrompt = own)
            }
            share(split, pools.getOrPut(agent.rootChatId) { HashMap() })
        }
    }

    /** [agent] with each long text it inherited replaced by an equal one its tree in [others] holds. */
    fun share(agent: CollaborationAgent, others: List<CollaborationAgent>): CollaborationAgent {
        val pool = HashMap<String, String>()
        others.forEach { other ->
            if (other.rootChatId == agent.rootChatId && !other.archived && other.chatId != agent.chatId) offer(other, pool)
        }
        return share(agent, pool)
    }

    /** [agent] with its inherited texts taken from [pool] where equal, then its own offered to it. */
    private fun share(agent: CollaborationAgent, pool: MutableMap<String, String>): CollaborationAgent {
        fun shared(text: String) = if (text.length < MIN_SHARED) text else pool[text] ?: text
        val system = shared(agent.inheritedSystem)
        var changed = system !== agent.inheritedSystem
        val history = agent.inheritedHistory.map { turn ->
            val content = shared(turn.content)
            if (content === turn.content) turn else { changed = true; turn.copy(content = content) }
        }
        val result = if (changed) agent.copy(inheritedSystem = system, inheritedHistory = history) else agent
        offer(result, pool)
        return result
    }

    private fun offer(agent: CollaborationAgent, pool: MutableMap<String, String>) {
        fun offer(text: String) { if (text.length >= MIN_SHARED) pool.putIfAbsent(text, text) }
        offer(agent.inheritedSystem)
        agent.inheritedHistory.forEach { offer(it.content) }
    }
}
