package com.ai.assistance.operit.features.orbit.credentials

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.credentials.providerevents.IntentHandler
import androidx.credentials.providerevents.exception.ImportCredentialsException
import androidx.credentials.providerevents.exception.ImportCredentialsUnknownErrorException
import androidx.credentials.providerevents.transfer.ImportCredentialsResponse
import androidx.lifecycle.lifecycleScope
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Where another password manager takes the active Orbit's passwords and passkeys, through Google Play
 * services' credential transfer ([OrbitCxfExport] lists Orbit there). Only Play services may open it.
 * The user sees which app asks and how much, agrees, and passes their fingerprint or screen lock;
 * only then are the items written for that app. Orbit keeps its own copy.
 */
class OrbitCxfExportActivity : ComponentActivity() {
    private companion object {
        const val PLAY_SERVICES = "com.google.android.gms"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Rebuilt halfway (the screen turned): the transfer is started again rather than half-finished.
        if (savedInstanceState != null) return cancel()
        lifecycleScope.launch {
            try {
                export()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(ImportCredentialsUnknownErrorException("Orbit could not finish"))
            }
        }
    }

    private suspend fun export() {
        // The asking app's name comes with the request, so the request must come from Play services itself.
        if (!fromPlayServices()) return cancel()
        val request = IntentHandler.retrieveProviderImportCredentialsRequest(intent) ?: return cancel()
        val orbitId = OrbitCxfExport.orbitFor(this, request.credId)
        val orbit = OrbitCredentialCaller.orbit(this)?.takeIf { it.id == orbitId }
            ?: return fail(ImportCredentialsUnknownErrorException("Orbit changed"))
        val types = request.request.credentialTypes intersect OrbitCxf.TYPES
        val shown = withContext(Dispatchers.IO) { pick(OrbitVault.entries(this@OrbitCxfExportActivity, orbit.id), types) }
        if (shown.isEmpty()) return fail(ImportCredentialsUnknownErrorException("Nothing to transfer"))
        val importerPackage = request.callingAppInfo.packageName
        // Any app can call itself anything: the name is shown short and clean, with the package beside it.
        val importer = withContext(Dispatchers.IO) {
            runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(importerPackage, 0)).toString()
            }.getOrDefault(importerPackage)
        }.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim().take(40).ifEmpty { importerPackage }
        val logins = shown.count { it.kind == OrbitVault.LOGIN }
        val totps = shown.count { it.kind == OrbitVault.TOTP }
        val notes = OrbitCxf.NOTE in types && shown.any { it.note.isNotEmpty() }
        if (!ask(importer, importerPackage, orbit.name.ifBlank { "Orbit" }, logins, shown.size - logins - totps, totps, notes)) return cancel()
        if (!OrbitAppLock.deviceSecure(this)) {
            Toast.makeText(this, R.string.orbit_credential_no_lock, Toast.LENGTH_LONG).show()
            return cancel()
        }
        if (!OrbitAppLock.checkStrong(this, getString(R.string.orbit_cxf_export_check, importer),
                getString(R.string.orbit_credential_prompt_note))) return cancel()
        // Read again after the check: only what the user saw, still saved as it was, leaves.
        if (OrbitCredentialCaller.orbit(this)?.id != orbit.id) return fail(ImportCredentialsUnknownErrorException("Orbit changed"))
        val now = withContext(Dispatchers.IO) {
            val approved = shown.toHashSet()
            OrbitVault.entries(this@OrbitCxfExportActivity, orbit.id).filter { it in approved }
        }
        if (now.isEmpty()) return fail(ImportCredentialsUnknownErrorException("Nothing to transfer"))
        val json = withContext(Dispatchers.Default) {
            OrbitCxf.build(now, types, orbit.id, orbit.name.ifBlank { "Orbit" }, packageName, System.currentTimeMillis() / 1000)
        }
        val result = Intent()
        withContext(Dispatchers.IO) {
            IntentHandler.setImportCredentialsResponse(this@OrbitCxfExportActivity, request.uri, result, ImportCredentialsResponse(json))
        }
        Toast.makeText(this, getString(R.string.orbit_cxf_export_done, now.size, importer), Toast.LENGTH_LONG).show()
        setResult(RESULT_OK, result)
        finish()
    }

    /** The logins, passkeys and two-step keys of the kinds asked for. */
    private fun pick(entries: List<OrbitVault.Entry>, types: Set<String>): List<OrbitVault.Entry> = entries.filter {
        it.kind == OrbitVault.LOGIN && OrbitCxf.BASIC_AUTH in types ||
            it.kind == OrbitVault.PASSKEY && it.passkey != null && OrbitCxf.PASSKEY in types ||
            it.kind == OrbitVault.TOTP && OrbitCxf.TOTP in types
    }

    /** Opened by Play services, the copy that came with the phone (or its update). */
    private fun fromPlayServices(): Boolean = callingPackage == PLAY_SERVICES && runCatching {
        packageManager.getApplicationInfo(PLAY_SERVICES, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
    }.getOrDefault(false)

    private suspend fun ask(importer: String, importerPackage: String, orbitName: String, logins: Int, passkeys: Int,
        totps: Int, notes: Boolean): Boolean =
        suspendCancellableCoroutine { done ->
            val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val dialog = AlertDialog.Builder(this,
                if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                .setTitle(getString(R.string.orbit_cxf_export_title, importer))
                .setMessage(getString(R.string.orbit_cxf_export_message, importer, importerPackage, orbitName, logins, passkeys, totps) +
                    if (notes) "\n\n" + getString(R.string.orbit_cxf_export_notes) else "")
                .setPositiveButton(R.string.orbit_cxf_export_ok) { _, _ -> if (done.isActive) done.resume(true) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> if (done.isActive) done.resume(false) }
                .setOnCancelListener { if (done.isActive) done.resume(false) }
                .create()
            done.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    private fun cancel() {
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun fail(error: ImportCredentialsException) {
        val result = Intent()
        IntentHandler.setImportCredentialsException(result, error)
        setResult(RESULT_OK, result)
        finish()
    }
}
