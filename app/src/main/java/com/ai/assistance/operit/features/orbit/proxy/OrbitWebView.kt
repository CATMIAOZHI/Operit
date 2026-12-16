package com.ai.assistance.operit.features.orbit.proxy

import android.content.Context
import android.util.AttributeSet
import android.webkit.WebView

/**
 * The WebView every page of Orbit's is shown in. With Orbit Proxy on, a page it is asked to load
 * waits, in this view, until the proxy is ready and the app's WebViews follow it, so not even
 * the first page can go out directly; then it loads by itself. Where WebViews cannot follow the
 * proxy, it shows why instead of any page. With the proxy off it is a plain WebView.
 */
open class OrbitWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle,
) : WebView(context, attrs, defStyleAttr), OrbitNet.WebWaiter {
    /** Loads asked for while waiting, in order; this view's own, gone with it. */
    private val waiting = ArrayList<() -> Unit>()
    private var refusalShown = false

    private fun load(block: () -> Unit) {
        if (OrbitNet.webMayLoad(this)) {
            block()
            return
        }
        val refused = OrbitNet.webRefused
        if (refused == null) waiting += block else showRefusal(refused)
    }

    private fun showRefusal(reason: String) {
        waiting.clear()
        if (refusalShown) return
        refusalShown = true
        // A page made here, with nothing to fetch: it only says why no page opens.
        super.loadDataWithBaseURL(null, refusalPage(reason), "text/html", "utf-8", null)
    }

    override fun webOpened() {
        post {
            val pending = waiting.toList()
            waiting.clear()
            // Each goes through the gate again: should the proxy have dropped since, they wait on.
            pending.forEach { load(it) }
        }
    }

    override fun webRefused(reason: String) {
        post { showRefusal(reason) }
    }

    override fun destroy() {
        waiting.clear()
        OrbitNet.webCancel(this)
        super.destroy()
    }

    override fun loadUrl(url: String) = load { super.loadUrl(url) }

    override fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) =
        load { super.loadUrl(url, additionalHttpHeaders) }

    override fun loadData(data: String, mimeType: String?, encoding: String?) =
        load { super.loadData(data, mimeType, encoding) }

    override fun loadDataWithBaseURL(baseUrl: String?, data: String, mimeType: String?, encoding: String?, historyUrl: String?) =
        load { super.loadDataWithBaseURL(baseUrl, data, mimeType, encoding, historyUrl) }

    override fun postUrl(url: String, postData: ByteArray) = load { super.postUrl(url, postData) }

    override fun reload() = load { super.reload() }

    private fun refusalPage(reason: String): String {
        val text = reason.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width\"></head>" +
            "<body style=\"font-family:sans-serif;padding:24px;color:#555;line-height:1.6\">$text</body></html>"
    }
}