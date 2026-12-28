package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.ai.assistance.operit.features.orbit.OrbitMailClient
import com.ai.assistance.operit.features.orbit.OrbitMailHtml
import com.ai.assistance.operit.features.orbit.OrbitPostbox
import com.ai.assistance.operit.features.orbit.OrbitSiteIcons
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The pictures of one mail, fetched for its web view: those inside the mail from its mailbox, those on
 * the web (only on a page that allows them) without cookies and never from the user's own network.
 * [may] is asked once, before the first one from the web; they wait for its answer, and on a no none is fetched
 * until [askAgain].
 */
internal class OrbitMailPictures(
    private val context: Context, private val orbitId: String, private val box: OrbitPostbox, private val mail: String,
    private val scope: CoroutineScope, private val may: suspend () -> Boolean,
) {
    @Volatile var page: OrbitMailHtml.Page? = null
    private val gate = Semaphore(4)

    /** One answer of [may], with the pictures from the web fetched on it. */
    private inner class Web {
        private val allowed = scope.async(start = CoroutineStart.LAZY) { may() }
        private val taken = AtomicLong()
        private val fetched = ConcurrentHashMap<String, Deferred<ByteArray?>>()

        fun picture(url: String): Deferred<ByteArray?> = fetched.computeIfAbsent(url) {
            scope.async(Dispatchers.IO) {
                if (!allowed.await()) return@async null
                gate.withPermit {
                    if (taken.get() >= MAX_WEB) return@withPermit null
                    runCatching { OrbitSiteIcons.picture(url, OrbitMailClient.MAX_PICTURE.toLong()) }.getOrNull()
                        // Counted once it is here; those fetched at the same time do not get past the limit together.
                        ?.takeIf { taken.addAndGet(it.size.toLong()) <= MAX_WEB }
                }
            }
        }
    }

    @Volatile private var web = Web()

    /** Those on the web, held back until now, are asked for anew by a page loaded after this. */
    fun askAgain() {
        web = Web()
    }

    private val inside: Deferred<Map<String, ByteArray>> = scope.async(Dispatchers.IO, CoroutineStart.LAZY) {
        val wanted = page?.inside?.values?.toSet().orEmpty()
        try {
            OrbitMailClient.pictures(context, orbitId, box, mail, wanted).mapValues { it.value.bytes }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not read a mail's pictures: ${e.javaClass.simpleName}")
            emptyMap()
        }
    }

    /** What the page calls [name] (p0, r0 …); null when it has no such picture. The bytes come when they are read. */
    fun open(name: String): InputStream? {
        val page = page ?: return null
        page.inside[name]?.let { cid ->
            inside.start()
            return Later { inside.await()[cid] }
        }
        page.remote[name]?.let { url ->
            val job = web.picture(url)
            return Later { job.await() }
        }
        return null
    }

    /** Read on a thread of the web view's own, which may wait. */
    private class Later(private val load: suspend () -> ByteArray?) : InputStream() {
        private val bytes by lazy {
            ByteArrayInputStream(runCatching { runBlocking { withTimeoutOrNull(WAIT_MS) { load() } } }.getOrNull() ?: ByteArray(0))
        }
        override fun read(): Int = bytes.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = bytes.read(b, off, len)
    }

    private companion object {
        const val TAG = "OrbitMailPictures"
        const val WAIT_MS = 60_000L
        /** All pictures from the web in one mail. */
        const val MAX_WEB = 30L * 1024 * 1024
    }
}

/** Whether the phone's web view can turn a mail made for a white page dark. */
internal val mailCanDarken: Boolean by lazy {
    runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING) }.getOrDefault(false)
}

/**
 * A mail's HTML, already made safe by [OrbitMailHtml], as tall as it is. The web view runs no scripts and
 * never touches the network: a picture comes through [pictures] or not at all, and a tapped link only
 * goes to [onLink]. [onBroken]: the system took the web view's process away; the mail is then shown
 * another way.
 */
@Composable
internal fun OrbitMailBody(page: OrbitMailHtml.Page, pictures: OrbitMailPictures, dark: Boolean, modifier: Modifier = Modifier,
    onLink: (String) -> Unit, onBroken: () -> Unit) {
    val link by rememberUpdatedState(onLink)
    val broken by rememberUpdatedState(onBroken)
    // Its colors are settled when it is made.
    key(dark) {
        AndroidView(
            modifier = modifier,
            factory = { context -> mailView(context, pictures, dark, { link(it) }) { broken() } },
            update = { view ->
                if (view.tag !== page) {
                    view.tag = page
                    pictures.page = page
                    view.loadDataWithBaseURL("about:blank", page.html, "text/html", "utf-8", null)
                }
            },
            onRelease = { view ->
                view.stopLoading()
                view.destroy()
            },
        )
    }
}

private fun mailView(context: Context, pictures: OrbitMailPictures, dark: Boolean, onLink: (String) -> Unit, onBroken: () -> Unit): WebView {
    // The web view darkens a page only in a theme that is dark itself, whatever the phone's own is.
    val themed = ContextThemeWrapper(context, if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
    return WebView(themed).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setBackgroundColor(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        overScrollMode = WebView.OVER_SCROLL_NEVER
        settings.apply {
            javaScriptEnabled = false
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            setGeolocationEnabled(false)
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        if (mailCanDarken) WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, dark)
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                val scheme = url.scheme?.lowercase()
                // The mail itself, and small pictures written into it: they are already here.
                if (scheme == "data" || scheme == "about") return null
                val stream = if (scheme == "cid") pictures.open(url.schemeSpecificPart.orEmpty()) else null
                // The web view tells the kind of picture by its bytes. Anything else is answered with nothing.
                return if (stream != null) WebResourceResponse("image/png", null, stream)
                    else WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Without scripts only a tap leads anywhere.
                if (request.isForMainFrame) onLink(request.url.toString())
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onBroken()
                return true
            }
        }
    }
}
