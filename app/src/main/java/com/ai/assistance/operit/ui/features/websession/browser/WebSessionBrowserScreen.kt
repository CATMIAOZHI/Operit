package com.ai.assistance.operit.ui.features.websession.browser

import android.net.Uri
import android.widget.FrameLayout
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserBackMotion
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserBackTarget
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserFindState
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserOwnActions
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSettings
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSettingsStore
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionBookmark
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionBrowserHostState
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionBrowserSheetRoute
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionHistoryEntry
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionPendingDialogState
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionSitePermissionState
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionWebViewHost
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.extensionOfStorePage
import com.ai.assistance.operit.core.tools.defaultTool.websession.userscript.ui.WebSessionUserscriptUiState
import java.util.Locale

@Composable
internal fun WebSessionBrowserScreen(
    hostState: WebSessionBrowserHostState,
    watch: com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserWatchUi? = null,
    backMotion: BrowserBackMotion = remember { BrowserBackMotion() },
    bookmarks: List<WebSessionBookmark>,
    globalHistory: List<WebSessionHistoryEntry>,
    settings: BrowserSettings,
    own: BrowserOwnActions,
    userscriptUiState: WebSessionUserscriptUiState,
    webViewHost: WebSessionWebViewHost,
    onHostStateChange: ((WebSessionBrowserHostState) -> WebSessionBrowserHostState) -> Unit,
    onNavigate: (String) -> Unit,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onRefreshOrStop: () -> Unit,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onMinimize: () -> Unit,
    onCloseCurrentTab: () -> Unit,
    onCloseAllTabs: () -> Unit,
    onToggleBookmark: (String, String) -> Unit,
    onRemoveBookmark: (String) -> Unit,
    onSelectSessionHistory: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    onClearHistory: () -> Unit,
    onRemoveHistoryEntry: (String, Long) -> Unit,
    onToggleDesktopMode: () -> Unit,
    onOpenUserscripts: () -> Unit,
    onImportUserscript: () -> Unit,
    onInstallUserscriptFromUrl: (String) -> Unit,
    onConfirmUserscriptInstall: () -> Unit,
    onCancelUserscriptInstall: () -> Unit,
    onSetUserscriptEnabled: (Long, Boolean) -> Unit,
    onDeleteUserscript: (Long) -> Unit,
    onCheckUserscriptUpdate: (Long) -> Unit,
    onInvokeUserscriptMenu: (String) -> Unit,
    onPauseDownload: (String) -> Unit,
    onResumeDownload: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onRetryDownload: (String) -> Unit,
    onDeleteDownload: (String, Boolean) -> Unit,
    onOpenDownloadedFile: (String) -> Unit,
    onOpenDownloadLocation: (String) -> Unit,
    onConfirmExternalOpen: (String) -> Unit,
    onCancelExternalOpen: (String) -> Unit,
    onHandlePendingDialog: (Boolean, String?, Long?) -> Unit,
    onSitePermission: (Long, String) -> Unit = { _, _ -> },
    onPendingLaunchFrameDrawn: (Long) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val browserState = hostState.browserState
    var totalHeightPx by remember { mutableIntStateOf(0) }
    var browserAreaHeightPx by remember { mutableIntStateOf(0) }
    LaunchedEffect(totalHeightPx, browserAreaHeightPx) {
        val chromeHeightPx = (totalHeightPx - browserAreaHeightPx).coerceAtLeast(0)
        if (
            chromeHeightPx != hostState.chromeHeightPx ||
                browserAreaHeightPx != hostState.browserAreaHeightPx
        ) {
            onHostStateChange { current ->
                if (
                    current.chromeHeightPx == chromeHeightPx &&
                        current.browserAreaHeightPx == browserAreaHeightPx
                ) {
                    current
                } else {
                    current.copy(
                        chromeHeightPx = chromeHeightPx,
                        browserAreaHeightPx = browserAreaHeightPx
                    )
                }
            }
        }
    }
    val isBookmarked =
        remember(browserState.currentUrl, bookmarks) {
            val normalizedUrl = normalizeLookupUrl(browserState.currentUrl)
            normalizedUrl != null && bookmarks.any { it.url == normalizedUrl }
        }
    val dismissSheet = {
        onHostStateChange { current ->
            current.copy(sheetRoute = WebSessionBrowserSheetRoute.NONE)
        }
    }
    val activeSheetRoute = hostState.sheetRoute
    var promptDraft by remember(browserState.pendingDialog?.id) {
        mutableStateOf(browserState.pendingDialog?.defaultValue.orEmpty())
    }

    if (watch != null) {
        // An Orbit works in this tab: the watch screen replaces the browser's own bars.
        Box(modifier.fillMaxSize()) {
            WebSessionWatchScreen(
                watch = watch,
                backMotion = backMotion,
                webViewHost = webViewHost,
                hasSession = browserState.activeSessionId != null,
                url = browserState.currentUrl,
                isEditingUrl = hostState.isEditingUrl,
                onEditingUrlChange = { editing ->
                    onHostStateChange { current ->
                        if (current.isEditingUrl == editing) current else current.copy(isEditingUrl = editing)
                    }
                },
                isLoading = browserState.isLoading,
                canGoBack = browserState.canGoBack,
                canGoForward = browserState.canGoForward,
                onNavigate = onNavigate,
                onBack = onBack,
                onForward = onForward,
                onRefreshOrStop = onRefreshOrStop,
                onTotalHeight = { totalHeightPx = it },
                onBrowserArea = { width, height ->
                    browserAreaHeightPx = height
                    if (width != hostState.browserAreaWidthPx) {
                        onHostStateChange { current ->
                            if (current.browserAreaWidthPx == width) current else current.copy(browserAreaWidthPx = width)
                        }
                    }
                },
                // The site's question is the user's to answer, watching or driving.
                pagePrompt = {
                    browserState.sitePermission?.let { prompt ->
                        SitePermissionBar(prompt, onAction = { onSitePermission(prompt.id, it) },
                            modifier = Modifier.align(Alignment.TopCenter))
                    }
                },
            )
            if (watch.controlling) {
                // The watch header reserves this space beside its centered title.
                Surface(
                    onClick = { onHostStateChange { it.copy(sheetRoute = WebSessionBrowserSheetRoute.DOWNLOADS) } },
                    modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp).size(48.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Download, stringResource(R.string.web_session_downloads), Modifier.size(24.dp))
                    }
                }
            }
            if (watch.controlling && activeSheetRoute == WebSessionBrowserSheetRoute.DOWNLOADS) {
                Box(Modifier.fillMaxSize().browserBackScrim(backMotion, BrowserBackTarget.SHEET)
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.42f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                        onClick = { if (!backMotion.isExiting(BrowserBackTarget.SHEET)) dismissSheet() }))
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(0.75f)
                        .navigationBarsPadding().browserKeyboardPadding()
                        .browserBackLayer(backMotion, BrowserBackTarget.SHEET, fromBottom = true),
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    WebSessionDownloadSheet(
                        uiState = hostState.downloadUiState,
                        onFilterChange = { filter ->
                            onHostStateChange { it.copy(downloadUiState = it.downloadUiState.copy(selectedFilter = filter)) }
                        },
                        onPauseDownload = onPauseDownload,
                        onResumeDownload = onResumeDownload,
                        onCancelDownload = onCancelDownload,
                        onRetryDownload = onRetryDownload,
                        onDeleteDownload = onDeleteDownload,
                        onOpenDownloadedFile = onOpenDownloadedFile,
                        onOpenDownloadLocation = onOpenDownloadLocation,
                    )
                }
                if (backMotion.committing && backMotion.target == BrowserBackTarget.SHEET) {
                    BrowserCommitTouchShield()
                }
            }
            // A page dialog needs an answer from whoever holds the page; the user only once in control.
            if (watch.controlling) {
                hostState.externalOpenPrompt?.let { prompt ->
                    val cancel = { onCancelExternalOpen(prompt.requestId) }
                    Box(
                        Modifier.fillMaxSize()
                            .clickable(interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { if (!backMotion.isExiting(BrowserBackTarget.EXTERNAL_OPEN)) cancel() }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.fillMaxSize().browserBackScrim(backMotion, BrowserBackTarget.EXTERNAL_OPEN)
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.42f)),
                        )
                        Box(Modifier.browserBackLayer(backMotion, BrowserBackTarget.EXTERNAL_OPEN)) {
                            ExternalOpenPromptBar(prompt.title, prompt.target,
                                onConfirm = {
                                    if (!backMotion.isExiting(BrowserBackTarget.EXTERNAL_OPEN)) {
                                        onConfirmExternalOpen(prompt.requestId)
                                    }
                                },
                                onCancel = {
                                    if (!backMotion.isExiting(BrowserBackTarget.EXTERNAL_OPEN)) cancel()
                                })
                        }
                        if (backMotion.committing && backMotion.target == BrowserBackTarget.EXTERNAL_OPEN) {
                            BrowserCommitTouchShield()
                        }
                    }
                }
                browserState.pendingDialog?.let { pendingDialog ->
                    PendingDialogOverlay(
                        backMotion = backMotion,
                        dialog = pendingDialog,
                        promptValue = promptDraft,
                        onPromptValueChange = { promptDraft = it },
                        onConfirm = {
                            if (!backMotion.isExiting(BrowserBackTarget.DIALOG)) {
                                onHandlePendingDialog(true, promptDraft, pendingDialog.id)
                            }
                        },
                        onDismiss = {
                            if (!backMotion.isExiting(BrowserBackTarget.DIALOG)) {
                                onHandlePendingDialog(false, null, pendingDialog.id)
                            }
                        },
                    )
                }
            }
        }
        return
    }

    val openTyped: (String) -> Unit = { target ->
        if (!backMotion.isExiting(BrowserBackTarget.URL_EDIT)) {
            onNavigate(target)
            onHostStateChange { current -> current.copy(isEditingUrl = false, urlDraft = target) }
        }
    }
    val submitDraft = {
        // Nothing typed: nothing to open.
        if (!backMotion.isExiting(BrowserBackTarget.URL_EDIT) && hostState.urlDraft.isNotBlank()) {
            openTyped(normalizeNavigationUrl(hostState.urlDraft))
        }
    }
    val canCreateTab = browserState.activeSessionId != null
    // A new tab opens on the new tab page.
    val newTabReady = {
        if (canCreateTab) {
            onNewTab()
            onHostStateChange { current ->
                current.copy(isEditingUrl = false, urlDraft = "", sheetRoute = WebSessionBrowserSheetRoute.NONE)
            }
        }
    }
    val openRoute: (WebSessionBrowserSheetRoute) -> Unit = { route ->
        onHostStateChange { it.copy(sheetRoute = route) }
    }
    // The new tab page has its own search box, so the address bar stays away until the user types.
    val showHome = !hostState.isEditingUrl && isBlankPage(browserState.currentUrl)
    // Kept here for each tab, so cancelling a search or coming back to a tab finds its page where it was.
    val homeKey = browserState.activeSessionId ?: "new-${browserState.incognito}"
    val homeScrolls = remember { HashMap<String, Pair<ScrollState, LazyListState>>() }
    val (homeScroll, homeSites) = remember(homeKey, browserState.tabs) {
        // The state lists only the shown group; the other group's open tabs keep their place too.
        homeScrolls.keys.retainAll { it == homeKey || StandardBrowserSessionTools.sessions.containsKey(it) }
        homeScrolls.getOrPut(homeKey) { ScrollState(0) to LazyListState() }
    }
    val goIncognito = {
        dismissSheet()
        own.showIncognito(newTab = false)
    }
    // Closing the private tabs clears what they kept and brings the other tabs back.
    val closeIncognito = {
        dismissSheet()
        own.closeIncognito()
    }
    // With pages open the user is told first what goes.
    val leaveIncognito = {
        if (browserState.tabs.all { isBlankPage(it.url) }) closeIncognito()
        else openRoute(WebSessionBrowserSheetRoute.LEAVE_INCOGNITO)
    }
    val devToolsPlaces = rememberSaveableStateHolder()
    val inspectedElements = remember(browserState.activeSessionId, hostState.devTools) {
        browserState.activeSessionId?.takeIf { hostState.devTools }?.let { ElementsState(own.inspector, it) }
    }
    val openDevTools = {
        onHostStateChange { it.copy(sheetRoute = WebSessionBrowserSheetRoute.NONE, isEditingUrl = false, devTools = true) }
    }
    val openRegularTab: (String) -> Unit = { url ->
        onHostStateChange { it.copy(sheetRoute = WebSessionBrowserSheetRoute.NONE, isEditingUrl = false) }
        own.openRegularTab(url)
    }
    val storeExtension = remember(browserState.currentUrl) { extensionOfStorePage(browserState.currentUrl) }
    // Put away for one visit: the bar comes again with another extension, in another tab or on the way back.
    var installBarHidden by remember(browserState.activeSessionId, storeExtension) { mutableStateOf(false) }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            BrowserKeyboardLayout(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .onSizeChanged { totalHeightPx = it.height },
                body = { Column(Modifier.fillMaxSize()) {
            val find = hostState.find
            if (showHome) {
                Spacer(Modifier.statusBarsPadding())
            } else if (find != null && !hostState.isEditingUrl) {
                WebSessionFindBar(
                    find = find,
                    onQueryChange = { query ->
                        onHostStateChange { it.copy(find = it.find?.copy(query = query, current = 0, total = null)) }
                        own.find(query)
                    },
                    onNext = own::findNext,
                    onClose = {
                        own.stopFinding()
                        onHostStateChange { it.copy(find = null) }
                    },
                    modifier = Modifier.statusBarsPadding(),
                )
            } else WebSessionTopUrlBar(
                url = browserState.currentUrl.ifBlank { "about:blank" },
                pageTitle = browserState.pageTitle,
                isLoading = browserState.isLoading,
                isEditing = hostState.isEditingUrl,
                urlDraft = hostState.urlDraft,
                isBookmarked = isBookmarked,
                hasSslError = browserState.hasSslError,
                onSiteInfo = { openRoute(WebSessionBrowserSheetRoute.SITE_INFO) },
                onStartEditing = {
                    onHostStateChange { current ->
                        current.copy(
                            isEditingUrl = true,
                            urlDraft = browserState.currentUrl.takeUnless(::isBlankPage).orEmpty()
                        )
                    }
                },
                onUrlDraftChange = { draft ->
                    onHostStateChange { current ->
                        current.copy(urlDraft = draft)
                    }
                },
                onSubmitUrl = submitDraft,
                onStopEditing = {
                    onHostStateChange { current ->
                        current.copy(
                            isEditingUrl = false,
                            urlDraft = browserState.currentUrl
                        )
                    }
                },
                onToggleBookmark = {
                    onToggleBookmark(browserState.currentUrl, browserState.pageTitle)
                },
                onRefreshOrStop = onRefreshOrStop,
                onMinimize = onMinimize,
                modifier = Modifier.statusBarsPadding(),
                focusKey = browserState.activeSessionId,
            )

            hostState.externalOpenPrompt?.let { prompt ->
                Box(Modifier.browserBackLayer(backMotion, BrowserBackTarget.EXTERNAL_OPEN)) {
                    ExternalOpenPromptBar(
                        title = prompt.title,
                        target = prompt.target,
                        onConfirm = {
                            if (!backMotion.isExiting(BrowserBackTarget.EXTERNAL_OPEN)) {
                                onConfirmExternalOpen(prompt.requestId)
                            }
                        },
                        onCancel = {
                            if (!backMotion.isExiting(BrowserBackTarget.EXTERNAL_OPEN)) {
                                onCancelExternalOpen(prompt.requestId)
                            }
                        }
                    )
                    if (backMotion.committing && backMotion.target == BrowserBackTarget.EXTERNAL_OPEN) {
                        Box(
                            Modifier.matchParentSize().clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            )
                        )
                    }
                }
            }

            if (browserState.activeDownloadCount > 0) {
                BrowserDownloadSummaryBar(
                    activeCount = browserState.activeDownloadCount,
                    overallProgress = browserState.overallDownloadProgress,
                    onClick = {
                        onHostStateChange { current ->
                            current.copy(sheetRoute = WebSessionBrowserSheetRoute.DOWNLOADS)
                        }
                    }
                )
            }

            if (!showHome) Spacer(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            )

            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .onSizeChanged {
                            browserAreaHeightPx = it.height
                            if (it.width != hostState.browserAreaWidthPx) {
                                onHostStateChange { current ->
                                    if (current.browserAreaWidthPx == it.width) {
                                        current
                                    } else {
                                        current.copy(browserAreaWidthPx = it.width)
                                    }
                                }
                            }
                        }
                        .background(MaterialTheme.colorScheme.background)
            ) {
                if (browserState.activeSessionId == null && browserState.isLoading) {
                    val view = LocalView.current
                    val launchId = browserState.pendingLaunchId
                    DisposableEffect(view, launchId) {
                        var notified = false
                        lateinit var listener: android.view.ViewTreeObserver.OnPreDrawListener
                        listener =
                            android.view.ViewTreeObserver.OnPreDrawListener {
                                if (!notified) {
                                    notified = true
                                    val currentObserver = view.viewTreeObserver
                                    if (currentObserver.isAlive) {
                                        currentObserver.removeOnPreDrawListener(listener)
                                    }
                                    onPendingLaunchFrameDrawn(launchId)
                                }
                                true
                            }
                        val observer = view.viewTreeObserver
                        if (observer.isAlive) {
                            observer.addOnPreDrawListener(listener)
                        } else {
                            onPendingLaunchFrameDrawn(launchId)
                        }
                        onDispose {
                            val currentObserver = view.viewTreeObserver
                            if (currentObserver.isAlive) {
                                currentObserver.removeOnPreDrawListener(listener)
                            }
                        }
                    }
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                    )
                } else if (browserState.activeSessionId == null) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            androidx.compose.material3.Icon(
                                imageVector = Icons.Filled.Language,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.web_session_no_tabs),
                                style = MaterialTheme.typography.headlineSmall,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = stringResource(R.string.web_session_new_tab),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }
                } else {
                    // Shows above and below a desktop page, which is a wide picture in a tall window.
                    val bands = MaterialTheme.colorScheme.background.toArgb()
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .desktopPictureZoom(webViewHost),
                        contentAlignment = Alignment.Center
                    ) {
                        AndroidView(
                            factory = { context ->
                                FrameLayout(context).apply {
                                    webViewHost.attachContainer(this)
                                }
                            },
                            update = { container ->
                                container.setBackgroundColor(bands)
                                webViewHost.attachContainer(container)
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                // Over the page, not above it: the page keeps its size while the user decides.
                browserState.sitePermission?.let { prompt ->
                    SitePermissionBar(prompt, onAction = { onSitePermission(prompt.id, it) },
                        modifier = Modifier.align(Alignment.TopCenter))
                }
                if (storeExtension != null && !installBarHidden && own.hasEngine &&
                    !browserState.incognito && !showHome && !hostState.isEditingUrl
                ) {
                    ExtensionInstallBar(
                        link = storeExtension,
                        own = own,
                        onOpenExtensions = { openRoute(WebSessionBrowserSheetRoute.EXTENSIONS) },
                        onHide = { installBarHidden = true },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
                if (showHome) {
                    WebSessionHomePage(
                        history = globalHistory,
                        settings = settings,
                        incognito = browserState.incognito,
                        canGoIncognito = own.hasEngine,
                        onSearch = { onHostStateChange { it.copy(isEditingUrl = true, urlDraft = "") } },
                        onMinimize = onMinimize,
                        onOpenSettings = { openRoute(WebSessionBrowserSheetRoute.SETTINGS) },
                        onOpenBookmarks = { openRoute(WebSessionBrowserSheetRoute.BOOKMARKS) },
                        onOpenHistory = { openRoute(WebSessionBrowserSheetRoute.HISTORY) },
                        onIncognito = goIncognito,
                        onLeaveIncognito = leaveIncognito,
                        onOpenUrl = openTyped,
                        onAddShortcut = { openRoute(WebSessionBrowserSheetRoute.SHORTCUT) },
                        scroll = homeScroll,
                        sitesScroll = homeSites,
                    )
                } else if (hostState.isEditingUrl) {
                    // Typing an address: suggestions and sites over the page.
                    WebSessionStartPanel(
                        query = hostState.urlDraft,
                        // What was looked at outside stays out of the private window.
                        history = if (browserState.incognito) emptyList() else globalHistory,
                        bookmarks = bookmarks,
                        onSubmit = submitDraft,
                        onOpenUrl = openTyped,
                        modifier = if (!isBlankPage(browserState.currentUrl)) {
                            Modifier.browserBackLayer(backMotion, BrowserBackTarget.URL_EDIT)
                        } else {
                            Modifier
                        },
                    )
                    if (backMotion.committing && backMotion.target == BrowserBackTarget.URL_EDIT) {
                        BrowserCommitTouchShield()
                    }
                }
            }
            val inspected = browserState.activeSessionId
            if (inspected != null && inspectedElements != null && hostState.showsDevTools) {
                devToolsPlaces.SaveableStateProvider(inspected) {
                    WebSessionDevTools(
                        inspector = own.inspector,
                        sessionId = inspected,
                        url = browserState.currentUrl,
                        isLoading = browserState.isLoading,
                        onScreen = hostState.onScreen,
                        elements = inspectedElements,
                        onClose = { onHostStateChange { it.copy(devTools = false) } },
                    )
                }
            }
            } },
                bottomBar = { Column(Modifier.fillMaxWidth()) {
            Spacer(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            )

            WebSessionBottomToolbar(
                canGoBack = browserState.canGoBack,
                canGoForward = browserState.canGoForward,
                tabCount = browserState.tabs.size,
                canCreateTab = canCreateTab,
                onBack = onBack,
                onForward = onForward,
                onNewTab = newTabReady,
                onTabs = {
                    onHostStateChange { current ->
                        current.copy(sheetRoute = WebSessionBrowserSheetRoute.TABS)
                    }
                },
                onMenu = {
                    onHostStateChange { current ->
                        current.copy(sheetRoute = WebSessionBrowserSheetRoute.MENU)
                    }
                },
                modifier = Modifier.navigationBarsPadding()
            )
            } },
            )
        }

        if (activeSheetRoute.isSettings) {
            val toParent = {
                if (!backMotion.isExiting(BrowserBackTarget.SHEET)) {
                    onHostStateChange { it.copy(sheetRoute = it.sheetRoute.parent) }
                }
            }
            val moving = Modifier.browserBackLayer(backMotion, BrowserBackTarget.SHEET)
            // The main page stays under its details, so going back finds it as it was.
            WebSessionSettingsPage(
                settings = settings,
                own = own,
                incognito = browserState.incognito,
                isDesktopMode = browserState.isDesktopMode,
                onToggleDesktopMode = onToggleDesktopMode,
                hasPage = browserState.activeSessionId != null && !isBlankPage(browserState.currentUrl),
                onOpen = openRoute,
                onOpenDevTools = openDevTools,
                onBack = toParent,
                modifier = if (activeSheetRoute == WebSessionBrowserSheetRoute.SETTINGS) {
                    moving
                } else {
                    // Covered: a screen reader reads only the page on top.
                    Modifier.clearAndSetSemantics { }
                },
            )
            when (activeSheetRoute) {
                WebSessionBrowserSheetRoute.SETTINGS_SEARCH -> WebSessionSearchEnginePage(settings, toParent, moving)
                WebSessionBrowserSheetRoute.SETTINGS_CLEAR ->
                    WebSessionClearDataPage(own, browserState.incognito, toParent, moving)
                WebSessionBrowserSheetRoute.SETTINGS_SITES ->
                    WebSessionSitesPage(own, browserState.incognito, toParent, moving)
                WebSessionBrowserSheetRoute.SETTINGS_SCRIPTS ->
                    WebSessionSettingsDetail(stringResource(R.string.web_session_settings_scripts), toParent, moving) {
                        WebSessionUserscriptContent(
                            state = userscriptUiState,
                            currentPageMenuCommands = browserState.userscriptMenuCommands,
                            onInstallFromUrl = onInstallUserscriptFromUrl,
                            onImportLocal = onImportUserscript,
                            onConfirmInstall = onConfirmUserscriptInstall,
                            onCancelInstall = onCancelUserscriptInstall,
                            onSetScriptEnabled = onSetUserscriptEnabled,
                            onDeleteScript = onDeleteUserscript,
                            onCheckUpdate = onCheckUserscriptUpdate,
                            onInvokeMenuCommand = onInvokeUserscriptMenu,
                        )
                    }
                WebSessionBrowserSheetRoute.SETTINGS_EXTENSIONS ->
                    WebSessionSettingsDetail(stringResource(R.string.web_session_extensions), toParent, moving) {
                        WebSessionExtensionsContent(own, browserState.incognito, openRegularTab)
                    }
                else -> Unit
            }
            if (backMotion.committing && backMotion.target == BrowserBackTarget.SHEET) {
                BrowserCommitTouchShield()
            }
        } else if (activeSheetRoute != WebSessionBrowserSheetRoute.NONE) {
            val scrimInteractionSource = remember { MutableInteractionSource() }

            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .browserBackScrim(backMotion, BrowserBackTarget.SHEET)
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.42f))
                        .clickable(
                            interactionSource = scrimInteractionSource,
                            indication = null,
                            onClick = { if (!backMotion.isExiting(BrowserBackTarget.SHEET)) dismissSheet() }
                        )
            )

            // WebSession lives in an overlay window, so using ModalBottomSheet would
            // create a dialog window that does not have a valid activity token here.
            Surface(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp)
                        .navigationBarsPadding()
                        .imePadding()
                        .browserBackLayer(backMotion, BrowserBackTarget.SHEET, fromBottom = true),
                shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp),
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 1.dp,
                shadowElevation = 2.dp
            ) {
                WebSessionOverlaySheetContent(
                    sheetRoute = activeSheetRoute,
                    browserState = browserState,
                    own = own,
                    onIncognito = goIncognito,
                    onLeaveIncognito = leaveIncognito,
                    onCloseIncognito = closeIncognito,
                    onOpenDevTools = openDevTools,
                    onOpenRegularTab = openRegularTab,
                    canCreateTab = canCreateTab,
                    bookmarks = bookmarks,
                    globalHistory = globalHistory,
                    userscriptUiState = userscriptUiState,
                    onDismiss = dismissSheet,
                    onSelectTab = onSelectTab,
                    onCloseTab = onCloseTab,
                    onNewTab = newTabReady,
                    onCloseCurrentTab = onCloseCurrentTab,
                    onCloseAllTabs = onCloseAllTabs,
                    onRemoveBookmark = onRemoveBookmark,
                    // Going somewhere from a list ends any typing in the address bar.
                    onSelectSessionHistory = { index ->
                        onHostStateChange { it.copy(isEditingUrl = false) }
                        onSelectSessionHistory(index)
                    },
                    onOpenUrl = { url ->
                        onHostStateChange { it.copy(isEditingUrl = false, urlDraft = url) }
                        onOpenUrl(url)
                    },
                    onClearHistory = onClearHistory,
                    onRemoveHistoryEntry = onRemoveHistoryEntry,
                    onToggleDesktopMode = onToggleDesktopMode,
                    onHostStateChange = onHostStateChange,
                    hostState = hostState,
                    onOpenUserscripts = onOpenUserscripts,
                    onImportUserscript = onImportUserscript,
                    onInstallUserscriptFromUrl = onInstallUserscriptFromUrl,
                    onConfirmUserscriptInstall = onConfirmUserscriptInstall,
                    onCancelUserscriptInstall = onCancelUserscriptInstall,
                    onSetUserscriptEnabled = onSetUserscriptEnabled,
                    onDeleteUserscript = onDeleteUserscript,
                    onCheckUserscriptUpdate = onCheckUserscriptUpdate,
                    onInvokeUserscriptMenu = onInvokeUserscriptMenu,
                    onPauseDownload = onPauseDownload,
                    onResumeDownload = onResumeDownload,
                    onCancelDownload = onCancelDownload,
                    onRetryDownload = onRetryDownload,
                    onDeleteDownload = onDeleteDownload,
                    onOpenDownloadedFile = onOpenDownloadedFile,
                    onOpenDownloadLocation = onOpenDownloadLocation
                )
            }
            if (backMotion.committing && backMotion.target == BrowserBackTarget.SHEET) {
                BrowserCommitTouchShield()
            }
        }

        browserState.pendingDialog?.let { pendingDialog ->
            PendingDialogOverlay(
                backMotion = backMotion,
                dialog = pendingDialog,
                promptValue = promptDraft,
                onPromptValueChange = { promptDraft = it },
                onConfirm = {
                    if (!backMotion.isExiting(BrowserBackTarget.DIALOG)) {
                        onHandlePendingDialog(true, promptDraft, pendingDialog.id)
                    }
                },
                onDismiss = {
                    if (!backMotion.isExiting(BrowserBackTarget.DIALOG)) {
                        onHandlePendingDialog(false, null, pendingDialog.id)
                    }
                }
            )
        }
    }
}

