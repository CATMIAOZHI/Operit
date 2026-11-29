package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object WebSessionPermissionRequestCoordinator {
    private const val EXTRA_REQUEST_ID = "web_session_permission_request_id"
    private const val EXTRA_PERMISSIONS = "web_session_permission_list"
    private const val EXTRA_SITE = "web_session_permission_site"
    private const val EXTRA_SITE_KINDS = "web_session_permission_site_kinds"
    private const val REQUEST_TIMEOUT_MS = 30_000L
    /** A question the system kept from showing (app in the background) counts as unanswered. */
    private const val SITE_SHOW_TIMEOUT_MS = 5_000L
    private const val SITE_ANSWER_TIMEOUT_MS = 60_000L
    private const val SITE_RECHECK_MS = 500L

    private data class PendingRequest(
        val permissions: List<String>,
        val deferred: CompletableDeferred<Map<String, Boolean>>
    )

    private class PendingSiteAsk {
        val answer = CompletableDeferred<Boolean?>()
        val shown = CompletableDeferred<Unit>()
        /** Guarded by this object: the screen showing the question, and whether the ask is over. */
        var screen: WeakReference<WebSessionPermissionRequestActivity>? = null
        var over = false
    }

    private val pendingRequests = ConcurrentHashMap<String, PendingRequest>()
    private val pendingSiteAsks = ConcurrentHashMap<String, PendingSiteAsk>()
    /**
     * One site's whole question at a time, Orbit's own and then Android's: the screen has no
     * history, a second question would replace the first.
     */
    private val siteTurn = Mutex()

    /** Runs [block] when no other site's question is open; see [siteTurn]. */
    suspend fun <T> inSiteTurn(block: suspend () -> T): T = siteTurn.withLock { block() }

    /**
     * Asks the user whether [site] may use [kinds] (camera, microphone, location...): true allows,
     * false refuses, null when the question was closed without an answer, could not be shown, went
     * unanswered for a minute, or stopped being [stillWanted] (tab closed, page moved on), also
     * right after the answer. Call inside [inSiteTurn].
     */
    suspend fun askSite(
        context: Context,
        site: String,
        kinds: List<String>,
        stillWanted: () -> Boolean = { true },
    ): Boolean? {
        if (kinds.isEmpty() || !stillWanted()) return null
        val requestId = UUID.randomUUID().toString()
        val pending = PendingSiteAsk()
        pendingSiteAsks[requestId] = pending
        try {
            val launched =
                withContext(Dispatchers.Main) {
                    launch(context) { intent ->
                        intent.putExtra(EXTRA_REQUEST_ID, requestId)
                        intent.putExtra(EXTRA_SITE, site)
                        intent.putStringArrayListExtra(EXTRA_SITE_KINDS, ArrayList(kinds))
                    }
                }
            if (!launched) return null
            if (withTimeoutOrNull(SITE_SHOW_TIMEOUT_MS) { pending.shown.await() } == null &&
                !pending.answer.isCompleted
            ) {
                return null
            }
            var waited = 0L
            while (waited < SITE_ANSWER_TIMEOUT_MS) {
                val answered = withTimeoutOrNull(SITE_RECHECK_MS) { pending.answer.await() }
                if (pending.answer.isCompleted) return if (stillWanted()) answered else null
                if (!stillWanted()) return null
                waited += SITE_RECHECK_MS
            }
            return null
        } finally {
            pendingSiteAsks.remove(requestId)
            pending.answer.complete(null)
            val screen = synchronized(pending) {
                pending.over = true
                pending.screen?.get()
            }
            if (screen != null) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { screen.closeSiteAsk() }
            }
        }
    }

    internal fun completeSiteAsk(requestId: String, allow: Boolean?) {
        pendingSiteAsks.remove(requestId)?.answer?.complete(allow)
    }

    /**
     * Ties [screen] to the question before it shows it; false when the question is already over,
     * and the screen should close. Once tied, ending the question closes this screen.
     */
    internal fun bindSiteScreen(requestId: String, screen: WebSessionPermissionRequestActivity): Boolean {
        val pending = pendingSiteAsks[requestId] ?: return false
        synchronized(pending) {
            if (pending.over) return false
            pending.screen = WeakReference(screen)
        }
        pending.shown.complete(Unit)
        return true
    }

    /**
     * Android's prompt for [permissions]. [stillWanted] is looked at on the main thread right
     * before the prompt opens (where a page moves on): when false, nothing shows and none are given.
     */
    suspend fun requestPermissions(
        context: Context,
        permissions: Collection<String>,
        stillWanted: () -> Boolean = { true },
    ): Map<String, Boolean> {
        val requested =
            permissions
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
        if (requested.isEmpty()) {
            return emptyMap()
        }

        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Map<String, Boolean>>()
        pendingRequests[requestId] = PendingRequest(requested, deferred)

        val launchSucceeded =
            withContext(Dispatchers.Main) {
                stillWanted() && launchPermissionActivity(context, requestId, requested)
            }
        if (!launchSucceeded) {
            return requested.associateWith { false }.also {
                pendingRequests.remove(requestId)
            }
        }

        return withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            deferred.await()
        } ?: requested.associateWith { false }.also {
            pendingRequests.remove(requestId)
        }
    }

    private fun launchPermissionActivity(
        context: Context,
        requestId: String,
        permissions: List<String>
    ): Boolean =
        launch(context) { intent ->
            intent.putExtra(EXTRA_REQUEST_ID, requestId)
            intent.putStringArrayListExtra(EXTRA_PERMISSIONS, ArrayList(permissions))
        }

    private fun launch(context: Context, fill: (Intent) -> Unit): Boolean {
        return runCatching {
            val currentActivity = ActivityLifecycleManager.getCurrentActivity()
            if (currentActivity != null && !currentActivity.isFinishing && !currentActivity.isDestroyed) {
                currentActivity.startActivity(
                    Intent(currentActivity, WebSessionPermissionRequestActivity::class.java).also(fill)
                )
            } else {
                context.startActivity(
                    Intent(context, WebSessionPermissionRequestActivity::class.java).also(fill).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
            true
        }.getOrDefault(false)
    }

    internal fun completeRequest(
        requestId: String,
        permissions: Map<String, Boolean>
    ) {
        val pending = pendingRequests.remove(requestId) ?: return
        val normalized =
            pending.permissions.associateWith { permission ->
                permissions[permission] == true
            }
        pending.deferred.complete(normalized)
    }

    internal fun cancelRequest(requestId: String) {
        val pending = pendingRequests.remove(requestId) ?: return
        pending.deferred.complete(pending.permissions.associateWith { false })
    }

    internal fun requestIdExtra(): String = EXTRA_REQUEST_ID

    internal fun permissionsExtra(): String = EXTRA_PERMISSIONS

    internal fun siteExtra(): String = EXTRA_SITE

    internal fun siteKindsExtra(): String = EXTRA_SITE_KINDS
}

class WebSessionPermissionRequestActivity : ComponentActivity() {
    private var requestId: String = ""
    private var resultDelivered = false
    private var siteDialog: android.app.AlertDialog? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            resultDelivered = true
            WebSessionPermissionRequestCoordinator.completeRequest(requestId, permissions)
            finish()
            overridePendingTransition(0, 0)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.decorView.alpha = 0f

        requestId = intent.getStringExtra(WebSessionPermissionRequestCoordinator.requestIdExtra()).orEmpty()
        val site = intent.getStringExtra(WebSessionPermissionRequestCoordinator.siteExtra())
        if (site != null) {
            askSite(site, intent.getStringArrayListExtra(WebSessionPermissionRequestCoordinator.siteKindsExtra()).orEmpty())
            return
        }
        val permissions =
            intent.getStringArrayListExtra(WebSessionPermissionRequestCoordinator.permissionsExtra())
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                .orEmpty()

        if (requestId.isBlank() || permissions.isEmpty()) {
            finishWithCancel()
            return
        }

        if (savedInstanceState == null) {
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    override fun onDestroy() {
        // Closed with the screen, without answering from here: a rotation keeps the question open.
        siteDialog?.setOnDismissListener(null)
        siteDialog?.setOnCancelListener(null)
        siteDialog?.dismiss()
        siteDialog = null
        if (isFinishing && !isChangingConfigurations && !resultDelivered && requestId.isNotBlank()) {
            WebSessionPermissionRequestCoordinator.completeSiteAsk(requestId, null)
            WebSessionPermissionRequestCoordinator.cancelRequest(requestId)
        }
        super.onDestroy()
    }

    // The site's own question, before Android's: a site gets the camera, microphone or location
    // only once the user allowed that site, even when Orbit already holds the phone permission.
    private fun askSite(site: String, kinds: List<String>) {
        if (requestId.isBlank() || kinds.isEmpty() || !WebSessionPermissionRequestCoordinator.bindSiteScreen(requestId, this)) {
            resultDelivered = true
            if (requestId.isNotBlank()) WebSessionPermissionRequestCoordinator.completeSiteAsk(requestId, null)
            finish()
            overridePendingTransition(0, 0)
            return
        }
        val names = kinds.joinToString(getString(R.string.web_session_site_permission_separator)) { kind ->
            when (kind) {
                "camera" -> getString(R.string.web_session_site_permission_camera)
                "microphone" -> getString(R.string.web_session_site_permission_microphone)
                "location" -> getString(R.string.web_session_site_permission_location)
                "protected_media" -> getString(R.string.web_session_site_permission_protected_media)
                "midi" -> getString(R.string.web_session_site_permission_midi)
                else -> kind
            }
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val theme =
            if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        val shownSite = site.ifBlank { getString(R.string.web_session_site_permission_this_page) }
        fun answer(allow: Boolean?) {
            if (resultDelivered) return
            resultDelivered = true
            WebSessionPermissionRequestCoordinator.completeSiteAsk(requestId, allow)
            finish()
            overridePendingTransition(0, 0)
        }
        siteDialog = android.app.AlertDialog.Builder(this, theme)
            .setTitle(getString(R.string.web_session_site_permission_title, shownSite))
            .setMessage(getString(R.string.web_session_site_permission_message, shownSite, names))
            .setPositiveButton(R.string.web_session_site_permission_allow) { _, _ -> answer(true) }
            .setNegativeButton(R.string.web_session_site_permission_block) { _, _ -> answer(false) }
            .setOnCancelListener { answer(null) }
            .setOnDismissListener { if (!isChangingConfigurations) answer(null) }
            .show()
    }

    /** The question no longer matters (timed out, tab closed, site left): close it unanswered. */
    internal fun closeSiteAsk() {
        if (isFinishing || isDestroyed) return
        resultDelivered = true
        siteDialog?.setOnDismissListener(null)
        siteDialog?.setOnCancelListener(null)
        siteDialog?.dismiss()
        finish()
        overridePendingTransition(0, 0)
    }

    private fun finishWithCancel() {
        if (requestId.isNotBlank()) {
            WebSessionPermissionRequestCoordinator.cancelRequest(requestId)
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
