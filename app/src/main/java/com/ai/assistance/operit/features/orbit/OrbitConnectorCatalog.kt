package com.ai.assistance.operit.features.orbit

import android.content.Context

/**
 * Every connector Orbit can offer, searched on demand: the list is never put into a prompt, so it
 * may grow to thousands. A connector says what it is, which words find it, what it lets Orbit do
 * and which tools that brings; [accounts] reads which accounts this Orbit has connected.
 */
internal object OrbitConnectorCatalog {
    class Connector(
        val id: String,
        val name: String,
        /** Other names and words users say for it, in any language, lower case. */
        val aliases: List<String>,
        val summary: String,
        val capabilities: List<String>,
        /** The tools Orbit gets once an account is connected. */
        val tools: List<String>,
        val accounts: suspend (Context, String) -> List<String>,
    )

    private suspend fun mailAccounts(context: Context, orbitId: String, provider: OrbitMailProvider): List<String> =
        if (!OrbitMailAccounts.connected(context, orbitId)) emptyList()
        else OrbitMailAccounts.list(context, orbitId).filter { it.provider == provider }.map { it.email }

    private val mailTools = listOf("orbit_mail", "orbit_mail_send", "orbit_calendar", "orbit_calendar_change")

    val all: List<Connector> = listOf(
        Connector(
            id = "gmail", name = "Gmail",
            aliases = listOf("google", "google mail", "googlemail", "谷歌", "谷歌邮箱", "邮箱", "邮件", "mail", "email",
                "google calendar", "谷歌日历", "日历", "calendar", "google contacts", "通讯录", "联系人", "contacts"),
            summary = "Google account: Gmail mail, Google Calendar and Google Contacts.",
            capabilities = listOf("mail", "calendar", "contacts"),
            tools = mailTools,
            accounts = { c, o -> mailAccounts(c, o, OrbitMailProvider.GMAIL) },
        ),
        Connector(
            id = "outlook", name = "Outlook",
            aliases = listOf("microsoft", "hotmail", "outlook.com", "live", "msn", "office 365", "microsoft 365", "微软",
                "微软邮箱", "邮箱", "邮件", "mail", "email", "outlook calendar", "日历", "calendar", "通讯录", "联系人", "contacts"),
            summary = "Microsoft account (Outlook.com, Hotmail, Microsoft 365): mail, calendar and contacts.",
            capabilities = listOf("mail", "calendar", "contacts"),
            tools = mailTools,
            accounts = { c, o -> mailAccounts(c, o, OrbitMailProvider.OUTLOOK) },
        ),
    )

    fun byId(id: String?): Connector? = all.firstOrNull { it.id == id?.trim()?.lowercase() }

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
        c.aliases.any { it.contains(word) || (word.length >= 2 && word.contains(it) && it.length >= 2) } -> 2
        c.capabilities.any { it == word } || c.summary.lowercase().contains(word) -> 1
        else -> 0
    }
}