private fun Modifier.browserBackScrim(motion: BrowserBackMotion, target: BrowserBackTarget): Modifier =
    graphicsLayer {
        if (motion.target != target) return@graphicsLayer
        compositingStrategy = CompositingStrategy.ModulateAlpha
        alpha = ((1f - 0.35f * motion.progress) * (1f - motion.exit)).coerceIn(0f, 1f)
    }

/** Absorbs taps while an overlay is finishing its 150ms exit animation, preventing late button clicks. */
@Composable
private fun BrowserCommitTouchShield() {
    Box(
        Modifier.fillMaxSize().clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {},
        )
    )
}

private fun Modifier.browserBackLayer(
    motion: BrowserBackMotion,
    target: BrowserBackTarget,
    fromBottom: Boolean = false,
): Modifier =
    graphicsLayer {
        if (motion.target != target) return@graphicsLayer
        val p = motion.progress
        val e = motion.exit
        if (fromBottom) {
            val scale = 1f - 0.06f * p - 0.04f * e
            scaleX = scale
            scaleY = scale
            transformOrigin = TransformOrigin(0.5f, 1f)
            translationY = size.height * (0.12f * p + 0.25f * e)
            alpha = (1f - e).coerceIn(0f, 1f)
        } else {
            val scale = 1f - 0.06f * p - 0.06f * e
            scaleX = scale
            scaleY = scale
            alpha = ((1f - 0.25f * p) * (1f - e)).coerceIn(0f, 1f)
        }
    }

