package com.ai.assistance.operit.features.orbit.credentials

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CreatePasswordResponse
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPasswordOption
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PasswordCredential
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.domerrors.NotSupportedError
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.provider.PendingIntentHandler
import androidx.lifecycle.lifecycleScope
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Where a login or passkey the user picked in the phone's sign-in sheet leaves the vault, or a new
 * one comes in. The request is checked again here (who asks, which Orbit, which entry), and a
 * password or passkey is handed over only after the user's fingerprint, face or screen lock.
 */
@RequiresApi(34)
class OrbitCredentialActivity : ComponentActivity() {
    companion object {
        const val GET = "get"
        const val CREATE_PASSWORD = "create_password"
        const val CREATE_PASSKEY = "create_passkey"
        /** A browser Orbit does not know asked for the sign-in list: trust it first, then list. */
        const val TRUST_GET = "trust_get"
        const val EXTRA_OP = "orbit_credential_op"
        const val EXTRA_ORBIT = "orbit_credential_orbit"
        const val EXTRA_ENTRY = "orbit_credential_entry"
        /** The browser the user is asked to trust before anything else. */
        const val EXTRA_TRUST = "orbit_credential_trust"
    }

    /** The user said no to trusting the browser: the request ends as cancelled. */
    private class Declined : Exception()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val op = intent.getStringExtra(EXTRA_OP)
        // Rebuilt halfway (the screen turned): the sign-in sheet asks again rather than half-finish.
        if (savedInstanceState != null) {
            when (op) {
                GET -> failGet(GetCredentialCancellationException())
                TRUST_GET -> cancel()
                else -> failCreate(CreateCredentialCancellationException())
            }
            return
        }
        lifecycleScope.launch {
            try {
                when (op) {
                    GET -> get()
                    TRUST_GET -> trustThenList()
                    CREATE_PASSWORD -> createPassword()
                    CREATE_PASSKEY -> createPasskey()
                    else -> finish()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Declined) {
                failCreate(CreateCredentialCancellationException())
            } catch (e: Exception) {
                // Anything unexpected ends the request plainly instead of closing Orbit.
                when (op) {
                    GET -> failGet(GetCredentialUnknownException("Orbit could not finish"))
                    TRUST_GET -> cancel()
                    else -> failCreate(CreateCredentialUnknownException("Orbit could not finish"))
                }
            }
        }
    }

    /** The user trusts the browser (or not); trusted, the sign-in list is made for it right away. */
    private suspend fun trustThenList() {
        val request = PendingIntentHandler.retrieveBeginGetCredentialRequest(intent) ?: return cancel()
        val info = request.callingAppInfo ?: return cancel()
        if (trustAsked(info) != OrbitBrowserTrustPrompt.Outcome.TRUSTED) return cancel()
        val response = withContext(Dispatchers.IO) { OrbitCredentialProviderService.beginGet(this@OrbitCredentialActivity, request) }
        val result = Intent()
        PendingIntentHandler.setBeginGetCredentialResponse(result, response)
        setResult(RESULT_OK, result)
        finish()
    }

    /**
     * Whether the browser this request was offered for asks again now and the user trusts it. Only the
     * browser named when the entry was made, and still asking for a page unknown to Orbit.
     */
    private suspend fun trustAsked(info: CallingAppInfo): OrbitBrowserTrustPrompt.Outcome {
        val asked = intent.getStringExtra(EXTRA_TRUST) ?: return OrbitBrowserTrustPrompt.Outcome.REFUSED
        if (withContext(Dispatchers.IO) { OrbitCredentialCaller.untrustedBrowser(this@OrbitCredentialActivity, info) } != asked) {
            return OrbitBrowserTrustPrompt.Outcome.REFUSED
        }
        return OrbitBrowserTrustPrompt.confirm(this, asked)
    }

    private suspend fun callerOf(info: CallingAppInfo): OrbitCredentialCaller? =
        withContext(Dispatchers.IO) { OrbitCredentialCaller.of(this@OrbitCredentialActivity, info) }

    /** Read again after the user's check: a browser taken back meanwhile (or signed differently now) gets nothing. */
    private suspend fun stillCaller(info: CallingAppInfo, caller: OrbitCredentialCaller): Boolean =
        callerOf(info)?.let { it.place == caller.place && it.origin == caller.origin && it.packageName == caller.packageName } == true

