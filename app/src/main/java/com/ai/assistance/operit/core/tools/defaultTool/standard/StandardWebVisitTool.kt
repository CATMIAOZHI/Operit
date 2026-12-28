package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.AppLogger
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.ToolExecutor
import com.ai.assistance.operit.core.tools.VisitWebResultData
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserEngines
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserPage
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserPageEvents
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserProfiles
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.EngineBrowserPage
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.siteForLog
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebViewBrowserPage
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.model.ToolValidationResult
import com.ai.assistance.operit.util.OperitPaths
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/** Tool for web page visiting and content extraction */
class StandardWebVisitTool(private val context: Context) : ToolExecutor {

    companion object {
        private const val TAG = "WebVisitTool"
        /**
         * The browser tabs' own user agents, naming the Chrome version that really runs the page.
         * The desktop one is Chrome on Android's "Desktop site": claiming Windows would contradict
         * everything else the page sees of a phone, which sites read as a robot.
         */
        private val USER_AGENT: String get() = StandardBrowserSessionTools.DEFAULT_USER_AGENT
        private val USER_AGENT_MOBILE_ANDROID: String get() = StandardBrowserSessionTools.MOBILE_USER_AGENT

        private const val MAX_INLINE_VISIT_CONTENT_CHARS = 12_000
        private const val MAX_INLINE_VISIT_CONTENT_PREVIEW_CHARS = 8_000
        private val OPEN_FENCE_LINE = Regex("^([ >]*)(`{3,})(.*)$", RegexOption.MULTILINE)

        /** How long a page may take to load before it is read as it is; redirects do not restart it. */
        private const val LOAD_BUDGET_MS = 10_000L
        /** How often a loaded page is checked for whether its scripts have finished filling it. */
        private const val SETTLE_POLL_MS = 250L
        /** The longest a loaded page is waited on for that; then it is read as it is. */
        private const val SETTLE_CAP_MS = 5_000L
        /** A page still empty gets this long for its scripts to put something in it. */
        private const val EMPTY_GRACE_MS = 3_000L
        /** Quiet the network and the page must keep before the page counts as settled. */
        private const val NETWORK_QUIET_MS = 350L
        private const val DOM_QUIET_MS = 300L
        /** A request open longer than this is a long poll or a stream, not content still coming. */
        private const val LONG_REQUEST_MS = 1_500L
        /** How long one read of the page may take. */
        private const val JS_TIMEOUT_MS = 3_000L
        /** The longest wait for lazy content the settings can ask for. */
        private const val MAX_LAZY_WAIT_SECONDS = 10
        /** Extra time on top of a visit's own deadline before the tool itself gives up. */
        private const val OUTER_SLACK_MS = 10_000L

        /** The latest a visit can end: loading, settling, two reads, the wait, and a little slack. */
        private fun totalBudgetMs(waitSeconds: Int): Long =
                LOAD_BUDGET_MS + SETTLE_CAP_MS + 2 * JS_TIMEOUT_MS + waitSeconds * 1000L + 2_000L

        /** A failure the tool reports as an error, never as page content. */
        private fun errorJson(message: String): String = JSONObject().put("error", message).toString()

        /**
         * How far a page is, for [VisitRun]: its ready state, whether it has readable content,
         * and how long ago the page and network changed. The first check starts watching;
         * nothing in the page itself is replaced, so it looks like any visitor's.
         */
        private val SETTLE_PROBE_SCRIPT =
                """
            (function() {
                try {
                    var watch = window.__orbitVisitWatch;
                    if (!watch) {
                        watch = { changed: Date.now(), loaded: Date.now() };
                        try {
                            var oldStyle = document.createElement('span').style;
                            function hides(style) {
                                return style.display === 'none' || style.visibility === 'hidden' ||
                                    style.visibility === 'collapse' || style.contentVisibility === 'hidden';
                            }
                            function changesContent(record) {
                                if (record.type !== 'attributes') return true;
                                var name = record.attributeName, el = record.target, old = record.oldValue;
                                if (name === 'hidden' || name === 'open') return (old !== null) !== el.hasAttribute(name);
                                if (name === 'aria-hidden' || name === 'aria-expanded') {
                                    return (String(old).toLowerCase() === 'true') !==
                                        (String(el.getAttribute(name)).toLowerCase() === 'true');
                                }
                                if (name !== 'style' || !el.style) return false;
                                // Avoid parsing CSS or asking for computed style on transform/color animations.
                                if (!hides(el.style) && !/(?:display\s*:\s*none|visibility\s*:\s*(?:hidden|collapse))\b/i.test(old || '')) return false;
                                oldStyle.cssText = old || '';
                                var before = hides(oldStyle), after = hides(el.style);
                                return before !== after && hides(getComputedStyle(el)) === after;
                            }
                            new MutationObserver(function(records) {
                                watch.dirtyAt = Date.now();
                                if (records.some(function(r) { return r.type === 'childList' || r.attributeName === 'role'; })) {
                                    watch.contentRoot = null;
                                }
                                if (records.some(changesContent)) watch.changed = watch.dirtyAt;
                            }).observe(document, {
                                subtree: true, childList: true, characterData: true,
                                attributes: true, attributeOldValue: true,
                                attributeFilter: ['style', 'class', 'hidden', 'open', 'aria-hidden', 'aria-expanded', 'role']
                            });
                            watch.observesDom = true;
                        } catch (e) {}
                        try {
                            new PerformanceObserver(function() { watch.loaded = Date.now(); })
                                .observe({ type: 'resource' });
                        } catch (e) {}
                        try { Object.defineProperty(window, '__orbitVisitWatch', { value: watch }); }
                        catch (e) { window.__orbitVisitWatch = watch; }
                    }
                    var now = Date.now();
                    var body = document.body;
                    // At most 128 text nodes per dirty poll. Sample across the page and give the
                    // article its own budget so a long navigation bar or footer cannot crowd it out.
                    function visibleSample() {
                        if (!body) return { key: '[]', readable: false };
                        if (!watch.contentRoot) {
                            watch.contentRoot = body.querySelector('main, [role="main"]') || body.querySelector('article') || body;
                        }
                        var pieces = [], seen = new Set(), chars = 0, range = document.createRange();
                        var left, slots, skipChrome;
                        function walk(node, reverse) {
                            if (!node || left-- <= 0 || slots <= 0) return;
                            if (node.nodeType === 3) {
                                var el = node.parentElement;
                                if (!el || !node.length || seen.has(node)) return;
                                seen.add(node);
                                slots--;
                                var head = node.substringData(0, 48);
                                var tail = node.substringData(Math.max(head.length, node.length - 48), 48);
                                var count = (head + tail).replace(/\s/g, '').length;
                                if (!count || getComputedStyle(el).visibility !== 'visible') return;
                                range.setStart(node, 0);
                                range.setEnd(node, head.length);
                                if (range.getBoundingClientRect().width <= 0) return;
                                pieces.push(node.length, head, tail);
                                chars += count;
                                return;
                            }
                            if (node.localName === 'script' || node.localName === 'style' || node.localName === 'template') return;
                            if (skipChrome && /^(header|nav|aside|footer)$/.test(node.localName)) return;
                            var children = (node.shadowRoot || node).childNodes;
                            for (var i = 0; children && i < children.length && left > 0 && slots > 0; i++) {
                                walk(children[reverse ? children.length - 1 - i : i], reverse);
                            }
                        }
                        function edges(root, cap, omitChrome) {
                            skipChrome = omitChrome;
                            for (var direction = 0; direction < 2; direction++) {
                                left = 3 * cap;
                                slots = cap;
                                walk(root, direction === 1);
                            }
                        }
                        function spread(root, cap) {
                            // The live collection supports indexed reads; no array of every text
                            // node or traversal of the whole document on each animated class change.
                            var elements = root.getElementsByTagName('*'), size = elements.length;
                            var count = Math.min(cap, size);
                            skipChrome = false;
                            for (var i = 0; i < count; i++) {
                                var at = count === 1 ? 0 : Math.round(i * (size - 1) / (count - 1));
                                left = 8;
                                slots = 1;
                                walk(elements[at], false);
                            }
                        }
                        var root = watch.contentRoot;
                        edges(body, 12, false);
                        edges(root, 20, root === body);
                        if (root !== body) spread(body, 21);
                        spread(root, root === body ? 64 : 43);
                        return { key: JSON.stringify(pieces), readable: chars >= 50 };
                    }
                    var text = -1;
                    if (!watch.observesDom) {
                        text = body ? (body.innerText || '').length : 0;
                    } else {
                        if (!watch.sample || watch.dirtyAt != null) {
                            var sample = visibleSample();
                            if (watch.sample && watch.sample.key !== sample.key) watch.changed = watch.dirtyAt;
                            watch.sample = sample;
                            watch.dirtyAt = null;
                        }
                        if (now - watch.changed >= $DOM_QUIET_MS && document.readyState === 'complete') {
                            // An inconclusive sample leaves the empty-page grace and download fallback in charge.
                            text = watch.sample.readable ? 50 : -1;
                        }
                    }
                    return JSON.stringify({
                        r: document.readyState,
                        t: text,
                        observesDom: !!watch.observesDom,
                        m: now - watch.changed,
                        n: now - watch.loaded
                    });
                } catch (e) {
                    return JSON.stringify({ r: 'error' });
                }
            })();
        """.trimIndent()

        private val REQUEST_ID = Regex("\"requestId\"\\s*:\\s*\"([^\"]+)\"")
        /** A fetch or XHR; the initiator's own "type" is never one of these. */
        private val DATA_REQUEST = Regex("\"type\"\\s*:\\s*\"(XHR|Fetch)\"")

        /** Whether two addresses are on the same site: scheme, host and port. */
        private fun sameOrigin(a: String, b: String): Boolean {
            val x = runCatching { android.net.Uri.parse(a) }.getOrNull() ?: return false
            val y = runCatching { android.net.Uri.parse(b) }.getOrNull() ?: return false
            fun port(uri: android.net.Uri): Int =
                    if (uri.port != -1) uri.port else when (uri.scheme?.lowercase()) { "http" -> 80; "https" -> 443; else -> -1 }
            val host = x.host ?: return false
            return x.scheme.equals(y.scheme, ignoreCase = true) && host.equals(y.host, ignoreCase = true) && port(x) == port(y)
        }

        /** The request a DevTools network event is about; read without parsing the whole event. */
        private fun requestIdOf(params: String): String? = REQUEST_ID.find(params)?.groupValues?.get(1)

        /**
         * The latest visits, by visit key, so their links can be followed: at most this many,
         * and at most [MAX_CACHED_VISIT_CHARS] characters of links, pictures and text in all.
         */
        private const val MAX_CACHED_VISITS = 40
        private const val MAX_CACHED_VISIT_CHARS = 4_000_000L
        /** Least recently used first. Guarded by itself. */
        private val visitCache = LinkedHashMap<String, VisitWebResultData>(16, 0.75f, true)

        private fun cachedVisit(visitKey: String): VisitWebResultData? = synchronized(visitCache) { visitCache[visitKey] }

        private fun cacheVisit(visitKey: String, visit: VisitWebResultData) {
            fun weight(entry: VisitWebResultData): Long =
                    entry.content.length.toLong() +
                            entry.links.sumOf { it.url.length.toLong() + it.text.length } +
                            entry.imageLinks.sumOf { it.length.toLong() }
            synchronized(visitCache) {
                visitCache[visitKey] = visit
                var total = visitCache.values.sumOf(::weight)
                val oldest = visitCache.entries.iterator()
                // The visit just made always stays.
                while ((visitCache.size > MAX_CACHED_VISITS || total > MAX_CACHED_VISIT_CHARS) && visitCache.size > 1 && oldest.hasNext()) {
                    val entry = oldest.next()
                    total -= weight(entry.value)
                    oldest.remove()
                }
            }
        }

        /** Full texts of long visits are kept in their own folder, the newest this many. */
        private const val MAX_SAVED_VISIT_FILES = 30

        /** A PDF is read up to this size and this many pages. */
        private const val MAX_PDF_BYTES = 50L * 1024 * 1024
        private const val MAX_PDF_PAGES = 300
        private const val MAX_PDF_TEXT = 2_000_000
        /** How long reading a PDF's text may take, and what PDFBox may hold in memory and on disk. */
        private const val PDF_READ_MS = 45_000L
        /** How long downloading a PDF may take, all redirects included. */
        private const val PDF_DOWNLOAD_MS = 60_000L
        private const val PDF_MEMORY_BYTES = 32L * 1024 * 1024
        private const val PDF_SCRATCH_BYTES = 256L * 1024 * 1024

        /** Whether a download is a PDF, by its type, its file name or its address. */
        private fun isPdf(url: String, mimeType: String?, fileName: String?): Boolean {
            if (mimeType?.contains("pdf", ignoreCase = true) == true) return true
            if (fileName?.substringBefore(';')?.trim('"', ' ')?.endsWith(".pdf", ignoreCase = true) == true) return true
            if (fileName?.contains(".pdf\"", ignoreCase = true) == true || fileName?.contains(".pdf;", ignoreCase = true) == true) return true
            return looksLikePdfAddress(url)
        }

        private fun looksLikePdfAddress(url: String): Boolean =
                runCatching { android.net.Uri.parse(url).path.orEmpty() }.getOrDefault("").endsWith(".pdf", ignoreCase = true)

        fun getCachedVisitResult(visitKey: String): VisitWebResultData? {
            if (visitKey.isBlank()) return null
            return cachedVisit(visitKey)
        }

        /** Each visit holds a WebView in memory; parallel calls wait here beyond this many. */
        private const val MAX_CONCURRENT_VISITS = 3
        private val visitSlots = kotlinx.coroutines.sync.Semaphore(MAX_CONCURRENT_VISITS)

        /**
         * Places taken by the floating buttons of visits running at once in the main app, so
         * side-by-side visits show their buttons one under another instead of on top of each other.
         */
        private val indicatorSlots = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

        private fun takeIndicatorSlot(): Int {
            var slot = 0
            while (!indicatorSlots.add(slot)) slot++
            return slot
        }

        /**
         * Main-app visits with a floating button, and the one whose page is open full screen.
         * Only one page opens full screen at a time; the other buttons hide while it is open.
         * Touched on the main thread only.
         */
        private val liveVisits = LinkedHashSet<StandardWebVisitTool>()
        private var expandedVisit: StandardWebVisitTool? = null
        /** How many buttons show at once, so each can mark its page when there are several. */
        private val liveVisitCount = mutableIntStateOf(0)

        /**
         * The visit works for an Orbit chat, so it shows no floating button and uses Orbit's
         * short wait. Read in the calling chat's tool context.
         */
        fun isQuietCaller(tool: AITool): Boolean =
            com.ai.assistance.operit.features.orbit.OrbitBrowserWatch.caller(
                com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserProfiles.callerChatId(tool)
            ) != null
    }

    // 创建OkHttpClient实例，配置超时
    private val client =
            OrbitNet.builder(OrbitNet.Feature.OTHER)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build()

    /** The visit's page, a WebView or an engine tab, kept for cleanup. */
    private var webViewReference: BrowserPage? = null
    private var overlayWindowManager: WindowManager? = null
    private var overlayComposeView: ComposeView? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null

    private var overlayLifecycleOwner: ServiceLifecycleOwner? = null

