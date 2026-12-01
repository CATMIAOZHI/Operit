package com.ai.assistance.operit.features.orbit

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct HTTPS client for Notion API (https://api.notion.com/v1) using an Internal Integration
 * Secret kept encrypted in [OrbitServiceAccounts]. Tokens are never logged or returned.
 */
internal object OrbitNotionBox {
    const val CONNECTOR_ID = "notion"
    private const val API = "https://api.notion.com/v1"
    private const val NOTION_VERSION = "2022-06-28"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val ID_RE = Regex("^[0-9a-fA-F-]{32,36}$")
    private const val MAX_BLOCK_CHUNK = 1800
    private const val MAX_APPEND_BLOCKS = 80
    private const val VERIFY_MAX_BYTES = 256L * 1024

    data class Verified(
        val label: String,
        val subtitle: String,
        val botId: String,
        val botName: String,
    )

    internal fun validateId(raw: String, field: String): String {
        val clean = raw.trim().substringAfterLast('/').substringAfterLast('-').takeIf {
            raw.contains("notion.so") && it.matches(Regex("^[0-9a-fA-F]{32}$"))
        } ?: raw.trim()
        require(ID_RE.matches(clean)) { "Invalid $field (expected a Notion UUID)" }
        return clean
    }

    private fun request(token: String, url: HttpUrl): Request.Builder = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .header("Notion-Version", NOTION_VERSION)
        .header("User-Agent", "Orbit-Android")

    private fun notionError(answer: OrbitConnectorHttp.Answer, what: String): IllegalStateException {
        val msg = runCatching { JSONObject(answer.body).optString("message") }.getOrNull()
            ?.replace(Regex("[\\r\\n]+"), " ")?.trim()?.takeIf { it.isNotBlank() }?.take(140)
        return IllegalStateException(
            "$what failed (HTTP ${answer.status}${if (msg != null) ": $msg" else ""})"
        )
    }

    /** Verifies a Notion integration secret via GET /users/me. */
    suspend fun verify(token: String): Verified {
        val clean = token.trim()
        require(clean.isNotEmpty()) { "Integration secret is required" }
        val ans = OrbitConnectorHttp.call(request(clean, "$API/users/me".toHttpUrl()).get().build(), VERIFY_MAX_BYTES)
        if (ans.status == 401) throw IllegalArgumentException("Notion rejected this integration secret (HTTP 401)")
        if (!ans.ok) throw notionError(ans, "Notion verification")
        return withContext(Dispatchers.Default) {
            val obj = JSONObject(ans.body)
            val botId = obj.optString("id").trim()
            val botName = obj.optString("name").trim()
            val workspace = obj.optJSONObject("bot")?.optString("workspace_name").orEmpty().trim()
            val label = workspace.ifBlank { botName.ifBlank { "Notion" } }
            val subtitle = if (workspace.isNotBlank() && botName.isNotBlank() && workspace != botName) botName else "Notion"
            Verified(label = label, subtitle = subtitle, botId = botId, botName = botName)
        }
    }

    private suspend fun callWithToken(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        token: String,
        what: String,
        req: Request,
    ): JSONObject {
        val ans = OrbitConnectorHttp.call(req)
        if (ans.status == 401) {
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, account.id, account.revision)
            throw OrbitServiceSignInNeeded(
                "${account.label}'s Notion secret is no longer valid. Ask the user to reconnect it in Settings → Connectors."
            )
        }
        if (!ans.ok) throw notionError(ans, what)
        return JSONObject(ans.body)
    }

    private suspend fun authorized(
        context: Context,
        orbitId: String,
        accountId: String,
        what: String,
        expectedRevision: Long? = null,
        build: (String) -> Request,
    ): JSONObject {
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val token = loaded.secret("token")
        return callWithToken(context, orbitId, loaded.account, token, what, build(token))
    }

    /** Fetches a page's title for clear approval card labels. */
    internal suspend fun pageTitle(context: Context, orbitId: String, account: OrbitServiceAccount, rawPageId: String): String {
        val id = validateId(rawPageId, "page_id")
        val page = authorized(context, orbitId, account.id, "Read Notion page") {
            request(it, "$API/pages/$id".toHttpUrl()).get().build()
        }
        return titleOf(page).ifBlank { "(untitled)" }
    }

    /** Fetches a database's title for clear approval card labels. */
    internal suspend fun databaseTitle(context: Context, orbitId: String, account: OrbitServiceAccount, rawDatabaseId: String): String {
        val id = validateId(rawDatabaseId, "database_id")
        val db = authorized(context, orbitId, account.id, "Read Notion database") {
            request(it, "$API/databases/$id".toHttpUrl()).get().build()
        }
        return titleOf(db).ifBlank { "(untitled)" }
    }

    private fun richText(arr: JSONArray?): String {
        if (arr == null) return ""
        return buildString {
            for (i in 0 until arr.length()) {
                append(arr.optJSONObject(i)?.optString("plain_text").orEmpty())
            }
        }
    }

    private fun titleOf(obj: JSONObject): String {
        // Database object has top-level title array; page has properties with type == "title".
        obj.optJSONArray("title")?.let { t ->
            val s = richText(t).trim()
            if (s.isNotEmpty()) return s
        }
        val props = obj.optJSONObject("properties") ?: return ""
        val keys = props.keys()
        while (keys.hasNext()) {
            val prop = props.optJSONObject(keys.next()) ?: continue
            if (prop.optString("type") == "title") {
                val s = richText(prop.optJSONArray("title")).trim()
                if (s.isNotEmpty()) return s
            }
        }
        return ""
    }

    private fun propertySummary(props: JSONObject?): JSONObject {
        val out = JSONObject()
        if (props == null) return out
        val keys = props.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val p = props.optJSONObject(k) ?: continue
            val value = when (val type = p.optString("type")) {
                "title" -> richText(p.optJSONArray("title"))
                "rich_text" -> richText(p.optJSONArray("rich_text"))
                "number" -> if (p.isNull("number")) "" else p.optDouble("number").toString()
                "select" -> p.optJSONObject("select")?.optString("name").orEmpty()
                "status" -> p.optJSONObject("status")?.optString("name").orEmpty()
                "multi_select" -> (p.optJSONArray("multi_select") ?: JSONArray()).let { a ->
                    (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name") }.joinToString(", ")
                }
                "checkbox" -> p.optBoolean("checkbox").toString()
                "date" -> p.optJSONObject("date")?.let { d ->
                    val start = d.optString("start")
                    val end = d.optString("end")
                    if (end.isNotEmpty()) "$start ~ $end" else start
                }.orEmpty()
                "url" -> p.optString("url")
                "email" -> p.optString("email")
                "phone_number" -> p.optString("phone_number")
                else -> type
            }
            if (value.isNotBlank()) out.put(k, value.take(300))
        }
        return out
    }

    internal fun renderBlocks(blocks: List<JSONObject>): String = buildString {
        for (block in blocks) {
            val type = block.optString("type")
            val body = block.optJSONObject(type)
            val text = richText(body?.optJSONArray("rich_text")).trim()
            val line = when (type) {
                "heading_1" -> "# $text"
                "heading_2" -> "## $text"
                "heading_3" -> "### $text"
                "bulleted_list_item" -> "- $text"
                "numbered_list_item" -> "1. $text"
                "to_do" -> (if (body?.optBoolean("checked") == true) "- [x] " else "- [ ] ") + text
                "quote" -> "> $text"
                "callout" -> "> $text"
                "code" -> {
                    val lang = body?.optString("language").orEmpty()
                    "```$lang\n$text\n```"
                }
                "divider" -> "---"
                "child_page" -> "[Subpage: ${body?.optString("title").orEmpty()}]"
                "child_database" -> "[Database: ${body?.optString("title").orEmpty()}]"
                else -> text
            }
            if (line.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(line)
            }
        }
    }

    suspend fun search(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        query: String?,
        type: String?,
        limit: Int,
    ): JSONObject {
        val payload = JSONObject().put("page_size", limit.coerceIn(1, 50))
        if (!query.isNullOrBlank()) payload.put("query", query.trim())
        val filterType = type?.trim()?.lowercase()?.takeIf { it == "page" || it == "database" }
        if (filterType != null) {
            payload.put("filter", JSONObject().put("property", "object").put("value", filterType))
        }
        val res = authorized(context, orbitId, account.id, "Search Notion") {
            request(it, "$API/search".toHttpUrl()).post(payload.toString().toRequestBody(JSON_MEDIA)).build()
        }
        val arr = res.optJSONArray("results") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.put(JSONObject()
                .put("id", o.optString("id"))
                .put("type", o.optString("object"))
                .put("title", titleOf(o).ifBlank { "(untitled)" })
                .put("last_edited", o.optString("last_edited_time"))
                .put("url", o.optString("url")))
        }
        return JSONObject().put("results", out).put("count", out.length())
            .apply { if (res.optBoolean("has_more")) put("has_more", true) }
    }

    suspend fun readPage(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        rawPageId: String,
        startChar: Int,
        maxChars: Int,
    ): JSONObject {
        val id = validateId(rawPageId, "page_id")
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, account.id)
        check(!loaded.account.needsSignIn) { "${loaded.account.label} needs to be connected again in Orbit settings → Connectors" }
        val token = loaded.secret("token")
        val page = callWithToken(context, orbitId, loaded.account, token, "Read Notion page",
            request(token, "$API/pages/$id".toHttpUrl()).get().build())
        val blocks = mutableListOf<JSONObject>()
        var cursor: String? = null
        for (pageIdx in 0 until 3) {
            val url = "$API/blocks/$id/children".toHttpUrl().newBuilder()
                .addQueryParameter("page_size", "100")
                .apply { cursor?.let { addQueryParameter("start_cursor", it) } }
                .build()
            val res = callWithToken(context, orbitId, loaded.account, token, "Read page blocks", request(token, url).get().build())
            val arr = res.optJSONArray("results") ?: JSONArray()
            for (i in 0 until arr.length()) blocks += arr.getJSONObject(i)
            cursor = if (res.optBoolean("has_more")) res.optString("next_cursor").takeIf { it.isNotBlank() } else null
            if (cursor == null) break
        }
        val full = renderBlocks(blocks)
        val begin = (startChar - 1).coerceIn(0, full.length)
        val end = (begin + maxChars.coerceIn(200, 20_000)).coerceAtMost(full.length)
        return JSONObject()
            .put("id", page.optString("id"))
            .put("title", titleOf(page).ifBlank { "(untitled)" })
            .put("url", page.optString("url"))
            .put("last_edited", page.optString("last_edited_time"))
            .put("properties", propertySummary(page.optJSONObject("properties")))
            .put("content", full.substring(begin, end))
            .put("total_chars", full.length)
            .apply { if (end < full.length) put("next_start_char", end + 1) }
    }

    suspend fun queryDatabase(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        rawDatabaseId: String,
        limit: Int,
        startCursor: String?,
    ): JSONObject {
        val id = validateId(rawDatabaseId, "database_id")
        val payload = JSONObject().put("page_size", limit.coerceIn(1, 50))
        if (!startCursor.isNullOrBlank()) payload.put("start_cursor", startCursor.trim())
        val res = authorized(context, orbitId, account.id, "Query Notion database") {
            request(it, "$API/databases/$id/query".toHttpUrl())
                .post(payload.toString().toRequestBody(JSON_MEDIA)).build()
        }
        val arr = res.optJSONArray("results") ?: JSONArray()
        val rows = JSONArray()
        for (i in 0 until arr.length()) {
            val row = arr.getJSONObject(i)
            rows.put(JSONObject()
                .put("id", row.optString("id"))
                .put("title", titleOf(row).ifBlank { "(untitled)" })
                .put("properties", propertySummary(row.optJSONObject("properties")))
                .put("url", row.optString("url")))
        }
        return JSONObject().put("database_id", id).put("rows", rows).put("count", rows.length())
            .apply {
                if (res.optBoolean("has_more")) {
                    res.optString("next_cursor").takeIf { it.isNotBlank() }?.let { put("next_cursor", it) }
                }
            }
    }

    internal fun textToBlocks(content: String): JSONArray {
        val out = JSONArray()
        if (content.isBlank()) return out
        fun richArray(text: String): JSONArray {
            val arr = JSONArray()
            var idx = 0
            while (idx < text.length) {
                var end = (idx + MAX_BLOCK_CHUNK).coerceAtMost(text.length)
                if (end < text.length && end > idx &&
                    Character.isHighSurrogate(text[end - 1]) &&
                    Character.isLowSurrogate(text[end])
                ) {
                    end--
                }
                if (end == idx) end = Character.offsetByCodePoints(text, idx, 1)
                arr.put(JSONObject().put("type", "text").put("text", JSONObject().put("content", text.substring(idx, end))))
                idx = end
            }
            return arr
        }
        fun addBlock(block: JSONObject) {
            require(out.length() < MAX_APPEND_BLOCKS) {
                "Content exceeds $MAX_APPEND_BLOCKS Notion blocks; split it into smaller writes"
            }
            out.put(block)
        }
        for (rawLine in content.replace("\r\n", "\n").split('\n')) {
            val line = rawLine.trimEnd()
            if (line.isBlank()) continue
            val block = when {
                line.startsWith("### ") -> JSONObject().put("object", "block").put("type", "heading_3")
                    .put("heading_3", JSONObject().put("rich_text", richArray(line.removePrefix("### ").trim())))
                line.startsWith("## ") -> JSONObject().put("object", "block").put("type", "heading_2")
                    .put("heading_2", JSONObject().put("rich_text", richArray(line.removePrefix("## ").trim())))
                line.startsWith("# ") -> JSONObject().put("object", "block").put("type", "heading_1")
                    .put("heading_1", JSONObject().put("rich_text", richArray(line.removePrefix("# ").trim())))
                line.startsWith("- [x] ") || line.startsWith("- [X] ") -> JSONObject().put("object", "block").put("type", "to_do")
                    .put("to_do", JSONObject().put("checked", true).put("rich_text", richArray(line.substring(6).trim())))
                line.startsWith("- [ ] ") -> JSONObject().put("object", "block").put("type", "to_do")
                    .put("to_do", JSONObject().put("checked", false).put("rich_text", richArray(line.substring(6).trim())))
                line.startsWith("- ") || line.startsWith("* ") -> JSONObject().put("object", "block").put("type", "bulleted_list_item")
                    .put("bulleted_list_item", JSONObject().put("rich_text", richArray(line.substring(2).trim())))
                else -> JSONObject().put("object", "block").put("type", "paragraph")
                    .put("paragraph", JSONObject().put("rich_text", richArray(line)))
            }
            addBlock(block)
        }
        return out
    }

    // ---- approved write actions ----

    suspend fun createPage(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        rawParentId: String,
        parentType: String,
        title: String,
        content: String,
    ): JSONObject {
        val parentId = validateId(rawParentId, "parent_id")
        require(title.isNotBlank()) { "title is required" }
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) { "${loaded.account.label} needs to be connected again in Orbit settings → Connectors" }
        val token = loaded.secret("token")
        val isDb = parentType.equals("database", true)
        val parent = if (isDb) JSONObject().put("database_id", parentId) else JSONObject().put("page_id", parentId)
        val titleKey = if (isDb) {
            // Discover the database's actual title property name (often "Name" or "名称").
            val db = callWithToken(context, orbitId, loaded.account, token, "Read Notion database schema",
                request(token, "$API/databases/$parentId".toHttpUrl()).get().build())
            val props = db.optJSONObject("properties")
            var found = "Name"
            if (props != null) {
                val keys = props.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (props.optJSONObject(k)?.optString("type") == "title") {
                        found = k; break
                    }
                }
            }
            found
        } else "title"
        val titleProp = JSONObject().put("title", JSONArray().put(
            JSONObject().put("type", "text").put("text", JSONObject().put("content", title.trim()))
        ))
        val payload = JSONObject()
            .put("parent", parent)
            .put("properties", JSONObject().put(titleKey, titleProp))
        val children = textToBlocks(content)
        if (children.length() > 0) payload.put("children", children)
        val res = callWithToken(context, orbitId, loaded.account, token, "Create Notion page",
            request(token, "$API/pages".toHttpUrl()).post(payload.toString().toRequestBody(JSON_MEDIA)).build())
        return JSONObject().put("created", true).put("id", res.optString("id")).put("url", res.optString("url"))
    }

    suspend fun append(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        rawPageId: String,
        content: String,
    ): JSONObject {
        val id = validateId(rawPageId, "page_id")
        val children = textToBlocks(content)
        require(children.length() > 0) { "content is required" }
        val payload = JSONObject().put("children", children)
        authorized(context, orbitId, accountId, "Append to Notion page", expectedRevision) {
            request(it, "$API/blocks/$id/children".toHttpUrl())
                .patch(payload.toString().toRequestBody(JSON_MEDIA)).build()
        }
        return JSONObject().put("appended", true).put("page_id", id).put("blocks", children.length())
    }

    suspend fun archivePage(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        rawPageId: String,
    ): JSONObject {
        val id = validateId(rawPageId, "page_id")
        val payload = JSONObject().put("archived", true)
        authorized(context, orbitId, accountId, "Archive Notion page", expectedRevision) {
            request(it, "$API/pages/$id".toHttpUrl()).patch(payload.toString().toRequestBody(JSON_MEDIA)).build()
        }
        return JSONObject().put("archived", true).put("page_id", id)
    }
}