@Composable
private fun PendingDialogOverlay(
    backMotion: BrowserBackMotion,
    dialog: WebSessionPendingDialogState,
    promptValue: String,
    onPromptValueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .browserBackScrim(backMotion, BrowserBackTarget.DIALOG)
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.52f))
        )
        Box(
            modifier = Modifier.fillMaxSize().browserKeyboardPadding(),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
            modifier = Modifier.padding(horizontal = 20.dp)
                .browserBackLayer(backMotion, BrowserBackTarget.DIALOG),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 2.dp,
            shadowElevation = 6.dp
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text =
                        when (dialog.type.lowercase(Locale.ROOT)) {
                            "confirm" -> stringResource(R.string.web_session_dialog_title_confirm)
                            "prompt" -> stringResource(R.string.web_session_dialog_title_prompt)
                            else -> stringResource(R.string.web_session_dialog_title_alert)
                        },
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = dialog.message.ifBlank { stringResource(R.string.web_session_dialog_empty_message) },
                    style = MaterialTheme.typography.bodyMedium
                )
                if (dialog.type.equals("prompt", ignoreCase = true)) {
                    OutlinedTextField(
                        value = promptValue,
                        onValueChange = onPromptValueChange,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = false
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    if (!dialog.type.equals("alert", ignoreCase = true)) {
                        TextButton(onClick = onDismiss) {
                            Text(text = stringResource(android.R.string.cancel))
                        }
                    }
                    TextButton(onClick = onConfirm) {
                        Text(text = stringResource(android.R.string.ok))
                    }
                }
            }
            }
        }
        if (backMotion.committing && backMotion.target == BrowserBackTarget.DIALOG) {
            BrowserCommitTouchShield()
        }
    }
}

