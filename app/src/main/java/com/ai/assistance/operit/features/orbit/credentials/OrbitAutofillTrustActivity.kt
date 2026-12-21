package com.ai.assistance.operit.features.orbit.credentials

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import android.widget.Toast
import com.ai.assistance.operit.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opened from the one suggestion Orbit shows in a browser it does not know yet: the user trusts the
 * browser (or not), and once trusted gets the page's saved logins right away.
 */
class OrbitAutofillTrustActivity : ComponentActivity() {
    companion object {
        const val EXTRA_BROWSER = "orbit_autofill_browser"
        const val EXTRA_DOMAIN = "orbit_autofill_domain"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return cancel()
        lifecycleScope.launch {
            try {
                trust()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                cancel()
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun trust() {
        val browser = intent.getStringExtra(EXTRA_BROWSER) ?: return cancel()
        val domain = intent.getStringExtra(EXTRA_DOMAIN) ?: return cancel()
        val passwordId = intent.getParcelableExtra<AutofillId>(OrbitAutofillActivity.EXTRA_PASSWORD_ID) ?: return cancel()
        val userId = intent.getParcelableExtra<AutofillId>(OrbitAutofillActivity.EXTRA_USER_ID)
        if (OrbitBrowserTrustPrompt.confirm(this, browser) != OrbitBrowserTrustPrompt.Outcome.TRUSTED) return cancel()
        // The page as read when the suggestion was made, now from a browser the user trusts.
        val form = OrbitAutofillForm(userId, passwordId, domain, "https")
        val response = try {
            withContext(Dispatchers.IO) {
                OrbitAutofillService.response(this@OrbitAutofillTrustActivity, browser, form, needLogins = true)
            } ?: return cancel()
        } catch (e: OrbitAutofillService.Companion.NoLogins) {
            // Trusted all the same; nothing is saved for this site yet.
            Toast.makeText(this, R.string.orbit_browser_trust_no_logins, Toast.LENGTH_LONG).show()
            return cancel()
        }
        setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, response))
        finish()
    }

    private fun cancel() {
        setResult(Activity.RESULT_CANCELED)
        finish()
    }
}
