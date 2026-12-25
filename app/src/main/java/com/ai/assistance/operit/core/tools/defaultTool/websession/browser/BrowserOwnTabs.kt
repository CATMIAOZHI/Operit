package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.webkit.WebView
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * What only the user's own browser window has: private tabs, the browser settings, finding text in
 * the page. Pages an Orbit task works on take no part in any of it.
 */

private const val OWN_TABS_TAG = "BrowserOwnTabs"

internal val BrowserToolSession.isIncognito: Boolean get() = profileName == BrowserProfiles.INCOGNITO

/**
 * A sign-in page runs no userscripts: they could read the password typed there. Private tabs run
 * none either: a script may keep or send what it sees.
 */
internal val BrowserToolSession.runsUserscripts: Boolean
    get() = !isIncognito && !BrowserSignInCatch.isSignInTab(id)

/** The history lists the user's own browsing: pages an Orbit task opens and private tabs stay out of it. */
internal val BrowserToolSession.keepsHistory: Boolean get() = browserTaskId == null && !isIncognito

/** The login set the user's window has besides private tabs: the one it shows, or showed before them. */
internal fun regularOwnProfile(): String =
    ownWindowProfile()?.takeIf { it != BrowserProfiles.INCOGNITO } ?: StandardBrowserSessionTools.regularOwnProfile

/**
 * Zooms the page's whole layout as Chrome's page zoom does. The engine's own zoom is kept per site
 * and login set, so it would reach the pages Orbit works on too; this one stays in the tab.
 */
private fun zoomScript(percent: Int): String {
    val rule = if (percent == 100) "" else ":root{zoom:${percent / 100.0} !important}"
    return """
        (function () {
            if (window.top !== window) return;
            var sheet = window.__orbitZoom;
            if (!sheet) {
                if (!'$rule') return;
                sheet = new CSSStyleSheet();
                Object.defineProperty(window, '__orbitZoom', { value: sheet });
            }
            sheet.replaceSync('$rule');
            if (document.adoptedStyleSheets.indexOf(sheet) < 0) {
                document.adoptedStyleSheets = Array.from(document.adoptedStyleSheets).concat(sheet);
            }
        })();
    """.trimIndent()
}

/** Shows [session]'s pages as the browser settings say; only the user's own tabs follow them. Main thread. */
internal fun StandardBrowserSessionTools.applyOwnLookOnMain(session: BrowserToolSession) {
    if (session.browserTaskId != null) return
    val app = context.applicationContext
    val systemDark =
        app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val settings = BrowserSettingsStore.flow(app).value
    if (settings.blockAds) BrowserAdBlock.ensure(app)
    val look = settings.look(systemDark).let {
        // A sign-in page only works whole.
        if (BrowserSignInCatch.isSignInTab(session.id)) it.copy(javaScript = true, blockAds = false) else it
    }
    runCatching {
        session.page.applyLook(look)
        if (session.zoomPercent != look.zoomPercent) {
            session.zoomPercent = look.zoomPercent
            session.zoomScript?.remove()
            val script = zoomScript(look.zoomPercent)
            session.zoomScript = if (look.zoomPercent == 100) null else session.page.addDocumentStartScript(script)
            session.page.evaluateJavascript(script, null)
        }
    }.onFailure { AppLogger.w(OWN_TABS_TAG, "The browser settings did not reach a tab: ${it.message}") }
}

/** A WebView that cannot run scripts at a document's start gets the zoom once each page is there. */
internal fun zoomLoadedPage(session: BrowserToolSession) {
    if (session.zoomPercent != 100 && session.zoomScript == null) {
        session.page.evaluateJavascript(zoomScript(session.zoomPercent), null)
    }
}

/** Opens one more private tab. The engine may refuse, its proxy included; the tabs then stay as they are. */
internal fun StandardBrowserSessionTools.openIncognitoTabOnMain(appContext: Context) {
    try {
        BrowserProfiles.withScope(BrowserProfiles.INCOGNITO) { BrowserTaskScope.withScope(null) {
            val tab = createSessionTabOnMain(appContext, initialUrl = "about:blank")
            ensureSessionAttachedOnMain(tab.id, explicit = true)
        } }
    } catch (e: Exception) {
        AppLogger.e(OWN_TABS_TAG, "A private tab could not open", e)
        showToast(context.getString(R.string.web_session_incognito_failed))
    }
}

/** Brings the user's window to the tabs of [profile]: the one last in front, or a new tab page. Main thread. */
internal fun StandardBrowserSessionTools.showOwnTabsOnMain(
    appContext: Context,
    profile: String,
    startEditing: Boolean = false,
) {
    val own = { id: String? -> id?.let(::sessionById)?.takeIf { it.isOwnTabOf(profile) } }
    // The tab last shown first; a page of the same logins put in front meanwhile was never seen.
    val tab = own(StandardBrowserSessionTools.lastOwnByProfile[profile])
        ?: own(StandardBrowserSessionTools.activeSessionId)
        ?: BrowserProfiles.withScope(null) { BrowserTaskScope.withScope(null) { orderedSessionIds() } }
            .firstNotNullOfOrNull { own(it) }
    if (tab == null) {
        // Its tabs all closed meanwhile: open the new tab page on the same logins.
        BrowserEngines.current?.warmLibrary(appContext)
        openPendingBlankOwnOnMain(appContext, profile, startEditing = startEditing)
        return
    }
    StandardBrowserSessionTools.clearPendingOwnOnMain()
    if (StandardBrowserSessionTools.activeSessionId != tab.id) ensureSessionAttachedOnMain(tab.id, explicit = true)
    setExpandedOnMain(true)
}

