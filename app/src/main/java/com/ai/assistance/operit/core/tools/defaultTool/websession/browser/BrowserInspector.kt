package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.http.SslCertificate
import android.util.Base64
import android.webkit.CookieManager
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** A page that is busy or gone does not answer; past this the user is told so. */
private const val ANSWER_TIMEOUT_MS = 8_000L
/** A clipboard entry travels in one binder call, which has room for about a megabyte. */
internal const val MAX_COPY_CHARS = 200_000
/** All of a site's data together: past this the user is told that not all of it went. */
private const val CLEAR_TIMEOUT_MS = 20_000L
private const val MAX_BODY_CHARS = 20_000
private const val MAX_TEXT_CHARS = 300
private const val MAX_CHILDREN = 500
/** Nodes given back in one answer, however many elements are open. */
private const val MAX_NODES = 2_000
private const val MAX_STORED = 300
internal const val MAX_STORED_CHARS = 2_000

/** One line of the console, numbered over the tab's life. */
internal data class InspectedLine(val number: Long, val entry: BrowserConsoleEntry)

/** The console as it is now; [version] changes with every change. */
internal data class InspectedConsole(val version: Long, val lines: List<InspectedLine>)

internal data class InspectedRequest(
    val number: Long,
    val method: String,
    val url: String,
    val status: Int?,
    val mimeType: String?,
    val failure: String?,
    val requestId: String?,
)

/** A node of the page: an element, or a piece of text or a comment ([text]). */
internal data class InspectedNode(
    /** The way there from the document: the place among the siblings shown, at each level. */
    val path: List<Int>,
    val tag: String?,
    val attributes: List<Pair<String, String>>,
    val text: String?,
    val comment: Boolean,
    val children: Int,
)

/** [cut] when [value] is only the beginning. */
internal data class InspectedValue(val name: String, val value: String, val cut: Boolean = false)

internal data class InspectedStorage(
    val cookies: List<InspectedValue>,
    val local: List<InspectedValue>,
    val session: List<InspectedValue>,
)

internal data class InspectedCertificate(val subject: String, val issuer: String, val validUntil: Date)

/**
 * What the developer tools and the site's information read from one of the user's own tabs. Main
 * thread. An answer is null when the page did not give one: it is busy, moved on or closed.
 */
internal class BrowserInspector(private val context: Context) {
    /** Marks what is drawn into the page as ours; a page may use the same attribute itself. */
    private val mark = UUID.randomUUID().toString()
    private var runs = 0L
    private fun session(id: String): BrowserToolSession? =
        StandardBrowserSessionTools.sessions[id]?.takeIf { it.browserTaskId == null }

    /** Null while nothing changed since [known]. */
    fun console(id: String, known: Long?): InspectedConsole? = session(id)?.consoleLog?.inspect(known)

    fun clearConsole(id: String) {
        session(id)?.consoleLog?.clear()
    }

    /** The requests since the page opened, oldest first. */
    suspend fun requests(id: String): List<InspectedRequest> {
        val session = session(id) ?: return emptyList()
        return withContext(Dispatchers.Default) {
            synchronized(session.networkEntries) {
                session.networkEntries.map {
                    InspectedRequest(it.number, it.method, it.url, it.status, it.mimeType, it.failure, it.requestId)
                }
            }
        }
    }

    /** What came back for a request; empty text when it is not text. */
    suspend fun body(id: String, requestId: String): String? =
        devTools(id, "Network.getResponseBody", JSONObject().put("requestId", requestId)) { reply ->
            if (reply.optBoolean("base64Encoded")) "" else clip(reply.optString("body"), MAX_BODY_CHARS)
        }

    /** Runs what the user typed in the console, and writes it and its outcome there, also when the console is left meanwhile. */
    suspend fun run(id: String, code: String) = withContext(NonCancellable) {
        val session = session(id) ?: return@withContext
        session.consoleLog.append(BrowserConsoleEntry("input", code))
        val page = session.page
        val entry = if (page is EngineBrowserPage) {
            // What the code gives back stays alive in the page until its group is let go.
            val group = "orbit-console-${++runs}"
            val params = JSONObject().put("expression", code).put("replMode", true).put("includeCommandLineAPI", true)
                .put("generatePreview", true).put("userGesture", true).put("objectGroup", group)
            try {
                devTools(id, "Runtime.evaluate", params, ::outcome)
            } finally {
                page.devTools.execute("Runtime.releaseObjectGroup", JSONObject().put("objectGroup", group).toString(), null)
            }
        } else {
            evaluate(id, code)?.let { BrowserConsoleEntry("result", it) }
        }
        session.consoleLog.append(entry ?: BrowserConsoleEntry("error", context.getString(R.string.web_session_dev_no_answer)))
    }

