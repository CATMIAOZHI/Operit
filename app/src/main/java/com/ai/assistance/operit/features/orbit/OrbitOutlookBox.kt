package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Date
import javax.mail.Message
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

/**
 * Outlook's mail actions over Microsoft Graph (graph.microsoft.com, port 443), as [OrbitGmailBox]
 * does for Gmail: unlike IMAP and SMTP this also works on networks that close the mail ports. The
 * sign-in asks for Graph alone, so one token serves mail, calendar and contacts. Answers have the
 * same shape as [OrbitMailBox]'s; a message id names the account and Graph's immutable message id,
 * which stays the same when the message moves.
 */
internal object OrbitOutlookBox {
    private const val API = "https://graph.microsoft.com/v1.0/me"
    private const val HOST = "graph.microsoft.com"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val MIME_TYPE = "text/plain".toMediaType()
    /** Outlook's own folders by their Graph names, with the role words the tool uses. */
    private val ROLES = linkedMapOf(
        "inbox" to "inbox", "sentitems" to "sent", "drafts" to "drafts", "archive" to "archive",
        "deleteditems" to "trash", "junkemail" to "spam",
    )
    /** How those folders are named in lists, as Outlook names them in English. */
    private val ROLE_NAMES = mapOf(
        "inbox" to "Inbox", "sentitems" to "Sent Items", "drafts" to "Drafts", "archive" to "Archive",
        "deleteditems" to "Deleted Items", "junkemail" to "Junk Email",
    )
    private const val ALL = "All Mail"
    private const val SUMMARY = "id,subject,from,receivedDateTime,sentDateTime,isRead,hasAttachments"
    /** What a list on the mail page shows of a mail. */
    private const val ITEM = "$SUMMARY,toRecipients,bodyPreview,inferenceClassification,parentFolderId"
    private val ID = Regex("[A-Za-z0-9_=+/-]{1,512}")

    /** Graph no longer has the message or folder (404). */
    private class Gone : IllegalStateException("That message is no longer there; list or search again")

    private class Busy : IllegalStateException("Outlook says there are too many requests right now; wait a minute and try again")

    // ---- requests ----

    /** Graph's error code, when it is a plain word. */
    private fun code(answer: OrbitConnectorHttp.Answer): String? =
        runCatching { JSONObject(answer.body).optJSONObject("error")?.optString("code") }.getOrNull()
            ?.takeIf { it.matches(Regex("[A-Za-z_]{1,60}")) }

    /**
     * Graph turned the token down (401). A 403 is not this: Outlook also answers ErrorAccessDenied
     * when an admin closed Graph mail access, which no new sign-in changes, and the same token may
     * still serve calendar and contacts; a sign-in missing mail rights is caught when it is refreshed.
     */
    private fun signInRefused(answer: OrbitConnectorHttp.Answer) = answer.status == 401

    /** A refusal no new sign-in changes (a mailbox without Graph access, a policy…), with Graph's code. */
    private fun policy(what: String, email: String, answer: OrbitConnectorHttp.Answer): IllegalStateException =
        IllegalStateException("$what: Outlook refused this for $email" +
            (code(answer)?.let { " ($it)" } ?: "") + "; signing in again will not change it")

    private fun busy(answer: OrbitConnectorHttp.Answer) = answer.status == 429

    /** A body OkHttp never sends twice on its own (a sent mail must not go out again on a dropped answer). */
    private class OneShot(private val bytes: ByteArray, private val type: MediaType) : okhttp3.RequestBody() {
        override fun contentType() = type
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
    }

