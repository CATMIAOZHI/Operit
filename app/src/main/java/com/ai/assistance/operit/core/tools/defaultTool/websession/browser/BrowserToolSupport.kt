package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebResourceRequest
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import java.util.Locale
import java.util.concurrent.CountDownLatch
import org.json.JSONArray
import org.json.JSONObject

internal data class BrowserPageRegistry(
    val orderedSessionIds: List<String>,
    val activeSessionId: String?,
    val overlayExpanded: Boolean,
    val snapshots: Map<String, BrowserSnapshot?>
)

internal data class BrowserSnapshot(
    val sessionId: String,
    val generation: Long,
    val yaml: String,
    val nodesByRef: Map<String, BrowserSnapshotNode>,
    val createdAt: Long = System.currentTimeMillis(),
    /** Lists only part of the page (a selector or depth, or cut short on a very large page). */
    val partial: Boolean = false,
    /** The tab's page count ([StandardBrowserSessionTools.WebSession.pageStarts]) it was read from. */
    val pageStarts: Long = 0L
)

internal data class BrowserSnapshotNode(
    val ref: String,
    val role: String,
    val name: String
)

internal data class BrowserConsoleEntry(
    val level: String,
    val message: String,
    val sourceId: String? = null,
    val lineNumber: Int? = null
) {
    val storedChars: Int get() = level.length + message.length + (sourceId?.length ?: 0)
}

internal data class BrowserNetworkRequestEntry(
    val method: String,
    val url: String,
    val isMainFrame: Boolean,
    val isStatic: Boolean,
    val headers: Map<String, String> = emptyMap(),
    val timestamp: Long = System.currentTimeMillis()
) {
    /** Filled from DevTools when it is connected; guarded by the session's networkEntries lock. */
    var status: Int? = null
    var mimeType: String? = null
    var failure: String? = null
    /** DevTools' ID for this request, usable with Network.getResponseBody. */
    var requestId: String? = null
    /** Tells requests apart in a list. */
    val number: Long = networkEntryCounter.incrementAndGet()
}

private val networkEntryCounter = java.util.concurrent.atomic.AtomicLong()

private val pendingDialogIdCounter = java.util.concurrent.atomic.AtomicLong()

internal data class PendingDialog(
    val type: String,
    val message: String,
    val defaultValue: String? = null,
    val url: String? = null,
    val jsResult: JsResult? = null,
    val jsPromptResult: JsPromptResult? = null,
    /** How an engine tab's dialog is answered: OK or Cancel, and a prompt's text. */
    val answer: ((Boolean, String?) -> Unit)? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val id: Long = pendingDialogIdCounter.incrementAndGet(),
)

internal data class PendingAsyncJsCall(
    val latch: CountDownLatch = CountDownLatch(1),
    @Volatile var result: String? = null,
    @Volatile var error: String? = null,
    /** Set only by the injection callback: the page could not parse the script, so none of it ran. */
    @Volatile var notParsed: Boolean = false,
    /** Set only by the injection callback: the page did not run the script (it was changing pages, say), not for its text. */
    @Volatile var notRun: Boolean = false
)

internal data class WebDownloadEvent(
    val status: String,
    val type: String,
    val fileName: String,
    val url: String? = null,
    val mimeType: String? = null,
    val savedPath: String? = null,
    val downloadId: String? = null,
    val error: String? = null
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("status", status)
            .put("type", type)
            .put("file_name", fileName)
            .also { json ->
                if (!url.isNullOrBlank()) {
                    json.put("url", url)
                }
                if (!mimeType.isNullOrBlank()) {
                    json.put("mime_type", mimeType)
                }
                if (!savedPath.isNullOrBlank()) {
                    json.put("saved_path", savedPath)
                }
                if (downloadId != null) {
                    json.put("download_id", downloadId)
                }
                if (!error.isNullOrBlank()) {
                    json.put("error", error)
                }
            }
}

internal fun buildBrowserResponse(
    code: String? = null,
    openTabs: String? = null,
    pageState: String? = null,
    snapshot: String? = null,
    consoleMessages: String? = null,
    modalState: String? = null,
    downloads: String? = null,
    result: String? = null,
    error: String? = null
): String {
    val sections = mutableListOf<String>()
    if (!code.isNullOrBlank()) {
        sections += "### Ran Playwright code\n```js\n${code.trim()}\n```"
    }
    if (!openTabs.isNullOrBlank()) {
        sections += "### Open tabs\n${openTabs.trim()}"
    }
    if (!pageState.isNullOrBlank()) {
        sections += "### Page\n${pageState.trim()}"
    }
    if (snapshot != null) {
        sections += "### Snapshot\n${formatSnapshotSection(snapshot)}"
    }
    if (!consoleMessages.isNullOrBlank()) {
        sections += "### New console messages\n${consoleMessages.trim()}"
    }
    if (!modalState.isNullOrBlank()) {
        sections += "### Modal state\n${modalState.trim()}"
    }
    if (!downloads.isNullOrBlank()) {
        sections += "### Downloads\n${downloads.trim()}"
    }
    if (!result.isNullOrBlank()) {
        sections += "### Result\n${result.trim()}"
    }
    if (!error.isNullOrBlank()) {
        sections += "### Error\n${error.trim()}"
    }
    return sections.joinToString("\n\n")
}

/** Longest single section placed in a reply; longer text is saved to a file so it does not flood the context. */
internal const val BROWSER_INLINE_SECTION_CHARS = 12_000

/** How long the page may spend building a snapshot before it stops and lists what it has. */
internal const val SNAPSHOT_JS_BUDGET_MS = 3_000
/** Most elements one snapshot lists; a bigger page is cut short with a note. */
internal const val SNAPSHOT_MAX_ENTRIES = 1_000
/** Most characters of one snapshot's text, so a page of long labels stays readable too. */
internal const val SNAPSHOT_MAX_CHARS = 40_000
/** Outer limit for an asked-for snapshot, with room for a page busy drawing before it runs. */
internal const val SNAPSHOT_TIMEOUT_MS = 15_000L
/** Outer limit for a snapshot added to another tool's reply: that tool's answer must not wait long for it. */
internal const val REPLY_SNAPSHOT_TIMEOUT_MS = 6_000L

/**
 * [text] as is when short; otherwise part of it plus the path of a file holding all of it.
 * Logs keep their newest end ([keepTail]); results keep their start.
 */
internal fun StandardBrowserSessionTools.inlineOrSaved(
    text: String,
    prefix: String,
    extension: String,
    keepTail: Boolean = false,
    limit: Int = BROWSER_INLINE_SECTION_CHARS
): String {
    if (text.length <= limit) return text
    val path = runCatching { writeBrowserTextOutput("", text, prefix, extension) }.getOrNull()
    val hidden = text.length - limit
    val where = if (path != null) "full text saved to $path" else "the rest could not be saved"
    return if (keepTail) {
        "... ($hidden earlier characters not shown; $where)\n" + text.takeLast(limit)
    } else {
        text.take(limit) + "\n... ($hidden more characters not shown; $where)"
    }
}

private fun formatSnapshotSection(snapshot: String): String {
    val trimmed = snapshot.trim()
    return when {
        trimmed.startsWith("- [Snapshot](") -> trimmed
        trimmed.startsWith("```yaml") -> trimmed
        else -> "```yaml\n$trimmed\n```"
    }
}

