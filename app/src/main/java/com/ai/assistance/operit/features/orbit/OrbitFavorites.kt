package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Messages the user kept from an Orbit's chats, like a messaging app's favorites. Each one keeps
 * the words as they were shown, so it still reads the same later, and where it was said, so the
 * search page can open the chat on it. Kept in the Orbit's own folder.
 */
internal object OrbitFavorites {
    const val MAX_KEPT = 2_000
    const val MAX_TEXT = 4_000

    data class Favorite(
        /** The chat and the bubble ("chatId/key"), so one bubble is kept once. */
        val id: String,
        val chatId: String,
        /** When the message was said; the chat opens on it. */
        val timestamp: Long,
        /** "user" or "ai". */
        val sender: String,
        val text: String,
        val savedAt: Long,
    )

    fun idOf(chatId: String, key: String) = "$chatId/$key"

    /** Bumped per Orbit on every change, so that Orbit's lists read again. */
    private val orbitChanges = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** Version stream scoped to a single Orbit so changes in other Orbits do not trigger reloads. */
    fun versionFor(orbitId: String): Flow<Int> =
        orbitChanges.map { it[orbitId] ?: 0 }.distinctUntilChanged()

    fun currentVersion(orbitId: String): Int = orbitChanges.value[orbitId] ?: 0

    private const val FILE_NAME = "favorites.json"
    private const val MAX_CACHE_ENTRY_BYTES = 1024 * 1024
    private const val MAX_CACHE_TOTAL_BYTES = 4 * 1024 * 1024

    private val locks = ConcurrentHashMap<String, Mutex>()
    private class CacheEntry(val digest: ByteArray, val repairVersion: Long, val sizeBytes: Int, val items: List<Favorite>)
    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)
    private var cachedBytes = 0L

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun file(context: Context, orbitId: String) =
        File(OrbitPreferences.getInstance(context).orbitDir(orbitId), FILE_NAME)
    private fun lockFor(file: File) = locks.computeIfAbsent(file.absolutePath) { Mutex() }

    private fun getCached(key: String): CacheEntry? = synchronized(cacheLock) { cache[key] }

    private fun removeCached(key: String) = synchronized(cacheLock) {
        cache.remove(key)?.let { cachedBytes -= it.sizeBytes }
    }

    private fun putCached(key: String, entry: CacheEntry) = synchronized(cacheLock) {
        cache.remove(key)?.let { cachedBytes -= it.sizeBytes }
        if (entry.sizeBytes > MAX_CACHE_ENTRY_BYTES) return@synchronized
        cache[key] = entry
        cachedBytes += entry.sizeBytes
        val it = cache.entries.iterator()
        while (cachedBytes > MAX_CACHE_TOTAL_BYTES && cache.size > 1 && it.hasNext()) {
            val eldest = it.next()
            cachedBytes -= eldest.value.sizeBytes
            it.remove()
        }
    }

    /**
     * Runs [block] while holding the favorites lock for [directory], then drops the cache if the
     * folder was actually deleted. The lock stays so every later read or write shares it.
     */
    suspend fun withDirectoryDeletion(directory: File, block: suspend () -> Boolean): Boolean {
        val target = File(directory, FILE_NAME)
        val key = target.absolutePath
        val mutex = locks.computeIfAbsent(key) { Mutex() }
        return mutex.withLock {
            val deleted = block()
            if (deleted) {
                removeCached(key)
                val orbitId = directory.name
                orbitChanges.update { if (orbitId in it) it - orbitId else it }
            }
            deleted
        }
    }

    /** Newest saved first. */
    suspend fun list(context: Context, orbitId: String): List<Favorite> = withContext(Dispatchers.IO) {
        val f = file(context, orbitId)
        lockFor(f).withLock { read(context, orbitId, f) }
    }

    /** Keeps [items]; ones already kept stay as they were. Returns how many were new. */
    suspend fun add(context: Context, orbitId: String, items: List<Favorite>): Int = withContext(Dispatchers.IO) {
        val f = file(context, orbitId)
        lockFor(f).withLock {
            val current = read(context, orbitId, f)
            val have = current.mapTo(HashSet()) { it.id }
            val fresh = items.filter { it.text.isNotBlank() && have.add(it.id) }
                .map { it.copy(text = it.text.take(MAX_TEXT)) }
            if (fresh.isNotEmpty()) {
                // The oldest saved ones go first once the list is full.
                write(context, orbitId, f, (current + fresh).sortedByDescending { it.savedAt }.take(MAX_KEPT))
            }
            fresh.size
        }
    }

    suspend fun remove(context: Context, orbitId: String, id: String) = withContext(Dispatchers.IO) {
        val f = file(context, orbitId)
        lockFor(f).withLock {
            val current = read(context, orbitId, f)
            val left = current.filterNot { it.id == id }
            if (left.size != current.size) write(context, orbitId, f, left)
        }
    }

    private suspend fun isOrbitAlive(context: Context, orbitId: String): Boolean =
        OrbitPreferences.getInstance(context).current().orbits.any { it.id == orbitId && !it.deleting }

    private suspend fun read(context: Context, orbitId: String, f: File): List<Favorite> {
        val key = f.absolutePath
        if (!f.isFile) {
            removeCached(key)
            return emptyList()
        }
        val repairSnapshot = com.ai.assistance.operit.data.db.MessageTimeRepair.snapshot(context)
        val bytes = runCatching { Files.readAllBytes(f.toPath()) }.getOrNull() ?: return emptyList()
        val cacheable = bytes.size <= MAX_CACHE_ENTRY_BYTES
        val digest = if (cacheable) sha256(bytes) else null
        if (digest != null) {
            val cached = getCached(key)
            if (cached != null && cached.repairVersion == repairSnapshot.version && cached.digest.contentEquals(digest)) {
                return cached.items
            }
        } else {
            removeCached(key)
        }
        val array = runCatching {
            JSONObject(repairSnapshot.fix(String(bytes, Charsets.UTF_8)))
                .optJSONArray("items")
        }.getOrNull() ?: return emptyList()
        val parsed = (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Favorite(
                id = id,
                chatId = o.optString("chat_id"),
                timestamp = o.optLong("timestamp"),
                sender = o.optString("sender"),
                text = o.optString("text"),
                savedAt = o.optLong("saved_at"),
            )
        }.sortedByDescending { it.savedAt }
        if (digest != null && f.isFile && isOrbitAlive(context, orbitId)) {
            putCached(key, CacheEntry(digest, repairSnapshot.version, bytes.size, parsed))
        }
        return parsed
    }

    private suspend fun write(context: Context, orbitId: String, f: File, items: List<Favorite>) {
        check(isOrbitAlive(context, orbitId)) { "This Orbit is being removed or no longer exists" }
        val parent = f.parentFile
        // The Orbit's folder is made with the Orbit; a late write never makes a deleted one again.
        check(parent != null && parent.isDirectory) { "The Orbit's folder is gone" }
        removeCached(f.absolutePath)
        val text = JSONObject().put("items", JSONArray().apply {
            items.forEach {
                put(JSONObject().put("id", it.id).put("chat_id", it.chatId).put("timestamp", it.timestamp)
                    .put("sender", it.sender).put("text", it.text).put("saved_at", it.savedAt))
            }
        }).toString()
        val temporary = File(parent, "${f.name}.tmp")
        try {
            temporary.writeText(text)
            Files.move(temporary.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
        orbitChanges.update { it + (orbitId to ((it[orbitId] ?: 0) + 1)) }
    }
}
