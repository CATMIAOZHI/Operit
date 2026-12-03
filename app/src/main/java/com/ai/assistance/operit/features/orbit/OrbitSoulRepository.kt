package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One atomic record owns the current persona; Soul.md is its readable copy. No history is retained. */
internal class OrbitSoulRepository(private val directory: File, private val available: suspend () -> Boolean = { true }) {
    constructor(context: Context, orbitId: String) : this(OrbitPreferences.getInstance(context).orbitDir(orbitId), {
        OrbitPreferences.getInstance(context).current().orbits.any { it.id == orbitId && !it.deleting }
    })

    data class Version(val id: String, val body: String, val reason: String, val base: String,
        val state: String, val createdAt: Long, val restoredFrom: String = "", val source: String = "proposal")
    data class Snapshot(val current: Version)
    companion object {
        const val MAX_CHARS = 24_000
        private val locks = ConcurrentHashMap<String, Mutex>()
        private class CachedSnapshot(val journalDigest: ByteArray, val docDigest: ByteArray, val snapshot: Snapshot)
        private val snapshots = ConcurrentHashMap<String, CachedSnapshot>()

        private fun readBytesOrNull(file: File): ByteArray? = try {
            Files.readAllBytes(file.toPath())
        } catch (_: java.nio.file.NoSuchFileException) {
            null
        }

        private fun sha256(bytes: ByteArray): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)

        suspend fun removeDirectory(directory: File) = withContext(Dispatchers.IO) {
            // Under the folder's file lock too, so no late write (a task copy) makes it again.
            locks.computeIfAbsent(directory.absolutePath) { Mutex() }.withLock {
                OrbitBoardRepository.withDirectoryDeletion(directory) {
                    OrbitFavorites.withDirectoryDeletion(directory) {
                        val deleted = OrbitFiles.withFolderLock(directory) {
                            OrbitFiles.deleteFolderWithoutLinks(directory)
                        }
                        if (deleted) snapshots.remove(directory.absolutePath)
                        deleted
                    }
                }
            }
        }
    }
    private val cacheKey = directory.absolutePath
    private val mutex = locks.computeIfAbsent(cacheKey) { Mutex() }
    private val journal = File(directory, "soul-versions.json")
    private val document = File(directory, "Soul.md")

    private fun json(version: Version) = JSONObject().put("id", version.id).put("body", version.body)
        .put("reason", version.reason).put("base", version.base).put("state", version.state)
        .put("createdAt", version.createdAt).put("restoredFrom", version.restoredFrom).put("source", version.source)
    private fun version(value: JSONObject) = Version(value.getString("id"), value.getString("body"),
        value.getString("reason"), value.getString("base"), value.getString("state"),
        value.getLong("createdAt"), value.optString("restoredFrom"), value.optString("source", "proposal"))
    private fun atomic(file: File, content: String) {
        check(directory.mkdirs() || directory.isDirectory)
        val temp = File.createTempFile(".soul-", ".tmp", directory)
        try {
            temp.outputStream().use { it.write(content.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }
    private fun store(selected: Version): Snapshot {
        // Keep the existing format so older installations retain the exact current version and
        // interrupted mirror writes remain recoverable, but never carry forward previous bodies.
        snapshots.remove(cacheKey)
        atomic(journal, JSONObject().put("current", selected.id)
            .put("versions", JSONArray(listOf(json(selected)))).toString())
        atomic(document, selected.body)
        return Snapshot(selected)
    }
    private suspend fun read(): Snapshot {
        check(available()) { "This Orbit is being removed or no longer exists" }
        val journalBytes = readBytesOrNull(journal)
        val docBytes = readBytesOrNull(document)
        val jDigest = journalBytes?.let(::sha256)
        val dDigest = docBytes?.let(::sha256)
        if (jDigest != null && dDigest != null) {
            snapshots[cacheKey]?.takeIf {
                java.security.MessageDigest.isEqual(it.journalDigest, jDigest) &&
                    java.security.MessageDigest.isEqual(it.docDigest, dDigest)
            }?.let { return it.snapshot }
        }
        if (journalBytes == null) {
            check(docBytes != null) { "Soul.md is missing; restore it before continuing this Orbit." }
            val initial = Version(UUID.randomUUID().toString(), docBytes.toString(Charsets.UTF_8).ifBlank {
                "You are the user's long-term personal companion."
            }, "", "",
                "approved", System.currentTimeMillis(), source = "import")
            return store(initial)
        }
        val data = JSONObject(journalBytes.toString(Charsets.UTF_8))
        val array = data.getJSONArray("versions")
        val versions = (0 until array.length()).map { version(array.getJSONObject(it)) }
        val selected = versions.single { it.id == data.getString("current") }
        // Drop the retired history (including old pending proposals), preserving current identity.
        if (versions.size > 1) return store(selected)
        // Repair an interrupted mirror write. Only the atomic journal decides which version applies.
        val expectedDocBytes = selected.body.toByteArray(Charsets.UTF_8)
        val effectiveDocDigest = if (docBytes == null || !docBytes.contentEquals(expectedDocBytes)) {
            atomic(document, selected.body)
            sha256(expectedDocBytes)
        } else dDigest!!
        val snapshot = Snapshot(selected)
        snapshots[cacheKey] = CachedSnapshot(jDigest!!, effectiveDocDigest, snapshot)
        return snapshot
    }
    suspend fun seed(body: String) = withContext(Dispatchers.IO) { mutex.withLock {
        check(!journal.exists() && !document.exists()) { "An existing Orbit persona cannot be reseeded" }
        val initial = Version(UUID.randomUUID().toString(), body.ifBlank { "You are the user's long-term personal companion." },
            "", "", "approved", System.currentTimeMillis(), source = "seed")
        store(initial)
    } }
    suspend fun snapshot(): Snapshot = withContext(Dispatchers.IO) { mutex.withLock { read() } }
    suspend fun update(body: String, reason: String, expected: String): Version = withContext(Dispatchers.IO) { mutex.withLock {
        require(body.isNotBlank()) { "body is empty; send the whole new SOUL.md" }
        require(body.length <= MAX_CHARS) { "body has ${body.length} characters; SOUL.md allows at most $MAX_CHARS" }
        require(reason.isNotBlank()) { "reason is required: say in one or two sentences why Soul changes" }
        require(reason.length <= 2000) { "reason has ${reason.length} characters; at most 2000" }
        val old = read()
        check(old.current.id == expected) {
            if (expected.isBlank()) "version is required: call read and pass its version" else "Soul changed since version $expected; call read again and update from the current version"
        }
        if (body == old.current.body) return@withLock old.current
        val version = Version(UUID.randomUUID().toString(), body, reason, expected, "approved", System.currentTimeMillis(),
            source = "update")
        store(version)
        version
    } }
}
