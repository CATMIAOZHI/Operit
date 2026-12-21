package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.net.Uri
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.features.orbit.OrbitBrowserControl
import com.ai.assistance.operit.features.orbit.OrbitVault

/**
 * Types a vault value into the current page for Orbit's vault tool. Unlike browser_type the value is
 * never echoed: the page must be [site] over https, and the value is masked in everything returned.
 */
internal fun StandardBrowserSessionTools.typeVaultValue(
    toolName: String,
    ref: String,
    value: String,
    site: String,
    submit: Boolean,
    /** The value is a password: it only goes into a password box. */
    password: Boolean = false,
): ToolResult = OrbitBrowserControl.aiCall {
    val session = getSession(null) ?: return@aiCall error(toolName, "No active browser tab. Open the sign-in page first.")
    val wrongSite = "The current page is not $site over https. Open that site's sign-in page, wait for it to load, and retry."
    if (session.isLoading || !session.pageLoaded) {
        return@aiCall error(toolName, "The page is still loading. Wait for it to finish, take a new snapshot and retry.")
    }
    // Both the navigation target and the live document must be the site; the fill script checks again.
    val live = readCurrentUrl(session.page, "")
    if (listOf(session.currentUrl, live).any { url ->
            val uri = runCatching { Uri.parse(url) }.getOrNull()
            uri?.scheme != "https" || !OrbitVault.matchesHost(uri.host.orEmpty(), site)
        }) {
        return@aiCall error(toolName, wrongSite)
    }
    runOnMainSync<Unit> { ensureSessionAttachedOnMain(session.id) }
    if (requireSnapshotNode(session, ref) == null) {
        return@aiCall error(toolName, "Ref $ref was not found in the current snapshot. Capture a new snapshot and retry.")
    }
    val markers = captureActionMarkers(session)
    try {
        typeIntoElementByRef(session.page, ref, value, submit, false, requiredSite = site, passwordField = password)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Never pass the script error on: it is built from a script that holds the value.
        return@aiCall error(toolName, when {
            e.message.orEmpty().contains("wrong_site") -> wrongSite
            e.message.orEmpty().contains("not_password_field") -> "That box is not a password box, so the password was not typed. " +
                "Use the ref of the password box from a new snapshot; if the site shows the password as plain text, switch it back to hidden first."
            else -> "Could not fill that field. Take a new snapshot and check the ref."
        })
    }
    val settlement = settleBrowserAction(
        initialSession = session,
        markers = markers,
        policy = if (submit) BrowserToolActionPolicy(
            waitForDocumentReady = true, waitForTimeSeconds = 0.5) else BrowserToolActionPolicy(),
    )
    val response = buildSettledBrowserResponse(
        settlement = settlement,
        code = "await ${locatorExpressionForRef(session, ref)}.fill(/* from the vault */);",
        result = "Filled from the vault",
    )
    ok(toolName, OrbitVault.redact(response, listOf(value)))
}

/** The host of the page in the current tab when it is https and loaded; null otherwise. */
internal fun StandardBrowserSessionTools.currentHttpsHost(): String? {
    val session = getSession(null) ?: return null
    if (session.isLoading || !session.pageLoaded) return null
    return runCatching { Uri.parse(session.currentUrl) }.getOrNull()?.takeIf { it.scheme == "https" }?.host?.lowercase()
}

/**
 * What the user sees of the page in [orbitId]'s browser tab, for reading a QR code on it when the
 * user asks. Only the picture is made, in memory; it is never saved or shown to Orbit.
 */
internal object OrbitBrowserPicture {
    /** The tab's login set; reads settings, so call off the main thread. */
    fun profile(context: android.content.Context, orbitId: String): String = BrowserProfiles.forOrbit(context, orbitId)

    /** Longest side of the picture: enough for a QR code, small enough for a phone's memory. */
    private const val MAX_SIDE = 2000