    private var indicatorComposeView: ComposeView? = null
    private var indicatorLayoutParams: WindowManager.LayoutParams? = null
    /** This visit's place in the column of floating buttons; -1 when it holds none. */
    private var indicatorSlot = -1
    /** The page's short site name, shown on the button when several visits run at once. */
    private var indicatorHost = ""
    /** The full address, read out by screen readers. */
    private var indicatorUrl = ""

    private fun releaseIndicatorSlot() {
        if (indicatorSlot >= 0) indicatorSlots.remove(indicatorSlot)
        indicatorSlot = -1
    }

    /** Shows this visit's button again after another page left full screen. */
    private fun restoreIndicator() {
        if (quietVisit || overlayComposeView == null || isExpandedState.value) return
        showIndicatorWindow()
        syncWebOverlayToIndicator()
    }

    private val isExpandedState = mutableStateOf(false)
    private val isExpandedByUserState = mutableStateOf(false)
    /** The running visit works for an Orbit chat, so no floating button shows for it. */
    @Volatile private var quietVisit = false

    /** Blocking entry for callers outside coroutines; tool calls go through [invokeSuspend]. */
    override fun invoke(tool: AITool): ToolResult =
        runBlocking(com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.toolRuntimeContextElement()) {
            invokeSuspend(tool)
        }

    override fun invokeAndStream(tool: AITool): kotlinx.coroutines.flow.Flow<ToolResult> =
        kotlinx.coroutines.flow.flow { emit(invokeSuspend(tool)) }

    /** Each visit has its own page, so visits run side by side (up to three load at once). */
    override fun supportsParallelCalls(tool: AITool): Boolean = true

    /**
     * Visits the page in the caller's coroutine, so stopping the turn closes the page at once
     * instead of waiting for it to load.
     */
    suspend fun invokeSuspend(tool: AITool): ToolResult {
        val url = tool.parameters.find { it.name == "url" }?.value
        val visitKey = tool.parameters.find { it.name == "visit_key" }?.value
        val linkNumberStr = tool.parameters.find { it.name == "link_number" }?.value
        val includeImageLinksParam = tool.parameters.find { it.name == "include_image_links" }?.value
        val headersParam = tool.parameters.find { it.name == "headers" }?.value
        val userAgentParam = tool.parameters.find { it.name == "user_agent" }?.value
        val userAgentPresetParam = tool.parameters.find { it.name == "user_agent_preset" }?.value

        val targetUrl = when {
            !visitKey.isNullOrBlank() && !linkNumberStr.isNullOrBlank() -> {
                val linkNumber = linkNumberStr.toIntOrNull()
                if (linkNumber == null) {
                    return ToolResult(tool.name, false, StringResultData(""), "Invalid link number.")
                }

                val cachedVisit = cachedVisit(visitKey)
                if (cachedVisit == null) {
                    return ToolResult(tool.name, false, StringResultData(""), "Invalid or expired visit key: visit the page again with its url.")
                }

                val link = cachedVisit.links.getOrNull(linkNumber - 1)
                if (link == null) {
                    return ToolResult(tool.name, false, StringResultData(""), "Link number out of bounds.")
                }
                link.url
            }
            !url.isNullOrBlank() -> url
            else -> {
                return ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = "Either 'url' or both 'visit_key' and 'link_number' must be provided."
                )
            }
        }

        fun parseHeaders(headersJson: String?): Map<String, String> {
            if (headersJson.isNullOrBlank()) return emptyMap()
            return try {
                val obj = JSONObject(headersJson)
                val keys = obj.keys()
                val result = mutableMapOf<String, String>()
                while (keys.hasNext()) {
                    val rawName = keys.next()
                    val rawValue = obj.optString(rawName, "")
                    val name = sanitizeHeaderName(rawName) ?: continue
                    val value = sanitizeHeaderValue(rawValue)
                    result[name] = value
                }
                result
            } catch (_: Exception) {
                emptyMap()
            }
        }

        fun resolveUserAgent(preset: String?, override: String?): String {
            if (!override.isNullOrBlank()) return override
            return when (preset?.trim()?.lowercase()) {
                "desktop", "pc", "default", "windows" -> USER_AGENT
                "android", "mobile_android", "mobile" -> USER_AGENT_MOBILE_ANDROID
                else -> USER_AGENT
            }
        }

        fun parseBoolean(raw: String?): Boolean {
            return when (raw?.trim()?.lowercase()) {
                "true", "1", "yes", "y", "on" -> true
                else -> false
            }
        }

        val includeImageLinks = parseBoolean(includeImageLinksParam)
        val fullPage = parseBoolean(tool.parameters.find { it.name == "full_page" }?.value)

