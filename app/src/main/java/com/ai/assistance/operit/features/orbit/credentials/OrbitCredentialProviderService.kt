package com.ai.assistance.operit.features.orbit.credentials

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.provider.BeginCreateCredentialRequest
import androidx.credentials.provider.BeginCreateCredentialResponse
import androidx.credentials.provider.BeginCreatePasswordCredentialRequest
import androidx.credentials.provider.BeginCreatePublicKeyCredentialRequest
import androidx.credentials.provider.BeginGetCredentialRequest
import androidx.credentials.provider.BeginGetCredentialResponse
import androidx.credentials.provider.BeginGetPasswordOption
import androidx.credentials.provider.BeginGetPublicKeyCredentialOption
import androidx.credentials.provider.CreateEntry
import androidx.credentials.provider.CredentialEntry
import androidx.credentials.provider.CredentialProviderService
import androidx.credentials.provider.PasswordCredentialEntry
import androidx.credentials.provider.ProviderClearCredentialStateRequest
import androidx.credentials.provider.PublicKeyCredentialEntry
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Orbit as a password and passkey provider in the phone's Credential Manager (Android 14+). The
 * lists here show only names; the values leave the vault in [OrbitCredentialActivity], after the
 * user checks their fingerprint or screen lock.
 */
@RequiresApi(34)
class OrbitCredentialProviderService : CredentialProviderService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBeginGetCredentialRequest(
        request: BeginGetCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginGetCredentialResponse, GetCredentialException>,
    ) {
        val job = scope.launch {
            val response = try {
                // The sheet waits on this; a slow site check gives an empty list rather than a long stall.
                withTimeoutOrNull(MAX_WAIT_MS) { beginGet(request) } ?: BeginGetCredentialResponse()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) callback.onError(GetCredentialUnknownException("Orbit could not read its vault"))
                return@launch
            }
            if (isActive) callback.onResult(response)
        }
        cancellationSignal.setOnCancelListener { job.cancel() }
    }

    private suspend fun beginGet(request: BeginGetCredentialRequest): BeginGetCredentialResponse {
        val empty = BeginGetCredentialResponse()
        val info = request.callingAppInfo ?: return empty
        val caller = OrbitCredentialCaller.of(this, info) ?: return empty
        val orbit = OrbitCredentialCaller.orbit(this) ?: return empty
        val entries = OrbitVault.entries(this, orbit.id)
        // First pick what to show (the phone shows a short list, so at most 20, newest first), then build only those.
        val picked = mutableListOf<Pair<OrbitVault.Entry, androidx.credentials.provider.BeginGetCredentialOption>>()
        // One check per site in a request, also when several options name the same one.
        val rpAllowed = HashMap<String, Boolean>()
        for (option in request.beginGetCredentialOptions) {
            currentCoroutineContext().ensureActive()
            if (picked.size >= MAX_ENTRIES) break
            when (option) {
                is BeginGetPasswordOption -> OrbitVault.loginsAt(entries, caller.place)
                    .filter { option.allowedUserIds.isEmpty() || it.username in option.allowedUserIds }
                    .sortedByDescending { it.savedAt }
                    .take(MAX_ENTRIES - picked.size)
                    .forEach { picked += it to option }
                is BeginGetPublicKeyCredentialOption -> {
                    val rpId = runCatching { OrbitWebAuthn.rpIdOf(option.requestJson, create = false, fallback = caller.host) }
                        .getOrNull() ?: continue
                    val keys = entries.filter { it.kind == OrbitVault.PASSKEY && it.site == rpId }
                    if (keys.isEmpty() || !rpAllowed.getOrPut(rpId) { caller.allowsRp(rpId) }) continue
                    val allowed = runCatching { OrbitWebAuthn.credentialIds(option.requestJson, "allowCredentials") }.getOrNull() ?: continue
                    keys.filter { allowed.isEmpty() || it.passkey!!.credentialId in allowed }
                        .sortedByDescending { it.savedAt }
                        .take(MAX_ENTRIES - picked.size)
                        .forEach { picked += it to option }
                }
            }
        }
        val out = picked.mapNotNull { (entry, option) ->
            val intent = pending(OrbitCredentialActivity.GET, orbit.id, entry.id)
            when (option) {
                is BeginGetPasswordOption -> PasswordCredentialEntry.Builder(this, entry.username.ifEmpty { entry.site }, intent, option)
                    .setDisplayName(entry.site).build()
                is BeginGetPublicKeyCredentialOption -> PublicKeyCredentialEntry.Builder(this, entry.username.ifEmpty { entry.site }, intent, option)
                    .setDisplayName(entry.passkey?.displayName?.takeIf { it.isNotEmpty() && it != entry.username }).build()
                else -> null
            }
        }
        return BeginGetCredentialResponse(credentialEntries = out)
    }

    override fun onBeginCreateCredentialRequest(
        request: BeginCreateCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginCreateCredentialResponse, CreateCredentialException>,
    ) {
        val job = scope.launch {
            val response = try {
                withTimeoutOrNull(MAX_WAIT_MS) { beginCreate(request) } ?: BeginCreateCredentialResponse()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) callback.onError(CreateCredentialUnknownException("Orbit could not read its vault"))
                return@launch
            }
            if (isActive) callback.onResult(response)
        }
        cancellationSignal.setOnCancelListener { job.cancel() }
    }

    private suspend fun beginCreate(request: BeginCreateCredentialRequest): BeginCreateCredentialResponse {
        val empty = BeginCreateCredentialResponse()
        val info = request.callingAppInfo ?: return empty
        val caller = OrbitCredentialCaller.of(this, info) ?: return empty
        val orbit = OrbitCredentialCaller.orbit(this) ?: return empty
        val op = when (request) {
            is BeginCreatePasswordCredentialRequest -> OrbitCredentialActivity.CREATE_PASSWORD
            is BeginCreatePublicKeyCredentialRequest -> {
                val rpId = runCatching { OrbitWebAuthn.rpIdOf(request.requestJson, create = true, fallback = caller.host) }
                    .getOrNull() ?: return empty
                if (!caller.allowsRp(rpId)) return empty
                OrbitCredentialActivity.CREATE_PASSKEY
            }
            else -> return empty
        }
        val entry = CreateEntry.Builder(getString(R.string.orbit_credential_account, orbit.name), pending(op, orbit.id, ""))
            .setDescription(getString(R.string.orbit_credential_create_desc, orbit.name)).build()
        return BeginCreateCredentialResponse(createEntries = listOf(entry))
    }

    override fun onClearCredentialStateRequest(
        request: ProviderClearCredentialStateRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<Void?, ClearCredentialException>,
    ) {
        // Nothing is remembered between sign-ins, so there is nothing to clear.
        callback.onResult(null)
    }

    private fun pending(op: String, orbitId: String, entryId: String): PendingIntent {
        val intent = Intent(this, OrbitCredentialActivity::class.java).setPackage(packageName)
            // A fresh address for every entry, so an entry from an earlier sign-in sheet is never reused or overwritten.
            .setData(Uri.parse("orbit-credential://request/${UUID.randomUUID()}"))
            .putExtra(OrbitCredentialActivity.EXTRA_OP, op)
            .putExtra(OrbitCredentialActivity.EXTRA_ORBIT, orbitId)
            .putExtra(OrbitCredentialActivity.EXTRA_ENTRY, entryId)
        // The system adds the request to the intent, so it stays mutable.
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_MUTABLE)
    }

    private companion object {
        const val MAX_ENTRIES = 20
        const val MAX_WAIT_MS = 8_000L
    }
}
