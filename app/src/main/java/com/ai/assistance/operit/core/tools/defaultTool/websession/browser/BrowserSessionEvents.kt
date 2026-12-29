package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.Manifest
import android.net.Uri
import android.webkit.ValueCallback
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.ui.features.websession.browser.isBlankPage
import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

private const val SESSION_EVENTS_TAG = "BrowserSessionEvents"

/*
 * What a tab's page reports, handled the same way for the WebView and the built-in engine.
 * All on the main thread.
 */

internal fun StandardBrowserSessionTools.sessionPageStarted(session: BrowserToolSession, url: String) {
    session.currentUrl = url
    if (!isBlankPage(url)) session.windowUrl = null
    session.pageLoaded = false
    session.isLoading = true
    // Counted after the page is marked loading, so a new count never meets the old page's
    // "loaded". The blank page a new tab opens with is not a page anyone went to; a later
    // about:blank is.
    val opening = !session.anyPageStarted
    session.anyPageStarted = true
    // A page shown from here on belongs to this load.
    session.commitsAtStart = session.pageCommits
    if (!(opening && url == "about:blank")) session.pageStarts++
    // The error page shown after a refused certificate starts with the same URL; keep its reason.
    if (url != session.sslErrorUrl) {
        session.hasSslError = false
        session.sslErrorDetail = null
        session.sslErrorUrl = null
    }
    session.lastPermissionNote = null
    session.passkeyNote = null
    session.lastSnapshot = null
    clearEventLogs(session)
    session.pendingDialog = null
    endSitePermissionQuestion(session)
    notifySessionStateChanged(session)
    if (session.runsUserscripts) userscriptManager.onPageChanged(session.id, url, forceReset = true)
    syncNavigationStateUi(session)
}

internal fun StandardBrowserSessionTools.sessionPageCommitted(session: BrowserToolSession, url: String) {
    session.currentUrl = url
    session.lastSnapshot = null
    notifySessionStateChanged(session)
    if (session.runsUserscripts) userscriptManager.onPageChanged(session.id, url)
    refreshNavigationStateTwice(session)
}

internal fun StandardBrowserSessionTools.sessionPageFinished(session: BrowserToolSession, url: String) {
    session.currentUrl = url
    if (session.runsUserscripts) userscriptManager.onPageChanged(session.id, url)
    session.pageTitle = session.page.title ?: ""
    session.pageLoaded = true
    session.isLoading = false
    notifySessionStateChanged(session)
    applyViewportOverride(session)
    refreshNavigationStateTwice(session)
    injectDownloadHelper(session.page)
    injectTextSelectionHelper(session.page)
    zoomLoadedPage(session)
    // Titles only matter for the user's own history and bookmarks.
    if (session.keepsHistory) ioScope.launch {
        historyStore.updateTitle(url, session.pageTitle)
    }
}

/**
 * Where a page's window went brought no page (a download, another app's link): it is an empty tab now,
 * unless the page that opened it wrote something into it.
 */
internal fun StandardBrowserSessionTools.sessionWindowGotNoPage(session: BrowserToolSession) {
    if (session.windowUrl == null) return
    if (session.isLoading) {
        session.isLoading = false
        refreshSessionUiOnMain(session.id)
    }
    session.page.evaluateJavascript("!(document.body && document.body.hasChildNodes())") { empty ->
        // A page came, or is on its way, meanwhile.
        if (empty != "true" || session.windowUrl == null || session.isLoading) return@evaluateJavascript
        session.windowUrl = null
        refreshSessionUiOnMain(session.id)
    }
}

internal fun StandardBrowserSessionTools.sessionHistoryUpdated(session: BrowserToolSession, url: String, isReload: Boolean) {
    session.currentUrl = url
    val pageTitle = session.page.title.orEmpty()
    notifySessionStateChanged(session)
    refreshNavigationStateTwice(session)
    if (session.keepsHistory) ioScope.launch {
        historyStore.recordVisit(url, pageTitle, isReload)
    }
}