internal typealias BrowserToolSession = StandardBrowserSessionTools.WebSession
internal typealias BrowserToolActionPolicy = StandardBrowserSessionTools.BrowserActionSettlementPolicy
internal typealias BrowserToolActionMarkers = StandardBrowserSessionTools.BrowserActionMarkers
internal typealias BrowserToolActionSettlement = StandardBrowserSessionTools.BrowserActionSettlement
internal typealias BrowserSnapshotSession = BrowserToolSession

internal fun StandardBrowserSessionTools.appendConsoleEntry(
    session: BrowserToolSession,
    entry: BrowserConsoleEntry
) {
    session.consoleLog.append(entry)
    notifySessionStateChanged(session)
}

internal fun StandardBrowserSessionTools.clearEventLogs(session: BrowserToolSession) {
    session.consoleLog.clear()
    synchronized(session.networkEntries) {
        session.networkEntries.clear()
    }
}

internal fun StandardBrowserSessionTools.recordNetworkRequest(
    session: BrowserToolSession,
    request: WebResourceRequest
) {
    val url = request.url?.toString().orEmpty()
    if (url.isBlank()) {
        return
    }
    val headers = request.requestHeaders?.mapKeys { it.key ?: "" } ?: emptyMap()
    val acceptHeader = headers.entries.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value
    val entry =
        com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserNetworkRequestEntry(
            method = request.method.orEmpty().ifBlank { "GET" },
            url = url,
            isMainFrame = request.isForMainFrame,
            isStatic = isStaticRequest(url, acceptHeader),
            headers = headers
        )
    synchronized(session.networkEntries) {
        session.networkEntries += entry
        if (session.networkEntries.size > StandardBrowserSessionTools.MAX_EVENT_LOG_ENTRIES) {
            session.networkEntries.removeAt(0)
        }
    }
}

internal fun StandardBrowserSessionTools.notifySessionStateChanged(session: BrowserToolSession) {
    synchronized(session.stateSignal) {
        session.stateVersion += 1L
        session.stateSignal.notifyAll()
    }
}

internal fun StandardBrowserSessionTools.awaitSessionStateChange(
    session: BrowserToolSession,
    observedVersion: Long,
    timeoutMs: Long
): Long {
    val safeTimeoutMs = timeoutMs.coerceAtLeast(1L)
    synchronized(session.stateSignal) {
        if (session.stateVersion == observedVersion) {
            runCatching {
                session.stateSignal.wait(safeTimeoutMs)
            }
        }
        return session.stateVersion
    }
}

internal data class RenderedConsoleLog(val text: String, val retentionNote: String?)

internal class BrowserConsoleLog {
    private val entries = ArrayDeque<BrowserConsoleEntry>()
    private var chars = 0
    private var discarded = 0L
    @get:Synchronized var sequence = 0L
        private set
    /** Counts every change, also a clear. */
    private var version = 0L

    @Synchronized fun append(entry: BrowserConsoleEntry) {
        val bounded = entry.copy(
            message = clipConsoleField(entry.message, 2_000),
            sourceId = entry.sourceId?.let { clipConsoleField(it, 512) }
        )
        entries.addLast(bounded)
        chars += bounded.storedChars
        sequence++
        version++
        while (chars > 256_000 || entries.size > StandardBrowserSessionTools.MAX_EVENT_LOG_ENTRIES) {
            chars -= entries.removeFirst().storedChars
            discarded++
        }
    }

    @Synchronized fun clear() {
        entries.clear()
        chars = 0
        discarded = 0
        version++
    }

    /** The entries for the developer tools; null while nothing changed since version [known]. */
    @Synchronized fun inspect(known: Long?): InspectedConsole? {
        if (version == known) return null
        val first = sequence - entries.size + 1
        return InspectedConsole(version, entries.mapIndexed { index, entry -> InspectedLine(first + index, entry) })
    }

    fun render(level: String? = null, after: Long = 0L): RenderedConsoleLog? {
        val (retained, note) = synchronized(this) {
            // Sequence numbers survive a clear and distinguish entries arriving in the same millisecond.
            val beforeRetained = sequence - entries.size
            val omitted = (beforeRetained - after).coerceIn(0L, discarded)
            val note = if (omitted == 0L) null else
                "Only retained console messages are shown. $omitted earlier entries " +
                    "(#${beforeRetained - omitted + 1} through #$beforeRetained, across all levels) were discarded by this tab's log limits."
            val skip = (after - beforeRetained).coerceIn(0L, entries.size.toLong()).toInt()
            entries.drop(skip) to note
        }
        val threshold = level?.let(::consoleSeverity)
        val messages = if (threshold == null) retained else retained.filter { consoleSeverity(it.level) <= threshold }
        if (messages.isEmpty() && note == null) return null
        val lines = messages.joinToString("\n") { entry ->
            val source = if (!entry.sourceId.isNullOrBlank()) " (${entry.sourceId}:${entry.lineNumber ?: 0})" else ""
            "- [${normalizeConsoleLevel(entry.level)}] ${entry.message}$source"
        }
        val text = if (note == null) lines else {
            lines.ifEmpty { "No matching messages among the retained entries." } + "\n" + note
        }
        return RenderedConsoleLog(text, note)
    }
}

internal fun StandardBrowserSessionTools.renderNewConsoleMessages(
    session: BrowserToolSession,
    marker: Long
): String? {
    val log = session.consoleLog.render(after = marker) ?: return null
    return inlineOrSaved(log.text, "console_messages", "log", keepTail = true, limit = 6_000)
}

/** One very long console line (a dumped object, a minified stack) should not take over the reply. */
private fun clipConsoleField(text: String, limit: Int): String {
    if (text.length <= limit) return text
    val end = if (text[limit - 1].isHighSurrogate() && text[limit].isLowSurrogate()) limit - 1 else limit
    return "${text.substring(0, end)} ... (${text.length - end} more characters, ${text.length} total)"
}

internal fun StandardBrowserSessionTools.renderNetworkRequestLog(
    session: BrowserToolSession,
    includeStatic: Boolean
): String {
    val entries =
        synchronized(session.networkEntries) {
            session.networkEntries.toList()
        }.filter { includeStatic || !it.isStatic }
    if (entries.isEmpty()) {
        return "No network requests recorded for the current page."
    }
    return entries.joinToString("\n") { entry ->
        val frameTag = if (entry.isMainFrame) " [main-frame]" else ""
        val staticTag = if (entry.isStatic) " [static]" else ""
        val outcome =
            when {
                entry.failure != null && entry.status != null ->
                    " => [${entry.status}, then failed: ${entry.failure}]"
                entry.failure != null -> " => [failed: ${entry.failure}]"
                entry.status != null -> " => [${entry.status}]" + (entry.mimeType?.let { " $it" } ?: "")
                else -> ""
            }
        val idTag = entry.requestId?.let { " (requestId: $it)" } ?: ""
        val url = if (entry.url.length <= 600) entry.url else entry.url.take(600) + "...(${entry.url.length} chars)"
        "- ${entry.method} $url$outcome$frameTag$staticTag$idTag"
    }
}

