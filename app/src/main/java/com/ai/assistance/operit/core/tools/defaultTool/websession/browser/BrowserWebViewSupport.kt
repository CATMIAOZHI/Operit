package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.core.tools.defaultTool.websession.userscript.UserscriptInstallSourceType
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.ui.features.websession.browser.isBlankPage
import java.util.LinkedHashSet
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val WEBVIEW_SUPPORT_TAG = "BrowserSessionTools"

/**
 * Desktop or phone mode of a tab. The user's own tabs follow the switch in the browser menu; an
 * Orbit task's tabs keep desktop mode whatever the user picks, so switching never changes the
 * pages Orbit works on.
 */
internal fun desktopModeOf(browserTaskId: String?): Boolean =
    browserTaskId != null || StandardBrowserSessionTools.desktopModeEnabled

internal fun StandardBrowserSessionTools.createSessionOnMain(
    appContext: Context,
    sessionId: String,
    sessionName: String?,
    customUserAgent: String?,
    profileName: String = BrowserProfiles.currentScope() ?: BrowserProfiles.MAIN,
    browserTaskId: String? = BrowserTaskScope.current(),
    enginePopup: EngineBrowserPage? = null,
    /** False for a WebView page's window, which must be a WebView too. */
    useEngine: Boolean = true,
): BrowserToolSession {
    // The browser build opens its tabs on the built-in engine; the WebView stays the fallback.
    if (useEngine || enginePopup != null) {
        createEngineSessionOnMain(sessionId, sessionName, customUserAgent, profileName, browserTaskId, enginePopup)
            ?.let { return it }
    }
    check(enginePopup == null) { "The engine's window could not get a tab" }
    BrowserCdp.enableDebuggingOnMain()
    val webView = com.ai.assistance.operit.features.orbit.proxy.OrbitWebView(resolveWebViewContext(appContext))
    try {
        BrowserProfiles.applyTo(webView, profileName)
    } catch (e: Throwable) {
        webView.destroy()
        throw e
    }
    val session =
        BrowserToolSession(
            id = sessionId,
            page = WebViewBrowserPage(webView),
            sessionName = sessionName,
            customUserAgent = customUserAgent,
            profileName = profileName,
            browserTaskId = browserTaskId,
        )
    if (desktopModeOf(browserTaskId)) {
        session.viewportWidthPx = StandardBrowserSessionTools.DEFAULT_DESKTOP_VIEWPORT_WIDTH
        session.viewportHeightPx = StandardBrowserSessionTools.DEFAULT_DESKTOP_VIEWPORT_HEIGHT
    }
    configureWebView(session, webView, resolveUserAgent(customUserAgent, desktopModeOf(browserTaskId)))
    if (session.runsUserscripts) userscriptManager.attachSession(session.id, session.page)
    attachPasskeysOnMain(session)
    applyOwnLookOnMain(session)
    return session
}

internal fun StandardBrowserSessionTools.resolveWebViewContext(fallbackContext: Context): Context {
    val currentActivity = ActivityLifecycleManager.getCurrentActivity()
    return if (currentActivity != null && !currentActivity.isFinishing && !currentActivity.isDestroyed) {
        currentActivity
    } else {
        fallbackContext
    }
}

// WrongConstant: WebViewFeature.WEB_AUTHENTICATION is newer than the list lint checks against.
@SuppressLint("ClickableViewAccessibility", "WrongConstant")
internal fun StandardBrowserSessionTools.configureWebView(
    session: BrowserToolSession,
    webView: WebView,
    userAgent: String
) {
    with(webView.settings) {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        setSupportMultipleWindows(true)
        javaScriptCanOpenWindowsAutomatically = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        allowFileAccess = true
        allowContentAccess = true
        cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        setGeolocationEnabled(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                safeBrowsingEnabled = true
            } catch (e: Throwable) {
                AppLogger.w(WEBVIEW_SUPPORT_TAG, "Failed to enable safe browsing: ${e.message}")
            }
        }
        // Passkeys for the page's own site. Credential Manager takes an origin only on Android 14+,
        // and each password manager still decides whether it trusts Operit as a browser.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)
        ) {
            try {
                WebSettingsCompat.setWebAuthenticationSupport(this, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER)
            } catch (e: Throwable) {
                AppLogger.w(WEBVIEW_SUPPORT_TAG, "Failed to enable passkeys: ${e.message}")
            }
        }
    }
    applySessionUserAgent(session, userAgent)
    configureCookiePolicy(webView, session.profileName)

    webView.apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = false
        isHapticFeedbackEnabled = false
        contentDescription = context.getString(R.string.web_session_accessibility_web_content)
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    view.isLongClickable = false
                    view.isHapticFeedbackEnabled = false
                    if (!view.hasFocus()) {
                        view.requestFocus()
                    }
                }

                MotionEvent.ACTION_UP -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }

                MotionEvent.ACTION_CANCEL -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }
        addJavascriptInterface(BrowserWebDownloadBridge(this@configureWebView, session), "OperitWebDownloadBridge")
        addJavascriptInterface(BrowserAsyncBridge(), "OperitAsyncBridge")
        addJavascriptInterface(BrowserTextSelectionBridge(), "OperitTextSelectionBridge")
        val downloads = createDownloadListener(session)
        setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            sessionWindowGotNoPage(session)
            downloads.onDownloadStart(url, userAgent, contentDisposition, mimeType, contentLength)
        }
        setOnLongClickListener { true }
        isLongClickable = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            isScreenReaderFocusable = true
        }
    }

    webView.webChromeClient =
        object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                val message = resultMsg ?: return false
                val transport = message.obj as? WebView.WebViewTransport ?: return false
                val popupSession = runCatching { createPopupSessionOnMain(session) }.getOrNull() ?: return false
                transport.webView = popupSession.webView
                message.sendToTarget()
                refreshSessionUiOnMain(popupSession.id)
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                super.onCloseWindow(window)
                val popupSession = window?.let(::findSessionByWebView)
                if (popupSession != null) {
                    closeSession(popupSession.id)
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                sessionTitleChanged(session, title)
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    appendConsoleEntry(
                        session,
                        BrowserConsoleEntry(
                            level = consoleMessage.messageLevel().name.lowercase(Locale.ROOT),
                            message = consoleMessage.message().orEmpty(),
                            sourceId = consoleMessage.sourceId(),
                            lineNumber = consoleMessage.lineNumber()
                        )
                    )
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) {
                    return false
                }
                sessionFileChooser(
                    session,
                    filePathCallback,
                    fileChooserParams?.acceptTypes.orEmpty().toList(),
                    multiple = fileChooserParams?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE,
                    capture = fileChooserParams?.isCaptureEnabled == true
                )
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) {
                    return
                }
                handleWebPermissionRequest(session, request)
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (request != null) withdrawPageRequests(session) { it === request }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (origin.isNullOrBlank() || callback == null) {
                    callback?.invoke(origin.orEmpty(), false, false)
                    return
                }
                handleGeolocationPermissionRequest(session, origin, callback)
            }

            // Names no request: every location question of this tab goes.
            override fun onGeolocationPermissionsHidePrompt() {
                withdrawPageRequests(session) { it is GeolocationPermissions.Callback }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: android.webkit.JsResult?
            ): Boolean {
                sessionJsDialog(
                    session,
                    PendingDialog(
                        type = "alert",
                        message = message.orEmpty(),
                        url = url,
                        jsResult = result
                    )
                )
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: android.webkit.JsResult?
            ): Boolean {
                sessionJsDialog(
                    session,
                    PendingDialog(
                        type = "confirm",
                        message = message.orEmpty(),
                        url = url,
                        jsResult = result
                    )
                )
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: android.webkit.JsPromptResult?
            ): Boolean {
                sessionJsDialog(
                    session,
                    PendingDialog(
                        type = "prompt",
                        message = message.orEmpty(),
                        defaultValue = defaultValue,
                        url = url,
                        jsPromptResult = result
                    )
                )
                return true
            }
        }

    webView.webViewClient =
        object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                sessionPageStarted(session, url)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                super.onPageCommitVisible(view, url)
                // The new page is shown: its own document can now be asked whether it is ready.
                session.pageCommits++
                sessionPageCommitted(session, url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                sessionPageFinished(session, url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                sessionShouldOverrideNavigation(session, request.url, mainFrame = request.isForMainFrame)

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): android.webkit.WebResourceResponse? {
                recordNetworkRequest(session, request)
                return userscriptManager.interceptWebRequest(session.id, request)
                    ?: super.shouldInterceptRequest(view, request)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                sessionHistoryUpdated(session, url, isReload)
            }

            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: android.net.http.SslError
            ) {
                val reason =
                    when (error.primaryError) {
                        android.net.http.SslError.SSL_EXPIRED -> "the certificate has expired"
                        android.net.http.SslError.SSL_NOTYETVALID -> "the certificate is not valid yet"
                        android.net.http.SslError.SSL_IDMISMATCH -> "the certificate is for a different site"
                        android.net.http.SslError.SSL_UNTRUSTED -> "the certificate is not from a trusted authority"
                        android.net.http.SslError.SSL_DATE_INVALID -> "the certificate date is invalid"
                        else -> "the certificate is invalid"
                    }
                sessionSslError(session, error.url, reason)
                // Proceeding would let anyone on the network read or change the page, logins included.
                handler.cancel()
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: android.webkit.RenderProcessGoneDetail
            ): Boolean {
                AppLogger.e(WEBVIEW_SUPPORT_TAG, "WebView renderer priority at exit: ${detail.rendererPriorityAtExit()}")
                sessionRenderProcessGone(session, detail.didCrash())
                return true
            }
        }
}

