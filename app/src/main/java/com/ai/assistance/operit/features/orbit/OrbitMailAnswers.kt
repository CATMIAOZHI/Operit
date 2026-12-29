package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/**
 * What a model wrote about the user's mail, so that looking at it again does not pay for it again. Kept encrypted and
 * outside backups, as the mail itself is ([OrbitMailStore]); the oldest make way for new ones.
 * [boxes] are the mailboxes connected now, or null when that cannot be told.
 */
internal class OrbitMailAnswers(private val file: () -> OrbitSecretFile, private val boxes: suspend () -> Set<String>?) {
    private class Kept(val box: String, val text: String)

    private val lock = Mutex()
    private var loaded = false
    /** Oldest first. */
    private val kept = LinkedHashMap<String, Kept>()
    /** Mailboxes disconnected while the app runs: an answer still on its way is not kept for them. */
    private val removed = HashSet<String>()
    private var closed = false

    suspend fun find(mail: OrbitMailContent, ask: OrbitMailAssist.Ask, english: Boolean): String? {
        val key = key(mail, ask, english)
        return lock.withLock { load(); kept[key]?.text }
    }

    /** Keeps [text], in place of an earlier answer. */
    suspend fun keep(mail: OrbitMailContent, ask: OrbitMailAssist.Ask, english: Boolean, text: String) {
        // It would push out all others.
        if (text.length > MAX_CHARS) return
        val key = key(mail, ask, english)
        lock.withLock {
            load()
            if (closed || mail.box in removed) return
            kept.remove(key)
            kept[key] = Kept(mail.box, text)
            var chars = kept.values.sumOf { it.text.length }
            val oldest = kept.values.iterator()
            while (kept.size > MAX_KEPT || chars > MAX_CHARS) {
                chars -= oldest.next().text.length
                oldest.remove()
            }
            trySave()
        }
    }

    /** The mailbox was disconnected: nothing said about its mail stays. */
    suspend fun forgetBox(box: String): Unit = lock.withLock {
        removed += box
        load()
        if (kept.values.removeAll { it.box == box }) trySave()
    }

    /** The Orbit is being deleted: nothing more is written, and a write under way is waited for. */
    suspend fun close() = lock.withLock { closed = true }

    /** Reads what an earlier session kept, once. */
    private suspend fun load() {
        if (loaded) return
        val read = withContext(Dispatchers.IO) {
            try {
                file().read()?.let(::parse).orEmpty()
            } catch (e: Exception) {
                // It can be asked again: a broken file is thrown away.
                AppLogger.w(TAG, "Could not read the kept answers: ${e.javaClass.simpleName}")
                runCatching { file().delete() }
                emptyList()
            }
        }
        val connected = if (read.isEmpty()) null else try {
            boxes()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        read.forEach { (key, one) -> if (connected == null || one.box in connected) kept[key] = one }
        loaded = true
        // A mailbox disconnected just before the app closed: what was said about its mail leaves the file too.
        if (kept.size < read.size) trySave()
    }

    private suspend fun trySave() = withContext(Dispatchers.IO) {
        try {
            save()
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not write the kept answers: ${e.javaClass.simpleName}")
        }
    }

    private fun save() {
        if (closed) return
        if (kept.isEmpty()) return file().delete()
        val array = JSONArray()
        kept.forEach { (key, one) -> array.put(JSONObject().put("key", key).put("box", one.box).put("text", one.text)) }
        file().write(JSONObject().put("v", 1).put("answers", array).toString())
    }

    private fun parse(text: String): List<Pair<String, Kept>> {
        val array = JSONObject(text).optJSONArray("answers") ?: return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }.map { it.getString("key") to Kept(it.getString("box"), it.getString("text")) }
    }

    companion object {
        private const val TAG = "OrbitMailAnswers"
        const val STORE = "mailanswers"
        const val MAX_KEPT = 200
        const val MAX_CHARS = 400_000
        /** [MAX_CHARS] fit, however they are written down. */
        const val MAX_BYTES = 4_000_000

        /**
         * By what the model reads of the mail, not by its id: an IMAP mail gets another id in another folder, and an
         * id may come to stand for another mail.
         */
        private fun key(mail: OrbitMailContent, ask: OrbitMailAssist.Ask, english: Boolean): String {
            val digest = MessageDigest.getInstance("SHA-256")
            listOf(
                mail.box, ask.name, if (english) "en" else "zh", mail.from, mail.to, mail.date.toString(), mail.subject,
                mail.attachments.joinToString("\n") { it.name }, OrbitMailAssist.bodyOf(mail), OrbitMailAssist.isCut(mail).toString(),
            ).forEach {
                val bytes = it.toByteArray()
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                digest.update(bytes)
            }
            return Base64.getEncoder().encodeToString(digest.digest())
        }
    }
}