@Composable
private fun WebSessionOverlaySheetContent(
    sheetRoute: WebSessionBrowserSheetRoute,
    browserState: com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionBrowserState,
    own: BrowserOwnActions,
    onIncognito: () -> Unit,
    onLeaveIncognito: () -> Unit,
    onCloseIncognito: () -> Unit,
    onOpenDevTools: () -> Unit,
    onOpenRegularTab: (String) -> Unit,
    canCreateTab: Boolean,
    bookmarks: List<WebSessionBookmark>,
    globalHistory: List<WebSessionHistoryEntry>,
    userscriptUiState: WebSessionUserscriptUiState,
    onDismiss: () -> Unit,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onCloseCurrentTab: () -> Unit,
    onCloseAllTabs: () -> Unit,
    onRemoveBookmark: (String) -> Unit,
    onSelectSessionHistory: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    onClearHistory: () -> Unit,
    onRemoveHistoryEntry: (String, Long) -> Unit,
    onToggleDesktopMode: () -> Unit,
    onHostStateChange: ((WebSessionBrowserHostState) -> WebSessionBrowserHostState) -> Unit,
    hostState: WebSessionBrowserHostState,
    onOpenUserscripts: () -> Unit,
    onImportUserscript: () -> Unit,
    onInstallUserscriptFromUrl: (String) -> Unit,
    onConfirmUserscriptInstall: () -> Unit,
    onCancelUserscriptInstall: () -> Unit,
    onSetUserscriptEnabled: (Long, Boolean) -> Unit,
    onDeleteUserscript: (Long) -> Unit,
    onCheckUserscriptUpdate: (Long) -> Unit,
    onInvokeUserscriptMenu: (String) -> Unit,
    onPauseDownload: (String) -> Unit,
    onResumeDownload: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onRetryDownload: (String) -> Unit,
    onDeleteDownload: (String, Boolean) -> Unit,
    onOpenDownloadedFile: (String) -> Unit,
    onOpenDownloadLocation: (String) -> Unit
) {
    when (sheetRoute) {
        WebSessionBrowserSheetRoute.TABS ->
            WebSessionTabSheet(
                tabs = browserState.tabs,
                canCreateTab = canCreateTab,
                onSelectTab = { sessionId ->
                    onSelectTab(sessionId)
                    onDismiss()
                },
                onCloseTab = onCloseTab,
                onNewTab = {
                    if (canCreateTab) {
                        onNewTab()
                        onDismiss()
                    }
                },
                incognito = browserState.incognito.takeIf { own.hasEngine },
                regularCount = browserState.regularTabCount,
                incognitoCount = browserState.incognitoTabCount,
                onShowIncognito = { if (it) own.showIncognito(newTab = false) else own.showRegular() },
            )

        WebSessionBrowserSheetRoute.MENU ->
            WebSessionMenuSheet(
                isDesktopMode = browserState.isDesktopMode,
                activeDownloadCount = browserState.activeDownloadCount,
                hasPage = browserState.activeSessionId != null && !isBlankPage(browserState.currentUrl),
                canGoIncognito = own.hasEngine && !browserState.incognito,
                incognito = browserState.incognito,
                onLeaveIncognito = onLeaveIncognito,
                onOpenDevTools = onOpenDevTools,
                onIncognito = onIncognito,
                onFind = {
                    onHostStateChange { current ->
                        val tab = current.browserState
                        current.copy(
                            sheetRoute = WebSessionBrowserSheetRoute.NONE,
                            isEditingUrl = false,
                            // Already looking in this page: the search goes on.
                            find = current.find ?: tab.activeSessionId?.let { BrowserFindState(it, tab.currentUrl) },
                        )
                    }
                },
                onShare = {
                    onDismiss()
                    own.share(browserState.currentUrl, browserState.pageTitle)
                },
                onCopyLink = {
                    onDismiss()
                    own.copyLink(browserState.currentUrl)
                },
                onAddToHome = { onHostStateChange { it.copy(sheetRoute = WebSessionBrowserSheetRoute.SHORTCUT) } },
                onOpenSettings = { onHostStateChange { it.copy(sheetRoute = WebSessionBrowserSheetRoute.SETTINGS) } },
                onOpenHistory = {
                    onHostStateChange { current ->
                        current.copy(sheetRoute = WebSessionBrowserSheetRoute.HISTORY)
                    }
                },
                onOpenDownloads = {
                    onHostStateChange { current ->
                        current.copy(sheetRoute = WebSessionBrowserSheetRoute.DOWNLOADS)
                    }
                },
                onOpenBookmarks = {
                    onHostStateChange { current ->
                        current.copy(sheetRoute = WebSessionBrowserSheetRoute.BOOKMARKS)
                    }
                },
                onOpenUserscripts = {
                    onHostStateChange { current ->
                        current.copy(sheetRoute = WebSessionBrowserSheetRoute.USERSCRIPTS)
                    }
                    onOpenUserscripts()
                },
                onOpenExtensions = if (own.hasEngine && !browserState.incognito) {
                    { onHostStateChange { it.copy(sheetRoute = WebSessionBrowserSheetRoute.EXTENSIONS) } }
                } else {
                    null
                },
                userscriptMenuCommands = browserState.userscriptMenuCommands,
                onInvokeUserscriptMenu = { commandId ->
                    onDismiss()
                    onInvokeUserscriptMenu(commandId)
                },
                onToggleDesktopMode = {
                    onDismiss()
                    onToggleDesktopMode()
                },
                onCloseCurrentTab = {
                    onDismiss()
                    onCloseCurrentTab()
                },
                onCloseAllTabs = {
                    onDismiss()
                    onCloseAllTabs()
                }
            )

        WebSessionBrowserSheetRoute.DOWNLOADS ->
            WebSessionDownloadSheet(
                uiState = hostState.downloadUiState,
                onFilterChange = { filter ->
                    onHostStateChange { current ->
                        current.copy(
                            downloadUiState =
                                current.downloadUiState.copy(selectedFilter = filter)
                        )
                    }
                },
                onPauseDownload = onPauseDownload,
                onResumeDownload = onResumeDownload,
                onCancelDownload = onCancelDownload,
                onRetryDownload = onRetryDownload,
                onDeleteDownload = onDeleteDownload,
                onOpenDownloadedFile = onOpenDownloadedFile,
                onOpenDownloadLocation = onOpenDownloadLocation
            )

        WebSessionBrowserSheetRoute.HISTORY ->
            WebSessionHistorySheet(
                sessionHistory = browserState.sessionHistory,
                globalHistory = globalHistory,
                onSelectSessionHistory = { index ->
                    onSelectSessionHistory(index)
                    onDismiss()
                },
                onOpenHistoryUrl = { url ->
                    onOpenUrl(url)
                    onDismiss()
                },
                onClearHistory = onClearHistory,
                onRemoveEntry = { onRemoveHistoryEntry(it.url, it.visitedAt) }
            )

        WebSessionBrowserSheetRoute.BOOKMARKS ->
            WebSessionBookmarkSheet(
                bookmarks = bookmarks,
                onOpenBookmark = { url ->
                    onOpenUrl(url)
                    onDismiss()
                },
                onRemoveBookmark = onRemoveBookmark
            )

        WebSessionBrowserSheetRoute.USERSCRIPTS ->
            WebSessionUserscriptSheet(
                state = userscriptUiState,
                currentPageMenuCommands = browserState.userscriptMenuCommands,
                onInstallFromUrl = onInstallUserscriptFromUrl,
                onImportLocal = onImportUserscript,
                onConfirmInstall = onConfirmUserscriptInstall,
                onCancelInstall = onCancelUserscriptInstall,
                onSetScriptEnabled = onSetUserscriptEnabled,
                onDeleteScript = onDeleteUserscript,
                onCheckUpdate = onCheckUserscriptUpdate,
                onInvokeMenuCommand = onInvokeUserscriptMenu
            )

        WebSessionBrowserSheetRoute.SHORTCUT ->
            WebSessionShortcutSheet(browserState.currentUrl, browserState.pageTitle, onDone = onDismiss)

        WebSessionBrowserSheetRoute.EXTENSIONS ->
            WebSessionExtensionsSheet(own, browserState.incognito, onOpenRegularTab)

        WebSessionBrowserSheetRoute.LEAVE_INCOGNITO -> {
            // The last private tab may close by itself meanwhile: nothing is left to ask.
            LaunchedEffect(browserState.incognito) { if (!browserState.incognito) onDismiss() }
            WebSessionLeaveIncognitoSheet(
                onLeave = onCloseIncognito,
                onKeep = {
                    onDismiss()
                    own.showRegular()
                },
            )
        }

        WebSessionBrowserSheetRoute.SITE_INFO ->
            browserState.activeSessionId?.let {
                WebSessionSiteInfoSheet(it, browserState.currentUrl, browserState.hasSslError, own)
            }

        // The settings show over the whole window instead.
        WebSessionBrowserSheetRoute.SETTINGS,
        WebSessionBrowserSheetRoute.SETTINGS_SEARCH,
        WebSessionBrowserSheetRoute.SETTINGS_CLEAR,
        WebSessionBrowserSheetRoute.SETTINGS_SITES,
        WebSessionBrowserSheetRoute.SETTINGS_SCRIPTS,
        WebSessionBrowserSheetRoute.SETTINGS_EXTENSIONS,
        WebSessionBrowserSheetRoute.NONE -> Unit
    }
}