internal fun StandardBrowserSessionTools.sessionTitleChanged(session: BrowserToolSession, title: String?) {
    session.pageTitle = title.orEmpty()
    refreshSessionUiOnMain(session.id)
    if (session.keepsHistory) ioScope.launch {
        historyStore.updateTitle(session.currentUrl, session.pageTitle)
    }
}

/** Blob and data links become downloads; other schemes may open another app. True cancels the navigation. */
internal fun StandardBrowserSessionTools.sessionShouldOverrideNavigation(
    session: BrowserToolSession,
    uri: Uri,
    mainFrame: Boolean = true,
): Boolean {
    val taken = takesNavigation(session, uri, mainFrame)
    if (mainFrame && session.windowUrl != null) {
        val url = uri.toString()
        if (taken) {
            sessionWindowGotNoPage(session)
        } else if (!isBlankPage(url)) {
            // Opened empty, the window is sent on by a script.
            session.windowUrl = url
            if (!session.isLoading) {
                session.isLoading = true
                refreshSessionUiOnMain(session.id)
            }
        }
    }
    return taken
}

private fun StandardBrowserSessionTools.takesNavigation(session: BrowserToolSession, uri: Uri, mainFrame: Boolean): Boolean {
    // An app sign-in's return address: the sign-in takes it, the tab never loads it.
    if (mainFrame && BrowserSignInCatch.offer(session.id, uri)) return true
    val scheme = uri.scheme?.lowercase()
    if (scheme == "blob") {
        injectBlobDownloaderScript(session, uri.toString())
        return true
    }
    if (scheme == "data") {
        handleInlineDownload(
            session = session,
            base64Data = uri.toString(),
            fileName = "download_${System.currentTimeMillis()}",
            mimeType = guessMimeTypeFromDataUrl(uri.toString()),
            type = "data",
            sourceUrl = uri.toString()
        )
        return true
    }
    return handleNavigationOverrideOnMain(session, uri)
}

internal fun StandardBrowserSessionTools.sessionJsDialog(session: BrowserToolSession, dialog: PendingDialog) {
    session.pendingDialog = dialog
    notifySessionStateChanged(session)
    refreshSessionUiOnMain(session.id)
    // Not the text: pages show codes and personal details in dialogs.
    AppLogger.d(SESSION_EVENTS_TAG, "web_session js ${dialog.type} pending (${dialog.message.length} characters)")
}

internal fun StandardBrowserSessionTools.sessionFileChooser(
    session: BrowserToolSession,
    callback: ValueCallback<Array<Uri>>,
    acceptTypes: List<String>,
    multiple: Boolean,
    capture: Boolean
) {
    session.pendingFileChooserCallback?.onReceiveValue(null)
    session.pendingFileChooserCallback = callback
    session.pendingFileChooserAccept =
        acceptTypes
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    session.pendingFileChooserMultiple = multiple
    session.pendingFileChooserCapture = capture
    session.lastFileChooserRequestAt = System.currentTimeMillis()
    notifySessionStateChanged(session)
    AppLogger.d(SESSION_EVENTS_TAG, "Captured file chooser request for session=${session.id}, multiple=$multiple")
}

internal fun StandardBrowserSessionTools.sessionSslError(session: BrowserToolSession, url: String, reason: String) {
    AppLogger.w(SESSION_EVENTS_TAG, "web_session SSL error, refusing the connection. session=${session.id}, site=${siteForLog(url)}")
    session.hasSslError = true
    session.sslErrorDetail = "$reason ($url)"
    session.sslErrorUrl = url
    notifySessionStateChanged(session)
    updateNavigationState(session)
    refreshSessionUiOnMain(session.id)
}