internal fun StandardBrowserSessionTools.ensureOverlayOnMain(
    appContext: Context,
    initialExpanded: Boolean = false,
    syncUi: Boolean = true
): WebSessionBrowserHost {
    StandardBrowserSessionTools.browserHost?.let { return it }

    synchronized(StandardBrowserSessionTools.overlayLock) {
        StandardBrowserSessionTools.browserHost?.let { return it }

        val host =
            WebSessionBrowserHost(
                appContext = appContext,
                store = historyStore,
                userscriptStore = userscriptManager.uiStore,
                callbacks = createBrowserHostCallbacks(appContext)
            )
        StandardBrowserSessionTools.browserHost = host
        host.ensureCreated(initialExpanded = initialExpanded)
        // Restore download state once for the singleton host off the main thread without blocking first paint.
        ioScope.launch {
            val manager = browserDownloadManager()
            StandardBrowserSessionTools.mainHandler.post {
                if (StandardBrowserSessionTools.browserHost === host) {
                    initializeBrowserDownloadSupport(host = host, manager = manager)
                    refreshSessionUiOnMain()
                }
            }
        }
        if (syncUi) {
            refreshSessionUiOnMain()
        }
        return host
    }
}

internal fun StandardBrowserSessionTools.createBrowserHostCallbacks(
    appContext: Context
): WebSessionBrowserHost.Callbacks =
    object : WebSessionBrowserHost.Callbacks {
        override val own: BrowserOwnActions = createBrowserOwnActions(appContext)

        override fun onNavigate(url: String) {
            runOnMainSync<Unit> {
                openUrlOnMain(appContext, url)
            }
        }

        override fun onBack() {
            runOnMainSync<Unit> {
                val session = getActiveSessionOnMain() ?: return@runOnMainSync
                ensureSessionAttachedOnMain(session.id)
                if (session.page.canGoBack()) {
                    session.page.goBack()
                }
                refreshNavigationStateAsync(session)
            }
        }

        override fun onForward() {
            runOnMainSync<Unit> {
                val session = getActiveSessionOnMain() ?: return@runOnMainSync
                ensureSessionAttachedOnMain(session.id)
                if (session.page.canGoForward()) {
                    session.page.goForward()
                }
                refreshNavigationStateAsync(session)
            }
        }

        override fun onRefreshOrStop() {
            runOnMainSync<Unit> {
                if (StandardBrowserSessionTools.pendingOwnLaunching &&
                    com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == null
                ) {
                    StandardBrowserSessionTools.clearPendingOwnLaunchOnMain()
                    syncProjectedBrowserStateOnMain()
                    return@runOnMainSync
                }
                val session = getActiveSessionOnMain() ?: return@runOnMainSync
                ensureSessionAttachedOnMain(session.id)
                if (session.isLoading) {
                    session.page.stopLoading()
                    session.isLoading = false
                } else {
                    session.pageLoaded = false
                    session.isLoading = true
                    session.page.reload()
                }
                refreshNavigationStateAsync(session)
            }
        }

        override fun onSelectTab(sessionId: String) {
            runOnMainSync<Unit> {
                if (sessionId == StandardBrowserSessionTools.PENDING_OWN_TAB_ID) return@runOnMainSync
                val watched = com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value
                if (watched != null && StandardBrowserSessionTools.sessions[sessionId]?.browserTaskId != watched) return@runOnMainSync
                if (!ownWindowAllows(sessionId)) return@runOnMainSync
                ensureSessionAttachedOnMain(sessionId)
            }
        }

        override fun onCloseTab(sessionId: String) {
            if (sessionId == StandardBrowserSessionTools.PENDING_OWN_TAB_ID) {
                runOnMainSync<Unit> {
                    if (StandardBrowserSessionTools.pendingOwnProfile != null &&
                        com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == null
                    ) {
                        closePendingOwnTabOnMain(appContext)
                    }
                }
                return
            }
            val watched = com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value
            if (watched != null && StandardBrowserSessionTools.sessions[sessionId]?.browserTaskId != watched) return
            if (!ownWindowAllows(sessionId)) return
            closeSession(sessionId)
        }

        override fun onNewTab() {
            runOnMainSync<Unit> {
                val watched = com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value
                if (watched == null && StandardBrowserSessionTools.pendingOwnProfile != null) {
                    // Blank start page is already the open tab; never cancel an in-flight launch here.
                    return@runOnMainSync
                }
                val work = watched?.let { com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.works.value[it] }
                val profile = work?.let { BrowserProfiles.forOrbit(appContext, it.orbitId) }
                    ?: ownWindowProfile()
                    ?: getActiveSessionOnMain()?.profileName
                if (watched == null && profile == BrowserProfiles.INCOGNITO) {
                    openIncognitoTabOnMain(appContext)
                    return@runOnMainSync
                }
                BrowserProfiles.withScope(profile) { BrowserTaskScope.withScope(watched) {
                    createSessionTabOnMain(appContext, initialUrl = "about:blank")
                } }
            }
        }

        override fun onMinimize() {
            runOnMainSync<Unit> {
                setExpandedOnMain(false)
            }
        }

        override fun onSetExpanded(expanded: Boolean) {
            runOnMainSync<Unit> {
                setExpandedOnMain(expanded)
            }
        }

        override fun onOpenMainTabs() {
            runOnMainSync<Unit> {
                val main = BrowserProfiles.MAIN
                val left = { profile: String -> StandardBrowserSessionTools.sessions.values.any { it.isOwnTabOf(profile) } }
                com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.unwatch()
                // Only private tabs left behind: the button stands for them too.
                showOwnTabsOnMain(appContext, if (!left(main) && left(BrowserProfiles.INCOGNITO)) BrowserProfiles.INCOGNITO else main)
            }
        }

        override fun onReopenOwn(profile: String, startEditing: Boolean) {
            runOnMainSync<Unit> { showOwnTabsOnMain(appContext, profile, startEditing) }
        }

        override fun onCloseCurrentTab() {
            runOnMainSync<Unit> {
                if (StandardBrowserSessionTools.pendingOwnProfile != null &&
                    com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == null
                ) {
                    closePendingOwnTabOnMain(appContext)
                    return@runOnMainSync
                }
                val targetId = resolvePreferredSessionId() ?: return@runOnMainSync
                if (!ownWindowAllows(targetId)) return@runOnMainSync
                closeSession(targetId)
            }
        }

        override fun onCloseAllTabs() {
            runOnMainSync<Unit> {
                val watched = com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value
                val own = ownWindowProfile()
                val ids = BrowserTaskScope.withScope(watched) { orderedSessionIds() }.filter { id ->
                    own == null || StandardBrowserSessionTools.sessions[id]?.isOwnTabOf(own) == true
                }
                if (ids.isEmpty() && watched == null && StandardBrowserSessionTools.pendingOwnProfile != null) {
                    closePendingOwnTabOnMain(appContext)
                    return@runOnMainSync
                }
                ids.forEach { closeSession(it) }
            }
        }

        override fun onToggleBookmark(url: String, title: String) {
            ioScope.launch {
                historyStore.toggleBookmark(url, title)
            }
        }

        override fun onRemoveBookmark(url: String) {
            ioScope.launch {
                historyStore.removeBookmark(url)
            }
        }

        override fun onSelectSessionHistory(index: Int) {
            runOnMainSync<Unit> {
                val session = getActiveSessionOnMain() ?: return@runOnMainSync
                ensureSessionAttachedOnMain(session.id)
                val historyList = session.page.backForwardList()
                val delta = index - historyList.currentIndex
                if (delta != 0 && session.page.canGoBackOrForward(delta)) {
                    session.page.goBackOrForward(delta)
                    refreshNavigationStateAsync(session)
                }
            }
        }

        override fun onOpenUrl(url: String) {
            runOnMainSync<Unit> {
                openUrlOnMain(appContext, url)
            }
        }

        override fun onClearHistory() {
            ioScope.launch {
                historyStore.clearHistory()
            }
        }

        override fun onRemoveHistoryEntry(url: String, visitedAt: Long) {
            ioScope.launch {
                historyStore.removeHistoryEntry(url, visitedAt)
            }
        }

        override fun onToggleDesktopMode() {
            setDesktopModeEnabled(!StandardBrowserSessionTools.desktopModeEnabled)
        }

        override fun onOpenUserscripts() {
            runOnMainSync<Unit> {
                openUserscriptSheetOnMain()
            }
        }

        override fun onImportUserscript() {
            userscriptManager.beginLocalImport()
        }

        override fun onInstallUserscriptFromUrl(url: String) {
            userscriptManager.beginUrlInstall(url)
        }

        override fun onConfirmUserscriptInstall() {
            userscriptManager.confirmPendingInstall()
        }

        override fun onCancelUserscriptInstall() {
            userscriptManager.cancelPendingInstall()
        }

        override fun onSetUserscriptEnabled(scriptId: Long, enabled: Boolean) {
            userscriptManager.setScriptEnabled(scriptId, enabled)
        }

        override fun onDeleteUserscript(scriptId: Long) {
            userscriptManager.deleteScript(scriptId)
        }

        override fun onCheckUserscriptUpdate(scriptId: Long) {
            userscriptManager.checkForUpdate(scriptId)
        }

        override fun onInvokeUserscriptMenu(commandId: String) {
            if (StandardBrowserSessionTools.pendingOwnProfile != null &&
                com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == null
            ) {
                return
            }
            userscriptManager.invokeMenuCommand(resolvePreferredSessionId(), commandId)
        }

        override fun onPauseDownload(taskId: String) {
            performBrowserDownloadAction(taskId, BrowserDownloadAction.PAUSE)
        }

        override fun onResumeDownload(taskId: String) {
            performBrowserDownloadAction(taskId, BrowserDownloadAction.RESUME)
        }

        override fun onCancelDownload(taskId: String) {
            performBrowserDownloadAction(taskId, BrowserDownloadAction.CANCEL)
        }

        override fun onRetryDownload(taskId: String) {
            performBrowserDownloadAction(taskId, BrowserDownloadAction.RETRY)
        }

        override fun onDeleteDownload(taskId: String, deleteFile: Boolean) {
            performBrowserDownloadDelete(taskId, deleteFile)
        }

        override fun onOpenDownloadedFile(taskId: String) {
            if (!openDownloadedFile(taskId)) {
                showToast(appContext.getString(R.string.web_session_download_open_failed))
            }
        }

        override fun onOpenDownloadLocation(taskId: String) {
            if (!openDownloadLocation(taskId)) {
                showToast(appContext.getString(R.string.web_session_download_location_open_failed))
            }
        }

        override fun onConfirmExternalOpen(requestId: String) {
            runOnMainSync<Unit> {
                confirmExternalOpenRequest(requestId)
            }
        }

        override fun onCancelExternalOpen(requestId: String) {
            runOnMainSync<Unit> {
                cancelExternalOpenRequest(requestId)
            }
        }

        override fun onHandlePendingDialog(accept: Boolean, promptText: String?, expectedDialogId: Long?) {
            runOnMainSync<Unit> {
                val session = getActiveSessionOnMain() ?: return@runOnMainSync
                if (expectedDialogId != null && session.pendingDialog?.id != expectedDialogId) {
                    return@runOnMainSync
                }
                resolvePendingDialogOnMain(
                    session = session,
                    accept = accept,
                    promptText = promptText
                )
            }
        }

        override fun onSitePermission(requestId: Long, action: String) {
            runOnMainSync<Unit> {
                handleSitePermissionActionOnMain(requestId, action)
            }
        }

        override fun onPendingLaunchFrameDrawn(launchId: Long) {
            runOnMainSync<Unit> {
                schedulePendingOwnLaunchAfterFrameOnMain(launchId)
            }
        }
    }

