package com.ai.assistance.operit.data.preferences

import android.content.Context
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.core.tools.ChatTodoTool
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A persisted prefix belongs to exactly one chat. Tool reads remain fresh history entries. */
class LearningPromptSnapshotRepository private constructor(root: File, chatId: String, build: Lazy<String>) {
    internal constructor(root: File, chatId: String, appVersion: String = BUILD_VERSION) :
        this(root, chatId, lazyOf(appVersion))
    constructor(context: Context, chatId: String) :
        this(File(context.filesDir,"learning_prompt_snapshots"),chatId,installedBuild(context.applicationContext))
    companion object {
        private val BUILD_VERSION =
            "${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}:todo=${ChatTodoTool.ENABLED}"
        /**
         * Another build can carry the same version, so the install time counts too. An install ends
         * this process, so one answer serves all chats; it is asked for only by the file work below.
         */
        private var installed: Lazy<String>? = null
        @Synchronized private fun installedBuild(app: Context): Lazy<String> = installed ?: lazy {
            val at = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime }
            "$BUILD_VERSION:${at.getOrDefault(0L)}"
        }.also { installed = it }

        private class SnapshotFile(val mutex: Mutex = Mutex(), var generation: Long = 0)
        private data class Read(val generation: Long, val data: JSONObject)
        private val files = ConcurrentHashMap<String, SnapshotFile>()
        private val promptReads = ThreadLocal<ConcurrentHashMap<SnapshotFile, Read>?>()

        /** Includes the skill catalog and configuration tracking, which open their own repository. */
        internal suspend fun <T> withPromptReads(block: suspend () -> T): T {
            val reads = ConcurrentHashMap<SnapshotFile, Read>()
            return try {
                withContext(promptReads.asContextElement(reads)) { block() }
            } finally {
                reads.clear()
            }
        }

