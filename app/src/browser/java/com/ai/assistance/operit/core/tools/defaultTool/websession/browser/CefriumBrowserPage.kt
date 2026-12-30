package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.ai.assistance.operit.util.AppLogger
import com.cefrium.CefriumBrowser
import com.cefrium.CefriumChromeClient
import com.cefrium.CefriumConsoleMessage
import com.cefrium.CefriumContentRequest
import com.cefrium.CefriumContentResponse
import com.cefrium.CefriumDownloadClient
import com.cefrium.CefriumFileChooserCallback
import com.cefrium.CefriumFileChooserParams
import com.cefrium.CefriumJsDialogType
import com.cefrium.CefriumLoadError
import com.cefrium.CefriumMediaSessionListener
import com.cefrium.CefriumNavigationClient
import com.cefrium.CefriumNavigationRequest
import com.cefrium.CefriumPermission
import com.cefrium.CefriumPermissionRequest
import com.cefrium.CefriumProfile
import com.cefrium.CefriumRenderHandler
import com.cefrium.CefriumRendererTerminationStatus
import com.cefrium.CefriumResourceInterceptor
import com.cefrium.CefriumSslError
import com.cefrium.CefriumTextInputMode
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.WeakHashMap
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

private const val PAGE_TAG = "CefriumBrowserPage"

/**
 * Called with a download's address: true when a service worker of the page's site may answer it
 * (one controls the page, or an active one's scope covers the address for any frame), false when
 * none does or the address is on another site, null when the page could not tell.
 */
private const val SERVICE_WORKER_SCOPE_SCRIPT =
    "async function(u){try{if(new URL(u).origin!==location.origin||!navigator.serviceWorker)return false;" +
        "if(navigator.serviceWorker.controller)return true;" +
        "var r=await navigator.serviceWorker.getRegistration(u);return !!(r&&r.active)}catch(e){return null}}"

/** How long a download waits for the page to answer [SERVICE_WORKER_SCOPE_SCRIPT]. */
private const val SERVICE_WORKER_CHECK_MS = 3_000L

/**
 * A tab on Cefrium, off screen: the engine runs the page without a window and hands its frames
 * to [view], which shows them and passes touches, keys and the keyboard's text back. So a tab
 * keeps running in the background like any page, and the user can still take it over.
 * Main thread, like the engine.
 */