internal fun StandardBrowserSessionTools.destroyOverlayOnMain() {
    StandardBrowserSessionTools.clearPendingOwnOnMain()
    BrowserDownloadManager.getInstanceOrNull()?.setUiRefreshListener(null)
    StandardBrowserSessionTools.browserHost?.destroy()
    StandardBrowserSessionTools.browserHost = null
    StandardBrowserSessionTools.activeSessionId = null
}

internal fun StandardBrowserSessionTools.setExpandedOnMain(
    expanded: Boolean,
    syncUi: Boolean = true
) {
    val wasPendingOwn = !expanded && StandardBrowserSessionTools.pendingOwnProfile != null
    if (!expanded) {
        StandardBrowserSessionTools.clearPendingOwnOnMain()
    }
    StandardBrowserSessionTools.browserHost?.setExpanded(expanded)
    if (!wasPendingOwn) {
        keepActiveWebViewRunningOnMain(expanded)
    }
    syncBackgroundMuteOnMain()
    if (!expanded) scheduleIdleRestOnMain()
    if (expanded && syncUi) {
        refreshSessionUiOnMain()
    }
}

/** How long a page nobody looks at runs on before it is told it is in the background. */
private const val IDLE_REST_DELAY_MS = 30_000L
/** The pending look at idle pages. Main thread. */
private var idleRestCheck: Runnable? = null

/**
 * Main thread. In [IDLE_REST_DELAY_MS], tells the user's own pages nobody looks at that they are in
 * the background, so Chromium slows them down, and freezes them when idle, as it does a tab left
 * behind. Each call starts the wait again. Showing a page or an AI action on it wakes it.
 */
internal fun StandardBrowserSessionTools.scheduleIdleRestOnMain() {
    idleRestCheck?.let(StandardBrowserSessionTools.mainHandler::removeCallbacks)
    val check = Runnable {
        idleRestCheck = null
        restIdlePagesOnMain()
    }
    idleRestCheck = check
    StandardBrowserSessionTools.mainHandler.postDelayed(check, IDLE_REST_DELAY_MS)
}

private fun StandardBrowserSessionTools.restIdlePagesOnMain() {
    // An AI action may be on any of them: look again once it is done.
    if (!com.ai.assistance.operit.features.orbit.OrbitBrowserControl.idle()) return scheduleIdleRestOnMain()
    val shown = StandardBrowserSessionTools.activeSessionId
        .takeIf { StandardBrowserSessionTools.browserHost?.isExpanded() == true }
    var busy = false
    for (session in StandardBrowserSessionTools.sessions.values) {
        // Orbit's task pages rest by their own rules (OrbitBrowserWatch).
        if (session.browserTaskId != null || session.id == shown) continue
        val page = session.page as? EngineBrowserPage ?: continue
        if (page.backgroundRest) continue
        // Loading (a form being sent, say), waiting on a dialog, playing, recording or downloading.
        if (session.isLoading || session.pendingDialog != null || page.keepsRunning) {
            busy = true
            continue
        }
        page.setBackgroundRest(true)
    }
    if (busy) scheduleIdleRestOnMain()
}

/**
 * Wakes the resting pages the current AI call may act on, before it acts: most actions wake the
 * page they use anyway, but not all (DevTools calls, dialogs). Call off the main thread, in the call.
 */
internal fun StandardBrowserSessionTools.wakeRestingPagesForCall() {
    // Looked at on the main thread, always: a rest check already running there finishes first,
    // and a later one sees this call under way. The caller's scope lives on this thread.
    val scope = BrowserProfiles.currentScope()
    val task = BrowserTaskScope.current()
    runOnMainSync<Unit> {
        StandardBrowserSessionTools.sessions.values.forEach { session ->
            val page = session.page as? EngineBrowserPage ?: return@forEach
            if (page.backgroundRest && BrowserTaskScope.canAccess(scope, task, session.profileName, session.browserTaskId)) {
                page.setBackgroundRest(false)
            }
        }
    }
}

/**
 * Main thread. Orbit's own pages (a task's) make no sound while nobody looks at them, so a page it
 * opens in the background never plays out loud; once the user watches it, its sound comes back.
 * The user's own pages are left alone, and a page muted by choice stays muted (see [BrowserAudioMute]).
 */
internal fun StandardBrowserSessionTools.syncBackgroundMuteOnMain() {
    val sessions = StandardBrowserSessionTools.sessions
    BrowserAudioMute.retain(sessions.keys)
    val shown = StandardBrowserSessionTools.activeSessionId
        .takeIf { StandardBrowserSessionTools.browserHost?.isExpanded() == true }
    for (session in sessions.values) {
        if (session.browserTaskId == null) continue
        runCatching { BrowserAudioMute.keepQuiet(session.id, session.page, session.id != shown) }
    }
}

/**
 * The one place a tab's mute is set, so the two reasons to mute do not undo each other: the page's
 * own choice (a userscript's) and keeping Orbit's pages quiet in the background. The tab is muted
 * while either holds. Main thread.
 */
internal object BrowserAudioMute {
    /** Orbit's pages kept quiet because nobody watches them. */
    private val quiet = HashSet<String>()
    /** Each page's own choice, once known. */
    private val chosen = HashMap<String, Boolean>()

    /** The page's own choice, apart from being kept quiet; null when the tab cannot be muted. */
    fun choice(id: String, page: BrowserPage): Boolean? =
        chosen[id] ?: page.isAudioMuted()?.let { it && id !in quiet }

    /** The page (a userscript) chooses to be muted or not; kept quiet in the background, it stays silent. */
    fun choose(id: String, page: BrowserPage, muted: Boolean): Boolean {
        chosen[id] = muted
        return page.setAudioMuted(muted || id in quiet)
    }

    fun keepQuiet(id: String, page: BrowserPage, quietNow: Boolean) {
        if (quietNow == (id in quiet)) return
        val own = choice(id, page) ?: return
        // Remembered before the tab is muted for the background, which would hide it.
        chosen[id] = own
        if (quietNow) quiet += id else quiet -= id
        page.setAudioMuted(own || quietNow)
    }

    fun retain(ids: Set<String>) {
        quiet.retainAll(ids)
        chosen.keys.retainAll(ids)
    }
}

internal fun StandardBrowserSessionTools.openUserscriptSheetOnMain() {
    ensureOverlayOnMain(context.applicationContext, initialExpanded = true)
    setExpandedOnMain(true)
    StandardBrowserSessionTools.browserHost?.showSheet(WebSessionBrowserSheetRoute.USERSCRIPTS)
    refreshSessionUiOnMain()
}

internal fun StandardBrowserSessionTools.keepActiveWebViewRunningOnMain(expanded: Boolean) {
    val session = getActiveSessionOnMain() ?: return
    try {
        session.page.onResume()
        session.webView?.resumeTimers()
        session.page.view.visibility = View.VISIBLE
        session.page.view.alpha = 1f
        if (expanded) {
            if (!session.page.view.hasFocus()) {
                session.page.view.requestFocus()
            }
        } else {
            session.page.view.clearFocus()
        }
    } catch (e: Exception) {
        AppLogger.w(WEBVIEW_SUPPORT_TAG, "Failed to keep active WebView running: ${e.message}")
    }
}

