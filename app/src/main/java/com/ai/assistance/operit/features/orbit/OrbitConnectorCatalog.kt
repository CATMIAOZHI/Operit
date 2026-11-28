package com.ai.assistance.operit.features.orbit

import android.content.Context
import androidx.annotation.StringRes
import com.ai.assistance.operit.R

/**
 * Every connector Orbit can offer, searched on demand: the list is never put into a prompt, so it
 * may grow to thousands. A connector says what it is, which words find it, what it lets Orbit do
 * and which tools that brings; [accounts] reads which accounts this Orbit has connected.
 */
internal object OrbitConnectorCatalog {
    /** One connected account: its address, and whether the user must sign in again. */
    class Account(val email: String, val needsSignIn: Boolean)

    class Connector(
        val id: String,
        val name: String,
        /** Other names and words users say for it, in any language, lower case. */
        val aliases: List<String>,
        val summary: String,
        val capabilities: List<String>,
        /** The package Orbit loads with use_package once an account is connected. */
        val packageName: String,
        val accounts: suspend (Context, String) -> List<Account>,
        /** What the connectors page shows under its name. */
        @param:StringRes val description: Int,
        /** A Lucide icon name for its tile. */
        val icon: String,
        /** The mailbox sign-in it uses; null for a connector that signs in another way. */
        val mail: OrbitMailProvider? = null,
    )

    private suspend fun mailAccounts(context: Context, orbitId: String, provider: OrbitMailProvider): List<Account> =
        if (!OrbitMailAccounts.connected(context, orbitId)) emptyList()
        else OrbitMailAccounts.list(context, orbitId).filter { it.provider == provider }
            .map { Account(it.email, it.needsSignIn) }

    val all: List<Connector> = listOf(
        Connector(
            id = "gmail", name = "Gmail",
            aliases = listOf("google", "google mail", "googlemail", "谷歌", "谷歌邮箱", "邮箱", "邮件", "mail", "email",
                "google calendar", "谷歌日历", "日历", "calendar", "google contacts", "通讯录", "联系人", "contacts"),
            summary = "Google account: Gmail mail, Google Calendar and Google Contacts.",
            capabilities = listOf("mail", "calendar", "contacts"),
            packageName = "orbit_gmail",
            accounts = { c, o -> mailAccounts(c, o, OrbitMailProvider.GMAIL) },
            description = R.string.orbit_connector_gmail_desc,
            icon = "mail",
            mail = OrbitMailProvider.GMAIL,
        ),
        Connector(
            id = "outlook", name = "Outlook",
            aliases = listOf("microsoft", "hotmail", "outlook.com", "live", "msn", "office 365", "microsoft 365", "微软",
                "微软邮箱", "邮箱", "邮件", "mail", "email", "outlook calendar", "日历", "calendar", "通讯录", "联系人", "contacts"),
            summary = "Microsoft account (Outlook.com, Hotmail, Microsoft 365): mail, calendar and contacts.",
            capabilities = listOf("mail", "calendar", "contacts"),
            packageName = "orbit_outlook",
            accounts = { c, o -> mailAccounts(c, o, OrbitMailProvider.OUTLOOK) },
            description = R.string.orbit_connector_outlook_desc,
            icon = "mail",
            mail = OrbitMailProvider.OUTLOOK,
        ),
    )

    fun byId(id: String?): Connector? = all.firstOrNull { it.id == id?.trim()?.lowercase() }

    /** The connector an account of [provider] belongs to. */
    fun forMail(provider: OrbitMailProvider): Connector? = all.firstOrNull { it.mail == provider }

    /** [connector]'s accounts as last read, without reading anything; null when not known yet. */
    fun cachedAccounts(connector: Connector, orbitId: String): List<Account>? {
        val provider = connector.mail ?: return null
        return OrbitMailAccounts.cached(orbitId)?.filter { it.provider == provider }?.map { Account(it.email, it.needsSignIn) }
    }

    /** The connectors matching [query], best first; an empty query lists them in catalog order. */
    fun search(query: String): List<Connector> {
        val words = query.lowercase().split(Regex("[\\s,，、;；/]+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return all
        return all.map { c -> c to words.sumOf { score(c, it) } }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    private fun score(c: Connector, word: String): Int = when {
        c.id == word || c.name.lowercase() == word -> 10
        c.name.lowercase().contains(word) -> 6
        c.aliases.any { it == word } -> 4
        // Only words the query is part of: "gmail" does not find Outlook through its "mail".
        c.aliases.any { it.contains(word) } -> 2
        c.capabilities.any { it == word } || c.summary.lowercase().contains(word) -> 1
        else -> 0
    }
}