/**
 * A site's camera, microphone or location question, floating over the top of the page so the page
 * keeps its size and stays usable. "Later" shrinks it to a chip while the user looks at the site.
 * The site is shown whole on its own line (a long name wraps, its end stays visible), and the
 * buttons wrap on a narrow screen or with large text.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun SitePermissionBar(
    state: WebSessionSitePermissionState,
    onAction: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val separator = stringResource(R.string.web_session_site_permission_separator)
    val kindNames = state.kinds.map { sitePermissionName(it) }.joinToString(separator)
    // The address without its scheme reads as the site's name; a non-https one keeps it, as a warning.
    val site = state.origin?.let { if (it.startsWith("https://")) it.removePrefix("https://") else it }
        ?: stringResource(R.string.web_session_site_permission_this_page)
    val icon = when (state.kinds.firstOrNull()) {
        "microphone" -> Icons.Outlined.Mic
        "location" -> Icons.Outlined.LocationOn
        else -> Icons.Outlined.Videocam
    }
    val colors = MaterialTheme.colorScheme
    if (state.collapsed) {
        Surface(
            onClick = { onAction("expand") },
            modifier = modifier.padding(top = 10.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            shape = CircleShape,
            color = colors.secondaryContainer,
            contentColor = colors.onSecondaryContainer,
            shadowElevation = 4.dp,
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text(
                    stringResource(R.string.web_session_site_permission_chip, kindNames),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        return
    }
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        shadowElevation = 6.dp,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 6.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.padding(top = 10.dp).size(22.dp),
                )
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f).padding(top = 8.dp)) {
                    // A very long name scrolls inside its own space: what the site asks for and
                    // the buttons below always stay in view.
                    Text(
                        site,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.heightIn(max = 60.dp)
                            .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                    )
                    Text(
                        stringResource(R.string.web_session_site_permission_bar_message, kindNames),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { onAction("later") }) {
                    Text(stringResource(R.string.web_session_site_permission_later))
                }
            }
            androidx.compose.foundation.layout.FlowRow(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TextButton(onClick = { onAction("block") }) {
                    Text(stringResource(R.string.web_session_site_permission_block))
                }
                TextButton(onClick = { onAction("once") }) {
                    Text(stringResource(R.string.web_session_site_permission_once))
                }
                androidx.compose.material3.FilledTonalButton(onClick = { onAction("always") }) {
                    Text(stringResource(R.string.web_session_site_permission_always))
                }
            }
        }
    }
}

@Composable
private fun ExternalOpenPromptBar(
    title: String,
    target: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = target,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onCancel) {
                    Text(text = stringResource(R.string.web_session_external_open_cancel))
                }
                TextButton(onClick = onConfirm) {
                    Text(text = stringResource(R.string.web_session_external_open_allow_once))
                }
            }
        }
    }
}

@Composable
private fun BrowserDownloadSummaryBar(
    activeCount: Int,
    overallProgress: Float?,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onClick)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.web_session_downloads_active_bar, activeCount),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text =
                    overallProgress?.let { progress ->
                        "${(progress * 100f).toInt()}%"
                    } ?: stringResource(R.string.web_session_downloads_active_unknown),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

private val URI_SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):(.*)$", RegexOption.DOT_MATCHES_ALL)

/** Schemes written without "//" that still name something to open, never words to search for. */
private val OPAQUE_SCHEMES = setOf("about", "blob", "data", "javascript", "mailto", "tel", "sms", "geo", "market", "intent")