        private const val REVISION_PREFS = "system_prompt_revisions"
        /** An Orbit chat builds its prompt again at least this often, even with no nightly review. */
        private const val DAY_MS = 24L * 60 * 60 * 1000
        fun markChanged(context: Context, key: String) {
            context.getSharedPreferences(REVISION_PREFS, Context.MODE_PRIVATE).edit()
                .putString(key, java.util.UUID.randomUUID().toString()).apply()
        }
        fun revisions(context: Context, keys: Collection<String>): Map<String, String> {
            val prefs = context.getSharedPreferences(REVISION_PREFS, Context.MODE_PRIVATE)
            return keys.associateWith { prefs.getString(it, "").orEmpty() }
        }
    }
    private val file = File(root,LearnedSkillRepository.version(chatId)+".json")
    /** The app build a prefix was made by. Tool descriptions and built-in rules change with it. */
    private val appVersion by build
    private val state = files.computeIfAbsent(file.absolutePath) { SnapshotFile() }
    private val mutex = state.mutex

    // Only the building coroutine owns the parsed JSON. Separate turns share the file lock and
    // generation, so a write through another repository invalidates their previous reads.
    private fun read(): JSONObject {
        val cache = promptReads.get()
        cache?.get(state)?.takeIf { it.generation == state.generation }?.let { return it.data }
        val data = if (file.exists()) JSONObject(file.readText()) else JSONObject()
        cache?.put(state, Read(state.generation, data))
        return data
    }
    private fun write(data: JSONObject) {
        state.generation++
        file.parentFile!!.mkdirs()
        val tmp = File.createTempFile(".snapshot-", ".tmp", file.parentFile)
        try {
            tmp.outputStream().use { it.write(data.toString().toByteArray()); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
        syncDirectory(file.parentFile!!)
        promptReads.get()?.put(state, Read(state.generation, data))
    }

    /**
     * A scope or identity change starts over, and so does an app update: the saved prefix carries
     * that build's tool descriptions and rules, which would otherwise outlive it until the next
     * summary. An Orbit chat (a scope other than "global") also
     * starts over once a day: after the nightly review asked for it, or a day after its prompt
     * was built. Memory edits in between wait for that or for the next summary, so the cached
     * prefix stays the same all day. Only the call that starts building a prompt passes
     * [refreshDaily]; a later bind in the same turn must not reset what that turn already read.
     */
    suspend fun bindMemoryScope(scope: String, identityRevision: String = "", refreshDaily: Boolean = false) =
        withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = read()
            val now = System.currentTimeMillis()
            val daily = refreshDaily && scope != "global" && (data.optBoolean("_refresh_due") ||
                data.has("_since") && now - data.optLong("_since") >= DAY_MS)
            if (data.optString("_memory_scope", "global") != scope ||
                data.optString("_identity_revision") != identityRevision ||
                data.optString("_app_version") != appVersion || daily) {
                write(JSONObject().put("_memory_scope", scope).put("_identity_revision", identityRevision)
                    .put("_app_version", appVersion).put("_since", now))
            } else if (!data.has("_since")) {
                write(data.put("_since", now))
            }
        }
    }

    /** The next reply of this chat builds its prompt again. Nothing changes while one is running. */
    suspend fun requestRefresh() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (file.exists()) write(read().put("_refresh_due", true))
        }
    }

    /** Only a persisted successful summary starts a new prefix epoch. */
    suspend fun beginEpoch(summary: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = read()
            val epoch = LearnedSkillRepository.version(summary)
            if (data.optString("_epoch") != epoch)
                write(JSONObject().put("_epoch", epoch).put("_memory_scope", data.optString("_memory_scope", "global"))
                    .put("_identity_revision", data.optString("_identity_revision"))
                    .put("_app_version", data.optString("_app_version"))
                    .put("_since", System.currentTimeMillis()))
        }
    }

    class IncompatiblePrefixException : IllegalStateException()

    private fun boundSystem(data: JSONObject, protocol: String, lane: String, retiredProtocols: Set<String>): String? {
        val saved = data.optJSONObject("_systems")?.optJSONObject(lane)
            ?.takeUnless { it.optString("protocol") in retiredProtocols } ?: return null
        if (saved.optString("protocol") != protocol) {
            saved.put("incompatible", true)
            write(data)
            throw IncompatiblePrefixException()
        }
        if (saved.optBoolean("incompatible")) { saved.put("incompatible", false); write(data) }
        return saved.getString("system")
    }

    internal suspend fun boundSystem(protocol: String, lane: String, retiredProtocols: Set<String>): String? =
        withContext(Dispatchers.IO) { mutex.withLock { boundSystem(read(), protocol, lane, retiredProtocols) } }

    /**
     * [sections] are labelled parts of [candidate], kept beside it so a page can show what one
     * layer put into the prompt. They are saved only with a new prefix and never change it.
     */
    suspend fun bindSystem(candidate: String, revisions: Map<String, String>, protocol: String = "",
        lane: String = "main", sections: Map<String, String> = emptyMap(),
        retiredProtocols: Set<String> = emptySet()): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val data = read()
                boundSystem(data, protocol, lane, retiredProtocols)?.let { return@withLock it }
                val systems = data.optJSONObject("_systems") ?: JSONObject().also { data.put("_systems", it) }
                systems.put(lane, JSONObject().put("system", candidate).put("revisions", JSONObject(revisions))
                    .put("protocol", protocol).put("sections", JSONObject(sections))
                    .put("createdAt", System.currentTimeMillis()))
                write(data)
                candidate
            }
        }

    /** A system prompt this chat already sent, with the sections saved beside it. */
    data class SavedSystem(val system: String, val sections: Map<String, String>, val protocol: String, val createdAt: Long)

    /**
     * The system prompt this chat uses for text chat, or null before one is built. A chat also keeps
     * prompts for other kinds of turns (voice in the floating window, a proxy card); one of those is
     * shown only when there is no text chat prompt.
     */
    suspend fun latestSystem(roleCardId: String? = null): SavedSystem? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = read()
            if (data.optString("_app_version") != appVersion) return@withLock null
            val systems = data.optJSONObject("_systems") ?: return@withLock null
            // Lane: roleCard|proxyCard|promptFunctionType|groupHint.
            fun isTextChat(lane: String) = lane.split('|').let {
                (roleCardId == null || it.getOrNull(0) == roleCardId) &&
                    it.getOrNull(1).isNullOrEmpty() && it.getOrNull(2) == "CHAT" && it.getOrNull(3) != "true"
            }
            val lanes = systems.keys().asSequence().toList()
            // With a role card given, only that card's text chat prompt counts.
            (lanes.filter(::isTextChat).ifEmpty { if (roleCardId == null) lanes else emptyList() })
                .map { systems.getJSONObject(it) }
                .maxByOrNull { it.optLong("createdAt") }
                ?.let { saved ->
                    val sections = saved.optJSONObject("sections")
                    SavedSystem(
                        system = saved.getString("system"),
                        sections = sections?.keys()?.asSequence()?.associateWith { sections.getString(it) }.orEmpty(),
                        protocol = saved.optString("protocol"),
                        createdAt = saved.optLong("createdAt"),
                    )
                }
        }
    }

    data class Status(val exists: Boolean, val needsRebuild: Boolean)

    suspend fun markChatChanged() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = read()
            if (data.has("_systems")) write(data.put("_changed", true))
        }
    }

    /** Only deterministic configuration inputs, never dynamic prompt-hook output. */
    suspend fun trackConfiguration(key: String, value: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = read()
            val inputs = data.optJSONObject("_configuration") ?: JSONObject().also { data.put("_configuration", it) }
            val fingerprint = LearnedSkillRepository.version(value)
            if (inputs.optString(key) == fingerprint) return@withLock
            // Legacy snapshots have no input baseline: conservatively ask once, never rebuild.
            if (data.has("_systems"))
                data.put("_changed", true)
            inputs.put(key, fingerprint)
            write(data)
        }
    }

    suspend fun status(context: Context): Status = withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = read()
            val systems = data.optJSONObject("_systems") ?: return@withLock Status(false, false)
            // Another build made it: the next message starts over by itself, so there is nothing to ask.
            if (data.optString("_app_version") != appVersion) return@withLock Status(false, false)
            val changed = systems.keys().asSequence().any { lane ->
                val system = systems.getJSONObject(lane)
                val saved = system.getJSONObject("revisions")
                system.optBoolean("incompatible") || system.optBoolean("changed") ||
                    revisions(context, saved.keys().asSequence().toList()).any { (key, value) -> saved.optString(key) != value }
            }
            Status(systems.length() > 0, changed || data.optBoolean("_changed"))
        }
    }

    suspend fun getOrPut(key: String, loader: suspend () -> String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = read()
            if(data.has(key)) return@withLock data.getString(key)
            val value = loader()
            data.put(key,value)
            write(data)
            value
        }
    }
    suspend fun delete() = withContext(Dispatchers.IO) {
        mutex.withLock {
            Files.deleteIfExists(file.toPath())
            state.generation++
        }
        Unit
    }
}

/** A hit keeps the exact prefix and never opens the files needed only to compose a new one. */
internal suspend fun LearningPromptSnapshotRepository?.resolveSystem(
    revisions: Map<String, String>, protocol: String, lane: String, retiredProtocols: Set<String>,
    compose: suspend () -> Pair<String, Map<String, String>>,
): String {
    this?.boundSystem(protocol, lane, retiredProtocols)?.let { return it }
    val (candidate, sections) = compose()
    return this?.bindSystem(candidate, revisions, protocol, lane, sections, retiredProtocols) ?: candidate
}
