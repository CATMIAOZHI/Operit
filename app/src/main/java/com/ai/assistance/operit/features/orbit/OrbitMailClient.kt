package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Date
import javax.mail.Message
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

/**
 * The mail page's one way to every connected mailbox (Gmail, Outlook, IMAP), over the same boxes
 * Orbit's mail tools use. Answers are typed for the app; nothing here goes to a model.
 */
internal object OrbitMailClient {
    /** Pictures inside a mail: each one, and all of one mail. */
    const val MAX_PICTURE = 5 * 1024 * 1024
    private const val MAX_PICTURES = 20 * 1024 * 1024
    /** How much of the original goes under a reply, and along with a forwarded mail. */
    private const val REPLY_QUOTE = 20_000
    private const val FORWARD_QUOTE = 100_000

    private fun box(account: OrbitMailAccount) =
        OrbitPostbox(account.id, account.email, account.provider.label, account.needsSignIn, web = account)

    private fun box(account: OrbitServiceAccount): OrbitPostbox {
        val email = account.config["email"].orEmpty().ifEmpty { account.label }
        val host = account.config["imap_host"].orEmpty()
        val service = when (OrbitImapBox.PRESETS.firstOrNull { it.imapHost.equals(host, true) }?.id) {
            "qq" -> "QQ"
            "163" -> "163"
            "icloud" -> "iCloud"
            else -> account.subtitle.ifEmpty { host }
        }
        return OrbitPostbox(account.id, email, service, account.needsSignIn, imap = account)
    }

    suspend fun boxes(context: Context, orbitId: String): List<OrbitPostbox> =
        OrbitMailAccounts.list(context, orbitId).map(::box) +
            OrbitServiceAccounts.list(context, orbitId, OrbitImapBox.CONNECTOR_ID).map(::box)

    /** The mailboxes as last read, or null when they have to be read again. */
    fun cachedBoxes(orbitId: String): List<OrbitPostbox>? {
        val web = OrbitMailAccounts.cached(orbitId) ?: return null
        val imap = OrbitServiceAccounts.cached(orbitId, OrbitImapBox.CONNECTOR_ID) ?: return null
        return web.map(::box) + imap.map(::box)
    }

    /** Off the caller's thread: an answer can be many megabytes to take apart. */
    private suspend fun <T> OrbitPostbox.on(gmail: suspend (OrbitMailAccount) -> T, outlook: suspend (OrbitMailAccount) -> T,
        imap: suspend (OrbitServiceAccount) -> T): T = withContext(Dispatchers.IO) {
        val web = web
        if (web == null) imap(checkNotNull(this@on.imap))
        else if (web.provider == OrbitMailProvider.GMAIL) gmail(web) else outlook(web)
    }

    /** Folders in the order people look for them: the known ones, then the user's own by name. */
    suspend fun folders(context: Context, orbitId: String, box: OrbitPostbox): List<OrbitMailFolder> = box.on(
        { OrbitGmailBox.mailFolders(context, orbitId, it) },
        { OrbitOutlookBox.mailFolders(context, orbitId, it) },
        { OrbitImapBox.mailFolders(context, orbitId, it) },
    ).sortedWith(compareBy({ f -> OrbitMailRoles.order.indexOf(f.role).let { if (it < 0) OrbitMailRoles.order.size else it } }, { it.name.lowercase() }))

    /** [known]: mail already held, which need not all be read again. Gmail and Outlook take a role for a folder's name as it is. */
    suspend fun page(context: Context, orbitId: String, box: OrbitPostbox, place: OrbitMailStore.Place, before: String?,
        known: Map<String, OrbitMailItem>): OrbitMailList = box.on(
        { OrbitGmailBox.mailPage(context, orbitId, it, place.folder, place.query, before, known) },
        { OrbitOutlookBox.mailPage(context, orbitId, it, place.folder, place.query, before) },
        { OrbitImapBox.mailPage(context, orbitId, it, place, before) },
    )

    /** The beginning of each mail's text where a list does not bring it (IMAP). */
    suspend fun previews(context: Context, orbitId: String, box: OrbitPostbox, ids: List<String>): Map<String, String> =
        box.imap?.let { OrbitImapBox.mailPreviews(context, orbitId, it, ids) }.orEmpty()

    /** The mails [ids] as a list shows them, by id, without reading their text; those that are gone are left out. */
    suspend fun items(context: Context, orbitId: String, box: OrbitPostbox, ids: List<String>): Map<String, OrbitMailItem> =
        if (ids.isEmpty()) emptyMap() else box.on(
            { OrbitGmailBox.mailItems(context, orbitId, it, ids) },
            { OrbitOutlookBox.mailItems(context, orbitId, it, ids) },
            { OrbitImapBox.mailItems(context, orbitId, it, ids) },
        )