internal fun StandardBrowserSessionTools.createSessionTabOnMain(
    appContext: Context,
    initialUrl: String,
    sessionName: String? = null,
    customUserAgent: String? = null,
    sessionId: String = UUID.randomUUID().toString(),
): BrowserToolSession {
    val session = createSessionOnMain(appContext, sessionId, sessionName, customUserAgent)
    StandardBrowserSessionTools.sessions[sessionId] = session
    // Orbit's page opened in the background is quiet before it plays anything.
    syncBackgroundMuteOnMain()
    addSessionOrder(sessionId)
    ensureOverlayOnMain(appContext)
    navigateSessionOnMain(session, initialUrl)
    ensureSessionAttachedOnMain(sessionId)
    return session
}

internal fun StandardBrowserSessionTools.openUserscriptTabOnMain(
    appContext: Context,
    url: String,
    active: Boolean
): String {
    val previousActiveId = getSession(null)?.id
    val newSession = createSessionTabOnMain(appContext, initialUrl = url)
    if (!active && !previousActiveId.isNullOrBlank() && previousActiveId != newSession.id) {
        activateSessionOnMain(previousActiveId)
    }
    return newSession.id
}

internal fun StandardBrowserSessionTools.navigateSessionOnMain(
    session: BrowserToolSession,
    targetUrl: String,
    headers: Map<String, String> = emptyMap()
) {
    session.pageLoaded = false
    session.isLoading = true
    session.currentUrl = targetUrl
    session.hasSslError = false
    session.sslErrorDetail = null
    session.sslErrorUrl = null
    session.lastSnapshot = null
    updateNavigationState(session)
    refreshSessionUiOnMain(session.id)
    if (headers.isNotEmpty()) {
        session.page.loadUrl(targetUrl, headers)
    } else {
        session.page.loadUrl(targetUrl)
    }
    refreshNavigationStateAsync(session)
}

/** Closes the new tab page no tab stands behind yet: private ones go back to the other tabs. */
private fun StandardBrowserSessionTools.closePendingOwnTabOnMain(appContext: Context) {
    if (StandardBrowserSessionTools.pendingOwnProfile == BrowserProfiles.INCOGNITO) {
        showOwnTabsOnMain(appContext, regularOwnProfile())
    } else {
        setExpandedOnMain(false)
    }
}

internal fun StandardBrowserSessionTools.openPendingBlankOwnOnMain(
    appContext: Context,
    profile: String,
    startEditing: Boolean = false
) {
    StandardBrowserSessionTools.clearPendingOwnLaunchOnMain()
    StandardBrowserSessionTools.pendingOwnProfile = profile
    StandardBrowserSessionTools.activeSessionId = null
    ensureOverlayOnMain(appContext, initialExpanded = true, syncUi = false)
    // Project pending state before expanding so hostState never holds a stale Orbit task id.
    syncProjectedBrowserStateOnMain()
    setExpandedOnMain(true, syncUi = false)
    if (startEditing) {
        StandardBrowserSessionTools.browserHost?.startUrlEditing()
    }
}