/** The page's renderer is gone: the tab closes and the AI can reopen it from the crashed-tab list. */
internal fun StandardBrowserSessionTools.sessionRenderProcessGone(session: BrowserToolSession, crashed: Boolean) {
    AppLogger.e(SESSION_EVENTS_TAG, "web_session render process gone: session=${session.id}, didCrash=$crashed")
    session.pageLoaded = false
    session.isLoading = false
    session.lastSnapshot = null
    session.pendingDialog?.cancel()
    session.pendingDialog = null
    endSitePermissionQuestion(session)
    session.pendingFileChooserCallback?.onReceiveValue(null)
    session.pendingFileChooserCallback = null
    notifySessionStateChanged(session)
    session.currentUrl.takeIf { it.isNotBlank() && it != "about:blank" && !session.isIncognito }?.let { url ->
        StandardBrowserSessionTools.crashedTabs.add(
            StandardBrowserSessionTools.CrashedTab(
                url = url,
                title = session.pageTitle,
                profileName = session.profileName,
                at = System.currentTimeMillis(),
                crashed = crashed,
                browserTaskId = session.browserTaskId,
            )
        )
        while (StandardBrowserSessionTools.crashedTabs.size > 10) {
            StandardBrowserSessionTools.crashedTabs.removeAt(0)
        }
    }
    closeSession(session.id)
    showToast(
        if (crashed) {
            context.getString(R.string.web_session_render_process_crashed)
        } else {
            context.getString(R.string.web_session_render_process_gone)
        }
    )
}

/** Navigation state now, and again once the page has settled this frame. */
internal fun StandardBrowserSessionTools.refreshNavigationStateTwice(session: BrowserToolSession) {
    syncNavigationStateUi(session)
    session.page.view.post { syncNavigationStateUi(session) }
}

/** Answers an open dialog with Cancel, whichever engine asked. */
internal fun PendingDialog.cancel() {
    jsPromptResult?.cancel()
    jsResult?.cancel()
    answer?.invoke(false, null)
}

/*
 * The built-in engine's tabs.
 */

/** The app's script objects (downloads, async results, text selection) run off the page's thread, as WebView's do. */
private val engineBridgeExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "operit-engine-bridge").apply { isDaemon = true }
}

/** A tab on the built-in engine, or null when there is none or it cannot start. */
internal fun StandardBrowserSessionTools.createEngineSessionOnMain(
    sessionId: String,
    sessionName: String?,
    customUserAgent: String?,
    profileName: String,
    browserTaskId: String?,
    popup: EngineBrowserPage? = null,
): BrowserToolSession? {
    val engine = BrowserEngines.current ?: return null
    val page =
        popup ?: runCatching { engine.createPage(context.applicationContext, profileName, desktopModeOf(browserTaskId)) }
            .onFailure { AppLogger.e(SESSION_EVENTS_TAG, "The browser engine could not open a tab; using the WebView", it) }
            .getOrNull() ?: return null
    val session =
        BrowserToolSession(
            id = sessionId,
            page = page,
            sessionName = sessionName,
            customUserAgent = customUserAgent,
            profileName = profileName,
            browserTaskId = browserTaskId,
        )
    if (desktopModeOf(browserTaskId)) {
        session.viewportWidthPx = StandardBrowserSessionTools.DEFAULT_DESKTOP_VIEWPORT_WIDTH
        session.viewportHeightPx = StandardBrowserSessionTools.DEFAULT_DESKTOP_VIEWPORT_HEIGHT
    }
    page.view.contentDescription = context.getString(R.string.web_session_accessibility_web_content)
    page.events = engineEvents(session)
    applySessionUserAgent(session, resolveUserAgent(customUserAgent, desktopModeOf(browserTaskId)))
    BrowserCdp.attachEngineOnMain(this, session, page)
    if (session.runsUserscripts) userscriptManager.attachSession(session.id, session.page)
    attachPasskeysOnMain(session)
    applyOwnLookOnMain(session)
    return session
}