    /**
     * The caller, after the user trusts the browser when this entry was offered to one Orbit did not
     * know. Throws [Declined] when the user says no.
     */
    private suspend fun callerFor(info: CallingAppInfo): OrbitCredentialCaller? = callerOf(info) ?: when (trustAsked(info)) {
        OrbitBrowserTrustPrompt.Outcome.TRUSTED -> callerOf(info)
        OrbitBrowserTrustPrompt.Outcome.DECLINED -> throw Declined()
        OrbitBrowserTrustPrompt.Outcome.REFUSED -> null
    }

    private fun cancel() {
        setResult(RESULT_CANCELED)
        finish()
    }

    private suspend fun get() {
        val request = PendingIntentHandler.retrieveProviderGetCredentialRequest(intent)
            ?: return failGet(GetCredentialUnknownException("No request"))
        val caller = callerOf(request.callingAppInfo)
            ?: return failGet(GetCredentialUnknownException("Caller not trusted"))
        val orbit = OrbitCredentialCaller.orbit(this)?.takeIf { it.id == intent.getStringExtra(EXTRA_ORBIT) }
            ?: return failGet(GetCredentialUnknownException("Orbit changed"))
        val entry = OrbitVault.entries(this, orbit.id).firstOrNull { it.id == intent.getStringExtra(EXTRA_ENTRY) }
            ?: return failGet(GetCredentialUnknownException("Entry gone"))
        // Checked again in full: the entry must still belong where it is being used.
        val passkeyOption = if (entry.kind == OrbitVault.PASSKEY) {
            request.credentialOptions.filterIsInstance<GetPublicKeyCredentialOption>().firstOrNull { option ->
                runCatching {
                    OrbitWebAuthn.rpIdOf(option.requestJson, create = false, fallback = caller.host) == entry.site &&
                        OrbitWebAuthn.credentialIds(option.requestJson, "allowCredentials")
                            .let { it.isEmpty() || entry.passkey!!.credentialId in it }
                }.getOrDefault(false)
            } ?: return failGet(GetCredentialUnknownException("No matching request"))
        } else null
        val fits = when (entry.kind) {
            OrbitVault.LOGIN -> request.credentialOptions.any { it is GetPasswordOption } &&
                OrbitVault.offeredAt(listOf(entry), caller.place).isNotEmpty()
            OrbitVault.PASSKEY -> withContext(Dispatchers.IO) { caller.allowsRp(entry.site) }
            else -> false
        }
        if (!fits) return failGet(GetCredentialUnknownException("Not for this caller"))
        // Imported without the app's signers: the user says first whether this is the real app.
        val unconfirmed = OrbitVault.appUnconfirmed(entry)
        if (unconfirmed && OrbitAppLock.deviceSecure(this) && !OrbitAppTrustPrompt.ask(this, caller.place.appPackage)) {
            return failGet(GetCredentialCancellationException())
        }
        if (!verifyUser(getString(R.string.orbit_credential_use_title, entry.username.ifEmpty { entry.site }))) {
            return failGet(GetCredentialCancellationException())
        }
        // Read again after the check: the Orbit or the entry may have changed while the prompt was up.
        // Binding the login to the app checks that itself.
        val same = if (unconfirmed) OrbitAppTrustPrompt.bind(this, orbit.id, caller.place, entry)
            else stillSame(orbit.id, entry) && stillCaller(request.callingAppInfo, caller)
        if (!same) return failGet(GetCredentialUnknownException("Entry changed"))
        val credential = try {
            if (passkeyOption != null) PublicKeyCredential(withContext(Dispatchers.Default) {
                OrbitWebAuthn.assert(passkeyOption.requestJson, entry, caller.origin, caller.packageName,
                    passkeyOption.clientDataHash.takeIf { caller.host != null })
            }) else PasswordCredential(entry.username, entry.secret)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return failGet(GetCredentialUnknownException("Could not sign in"))
        }
        val result = Intent()
        PendingIntentHandler.setGetCredentialResponse(result, GetCredentialResponse(credential))
        setResult(RESULT_OK, result)
        finish()
    }