/** Opens [url] in a new one of the user's lasting tabs, also from the private window. Main thread. */
internal fun StandardBrowserSessionTools.openRegularTabOnMain(appContext: Context, url: String) {
    val profile = regularOwnProfile()
    StandardBrowserSessionTools.clearPendingOwnOnMain()
    try {
        BrowserProfiles.withScope(profile) { BrowserTaskScope.withScope(null) {
            val tab = createSessionTabOnMain(appContext, initialUrl = url)
            ensureSessionAttachedOnMain(tab.id, explicit = true)
        } }
    } catch (e: Exception) {
        AppLogger.e(OWN_TABS_TAG, "A tab could not open", e)
        e.message?.takeIf { it.isNotBlank() }?.let(::showToast)
        showOwnTabsOnMain(appContext, profile)
    }
}

/** Which data to delete; see [BrowserOwnActions.clearData]. */
internal data class BrowserClearRequest(
    val history: Boolean,
    val siteData: Boolean,
    val cache: Boolean,
    val permissions: Boolean,
)

/** What a site may use, as the user answered: origin, kind, allowed. */
internal typealias BrowserSiteAnswer = Triple<String, String, Boolean>

/** The browser menu's and settings' actions on the user's own window. Main thread; so are the answers. */
internal interface BrowserOwnActions {
    /** The built-in engine; without it (the phone's WebView) some settings do nothing and are not shown. */
    val hasEngine: Boolean
    val engineVersion: String
    /** An Orbit signs in with the same logins this window shows, so clearing them signs it out too. */
    val orbitUsesLogins: Boolean

    /** Shows the private tabs; [newTab] opens one more. */
    fun showIncognito(newTab: Boolean)
    fun showRegular()

    /** Closes the private tabs, which clears what they kept, and shows the others. Nothing once those show already. */
    fun closeIncognito()

    /** Reads the page in front for the developer tools and the site's information. */
    val inspector: BrowserInspector
    fun share(url: String, title: String)
    fun copyLink(url: String)

    /** Starts looking for [text] in the page in front; an empty one only takes the marks away. */
    fun find(text: String)
    fun findNext(forward: Boolean)
    fun stopFinding()

    /** Gives every own tab the current settings. */
    fun applySettings()

    /*
     * The rest is about the user's lasting tabs, also from the private window: private tabs keep
     * nothing to list, and clear themselves.
     */
    /** Null when it could not be read. */
    fun listSiteData(onDone: (List<BrowserSiteData>?) -> Unit)
    fun clearSiteData(site: String, onDone: (Boolean) -> Unit)
    suspend fun siteAnswers(): List<BrowserSiteAnswer>
    fun forgetSiteAnswer(origin: String, kind: String)
    fun clearData(request: BrowserClearRequest, onDone: (Boolean) -> Unit)

    /** The login set [BrowserExtensions] are installed for. */
    val extensionProfile: String
    /** Lets the user choose an extension's file; [onPicked] gets the path of a copy. */
    fun pickExtensionFile(onPicked: (String) -> Unit)
    fun openRegularTab(url: String)
}

