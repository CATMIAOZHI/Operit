package com.ai.assistance.operit.features.orbit.credentials

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.service.autofill.Dataset
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fills a login the user picked from Orbit's autofill suggestions, once they check their
 * fingerprint, face or screen lock. The login must still be saved for that site or app; one imported
 * without the app's signers is filled only after the user says the app is the real one.
 */
class OrbitAutofillActivity : ComponentActivity() {
    companion object {
        const val EXTRA_ORBIT = "orbit_autofill_orbit"
        const val EXTRA_ENTRY = "orbit_autofill_entry"
        const val EXTRA_PLACE = "orbit_autofill_place"
        const val EXTRA_USER_ID = "orbit_autofill_user"
        const val EXTRA_PASSWORD_ID = "orbit_autofill_password"
        /** The browser showing the page, for a website's login: it must still be trusted when the password leaves. */
        const val EXTRA_BROWSER = "orbit_autofill_browser"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return cancel()
        lifecycleScope.launch {
            try {
                fill()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                cancel()
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun fill() {
        val place = intent.getBundleExtra(EXTRA_PLACE)?.let(OrbitAutofillService::placeFrom) ?: return cancel()
        val userId = intent.getParcelableExtra<AutofillId>(EXTRA_USER_ID)
        val passwordId = intent.getParcelableExtra<AutofillId>(EXTRA_PASSWORD_ID) ?: return cancel()
        val browser = intent.getStringExtra(EXTRA_BROWSER)
        if (!place.isApp && browser == null) return cancel()
        // A browser the user took back (or one now signed differently) no longer gets the page's password.
        suspend fun browserTrusted() = browser == null ||
            withContext(Dispatchers.IO) { OrbitCredentialTrust.isTrustedBrowser(this@OrbitAutofillActivity, browser) }
        if (!browserTrusted()) return cancel()
        val entry = current(place) ?: return cancel()
        if (!OrbitAppLock.deviceSecure(this)) {
            Toast.makeText(this, R.string.orbit_credential_no_lock, Toast.LENGTH_LONG).show()
            return cancel()
        }
        val unconfirmed = OrbitVault.appUnconfirmed(entry)
        if (unconfirmed && !OrbitAppTrustPrompt.ask(this, place.appPackage)) return cancel()
        if (!OrbitAppLock.checkStrong(this, getString(R.string.orbit_credential_use_title, entry.username.ifEmpty { entry.site }),
                getString(R.string.orbit_credential_prompt_note))) return cancel()
        // Read again after the check: the Orbit or the login may have changed while the prompt was up.
        // Binding the login to the app checks that itself.
        if (unconfirmed) {
            if (!OrbitAppTrustPrompt.bind(this, intent.getStringExtra(EXTRA_ORBIT).orEmpty(), place, entry)) return cancel()
        } else if (current(place) != entry || !browserTrusted()) return cancel()
        val presentation = RemoteViews(packageName, R.layout.orbit_autofill_item)
        val dataset = Dataset.Builder(presentation).apply {
            if (userId != null && entry.username.isNotEmpty()) setValue(userId, AutofillValue.forText(entry.username))
            setValue(passwordId, AutofillValue.forText(entry.secret))
        }.build()
        setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, dataset))
        finish()
    }

    private suspend fun current(place: OrbitVault.LoginPlace): OrbitVault.Entry? {
        val orbit = OrbitCredentialCaller.orbit(this)?.takeIf { it.id == intent.getStringExtra(EXTRA_ORBIT) } ?: return null
        val id = intent.getStringExtra(EXTRA_ENTRY)
        return OrbitVault.entries(this, orbit.id).firstOrNull { it.id == id }
            ?.takeIf { OrbitVault.offeredAt(listOf(it), place).isNotEmpty() }
    }

    private fun cancel() {
        setResult(Activity.RESULT_CANCELED)
        finish()
    }
}