private fun StandardBrowserSessionTools.engineEvents(session: BrowserToolSession): BrowserPageEvents {
    val downloadBridge = BrowserWebDownloadBridge(this, session)
    val asyncBridge = BrowserAsyncBridge()
    val selectionBridge = BrowserTextSelectionBridge()
    return object : BrowserPageEvents {
        override fun onPageStarted(url: String) = sessionPageStarted(session, url)

        override fun onUrlChanged(url: String) {
            sessionPageCommitted(session, url)
            sessionHistoryUpdated(session, url, isReload = false)
        }

        override fun onPageFinished(url: String) {
            sessionPageFinished(session, url)
            if (isBlankPage(url) && !session.windowUrl.isNullOrEmpty()) sessionWindowGotNoPage(session)
        }

        override fun interceptRequest(request: android.webkit.WebResourceRequest): android.webkit.WebResourceResponse? =
            userscriptManager.interceptWebRequest(session.id, request)

        override fun onTitleChanged(title: String) = sessionTitleChanged(session, title)

        override fun shouldOverrideNavigation(url: String, mainFrame: Boolean): Boolean =
            sessionShouldOverrideNavigation(session, Uri.parse(url), mainFrame)

        override fun onSslError(url: String, reason: String) = sessionSslError(session, url, reason)

        override fun onRenderProcessGone(crashed: Boolean) = sessionRenderProcessGone(session, crashed)

        override fun onConsoleMessage(level: String, message: String, sourceId: String?, lineNumber: Int?) {
            appendConsoleEntry(session, BrowserConsoleEntry(level, message, sourceId, lineNumber))
        }

        override fun onJsDialog(
            type: String,
            message: String,
            defaultValue: String?,
            url: String?,
            answer: (Boolean, String?) -> Unit
        ) = sessionJsDialog(session, PendingDialog(type, message, defaultValue, url, answer = answer))

        override fun onFileChooser(acceptTypes: List<String>, multiple: Boolean, answer: (Array<Uri>?) -> Unit) =
            sessionFileChooser(session, ValueCallback { answer(it) }, acceptTypes, multiple, capture = false)

        override fun lastAiReachedNanos(): Long = session.lastAiReachedNanos

        override fun onPermissionRequest(request: Any, origin: String, kinds: Set<String>, answer: (Boolean) -> Unit) =
            handleEnginePermissionRequest(session, request, origin, kinds, answer)

        override fun onPermissionRequestCanceled(request: Any) = withdrawPageRequests(session) { it === request }

        override fun onCreateWindow(popup: EngineBrowserPage, url: String): Boolean {
            val popupSession = runCatching { createPopupSessionOnMain(session, popup, url) }
                .onFailure { AppLogger.w(SESSION_EVENTS_TAG, "Could not open the page's window: ${it.message}") }
                .getOrNull() ?: return false
            refreshSessionUiOnMain(popupSession.id)
            return true
        }

        override fun onCloseWindow(popup: EngineBrowserPage) {
            StandardBrowserSessionTools.sessions.values.firstOrNull { it.page === popup }?.let { closeSession(it.id) }
        }

        override fun onDownload(url: String, mimeType: String?, suggestedName: String?, contentLength: Long) {
            val disposition = suggestedName?.takeIf { it.isNotBlank() }?.let { "attachment; filename=\"${it.replace("\"", "")}\"" }
            createDownloadListener(session).onDownloadStart(url, session.page.userAgent, disposition, mimeType, contentLength)
        }

        override val takesEngineDownloads: Boolean get() = true

        override fun onEngineDownload(download: EngineDownload): String? = startEngineManagedDownload(session, download)

        override fun onScriptBridge(bridge: String, method: String, args: JSONArray) {
            engineBridgeExecutor.execute {
                runCatching {
                    when (bridge) {
                        "OperitWebDownloadBridge" -> when (method) {
                            "downloadBase64" -> downloadBridge.downloadBase64(args.optString(0), args.optString(1), args.optString(2))
                            "log" -> downloadBridge.log(args.optString(0))
                        }
                        "OperitAsyncBridge" -> when (method) {
                            "resolve" -> asyncBridge.resolve(args.optString(0), args.optString(1))
                            "reject" -> asyncBridge.reject(args.optString(0), args.optString(1))
                        }
                        "OperitTextSelectionBridge" -> when (method) {
                            "showActions" -> selectionBridge.showActions(args.optDouble(0), args.optDouble(1))
                            "performHapticFeedback" -> selectionBridge.performHapticFeedback()
                            "hideActions" -> selectionBridge.hideActions()
                        }
                    }
                }.onFailure { AppLogger.w(SESSION_EVENTS_TAG, "Script call $bridge.$method failed: ${it.message}") }
            }
        }
    }
}

