package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.json.JSONArray

/**
 * The browser engine the browser build carries. The usual build has none, and every tab runs on
 * the system WebView. Called on the main thread unless a method says otherwise.
 */
internal interface BrowserEngine {
    /** Chrome's full version of the engine, for the user agent and its client hints. */
    val chromeFullVersion: String

    /** Whether the engine has already been initialized in this process. Any thread. */
    val isStarted: Boolean get() = true

    /**
     * Warms the engine's native library into the OS page cache on a background thread at most
     * once per process, without initializing the engine or allocating its memory. Safe to call
     * from any thread.
     */
    fun warmLibrary(context: Context) {}

    /**
     * A new tab with [profileName]'s logins that has not loaded anything yet. Throws when the
     * engine cannot start; the caller then opens the tab on the WebView.
     * A [desktop] tab is drawn at 1080p (see [DESKTOP_RASTER_SCALE]) instead of the screen's density.
     */
    fun createPage(context: Context, profileName: String, desktop: Boolean): EngineBrowserPage

    /** The Cookie header for [url] in [profileName]; null on the main thread, which it would block. Any thread. */
    fun cookieFor(profileName: String, url: String): String?

    /**
     * Stores Set-Cookie lines for [url] in [profileName]; true when the engine took every one.
     * Waits for it, so not on the main thread (false there). Any other thread.
     */
    fun setCookies(profileName: String, url: String, setCookies: List<String>): Boolean

    /** Signs [profileName] out of every site: its cookies and site storage. [onDone] gets whether it worked. */
    fun clearLogins(profileName: String, onDone: (Boolean) -> Unit)

    /** What each site keeps in [profileName]: its storage and cookies. */
    fun listSiteData(profileName: String, onDone: (List<BrowserSiteData>) -> Unit)

    /** Deletes what [site] (as [listSiteData] names it) keeps in [profileName], its sign-in included. */
    fun clearSiteData(profileName: String, site: String, onDone: () -> Unit)

    /** Empties [profileName]'s cache of page files; sign-ins stay. */
    fun clearCache(context: Context, profileName: String, onDone: () -> Unit)

    /** Takes the ad rules in [file]; how many it understood. Off the main thread. */
    fun loadAdBlockRules(file: java.io.File): Int

    /** Deletes [profileName]'s data now, or at the next start when the engine still holds it. */
    fun deleteProfile(profileName: String)

    /** The extensions installed for [profileName]'s tabs, the ones switched off too. */
    fun listExtensions(profileName: String): List<BrowserEngineExtension>

    /** Whether an extension may have a background script or pages of its own; without them it only changes websites. Any thread. */
    val loadsExtensionPages: Boolean get() = true

    /**
     * Installs the unpacked extension in [dir], or puts it in the place of the one with its ID.
     * The engine runs it from [dir] at every start, so the folder stays. [onDone] gets its ID, or
     * null and the engine's reason, on the main thread.
     */
    fun loadExtension(profileName: String, dir: java.io.File, onDone: (id: String?, error: String?) -> Unit)

    /** Switches an extension on or off, its data kept; false when [profileName] has none with [id]. */
    fun setExtensionEnabled(profileName: String, id: String, enabled: Boolean): Boolean

    /** Removes an extension and what it stored, but not its folder; false when it could not be. */
    fun removeExtension(profileName: String, id: String): Boolean
}

/** An extension as the engine knows it; it runs from [dir]. */
internal data class BrowserEngineExtension(
    val id: String,
    val name: String,
    val version: String,
    val enabled: Boolean,
    val dir: java.io.File,
)

/** What one site keeps in a login set. */
internal data class BrowserSiteData(val site: String, val storageBytes: Long, val cookies: Long)

internal object BrowserEngines {
    /** The engine built into this version, or null when tabs use the system WebView. */
    val current: BrowserEngine? by lazy { runCatching { builtInBrowserEngine() }.getOrNull() }
}

/**
 * Device pixels per CSS pixel of a desktop tab on the engine: its 1280×720 page is drawn at
 * 1920×1080, about twice what a phone shows of it, instead of at the screen's density (4480×2520
 * at 3.5), whose every frame the page view copies and uploads on the main thread. Pinching past
 * about 1.8× softens the text. Never more than the screen's density.
 */
internal const val DESKTOP_RASTER_SCALE = 1.5f

/** Device pixels per CSS pixel [page] is laid out at: its own for an engine tab, the screen's for a WebView. */
internal fun layoutScaleOf(page: BrowserPage?, density: Float): Float =
    (page as? EngineBrowserPage)?.scale?.takeIf { it.isFinite() && it > 0f } ?: density

/** A tab on the built-in engine. Its session listens through [events]. */
internal interface EngineBrowserPage : BrowserPage {
    var events: BrowserPageEvents?
    val devTools: BrowserDevTools
    /** Temporarily lets the native compositor draw even if the page is paused. Main thread. */
    fun beginScreenshot()
    fun endScreenshot()
    /** Pins the app's frame for a screenshot. The latch opens when the view can be drawn. Main thread. */
    fun beginFrameCapture(): java.util.concurrent.CountDownLatch
    fun endFrameCapture()
    /** An ancestor's alpha changed without a window/visibility callback. Main thread. */
    fun refreshFrameVisibility()
    /**
     * Whether the page was told it is in the background while nobody looks at it (see
     * [setBackgroundRest]). Read from any thread.
     */
    val backgroundRest: Boolean
    /**
     * Tells the page it is in the background (true) or wakes it (false), as Chromium does with a
     * tab left behind: its timers slow down and, idle a while, it may freeze. Its media is left
     * alone. [onResume] wakes it too. Main thread.
     */
    fun setBackgroundRest(rest: Boolean)
    /** The page plays media, records from the microphone or camera, or writes a download of its own. Main thread. */
    val keepsRunning: Boolean
    /** An engine popup is drawn separately from DevTools' page surface. */
    val hasPopupOverlay: Boolean

