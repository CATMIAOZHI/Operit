package com.ai.assistance.operit.core.agent.collaboration

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

internal interface CollaborationFileAccess {
    fun exists(file: File): Boolean
    fun open(file: File): InputStream
    fun write(file: File, encode: (OutputStream) -> Unit)
    fun syncDirectory(directory: File)
}

private object AndroidCollaborationFiles : CollaborationFileAccess {
    override fun exists(file: File) = file.exists() || File(file.path + ".bak").exists()

    private fun replace(source: File, target: File) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun open(file: File): InputStream {
        // Older AtomicFile versions use .bak as the committed generation after an interrupted write.
        val backup = File(file.path + ".bak")
        if (backup.exists()) {
            replace(backup, file)
            syncDirectory(file.parentFile!!)
        }
        return file.inputStream()
    }

    override fun write(file: File, encode: (OutputStream) -> Unit) {
        val parent = file.parentFile!!
        Files.createDirectories(parent.toPath())
        val staging = File.createTempFile(".stage-", ".tmp", parent)
        try {
            staging.outputStream().use { output ->
                val buffered = output.buffered()
                encode(buffered)
                buffered.flush()
                output.fd.sync()
            }
            replace(staging, file)
        } finally {
            staging.delete()
        }
    }

    override fun syncDirectory(directory: File) {
        val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }
}