/**
 * Whether the user lets [origin] use [kinds] under [profile], asked in a dialog: for the tool that
 * saves site answers. A kind saved as blocked is asked again (the tool means to change it); "allow"
 * is remembered, a refusal or a closed question changes nothing.
 */
private suspend fun StandardBrowserSessionTools.confirmSitePermissionsInTurn(
    profile: String,
    origin: String?,
    kinds: Collection<String>,
    stillWanted: () -> Boolean,
): Boolean {
    // Looked up at the head of the queue: an answer given to a request queued before counts.
    val unknown = kinds.distinct().filter { kind ->
        origin == null || BrowserSitePermissions.decision(context, profile, origin, kind) != true
    }
    if (unknown.isEmpty()) return true
    val allow =
        WebSessionPermissionRequestCoordinator.askSite(context.applicationContext, origin.orEmpty(), unknown, stillWanted)
            ?: return false
    if (!allow) return false
    // Checked and saved on the main thread, where the page moves on: an answer to a page that is
    // gone is neither kept nor used.
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        if (!stillWanted()) return@withContext false
        if (origin != null) unknown.forEach { BrowserSitePermissions.set(context, profile, origin, it, true) }
        true
    }
}

/** The user's word on [kinds] for [origin], asked if needed; for the tool that saves site answers. */
internal suspend fun StandardBrowserSessionTools.confirmSitePermissions(
    profile: String,
    origin: String,
    kinds: Collection<String>,
): Boolean =
    WebSessionPermissionRequestCoordinator.inSiteTurn {
        confirmSitePermissionsInTurn(profile, origin, kinds) { true }
    }

/**
 * A page's request for [kinds]: the user's word for the site first, asked in the tab's own bar,
 * then Android's permissions [androidPermissions]. Holding the Android permission is not enough: it
 * is the app's, not any site's. One question per tab at a time; Android's prompt, a screen of its
 * own, one at a time overall (only when it has to show). Null when the user refused, or when the
 * request stopped mattering ([stillWanted] false) before it was answered. A [live] request the
 * page withdraws while it waits behind another question of its tab ends then (cancelled).
 */
internal suspend fun StandardBrowserSessionTools.askSiteThenAndroid(
    session: BrowserToolSession,
    origin: String?,
    kinds: Collection<String>,
    stillWanted: () -> Boolean,
    androidPermissions: Collection<String>,
    live: LivePageRequest? = null,
): Map<String, Boolean>? {
    live?.queuedJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
    // Withdrawn before it was even queued: the withdrawal could not reach the job.
    if (live?.withdrawn?.get() == true) return null
    return session.sitePermissionTurn.withLock {
        live?.queuedJob = null
        if (!stillWanted()) return@withLock null
        if (!confirmPageSitePermissions(session, origin, kinds, stillWanted) || !stillWanted()) return@withLock null
        val results =
            if (androidPermissions.all(::holdsAndroidPermission)) {
                androidPermissions.associateWith { true }
            } else {
                // Another tab's prompt may come first: the request is looked at again after the wait.
                WebSessionPermissionRequestCoordinator.inSiteTurn {
                    if (stillWanted()) ensureAndroidPermissions(androidPermissions, stillWanted) else null
                } ?: return@withLock null
            }
        if (!stillWanted()) null else results
    }
}

private fun StandardBrowserSessionTools.holdsAndroidPermission(permission: String): Boolean =
    androidx.core.content.ContextCompat.checkSelfPermission(context, permission) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

/**
 * Saved answers count: a saved "don't allow" refuses, a saved "always" allows. Other kinds are
 * asked in the tab's bar: "allow once" lets this request through only, "always" is remembered for
 * the site under this login, "don't allow" refuses this request only.
 */
