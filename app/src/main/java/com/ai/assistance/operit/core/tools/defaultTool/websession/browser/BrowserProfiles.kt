package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.util.AppLogger

/**
 * Which saved logins a browser tab uses. The main app has one set and each Orbit always has its
 * own; only a WebView that cannot keep them apart puts every tab on the main app's set. Deleting
 * the Orbit removes its set.
 */
internal object BrowserProfiles {
    private const val TAG = "BrowserProfiles"
    const val MAIN: String = Profile.DEFAULT_PROFILE_NAME
    /**
     * The user's private tabs: kept in memory only and gone with the last of them. Built-in engine
     * only. No tool call ever runs under it, so the AI cannot reach these tabs.
     */
    const val INCOGNITO: String = "incognito"

    /** The profile of the AI tool call running on this thread; null for the user's own taps. */
    private val callScope = ThreadLocal<String?>()

    fun orbitProfileName(orbitId: String): String =
        "orbit-" + orbitId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }

    /**
     * Whether tabs can keep logins apart: always with the built-in engine, otherwise when this
     * phone's WebView can. Without it every tab uses [MAIN].
     */
    fun isSupported(): Boolean = BrowserEngines.current != null || webViewSupportsProfiles()

    private fun webViewSupportsProfiles(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)

    /**
     * The profile for an AI call: its Orbit's, or [MAIN]. Package calls run on their own thread
     * without the tool runtime, so they carry the host-filled chat ID as a reserved parameter.
     */
    fun forCurrentCaller(context: Context, tool: AITool): String {
        if (!isSupported()) return MAIN
        val chatId = callerChatId(tool)
        val root = chatId?.let {
            com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator.getInstance(context).rootChatOf(it)
        }
        val orbit =
            runCatching { OrbitPreferences.getInstance(context).loadedSettingsBlocking().let {
                it.ownerForChat(chatId) ?: it.ownerForChat(root)
            } }
                .getOrNull() ?: return MAIN
        return orbitProfileName(orbit.id)
    }

    /** The chat an AI browser call comes from: the tool runtime's, or the one a package call carries. */
    fun callerChatId(tool: AITool): String? =
        ToolExecutionManager.currentToolRuntimeContext()?.callerChatId?.takeIf { it.isNotBlank() }
            ?: tool.parameters.find { it.name == "__operit_package_chat_id" }?.value?.trim()?.takeIf { it.isNotBlank() }

    /** The profile an Orbit's browser uses now. */
    fun forOrbit(context: Context, orbitId: String): String {
        if (!isSupported()) return MAIN
        val orbit = OrbitPreferences.getInstance(context).loadedSettingsBlocking().orbits.firstOrNull { it.id == orbitId }
        return if (orbit == null) MAIN else orbitProfileName(orbitId)
    }

    fun currentScope(): String? = callScope.get()

    fun <T> withScope(profile: String?, block: () -> T): T {
        val previous = callScope.get()
        callScope.set(profile)
        return try { block() } finally { callScope.set(previous) }
    }

    /**
     * Must run on the main thread, right after the WebView is built and before it loads anything.
     * Fails instead of quietly falling back, so an Orbit tab never runs on the main app's logins.
     */
    fun applyTo(webView: WebView, profile: String) {
        // The WebView would keep this set on disk.
        check(profile != INCOGNITO) { "Private tabs need the built-in browser" }
        if (profile == MAIN || !webViewSupportsProfiles()) {
            // A tab that fell back from the engine must not take the main app's logins for an Orbit.
            check(profile == MAIN || BrowserEngines.current == null) { "This WebView cannot keep the Orbit's logins apart" }
            return
        }
        try {
            ProfileStore.getInstance().getOrCreateProfile(profile)
            WebViewCompat.setProfile(webView, profile)
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Could not give the tab its own logins: ${e.message}")
            throw IllegalStateException("Could not open this Orbit's own browser logins: ${e.message}", e)
        }
    }

    /** Cookies of [profile]; main-thread only, like the WebView profile API itself. Throws rather than hand back the main app's. */
    fun cookieManager(profile: String): CookieManager {
        if (profile == MAIN || !webViewSupportsProfiles()) return CookieManager.getInstance()
        return ProfileStore.getInstance().getOrCreateProfile(profile).cookieManager
    }

    /**
     * Cookie header for [url] in [profile], usable from any thread. [onEngine] says which browser
     * the tab runs on: a tab the engine could not open runs on the WebView, with its cookies.
     */
    fun cookieFor(profile: String, url: String, onEngine: Boolean = BrowserEngines.current != null): String? {
        if (onEngine) BrowserEngines.current?.let { return it.cookieFor(profile, url) }
        if (profile == MAIN || !webViewSupportsProfiles()) return CookieManager.getInstance().getCookie(url)
        // Only the profile's cookie store is looked up on the main thread; it is read where called.
        return onMain { cookieManager(profile) }?.getCookie(url)
    }

    /**
     * Stores Set-Cookie lines for [url] in [profile], in the browser the tab runs on (see
     * [cookieFor]), and writes them to disk once; true when the browser took every line. Off the
     * main thread only: the WebView answers on the main thread, which this waits for.
     */
    fun setCookies(profile: String, url: String, setCookies: List<String>, onEngine: Boolean = BrowserEngines.current != null): Boolean {
        if (setCookies.isEmpty()) return true
        if (onEngine) BrowserEngines.current?.let { return it.setCookies(profile, url, setCookies) }
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val latch = java.util.concurrent.CountDownLatch(setCookies.size)
        val accepted = java.util.concurrent.atomic.AtomicInteger(0)
        val store = java.util.concurrent.atomic.AtomicReference<CookieManager?>()
        Handler(Looper.getMainLooper()).post {
            val cookies =
                runCatching {
                    if (profile == MAIN || !webViewSupportsProfiles()) CookieManager.getInstance() else cookieManager(profile)
                }.getOrNull()
            store.set(cookies)
            setCookies.forEach { line ->
                if (cookies == null) {
                    latch.countDown()
                } else {
                    runCatching {
                        cookies.setCookie(url, line) { ok ->
                            if (ok == true) accepted.incrementAndGet()
                            latch.countDown()
                        }
                    }.onFailure { latch.countDown() }
                }
            }
        }
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        // Written to disk here: flush may wait on the disk, never on the main thread.
        runCatching { store.get()?.flush() }
        return accepted.get() == setCookies.size
    }

    private const val PENDING_PREFS = "browser_profiles"
    private const val PENDING_KEY = "pending_delete"

    /**
     * Signs the browser an Orbit uses out of every site: its cookies and site storage. On a WebView
     * without profiles that is the main app's browser. Main thread only; [onDone] gets whether it
     * worked. With the engine, the WebView's logins go too: a tab the engine could not open ran there.
     */
    fun clearOrbitLogins(orbitId: String, onDone: (Boolean) -> Unit) =
        clearLogins(if (!isSupported()) MAIN else orbitProfileName(orbitId), onDone)

    /** Signs [profile] out of every site, as [clearOrbitLogins] does for an Orbit's. Main thread only. */
    fun clearLogins(profile: String, onDone: (Boolean) -> Unit) {
        val engine = BrowserEngines.current
        if (engine == null) {
            clearWebViewLogins(profile, onDone = onDone)
            return
        }
        val clearWebView = profile == MAIN || (profile != INCOGNITO && webViewSupportsProfiles())
        try {
            engine.clearLogins(profile) { engineOk ->
                if (clearWebView) clearWebViewLogins(profile, existingOnly = true) { onDone(engineOk && it) } else onDone(engineOk)
            }
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Could not clear the browser logins: ${e.message}")
            onDone(false)
        }
    }

    /** [existingOnly] leaves alone an Orbit profile the WebView never had, instead of making one to clear. */
    private fun clearWebViewLogins(profile: String, existingOnly: Boolean = false, onDone: (Boolean) -> Unit) {
        try {
            val orbitProfile =
                if (profile == MAIN) null
                else if (existingOnly) ProfileStore.getInstance().getProfile(profile) ?: return onDone(true)
                else ProfileStore.getInstance().getOrCreateProfile(profile)
            val storage =
                orbitProfile?.webStorage ?: android.webkit.WebStorage.getInstance()
            storage.deleteAllData()
            val cookies = orbitProfile?.cookieManager ?: CookieManager.getInstance()
            cookies.removeAllCookies {
                // Writing cookies to disk can take a moment; keep it off the main thread.
                val main = Handler(Looper.getMainLooper())
                Thread {
                    val flushed = runCatching { cookies.flush() }.isSuccess
                    main.post { onDone(flushed) }
                }.start()
            }
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Could not clear the browser logins: ${e.message}")
            onDone(false)
        }
    }

    /**
     * Removes a deleted Orbit's logins. WebView refuses to delete a profile this process has
     * already loaded, so the name is written down first and removed for good at the next start,
     * before anything loads it. A profile this process never touched goes right away.
     */
    fun deleteOrbitData(context: Context, orbitId: String) {
        val name = orbitProfileName(orbitId)
        BrowserSitePermissions.clearProfile(context.applicationContext, name)
        val prefs = context.applicationContext.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
        // Written down even when this WebView cannot handle profiles: a later one may have the data.
        prefs.edit().putStringSet(PENDING_KEY, pendingNames(prefs) + name).apply()
        Handler(Looper.getMainLooper()).post {
            BrowserEngines.current?.let { engine ->
                runCatching { engine.deleteProfile(name) }
                    .onFailure { AppLogger.w(TAG, "The Orbit's browser data could not be removed: ${it.message}") }
                BrowserExtensions.forget(context, name)
            }
            if (webViewSupportsProfiles()) deletePending(prefs, setOf(name))
        }
    }

    /** Call once on the main thread at app start, before any browser tab exists. */
    fun deletePendingAtStartup(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
        val pending = pendingNames(prefs)
        // Kept until a WebView that supports profiles can actually remove them.
        if (pending.isEmpty() || !webViewSupportsProfiles()) return
        deletePending(prefs, pending)
    }

    private fun pendingNames(prefs: android.content.SharedPreferences): Set<String> =
        prefs.getStringSet(PENDING_KEY, null)?.toSet().orEmpty()

    private fun deletePending(prefs: android.content.SharedPreferences, names: Set<String>) {
        val done =
            names.filter { name ->
                runCatching { ProfileStore.getInstance().deleteProfile(name) }
                    .onFailure { AppLogger.i(TAG, "Orbit browser data stays until the next start: ${it.message}") }
                    .isSuccess
            }
        if (done.isNotEmpty()) prefs.edit().putStringSet(PENDING_KEY, pendingNames(prefs) - done.toSet()).apply()
    }

    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrNull()
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: T? = null
        Handler(Looper.getMainLooper()).post {
            try { result = block() } catch (_: Throwable) {} finally { latch.countDown() }
        }
        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return result
    }
}