private fun StandardBrowserSessionTools.launchPendingOwnUrlOnMain(
    appContext: Context,
    url: String
) {
    val profile = StandardBrowserSessionTools.pendingOwnProfile ?: return
    StandardBrowserSessionTools.clearPendingOwnLaunchOnMain()
    val launchId = ++StandardBrowserSessionTools.pendingOwnLaunchId
    StandardBrowserSessionTools.pendingOwnLaunching = true
    StandardBrowserSessionTools.pendingOwnTargetUrl = url

    val launch = object : Runnable {
        override fun run() {
            if (StandardBrowserSessionTools.pendingOwnLaunchRunnable !== this) return
            if (StandardBrowserSessionTools.pendingOwnLaunchId != launchId) return
            if (StandardBrowserSessionTools.pendingOwnProfile != profile ||
                !StandardBrowserSessionTools.pendingOwnLaunching
            ) {
                return
            }
            StandardBrowserSessionTools.pendingOwnLaunchRunnable = null
            StandardBrowserSessionTools.pendingOwnLaunchFallbackRunnable?.let(
                StandardBrowserSessionTools.mainHandler::removeCallbacks
            )
            StandardBrowserSessionTools.pendingOwnLaunchFallbackRunnable = null
            StandardBrowserSessionTools.pendingOwnLaunchScheduled = false
            try {
                BrowserProfiles.withScope(profile) {
                    BrowserTaskScope.withScope(null) {
                        val session = createSessionTabOnMain(appContext, initialUrl = url)
                        ensureSessionAttachedOnMain(session.id, explicit = true)
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(WEBVIEW_SUPPORT_TAG, "Failed to launch pending own browser tab", e)
                if (StandardBrowserSessionTools.pendingOwnProfile == profile) {
                    StandardBrowserSessionTools.clearPendingOwnLaunchOnMain()
                }
                syncProjectedBrowserStateOnMain()
                if (profile == BrowserProfiles.INCOGNITO) {
                    showToast(context.getString(R.string.web_session_incognito_failed))
                } else {
                    e.message?.takeIf { it.isNotBlank() }?.let(::showToast)
                }
            }
        }
    }
    val fallback = Runnable {
        schedulePendingOwnLaunchAfterFrameOnMain(launchId)
    }
    StandardBrowserSessionTools.pendingOwnLaunchRunnable = launch
    StandardBrowserSessionTools.pendingOwnLaunchFallbackRunnable = fallback
    StandardBrowserSessionTools.pendingOwnLaunchScheduled = false
    StandardBrowserSessionTools.mainHandler.postDelayed(fallback, 250L)
    // Compose mounts the loading view on this projection and calls onPendingLaunchFrameDrawn()
    // in OnPreDraw of that exact loading frame, which then posts `launch` right after draw commits.
    syncProjectedBrowserStateOnMain()
}

internal fun StandardBrowserSessionTools.schedulePendingOwnLaunchAfterFrameOnMain(launchId: Long) {
    if (!StandardBrowserSessionTools.pendingOwnLaunching ||
        StandardBrowserSessionTools.pendingOwnLaunchScheduled ||
        StandardBrowserSessionTools.pendingOwnLaunchId != launchId
    ) {
        return
    }
    val launch = StandardBrowserSessionTools.pendingOwnLaunchRunnable ?: return
    StandardBrowserSessionTools.pendingOwnLaunchScheduled = true
    StandardBrowserSessionTools.pendingOwnLaunchFallbackRunnable?.let(
        StandardBrowserSessionTools.mainHandler::removeCallbacks
    )
    StandardBrowserSessionTools.pendingOwnLaunchFallbackRunnable = null
    StandardBrowserSessionTools.mainHandler.post(launch)
}

internal fun StandardBrowserSessionTools.openUrlOnMain(appContext: Context, url: String) {
    if (StandardBrowserSessionTools.pendingOwnProfile != null &&
        com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == null
    ) {
        launchPendingOwnUrlOnMain(appContext, url)
        return
    }
    val existingSession = getActiveSessionOnMain()
    val session = existingSession ?: createSessionTabOnMain(appContext, initialUrl = url)
    if (existingSession != null) {
        navigateSessionOnMain(session, url)
    }
    ensureSessionAttachedOnMain(session.id)
}

internal fun StandardBrowserSessionTools.handleUserscriptDownloadOnMain(
    sessionId: String,
    url: String,
    fileName: String?
) {
    val session = sessionById(sessionId) ?: getActiveSessionOnMain()
    if (session == null) {
        showToast(context.getString(R.string.web_session_userscript_download_failed))
        return
    }
    handleRegularDownload(
        session = session,
        url = url,
        userAgent = session.page.userAgent,
        contentDisposition =
            fileName?.takeIf { it.isNotBlank() }?.let { "attachment; filename=\"$it\"" },
        mimeType = null
    )
}

internal fun StandardBrowserSessionTools.activateSessionOnMain(sessionId: String) {
    val session = sessionById(sessionId) ?: return
    ensureOverlayOnMain(context.applicationContext)
    selectSessionForCallerOnMain(session)
    // Shown now: a page paused while it waited behind the window wakes up.
    // A page whose task rests (the user closed the watch, say) stays asleep.
    if (
        StandardBrowserSessionTools.activeSessionId == session.id &&
        !com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.resting(session.browserTaskId)
    ) {
        runCatching { session.page.onResume() }
        // A page put to rest while the window was closed is hidden: in the open window it shows
        // again (a window that closed hands the screen back to its opener).
        if (StandardBrowserSessionTools.browserHost?.isExpanded() == true) {
            runCatching { session.page.view.visibility = View.VISIBLE }
        }
    }
    updateNavigationState(session)
    syncProjectedBrowserStateOnMain()
}

/** [explicit]: the user asked for this tab (opening a window, say), so it comes to the front over any other. */
internal fun StandardBrowserSessionTools.ensureSessionAttachedOnMain(sessionId: String, explicit: Boolean = false) {
    val session = sessionById(sessionId) ?: return
    ensureOverlayOnMain(context.applicationContext)
    selectSessionForCallerOnMain(session, explicit)
    runCatching {
        session.page.onResume()
        session.webView?.resumeTimers()
        session.page.view.visibility = View.VISIBLE
        session.page.view.alpha = 1f
    }
    updateNavigationState(session)
    syncProjectedBrowserStateOnMain()
}

private fun StandardBrowserSessionTools.selectSessionForCallerOnMain(session: BrowserToolSession, explicit: Boolean = false) {
    session.browserTaskId?.let { task ->
        StandardBrowserSessionTools.lastActiveByTask[task] = session.id
        com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.follow(task, session.id)
    }
    val watched = com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value
    val visibleTask = StandardBrowserSessionTools.activeSessionId?.let(StandardBrowserSessionTools.sessions::get)?.browserTaskId
    if (explicit || (BrowserTaskScope.current() == null && mayTakeOwnWindow(session)) ||
        (watched != null && watched == session.browserTaskId) ||
        (watched == null && session.browserTaskId != null && visibleTask == session.browserTaskId)) {
        StandardBrowserSessionTools.clearPendingOwnOnMain()
        StandardBrowserSessionTools.activeSessionId = session.id
    } else if (session.browserTaskId == null) {
        // Kept behind the user's window, it is still its own logins' current tab for the next call.
        StandardBrowserSessionTools.lastActiveByProfile[session.profileName] = session.id
    }
    // A task's page, or one kept behind the user's own window, works off screen with its own size.
    if (session.browserTaskId != null || StandardBrowserSessionTools.activeSessionId != session.id) {
        StandardBrowserSessionTools.browserHost?.attachBackgroundWebView(
            session.page, session.viewportWidthPx, session.viewportHeightPx)
    }
}

internal fun StandardBrowserSessionTools.refreshSessionUiOnMain(sessionId: String? = null) {
    sessionId?.let { id ->
        sessionById(id)?.let(::updateNavigationState)
    }
    syncProjectedBrowserStateOnMain()
}

/**
 * The login set of the user's own browser window while it shows: the tab in front belongs to no
 * task and no Orbit task is being watched. The window's tab list, closing and the tab after a close
 * stay within the user's own tabs of that set; Orbit's pages open only on its watch screen, where
 * the user takes them over. Null otherwise.
 */
internal fun ownWindowProfile(): String? {
    if (com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value != null) return null
    StandardBrowserSessionTools.pendingOwnProfile?.let { return it }
    val active = StandardBrowserSessionTools.activeSessionId?.let(StandardBrowserSessionTools.sessions::get) ?: return null
    return active.profileName.takeIf { active.browserTaskId == null }
}

internal fun BrowserToolSession.isOwnTabOf(profile: String): Boolean = browserTaskId == null && profileName == profile

/**
 * The user's own window on screen keeps its logins: a tab of another set with no task (a page
 * script's new tab, a normal chat's browser call) stays behind instead of taking the window over.
 */
internal fun mayTakeOwnWindow(session: BrowserToolSession): Boolean {
    val ownShown = ownWindowProfile()?.takeIf { StandardBrowserSessionTools.browserHost?.isExpanded() == true }
        ?: return true
    return session.browserTaskId != null || session.profileName == ownShown
}

/** False for a tab the user's own window must not reach (see [ownWindowProfile]). */
private fun ownWindowAllows(sessionId: String): Boolean {
    val profile = ownWindowProfile() ?: return true
    return StandardBrowserSessionTools.sessions[sessionId]?.isOwnTabOf(profile) == true
}

internal fun StandardBrowserSessionTools.syncProjectedBrowserStateOnMain() {
    // The overlay always shows every tab, whoever's call is running.
    BrowserProfiles.withScope(null) { BrowserTaskScope.withScope(null) { syncProjectedBrowserStateUnscoped() } }
    // Which page shows may have changed: Orbit's pages nobody watches go quiet, the watched one speaks.
    syncBackgroundMuteOnMain()
}

private fun StandardBrowserSessionTools.syncProjectedBrowserStateUnscoped() {
    val downloadProjection = buildBrowserDownloadProjection()
    val pendingProfile = StandardBrowserSessionTools.pendingOwnProfile
    if (pendingProfile != null && com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == null) {
        StandardBrowserSessionTools.activeSessionId = null
        StandardBrowserSessionTools.browserHost?.attachActiveWebView(null, null, null)
        userscriptManager.updateVisibleSession(sessionId = null, pageUrl = null)
        val launching = StandardBrowserSessionTools.pendingOwnLaunching
        val targetUrl = StandardBrowserSessionTools.pendingOwnTargetUrl.orEmpty()
        val emptyRegistry =
            BrowserPageRegistry(
                orderedSessionIds = emptyList(),
                activeSessionId = null,
                overlayExpanded = StandardBrowserSessionTools.browserHost?.isExpanded() == true,
                snapshots = emptyMap(),
            )
        val orbits =
            com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).snapshot.orbits
        val ownerLabel =
            pendingProfile.takeIf { it != BrowserProfiles.MAIN && it != BrowserProfiles.INCOGNITO }?.let { profile ->
                orbits.firstOrNull { BrowserProfiles.orbitProfileName(it.id) == profile }?.name
                    ?.ifBlank { null } ?: "Orbit"
            }
        val displayUrl = if (launching && targetUrl.isNotBlank()) targetUrl else "about:blank"
        val pendingTab =
            WebSessionBrowserTab(
                sessionId = StandardBrowserSessionTools.PENDING_OWN_TAB_ID,
                title =
                    if (launching && targetUrl.isNotBlank()) targetUrl
                    else context.getString(R.string.web_session_new_tab),
                url = displayUrl,
                isActive = true,
                hasSslError = false,
                ownerLabel = ownerLabel,
            )
        val baseState =
            buildBrowserState(emptyRegistry, downloadProjection.summary).copy(tabs = listOf(pendingTab))
        val pendingState =
            if (launching && targetUrl.isNotBlank()) {
                baseState.copy(
                    pendingLaunchId = StandardBrowserSessionTools.pendingOwnLaunchId,
                    currentUrl = targetUrl,
                    isLoading = true
                )
            } else {
                baseState
            }
        StandardBrowserSessionTools.browserHost?.updateHostProjection(
            browserState = pendingState,
            downloadUiState = downloadProjection.uiState,
            externalOpenPrompt = StandardBrowserSessionTools.pendingExternalOpenRequest?.toUiState()
        )
        return
    }
    val registry = buildPageRegistry()
    val resolvedActiveId = registry.activeSessionId
    val activeSession = resolvedActiveId?.let(::sessionById)
    StandardBrowserSessionTools.activeSessionId = resolvedActiveId
    // Only a tab the user's own window really shows counts as their last one.
    if (StandardBrowserSessionTools.browserHost?.isExpanded() == true && ownWindowProfile() != null) {
        activeSession?.let { StandardBrowserSessionTools.lastOwnByProfile[it.profileName] = it.id }
    }
    StandardBrowserSessionTools.browserHost?.attachActiveWebView(
        activeSession?.page,
        activeSession?.viewportWidthPx,
        activeSession?.viewportHeightPx
    )
    activeSession?.let(::applyViewportOverride)
    // A tab that runs no userscripts has no userscript state to show.
    val scriptTab = activeSession?.takeIf { it.runsUserscripts }?.id
    userscriptManager.updateVisibleSession(
        sessionId = scriptTab,
        pageUrl = activeSession?.currentUrl?.takeIf { scriptTab != null }
    )
    StandardBrowserSessionTools.browserHost?.updateHostProjection(
        browserState = buildBrowserState(registry, downloadProjection.summary),
        downloadUiState = downloadProjection.uiState,
        externalOpenPrompt = StandardBrowserSessionTools.pendingExternalOpenRequest?.toUiState()
    )
}

internal fun StandardBrowserSessionTools.buildBrowserState(
    registry: BrowserPageRegistry,
    downloadSummary: BrowserDownloadSummary
): WebSessionBrowserState {
    val activeId = registry.activeSessionId
    val activeSession = activeId?.let(::sessionById)
    val orderedIds = registry.orderedSessionIds
    val orbits by lazy {
        com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).snapshot.orbits
    }
    val regular = regularOwnProfile()

    return WebSessionBrowserState(
        activeSessionId = activeId,
        incognito = ownWindowProfile() == BrowserProfiles.INCOGNITO,
        incognitoTabCount = StandardBrowserSessionTools.sessions.values.count { it.isIncognito },
        regularTabCount = StandardBrowserSessionTools.sessions.values.count { it.isOwnTabOf(regular) },
        pageTitle = activeSession?.pageTitle.orEmpty(),
        currentUrl = activeSession?.currentUrl?.ifBlank { "about:blank" } ?: "about:blank",
        blankWindow = activeSession?.windowUrl != null,
        canGoBack = activeSession?.canGoBack == true,
        canGoForward = activeSession?.canGoForward == true,
        isLoading = activeSession?.isLoading == true,
        hasSslError = activeSession?.hasSslError == true,
        isDesktopMode = desktopModeOf(activeSession?.browserTaskId),
        activeDownloadCount = downloadSummary.activeCount,
        hasFailedDownloads = downloadSummary.failedCount > 0,
        failedDownloadCount = downloadSummary.failedCount,
        latestCompletedDownloadName = downloadSummary.latestCompletedFileName,
        overallDownloadProgress = downloadSummary.overallProgress,
        pendingDialog =
            activeSession?.pendingDialog?.let { dialog ->
                WebSessionPendingDialogState(
                    type = dialog.type,
                    message = dialog.message,
                    defaultValue = dialog.defaultValue,
                    url = dialog.url,
                    id = dialog.id,
                )
            },
        sitePermission =
            activeSession?.pendingSitePermission?.let { pending ->
                WebSessionSitePermissionState(
                    id = pending.id,
                    origin = pending.origin,
                    kinds = pending.kinds,
                    collapsed = pending.collapsed,
                )
            },
        tabs =
            orderedIds.mapNotNull { id ->
                sessionById(id)?.let { session ->
                    WebSessionBrowserTab(
                        sessionId = session.id,
                        title =
                            if (session.windowUrl != null && session.isLoading) context.getString(R.string.loading)
                            else sessionDisplayTitle(session),
                        url = session.currentUrl.ifBlank { "about:blank" },
                        blankWindow = session.windowUrl != null,
                        isActive = session.id == activeId,
                        hasSslError = session.hasSslError,
                        ownerLabel =
                            session.profileName.takeIf { it != BrowserProfiles.MAIN && !session.isIncognito }?.let { profile ->
                                orbits.firstOrNull { BrowserProfiles.orbitProfileName(it.id) == profile }?.name
                                    ?.ifBlank { null } ?: "Orbit"
                            }
                    )
                }
            },
        sessionHistory =
            activeSession?.let { buildSessionHistory(it.page) } ?: emptyList(),
        userscriptMenuCommands = userscriptManager.getMenuCommands(activeId)
    )
}