private suspend fun StandardBrowserSessionTools.confirmPageSitePermissions(
    session: BrowserToolSession,
    origin: String?,
    kinds: Collection<String>,
    stillWanted: () -> Boolean,
): Boolean {
    val profile = session.profileName
    // Looked up at the head of the tab's queue: an answer given to a request before counts.
    if (origin != null && kinds.any { BrowserSitePermissions.decision(context, profile, origin, it) == false }) return false
    val unknown = kinds.distinct().filter { kind ->
        origin == null || BrowserSitePermissions.decision(context, profile, origin, kind) != true
    }
    if (unknown.isEmpty()) return true
    val answer = askSiteInBar(session, origin, unknown, stillWanted) ?: return false
    // Checked and saved on the main thread, where the page moves on: an answer to a page that is
    // gone is neither kept nor used.
    return withContext(Dispatchers.Main) {
        if (!stillWanted()) return@withContext false
        if (origin != null && answer == SitePermissionAnswer.ALWAYS) {
            unknown.forEach { BrowserSitePermissions.set(context, profile, origin, it, true) }
        }
        answer != SitePermissionAnswer.BLOCK
    }
}

private val sitePermissionIds = AtomicLong()
private const val SITE_QUESTION_RECHECK_MS = 5_000L

/**
 * Shows the question in [session]'s bar and waits, as long as the user takes: the bar does not
 * block the page, so the user can look at the site first. Null when the page moved on or the tab
 * closed before an answer.
 */
private suspend fun StandardBrowserSessionTools.askSiteInBar(
    session: BrowserToolSession,
    origin: String?,
    kinds: List<String>,
    stillWanted: () -> Boolean,
): SitePermissionAnswer? {
    val pending = PendingSitePermission(sitePermissionIds.incrementAndGet(), origin, kinds, stillWanted)
    val shown =
        withContext(Dispatchers.Main) {
            if (!stillWanted()) return@withContext false
            session.pendingSitePermission = pending
            session.lastPermissionNote =
                "${origin ?: "the page"} asked for ${kinds.joinToString(", ")}: waiting for the user to answer in the browser"
            notifySessionStateChanged(session)
            refreshSessionUiOnMain(session.id)
            true
        }
    if (!shown) return null
    try {
        // Ended at once on navigation, tab close and the page withdrawing the request; the slow
        // check covers any other way a tab goes.
        while (true) {
            kotlinx.coroutines.withTimeoutOrNull(SITE_QUESTION_RECHECK_MS) { pending.answer.await() }
            // Read from the answer itself: one given just as the wait ran out still counts.
            if (pending.answer.isCompleted) return pending.answer.await()
            if (!stillWanted()) return null
        }
    } finally {
        withContext(NonCancellable + Dispatchers.Main) {
            if (session.pendingSitePermission === pending) {
                session.pendingSitePermission = null
                refreshSessionUiOnMain(session.id)
            }
        }
    }
}

/** The tab's site question ends unanswered: its page moved on, or the tab or its page is gone. Main thread. */
internal fun StandardBrowserSessionTools.endSitePermissionQuestion(session: BrowserToolSession) {
    val pending = session.pendingSitePermission ?: return
    session.pendingSitePermission = null
    pending.answer.complete(null)
}

/**
 * Starts tracking a page's permission request [request] (the engine's own request object): the
 * returned entry is marked when the page withdraws it. Main thread.
 */
internal fun trackPageRequest(session: BrowserToolSession, request: Any): LivePageRequest =
    LivePageRequest().also { session.livePageRequests[request] = it }

/** [request] got its answer; nothing to withdraw any more. Main thread. */
internal fun untrackPageRequest(session: BrowserToolSession, request: Any) {
    session.livePageRequests.remove(request)
}

/**
 * The page withdrew the requests [matching] picks: their answers will not be used, and a question
 * the bar shows for one of them goes away now. Requests still waiting their turn stop waiting.
 * Main thread.
 */
internal fun StandardBrowserSessionTools.withdrawPageRequests(session: BrowserToolSession, matching: (Any) -> Boolean) {
    val withdrawn = session.livePageRequests.keys.filter(matching)
    if (withdrawn.isEmpty()) return
    withdrawn.forEach { request ->
        session.livePageRequests.remove(request)?.let { live ->
            live.withdrawn.set(true)
            live.queuedJob?.cancel()
        }
    }
    val pending = session.pendingSitePermission ?: return
    if (!pending.stillWanted()) {
        endSitePermissionQuestion(session)
        refreshSessionUiOnMain(session.id)
    }
}

