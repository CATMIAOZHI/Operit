package com.ai.assistance.operit.features.orbit.credentials

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.app.assist.AssistStructure
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveInfo
import android.service.autofill.SaveRequest
import android.view.autofill.AutofillId
import android.widget.RemoteViews
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orbit as the phone's autofill service, for sign-in forms in browsers and in apps that do not use
 * Credential Manager. The suggestions show only names; a password is filled by
 * [OrbitAutofillActivity] after the user's fingerprint or screen lock. What the user signs in with
 * is offered for saving, as their own login that Orbit asks before using.
 */
class OrbitAutofillService : AutofillService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onFillRequest(request: FillRequest, cancellationSignal: CancellationSignal, callback: FillCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure
        // Answered exactly once, also when the work fails; nothing after the phone cancels the request.
        val answered = AtomicBoolean(false)
        val job = scope.launch {
            val response = try {
                structure?.let { fill(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (answered.compareAndSet(false, true)) runCatching { callback.onSuccess(response) }
        }
        cancellationSignal.setOnCancelListener {
            answered.set(true)
            job.cancel()
        }
    }

    private suspend fun fill(structure: AssistStructure): FillResponse? {
        val packageName = structure.activityComponent?.packageName ?: return null
        // Orbit's own screens, its browser included, never get the vault this way.
        if (packageName == this.packageName) return null
        val form = OrbitAutofillForm.of(structure) ?: return null
        val signers = OrbitCredentialTrust.signers(this, packageName)
        // An https page in a browser Orbit does not know yet: one suggestion, to trust the browser first.
        // Shown whether or not a login is saved for the site, so the browser cannot learn which are.
        if (form.webDomain != null && form.webScheme == "https" && OrbitCredentialTrust.mayTrust(this, packageName, signers)) {
            if (OrbitVault.loginSite(form.webDomain) == null || OrbitCredentialCaller.orbit(this) == null) return null
            val trust = Intent(this, OrbitAutofillTrustActivity::class.java).setPackage(this.packageName)
                .setData(Uri.parse("orbit-autofill://trust/${UUID.randomUUID()}"))
                .putExtra(OrbitAutofillTrustActivity.EXTRA_BROWSER, packageName)
                .putExtra(OrbitAutofillTrustActivity.EXTRA_DOMAIN, form.webDomain)
                .putExtra(OrbitAutofillActivity.EXTRA_USER_ID, form.username)
                .putExtra(OrbitAutofillActivity.EXTRA_PASSWORD_ID, form.password)
            val sender = PendingIntent.getActivity(this, 0, trust, PendingIntent.FLAG_IMMUTABLE).intentSender
            @Suppress("DEPRECATION") // The Presentations form needs Android 13; this one works from 11.
            return FillResponse.Builder()
                .setAuthentication(listOfNotNull(form.username, form.password).toTypedArray(), sender,
                    presentation(this, getString(R.string.orbit_credential_service_label), getString(R.string.orbit_browser_trust_fill)))
                .build()
        }
        return response(this, packageName, form, signers)
    }
    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        val state = request.clientState
        scope.launch {
            val ok = runCatching {
                val place = checkNotNull(state?.getBundle(STATE_PLACE)?.let(::placeFrom))
                @Suppress("DEPRECATION")
                val userId = state?.getParcelable<AutofillId>(STATE_USER)
                @Suppress("DEPRECATION")
                val passwordId = state?.getParcelable<AutofillId>(STATE_PASSWORD)
                // Only the screen being saved counts, and it must still be the form the suggestions were
                // made for: the same boxes, the same app or page and signers read again now, the same Orbit.
                val last = checkNotNull(request.fillContexts.lastOrNull()?.structure)
                val packageName = checkNotNull(last.activityComponent?.packageName)
                check(packageName != this@OrbitAutofillService.packageName)
                val form = checkNotNull(OrbitAutofillForm.of(last))
                check(passwordId != null && form.password == passwordId && form.username == userId)
                check(placeOf(this@OrbitAutofillService, packageName, form) == place)
                val password = OrbitAutofillForm.valueOf(last, passwordId)
                check(!password.isNullOrEmpty())
                val username = OrbitAutofillForm.valueOf(last, userId).orEmpty()
                val orbit = checkNotNull(OrbitCredentialCaller.orbit(this@OrbitAutofillService))
                check(orbit.id == state?.getString(STATE_ORBIT))
                OrbitVault.saveFromPhone(this@OrbitAutofillService, orbit.id, place, username, password)
            }.isSuccess
            runCatching { if (ok) callback.onSuccess() else callback.onFailure(getString(R.string.orbit_autofill_save_failed)) }
        }
    }

    companion object {
        private const val MAX_DATASETS = 20
        private const val STATE_ORBIT = "orbit_id"
        private const val STATE_PLACE = "orbit_place"
        private const val STATE_USER = "orbit_user"
        private const val STATE_PASSWORD = "orbit_password"

        private fun presentation(context: Context, title: String, subtitle: String) =
            RemoteViews(context.packageName, R.layout.orbit_autofill_item).apply {
                setTextViewText(R.id.orbit_autofill_title, title)
                setTextViewText(R.id.orbit_autofill_subtitle, subtitle)
            }

        /** Thrown by [response] with needLogins when nothing is saved for the place. */
        internal class NoLogins : Exception()

        /**
         * The suggestions for [form] in [packageName] (signed by [signers] now): saved logins by name
         * only, each filled after the user's fingerprint. [needLogins]: throws [NoLogins] when none is saved.
         */
        internal suspend fun response(
            context: Context,
            packageName: String,
            form: OrbitAutofillForm,
            signers: List<String> = OrbitCredentialTrust.signers(context, packageName),
            needLogins: Boolean = false,
        ): FillResponse? {
            val place = placeOf(context, packageName, form, signers) ?: return null
            val orbit = OrbitCredentialCaller.orbit(context) ?: return null
            val logins = OrbitVault.offeredAt(OrbitVault.entries(context, orbit.id), place).take(MAX_DATASETS)
            if (needLogins && logins.isEmpty()) throw NoLogins()
            val builder = FillResponse.Builder()
            logins.forEach { login ->
                val label = login.username.ifEmpty { context.getString(R.string.orbit_vault_password) }
                val presentation = presentation(context, label,
                    if (OrbitVault.appUnconfirmed(login)) context.getString(R.string.orbit_app_trust_fill) else login.site)
                val auth = Intent(context, OrbitAutofillActivity::class.java).setPackage(context.packageName)
                    .setData(Uri.parse("orbit-autofill://request/${UUID.randomUUID()}"))
                    .putExtra(OrbitAutofillActivity.EXTRA_ORBIT, orbit.id)
                    .putExtra(OrbitAutofillActivity.EXTRA_ENTRY, login.id)
                    .putExtra(OrbitAutofillActivity.EXTRA_PLACE, placeBundle(place))
                    .putExtra(OrbitAutofillActivity.EXTRA_USER_ID, form.username)
                    .putExtra(OrbitAutofillActivity.EXTRA_PASSWORD_ID, form.password)
                    // A website's login is filled only while this browser is still trusted.
                    .apply { if (!place.isApp) putExtra(OrbitAutofillActivity.EXTRA_BROWSER, packageName) }
                val sender = PendingIntent.getActivity(context, 0, auth, PendingIntent.FLAG_IMMUTABLE).intentSender
                @Suppress("DEPRECATION")
                val dataset = Dataset.Builder(presentation).apply {
                    form.username?.let { setValue(it, null, presentation) }
                    setValue(form.password, null, presentation)
                    setAuthentication(sender)
                }.build()
                builder.addDataset(dataset)
            }
            val type = SaveInfo.SAVE_DATA_TYPE_PASSWORD or (if (form.username != null) SaveInfo.SAVE_DATA_TYPE_USERNAME else 0)
            builder.setSaveInfo(SaveInfo.Builder(type, arrayOf(form.password))
                .apply { form.username?.let { setOptionalIds(arrayOf(it)) } }.build())
            builder.setClientState(Bundle().apply {
                putString(STATE_ORBIT, orbit.id)
                putBundle(STATE_PLACE, placeBundle(place))
                putParcelable(STATE_USER, form.username)
                putParcelable(STATE_PASSWORD, form.password)
            })
            return builder.build()
        }

        /**
         * Where the form is: a web page's site when a trusted browser says the page is https, otherwise
         * the app itself with its signers. A web page in any other app (a browser not on the trusted
         * list, an app's web view) gets nothing: its address cannot be believed, and taking it as
         * the app would offer one site's password on every other site there.
         */
        internal fun placeOf(
            context: Context,
            packageName: String,
            form: OrbitAutofillForm,
            signers: List<String> = OrbitCredentialTrust.signers(context, packageName),
        ): OrbitVault.LoginPlace? {
            if (OrbitCredentialTrust.isTrustedBrowser(context, packageName, signers)) {
                val domain = form.webDomain ?: return null
                if (form.webScheme != "https") return null
                return OrbitVault.loginSite(domain)?.let { OrbitVault.LoginPlace(it) }
            }
            if (form.webDomain != null) return null
            if (signers.isEmpty() || !packageName.matches(OrbitVault.PACKAGE_NAME)) return null
            return OrbitVault.LoginPlace(packageName, packageName, signers, OrbitCredentialTrust.signers512(context, packageName))
        }

        internal fun placeBundle(place: OrbitVault.LoginPlace) = Bundle().apply {
            putString("site", place.site)
            putString("app", place.appPackage)
            putStringArrayList("signers", ArrayList(place.appSigners))
            putStringArrayList("signers512", ArrayList(place.appSigners512))
        }

        internal fun placeFrom(bundle: Bundle): OrbitVault.LoginPlace? {
            val site = bundle.getString("site") ?: return null
            return OrbitVault.LoginPlace(site, bundle.getString("app").orEmpty(), bundle.getStringArrayList("signers").orEmpty(),
                bundle.getStringArrayList("signers512").orEmpty())
        }
    }
}
