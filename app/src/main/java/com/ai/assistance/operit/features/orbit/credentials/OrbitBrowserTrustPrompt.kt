package com.ai.assistance.operit.features.orbit.credentials

import android.app.Activity
import android.app.AlertDialog
import android.content.res.Configuration
import android.widget.Toast
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.features.orbit.OrbitVault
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
            signers to appName(activity, packageName)
        } ?: return Outcome.REFUSED
        if (!askToTrust(activity, activity.getString(R.string.orbit_browser_trust_title, name),
                activity.getString(R.string.orbit_browser_trust_message, name, packageName),
                activity.getString(R.string.orbit_browser_trust_ok))) return Outcome.DECLINED
        if (!OrbitAppLock.deviceSecure(activity)) {
            Toast.makeText(activity, R.string.orbit_credential_no_lock, Toast.LENGTH_LONG).show()
            return Outcome.DECLINED
        }
        if (!OrbitAppLock.checkStrong(activity, activity.getString(R.string.orbit_browser_trust_check, name),
                activity.getString(R.string.orbit_credential_prompt_note))) return Outcome.DECLINED
        return if (withContext(Dispatchers.IO) { OrbitCredentialTrust.trustBrowser(activity, packageName, signers) })
            Outcome.TRUSTED else Outcome.REFUSED
    }
}

/**
 * Asks the user whether an app is the real one, for a login imported without its signers
 * ([OrbitVault.appUnconfirmed]). [ask] is only the question: their fingerprint or screen lock is
 * checked next, and [bind] then keeps the answer before anything is filled.
 */
internal object OrbitAppTrustPrompt {
    suspend fun ask(activity: Activity, packageName: String): Boolean {
        val name = withContext(Dispatchers.IO) { appName(activity, packageName) }
        return askToTrust(activity, activity.getString(R.string.orbit_app_trust_title, name),
            activity.getString(R.string.orbit_app_trust_message, packageName), activity.getString(R.string.orbit_app_trust_ok))
    }

    /**
     * Binds [picked] to the app at [place]: only while that Orbit is still the one in use, the login is
     * unchanged and the app installed now is signed as the one that asked (it may have been replaced
     * while the user was asked). When it cannot, the user is told and nothing may be filled.
     */
    suspend fun bind(activity: Activity, orbitId: String, place: OrbitVault.LoginPlace, picked: OrbitVault.Entry): Boolean {
        val ok = try {
            withContext(Dispatchers.IO) {
                OrbitCredentialCaller.orbit(activity)?.id == orbitId &&
                    OrbitCredentialTrust.signers(activity, place.appPackage) == place.appSigners &&
                    OrbitVault.trustApp(activity, orbitId, place, picked)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!ok) Toast.makeText(activity, R.string.orbit_app_trust_failed, Toast.LENGTH_LONG).show()
        return ok
    }
}

private fun appName(activity: Activity, packageName: String): String = runCatching {
    activity.packageManager.getApplicationLabel(activity.packageManager.getApplicationInfo(packageName, 0)).toString()
}.getOrDefault(packageName)

private suspend fun askToTrust(activity: Activity, title: String, message: String, yes: String): Boolean = suspendCancellableCoroutine { done ->
    val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val dialog = AlertDialog.Builder(activity,
        if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
        .setTitle(title)
        .setMessage(message)
        .setPositiveButton(yes) { _, _ -> if (done.isActive) done.resume(true) }
        .setNegativeButton(android.R.string.cancel) { _, _ -> if (done.isActive) done.resume(false) }
        .setOnCancelListener { if (done.isActive) done.resume(false) }
        .create()
    done.invokeOnCancellation { dialog.dismiss() }
    dialog.show()
}