        val targetUri = runCatching { android.net.Uri.parse(targetUrl) }.getOrNull()
        val targetScheme = targetUri?.scheme?.lowercase()
        if (targetScheme != "http" && targetScheme != "https") {
            return ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = "Unsupported URL scheme: ${targetScheme ?: "unknown"}"
            )
        }

        val headers = parseHeaders(headersParam)
        val resolvedUserAgent = resolveUserAgent(userAgentPresetParam, userAgentParam)

        return try {
            // An Orbit's visit runs without the floating button: Orbit puts nothing on the screen.
            val quiet = isQuietCaller(tool)
            // The visit shares the caller's browser logins, as its browser tabs do: an Orbit's own.
            val profile = BrowserProfiles.forCurrentCaller(context, tool)
            val pageContent = visitWebPage(targetUrl, headers, resolvedUserAgent, includeImageLinks, fullPage, quiet, profile)
            ToolResult(toolName = tool.name, success = true, result = pageContent, error = null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error visiting web page", e)

            ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = "Error visiting web page: ${e.message}"
            )
        }
    }

    @Composable
    private fun SearchingIndicator(
            host: String,
            url: String,
            number: Int,
            onToggleFullscreen: () -> Unit,
            onDragBy: (dx: Int, dy: Int) -> Unit
    ) {
        val transition = rememberInfiniteTransition(label = "indicator")
        val primaryColor = MaterialTheme.colorScheme.primary

        val bobbingDp =
                transition.animateFloat(
                        initialValue = -2f,
                        targetValue = 2f,
                        animationSpec =
                                infiniteRepeatable(
                                        animation = tween(durationMillis = 900, easing = LinearEasing),
                                        repeatMode = RepeatMode.Reverse
                                ),
                        label = "bobbing"
                )

        val wiggleDeg =
                transition.animateFloat(
                        initialValue = -8f,
                        targetValue = 8f,
                        animationSpec =
                                infiniteRepeatable(
                                        animation = tween(durationMillis = 1200, easing = LinearEasing),
                                        repeatMode = RepeatMode.Reverse
                                ),
                        label = "wiggle"
                )

        val pulse =
                transition.animateFloat(
                        initialValue = 0.96f,
                        targetValue = 1.04f,
                        animationSpec =
                                infiniteRepeatable(
                                        animation = tween(durationMillis = 1100, easing = LinearEasing),
                                        repeatMode = RepeatMode.Reverse
                                ),
                        label = "pulse"
                )

        Surface(
                shape = CircleShape,
                color = Color.Transparent,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                modifier =
                        Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                                .semantics { if (url.isNotBlank()) contentDescription = url }
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        onDragBy(dragAmount.x.roundToInt(), dragAmount.y.roundToInt())
                                    }
                                }
                                // The indicator window is removed immediately after expanding.
                                // Avoid starting a ripple animation on a view that is about to detach.
                                .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null
                                ) {
                                    onToggleFullscreen()
                                }
        ) {
            Box(
                    modifier =
                            Modifier
                                    .fillMaxSize()
                                    .scale(pulse.value)
                                    .drawBehind {
                                        val radius = size.minDimension / 2f
                                        drawCircle(
                                                brush =
                                                        Brush.radialGradient(
                                                                colors =
                                                                        listOf(
                                                                                Color.White.copy(alpha = 0.40f),
                                                                                primaryColor.copy(alpha = 0.16f),
                                                                                Color.Transparent
                                                                        ),
                                                                center = Offset(size.width * 0.30f, size.height * 0.28f),
                                                                radius = radius * 1.15f
                                                        ),
                                                radius = radius
                                        )

                                        drawCircle(
                                                color = Color.White.copy(alpha = 0.20f),
                                                radius = radius * 0.22f,
                                                center = Offset(size.width * 0.28f, size.height * 0.28f)
                                        )

                                        drawCircle(
                                                color = Color.White.copy(alpha = 0.08f),
                                                radius = radius * 0.90f,
                                                center = Offset(size.width * 0.55f, size.height * 0.62f)
                                        )
                                    }
                                    .border(
                                            width = 1.dp,
                                            color = Color.White.copy(alpha = 0.35f),
                                            shape = CircleShape
                                    ),
                    contentAlignment = Alignment.Center
            ) {
                if (liveVisitCount.intValue > 1 && host.isNotBlank()) {
                    // Several pages load at once: mark each button with its site's first letter.
                    Text(
                            // The number is the button's place in the column, top first, so two
                            // pages of the same site still read apart (G1, G2).
                            text = "${host.first().uppercase()}$number",
                            color = primaryColor,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            modifier = Modifier.offset(y = bobbingDp.value.dp)
                    )
                } else {
                    Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                            tint = primaryColor,
                            modifier =
                                    Modifier
                                            .size(22.dp)
                                            .offset(y = bobbingDp.value.dp)
                                            .rotate(wiggleDeg.value)
                    )
                }
            }
        }
    }

    override fun validateParameters(tool: AITool): ToolValidationResult {
        val url = tool.parameters.find { it.name == "url" }?.value
        val visitKey = tool.parameters.find { it.name == "visit_key" }?.value
        val linkNumber = tool.parameters.find { it.name == "link_number" }?.value

        val isUrlVisit = !url.isNullOrBlank()
        val isKeyVisit = !visitKey.isNullOrBlank() && !linkNumber.isNullOrBlank()

        return if (isUrlVisit || isKeyVisit) {
            ToolValidationResult(valid = true)
        } else {
            ToolValidationResult(valid = false, errorMessage = "Either 'url' or both 'visit_key' and 'link_number' must be provided.")
        }
    }

    /** Visit web page and extract content */
    private suspend fun visitWebPage(
        url: String, headers: Map<String, String>, userAgent: String, includeImageLinks: Boolean, fullPage: Boolean,
        quiet: Boolean = false, profile: String? = null,
    ): VisitWebResultData {
        // An address naming a PDF is read straight from the file; one that turns out not to be
        // a PDF is visited as a page.
        if (looksLikePdfAddress(url)) {
            readPdf(url, url, headers, userAgent, profile, onEngine = null, mustBePdf = false)?.let { return remember(it) }
        }
        // Use WebView to visit the page and extract content. The visit ends itself well before this;
        // the outer limit only catches a main thread that never ran it, so the tool can never hang.
        val extractedJson = visitSlots.withPermit {
            // Orbit (a quiet visit) has its own short wait; the main app keeps the display setting.
            val waitSeconds = if (quiet) {
                com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current().webWaitSeconds
            } else {
                DisplayPreferencesManager.getInstance(context).visitWebWaitSeconds.first()
            }.coerceIn(0, MAX_LAZY_WAIT_SECONDS)
            withTimeoutOrNull(totalBudgetMs(waitSeconds) + OUTER_SLACK_MS) {
                loadWebPageAndExtractContent(url, headers, userAgent, includeImageLinks, fullPage, waitSeconds, quiet, profile)
            } ?: errorJson("The page did not respond in time. Try again later or use another source.")
        }
        webVisitFailure(extractedJson)?.let { throw IOException(it) }
        // The address led to a PDF: the browser downloads it or shows it, and either way it is read from the file.
        if (extractedJson.startsWith("{\"pdf\"")) {
            val found = JSONObject(extractedJson)
            val pdfUrl = found.optString("pdf")
            val onEngine = if (found.has("engine")) found.optBoolean("engine") else null
            return remember(readPdf(pdfUrl, url, headers, userAgent, profile, onEngine, mustBePdf = true)!!)
        }

        return try {
            val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            val result = json.decodeFromString<ExtractedWebData>(extractedJson)
            remember(result.asVisit(url, includeImageLinks))
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error parsing extracted web content", e)
            // Fallback for old format or error
            withContext(Dispatchers.IO) {
                persistVisitContentIfNeeded(VisitWebResultData(url = url, title = "Error", content = extractedJson))
            }
        }
    }

    /** Gives a visit its key, keeps a long text in a file, and remembers it for following its links. */
    private suspend fun remember(resultData: VisitWebResultData): VisitWebResultData {
        val visitKey = UUID.randomUUID().toString()
        val compact = withContext(Dispatchers.IO) { persistVisitContentIfNeeded(resultData.copy(visitKey = visitKey)) }
        cacheVisit(visitKey, compact)
        return compact
    }

    /**
     * Downloads the PDF at [url] with the caller's browser logins and reads its text, page by
     * page. Null when [mustBePdf] is false and the address gives something else; failures throw.
     * Redirects are followed here, one hop at a time, so each address gets only its own site's
     * cookies, and the caller's [headers] go only to the site they were given for ([firstUrl]'s).
     */
    private suspend fun readPdf(
            url: String,
            firstUrl: String,
            headers: Map<String, String>,
            userAgent: String,
            profile: String?,
            onEngine: Boolean?,
            mustBePdf: Boolean,
    ): VisitWebResultData? = visitSlots.withPermit {
        val file = File(visitFilesDir(), "pdf_${UUID.randomUUID()}.pdf")
        try {
            // All hops together get one minute; stopping cancels the call under way.
            val address =
                    try {
                        withTimeout(PDF_DOWNLOAD_MS) {
                            var address = url
                            var hops = 0
                            while (true) {
                                val scheme = runCatching { android.net.Uri.parse(address).scheme?.lowercase() }.getOrNull()
                                if (scheme != "http" && scheme != "https") throw IOException("Cannot read the PDF at this address.")
                                val call = pdfClient.newCall(pdfRequest(address, firstUrl, headers, userAgent, profile, onEngine))
                                when (val outcome = cancellableCall(call) { response -> savePdf(response, file, mustBePdf) }) {
                                    is PdfFetch.Saved -> break
                                    is PdfFetch.NotPdf -> {
                                        if (!mustBePdf) return@withTimeout null
                                        throw IOException("The address gave a file that is not a PDF, which visit_web cannot read.")
                                    }
                                    is PdfFetch.Redirect -> {
                                        if (++hops > 10) throw IOException("The PDF address redirects too many times.")
                                        address = outcome.location
                                    }
                                }
                            }
                            address
                        }
                    } catch (e: TimeoutCancellationException) {
                        // The caller's own time running out is passed on as it is.
                        currentCoroutineContext().ensureActive()
                        throw IOException("The PDF took longer than a minute to download.")
                    } ?: return@withPermit null
            withContext(Dispatchers.IO) { pdfText(address, file) }
        } finally {
            file.delete()
        }
    }

    private sealed class PdfFetch {
        object Saved : PdfFetch()
        object NotPdf : PdfFetch()
        class Redirect(val location: String) : PdfFetch()
    }

    /** Ends reading a PDF page early: "time", "size" or "cancelled". */
    private class PdfStop(reason: String) : RuntimeException(reason)

    /** One hop's request: the browser's cookies for this address, the caller's headers on their own site only. */
    private fun pdfRequest(
            address: String,
            firstUrl: String,
            headers: Map<String, String>,
            userAgent: String,
            profile: String?,
            onEngine: Boolean?,
    ): okhttp3.Request {
        val request = okhttp3.Request.Builder().url(address).header("User-Agent", userAgent)
        val ownSite = sameOrigin(address, firstUrl)
        if (ownSite) headers.forEach { (name, value) -> request.header(name, value) }
        if (!ownSite || headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            val owner = profile ?: BrowserProfiles.MAIN
            val cookie =
                    runCatching {
                        if (onEngine == null) BrowserProfiles.cookieFor(owner, address) else BrowserProfiles.cookieFor(owner, address, onEngine)
                    }.getOrNull()
            if (!cookie.isNullOrBlank()) request.header("Cookie", cookie)
        }
        return request.build()
    }

    /**
     * Saves a PDF response to [file]. The first bytes decide: a file that does not start with
     * "%PDF" is not read further, whatever its type or size.
     */
    private fun savePdf(response: okhttp3.Response, file: File, mustBePdf: Boolean): PdfFetch {
        if (response.isRedirect) {
            val location = response.header("Location")?.let { response.request.url.resolve(it)?.toString() }
                    ?: throw IOException("The PDF address redirects nowhere.")
            return PdfFetch.Redirect(location)
        }
        if (!response.isSuccessful) {
            if (!mustBePdf) return PdfFetch.NotPdf
            throw IOException("The PDF could not be downloaded (HTTP ${response.code}).")
        }
        val body = response.body ?: throw IOException("The PDF download was empty.")
        val input = java.io.BufferedInputStream(body.byteStream())
        input.mark(8)
        val head = ByteArray(5)
        var headLength = 0
        while (headLength < head.size) {
            val read = input.read(head, headLength, head.size - headLength)
            if (read < 0) break
            headLength += read
        }
        if (headLength < 5 || String(head, Charsets.ISO_8859_1) != "%PDF-") return PdfFetch.NotPdf
        if (body.contentLength() > MAX_PDF_BYTES) throw IOException("The PDF is larger than 50 MB; visit_web cannot read it.")
        input.reset()
        file.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_PDF_BYTES) throw IOException("The PDF is larger than 50 MB; visit_web cannot read it.")
                output.write(buffer, 0, read)
            }
        }
        return PdfFetch.Saved
    }

    /**
     * Runs [call] and hands its response to [use] on an IO thread, closing it after. Stopping the
     * caller cancels the call, which also ends a read waiting on the network.
     */
    private suspend fun <T> cancellableCall(call: okhttp3.Call, use: (okhttp3.Response) -> T): T = coroutineScope {
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        // Started at once, so it is waiting before the request goes out.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) call.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) { call.execute().use(use) }
        } finally {
            finished.set(true)
            watcher.cancel()
        }
    }

    /**
     * The PDF's text, a heading for each page, saying which pages had none. At most
     * [MAX_PDF_PAGES] pages, [MAX_PDF_TEXT] characters and [PDF_READ_MS] of reading.
     */
    private fun CoroutineScope.pdfText(url: String, file: File): VisitWebResultData {
        val startedAt = android.os.SystemClock.uptimeMillis()
        val document =
                try {
                    com.tom_roush.pdfbox.pdmodel.PDDocument.load(
                            file,
                            com.tom_roush.pdfbox.io.MemoryUsageSetting.setupMixed(PDF_MEMORY_BYTES, PDF_SCRATCH_BYTES)
                    )
                } catch (e: com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) {
                    throw IOException("The PDF is password protected.")
                } catch (e: IOException) {
                    throw IOException("The PDF could not be opened: ${e.message}")
                }
        document.use { doc ->
            val pageCount = doc.numberOfPages
            val text = StringBuilder()
            val job = coroutineContext[Job]
            // Stops a page as it is read once time is up, the caller stopped, or the text is long enough.
            val stripper =
                    object : com.tom_roush.pdfbox.text.PDFTextStripper() {
                        var charsLeft = MAX_PDF_TEXT
                        // Every drawing step of the page, pictures and shapes too, looks at the clock.
                        override fun processOperator(
                                operator: com.tom_roush.pdfbox.contentstream.operator.Operator,
                                operands: MutableList<com.tom_roush.pdfbox.cos.COSBase>
                        ) {
                            if (job?.isActive == false) throw PdfStop("cancelled")
                            if (android.os.SystemClock.uptimeMillis() - startedAt > PDF_READ_MS) throw PdfStop("time")
                            super.processOperator(operator, operands)
                        }

                        override fun processTextPosition(position: com.tom_roush.pdfbox.text.TextPosition) {
                            if (job?.isActive == false) throw PdfStop("cancelled")
                            if (android.os.SystemClock.uptimeMillis() - startedAt > PDF_READ_MS) throw PdfStop("time")
                            charsLeft -= position.unicode?.length ?: 0
                            if (charsLeft < 0) throw PdfStop("size")
                            super.processTextPosition(position)
                        }
                    }
            val emptyPages = mutableListOf<Int>()
            var pagesRead = 0
            var stoppedBy: String? = null
            for (page in 1..minOf(pageCount, MAX_PDF_PAGES)) {
                ensureActive()
                if (android.os.SystemClock.uptimeMillis() - startedAt > PDF_READ_MS) {
                    stoppedBy = "[Stopped after page $pagesRead of $pageCount: the PDF takes too long to read]"
                    break
                }
                stripper.startPage = page
                stripper.endPage = page
                stripper.charsLeft = MAX_PDF_TEXT - text.length
                val pageText =
                        try {
                            stripper.getText(doc).trim()
                        } catch (stop: PdfStop) {
                            ensureActive()
                            stoppedBy =
                                    if (stop.message == "size") "[PDF text cut at 2,000,000 characters, in page $page of $pageCount]"
                                    else "[Stopped in page $page of $pageCount: the PDF takes too long to read]"
                            break
                        }
                pagesRead = page
                if (pageText.isEmpty()) {
                    emptyPages += page
                    continue
                }
                if (text.isNotEmpty()) text.append("\n\n")
                text.append("## Page ").append(page).append("\n\n").append(pageText)
                if (text.length > MAX_PDF_TEXT) {
                    text.setLength(MAX_PDF_TEXT)
                    stoppedBy = "[PDF text cut at 2,000,000 characters, in page $page of $pageCount]"
                    break
                }
            }
            if (stoppedBy == null && pageCount > MAX_PDF_PAGES) stoppedBy = "[Only the first $MAX_PDF_PAGES of $pageCount pages are read]"
            val notes = buildList {
                // Only pages read to their end and found empty say anything about scans.
                if (text.isBlank() && emptyPages.isNotEmpty()) {
                    add("[No text in the ${if (pagesRead == pageCount) "PDF" else "first $pagesRead pages"}; it is probably scanned images]")
                } else if (emptyPages.isNotEmpty()) {
                    add("[No text on page ${pageRanges(emptyPages)}; probably scanned images]")
                }
                stoppedBy?.let { add(it) }
            }
            val info = doc.documentInformation
            val fileName = runCatching { android.net.Uri.parse(url).lastPathSegment }.getOrNull()
            return VisitWebResultData(
                    url = url,
                    title = info?.title?.trim()?.takeIf { it.isNotEmpty() }?.take(500) ?: fileName?.takeIf { it.isNotBlank() } ?: "PDF",
                    content = (notes + text.toString()).filter { it.isNotBlank() }.joinToString("\n\n"),
                    metadata = buildMap {
                        put("type", "PDF")
                        put("pages", pageCount.toString())
                        info?.author?.trim()?.takeIf { it.isNotEmpty() }?.let { put("author", it.take(200)) }
                    }
            )
        }
    }

    /** "3, 7-9, 12": the pages as runs, at most 20 of them. */
    private fun pageRanges(pages: List<Int>): String {
        val runs = mutableListOf<String>()
        var start = pages.first()
        var end = start
        for (page in pages.drop(1) + Int.MIN_VALUE) {
            if (page == end + 1) {
                end = page
                continue
            }
            runs += if (start == end) "$start" else "$start-$end"
            start = page
            end = page
        }
        return if (runs.size > 20) runs.take(20).joinToString(", ") + " and more" else runs.joinToString(", ")
    }

    /** Redirects are followed by hand in [readPdf], so each hop's cookies and headers are its own. */
    private val pdfClient by lazy {
        client.newBuilder().callTimeout(60, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    }
    /** Where long visit texts and PDFs being read are kept; cleared when the app starts. */
    private fun visitFilesDir(): File = File(OperitPaths.cleanOnExitInternalDir(context), "visit_web").apply { mkdirs() }

    private fun persistVisitContentIfNeeded(resultData: VisitWebResultData): VisitWebResultData {
        val fullContent = resultData.content
        if (fullContent.length <= MAX_INLINE_VISIT_CONTENT_CHARS) {
            return resultData
        }

        val outputFile = writeVisitResultToFile(resultData)
        val preview = buildInlineContentPreview(fullContent, outputFile.absolutePath)

        return resultData.copy(
                content = preview,
                contentSavedTo = outputFile.absolutePath,
                contentTruncated = true,
                originalContentLength = fullContent.length
        )
    }

    private fun writeVisitResultToFile(resultData: VisitWebResultData): File {
        val outputDir = visitFilesDir()
        val host =
                runCatching { android.net.Uri.parse(resultData.url).host.orEmpty() }
                        .getOrDefault("")
                        .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                        .trim('_')
                        .ifBlank { "page" }
        val file =
                File(
                        outputDir,
                        "visit_web_${host}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.txt"
                )
        file.writeText(buildFullVisitResultText(resultData), Charsets.UTF_8)
        // Only the newest texts are kept; a PDF being read is not one of them.
        outputDir.listFiles { saved -> saved.name.startsWith("visit_web_") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_SAVED_VISIT_FILES)
                ?.forEach { it.delete() }
        return file
    }

    private fun buildInlineContentPreview(fullContent: String, savedPath: String): String {
        // Cut inside a code block, the block is closed so the note below is not read as code.
        val preview = closeOpenFence(
                fullContent.take(MAX_INLINE_VISIT_CONTENT_PREVIEW_CHARS).trimEnd(),
                MAX_INLINE_VISIT_CONTENT_PREVIEW_CHARS + 200
        )
        val note = "\n\n[Content truncated. Full content saved to file: $savedPath]"
        return preview + note
    }

    /**
     * Closes a code fence left open in [text], under the indent or quote marks it opened with.
     * When the closing line would take the text past [most], the text ends before the block.
     */
    private fun closeOpenFence(text: String, most: Int): String {
        var open: String? = null
        var lead = ""
        var openedAt = 0
        for (fence in OPEN_FENCE_LINE.findAll(text)) {
            val marks = fence.groupValues[2]
            val rest = fence.groupValues[3]
            val opened = open
            if (opened == null) {
                // A fence's info string holds no backticks; such a line is inline code.
                if ('`' !in rest) {
                    open = marks
                    lead = fence.groupValues[1]
                    openedAt = fence.range.first
                }
            } else if (marks.length >= opened.length && rest.isBlank()) {
                open = null
            }
        }
        val opened = open ?: return text
        if (text.length + 1 + lead.length + opened.length <= most) return text + "\n" + lead + opened
        return text.substring(0, openedAt).trimEnd()
    }

    private fun buildFullVisitResultText(resultData: VisitWebResultData): String {
        val sb = StringBuilder()

        resultData.visitKey?.let { sb.appendLine("Visit key: $it") }
        if (resultData.title.isNotBlank()) {
            sb.appendLine("Title: ${resultData.title}")
        }
        sb.appendLine("URL: ${resultData.url}")

        if (resultData.metadata.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("Metadata:")
            resultData.metadata.forEach { (key, value) ->
                sb.appendLine("$key: $value")
            }
        }

        if (resultData.links.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("Results:")
            resultData.links.forEachIndexed { index, link ->
                sb.appendLine("[${index + 1}] ${link.text}")
                sb.appendLine("    URL: ${link.url}")
            }
        }

        if (resultData.imageLinks.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("Images:")
            resultData.imageLinks.forEachIndexed { index, link ->
                val name = link.substringAfterLast('/').substringBefore('?').ifBlank { "image" }
                sb.appendLine("[${index + 1}] $name")
                sb.appendLine("    URL: $link")
            }
        }

        sb.appendLine()
        sb.appendLine("Content:")
        sb.append(resultData.content)

        return sb.toString()
    }

    /** 使用WebView加载页面并提取内容 */
    private suspend fun loadWebPageAndExtractContent(
            url: String,
            headers: Map<String, String>,
            userAgent: String,
            includeImageLinks: Boolean,
            fullPage: Boolean,
            waitSeconds: Int,
            quiet: Boolean = false,
            profile: String? = null,
    ): String {
        return suspendCancellableCoroutine { continuation ->
            AppLogger.d(TAG, "Starting to load web page: ${siteForLog(url)}")
            // Set once the visit has ended, either way, so a late cleanup never runs twice.
            var run: VisitRun? = null

            // 确保UI操作在主线程上执行
            Handler(Looper.getMainLooper()).post {
                if (!continuation.isActive) return@post
                try {
                    val windowManager =
                            context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    overlayWindowManager = windowManager

                    // 创建生命周期管理器
                    val lifecycleOwner =
                            ServiceLifecycleOwner().apply {
                                handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
                                handleLifecycleEvent(Lifecycle.Event.ON_START)
                                handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                            }

                    overlayLifecycleOwner = lifecycleOwner
                    isExpandedState.value = false
                    isExpandedByUserState.value = false
                    quietVisit = quiet
                    indicatorHost = runCatching { android.net.Uri.parse(url).host.orEmpty() }
                        .getOrDefault("")
                        .removePrefix("www.")
                    indicatorUrl = url

                    if (indicatorLayoutParams == null) {
                        indicatorLayoutParams = createIndicatorLayoutParams()
                    }

                    val params = setupWindowParams()
                    overlayLayoutParams = params

                    val composeView =
                            ComposeView(context).apply {
                                // 设置视图组合策略
                                setViewCompositionStrategy(
                                        ViewCompositionStrategy.DisposeOnDetachedFromWindow
                                )

                                // 使用自定义的生命周期所有者
                                setViewTreeLifecycleOwner(lifecycleOwner)
                                setViewTreeViewModelStoreOwner(lifecycleOwner)
                                setViewTreeSavedStateRegistryOwner(lifecycleOwner)
                            }
                    overlayComposeView = composeView

                    // The built-in engine runs the page off screen at the phone's size, so its
                    // scripts and lazy parts work as in a shown tab; the WebView is the fallback.
                    val enginePage = profile?.let { openEnginePage(it, userAgent) }
                    if (enginePage != null) webViewReference = enginePage

                    val visit = VisitRun(includeImageLinks, fullPage, waitSeconds) { content ->
                                    AppLogger.d(TAG, "Content extracted, length: ${content.length}")

                                    // 在完成内容提取后进行资源清理
                                    try {
                                        // 清理生命周期资源
                                        lifecycleOwner.handleLifecycleEvent(
                                                Lifecycle.Event.ON_PAUSE
                                        )
                                        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                                        lifecycleOwner.handleLifecycleEvent(
                                                Lifecycle.Event.ON_DESTROY
                                        )

                                        // 清理WebView. A WebView whose page crashed may refuse some calls;
                                        // the content is still good, so that must not lose it.
                                        try {
                                            cleanupWebView(webViewReference)
                                        } catch (e: Exception) {
                                            AppLogger.w(TAG, "Error cleaning up WebView: ${e.message}")
                                        }

                                        removeIndicatorWindow()

                                        // 清理Compose View并移除窗口
                                        CoroutineScope(Dispatchers.Main).launch {
                                            // 首先设置内容为空，释放组合资源
                                            composeView.setContent {}

                                            // 使用try-catch以确保即使移除窗口失败也能继续
                                            try {
                                                windowManager.removeView(composeView)
                                                AppLogger.d(TAG, "ComposeView removed from window")
                                            } catch (e: Exception) {
                                                AppLogger.e(
                                                        TAG,
                                                        "Error removing ComposeView: ${e.message}"
                                                )
                                            }

                                            if (overlayComposeView === composeView) {
                                                overlayComposeView = null
                                                overlayWindowManager = null
                                                overlayLayoutParams = null
                                                overlayLifecycleOwner = null
                                            }

                                            // 恢复协程
                                            if (continuation.isActive) {
                                                continuation.resume(content)
                                            }
                                        }
                                    } catch (e: Exception) {
                                        AppLogger.e(TAG, "Error cleaning up resources: ${e.message}")
                                        if (continuation.isActive) {
                                            continuation.resume(content)
                                        }
                                    }
                    }
                    run = visit

                    composeView.setContent {
                        WebVisitUI(
                                url = url,
                                headers = headers,
                                userAgent = userAgent,
                                visit = visit,
                                enginePage = enginePage,
                                profile = profile,
                                onPageCreated = { page ->
                                    // Kept for cleanup.
                                    webViewReference = page
                                    visit.attach(page)
                                },
                                isExpanded = isExpandedState,
                                onMinimizeRequested = {
                                    setExpanded(false)
                                }
                        )
                    }

                    try {
                        windowManager.addView(composeView, params)
                        AppLogger.d(TAG, "Web browser window added")

                        if (!quiet) showIndicatorWindow()
                        visit.start()

                        // 添加取消回调以处理协程取消
                        continuation.invokeOnCancellation {
                            // 确保在主线程上执行UI操作
                            Handler(Looper.getMainLooper()).post {
                                // Already finished and cleaned up: nothing is left to remove.
                                if (!visit.stop()) return@post
                                try {
                                    // 清理生命周期资源
                                    lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                                    lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                                    lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)

                                    // 清理WebView资源
                                    // A failing cleanup must not keep the button and its place.
                                    try {
                                        cleanupWebView(webViewReference)
                                    } catch (e: Exception) {
                                        AppLogger.w(TAG, "Error cleaning up WebView on cancellation: ${e.message}")
                                    }

                                    removeIndicatorWindow()

                                    // 移除视图
                                    composeView.setContent {}
                                    windowManager.removeView(composeView)
                                    AppLogger.d(TAG, "Web browser window removed on cancellation")
                                    if (overlayComposeView === composeView) {
                                        overlayComposeView = null
                                        overlayWindowManager = null
                                        overlayLayoutParams = null
                                        overlayLifecycleOwner = null
                                    }
                                } catch (e: Exception) {
                                    AppLogger.e(TAG, "Error removing view on cancellation: ${e.message}")
                                }
                            }
                        }
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Error showing web browser: ${e.message}")
                        visit.stop()
                        runCatching { cleanupWebView(webViewReference) }
                        removeIndicatorWindow()
                        // The page's window may be up already (the button's failed): take it down too.
                        runCatching {
                            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                            composeView.setContent {}
                        }
                        runCatching { windowManager.removeView(composeView) }
                        if (overlayComposeView === composeView) {
                            overlayComposeView = null
                            overlayWindowManager = null
                            overlayLayoutParams = null
                            overlayLifecycleOwner = null
                        }
                        if (continuation.isActive) continuation.resume(errorJson("Error displaying web browser: ${e.message}"))
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error in loadWebPageAndExtractContent: ${e.message}")
                    run?.stop()
                    runCatching { cleanupWebView(webViewReference) }
                    removeIndicatorWindow()
                    if (continuation.isActive) continuation.resume(errorJson("General error: ${e.message}"))
                }
            }
        }
    }

    /** Setup window parameters for the WebView dialog */
    private fun setupWindowParams(): WindowManager.LayoutParams {
        val displayMetrics = context.resources.displayMetrics

        return WindowManager.LayoutParams().apply {
            // Set window type
            type =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        WindowManager.LayoutParams.TYPE_PHONE
                    }

            // Important: Do not set FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE
            // as they would prevent interaction with the WebView
            flags =
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

            // Make window transparent to properly display the Compose UI
            format = PixelFormat.TRANSLUCENT

            val compactSizePx = (displayMetrics.density * 1f).toInt().coerceAtLeast(1)
            width = compactSizePx
            height = compactSizePx

            gravity = Gravity.TOP or Gravity.START

            val indicatorParams = indicatorLayoutParams
            if (indicatorParams != null) {
                x = indicatorParams.x
                y = indicatorParams.y
            }
        }
    }

    private fun createIndicatorLayoutParams(): WindowManager.LayoutParams {
        val displayMetrics = context.resources.displayMetrics
        val density = displayMetrics.density
        val sizePx = (density * 40f).roundToInt().coerceAtLeast(1)
        // An Orbit visit shows no button, so it takes no place in the column.
        if (indicatorSlot < 0 && !quietVisit) indicatorSlot = takeIndicatorSlot()
        val slot = indicatorSlot.coerceAtLeast(0)

        return WindowManager.LayoutParams(
                sizePx,
                sizePx,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val safeMargin = (density * 16f).roundToInt()
            x = safeMargin
            // Visits running at the same time stack their buttons downward.
            y = safeMargin + slot * (sizePx + (density * 8f).roundToInt())
        }
    }

    private fun showIndicatorWindow() {
        val windowManager = overlayWindowManager ?: return
        val lifecycleOwner = overlayLifecycleOwner ?: return
        if (indicatorComposeView != null) return
        // Registered first, so a visit started while another page is full screen gets its button
        // back when that page closes.
        if (liveVisits.add(this)) liveVisitCount.intValue = liveVisits.size
        // Another page is open full screen: this button comes back when it closes.
        if (expandedVisit != null && expandedVisit !== this) return

        val params = indicatorLayoutParams ?: createIndicatorLayoutParams().also { indicatorLayoutParams = it }

        val view =
                ComposeView(context).apply {
                    setBackgroundColor(AndroidColor.TRANSPARENT)
                    setViewCompositionStrategy(
                            ViewCompositionStrategy.DisposeOnDetachedFromWindow
                    )

                    // 使用自定义的生命周期所有者
                    setViewTreeLifecycleOwner(lifecycleOwner)
                    setViewTreeViewModelStoreOwner(lifecycleOwner)
                    setViewTreeSavedStateRegistryOwner(lifecycleOwner)
                    setContent {
                        MaterialTheme {
                            SearchingIndicator(
                                    host = indicatorHost,
                                    url = indicatorUrl,
                                    number = indicatorSlot.coerceAtLeast(0) + 1,
                                    onToggleFullscreen = { setExpanded(true) },
                                    onDragBy = { dx, dy -> moveIndicatorBy(dx, dy) }
                            )
                        }
                    }
                }

        indicatorComposeView = view
        windowManager.addView(view, params)
    }

    private fun hideIndicatorWindow() {
        val windowManager = overlayWindowManager
        val view = indicatorComposeView
        if (windowManager != null && view != null) {
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error removing indicator view: ${e.message}")
            }
        }
        indicatorComposeView = null
    }

    private fun removeIndicatorWindow() {
        val windowManager = overlayWindowManager
        val view = indicatorComposeView
        if (windowManager != null && view != null) {
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error removing indicator view: ${e.message}")
            }
        }
        indicatorComposeView = null
        indicatorLayoutParams = null
        releaseIndicatorSlot()
        if (liveVisits.remove(this)) liveVisitCount.intValue = liveVisits.size
        if (expandedVisit === this) {
            expandedVisit = null
            // One button that cannot come back must not keep this visit's own window up.
            liveVisits.toList().forEach { it.restoreIndicatorSafely() }
        }
    }

    /** [restoreIndicator], where one button that cannot come back stops nothing else. */
    private fun restoreIndicatorSafely() {
        runCatching { restoreIndicator() }
                .onFailure { AppLogger.w(TAG, "Could not show a visit's button again: ${it.message}") }
    }

    private fun moveIndicatorBy(dx: Int, dy: Int) {
        val windowManager = overlayWindowManager ?: return
        val view = indicatorComposeView ?: return
        val params = indicatorLayoutParams ?: return

        val displayMetrics = context.resources.displayMetrics
        val maxX = (displayMetrics.widthPixels - params.width).coerceAtLeast(0)
        val maxY = (displayMetrics.heightPixels - params.height).coerceAtLeast(0)

        params.x = (params.x + dx).coerceIn(0, maxX)
        params.y = (params.y + dy).coerceIn(0, maxY)

        indicatorLayoutParams = params
        windowManager.updateViewLayout(view, params)
        syncWebOverlayToIndicator()
    }

    private fun syncWebOverlayToIndicator() {
        if (isExpandedState.value) return
        val windowManager = overlayWindowManager ?: return
        val view = overlayComposeView ?: return
        val overlayParams = overlayLayoutParams ?: return
        val indicatorParams = indicatorLayoutParams ?: return

        overlayParams.x = indicatorParams.x
        overlayParams.y = indicatorParams.y
        overlayLayoutParams = overlayParams
        if (view.windowToken != null) {
            windowManager.updateViewLayout(view, overlayParams)
        }
    }

    private fun setExpanded(expanded: Boolean) {
        if (expanded) {
            // One page full screen at a time: close the one already open, hide the other buttons.
            val previous = expandedVisit
            if (previous != null && previous !== this) previous.setExpanded(false)
            expandedVisit = this
            liveVisits.filter { it !== this }.forEach { it.hideIndicatorWindow() }
        } else if (expandedVisit === this) {
            expandedVisit = null
        }
        isExpandedState.value = expanded
        isExpandedByUserState.value = expanded
        updateOverlayWindowLayout()
        if (!expanded) liveVisits.filter { it !== this }.forEach { it.restoreIndicatorSafely() }
    }

    private fun updateOverlayWindowLayout() {
        val windowManager = overlayWindowManager ?: return
        val view = overlayComposeView ?: return
        val params = (overlayLayoutParams ?: (view.layoutParams as? WindowManager.LayoutParams)) ?: return

        val displayMetrics = context.resources.displayMetrics
        val expanded = isExpandedState.value

        if (expanded) {
            params.width = WindowManager.LayoutParams.MATCH_PARENT
            params.height = WindowManager.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.CENTER
            params.x = 0
            params.y = 0
            params.flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            hideIndicatorWindow()
        } else {
            val compactSizePx = (displayMetrics.density * 1f).toInt().coerceAtLeast(1)
            params.width = compactSizePx
            params.height = compactSizePx
            params.gravity = Gravity.TOP or Gravity.START
            params.flags =
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

            if (indicatorComposeView == null && !quietVisit) {
                showIndicatorWindow()
            }

            val indicatorParams = indicatorLayoutParams
            if (indicatorParams != null) {
                params.x = indicatorParams.x
                params.y = indicatorParams.y
            }
        }

        overlayLayoutParams = params
        if (view.windowToken != null) {
            windowManager.updateViewLayout(view, params)
        }
    }

    /** Closes the visit's page: an engine tab closes itself, a WebView is emptied and destroyed. */
    private fun cleanupWebView(page: BrowserPage?) {
        if (page is EngineBrowserPage) {
            page.events = null
            page.devTools.eventListener = null
            page.destroy()
            return
        }
        (page as? WebViewBrowserPage)?.webView?.apply {
            // 先停止加载
            stopLoading()

            // 清理WebView状态
            clearHistory()
            clearCache(true)
            clearFormData()
            clearSslPreferences()

            // 清理JavaScript状态
            evaluateJavascript("javascript:void(0);", null)

            // 加载空白页以释放资源
            loadUrl("about:blank")

            // 暂停WebView
            onPause()

            // 移除回调和消息
            handler?.removeCallbacksAndMessages(null)

            // 销毁WebView
            destroy()
        }

        // 请求GC回收资源
        System.gc()
    }

    /** Compose UI for the web browser. It only shows the visit; [VisitRun] decides when it ends. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun WebVisitUI(
            url: String,
            headers: Map<String, String>,
            userAgent: String,
            visit: VisitRun,
            enginePage: EngineBrowserPage?,
            profile: String?,
            onPageCreated: (BrowserPage) -> Unit,
            isExpanded: State<Boolean>,
            onMinimizeRequested: () -> Unit
    ) {
        val currentUrl = remember { mutableStateOf(url) } // 当前URL
        val pageTitle = remember { mutableStateOf("") } // 页面标题
        val hasSslError = remember { mutableStateOf(false) }
        // Seconds left while waiting for lazy content, for the status line only.
        val secondsLeft = remember { mutableStateOf(0) }
        val phase = visit.phase.value
        LaunchedEffect(phase) {
            while (visit.phase.value == VisitPhase.WAITING) {
                secondsLeft.value =
                        ((visit.waitEndsAt - android.os.SystemClock.uptimeMillis() + 999) / 1000).toInt().coerceAtLeast(0)
                delay(250)
            }
        }

        MaterialTheme {
            Box(
                    modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center
            ) {
                Card(
                        modifier =
                                Modifier.fillMaxWidth(0.99f).fillMaxHeight(0.97f),
                        shape = RoundedCornerShape(18.dp),
                        elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
                ) {
                    Column(
                            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val statusText =
                                when (phase) {
                                    VisitPhase.LOADING -> context.getString(R.string.webvisit_status_loading_page)
                                    VisitPhase.READING -> context.getString(R.string.webvisit_status_waiting_extraction)
                                    VisitPhase.WAITING -> context.getString(R.string.webvisit_status_extracting, secondsLeft.value)
                                    VisitPhase.DONE -> context.getString(R.string.webvisit_status_waiting_extraction)
                                }

                        // Header
                        Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                    text = context.getString(R.string.webvisit_title),
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                            )

                            Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                        text = statusText,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }

                        // URL info
                        Box(
                                modifier =
                                        Modifier.fillMaxWidth()
                                                .border(
                                                        width = 1.dp,
                                                        color = MaterialTheme.colorScheme.outlineVariant,
                                                        shape = RoundedCornerShape(10.dp)
                                                )
                                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (hasSslError.value) {
                                        Surface(
                                                shape = RoundedCornerShape(999.dp),
                                                color = Color(0xFFFFE6CC)
                                        ) {
                                            Text(
                                                    text = stringResource(R.string.web_ssl_error_badge),
                                                    fontSize = 11.sp,
                                                    color = Color(0xFF7A3E00),
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                    }

                                    Text(
                                            text = currentUrl.value,
                                            fontSize = 13.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f)
                                    )
                                }

                                if (pageTitle.value.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                            text = pageTitle.value,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // The page: an engine tab already made, or a WebView made here.
                        AndroidView(
                                factory = { context ->
                                    if (enginePage != null) {
                                        enginePage.events = visitEvents(url, enginePage, visit, currentUrl, pageTitle, hasSslError)
                                        onPageCreated(enginePage)
                                        enginePage.loadUrl(url, headers)
                                        return@AndroidView FixedSizePageFrame(context, enginePage.view)
                                    }
                                    val refused = {
                                        visit.fail("This Orbit's browser logins cannot open right now. Try again later.")
                                    }
                                    createOptimizedWebView(context, url, userAgent, headers, profile, refused) { webView ->
                                        // Register created WebView instance for later cleanup
                                        onPageCreated(WebViewBrowserPage(webView))
                                        webView.setDownloadListener { downloadUrl, _, disposition, mimeType, _ ->
                                            visit.onDownload(downloadUrl, mimeType, disposition)
                                        }

                                        webView.webViewClient =
                                                object : WebViewClient() {
                                                    override fun onPageStarted(
                                                            view: WebView,
                                                            startedUrl: String,
                                                            favicon: android.graphics.Bitmap?
                                                    ) {
                                                        super.onPageStarted(view, startedUrl, favicon)
                                                        currentUrl.value = startedUrl
                                                        hasSslError.value = false
                                                        visit.onPageStarted()
                                                    }

                                                    override fun onPageFinished(
                                                            view: WebView,
                                                            loadedUrl: String
                                                    ) {
                                                        super.onPageFinished(view, loadedUrl)
                                                        AppLogger.d(TAG, "Loaded URL: ${siteForLog(loadedUrl)}")
                                                        currentUrl.value = loadedUrl
                                                        pageTitle.value = view.title ?: ""

                                                        // Google's block page never lets a robot through; say so at once.
                                                        if (loadedUrl.contains("google.com/sorry/index")) {
                                                            AppLogger.d(TAG, "Google CAPTCHA page detected, returning error.")
                                                            visit.fail("Google blocked this visit with a CAPTCHA. Try again later or use another source.")
                                                            return
                                                        }
                                                        visit.onPageFinished()
                                                    }

                                                    override fun shouldOverrideUrlLoading(
                                                            view: WebView,
                                                            request: WebResourceRequest
                                                    ): Boolean {
                                                        val uri = request.url
                                                        val newUrl = uri.toString()
                                                        AppLogger.d(TAG, "URL变化: ${siteForLog(newUrl)}")

                                                        val scheme = uri.scheme?.lowercase()
                                                        if (scheme != "http" && scheme != "https") {
                                                            AppLogger.w(TAG, "Blocked navigation to unsupported URL scheme: ${siteForLog(newUrl)}")
                                                            return true
                                                        }

                                                        currentUrl.value = newUrl

                                                        // The caller's headers may hold its credentials: same site only.
                                                        if (headers.isNotEmpty() && request.isForMainFrame && sameOrigin(newUrl, url)) {
                                                            view.loadUrl(newUrl, headers)
                                                            return true
                                                        }

                                                        return false
                                                    }

                                                    override fun onReceivedError(
                                                            view: WebView,
                                                            request: WebResourceRequest,
                                                            error: android.webkit.WebResourceError
                                                    ) {
                                                        if (!request.isForMainFrame) {
                                                            AppLogger.w(TAG, "WebView subresource error: ${error.errorCode}")
                                                            return
                                                        }
                                                        AppLogger.e(TAG, "WebView main page failed: ${error.errorCode} - ${error.description}")
                                                        visit.fail(
                                                                "Page load failed (${error.errorCode}): ${error.description}. " +
                                                                        "Check the connection or try another source."
                                                        )
                                                    }

                                                    override fun onReceivedSslError(
                                                            view: WebView,
                                                            handler: SslErrorHandler,
                                                            error: android.net.http.SslError
                                                    ) {
                                                        AppLogger.w(
                                                                TAG,
                                                                "visit_web certificate validation failed: ${error.primaryError}"
                                                        )
                                                        hasSslError.value = true
                                                        handler.cancel()
                                                        visit.fail(context.getString(R.string.webvisit_certificate_error))
                                                    }

                                                    // The page's process died: end now instead of waiting on a dead page.
                                                    override fun onRenderProcessGone(
                                                            view: WebView,
                                                            detail: android.webkit.RenderProcessGoneDetail
                                                    ): Boolean {
                                                        AppLogger.e(TAG, "visit_web renderer gone, crashed=${detail.didCrash()}")
                                                        visit.fail("The page stopped responding while loading. Try again or use another source.")
                                                        return true
                                                    }
                                                }

                                        return@createOptimizedWebView webView
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                update = { view ->
                                    // An engine tab shown nowhere copies its frames only now and
                                    // then (see CefriumPageView); it shows only full screen.
                                    if (enginePage != null) view.alpha = if (isExpanded.value) 1f else 0f
                                }
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        // Everything runs by itself; the user can only stop it or shrink the window.
                        Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilledTonalButton(
                                    onClick = { visit.fail("The user cancelled this visit.") },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                            ) {
                                Text(
                                        context.getString(R.string.webvisit_button_cancel),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (isExpanded.value) {
                                FilledTonalIconButton(
                                        onClick = onMinimizeRequested,
                                        modifier = Modifier.size(42.dp)
                                ) {
                                    Icon(
                                            imageVector = Icons.Filled.KeyboardArrowDown,
                                            contentDescription = context.getString(R.string.webvisit_button_minimize)
                                    )
                                }
                            }
                        }

                        if (phase == VisitPhase.LOADING) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                    text = stringResource(R.string.webvisit_help_loading_page),
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * One visit's timing, apart from the UI so nothing on screen can hold it up. The page gets
     * [LOAD_BUDGET_MS] to finish loading (counted once, not restarted by redirects). A loaded page
     * is then read once its scripts are done filling it (see [isSettled]), or after
     * [SETTLE_CAP_MS]. After waiting [waitSeconds] for lazy content it is read once more. Each read
     * gives up after [JS_TIMEOUT_MS], and a hard deadline ends the visit with what was read so far.
     * [finish] runs once, on the main thread.
     */
    private inner class VisitRun(
            private val includeImageLinks: Boolean,
            private val fullPage: Boolean,
            private val waitSeconds: Int,
            private val finish: (String) -> Unit,
    ) {
        val phase = mutableStateOf(VisitPhase.LOADING)
        /** When the wait for lazy content ends, in uptime millis; for the status line. */
        @Volatile var waitEndsAt = 0L
            private set

        private val handler = Handler(Looper.getMainLooper())
        private var page: BrowserPage? = null
        private var done = false
        private var reading = false
        private var firstRead: String? = null

        /** Waiting for a loaded page's scripts; [settleStartedAt] is when its load finished. */
        private var settling = false
        private var settleStartedAt = 0L
        /** Changes when a new page starts, so a check of the old one is ignored. */
        private var settleGeneration = 0
        private var lastTextLength = -1
        private var stableChecks = 0
        /** Whether the load budget ran out; a page started after that gets [SETTLE_CAP_MS] to load. */
        private var budgetSpent = false

        /**
         * The page's requests still open, by id, with until when each counts as content still
         * coming (see [trackNetwork]); from the engine only.
         */
        private val openRequests = HashMap<String, Long>()
        private var lastNetworkAt = 0L
        private var tracksNetwork = false
        /** Changes with each page the visit goes to, so a later read can tell it is another page. */
        private var pageGeneration = 0

        private val poll = Runnable { checkSettled() }
        /** Ends the wait for a loaded page even while a check of it hangs. */
        private val settleCap = Runnable {
            if (!settling) return@Runnable
            AppLogger.d(TAG, "visit_web: page still changing after ${SETTLE_CAP_MS}ms, reading it as it is")
            read()
        }
        private val loadBudget = Runnable {
            budgetSpent = true
            // A loaded page is settling and has its own limit.
            if (!settling) {
                if (!reading) AppLogger.w(TAG, "visit_web: page still loading after ${LOAD_BUDGET_MS}ms, reading it as it is")
                read()
            }
        }
        private val deadline = Runnable {
            AppLogger.w(TAG, "visit_web: hard deadline reached")
            finishWith(firstRead ?: errorJson("The page did not respond in time. Try again later or use another source."))
        }

        fun attach(view: BrowserPage) {
            page = view
            if (view is EngineBrowserPage) trackNetwork(view)
        }

        fun start() {
            handler.postDelayed(loadBudget, LOAD_BUDGET_MS)
            handler.postDelayed(deadline, totalBudgetMs(waitSeconds))
        }

        fun onPageStarted() {
            pageGeneration++
            // A redirect before reading starts waits for the new page to settle.
            stopSettling()
            if (budgetSpent && !done && !reading) {
                handler.removeCallbacks(loadBudget)
                handler.postDelayed(loadBudget, SETTLE_CAP_MS)
            }
        }

        fun onPageFinished() {
            // The engine reports every time loading stops; the first one starts the wait.
            if (done || reading || settling) return
            settling = true
            settleStartedAt = android.os.SystemClock.uptimeMillis()
            handler.postDelayed(settleCap, SETTLE_CAP_MS)
            handler.post(poll)
        }

        fun fail(message: String) = finishWith(errorJson(message))

        /**
         * The address gave a file instead of a page: a PDF is read from the file, anything else
         * is an error. Only before any page has loaded, or while the loaded one is known to be
         * near empty: a page with text keeps going, and a download it starts is not the visit.
         */
        fun onDownload(url: String, mimeType: String?, fileName: String?) {
            if (done || reading) return
            if (settling && lastTextLength >= 50) return
            if (settling && lastTextLength >= 0) return takeDownload(url, mimeType, fileName)
            // Not measured yet: a page may show text before it finishes loading. Ask it.
            val view = page ?: return takeDownload(url, mimeType, fileName)
            val asked = runCatching {
                view.evaluateJavascript("(function(){return document.body ? document.body.innerText.length : 0;})()") { raw ->
                    if (done || reading) return@evaluateJavascript
                    if ((raw?.trim('"')?.toIntOrNull() ?: 0) < 50) takeDownload(url, mimeType, fileName)
                }
            }.isSuccess
            if (!asked) takeDownload(url, mimeType, fileName)
        }

        private fun takeDownload(url: String, mimeType: String?, fileName: String?) {
            if (isPdf(url, mimeType, fileName)) {
                finishWith(JSONObject().put("pdf", url).toString())
            } else {
                val type = mimeType?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                fail("This address downloads a file$type instead of showing a page, so visit_web cannot read it. download_file can save it, though without the browser's logins.")
            }
        }

        /** Ends the visit without [finish]; true when it was still going. */
        fun stop(): Boolean {
            if (done) return false
            done = true
            handler.removeCallbacksAndMessages(null)
            phase.value = VisitPhase.DONE
            return true
        }

        private fun finishWith(content: String) {
            if (!stop()) return
            // A PDF is fetched with the logins of the browser that found it.
            val tagged =
                    if (content.startsWith("{\"pdf\"")) {
                        runCatching { JSONObject(content).put("engine", page is EngineBrowserPage).toString() }.getOrDefault(content)
                    } else {
                        content
                    }
            // Often called from the engine telling about the page (a failed load, a certificate):
            // finishing closes the page, which must not happen inside that call. The visit is
            // already marked done, so nothing else finishes it meanwhile.
            handler.post { finish(tagged) }
        }

        private fun read() {
            if (done || reading) return
            reading = true
            stopSettling()
            handler.removeCallbacks(loadBudget)
            stopTrackingNetwork()
            phase.value = VisitPhase.READING
            val readGeneration = pageGeneration
            readOnce { first ->
                if (done) return@readOnce
                if (first == null) {
                    finishWith(errorJson("Could not read the page. Try again later or use another source."))
                    return@readOnce
                }
                firstRead = first
                // A PDF is read from its file; there is nothing to wait for on the page.
                if (waitSeconds <= 0 || first.startsWith("{\"pdf\"")) {
                    finishWith(first)
                    return@readOnce
                }
                // Scroll down so lazy parts load, then read again; the second read wins if it worked.
                page?.let { autoScrollToBottom(it, 0) {} }
                waitEndsAt = android.os.SystemClock.uptimeMillis() + waitSeconds * 1000L
                phase.value = VisitPhase.WAITING
                handler.postDelayed({
                    if (done) return@postDelayed
                    // The page went somewhere else meanwhile: what was read first stays.
                    if (pageGeneration != readGeneration) {
                        finishWith(first)
                        return@postDelayed
                    }
                    phase.value = VisitPhase.READING
                    // The page script reports its own failure as {"error":...}; a prefix check keeps a
                    // long page from being parsed on the main thread.
                    readOnce { second ->
                        val samePage = pageGeneration == readGeneration
                        finishWith(second?.takeUnless { !samePage || it.startsWith("{\"error\"") } ?: first)
                    }
                }, waitSeconds * 1000L)
            }
        }

        /** Reads the page once; null when it failed or did not answer within [JS_TIMEOUT_MS]. */
        private fun readOnce(callback: (String?) -> Unit) {
            val view = page
            if (view == null) {
                callback(null)
                return
            }
            var answered = false
            val timeout = Runnable {
                if (!answered) {
                    answered = true
                    AppLogger.w(TAG, "visit_web: reading the page timed out")
                    callback(null)
                }
            }
            handler.postDelayed(timeout, JS_TIMEOUT_MS)
            try {
                extractPageContent(view, includeImageLinks, fullPage) { result ->
                    if (answered) return@extractPageContent
                    answered = true
                    handler.removeCallbacks(timeout)
                    val usable = result.isNotBlank() && result != "null" && !result.startsWith("Error")
                    callback(result.takeIf { usable })
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "visit_web: reading the page failed", e)
                if (!answered) {
                    answered = true
                    handler.removeCallbacks(timeout)
                    callback(null)
                }
            }
        }

        private fun stopSettling() {
            settling = false
            settleGeneration++
            handler.removeCallbacks(poll)
            handler.removeCallbacks(settleCap)
            lastTextLength = -1
            stableChecks = 0
        }

        /** Asks the page how far it is; reads it once it has settled. */
        private fun checkSettled() {
            if (done || reading || !settling) return
            val view = page ?: return read()
            val generation = settleGeneration
            var answered = false
            // A page too busy to answer is read as it is.
            val timeout = Runnable {
                if (!answered) {
                    answered = true
                    if (generation == settleGeneration) read()
                }
            }
            // Never past the wait's own end, which reads the page itself.
            val remaining = settleStartedAt + SETTLE_CAP_MS - android.os.SystemClock.uptimeMillis()
            handler.postDelayed(timeout, remaining.coerceIn(1L, JS_TIMEOUT_MS))
            val sent = runCatching {
                view.evaluateJavascript(SETTLE_PROBE_SCRIPT) { raw ->
                    if (answered) return@evaluateJavascript
                    answered = true
                    handler.removeCallbacks(timeout)
                    if (done || reading || generation != settleGeneration) return@evaluateJavascript
                    if (isSettled(raw)) read() else handler.postDelayed(poll, SETTLE_POLL_MS)
                }
            }.isSuccess
            if (!sent && !answered) {
                answered = true
                handler.removeCallbacks(timeout)
                read()
            }
        }

        /**
         * Whether the page is done, as Firecrawl Local judges it: the document is complete, the
         * network is quiet and the page has not changed for two checks. Without a DOM observer
         * its text length detects changes. A near-empty page gets [EMPTY_GRACE_MS] to produce text.
         */
        private fun isSettled(raw: String?): Boolean {
            val now = android.os.SystemClock.uptimeMillis()
            val elapsed = now - settleStartedAt
            if (elapsed >= SETTLE_CAP_MS) {
                AppLogger.d(TAG, "visit_web: page still changing after ${SETTLE_CAP_MS}ms, reading it as it is")
                return true
            }
            val state = runCatching { JSONObject(org.json.JSONTokener(raw ?: "").nextValue() as String) }.getOrNull()
                ?: return false
            val textLength = state.optInt("t", -1)
            val domStable = state.optBoolean("observesDom") || textLength == lastTextLength
            lastTextLength = textLength
            val networkQuiet =
                if (tracksNetwork) {
                    openRequests.values.none { now < it } && now - lastNetworkAt >= NETWORK_QUIET_MS
                } else {
                    state.optLong("n", 0L) >= NETWORK_QUIET_MS
                }
            val quiet = state.optString("r") == "complete" && networkQuiet && state.optLong("m", 0L) >= DOM_QUIET_MS && domStable
            stableChecks = if (quiet) stableChecks + 1 else 0
            return stableChecks >= 2 && (textLength >= 50 || elapsed >= EMPTY_GRACE_MS)
        }

        /**
         * Follows the engine tab's requests through DevTools, keeping none of their contents. A
         * data request (fetch, XHR) counts as content still coming for the whole wait; any other
         * open longer than [LONG_REQUEST_MS] is a stream or a beacon that never reports back.
         */
        private fun trackNetwork(view: EngineBrowserPage) {
            view.devTools.eventListener = listener@{ method, params ->
                if (done) return@listener
                val now = android.os.SystemClock.uptimeMillis()
                when (method) {
                    "Network.requestWillBeSent" -> requestIdOf(params)?.let { id ->
                        // A data request counts until it ends; the wait's own limit still holds.
                        val data = DATA_REQUEST.containsMatchIn(params)
                        openRequests.putIfAbsent(id, if (data) Long.MAX_VALUE else now + LONG_REQUEST_MS)
                        lastNetworkAt = now
                    }
                    "Network.loadingFinished", "Network.loadingFailed" -> requestIdOf(params)?.let { id ->
                        openRequests.remove(id)
                        lastNetworkAt = now
                    }
                }
            }
            view.devTools.execute("Network.enable", """{"maxTotalBufferSize":0,"maxResourceBufferSize":0}""") { ok, result ->
                if (done) return@execute
                tracksNetwork = ok
                if (!ok) AppLogger.w(TAG, "visit_web: cannot follow the page's requests: $result")
            }
        }

        /** The wait is over: no more request events. */
        private fun stopTrackingNetwork() {
            val view = page as? EngineBrowserPage ?: return
            if (view.devTools.eventListener == null) return
            view.devTools.eventListener = null
            tracksNetwork = false
            openRequests.clear()
            view.devTools.execute("Network.disable", "{}", null)
        }

    }

    /**
     * A tab on the built-in engine for one visit, with [profile]'s logins, or null to use the
     * WebView. It runs off screen at the phone's size. Main thread.
     */
    private fun openEnginePage(profile: String, userAgent: String): EngineBrowserPage? {
        val engine = BrowserEngines.current ?: return null
        val page =
                runCatching { engine.createPage(context.applicationContext, profile, false) }
                        .onFailure { AppLogger.e(TAG, "visit_web: the browser engine could not open a page; using the WebView", it) }
                        .getOrNull() ?: return null
        return try {
            page.userAgent = userAgent
            // The presets name Chrome on this phone in the client hints too; a custom agent speaks for itself.
            if (userAgent == USER_AGENT || userAgent == USER_AGENT_MOBILE_ANDROID) {
                page.applyChromeClientHints(userAgent == USER_AGENT)
            }
            page.setAudioMuted(true)
            page
        } catch (e: Exception) {
            AppLogger.e(TAG, "visit_web: could not set up the engine page; using the WebView", e)
            runCatching { page.destroy() }
            null
        }
    }

    /** What the engine page of a visit reports, handled as the WebView's clients handle it. Main thread. */
    private fun visitEvents(
            startUrl: String,
            page: EngineBrowserPage,
            visit: VisitRun,
            currentUrl: MutableState<String>,
            pageTitle: MutableState<String>,
            hasSslError: MutableState<Boolean>,
    ): BrowserPageEvents =
            object : BrowserPageEvents {
                /** Addresses the main page was asked for or went to, to tell its load errors from a frame's. */
                private val mainUrls = linkedSetOf(startUrl)

                override fun onPageStarted(url: String) {
                    mainUrls += url
                    currentUrl.value = url
                    hasSslError.value = false
                    visit.onPageStarted()
                }

                override fun onUrlChanged(url: String) {
                    currentUrl.value = url
                }

                override fun onPageFinished(url: String) {
                    AppLogger.d(TAG, "Loaded URL: ${siteForLog(url)}")
                    currentUrl.value = url
                    pageTitle.value = page.title.orEmpty()
                    // Google's block page never lets a robot through; say so at once.
                    if (url.contains("google.com/sorry/index")) {
                        visit.fail("Google blocked this visit with a CAPTCHA. Try again later or use another source.")
                        return
                    }
                    visit.onPageFinished()
                }

                override fun onTitleChanged(title: String) {
                    pageTitle.value = title
                }

                override fun shouldOverrideNavigation(url: String, mainFrame: Boolean): Boolean {
                    val scheme = runCatching { android.net.Uri.parse(url).scheme?.lowercase() }.getOrNull()
                    if (scheme != "http" && scheme != "https" && scheme != "about") {
                        AppLogger.w(TAG, "Blocked navigation to unsupported URL scheme: ${siteForLog(url)}")
                        return true
                    }
                    if (!mainFrame) return false
                    mainUrls += url
                    // The caller's headers go with the first request only: the engine names no
                    // method here, and loading again would turn a form's POST into a GET.
                    return false
                }

                override fun onSslError(url: String, reason: String) {
                    AppLogger.w(TAG, "visit_web certificate validation failed: $reason")
                    hasSslError.value = true
                    visit.fail(context.getString(R.string.webvisit_certificate_error))
                }

                override fun onRenderProcessGone(crashed: Boolean) {
                    AppLogger.e(TAG, "visit_web renderer gone, crashed=$crashed")
                    visit.fail("The page stopped responding while loading. Try again or use another source.")
                }

                override fun onConsoleMessage(level: String, message: String, sourceId: String?, lineNumber: Int?) {
                    // The engine reports a failed load as a console error naming the address and the
                    // network error, with no line; the page's own console messages always have one.
                    if (level != "error" || lineNumber != null || sourceId !in mainUrls) return
                    if (!message.startsWith("Failed to load ") || !message.contains("(net error ")) return
                    AppLogger.e(TAG, "visit_web main page failed: $message")
                    visit.fail("Page load failed: ${message.removePrefix("Failed to load ")}. Check the connection or try another source.")
                }

                // Nobody is there to answer the page: it gets the answer a closed dialog gives.
                override fun onJsDialog(type: String, message: String, defaultValue: String?, url: String?, answer: (Boolean, String?) -> Unit) =
                        answer(false, null)

                override fun onFileChooser(acceptTypes: List<String>, multiple: Boolean, answer: (Array<android.net.Uri>?) -> Unit) =
                        answer(null)

                override fun onPermissionRequest(request: Any, origin: String, kinds: Set<String>, answer: (Boolean) -> Unit) =
                    answer(false)

                override fun onPermissionRequestCanceled(request: Any) {}

                override fun onCreateWindow(popup: EngineBrowserPage, url: String): Boolean = false

                override fun onCloseWindow(popup: EngineBrowserPage) {}

                override fun onDownload(url: String, mimeType: String?, suggestedName: String?, contentLength: Long) =
                        visit.onDownload(url, mimeType, suggestedName)

                override fun onScriptBridge(bridge: String, method: String, args: org.json.JSONArray) {}

                override fun interceptRequest(request: WebResourceRequest): android.webkit.WebResourceResponse? = null
            }

    /** 创建优化的WebView实例，配置所有必要的设置 */
    private fun createOptimizedWebView(
            context: Context,
            url: String,
            userAgent: String,
            headers: Map<String, String>,
            profile: String?,
            onProfileRefused: () -> Unit,
            configure: (WebView) -> WebView
    ): WebView {
        return com.ai.assistance.operit.features.orbit.proxy.OrbitWebView(context).apply {
            // The caller's own logins, set before anything loads. A WebView that cannot keep an
            // Orbit's logins apart loads nothing rather than fall back to the main app's.
            val profileApplied =
                    profile == null ||
                            runCatching { BrowserProfiles.applyTo(this, profile) }
                                    .onFailure { AppLogger.e(TAG, "visit_web: cannot use the caller's browser logins", it) }
                                    .isSuccess
            layoutParams =
                    LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            1.0f
                    )

            // 配置WebView设置
            with(settings) {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                userAgentString = userAgent

                // 启用App Cache
//                try {
//                    val enableMethod = this::class.java.getMethod("setAppCacheEnabled", Boolean::class.javaPrimitiveType)
//                    enableMethod.invoke(this, true)
//                } catch (_: Exception) {
//                    // AppCache API removed on newer Android versions
//                }
//                try {
//                    val pathMethod = this::class.java.getMethod("setAppCachePath", String::class.java)
//                    pathMethod.invoke(this, context.cacheDir.absolutePath)
//                } catch (_: Exception) {
//                    // AppCache API removed on newer Android versions
//                }
                allowFileAccess = true

                // 设置默认缓存模式，而不是完全禁用
                cacheMode = android.webkit.WebSettings.LOAD_DEFAULT

                // 减少自动媒体加载
                mediaPlaybackRequiresUserGesture = true

                // 在Android 5.0及以上版本，默认阻止混合内容，这里明确设置
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                }
            }

            // 启用交互
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            isLongClickable = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                isScreenReaderFocusable = true
            }
            requestFocus()

            // 配置Cookie策略，确保第三方Cookie也被接受
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cookieManager.setAcceptThirdPartyCookies(this, true)
            }

            // 改善内存管理
            setWillNotDraw(false)

            // 应用额外配置
            val configured = configure(this)

            if (!profileApplied) {
                // Reported after the page view is in place, so the visit ends normally.
                Handler(Looper.getMainLooper()).post(onProfileRefused)
            } else if (headers.isNotEmpty()) {
                configured.loadUrl(url, headers)
            } else {
                configured.loadUrl(url)
            }
        }
    }

    /** Reads the loaded page's text, links and metadata. */
    private fun extractPageContent(page: BrowserPage, includeImageLinks: Boolean, fullPage: Boolean, callback: (String) -> Unit) {
        // A WebView runs scripts only in a window; an engine tab always can.
        if (!page.canRunScripts) {
            AppLogger.e(TAG, "The page cannot run scripts now, cannot extract content")
            callback("Error: the page cannot run scripts now")
            return
        }

        // 记录提取开始
        AppLogger.d(TAG, "Starting to extract content from web page")

        // 用于提取页面内容的JavaScript
        val extractionScript =
                """
            (function() {
                try {
                    console.log("Starting content extraction script");
                    // A PDF shown by the browser itself is read from the file instead.
                    if (document.contentType === 'application/pdf') {
                        return JSON.stringify({ pdf: String(window.location.href) });
                    }

                    // Links, at most 3,000, each cut to a sane length; data: and javascript: ones carry no page.
                    var links = [];
                    var linkChars = 0;
                    var linkNodes = document.querySelectorAll('a');
                    for (var i = 0; i < linkNodes.length && links.length < 3000; i++) {
                        var node = linkNodes[i];
                        var href = node.href;
                        var text = (node.innerText || '').trim();
                        if (href && text && href.length <= 2048 && href.indexOf('data:') !== 0 && href.indexOf('javascript:') !== 0) {
                            text = text.slice(0, 300);
                            if (linkChars + href.length + text.length > 400000) break;
                            links.push({url: href, text: text});
                            linkChars += href.length + text.length;
                        }
                    }
                    // Whether the list stopped at its limit with links left over.
                    var linksCut = i < linkNodes.length;
                    
                    // 图片链接（可选）
                    var imageLinks = [];
                    var imagesCut = false;
                    if (${includeImageLinks.toString().lowercase()}) {
                        var normalizeImageUrl = function(u) {
                            if (!u) return null;
                            try {
                                u = String(u).trim();
                            } catch (e) {
                                return null;
                            }
                            if (!u) return null;
                            // download_file only supports http(s)
                            if (u.indexOf('http://') !== 0 && u.indexOf('https://') !== 0) return null;
                            // drop non-downloadable / noisy sources
                            if (u.indexOf('data:') === 0 || u.indexOf('blob:') === 0) return null;
                            var clean = u.split('#')[0];
                            var pathOnly = clean.split('?')[0].toLowerCase();
                            // exclude common icon/svg noise
                            if (pathOnly.endsWith('.svg')) return null;
                            return clean;
                        };
                        var imgNodes = document.querySelectorAll('img');
                        var imgSeen = {};
                        for (var j = 0; j < imgNodes.length && imageLinks.length < 500; j++) {
                            var imgNode = imgNodes[j];
                            var imgUrlRaw = imgNode.currentSrc || imgNode.src || imgNode.getAttribute('data-src');
                            var imgUrl = normalizeImageUrl(imgUrlRaw);
                            if (imgUrl && imgUrl.length <= 2048 && !imgSeen[imgUrl]) {
                                imgSeen[imgUrl] = true;
                                imageLinks.push(imgUrl);
                            }
                        }
                        imagesCut = j < imgNodes.length;
                    }

                    // 页面基本信息
                    var result = {
                        title: String(document.title || "No Title").slice(0, 500),
                        url: String(window.location.href).slice(0, 2048),
                        content: "",
                        links: links,
                        imageLinks: imageLinks
                    };
                    
                    // The page as Markdown: headings, lists, tables, code and quotes kept, and
                    // the text of web components (open shadow roots) in its place. Unless the
                    // whole page is asked for, only its main part is read, without menus,
                    // sidebars, footers, banners and ads. At most two million characters.
                    var MAX_TEXT = 2000000;
                    // Laying the page out gets 1.2 s from here; then its plain text is used.
                    var markdownStarted = Date.now();
                    var body = document.body;
                    // Measure only for the main/article/clutter thresholds. Cache lengths rather than
                    // holding the rendered string alongside the Markdown.
                    var lengths = new WeakMap();
                    function shownTextSize(el) {
                        if (!lengths.has(el)) lengths.set(el, (el.innerText || '').length);
                        return lengths.get(el);
                    }
                    var markdown = readMarkdown(${fullPage.toString().lowercase()});
                    var fullText = markdown.text;
                    markdown.text = null;
                    if (fullText.length > MAX_TEXT) fullText = closeFence(fullText.slice(0, MAX_TEXT)) + '\n\n[Page text cut at 2,000,000 characters]';

                    // Text cut anywhere: a code block left open is closed under the same indent or
                    // quote marks it opened with, so what follows is not code. A line closes a block
                    // only when it holds nothing after its fence.
                    function closeFence(text) {
                        var open = null, lead = '', fence, pattern = /^([ >]*)(`{3,})(.*)$/gm;
                        while ((fence = pattern.exec(text)) !== null) {
                            // A fence's info string holds no backticks; such a line is inline code.
                            if (open === null) { if (fence[3].indexOf('`') < 0) { open = fence[2]; lead = fence[1].replace(/[^>\s]/g, ' '); } }
                            else if (fence[2].length >= open.length && !fence[3].trim()) open = null;
                        }
                        return open === null ? text : text + '\n' + lead + open;
                    }

                    function readMarkdown(wholePage) {
                        if (!body) return { text: '', partOnly: false, plain: false };
                        var walked = toMarkdown(wholePage ? body : mainPart(), wholePage);
                        // Too little left: the guess of the main part was wrong, read it all.
                        if (walked && !wholePage && walked.text.length < 200 && shownTextSize(body) >= 500) {
                            walked = toMarkdown(body, true);
                        }
                        // No time to lay the page out: its plain text, as before.
                        if (!walked) return { text: body.innerText || '', partOnly: false, plain: true };
                        return walked;
                    }

                    function shown(el) {
                        if (el.checkVisibility) {
                            if (el.checkVisibility({ visibilityProperty: true })) return true;
                            // display: contents (slots among them) has no box of its own but shows its children.
                            return getComputedStyle(el).display === 'contents';
                        }
                        var style = getComputedStyle(el);
                        return style.display !== 'none' && style.visibility !== 'hidden';
                    }

                    // The page's shown main element, or its one big article; else the whole page.
                    function mainPart() {
                        var mains = document.querySelectorAll('main, [role="main"]');
                        for (var i = 0; i < mains.length && i < 20; i++) {
                            if (Date.now() - markdownStarted > 600) return body;
                            if (!shown(mains[i])) continue;
                            var mainSize = shownTextSize(mains[i]);
                            if (mainSize >= 200 && mainSize >= shownTextSize(body) * 0.1) return mains[i];
                        }
                        var articles = document.querySelectorAll('article');
                        var best = null, bestSize = 0;
                        for (var j = 0; j < articles.length && j < 50; j++) {
                            if (Date.now() - markdownStarted > 600) return body;
                            if (!shown(articles[j])) continue;
                            var articleSize = shownTextSize(articles[j]);
                            if (articleSize > bestSize) { best = articles[j]; bestSize = articleSize; }
                        }
                        if (best && bestSize >= 200 && bestSize >= shownTextSize(body) * 0.4) return best;
                        return body;
                    }

                    // Markdown of [root], or null when it took too long.
                    function toMarkdown(root, wholePage) {
                        if (Date.now() - markdownStarted > 1200) return null;
                        var SKIP = { script: 1, style: 1, noscript: 1, template: 1, svg: 1, canvas: 1, iframe: 1, frame: 1,
                            object: 1, embed: 1, select: 1, option: 1, datalist: 1, input: 1, textarea: 1, img: 1,
                            picture: 1, video: 1, audio: 1, source: 1, track: 1, map: 1, head: 1, meta: 1, link: 1, wbr: 1 };
                        var BLOCK = { address: 1, article: 1, aside: 1, details: 1, dialog: 1, dd: 1, div: 1, dl: 1, dt: 1,
                            fieldset: 1, figcaption: 1, figure: 1, footer: 1, form: 1, header: 1, hgroup: 1, main: 1, nav: 1,
                            p: 1, section: 1, summary: 1, caption: 1, legend: 1, center: 1, search: 1, tr: 1, td: 1, th: 1,
                            tbody: 1, thead: 1, tfoot: 1 };
                        // Class or id words of clutter; a wrapper holding much of the page is never dropped.
                        var CLUTTER = /(^|[\s_-])(cookies?|consent|gdpr|adverts?|advertisement|ads?|sponsored|newsletter|popup|modal|share|sharing|social|sidebar|breadcrumbs?|related|promo)([\s_-]|$)/i;
                        var nodesLeft = 200000;
                        // Text gathered stops a little past the most the page can show.
                        // Text gathered stops before the most the page can show, leaving room for notes,
                        // so the cut below never falls inside it.
                        var charsLeft = MAX_TEXT - 2000;
                        var full = false;
                        // Whether text was left out because there was too much.
                        var cut = false;
                        var level = 0;
                        var outOfTime = false;
                        var leftOut = false;
                        var codeBlocks = [];

                        var clutter = function(el) {
                            var tag = el.localName, role = el.getAttribute('role');
                            if (tag === 'nav' || tag === 'aside' || tag === 'button' || tag === 'dialog') return true;
                            if (role === 'navigation' || role === 'complementary' || role === 'search' || role === 'dialog') return true;
                            if (el.getAttribute('aria-hidden') === 'true' || el.getAttribute('aria-modal') === 'true') return true;
                            // The site's own header and footer; an article's or the main part's are kept.
                            if (tag === 'header' || tag === 'footer' || role === 'banner' || role === 'contentinfo') {
                                if (!el.parentElement || !el.parentElement.closest('article, main, [role="main"]')) return true;
                            }
                            var name = (el.id || '') + ' ' + (el.getAttribute('class') || '');
                            if (name.length > 1 && name.length < 500 && CLUTTER.test(name)) {
                                return shownTextSize(el) < shownTextSize(root) * 0.3;
                            }
                            return false;
                        };
                        // A node's children as shown: a component's shadow root, a slot's assigned nodes.
                        var kids = function(node, ctx, buf) {
                            var list = node.childNodes;
                            if (node.nodeType === 1 && node.shadowRoot) list = node.shadowRoot.childNodes;
                            else if (node.localName === 'slot' && node.assignedNodes) {
                                var assigned = node.assignedNodes({ flatten: true });
                                if (assigned.length) list = assigned;
                            }
                            for (var i = 0; i < list.length && !outOfTime && !full; i++) walk(list[i], ctx, buf);
                        };
                        var tidy = function(text) {
                            return text.replace(/[ \t\r\f\v]+/g, ' ').replace(/ *\n */g, '\n').replace(/\n{3,}/g, '\n\n');
                        };
                        // Indentation that survives tidying; it becomes spaces at the end.
                        var indent = function(width) { return new Array(width + 1).join('\u0001'); };
                        // A pipe table for a plain grid; false for merged rows, very wide or huge tables,
                        // which are read as blocks instead.
                        var table = function(el, buf) {
                            var rows = el.rows;
                            if (!rows || !rows.length || rows.length > 2000 || el.querySelector('table')) return false;
                            // The shape first: merged rows, hidden cells and very wide or huge tables are
                            // read as blocks, since their values would land under the wrong heading.
                            var shownRows = [], cellsLeft = 20000;
                            for (var r = 0; r < rows.length; r++) {
                                if (!shown(rows[r])) continue;
                                var rowCells = rows[r].cells, width = 0;
                                for (var c = 0; c < rowCells.length; c++) {
                                    var cell = rowCells[c];
                                    if (cell.rowSpan !== 1 || --cellsLeft < 0 || !shown(cell)) return false;
                                    width += cell.colSpan || 1;
                                }
                                if (width > 50) return false;
                                if (width) shownRows.push(rows[r]);
                            }
                            if (Date.now() - markdownStarted > 1200) { outOfTime = true; return false; }
                            // Then the text; given back if the table is laid out as blocks after all.
                            var savedChars = charsLeft, savedFull = full, savedCut = cut;
                            var grid = [], columns = 0;
                            for (var s = 0; s < shownRows.length && !outOfTime && !full; s++) {
                                var cells = [], all = shownRows[s].cells;
                                for (var k = 0; k < all.length; k++) {
                                    var cellBuf = [];
                                    kids(all[k], { inline: true }, cellBuf);
                                    cells.push(tidy(cellBuf.join('')).replace(/\n/g, ' ').trim().replace(/\|/g, '\\|'));
                                    for (var span = 1; span < (all[k].colSpan || 1); span++) cells.push('');
                                }
                                grid.push(cells);
                                columns = Math.max(columns, cells.length);
                            }
                            // Columns empty in every row are spacers.
                            var used = [];
                            for (var col = 0; col < columns; col++) {
                                for (var row = 0; row < grid.length; row++) if (grid[row][col]) { used.push(col); break; }
                            }
                            // A one-column table only lays the page out.
                            if (used.length < 2) {
                                charsLeft = savedChars; full = savedFull; cut = savedCut;
                                return false;
                            }
                            var lines = [];
                            for (var g = 0; g < grid.length; g++) {
                                var line = used.map(function(index) { return grid[g][index] || ''; });
                                lines.push('| ' + line.join(' | ') + ' |');
                                if (g === 0) lines.push('|' + new Array(used.length + 1).join(' --- |'));
                            }
                            buf.push('\n\n' + lines.join('\n') + '\n\n');
                            return true;
                        };
                        // Control characters the page may hold are left out; three of them mark layout here.
                        var scrub = function(text) { return text.replace(/[\u0000-\u0008\u000e-\u001f]/g, ''); };
                        var walk = function(node, ctx, buf) {
                            if (outOfTime || full) return;
                            if (--nodesLeft < 0 || Date.now() - markdownStarted > 1200) { outOfTime = true; return; }
                            if (node.nodeType === 3) { if (node.nodeValue) take(buf, scrub(node.nodeValue).replace(/\s+/g, ' ')); return; }
                            if (node.nodeType === 11) { kids(node, ctx, buf); return; }
                            if (node.nodeType !== 1) return;
                            // Very deep trees are read as plain text below this depth.
                            if (level > 400) { take(buf, ' ' + scrub(node.innerText || node.textContent || '').replace(/\s+/g, ' ') + ' '); return; }
                            level++;
                            try { element(node, ctx, buf); } finally { level--; }
                        };
                        // Adds text, counting it against what the page can show; past that, only what fits.
                        var take = function(buf, text) {
                            if (full) { cut = true; return; }
                            if (text.length > charsLeft) { text = text.slice(0, Math.max(0, charsLeft)); cut = true; }
                            charsLeft -= text.length;
                            if (charsLeft <= 0) full = true;
                            buf.push(text);
                        };
                        // A run of backticks longer than any in [text], so the text cannot close it.
                        var ticks = function(text, least) {
                            var longest = 0, run = 0;
                            for (var r = 0; r < text.length; r++) {
                                if (text.charCodeAt(r) === 96) { run++; if (run > longest) longest = run; }
                                else run = 0;
                            }
                            return new Array(Math.max(least, longest + 1) + 1).join('`');
                        };
                        // Text past what the page can still show is dropped before it is worked on.
                        var clip = function(text) {
                            var most = Math.max(0, charsLeft) + 1;
                            if (text.length <= most) return text;
                            cut = true;
                            return text.slice(0, most);
                        };
                        var element = function(el, ctx, buf) {
                            var tag = el.localName;
                            if (SKIP[tag]) return;
                            if (tag === 'br') { buf.push(ctx.inline || ctx.tight ? ' ' : '\n'); return; }
                            if (el !== root && !shown(el)) return;
                            if (!wholePage && el !== root && clutter(el)) { leftOut = true; return; }
                            var flat = ctx.inline || ctx.tight;
                            var heading = /^h([1-6])$/.exec(tag);
                            if (heading && !ctx.inline) {
                                var headingBuf = [];
                                kids(el, { inline: true }, headingBuf);
                                var headingText = tidy(headingBuf.join('')).replace(/\n/g, ' ').trim();
                                if (headingText) buf.push('\n\n' + '######'.slice(0, +heading[1]) + ' ' + headingText + '\n\n');
                                return;
                            }
                            if (tag === 'pre') {
                                var code = el.innerText || '', codeEnd = code.length;
                                while (codeEnd > 0 && code.charCodeAt(codeEnd - 1) === 10) codeEnd--;
                                if (!/\S/.test(code)) return;
                                if (ctx.inline) {
                                    var flatCode = scrub(clip(code.slice(0, codeEnd))).replace(/\s+/g, ' ').trim(), around = ticks(flatCode, 1), space = around.length > 1 ? ' ' : '';
                                    take(buf, ' ' + around + space + flatCode + space + around + ' ');
                                    return;
                                }
                                // A block longer than what is left is not read at all.
                                if (codeEnd > charsLeft) { cut = true; full = true; return; }
                                code = scrub(code.slice(0, codeEnd));
                                var lang = /(?:^|\s)lang(?:uage)?-([\w+#.-]+)/.exec((el.getAttribute('class') || '') + ' ' +
                                    ((el.querySelector('code') || el).getAttribute('class') || ''));
                                var langName = lang ? lang[1].slice(0, 40) : '';
                                var fence = ticks(code, 3);
                                var codeLines = 1;
                                for (var c = 0; c < code.length; c++) if (code.charCodeAt(c) === 10) codeLines++;
                                // Counted as laid out: each line also gets its list indent, the fences come
                                // twice, each on its own line. (Quote marks are counted when the blocks are put in place.)
                                var cost = code.length + codeLines * (ctx.indent || 0) + 2 * (fence.length + 1) + langName.length + 20;
                                if (cost > charsLeft) { cut = true; full = true; return; }
                                charsLeft -= cost;
                                codeBlocks.push(fence + langName + '\n' + code + '\n' + fence);
                                // On a line of its own; the code takes that line's indent or quote marks.
                                var place = '\u0002' + (codeBlocks.length - 1) + '\u0003';
                                if (ctx.tight) buf.push('\n' + indent(ctx.indent || 0) + place + '\n' + indent(ctx.indent || 0));
                                else buf.push('\n\n' + place + '\n\n');
                                return;
                            }
                            if (tag === 'code' || tag === 'kbd' || tag === 'samp') {
                                var inlineCode = scrub(clip(el.textContent || '')).replace(/\s+/g, ' ').trim();
                                if (inlineCode) {
                                    var tick = ticks(inlineCode, 1), pad = tick.length > 1 ? ' ' : '';
                                    take(buf, tick + pad + inlineCode + pad + tick);
                                }
                                return;
                            }
                            if ((tag === 'ul' || tag === 'ol') && !ctx.inline) {
                                var ordered = tag === 'ol', step = ordered && el.reversed ? -1 : 1, first = 1;
                                if (ordered && el.hasAttribute('start')) first = el.start;
                                else if (step < 0) {
                                    first = 0;
                                    for (var k = 0; k < el.children.length; k++) if (el.children[k].localName === 'li') first++;
                                }
                                var nested = ctx.indent !== undefined;
                                // A list inside an item starts on the item's next line; each item begins its own line.
                                if (!nested) take(buf, '\n\n');
                                kids(el, { tight: true, indent: ctx.indent || 0, list: { ordered: ordered, next: first, step: step } }, buf);
                                // What follows a list inside an item goes on a new line, under the item's text.
                                // Indents and markers count against what the page can show, like the text.
                                take(buf, nested ? '\n' + indent(ctx.indent) : '\n\n');
                                return;
                            }
                            if (tag === 'li' && !ctx.inline) {
                                var list = ctx.list, marker = '- ';
                                if (list && list.ordered) {
                                    if (el.hasAttribute('value')) list.next = el.value;
                                    marker = list.next + '. ';
                                    list.next += list.step;
                                }
                                var at = ctx.indent || 0;
                                take(buf, '\n' + indent(at) + marker);
                                if (full) return;
                                // What the item holds lines up under its text, past the marker.
                                kids(el, { tight: true, indent: at + marker.length }, buf);
                                return;
                            }
                            if (tag === 'blockquote' && !ctx.inline) {
                                var quoteBuf = [];
                                kids(el, {}, quoteBuf);
                                var quote = tidy(quoteBuf.join('')).trim();
                                if (!quote) return;
                                // Inside a list item the quote lines up under the item's text.
                                var lead = ctx.tight ? indent(ctx.indent || 0) : '';
                                // The quote marks count against what the page can show, before they are added.
                                var quoteLines = quote.split('\n'), marks = quoteLines.length * (lead.length + 2);
                                if (marks > charsLeft || Date.now() - markdownStarted > 1200) { cut = true; full = true; return; }
                                charsLeft -= marks;
                                var quoted = quoteLines.map(function(line) { return lead + '> ' + line; }).join('\n');
                                buf.push(ctx.tight ? '\n' + quoted + '\n' + lead : '\n\n' + quoted + '\n\n');
                                return;
                            }
                            if (tag === 'hr') { if (!flat) buf.push('\n\n---\n\n'); return; }
                            if (tag === 'table' && !ctx.inline && table(el, buf)) return;
                            // Custom elements are laid out as blocks almost always.
                            if (BLOCK[tag] || tag === 'table' || tag.indexOf('-') > 0) {
                                var gap = flat ? ' ' : '\n\n';
                                buf.push(gap);
                                kids(el, ctx, buf);
                                buf.push(gap);
                                return;
                            }
                            kids(el, ctx, buf);
                        };

                        var out = [];
                        walk(root, {}, out);
                        if (outOfTime || Date.now() - markdownStarted > 1200) return null;
                        var text = tidy(out.join('')).trim()
                            .replace(/\u0001 +/g, '\u0001')
                            .replace(/\u0001/g, ' ')
                            // Lines holding only an indent go.
                            .replace(/\n +(?=\n)/g, '')
                            .replace(/\n{3,}/g, '\n\n');
                        // Each code block goes where its mark is; its other lines get the same quote
                        // marks, and the same indent in place of a list marker. What does not fit in
                        // what the page can show is cut, the fence still closed.
                        var room = MAX_TEXT - 1000 - text.length;
                        var placed = {};
                        text = text.replace(/^(.*?)\u0002(\d+)\u0003/gm, function(all, prefix, index) {
                            // Each block once; past the room, only a mark that code was left out.
                            if (placed[index] || !codeBlocks[+index]) return prefix;
                            placed[index] = true;
                            var rest = prefix.replace(/[^>\s]/g, ' ');
                            if (room <= 0) { cut = true; return prefix + '[code cut]'; }
                            var lines = codeBlocks[+index].split('\n');
                            var closing = rest + lines[lines.length - 1];
                            var shownLines = [prefix + lines[0]];
                            // Room is kept for the closing fence and the mark.
                            room -= shownLines[0].length + closing.length + rest.length + 20;
                            for (var n = 1; n < lines.length - 1; n++) {
                                var shownLine = rest + lines[n];
                                if (shownLine.length + 1 > room) {
                                    cut = true;
                                    shownLines.push(rest + '[code cut]');
                                    break;
                                }
                                room -= shownLine.length + 1;
                                shownLines.push(shownLine);
                            }
                            shownLines.push(closing);
                            return shownLines.join('\n');
                        });
                        text = text.trimEnd();
                        if (cut || full) text += '\n\n[Page text cut: the page is longer than visit_web reads]';
                        return { text: text, partOnly: !wholePage && (root !== body || leftOut), plain: false };
                    }
                    
                    // The metadata worth passing on, each at most 1,000 characters.
                    var importantMetadata = ['description', 'keywords', 'author', 'og:title', 'og:description'];
                    var metadata = {};
                    var metaTags = document.querySelectorAll('meta');
                    for (var i = 0; i < metaTags.length; i++) {
                        var name = metaTags[i].getAttribute('name') ||
                                   metaTags[i].getAttribute('property') ||
                                   metaTags[i].getAttribute('itemprop');
                        var content = metaTags[i].getAttribute('content');
                        if (name && content && importantMetadata.indexOf(name) >= 0) {
                            metadata[name] = String(content).replace(/\s+/g, ' ').slice(0, 1000);
                        }
                    }

                    var metaStr = "---METADATA---\n";
                    importantMetadata.forEach(function(key) {
                        if (metadata[key]) {
                            metaStr += key + ": " + metadata[key] + "\n";
                        }
                    });
                    
                    // The content, with a line for each list that was cut, so a short list is not
                    // taken for all the page has.
                    var imagesDropped = false;
                    var compose = function() {
                        var notes = [];
                        if (markdown.partOnly) notes.push('[Main content only: parts judged not to be the main content (menus, sidebars, footers, maybe comments) are left out. If something you expect is missing, repeat this call with full_page=true]');
                        if (markdown.plain) notes.push('[Plain text: the page is too large to lay out as Markdown]');
                        if (linksCut || result.links.length < links.length) notes.push('[Only the first ' + result.links.length + ' links are listed]');
                        if (imagesDropped) notes.push('[Picture links left out: the page is too large]');
                        else if (imagesCut) notes.push('[Only the first ' + result.imageLinks.length + ' picture links are listed]');
                        result.content = "# " + result.title + "\n\n" +
                                          metaStr + "\n" +
                                          "---CONTENT---\n" +
                                          // First, so a preview of a long page still shows them.
                                          (notes.length ? notes.join('\n') + '\n\n' : '') +
                                          fullText;
                    };
                    compose();
                                      
                    console.log("Content extraction complete");
                    // The JSON made here stays under four million characters (the engine or WebView
                    // quotes it once more on the way over).
                    var json = JSON.stringify(result);
                    if (json.length > 4000000) {
                        fullText = closeFence(fullText.slice(0, Math.max(0, fullText.length - (json.length - 4000000) - 1000))) +
                            '\n\n[Page text cut to fit]';
                        compose();
                        json = JSON.stringify(result);
                    }
                    // Still too big: the links and pictures carry it; drop the pictures, keep few links.
                    if (json.length > 4000000) {
                        imagesDropped = result.imageLinks.length > 0 || imagesCut;
                        result.imageLinks = [];
                        result.links = result.links.slice(0, 200);
                        compose();
                        json = JSON.stringify(result);
                    }
                    if (json.length > 4000000) {
                        return JSON.stringify({error: "Error extracting content: the page is too large to read."});
                    }
                    return json;
                } catch(e) {
                    return JSON.stringify({error: "Error extracting content: " + String(e).slice(0, 500)});
                }
            })();
        """.trimIndent()

        try {
            page.evaluateJavascript(extractionScript) { resultContent ->
                try {
                    AppLogger.d(
                            TAG,
                            "Content extraction result received. Length: ${resultContent?.length ?: 0}"
                    )
                    // The script's result comes back as a JSON string holding the JSON it made.
                    val decoded = resultContent?.let { org.json.JSONTokener(it).nextValue() as? String }
                    callback(decoded ?: resultContent ?: "null")
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error processing extracted content", e)
                    callback("Error processing content: ${e.message}")
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Exception during JavaScript evaluation", e)
            callback("Error evaluating JavaScript: ${e.message}")
        }
    }

    private fun sanitizeHeaderName(name: String?): String? {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.contains("\r") || trimmed.contains("\n")) return null
        if (trimmed.contains(":")) return null
        return trimmed
    }

    private fun sanitizeHeaderValue(value: String?): String {
        return value
            ?.replace("\r", "")
            ?.replace("\n", "")
            ?: ""
    }

    /** 自动滚动页面到底部以触发可能的懒加载内容 */
    private fun autoScrollToBottom(page: BrowserPage, scrollWaitSeconds: Int, onScrollComplete: () -> Unit) {
        val scrollWaitMillis = scrollWaitSeconds.coerceAtLeast(0) * 1000L
        val scrollScript =
                """
            (function() {
                try {
                    // 初始位置
                    var initialHeight = document.body.scrollHeight;
                    var scrollAttempts = 0;
                    var maxScrollAttempts = 3;
                    var scrollInterval;
                    var lastScrollHeight = 0;
                    
                    function smoothScroll() {
                        // 检查是否到达尝试次数上限
                        if (scrollAttempts >= maxScrollAttempts) {
                            clearInterval(scrollInterval);
                            console.log('自动滚动完成 - 达到最大尝试次数');
                            return true; // 滚动完成
                        }
                        
                        // 获取当前文档高度
                        var currentHeight = document.body.scrollHeight;
                        
                        // 如果两次滚动后高度没有变化，认为已经滚动到底部
                        if (currentHeight === lastScrollHeight && scrollAttempts > 0) {
                            scrollAttempts++;
                            console.log('内容高度未变化，尝试次数: ' + scrollAttempts);
                        } else {
                            // 更新上次高度
                            lastScrollHeight = currentHeight;
                        }
                        
                        // 执行滚动
                        var currentPosition = window.pageYOffset || document.documentElement.scrollTop;
                        var targetPosition = currentHeight - window.innerHeight;
                        var distance = targetPosition - currentPosition;
                        
                        if (Math.abs(distance) < 10) {
                            // 已接近底部，增加尝试次数
                            scrollAttempts++;
                            console.log('已接近底部，尝试次数: ' + scrollAttempts);
                            
                            // 额外触发一次滚动确保触发所有加载
                            window.scrollTo(0, targetPosition + 1);
                            
                            // 短暂等待后滚回正常位置
                            setTimeout(function() {
                                window.scrollTo(0, targetPosition);
                            }, 100);
                        } else {
                            // 平滑滚动到目标位置
                            window.scrollTo({
                                top: targetPosition,
                                behavior: 'smooth'
                            });
                            console.log('滚动到位置: ' + targetPosition + '，总高度: ' + currentHeight);
                        }
                        
                        return scrollAttempts >= maxScrollAttempts;
                    }
                    
                    // 立即执行一次初始滚动
                    var isComplete = smoothScroll();
                    if (isComplete) {
                        return 'scroll-complete';
                    }
                    
                    // 设置定时滚动
                    scrollInterval = setInterval(function() {
                        var isComplete = smoothScroll();
                        if (isComplete) {
                            clearInterval(scrollInterval);
                            console.log('自动滚动完成');
                            return 'scroll-complete';
                        }
                    }, 1000); // 每秒滚动一次
                    
                    // 无论如何，最多滚动8秒
                    setTimeout(function() {
                        clearInterval(scrollInterval);
                        console.log('自动滚动超时完成');
                    }, 8000);
                    
                    return 'scrolling-started';
                } catch(e) {
                    console.error('滚动过程出错: ' + e);
                    return 'scroll-error: ' + e;
                }
            })();
        """.trimIndent()

        try {
            AppLogger.d(TAG, "开始执行自动滚动脚本")
            page.evaluateJavascript(scrollScript) { result -> AppLogger.d(TAG, "滚动脚本初始执行结果: $result") }

            // 等待滚动完成后执行回调
            Handler(Looper.getMainLooper())
                    .postDelayed(
                            {
                                AppLogger.d(TAG, "自动滚动等待完成，继续处理")
                                onScrollComplete()
                            },
                            scrollWaitMillis
                    )
        } catch (e: Exception) {
            AppLogger.e(TAG, "执行滚动脚本时出错", e)
            // 出错时也要继续后续流程
            onScrollComplete()
        }
    }
}

