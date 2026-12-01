package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.ext.LexicalHandler
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.URLDecoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import kotlin.coroutines.resumeWithException

/**
 * Direct WebDAV client (Jianguoyun, Nextcloud, NAS, Alist, etc.). Credentials stay encrypted in
 * [OrbitServiceAccounts]. Public servers require HTTPS; local LAN hosts may use HTTP. Redirects
 * are disabled so Basic credentials can never leak to another host.
 */
internal object OrbitWebDavBox {
    const val CONNECTOR_ID = "webdav"
    const val MAX_TEXT_BYTES = 2L * 1024 * 1024
    const val MAX_FILE_BYTES = 25L * 1024 * 1024
    private const val MAX_PROPFIND_RESPONSES = 500
    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")
    private val XML_MEDIA = "application/xml; charset=utf-8".toMediaType()
    private val TEXT_MEDIA = "text/plain; charset=utf-8".toMediaType()
    private val OCTET_MEDIA = "application/octet-stream".toMediaType()
    private val OCTET_RE = Regex("^\\d{1,3}$")
    private val cleanupExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "orbit-webdav-cleanup").apply { isDaemon = true }
    }

    private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:">
  <d:prop>
    <d:displayname/>
    <d:resourcetype/>
    <d:getcontentlength/>
    <d:getlastmodified/>
    <d:getcontenttype/>
  </d:prop>