internal class CefriumBrowserPage private constructor(
    context: Context,
    private val browser: CefriumBrowser,
    /** Device pixels per CSS pixel the engine was created with. */
    val deviceScale: Float,
    /** The tab's profile; the windows its pages open share it. */
    private val profile: CefriumProfile,
) : EngineBrowserPage {
    @Volatile private var closed = false
    // Read on the engine's network threads too, for requests.
    @Volatile override var events: BrowserPageEvents? = null
    override val view: CefriumPageView = CefriumPageView(context, this)

    private var agent = ""
    /** Whether the client hints say desktop, mobile, or nothing yet. */
    private var hintsDesktop: Boolean? = null
    private val messageListeners = HashMap<String, (String, Boolean, String?, BrowserMessageReply) -> Unit>()

    /** Proves a message came through a channel this tab made (see channelScript). */
    private val channelSecret: String =
        ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Document-start scripts in the order added; re-added after a message channel so the channel exists first. */
    private class StartScript(val script: String, var handler: CefriumBrowser.ScriptHandler?)
    private val startScripts = mutableListOf<StartScript>()

    /**
     * DevTools calls wait here until the page's first load starts. The engine holds calls made
     * before the browser exists, and from Cefrium 0.23 every call behind them, until its first
     * load starts (0.21 sent a call made in that gap at once, which got every later call of the
     * tab refused). A first load that never starts (refused, failed early, turned into a
     * download) would leave them all waiting; held here, they still go once it stops: the
     * browser exists by then, and the engine holds nothing of ours.
     */
    private var devToolsOpen = false
    private class HeldCall(val method: String, val params: String, val callback: CefriumBrowser.DevToolsCallback?)
    private val heldDevToolsCalls = ArrayList<HeldCall>()

    /**
     * Calls handed to the engine that it has not answered yet. The engine keeps each one's callback
     * until the answer or the tab's end, even after the caller gave up, so past a limit new calls
     * are refused instead of piling up. A slot frees only with the engine's answer. Main thread.
     */
    private var unansweredDevToolsCalls = 0

    /**
     * A page's window (from [onCreateWindow]): the engine also holds its setup (the script channel,
     * frames) until its first page commits. One whose first load ends without a page (a download,
     * a refused link) loads a blank page once, so the setup arrives.
     */
    private var isWindow = false
    private var loadStarted = false
    private var sawLoading = false
    private var blankLoaded = false

    /** Characters of frame answers handed to [queryReader] and not sent yet; they count toward the tab's limit. */
    private val encodingChars = java.util.concurrent.atomic.AtomicLong()
    /** Changes with each new document and at close: answers written for an older one are not sent. */
    @Volatile private var documentGeneration = 0
    /** The file picker open for this tab, if any ([PageFilePickerCoordinator]). Main thread. */
    private var filePickerRequest: String? = null

    /**
     * Answers for frames inside the page, by channel and frame: the engine can only answer a
     * frame's own query, so each such frame keeps one "listen" query open and gets its answers in
     * batches through it. Main thread.
     */
    private class FrameInbox {
        var waiting: CefriumBrowser.QueryCallback? = null
        val queued = ArrayDeque<String>()
        var queuedChars = 0L
    }
    private val frameInboxes = LinkedHashMap<String, FrameInbox>()

    init {
        pages[browser] = this
        browser.setRenderHandler(renderHandler())
        browser.setNavigationClient(navigationClient())
        browser.setChromeClient(chromeClient())
        browser.setDownloadClient(downloadClient())
        // Playing media keeps the page from being put to rest in the background.
        browser.setMediaSessionListener(object : CefriumMediaSessionListener {
            override fun onStateChanged(controllable: Boolean, paused: Boolean) =
                onMain {
                    mediaPlaying = controllable && !paused
                    val asleep = this@CefriumBrowserPage.paused
                    if (!controllable || (mediaPlaying && !asleep)) {
                        // Gone with its page, or playing on: nothing is held any more.
                        mediaHeld = false
                    } else if (mediaPlaying && !mediaHeld && !closed) {
                        // It started as the page was paused, which came too early to hold it.
                        mediaHeld = true
                        browser.suspendMedia()
                    }
                }
        })
        // No request interceptor until the tab has request rules (interceptsRequests).
        browser.setDevToolsEventListener { method, params -> devTools.eventListener?.invoke(method, params) }
        // Every page may call, sandboxed ones too: the app's script objects (async results, text
        // selection, downloads) must work on every page. The engine still turns away a query from
        // a document the frame has left. The message channels keep sandboxed pages out themselves
        // (see channelScript).
        browser.setQueryHandler(CefriumBrowser.QueryOriginPolicy.anyOrigin().withSubframes(), queryHandler())
        // The app's own script objects, before any page script, as the WebView's JavaScript interfaces.
        browser.addDocumentStartJavaScript(BRIDGE_SCRIPT, setOf("*"))
        // Pages count as focused, as in a WebView: some refuse to work otherwise (the clipboard, for one).
        browser.setFocus(true)
    }

    companion object {
        /** Tabs by engine browser, to find the one a page's window belongs to. Main thread. */
        private val pages = WeakHashMap<CefriumBrowser, CefriumBrowserPage>()

        fun create(context: Context, profile: CefriumProfile, desktop: Boolean): CefriumBrowserPage {
            val metrics = context.resources.displayMetrics
            // The engine's scale is fixed for the tab's life; a desktop tab is drawn at 1080p.
            val scale = if (desktop) minOf(metrics.density, DESKTOP_RASTER_SCALE) else metrics.density
            val browser =
                CefriumBrowser(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1), scale, profile)
            return try {
                watchPhoneLanguages(context)
                CefriumBrowserPage(context, browser, scale, profile)
            } catch (e: Throwable) {
                runCatching { browser.close() }
                throw e
            }
        }

        private val main = Handler(Looper.getMainLooper())

        /**
         * The languages each profile last told pages, so a load sets them again only after the
         * phone's change; null after a failed setting, which the next load tries again. A profile
         * listed here follows the phone's later changes. Main thread.
         */
        private val profileLanguages = HashMap<CefriumProfile, String?>()

        /**
         * The engine's profile preference setter, for intl.selected_languages; the accepted
         * languages go through the public [CefriumProfile.setAcceptLanguages].
         */
        private val setProfilePreference by lazy {
            CefriumProfile::class.java
                .getDeclaredMethod("setPreference", String::class.java, String::class.java)
                .apply { isAccessible = true }
        }

        /**
         * Tells the profile's pages the phone's languages: Accept-Language and navigator.languages
         * of every request, also of a tab's first page and of windows pages open, which DevTools
         * in [applyUserAgent] reaches too late or not at all. The engine (English only) otherwise
         * tells them the user reads English. Main thread, just before a load: the first setting
         * loads the profile from disk, which the tab's first load would do anyway.
         * A named profile's setting reaches the engine in a task it posts; on the phone that task
         * still ran before the first page's request (a first load right after a language change
         * went out in the new language). The setting is saved with the profile.
         */
        private fun applyPhoneLanguages(profile: CefriumProfile, languages: String = phoneLanguages().joinToString(",")) {
            // The private set forgets them with its last tab, so it is told each time.
            if (!profile.isIncognito && profileLanguages[profile] == languages) return
            // The selected languages too: Chrome's language settings rebuild the accepted ones
            // from them. Only through the private setter; the accepted ones go through the public one.
            val selected = runCatching {
                setProfilePreference.invoke(profile, "intl.selected_languages", JSONObject.quote(languages)) == true
            }.onFailure { AppLogger.w(PAGE_TAG, "Profile selected languages were not set: ${it.message}") }.getOrDefault(false)
            val accepted = runCatching { profile.setAcceptLanguages(languages) }
                .onFailure { AppLogger.w(PAGE_TAG, "Profile languages were not set: ${it.message}") }.getOrDefault(false)
            // Kept only when both took, so a half-set profile is set again at the next load.
            profileLanguages[profile] = languages.takeIf { selected && accepted }
            if (selected && accepted) {
                // The default and incognito profiles have no name.
                val name = profile.name?.takeIf { it.isNotEmpty() } ?: if (profile.isIncognito) "(incognito)" else "(default)"
                AppLogger.i(PAGE_TAG, "Profile $name languages: $languages")
            } else {
                AppLogger.w(PAGE_TAG, "The engine refused the profile languages $languages (selected=$selected, accepted=$accepted)")
            }
        }

        private var watchingPhoneLanguages = false

        /**
         * The profiles of open tabs follow a change of the phone's languages at once, so a tab left
         * open (a link clicked in it, a reload) asks in the new ones too. Only profiles already set:
         * a tab that has loaded nothing yet sets its own at its first load. Main thread.
         */
        private fun watchPhoneLanguages(context: Context) {
            if (watchingPhoneLanguages) return
            watchingPhoneLanguages = true
            val receiver =
                object : android.content.BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: android.content.Intent) {
                        val languages = phoneLanguages().joinToString(",")
                        pages.values.map { it.profile }.filter(profileLanguages::containsKey).distinct()
                            .forEach { applyPhoneLanguages(it, languages) }
                    }
                }
            androidx.core.content.ContextCompat.registerReceiver(
                context.applicationContext,
                receiver,
                android.content.IntentFilter(android.content.Intent.ACTION_LOCALE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }

        /**
         * The phone's languages as Chrome on Android lists them, most preferred first, each regional
         * one followed by its language ("zh-CN", "zh", "en-US", "en"). The system's list: the app's own
         * language setting may name a language without its region. A script the user chose stays
         * ("sr-Latn-RS"), except Chinese, which Chrome names by region ("zh-CN", "zh-TW").
         */
        private fun phoneLanguages(): List<String> {
            val tags = LinkedHashSet<String>()
            val list = android.content.res.Resources.getSystem().configuration.locales
            for (i in 0 until list.size()) {
                val locale = list[i]
                if (locale.language.isNullOrBlank()) continue
                val language = java.util.Locale(locale.language).toLanguageTag()
                if (language == "und") continue
                val chinese = language == "zh"
                val region = locale.country.takeUnless { it.isNullOrBlank() }
                    ?: if (chinese) when (locale.script) { "Hans" -> "CN"; "Hant" -> "TW"; else -> null } else null
                val script = locale.script.takeUnless { chinese || it.isNullOrBlank() }
                if (region != null || script != null) {
                    val regional = runCatching {
                        java.util.Locale.Builder().setLanguage(language).setScript(script).setRegion(region).build().toLanguageTag()
                    }.getOrNull()
                    if (regional != null && regional != "und") tags += regional
                }
                tags += language
            }
            return tags.toList().ifEmpty { listOf("en-US", "en") }
        }

        /** Reads the page's calls off the main thread: a download hands over the whole file as base64. */
        private val queryReader = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "operit-engine-query").apply { isDaemon = true }
        }

        /** Deletes files the engine finished after the app gave them up: storage can be slow, never on the main thread. */
        private val fileRemover by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "operit-engine-files").apply { isDaemon = true }
            }
        }

        private const val MAX_FRAME_INBOXES = 64
        private const val MAX_QUEUED_PER_FRAME = 1_000
        /** Characters waiting for frames inside the page: per frame, and for the whole tab. */
        private const val MAX_QUEUED_CHARS_PER_FRAME = 4_000_000L
        private const val MAX_QUEUED_CHARS_PER_TAB = 16_000_000L
        private const val MAX_UNANSWERED_DEVTOOLS = 64

        /** What frames load as web content; a frame's navigation to any other scheme leaves the browser. */
        private val FRAME_CONTENT_SCHEMES =
            setOf("", "http", "https", "about", "blob", "data", "javascript", "file", "filesystem", "chrome", "chrome-extension")
        // A file field opens shortly after the tap that pressed it.
        private const val USER_FILE_CHOOSER_TOUCH_MS = 3_000L

        /**
         * Calls on the app's script objects go to the app through the engine's query channel. The
         * channel is looked up on each call: at document start it may not be there yet.
         */
        private val BRIDGE_SCRIPT =
            """
            (function() {
                if (window.__operitBridgeReady) return;
                Object.defineProperty(window, '__operitBridgeReady', { value: true });
                var send = function(bridge, method, args) {
                    try {
                        window.cefriumQuery({ request: JSON.stringify({ b: bridge, m: method, a: args }), onSuccess: function() {}, onFailure: function() {} });
                    } catch (e) {}
                };
                var define = function(name, methods) {
                    var object = {};
                    methods.forEach(function(method) {
                        object[method] = function() { send(name, method, Array.prototype.slice.call(arguments)); };
                    });
                    try { Object.defineProperty(window, name, { value: Object.freeze(object) }); } catch (e) {}
                };
                define('OperitWebDownloadBridge', ['downloadBase64', 'log']);
                define('OperitAsyncBridge', ['resolve', 'reject']);
                define('OperitTextSelectionBridge', ['showActions', 'performHapticFeedback', 'hideActions']);
            })();
            """.trimIndent()

        /**
         * `window.<name>` with postMessage and onmessage, like WebView's web message listener. Each
         * document draws a random id: a frame inside the page names itself with it, and its first
         * message also starts a "listen" query that brings the app's answers (see [frameInboxes]);
         * the main frame's answers come through the page and are taken only by the document whose
         * id they carry, never by the next one.
         *
         * The engine names the calling frame by its address only, which a sandboxed document (an
         * opaque origin) shares with its site. So a sandboxed document gets no channel, and each
         * call carries [secret], kept where page scripts cannot read it: its calls through the
         * engine's query function, captured with the functions it uses before any page script
         * runs. A page calling the query function itself does not know the secret.
         */
        private fun channelScript(name: String, secret: String): String {
            val quoted = JSONObject.quote(name)
            return """
            (function() {
                var name = $quoted;
                if (window[name]) return;
                var opaque = true;
                try { opaque = self.origin === 'null'; } catch (e) {}
                if (opaque) return;
                var secret = ${JSONObject.quote(secret)};
                var stringify = JSON.stringify;
                var apply = Reflect.apply;
                var send = null;
                var target = new EventTarget();
                var inFrame = true;
                try { inFrame = window.top !== window; } catch (e) {}
                var frameId = '';
                try {
                    var bytes = new Uint8Array(16);
                    crypto.getRandomValues(bytes);
                    frameId = Array.prototype.map.call(bytes, function(b) { return ('0' + b.toString(16)).slice(-2); }).join('');
                } catch (e) {
                    frameId = Date.now().toString(36) + Math.random().toString(36).slice(2);
                }
                var listening = 0;
                var generation = 0;
                var query = function(method, args, onSuccess, onFailure) {
                    try {
                        // The engine sets the query function read-only before any script runs.
                        if (!send) send = window.cefriumQuery;
                        // Written piece by piece: no object holding the secret passes through the
                        // page's reach (a toJSON it set on Object.prototype, for one).
                        var request = '{"b":' + stringify('msg:' + name) + ',"m":' + stringify(String(method)) +
                            ',"a":' + stringify(args) + ',"f":' + stringify(frameId) + ',"s":' + stringify(secret) + '}';
                        apply(send, window, [{ request: request, onSuccess: onSuccess || function() {}, onFailure: onFailure || function() {} }]);
                        return true;
                    } catch (e) { return false; }
                };
                var listen = function() {
                    var mine = ++generation;
                    listening = mine;
                    var sent = query('listen', [], function(response) {
                        if (listening !== mine) return;
                        try { JSON.parse(response).forEach(function(data) { channel.__deliver(data); }); } catch (e) {}
                        listen();
                    }, function() { if (listening === mine) listening = 0; });
                    if (!sent) listening = 0;
                };
                var channel = {
                    onmessage: null,
                    postMessage: function(data) {
                        query('postMessage', [String(data)]);
                        if (inFrame && !listening) listen();
                    },
                    addEventListener: function(type, listener) { target.addEventListener(type, listener); },
                    removeEventListener: function(type, listener) { target.removeEventListener(type, listener); }
                };
                Object.defineProperty(channel, '__deliver', {
                    value: function(data) {
                        var event = new MessageEvent('message', { data: data });
                        if (typeof channel.onmessage === 'function') channel.onmessage(event);
                        target.dispatchEvent(event);
                    }
                });
                Object.defineProperty(channel, '__id', { value: frameId });
                Object.defineProperty(window, name, { value: channel });
            })();
            """.trimIndent()
        }
    }

    override val url: String? get() = if (closed) null else browser.url
    override val title: String? get() = if (closed) null else browser.title
    override val progress: Int get() = if (closed) 0 else browser.progress
    // Pinch zoom inside the page is not followed; the AI's coordinates come from the page itself.
    override val scale: Float get() = deviceScale
    override val canRunScripts: Boolean get() = !closed

    override var userAgent: String
        get() = agent
        set(value) {
            agent = value
            applyUserAgent()
        }

    override fun applyChromeClientHints(desktop: Boolean) {
        hintsDesktop = desktop
        applyUserAgent()
    }

    /**
     * The user agent and, once known, client hints that name Chrome (the engine itself adds
     * "Cefrium" and leaves out the Google Chrome brand). One DevTools call sets them all, so none
     * undoes another. The languages pages are told come from the profile ([applyPhoneLanguages]),
     * so a tab follows the phone's change too; the call leaves them out.
     */
    private fun applyUserAgent() {
        if (closed || agent.isBlank()) return
        browser.setUserAgentOverride(agent)
        if (!localeSet) {
            localeSet = true
            // Dates and numbers in the page's scripts follow the phone too (as it was when the tab opened).
            callDevTools("Emulation.setLocaleOverride", JSONObject().put("locale", phoneLanguages().first()).toString()) { ok, json ->
                if (!ok) AppLogger.w(PAGE_TAG, "Page locale was not set: $json")
            }
        }
        val params = JSONObject().put("userAgent", agent)
        val desktop = hintsDesktop
        if (desktop == null) {
            callDevTools("Emulation.setUserAgentOverride", params.toString()) { ok, json ->
                if (!ok) AppLogger.w(PAGE_TAG, "Page user agent was not set: $json")
            }
            return
        }
        val full = CefriumEngine.chromeFullVersion
        val major = full.substringBefore('.')
        val brands = JSONArray()
        val fullList = JSONArray()
        listOf("Chromium" to major, "Google Chrome" to major, "Not.A/Brand" to "99").forEach { (brand, version) ->
            brands.put(JSONObject().put("brand", brand).put("version", version))
            fullList.put(JSONObject().put("brand", brand).put("version", if (brand == "Not.A/Brand") "99.0.0.0" else full))
        }
        val metadata =
            JSONObject()
                .put("brands", brands)
                .put("fullVersionList", fullList)
                .put("fullVersion", full)
                // Desktop: what Chrome on Android sends for "Desktop site", matching the user agent.
                .put("platform", if (desktop) "Linux" else "Android")
                .put("platformVersion", if (desktop) "" else Build.VERSION.RELEASE.orEmpty())
                .put("architecture", if (desktop) "x86" else "")
                .put("model", if (desktop) "" else Build.MODEL.orEmpty())
                .put("mobile", !desktop)
                .put("bitness", if (desktop) "64" else "")
                .put("wow64", false)
        callDevTools(
            "Emulation.setUserAgentOverride",
            params.put("userAgentMetadata", metadata).toString()
        ) { ok, json -> if (!ok) AppLogger.w(PAGE_TAG, "Client hints were not set: $json") }
    }

    /** Whether the page's locale was set; it lasts for the tab, so it is set once. */
    private var localeSet = false

    /**
     * A DevTools call now, or once the first load has started (see [heldDevToolsCalls]). The
     * returned function drops a held call that was not sent yet. Main thread.
     */
    private fun callDevTools(method: String, paramsJson: String, callback: CefriumBrowser.DevToolsCallback?): () -> Unit {
        when {
            closed -> callback?.onDevToolsResult(false, CLOSED_JSON)
            devToolsOpen -> sendDevTools(method, paramsJson, callback)
            else -> {
                val call = HeldCall(method, paramsJson, callback)
                heldDevToolsCalls += call
                return { heldDevToolsCalls.remove(call) }
            }
        }
        return {}
    }

    private fun openDevTools() {
        if (devToolsOpen || closed) return
        devToolsOpen = true
        heldMute?.let(browser::setAudioMuted)
        heldMute = null
        val calls = heldDevToolsCalls.toList()
        heldDevToolsCalls.clear()
        calls.forEach { sendDevTools(it.method, it.params, it.callback) }
    }

    private fun sendDevTools(method: String, paramsJson: String, callback: CefriumBrowser.DevToolsCallback?) {
        if (unansweredDevToolsCalls >= MAX_UNANSWERED_DEVTOOLS) {
            callback?.onDevToolsResult(false, BUSY_JSON)
            return
        }
        unansweredDevToolsCalls++
        var answered = false
        browser.executeDevToolsMethod(method, paramsJson) { ok, json ->
            if (!answered) {
                answered = true
                unansweredDevToolsCalls--
            }
            callback?.onDevToolsResult(ok, json)
        }
    }

    override var interceptsRequests: Boolean = false
        set(value) {
            if (field == value || closed) return
            field = value
            browser.setResourceInterceptor(if (value) resourceInterceptor() else null)
        }

    override fun loadUrl(url: String, headers: Map<String, String>) {
        if (closed) return
        applyPhoneLanguages(profile)
        if (headers.isEmpty()) browser.loadUrl(url) else browser.loadUrl(url, headers)
    }

    override fun canGoBack() = !closed && browser.canGoBack()
    override fun canGoForward() = !closed && browser.canGoForward()
    override fun goBack() { if (!closed) browser.goBack() }
    override fun goForward() { if (!closed) browser.goForward() }
    override fun canGoBackOrForward(steps: Int) = !closed && browser.canGoBackOrForward(steps)
    override fun goBackOrForward(steps: Int) { if (!closed) browser.goBackOrForward(steps) }

    override fun backForwardList(): BrowserBackForwardList {
        if (closed) return BrowserBackForwardList.EMPTY
        val entries = browser.navigationEntries
        if (entries.isEmpty()) return BrowserBackForwardList.EMPTY
        return BrowserBackForwardList(
            entries.map { BrowserBackForwardList.Entry(it.url.orEmpty(), it.title.orEmpty()) },
            entries.indexOfFirst { it.current }.takeIf { it >= 0 } ?: (entries.size - 1),
        )
    }

    override fun reload() { if (!closed) browser.reload() }
    override fun stopLoading() { if (!closed) browser.stopLoading() }

    override fun evaluateJavascript(script: String, callback: ((String?) -> Unit)?) {
        evaluate(script, callback?.let { block -> { result: String?, _: Boolean -> block(result) } })
    }

    override fun evaluateJavascriptReporting(script: String, callback: (result: String?, notRun: Boolean) -> Unit) =
        evaluate(script, callback)

    private fun evaluate(script: String, callback: ((String?, Boolean) -> Unit)?) {
        if (closed) {
            callback?.invoke(null, true)
            return
        }
        // The app's script objects first: a page loaded before the document-start script was in
        // place (a new window's first page) has none. Adding them again changes nothing.
        val withBridge = BRIDGE_SCRIPT + "\n" + script
        if (callback == null) {
            browser.evaluateJavaScript(withBridge)
            return
        }
        // As the engine's evaluateJavaScript with a callback (Runtime.evaluate), held like any DevTools call.
        val params = JSONObject().put("expression", withBridge).put("returnByValue", true).toString()
        // A failed call (the page's context went away as it moved on, a busy or closed tab) is not the script's fault.
        callDevTools("Runtime.evaluate", params) { ok, json ->
            if (!ok) callback(null, true)
            else evaluateResultValue(json).let { (value, notRun) -> callback(value, notRun) }
        }
    }

    override fun addDocumentStartScript(script: String): BrowserScriptHandle? {
        if (closed) return null
        val entry = StartScript(script, runCatching { browser.addDocumentStartJavaScript(script, setOf("*")) }.getOrNull() ?: return null)
        startScripts += entry
        return BrowserScriptHandle {
            startScripts.remove(entry)
            if (!closed) entry.handler?.remove()
            entry.handler = null
        }
    }

    override fun addMessageListener(
        name: String,
        onMessage: (message: String, isMainFrame: Boolean, sourceOrigin: String?, reply: BrowserMessageReply) -> Unit,
    ): Boolean {
        if (closed) return false
        val fresh = name !in messageListeners
        messageListeners[name] = onMessage
        if (fresh) {
            runCatching { browser.addDocumentStartJavaScript(channelScript(name, channelSecret), setOf("*")) }.getOrElse { return false }
            // The scripts added earlier read the channel at document start: run them after it.
            startScripts.forEach { entry ->
                entry.handler?.remove()
                entry.handler = runCatching { browser.addDocumentStartJavaScript(entry.script, setOf("*")) }.getOrNull()
            }
        }
        return true
    }

    /**
     * A mute asked for before the first load started. The engine makes the page a moment after the
     * tab and drops a mute set before then without a word, so it is set again in [openDevTools],
     * before the page can play anything. A tab left unmuted would also lower other apps' sound.
     */
    private var heldMute: Boolean? = null

    override fun isAudioMuted(): Boolean? = if (closed) null else heldMute ?: browser.isAudioMuted

    override fun setAudioMuted(muted: Boolean): Boolean {
        if (closed) return false
        if (!devToolsOpen) heldMute = muted
        browser.setAudioMuted(muted)
        return true
    }

    override fun captureVisible(): Bitmap? = view.copyFrame()

    /** What the tab was last told; a new tab starts with the engine's defaults, which these are. */
    private var look = BrowserPageLook()

    override fun applyLook(look: BrowserPageLook) {
        val old = this.look
        if (closed || old == look) return
        this.look = look
        if (old.dark != look.dark) browser.setDarkMode(look.dark)
        if (old.blockAds != look.blockAds) browser.setAdBlockEnabled(look.blockAds)
        if (old.javaScript != look.javaScript) browser.setJavaScriptEnabled(look.javaScript)
        if (old.blockAutoplay != look.blockAutoplay) browser.setMediaPlaybackRequiresUserGesture(look.blockAutoplay)
    }

    internal fun clearCache() {
        if (!closed) browser.clearCache()
    }

    override fun find(text: String, forward: Boolean, next: Boolean) {
        if (!closed) browser.find(text, forward, false, next)
    }

    override fun stopFinding() {
        if (!closed) browser.stopFinding(true)
    }

    override var onFind: ((current: Int, total: Int) -> Unit)? = null
        set(value) {
            field = value
            if (!closed) browser.setOnFindResultListener { a, b -> onMain { if (field === value) value?.invoke(a, b) } }
        }

    override val hasPopupOverlay get() = view.hasPopupOverlay

    private var screenshotUsers = 0
    private var paused = false
    @Volatile override var backgroundRest = false
        private set
    private var mediaPlaying = false
    /**
     * Media was playing when the page was paused, for [onResume] to play on; kept until the engine
     * says it plays. Without any, the engine must not be told to resume: it takes the phone's sound
     * for the tab before it looks for media, so other apps play quieter until the tab closes, and
     * it starts media the user paused.
     */
    private var mediaHeld = false
    private var mediaCapture = false
    override val keepsRunning get() = mediaPlaying || mediaCapture || engineDownloads.isNotEmpty()

    override fun beginScreenshot() {
        check(!closed) { "The tab is closed" }
        if ((paused || backgroundRest) && screenshotUsers == 0) browser.setPageVisible(true)
        screenshotUsers++
    }

    override fun endScreenshot() {
        if (--screenshotUsers == 0 && !closed && (paused || backgroundRest)) browser.setPageVisible(false)
    }

    override fun setBackgroundRest(rest: Boolean) {
        if (closed || rest == backgroundRest) return
        backgroundRest = rest
        // A paused page is hidden already, and a screenshot keeps it shown until it is done.
        if (paused || screenshotUsers > 0) return
        browser.setPageVisible(!rest)
        if (!rest) view.requestVisibleFrame()
    }

    override fun beginFrameCapture() = view.beginFrameCapture()
    override fun endFrameCapture() = view.endFrameCapture()
    override fun refreshFrameVisibility() = view.refreshFrameVisibility()

    // Hides the page and holds its media without touching the tab's mute, as WebView's onPause does.
    // A short sound (the engine does not call it controllable) plays to its end: paused, it would
    // keep other apps quiet, while its end gives the phone's sound back.
    override fun onPause() {
        if (closed) return
        paused = true
        if (screenshotUsers == 0) browser.setPageVisible(false)
        if (mediaPlaying || mediaHeld) {
            mediaHeld = true
            browser.suspendMedia()
        }
    }

    override fun onResume() {
        if (closed) return
        val wasPaused = paused
        val wasAsleep = wasPaused || backgroundRest
        paused = false
        backgroundRest = false
        browser.setPageVisible(true)
        if (wasPaused && mediaHeld) browser.resumeMedia()
        if (wasAsleep) view.requestVisibleFrame()
    }

    /** The page is on screen: one left asleep (paused for the background) wakes, as being shown should have done. */
    internal fun wakeForScreen() {
        if (closed) return
        if (paused) onResume() else setBackgroundRest(false)
    }

    override fun destroy() {
        if (closed) return
        closed = true
        documentGeneration++
        filePickerRequest?.let(PageFilePickerCoordinator::forget)
        filePickerRequest = null
        events = null
        pages.remove(browser)
        val held = heldDevToolsCalls.toList()
        heldDevToolsCalls.clear()
        held.forEach { it.callback?.onDevToolsResult(false, CLOSED_JSON) }
        frameInboxes.values.forEach { inbox -> inbox.waiting?.failure(-1, "the tab is closed") }
        frameInboxes.clear()
        // The page feeds what its downloads write, so they end with it.
        val downloads = engineDownloads.toList()
        engineDownloads.clear()
        downloads.forEach { (id, download) ->
            runCatching { browser.cancelDownload(id) }
            download.end("The tab closed before the page's download finished.")
        }
        view.release()
        runCatching { browser.close() }.onFailure { AppLogger.w(PAGE_TAG, "Closing the tab failed: ${it.message}") }
    }

    override val devTools: BrowserDevTools =
        object : BrowserDevTools {
            override var eventListener: ((String, String) -> Unit)? = null

            override fun execute(method: String, paramsJson: String, onResult: ((Boolean, String) -> Unit)?): () -> Unit =
                callDevTools(method, paramsJson, onResult?.let { done ->
                    CefriumBrowser.DevToolsCallback { ok, json -> done(ok, json ?: "{}") }
                })

            override fun requestFrame() {
                if (!closed) browser.invalidate()
            }
        }

    /* Calls from the view. */

    internal val isClosed: Boolean get() = closed

    internal fun resize(width: Int, height: Int) {
        if (!closed && width > 0 && height > 0) browser.setSize(width, height)
    }

    internal fun touch(action: Int, x: Float, y: Float, pointerId: Int) {
        if (!closed) browser.sendTouchEvent(action, x / deviceScale, y / deviceScale, pointerId)
    }

    internal fun key(event: android.view.KeyEvent) {
        if (!closed) browser.sendKeyEvent(event)
    }

    internal fun imeComposition(text: String, selStart: Int, selEnd: Int) {
        if (!closed) browser.imeSetComposition(text, selStart, selEnd)
    }

    internal fun imeCommit(text: String, newCursorPosition: Int) {
        if (!closed) browser.imeCommitText(text, newCursorPosition)
    }

    internal fun imeFinish() {
        if (!closed) browser.imeFinishComposingText(false)
    }

    /**
     * The keyboard moves the cursor or selects in the focused field (the engine has no call for
     * it): an input or text area by its value, an editable block (contenteditable) by its text.
     * Run in the focused frame, so a field inside an iframe is reached too.
     */
    internal fun selectInField(start: Int, end: Int) {
        if (closed) return
        val from = minOf(start, end).coerceAtLeast(0)
        val to = maxOf(start, end).coerceAtLeast(0)
        browser.evaluateJavaScriptInFocusedFrame(
            """
            (function(){
              var e=document.activeElement;
              while(e&&e.shadowRoot&&e.shadowRoot.activeElement)e=e.shadowRoot.activeElement;
              if(!e)return;
              try{if(typeof e.setSelectionRange==='function'){e.setSelectionRange($from,$to);return;}}catch(x){}
              if(!e.isContentEditable)return;
              var root=e;
              while(root.parentElement&&root.parentElement.isContentEditable)root=root.parentElement;
              var walker=document.createTreeWalker(root,NodeFilter.SHOW_TEXT,null),node,seen=0,startAt=null,endAt=null,last=null;
              while((node=walker.nextNode())){
                var len=node.nodeValue.length;last=node;
                if(!startAt&&$from<=seen+len)startAt=[node,$from-seen];
                if(!endAt&&$to<=seen+len){endAt=[node,$to-seen];break;}
                seen+=len;
              }
              var range=document.createRange();
              if(!last){range.setStart(root,0);range.collapse(true);}
              else{
                startAt=startAt||[last,last.nodeValue.length];endAt=endAt||[last,last.nodeValue.length];
                range.setStart(startAt[0],startAt[1]);range.setEnd(endAt[0],endAt[1]);
              }
              var selection=window.getSelection();selection.removeAllRanges();selection.addRange(range);
            })()
            """.trimIndent()
        )
    }

    /** Where the engine shows its own pickers (a select's options, dates): the activity the tab is in, if any. */
    internal fun setDialogActivity(activity: Activity?) {
        if (!closed) browser.setDialogActivity(activity)
    }

    /* The engine's callbacks. */

    private fun renderHandler() =
        object : CefriumRenderHandler {
            override fun onPaint(width: Int, height: Int, pixels: ByteBuffer) = view.onFrame(width, height, pixels)

            override fun onVirtualKeyboardRequested(mode: CefriumTextInputMode) =
                view.onKeyboardRequested(mode != CefriumTextInputMode.NONE, mode.name)

            override fun onFocusedNodeChanged(editable: Boolean, value: String, placeholder: String, type: String) =
                view.onFocusedField(editable, type)

            override fun onQuickMenu(x: Int, y: Int, width: Int, height: Int, menu: CefriumBrowser.QuickMenuCallback) =
                view.showQuickMenu(x, y, height, menu)

            override fun onPopupShow(show: Boolean) = view.onPopupShow(show)

            override fun onPopupSize(x: Int, y: Int, width: Int, height: Int) = view.onPopupBounds(x, y, width, height)

            override fun onPopupPaint(x: Int, y: Int, width: Int, height: Int, pixels: ByteBuffer) =
                view.onPopupFrame(x, y, width, height, pixels)
        }

    private fun navigationClient() =
        object : CefriumNavigationClient {
            override fun onBeforeNavigate(browser: CefriumBrowser, request: CefriumNavigationRequest): Boolean {
                if (request.isForMainFrame) return events?.shouldOverrideNavigation(request.url) == true
                // A frame's link to another app (tel:, intent:, an app's own scheme), which the
                // engine hands to Android itself from 0.23, asks first as the page's own links do.
                // The frame's web content stays the engine's.
                val scheme = request.url.substringBefore(':', "").lowercase()
                if (scheme in FRAME_CONTENT_SCHEMES) return false
                // Without a tap (an ad's or a hidden frame's redirect) it goes nowhere and asks
                // nothing, as Chrome blocks it too.
                if (!request.hasGesture()) return true
                return events?.shouldOverrideNavigation(request.url, mainFrame = false) == true
            }

            override fun onLoadStart(browser: CefriumBrowser, url: String) {
                // The blank page a stuck window loads (see isWindow) is not a page of its own: the
                // window keeps the failure it had, its console and certificate error included.
                val internalBlank = blankLoaded && !loadStarted
                loadStarted = true
                // The engine has sent the calls it held for this moment; ours can follow.
                openDevTools()
                // A new document: the frames that waited for answers are gone.
                frameInboxes.clear()
                documentGeneration++
                // A file picker opened for the old document: its files would go nowhere, so it
                // stops now (after this callback: answering it re-enters the engine).
                filePickerRequest?.let { request -> main.post { PageFilePickerCoordinator.cancel(request) } }
                if (!internalBlank) events?.onPageStarted(url)
            }

            override fun onUrlChanged(browser: CefriumBrowser, url: String) {
                events?.onUrlChanged(url)
            }

            override fun onLoadingStateChanged(browser: CefriumBrowser, loading: Boolean, canGoBack: Boolean, canGoForward: Boolean) {
                if (closed) return
                if (loading) {
                    sawLoading = true
                    return
                }
                // A first load that stopped without starting (see heldDevToolsCalls).
                openDevTools()
                if (isWindow && sawLoading && !loadStarted && !blankLoaded) {
                    blankLoaded = true
                    browser.loadUrl("about:blank")
                }
                events?.onPageFinished(browser.url.orEmpty())
            }

            override fun onLoadError(browser: CefriumBrowser, error: CefriumLoadError) {
                openDevTools()
                // DevTools may not have been listening yet (a window's first load); the console keeps it.
                // -3 is a load the browser itself stopped, as for a download.
                if (error.errorCode != -3) {
                    events?.onConsoleMessage(
                        "error",
                        "Failed to load ${error.failedUrl.orEmpty()}: ${error.description.orEmpty()} (net error ${error.errorCode})",
                        error.failedUrl,
                        null,
                    )
                }
            }

            override fun onRenderProcessTerminated(browser: CefriumBrowser, status: CefriumRendererTerminationStatus, errorCode: Int) {
                // Called while the engine is still notifying about the page: the tab may close in
                // answer, which must not free the page under that call (see onCloseWindow).
                val crashed = status == CefriumRendererTerminationStatus.CRASHED || status == CefriumRendererTerminationStatus.ABNORMAL
                main.post { if (!closed) events?.onRenderProcessGone(crashed) }
            }

            override fun onSslError(browser: CefriumBrowser, error: CefriumSslError, callback: CefriumBrowser.SslErrorCallback) {
                // Going on would let anyone on the network read or change the page, logins included.
                callback.cancel()
                val reason =
                    when (error.errorCode) {
                        -200 -> "the certificate is for a different site"
                        -201 -> "the certificate has expired or is not valid yet"
                        -202 -> "the certificate is not from a trusted authority"
                        else -> "the certificate is invalid"
                    }
                events?.onSslError(error.url.orEmpty(), reason)
            }
        }

    private fun chromeClient() =
        object : CefriumChromeClient {
            // Recording from the microphone or camera (a call, say) keeps the page from resting.
            override fun onMediaAccessChanged(browser: CefriumBrowser, hasAudio: Boolean, hasVideo: Boolean) =
                onMain { mediaCapture = hasAudio || hasVideo }

            override fun onTitleChanged(browser: CefriumBrowser, title: String) {
                events?.onTitleChanged(title)
            }

            override fun onConsoleMessage(browser: CefriumBrowser, message: CefriumConsoleMessage) {
                val level =
                    when (message.level()) {
                        CefriumConsoleMessage.Level.VERBOSE -> "debug"
                        CefriumConsoleMessage.Level.INFO -> "log"
                        CefriumConsoleMessage.Level.WARNING -> "warning"
                        else -> "error"
                    }
                events?.onConsoleMessage(level, message.message().orEmpty(), message.sourceId(), message.lineNumber())
            }

            override fun onJsDialog(
                browser: CefriumBrowser,
                type: CefriumJsDialogType,
                message: String,
                defaultText: String,
                callback: CefriumBrowser.JsDialogCallback,
            ): Boolean {
                val listener = events ?: return false
                val kind =
                    when (type) {
                        CefriumJsDialogType.ALERT -> "alert"
                        CefriumJsDialogType.CONFIRM -> "confirm"
                        else -> "prompt"
                    }
                listener.onJsDialog(kind, message, defaultText.takeIf { kind == "prompt" }, url) { ok, text ->
                    callback.continueDialog(ok, text.orEmpty())
                }
                return true
            }

            // "Leave this page?" for unsaved changes: the engine would otherwise leave without asking.
            override fun onBeforeUnloadDialog(
                browser: CefriumBrowser,
                message: String,
                isReload: Boolean,
                callback: CefriumBrowser.JsDialogCallback,
            ): Boolean {
                val listener = events ?: return false
                // Pages' own texts are ignored by browsers; say what OK and Cancel do.
                val question = view.context.getString(com.ai.assistance.operit.R.string.web_session_before_unload_message)
                listener.onJsDialog("confirm", question, null, url) { leave, _ -> callback.continueDialog(leave, "") }
                return true
            }

            override fun onShowFileChooser(
                browser: CefriumBrowser,
                params: CefriumFileChooserParams,
                callback: CefriumFileChooserCallback,
            ): Boolean {
                val listener = events ?: return false
                val mode = params.mode
                // Folders and "save as" go to the engine's own picker.
                if (mode != CefriumFileChooserParams.Mode.OPEN && mode != CefriumFileChooserParams.Mode.OPEN_MULTIPLE) return false
                // The user's own tap (their tab, or a page they took over): Android's file picker
                // opens for them. Only the AI's taps wait for browser_upload.
                if (view.touchedByUserWithin(USER_FILE_CHOOSER_TOUCH_MS, listener.lastAiReachedNanos())) {
                    // Opened here: the engine's own picker shows nothing for a page drawn off screen.
                    val opened = openUserFilePicker(params, callback)
                    AppLogger.i(PAGE_TAG, "File input from the user: picker ${if (opened) "opened" else "not available"}")
                    if (!opened) {
                        // Said, not silent: the engine's own picker would show nothing either.
                        android.widget.Toast.makeText(
                            view.context.applicationContext,
                            com.ai.assistance.operit.R.string.web_session_file_picker_unavailable,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                        callback.cancel()
                    }
                    return true
                }
                AppLogger.i(PAGE_TAG, "File input from the AI: waiting for browser_upload")
                listener.onFileChooser(params.acceptTypes, mode == CefriumFileChooserParams.Mode.OPEN_MULTIPLE) { uris ->
                    // The engine takes content:// addresses or plain paths; a file:// address is
                    // neither, so it goes as its path.
                    if (uris.isNullOrEmpty()) {
                        callback.cancel()
                    } else {
                        callback.select(uris.map { if (it.scheme == "file") it.path ?: it.toString() else it.toString() }.toTypedArray())
                    }
                }
                return true
            }

            override fun onCreateWindow(browser: CefriumBrowser, popup: CefriumBrowser, url: String, userGesture: Boolean): Boolean {
                val listener = events ?: return false
                // The phone's languages may have changed since this tab opened; the window's
                // first request goes out with the profile's.
                applyPhoneLanguages(profile)
                val page = CefriumBrowserPage(view.context, popup, deviceScale, profile)
                page.isWindow = true
                if (listener.onCreateWindow(page, url)) return true
                // Refused: the engine closes the window itself.
                page.closed = true
                pages.remove(popup)
                return false
            }

            override fun onCloseWindow(browser: CefriumBrowser, popup: CefriumBrowser) {
                // The engine calls this from inside the window's own close. Closing the tab here
                // would close the window a second time inside that close and free it under the
                // engine (a native crash). After the call the engine has accepted the close and
                // ignores another one, so the tab goes then. Through the window's own tab: its
                // opener may be closed already.
                main.post { pages[popup]?.takeIf { !it.closed }?.let { page -> page.events?.onCloseWindow(page) } }
            }

            override fun onPermissionRequest(browser: CefriumBrowser, request: CefriumPermissionRequest) {
                val listener = events ?: return request.deny()
                val kinds =
                    request.permissions.map { permission ->
                        when (permission) {
                            CefriumPermission.CAMERA -> "camera"
                            CefriumPermission.MICROPHONE -> "microphone"
                            CefriumPermission.GEOLOCATION -> "location"
                            else -> permission.name.lowercase()
                        }
                    }.toSet()
                listener.onPermissionRequest(request, request.origin.orEmpty(), kinds) { granted ->
                    if (granted) request.grant() else request.deny()
                }
            }

            override fun onPermissionRequestCanceled(browser: CefriumBrowser, request: CefriumPermissionRequest) {
                events?.onPermissionRequestCanceled(request)
            }
        }

    /**
     * Android's file picker for a file field the user pressed; the chosen files (copies in the
     * app's cache) or none go back to the page while it still shows the same document. False when
     * no picker could open.
     */
    private fun openUserFilePicker(params: CefriumFileChooserParams, callback: CefriumFileChooserCallback): Boolean {
        // One picker per tab: an older one still open is answered "none" first.
        filePickerRequest?.let(PageFilePickerCoordinator::cancel)
        val generation = documentGeneration
        var requestId: String? = null
        requestId =
            PageFilePickerCoordinator.open(view.context, params.createIntent()) { chosen ->
                if (filePickerRequest == requestId) filePickerRequest = null
                if (closed) return@open false
                // Moved to another document meanwhile: the files are not handed over, the old
                // question is closed.
                if (chosen.isNullOrEmpty() || generation != documentGeneration) {
                    callback.cancel()
                    false
                } else {
                    callback.select(chosen)
                    true
                }
            } ?: return false
        filePickerRequest = requestId
        return true
    }

    /**
     * Downloads the engine carries out for this tab ([EngineDownload]), by the engine's id. Main
     * thread.
     */
    private val engineDownloads = HashMap<Int, CefriumEngineDownload>()

    /** Downloads the app canceled; a file the engine still finished for one is deleted. Main thread. */
    private val canceledEngineDownloads = HashSet<Int>()

    /** A service worker check still out ([SERVICE_WORKER_SCOPE_SCRIPT]): one at a time. Main thread. */
    private var serviceWorkerCheckOut = false

    private inner class CefriumEngineDownload(
        val id: Int,
        override val url: String,
        override val mimeType: String?,
        override val suggestedName: String?,
        totalBytes: Long,
    ) : EngineDownload {
        val state = kotlinx.coroutines.flow.MutableStateFlow(EngineDownloadProgress(0L, totalBytes.takeIf { it > 0L } ?: -1L))
        override val progress: kotlinx.coroutines.flow.StateFlow<EngineDownloadProgress> get() = state

        // Always queued, never run in place: the engine gets pause, resume and cancel in the order
        // they were asked for, from whichever thread.
        override fun pause() { main.post { if (!closed && engineDownloads[id] === this) browser.pauseDownload(id) } }
        override fun resume() { main.post { if (!closed && engineDownloads[id] === this) browser.resumeDownload(id) } }
        override fun cancel() {
            main.post {
                if (engineDownloads.remove(id) === this && !closed) {
                    canceledEngineDownloads += id
                    browser.cancelDownload(id)
                }
                end("The download was canceled.")
            }
        }

        /** Ends it for whoever follows it, unless it already ended. Main thread. */
        fun end(error: String) {
            if (!state.value.ended) state.value = state.value.copy(bytesPerSecond = 0L, error = error)
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /**
     * The app's download list fetches most files itself, with the tab's cookies. A file only this
     * page can produce goes to the engine instead: one sent for a form (not a GET), or one at an
     * address an active service worker of the page's site covers, which may make the file on the
     * spot (Telegram Web does) or add what the request needs: fetched again from the network, that
     * address may give something else. Such a download then ends with the tab. When the page cannot
     * say in time, the engine takes it: it can fetch anything the page could.
     */
    private fun downloadClient() =
        object : CefriumDownloadClient {
            override fun onBeforeDownload(
                browser: CefriumBrowser,
                item: CefriumBrowser.DownloadItem,
                callback: CefriumBrowser.BeforeDownloadCallback,
            ) {
                val url = item.url.orEmpty()
                // Answered once: a late page answer after the time limit is dropped.
                val decided = java.util.concurrent.atomic.AtomicBoolean(false)
                val viaApp = {
                    if (decided.compareAndSet(false, true)) {
                        callback.cancel()
                        events?.onDownload(url, item.mimeType, item.suggestedName, item.totalBytes)
                    }
                }
                val viaEngine = {
                    if (decided.compareAndSet(false, true)) {
                        val handler = events
                        val download = CefriumEngineDownload(item.id, url, item.mimeType, item.suggestedName, item.totalBytes)
                        // Registered first: the engine's first update may come as soon as it is allowed.
                        engineDownloads[item.id] = download
                        val path = if (closed || handler == null) null else runCatching { handler.onEngineDownload(download) }
                            .onFailure { AppLogger.w(PAGE_TAG, "Could not take the page's download: ${it.message}") }
                            .getOrNull()
                        // Not recorded (the list says why) or stopped meanwhile: dropped, never fetched again by GET.
                        if (path == null || engineDownloads[item.id] !== download) {
                            engineDownloads.remove(item.id, download)
                            callback.cancel()
                            download.end("The download did not start.")
                        } else {
                            callback.allow(path)
                        }
                    }
                }
                onMain {
                    val method = item.method
                    val web = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
                    when {
                        closed || !web || events?.takesEngineDownloads != true -> viaApp()
                        method != null && !method.equals("GET", ignoreCase = true) -> viaEngine()
                        // One check at a time: while one goes unanswered, the engine takes the rest.
                        serviceWorkerCheckOut -> viaEngine()
                        else -> {
                            serviceWorkerCheckOut = true
                            main.postDelayed({ if (!decided.get()) viaEngine() }, SERVICE_WORKER_CHECK_MS)
                            val expression = "($SERVICE_WORKER_SCOPE_SCRIPT)(${JSONObject.quote(url)})"
                            val params = JSONObject().put("expression", expression).put("awaitPromise", true)
                                .put("returnByValue", true).toString()
                            callDevTools("Runtime.evaluate", params) { ok, json ->
                                serviceWorkerCheckOut = false
                                val (value, notRun) = if (ok) evaluateResultValue(json) else (null to true)
                                val answer = if (notRun) null else runCatching {
                                    org.json.JSONTokener(value.orEmpty()).nextValue() as? Boolean
                                }.getOrNull()
                                // No answer (busy, or the page moving on): the engine fetches it as the page would.
                                if (answer == false) viaApp() else viaEngine()
                            }
                        }
                    }
                }
            }

            override fun onDownloadUpdated(browser: CefriumBrowser, item: CefriumBrowser.DownloadItem) {
                onMain {
                    if (item.id in canceledEngineDownloads) {
                        // Finished before the cancel reached the engine: the app no longer wants the file.
                        val finished = item.fullPath?.takeIf { item.isComplete && it.isNotBlank() }
                        if (finished != null) fileRemover.execute { runCatching { java.io.File(finished).delete() } }
                        if (item.isComplete || item.isCanceled || item.isInterrupted) canceledEngineDownloads.remove(item.id)
                        return@onMain
                    }
                    val download = engineDownloads[item.id] ?: return@onMain
                    val total = item.totalBytes.takeIf { it > 0L } ?: -1L
                    val progress = when {
                        item.isComplete -> EngineDownloadProgress(item.receivedBytes, total, complete = true)
                        item.isCanceled -> EngineDownloadProgress(item.receivedBytes, total, error = "The page's download was canceled.")
                        item.isInterrupted -> EngineDownloadProgress(item.receivedBytes, total,
                            error = "The page's download stopped (${item.interruption?.name?.lowercase() ?: "interrupted"}).")
                        else -> EngineDownloadProgress(item.receivedBytes, total, item.currentSpeed.coerceAtLeast(0L), item.isPaused)
                    }
                    if (progress.ended) {
                        engineDownloads.remove(item.id)
                        // Its part file goes with it: the app does not resume it.
                        if (item.isInterrupted && !item.isCanceled) runCatching { browser.cancelDownload(item.id) }
                    }
                    download.state.value = progress
                }
            }
        }

    /** Userscripts' webRequest rules may block, redirect or rewrite a request, as on the WebView. */
    private fun resourceInterceptor() =
        object : CefriumResourceInterceptor {
            override fun shouldInterceptRequest(request: CefriumContentRequest): CefriumContentResponse? {
                val handler = events ?: return null
                if (closed) return null
                val answer = runCatching { handler.interceptRequest(EngineWebRequest(request)) }
                    .onFailure { AppLogger.w(PAGE_TAG, "Request rule failed: ${it.message}") }
                    .getOrNull() ?: return null
                return answer.toEngineResponse()
            }
        }

    private fun queryHandler() =
        object : CefriumBrowser.QueryHandler {
            override fun onQuery(queryId: Long, request: String, origin: String, callback: CefriumBrowser.QueryCallback): Boolean =
                onQuery(queryId, request, origin, true, callback)

            override fun onQuery(
                queryId: Long,
                request: String,
                origin: String,
                isMainFrame: Boolean,
                callback: CefriumBrowser.QueryCallback,
            ): Boolean {
                queryReader.execute { readQuery(request, origin, isMainFrame, callback) }
                return true
            }
        }

    /**
     * Reader thread; the channels' state is the main thread's. [origin] is the URL of the frame
     * that asked, of the document that asked (the policy turned away opaque frames and frames that
     * moved on).
     */
    private fun readQuery(
        request: String,
        origin: String,
        isMainFrame: Boolean,
        callback: CefriumBrowser.QueryCallback,
    ) {
        val call = runCatching { JSONObject(request) }.getOrNull()
        val bridge = call?.optString("b").orEmpty()
        if (call == null || !bridge.startsWith("msg:")) {
            callback.success("")
            if (call != null) events?.onScriptBridge(bridge, call.optString("m"), call.optJSONArray("a") ?: JSONArray())
            return
        }
        val name = bridge.removePrefix("msg:")
        // A page calling the engine's query function itself: not through a channel of this tab.
        if (call.optString("s") != channelSecret) {
            callback.failure(-1, "not a channel of this tab")
            return
        }
        // A frame inside the page names itself; the main frame is answered through the page. The
        // frame's origin is part of the name, so a frame of another site cannot take its answers;
        // its origin, not its address, which the page changes with its history.
        val documentId = call.optString("f")
        val frame =
            if (isMainFrame) null
            else documentId.ifBlank { null }?.let { "${CefriumBrowser.QueryOriginPolicy.originOf(origin)}\n$it" }
        val listen = call.optString("m") == "listen"
        if (!listen) callback.success("")
        val text = call.optJSONArray("a")?.optString(0).orEmpty()
        main.post {
            when {
                closed -> if (listen) callback.failure(-1, "the tab is closed")
                listen -> if (frame == null) callback.success("[]") else frameInbox(name, frame).let { inbox ->
                    // A newer listen of the same frame replaces the old; the old one stops.
                    inbox.waiting?.failure(-1, "replaced")
                    inbox.waiting = callback
                    flush(inbox)
                }
                else -> {
                    val listener = messageListeners[name] ?: return@post
                    if (!isMainFrame && frame == null) return@post
                    val reply = BrowserMessageReply { answer -> replyTo(name, answer, frame, documentId) }
                    // The origin is the engine's, of the frame that asked: the page cannot set it.
                    listener(text, isMainFrame, origin, reply)
                }
            }
        }
    }

    private fun frameInbox(name: String, frame: String): FrameInbox {
        val key = name + "\n" + frame
        frameInboxes[key]?.let { return it }
        // Frames that came and went within one document: the oldest goes.
        if (frameInboxes.size >= MAX_FRAME_INBOXES) {
            frameInboxes.entries.first().let { (oldKey, old) ->
                old.waiting?.failure(-1, "too many frames")
                frameInboxes.remove(oldKey)
            }
        }
        return FrameInbox().also { frameInboxes[key] = it }
    }

    private fun flush(inbox: FrameInbox) {
        val waiting = inbox.waiting ?: return
        if (inbox.queued.isEmpty()) return
        inbox.waiting = null
        val batch = inbox.queued.toList()
        val chars = inbox.queuedChars
        inbox.queued.clear()
        inbox.queuedChars = 0
        encodingChars.addAndGet(chars)
        val generation = documentGeneration
        // Written off the main thread, as a frame may get large answers. ASCII only: the engine
        // reads the answer as modified UTF-8, which would garble emoji.
        queryReader.execute {
            try {
                if (closed || generation != documentGeneration) waiting.failure(-1, "the page is gone")
                else waiting.success(asciiJson(JSONArray(batch).toString()))
            } finally {
                encodingChars.addAndGet(-chars)
            }
        }
    }

    /**
     * Drops the oldest answers while the tab holds too much, those waiting to be written included:
     * other frames' first, then [keep]'s own.
     */
    private fun trimFrameQueues(keep: FrameInbox) {
        var total = frameInboxes.values.sumOf { it.queuedChars } + encodingChars.get()
        for (inbox in frameInboxes.values.filter { it !== keep } + keep) {
            if (total <= MAX_QUEUED_CHARS_PER_TAB) return
            while (inbox.queued.isNotEmpty() && total > MAX_QUEUED_CHARS_PER_TAB) {
                val dropped = inbox.queued.removeFirst().length
                inbox.queuedChars -= dropped
                total -= dropped
            }
        }
    }

    /**
     * Answers reach the main frame's channel through the page, taken only by the document whose
     * channel drew [documentId] (the next document draws another); a frame inside it gets them
     * through its listen query.
     */
    private fun replyTo(name: String, text: String, frame: String?, documentId: String) {
        val deliver = Runnable {
            if (closed) {
                return@Runnable
            } else if (frame != null && text.length > MAX_QUEUED_CHARS_PER_FRAME) {
                AppLogger.w(PAGE_TAG, "An answer for a frame was too large and was dropped (${text.length} chars)")
            } else if (frame != null) {
                val inbox = frameInbox(name, frame)
                inbox.queued.addLast(text)
                inbox.queuedChars += text.length
                while (inbox.queued.size > MAX_QUEUED_PER_FRAME || inbox.queuedChars > MAX_QUEUED_CHARS_PER_FRAME) {
                    inbox.queuedChars -= inbox.queued.removeFirst().length
                }
                trimFrameQueues(keep = inbox)
                flush(inbox)
            } else {
                // Strict, so nothing the page set up (a getter on the channel's name, for one) can
                // reach this script's text through its callers; the answer is handed over only
                // after the id matched.
                browser.evaluateJavaScript(
                    "(function(){'use strict';var c=window[${JSONObject.quote(name)}];" +
                        "if(!c||c.__id!==${JSONObject.quote(documentId)})return;c.__deliver(${JSONObject.quote(text)});})()"
                )
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) deliver.run() else main.post(deliver)
    }
}

/** JSON with every non-ASCII character written as \uXXXX (only string contents have any). */
private fun asciiJson(json: String): String {
    if (json.all { it.code < 0x80 }) return json
    val out = StringBuilder(json.length + 64)
    val hex = "0123456789abcdef"
    for (c in json) {
        val code = c.code
        if (code < 0x80) {
            out.append(c)
        } else {
            out.append("\\u").append(hex[code shr 12 and 0xf]).append(hex[code shr 8 and 0xf])
                .append(hex[code shr 4 and 0xf]).append(hex[code and 0xf])
        }
    }
    return out.toString()
}

/** An engine request as WebView's, for the userscript rules written against it. */
private class EngineWebRequest(private val request: CefriumContentRequest) : WebResourceRequest {
    private val headers: Map<String, String> = request.headers.orEmpty()

    private fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    override fun getUrl(): Uri = Uri.parse(request.url.orEmpty())
    // The engine does not say which frame asked; the browser marks a top-level page this way.
    override fun isForMainFrame(): Boolean = header("Sec-Fetch-Dest").equals("document", ignoreCase = true)
    override fun isRedirect(): Boolean = false
    override fun hasGesture(): Boolean = false
    override fun getMethod(): String = request.method.orEmpty().ifBlank { "GET" }
    override fun getRequestHeaders(): Map<String, String> = headers
}

private fun WebResourceResponse.toEngineResponse(): CefriumContentResponse {
    val response = CefriumContentResponse(mimeType?.ifBlank { null } ?: "application/octet-stream", data ?: ByteArrayInputStream(ByteArray(0)))
    response.setStatus(statusCode.takeIf { it >= 100 } ?: 200, reasonPhrase?.ifBlank { null } ?: "OK")
    encoding?.ifBlank { null }?.let { response.setCharset(it) }
    responseHeaders?.forEach { (name, value) -> if (name != null && value != null) response.setHeader(name, value) }
    return response
}

private val CLOSED_JSON = JSONObject().put("message", "the tab is closed").toString()
private val BUSY_JSON = JSONObject().put("message", "too many DevTools calls of this tab are still waiting for an answer").toString()

/** A Runtime.evaluate result as WebView's evaluateJavascript gives it: JSON, "null", or null when it threw. */
/** The value as JSON text, or null and whether that is because the script did not run (true) or did not parse (false). */
private fun evaluateResultValue(resultJson: String?): Pair<String?, Boolean> {
    val reply = runCatching { JSONObject(resultJson ?: return null to true) }.getOrNull() ?: return null to true
    reply.optJSONObject("exceptionDetails")?.let { details ->
        // Only a script the page could not parse is the script's fault; anything else stopped it before it ran.
        val exception = details.optJSONObject("exception")
        val syntax = exception?.optString("className") == "SyntaxError" ||
            exception?.optString("description").orEmpty().startsWith("SyntaxError")
        return null to !syntax
    }
    val result = reply.optJSONObject("result")
    if (result == null || !result.has("value")) return "null" to false
    return when (val value = result.get("value")) {
        is String -> JSONObject.quote(value)
        JSONObject.NULL -> "null"
        else -> value.toString()
    } to false
}