    /** A mail on its way out: never sent twice by OkHttp itself, and [sending] says once it left. */
    private class Outgoing(private val body: okhttp3.RequestBody, private val sending: OrbitMailSending) : okhttp3.RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: okio.BufferedSink) {
            sending.handedOver = true
            body.writeTo(sink)
        }
    }

    /** Attachments may take a while: their own longer limit, and at most two at a time. */
    private val downloads by lazy {
        OrbitMailAccounts.http.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.MINUTES)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 2 }).build()
    }

    /** One action's requests, sharing one token: refreshed once when Graph refuses it. */
    private class Api(val context: Context, val orbitId: String, val account: OrbitMailAccount) {
        private val mutex = Mutex()
        private var token: String? = null

        private suspend fun token(refused: String?): String = mutex.withLock {
            token?.takeIf { it != refused }
                ?: OrbitMailAccounts.login(context, orbitId, account.id, refused).accessToken.also { token = it }
        }

        private fun request(url: HttpUrl, token: String, method: String, body: okhttp3.RequestBody?, text: Boolean): Request =
            Request.Builder().url(url).header("Authorization", "Bearer $token")
                // Ids that survive moving a message; mail text as plain text, converted by Outlook.
                .header("Prefer", "IdType=\"ImmutableId\"" + if (text) ", outlook.body-content-type=\"text\"" else "")
                .method(method, body).build()

        /**
         * Sends with a fresh token, once more after a 401; then an answer that is not a refusal.
         * A refusal of the sign-in marks the account to be signed in again; a busy Outlook says so.
         */
        private suspend fun <T> send(what: String, make: (String) -> Request, run: suspend (Request) -> Pair<OrbitConnectorHttp.Answer?, T?>): T {
            var current = token(null)
            for (attempt in 0..1) {
                val (answer, value) = run(make(current))
                if (answer == null) return value as T
                if (answer.status == 401 && attempt == 0) { current = token(current); continue }
                if (busy(answer)) throw Busy()
                if (signInRefused(answer)) throw OrbitMailAccounts.refused(context, orbitId, account.id, current)
                if (code(answer) == "ErrorSendAsDenied") throw OrbitMailFromRefused("Outlook does not let ${account.email} send from that address; nothing was sent")
                if (answer.status == 403) throw policy(what, account.email, answer)
                if (answer.status == 404) throw Gone()
                answer.orFail(what)
                error("unreachable")
            }
            error("unreachable")
        }

        /**
         * Calls [url] with [method]: a JSON [json] body or a [mime] message (base64, as Graph takes
         * MIME); fails saying [what] failed. An empty answer is an empty object.
         */
        suspend fun call(what: String, url: HttpUrl, method: String = "GET", json: JSONObject? = null,
            mime: String? = null, text: Boolean = false, maxBody: Long? = null): JSONObject {
            val body = when {
                json != null -> OneShot(json.toString().toByteArray(), JSON_TYPE)
                mime != null -> OneShot(mime.toByteArray(Charsets.US_ASCII), MIME_TYPE)
                method == "GET" -> null
                else -> OneShot(ByteArray(0), JSON_TYPE)
            }
            return send(what, { request(url, it, method, body, text) }) { request ->
                val answer = if (maxBody != null) OrbitConnectorHttp.call(request, maxBody) else OrbitConnectorHttp.call(request)
                if (answer.ok) null to (if (answer.body.isBlank()) JSONObject() else JSONObject(answer.body)) else answer to null
            }
        }

        /** The request that makes Outlook send a mail, keeping in [sending] how far it got. */
        suspend fun deliver(what: String, url: HttpUrl, body: okhttp3.RequestBody, sending: OrbitMailSending) {
            val outgoing = Outgoing(body, sending)
            send(what, { request(url, it, "POST", outgoing, false) }) { request ->
                val answer = OrbitConnectorHttp.call(request)
                if (answer.ok) {
                    sending.accepted = true
                    null to Unit
                } else {
                    // Outlook turned it down, so it did not go out; a server error leaves that open.
                    if (answer.status < 500) sending.handedOver = false
                    answer to null
                }
            }
        }

        /** Streams the raw bytes at [url] into [file]; at most [limit] bytes. */
        suspend fun download(what: String, url: HttpUrl, file: java.io.File, limit: Long): Long =
            send(what, { request(url, it, "GET", null, false) }) { request -> fetchTo(request, file, limit) }
    }

    /** Writes the answer's bytes into [file] as they arrive; a failure answer comes back instead. */
    private suspend fun fetchTo(request: Request, file: java.io.File, limit: Long): Pair<OrbitConnectorHttp.Answer?, Long?> =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call = downloads.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    continuation.resumeWith(runCatching {
                        response.use { r ->
                            if (!r.isSuccessful) {
                                return@use OrbitConnectorHttp.Answer(r.code, r.peekBody(64 * 1024).string(), null) to null
                            }
                            var written = 0L
                            r.body!!.byteStream().use { input ->
                                file.outputStream().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        written += n
                                        check(written <= limit) { "The attachment is larger than 25 MB and was not saved" }
                                        output.write(buffer, 0, n)
                                    }
                                }
                            }
                            null to written
                        }
                    })
                }
            })
        }

    private fun url(vararg segments: String, query: List<Pair<String, String?>> = emptyList()): HttpUrl =
        API.toHttpUrl().newBuilder().apply {
            segments.forEach { addPathSegment(it) }
            query.forEach { (key, value) -> if (value != null) addQueryParameter(key, value) }
        }.build()

    /** Checks a new sign-in: the token opens this account's mailbox over Graph. */
    suspend fun verify(email: String, accessToken: String) {
        val answer = OrbitConnectorHttp.call(Request.Builder().url(url("mailFolders", "inbox", query = listOf("\$select" to "id")))
            .header("Authorization", "Bearer $accessToken").get().build())
        if (busy(answer)) throw Busy()
        if (signInRefused(answer)) throw OrbitMailAuthError(OrbitMailAuthError.Kind.REFUSED, email)
        if (answer.status == 403 || answer.status == 404) throw policy("Checking the mailbox", email, answer)
        answer.orFail("Checking the mailbox")
    }

    // ---- ids and folders ----

    private fun idOf(account: OrbitMailAccount, messageId: String): String =
        Base64.encodeToString("${account.id}:$messageId".toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun messageId(account: OrbitMailAccount, id: String): String {
        val parts = runCatching {
            String(Base64.decode(id.trim(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
        }.getOrNull()?.split(':', limit = 2)?.takeIf { it.size == 2 && ID.matches(it[1]) }
            ?: throw IllegalArgumentException("Unknown message id; use an id from list, search or read")
        require(parts[0] == account.id) { "That id belongs to another mailbox; pass the account it came from" }
        return parts[1]
    }

    private fun messageIds(account: OrbitMailAccount, ids: List<String>): List<String> {
        require(ids.isNotEmpty()) { "Give id (one or more, separated by commas)" }
        require(ids.size <= OrbitMailBox.MAX_IDS) { "At most ${OrbitMailBox.MAX_IDS} messages at once" }
        return ids.map { messageId(account, it) }.distinct()
    }

    /** Where to look: a folder id (none for all mail) and the name shown for it. */
    private class Box(val folderId: String?, val name: String)

    private fun values(answer: JSONObject): List<JSONObject> {
        val array = answer.optJSONArray("value") ?: JSONArray()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    /** A folder by its path from the top ("Inbox/Projects"), as IMAP named it. */
    private class Folder(val id: String, val path: String)

    private const val MAX_FOLDERS = 500
    private const val MAX_DEPTH = 10

    /** The folders under [parent] (the top when null), every page, with how many folders each has inside. */
    private suspend fun childrenOf(api: Api, parent: Folder?): List<Pair<Folder, Int>> {
        val query = listOf("\$top" to "250", "\$select" to "id,displayName,childFolderCount")
        var link: HttpUrl? = if (parent == null) url("mailFolders", query = query) else url("mailFolders", parent.id, "childFolders", query = query)
        val found = mutableListOf<Pair<Folder, Int>>()
        while (link != null && found.size < MAX_FOLDERS) {
            val current: HttpUrl = link
            val answer = api.call("Reading folders", current)
            values(answer).mapNotNullTo(found) { json ->
                val id = json.optString("id").takeIf { ID.matches(it) } ?: return@mapNotNullTo null
                val name = json.optString("displayName").trim().ifEmpty { return@mapNotNullTo null }
                Folder(id, if (parent == null) name else "${parent.path}/$name") to json.optInt("childFolderCount")
            }
            // Graph's own next page of a folder list (it may spell the path its own way), on Graph only.
            link = answer.optString("@odata.nextLink").toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.host == HOST && it.port == 443 && it.encodedPath.startsWith("/v1.0/me/mailfolders", ignoreCase = true)
            }
        }
        return found
    }

    /** Every folder of the mailbox, subfolders included, level by level (up to [MAX_FOLDERS]). */
    private suspend fun allFolders(api: Api): List<Folder> {
        val found = mutableListOf<Folder>()
        var level = listOf<Folder?>(null)
        var depth = 0
        while (level.isNotEmpty() && found.size < MAX_FOLDERS && depth++ < MAX_DEPTH) {
            val children = coroutineScope { level.map { async { childrenOf(api, it) } }.awaitAll() }.flatten()
                .take(MAX_FOLDERS - found.size)
            found += children.map { it.first }
            level = children.filter { it.second > 0 }.map { it.first }
        }
        return found
    }

    /** The ids of Outlook's own folders [names] that this mailbox has (an account may have no Archive). */
    private suspend fun ownFolders(api: Api, names: Collection<String> = ROLES.keys): Map<String, String> = coroutineScope {
        names.map { name ->
            async {
                try {
                    name to api.call("Reading folders", url("mailFolders", name, query = listOf("\$select" to "id"))).optString("id")
                } catch (e: Gone) {
                    null
                }
            }
        }.awaitAll().filterNotNull().filter { it.second.isNotEmpty() }.toMap()
    }

    suspend fun folders(context: Context, orbitId: String, account: OrbitMailAccount): JSONArray {
        val api = Api(context, orbitId, account)
        val (own, top) = coroutineScope {
            val own = async { ownFolders(api) }
            val top = async { allFolders(api) }
            own.await() to top.await()
        }
        val ownIds = own.values.toSet()
        return JSONArray().apply {
            ROLES.forEach { (name, role) -> if (name in own) put(JSONObject().put("name", ROLE_NAMES.getValue(name)).put("role", role)) }
            put(JSONObject().put("name", ALL).put("role", "all"))
            top.filter { it.id !in ownIds }.sortedBy { it.path.lowercase() }
                .forEach { put(JSONObject().put("name", it.path)) }
        }
    }

    /**
     * A folder by role word, Outlook's own name, or a folder's path ("Inbox/Projects", or a
     * subfolder's own name when only one folder has it); only the last needs the list.
     */
    private suspend fun box(api: Api, name: String?, fallback: String): Box {
        val wanted = name?.trim().orEmpty().ifEmpty { fallback }
        val lower = wanted.lowercase()
        ROLES.entries.firstOrNull { (key, role) -> role == lower || key == lower || ROLE_NAMES[key].equals(wanted, true) }
            ?.let { return Box(it.key, ROLE_NAMES.getValue(it.key)) }
        if (lower == "all" || wanted.equals(ALL, true)) return Box(null, ALL)
        val folders = allFolders(api)
        val folder = folders.firstOrNull { it.path == wanted }
            ?: folders.firstOrNull { it.path.equals(wanted, true) }
            ?: folders.filter { it.path.substringAfterLast('/').equals(wanted, true) }.singleOrNull()
            ?: throw IllegalArgumentException("No folder \"$wanted\"; see action=folders")
        return Box(folder.id, folder.path)
    }

    // ---- reading ----

    /** One Graph recipient as "Name <a@b>". */
    private fun address(json: JSONObject?): String {
        val email = json?.optJSONObject("emailAddress") ?: return ""
        val addr = email.optString("address").trim()
        val name = email.optString("name").trim().takeIf { it.isNotEmpty() && !it.equals(addr, true) }
        if (addr.isEmpty()) return name.orEmpty()
        return runCatching { OrbitMailBox.shown(InternetAddress(addr, name, "UTF-8")) }.getOrDefault(addr)
    }

    private fun addresses(array: JSONArray?): String =
        (0 until (array?.length() ?: 0)).map { address(array!!.optJSONObject(it)) }.filter { it.isNotEmpty() }.joinToString(", ")

    private fun internetAddresses(array: JSONArray?): Array<InternetAddress> =
        (0 until (array?.length() ?: 0)).mapNotNull { i ->
            array!!.optJSONObject(i)?.optJSONObject("emailAddress")?.let { email ->
                runCatching {
                    InternetAddress(email.optString("address").trim(), email.optString("name").trim().ifEmpty { null }, "UTF-8")
                }.getOrNull()
            }
        }.toTypedArray()

    private fun instant(value: String?): Date? =
        value?.takeIf { it.isNotEmpty() }?.let { runCatching { Date.from(Instant.parse(it)) }.getOrNull() }

    private fun date(message: JSONObject): String =
        (instant(message.optString("receivedDateTime")) ?: instant(message.optString("sentDateTime")))
            ?.let { OrbitMailBox.dateFormat.format(it) }.orEmpty()

    private fun summary(account: OrbitMailAccount, message: JSONObject): JSONObject? {
        val id = message.optString("id").takeIf { ID.matches(it) } ?: return null
        return JSONObject()
            .put("id", idOf(account, id))
            .put("from", address(message.optJSONObject("from")))
            .put("subject", message.optString("subject"))
            .put("date", date(message))
            .put("unread", !message.optBoolean("isRead", true))
            .put("has_attachments", message.optBoolean("hasAttachments"))
    }

    /** What a page was asked for: a next page only continues the same folder, words and unread choice. */
    private fun pageContext(account: OrbitMailAccount, box: Box, search: String?, unreadOnly: Boolean): String =
        listOf(account.id, box.folderId ?: "all", search.orEmpty(), unreadOnly.toString()).joinToString("\n")

    /** A next page as Graph names it, with what it continues, handed to the model as an opaque word. */
    private fun nextBefore(link: String?, context: String): String? {
        val url = link?.toHttpUrlOrNull() ?: return null
        if (!pageLink(url)) return null
        val word = JSONObject().put("l", link).put("c", context).toString()
        return Base64.encodeToString(word.toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    /** A next page link that can only be a page of this mailbox's messages. */
    private fun pageLink(url: HttpUrl): Boolean = url.isHttps && url.host == HOST && url.port == 443 &&
        url.encodedPath.startsWith("/v1.0/me/") && url.encodedPath.endsWith("/messages")

    private fun pageOf(before: String, context: String): HttpUrl {
        val word = runCatching {
            String(Base64.decode(before.trim(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
        }.getOrNull()?.takeIf { it.length <= 12_000 }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val link = word?.optString("l")?.toHttpUrlOrNull()
        require(word != null && link != null && pageLink(link)) { "before must be a next_before from list or search" }
        require(word.optString("c") == context) {
            "That next_before belongs to another folder, query or unread choice; ask with the same ones it came with"
        }
        return link
    }

    /** One page of messages as Graph lists them, with the [select]ed fields, and the word for the next page. */
    private suspend fun listed(api: Api, box: Box, search: String?, unreadOnly: Boolean, limit: Int, before: String?,
        select: String): Pair<JSONObject, String?> {
        val take = limit.coerceIn(1, OrbitMailBox.MAX_LIST)
        val context = pageContext(api.account, box, search, unreadOnly)
        val url = before?.trim()?.takeIf { it.isNotEmpty() }?.let { pageOf(it, context) } ?: run {
            val segments = if (box.folderId == null) arrayOf("messages") else arrayOf("mailFolders", box.folderId, "messages")
            val query = mutableListOf("\$top" to take.toString(), "\$select" to select)
            if (search != null) {
                // Graph's search words (from:, subject:, hasattachments:true…); it sorts by date itself
                // and takes no filter alongside, so unread is picked out below.
                query += "\$search" to "\"" + search.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            } else {
                query += "\$orderby" to "receivedDateTime desc"
                // Graph wants the sorted field in the filter too, and first.
                if (unreadOnly) query += "\$filter" to "receivedDateTime ge 1900-01-01T00:00:00Z and isRead eq false"
            }
            url(*segments, query = query)
        }
        val listed = try {
            api.call("Reading mail", url)
        } catch (e: Gone) {
            throw IllegalArgumentException("No folder \"${box.name}\" in this mailbox; see action=folders")
        }
        return listed to nextBefore(listed.optString("@odata.nextLink"), context)
    }

    private suspend fun page(api: Api, box: Box, search: String?, unreadOnly: Boolean, limit: Int, before: String?): JSONObject {
        val (listed, next) = listed(api, box, search, unreadOnly, limit, before, SUMMARY)
        val messages = values(listed).filter { !(search != null && unreadOnly && it.optBoolean("isRead", true)) }
            .mapNotNull { summary(api.account, it) }
        return JSONObject().put("account", api.account.email).put("folder", box.name)
            .put("messages", JSONArray().apply { messages.forEach { put(it) } })
            .apply { next?.let { put("next_before", it) } }
    }

    suspend fun list(context: Context, orbitId: String, account: OrbitMailAccount, folderName: String?, limit: Int,
        unreadOnly: Boolean, before: String?): JSONObject {
        val api = Api(context, orbitId, account)
        return page(api, box(api, folderName, "inbox"), null, unreadOnly, limit, before)
    }

    /** Outlook's search words (from:, subject:, hasattachments:true…), over all mail by default. */
    suspend fun search(context: Context, orbitId: String, account: OrbitMailAccount, query: String, folderName: String?,
        limit: Int, unreadOnly: Boolean, before: String?): JSONObject {
        require(query.isNotBlank()) { "Give query" }
        val api = Api(context, orbitId, account)
        return page(api, box(api, folderName, "all"), query.trim(), unreadOnly, limit, before)
    }

    private suspend fun attachments(api: Api, messageId: String): List<JSONObject> =
        values(api.call("Reading mail", url("messages", messageId, "attachments",
            query = listOf("\$select" to "id,name,contentType,size,isInline"))))

    /** An Outlook item (a mail, an event or a contact) rather than a file. */
    private fun isItem(attachment: JSONObject) = attachment.optString("@odata.type").endsWith("itemAttachment")

    /** An item's type is only known once its bytes are here (MIME, iCalendar or vCard). */
    private const val ITEM_TYPE = "outlook-item (a mail, event or contact)"

    private fun fileName(attachment: JSONObject, index: Int): String =
        attachment.optString("name").trim().ifEmpty { if (isItem(attachment)) "item-$index" else "attachment-$index" }

    private fun typeOf(attachment: JSONObject): String =
        if (isItem(attachment)) ITEM_TYPE
        else attachment.optString("contentType").substringBefore(';').trim().lowercase().ifEmpty { "application/octet-stream" }

    /** What a saved item is, from how its bytes begin: an event, a contact, or else a mail. */
    private fun itemKind(file: java.io.File): Pair<String, String> {
        val head = runCatching {
            file.inputStream().use { input -> ByteArray(256).let { String(it, 0, input.read(it).coerceAtLeast(0)) } }
        }.getOrDefault("").trimStart('\uFEFF', ' ', '\r', '\n', '\t').uppercase()
        return when {
            head.startsWith("BEGIN:VCALENDAR") -> ".ics" to "text/calendar"
            head.startsWith("BEGIN:VCARD") -> ".vcf" to "text/vcard"
            else -> ".eml" to "message/rfc822"
        }
    }

    private suspend fun full(api: Api, messageId: String, select: String, text: Boolean = true): JSONObject =
        api.call("Reading mail", url("messages", messageId, query = listOf("\$select" to select)), text = text,
            maxBody = 16L * 1024 * 1024)

    /** The text Outlook made of the message, up to what is kept. */
    private fun body(message: JSONObject): OrbitMailBox.Text {
        val text = message.optJSONObject("body")?.optString("content").orEmpty().replace("\r\n", "\n")
        val keep = OrbitMailBox.MAX_TEXT_BYTES / 2
        return if (text.length > keep) OrbitMailBox.Text(text.take(keep), true) else OrbitMailBox.Text(text.trim(), false)
    }

    /** One message: who, when, its text (a window of it) and its attachments. Reading does not mark it read. */
    suspend fun read(context: Context, orbitId: String, account: OrbitMailAccount, id: String, startChar: Int,
        maxChars: Int): JSONObject {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        val (message, attachments) = coroutineScope {
            val message = async {
                full(api, messageId, "subject,from,toRecipients,ccRecipients,receivedDateTime,sentDateTime,isRead,parentFolderId,body")
            }
            val attachments = async { attachments(api, messageId) }
            message.await() to attachments.await()
        }
        val folder = message.optString("parentFolderId").takeIf { ID.matches(it) }?.let { folderId ->
            try {
                api.call("Reading folders", url("mailFolders", folderId, query = listOf("\$select" to "displayName")))
                    .optString("displayName")
            } catch (e: Gone) {
                null
            }
        }.orEmpty()
        val text = body(message)
        val body = text.value
        val from = (startChar - 1).coerceIn(0, body.length)
        val to = (from + maxChars).coerceAtMost(body.length)
        return JSONObject().put("account", account.email).put("id", id).put("folder", folder)
            .put("from", address(message.optJSONObject("from"))).put("to", addresses(message.optJSONArray("toRecipients")))
            .apply { addresses(message.optJSONArray("ccRecipients")).takeIf { it.isNotEmpty() }?.let { put("cc", it) } }
            .put("date", date(message))
            .put("subject", message.optString("subject"))
            .put("unread", !message.optBoolean("isRead", true))
            .put("body", body.substring(from, to))
            .put("body_chars", body.length)
            .apply { if (to < body.length) put("next_start_char", to + 1) }
            .apply { if (text.truncated) put("body_truncated", "The mail is longer than what can be read here; the rest is only in the user's mail app") }
            .put("attachments", JSONArray().apply {
                attachments.forEachIndexed { i, attachment ->
                    put(JSONObject().put("index", i + 1).put("name", fileName(attachment, i + 1)).put("type", typeOf(attachment))
                        .apply { attachment.optLong("size").takeIf { it > 0 }?.let { put("size", it) } })
                }
            })
    }

    /** Saves attachment [index] of a message into the Orbit's folder (mail/…); returns where. */
    suspend fun saveAttachment(context: Context, orbitId: String, account: OrbitMailAccount, id: String, index: Int,
        into: java.io.File? = null): JSONObject {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        val attachments = attachments(api, messageId)
        val attachment = attachments.getOrNull(index - 1) ?: throw IllegalArgumentException(
            "No attachment $index; this message has ${attachments.size}")
        check(!attachment.optString("@odata.type").endsWith("referenceAttachment")) {
            "This attachment is a link to a file stored online, not a file in the mail; it cannot be saved"
        }
        check(attachment.optLong("size") <= OrbitMailBox.MAX_ATTACHMENT_BYTES) { "The attachment is larger than 25 MB and was not saved" }
        val attachmentId = attachment.optString("id").takeIf { ID.matches(it) }
            ?: throw IllegalStateException("This attachment cannot be downloaded")
        val named = OrbitMailBox.attachmentFile(context, orbitId, fileName(attachment, index), index, into)
        // Saved under a temporary name; the file appears only once it is complete.
        val partial = java.io.File(named.parentFile, ".${named.name}.part")
        var file = named
        var type = typeOf(attachment)
        val written = try {
            val count = api.download("Saving the attachment", url("messages", messageId, "attachments", attachmentId, "\$value"),
                partial, OrbitMailBox.MAX_ATTACHMENT_BYTES)
            if (isItem(attachment)) {
                val (extension, kind) = itemKind(partial)
                type = kind
                if (!named.name.endsWith(extension, true)) file = java.io.File(named.parentFile, named.name + extension)
            }
            check(partial.renameTo(file)) { "Could not save the attachment" }
            count
        } catch (e: Exception) {
            partial.delete()
            named.parentFile?.delete()
            throw e
        }
        return JSONObject().put("saved", true).put("path", file.absolutePath).put("name", file.name)
            .put("size", written).put("type", type)
    }

    // ---- changing ----

    /** Runs [change] on each message, a few at a time (HTTP keeps at most a few requests going). */
    private suspend fun each(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>,
        change: suspend (Api, String) -> Unit): Int {
        val messageIds = messageIds(account, ids)
        val api = Api(context, orbitId, account)
        coroutineScope { messageIds.map { async { change(api, it) } }.awaitAll() }
        return messageIds.size
    }

    suspend fun mark(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>, read: Boolean): Int =
        each(context, orbitId, account, ids) { api, messageId -> setRead(api, messageId, read) }

    private suspend fun setRead(api: Api, messageId: String, read: Boolean) {
        api.call("Changing mail", url("messages", messageId), "PATCH", json = JSONObject().put("isRead", read))
    }

    /** Moves messages into the Archive folder. */
    suspend fun archive(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>): Int =
        each(context, orbitId, account, ids) { api, messageId ->
            api.call("Archiving mail", url("messages", messageId, "move"), "POST", json = JSONObject().put("destinationId", "archive"))
        }

    // ---- writing ----

    /** The mail's References header, on one line. */
    private fun referencesOf(message: JSONObject): String? = message.optJSONArray("internetMessageHeaders")?.let { headers ->
        (0 until headers.length()).mapNotNull { headers.optJSONObject(it) }
            .firstOrNull { it.optString("name").equals("References", true) }
            ?.optString("value")?.replace(Regex("[\\r\\n]+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
    }

    suspend fun composeReply(context: Context, orbitId: String, account: OrbitMailAccount, id: String, all: Boolean,
        draft: OrbitMailBox.Draft, english: Boolean): OrbitMailBox.Composed {
        val messageId = messageId(account, id)
        // Checked before anything connects.
        OrbitMailBox.addressList(draft.to)
        OrbitMailBox.addressList(draft.cc)
        OrbitMailBox.addressList(draft.bcc)
        val api = Api(context, orbitId, account)
        // The address the mail came to is only looked for when it may be an alias to answer from.
        val seek = draft.from == null && account.aliases.isNotEmpty()
        val message = full(api, messageId, "subject,from,replyTo,toRecipients,ccRecipients,${if (seek) "bccRecipients," else ""}receivedDateTime,sentDateTime," +
            "internetMessageId,internetMessageHeaders,body")
        // The original's addresses and thread headers are enough for the reply's recipients, subject and thread.
        val original = MimeMessage(OrbitMailBox.session(account.email))
        internetAddresses(JSONArray().put(message.optJSONObject("from") ?: JSONObject())).firstOrNull()?.let { original.setFrom(it) }
        internetAddresses(message.optJSONArray("replyTo")).takeIf { it.isNotEmpty() }?.let { original.replyTo = it }
        internetAddresses(message.optJSONArray("toRecipients")).takeIf { it.isNotEmpty() }
            ?.let { original.setRecipients(Message.RecipientType.TO, it) }
        internetAddresses(message.optJSONArray("ccRecipients")).takeIf { it.isNotEmpty() }
            ?.let { original.setRecipients(Message.RecipientType.CC, it) }
        original.setSubject(message.optString("subject"), "UTF-8")
        message.optString("internetMessageId").replace(Regex("[\\r\\n]+"), " ").trim().takeIf { it.isNotEmpty() }
            ?.let { original.setHeader("Message-ID", it) }
        referencesOf(message)?.let { original.setHeader("References", it) }

        val quote = OrbitMailBox.quoted(body(message).value, address(message.optJSONObject("from")), date(message), english)
        fun plain(array: JSONArray?) = internetAddresses(array).map { it.address.orEmpty() }
        val alias = if (seek) account.aliasFor(plain(JSONArray().put(message.optJSONObject("from") ?: JSONObject())),
            listOf("toRecipients", "ccRecipients", "bccRecipients").flatMap { plain(message.optJSONArray(it)) }) else null
        return OrbitMailBox.replyTo(account, original, all, draft, quote, id, alias)
    }

    /** [composed] as Graph takes a MIME message: base64 of the whole message. */
    private fun mime(account: OrbitMailAccount, composed: OrbitMailBox.Composed): String {
        val out = ByteArrayOutputStream()
        OrbitMailBox.mime(OrbitMailBox.session(account.email), account, composed).writeTo(out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** Files larger than this together do not fit in one request to Graph (4 MB, and base64 adds a third). */
    private const val INLINE_FILES = 2L * 1024 * 1024
    /** A larger file goes up in parts of this size; Graph wants a multiple of 320 KB. */
    private const val CHUNK = 10 * 320 * 1024

    /** Sends [composed] as it is (Outlook keeps a copy in Sent Items). */
    suspend fun send(context: Context, orbitId: String, account: OrbitMailAccount, composed: OrbitMailBox.Composed,
        sending: OrbitMailSending = OrbitMailSending()) {
        val api = Api(context, orbitId, account)
        // From an alias it goes through a draft too, which shows whether Outlook keeps that sender.
        if (composed.from == null && composed.files.sumOf { it.file.length() } <= INLINE_FILES) {
            api.deliver("Sending mail", url("sendMail"), OneShot(mime(account, composed).toByteArray(Charsets.US_ASCII), MIME_TYPE), sending)
            return
        }
        val draft = draftWithFiles(api, composed)
        try {
            api.deliver("Sending mail", url("messages", draft, "send"), OneShot(ByteArray(0), JSON_TYPE), sending)
        } finally {
            if (!sending.handedOver) drop(api, draft)
        }
    }

    /**
     * A draft of [composed] with all its files; returns its id. Files too large for one request go on it one
     * by one. A draft that could not be finished is removed again.
     */
    private suspend fun draftWithFiles(api: Api, composed: OrbitMailBox.Composed): String {
        val whole = composed.files.sumOf { it.file.length() } <= INLINE_FILES
        val first = if (whole) composed else OrbitMailBox.Composed(composed.to, composed.cc, composed.bcc, composed.subject, composed.body, composed.quote,
            composed.inReplyTo, composed.references, composed.answerId, from = composed.from)
        val saved = api.call("Saving the draft", url("messages"), "POST", mime = mime(api.account, first))
        val id = saved.optString("id")
        check(ID.matches(id)) { "Outlook did not name the draft" }
        var done = false
        try {
            composed.from?.let { keepSender(api, id, saved, it) }
            if (!whole) composed.files.forEach { attach(api, id, it) }
            done = true
            return id
        } finally {
            if (!done) drop(api, id)
        }
    }

    /**
     * Makes sure the draft [id], [saved] a moment ago, still has [alias] as its sender, asking for it once
     * more. Outlook may put the main address back, which must not go out without the user knowing.
     */
    private suspend fun keepSender(api: Api, id: String, saved: JSONObject, alias: String) {
        if (sentFrom(saved, alias)) return
        val from = JSONObject().put("from", JSONObject().put("emailAddress", JSONObject().put("address", alias)))
        if (sentFrom(api.call("Setting the sender", url("messages", id), "PATCH", json = from), alias)) return
        throw OrbitMailFromRefused("Outlook did not keep the alias as the sender; nothing was sent")
    }

    /** Whether [message], as Graph gives it, has [address] as its sender. */
    internal fun sentFrom(message: JSONObject, address: String): Boolean =
        message.optJSONObject("from")?.optJSONObject("emailAddress")?.optString("address").equals(address, true)

    /** Removes a draft this app just made. */
    private suspend fun drop(api: Api, id: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        runCatching { kotlinx.coroutines.withTimeoutOrNull(10_000) { api.call("Removing the draft", url("messages", id), "DELETE") } }
        Unit
    }

    /** Puts [file] on the draft [id], in parts through an upload session. */
    private suspend fun attach(api: Api, id: String, file: OrbitMailFile) {
        val size = file.file.length()
        val item = JSONObject().put("name", file.name).put("contentType", file.type)
        if (size <= INLINE_FILES) {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { file.file.readBytes() }
            api.call("Adding a file", url("messages", id, "attachments"), "POST", json = item
                .put("@odata.type", "#microsoft.graph.fileAttachment").put("contentBytes", Base64.encodeToString(bytes, Base64.NO_WRAP)))
            return
        }
        val session = api.call("Adding a file", url("messages", id, "attachments", "createUploadSession"), "POST",
            json = JSONObject().put("AttachmentItem", item.put("attachmentType", "file").put("size", size)))
        // The address carries its own permission and takes no sign-in; only Microsoft's own hosts are used.
        val target = session.optString("uploadUrl").toHttpUrlOrNull()?.takeIf { url ->
            url.isHttps && listOf("office.com", "office365.com", "outlook.com", "microsoft.com", "live.com").any { url.host.endsWith(".$it") }
        } ?: error("Outlook gave no place for the file")
        java.io.RandomAccessFile(file.file, "r").use { input ->
            var at = 0L
            while (at < size) {
                val part = ByteArray(minOf(CHUNK.toLong(), size - at).toInt())
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { input.seek(at); input.readFully(part) }
                val answer = OrbitConnectorHttp.call(Request.Builder().url(target)
                    .header("Content-Range", "bytes $at-${at + part.size - 1}/$size")
                    .put(OneShot(part, "application/octet-stream".toMediaType())).build(), client = downloads)
                answer.orFail("Adding a file")
                at += part.size
            }
        }
    }

    // ---- the mail page ----

    suspend fun mailFolders(context: Context, orbitId: String, account: OrbitMailAccount): List<OrbitMailFolder> {
        val listed = folders(context, orbitId, account)
        return (0 until listed.length()).map { listed.getJSONObject(it) }
            .map { OrbitMailFolder(it.optString("name"), it.optString("role").ifEmpty { null }) }
    }

    private fun mailItem(account: OrbitMailAccount, message: JSONObject): OrbitMailItem? {
        val id = message.optString("id").takeIf { ID.matches(it) } ?: return null
        return OrbitMailItem(
            id = idOf(account, id), box = account.id, from = address(message.optJSONObject("from")),
            to = addresses(message.optJSONArray("toRecipients")), subject = message.optString("subject"),
            date = (instant(message.optString("receivedDateTime")) ?: instant(message.optString("sentDateTime")))?.time ?: 0L,
            unread = !message.optBoolean("isRead", true), attachments = message.optBoolean("hasAttachments"),
            preview = message.optString("bodyPreview"), quiet = message.optString("inferenceClassification") == "other",
        )
    }

    /** The trash and the junk folder of each account, by id. */
    private val aside = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    /** How many pages with nothing but such mail are passed over at once. */
    private const val PASSED = 4

    /** A page of [folderName], or of what [query] finds there. Graph's list of all mail has the trash and the junk in it; here it has not. */
    suspend fun mailPage(context: Context, orbitId: String, account: OrbitMailAccount, folderName: String, query: String?,
        before: String?): OrbitMailList {
        val api = Api(context, orbitId, account)
        val box = box(api, folderName, "inbox")
        val left = if (box.folderId != null || query != null) emptySet()
            else aside[account.id] ?: ownFolders(api, listOf("deleteditems", "junkemail")).values.toSet().also { aside[account.id] = it }
        var from = before
        repeat(PASSED) {
            val (page, next) = listed(api, box, query, unreadOnly = false, OrbitMailBox.MAX_LIST, from, ITEM)
            val items = values(page).filter { it.optString("parentFolderId") !in left }.mapNotNull { mailItem(account, it) }
            if (left.isEmpty() || items.isNotEmpty() || next == null) return OrbitMailList(items, next)
            from = next
        }
        return OrbitMailList(emptyList(), from)
    }

    suspend fun mailItems(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>): Map<String, OrbitMailItem> = coroutineScope {
        val api = Api(context, orbitId, account)
        ids.map { id ->
            async {
                try {
                    mailItem(account, api.call("Reading mail", url("messages", messageId(account, id), query = listOf("\$select" to ITEM))))?.let { id to it }
                } catch (e: Gone) {
                    null
                }
            }
        }.awaitAll().filterNotNull().toMap()
    }

    /** The junk folder of each account, by id, as it is asked for once. */
    private val junkFolders = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The id of the junk folder; "" when there is none, null when that cannot be told now. */
    private suspend fun junkFolder(api: Api): String? {
        junkFolders[api.account.id]?.let { return it }
        val id = try {
            api.call("Reading folders", url("mailFolders", "junkemail", query = listOf("\$select" to "id"))).optString("id")
        } catch (e: Gone) {
            ""
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        junkFolders[api.account.id] = id
        return id
    }

    suspend fun mailOpen(context: Context, orbitId: String, account: OrbitMailAccount, id: String): OrbitMailContent {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        val (message, attachments, junkFolder) = coroutineScope {
            val message = async {
                full(api, messageId, "subject,from,replyTo,toRecipients,ccRecipients,bccRecipients,receivedDateTime,sentDateTime,isRead," +
                    "internetMessageId,internetMessageHeaders,parentFolderId,body", text = false)
            }
            val attachments = async { attachments(api, messageId) }
            val junk = async { junkFolder(api) }
            Triple(message.await(), attachments.await(), junk.await())
        }
        val body = message.optJSONObject("body")
        val raw = body?.optString("content").orEmpty()
        val keep = OrbitMailBox.MAX_TEXT_BYTES
        val kept = OrbitMailBox.Text(raw.take(keep), raw.length > keep)
        val html = kept.takeIf { body?.optString("contentType").equals("html", true) && it.value.isNotBlank() }
        val text = OrbitMailBox.text(if (html == null) kept else null, html)
        return OrbitMailContent(
            id = id, box = account.id, from = address(message.optJSONObject("from")), to = addresses(message.optJSONArray("toRecipients")),
            cc = addresses(message.optJSONArray("ccRecipients")), replyTo = addresses(message.optJSONArray("replyTo")),
            bcc = addresses(message.optJSONArray("bccRecipients")),
            subject = message.optString("subject"),
            date = (instant(message.optString("receivedDateTime")) ?: instant(message.optString("sentDateTime")))?.time ?: 0L,
            unread = !message.optBoolean("isRead", true), text = text.value, html = html?.value, truncated = kept.truncated,
            attachments = attachments.mapIndexed { i, attachment ->
                OrbitMailAttachment(i + 1, fileName(attachment, i + 1), typeOf(attachment), attachment.optLong("size"),
                    inline = attachment.optBoolean("isInline") && typeOf(attachment).startsWith("image/"))
            },
            messageId = message.optString("internetMessageId").trim(), references = referencesOf(message).orEmpty(),
            junk = isJunk(message, junkFolder),
        )
    }

    /** [folder] as [junkFolder] tells it. */
    private fun isJunk(message: JSONObject, folder: String?) = folder == null || message.optString("parentFolderId") == folder

    suspend fun mailJunk(context: Context, orbitId: String, account: OrbitMailAccount, id: String): Boolean = coroutineScope {
        val api = Api(context, orbitId, account)
        val folder = async { junkFolder(api) }
        isJunk(api.call("Reading mail", url("messages", messageId(account, id), query = listOf("\$select" to "parentFolderId"))), folder.await())
    }

    /** The pictures named by [cids]; one over [maxBytes], or past [totalBytes] together, is left out. */
    suspend fun mailPictures(context: Context, orbitId: String, account: OrbitMailAccount, id: String, cids: Set<String>,
        maxBytes: Int, totalBytes: Int): Map<String, OrbitMailPicture> {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        var total = 0L
        // Outlook names a picture's Content-ID only on the attachment itself.
        val wanted = attachments(api, messageId).filter { attachment ->
            val size = attachment.optLong("size")
            typeOf(attachment).startsWith("image/") && size in 1..maxBytes.toLong() && ID.matches(attachment.optString("id")) &&
                (total + size <= totalBytes).also { if (it) total += size }
        }
        return coroutineScope {
            wanted.map { attachment ->
                async {
                    val whole = api.call("Reading mail", url("messages", messageId, "attachments", attachment.optString("id")),
                        maxBody = maxBytes * 3L / 2 + 64 * 1024)
                    val cid = whole.optString("contentId").trim().removePrefix("<").removeSuffix(">")
                    if (cid in cids) cid to OrbitMailPicture(typeOf(attachment), Base64.decode(whole.optString("contentBytes"), Base64.DEFAULT))
                    else null
                }
            }.awaitAll().filterNotNull().toMap()
        }
    }

    /**
     * [each] with a result for every message: those that failed, and why. One that is not there any more
     * needs nothing done.
     */
    private suspend fun eachAlone(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>,
        change: suspend (Api, String) -> Unit): Map<String, Exception> {
        val messages = ids.zip(ids.map { messageId(account, it) })
        val api = Api(context, orbitId, account)
        // A few at a time: a mail the user opens meanwhile does not wait behind all of them.
        return messages.chunked(4).flatMap { some -> coroutineScope {
            some.map { (id, messageId) ->
                async {
                    try {
                        change(api, messageId)
                        null
                    } catch (e: Gone) {
                        null
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        id to e
                    }
                }
            }.awaitAll().filterNotNull()
        } }.toMap()
    }

    suspend fun mailMark(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>, read: Boolean): Map<String, Exception> =
        eachAlone(context, orbitId, account, ids) { api, messageId -> setRead(api, messageId, read) }

    /** Moves mail to the inbox, the trash or the archive ([OrbitMailRoles]). */
    suspend fun mailMove(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>, role: String): Map<String, Exception> {
        val folder = ROLES.entries.firstOrNull { it.value == role }?.key ?: throw IllegalArgumentException("Folder not found: $role")
        return eachAlone(context, orbitId, account, ids) { api, messageId ->
            api.call("Moving mail", url("messages", messageId, "move"), "POST", json = JSONObject().put("destinationId", folder))
        }
    }
}
