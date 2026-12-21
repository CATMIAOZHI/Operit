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
    /** One connected account: its display label (email/username/workspace), optional subtitle, and sign-in state. */
    class Account(val email: String, val needsSignIn: Boolean, val subtitle: String = "", val id: String = "")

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
            .map { Account(it.email, it.needsSignIn, id = it.id) }

    private suspend fun serviceAccounts(context: Context, orbitId: String, connectorId: String): List<Account> =
        if (!OrbitServiceAccounts.connected(context, orbitId)) emptyList()
        else OrbitServiceAccounts.list(context, orbitId, connectorId)
            .map { Account(it.label, it.needsSignIn, it.subtitle, id = it.id) }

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
        Connector(
            id = OrbitImapBox.CONNECTOR_ID, name = "IMAP / SMTP",
            aliases = listOf("imap", "smtp", "qq", "qq邮箱", "qq mail", "163", "网易", "网易邮箱", "126",
                "icloud", "icloud mail", "苹果邮箱", "foxmail", "企业邮箱", "通用邮箱", "邮箱", "邮件", "mail", "email"),
            summary = "Standard IMAP/SMTP mailbox (QQ Mail, 163, iCloud, enterprise or custom mail): read, search, draft and send mail.",
            capabilities = listOf("mail"),
            packageName = "orbit_imap",
            accounts = { c, o -> serviceAccounts(c, o, OrbitImapBox.CONNECTOR_ID) },
            description = R.string.orbit_connector_imap_desc,
            icon = "inbox",
        ),
        Connector(
            id = OrbitGitHubBox.CONNECTOR_ID, name = "GitHub",
            aliases = listOf("github", "git", "repo", "repos", "issue", "issues", "pr", "pull request",
                "actions", "ci", "仓库", "代码", "开源"),
            summary = "GitHub account: repositories, issues, pull requests, notifications, Actions runs and files.",
            capabilities = listOf("repos", "issues", "pulls", "notifications", "actions"),
            packageName = "orbit_github",
            accounts = { c, o -> serviceAccounts(c, o, OrbitGitHubBox.CONNECTOR_ID) },
            description = R.string.orbit_connector_github_desc,
            icon = "github",
        ),
        Connector(
            id = OrbitWebDavBox.CONNECTOR_ID, name = "WebDAV",
            aliases = listOf("webdav", "dav", "nas", "坚果云", "jianguoyun", "nextcloud", "owncloud",
                "alist", "网盘", "云盘", "存储", "storage", "drive", "cloud drive", "files"),
            summary = "WebDAV cloud drive or NAS (Jianguoyun, Nextcloud, Alist, self-hosted NAS): browse, read, download and upload files.",
            capabilities = listOf("files", "storage"),
            packageName = "orbit_webdav",
            accounts = { c, o -> serviceAccounts(c, o, OrbitWebDavBox.CONNECTOR_ID) },
            description = R.string.orbit_connector_webdav_desc,
            icon = "hard-drive",
        ),
        Connector(
            id = OrbitCloudflareBox.CONNECTOR_ID, name = "Cloudflare",
            aliases = listOf("cloudflare", "cf", "dns", "workers", "pages", "cdn", "domain", "域名", "云flare", "部署"),
            summary = "Cloudflare account: domains/zones and plan tiers, DNS records, Workers, Pages deployments and cache purge.",
            capabilities = listOf("dns", "workers", "pages", "zones"),
            packageName = "orbit_cloudflare",
            accounts = { c, o -> serviceAccounts(c, o, OrbitCloudflareBox.CONNECTOR_ID) },
            description = R.string.orbit_connector_cloudflare_desc,
            icon = "cloud",
        ),
        Connector(
            id = OrbitNotionBox.CONNECTOR_ID, name = "Notion",
            aliases = listOf("notion", "notes", "wiki", "docs", "database", "笔记", "知识库", "文档"),
            summary = "Notion workspace: search shared pages and databases, read pages, query databases, create or append notes.",
            capabilities = listOf("pages", "databases", "notes"),
            packageName = "orbit_notion",
            accounts = { c, o -> serviceAccounts(c, o, OrbitNotionBox.CONNECTOR_ID) },
            description = R.string.orbit_connector_notion_desc,
            icon = "book-open",
        ),
        Connector(
            id = OrbitMijiaBox.CONNECTOR_ID, name = "米家 Mi Home",
            aliases = listOf("米家", "mijia", "mi home", "mihome", "xiaomi", "xiaomi home", "小米", "智能家居", "智能设备", "家居",
                "smart home", "home", "miot", "灯", "开灯", "关灯", "空调", "插座", "开关", "窗帘", "扫地机", "扫地机器人", "净化器", "加湿器",
                "风扇", "热水器", "温度", "湿度", "门锁", "摄像头", "light", "lamp", "air conditioner", "vacuum", "curtain", "plug"),
            summary = "Xiaomi Mi Home (mainland China accounts): see and control smart home devices, run manual scenes.",
            capabilities = listOf("devices", "scenes", "smart-home"),
            packageName = "orbit_mijia",
            accounts = { c, o -> serviceAccounts(c, o, OrbitMijiaBox.CONNECTOR_ID) },
            description = R.string.orbit_connector_mijia_desc,
            icon = "house-plug",
        ),
    )

    fun byId(id: String?): Connector? = all.firstOrNull { it.id == id?.trim()?.lowercase() }

    /** The connector an account of [provider] belongs to. */
    fun forMail(provider: OrbitMailProvider): Connector? = all.firstOrNull { it.mail == provider }

    /** [connector]'s accounts as last read, without reading anything; null when not known yet. */
    fun cachedAccounts(connector: Connector, orbitId: String): List<Account>? {
        val provider = connector.mail
        if (provider != null) {
            return OrbitMailAccounts.cached(orbitId)?.filter { it.provider == provider }?.map { Account(it.email, it.needsSignIn, id = it.id) }
        }
        return OrbitServiceAccounts.cached(orbitId, connector.id)?.map { Account(it.label, it.needsSignIn, it.subtitle, id = it.id) }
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
