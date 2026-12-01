package com.ai.assistance.operit.core.chat

import android.content.Context
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the developer view shows beyond the stored chat, kept only while Orbit's developer mode is
 * on: the request bodies exactly as they went to the model (after cards, tool roles, metadata and
 * plugins changed them), and the events a chat never shows: retries, local tool-call repairs and
 * compaction inside a turn. Kept in the cache folder, a few per chat, with a size cap.
 */
object OrbitDevRecorder {
    private const val TAG = "OrbitDevRecorder"
    private const val DIR = "orbit_dev"
    private const val EVENTS = "events.jsonl"
    /**
     * One line per request built ("B") and per exchange that really went on the network ("S"),
     * kept apart from the bodies so a turn's counts stay whole.
     */
    private const val SENT = "sent.log"
    private const val KEEP_PER_CHAT = 6
    private const val MAX_TOTAL_BYTES = 120L * 1024 * 1024
    private const val MAX_CHAT_DIRS = 80
    private const val MAX_EVENTS = 200
    private const val MAX_EVENTS_BYTES = 256L * 1024
    private const val MAX_EVENT_TEXT = 6000
    private const val MAX_SENT_LINES = 400
    private const val MAX_SENT_BYTES = 16L * 1024
    /** Bodies waiting to be read and kept; beyond this a burst (many subagents) skips the body. */
    private const val MAX_PENDING = 4
    /**
     * The bytes those waiting bodies may hold together. A body is written to disk as it is, so it
     * costs no copy, but one waiting keeps its request's bytes alive after the request is done.
     */
    private const val MAX_PENDING_BYTES = 32L * 1024 * 1024
    /** Strings this long that are only base64 are images or files: the viewer shows their size. */
    private const val DATA_MIN_LENGTH = 4096

    const val KIND_SEND = "send"
    const val KIND_TOOL = "tool"
    const val EVENT_RETRY = "retry"
    const val EVENT_REPAIR = "repair"
    const val EVENT_COMPACT = "compact"
    /** How a request ended (done, stopped or failed and why) and where its time went. */
    const val EVENT_RESULT = "result"
    /** A result's text starts with this and one of the RESULT_ states on its own line. */
    const val RESULT_PREFIX = "status:"
    const val RESULT_OK = "ok"
    const val RESULT_FAILED = "failed"
    const val RESULT_CANCELLED = "cancelled"

    /** A result's state (null when it has none) and the log text after it. */
    fun resultParts(text: String): Pair<String?, String> =
        if (text.startsWith(RESULT_PREFIX)) {
            text.substringBefore('\n').removePrefix(RESULT_PREFIX).trim() to text.substringAfter('\n', "")
        } else {
            null to text
        }

    /** One request kept for a chat; [file] holds its body. */
    data class Request(val file: File, val at: Long, val kind: String, val bytes: Long)

    /** One event in a chat that its messages do not show. */
    data class Event(val at: Long, val kind: String, val text: String)