private enum class TypedTarget { SEARCH, AS_IS, WEB_HOST }

/** A bare host such as "example.com", "localhost", "192.168.1.1" or "[::1]", optionally with a port and path. */
private fun isBareHost(text: String): Boolean {
    if (text.any { it.isWhitespace() }) return false
    val hostPort = text.substringBefore('/').substringBefore('?').substringBefore('#')
    if (hostPort.startsWith("[")) {
        val end = hostPort.indexOf(']')
        if (end < 2) return false
        val inside = hostPort.substring(1, end)
        val after = hostPort.substring(end + 1)
        return ':' in inside && inside.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' } &&
            (after.isEmpty() || (after.length > 1 && after[0] == ':' && after.drop(1).all(Char::isDigit)))
    }
    // "example.com." names the same site; its last dot is not an empty label.
    val host = hostPort.substringBefore(':').removeSuffix(".")
    val port = hostPort.substringAfter(':', "")
    if (port.isNotEmpty() && !port.all(Char::isDigit)) return false
    val labels = host.split('.')
    return host.equals("localhost", ignoreCase = true) ||
        (labels.size > 1 && labels.all { label -> label.isNotEmpty() && label.all { it.isLetterOrDigit() || it == '-' } })
}

private fun typedTarget(trimmed: String): TypedTarget {
    if (trimmed.isEmpty()) return TypedTarget.SEARCH
    URI_SCHEME.matchEntire(trimmed)?.let { match ->
        val scheme = match.groupValues[1].lowercase(Locale.ROOT)
        val rest = match.groupValues[2]
        return when {
            // A web address needs a host; anything else after "http(s):" is searched for.
            scheme == "http" || scheme == "https" ->
                Uri.parse(trimmed).host.let { host ->
                    if (host.isNullOrBlank() || host.any { it.isWhitespace() }) TypedTarget.SEARCH else TypedTarget.AS_IS
                }
            rest.startsWith("//") -> if (rest.length > 2) TypedTarget.AS_IS else TypedTarget.SEARCH
            scheme in OPAQUE_SCHEMES -> if (rest.isNotEmpty()) TypedTarget.AS_IS else TypedTarget.SEARCH
            // "example.com:8080/path" reads as a scheme too.
            isBareHost(trimmed) -> TypedTarget.WEB_HOST
            else -> TypedTarget.SEARCH
        }
    }
    return if (isBareHost(trimmed)) TypedTarget.WEB_HOST else TypedTarget.SEARCH
}