internal fun StandardBrowserSessionTools.buildSessionHistory(
    page: BrowserPage
): List<WebSessionSessionHistoryItem> {
    val historyList = page.backForwardList()
    if (historyList.entries.isEmpty()) {
        return emptyList()
    }

    return buildList(historyList.entries.size) {
        historyList.entries.forEachIndexed { index, item ->
            val url = item.url.ifBlank { "about:blank" }
            val title = item.title.ifBlank { url }
            add(
                WebSessionSessionHistoryItem(
                    index = index,
                    title = title,
                    url = url,
                    isCurrent = index == historyList.currentIndex
                )
            )
        }
    }
}

internal fun StandardBrowserSessionTools.sessionDisplayTitle(
    session: BrowserToolSession
): String {
    val base =
        when {
            session.pageTitle.isNotBlank() -> session.pageTitle
            !session.sessionName.isNullOrBlank() -> session.sessionName
            session.currentUrl.isNotBlank() -> session.currentUrl
            else -> "about:blank"
        }
    val sslBadge = context.getString(R.string.web_ssl_error_badge)
    return if (session.hasSslError) "$sslBadge · $base" else base
}

internal fun StandardBrowserSessionTools.getActiveSessionOnMain(): BrowserToolSession? {
    if (StandardBrowserSessionTools.pendingOwnProfile != null &&
        BrowserTaskScope.current() == null &&
        com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == null
    ) {
        return null
    }
    return buildPageRegistry().activeSessionId?.let(::sessionById)
}

internal fun StandardBrowserSessionTools.updateNavigationState(session: BrowserToolSession) {
    session.canGoBack = runCatching { session.page.canGoBack() }.getOrDefault(false)
    session.canGoForward = runCatching { session.page.canGoForward() }.getOrDefault(false)
    notifySessionStateChanged(session)
}

internal fun StandardBrowserSessionTools.syncNavigationStateUi(session: BrowserToolSession) {
    updateNavigationState(session)
    refreshSessionUiOnMain(session.id)
}

internal fun StandardBrowserSessionTools.refreshNavigationStateAsync(session: BrowserToolSession) {
    session.page.view.post {
        syncNavigationStateUi(session)
    }
}

internal fun StandardBrowserSessionTools.ensureDesktopModeInitialized() {
    if (StandardBrowserSessionTools.desktopModeInitialized) {
        return
    }

    synchronized(StandardBrowserSessionTools.sessionConfigLock) {
        if (StandardBrowserSessionTools.desktopModeInitialized) {
            return
        }
        StandardBrowserSessionTools.desktopModeEnabled =
            runBlocking(Dispatchers.IO) {
                historyStore.desktopModeFlow.first()
            }
        StandardBrowserSessionTools.desktopModeInitialized = true
    }
}

internal fun StandardBrowserSessionTools.resolveUserAgent(customUserAgent: String?, desktop: Boolean): String =
    customUserAgent
        ?: if (desktop) {
            StandardBrowserSessionTools.DEFAULT_USER_AGENT
        } else {
            StandardBrowserSessionTools.MOBILE_USER_AGENT
        }

internal fun StandardBrowserSessionTools.applySessionUserAgent(
    session: BrowserToolSession,
    userAgent: String
) {
    val isDesktopMode = desktopModeOf(session.browserTaskId)
    val webView = session.webView ?: run {
        session.page.userAgent = userAgent
        if (session.customUserAgent == null) session.page.applyChromeClientHints(isDesktopMode)
        return
    }
    with(webView.settings) {
        userAgentString = userAgent
        useWideViewPort = isDesktopMode && session.viewportWidthPx == null
        loadWithOverviewMode = isDesktopMode && session.viewportWidthPx == null
        // Sites can otherwise read the app's package name from every request.
        // Same feature as WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST; the constant itself is
        // restricted to the AndroidX library group, while feature names are stable strings.
        if (WebViewFeature.isFeatureSupported("REQUESTED_WITH_HEADER_ALLOW_LIST")) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
        }

        if (
            session.customUserAgent == null &&
                WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)
        ) {
            val userAgentMetadataBuilder =
                UserAgentMetadata.Builder()
                    .setMobile(!isDesktopMode)
                    .setPlatform(if (isDesktopMode) "Linux" else "Android")
            // Name Chrome rather than "Android WebView", matching the user agent string. The
            // engine's own list is kept otherwise: its placeholder brand, versions and order
            // follow Chrome's for this version, which a fixed list would not. Only when it is the
            // version the user agent names: in the browser build a tab that fell back to the
            // WebView still names the built-in engine's version.
            val engineBrands =
                runCatching { WebSettingsCompat.getUserAgentMetadata(this).brandVersionList }
                    .getOrNull()
                    .orEmpty()
            val brandVersions =
                if (engineBrands.any {
                        it.brand == "Chromium" &&
                            it.fullVersion == StandardBrowserSessionTools.chromeFullVersion
                    } &&
                    engineBrands.any { it.brand == "Android WebView" || it.brand == "Google Chrome" }
                ) {
                    engineBrands.map { brand ->
                        if (brand.brand != "Android WebView") brand
                        else UserAgentMetadata.BrandVersion.Builder()
                            .setBrand("Google Chrome")
                            .setMajorVersion(brand.majorVersion)
                            .setFullVersion(brand.fullVersion)
                            .build()
                    }
                } else listOf("Chromium", "Google Chrome").map { brand ->
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(brand)
                        .setMajorVersion(StandardBrowserSessionTools.chromeMajorVersion)
                        .setFullVersion(StandardBrowserSessionTools.chromeFullVersion)
                        .build()
                } +
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Not.A/Brand")
                        .setMajorVersion("99")
                        .setFullVersion("99.0.0.0")
                        .build()
            userAgentMetadataBuilder
                .setBrandVersionList(brandVersions)
                .setFullVersion(StandardBrowserSessionTools.chromeFullVersion)
            if (isDesktopMode) {
                // Null fields inherit Android WebView defaults, which would contradict the desktop
                // UA; these are the hints Chrome on Android sends for "Desktop site".
                userAgentMetadataBuilder
                    .setPlatformVersion("")
                    .setArchitecture("x86")
                    .setModel("")
                    .setBitness(64)
                    .setWow64(false)
            }
            WebSettingsCompat.setUserAgentMetadata(this, userAgentMetadataBuilder.build())
        }
    }
}

internal fun StandardBrowserSessionTools.applyViewportOverride(session: BrowserToolSession) {
    val hasViewportOverride = session.viewportWidthPx != null && session.viewportHeightPx != null
    // The engine's tabs lay out at their view's size already.
    val settings = session.webView?.settings ?: return
    with(settings) {
        // Page zoom does not change Chromium's layout viewport. With an explicit viewport,
        // size the WebView itself and let its control width define the CSS layout width.
        useWideViewPort = desktopModeOf(session.browserTaskId) && !hasViewportOverride
        loadWithOverviewMode = desktopModeOf(session.browserTaskId) && !hasViewportOverride
    }
}

internal fun StandardBrowserSessionTools.configureCookiePolicy(webView: WebView, profileName: String) {
    val cookieManager = BrowserProfiles.cookieManager(profileName)
    cookieManager.setAcceptCookie(true)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        cookieManager.setAcceptThirdPartyCookies(webView, true)
    }
}

internal fun StandardBrowserSessionTools.createPopupSessionOnMain(
    parentSession: BrowserToolSession,
    enginePopup: EngineBrowserPage? = null,
    /** Where the window goes, when known. */
    url: String = "",
): BrowserToolSession {
    val popupId = UUID.randomUUID().toString()
    // A window a sign-in page opens is part of the sign-in, before its first page.
    BrowserSignInCatch.windowOpened(parentSession.id, popupId)
    val popupSession = try {
        createSessionOnMain(
            appContext = parentSession.page.view.context ?: context.applicationContext,
            sessionId = popupId,
            sessionName = parentSession.sessionName,
            customUserAgent = parentSession.customUserAgent,
            profileName = parentSession.profileName,
            browserTaskId = parentSession.browserTaskId,
            enginePopup = enginePopup,
            // A window takes its opener's browser: a WebView hands its window a WebView.
            useEngine = parentSession.page is EngineBrowserPage,
        )
    } catch (e: Throwable) {
        BrowserSignInCatch.tabClosed(popupId)
        throw e
    }
    // Not its address yet: until that page comes, the opener can write into the window what it likes.
    val target = url.takeUnless { isBlankPage(it) || it.startsWith("javascript:", ignoreCase = true) }.orEmpty()
    popupSession.windowUrl = target
    popupSession.isLoading = target.isNotEmpty()
    StandardBrowserSessionTools.sessions[popupSession.id] = popupSession
    addSessionOrder(popupSession.id)
    ensureOverlayOnMain(context.applicationContext)
    BrowserTaskScope.withScope(parentSession.browserTaskId) { selectSessionForCallerOnMain(popupSession) }
    syncProjectedBrowserStateOnMain()
    return popupSession
}

internal fun StandardBrowserSessionTools.findSessionByWebView(
    webView: WebView
): BrowserToolSession? = StandardBrowserSessionTools.sessions.values.firstOrNull { it.webView === webView }