    private fun outcome(reply: JSONObject): BrowserConsoleEntry {
        val problem = reply.optJSONObject("exceptionDetails")
            ?: return BrowserConsoleEntry("result", reply.optJSONObject("result")?.let(::describe) ?: "undefined")
        val said = problem.optJSONObject("exception")?.let { it.optString("description").ifBlank { describe(it) } }
        return BrowserConsoleEntry("error", said ?: problem.optString("text"))
    }

    /** The children of each of [paths], by path; a path that is gone, or one too many, is left out. */
    suspend fun children(id: String, paths: Collection<List<Int>>): Map<List<Int>, List<InspectedNode>>? {
        // Those nearest the document first: without them the ones below do not show.
        val asked = paths.sortedBy { it.size }
        return pageScript(
            id,
            """
            var room = $MAX_NODES;
            return ${JSONArray(asked.map { JSONArray(it) })}.map(function (path) {
                var node = room > 0 ? at(path) : null;
                if (!node) return null;
                var list = kids(node, Math.min(room, $MAX_CHILDREN));
                room -= list.length;
                return list.map(function (k) {
                    if (k.nodeType !== 1) return { x: clip(k.nodeValue), m: k.nodeType === 8 };
                    return {
                        t: k.localName,
                        a: Array.from(k.attributes).slice(0, 30).map(function (a) { return [a.name, clip(a.value)]; }),
                        c: count(k)
                    };
                });
            });
            """,
        ) { answer ->
            val lists = JSONArray(answer)
            buildMap {
                asked.forEachIndexed { index, path ->
                    val list = lists.optJSONArray(index) ?: return@forEachIndexed
                    put(path, (0 until list.length()).mapNotNull { place ->
                        val node = list.optJSONObject(place) ?: return@mapNotNull null
                        InspectedNode(
                            path = path + place,
                            tag = node.optString("t").ifEmpty { null },
                            attributes = node.optJSONArray("a")?.pairs().orEmpty(),
                            text = if (node.has("x")) node.optString("x") else null,
                            comment = node.optBoolean("m"),
                            children = node.optInt("c"),
                        )
                    })
                }
            }
        }
    }

    /** An element's size and main styles; with [show] the page points at it for a moment. */
    suspend fun styles(id: String, path: List<Int>, show: Boolean): List<Pair<String, String>>? =
        pageScript(
            id,
            """
            var node = at(${JSONArray(path)});
            if (!node || node.nodeType !== 1) return [];
            var box = node.getBoundingClientRect();
            if ($show && (box.bottom < 0 || box.top > innerHeight)) {
                node.scrollIntoView({ block: 'center', behavior: 'instant' });
                box = node.getBoundingClientRect();
            }
            if ($show) document.querySelectorAll('[data-orbit-inspector="$mark"]').forEach(function (old) { old.remove(); });
            if ($show && box.width && box.height) {
                var mark = document.createElement('div');
                mark.setAttribute('data-orbit-inspector', '$mark');
                mark.style.cssText = 'all:initial;position:fixed;pointer-events:none;z-index:2147483647;box-sizing:border-box;' +
                    'background:rgba(90,150,240,.35);border:1px solid rgba(40,100,220,.9);';
                mark.style.left = box.left + 'px';
                mark.style.top = box.top + 'px';
                mark.style.width = box.width + 'px';
                mark.style.height = box.height + 'px';
                document.documentElement.appendChild(mark);
                setTimeout(function () { mark.remove(); }, 1500);
            }
            var css = getComputedStyle(node);
            var shown = ['display', 'position', 'margin', 'padding', 'color', 'background-color', 'font-size', 'font-family',
                'border', 'opacity', 'overflow', 'z-index'];
            return [['size', Math.round(box.width) + ' × ' + Math.round(box.height)]].concat(shown.map(function (name) {
                return [name, clip(css.getPropertyValue(name))];
            }));
            """,
        ) { JSONArray(it).pairs() }

    /** An element's source; one character more than [MAX_COPY_CHARS] when it is longer than that. */
    suspend fun html(id: String, path: List<Int>): String? =
        pageScript(
            id,
            "var node = at(${JSONArray(path)}); return node ? (node.outerHTML || node.nodeValue || '').slice(0, ${MAX_COPY_CHARS + 1}) : null;",
        ) { JSONTokener(it).nextValue() as? String }

    /** What the page at [url] stored. */
    suspend fun storage(id: String, url: String): InspectedStorage? {
        val (local, session) = pageScript(
            id,
            """
            function all(name) {
                try {
                    var box = window[name];
                    return Object.keys(box).slice(0, $MAX_STORED).map(function (k) {
                        var v = String(box.getItem(k));
                        return [k, v.slice(0, $MAX_STORED_CHARS), v.length > $MAX_STORED_CHARS];
                    });
                } catch (e) { return []; }
            }
            return [all('localStorage'), all('sessionStorage')];
            """,
        ) { answer ->
            val areas = JSONArray(answer)
            List(2) { area ->
                val list = areas.optJSONArray(area) ?: JSONArray()
                (0 until list.length()).mapNotNull { list.optJSONArray(it) }
                    .map { InspectedValue(it.optString(0), it.optString(1), it.optBoolean(2)) }
            }
        } ?: return null
        return InspectedStorage(cookies(id, url).orEmpty(), local, session)
    }