/**
 * The user's tap on a tab's site question: "once", "always" or "block" answer it, "later" puts it
 * aside as a small chip, "expand" brings it back. Main thread.
 */
internal fun StandardBrowserSessionTools.handleSitePermissionActionOnMain(requestId: Long, action: String) {
    val session = StandardBrowserSessionTools.sessions.values.firstOrNull { it.pendingSitePermission?.id == requestId } ?: return
    val pending = session.pendingSitePermission ?: return
    when (action) {
        "later" -> pending.collapsed = true
        "expand" -> pending.collapsed = false
        "once", "always", "block" -> {
            // The bar goes at once; the request finishes in the background.
            session.pendingSitePermission = null
            pending.answer.complete(
                when (action) {
                    "once" -> SitePermissionAnswer.ONCE
                    "always" -> SitePermissionAnswer.ALWAYS
                    else -> SitePermissionAnswer.BLOCK
                }
            )
        }
        else -> return
    }
    refreshSessionUiOnMain(session.id)
}

/**
 * A permission request matters while its tab is open and still shows the document that asked:
 * the page the tab had loaded when the request came ([pageStarts]), whichever frame asked, and the
 * page has not [withdrawn] it.
 */
internal fun siteQuestionStillWanted(
    session: BrowserToolSession,
    live: LivePageRequest? = null,
): () -> Boolean {
    val starts = session.pageStarts
    return {
        StandardBrowserSessionTools.sessions[session.id] === session && session.pageStarts == starts &&
            live?.withdrawn?.get() != true
    }
}

/**
 * Camera, microphone and location requests of an engine tab: a saved "deny" for the site wins,
 * then the user allows the site, then the Android permission decides. Kinds the browser does not offer are refused.
 */
internal fun StandardBrowserSessionTools.handleEnginePermissionRequest(
    session: BrowserToolSession,
    request: Any,
    rawOrigin: String,
    kinds: Set<String>,
    answer: (Boolean) -> Unit
) {
    val origin = BrowserSitePermissions.originOf(rawOrigin)
    val kindsText = kinds.joinToString(", ")
    val site = origin ?: "the page"
    val offered = setOf("camera", "microphone", "location")
    if (kinds.isEmpty() || !offered.containsAll(kinds)) {
        answer(false)
        session.lastPermissionNote = "$site asked for $kindsText: refused (not offered by this browser)"
        return
    }
    val refused = kinds.filter { kind ->
        origin != null && BrowserSitePermissions.decision(context, session.profileName, origin, kind) == false
    }
    if (refused.isNotEmpty()) {
        answer(false)
        session.lastPermissionNote = "$site asked for $kindsText: refused by a saved site setting"
        return
    }
    val required =
        kinds.flatMap { kind ->
            when (kind) {
                "camera" -> listOf(Manifest.permission.CAMERA)
                "microphone" -> listOf(Manifest.permission.RECORD_AUDIO)
                else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            }
        }
    val live = trackPageRequest(session, request)
    val stillWanted = siteQuestionStillWanted(session, live)
    ioScope.launch {
        val results = askSiteThenAndroid(session, origin, kinds, stillWanted, required, live)
        if (results == null) {
            StandardBrowserSessionTools.mainHandler.post {
                untrackPageRequest(session, request)
                answer(false)
                session.lastPermissionNote = "$site asked for $kindsText: refused (by the user, or the page moved on)"
            }
            return@launch
        }
        val granted = kinds.all { kind ->
            when (kind) {
                "camera" -> results[Manifest.permission.CAMERA] == true
                "microphone" -> results[Manifest.permission.RECORD_AUDIO] == true
                else -> results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            }
        }
        StandardBrowserSessionTools.mainHandler.post {
            untrackPageRequest(session, request)
            // The page may have moved on since the answer: it gets nothing then.
            val stillHere = stillWanted()
            answer(granted && stillHere)
            session.lastPermissionNote =
                "$site asked for $kindsText: " + when {
                    !stillHere -> "refused (the page moved on)"
                    granted -> "allowed"
                    else -> "refused (Android permission not given)"
                }
            if (!granted && stillHere) showToast(context.getString(R.string.web_session_permission_denied))
        }
    }
}
