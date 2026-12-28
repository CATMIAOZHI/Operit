package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.OrbitFileTools
import com.ai.assistance.operit.core.tools.OrbitImapTools
import com.ai.assistance.operit.core.tools.OrbitMailTools
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Date
import java.util.UUID

/**
 * Where Orbit's mail tools and the user's mail page meet, the same for Gmail, Outlook and IMAP. What Orbit
 * changes shows on the page at once, mail it found and drafts it wrote open there from the chat, and a mail
 * of its the user allowed goes through the same outbox as the user's own.
 */
internal object OrbitMailDesk {
    const val MAX_SHOW = 5
    private const val MAX_FILES = 10
    private const val MAX_DRAFTS = 50
    const val DRAFT_CHARS = 6_000

    suspend fun box(context: Context, orbitId: String, id: String): OrbitPostbox =
        OrbitMailClient.boxes(context, orbitId).firstOrNull { it.id == id } ?: error("That mailbox is no longer connected")

    /** Orbit marked mail read or unread on the server. */
    suspend fun marked(context: Context, orbitId: String, box: String, ids: List<String>, read: Boolean) =
        OrbitMailStore.of(context, orbitId).markedByOrbit(box, ids, read)

    /** Orbit archived the mails [ids] on the server. */
    suspend fun archived(context: Context, orbitId: String, box: String, ids: List<String>) =
        OrbitMailStore.of(context, orbitId).archivedByOrbit(box(context, orbitId, box), ids)

    /** Whether [chatId] is a chat with the user, where a card can be seen. */
    private suspend fun cardsShow(context: Context, chatId: String?): Boolean =
        OrbitPreferences.getInstance(context).current().orbitForChat(chatId) != null

    /** A card in the chat with mails [ids], each opening on the mail page. */
    suspend fun show(context: Context, orbitId: String, chatId: String?, box: OrbitPostbox, ids: List<String>): JSONObject {
        require(ids.isNotEmpty() && ids.size <= MAX_SHOW) { "show takes 1-$MAX_SHOW mail ids" }
        check(cardsShow(context, chatId)) { "show only works in a chat with the user" }
        val store = OrbitMailStore.of(context, orbitId)
        store.load()
        val held = ids.distinct().associateWith { store.find(box.id, it) }
        val read = OrbitMailClient.items(context, orbitId, box, held.filterValues { it == null }.keys.toList())
        val mails = held.map { (id, item) -> item ?: read[id] ?: error("Mail $id is no longer there; list or search again") }
        return JSONObject().put("shown", mails.size)
            .put("note", "The card is in the chat with sender, subject and time; a tap opens the mail on the mail page. Do not repeat what it shows.")
            .put(OrbitChatCards.KEY, OrbitChatCards.mails(orbitId, box.id, mails))
    }

    // ---- drafts ----