internal fun StandardBrowserSessionTools.handleNavigationOverrideOnMain(
    session: BrowserToolSession,
    uri: Uri
): Boolean {
    val rawUrl = uri.toString()
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    return when (scheme) {
        "http", "https" -> {
            if (isUserscriptInstallUri(uri)) {
                userscriptManager.beginUrlInstall(rawUrl, UserscriptInstallSourceType.PAGE_LINK)
                openUserscriptSheetOnMain()
                true
            } else {
                false
            }
        }
        "about" -> false
        // An extension's own page. The engine lets websites reach only what the extension offers them.
        "chrome-extension" -> session.page !is EngineBrowserPage
        "intent" -> handleIntentSchemeOnMain(session, rawUrl)
        else -> {
            queueExternalOpenRequest(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                },
                title = context.getString(R.string.web_session_external_open_title),
                target = rawUrl
            )
            true
        }
    }
}

internal fun StandardBrowserSessionTools.isUserscriptInstallUri(uri: Uri): Boolean =
    uri.path?.endsWith(".user.js", ignoreCase = true) == true

internal fun StandardBrowserSessionTools.handleIntentSchemeOnMain(
    session: BrowserToolSession,
    rawUrl: String
): Boolean {
    val intent =
        runCatching { Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME) }.getOrElse { error ->
            AppLogger.w(WEBVIEW_SUPPORT_TAG, "Failed to parse intent url: ${error.message}")
            showToast(context.getString(R.string.web_session_external_open_failed, rawUrl))
            return true
        }

    val sanitizedIntent =
        intent.apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            component = null
            selector = null
        }
    queueExternalOpenRequest(
        sanitizedIntent,
        title = context.getString(R.string.web_session_external_open_title),
        target = sanitizedIntent.`package`?.takeIf { it.isNotBlank() } ?: rawUrl
    )
    return true
}

internal fun StandardBrowserSessionTools.queueExternalOpenRequest(
    intent: Intent,
    title: String,
    target: String
) {
    StandardBrowserSessionTools.pendingExternalOpenRequest =
        PendingExternalOpenRequest(
            requestId = UUID.randomUUID().toString(),
            intent =
                Intent(intent).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            title = title,
            target = target
        )
    refreshSessionUiOnMain()
}

internal fun StandardBrowserSessionTools.confirmExternalOpenRequest(requestId: String) {
    val request = StandardBrowserSessionTools.pendingExternalOpenRequest ?: return
    if (request.requestId != requestId) {
        return
    }
    StandardBrowserSessionTools.pendingExternalOpenRequest = null
    refreshSessionUiOnMain()
    if (!launchBrowserExternalIntent(request.intent)) {
        showToast(context.getString(R.string.web_session_external_open_failed, request.target))
    }
}

internal fun StandardBrowserSessionTools.cancelExternalOpenRequest(requestId: String) {
    val request = StandardBrowserSessionTools.pendingExternalOpenRequest ?: return
    if (request.requestId != requestId) {
        return
    }
    StandardBrowserSessionTools.pendingExternalOpenRequest = null
    refreshSessionUiOnMain()
}

private fun PendingExternalOpenRequest.toUiState(): ExternalOpenPromptState =
    ExternalOpenPromptState(
        requestId = requestId,
        title = title,
        target = target
    )

internal fun StandardBrowserSessionTools.handleWebPermissionRequest(
    session: BrowserToolSession,
    request: PermissionRequest
) {
    val origin = BrowserSitePermissions.originOf(request.origin?.toString().orEmpty())
    val allResources = request.resources?.distinct().orEmpty()
    // A saved "deny" for this site wins over the Android prompt.
    val refused =
        allResources.filter { resource ->
            val kind = BrowserSitePermissions.kindForResource(resource)
            origin != null && kind != null &&
                BrowserSitePermissions.decision(context, session.profileName, origin, kind) == false
        }
    val requestedResources = allResources - refused.toSet()
    val kindsText = allResources.mapNotNull(BrowserSitePermissions::kindForResource).distinct().joinToString(", ")
    if (requestedResources.isEmpty()) {
        request.deny()
        if (kindsText.isNotEmpty()) {
            session.lastPermissionNote = "${origin ?: "the page"} asked for $kindsText: refused by a saved site setting"
        }
        return
    }

    val requiredPermissions =
        requestedResources
            .flatMap(::androidPermissionsForWebResource)
            .toCollection(LinkedHashSet())
    val askedKinds = requestedResources.mapNotNull(BrowserSitePermissions::kindForResource).distinct()

    val live = trackPageRequest(session, request)
    val stillWanted = siteQuestionStillWanted(session, live)
    ioScope.launch {
        val permissionResults =
            askSiteThenAndroid(session, origin, askedKinds, stillWanted, requiredPermissions, live)
        if (permissionResults == null) {
            StandardBrowserSessionTools.mainHandler.post {
                untrackPageRequest(session, request)
                // A withdrawn request is the page's to forget: no answer goes back.
                if (!live.withdrawn.get()) request.deny()
                session.lastPermissionNote = "${origin ?: "the page"} asked for $kindsText: refused (by the user, or the page moved on)"
            }
            return@launch
        }
        val grantableResources =
            requestedResources
                .filter { resource ->
                    val required = androidPermissionsForWebResource(resource)
                    required.isEmpty() || required.all { permissionResults[it] == true }
                }
                .toTypedArray()

        StandardBrowserSessionTools.mainHandler.post {
            untrackPageRequest(session, request)
            // The page may have moved on since the answer: it gets nothing then.
            if (live.withdrawn.get()) {
                session.lastPermissionNote = "${origin ?: "the page"} asked for $kindsText: withdrawn by the page"
            } else if (!stillWanted()) {
                request.deny()
                session.lastPermissionNote = "${origin ?: "the page"} asked for $kindsText: refused (the page moved on)"
            } else if (grantableResources.isNotEmpty()) {
                request.grant(grantableResources)
                session.lastPermissionNote =
                    "${origin ?: "the page"} asked for $kindsText: allowed " +
                        grantableResources.mapNotNull(BrowserSitePermissions::kindForResource).joinToString(", ")
            } else {
                request.deny()
                session.lastPermissionNote = "${origin ?: "the page"} asked for $kindsText: refused (Android permission not given)"
                showToast(context.getString(R.string.web_session_permission_denied))
            }
        }
    }
}