</d:propfind>"""

    data class Entry(
        val href: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: String,
        val contentType: String,
    )

    internal data class MultistatusResult(
        val entries: List<Entry>,
        val truncated: Boolean,
    )

    private class StopParsingException : RuntimeException()

    internal fun isLocalHost(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h == "127.0.0.1" || h == "::1") return true
        val rawParts = h.split('.')
        if (rawParts.size != 4 || rawParts.any { !OCTET_RE.matches(it) }) return false
        val parts = rawParts.map { it.toInt() }
        if (parts.any { it !in 0..255 }) return false
        val (a, b) = parts[0] to parts[1]
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 100 && b in 64..127)
    }

    /** Validates and normalizes a WebDAV root URL (ensuring trailing slash and HTTPS for public hosts). */
    internal fun validateBaseUrl(raw: String): HttpUrl {
        val trimmed = raw.trim()
        val url = trimmed.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid WebDAV URL")
        require(url.username.isEmpty() && url.password.isEmpty()) {
            "Do not put username or password inside the URL; fill the fields below"
        }
        require(url.scheme == "https" || (url.scheme == "http" && isLocalHost(url.host))) {
            "Public WebDAV servers must use https://"
        }
        require(url.query == null && url.fragment == null) { "WebDAV base URL must not contain query or fragment" }
        val normalized = if (url.encodedPath.endsWith("/")) url else url.newBuilder().addPathSegment("").build()
        return normalized
    }

    /** Normalizes a relative WebDAV path and resolves it strictly under [baseUrl]. */
    internal fun resolveUrl(baseUrl: HttpUrl, rawPath: String?, trailingSlash: Boolean = false): Pair<String, HttpUrl> {
        val cleaned = rawPath.orEmpty().trim().replace('\\', '/')
        val segments = cleaned.split('/').filter { it.isNotEmpty() }
        segments.forEach { seg ->
            require(seg != "." && seg != ".." && seg.none { it < ' ' }) { "Invalid WebDAV path segment: $seg" }
        }
        val builder = baseUrl.newBuilder()
        segments.forEach { builder.addPathSegment(it) }
        if (trailingSlash && segments.isNotEmpty()) builder.addPathSegment("")
        val resolved = builder.build()
        val rel = if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
        return rel to resolved
    }

    private fun authHeader(username: String, password: String): String =
        Credentials.basic(username, password, Charsets.UTF_8)

    private fun request(url: HttpUrl, auth: String): Request.Builder = Request.Builder()
        .url(url)
        .header("Authorization", auth)
        .header("User-Agent", "Orbit-Android")

    /** Verifies WebDAV access with PROPFIND Depth: 0 before saving. */
    suspend fun verify(rawUrl: String, username: String, password: String): HttpUrl {
        val base = validateBaseUrl(rawUrl)
        val user = username.trim()
        require(user.isNotEmpty()) { "Username is required" }
        require(password.isNotEmpty()) { "Password or app password is required" }
        val req = request(base, authHeader(user, password))
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
            .header("Depth", "0")
            .build()
        val ans = OrbitConnectorHttp.call(req)
        if (ans.status == 401 || ans.status == 403) {
            throw IllegalArgumentException("WebDAV rejected these credentials (HTTP ${ans.status})")
        }
        if (ans.status !in setOf(200, 207)) {
            throw IllegalStateException("WebDAV server did not accept PROPFIND (HTTP ${ans.status})")
        }
        return base
    }

    /** Streams a WebDAV multistatus XML response via SAX (no DOM, no XXE), stopping at [MAX_PROPFIND_RESPONSES]. */
    internal fun parseMultistatusResult(xml: String): MultistatusResult {
        val items = ArrayList<Entry>()
        var truncated = false
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val handler = object : DefaultHandler() {
            private var inResponse = false
            private var inPropstat = false
            private var inProp = false
            private var inResourceType = false
            private var respDepth = 0
            private var currentTextTag: String? = null
            private var hrefOverflow = false
            private val textBuf = StringBuilder()

            private var href = ""
            private var displayName = ""
            private var isDir = false
            private var size = 0L
            private var modified = ""
            private var contentType = ""

            private var psStatus = ""
            private var psDisplayName = ""
            private var psIsDir = false
            private var psSize: Long? = null
            private var psModified = ""
            private var psContentType = ""

            private fun tag(localName: String?, qName: String?): String =
                (localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty().substringAfter(':')).lowercase()

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                InputSource(StringReader(""))

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val name = tag(localName, qName)
                if (!inResponse) {
                    if (name == "response") {
                        if (items.size >= MAX_PROPFIND_RESPONSES) {
                            truncated = true
                            throw StopParsingException()
                        }
                        inResponse = true
                        respDepth = 1
                        href = ""; hrefOverflow = false; displayName = ""; isDir = false; size = 0L; modified = ""; contentType = ""
                    }
                    return
                }
                respDepth++
                when {
                    respDepth == 2 && name == "href" -> {
                        currentTextTag = "href"; textBuf.setLength(0)
                    }
                    respDepth == 2 && name == "propstat" -> {
                        inPropstat = true
                        psStatus = ""; psDisplayName = ""; psIsDir = false; psSize = null; psModified = ""; psContentType = ""
                    }
                    inPropstat && respDepth == 3 && name == "status" -> {
                        currentTextTag = "status"; textBuf.setLength(0)
                    }
                    inPropstat && respDepth == 3 && name == "prop" -> {
                        inProp = true
                    }
                    inProp && respDepth == 4 -> when (name) {
                        "displayname", "getcontentlength", "getlastmodified", "getcontenttype" -> {
                            currentTextTag = name; textBuf.setLength(0)
                        }
                        "resourcetype" -> inResourceType = true
                    }
                    inResourceType && name == "collection" -> psIsDir = true
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                val tag = currentTextTag ?: return
                if (textBuf.length + length > 4096) {
                    if (tag == "href") {
                        hrefOverflow = true
                        return
                    }
                }
                val remain = (4096 - textBuf.length).coerceAtMost(length)
                if (remain > 0) textBuf.append(ch, start, remain)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                if (!inResponse) return
                val name = tag(localName, qName)
                val captured = currentTextTag
                if (captured != null && captured == name) {
                    val value = textBuf.toString().trim()
                    when (captured) {
                        "href" -> if (href.isEmpty()) href = value
                        "status" -> psStatus = value
                        "displayname" -> if (value.isNotEmpty()) psDisplayName = value
                        "getcontentlength" -> value.toLongOrNull()?.takeIf { it >= 0L }?.let { psSize = it }
                        "getlastmodified" -> if (value.isNotEmpty()) psModified = value
                        "getcontenttype" -> if (value.isNotEmpty()) psContentType = value
                    }
                    currentTextTag = null
                    textBuf.setLength(0)
                }
                when {
                    inResourceType && respDepth == 4 && name == "resourcetype" -> inResourceType = false
                    inProp && respDepth == 3 && name == "prop" -> inProp = false
                    inPropstat && respDepth == 2 && name == "propstat" -> {
                        inPropstat = false
                        if (psStatus.isEmpty() || " 200" in psStatus) {
                            if (psDisplayName.isNotEmpty()) displayName = psDisplayName
                            if (psIsDir) isDir = true
                            psSize?.let { size = it }
                            if (psModified.isNotEmpty()) modified = psModified
                            if (psContentType.isNotEmpty()) contentType = psContentType
                        }
                    }
                    respDepth == 1 && name == "response" -> {
                        inResponse = false
                        if (hrefOverflow || href.isEmpty()) return
                        val dir = isDir || href.endsWith("/")
                        val tail = href.trimEnd('/').substringAfterLast('/')
                        val decodedTail = runCatching { URLDecoder.decode(tail, Charsets.UTF_8.name()) }.getOrDefault(tail)
                        items += Entry(
                            href = href,
                            name = displayName.ifBlank { decodedTail },
                            isDir = dir,
                            size = size,
                            modified = modified,
                            contentType = contentType,
                        )
                    }
                }
                respDepth = (respDepth - 1).coerceAtLeast(0)
            }
        }
        try {
            val reader = factory.newSAXParser().xmlReader
            reader.contentHandler = handler
            reader.entityResolver = handler
            val lexical = object : LexicalHandler {
                override fun startDTD(name: String?, publicId: String?, systemId: String?) {
                    throw SecurityException("DOCTYPE declarations are not allowed in WebDAV XML")
                }
                override fun endDTD() {}
                override fun startEntity(name: String?) {}
                override fun endEntity(name: String?) {}
                override fun startCDATA() {}
                override fun endCDATA() {}
                override fun comment(ch: CharArray?, start: Int, length: Int) {}
            }
            val lexicalAttached = runCatching {
                reader.setProperty("http://xml.org/sax/properties/lexical-handler", lexical)
                true
            }.getOrDefault(false)
            if (!lexicalAttached && xml.contains("<!DOCTYPE", ignoreCase = true)) {
                throw SecurityException("DOCTYPE declarations are not allowed in WebDAV XML")
            }
            reader.parse(InputSource(StringReader(xml)))
        } catch (_: StopParsingException) {
            // Reached MAX_PROPFIND_RESPONSES cap intentionally.
        }
        return MultistatusResult(items, truncated)
    }

    internal fun parseMultistatus(xml: String): List<Entry> = parseMultistatusResult(xml).entries

    private suspend fun <T> withAuth(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long? = null,
        block: suspend (OrbitServiceAccount, HttpUrl, String) -> T,
    ): T {
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val base = validateBaseUrl(loaded.account.config["url"].orEmpty())
        val user = loaded.account.config["username"].orEmpty()
        val password = loaded.secret("password")
        return block(loaded.account, base, authHeader(user, password))
    }

    private suspend fun send(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        req: Request,
        what: String,
        maxBody: Long = MAX_TEXT_BYTES,
        okCodes: Set<Int> = setOf(200, 201, 204, 207),
    ): OrbitConnectorHttp.Answer {
        val ans = OrbitConnectorHttp.call(req, maxBody)
        if (ans.status == 401) {
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, account.id, account.revision)
            throw OrbitServiceSignInNeeded(
                "${account.label} rejected WebDAV credentials. Ask the user to reconnect it in Settings → Connectors."
            )
        }
        if (ans.status !in okCodes) {
            throw IllegalStateException("$what failed (HTTP ${ans.status})")
        }
        return ans
    }

    /**
     * Extracts decoded direct child segment of [entryHref] relative to [dirUrl] (and [base]/[parentRel]
     * when provided), rejecting cross-origin, nested, or non-round-trippable paths.
     */
    internal fun directChildSegment(
        dirUrl: HttpUrl,
        entryHref: String,
        base: HttpUrl = dirUrl,
        parentRel: String = "/",
    ): String? {
        val raw = entryHref.trim()
        if (raw.isEmpty()) return null
        val resolved = dirUrl.resolve(raw) ?: return null
        if (resolved.scheme != dirUrl.scheme || !resolved.host.equals(dirUrl.host, true) || resolved.port != dirUrl.port) {
            return null
        }
        fun trimSingleTrailingEmpty(segs: List<String>): List<String> =
            if (segs.isNotEmpty() && segs.last().isEmpty()) segs.dropLast(1) else segs
        val dirSegments = trimSingleTrailingEmpty(dirUrl.pathSegments)
        val entrySegments = trimSingleTrailingEmpty(resolved.pathSegments)
        if (dirSegments.any { it.isEmpty() } || entrySegments.any { it.isEmpty() }) return null
        if (entrySegments.size != dirSegments.size + 1) return null
        for (i in dirSegments.indices) {
            if (entrySegments[i] != dirSegments[i]) return null
        }
        val child = entrySegments.last()
        if (child.isEmpty() || child != child.trim() || child == "." || child == ".." ||
            child.contains('/') || child.contains('\\') || child.any { it < ' ' }
        ) {
            return null
        }
        val childRel = if (parentRel == "/") "/$child" else "$parentRel/$child"
        val (_, rtUrl) = runCatching { resolveUrl(base, childRel) }.getOrNull() ?: return null
        val roundTrip = trimSingleTrailingEmpty(rtUrl.pathSegments)
        if (roundTrip != entrySegments) return null
        return child
    }

    suspend fun list(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        rawPath: String?,
        limit: Int,
    ): JSONObject = withAuth(context, orbitId, account.id) { acc, base, auth ->
        val (rel, url) = resolveUrl(base, rawPath, trailingSlash = true)
        val req = request(url, auth)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
            .header("Depth", "1")
            .build()
        val ans = send(context, orbitId, acc, req, "List WebDAV folder")
        val (parsed, xmlTruncated) = withContext(Dispatchers.Default) {
            val result = parseMultistatusResult(ans.body)
            val mapped = result.entries.mapNotNull { entry ->
                val segment = directChildSegment(url, entry.href, base = base, parentRel = rel) ?: return@mapNotNull null
                segment to entry
            }
            mapped to result.truncated
        }
        val max = limit.coerceIn(1, 100)
        val sorted = parsed.sortedWith(compareByDescending<Pair<String, Entry>> { it.second.isDir }.thenBy { it.first.lowercase() })
        val out = JSONArray()
        sorted.take(max).forEach { (segment, e) ->
            val childRel = if (rel == "/") "/$segment" else "$rel/$segment"
            out.put(JSONObject()
                .put("name", e.name.ifBlank { segment })
                .put("path", childRel)
                .put("is_dir", e.isDir)
                .put("size", e.size)
                .put("modified", e.modified)
                .apply { if (e.contentType.isNotEmpty()) put("type", e.contentType) })
        }
        JSONObject().put("path", rel).put("entries", out).put("total", parsed.size).apply {
            if (xmlTruncated || sorted.size > max) put("truncated", true)
        }
    }

    suspend fun readText(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        rawPath: String,
        startChar: Int,
        maxChars: Int,
    ): JSONObject = withAuth(context, orbitId, account.id) { acc, base, auth ->
        require(rawPath.isNotBlank()) { "read needs path" }
        val (rel, url) = resolveUrl(base, rawPath)
        val ans = send(context, orbitId, acc, request(url, auth).get().build(), "Read WebDAV file", MAX_TEXT_BYTES)
        val begin = (startChar - 1).coerceIn(0, ans.body.length)
        val end = (begin + maxChars.coerceIn(200, 20_000)).coerceAtMost(ans.body.length)
        JSONObject()
            .put("path", rel)
            .put("content", ans.body.substring(begin, end))
            .put("total_chars", ans.body.length)
            .apply { if (end < ans.body.length) put("next_start_char", end + 1) }
    }

    suspend fun download(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        rawPath: String,
    ): JSONObject = withAuth(context, orbitId, account.id) { acc, base, auth ->
        require(rawPath.isNotBlank()) { "download needs path" }
        val (rel, url) = resolveUrl(base, rawPath)
        val rawName = rel.substringAfterLast('/').replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(120)
            .trim('.', ' ').ifEmpty { "webdav-file" }
        val root = OrbitPreferences.getInstance(context).orbitDir(orbitId)
        val req = request(url, auth).get().build()
        val (savedFile, bytes) = try {
            suspendCancellableCoroutine<Pair<File, Long>> { cont ->
                val call: Call = OrbitMailAccounts.http.newCall(req)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                    override fun onResponse(call: Call, response: Response) {
                        var dir: File? = null
                        var partFile: File? = null
                        var finalFile: File? = null
                        val outcome = runCatching {
                            response.use { res ->
                                check(!cont.isCancelled && !call.isCanceled()) { "Cancelled" }
                                if (res.code == 401) throw OrbitServiceSignInNeeded("WebDAV HTTP 401")
                                check(res.isSuccessful) { "Download failed (HTTP ${res.code})" }
                                val body = res.body ?: error("Empty response")
                                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                                val createdDir = File(root, "webdav/$stamp-${UUID.randomUUID().toString().take(4)}")
                                check(createdDir.mkdirs() || createdDir.isDirectory) { "Could not create download folder" }
                                dir = createdDir
                                val tmp = File(createdDir, ".download-${UUID.randomUUID().toString().take(8)}.part")
                                partFile = tmp
                                var written = 0L
                                body.byteStream().use { input ->
                                    tmp.outputStream().use { output ->
                                        val buf = ByteArray(16 * 1024)
                                        while (true) {
                                            check(!cont.isCancelled && !call.isCanceled()) { "Cancelled" }
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            written += n
                                            check(written <= MAX_FILE_BYTES) {
                                                "File is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB"
                                            }
                                            output.write(buf, 0, n)
                                        }
                                    }
                                }
                                check(!cont.isCancelled && !call.isCanceled()) { "Cancelled" }
                                val target = File(createdDir, rawName)
                                try {
                                    Files.move(
                                        tmp.toPath(),
                                        target.toPath(),
                                        StandardCopyOption.REPLACE_EXISTING,
                                        StandardCopyOption.ATOMIC_MOVE,
                                    )
                                } catch (_: AtomicMoveNotSupportedException) {
                                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                                }
                                partFile = null
                                finalFile = target
                                target to written
                            }
                        }
                        val cleanupOnCancel = {
                            val f = finalFile
                            val p = partFile
                            val d = dir
                            cleanupExecutor.execute {
                                runCatching { p?.delete() }
                                runCatching { f?.delete() }
                                runCatching { d?.let { if (it.list().isNullOrEmpty()) it.delete() } }
                            }
                        }
                        if (outcome.isSuccess) {
                            cont.resume(outcome.getOrThrow()) { _, _, _ -> cleanupOnCancel() }
                        } else {
                            runCatching { partFile?.delete() }
                            runCatching { finalFile?.delete() }
                            runCatching { dir?.let { if (it.list().isNullOrEmpty()) it.delete() } }
                            if (cont.isActive) cont.resumeWithException(outcome.exceptionOrNull()!!)
                        }
                    }
                })
            }
        } catch (e: OrbitServiceSignInNeeded) {
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, acc.id, acc.revision)
            throw OrbitServiceSignInNeeded(
                "${acc.label} rejected WebDAV credentials. Ask the user to reconnect it in Settings → Connectors."
            )
        }
        JSONObject().put("path", savedFile.absolutePath).put("name", savedFile.name).put("remote_path", rel).put("bytes", bytes)
    }

    /** Streams [file] under [MAX_FILE_BYTES], returning its SHA-256 hex digest and exact byte count. */
    internal suspend fun sha256AndSize(file: File): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                total += n
                check(total <= MAX_FILE_BYTES) {
                    "File is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB"
                }
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) } to total
    }

    // ---- approved write actions ----

    suspend fun writeText(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        rawPath: String,
        content: String,
    ): JSONObject = withAuth(context, orbitId, accountId, expectedRevision) { acc, base, auth ->
        require(rawPath.isNotBlank() && rawPath.trim() != "/") { "write_text needs a file path" }
        val (rel, url) = resolveUrl(base, rawPath)
        val req = request(url, auth).put(content.toRequestBody(TEXT_MEDIA)).build()
        send(context, orbitId, acc, req, "Write WebDAV file")
        JSONObject().put("written", true).put("path", rel).put("bytes", content.toByteArray(Charsets.UTF_8).size)
    }

    suspend fun uploadLocalFile(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        localPath: String,
        expectedSha256: String,
        rawPath: String,
    ): JSONObject = withAuth(context, orbitId, accountId, expectedRevision) { acc, base, auth ->
        require(SHA256_RE.matches(expectedSha256)) {
            "This approval card is missing file verification hash; ask Orbit to request the upload again"
        }
        val root = OrbitPreferences.getInstance(context).orbitDir(orbitId).canonicalFile
        val file = withContext(Dispatchers.IO) { File(localPath).canonicalFile }
        require(file.path.startsWith(root.path + File.separator) && file.isFile) {
            "local_path must be an existing file inside this Orbit's folder"
        }
        require(file.length() <= MAX_FILE_BYTES) {
            "File is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB"
        }
        require(rawPath.isNotBlank() && rawPath.trim() != "/") { "upload needs a remote file path" }
        val (rel, url) = resolveUrl(base, rawPath)
        // Copy to an immutable temp snapshot while hashing so the uploaded bytes match the card.
        val tmpRef = AtomicReference<File?>(null)
        try {
            val total = withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("orbit-dav-up-", ".tmp", context.cacheDir)
                tmpRef.set(tmp)
                val md = MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                file.inputStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            bytes += n
                            check(bytes <= MAX_FILE_BYTES) {
                                "File is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB"
                            }
                            md.update(buf, 0, n)
                            output.write(buf, 0, n)
                        }
                    }
                }
                val actualHash = md.digest().joinToString("") { "%02x".format(it) }
                check(actualHash.equals(expectedSha256, ignoreCase = true)) {
                    "The file changed after the approval card was created; ask Orbit to request the upload again"
                }
                bytes
            }
            val snapshotFile = tmpRef.get() ?: error("Upload snapshot missing")
            val req = request(url, auth).put(snapshotFile.asRequestBody(OCTET_MEDIA)).build()
            send(context, orbitId, acc, req, "Upload WebDAV file")
            JSONObject().put("uploaded", true).put("path", rel).put("bytes", total)
        } finally {
            tmpRef.getAndSet(null)?.let { f -> cleanupExecutor.execute { runCatching { f.delete() } } }
        }
    }

    suspend fun mkdir(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        rawPath: String,
    ): JSONObject = withAuth(context, orbitId, accountId, expectedRevision) { acc, base, auth ->
        require(rawPath.isNotBlank() && rawPath.trim() != "/") { "mkdir needs a folder path" }
        val (rel, url) = resolveUrl(base, rawPath, trailingSlash = true)
        val req = request(url, auth).method("MKCOL", ByteArray(0).toRequestBody(null)).build()
        send(context, orbitId, acc, req, "Create WebDAV folder", okCodes = setOf(200, 201, 204, 405))
        JSONObject().put("created", true).put("path", rel)
    }

    suspend fun move(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        rawPath: String,
        rawDest: String,
    ): JSONObject = withAuth(context, orbitId, accountId, expectedRevision) { acc, base, auth ->
        require(rawPath.isNotBlank() && rawPath.trim() != "/") { "move needs path" }
        require(rawDest.isNotBlank() && rawDest.trim() != "/") { "move needs dest_path" }
        val (relSrc, srcUrl) = resolveUrl(base, rawPath)
        val (relDst, dstUrl) = resolveUrl(base, rawDest)
        val req = request(srcUrl, auth)
            .method("MOVE", ByteArray(0).toRequestBody(null))
            .header("Destination", dstUrl.toString())
            .header("Overwrite", "F")
            .build()
        send(context, orbitId, acc, req, "Move WebDAV item")
        JSONObject().put("moved", true).put("from", relSrc).put("to", relDst)
    }

    suspend fun delete(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        rawPath: String,
    ): JSONObject = withAuth(context, orbitId, accountId, expectedRevision) { acc, base, auth ->
        require(rawPath.isNotBlank() && rawPath.trim() != "/") { "Refusing to delete the root WebDAV directory" }
        val (rel, url) = resolveUrl(base, rawPath)
        val req = request(url, auth).delete().build()
        send(context, orbitId, acc, req, "Delete WebDAV item")
        JSONObject().put("deleted", true).put("path", rel)
    }
}