    private suspend fun createPassword() {
        val request = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)
            ?: return failCreate(CreateCredentialUnknownException("No request"))
        val create = request.callingRequest as? CreatePasswordRequest
            ?: return failCreate(CreateCredentialUnknownException("Not a password"))
        val caller = callerFor(request.callingAppInfo)
            ?: return failCreate(CreateCredentialUnknownException("Caller not trusted"))
        val orbit = OrbitCredentialCaller.orbit(this)?.takeIf { it.id == intent.getStringExtra(EXTRA_ORBIT) }
            ?: return failCreate(CreateCredentialUnknownException("Orbit changed"))
        if (!stillCaller(request.callingAppInfo, caller)) return failCreate(CreateCredentialUnknownException("Caller changed"))
        try {
            OrbitVault.saveFromPhone(this, orbit.id, caller.place, create.id, create.password)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return failCreate(CreateCredentialUnknownException("Could not save"))
        }
        val result = Intent()
        PendingIntentHandler.setCreateCredentialResponse(result, CreatePasswordResponse())
        setResult(RESULT_OK, result)
        finish()
    }

    private suspend fun createPasskey() {
        val request = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)
            ?: return failCreate(CreateCredentialUnknownException("No request"))
        val create = request.callingRequest as? CreatePublicKeyCredentialRequest
            ?: return failCreate(CreateCredentialUnknownException("Not a passkey"))
        val caller = callerFor(request.callingAppInfo)
            ?: return failCreate(CreateCredentialUnknownException("Caller not trusted"))
        val orbit = OrbitCredentialCaller.orbit(this)?.takeIf { it.id == intent.getStringExtra(EXTRA_ORBIT) }
            ?: return failCreate(CreateCredentialUnknownException("Orbit changed"))
        val rpId = runCatching { OrbitWebAuthn.rpIdOf(create.requestJson, create = true, fallback = caller.host) }.getOrNull()
            ?: return failCreate(CreateCredentialUnknownException("No site"))
        if (!withContext(Dispatchers.IO) { caller.allowsRp(rpId) }) {
            return failCreate(CreatePublicKeyCredentialDomException(NotSupportedError(), "This app may not make passkeys for $rpId"))
        }
        val saved = OrbitVault.entries(this, orbit.id).filter { it.kind == OrbitVault.PASSKEY && it.site == rpId }
            .mapNotNull { it.passkey?.credentialId }.toSet()
        val excluded = runCatching { OrbitWebAuthn.credentialIds(create.requestJson, "excludeCredentials") }.getOrNull()
            ?: return failCreate(CreatePublicKeyCredentialDomException(NotSupportedError(), "Bad request"))
        if (!verifyUser(getString(R.string.orbit_credential_create_title, rpId))) {
            return failCreate(CreateCredentialCancellationException())
        }
        if (OrbitCredentialCaller.orbit(this)?.id != orbit.id || !stillCaller(request.callingAppInfo, caller)) {
            return failCreate(CreateCredentialUnknownException("Orbit changed"))
        }
        val created = try {
            withContext(Dispatchers.Default) {
                OrbitWebAuthn.create(create.requestJson, rpId, caller.origin, caller.packageName,
                    create.clientDataHash.takeIf { caller.host != null }, saved)
            }.also {
                // Checked once more under the vault lock, so one made meanwhile is not doubled.
                OrbitVault.savePasskey(this, orbit.id, rpId, it.username, it.passkey, it.privateKey, excluded)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OrbitWebAuthn.Excluded) {
            return failCreate(CreatePublicKeyCredentialDomException(InvalidStateError(), e.message))
        } catch (e: OrbitVault.PasskeyExcluded) {
            return failCreate(CreatePublicKeyCredentialDomException(InvalidStateError(), e.message))
        } catch (e: OrbitWebAuthn.Unsupported) {
            return failCreate(CreatePublicKeyCredentialDomException(NotSupportedError(), e.message))
        } catch (e: Exception) {
            return failCreate(CreateCredentialUnknownException("Could not make the passkey"))
        }
        val result = Intent()
        PendingIntentHandler.setCreateCredentialResponse(result, CreatePublicKeyCredentialResponse(created.responseJson))
        setResult(RESULT_OK, result)
        finish()
    }

    private suspend fun stillSame(orbitId: String, entry: OrbitVault.Entry): Boolean =
        OrbitCredentialCaller.orbit(this)?.id == orbitId && OrbitVault.entries(this, orbitId).any { it == entry }

    /** The user's fingerprint, face or screen lock; without a screen lock nothing is handed over. */
    private suspend fun verifyUser(title: String): Boolean {
        if (!OrbitAppLock.deviceSecure(this)) {
            Toast.makeText(this, R.string.orbit_credential_no_lock, Toast.LENGTH_LONG).show()
            return false
        }
        return OrbitAppLock.checkStrong(this, title, getString(R.string.orbit_credential_prompt_note))
    }

    private fun failGet(error: GetCredentialException) {
        val result = Intent()
        PendingIntentHandler.setGetCredentialException(result, error)
        setResult(RESULT_OK, result)
        finish()
    }

    private fun failCreate(error: CreateCredentialException) {
        val result = Intent()
        PendingIntentHandler.setCreateCredentialException(result, error)
        setResult(RESULT_OK, result)
        finish()
    }
}