    /**
     * Null when this Orbit has no tab, or it has not drawn anything yet. Takes the picture the same
     * way browser screenshots do: an engine tab's view draws blank unless its frame is pinned first.
     */
    suspend fun capture(profile: String): android.graphics.Bitmap? {
        val main = kotlinx.coroutines.Dispatchers.Main
        val session = kotlinx.coroutines.withContext(main) {
            val sessions = StandardBrowserSessionTools.sessions
            StandardBrowserSessionTools.lastActiveByProfile[profile]?.let { sessions[it] }
                ?.takeIf { it.profileName == profile }
                ?: sessions.values.filter { it.profileName == profile }.maxByOrNull { it.createdAt }
        } ?: return null
        val engine = session.page as? EngineBrowserPage
        var screenshot = false
        var pinned = false
        try {
            if (engine != null) {
                val ready = kotlinx.coroutines.withContext(main) {
                    engine.beginScreenshot()
                    screenshot = true
                    engine.beginFrameCapture().also { pinned = true }
                }
                val drawn = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    ready.await(2, java.util.concurrent.TimeUnit.SECONDS)
                }
                if (!drawn) return null
            }
            return kotlinx.coroutines.withContext(main) {
                if (StandardBrowserSessionTools.sessions[session.id] !== session) return@withContext null
                runCatching {
                    // With the frame pinned the view draws itself, straight at the small size,
                    // so a huge page view never becomes a huge picture.
                    val view = session.page.view
                    if (view.width <= 0 || view.height <= 0) return@runCatching null
                    val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(view.width, view.height))
                    val bitmap = android.graphics.Bitmap.createBitmap(
                        maxOf(1, (view.width * scale).toInt()), maxOf(1, (view.height * scale).toInt()),
                        android.graphics.Bitmap.Config.ARGB_8888)
                    android.graphics.Canvas(bitmap).apply { scale(scale, scale) }.let(view::draw)
                    bitmap
                }.getOrNull()
            }
        } finally {
            if (engine != null) StandardBrowserSessionTools.mainHandler.post {
                if (pinned) engine.endFrameCapture()
                if (screenshot) engine.endScreenshot()
            }
        }
    }
}

/**
 * Fills a two-step code for Orbit's vault tool: into [ref], or the page's own code box when [ref]
 * is null. [code] is worked out just before typing; the page must be one of [sites] over https and
 * the code is masked in everything returned, so Orbit only hears whether it worked.
 */
internal fun StandardBrowserSessionTools.typeVaultTotp(
    toolName: String,
    ref: String?,
    sites: List<String>,
    submit: Boolean,
    code: () -> String,
): ToolResult = OrbitBrowserControl.aiCall {
    val session = getSession(null) ?: return@aiCall error(toolName, "No active browser tab. Open the sign-in page first.")
    val wrongSite = "The current page is not a site this two-step key is linked to (${sites.joinToString()}) over https."
    if (session.isLoading || !session.pageLoaded) {
        return@aiCall error(toolName, "The page is still loading. Wait for it to finish and retry.")
    }
    val live = readCurrentUrl(session.page, "")
    if (listOf(session.currentUrl, live).any { url ->
            val uri = runCatching { Uri.parse(url) }.getOrNull()
            uri?.scheme != "https" || sites.none { OrbitVault.matchesHost(uri.host.orEmpty(), it) }
        }) {
        return@aiCall error(toolName, wrongSite)
    }
    runOnMainSync<Unit> { ensureSessionAttachedOnMain(session.id) }
    if (ref != null && requireSnapshotNode(session, ref) == null) {
        return@aiCall error(toolName, "Ref $ref was not found in the current snapshot. Capture a new snapshot and retry, " +
            "or leave ref out so the code box is found by itself.")
    }
    val markers = captureActionMarkers(session)
    val value = code()
    val boxes = try {
        fillOtpCode(session.page, ref, value, sites, submit).trim('"').toIntOrNull() ?: 1
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Never pass the script error on: it is built from a script that holds the code.
        val message = e.message.orEmpty()
        return@aiCall error(toolName, when {
            message.contains("wrong_site") -> wrongSite
            message.contains("no_field") -> "No verification code box was found on this page. Take a snapshot and pass the code box's ref."
            message.contains("ambiguous") -> "Several boxes could be the code box. Take a snapshot and pass the code box's ref."
            message.contains("not_input") -> "That ref is not a text box. Pass the ref of the code box from a new snapshot."
            else -> "Could not fill the code. Take a new snapshot, then retry with the code box's ref."
        })
    }
    settleBrowserAction(
        initialSession = session,
        markers = markers,
        policy = if (submit) BrowserToolActionPolicy(
            waitForDocumentReady = true, waitForTimeSeconds = 0.5) else BrowserToolActionPolicy(),
    )
    // Only a fixed line: what the page shows right after (a snapshot, its console) could spell the digits out.
    ok(toolName, "Filled the current verification code from the vault into $boxes box(es)" +
        (if (submit) " and pressed Enter" else "") + ". Take a new snapshot to see what the page shows now.")
}