/** Whether text typed in the address bar is something to open; otherwise it is searched for. */
internal fun navigationTargetIsAddress(raw: String): Boolean = typedTarget(raw.trim()) != TypedTarget.SEARCH

internal fun normalizeNavigationUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) {
        return "about:blank"
    }
    return when (typedTarget(trimmed)) {
        TypedTarget.AS_IS -> trimmed
        TypedTarget.WEB_HOST -> "https://$trimmed"
        TypedTarget.SEARCH -> BrowserSettingsStore.current.searchAddress(trimmed)
    }
}

private fun normalizeLookupUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) {
        return null
    }

    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.startsWith("about:") || lower.startsWith("blob:") || lower.startsWith("data:")) {
        return null
    }
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
        return null
    }

    return runCatching {
        val uri = Uri.parse(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val portPart =
            when {
                uri.port < 0 -> ""
                scheme == "http" && uri.port == 80 -> ""
                scheme == "https" && uri.port == 443 -> ""
                else -> ":${uri.port}"
            }
        val path = uri.encodedPath?.ifBlank { "/" } ?: "/"
        buildString {
            append(scheme)
            append("://")
            append(host)
            append(portPart)
            append(path)
            uri.encodedQuery?.takeIf { it.isNotBlank() }?.let {
                append('?')
                append(it)
            }
        }
    }.getOrElse { trimmed }
}