/**
 * Records what DevTools saw a request end with: its status, or why it failed. A request is tied
 * to one entry by its DevTools ID, so a later failure updates that same entry. A redirect hop
 * ([isRedirectHop]) shares the ID with the final request, so it is matched by method and URL only.
 */
internal fun StandardBrowserSessionTools.recordNetworkOutcome(
    session: BrowserToolSession,
    requestId: String?,
    method: String?,
    url: String,
    resourceType: String?,
    status: Int?,
    mimeType: String?,
    failure: String?,
    isRedirectHop: Boolean = false
) {
    if (url.isBlank() || url.startsWith("data:")) return
    val id = requestId?.takeIf { it.isNotBlank() && !isRedirectHop }
    val wantedMethod = method?.takeIf { it.isNotBlank() } ?: "GET"
    synchronized(session.networkEntries) {
        val entry =
            id?.let { wanted -> session.networkEntries.lastOrNull { it.requestId == wanted } }
                ?: session.networkEntries.lastOrNull {
                    it.requestId == null && it.url == url && it.status == null && it.failure == null &&
                        it.method.equals(wantedMethod, ignoreCase = true)
                }
                ?: BrowserNetworkRequestEntry(
                    method = wantedMethod,
                    url = url,
                    isMainFrame = resourceType == "Document",
                    isStatic = resourceType in setOf("Image", "Stylesheet", "Font", "Script", "Media")
                ).also {
                    session.networkEntries += it
                    if (session.networkEntries.size > StandardBrowserSessionTools.MAX_EVENT_LOG_ENTRIES) {
                        session.networkEntries.removeAt(0)
                    }
                }
        if (id != null) entry.requestId = id
        if (status != null) entry.status = status
        mimeType?.takeIf { it.isNotBlank() }?.let { entry.mimeType = it }
        if (failure != null) entry.failure = failure
    }
}

internal fun StandardBrowserSessionTools.renderModalState(session: BrowserToolSession): String? {
    val dialog = session.pendingDialog
    val chooserOpen = session.pendingFileChooserCallback != null
    if (dialog == null && !chooserOpen) return null
    return buildString {
        if (dialog != null) {
            appendLine("- Type: ${dialog.type}")
            appendLine("- Message: ${dialog.message.ifBlank { "(empty)" }}")
            if (!dialog.defaultValue.isNullOrBlank()) {
                appendLine("- Default value: ${dialog.defaultValue}")
            }
            appendLine("- URL: ${dialog.url.orEmpty().ifBlank { session.currentUrl.ifBlank { "about:blank" } }}")
        }
        if (chooserOpen) {
            appendLine("- Type: file chooser (the page is waiting for files)")
            val accept = session.pendingFileChooserAccept
            appendLine("- Accepts: ${if (accept.isEmpty()) "any file" else accept.joinToString(", ")}")
            appendLine("- Multiple files: ${if (session.pendingFileChooserMultiple) "yes" else "no"}")
            if (session.pendingFileChooserCapture) appendLine("- Asks for the camera or microphone")
            appendLine("- Next: call browser_file_upload with absolute paths, or with no paths to cancel.")
        }
    }.trim()
}

internal fun StandardBrowserSessionTools.renderDownloads(
    session: BrowserToolSession,
    marker: Long
): String? = renderManagedDownloads(session, marker)

internal fun StandardBrowserSessionTools.requireSnapshotNode(
    session: BrowserToolSession,
    ref: String
): BrowserSnapshotNode? {
    val snapshot = session.lastSnapshot ?: latestSnapshot(session)
    return snapshot.nodesByRef[ref]
}

internal fun StandardBrowserSessionTools.captureActionMarkers(
    session: BrowserToolSession
): BrowserToolActionMarkers =
    BrowserToolActionMarkers(
        initialSessionId = session.id,
        initialUrl = readCurrentUrl(session.page, session.currentUrl).ifBlank { session.currentUrl },
        consoleSequence = session.consoleLog.sequence,
        downloadTimestamp = latestProfileDownloadEventAt(BrowserDownloadOwner.of(session)),
        snapshotGeneration = session.lastSnapshot?.generation ?: 0L,
        startedAt = System.currentTimeMillis(),
        pageStarts = session.pageStarts,
    )

internal fun StandardBrowserSessionTools.isDocumentReady(session: BrowserToolSession): Boolean {
    if (session.pageLoaded && !session.isLoading) {
        return true
    }
    val ready =
        runCatching {
            extractAsyncJsValue(
                evaluateJavascriptAsync(
                    session.page,
                    "(function(){ return String(document.readyState || ''); })();",
                    2_000L
                )
            )
        }.getOrNull()
    return ready == "complete" || ready == "interactive"
}

internal fun StandardBrowserSessionTools.waitForDocumentReady(
    session: BrowserToolSession,
    timeoutMs: Long
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(250L)
    var observedVersion = session.stateVersion
    while (System.currentTimeMillis() < deadline) {
        if (isDocumentReady(session)) {
            return true
        }
        val remainingMs = deadline - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            break
        }
        observedVersion =
            awaitSessionStateChange(
                session,
                observedVersion,
                remainingMs.coerceAtMost(120L)
            )
    }
    return false
}

internal fun StandardBrowserSessionTools.matchesTextState(
    session: BrowserToolSession,
    text: String?,
    textGone: String?
): Boolean {
    val bodyText =
        runCatching {
            extractAsyncJsValue(
                evaluateJavascriptAsync(
                    session.page,
                    "(function(){ return String((document.body && document.body.innerText) || ''); })();",
                    2_000L
                )
            )
        }.getOrElse {
            // An unreadable page proves nothing, in particular not that some text is gone.
            return false
        }
    val containsWanted = text == null || bodyText.contains(text)
    val goneSatisfied = textGone == null || !bodyText.contains(textGone)
    return containsWanted && goneSatisfied
}

internal fun StandardBrowserSessionTools.buildWaitForCode(
    timeSeconds: Double?,
    text: String?,
    textGone: String?
): String =
    buildString {
        timeSeconds?.let { seconds ->
            appendLine("await new Promise(f => setTimeout(f, ${seconds} * 1000));")
        }
        textGone?.let { gone ->
            appendLine("await page.getByText(${quoteJsCode(gone)}).first().waitFor({ state: 'hidden' });")
        }
        text?.let { visible ->
            append("await page.getByText(${quoteJsCode(visible)}).first().waitFor({ state: 'visible' });")
        }
    }.trim()

internal fun StandardBrowserSessionTools.waitForTextState(
    session: BrowserToolSession,
    text: String? = null,
    textGone: String? = null,
    timeoutMs: Long = StandardBrowserSessionTools.DEFAULT_TIMEOUT_MS
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(200L)
    var observedVersion = session.stateVersion
    while (System.currentTimeMillis() < deadline) {
        if (matchesTextState(session, text = text, textGone = textGone)) {
            return true
        }
        val remainingMs = deadline - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            break
        }
        observedVersion =
            awaitSessionStateChange(
                session,
                observedVersion,
                remainingMs.coerceAtMost(120L)
            )
    }
    return matchesTextState(session, text = text, textGone = textGone)
}

