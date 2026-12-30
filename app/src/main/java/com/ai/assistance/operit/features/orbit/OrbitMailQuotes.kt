package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageTimestampAllocator
import java.text.DateFormat
import java.util.Date

/**
 * Mail the user put above the chat's input box to talk to Orbit about. The quote only shows which mail it
 * is; its text stays in the mailbox, as a stranger's words are not put into the user's message. What Orbit
 * opens the mail by is kept here, under the time the quote carries.
 */
internal object OrbitMailQuotes {
    /** The sender of a quoted mail: neither the user nor Orbit said it. */
    const val SENDER = "mail"
    private const val PREFS = "orbit_mail_quotes"
    private const val KEEP = 200
    // Together they fit into a quote without its middle being cut out.
    private const val MAX_SUBJECT = 80
    private const val MAX_NAME = 24
    private const val MAX_ADDRESS = 36
    private val space = Regex("\\s+")

    /** [pack] is the tool package its mailbox is read with. */
    data class Quoted(val orbitId: String, val box: String, val id: String, val pack: String)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** [mail] of [box], known there as [id], as a quote for the input box of the Orbit's chat. */
    fun quote(context: Context, orbitId: String, box: OrbitPostbox, id: String, mail: OrbitMailContent): ChatMessage {
        val time = ChatMessageTimestampAllocator.next()
        val connector = box.web?.let { OrbitConnectorCatalog.forMail(it.provider) } ?: OrbitConnectorCatalog.byId(OrbitImapBox.CONNECTOR_ID)
        keep(context, time, Quoted(orbitId, box.id, id, connector?.packageName.orEmpty()))
        val name = OrbitMailClient.nameOf(mail.from)
        val address = OrbitMailClient.addressOf(mail.from)
        return ChatMessage(
            sender = SENDER, timestamp = time, roleName = context.getString(R.string.orbit_mail_quote_sender),
            // Who and what first: the line above the input box shows no more than that.
            content = context.getString(R.string.orbit_mail_quote,
                short(name, MAX_NAME), short(mail.subject.ifBlank { context.getString(R.string.orbit_mail_no_subject) }, MAX_SUBJECT),
                short(address.ifEmpty { name }, MAX_ADDRESS),
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(mail.date)), short(box.email, MAX_ADDRESS)),
        )
    }

    /** One line of [text]. The chat takes what stands in angle brackets for its own tags, so a stranger's become wide ones. */
    private fun short(text: String, max: Int): String {
        val line = text.replace(space, " ").trim().replace('<', '＜').replace('>', '＞')
        return if (line.codePointCount(0, line.length) <= max) line else line.substring(0, line.offsetByCodePoints(0, max - 1)).trimEnd() + "…"
    }

    internal fun keep(context: Context, time: Long, quoted: Quoted) {
        val prefs = prefs(context)
        val old = prefs.all.keys.mapNotNull { it.toLongOrNull() }.sorted()
        prefs.edit().apply {
            old.dropLast(KEEP - 1).forEach { remove(it.toString()) }
            putString(time.toString(), listOf(quoted.orbitId, quoted.box, quoted.id, quoted.pack).joinToString("\n"))
        }.apply()
    }

    private fun at(context: Context, time: Long): Quoted? =
        prefs(context).getString(time.toString(), null)?.split('\n')?.takeIf { it.size == 4 }?.let { Quoted(it[0], it[1], it[2], it[3]) }

    /** The mail behind the quote of [time] in a chat of [orbitId]; null when no mail was quoted then, or too long ago. */
    fun behind(context: Context, orbitId: String, time: Long): Quoted? = at(context, time)?.takeIf { it.orbitId == orbitId }

    /** Whether the quote of [time] is of a mail. */
    fun isQuote(context: Context, time: Long): Boolean = at(context, time) != null

    /** What stands before a mail's quote for Orbit: whose words these are, and how to read the mail. */
    fun guide(context: Context, time: Long): String =
        context.getString(R.string.orbit_mail_quote_guide, at(context, time)?.pack ?: "orbit_gmail/orbit_outlook/orbit_imap", time.toString())

    /** The mail behind the quote of [time], as a tool was given it. */
    fun find(context: Context, orbitId: String, time: String): Quoted {
        val at = time.trim().toLongOrNull()
            ?: throw IllegalArgumentException("quoted_time must be the reply_to timestamp, a whole number; got \"$time\"")
        return at(context, at)?.takeIf { it.orbitId == orbitId }
            ?: throw IllegalArgumentException("No mail was quoted at $at; search for it by the subject and sender in the quote")
    }

    /** [quoted] is in no mailbox the called tool reads. */
    fun notHere(quoted: Quoted): Nothing = throw IllegalArgumentException(
        "That mail is not in a mailbox this tool reads: use ${quoted.pack}:mail with the same quoted_time (use_package ${quoted.pack} first). " +
            "If that is this tool, its mailbox was disconnected")

    /** The Orbit is being deleted: what was quoted to it goes. */
    fun forget(context: Context, orbitId: String) {
        val prefs = prefs(context)
        prefs.edit().apply {
            prefs.all.forEach { (time, quoted) -> if ((quoted as? String)?.substringBefore('\n') == orbitId) remove(time) }
        }.apply()
    }
}