    /** A request built ([sent] false) or an exchange that really went out ([sent] true). */
    data class Mark(val at: Long, val sent: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val seq = AtomicLong()
    private val pending = AtomicInteger()
    private val pendingBytes = AtomicLong()
    private val revision = MutableStateFlow(0L)

    /** Bumped after each write, so an open viewer reads again. */
    val changes: StateFlow<Long> = revision.asStateFlow()

    private fun app(): Context? = try {
        OperitApplication.instance
    } catch (e: Exception) {
        null
    }

    private fun enabled(context: Context): Boolean =
        OrbitPreferences.getInstance(context).snapshot.developerMode

    /**
     * The developer option is Orbit's: only its chats (and their task and subagent chats) are kept;
     * an ordinary chat of the main app never is. Read only, walking up the parent chats once per
     * chat: an answer is kept, a "no" only for a minute since a chat can still be given to Orbit.
     */
    private suspend fun isOrbitChat(context: Context, chatId: String): Boolean {
        known(context, chatId)?.let { return it }
        val settings = OrbitPreferences.getInstance(context).snapshot
        val chats = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatDao()
        var cursor: String? = chatId
        var found = false
        for (step in 0 until 8) {
            val id = cursor ?: break
            if (settings.ownerForChat(id) != null || id in settings.chatOwners) { found = true; break }
            cursor = chats.getChatById(id)?.parentChatId
        }
        if (ownership.size > MAX_OWNERSHIP) ownership.clear()
        ownership[chatId] = found to System.currentTimeMillis()
        return found
    }

    /** Whether [chatId] is Orbit's, when that is known without reading the database. */
    private fun known(context: Context, chatId: String): Boolean? {
        val settings = OrbitPreferences.getInstance(context).snapshot
        if (settings.ownerForChat(chatId) != null || chatId in settings.chatOwners) return true
        val (orbit, at) = ownership[chatId] ?: return null
        return orbit.takeIf { it || System.currentTimeMillis() - at < NOT_ORBIT_TTL_MS }
    }

    private val ownership = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private const val MAX_OWNERSHIP = 512
    private const val NOT_ORBIT_TTL_MS = 60_000L

    private val unsafe = Regex("[^A-Za-z0-9_-]")

    private fun chatDir(context: Context, chatId: String): File =
        File(File(context.cacheDir, DIR), chatId.replace(unsafe, "_").take(64) + "_" +
            Integer.toHexString(chatId.hashCode()))

    /**
     * Keeps [body], the request just built for [chatId]. Read and written in the background; the
     * request is not held up. [label] names the provider and model it went to. Bodies are read one
     * at a time; when many arrive at once the extra bodies are skipped, their count still noted.
     * [keepBody] false is a retry sending the same body again: nothing new is built, nothing kept
     * (the network side counts the send itself, see [sent]).
     */
    fun request(chatId: String?, kind: String, label: String, body: okhttp3.RequestBody, keepBody: Boolean = true) {
        if (!keepBody) return
        val id = chatId?.takeIf { it.isNotBlank() } ?: return
        val context = app() ?: return
        if (!enabled(context)) return
        // An ordinary chat already known as such never takes one of the few body slots.
        if (known(context, id) == false) return
        val at = System.currentTimeMillis()
        // An unknown length counts as the whole budget: such a body is kept only when none waits.
        val size = body.contentLength().takeIf { it >= 0 } ?: MAX_PENDING_BYTES
        val countFits = pending.incrementAndGet() <= MAX_PENDING
        val bytesAfter = if (countFits) pendingBytes.addAndGet(size) else -1L
        // A body alone is always kept, however large; beside others only within the budget.
        val queued = countFits && (bytesAfter <= MAX_PENDING_BYTES || bytesAfter == size)
        if (!queued) {
            pending.decrementAndGet()
            if (countFits) pendingBytes.addAndGet(-size)
        }
        // Only a queued body is held by the work below; a skipped one is let go right away.
        val bodyToKeep = body.takeIf { queued }
        scope.launch {
            try {
                if (!isOrbitChat(context, id)) return@launch
                mutex.withLock {
                    val root = File(context.cacheDir, DIR)
                    val dir = chatDir(context, id).apply { mkdirs() }
                    noteMark(File(dir, SENT), at, "B", kind)
                    if (bodyToKeep != null) {
                        writeRecord(File(dir, "req_${at}_${seq.incrementAndGet()}_$kind.json"), bodyToKeep) { bytes ->
                            JSONObject().put("at", at).put("kind", kind).put("label", label).put("chatId", id)
                                .put("bytes", bytes)
                        }
                        trimChat(dir)
                    }
                    trimAll(root)
                }
                revision.value += 1
            } catch (e: Exception) {
                AppLogger.w(TAG, "Could not keep the request for the developer view", e)
            } finally {
                if (queued) {
                    pending.decrementAndGet()
                    pendingBytes.addAndGet(-size)
                }
            }
        }
    }

    /**
     * Writes [body]'s record to [file]: [header] (given the body's length) with the body under
     * "body". A JSON body is copied from its bytes straight to disk, its images and files cut to a
     * size note on the way ([writeOmittingData]); it is never held as text. Any other body is
     * small and kept as text.
     */
    private fun writeRecord(file: File, body: okhttp3.RequestBody, header: (bytes: Long) -> JSONObject) {
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            // The provider's own bytes when it built them (the usual case): read, never copied.
            val bytes = (body as? com.ai.assistance.operit.api.chat.llmprovider.JsonBytesRequestBody)?.bytes
                ?: okio.Buffer().also { body.writeTo(it) }.readByteArray()
            java.io.FileOutputStream(temp).use { out ->
                if (body.contentType()?.subtype?.equals("json", ignoreCase = true) == true) {
                    val prefix = header(bytes.size.toLong()).toString().removeSuffix("}")
                    out.write((prefix + if (prefix.endsWith("{")) "\"body\":" else ",\"body\":").toByteArray(Charsets.UTF_8))
                    writeOmittingData(bytes, out)
                    out.write('}'.code)
                } else {
                    val raw = String(bytes, Charsets.UTF_8)
                    out.write(header(bytes.size.toLong()).put("body", raw).toString().toByteArray(Charsets.UTF_8))
                }
            }
            if (!temp.renameTo(file)) throw java.io.IOException("Could not keep ${file.name}")
        } finally {
            temp.delete()
        }
    }