    /** Whether requests go to [BrowserPageEvents.interceptRequest]; on only while the tab has request rules. */
    var interceptsRequests: Boolean
}

/** The engine's DevTools protocol, in process. Main thread. */
internal interface BrowserDevTools {
    /**
     * Runs [method]; [onResult] gets, on the main thread, whether it worked and its result or error
     * as JSON. The returned function drops the call if it is still waiting to be sent (the caller
     * gave up on it); a call already sent runs to its end.
     */
    fun execute(method: String, paramsJson: String, onResult: ((Boolean, String) -> Unit)?): () -> Unit

    /** Every event of the domains that were enabled, as method and JSON parameters, on the main thread. */
    var eventListener: ((String, String) -> Unit)?

    /** Asks the engine to draw again: a capture waits for the next frame. */
    fun requestFrame()
}

/**
 * The page's own long-press menu (cut, copy, paste) while it shows: the back key closes it before
 * anything else, as it would close a WebView's. Main thread.
 */
internal object BrowserPageMenus {
    var open: android.widget.PopupWindow? = null
        set(value) {
            if (field === value) return
            field = value
            onChanged?.invoke()
        }

    /** Told when a menu shows or goes; the browser window then decides again who takes back. */
    var onChanged: (() -> Unit)? = null

    /** Closes the menu if one shows; true when it did. */
    fun dismissOpen(): Boolean {
        val menu = open ?: return false
        open = null
        runCatching { menu.dismiss() }
        return true
    }
}

/**
 * What an engine tab reports to its session; the WebView's clients report the same things to the
 * same handlers. Main thread.
 */
internal interface BrowserPageEvents {
    fun onPageStarted(url: String)
    /** The address changed: a new document, or the page's own history. */
    fun onUrlChanged(url: String)
    fun onPageFinished(url: String)
    fun onTitleChanged(title: String)
    /**
     * A navigation the page starts; true cancels it (for example to open another app). A frame's
     * ([mainFrame] false) comes here only for a link to another app, never for its web content.
     */
    fun shouldOverrideNavigation(url: String, mainFrame: Boolean = true): Boolean
    fun onSslError(url: String, reason: String)
    fun onRenderProcessGone(crashed: Boolean)
    fun onConsoleMessage(level: String, message: String, sourceId: String?, lineNumber: Int?)
    /** alert, confirm or prompt; [answer] takes OK or Cancel and the prompt's text. */
    fun onJsDialog(type: String, message: String, defaultValue: String?, url: String?, answer: (Boolean, String?) -> Unit)
    /** A file input asks for files; [answer] takes the chosen ones, or null for none. */
    fun onFileChooser(acceptTypes: List<String>, multiple: Boolean, answer: (Array<Uri>?) -> Unit)
    /** When an AI call last reached this tab ([System.nanoTime]); a touch must be newer to be the user's. */
    fun lastAiReachedNanos(): Long = Long.MIN_VALUE
    /**
     * [kinds] are site-permission kinds ("camera", "microphone", "location", ...); [answer] grants
     * all of them or none. [request] is the engine's own request, named again if the page withdraws it.
     */
    fun onPermissionRequest(request: Any, origin: String, kinds: Set<String>, answer: (Boolean) -> Unit)
    /** The page withdrew [request] before its answer (its frame went away, or it canceled). */
    fun onPermissionRequestCanceled(request: Any)
    /** The page opened a window; false refuses it. */
    fun onCreateWindow(popup: EngineBrowserPage, url: String): Boolean
    /** A window from [onCreateWindow] closed itself. */
    fun onCloseWindow(popup: EngineBrowserPage)
    fun onDownload(url: String, mimeType: String?, suggestedName: String?, contentLength: Long)
    /** Whether [onEngineDownload] takes downloads; if not, every download goes to [onDownload] at once. */
    val takesEngineDownloads: Boolean get() = false
    /**
     * A download only the engine can fetch ([EngineDownload]); the path it is to write the file
     * to, or null when it could not be recorded (the reason is already recorded): it is then dropped.
     */
    fun onEngineDownload(download: EngineDownload): String? = null
    /** A call to one of the app's script objects (download, async result, text selection). Any thread. */
    fun onScriptBridge(bridge: String, method: String, args: JSONArray)
    /**
     * A request the page sends; a response answers it instead of the network (userscripts'
     * webRequest rules), as WebView's shouldInterceptRequest. Background thread, may block.
     */
    fun interceptRequest(request: WebResourceRequest): WebResourceResponse?
}

/** How far a download the engine carries out ([EngineDownload]) has come. */
internal data class EngineDownloadProgress(
    val receivedBytes: Long,
    /** -1 while unknown. */
    val totalBytes: Long,
    val bytesPerSecond: Long = 0L,
    val paused: Boolean = false,
    /** The file is written in full at the path the app gave. */
    val complete: Boolean = false,
    /** Why it stopped short; null while it goes on or once it is complete. */
    val error: String? = null,
) {
    val ended: Boolean get() = complete || error != null
}

/**
 * A download only the engine can fetch, so the app's own downloader cannot fetch it again: a file the
 * page's service worker makes on the spot (Telegram Web's), or one a form posts for. The engine
 * writes it to the path [BrowserPageEvents.onEngineDownload] gives; [progress] follows it there.
 * It ends with the tab that started it.
 */
internal interface EngineDownload {
    val url: String
    val mimeType: String?
    val suggestedName: String?
    val progress: kotlinx.coroutines.flow.StateFlow<EngineDownloadProgress>
    fun pause()
    fun resume()
    fun cancel()
}
