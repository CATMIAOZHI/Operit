package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Date
import javax.mail.internet.ContentType
import javax.mail.internet.InternetAddress
import javax.mail.internet.MailDateFormat
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility

/**
 * Gmail's mail actions over its HTTPS API (gmail.googleapis.com, port 443), with the same sign-in
 * as before (the full-mail scope covers the API too). Unlike IMAP and SMTP this also works on
 * networks that close the mail ports. Answers have the same shape as [OrbitMailBox]'s, so the
 * model sees no difference; a message id names the account and Gmail's message id.
 */
internal object OrbitGmailBox {
    private const val API = "https://gmail.googleapis.com/gmail/v1/users/me"
    /** The same actions for a mail too large for a JSON request. */
    private const val UPLOAD = "https://gmail.googleapis.com/upload/gmail/v1/users/me"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    /** Gmail's own folders (labels), by the role words the tool uses. */
    private val ROLES = linkedMapOf("INBOX" to "inbox", "SENT" to "sent", "DRAFT" to "drafts", "SPAM" to "spam", "TRASH" to "trash")
    private val MARKED = listOf("STARRED", "IMPORTANT")
    private const val ALL = "All Mail"
    private const val ARCHIVE = "Archive"
    /** What "archive" lists: mail out of the inbox that is not sent or a draft. */
    private const val ARCHIVE_QUERY = "-in:inbox -in:sent -in:drafts"
    /** A text part kept in Gmail's attachment store is fetched only up to this size. */
    private const val MAX_STORED_TEXT = 4L * 1024 * 1024

    /** Gmail no longer has the message (404). */
    private class Gone : IllegalStateException("That message is no longer there; list or search again")

    // ---- requests ----

    /**
     * Google's reasons for a refusal, the specific ones (details[].reason, errors[].reason) before
     * the general status (PERMISSION_DENIED…), for telling refusals apart and naming them.
     */
    private fun reasons(answer: OrbitConnectorHttp.Answer): Set<String> {
        val error = runCatching { JSONObject(answer.body).optJSONObject("error") }.getOrNull() ?: return emptySet()
        val found = linkedSetOf<String>()
        listOf("details", "errors").forEach { key ->
            error.optJSONArray(key)?.let { list ->
                for (i in 0 until list.length()) list.optJSONObject(i)?.optString("reason")?.takeIf { it.isNotEmpty() }?.let { found += it }
            }
        }
        error.optString("status").takeIf { it.isNotEmpty() }?.let { found += it }
        return found
    }

    /** Whether a 401/403 means the sign-in itself (a new sign-in fixes it), rather than a policy. */
    private fun signInRefused(answer: OrbitConnectorHttp.Answer) =
        answer.status == 401 || (answer.status == 403 && reasons(answer).any { it in SIGN_IN_REASONS })

    /** A refusal no new sign-in changes (the Gmail API turned off, a domain policy…), with Google's reason. */
    private fun policy(what: String, email: String, answer: OrbitConnectorHttp.Answer): IllegalStateException {
        val reason = reasons(answer).firstOrNull { it.matches(Regex("[A-Za-z_]{1,60}")) }
        return IllegalStateException("$what: Gmail refused this for $email" +
            (reason?.let { " ($it)" } ?: "") + "; signing in again will not change it")
    }

    /** The sign-in itself lacks what Gmail needs: signing in again fixes it. */
    private val SIGN_IN_REASONS = setOf("insufficientPermissions", "ACCESS_TOKEN_SCOPE_INSUFFICIENT", "authError", "UNAUTHENTICATED")

    private fun busy(answer: OrbitConnectorHttp.Answer) = answer.status == 429 || OrbitConnectorHttp.rateLimited(answer)

    private class Busy : IllegalStateException("Gmail says there are too many requests right now; wait a minute and try again")

    /** A POST body OkHttp never sends twice on its own (a sent mail must not go out again on a dropped answer). */
    private class OneShot(private val bytes: ByteArray) : okhttp3.RequestBody() {
        override fun contentType() = JSON_TYPE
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

