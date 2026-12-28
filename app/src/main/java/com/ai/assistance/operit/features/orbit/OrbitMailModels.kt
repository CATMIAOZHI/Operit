package com.ai.assistance.operit.features.orbit

import java.io.File

/** One connected mailbox of the mail page, whichever connector holds it. */
internal data class OrbitPostbox(
    /** The connector account's id; unique over both account stores. */
    val id: String,
    val email: String,
    /** The service as people call it: Gmail, Outlook, or the server's name. */
    val service: String,
    val needsSignIn: Boolean,
    /** Set for Gmail and Outlook; otherwise [imap] is. */
    val web: OrbitMailAccount? = null,
    val imap: OrbitServiceAccount? = null,
) {
    val aliases: List<String> get() = web?.aliases.orEmpty()

    /** The user can name aliases for it: Outlook sends from them. */
    val takesAliases: Boolean get() = web?.provider == OrbitMailProvider.OUTLOOK

    /** Whether mail can go out from [from]: one of its aliases, or null for its own address. */
    fun sendsFrom(from: String?): Boolean = from == null || aliases.any { it.equals(from, true) }
}

/** A folder: [name] is what its connector takes, [role] one of [OrbitMailRoles] when it is a known one. */
internal data class OrbitMailFolder(val name: String, val role: String?)

internal object OrbitMailRoles {
    const val INBOX = "inbox"
    const val SENT = "sent"
    const val DRAFTS = "drafts"
    const val ARCHIVE = "archive"
    const val TRASH = "trash"
    const val SPAM = "spam"
    const val ALL = "all"
    /** The order folders are listed in. */
    val order = listOf(INBOX, SENT, DRAFTS, ARCHIVE, TRASH, SPAM, ALL)
}

/** A mail in a list. */
internal data class OrbitMailItem(
    val id: String,
    val box: String,
    /** The sender as "Name <a@b>". */
    val from: String,
    /** The recipients, shown instead of the sender for mail the user wrote. */
    val to: String,
    val subject: String,
    val date: Long,
    val unread: Boolean,
    val attachments: Boolean,
    val preview: String,
    /** Promotions, social updates and the like, as the service sorts them: no reminder for these. */
    val quiet: Boolean = false,
) {
    /** One mail over all mailboxes: two of them may number their mail alike. */
    val key: String get() = mailKey(box, id)
}

internal fun mailKey(box: String, id: String) = "$box/$id"

/** A page of a folder or search, newest first; [next] continues it. */
internal class OrbitMailList(val items: List<OrbitMailItem>, val next: String?)

/** [index] is the attachment's number for its connector, from 1. */
internal data class OrbitMailAttachment(
    val index: Int, val name: String, val type: String, val size: Long,
    /** Its Content-ID, or null: a picture the text itself shows is not listed again. */
    val cid: String? = null,
    /** Set when the service says it belongs in the text but not where. */
    val inline: Boolean = false,
)

/** A mail opened to read. Header values are as the mail carries them, decoded. */
internal class OrbitMailContent(
    val id: String, val box: String,
    val from: String, val to: String, val cc: String, val replyTo: String,
    val subject: String, val date: Long,
    /** Goes along when the mail is marked while it is held. */
    @Volatile var unread: Boolean,
    val text: String, val html: String?,
    /** The mail is longer than what is kept of it. */
    val truncated: Boolean,
    val attachments: List<OrbitMailAttachment>,
    val messageId: String, val references: String,
    /** Only mail the user wrote says who else got it. */
    val bcc: String = "",
    /** It lay in the junk folder when it was opened, or it could not be told that it did not. */
    val junk: Boolean = false,
)

/** A picture inside a mail's text. */
internal class OrbitMailPicture(val type: String, val bytes: ByteArray)

/** A file going out with a mail. */
internal data class OrbitMailFile(val name: String, val type: String, val file: File)

/**
 * How far a send got. While [handedOver] is false the mail certainly did not go out; from then on
 * only the server's own answer can tell, so a broken connection leaves it unknown.
 */
internal class OrbitMailSending {
    @Volatile var handedOver = false
    /** The server took it; whatever fails after that, the mail is out. */
    @Volatile var accepted = false
}

/** The server answered that it did not take the mail. */
internal class OrbitMailRefused(message: String) : IllegalStateException(message)

/** The service does not let this mailbox send from the address chosen as the sender; nothing was sent. */
internal class OrbitMailFromRefused(message: String) : IllegalStateException(message)