internal fun StandardBrowserSessionTools.buildClickCode(
    session: BrowserToolSession,
    ref: String,
    button: String,
    doubleClick: Boolean,
    modifiers: Set<String>
): String {
    val locator = locatorExpressionForRef(session, ref)
    val method = if (doubleClick) "dblclick" else "click"
    val options = mutableListOf<String>()
    if (button != "left") {
        options += "button: ${quoteJsCode(button)}"
    }
    if (modifiers.isNotEmpty()) {
        options += "modifiers: ${renderJsArrayCode(modifiers.toList())}"
    }
    return if (options.isEmpty()) {
        "await $locator.$method();"
    } else {
        "await $locator.$method({ ${options.joinToString(", ")} });"
    }
}

internal fun StandardBrowserSessionTools.settleBrowserAction(
    initialSession: BrowserToolSession,
    markers: BrowserToolActionMarkers,
    policy: BrowserToolActionPolicy = BrowserToolActionPolicy()
): BrowserToolActionSettlement {
    val deadline = markers.startedAt + policy.timeoutMs.coerceAtLeast(250L)
    var candidateSession = sessionById(markers.initialSessionId) ?: initialSession
    var observedVersion = candidateSession.stateVersion

    while (System.currentTimeMillis() < deadline) {
        val registry = buildPageRegistry()
        val activeSession =
            when {
                policy.allowActivePageSwitch -> registry.activeSessionId?.let(::sessionById)
                else -> sessionById(markers.initialSessionId)
            } ?: sessionById(markers.initialSessionId)
                ?: candidateSession

        candidateSession = activeSession
        observedVersion = activeSession.stateVersion
        if (actionSettled(activeSession, markers, policy)) {
            runOnMainSync<Unit> {
                ensureSessionAttachedOnMain(activeSession.id)
            }
            val (snapshot, snapshotNote) =
                if (policy.captureSnapshot && canCaptureSnapshotForSettlement(activeSession)) {
                    snapshotForReply(activeSession)
                } else {
                    null to null
                }
            val finalRegistry = buildPageRegistry()
            return BrowserToolActionSettlement(
                registry = finalRegistry,
                session = activeSession,
                snapshot = snapshot,
                consoleMarker = if (activeSession.id == markers.initialSessionId) markers.consoleSequence else 0L,
                downloadMarker = markers.downloadTimestamp,
                timedOut = false,
                snapshotNote = snapshotNote
            )
        }

        val remainingMs = deadline - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            break
        }
        observedVersion =
            awaitSessionStateChange(
                activeSession,
                observedVersion,
                remainingMs.coerceAtMost(120L)
            )
    }

    val registry = buildPageRegistry()
    val activeSession =
        when {
            policy.allowActivePageSwitch -> registry.activeSessionId?.let(::sessionById)
            else -> sessionById(markers.initialSessionId)
        } ?: sessionById(markers.initialSessionId)
            ?: candidateSession
    runOnMainSync<Unit> {
        ensureSessionAttachedOnMain(activeSession.id)
    }
    val (snapshot, snapshotNote) =
        if (policy.captureSnapshot && canCaptureSnapshotForSettlement(activeSession)) {
            snapshotForReply(activeSession)
        } else {
            null to null
        }
    val finalRegistry = buildPageRegistry()
    return BrowserToolActionSettlement(
        registry = finalRegistry,
        session = activeSession,
        snapshot = snapshot,
        consoleMarker = if (activeSession.id == markers.initialSessionId) markers.consoleSequence else 0L,
        downloadMarker = markers.downloadTimestamp,
        timedOut = true,
        snapshotNote = snapshotNote
    )
}

private fun StandardBrowserSessionTools.canCaptureSnapshotForSettlement(
    session: BrowserToolSession
): Boolean = session.pendingDialog == null && session.pendingFileChooserCallback == null

internal fun StandardBrowserSessionTools.latestSnapshot(
    session: BrowserToolSession,
    forceRefresh: Boolean = true,
    timeoutMs: Long = SNAPSHOT_TIMEOUT_MS
): BrowserSnapshot {
    if (!forceRefresh) {
        session.lastSnapshot?.let { return it }
    }
    return rememberSnapshot(session, captureSnapshotModel(session, timeoutMs = timeoutMs))
}

/**
 * Keeps [fresh] as the page's latest snapshot. When it or the one before lists only part of the page,
 * refs handed out earlier on this page stay usable: the page still carries them, and an action on a
 * ref that is gone fails there.
 */
internal fun rememberSnapshot(session: BrowserToolSession, fresh: BrowserSnapshot): BrowserSnapshot {
    val previous = session.lastSnapshot
    // Kept only across one partial reading, newest first within a cap, so a long-lived page does not pile up refs.
    val kept =
        if (previous != null && previous.sessionId == fresh.sessionId && (previous.partial || fresh.partial)) {
            val merged = LinkedHashMap(previous.nodesByRef)
            fresh.nodesByRef.forEach { (ref, node) ->
                merged.remove(ref)
                merged[ref] = node
            }
            val oldest = merged.keys.iterator()
            while (merged.size > MAX_REMEMBERED_REFS && oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            }
            fresh.copy(nodesByRef = merged)
        } else {
            fresh
        }
    session.lastSnapshot = kept
    return kept
}

private const val MAX_REMEMBERED_REFS = 3_000

/**
 * The page's snapshot for a reply that is mainly about something else (an action, a wait, a tab
 * change). One that cannot be built is replaced by a note, so the tool still answers.
 */
internal fun StandardBrowserSessionTools.snapshotForReply(
    session: BrowserToolSession
): Pair<BrowserSnapshot?, String?> =
    // One action of browser:act: the batch replies once, with the page as it ends up.
    if (StandardBrowserSessionTools.inActStep()) null to null
    else try {
        latestSnapshot(session, timeoutMs = REPLY_SNAPSHOT_TIMEOUT_MS) to null
    } catch (e: Exception) {
        com.ai.assistance.operit.util.AppLogger.w("BrowserSnapshot", "Snapshot skipped in a reply: ${e.message}")
        null to "# Snapshot unavailable (${e.message ?: "error"}). Use browser_take_screenshot to see the page, " +
            "or browser_snapshot with a selector to read one part of it."
    }