    /** The cookies [url] gets, those its scripts cannot see included. */
    suspend fun cookies(id: String, url: String): List<InspectedValue>? {
        val session = session(id) ?: return null
        if (session.page !is EngineBrowserPage) {
            return CookieManager.getInstance().getCookie(url).orEmpty().split(';').filter { it.isNotBlank() }
                .map { InspectedValue(it.substringBefore('=').trim(), it.substringAfter('=', "")) }
        }
        return cookieList(id, url)?.map { InspectedValue(it.optString("name"), it.optString("value")) }
    }

    private suspend fun cookieList(id: String, url: String): List<JSONObject>? =
        devTools(id, "Network.getCookies", JSONObject().put("urls", JSONArray().put(url))) { reply ->
            reply.optJSONArray("cookies")?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) } }
        }

    /**
     * Deletes what the site of [url] keeps in the logins tab [id] uses: its own storage and the
     * cookies it gets, but not the storage of its neighbours under the same domain. False when not
     * all of it went.
     */
    suspend fun clearSite(id: String, url: String): Boolean = withContext(NonCancellable) {
        withTimeoutOrNull(CLEAR_TIMEOUT_MS) { clearAll(id, url) } == true
    }

    private suspend fun clearAll(id: String, url: String): Boolean {
        val origin = BrowserSitePermissions.originOf(url) ?: return false
        val cookies = cookieList(id, url) ?: return false
        devTools(id, "Storage.clearDataForOrigin", JSONObject().put("origin", origin).put("storageTypes", "all")) { true } ?: return false
        cookies.forEach { cookie ->
            val which = JSONObject().put("name", cookie.optString("name")).put("domain", cookie.optString("domain"))
                .put("path", cookie.optString("path"))
            cookie.opt("partitionKey")?.let { which.put("partitionKey", it) }
            devTools(id, "Network.deleteCookies", which) { true } ?: return false
        }
        // The tab's own store is not among the site's data; by now the tab may show another site.
        val emptied = pageScript(
            id,
            "if (location.origin !== ${JSONObject.quote(origin)}) return false; sessionStorage.clear(); return true;",
        ) { it == "true" }
        if (emptied != true) return false
        // The page still open may already have set new ones; only the old ones have to be gone.
        fun key(cookie: JSONObject) = listOf("name", "domain", "path", "value").map { cookie.optString(it) }
        val old = cookies.mapTo(HashSet(), ::key)
        return cookieList(id, url)?.none { key(it) in old } == true
    }

    /** Null also when the page at [url] has none. */
    suspend fun certificate(id: String, url: String): InspectedCertificate? {
        val session = session(id) ?: return null
        session.page.webViewOrNull?.let { view ->
            return if (session.currentUrl == url) view.certificate?.let(::describe) else null
        }
        val origin = BrowserSitePermissions.originOf(url)?.takeIf { it.startsWith("https://") } ?: return null
        return devTools(id, "Network.getCertificate", JSONObject().put("origin", origin)) { reply ->
            reply.optJSONArray("tableNames")?.optString(0)?.ifBlank { null }?.let { encoded ->
                val certificate = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(Base64.decode(encoded, Base64.DEFAULT))) as X509Certificate
                describe(SslCertificate(certificate))
            }
        }
    }

    /** What the user answered the site of [url], by kind. */
    fun answers(id: String, url: String): List<Pair<String, Boolean>> {
        val session = session(id) ?: return emptyList()
        val origin = BrowserSitePermissions.originOf(url) ?: return emptyList()
        return BrowserSitePermissions.KINDS.mapNotNull { kind ->
            BrowserSitePermissions.decision(context, session.profileName, origin, kind)?.let { kind to it }
        }
    }

    /** The user's new answer to the site of [url]; null has it ask again. */
    fun answer(id: String, url: String, kind: String, allow: Boolean?) {
        val session = session(id) ?: return
        val origin = BrowserSitePermissions.originOf(url) ?: return
        BrowserSitePermissions.set(context, session.profileName, origin, kind, allow)
    }

    fun copy(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("text", text.take(MAX_COPY_CHARS)))
    }

    /**
     * [body] returns what is given back, which [read] gets as JSON, off the main thread. It can use
     * at(path), kids(node, most), count(node) and clip(text).
     */
    private suspend fun <T : Any> pageScript(id: String, body: String, read: (String) -> T?): T? {
        val script = """
            (function () {
                function clip(s) { s = String(s); return s.length > $MAX_TEXT_CHARS ? s.slice(0, $MAX_TEXT_CHARS) + '…' : s; }
                function shown(k) {
                    if (k.nodeType === 1) return k.getAttribute('data-orbit-inspector') !== '$mark';
                    return k.nodeType === 8 || (k.nodeType === 3 && k.nodeValue.trim() !== '');
                }
                function kids(n, most) {
                    var list = [];
                    for (var k = n.firstChild; k && list.length < most; k = k.nextSibling) if (shown(k)) list.push(k);
                    return list;
                }
                function count(n) {
                    var c = 0;
                    for (var k = n.firstChild; k; k = k.nextSibling) if (shown(k)) c++;
                    return c;
                }
                function at(path) {
                    var n = document;
                    for (var i = 0; n && i < path.length; i++) {
                        var left = path[i], k = n.firstChild;
                        while (k && (!shown(k) || left-- > 0)) k = k.nextSibling;
                        n = k;
                    }
                    return n;
                }
                return JSON.stringify((function () { $body })());
            })()
        """.trimIndent()
        if (session(id)?.page is EngineBrowserPage) {
            val params = JSONObject().put("expression", script).put("returnByValue", true)
            return devTools(id, "Runtime.evaluate", params) { reply -> (reply.optJSONObject("result")?.opt("value") as? String)?.let(read) }
        }
        val quoted = evaluate(id, script) ?: return null
        return withContext(Dispatchers.Default) {
            runCatching { (JSONTokener(quoted).nextValue() as? String)?.let(read) }.getOrNull()
        }
    }

    /** For the WebView; the engine's tabs answer through [devTools]. */
    private suspend fun evaluate(id: String, script: String): String? =
        withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
            suspendCancellableCoroutine { waiting ->
                val page = session(id)?.page
                if (page == null) {
                    waiting.resume(null)
                } else {
                    page.evaluateJavascript(script) { if (waiting.isActive) waiting.resume(it) }
                }
            }
        }

    /**
     * What [read] makes of the engine's answer to a DevTools call, off the main thread: a page can
     * make it many megabytes. Null on the WebView, which has no such channel here.
     */
    private suspend fun <T : Any> devTools(id: String, method: String, params: JSONObject, read: (JSONObject) -> T?): T? {
        val answer = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { waiting ->
                val page = session(id)?.page as? EngineBrowserPage
                if (page == null) {
                    waiting.resume(null)
                } else {
                    val drop = page.devTools.execute(method, params.toString()) { ok, json ->
                        if (waiting.isActive) waiting.resume(if (ok) json else null)
                    }
                    waiting.invokeOnCancellation { StandardBrowserSessionTools.mainHandler.post { drop() } }
                }
            }
        } ?: return null
        return withContext(Dispatchers.Default) { runCatching { read(JSONObject(answer)) }.getOrNull() }
    }

    private fun describe(certificate: SslCertificate): InspectedCertificate? =
        certificate.validNotAfterDate?.let { until ->
            val issuer = certificate.issuedBy
            InspectedCertificate(certificate.issuedTo?.cName.orEmpty(), issuer?.oName?.ifBlank { null } ?: issuer?.cName.orEmpty(), until)
        }

    private fun clip(text: String, limit: Int) = if (text.length > limit) text.take(limit) + "…" else text

    private fun JSONArray.pairs(): List<Pair<String, String>> =
        (0 until length()).mapNotNull { optJSONArray(it) }.map { it.optString(0) to it.optString(1) }

    /** A value as the console shows it. */
    private fun describe(value: JSONObject): String {
        val type = value.optString("type")
        if (type == "string") return JSONObject.quote(value.optString("value")).replace("\\/", "/")
        if (value.optString("subtype") == "null") return "null"
        val preview = value.optJSONObject("preview")
        if (preview != null && value.optString("subtype") in setOf("", "array")) {
            val array = value.optString("subtype") == "array"
            val properties = preview.optJSONArray("properties") ?: JSONArray()
            val parts = (0 until properties.length()).mapNotNull { properties.optJSONObject(it) }.map { property ->
                val shown = property.optString("value").let { if (property.optString("type") == "string") "\"$it\"" else it }
                    .ifEmpty { property.optString("type") }
                if (array) shown else "${property.optString("name")}: $shown"
            } + if (preview.optBoolean("overflow")) listOf("…") else emptyList()
            val name = value.optString("description").takeUnless { it == "Object" }?.let { "$it " }.orEmpty()
            return name + parts.joinToString(", ", if (array) "[" else "{", if (array) "]" else "}")
        }
        return value.optString("description").ifEmpty {
            value.optString("unserializableValue").ifEmpty { if (value.has("value")) value.get("value").toString() else type }
        }
    }
}