    /**
     * Attachments may take a while: their own longer limit, still cancelled with the action, and
     * at most two at a time, so they never take every request slot the other mail actions use.
     */
    private val downloads by lazy {
        OrbitMailAccounts.http.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.MINUTES)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 2 }).build()
    }

    /** One action's requests, sharing one token: refreshed once when Gmail refuses it. */
    private class Api(val context: Context, val orbitId: String, val account: OrbitMailAccount) {
        private val mutex = Mutex()
        private var token: String? = null

        private suspend fun token(refused: String?): String = mutex.withLock {
            token?.takeIf { it != refused }
                ?: OrbitMailAccounts.login(context, orbitId, account.id, refused).accessToken.also { token = it }
        }

        private fun request(url: HttpUrl, token: String, body: JSONObject?): Request =
            Request.Builder().url(url).header("Authorization", "Bearer $token")
                .apply { if (body != null) post(OneShot(body.toString().toByteArray())) else get() }.build()

        /**
         * Sends with a fresh token, once more after a 401; then an answer that is not a refusal.
         * A refusal of the sign-in marks the account to be signed in again; a busy Gmail says so.
         */
        private suspend fun <T> send(what: String, make: (String) -> Request, run: suspend (Request) -> Pair<OrbitConnectorHttp.Answer?, T?>): T {
            var current = token(null)
            for (attempt in 0..1) {
                val (answer, value) = run(make(current))
                if (answer == null) return value as T
                if (answer.status == 401 && attempt == 0) { current = token(current); continue }
                if (busy(answer)) throw Busy()
                if (signInRefused(answer)) throw OrbitMailAccounts.refused(context, orbitId, account.id, current)
                if (answer.status == 403) throw policy(what, account.email, answer)
                if (answer.status == 404) throw Gone()
                answer.orFail(what)
                error("unreachable")
            }
            error("unreachable")
        }

        /** GETs [url], or POSTs [body]; fails saying [what] failed. An empty answer is an empty object. */
        suspend fun call(what: String, url: HttpUrl, body: JSONObject? = null, maxBody: Long? = null): JSONObject =
            send(what, { request(url, it, body) }) { request ->
                val answer = if (maxBody != null) OrbitConnectorHttp.call(request, maxBody) else OrbitConnectorHttp.call(request)
                if (answer.ok) null to (if (answer.body.isBlank()) JSONObject() else JSONObject(answer.body)) else answer to null
            }

        /** POSTs a mail (or draft) as [body], keeping in [sending] how far it got. */
        suspend fun deliver(what: String, url: HttpUrl, body: okhttp3.RequestBody, sending: OrbitMailSending, large: Boolean) {
            val outgoing = Outgoing(body, sending)
            send(what, { Request.Builder().url(url).header("Authorization", "Bearer $it").post(outgoing).build() }) { request ->
                val answer = OrbitConnectorHttp.call(request, client = if (large) downloads else null)
                if (answer.ok) {
                    sending.accepted = true
                    null to Unit
                } else {
                    // Gmail turned it down, so it did not go out; a server error leaves that open.
                    if (answer.status < 500) sending.handedOver = false
                    answer to null
                }
            }
        }

        /** Streams the "data" of an attachment answer at [url], decoded, into [file]; at most [limit] bytes. */
        suspend fun download(what: String, url: HttpUrl, file: java.io.File, limit: Long): Long =
            send(what, { request(url, it, null) }) { request -> fetchTo(request, file, limit) }
    }

    /** Writes the decoded attachment into [file] as it arrives; a failure answer comes back instead. */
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
                            val field = DataField(r.body!!.byteStream())
                            var written = 0L
                            java.util.Base64.getUrlDecoder().wrap(field).use { input ->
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
                                // The decoder stops at "=" padding without reading the closing quote:
                                // read up to it, so a value that did not end there is caught below.
                                check(field.read() == -1) { "The attachment did not arrive whole; try again" }
                            }
                            check(field.found && field.closed) { "The attachment did not arrive whole; try again" }
                            null to written
                        }
                    })
                }
            })
        }

    /**
     * The characters of the top-level "data" string of a JSON answer, as they stream in. Base64url
     * never contains a quote or the text "data" in quotes, so a plain scan finds it. JSON escapes
     * (\u003d for "=", \/) are undone; [closed] says the string ended at its closing quote.
     */
    private class DataField(private val input: java.io.InputStream) : java.io.InputStream() {
        var found = false
            private set
        var closed = false
            private set
        private var done = false

        private fun start() {
            val key = "\"data\"".toByteArray()
            var matched = 0
            while (true) {
                val c = input.read()
                if (c < 0) { done = true; return }
                matched = if (c == key[matched].toInt()) matched + 1 else if (c == key[0].toInt()) 1 else 0
                if (matched == key.size) break
            }
            // Up to the opening quote of the value.
            while (true) {
                val c = input.read()
                if (c < 0) { done = true; return }
                if (c == '"'.code) break
            }
            found = true
        }

        override fun read(): Int {
            if (done) return -1
            if (!found) { start(); if (done) return -1 }
            val c = input.read()
            if (c < 0) throw java.io.EOFException("The answer ended inside the attachment data")
            if (c == '"'.code) { done = true; closed = true; return -1 }
            if (c != '\\'.code) return c
            val escaped = input.read()
            if (escaped < 0) throw java.io.EOFException("The answer ended inside the attachment data")
            if (escaped != 'u'.code) return escaped
            val hex = CharArray(4) { input.read().also { d -> if (d < 0) throw java.io.EOFException("The answer ended inside the attachment data") }.toChar() }
            return String(hex).toIntOrNull(16)?.takeIf { it < 0x80 } ?: throw java.io.IOException("Unexpected attachment data")
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            var n = 0
            while (n < len) {
                val c = read()
                if (c < 0) break
                b[off + n++] = c.toByte()
            }
            return if (n == 0) -1 else n
        }
    }

    private fun url(path: String, vararg query: Pair<String, String?>): HttpUrl =
        "$API/$path".toHttpUrl().newBuilder().apply {
            query.forEach { (key, value) -> if (value != null) addQueryParameter(key, value) }
        }.build()

    /** Checks a new sign-in: the token opens this very mailbox over the API. */
    suspend fun verify(email: String, accessToken: String) {
        val answer = OrbitConnectorHttp.call(Request.Builder().url(url("profile"))
            .header("Authorization", "Bearer $accessToken").get().build())
        if (busy(answer)) throw Busy()
        if (signInRefused(answer)) throw OrbitMailAuthError(OrbitMailAuthError.Kind.REFUSED, email)
        if (answer.status == 403) throw policy("Checking the mailbox", email, answer)
        answer.orFail("Checking the mailbox")
        val address = JSONObject(answer.body).optString("emailAddress")
        if (!address.equals(email, true)) throw OrbitMailAuthError(OrbitMailAuthError.Kind.WRONG_ACCOUNT, address)
    }

    // ---- ids and folders ----

    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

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

    /** An id this account's messages had over IMAP (account, UIDVALIDITY, UID, folder). */
    private fun imapId(account: OrbitMailAccount, id: String): Boolean = runCatching {
        String(Base64.decode(id.trim(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)).split(':', limit = 4)
    }.getOrNull()?.let { it.size == 4 && it[0] == account.id && it[1].toLongOrNull() != null && it[2].toLongOrNull() != null } == true

    /** Where to look: a label (none for all mail), and search words that narrow it. */
    private class Box(val label: String?, val name: String, val query: String? = null)

    private suspend fun labels(api: Api): List<JSONObject> {
        val array = api.call("Reading folders", url("labels")).optJSONArray("labels") ?: JSONArray()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    suspend fun folders(context: Context, orbitId: String, account: OrbitMailAccount): JSONArray {
        val labels = labels(Api(context, orbitId, account))
        val ids = labels.map { it.optString("id") }.toSet()
        return JSONArray().apply {
            ROLES.forEach { (label, role) -> if (label in ids) put(JSONObject().put("name", label).put("role", role)) }
            put(JSONObject().put("name", ALL).put("role", "all"))
            put(JSONObject().put("name", ARCHIVE).put("role", "archive"))
            MARKED.forEach { if (it in ids) put(JSONObject().put("name", it)) }
            labels.filter { it.optString("type") == "user" }.sortedBy { it.optString("name").lowercase() }
                .forEach { put(JSONObject().put("name", it.optString("name"))) }
        }
    }

    /** A folder by role word, Gmail's own name, or a label's exact name; only a label needs the list. */
    private suspend fun box(api: Api, name: String?, fallback: String): Box {
        val wanted = name?.trim().orEmpty().removePrefix("[Gmail]/").ifEmpty { fallback }
        val lower = wanted.lowercase()
        ROLES.entries.firstOrNull { it.value == lower || it.key.equals(wanted, true) }?.let { return Box(it.key, it.key) }
        if (lower == "all" || wanted.equals(ALL, true)) return Box(null, ALL)
        if (lower == "archive") return Box(null, ARCHIVE, ARCHIVE_QUERY)
        MARKED.firstOrNull { it.equals(wanted, true) }?.let { return Box(it, it) }
        val labels = labels(api).filter { it.optString("type") == "user" }
        val label = labels.firstOrNull { it.optString("name") == wanted }
            ?: labels.firstOrNull { it.optString("name").equals(wanted, true) }
            ?: throw IllegalArgumentException("No folder \"$wanted\"; see action=folders")
        return Box(label.optString("id"), label.optString("name"))
    }

    // ---- reading ----

    private fun headers(part: JSONObject): List<Pair<String, String>> {
        val array = part.optJSONArray("headers") ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            .map { it.optString("name") to it.optString("value") }
    }

    private fun header(part: JSONObject, name: String): String? =
        headers(part).firstOrNull { it.first.equals(name, true) }?.second

    /** Addresses as the IMAP side shows them: "Name <a@b>" in readable form. */
    private fun addresses(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return runCatching {
            InternetAddress.parseHeader(value, false).joinToString(", ") { OrbitMailBox.shown(it) }
        }.getOrNull() ?: runCatching { MimeUtility.decodeText(value) }.getOrDefault(value)
    }

    private fun decoded(value: String?): String =
        value?.let { runCatching { MimeUtility.decodeText(it) }.getOrDefault(it) }.orEmpty()

    private fun date(message: JSONObject, payload: JSONObject): String {
        val sent = header(payload, "Date")?.let { runCatching { MailDateFormat().parse(it) }.getOrNull() }
            ?: message.optString("internalDate").toLongOrNull()?.let { Date(it) }
        return sent?.let { OrbitMailBox.dateFormat.format(it) }.orEmpty()
    }

    private fun labelsOf(message: JSONObject): Set<String> {
        val array = message.optJSONArray("labelIds") ?: return emptySet()
        return (0 until array.length()).map { array.optString(it) }.toSet()
    }

    private fun folderOf(message: JSONObject): String {
        val labels = labelsOf(message)
        return ROLES.keys.firstOrNull { it in labels } ?: ALL
    }

    private suspend fun summary(api: Api, messageId: String): JSONObject? {
        val message = try {
            api.call("Reading mail", url("messages/$messageId", "format" to "metadata", "metadataHeaders" to "From",
                "metadataHeaders" to "Subject", "metadataHeaders" to "Date", "metadataHeaders" to "Content-Type"))
        } catch (e: Gone) {
            // Deleted between listing and reading: left out of the page.
            return null
        }
        val payload = message.optJSONObject("payload") ?: JSONObject()
        return JSONObject()
            .put("id", idOf(api.account, messageId))
            .put("from", addresses(header(payload, "From")))
            .put("subject", decoded(header(payload, "Subject")))
            .put("date", date(message, payload))
            .put("unread", "UNREAD" in labelsOf(message))
            // As over IMAP: a multipart/mixed message carries attachments.
            .put("has_attachments", header(payload, "Content-Type").orEmpty().trim().startsWith("multipart/mixed", true))
    }

    /** One page of message ids of [box], newest first, and Gmail's word for the next page. */
    private suspend fun messageIdsOf(api: Api, box: Box, query: String?, count: Int, before: String?): Pair<List<String>, String?> {
        // Gmail leaves spam and trash out unless asked, also when they are the folder looked at.
        // Only for words that look there (not "-in:spam", nor inside quoted text).
        val unquoted = query.orEmpty().replace(Regex("\"[^\"]*\""), " ")
        val spamOrTrash = box.label == "SPAM" || box.label == "TRASH" ||
            Regex("(?<![-\\w:])in:(spam|trash|anywhere)\\b", RegexOption.IGNORE_CASE).containsMatchIn(unquoted)
        val listed = api.call("Reading mail", url("messages", "maxResults" to count.toString(), "labelIds" to box.label,
            "q" to query?.takeIf { it.isNotBlank() }, "includeSpamTrash" to "true".takeIf { spamOrTrash }, "pageToken" to before))
        val array = listed.optJSONArray("messages") ?: JSONArray()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("id")?.takeIf { id -> ID.matches(id) } } to
            listed.optString("nextPageToken").ifEmpty { null }
    }

    private suspend fun page(api: Api, box: Box, query: String?, limit: Int, before: String?): JSONObject {
        val (ids, next) = messageIdsOf(api, box, query, limit.coerceIn(1, OrbitMailBox.MAX_LIST), before?.trim()?.takeIf { it.isNotEmpty() })
        // Each message is read on its own; HTTP keeps at most a few requests to Gmail going at once.
        val messages = coroutineScope { ids.map { async { summary(api, it) } }.awaitAll() }.filterNotNull()
        return JSONObject().put("account", api.account.email).put("folder", box.name)
            .put("messages", JSONArray().apply { messages.forEach { put(it) } })
            .apply { next?.let { put("next_before", it) } }
    }

    private fun words(vararg parts: String?): String = parts.filterNot { it.isNullOrBlank() }.joinToString(" ")

    suspend fun list(context: Context, orbitId: String, account: OrbitMailAccount, folderName: String?, limit: Int,
        unreadOnly: Boolean, before: String?): JSONObject {
        val api = Api(context, orbitId, account)
        val box = box(api, folderName, "inbox")
        return page(api, box, words(box.query, "is:unread".takeIf { unreadOnly }), limit, before)
    }

    /** Gmail's own search words (from:, has:attachment, newer_than:7d…), over all mail by default. */
    suspend fun search(context: Context, orbitId: String, account: OrbitMailAccount, query: String, folderName: String?,
        limit: Int, unreadOnly: Boolean, before: String?): JSONObject {
        val api = Api(context, orbitId, account)
        val box = box(api, folderName, "all")
        return page(api, box, words(box.query, query, "is:unread".takeIf { unreadOnly }), limit, before)
    }

    /** A message's parts in a fixed order: the text, and the attachments numbered from 1. */
    private class Parts(var plain: JSONObject? = null, var html: JSONObject? = null, val attachments: MutableList<JSONObject> = ArrayList())

    private fun walk(part: JSONObject, into: Parts) {
        val type = part.optString("mimeType").lowercase()
        val disposition = header(part, "Content-Disposition").orEmpty().trim()
        val named = part.optString("filename").isNotEmpty()
        when {
            type.startsWith("multipart/") -> part.optJSONArray("parts")?.let { list ->
                for (i in 0 until list.length()) list.optJSONObject(i)?.let { walk(it, into) }
            }
            disposition.startsWith("attachment", true) || named || type == "message/rfc822" -> into.attachments += part
            type == "text/plain" && into.plain == null -> into.plain = part
            type == "text/html" && into.html == null -> into.html = part
        }
    }

    private fun parts(message: JSONObject) = Parts().also { walk(message.optJSONObject("payload") ?: JSONObject(), it) }

    private fun bytes(data: String): ByteArray = Base64.decode(data, Base64.URL_SAFE or Base64.NO_WRAP)

    /** The first [keep] bytes of base64url [data], and whether there was more. */
    private fun prefix(data: String, keep: Int): Pair<ByteArray, Boolean> {
        val chars = (keep + 2) / 3 * 4
        if (data.length <= chars) return bytes(data) to false
        return bytes(data.substring(0, chars)).let { it.copyOf(minOf(it.size, keep)) } to true
    }

    /** The text of a part (up to what is kept), from the message or Gmail's attachment store. */
    private suspend fun text(api: Api, messageId: String, part: JSONObject?): OrbitMailBox.Text? {
        part ?: return null
        val body = part.optJSONObject("body") ?: return null
        val size = body.optLong("size")
        val inline = body.optString("data").takeIf { it.isNotEmpty() }
        val attachmentId = body.optString("attachmentId").takeIf { it.isNotEmpty() }
        val data = inline ?: attachmentId?.takeIf { size <= MAX_STORED_TEXT }?.let {
            api.call("Reading mail", url("messages/$messageId/attachments/$it"), maxBody = size * 4 / 3 + 64 * 1024)
                .optString("data").takeIf { d -> d.isNotEmpty() }
        } ?: return OrbitMailBox.Text("", size > 0)
        val (raw, cut) = prefix(data, OrbitMailBox.MAX_TEXT_BYTES)
        val charset = runCatching { ContentType(header(part, "Content-Type")).getParameter("charset") }.getOrNull()
            ?.let { runCatching { Charset.forName(MimeUtility.javaCharset(it)) }.getOrNull() } ?: Charsets.UTF_8
        return OrbitMailBox.Text(String(raw, charset), cut)
    }

    private fun fileName(part: JSONObject, index: Int): String =
        part.optString("filename").takeIf { it.isNotBlank() }?.let(::decoded)
            ?: if (part.optString("mimeType").equals("message/rfc822", true)) "message-$index.eml" else "attachment-$index"

    private fun typeOf(part: JSONObject): String = part.optString("mimeType").substringBefore(';').trim().lowercase()

    private suspend fun full(api: Api, messageId: String): JSONObject =
        api.call("Reading mail", url("messages/$messageId", "format" to "full"), maxBody = 16L * 1024 * 1024)

    /** The plain text; the HTML is read only when there is none. */
    private suspend fun body(api: Api, messageId: String, parts: Parts): OrbitMailBox.Text {
        val plain = text(api, messageId, parts.plain)
        if (plain != null && plain.value.isNotBlank()) return plain
        return OrbitMailBox.text(plain, text(api, messageId, parts.html))
    }

    /** One message: who, when, its text (a window of it) and its attachments. Reading does not mark it read. */
    suspend fun read(context: Context, orbitId: String, account: OrbitMailAccount, id: String, startChar: Int,
        maxChars: Int): JSONObject {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        val message = full(api, messageId)
        val payload = message.optJSONObject("payload") ?: JSONObject()
        val parts = parts(message)
        val text = body(api, messageId, parts)
        val body = text.value
        val from = (startChar - 1).coerceIn(0, body.length)
        val to = (from + maxChars).coerceAtMost(body.length)
        return JSONObject().put("account", account.email).put("id", id).put("folder", folderOf(message))
            .put("from", addresses(header(payload, "From"))).put("to", addresses(header(payload, "To")))
            .apply { addresses(header(payload, "Cc")).takeIf { it.isNotEmpty() }?.let { put("cc", it) } }
            .put("date", date(message, payload))
            .put("subject", decoded(header(payload, "Subject")))
            .put("unread", "UNREAD" in labelsOf(message))
            .put("body", body.substring(from, to))
            .put("body_chars", body.length)
            .apply { if (to < body.length) put("next_start_char", to + 1) }
            .apply { if (text.truncated) put("body_truncated", "The mail is longer than what can be read here; the rest is only in the user's mail app") }
            .put("attachments", JSONArray().apply {
                parts.attachments.forEachIndexed { i, part ->
                    put(JSONObject().put("index", i + 1).put("name", fileName(part, i + 1)).put("type", typeOf(part))
                        .apply { part.optJSONObject("body")?.optLong("size")?.takeIf { it > 0 }?.let { put("size", it) } })
                }
            })
    }

    /** Saves attachment [index] of a message into the Orbit's folder (mail/…); returns where. */
    suspend fun saveAttachment(context: Context, orbitId: String, account: OrbitMailAccount, id: String, index: Int,
        into: java.io.File? = null): JSONObject {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        val attachments = parts(full(api, messageId)).attachments
        val part = attachments.getOrNull(index - 1) ?: throw IllegalArgumentException(
            "No attachment $index; this message has ${attachments.size}")
        val body = part.optJSONObject("body") ?: JSONObject()
        val size = body.optLong("size")
        check(size <= OrbitMailBox.MAX_ATTACHMENT_BYTES) { "The attachment is larger than 25 MB and was not saved" }
        val inline = body.optString("data").takeIf { it.isNotEmpty() }
        val attachmentId = body.optString("attachmentId").takeIf { it.isNotEmpty() }
        // An attachment without data is only taken as empty when Gmail says it is (size 0).
        val empty = inline == null && attachmentId == null && body.has("size") && size == 0L
        check(inline != null || attachmentId != null || empty) { "This attachment cannot be downloaded" }
        val file = OrbitMailBox.attachmentFile(context, orbitId, fileName(part, index), index, into)
        // Saved under a temporary name; the file appears only once it is complete.
        val partial = java.io.File(file.parentFile, ".${file.name}.part")
        val written = try {
            val count = if (empty) {
                partial.writeBytes(ByteArray(0))
                0L
            } else if (inline != null) {
                val data = bytes(inline)
                check(data.size <= OrbitMailBox.MAX_ATTACHMENT_BYTES) { "The attachment is larger than 25 MB and was not saved" }
                partial.writeBytes(data)
                data.size.toLong()
            } else {
                api.download("Saving the attachment", url("messages/$messageId/attachments/$attachmentId"),
                    partial, OrbitMailBox.MAX_ATTACHMENT_BYTES)
            }
            // Gmail says how large the attachment is: anything else did not arrive whole.
            check(count == size || (!body.has("size") && attachmentId != null)) { "The attachment did not arrive whole; try again" }
            check(partial.renameTo(file)) { "Could not save the attachment" }
            count
        } catch (e: Exception) {
            partial.delete()
            file.parentFile?.delete()
            throw e
        }
        return JSONObject().put("saved", true).put("path", file.absolutePath).put("name", file.name)
            .put("size", written).put("type", typeOf(part))
    }

    // ---- changing ----

    private suspend fun modify(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>,
        add: List<String>, remove: List<String>): Int {
        val messageIds = messageIds(account, ids)
        Api(context, orbitId, account).call("Changing mail", url("messages/batchModify"), JSONObject()
            .put("ids", JSONArray(messageIds)).put("addLabelIds", JSONArray(add)).put("removeLabelIds", JSONArray(remove)))
        return messageIds.size
    }

    suspend fun mark(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>, read: Boolean): Int =
        if (read) modify(context, orbitId, account, ids, emptyList(), listOf("UNREAD"))
        else modify(context, orbitId, account, ids, listOf("UNREAD"), emptyList())

    /** Archiving is taking the Inbox label off; the message stays in All Mail. */
    suspend fun archive(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>): Int =
        modify(context, orbitId, account, ids, emptyList(), listOf("INBOX"))

    // ---- writing ----

    suspend fun composeReply(context: Context, orbitId: String, account: OrbitMailAccount, id: String, all: Boolean,
        draft: OrbitMailBox.Draft, english: Boolean): OrbitMailBox.Composed {
        val messageId = messageId(account, id)
        // Checked before anything connects.
        OrbitMailBox.addressList(draft.to)
        OrbitMailBox.addressList(draft.cc)
        OrbitMailBox.addressList(draft.bcc)
        val api = Api(context, orbitId, account)
        val message = full(api, messageId)
        val payload = message.optJSONObject("payload") ?: JSONObject()
        // The original's headers alone are enough for the reply's recipients, subject and thread.
        val original = MimeMessage(OrbitMailBox.session(account.email))
        headers(payload).forEach { (name, value) -> runCatching { original.addHeader(name, value) } }
        val quote = OrbitMailBox.quoted(body(api, messageId, parts(message)).value,
            addresses(header(payload, "From")), date(message, payload), english)
        return OrbitMailBox.replyTo(account, original, all, draft, quote, id)
    }

    private fun raw(account: OrbitMailAccount, composed: OrbitMailBox.Composed): String {
        val out = ByteArrayOutputStream()
        OrbitMailBox.mime(OrbitMailBox.session(account.email), account, composed).writeTo(out)
        return Base64.encodeToString(out.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
    }

    /**
     * The thread of the message a reply answers, so Gmail files the reply with it. A reply approved
     * before Gmail used its API names the original the IMAP way: it goes out without a thread (its
     * reply headers still link it), as does one whose original was deleted meanwhile.
     */
    private suspend fun threadOf(api: Api, composed: OrbitMailBox.Composed): String? {
        val id = composed.answerId ?: return null
        if (imapId(api.account, id)) return null
        val messageId = messageId(api.account, id)
        return try {
            api.call("Reading mail", url("messages/$messageId", "format" to "minimal"))
                .optString("threadId").takeIf { ID.matches(it) }
        } catch (e: Gone) {
            null
        }
    }

    /** Sends [composed] as it is (Gmail keeps a copy in Sent). */
    suspend fun send(context: Context, orbitId: String, account: OrbitMailAccount, composed: OrbitMailBox.Composed,
        sending: OrbitMailSending = OrbitMailSending()) {
        val api = Api(context, orbitId, account)
        val thread = threadOf(api, composed)
        if (composed.files.isEmpty()) {
            val message = JSONObject().put("raw", raw(account, composed))
            thread?.let { message.put("threadId", it) }
            api.deliver("Sending mail", url("messages/send"), message.toString().toRequestBody(JSON_TYPE), sending, large = false)
        } else upload(api, composed, "Sending mail", "messages/send", JSONObject().apply { thread?.let { put("threadId", it) } }, sending)
    }

    /** POSTs [composed] with its files, streamed from a file of its own. */
    private suspend fun upload(api: Api, composed: OrbitMailBox.Composed, what: String, path: String, about: JSONObject,
        sending: OrbitMailSending) {
        val file = java.io.File.createTempFile("mail-", ".eml", api.context.cacheDir)
        try {
            withContext(Dispatchers.IO) {
                file.outputStream().buffered().use {
                    OrbitMailBox.mime(OrbitMailBox.session(api.account.email), api.account, composed).writeTo(it)
                }
            }
            val body = okhttp3.MultipartBody.Builder().setType("multipart/related".toMediaType())
                .addPart(about.toString().toRequestBody(JSON_TYPE))
                .addPart(file.asRequestBody("message/rfc822".toMediaType())).build()
            api.deliver(what, "$UPLOAD/$path".toHttpUrl().newBuilder().addQueryParameter("uploadType", "multipart").build(),
                body, sending, large = true)
        } finally {
            file.delete()
        }
    }

    /** Saves [composed] in Drafts; nothing is sent. */
    suspend fun saveDraft(context: Context, orbitId: String, account: OrbitMailAccount, composed: OrbitMailBox.Composed): JSONObject {
        val api = Api(context, orbitId, account)
        val thread = threadOf(api, composed)
        val message = JSONObject().apply { thread?.let { put("threadId", it) } }
        if (composed.files.isEmpty()) api.call("Saving the draft", url("drafts"),
            JSONObject().put("message", message.put("raw", raw(account, composed))))
        else upload(api, composed, "Saving the draft", "drafts", JSONObject().put("message", message), OrbitMailSending())
        return JSONObject().put("saved", true).put("folder", "DRAFT")
            .put("note", "Saved as a draft in ${account.email}; nothing was sent. The user can open it in their mail app.")
    }

    // ---- the mail page ----

    suspend fun mailFolders(context: Context, orbitId: String, account: OrbitMailAccount): List<OrbitMailFolder> {
        val listed = folders(context, orbitId, account)
        return (0 until listed.length()).map { listed.getJSONObject(it) }
            .map { OrbitMailFolder(it.optString("name"), it.optString("role").ifEmpty { null }) }
    }

    /** Promotions, social updates and forums, as Gmail sorts them. */
    private val QUIET = setOf("CATEGORY_PROMOTIONS", "CATEGORY_SOCIAL", "CATEGORY_FORUMS")

    private suspend fun mailItem(api: Api, messageId: String): OrbitMailItem? {
        val message = try {
            api.call("Reading mail", url("messages/$messageId", "format" to "metadata", "metadataHeaders" to "From",
                "metadataHeaders" to "To", "metadataHeaders" to "Subject", "metadataHeaders" to "Content-Type"))
        } catch (e: Gone) {
            return null
        }
        val payload = message.optJSONObject("payload") ?: JSONObject()
        val labels = labelsOf(message)
        return OrbitMailItem(
            id = idOf(api.account, messageId), box = api.account.id, from = addresses(header(payload, "From")),
            to = addresses(header(payload, "To")), subject = decoded(header(payload, "Subject")),
            date = message.optString("internalDate").toLongOrNull() ?: 0L, unread = "UNREAD" in labels,
            attachments = header(payload, "Content-Type").orEmpty().trim().startsWith("multipart/mixed", true),
            preview = org.jsoup.parser.Parser.unescapeEntities(message.optString("snippet"), false),
            quiet = labels.any { it in QUIET },
        )
    }

    /**
     * A page of [folderName], or of what [query] finds there. Gmail lists only ids, so mail already
     * in [known] is not read again: a second list, of the unread ones, says what changed on it.
     */
    suspend fun mailPage(context: Context, orbitId: String, account: OrbitMailAccount, folderName: String, query: String?,
        before: String?, known: Map<String, OrbitMailItem>): OrbitMailList = coroutineScope {
        val api = Api(context, orbitId, account)
        val box = box(api, folderName, "inbox")
        val words = words(box.query, query)
        val listing = async { messageIdsOf(api, box, words, OrbitMailBox.MAX_LIST, before) }
        val unread = if (known.isEmpty() || before != null) null
            else async { messageIdsOf(api, box, words(words, "is:unread"), 500, null).first.toSet() }
        val (ids, next) = listing.await()
        val unreadIds = unread?.await()
        val items = ids.map { id ->
            val old = if (unreadIds == null) null else known[idOf(account, id)]
            async { if (old != null) old.copy(unread = id in unreadIds!!) else mailItem(api, id) }
        }.awaitAll().filterNotNull()
        OrbitMailList(items, next)
    }

    /** Every picture part with a Content-ID, wherever it is in the mail. */
    private fun pictures(part: JSONObject, into: MutableMap<String, JSONObject>) {
        part.optJSONArray("parts")?.let { list -> for (i in 0 until list.length()) list.optJSONObject(i)?.let { pictures(it, into) } }
        if (typeOf(part).startsWith("image/")) cidOf(part)?.let { into.putIfAbsent(it, part) }
    }

    private fun cidOf(part: JSONObject): String? =
        (header(part, "Content-ID") ?: header(part, "Content-Id"))?.trim()?.removePrefix("<")?.removeSuffix(">")?.takeIf { it.isNotEmpty() }

    suspend fun mailOpen(context: Context, orbitId: String, account: OrbitMailAccount, id: String): OrbitMailContent {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        val message = full(api, messageId)
        val payload = message.optJSONObject("payload") ?: JSONObject()
        val parts = parts(message)
        val (plain, html) = coroutineScope {
            val plain = async { text(api, messageId, parts.plain) }
            val html = async { text(api, messageId, parts.html) }
            plain.await() to html.await()?.takeIf { it.value.isNotBlank() }
        }
        val text = OrbitMailBox.text(plain, html)
        return OrbitMailContent(
            id = id, box = account.id, from = addresses(header(payload, "From")), to = addresses(header(payload, "To")),
            cc = addresses(header(payload, "Cc")), replyTo = addresses(header(payload, "Reply-To")),
            bcc = addresses(header(payload, "Bcc")),
            subject = decoded(header(payload, "Subject")), date = message.optString("internalDate").toLongOrNull() ?: 0L,
            unread = "UNREAD" in labelsOf(message), text = text.value, html = html?.value, truncated = html?.truncated ?: text.truncated,
            attachments = parts.attachments.mapIndexed { i, part ->
                OrbitMailAttachment(i + 1, fileName(part, i + 1), typeOf(part), part.optJSONObject("body")?.optLong("size") ?: 0L, cidOf(part))
            },
            messageId = header(payload, "Message-ID").orEmpty().trim(),
            references = header(payload, "References").orEmpty().replace(Regex("\\s+"), " ").trim(),
        )
    }

    /** The pictures named by [cids]; one over [maxBytes], or past [totalBytes] together, is left out. */
    suspend fun mailPictures(context: Context, orbitId: String, account: OrbitMailAccount, id: String, cids: Set<String>,
        maxBytes: Int, totalBytes: Int): Map<String, OrbitMailPicture> {
        val messageId = messageId(account, id)
        val api = Api(context, orbitId, account)
        val all = LinkedHashMap<String, JSONObject>()
        pictures(full(api, messageId).optJSONObject("payload") ?: JSONObject(), all)
        var total = 0L
        val wanted = all.filterKeys { it in cids }.filterValues { part ->
            val size = part.optJSONObject("body")?.optLong("size") ?: 0L
            (size in 1..maxBytes.toLong() && total + size <= totalBytes).also { if (it) total += size }
        }
        return coroutineScope {
            wanted.map { (cid, part) ->
                async {
                    val body = part.getJSONObject("body")
                    val data = body.optString("data").ifEmpty {
                        api.call("Reading mail", url("messages/$messageId/attachments/${body.optString("attachmentId")}"),
                            maxBody = body.optLong("size") * 3 / 2 + 64 * 1024).optString("data")
                    }
                    cid to OrbitMailPicture(typeOf(part), bytes(data))
                }
            }.awaitAll().toMap()
        }
    }

    /** Moves mail to the inbox, the trash or the archive ([OrbitMailRoles]). */
    suspend fun mailMove(context: Context, orbitId: String, account: OrbitMailAccount, ids: List<String>, role: String): Int = when (role) {
        OrbitMailRoles.INBOX -> modify(context, orbitId, account, ids, listOf("INBOX"), listOf("TRASH", "SPAM"))
        OrbitMailRoles.TRASH -> modify(context, orbitId, account, ids, listOf("TRASH"), listOf("INBOX"))
        OrbitMailRoles.ARCHIVE -> archive(context, orbitId, account, ids)
        else -> throw IllegalArgumentException("Folder not found: $role")
    }
}
