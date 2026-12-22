package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import android.net.Uri
import android.webkit.PermissionRequest
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred

/** The user's answer to a site's request in the browser bar. */
internal enum class SitePermissionAnswer { ONCE, ALWAYS, BLOCK }

/**
 * A site's camera, microphone or location request shown as a bar in its tab. It waits for the user,
 * who may put it aside ([collapsed]) to look at the site first; it ends when the page moves on or
 * the tab closes. Main thread, apart from [answer].
 */
internal class PendingSitePermission(
    val id: Long,
    val origin: String?,
    val kinds: List<String>,
    /** False once the request no longer matters: the page moved on, the tab closed, the page withdrew it. */
    val stillWanted: () -> Boolean,
) {
    /** Null: the question ended without an answer. */
    val answer = CompletableDeferred<SitePermissionAnswer?>()
    var collapsed = false
}

/** A page's permission request still waiting for its answer. */
internal class LivePageRequest {
    /** Set when the page withdrew the request: its answer is not used. */
    val withdrawn = java.util.concurrent.atomic.AtomicBoolean(false)
    /** The request's work while it waits behind another question of its tab; withdrawing ends it. */
    @Volatile var queuedJob: kotlinx.coroutines.Job? = null
}

/**
 * Per-site answers to camera, microphone and location requests, kept per login profile. A site
 * with no saved answer goes through the usual Android permission prompt.
 */
internal object BrowserSitePermissions {
    private const val PREFS = "browser_site_permissions"
    /**
     * Saved "allow" written only after the user said yes in Orbit's own question. The old "allow"
     * value could come straight from a tool call, so it no longer counts and the site asks again.
     */
    private const val ALLOWED = "user_allow"
    private const val DENIED = "deny"
    val KINDS = listOf("camera", "microphone", "location", "protected_media", "midi")

    fun kindForResource(resource: String): String? =
        when (resource) {
            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "camera"
            PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "microphone"
            PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> "protected_media"
            PermissionRequest.RESOURCE_MIDI_SYSEX -> "midi"
            else -> null
        }

    /** "https://example.com" from any URL on the site; null when it has no web origin. */
    fun originOf(raw: String): String? {
        val uri = runCatching { Uri.parse(raw.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        if (scheme != "http" && scheme != "https") return null
        val port = uri.port.takeIf { it > 0 && !(scheme == "https" && it == 443) && !(scheme == "http" && it == 80) }
        return "$scheme://$host" + (port?.let { ":$it" } ?: "")
    }

    /** Private tabs' answers: never written down. */
    private val incognito = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun key(profile: String, origin: String, kind: String) = "$profile\u0001$origin\u0001$kind"

    fun decision(context: Context, profile: String, origin: String, kind: String): Boolean? {
        if (profile == BrowserProfiles.INCOGNITO) return incognito[key(profile, origin, kind)]
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return when (prefs.getString(key(profile, origin, kind), null)) {
            ALLOWED -> true
            DENIED -> false
            else -> null
        }
    }

    /** [allow] null forgets the answer; kind "all" covers every kind. Allow only on the user's word. */
    fun set(context: Context, profile: String, origin: String, kind: String, allow: Boolean?) {
        val kinds = if (kind == "all") KINDS else listOf(kind)
        if (profile == BrowserProfiles.INCOGNITO) {
            kinds.forEach { k ->
                if (allow == null) incognito.remove(key(profile, origin, k)) else incognito[key(profile, origin, k)] = allow
            }
            return
        }
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        kinds.forEach { k ->
            if (allow == null) {
                editor.remove(key(profile, origin, k))
            } else {
                editor.putString(key(profile, origin, k), if (allow) ALLOWED else DENIED)
            }
        }
        editor.apply()
    }

    /** (origin, kind, allowed) for one profile. */
    fun list(context: Context, profile: String): List<Triple<String, String, Boolean>> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.mapNotNull { (k, v) ->
            val parts = k.split('\u0001')
            if (parts.size != 3 || parts[0] != profile || (v != ALLOWED && v != DENIED)) {
                null
            } else {
                Triple(parts[1], parts[2], v == ALLOWED)
            }
        }.sortedWith(compareBy({ it.first }, { it.second }))

    /** Drops every saved answer of a deleted Orbit's profile. */
    fun clearProfile(context: Context, profile: String) {
        if (profile == BrowserProfiles.INCOGNITO) return incognito.clear()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("$profile\u0001") }.forEach(editor::remove)
        editor.apply()
    }
}

/**
 * What a log line keeps of an address: its site only. Paths, queries and fragments may hold sign-in
 * codes or signed links, and logs are exported with diagnostics.
 */
internal fun siteForLog(url: String?): String =
    url?.let(BrowserSitePermissions::originOf)
        ?: url?.substringBefore(':', "")?.takeIf { it.isNotBlank() && it.length <= 20 }?.let { "$it:" }
        ?: "(no address)"