/** Immutable tree generations become visible together through one atomic manifest commit. */
@OptIn(ExperimentalSerializationApi::class)
internal class CollaborationStore(
    private val filesDir: File,
    private val access: CollaborationFileAccess = AndroidCollaborationFiles,
) {
    constructor(context: Context) : this(context.filesDir)

    companion object {
        const val DIRECTORY = "subagent-v2-store"
        const val LEGACY = "subagent-v2.json"
        private val locks = ConcurrentHashMap<String, Any>()
        private val contentName = Regex("[a-f0-9]{64}")
        private val discard = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }

        /** Raw restore normally merges files. These alternative formats represent one dataset. */
        fun prepareRestore(payloadFiles: File, targetFiles: File) {
            val incomingStore = File(payloadFiles, "$DIRECTORY/manifest.json").isFile
            val incomingLegacy = File(payloadFiles, LEGACY).isFile ||
                File(payloadFiles, "$LEGACY.bak").isFile
            if (!incomingStore && !incomingLegacy) return // preserve merge semantics for older backups
            synchronized(locks.computeIfAbsent(File(targetFiles, DIRECTORY).absolutePath) { Any() }) {
                val oldStore = File(targetFiles, DIRECTORY)
                check(!oldStore.exists() || oldStore.deleteRecursively()) { "Cannot replace collaboration store" }
                listOf(LEGACY, "$LEGACY.bak", "$LEGACY.new").forEach { name ->
                    val file = File(targetFiles, name)
                    check(!file.exists() || file.delete()) { "Cannot replace legacy collaboration store" }
                }
            }
        }
    }

    /**
     * [trees] holds each tree's live agents, rewritten as they work. A tree's archived agents never
     * change once archived, so [archiveSegments] keeps them in segment files: newly archived ones go
     * into a small new segment, and equal neighbours merge, so a tree with a long past writes about
     * log(n) times each entry in all instead of rewriting the whole past every time. [archives] is
     * the single archive file of version 2, only read.
     */
    @Serializable
    private data class Segment(val file: String, val size: Int)

    @Serializable
    private data class Manifest(
        val version: Int = 1,
        val trees: Map<String, String> = emptyMap(),
        val archives: Map<String, String> = emptyMap(),
        val archiveSegments: Map<String, List<Segment>> = emptyMap(),
        val payloads: Set<String> = emptySet(),
    ) {
        val files: Set<String>
            get() = trees.values.toSet() + archives.values + archiveSegments.values.flatten().map { it.file }
    }

    private val directory = File(filesDir, DIRECTORY)
    private val manifestFile = File(directory, "manifest.json")
    private val payloadDirectory = File(directory, "details")
    private val legacy = File(filesDir, LEGACY)
    private val lock = locks.computeIfAbsent(directory.absolutePath) { Any() }
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private inline fun <reified T> read(file: File): T =
        access.open(file).buffered().use { json.decodeFromStream(it) }

    private inline fun <reified T> write(file: File, data: T) =
        access.write(file) { json.encodeToStream(data, it) }

    private fun publishManifest(next: Manifest) {
        val written = MessageDigest.getInstance("SHA-256")
        access.write(manifestFile) { output ->
            json.encodeToStream(next, DigestOutputStream(output, written))
        }
        if (access.exists(manifestFile)) {
            val published = MessageDigest.getInstance("SHA-256")
            access.open(manifestFile).use { input -> input.copyTo(DigestOutputStream(discard, published)) }
            if (MessageDigest.isEqual(written.digest(), published.digest())) return
        }
        throw IOException("Collaboration manifest was not published")
    }

    @Serializable
    private data class AgentContext(
        val systemPrompt: String,
        val inheritedSystem: String,
        val inheritedHistory: List<CollaborationTurn>,
    )

    private fun payloadFile(name: String): File {
        require(contentName.matches(name)) { "Invalid collaboration payload reference" }
        return File(payloadDirectory, name)
    }

    /** Changed payloads are serialized to a digest first. Identical content never needs another fsync. */
    private inline fun <reified T> putPayload(value: T): String {
        val hash = MessageDigest.getInstance("SHA-256")
        json.encodeToStream(value, DigestOutputStream(discard, hash))
        val id = hash.digest().joinToString("") { "%02x".format(it) }
        val file = payloadFile(id)
        if (!access.exists(file)) {
            write(file, value)
            stagedPayloads.add(id)
        }
        return id
    }

    private val hotContexts = mutableMapOf<String, AgentContext>()
    private val stagedPayloads = mutableSetOf<String>()
    private var sweepPayloads = true

    /** Read old generations without decoding their prompt/history/answer or allocating their turns. */
    @Serializable
    private data class IndexProjection(val version: Int = 1, val agents: List<AgentProjection> = emptyList())

    @Serializable
    private data class AgentProjection(
        val rootChatId: String, val path: String, val chatId: String,
        val runId: String? = null, val parentPath: String? = null, val profileId: String = "general",
        val modelConfigId: String? = null, val modelIndex: Int? = null,
        val status: CollaborationStatus = CollaborationStatus.IDLE, val messages: List<AgentMessage> = emptyList(),
        val lastError: String? = null, val reasoningEffort: String? = null, val historyCutoff: Long? = null,
        val roleCardId: String? = null, val archived: Boolean = false, val workSince: Long? = null,
    ) {
        fun asIndex(file: String) = CollaborationAgent(rootChatId, path, chatId,
            runId = runId, parentPath = parentPath, profileId = profileId, modelConfigId = modelConfigId,
            modelIndex = modelIndex, status = status, messages = messages, lastError = lastError,
            reasoningEffort = reasoningEffort, historyCutoff = historyCutoff, roleCardId = roleCardId,
            archived = archived, workSince = workSince, detailFile = file)
    }

    private fun readSegment(file: String): List<CollaborationAgent> {
        val tree = read<CollaborationState>(if (file == LEGACY) legacy else treeFile(file))
        require(tree.version == 1) { "Invalid collaboration tree version" }
        return CollaborationTextSharing.fromDisk(tree.agents)
    }

    private fun readIndex(file: String): List<CollaborationAgent> {
        val source = treeFile(file)
        if (manifest.version != 4) return project(source, file)
        val tree = read<CollaborationState>(source)
        require(tree.version == 1 && tree.agents.all { agent ->
            (agent.detailFile == null || agent.detailFile in manifest.payloads) &&
                (agent.answerFile == null || agent.answerFile in manifest.payloads)
        }) { "Invalid collaboration index" }
        return tree.agents
    }

    private fun project(source: File, file: String): List<CollaborationAgent> {
        val projection = read<IndexProjection>(source)
        require(projection.version == 1) { "Invalid collaboration tree version" }
        return projection.agents.map { it.asIndex(file) }
    }

    /** Metadata (including newly queued or acknowledged mail) comes from the caller. */
    private fun withLegacyDetails(agent: CollaborationAgent, saved: CollaborationAgent): CollaborationAgent {
        check(agent.systemPrompt.isEmpty() && agent.inheritedSystem.isEmpty() &&
            agent.inheritedHistory.isEmpty() && agent.finalAnswer == null) { "Load collaboration details before editing them" }
        return agent.copy(systemPrompt = saved.systemPrompt, inheritedSystem = saved.inheritedSystem,
            inheritedHistory = saved.inheritedHistory, finalAnswer = saved.finalAnswer, detailFile = null)
    }

    fun context(agent: CollaborationAgent): CollaborationAgent = synchronized(lock) {
        val file = agent.detailFile ?: return agent
        if (!contentName.matches(file)) {
            return withLegacyDetails(agent, readSegment(file).first { it.chatId == agent.chatId })
        }
        val data = if (agent.status == CollaborationStatus.RUNNING) {
            hotContexts.getOrPut(file) { read<AgentContext>(payloadFile(file)) }
        } else read<AgentContext>(payloadFile(file))
        agent.copy(systemPrompt = data.systemPrompt, inheritedSystem = data.inheritedSystem,
            inheritedHistory = data.inheritedHistory, detailFile = null)
    }

    fun details(agent: CollaborationAgent): CollaborationAgent = synchronized(lock) {
        val full = context(agent)
        val answer = full.answerFile ?: return full
        full.copy(finalAnswer = read<String>(payloadFile(answer)), answerFile = null)
    }
    private var committed = emptyMap<String, List<CollaborationAgent>>()
    /** Each tree's archive segments as saved, in the order of [Manifest.archiveSegments]. */
    private var committedSegments = emptyMap<String, List<List<CollaborationAgent>>>()
    private var committedArchiveIds = emptyMap<String, Set<String>>()
    private var manifest = Manifest()
    private var publicationUnconfirmed = false
    private var loaded = false

    private fun treeFile(name: String): File {
        require(Regex("[a-f0-9-]{36}\\.json").matches(name)) { "Invalid collaboration tree filename" }
        return File(directory, name)
    }

    fun loadIndex(): CollaborationState = synchronized(lock) {
        var segments = emptyMap<String, List<List<CollaborationAgent>>>()
        val mixedTrees = mutableSetOf<String>()
        val state = if (access.exists(manifestFile)) {
            val read = read<Manifest>(manifestFile)
            require(when (read.version) {
                1 -> read.archives.isEmpty() && read.archiveSegments.isEmpty()
                2 -> read.archiveSegments.isEmpty()
                3 -> read.archives.isEmpty()
                4 -> read.archives.isEmpty() && read.payloads.all(contentName::matches)
                else -> false
            }) { "Unsupported collaboration manifest version" }
            // Version 2 kept one archive file per tree: it reads as that tree's only segment.
            manifest = read.copy(archives = emptyMap(), archiveSegments = read.archiveSegments +
                read.archives.mapValues { (_, name) -> listOf(Segment(name, -1)) })
            val live = manifest.trees.flatMap { (root, name) ->
                val agents = readIndex(name)
                require(agents.isNotEmpty() && agents.all { it.rootChatId == root }) {
                    "Invalid collaboration tree"
                }
                if (agents.any { it.archived }) mixedTrees.add(root)
                agents
            }
            segments = manifest.archiveSegments.mapValues { (root, list) ->
                list.map { segment ->
                    val agents = readIndex(segment.file)
                    require(agents.all { it.rootChatId == root && it.archived }) {
                        "Invalid collaboration archive"
                    }
                    agents
                }
            }
            manifest = manifest.copy(archiveSegments = manifest.archiveSegments.mapValues { (root, list) ->
                list.mapIndexed { i, segment -> segment.copy(size = segments.getValue(root)[i].size) }
            })
            CollaborationState(agents = live + segments.values.flatten().flatten())
        } else if (access.exists(legacy)) {
            CollaborationState(agents = project(legacy, LEGACY))
        } else CollaborationState()
        // Every older tree is rewritten as a metadata-only segment on its first successful commit.
        committed = if (manifest.version == 4) state.agents.filterNot { it.archived }.groupBy { it.rootChatId } - mixedTrees else emptyMap()
        committedSegments = if (manifest.version == 4) segments else emptyMap()
        committedArchiveIds = committedSegments.mapValues { (_, list) -> list.flatten().mapTo(HashSet()) { it.chatId } }
        loaded = true
        state
    }

    fun load(): CollaborationState = synchronized(lock) {
        val index = loadIndex()
        index.copy(agents = resolveAll(index.agents))
    }

    /** Consume each old generation only once; during migration only its small index survives the iteration. */
    private fun transformLegacy(agents: List<CollaborationAgent>, transform: (CollaborationAgent) -> CollaborationAgent): List<CollaborationAgent> {
        val result = agents.toMutableList()
        val older = mutableMapOf<String, MutableList<Int>>()
        agents.forEachIndexed { i, agent ->
            val file = agent.detailFile
            if (file != null && !contentName.matches(file)) older.getOrPut(file) { mutableListOf() }.add(i)
            else result[i] = transform(agent)
        }
        older.forEach { (file, positions) ->
            val source = readSegment(file).associateBy { it.chatId }
            for (i in positions) {
                val agent = agents[i]
                result[i] = transform(withLegacyDetails(agent, source.getValue(agent.chatId)))
            }
        }
        return result
    }

    fun resolveAll(agents: List<CollaborationAgent>): List<CollaborationAgent> =
        synchronized(lock) { transformLegacy(agents, ::details) }

    private fun storeFields(agent: CollaborationAgent): CollaborationAgent {
        val hasContext = agent.systemPrompt.isNotEmpty() || agent.inheritedSystem.isNotEmpty() || agent.inheritedHistory.isNotEmpty()
        if (!hasContext && agent.finalAnswer == null) return agent
        check(!hasContext || agent.detailFile == null) { "Load context before editing it" }
        check(agent.finalAnswer == null || agent.answerFile == null) { "Load or replace the previous answer before editing it" }
        val file = if (hasContext) {
            putPayload(AgentContext(agent.systemPrompt, agent.inheritedSystem, agent.inheritedHistory))
        } else agent.detailFile
        val answer = agent.finalAnswer?.let { putPayload(it) } ?: agent.answerFile
        return agent.copy(systemPrompt = "", inheritedSystem = "", inheritedHistory = emptyList(), finalAnswer = null,
            detailFile = file, answerFile = answer)
    }

    private fun writeSegment(agents: List<CollaborationAgent>): String {
        val name = "${UUID.randomUUID()}.json"
        write(treeFile(name), CollaborationState(agents = agents))
        return name
    }

    fun save(state: CollaborationState): CollaborationState = synchronized(lock) {
        require(state.version == 1)
        if (!loaded) loadIndex()
        val agentsToSave = transformLegacy(state.agents, ::storeFields)
        val trees = agentsToSave.filterNot { it.archived }.groupBy { it.rootChatId }
        val archives = agentsToSave.filter { it.archived }.groupBy { it.rootChatId }
        val nextTrees = trees.mapValues { (root, agents) ->
            val previous = manifest.trees[root]
            if (previous != null && agents == committed[root]) previous else writeSegment(agents)
        }
        val nextSegments = mutableMapOf<String, List<List<CollaborationAgent>>>()
        val nextSegmentFiles = mutableMapOf<String, List<Segment>>()
        val nextArchiveIds = mutableMapOf<String, Set<String>>()
        archives.forEach { (root, agents) ->
            val ids = agents.mapTo(HashSet()) { it.chatId }
            val previousIds = committedArchiveIds[root].orEmpty()
            var contents = committedSegments[root].orEmpty()
            var files = if (manifest.version == 4) manifest.archiveSegments[root].orEmpty() else emptyList()
            // An archived agent is not expected to change, but if one did, its saved copy would be
            // stale: then the whole tree is written again, as when some left.
            val saved = contents.asSequence().flatten().associateBy { it.chatId }
            val changed = agents.any { agent -> saved[agent.chatId]?.let { it != agent } == true }
            if (ids != previousIds || changed) {
                if (!changed && ids.containsAll(previousIds)) {
                    // Only new ones: a small segment, then merge while the one before is no bigger.
                    val added = agents.filter { it.chatId !in previousIds }
                    contents = contents + listOf(added)
                    files = files + Segment(writeSegment(added), added.size)
                    while (files.size >= 2 && files[files.size - 2].size <= files.last().size) {
                        val merged = contents[contents.size - 2] + contents.last()
                        contents = contents.dropLast(2) + listOf(merged)
                        files = files.dropLast(2) + Segment(writeSegment(merged), merged.size)
                    }
                } else {
                    // Some left (their chat was deleted) or changed: one fresh segment.
                    contents = listOf(agents)
                    files = listOf(Segment(writeSegment(agents), agents.size))
                }
            }
            nextSegments[root] = contents
            nextSegmentFiles[root] = files
            nextArchiveIds[root] = ids
        }
        val next = Manifest(
            version = 4,
            trees = nextTrees,
            archiveSegments = nextSegmentFiles,
            payloads = buildSet {
                agentsToSave.forEach { agent ->
                    agent.detailFile?.let(::add)
                    agent.answerFile?.let(::add)
                }
            }
        )
        val running = agentsToSave.filter { it.status == CollaborationStatus.RUNNING }.mapNotNullTo(HashSet()) { it.detailFile }
        val retainedState = state.copy(agents = agentsToSave)
        val previous = manifest
        require(next.payloads.all { it in previous.payloads || access.exists(payloadFile(it)) }) {
            "Missing collaboration payload"
        }
        val publish = next != manifest || publicationUnconfirmed || !access.exists(manifestFile)
        if (publish) {
            // Flush the immutable files' directory entries before making the pointer to them durable.
            Files.createDirectories(directory.toPath())
            if (next.payloads.any { it !in previous.payloads }) access.syncDirectory(payloadDirectory)
            access.syncDirectory(directory)
            if (!access.exists(manifestFile)) access.syncDirectory(filesDir)
            // A failure after rename can leave either generation visible. Keep both until a retry
            // explicitly republishes its intended state, even when it equals our in-memory state.
            publicationUnconfirmed = true
            publishManifest(next)
            access.syncDirectory(directory)
            publicationUnconfirmed = false
        }
        // Nothing after the commit may turn a successful durable save into a reported failure.
        manifest = next
        committed = trees
        committedSegments = nextSegments
        committedArchiveIds = nextArchiveIds
        // A newly opened store may see a rename whose parent directory was never flushed.
        // Only this instance's verified, durable publication authorizes collection.
        if (!publish) return retainedState
        runCatching {
            hotContexts.keys.retainAll(running)
            val retained = next.files + "manifest.json"
            directory.listFiles()?.filter { it.isFile && it.name.removeSuffix(".bak") !in retained }?.forEach { it.delete() }
            if (sweepPayloads) {
                payloadDirectory.listFiles()?.filter { it.name.removeSuffix(".bak") !in next.payloads }?.forEach { it.delete() }
                sweepPayloads = false
            } else {
                (previous.payloads + stagedPayloads - next.payloads).forEach { payloadFile(it).delete() }
            }
            stagedPayloads.clear()
            legacy.delete()
            File(legacy.path + ".bak").delete()
        }
        retainedState
    }

    /** Copies a consistent snapshot before raw backup walks the rest of filesDir. */
    fun copyForBackup(destinationFiles: File) = synchronized(lock) {
        if (access.exists(manifestFile)) {
            val current = read<Manifest>(manifestFile)
            require(current.version in 1..4)
            val target = File(destinationFiles, DIRECTORY).apply { mkdirs() }
            if (current.payloads.isNotEmpty()) {
                val payloadTarget = File(target, "details").apply { mkdirs() }
                current.payloads.forEach { name -> copyFile(payloadFile(name), File(payloadTarget, name)) }
            }
            current.files.forEach { name ->
                copyFile(treeFile(name), File(target, name))
            }
            copyFile(manifestFile, File(target, "manifest.json"))
        } else if (access.exists(legacy)) {
            destinationFiles.mkdirs()
            copyFile(legacy, File(destinationFiles, LEGACY))
        }
    }

    private fun copyFile(source: File, destination: File) {
        access.open(source).use { input -> destination.outputStream().use { input.copyTo(it) } }
    }
}
