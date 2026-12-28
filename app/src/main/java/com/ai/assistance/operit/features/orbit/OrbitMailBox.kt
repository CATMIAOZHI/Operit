package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import javax.mail.Message
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

/**
 * Gmail and Outlook behind one set of mail actions, both over their HTTPS APIs (port 443), which
 * also work on networks that close the IMAP and SMTP ports: Gmail's API ([OrbitGmailBox]) and
 * Microsoft Graph ([OrbitOutlookBox]). Connections go straight to Google's and Microsoft's servers.
 * A message is named by an opaque id, so the model never has to know which service it is talking to.
 * What both share lives here: limits, addresses, composing a new mail or a reply, and its MIME form.
 */
internal object OrbitMailBox {
    const val MAX_LIST = 50
    /** To, Cc and Bcc of one mail together. */
    const val MAX_RECIPIENTS = 50
    const val MAX_IDS = 50
    const val MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024
    /** At most this much of a text part is kept (decoded). */
    const val MAX_TEXT_BYTES = 512 * 1024
    /** The original quoted under a reply; also what its send card shows. */
    const val QUOTE_CHARS = 1500
    /** Files going out with one mail, together: base64 makes them a third larger, and services take 25 MB. */
    const val MAX_FILES_BYTES = 18L * 1024 * 1024

    private fun gmail(account: OrbitMailAccount) = account.provider == OrbitMailProvider.GMAIL

    /** A session for building and replying to messages; nothing connects through it. */
    fun session(email: String): Session = Session.getInstance(Properties().apply {
        // A reply to all leaves out the account's own address.
        put("mail.alternates", email)
    })

    /** Checks a new sign-in once, so a wrong account never looks connected. */
    suspend fun verify(provider: OrbitMailProvider, email: String, accessToken: String) =
        if (provider == OrbitMailProvider.GMAIL) OrbitGmailBox.verify(email, accessToken)
        else OrbitOutlookBox.verify(email, accessToken)

    val dateFormat get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    suspend fun folders(context: Context, orbitId: String, account: OrbitMailAccount): JSONArray =
        if (gmail(account)) OrbitGmailBox.folders(context, orbitId, account)
        else OrbitOutlookBox.folders(context, orbitId, account)

    /** Newest messages of a folder; [before] continues from a previous page's next_before. */
    suspend fun list(context: Context, orbitId: String, account: OrbitMailAccount, folderName: String?, limit: Int,
        unreadOnly: Boolean, before: String?): JSONObject =
        if (gmail(account)) OrbitGmailBox.list(context, orbitId, account, folderName, limit, unreadOnly, before)
        else OrbitOutlookBox.list(context, orbitId, account, folderName, limit, unreadOnly, before)

    /** Each service's own search words (from:, subject:, has:attachment…), over all mail by default. */
    suspend fun search(context: Context, orbitId: String, account: OrbitMailAccount, query: String, folderName: String?,
        limit: Int, unreadOnly: Boolean, before: String?): JSONObject =
        if (gmail(account)) OrbitGmailBox.search(context, orbitId, account, query, folderName, limit, unreadOnly, before)
        else OrbitOutlookBox.search(context, orbitId, account, query, folderName, limit, unreadOnly, before)

    /** Some text, and whether more of it was left out. */
    class Text(val value: String, val truncated: Boolean)

    /** The plain text, or else the HTML made into text. */
    fun text(plain: Text?, htmlText: Text?): Text {
        plain?.takeIf { it.value.isNotBlank() }?.let { return it }
        // A cut-off plain part that kept only blank lines still says it was cut.
        val plainCut = plain?.truncated == true
        val html = htmlText ?: return Text("", plainCut)
        val doc = Jsoup.parse(html.value)
        doc.select("style,script,head").remove()
        doc.select("br").append("\\n")
        doc.select("p,div,li,tr,h1,h2,h3,h4,h5,h6").prepend("\\n")
        return Text(doc.text().replace("\\n", "\n").replace(Regex("[ \\t]+\n"), "\n").replace(Regex("\n{3,}"), "\n\n").trim(),
            html.truncated)
    }

