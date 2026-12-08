package com.ai.assistance.operit.core.chat

/** Temporary native audit navigation; never persist the hidden child as the user's current chat. */
object AuditChatNavigation {
    /** The read-only audit record page (Screen.AuditChat), opened through [open]. */
    const val ROUTE_ID = "native.audit_chat"

    /**
     * An opening on its way to the record page: the record, the chat to go back to after, and the
     * token that names the one page made for it (a route of its own, never one already shown).
     */
    data class Opening(val chatId: String, val returnChatId: String?, val token: String)

    // Openings waiting for their page, by token, oldest first; only a few are kept.
    private val openings = LinkedHashMap<String, Pair<Opening, Long>>()
    private const val KEPT_OPENINGS = 8
    // A second tap on a record whose page is still on its way opens no second page.
    private const val REPEAT_TAP_NANOS = 1_000_000_000L

    /**
     * Opens the record page on [chatId], after the caller checked the record is one the user may
     * see; [returnChatId] is the visible chat to go back to. The page itself puts the record in the
     * main chat runtime and takes it out again. Only an opening made here is let in: a route named
     * from outside (a script, a widget) would skip the caller's check and has no token, so the page
     * turns it away.
     */
    fun open(
        chatId: String,
        returnChatId: String?,
        source: com.ai.assistance.operit.ui.main.navigation.RouteEntrySource,
    ) {
        val id = chatId.trim().takeIf { it.isNotEmpty() } ?: return
        val back = returnChatId?.trim()?.takeIf { it.isNotEmpty() && it != id }
        val now = System.nanoTime()
        val token = synchronized(this) {
            if (openings.values.any { (waiting, madeAt) -> waiting.chatId == id && now - madeAt < REPEAT_TAP_NANOS }) {
                return
            }
            java.util.UUID.randomUUID().toString().also { token ->
                openings[token] = Opening(id, back, token) to now
                while (openings.size > KEPT_OPENINGS) openings.remove(openings.keys.first())
            }
        }
        val navigated = com.ai.assistance.operit.ui.main.navigation.AppRouterGateway
            .navigate(ROUTE_ID, mapOf("chatId" to id, "opening" to token), source)
        if (!navigated) synchronized(this) { openings.remove(token) }
    }

    /** The opening made through [open] for the page with [chatId] and [token], once. */
    @Synchronized
    fun takeOpening(chatId: String, token: String?): Opening? =
        token?.let { openings[it]?.first }?.takeIf { it.chatId == chatId.trim() }
            ?.also { openings.remove(token) }

    // The record page (by its opening's token) that last put its record in the main runtime.
    @Volatile private var mainHolder: String? = null

    /** [page] puts its record in the main runtime; from now on only it gives the runtime back. */
    fun holdMain(page: String) {
        mainHolder = page
    }

    fun holdsMain(page: String): Boolean = mainHolder == page

    @Synchronized
    fun releaseMain(page: String) {
        if (mainHolder == page) mainHolder = null
    }

    private data class ReturnPoint(val childId: String, val returnChatId: String?)
    private var pending: ReturnPoint? = null

    @Synchronized
    fun rememberReturnChat(auditChildChatId: String, returnChatId: String?) {
        val child = auditChildChatId.trim().takeIf { it.isNotEmpty() } ?: return
        pending = ReturnPoint(child, returnChatId?.trim()?.takeIf { it.isNotEmpty() && it != child })
    }

    @Synchronized
    fun takeReturnChat(auditChildChatId: String): String? {
        val point = pending?.takeIf { it.childId == auditChildChatId.trim() } ?: return null
        pending = null
        return point.returnChatId
    }

    @Synchronized
    fun hasPendingReturnFor(auditChildChatId: String?): Boolean =
        pending?.let { it.childId == auditChildChatId?.trim() } == true

    @Synchronized
    fun carryReturnChat(fromAuditChildChatId: String, toAuditChildChatId: String) {
        val point = pending?.takeIf { it.childId == fromAuditChildChatId.trim() } ?: return
        val child = toAuditChildChatId.trim().takeIf { it.isNotEmpty() } ?: return
        pending = point.copy(childId = child)
    }
}