    /** What Orbit wants on a draft: null leaves a part of an existing one as it is, "" empties it. */
    class Change(val to: String?, val cc: String?, val bcc: String?, val subject: String?, val body: String?,
        /** Paths under files/, one per line, to go with it too. */
        val files: String?,
        /** Another address of its mailbox to send it from. */
        val from: String?) {
        companion object {
            private val PARTS = setOf("to", "cc", "bcc", "subject", "body")

            /** From the parameters [a] of a tool, where one left empty counts as not given: what is to be emptied is named in "clear". */
            fun of(a: Map<String, String>): Change {
                val clear = a["clear"].orEmpty().split(',', '，', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                clear.firstOrNull { it !in PARTS }?.let { throw IllegalArgumentException("clear takes ${PARTS.joinToString("/")}, not \"$it\"") }
                fun part(name: String) = a[name] ?: "".takeIf { name in clear }
                return Change(part("to"), part("cc"), part("bcc"), part("subject"), part("body"), a["files"], a["from"])
            }
        }
    }

    /** Puts [composed] among the drafts of the mail page, with a card to open it. */
    suspend fun draft(context: Context, orbitId: String, chatId: String?, box: OrbitPostbox, composed: OrbitMailBox.Composed, files: String?): JSONObject {
        val outbox = OrbitMailOutbox.of(context, orbitId)
        val sources = sources(context, orbitId, files)
        val entry = entryOf(box.id, composed, composed.body, OrbitMailSettings.signature(context, orbitId, box.id))
        return kept(context, orbitId, chatId, outbox.add(entry) { withFiles(outbox, it, sources) })
    }

    /** Changes the draft [id], one of [boxes], the way [change] says. */
    suspend fun redraft(context: Context, orbitId: String, chatId: String?, boxes: List<OrbitPostbox>, id: String, change: Change): JSONObject {
        val outbox = OrbitMailOutbox.of(context, orbitId)
        val sources = sources(context, orbitId, change.files)
        fun people(text: String?, now: String) = text?.let { OrbitMailBox.addressList(it).joinToString(", ") } ?: now
        return kept(context, orbitId, chatId, outbox.revise(id) { old ->
            val web = boxes.first { it.id == mine(old, boxes, id).box }.web
            withFiles(outbox, old.copy(to = people(change.to, old.to), cc = people(change.cc, old.cc), bcc = people(change.bcc, old.bcc),
                subject = change.subject ?: old.subject, body = change.body ?: old.body,
                from = if (web == null || change.from == null) old.from else web.sender(change.from).takeUnless { it.equals(web.email, true) }), sources)
        })
    }

    /** [entry] when it is there and belongs to one of [boxes]. */
    private fun mine(entry: OrbitMailOutbox.Entry?, boxes: List<OrbitPostbox>, id: String): OrbitMailOutbox.Entry =
        entry?.takeIf { one -> boxes.any { it.id == one.box } }
            ?: error("No draft $id here: it was sent or deleted, or belongs to another mailbox. List them with drafts")

    /** What to tell Orbit about [draft], as it is kept now. */
    private suspend fun kept(context: Context, orbitId: String, chatId: String?, draft: OrbitMailOutbox.Entry): JSONObject {
        val seen = cardsShow(context, chatId)
        return JSONObject().put("draft_id", draft.id).put("to", draft.to)
            .apply { if (draft.cc.isNotBlank()) put("cc", draft.cc) }
            .apply { if (draft.bcc.isNotBlank()) put("bcc", draft.bcc) }
            .put("subject", draft.subject)
            .apply { if (draft.files.isNotEmpty()) put("files", JSONArray(draft.files.map { it.name })) }
            .put("note", "Kept on the user's mail page under drafts; nothing was sent. " +
                if (seen) "A card in the chat opens it, where the user can change it and send it. Do not paste the whole text again."
                else "This chat shows no cards: tell whoever asked that the draft is there.")
            .apply { if (seen) put(OrbitChatCards.KEY, OrbitChatCards.mailDraft(orbitId, draft)) }
    }

    /** The files [paths] names, one per line. Only what really lies under files/: a link there may lead to Orbit's other folders. */
    private suspend fun sources(context: Context, orbitId: String, paths: String?): List<File> = withContext(Dispatchers.IO) {
        val root = OrbitPreferences.getInstance(context).orbitDir(orbitId)
        val folder = File(root, "files").canonicalFile
        paths.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().map { path ->
            val file = OrbitFiles.of(context, orbitId).fileFor(OrbitFileTools.shortPath(root, path)).canonicalFile
            require(file.startsWith(folder)) { "Only files under files/ can go with a mail; bring others in with orbit_file import: $path" }
            require(file.isFile) { "No such file: $path" }
            file
        }
    }

    /** [entry] with copies of [sources] added, which stay with the mail. */
    private fun withFiles(outbox: OrbitMailOutbox, entry: OrbitMailOutbox.Entry, sources: List<File>): OrbitMailOutbox.Entry {
        if (sources.isEmpty()) return entry
        require(entry.files.size + entry.bring.size + sources.size <= MAX_FILES) { "At most $MAX_FILES files with one mail" }
        require(entry.files.sumOf { it.file.length() } + sources.sumOf { it.length() } <= OrbitMailBox.MAX_FILES_BYTES) {
            "The files are too large: at most ${OrbitMailBox.MAX_FILES_BYTES / 1024 / 1024} MB together"
        }
        val copies = ArrayList<OrbitMailFile>()
        try {
            sources.forEach { source ->
                val copy = outbox.newFile(entry.id, source.name)
                copies += OrbitMailFile(source.name, typeOf(source.extension), copy)
                source.copyTo(copy)
            }
        } catch (e: Exception) {
            copies.forEach { it.file.parentFile?.deleteRecursively() }
            throw e
        }
        return entry.copy(files = entry.files + copies)
    }

    private fun typeOf(extension: String): String =
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase()) ?: "application/octet-stream"

