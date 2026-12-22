package com.ai.assistance.operit.features.orbit

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Which saved passkey a chat of Orbit's signs in with next on a site: the user's yes for a single
 * sign-in, and the account that chat picked. Both belong to the one chat that asked, so no other
 * task or subagent can use them. In memory only and short-lived.
 */
internal object OrbitPasskeyGrants {
    /** How long a yes for one use, or a pick, waits for the sign-in. */
    const val VALID_MS = 30 * 60_000L

    /** A passkey as it was when allowed or picked: once it is edited or gone, this counts for nothing. */
    private class Mark(val orbitId: String, val chatId: String, entry: OrbitVault.Entry, val at: Long) {
        val entryId = entry.id
        val site = entry.site
        private val savedAt = entry.savedAt
        fun isFor(e: OrbitVault.Entry) = entryId == e.id && savedAt == e.savedAt && site == e.site
        fun by(orbit: String, chat: String) = orbitId == orbit && chatId == chat
        fun open(now: Long) = now - at <= VALID_MS
    }

    private val once = ArrayList<Mark>()
    /** The account last picked, one for each chat and site. */
    private val picks = ArrayList<Mark>()
    private val changes = MutableStateFlow(0)
    /** Changes whenever a yes for one use is given, used up or ends. */
    val version: StateFlow<Int> = changes

    /** The user allowed [entry] for one sign-in of [chatId], which also means that account by it. */
    @Synchronized fun allowOnce(orbitId: String, chatId: String, entry: OrbitVault.Entry, now: Long = System.currentTimeMillis()) {
        once.removeAll { !it.open(now) || it.by(orbitId, chatId) && it.entryId == entry.id }
        once += Mark(orbitId, chatId, entry, now)
        changes.value++
        pick(orbitId, chatId, entry, now)
    }

    /** [chatId] means [entry] for its next sign-in on that site. This alone allows nothing. */
    @Synchronized fun pick(orbitId: String, chatId: String, entry: OrbitVault.Entry, now: Long = System.currentTimeMillis()) {
        picks.removeAll { !it.open(now) || it.by(orbitId, chatId) && it.site == entry.site }
        picks += Mark(orbitId, chatId, entry, now)
    }

    /** The one of [entries], all saved for one site, that [chatId] picked; null when none was. */
    @Synchronized fun picked(orbitId: String, chatId: String, entries: List<OrbitVault.Entry>,
        now: Long = System.currentTimeMillis()): OrbitVault.Entry? =
        entries.firstOrNull { e -> picks.any { it.by(orbitId, chatId) && it.isFor(e) && it.open(now) } }

    /** Whether [chatId] still has a yes for one use of [entry]. */
    @Synchronized fun allowedOnce(orbitId: String, chatId: String, entry: OrbitVault.Entry, now: Long = System.currentTimeMillis()): Boolean =
        once.any { it.by(orbitId, chatId) && it.isFor(entry) && it.open(now) }

    /** How many chats still have a yes for one use of [entry], for the user's own list. */
    @Synchronized fun openOnce(entry: OrbitVault.Entry, now: Long = System.currentTimeMillis()): Int =
        once.count { it.isFor(entry) && it.open(now) }

    enum class Taken {
        /** Sign: the user confirmed this one. */
        CONFIRMED,
        /** Sign, on the user's standing yes alone. */
        STANDING,
        /** The pick was already used by another request, or taken back. */
        NOT_PICKED,
        NOT_ALLOWED,
        /** The site wants the user to confirm, and they have not. */
        NEEDS_CONFIRMING,
    }

    /**
     * Settles one sign-in of [chatId] with [entry] in one step: its pick and the yes for one use are used up
     * together, so requests at the same time never share or split them, and each sign-in was meant by the
     * chat. [always]: the user's standing yes; [confirm]: the site takes only a sign-in the user confirmed.
     */
    @Synchronized fun take(orbitId: String, chatId: String, entry: OrbitVault.Entry, always: Boolean, confirm: Boolean,
        now: Long = System.currentTimeMillis()): Taken {
        if (!picks.removeAll { it.by(orbitId, chatId) && it.isFor(entry) && it.open(now) }) return Taken.NOT_PICKED
        if (allowedOnce(orbitId, chatId, entry, now)) {
            once.removeAll { it.by(orbitId, chatId) && it.isFor(entry) }
            changes.value++
            return Taken.CONFIRMED
        }
        return if (!always) Taken.NOT_ALLOWED else if (confirm) Taken.NEEDS_CONFIRMING else Taken.STANDING
    }

    /** [chatId] means no account on [site] until it picks again or the user says yes. */
    @Synchronized fun unpick(orbitId: String, chatId: String, site: String) {
        picks.removeAll { it.by(orbitId, chatId) && it.site == site }
    }

    /** The user stopped letting Orbit use [entryId]: every open yes for it ends. */
    @Synchronized fun forget(orbitId: String, entryId: String) {
        if (once.removeAll { it.orbitId == orbitId && it.entryId == entryId }) changes.value++
        picks.removeAll { it.orbitId == orbitId && it.entryId == entryId }
    }

    /** The user stopped [chatId]'s browser work: what was allowed for it ends too. */
    @Synchronized fun forgetChat(chatId: String) {
        if (once.removeAll { it.chatId == chatId }) changes.value++
        picks.removeAll { it.chatId == chatId }
    }

    /** Milliseconds until the next open yes runs out; null when none is open. */
    @Synchronized fun untilNextEnd(now: Long = System.currentTimeMillis()): Long? =
        once.minOfOrNull { (it.at + VALID_MS + 1 - now).coerceAtLeast(0) }

    /** Drops what ran out, so lists showing it are drawn again. */
    @Synchronized fun dropEnded(now: Long = System.currentTimeMillis()) {
        if (once.removeAll { !it.open(now) }) changes.value++
    }
}
