package com.ai.assistance.operit.features.orbit.credentials

import android.app.Activity
import android.app.AlertDialog
import android.content.res.Configuration
import android.widget.Toast
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Asks the user whether to trust a browser Orbit does not know (a build of its own, a less common
 * one): what it means, then their fingerprint or screen lock. Trusted, its web addresses are believed
 * like a listed browser's, as long as it stays signed by the same keys.
 */
internal object OrbitBrowserTrustPrompt {
    enum class Outcome {
        TRUSTED,
        /** The user said no or did not pass the check. */
        DECLINED,
        /** Not a browser that may be trusted, or it changed while the user was asked. */
        REFUSED,
    }

    suspend fun confirm(activity: Activity, packageName: String): Outcome {
        // The keys seen now are the ones trusted: if the app is replaced meanwhile, nothing is saved.
        val (signers, name) = withContext(Dispatchers.IO) {
            val signers = OrbitCredentialTrust.signers(activity, packageName)
            if (!OrbitCredentialTrust.mayTrust(activity, packageName, signers)) return@withContext null
            signers to runCatching {
                activity.packageManager.getApplicationLabel(activity.packageManager.getApplicationInfo(packageName, 0)).toString()
            }.getOrDefault(packageName)
        } ?: return Outcome.REFUSED
        if (!ask(activity, name, packageName)) return Outcome.DECLINED
        if (!OrbitAppLock.deviceSecure(activity)) {
            Toast.makeText(activity, R.string.orbit_credential_no_lock, Toast.LENGTH_LONG).show()
            return Outcome.DECLINED
        }
        if (!OrbitAppLock.checkStrong(activity, activity.getString(R.string.orbit_browser_trust_check, name),
                activity.getString(R.string.orbit_credential_prompt_note))) return Outcome.DECLINED
        return if (withContext(Dispatchers.IO) { OrbitCredentialTrust.trustBrowser(activity, packageName, signers) })
            Outcome.TRUSTED else Outcome.REFUSED
    }

    private suspend fun ask(activity: Activity, name: String, packageName: String): Boolean = suspendCancellableCoroutine { done ->
        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val dialog = AlertDialog.Builder(activity,
            if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
            .setTitle(activity.getString(R.string.orbit_browser_trust_title, name))
            .setMessage(activity.getString(R.string.orbit_browser_trust_message, name, packageName))
            .setPositiveButton(R.string.orbit_browser_trust_ok) { _, _ -> if (done.isActive) done.resume(true) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> if (done.isActive) done.resume(false) }
            .setOnCancelListener { if (done.isActive) done.resume(false) }
            .create()
        done.invokeOnCancellation { dialog.dismiss() }
        dialog.show()
    }
}