    /**
     * Copies the JSON [bytes] to [out], each string that is only base64 (an image or file, see
     * [dataLabel]) written as its size note instead. Strings are found by their quotes, so the
     * rest is copied in runs straight from [bytes].
     */
    internal fun writeOmittingData(bytes: ByteArray, out: java.io.OutputStream) {
        val quote = '"'.code.toByte()
        val backslash = '\\'.code.toByte()
        var copied = 0
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] != quote) {
                i++
                continue
            }
            val start = i + 1
            var end = start
            var escapes = 0
            while (end < bytes.size && bytes[end] != quote) {
                if (bytes[end] == backslash) {
                    end += 2
                    escapes++
                } else {
                    end++
                }
            }
            if (end >= bytes.size) break
            // Only values: a key (a colon after it) is kept as it is, so no two keys become one.
            var next = end + 1
            while (next < bytes.size && bytes[next].toInt().toChar().let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) next++
            val isKey = next < bytes.size && bytes[next] == ':'.code.toByte()
            val label = if (!isKey && end - start - escapes >= DATA_MIN_LENGTH) dataLabel(bytes, start, end) else null
            if (label != null) {
                out.write(bytes, copied, start - copied)
                out.write(JSONObject.quote(label).let { it.substring(1, it.length - 1) }.toByteArray(Charsets.UTF_8))
                copied = end
            }
            i = end + 1
        }
        out.write(bytes, copied, bytes.size - copied)
    }

    /**
     * The size note for the JSON string body in [bytes] from [start] until [end] when it is only
     * base64, optionally as a data URL; null for any other text. A slash may come escaped ("\/").
     */
    private fun dataLabel(bytes: ByteArray, start: Int, end: Int): String? {
        val prefix = "data:".toByteArray()
        val marker = ";base64,".toByteArray()
        fun matchesAt(at: Int, what: ByteArray) =
            at + what.size <= end && what.indices.all { bytes[at + it] == what[it] }
        var type: String? = null
        var payload = start
        if (matchesAt(start, prefix)) {
            // The marker's place counted in characters, as the text reads (an escaped slash is one).
            var comma = -1
            var commaIndex = -1
            var scan = start
            var index = 0
            while (scan < end && index <= 200) {
                if (matchesAt(scan, marker)) {
                    comma = scan
                    commaIndex = index
                    break
                }
                scan += if (bytes[scan] == '\\'.code.toByte()) 2 else 1
                index++
            }
            if (commaIndex >= 6) {
                type = String(bytes, start + 5, comma - start - 5, Charsets.UTF_8).replace("\\/", "/")
                payload = comma + marker.size
            }
        }
        // The first 1024 characters say whether it is base64, as before.
        var at = payload
        var seen = 0
        while (at < end && seen < 1024) {
            val c = bytes[at].toInt().toChar()
            when {
                c == '\\' -> if (at + 1 < end && bytes[at + 1] == '/'.code.toByte()) at += 2 else return null
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '=' || c == '_' || c == '-' -> at++
                else -> return null
            }
            seen++
        }
        if (seen == 0) return null
        // The payload's own length as text: an escaped slash is one character.
        var length = 0L
        at = payload
        while (at < end) {
            at += if (bytes[at] == '\\'.code.toByte()) 2 else 1
            length++
        }
        val kb = length * 3 / 4 / 1024
        return "[base64 omitted: ${type ?: "data"}, ~$kb KB]"
    }

    /** Notes that a request of [chatId] really went on the network (an HTTP exchange started). */
    fun sent(chatId: String?, kind: String) {
        val id = chatId?.takeIf { it.isNotBlank() } ?: return
        val context = app() ?: return
        if (!enabled(context)) return
        val at = System.currentTimeMillis()
        scope.launch {
            try {
                if (!isOrbitChat(context, id)) return@launch
                mutex.withLock { noteMark(File(chatDir(context, id).apply { mkdirs() }, SENT), at, "S", kind) }
                revision.value += 1
            } catch (e: Exception) {
                AppLogger.w(TAG, "Could not count the request for the developer view", e)
            }
        }
    }

    private fun noteMark(file: File, at: Long, mark: String, kind: String) {
        file.appendText("$at $mark $kind\n", Charsets.UTF_8)
        if (file.length() > MAX_SENT_BYTES) {
            val kept = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.takeLast(MAX_SENT_LINES)
            file.writeText(kept.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        }
    }

    /** Notes an event in [chatId] that its messages do not show. */
    fun event(chatId: String?, kind: String, text: String) {
        val id = chatId?.takeIf { it.isNotBlank() } ?: return
        val context = app() ?: return
        if (!enabled(context)) return
        val line = JSONObject().put("at", System.currentTimeMillis()).put("kind", kind)
            .put("text", text.take(MAX_EVENT_TEXT)).toString()
        scope.launch {
            try {
                if (!isOrbitChat(context, id)) return@launch
                mutex.withLock {
                    val root = File(context.cacheDir, DIR)
                    val file = File(chatDir(context, id).apply { mkdirs() }, EVENTS)
                    file.appendText(line + "\n", Charsets.UTF_8)
                    if (file.length() > MAX_EVENTS_BYTES) {
                        // The newest lines that fit in three quarters of the budget, at most MAX_EVENTS.
                        val lines = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.takeLast(MAX_EVENTS)
                        var size = 0L
                        val kept = lines.asReversed().takeWhile {
                            size += it.toByteArray(Charsets.UTF_8).size + 1
                            size <= MAX_EVENTS_BYTES * 3 / 4
                        }.asReversed()
                        file.writeText(kept.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
                    }
                    trimAll(root)
                }
                revision.value += 1
            } catch (e: Exception) {
                AppLogger.w(TAG, "Could not note the event for the developer view", e)
            }
        }
    }

    /** The requests kept for [chatId], newest first. */
    suspend fun requests(context: Context, chatId: String): List<Request> = withContext(Dispatchers.IO) {
        val files = chatDir(context, chatId).listFiles { f -> f.name.startsWith("req_") && f.name.endsWith(".json") }
            ?: return@withContext emptyList()
        files.mapNotNull { f ->
            val parts = f.name.removeSuffix(".json").split('_')
            val at = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            Request(f, at, parts.getOrNull(3) ?: KIND_SEND, f.length())
        }.sortedWith(compareByDescending<Request> { it.at }.thenByDescending { it.file.name })
    }

    /** The record of [request]: its time, kind, label and the body as sent (data cut short). */
    suspend fun read(request: Request): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(request.file.readText(Charsets.UTF_8))
    }

    /** Copies everything kept for [chatId] (requests, events, counts) into [into], for an export. */
    suspend fun copyTo(context: Context, chatId: String, into: java.util.zip.ZipOutputStream, folder: String) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                chatDir(context, chatId).listFiles()?.sortedBy { it.name }?.forEach { file ->
                    if (file.name.endsWith(".tmp")) return@forEach
                    into.putNextEntry(java.util.zip.ZipEntry("$folder/${file.name}"))
                    file.inputStream().use { it.copyTo(into) }
                    into.closeEntry()
                }
            }
        }

    /** The requests of [chatId] built and really sent (the latest few hundred), bodies kept or not. */
    suspend fun marks(context: Context, chatId: String): List<Mark> = withContext(Dispatchers.IO) {
        val file = File(chatDir(context, chatId), SENT)
        if (!file.exists()) return@withContext emptyList()
        mutex.withLock { file.readLines(Charsets.UTF_8) }.mapNotNull { line ->
            val parts = line.split(' ')
            val at = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            when (parts.getOrNull(1)) {
                "B" -> Mark(at, sent = false)
                "S" -> Mark(at, sent = true)
                else -> null
            }
        }
    }

    /** The events kept for [chatId], newest first. */
    suspend fun events(context: Context, chatId: String): List<Event> = withContext(Dispatchers.IO) {
        val file = File(chatDir(context, chatId), EVENTS)
        if (!file.exists()) return@withContext emptyList()
        mutex.withLock { file.readLines(Charsets.UTF_8) }.asReversed().mapNotNull { line ->
            runCatching {
                val json = JSONObject(line)
                Event(json.getLong("at"), json.getString("kind"), json.optString("text"))
            }.getOrNull()
        }
    }

    private fun trimChat(dir: File) {
        // A record left half written by a crash is let go here.
        dir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
        val requests = dir.listFiles { f -> f.name.startsWith("req_") && f.name.endsWith(".json") }
            ?.sortedByDescending { it.name } ?: return
        requests.drop(KEEP_PER_CHAT).forEach { it.delete() }
    }

    /**
     * Under the size cap and the chat count, the oldest going first. Event and count logs count
     * toward the cap; they are bounded per chat, so dropping old bodies brings the total down.
     */
    private fun trimAll(root: File) {
        val dirs = root.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        dirs.drop(MAX_CHAT_DIRS).forEach { it.deleteRecursively() }
        val files = dirs.take(MAX_CHAT_DIRS).flatMap { it.listFiles()?.toList().orEmpty() }
        val requests = files.filter { it.name.startsWith("req_") }
            .sortedBy { it.name.split('_').getOrNull(1)?.toLongOrNull() ?: 0L }
        var total = files.sumOf { it.length() }
        for (file in requests) {
            if (total <= MAX_TOTAL_BYTES) break
            total -= file.length()
            file.delete()
        }
    }

}