    suspend fun open(context: Context, orbitId: String, box: OrbitPostbox, id: String): OrbitMailContent = box.on(
        { OrbitGmailBox.mailOpen(context, orbitId, it, id) },
        { OrbitOutlookBox.mailOpen(context, orbitId, it, id) },
        { OrbitImapBox.mailOpen(context, orbitId, it, id) },
    )

    suspend fun pictures(context: Context, orbitId: String, box: OrbitPostbox, id: String, cids: Set<String>): Map<String, OrbitMailPicture> = box.on(
        { OrbitGmailBox.mailPictures(context, orbitId, it, id, cids, MAX_PICTURE, MAX_PICTURES) },
        { OrbitOutlookBox.mailPictures(context, orbitId, it, id, cids, MAX_PICTURE, MAX_PICTURES) },
        { OrbitImapBox.mailPictures(context, orbitId, it, id, cids, MAX_PICTURE, MAX_PICTURES) },
    )

    /** Whether the mail is junk now ([OrbitMailContent.junk]), without reading it again. */
    suspend fun junk(context: Context, orbitId: String, box: OrbitPostbox, id: String): Boolean = box.on(
        { OrbitGmailBox.mailJunk(context, orbitId, it, id) },
        { OrbitOutlookBox.mailJunk(context, orbitId, it, id) },
        { OrbitImapBox.mailJunk(context, orbitId, it, id) },
    )

    /** Downloads an attachment into a folder of its own under [into]. */
    suspend fun attachment(context: Context, orbitId: String, box: OrbitPostbox, id: String, index: Int, into: File): File = File(box.on(
        { OrbitGmailBox.saveAttachment(context, orbitId, it, id, index, into) },
        { OrbitOutlookBox.saveAttachment(context, orbitId, it, id, index, into) },
        { OrbitImapBox.saveAttachment(context, orbitId, it, id, index, into) },
    ).getString("path"))

    /** Returns those that failed, and why; throws when nothing is known of any (Gmail and IMAP take the list as one). */
    suspend fun mark(context: Context, orbitId: String, box: OrbitPostbox, ids: List<String>, read: Boolean): Map<String, Exception> = box.on(
        { OrbitGmailBox.mark(context, orbitId, it, ids, read); emptyMap() },
        { OrbitOutlookBox.mailMark(context, orbitId, it, ids, read) },
        { OrbitImapBox.mark(context, orbitId, it, ids, read); emptyMap() },
    )

    /**
     * Moves mail to the folder with [role]: the archive, the trash or the inbox. Nothing is ever deleted for
     * good. Answers like [mark].
     */
    suspend fun move(context: Context, orbitId: String, box: OrbitPostbox, ids: List<String>, role: String): Map<String, Exception> = box.on(
        { OrbitGmailBox.mailMove(context, orbitId, it, ids, role); emptyMap() },
        { OrbitOutlookBox.mailMove(context, orbitId, it, ids, role) },
        { OrbitImapBox.mailMove(context, orbitId, it, ids, role); emptyMap() },
    )

    suspend fun send(context: Context, orbitId: String, box: OrbitPostbox, composed: OrbitMailBox.Composed, sending: OrbitMailSending) {
        val web = box.web
        if (web != null) OrbitMailBox.send(context, orbitId, web, composed, sending)
        else OrbitImapBox.send(context, orbitId, checkNotNull(box.imap).id, null, box.email, composed, sending, fileSent = true)
    }

    // ---- answering ----

    /** Header addresses as [OrbitMailContent] shows them, back as addresses; broken ones are left out. */
    fun addresses(shown: String): List<InternetAddress> {
        if (shown.isBlank()) return emptyList()
        val parsed = runCatching { InternetAddress.parseHeader(shown, false).toList() }.getOrNull()
            ?: shown.split(',').mapNotNull { one -> runCatching { InternetAddress.parse(one, false).toList() }.getOrNull() }.flatten()
        return parsed.filter { OrbitMailAuth.isAddress(it.address.orEmpty()) }
            .map { InternetAddress(it.address, it.personal, "UTF-8") }
    }

    /** The name to show for an address, or the address itself. */
    fun nameOf(shown: String): String {
        val first = addresses(shown).firstOrNull() ?: return shown.substringBefore('<').trim().trim('"').ifEmpty { shown.trim() }
        return first.personal?.trim()?.takeIf { it.isNotEmpty() } ?: first.address
    }

    /** The address of the first one, or "". */
    fun addressOf(shown: String): String = addresses(shown).firstOrNull()?.address.orEmpty()