private fun StandardBrowserSessionTools.actionSettled(
    session: BrowserToolSession,
    markers: BrowserToolActionMarkers,
    policy: BrowserToolActionPolicy
): Boolean {
    val requiredElapsedMs = ((policy.waitForTimeSeconds ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
    if (System.currentTimeMillis() - markers.startedAt < requiredElapsedMs) {
        return false
    }

    val dialogOpened = session.pendingDialog?.timestamp?.let { it >= markers.startedAt } == true
    val fileChooserOpened =
        session.pendingFileChooserCallback != null && session.lastFileChooserRequestAt >= markers.startedAt
    val downloadTriggered = latestProfileDownloadEventAt(BrowserDownloadOwner.of(session)) > markers.downloadTimestamp
    if (dialogOpened || fileChooserOpened || downloadTriggered) {
        return true
    }

    if (policy.waitForText != null || policy.waitForTextGone != null) {
        return matchesTextState(session, policy.waitForText, policy.waitForTextGone)
    }

    val activeSwitched = policy.allowActivePageSwitch && session.id != markers.initialSessionId
    val currentUrl = readCurrentUrl(session.page, session.currentUrl).ifBlank { session.currentUrl }
    val urlChanged = currentUrl != markers.initialUrl
    // Loading the same address again starts a new page without changing it.
    val pageStarted = !activeSwitched && session.pageStarts > markers.pageStarts

    if (policy.waitForNavigationChange && !activeSwitched && !urlChanged && !pageStarted) {
        return false
    }

    // Only a new page under the same address: ready once it has finished loading, or once it is
    // shown and its document reports ready (asking before that would read the old page).
    if (pageStarted && !activeSwitched && !urlChanged) {
        if (session.pageLoaded && !session.isLoading) return true
        return session.pageCommits > session.commitsAtStart && isDocumentReady(session)
    }

    val ready = isDocumentReady(session)
    if (policy.waitForDocumentReady || policy.waitForNavigationChange || activeSwitched || urlChanged) {
        return ready
    }

    if (session.isLoading && !ready) {
        return false
    }

    return ready && System.currentTimeMillis() - markers.startedAt >= 150L
}

private fun isStaticRequest(url: String, acceptHeader: String?): Boolean {
    val lowerUrl = url.lowercase(Locale.ROOT)
    val lowerAccept = acceptHeader?.lowercase(Locale.ROOT).orEmpty()
    return lowerAccept.contains("image/") ||
        lowerAccept.contains("font/") ||
        lowerAccept.contains("text/css") ||
        lowerAccept.contains("javascript") ||
        lowerUrl.endsWith(".png") ||
        lowerUrl.endsWith(".jpg") ||
        lowerUrl.endsWith(".jpeg") ||
        lowerUrl.endsWith(".gif") ||
        lowerUrl.endsWith(".svg") ||
        lowerUrl.endsWith(".css") ||
        lowerUrl.endsWith(".js") ||
        lowerUrl.endsWith(".woff") ||
        lowerUrl.endsWith(".woff2") ||
        lowerUrl.endsWith(".ttf")
}

private fun normalizeConsoleLevel(level: String): String =
    when (level.lowercase(Locale.ROOT)) {
        "warn" -> "warning"
        "tip", "log" -> "info"
        else -> level.lowercase(Locale.ROOT)
    }

private fun consoleSeverity(level: String): Int =
    when (normalizeConsoleLevel(level)) {
        "error" -> 0
        "warning" -> 1
        "info" -> 2
        else -> 3
    }

private fun formatDownloadEvent(event: WebDownloadEvent): String =
    buildString {
        appendLine("- Status: ${event.status}")
        appendLine("- Type: ${event.type}")
        appendLine("- File: ${event.fileName}")
        if (!event.url.isNullOrBlank()) {
            appendLine("- URL: ${event.url}")
        }
        if (!event.savedPath.isNullOrBlank()) {
            appendLine("- Saved path: ${event.savedPath}")
        }
        if (!event.error.isNullOrBlank()) {
            append("- Error: ${event.error}")
        }
    }

/** The page's snapshot text; throws when it cannot be built (for callers that need a real reading). */
internal fun StandardBrowserSessionTools.captureSnapshotText(session: BrowserSnapshotSession): String =
    latestSnapshot(session).yaml

/** The page's snapshot text for another tool's reply, or a note in its place. */
internal fun StandardBrowserSessionTools.replySnapshotText(session: BrowserSnapshotSession): String =
    snapshotForReply(session).let { (snapshot, note) -> snapshot?.yaml ?: note.orEmpty() }

/** A node of the latest snapshot, without building a new one (used to show code for a ref already acted on). */
internal fun StandardBrowserSessionTools.snapshotNode(
    session: BrowserSnapshotSession,
    ref: String
): BrowserSnapshotNode? = session.lastSnapshot?.nodesByRef?.get(ref)

internal fun StandardBrowserSessionTools.captureSnapshotModel(
    session: BrowserSnapshotSession,
    selector: String? = null,
    depth: Int? = null,
    timeoutMs: Long = SNAPSHOT_TIMEOUT_MS
): BrowserSnapshot {
    // Read first: a page that starts meanwhile must not get this reading's id.
    val pageStarts = session.pageStarts
    val selectorLiteral = selector?.let(JSONObject::quote) ?: "null"
    val depthLiteral = depth?.toString() ?: "null"
    val script =
        """
        (function() {
            const selector = $selectorLiteral;
            const depthLimit = $depthLiteral;
            // A huge page (a cloud console has tens of thousands of elements) must still answer in time:
            // the walk stops after a time and size budget, top of the page first, and says so.
            const startedAt = Date.now();
            const timeBudgetMs = $SNAPSHOT_JS_BUDGET_MS;
            const maxEntries = $SNAPSHOT_MAX_ENTRIES;
            const maxChars = $SNAPSHOT_MAX_CHARS;
            let visitedElements = 0;
            let emittedEntries = 0;
            let stoppedBy = "";
            const outOfBudget = () => {
                if (stoppedBy) return true;
                if (emittedEntries >= maxEntries) {
                    stoppedBy = "size";
                } else if ((++visitedElements & 63) === 0 && Date.now() - startedAt > timeBudgetMs) {
                    stoppedBy = "time";
                }
                return !!stoppedBy;
            };
            const normalize = (value) => String(value == null ? "" : value).replace(/\s+/g, " ").trim();
            // One long paragraph or label must not fill the whole snapshot.
            const clip = (text, max) => text.length > max ? text.slice(0, max).trimEnd() + "…" : text;
            const escapeQuoted = (value) => String(value == null ? "" : value).replace(/\\/g, "\\\\").replace(/"/g, '\\"');
            const yamlScalar = (value) => {
                const text = clip(normalize(value), 1000);
                if (!text) {
                    return "";
                }
                if (/^[A-Za-z0-9 _.,!?/+-]+$/.test(text) && !text.includes(": ")) {
                    return text;
                }
                return '"' + escapeQuoted(text) + '"';
            };
            const quotedName = (value) => '"' + escapeQuoted(clip(normalize(value), 300)) + '"';
            // Children as drawn: a shadow host shows its shadow root, and slots show what is put into them.
            const renderedChildren = (element) => {
                const source = element.shadowRoot ? element.shadowRoot.childNodes : element.childNodes;
                const result = [];
                Array.from(source).forEach((node) => {
                    if (node.nodeType === Node.ELEMENT_NODE && String(node.tagName || "").toLowerCase() === "slot") {
                        let assigned = [];
                        try { assigned = node.assignedNodes({ flatten: true }); } catch (_) {}
                        (assigned.length ? assigned : Array.from(node.childNodes)).forEach((child) => result.push(child));
                        return;
                    }
                    result.push(node);
                });
                return result;
            };
            try {
                const isVisible = (element) => {
                    if (!element || element.nodeType !== Node.ELEMENT_NODE) {
                        return false;
                    }
                    const tagName = String(element.tagName || "").toLowerCase();
                    if (tagName === "body" || tagName === "html") {
                        return true;
                    }
                    // The engine's own check is far cheaper than reading the computed style of every element.
                    if (typeof element.checkVisibility === "function") {
                        if (!element.checkVisibility({ visibilityProperty: true })) {
                            return false;
                        }
                        const box = element.getBoundingClientRect();
                        return box.width > 0 || box.height > 0 || element.getClientRects().length > 0;
                    }
                    const currentWindow = element.ownerDocument && element.ownerDocument.defaultView;
                    if (!currentWindow) {
                        return false;
                    }
                    const style = currentWindow.getComputedStyle(element);
                    if (!style || style.visibility === "hidden" || style.display === "none") {
                        return false;
                    }
                    const rect = element.getBoundingClientRect();
                    return rect.width > 0 || rect.height > 0 || element.getClientRects().length > 0;
                };
                // Refs are numbered on from a counter kept on this page, and each element given one is
                // remembered, so nothing has to be searched first. A ref is reused only where this script
                // set it; an aria-ref the page wrote itself is replaced, and finding a ref checks the same
                // record (browserRefResolverScript), so a page's own attribute can never be taken for it.
                if (!(window.__operitRefOwners instanceof WeakMap) || !Number.isFinite(window.__operitNextRef)) {
                    window.__operitRefOwners = new WeakMap();
                    window.__operitNextRef = 1;
                }
                const refOwners = window.__operitRefOwners;
                const ensureRef = (element) => {
                    let ref = normalize(element.getAttribute("aria-ref"));
                    if (!ref || refOwners.get(element) !== ref) {
                        ref = "e" + window.__operitNextRef++;
                        element.setAttribute("aria-ref", ref);
                        refOwners.set(element, ref);
                    }
                    return ref;
                };
                const resolveLabelledBy = (element) => {
                    const ids = normalize(element.getAttribute("aria-labelledby")).split(" ").filter(Boolean);
                    if (!ids.length) {
                        return "";
                    }
                    return normalize(
                        ids.map((id) => {
                            const rootNode = element.getRootNode ? element.getRootNode() : null;
                            const labelElement =
                                (rootNode && rootNode.getElementById ? rootNode.getElementById(id) : null) ||
                                element.ownerDocument.getElementById(id);
                            return labelElement ? normalize(labelElement.innerText || labelElement.textContent) : "";
                        }).filter(Boolean).join(" ")
                    );
                };
                const associatedLabel = (element) => {
                    try {
                        if (element.labels && element.labels.length) {
                            return normalize(
                                Array.from(element.labels)
                                    .map((label) => normalize(label.innerText || label.textContent))
                                    .join(" ")
                            );
                        }
                    } catch (_) {}
                    return "";
                };
                const nodes = [];
                const inlineLeafText = (element) => {
                    const tagName = String(element.tagName || "").toLowerCase();
                    if (tagName === "input" || tagName === "textarea" || tagName === "select") {
                        return "";
                    }
                    return normalize(element.innerText || element.textContent);
                };
                const hasAccessibleLabelHint = (element) => {
                    return !!(
                        normalize(element.getAttribute("aria-label")) ||
                        resolveLabelledBy(element) ||
                        normalize(element.getAttribute("title"))
                    );
                };
                const roleFor = (element) => {
                    const explicitRole = normalize(element.getAttribute("role")).toLowerCase();
                    if (explicitRole && explicitRole !== "presentation" && explicitRole !== "none") {
                        return explicitRole;
                    }
                    const tagName = String(element.tagName || "").toLowerCase();
                    switch (tagName) {
                        case "a":
                            return element.hasAttribute("href") ? "link" : null;
                        case "button":
                            return "button";
                        case "textarea":
                            return "textbox";
                        case "select":
                            return element.multiple || Number(element.size || 0) > 1 ? "listbox" : "combobox";
                        case "img":
                            return "img";
                        case "iframe":
                        case "frame":
                            return "iframe";
                        case "ul":
                        case "ol":
                            return "list";
                        case "li":
                            return "listitem";
                        case "main":
                            return "main";
                        case "nav":
                            return "navigation";
                        case "header":
                            return "banner";
                        case "footer":
                            return "contentinfo";
                        case "article":
                            return "article";
                        case "form":
                            return "form";
                        case "dialog":
                            return "dialog";
                        case "details":
                            return "group";
                        case "fieldset":
                            return "group";
                        case "p":
                            return "paragraph";
                        case "section":
                            return hasAccessibleLabelHint(element) ? "region" : null;
                        case "summary":
                            return "button";
                        case "table":
                            return "table";
                        case "tr":
                            return "row";
                        case "td":
                            return "cell";
                        case "th":
                            return element.getAttribute("scope") === "row" ? "rowheader" : "columnheader";
                        case "option":
                            return "option";
                        case "h1":
                        case "h2":
                        case "h3":
                        case "h4":
                        case "h5":
                        case "h6":
                            return "heading";
                        case "input": {
                            const type = normalize(element.getAttribute("type") || "text").toLowerCase();
                            switch (type) {
                                case "button":
                                case "submit":
                                case "reset":
                                    return "button";
                                case "checkbox":
                                    return "checkbox";
                                case "radio":
                                    return "radio";
                                case "range":
                                    return "slider";
                                case "search":
                                case "email":
                                case "number":
                                case "password":
                                case "tel":
                                case "text":
                                case "url":
                                case "":
                                    return "textbox";
                                default:
                                    return element.tabIndex >= 0 ? "generic" : null;
                            }
                        }
                        default:
                            return element.tabIndex >= 0 || element.isContentEditable ? "generic" : null;
                    }
                };
                const nameFor = (element, role) => {
                    const labelledBy = resolveLabelledBy(element);
                    if (labelledBy) {
                        return labelledBy;
                    }
                    const ariaLabel = normalize(element.getAttribute("aria-label"));
                    if (ariaLabel) {
                        return ariaLabel;
                    }
                    const title = normalize(element.getAttribute("title"));
                    const placeholder = normalize(element.getAttribute("placeholder"));
                    const alt = normalize(element.getAttribute("alt"));
                    if (role === "textbox" || role === "checkbox" || role === "radio" || role === "combobox" || role === "listbox" || role === "slider") {
                        return associatedLabel(element) || placeholder || title || alt;
                    }
                    if (role === "button") {
                        return normalize(element.getAttribute("value")) || inlineLeafText(element) || title;
                    }
                    if (role === "img") {
                        return alt || title;
                    }
                    if (role === "iframe") {
                        return normalize(element.getAttribute("name")) || title;
                    }
                    if (role === "option") {
                        return normalize(element.getAttribute("label")) || inlineLeafText(element) || title;
                    }
                    if (role === "heading" || role === "link") {
                        return inlineLeafText(element) || title;
                    }
                    if (role === "dialog" || role === "main" || role === "navigation" || role === "banner" || role === "contentinfo" || role === "article" || role === "form" || role === "region" || role === "list" || role === "table" || role === "group") {
                        return title;
                    }
                    return "";
                };
                const needsRef = (element, role) => {
                    if (!role) {
                        return false;
                    }
                    if (role === "iframe") {
                        return true;
                    }
                    if (role === "generic") {
                        return element.tabIndex >= 0 || element.isContentEditable;
                    }
                    return role === "link" ||
                        role === "button" ||
                        role === "checkbox" ||
                        role === "radio" ||
                        role === "textbox" ||
                        role === "combobox" ||
                        role === "listbox" ||
                        role === "slider";
                };
                const stateTokens = (element, role) => {
                    const tokens = [];
                    const checked = normalize(element.getAttribute("aria-checked"));
                    if (role === "checkbox" || role === "radio") {
                        if (checked) {
                            tokens.push(checked === "true" ? "checked" : "checked=" + checked);
                        } else if (typeof element.checked === "boolean") {
                            tokens.push(element.checked ? "checked" : "checked=false");
                        }
                    }
                    const pressed = normalize(element.getAttribute("aria-pressed"));
                    if (pressed) {
                        tokens.push("pressed=" + pressed);
                    }
                    const selected = normalize(element.getAttribute("aria-selected"));
                    if (selected) {
                        tokens.push(selected === "true" ? "selected" : "selected=" + selected);
                    }
                    const expanded = normalize(element.getAttribute("aria-expanded"));
                    if (expanded) {
                        tokens.push("expanded=" + expanded);
                    }
                    if (element.disabled || normalize(element.getAttribute("aria-disabled")) === "true") {
                        tokens.push("disabled");
                    }
                    const level = role === "heading"
                        ? (normalize(element.getAttribute("aria-level")) || ((/^h([1-6])$/.exec(String(element.tagName || "").toLowerCase()) || [])[1] || ""))
                        : "";
                    if (level) {
                        tokens.push("level=" + level);
                    }
                    return tokens;
                };
                const directTextEntries = (childNodes) => {
                    const entries = [];
                    let buffer = [];
                    const flush = () => {
                        const text = normalize(buffer.join(" "));
                        if (text) {
                            entries.push({ kind: "text", text: text });
                        }
                        buffer = [];
                    };
                    childNodes.forEach((node) => {
                        if (node.nodeType === Node.TEXT_NODE) {
                            buffer.push(node.textContent || "");
                            return;
                        }
                        if (node.nodeType === Node.ELEMENT_NODE && String(node.tagName || "").toLowerCase() === "br") {
                            buffer.push(" ");
                            return;
                        }
                        flush();
                    });
                    flush();
                    return entries;
                };
                const shouldEmitElement = (element, role, name) => {
                    if (!role) {
                        return false;
                    }
                    if (role === "generic") {
                        return needsRef(element, role);
                    }
                    return (role !== "form" && role !== "region") || !!name;
                };
                const inlineTextRoles = new Set(["paragraph", "listitem", "group", "cell", "rowheader", "columnheader"]);
                const namedRoles = new Set(["heading", "link", "button", "checkbox", "radio", "textbox", "combobox", "listbox", "slider", "img", "dialog", "iframe", "list", "main", "navigation", "banner", "contentinfo", "article", "form", "region", "table", "group", "option"]);
                const textEquivalentNameRoles = new Set(["heading", "link", "button", "option"]);
                const collapseTextEntries = (entries) => {
                    if (!entries.length || entries.some((entry) => entry.kind !== "text")) {
                        return null;
                    }
                    return normalize(entries.map((entry) => entry.text).join(" "));
                };
                const collectEntries = (element, remainingDepth) => {
                    if (!element || element.nodeType !== Node.ELEMENT_NODE || (remainingDepth != null && remainingDepth < 0) || outOfBudget() || !isVisible(element)) {
                        return [];
                    }
                    const role = roleFor(element);
                    const name = role ? nameFor(element, role) : "";
                    const includeSelf = shouldEmitElement(element, role, name);
                    // Counted before its children, so the limit holds however deep the page nests.
                    if (includeSelf || role === "iframe") {
                        emittedEntries++;
                    }
                    if (role === "iframe") {
                        const ref = ensureRef(element);
                        const attributes = stateTokens(element, role);
                        attributes.push("ref=" + ref);
                        let children = [];
                        let readable = false;
                        if (remainingDepth == null || remainingDepth > 0) {
                            try {
                                const frameDocument = element.contentDocument;
                                const frameRoot = frameDocument && (frameDocument.body || frameDocument.documentElement);
                                if (frameRoot) {
                                    readable = true;
                                    children = collectEntries(frameRoot, remainingDepth == null ? null : remainingDepth - 1);
                                }
                            } catch (_) {}
                        } else {
                            readable = true;
                        }
                        if (!readable) {
                            attributes.push("cross-origin: contents not readable, use a screenshot and browser_mouse_click_xy inside it");
                        }
                        return [{ kind: "element", role: role, name: name, ref: ref, attributes: attributes, inlineText: "", children: children }];
                    }
                    const childDepth = includeSelf && remainingDepth != null ? remainingDepth - 1 : remainingDepth;
                    const allowChildTraversal = childDepth == null || childDepth >= 0;
                    const childNodes = renderedChildren(element);
                    const textEntries = directTextEntries(childNodes);
                    const combinedChildren = [];
                    let textIndex = 0;
                    for (let childIndex = 0; childIndex < childNodes.length; childIndex++) {
                        // Out of budget: the rest of this level is not walked either.
                        if (stoppedBy) {
                            break;
                        }
                        const childNode = childNodes[childIndex];
                        if (childNode.nodeType === Node.TEXT_NODE || (childNode.nodeType === Node.ELEMENT_NODE && String(childNode.tagName || "").toLowerCase() === "br")) {
                            const nextText = textEntries[textIndex];
                            if (nextText) {
                                combinedChildren.push(nextText);
                                textIndex++;
                            }
                            continue;
                        }
                        if (childNode.nodeType === Node.ELEMENT_NODE && allowChildTraversal) {
                            collectEntries(childNode, childDepth).forEach((entry) => {
                                combinedChildren.push(entry);
                            });
                        }
                    }
                    if (!includeSelf) {
                        // Cut short: reading the text of all it holds could take as long as the walk itself.
                        if (combinedChildren.length || stoppedBy) {
                            return combinedChildren;
                        }
                        const text = inlineLeafText(element);
                        return text ? [{ kind: "text", text: text }] : [];
                    }
                    const collapsedText = collapseTextEntries(combinedChildren);
                    const attributes = stateTokens(element, role);
                    let ownRef = null;
                    if (needsRef(element, role)) {
                        ownRef = ensureRef(element);
                        attributes.push("ref=" + ownRef);
                    }
                    let inlineText = "";
                    let children = combinedChildren;
                    if (role === "textbox") {
                        // data-operit-vault: a box the vault filled (a two-step code split into one box per digit).
                        const sensitive = element.type === "password" || element.hasAttribute("data-operit-vault") ||
                            /(?:current-password|new-password|one-time-code|cc-number|cc-csc)/i.test(element.autocomplete || "");
                        const value = sensitive ? "" : normalize(element.value);
                        if (value && value !== name) {
                            inlineText = value;
                            children = [];
                        }
                    } else if (inlineTextRoles.has(role)) {
                        const textValue = collapsedText || (!allowChildTraversal ? inlineLeafText(element) : "");
                        if (textValue) {
                            inlineText = textValue;
                            children = [];
                        }
                    } else if (textEquivalentNameRoles.has(role) && name && collapsedText) {
                        children = [];
                    } else if (collapsedText) {
                        inlineText = collapsedText;
                        children = [];
                    }
                    return [{ kind: "element", role: role, name: name, ref: ownRef, attributes: attributes, inlineText: inlineText, children: children }];
                };
                let renderedChars = 0;
                let outputFull = false;
                // Adds a line only while it fits; past the limit the rest is left out and the snapshot says so.
                const accept = (line, lines) => {
                    if (outputFull || renderedChars + line.length + 1 > maxChars) {
                        outputFull = true;
                        stoppedBy = stoppedBy || "chars";
                        return false;
                    }
                    renderedChars += line.length + 1;
                    lines.push(line);
                    return true;
                };
                const renderEntry = (entry, indent, lines) => {
                    // Full: nothing more is formatted.
                    if (outputFull) {
                        return;
                    }
                    const prefix = "  ".repeat(indent) + "- ";
                    if (entry.kind === "text") {
                        accept(prefix + "text: " + yamlScalar(entry.text), lines);
                        return;
                    }
                    let line = prefix + entry.role;
                    if (entry.name && namedRoles.has(entry.role)) {
                        line += " " + quotedName(entry.name);
                    }
                    entry.attributes.forEach((token) => {
                        line += " [" + token + "]";
                    });
                    if (entry.inlineText) {
                        line += ": " + yamlScalar(entry.inlineText);
                    } else if (entry.children.length) {
                        line += ":";
                    }
                    if (!accept(line, lines)) {
                        return;
                    }
                    // Only refs that are shown go back, each with a short name.
                    if (entry.ref) {
                        // A name too long to keep whole is left out, so code shown for this ref finds it by ref
                        // instead of by a shortened name that would match nothing.
                        const fullName = normalize(entry.name);
                        nodes.push(fullName.length > 300
                            ? { ref: entry.ref, role: "generic", name: "" }
                            : { ref: entry.ref, role: entry.role, name: fullName });
                    }
                    entry.children.forEach((child) => renderEntry(child, indent + 1, lines));
                };
                const root = selector ? document.querySelector(selector) : (document.body || document.documentElement);
                if (!root) {
                    throw new Error(selector ? '"' + selector + '" does not match any elements.' : "No root element available.");
                }
                const entries = collectEntries(root, depthLimit);
                const lines = [];
                entries.forEach((entry) => renderEntry(entry, 0, lines));
                if (stoppedBy) {
                    let total = 0;
                    try { total = document.getElementsByTagName("*").length; } catch (_) {}
                    // First, so it is read even if a long reply is cut at its end.
                    lines.unshift(
                        "# Only the first part of this page is listed: it holds more than one snapshot can show" +
                        (total ? " (" + total + " elements)" : "") +
                        ". To read another area, call browser_snapshot with a CSS selector for that area (a small depth keeps it short), " +
                        "or use browser_take_screenshot. If an earlier ref is not accepted, snapshot its area again."
                    );
                }
                return JSON.stringify({
                    ok: true,
                    yaml: lines.join("\n"),
                    nodes,
                    truncated: !!stoppedBy
                });
            } catch (e) {
                return JSON.stringify({
                    ok: false,
                    error: String(e && e.message ? e.message : e)
                });
            }
        })();
        """.trimIndent()
    val json = runJsonScript(session.page, script, "snapshot_capture_error", timeoutMs, readOnly = true)
    if (json?.optBoolean("ok", false) != true) {
        throw RuntimeException(json?.optString("error").orEmpty().ifBlank { "snapshot_capture_error" })
    }
    val nodes = mutableMapOf<String, BrowserSnapshotNode>()
    val array = json?.optJSONArray("nodes") ?: JSONArray()
    for (index in 0 until array.length()) {
        val node = array.optJSONObject(index) ?: continue
        val ref = node.optString("ref").trim()
        if (ref.isBlank()) {
            continue
        }
        nodes[ref] =
            BrowserSnapshotNode(
                ref = ref,
                role = node.optString("role", "generic"),
                name = node.optString("name")
            )
    }
    return BrowserSnapshot(
        sessionId = session.id,
        generation = nextSnapshotGeneration(),
        yaml = json.optString("yaml").trim(),
        nodesByRef = nodes,
        partial = json.optBoolean("truncated") || selector != null || depth != null,
        pageStarts = pageStarts
    )
}

internal fun StandardBrowserSessionTools.locatorExpressionForRef(
    session: BrowserSnapshotSession,
    ref: String
): String {
    val node = snapshotNode(session, ref)
    if (node == null) {
        return "page.locator('[aria-ref=${ref}]')"
    }
    val role = node.role.trim()
    val name = node.name.trim()
    return when {
        role.isBlank() || role == "generic" -> "page.locator('[aria-ref=${ref}]')"
        name.isNotBlank() -> "page.getByRole(${quoteJsCode(role)}, { name: ${quoteJsCode(name)} })"
        else -> "page.getByRole(${quoteJsCode(role)})"
    }
}

internal fun formatBrowserFileLink(title: String, path: String): String =
    "- [$title](${path.replace('\\', '/')})"

internal fun browserRefResolverScript(functionName: String = "__operitResolveRef"): String =
    """
    const $functionName = (refValue) => {
        const wantedRef = String(refValue || "");
        // Only an element the snapshot gave this ref counts (see captureSnapshotModel); a page may carry
        // aria-ref attributes of its own.
        const owners = window.__operitRefOwners;
        // No table means no snapshot has handed out a ref in this document (e.g. it just navigated).
        if (!(owners instanceof WeakMap)) {
            return null;
        }
        const owned = (element) => owners.get(element) === wantedRef;
        // Searches open shadow roots too, matching how the snapshot hands out refs.
        const deepQueryAll = (root, query) => {
            const found = [];
            const stack = [root];
            while (stack.length) {
                const current = stack.pop();
                try { found.push.apply(found, Array.from(current.querySelectorAll(query))); } catch (_) {}
                let all = [];
                try { all = current.querySelectorAll("*"); } catch (_) {}
                for (let i = 0; i < all.length; i++) {
                    if (all[i].shadowRoot) stack.push(all[i].shadowRoot);
                }
            }
            return found;
        };
        const queue = [window];
        const visited = new Set();
        while (queue.length) {
            const currentWindow = queue.shift();
            if (!currentWindow || visited.has(currentWindow)) {
                continue;
            }
            visited.add(currentWindow);
            let currentDocument;
            try {
                currentDocument = currentWindow.document;
            } catch (_) {
                continue;
            }
            if (!currentDocument) {
                continue;
            }
            let target = null;
            try {
                target = currentDocument.querySelector('[aria-ref="' + wantedRef.replace(/["\\]/g, "") + '"]');
            } catch (_) {}
            if (target && !owned(target)) {
                target = null;
            }
            if (!target) {
                target = deepQueryAll(currentDocument, "[aria-ref]").find((element) => {
                    return String(element.getAttribute("aria-ref") || "") === wantedRef && owned(element);
                }) || null;
            }
            if (target) {
                return { element: target, window: currentWindow };
            }
            deepQueryAll(currentDocument, "iframe, frame").forEach((frameElement) => {
                try {
                    if (frameElement.contentWindow && !visited.has(frameElement.contentWindow)) {
                        queue.push(frameElement.contentWindow);
                    }
                } catch (_) {}
            });
        }
        return null;
    };
    """.trimIndent()
