package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.core.agent.SubagentCoordinator
import com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardShellToolExecutor
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardTerminalCommandExecutor
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Restart Orbit" on its profile: one Orbit stops everything it is doing and starts clean, while
 * the app, the chat screen, its chats, memory, drafts and settings stay. Replies stop (what was
 * written stays), its subagents and the current run of its scheduled tasks stop, its browser work
 * ends without waking it, and its terminal runs and sessions close; the next use opens fresh ones.
 * What all Orbits share (the Ubuntu environment, MCP, the browser engine, the proxy) keeps running.
 */
object OrbitRuntimeRestart {
    private const val TAG = "OrbitRuntimeRestart"
    /** How long the replies and agents get to stop before the restart reports that some did not. */
    private const val STOP_WAIT_MS = 20_000L

    private val _restarting = MutableStateFlow<Set<String>>(emptySet())
    /** Orbits restarting right now. */
    val restarting: StateFlow<Set<String>> = _restarting.asStateFlow()
    /** Outlives the page that asked: leaving it does not leave a restart half done. */
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** Starts restarting [orbit]; [onDone] hears on the main thread whether everything stopped in time. */
    fun start(context: Context, orbit: OrbitProfile, onDone: (Boolean) -> Unit) {
        val app = context.applicationContext
        scope.launch {
            val done = runCatching { restart(app, orbit) }
                .onFailure { AppLogger.e(TAG, "Restarting Orbit ${orbit.id} failed", it) }.getOrDefault(false)
            withContext(Dispatchers.Main) { onDone(done) }
        }
    }

    /** Restarts [orbit]. True when everything stopped in time; false when some work did not (it keeps stopping). */
    suspend fun restart(context: Context, orbit: OrbitProfile): Boolean {
        synchronized(this) {
            if (orbit.id in _restarting.value) return false
            _restarting.value = _restarting.value + orbit.id
        }
        return try {
            withContext(Dispatchers.IO) { stopAll(context.applicationContext, orbit) }
        } finally {
            synchronized(this) { _restarting.value = _restarting.value - orbit.id }
        }
    }

    private suspend fun stopAll(app: Context, orbit: OrbitProfile): Boolean = coroutineScope {
        val settings = OrbitPreferences.getInstance(app).current()
        val talk = orbit.talkChatIds.toSet()
        val collaboration = CollaborationCoordinator.getInstance(app)
        // Its chats: where the user talks to it, its tasks' chats and its subagents'.
        val owned = { chatId: String ->
            chatId in talk || settings.ownerForChat(chatId)?.id == orbit.id || collaboration.rootChatOf(chatId) in talk
        }
        val holder = ChatRuntimeHolder.getInstance(app)
        val cores = ChatRuntimeSlot.entries.mapNotNull(holder::getExistingCore)
        // Replying, or a summary running or waiting with the reply meant to go on after it.
        fun busy() = (holder.streamingChatIdsNow().filter(owned) + talk.filterNot(holder::isQuiet)).distinct()

        val browser = OrbitBrowserWatch.stopForRestart(orbit.id)
        val scheduled = async {
            withTimeoutOrNull(STOP_WAIT_MS) { OrbitTaskRunner.cancelOrbit(orbit.id) } != null
        }
        // Each root stops its whole tree of agents with its reply, as the Stop button does; other
        // chats still replying (a task's, say) stop the same way.
        val roots = (talk + busy().filterNot(collaboration::isAgent)).distinct()
        roots.forEach { SubagentCoordinator.getInstance(app).cancelTasksForParent(it) }
        // Each stop runs on by itself: some of it cannot be cut short, and only the wait for it is.
        val replies = roots.map { chatId ->
            scope.async {
                collaboration.stopTreeForUser(chatId) {
                    cores.filter {
                        chatId in it.activeStreamingChatIds.value || it.isSummarizingChat(chatId) || it.hasQueuedSummaryWork(chatId)
                    }.forEach { it.cancelMessageAndAwait(chatId) }
                }
            }
        }
        val repliesStopped = withTimeoutOrNull(STOP_WAIT_MS) { replies.awaitAll() } != null &&
            withTimeoutOrNull(STOP_WAIT_MS) { while (busy().isNotEmpty()) delay(200) } != null
        val tasksStopped = scheduled.await()
        // After the replies, so no call opens a new session meanwhile.
        val shellStopped = runCatching { StandardShellToolExecutor.cancelOwned(owned) }.getOrDefault(false)
        val terminalReset = runCatching { StandardTerminalCommandExecutor.resetOwned(app, owned) }
            .onFailure { AppLogger.w(TAG, "Terminal reset failed: ${it.message}") }.getOrDefault(false)
        val browserStopped = withTimeoutOrNull(STOP_WAIT_MS) { browser.joinAll() } != null
        val all = repliesStopped && tasksStopped && shellStopped && terminalReset && browserStopped
        if (!all) AppLogger.w(TAG, "Orbit ${orbit.id} restart left work stopping: replies=$repliesStopped " +
            "tasks=$tasksStopped shell=$shellStopped terminal=$terminalReset browser=$browserStopped")
        all
    }
}
