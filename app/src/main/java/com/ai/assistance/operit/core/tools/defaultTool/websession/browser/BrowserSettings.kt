package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Where words typed in the address bar are searched; [CUSTOM] uses the user's own address. */
internal enum class BrowserSearchEngine(val address: String) {
    BING("https://www.bing.com/search?q=%s"),
    GOOGLE("https://www.google.com/search?q=%s"),
    BAIDU("https://www.baidu.com/s?wd=%s"),
    SOGOU("https://www.sogou.com/web?query=%s"),
    DUCKDUCKGO("https://duckduckgo.com/?q=%s"),
    CUSTOM(""),
}

internal enum class BrowserDarkPages { OFF, ON, SYSTEM }

/** A site the user put on the new tab page. */
@Serializable
@Immutable
internal data class BrowserShortcut(val url: String, val title: String)

/**
 * The user's browser settings. They apply to the user's own tabs only; the pages an Orbit task
 * works on always open the same way.
 */
@Serializable
@Immutable
internal data class BrowserSettings(
    val searchEngine: BrowserSearchEngine = BrowserSearchEngine.BING,
    /** An address with %s where the words go. */
    val customSearch: String = "",
    val darkPages: BrowserDarkPages = BrowserDarkPages.OFF,
    val zoomPercent: Int = 100,
    val blockAds: Boolean = false,
    val javaScript: Boolean = true,
    /** Sound and video start only after a tap on the page. */
    val blockAutoplay: Boolean = false,
    val shortcuts: List<BrowserShortcut> = emptyList(),
    /** Sites the user took off the new tab page; their history stays. */
    val hiddenSites: Set<String> = emptySet(),
) {
    fun searchAddress(words: String): String {
        val address = if (searchEngine == BrowserSearchEngine.CUSTOM && isSearchAddress(customSearch)) {
            customSearch.trim()
        } else {
            searchEngine.address.ifEmpty { BrowserSearchEngine.BING.address }
        }
        return address.replace("%s", Uri.encode(words))
    }

    companion object {
        val ZOOMS = listOf(50, 75, 80, 90, 100, 110, 125, 150, 175, 200)

        /** A web address with a place for the words. */
        fun isSearchAddress(text: String): Boolean {
            val address = text.trim()
            if ("%s" !in address) return false
            val rest = when {
                address.startsWith("https://", ignoreCase = true) -> address.substring(8)
                address.startsWith("http://", ignoreCase = true) -> address.substring(7)
                else -> return false
            }
            val host = rest.substringBefore('/').substringBefore('?')
            return host.isNotEmpty() && "%s" !in host && address.none(Char::isWhitespace)
        }
    }
}

/** Keeps [BrowserSettings] on the phone, shared by every browser window. */
internal object BrowserSettingsStore {
    private const val PREFS = "browser_settings"
    private const val KEY = "settings"
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val state = MutableStateFlow(BrowserSettings())
    private var loaded = false

    fun flow(context: Context): StateFlow<BrowserSettings> {
        load(context)
        return state
    }

    /** The settings as last loaded; the defaults before the browser first opened. */
    val current: BrowserSettings get() = state.value

    fun update(context: Context, change: (BrowserSettings) -> BrowserSettings) {
        load(context)
        synchronized(this) {
            val next = change(state.value)
            if (next == state.value) return
            state.value = next
            prefs(context).edit().putString(KEY, json.encodeToString(next)).apply()
        }
    }

    private fun load(context: Context) = synchronized(this) {
        if (loaded) return@synchronized
        loaded = true
        prefs(context).getString(KEY, null)?.let { raw ->
            runCatching { json.decodeFromString<BrowserSettings>(raw) }.getOrNull()?.let { state.value = it }
        }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** How one tab shows pages: [BrowserSettings] worked out for now. */
internal data class BrowserPageLook(
    val dark: Boolean = false,
    val zoomPercent: Int = 100,
    val blockAds: Boolean = false,
    val javaScript: Boolean = true,
    val blockAutoplay: Boolean = false,
)

internal fun BrowserSettings.look(systemDark: Boolean): BrowserPageLook =
    BrowserPageLook(
        dark = darkPages == BrowserDarkPages.ON || (darkPages == BrowserDarkPages.SYSTEM && systemDark),
        zoomPercent = zoomPercent,
        blockAds = blockAds,
        javaScript = javaScript,
        blockAutoplay = blockAutoplay,
    )