    /** What is among the drafts and in the outbox of the mail page for [boxes]; with [id] that one, with its text. */
    suspend fun drafts(context: Context, orbitId: String, boxes: List<OrbitPostbox>, id: String?): JSONObject {
        val outbox = OrbitMailOutbox.of(context, orbitId)
        outbox.load()
        fun json(entry: OrbitMailOutbox.Entry) = JSONObject().put("draft_id", entry.id)
            .put("state", when (entry.state) {
                OrbitMailOutbox.State.DRAFT -> "draft"
                OrbitMailOutbox.State.WAITING -> "waiting to be sent"
                OrbitMailOutbox.State.SENDING -> "being sent"
                OrbitMailOutbox.State.FAILED -> "not sent"
                OrbitMailOutbox.State.UNKNOWN -> "unknown whether it was sent"
            })
            .apply { entry.problem?.let { put("problem", listOf(context.getString(it), entry.answer).filter(String::isNotBlank).joinToString(" ")) } }
            .put("from", entry.from ?: boxes.first { it.id == entry.box }.email).put("to", entry.to).put("subject", entry.subject)
            .put("changed", OrbitMailBox.dateFormat.format(Date(entry.changedAt)))
            .apply { if (entry.files.isNotEmpty()) put("files", JSONArray(entry.files.map { it.name })) }
        if (id != null) {
            val entry = mine(outbox.get(id), boxes, id)
            return json(entry).put("cc", entry.cc).put("bcc", entry.bcc).put("body", entry.body.take(DRAFT_CHARS))
                .apply { if (entry.body.length > DRAFT_CHARS) put("more", "The text goes on; it has ${entry.body.length} characters") }
                .apply { entry.signature?.let { put("signature", it) } }
        }
        val all = outbox.entries.value.orEmpty().filter { entry -> boxes.any { it.id == entry.box } }
        return JSONObject().put("drafts", JSONArray().apply { all.take(MAX_DRAFTS).forEach { put(json(it)) } })
            .apply { if (all.size > MAX_DRAFTS) put("more", "Showing the newest $MAX_DRAFTS of ${all.size}") }
    }

    /** [mail] of the mailbox [box] as the outbox keeps it: the text [body] with the [signature] apart, so it can still come off. */
    private fun entryOf(box: String, mail: OrbitMailBox.Composed, body: String, signature: String?, id: String = UUID.randomUUID().toString()) = OrbitMailOutbox.Entry(
        id = id, state = OrbitMailOutbox.State.DRAFT, box = box,
        to = mail.to.joinToString(", "), cc = mail.cc.joinToString(", "), bcc = mail.bcc.joinToString(", "),
        subject = mail.subject, body = body, quote = mail.quote, inReplyTo = mail.inReplyTo, references = mail.references, answerId = mail.answerId,
        from = mail.from, signature = signature,
    )

    // ---- the card that asks before a mail goes out ----

    private val SENDS = setOf(OrbitMailTools.SEND, OrbitImapTools.SEND)