internal fun StandardBrowserSessionTools.handleGeolocationPermissionRequest(
    session: BrowserToolSession,
    origin: String,
    callback: GeolocationPermissions.Callback
) {
    val site = BrowserSitePermissions.originOf(origin)
    if (site != null && BrowserSitePermissions.decision(context, session.profileName, site, "location") == false) {
        callback.invoke(origin, false, false)
        session.lastPermissionNote = "$site asked for location: refused by a saved site setting"
        return
    }
    val live = trackPageRequest(session, callback)
    val stillWanted = siteQuestionStillWanted(session, live)
    ioScope.launch {
        val permissionResults =
            askSiteThenAndroid(
                session,
                site,
                listOf("location"),
                stillWanted,
                listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                live,
            )
        if (permissionResults == null) {
            StandardBrowserSessionTools.mainHandler.post {
                untrackPageRequest(session, callback)
                if (!live.withdrawn.get()) callback.invoke(origin, false, false)
                session.lastPermissionNote = "${site ?: origin} asked for location: refused (by the user, or the page moved on)"
            }
            return@launch
        }
        val granted =
            permissionResults[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                permissionResults[Manifest.permission.ACCESS_COARSE_LOCATION] == true

        StandardBrowserSessionTools.mainHandler.post {
            untrackPageRequest(session, callback)
            if (live.withdrawn.get()) {
                session.lastPermissionNote = "${site ?: origin} asked for location: withdrawn by the page"
                return@post
            }
            val stillHere = stillWanted()
            callback.invoke(origin, granted && stillHere, false)
            session.lastPermissionNote =
                "${site ?: origin} asked for location: " + when {
                    !stillHere -> "refused (the page moved on)"
                    granted -> "allowed"
                    else -> "refused"
                }
            if (!granted && stillHere) {
                showToast(context.getString(R.string.web_session_location_permission_denied))
            }
        }
    }
}

internal suspend fun StandardBrowserSessionTools.ensureAndroidPermissions(
    permissions: Collection<String>,
    stillWanted: () -> Boolean = { true },
): Map<String, Boolean> {
    val requested =
        permissions
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    if (requested.isEmpty()) {
        return emptyMap()
    }

    val currentResults =
        requested.associateWith { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
    val missingPermissions = currentResults.filterValues { granted -> !granted }.keys
    if (missingPermissions.isEmpty()) {
        return currentResults
    }

    val requestedResults =
        WebSessionPermissionRequestCoordinator.requestPermissions(
            context = context.applicationContext,
            permissions = missingPermissions,
            stillWanted = stillWanted,
        )

    return requested.associateWith { permission ->
        currentResults[permission] == true || requestedResults[permission] == true
    }
}

internal fun StandardBrowserSessionTools.androidPermissionsForWebResource(
    resource: String
): List<String> =
    when (resource) {
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> listOf(Manifest.permission.RECORD_AUDIO)
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> listOf(Manifest.permission.CAMERA)
        else -> emptyList()
    }

internal fun StandardBrowserSessionTools.showToast(message: String) {
    if (message.isBlank()) {
        return
    }
    StandardBrowserSessionTools.mainHandler.post {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}

internal fun StandardBrowserSessionTools.setDesktopModeEnabled(enabled: Boolean) {
    if (StandardBrowserSessionTools.desktopModeEnabled == enabled) {
        return
    }

    StandardBrowserSessionTools.desktopModeEnabled = enabled
    ioScope.launch {
        historyStore.setDesktopMode(enabled)
    }

    runOnMainSync<Unit> {
        // Only the user's own tabs: Orbit's pages stay as they are.
        StandardBrowserSessionTools.sessions.values.filter { it.browserTaskId == null }.forEach { session ->
            if (!session.hasExplicitViewportSize) {
                session.viewportWidthPx =
                    StandardBrowserSessionTools.DEFAULT_DESKTOP_VIEWPORT_WIDTH.takeIf { enabled }
                session.viewportHeightPx =
                    StandardBrowserSessionTools.DEFAULT_DESKTOP_VIEWPORT_HEIGHT.takeIf { enabled }
            }
            if (session.customUserAgent == null) {
                applySessionUserAgent(session, resolveUserAgent(null, enabled))
            }
            applyViewportOverride(session)
        }
        syncProjectedBrowserStateOnMain()

        val activeSession = getActiveSessionOnMain()
        if (activeSession != null && activeSession.customUserAgent == null && activeSession.browserTaskId == null) {
            activeSession.pageLoaded = false
            activeSession.isLoading = true
            activeSession.page.reload()
            refreshNavigationStateAsync(activeSession)
        } else {
            refreshSessionUiOnMain(activeSession?.id)
        }
    }
}

internal fun StandardBrowserSessionTools.resolvePendingDialogOnMain(
    session: BrowserToolSession,
    accept: Boolean,
    promptText: String? = null
): PendingDialog? {
    val pending = session.pendingDialog ?: return null
    if (pending.jsPromptResult != null) {
        if (accept) {
            pending.jsPromptResult.confirm(promptText ?: pending.defaultValue.orEmpty())
        } else {
            pending.jsPromptResult.cancel()
        }
    } else if (pending.jsResult != null) {
        if (accept) {
            pending.jsResult.confirm()
        } else {
            pending.jsResult.cancel()
        }
    } else if (pending.answer != null) {
        pending.answer.invoke(accept, if (pending.type == "prompt") promptText ?: pending.defaultValue.orEmpty() else null)
    }
    session.pendingDialog = null
    notifySessionStateChanged(session)
    refreshSessionUiOnMain(session.id)
    return pending
}

/** Closes a deleted Orbit's tabs, then removes its own saved logins. */
internal fun StandardBrowserSessionTools.forgetOrbitBrowser(orbitId: String) {
    val profile = BrowserProfiles.orbitProfileName(orbitId)
    // First, in this same step: a window of its logins left in the recent apps comes back on the main ones.
    StandardBrowserSessionTools.lastOwnByProfile.remove(profile)
    if (StandardBrowserSessionTools.regularOwnProfile == profile) StandardBrowserSessionTools.regularOwnProfile = BrowserProfiles.MAIN
    StandardBrowserSessionTools.browserHost?.forgetOwnWindow(profile)
    if (StandardBrowserSessionTools.pendingOwnProfile == profile) {
        if (StandardBrowserSessionTools.browserHost?.isExpanded() == true) {
            setExpandedOnMain(false)
        } else {
            StandardBrowserSessionTools.clearPendingOwnOnMain()
        }
    }
    StandardBrowserSessionTools.sessions.values
        .filter { it.profileName == profile }
        .forEach { closeSession(it.id) }
    StandardBrowserSessionTools.lastActiveByProfile.remove(profile)
    BrowserProfiles.deleteOrbitData(context, orbitId)
}

internal fun StandardBrowserSessionTools.closeSession(sessionId: String): Boolean = runOnMainSync {
    // Registry removal and WebView destruction must share the checked main-thread operation:
    // a cancelled callback must not leave a live view outside the registry and its task limit.
    // Tabs of other logins stay open, so the overlay and the next tab follow every tab.
    if (sessionById(sessionId) == null) return@runOnMainSync false
    // Read before the close changes the tab in front.
    val ownProfile = ownWindowProfile()
    val orderedBeforeClose = BrowserProfiles.withScope(null) { BrowserTaskScope.withScope(null) { orderedSessionIds() } }
    val closing = sessionById(sessionId)
    // In the user's own window the neighbour is counted among their own tabs only.
    val closedIndex = ownProfile?.takeIf { closing?.isOwnTabOf(it) == true }?.let { own ->
        orderedBeforeClose.filter { sessionById(it)?.isOwnTabOf(own) == true }.indexOf(sessionId)
    } ?: orderedBeforeClose.indexOf(sessionId)
    val wasActive = StandardBrowserSessionTools.activeSessionId == sessionId
    val previouslyActiveId = StandardBrowserSessionTools.activeSessionId
    val session = StandardBrowserSessionTools.sessions.remove(sessionId) ?: return@runOnMainSync false
    BrowserSignInCatch.tabClosed(sessionId)
    StandardBrowserSessionTools.lastOwnByProfile.remove(session.profileName, sessionId)
    // Closing in the user's own window, the next tab is another of theirs, never an Orbit task's page.
    val ownOnly = ownProfile?.takeIf { session.isOwnTabOf(it) }
    val wasTaskActive = session.browserTaskId?.let {
        StandardBrowserSessionTools.lastActiveByTask.remove(it, sessionId)
    } == true
    removeSessionOrder(sessionId)
    BrowserCdp.forget(sessionId)
    session.browserTaskId?.let { com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.tabClosed(it, sessionId) }

    // A task's last page is gone: whoever held it has nothing left to hand back, also when the user
    // is looking at another task meanwhile. The watch screen closes if it showed this task.
    val task = session.browserTaskId
    if (task != null && StandardBrowserSessionTools.sessions.values.none { it.browserTaskId == task }) {
        val watched = com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.watching.value == task
        com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.handBack(task)
        if (watched) setExpandedOnMain(false)
    }
    userscriptManager.detachSession(sessionId)
    if (wasActive) {
        StandardBrowserSessionTools.activeSessionId = null
        StandardBrowserSessionTools.browserHost?.attachActiveWebView(null)
    }

    val parent = session.page.view.parent
    if (parent is ViewGroup) {
        parent.removeView(session.page.view)
    }
    session.pendingFileChooserCallback?.onReceiveValue(null)
    session.pendingFileChooserCallback = null
    session.pendingDialog?.cancel()
    session.pendingDialog = null
    endSitePermissionQuestion(session)
    notifySessionStateChanged(session)
    session.webView?.let { cleanupWebViewOnMain(it) } ?: session.page.destroy()
    // The engine drops a private set with its last tab; the answers given to its sites go too.
    if (session.isIncognito && StandardBrowserSessionTools.sessions.values.none { it.isIncognito }) {
        BrowserSitePermissions.clearProfile(context, BrowserProfiles.INCOGNITO)
        StandardBrowserSessionTools.lastActiveByProfile.remove(BrowserProfiles.INCOGNITO)
    }

    BrowserProfiles.withScope(null) { BrowserTaskScope.withScope(null) {
        val allRemaining = orderedSessionIds().filter { sessionById(it) != null }
        val sameTask = allRemaining.filter { StandardBrowserSessionTools.sessions[it]?.browserTaskId == session.browserTaskId }
        if (wasTaskActive && session.browserTaskId != null) {
            sameTask.firstOrNull()?.let { nextTaskSession ->
                StandardBrowserSessionTools.lastActiveByTask[session.browserTaskId] = nextTaskSession
                com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.follow(session.browserTaskId, nextTaskSession)
            }
        }
        val remainingIds = when {
            ownOnly != null -> allRemaining.filter { StandardBrowserSessionTools.sessions[it]?.isOwnTabOf(ownOnly) == true }
            session.browserTaskId != null && sameTask.isNotEmpty() -> sameTask
            else -> allRemaining
        }
        val nextSessionId =
            if (wasActive) {
                when {
                    remainingIds.isEmpty() -> null
                    closedIndex >= 0 && closedIndex < remainingIds.size -> remainingIds[closedIndex]
                    closedIndex > 0 && closedIndex - 1 < remainingIds.size -> remainingIds[closedIndex - 1]
                    else -> remainingIds.firstOrNull()
                }
            } else {
                previouslyActiveId?.takeIf { sessionById(it) != null } ?: remainingIds.firstOrNull()
            }
        val keepPendingOwn =
            StandardBrowserSessionTools.pendingOwnProfile != null ||
                StandardBrowserSessionTools.browserHost?.hasPendingRecentsOwnWindow() == true
        if (nextSessionId != null) {
            if (wasActive) {
                activateSessionOnMain(nextSessionId)
            } else {
                refreshSessionUiOnMain(nextSessionId)
            }
        } else if (ownOnly == BrowserProfiles.INCOGNITO && StandardBrowserSessionTools.browserHost?.isExpanded() == true) {
            // The last private tab closed: the window goes back to the other tabs.
            showOwnTabsOnMain(context.applicationContext, StandardBrowserSessionTools.regularOwnProfile)
        } else if (allRemaining.isEmpty() && !keepPendingOwn) {
            destroyOverlayOnMain()
        } else if (allRemaining.isEmpty()) {
            // Keep the host alive for the pending blank own window (or its Recents return).
        } else {
            // The user's last own tab closed while Orbit's pages go on: the window closes, they stay.
            setExpandedOnMain(false)
        }
        refreshSessionUiOnMain()
    } }
    true
}

internal fun StandardBrowserSessionTools.cleanupWebViewOnMain(webView: WebView) {
    try {
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.onPause()
        webView.removeAllViews()
        webView.destroy()
    } catch (e: Exception) {
        AppLogger.w(WEBVIEW_SUPPORT_TAG, "Error during WebView cleanup: ${e.message}")
    }
}