    /** A reply to [mail], ready to be written; worked out here, so it opens at once. */
    fun reply(box: OrbitPostbox, mail: OrbitMailContent, all: Boolean, english: Boolean): OrbitMailBox.Composed {
        val original = MimeMessage(OrbitMailBox.session(box.email)).apply {
            addresses(mail.from).firstOrNull()?.let { setFrom(it) }
            addresses(mail.replyTo).takeIf { it.isNotEmpty() }?.let { replyTo = it.toTypedArray() }
            addresses(mail.to).takeIf { it.isNotEmpty() }?.let { setRecipients(Message.RecipientType.TO, it.toTypedArray()) }
            addresses(mail.cc).takeIf { it.isNotEmpty() }?.let { setRecipients(Message.RecipientType.CC, it.toTypedArray()) }
            setSubject(mail.subject, "UTF-8")
            mail.messageId.takeIf { it.isNotEmpty() }?.let { setHeader("Message-ID", oneLine(it)) }
            mail.references.takeIf { it.isNotEmpty() }?.let { setHeader("References", oneLine(it)) }
        }
        val account = box.web ?: OrbitMailAccount(box.id, OrbitMailProvider.GMAIL, box.email, 0L, needsSignIn = false, consumer = false, calendar = false)
        val quote = OrbitMailBox.quoted(mail.text, mail.from, OrbitMailBox.dateFormat.format(Date(mail.date)), english, REPLY_QUOTE)
        return OrbitMailBox.replyTo(account, original, all, OrbitMailBox.Draft(null, null, null, null, ""), quote, mail.id)
    }

    /** The alias of [box] an answer to [mail] goes on from ([OrbitMailAccount.aliasFor]). */
    fun aliasOf(box: OrbitPostbox, mail: OrbitMailContent): String? {
        val account = box.web?.takeIf { it.aliases.isNotEmpty() } ?: return null
        fun all(shown: String) = addresses(shown).map { it.address }
        return account.aliasFor(all(mail.from), all(mail.to) + all(mail.cc) + all(mail.bcc))
    }

    /** [mail] passed on: a new mail with it underneath. Its files are added by the page. */
    fun forward(mail: OrbitMailContent, english: Boolean): OrbitMailBox.Composed {
        val subject = if (Regex("^(fwd?|转发)\\s*[:：]", RegexOption.IGNORE_CASE).containsMatchIn(mail.subject.trim())) mail.subject else "Fwd: ${mail.subject}"
        val head = buildList {
            add(if (english) "---------- Forwarded message ----------" else "---------- 转发的邮件 ----------")
            add((if (english) "From: " else "发件人：") + mail.from)
            add((if (english) "Date: " else "时间：") + OrbitMailBox.dateFormat.format(Date(mail.date)))
            add((if (english) "Subject: " else "主题：") + mail.subject)
            add((if (english) "To: " else "收件人：") + mail.to)
        }.joinToString("\n")
        return OrbitMailBox.Composed(emptyList(), emptyList(), emptyList(), subject, "", head + "\n\n" + mail.text.take(FORWARD_QUOTE), null, null, null)
    }

    private fun oneLine(value: String) = value.replace(Regex("[\\r\\n]+"), " ")

    // ---- telling what went wrong ----

    /** The mail is no longer there: deleted or moved elsewhere. */
    fun gone(e: Throwable): Boolean = e is OrbitImapBox.Gone || e.message.orEmpty().startsWith("That message is no longer there")

    /** What went wrong, in the user's words. */
    fun problem(e: Throwable): Int = when {
        e is OrbitMailSignInNeeded || e is OrbitServiceSignInNeeded || "needs to be connected again" in e.message.orEmpty() ->
            R.string.orbit_mail_err_sign_in
        e is OrbitMailFromRefused -> R.string.orbit_mail_send_from_refused
        gone(e) -> R.string.orbit_mail_err_gone
        "too many requests" in e.message.orEmpty() -> R.string.orbit_mail_err_busy
        e is com.ai.assistance.operit.features.orbit.proxy.OrbitNet.BlockedException -> R.string.orbit_mail_err_proxy
        generateSequence(e) { it.cause.takeIf { next -> next !== it } }.take(8).any { it is IOException } -> R.string.orbit_mail_err_network
        e.message.orEmpty().startsWith("Folder not found") || e.message.orEmpty().startsWith("No folder") -> R.string.orbit_mail_err_folder
        else -> R.string.orbit_mail_err_other
    }

    /** Where the page keeps files it only opens; what is older than a day goes. */
    suspend fun openedFiles(context: Context): File = withContext(Dispatchers.IO) {
        val root = File(context.cacheDir, "mail-opened")
        val old = System.currentTimeMillis() - 86_400_000L
        root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        root
    }
}