    /** One message: who, when, its text (a window of it) and its attachments. Reading does not mark it read. */
    suspend fun read(context: Context, orbitId: String, account: OrbitMailAccount, id: String, startChar: Int,
        maxChars: Int): JSONObject =
        if (gmail(account)) OrbitGmailBox.read(context, orbitId, account, id, startChar, maxChars)
        else OrbitOutlookBox.read(context, orbitId, account, id, startChar, maxChars)

    /** Saves attachment [index] of a message into the Orbit's folder (mail/…); returns where. */
    suspend fun saveAttachment(context: Context, orbitId: String, account: OrbitMailAccount, id: String, index: Int): JSONObject =
        if (gmail(account)) OrbitGmailBox.saveAttachment(context, orbitId, account, id, index)
        else OrbitOutlookBox.saveAttachment(context, orbitId, account, id, index)

    /**
     * A new file for an attachment named [rawName], in a folder of its own under the Orbit's mail/,
     * or under [into] (the mail page only opens it, so it is not one of Orbit's files).
     */
    fun attachmentFile(context: Context, orbitId: String, rawName: String, index: Int, into: File? = null): File {
        val name = rawName.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(120)
            .trim('.', ' ').ifEmpty { "attachment-$index" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val folder = "$stamp-${java.util.UUID.randomUUID().toString().take(4)}"
        val dir = if (into != null) File(into, folder)
            else File(OrbitPreferences.getInstance(context).orbitDir(orbitId), "mail/$folder")
        check(dir.mkdirs() || dir.isDirectory) { "Could not make a folder for the attachment" }
        return File(dir, name)
    }

    // ---- changing ----

    /** Marks messages read or unread. */
    suspend fun mark(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>, read: Boolean): Int =
        if (gmail(account)) OrbitGmailBox.mark(context, orbitId, account, ids, read)
        else OrbitOutlookBox.mark(context, orbitId, account, ids, read)

    /** Takes messages out of the inbox into the archive. */
    suspend fun archive(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>): Int =
        if (gmail(account)) OrbitGmailBox.archive(context, orbitId, account, ids)
        else OrbitOutlookBox.archive(context, orbitId, account, ids)

    // ---- writing ----

    /** What the model asked to write; checked before anything connects. */
    class Draft(val to: String?, val cc: String?, val bcc: String?, val subject: String?, val body: String,
        /** The sender asked for, the mailbox's own address or an alias; null when it was not said. */
        val from: String? = null)

    /**
     * A message ready to go, exactly as its send card shows it: the final recipients (one address
     * each), subject and text, and for a reply the original quoted under it and the thread headers.
     */
    class Composed(
        val to: List<String>, val cc: List<String>, val bcc: List<String>, val subject: String, val body: String,
        val quote: String?, val inReplyTo: String?, val references: String?, val answerId: String?,
        val files: List<OrbitMailFile> = emptyList(),
        /** One of the mailbox's aliases as the sender; null for its own address. */
        val from: String? = null,
    ) {
        val recipients: Int get() = to.size + cc.size + bcc.size
    }

    /** One full name@domain address, its display name kept on one line and encoded for mail headers. */
    private fun cleanAddress(address: InternetAddress): InternetAddress {
        val email = address.address.orEmpty()
        require(OrbitMailAuth.isAddress(email)) { "Not a full email address: $email" }
        val name = address.personal?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
        return InternetAddress(email, name, "UTF-8")
    }

    private fun clean(address: InternetAddress): String = shown(cleanAddress(address))

    /**
     * "Name <a@b>", to be read by people and as an address again. A name (or a broken address) holding
     * marks that mean something in a list of addresses is quoted: it must not turn into more of them.
     */
    fun shown(address: InternetAddress): String {
        fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        if (address.isGroup) return address.address
        val email = address.address.orEmpty().let { a -> if (a.any { it in ADDRESS_MARKS || it.isWhitespace() }) quoted(a) else a }
        val name = address.personal?.let { runCatching { javax.mail.internet.MimeUtility.decodeText(it) }.getOrDefault(it) }
            ?.replace(Regex("[\\s\\p{Cntrl}]+"), " ")?.trim()
        if (name.isNullOrEmpty()) return email
        // The marks of a Chinese keyboard too: typed between addresses, they count as commas.
        return (if (name.any { it in ADDRESS_MARKS || it in "@:.[]，；、" }) quoted(name) else name) + " <$email>"
    }

    private const val ADDRESS_MARKS = "()<>,;\\\""

    /** Exactly one address in [text]. */
    fun single(text: String): InternetAddress {
        val parsed = try {
            InternetAddress.parse(text, true)
        } catch (e: javax.mail.internet.AddressException) {
            throw IllegalArgumentException("Not a valid address: $text")
        }
        require(parsed.size == 1) { "Not a single address: $text" }
        return cleanAddress(parsed[0])
    }

    /** Addresses in [text], each a full name@domain address; throws on anything else. */
    fun addressList(text: String?): List<String> {
        val value = text?.trim().orEmpty()
        if (value.isEmpty()) return emptyList()
        val parsed = try {
            InternetAddress.parse(value.replace(';', ','), true)
        } catch (e: javax.mail.internet.AddressException) {
            throw IllegalArgumentException("Not a valid address list: ${e.ref ?: value}")
        }
        return parsed.map(::clean)
    }

    fun checkRecipients(composed: Composed, needsRecipient: Boolean): Composed {
        // Every address, typed or taken from the original, is one full address.
        (composed.to + composed.cc + composed.bcc).forEach(::single)
        require(composed.recipients <= MAX_RECIPIENTS) { "At most $MAX_RECIPIENTS recipients" }
        require(!needsRecipient || composed.recipients > 0) { "Give at least one recipient (to)" }
        return composed
    }

    /** A new message, from the mailbox [account] when it has aliases. */
    fun composeNew(draft: Draft, needsRecipient: Boolean, account: OrbitMailAccount? = null): Composed = checkRecipients(Composed(
        addressList(draft.to), addressList(draft.cc), addressList(draft.bcc), draft.subject.orEmpty(), draft.body,
        null, null, null, null, from = draft.from?.takeUnless { it.equals(account?.email, true) },
    ), needsRecipient)

    fun quoted(body: String, who: String, whenSent: String, english: Boolean, keep: Int = QUOTE_CHARS): String {
        val text = body.take(keep)
        val head = if (english) "On $whenSent, $who wrote:" else "$whenSent，$who 写道："
        return head + "\n" + text.lines().joinToString("\n") { "> $it" }
    }

    /**
     * A reply to message [id]: to its reply address or sender (or everyone with [all]) unless
     * [draft] names the recipients, "Re:" its subject unless one is given, with the original quoted.
     */
    suspend fun composeReply(context: Context, orbitId: String, account: OrbitMailAccount, id: String, all: Boolean,
        draft: Draft, english: Boolean, needsRecipient: Boolean): Composed = checkRecipients(
        if (gmail(account)) OrbitGmailBox.composeReply(context, orbitId, account, id, all, draft, english)
        else OrbitOutlookBox.composeReply(context, orbitId, account, id, all, draft, english),
        needsRecipient,
    )

    /**
     * The reply to [original]: to its reply address or sender (or everyone with [all]) unless
     * [draft] names the recipients, "Re:" its subject unless one is given, with [quote] under it. It goes
     * out from the address [draft] names, or else from the alias [from].
     */
    fun replyTo(account: OrbitMailAccount, original: Message, all: Boolean, draft: Draft, quote: String, id: String, from: String? = null): Composed {
        // reply() works out who to answer (Reply-To, everyone for reply-all, minus this account),
        // "Re:" and the thread headers.
        val reply = original.reply(all) as MimeMessage
        fun own(list: Array<javax.mail.Address>?) = list.orEmpty().filterIsInstance<InternetAddress>()
            .filterNot { account.owns(it.address.orEmpty()) }
            .mapNotNull { runCatching { clean(it) }.getOrNull() }
        return Composed(
            to = addressList(draft.to).ifEmpty { own(reply.getRecipients(Message.RecipientType.TO)) },
            cc = if (draft.cc.isNullOrBlank()) own(reply.getRecipients(Message.RecipientType.CC)) else addressList(draft.cc),
            bcc = addressList(draft.bcc),
            subject = draft.subject?.takeIf { it.isNotBlank() } ?: reply.subject.orEmpty(),
            body = draft.body,
            quote = quote,
            inReplyTo = reply.getHeader("In-Reply-To", null),
            references = reply.getHeader("References", " "),
            answerId = id,
            from = (draft.from ?: from)?.takeUnless { it.equals(account.email, true) },
        )
    }

    /** [onWrite] runs when the message starts going out over a connection. */
    fun mime(session: Session, account: OrbitMailAccount, composed: Composed, onWrite: () -> Unit = {}): MimeMessage =
        object : MimeMessage(session) {
            override fun writeTo(os: java.io.OutputStream, ignoreList: Array<out String>?) {
                onWrite()
                super.writeTo(os, ignoreList)
            }
        }.apply {
            setFrom(InternetAddress(composed.from ?: account.email))
            if (composed.to.isNotEmpty()) setRecipients(Message.RecipientType.TO, composed.to.map(::single).toTypedArray())
            if (composed.cc.isNotEmpty()) setRecipients(Message.RecipientType.CC, composed.cc.map(::single).toTypedArray())
            if (composed.bcc.isNotEmpty()) setRecipients(Message.RecipientType.BCC, composed.bcc.map(::single).toTypedArray())
            setSubject(composed.subject, "UTF-8")
            val text = composed.body + (composed.quote?.let { "\n\n" + it } ?: "")
            if (composed.files.isEmpty()) setText(text, "UTF-8")
            else setContent(MimeMultipart("mixed").apply {
                addBodyPart(MimeBodyPart().apply { setText(text, "UTF-8") })
                composed.files.forEach { addBodyPart(filePart(it)) }
            })
            composed.inReplyTo?.let { setHeader("In-Reply-To", it.replace(Regex("[\\r\\n]+"), " ")) }
            composed.references?.let { setHeader("References", it.replace(Regex("[\\r\\n]+"), " ")) }
            sentDate = Date()
            saveChanges()
        }

    /** [file] as an attachment, always base64: a text file then arrives byte for byte. */
    private fun filePart(file: OrbitMailFile): MimeBodyPart = MimeBodyPart().apply {
        val type = file.type.takeIf { it.matches(Regex("[\\w.+-]{1,60}/[\\w.+-]{1,80}")) && !it.startsWith("multipart/", true) &&
            !it.startsWith("message/", true) } ?: "application/octet-stream"
        dataHandler = javax.activation.DataHandler(object : javax.activation.FileDataSource(file.file) {
            override fun getContentType() = type
        })
        setFileName(file.name.replace(Regex("[\\r\\n]+"), " "))
        disposition = javax.mail.Part.ATTACHMENT
        setHeader("Content-Transfer-Encoding", "base64")
    }

    /** Sends [composed] as it is; the service keeps a copy in its sent folder. */
    suspend fun send(context: Context, orbitId: String, account: OrbitMailAccount, composed: Composed,
        sending: OrbitMailSending = OrbitMailSending()) {
        checkRecipients(composed, needsRecipient = true)
        if (gmail(account)) OrbitGmailBox.send(context, orbitId, account, composed, sending)
        else OrbitOutlookBox.send(context, orbitId, account, composed, sending)
    }

    /** Saves [composed] in the mailbox's Drafts; nothing is sent. */
    suspend fun saveDraft(context: Context, orbitId: String, account: OrbitMailAccount, composed: Composed): JSONObject =
        if (gmail(account)) OrbitGmailBox.saveDraft(context, orbitId, account, composed)
        else OrbitOutlookBox.saveDraft(context, orbitId, account, composed)
}