    /** Whether an approval's [action] sends a mail. */
    fun isSend(action: String): Boolean = OrbitConnectorSend.toolOf(action) in SENDS

    /** The mail a card stored in [values], exactly as it showed it; [box] is null when it was disconnected since. */
    private fun mailOf(values: Map<String, String>, box: OrbitPostbox?): OrbitMailBox.Composed {
        fun people(name: String): List<String> {
            val array = values[name]?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
            return (0 until array.length()).map { array.getString(it) }
        }
        return OrbitMailBox.Composed(
            to = people("to"), cc = people("cc"), bcc = people("bcc"), subject = values["subject"].orEmpty(),
            body = OrbitMailSettings.signed(values["body"].orEmpty(), values["signature"]),
            quote = values["quote"], inReplyTo = values["in_reply_to"], references = values["references"], answerId = values["answer_id"],
            // When the alias was removed since, it stays named here, and nothing goes out from another address.
            from = values["from"]?.trim()?.takeUnless { it.isEmpty() || box?.web == null || it.equals(box.email, true) },
        )
    }

    /** The mail a card stored in [values], as it goes out and as the outbox keeps it. */
    private suspend fun cardOf(context: Context, orbitId: String, values: Map<String, String>, id: String = UUID.randomUUID().toString()):
        Pair<OrbitMailBox.Composed, OrbitMailOutbox.Entry> {
        val box = values["account_id"] ?: error("The card is incomplete")
        val mail = mailOf(values, OrbitMailClient.boxes(context, orbitId).firstOrNull { it.id == box })
        return mail to entryOf(box, mail, values["body"].orEmpty(), values["signature"], id)
    }

    /**
     * Sends the mail of a card the user allowed, once, with [send]. What came of it is said in the user's words:
     * they read it on the card, and Orbit in the note that follows.
     */
    suspend fun sendAllowed(context: Context, orbitId: String, tool: String, parameters: List<ToolParameter>,
        send: suspend (OrbitPostbox, OrbitMailBox.Composed, OrbitMailSending) -> Unit): ToolResult = try {
        val (mail, entry) = cardOf(context, orbitId, parameters.associate { it.name to it.value })
        val outcome = OrbitMailOutbox.of(context, orbitId).sendAllowed(entry) { box, sending -> send(box, mail, sending) }
        if (outcome.state == null) ToolResult(tool, true, StringResultData(context.getString(R.string.orbit_mail_card_sent, (mail.to + mail.cc + mail.bcc).joinToString(", "))))
        else {
            val why = listOf(context.getString(outcome.problem ?: R.string.orbit_mail_err_other), outcome.answer.take(300)).filter { it.isNotBlank() }.joinToString("\n")
            ToolResult(tool, false, StringResultData(""), error = context.getString(
                if (outcome.state == OrbitMailOutbox.State.UNKNOWN) R.string.orbit_mail_card_unknown else R.string.orbit_mail_card_failed, why))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ToolResult(tool, false, StringResultData(""), error = context.getString(R.string.orbit_mail_card_not_sent, e.message ?: e.javaClass.simpleName))
    }

    /** The id of the draft made of the card [approval], always the same one. */
    fun cardDraft(orbitId: String, approval: OrbitApprovals.Approval): String =
        UUID.nameUUIDFromBytes("$orbitId/${approval.id}/${approval.createdAt}".toByteArray()).toString()

    /**
     * Makes the mail of the card [approval] the draft [cardDraft] on the mail page, for [OrbitApprovals.takeOver].
     * One that is there already stays as it is.
     */
    suspend fun keepCard(context: Context, orbitId: String, approval: OrbitApprovals.Approval) {
        val params = JSONObject(approval.action).optJSONArray("params") ?: JSONArray()
        val values = (0 until params.length()).associate { i -> params.getJSONObject(i).let { it.optString("name") to it.optString("value") } }
        OrbitMailOutbox.of(context, orbitId).add(cardOf(context, orbitId, values, cardDraft(orbitId, approval)).second)
    }
}