/** Where one visit_web visit is. */
private enum class VisitPhase { LOADING, READING, WAITING, DONE }

/**
 * Holds an engine page's view at the size the page was made with (the screen's) and shrinks it
 * to fit, so opening a visit full screen shows the page without laying it out again mid-read.
 */
private class FixedSizePageFrame(context: Context, private val page: View) : android.widget.FrameLayout(context) {
    private val pageWidth = context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
    private val pageHeight = context.resources.displayMetrics.heightPixels.coerceAtLeast(1)

    init {
        page.pivotX = 0f
        page.pivotY = 0f
        addView(page, LayoutParams(pageWidth, pageHeight))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        page.layout(0, 0, pageWidth, pageHeight)
        val scale = if (width > 0 && height > 0) minOf(width.toFloat() / pageWidth, height.toFloat() / pageHeight) else 1f
        page.scaleX = scale
        page.scaleY = scale
        page.translationX = (width - pageWidth * scale) / 2f
    }
}

@kotlinx.serialization.Serializable
internal data class ExtractedWebData(
    val title: String,
    val url: String,
    val content: String,
    val links: List<LinkInfo> = emptyList(),
    val imageLinks: List<String> = emptyList(),
    val error: String? = null
) {
    @kotlinx.serialization.Serializable
    data class LinkInfo(val url: String, val text: String)

    fun asVisit(requestedUrl: String, includeImageLinks: Boolean): VisitWebResultData {
        val titleEnd = content.indexOf('\n')
        val hasTitle = content.startsWith("# ") && titleEnd >= 2
        val heading = if (hasTitle) content.substring(2, titleEnd).trim().ifEmpty { title } else title
        val metadata = mutableMapOf<String, String>()
        var bodyStart = if (hasTitle) titleEnd + 1 else 0
        val metaMarker = "---METADATA---\n"
        val contentMarker = "\n---CONTENT---\n"
        // The producer writes "# ", the unmodified title, then two newlines. A title may
        // itself contain a metadata marker. Only the short header is read line by line.
        val metaStart = if (hasTitle) title.length + 4 else 0
        if (content.startsWith(metaMarker, metaStart)) {
            var pos = metaStart + metaMarker.length
            val headerEnd = content.indexOf(contentMarker, pos - 1)
            if (headerEnd >= 0) {
                while (pos < headerEnd) {
                    val end = content.indexOf('\n', pos)
                    val line = content.substring(pos, end)
                    val colon = line.indexOf(':')
                    if (colon >= 0) {
                        val key = line.substring(0, colon).trim()
                        val value = line.substring(colon + 1).trim()
                        if (key.isNotEmpty() && value.isNotEmpty()) metadata[key] = value
                    }
                    pos = end + 1
                }
                bodyStart = headerEnd + contentMarker.length
            }
        }
        return VisitWebResultData(
            url = requestedUrl, title = heading, content = content.substring(bodyStart), metadata = metadata,
            links = links.map { VisitWebResultData.LinkData(it.url, it.text) },
            imageLinks = if (includeImageLinks) imageLinks else emptyList()
        )
    }
}

/** 服务生命周期所有者 - 为Compose UI提供生命周期支持 必须在主线程上初始化 */
private class ServiceLifecycleOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val viewModelStoreField = ViewModelStore()
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    init {
        // 确保在主线程上初始化
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 在主线程上，直接初始化
            savedStateRegistryController.performRestore(null)
        } else {
            // 如果不在主线程上，则记录警告（我们应该确保在主线程上创建实例）
            AppLogger.w(
                    "ServiceLifecycleOwner",
                    "Initializing not on main thread. This may cause issues."
            )
            // 在实际使用时应该避免这种情况，代码已经通过 Handler(Looper.getMainLooper()).post 确保在主线程上创建
        }
    }

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val viewModelStore: ViewModelStore
        get() = viewModelStoreField

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    fun handleLifecycleEvent(event: Lifecycle.Event) {
        // 确保生命周期事件在主线程上处理
        if (Looper.myLooper() == Looper.getMainLooper()) {
            lifecycleRegistry.handleLifecycleEvent(event)
        } else {
            // 如果不在主线程上，使用Handler将调用转到主线程
            Handler(Looper.getMainLooper()).post { lifecycleRegistry.handleLifecycleEvent(event) }
        }
    }
}