internal fun StandardBrowserSessionTools.createBrowserOwnActions(appContext: Context): BrowserOwnActions =
    object : BrowserOwnActions {
        override val hasEngine: Boolean get() = BrowserEngines.current != null
        override val engineVersion: String get() = StandardBrowserSessionTools.chromeFullVersion
        override val inspector = BrowserInspector(appContext)
        override val orbitUsesLogins: Boolean get() = regularOwnProfile() != BrowserProfiles.MAIN

        override fun showIncognito(newTab: Boolean) {
            if (!hasEngine) return
            runOnMainSync<Unit> {
                val shown = ownWindowProfile() ?: return@runOnMainSync
                if (shown != BrowserProfiles.INCOGNITO) StandardBrowserSessionTools.regularOwnProfile = shown
                val any = StandardBrowserSessionTools.sessions.values.any { it.isIncognito }
                if (!newTab || !any) {
                    // The private new tab page already shows.
                    if (shown == BrowserProfiles.INCOGNITO && !any) return@runOnMainSync
                    showOwnTabsOnMain(appContext, BrowserProfiles.INCOGNITO)
                    return@runOnMainSync
                }
                StandardBrowserSessionTools.clearPendingOwnOnMain()
                openIncognitoTabOnMain(appContext)
            }
        }

        override fun showRegular() {
            runOnMainSync<Unit> {
                if (ownWindowProfile() == BrowserProfiles.INCOGNITO) showOwnTabsOnMain(appContext, regularOwnProfile())
            }
        }

        override fun closeIncognito() {
            runOnMainSync<Unit> {
                if (ownWindowProfile() != BrowserProfiles.INCOGNITO) return@runOnMainSync
                val ids = StandardBrowserSessionTools.sessions.values.filter { it.isOwnTabOf(BrowserProfiles.INCOGNITO) }.map { it.id }
                if (ids.isEmpty()) showOwnTabsOnMain(appContext, regularOwnProfile()) else ids.forEach { closeSession(it) }
            }
        }

        override fun share(url: String, title: String) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, url)
                .putExtra(Intent.EXTRA_SUBJECT, title)
            launchBrowserExternalIntent(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        override fun copyLink(url: String) {
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("url", url))
            showToast(context.getString(R.string.web_session_link_copied))
        }

        private fun inFront(): BrowserToolSession? = getActiveSessionOnMain()?.takeIf { it.browserTaskId == null }

        override fun find(text: String) {
            val session = inFront() ?: return
            var atFirst = false
            session.page.onFind = { current, total ->
                // An answer that comes after the search ended or changed is dropped.
                val wanted = StandardBrowserSessionTools.browserHost?.showFindResult(session.id, text, current, total) == true
                // The engine only marks the matches of a new search; go to the first one, as Chrome does.
                if (wanted && total > 0 && current == 0 && !atFirst) {
                    atFirst = true
                    session.page.find(text, forward = true, next = true)
                }
            }
            if (text.isEmpty()) session.page.stopFinding() else session.page.find(text, forward = true, next = false)
        }

        override fun findNext(forward: Boolean) {
            val text = StandardBrowserSessionTools.browserHost?.findQuery()?.takeIf { it.isNotEmpty() } ?: return
            inFront()?.page?.find(text, forward, next = true)
        }

        override fun stopFinding() {
            inFront()?.page?.stopFinding()
        }

        override fun applySettings() {
            StandardBrowserSessionTools.sessions.values.forEach { applyOwnLookOnMain(it) }
        }

        override fun listSiteData(onDone: (List<BrowserSiteData>?) -> Unit) {
            val engine = BrowserEngines.current ?: return onDone(emptyList())
            runCatching { engine.listSiteData(regularOwnProfile(), onDone) }.onFailure {
                AppLogger.w(OWN_TABS_TAG, "The sites' data could not be listed: ${it.message}")
                onDone(null)
            }
        }

        override fun clearSiteData(site: String, onDone: (Boolean) -> Unit) {
            val engine = BrowserEngines.current ?: return onDone(false)
            runCatching { engine.clearSiteData(regularOwnProfile(), site) { onDone(true) } }.onFailure {
                AppLogger.w(OWN_TABS_TAG, "A site's data could not be deleted: ${it.message}")
                onDone(false)
            }
        }

        override suspend fun siteAnswers(): List<BrowserSiteAnswer> {
            val profile = regularOwnProfile()
            return withContext(Dispatchers.IO) { BrowserSitePermissions.list(appContext, profile) }
        }

        override fun forgetSiteAnswer(origin: String, kind: String) =
            BrowserSitePermissions.set(appContext, regularOwnProfile(), origin, kind, null)

        override fun clearData(request: BrowserClearRequest, onDone: (Boolean) -> Unit) {
            val profile = regularOwnProfile()
            var left = 1
            var ok = true
            // Each part answers on the main thread; the last one tells the page.
            fun done(worked: Boolean) {
                ok = ok && worked
                if (--left == 0) onDone(ok)
            }
            if (request.permissions) BrowserSitePermissions.clearProfile(appContext, profile)
            if (request.history) {
                left++
                ioScope.launch {
                    val worked = runCatching { historyStore.clearHistory() }.isSuccess
                    StandardBrowserSessionTools.mainHandler.post { done(worked) }
                }
            }
            if (request.siteData) {
                left++
                BrowserProfiles.clearLogins(profile, ::done)
            }
            if (request.cache) {
                left++
                runCatching {
                    val engine = BrowserEngines.current
                    if (engine != null) {
                        engine.clearCache(appContext, profile) { done(true) }
                    } else {
                        // Every WebView shares one cache.
                        val page = WebView(appContext)
                        try { page.clearCache(true) } finally { page.destroy() }
                        done(true)
                    }
                }.onFailure {
                    AppLogger.w(OWN_TABS_TAG, "The cache could not be emptied: ${it.message}")
                    done(false)
                }
            }
            done(true)
        }

        override val extensionProfile: String get() = regularOwnProfile()

        override fun pickExtensionFile(onPicked: (String) -> Unit) {
            // Phones know no type for .crx, and a narrower filter would grey these files out.
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            PageFilePickerCoordinator.open(
                appContext, pick, BrowserExtensions.MAX_PACKAGE_BYTES, R.string.web_session_extensions_too_large,
            ) { files ->
                files?.firstOrNull()?.let(onPicked)
                files != null
            } ?: showToast(context.getString(R.string.web_session_file_picker_unavailable))
        }

        override fun openRegularTab(url: String) {
            runOnMainSync<Unit> { openRegularTabOnMain(appContext, url) }
        }
    }