/**
 * A desktop tab is a landscape picture fitted into the phone, with blank bands above and below. Two
 * fingers zoom that whole picture (as the watch screen does), so it grows over the bands; the page's
 * own size never changes. Once zoomed, a one-finger drag moves the picture while it can still move
 * that way, and otherwise goes to the page (scrolling it); within one drag it passes between the two
 * as the picture reaches an edge or can move again. A tab that takes the view's size zooms itself,
 * and every touch then goes straight to the page.
 */
private fun Modifier.desktopPictureZoom(webViewHost: WebSessionWebViewHost): Modifier =
    pointerInput(webViewHost) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!webViewHost.zoomsAsPicture) return@awaitEachGesture
            // Undecided until a second finger lands or one finger passes the touch slop.
            var picture = false
            var page = false
            // The page's own touch, begun here when the picture handed it the drag (0: none).
            var handedDown = 0L
            // Where that touch began, and the farthest it has gone on the page (CSS pixels).
            var handedStart = androidx.compose.ui.geometry.Offset.Zero
            var handedFar = 0f
            // Where the finger was when the picture reached its edge in this drag (null: not at an edge).
            var edgeStart: androidx.compose.ui.geometry.Offset? = null
            var finger = androidx.compose.ui.geometry.Offset.Zero
            var drag = androidx.compose.ui.geometry.Offset.Zero
            val slop = viewConfiguration.touchSlop
            // Well past the page's own tap slop, so a handed touch is always a drag to it.
            val pageDrag = 24f
            fun reach(): Float = (finger - handedStart).let { webViewHost.pageDistance(it.x, it.y) }
            fun endHanded(action: Int) {
                // A lift that never went a drag's length on the page could read as a tap: cancelled instead.
                val end = if (action == android.view.MotionEvent.ACTION_UP && maxOf(handedFar, reach()) < pageDrag) {
                    android.view.MotionEvent.ACTION_CANCEL
                } else action
                if (handedDown != 0L) webViewHost.touchPage(end, handedDown, finger.x, finger.y)
                handedDown = 0L
            }
            try { do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                // Compose ends a gesture it cancels with every finger up and already consumed: the
                // page's handed touch is cancelled then, never lifted (a lift could read as a tap).
                if (event.changes.none { it.pressed } && event.changes.all { it.isConsumed }) {
                    endHanded(android.view.MotionEvent.ACTION_CANCEL)
                    break
                }
                val fingers = event.changes.count { it.pressed }
                event.changes.firstOrNull { it.pressed }?.let { finger = it.position }
                // Two fingers always zoom the picture; the page gets a cancel for the first one.
                if (fingers >= 2) {
                    endHanded(android.view.MotionEvent.ACTION_CANCEL)
                    edgeStart = null
                    picture = true
                    page = false
                }
                if (fingers == 1 && webViewHost.isUserZoomed) {
                    drag += event.calculatePan()
                    if (!picture && !page && drag.getDistance() > slop) {
                        if (webViewHost.canMoveUserView(drag.x, drag.y)) picture = true else page = true
                        drag = androidx.compose.ui.geometry.Offset.Zero
                    } else if ((picture || page) && drag.getDistance() > slop / 2) {
                        // Mid-drag the picture moves while it can, and the page scrolls once it is at its edge.
                        val movable = webViewHost.canMoveUserView(drag.x, drag.y)
                        if (picture && !movable) {
                            // The drag the picture could not take, from where it reached the edge.
                            if (edgeStart == null) edgeStart = finger - drag
                        } else if (picture) {
                            edgeStart = null
                        } else if (page && movable) {
                            // A page touch of its own is cancelled here; one from the finger, by consuming it.
                            endHanded(android.view.MotionEvent.ACTION_CANCEL)
                            page = false
                            picture = true
                        }
                        drag = androidx.compose.ui.geometry.Offset.Zero
                    }
                }
                // Once the finger went a drag's length on the page past the edge, the page gets that very
                // drag, from where it began: it sees a drag from its first move, never a tap or a long press.
                val edge = edgeStart
                val start = edge?.let {
                    androidx.compose.ui.geometry.Offset(it.x.coerceIn(0f, size.width - 1f), it.y.coerceIn(0f, size.height - 1f))
                }
                if (picture && fingers == 1 && start != null &&
                    (finger - start).let { webViewHost.pageDistance(it.x, it.y) } >= pageDrag
                ) {
                    val down = android.os.SystemClock.uptimeMillis()
                    edgeStart = null
                    // Handed only when the page took the touch (it may miss the page).
                    if (webViewHost.touchPage(android.view.MotionEvent.ACTION_DOWN, down, start.x, start.y)) {
                        picture = false
                        page = true
                        handedDown = down
                        handedStart = start
                        handedFar = 0f
                    }
                }
                if (picture) {
                    val zoom = if (fingers >= 2) event.calculateZoom() else 1f
                    val pan = event.calculatePan()
                    val centroid = event.calculateCentroid(useCurrent = false)
                    if (centroid != androidx.compose.ui.geometry.Offset.Unspecified &&
                        centroid.x.isFinite() && centroid.y.isFinite() && (zoom != 1f || pan.x != 0f || pan.y != 0f)
                    ) {
                        webViewHost.transformUserView(centroid.x, centroid.y, zoom, pan.x, pan.y)
                    }
                    event.changes.forEach { it.consume() }
                } else if (handedDown != 0L) {
                    webViewHost.touchPage(android.view.MotionEvent.ACTION_MOVE, handedDown, finger.x, finger.y)
                    handedFar = maxOf(handedFar, reach())
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })
                endHanded(android.view.MotionEvent.ACTION_UP)
            } finally {
                // A gesture cut short (the screen left) leaves the page no touch half done.
                endHanded(android.view.MotionEvent.ACTION_CANCEL)
            }
        }
    }
