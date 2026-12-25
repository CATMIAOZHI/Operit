package com.ai.assistance.operit.ui.features.orbit

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.credentials.providerevents.ProviderEventsManager
import androidx.credentials.providerevents.exception.ImportCredentialsCancellationException
import androidx.credentials.providerevents.exception.ImportCredentialsNoExportOptionException
import androidx.credentials.providerevents.exception.ImportCredentialsProviderConfigurationException
import androidx.credentials.providerevents.transfer.ImportCredentialsRequest
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.credentials.OrbitCxf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Largest transfer read; a whole password manager is far smaller. */
private const val MAX_EXCHANGE_CHARS = 16 * 1024 * 1024

/**
 * [counts] with what else the user should know of an import, for [ImportDoneSheet]; null when all of
 * it went in as it was, which a toast of [counts] says.
 */
internal fun importDetails(resources: android.content.res.Resources, counts: String, result: OrbitVault.ImportResult): String? {
    if (result.renamed + result.lostNotes + result.taken + result.invalid == 0) return null
    return listOfNotNull(
        counts,
        if (result.renamed > 0) resources.getString(R.string.orbit_totp_import_renamed, result.renamed) else null,
        if (result.lostNotes > 0) resources.getString(R.string.orbit_vault_import_lost_notes, result.lostNotes) else null,
    ).joinToString("\n")
}

/** How an import went, when it takes more than a toast to say. */
@Composable
internal fun ImportDoneSheet(message: String, onClose: () -> Unit) = TaskConfirmSheet(
    icon = "check",
    title = stringResource(R.string.orbit_vault_import_done_title),
    message = message,
    confirmText = stringResource(R.string.orbit_cxf_import_none_ok),
    dismissText = null,
    destructive = false,
    onDismiss = onClose,
    onConfirm = onClose,
)

/**
 * Importing straight from another password manager on the phone (Google Password Manager, Bitwarden
 * and others) through the FIDO credential exchange: the returned function opens the phone's list of
 * apps to import from. What comes back is shown for the user to agree to before anything is saved.
 * A phone that cannot transfer offers [onUseCsv], the CSV import, instead.
 */
@Composable
internal fun rememberExchangeImport(orbit: OrbitProfile, locked: Boolean = false, onUseCsv: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // Held only in memory while the user decides; never saved with the page's state.
    var found by remember { mutableStateOf<OrbitCxf.Batch?>(null) }
    // From asking the phone until the import ends or is cancelled: a second transfer cannot start meanwhile.
    var busy by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var unsupported by remember { mutableStateOf(false) }
    // Everything that came over was left out: how many, and why.
    var nothingKept by remember { mutableStateOf<OrbitCxf.Batch?>(null) }
    var done by remember { mutableStateOf<String?>(null) }
    if (!locked) done?.let { ImportDoneSheet(it) { done = null } }
    if (!locked) nothingKept?.let { batch ->
        TaskConfirmSheet(
            icon = "info",
            title = stringResource(R.string.orbit_cxf_import_none_title),
            message = stringResource(R.string.orbit_cxf_import_all_skipped, batch.skipped, skipReasons(resources, batch)),
            confirmText = stringResource(R.string.orbit_cxf_import_none_ok),
            dismissText = null,
            destructive = false,
            onDismiss = { nothingKept = null },
            onConfirm = { nothingKept = null },
        )
    }
    if (unsupported && !locked) {
        TaskConfirmSheet(
            icon = "smartphone",
            title = stringResource(R.string.orbit_cxf_import_unsupported_title),
            message = stringResource(R.string.orbit_cxf_import_unsupported),
            confirmText = stringResource(R.string.orbit_cxf_import_use_csv),
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            onDismiss = { unsupported = false },
            onConfirm = {
                unsupported = false
                onUseCsv()
            },
        )
    }
    val hasNotes = remember(found) { found?.hasNotes == true }
    if (!locked) found?.let { batch ->
        TaskConfirmSheet(
            icon = "upload",
            title = stringResource(R.string.orbit_cxf_import_title),
            message = stringResource(R.string.orbit_cxf_import_confirm, batch.logins.size, batch.passkeys.size, batch.totps.size) +
                // What Orbit may do with each kind: passwords and two-step codes only after the user's OK.
                (if (batch.logins.isNotEmpty()) "\n" + stringResource(R.string.orbit_cxf_import_password_note, orbit.name) else "") +
                (if (batch.totps.isNotEmpty()) "\n" + stringResource(R.string.orbit_totp_promise_user, orbit.name) else "") +
                (if (hasNotes) "\n" + stringResource(R.string.orbit_vault_import_notes, orbit.name) else "") +
                (if (batch.longNotes > 0) "\n" + stringResource(R.string.orbit_vault_import_long_notes, batch.longNotes, OrbitVault.MAX_NOTE) else "") +
                (if (batch.trimmedKeys > 0) "\n" + stringResource(R.string.orbit_cxf_import_trimmed, batch.trimmedKeys) else "") +
                (if (batch.skipped > 0) "\n" + stringResource(R.string.orbit_cxf_import_skipped, batch.skipped,
                    skipReasons(resources, batch)) else ""),
            confirmText = stringResource(R.string.orbit_vault_import_action),
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            busyText = if (importing) stringResource(R.string.orbit_vault_import_working) else null,
            onDismiss = {
                if (!importing) {
                    found = null
                    busy = false
                }
            },
            onConfirm = {
                if (importing) return@TaskConfirmSheet
                importing = true
                val app = context.applicationContext
                scope.launch {
                    var details: String? = null
                    val message = try {
                        val result = OrbitVault.importExchange(app, orbit.id, batch)
                        resources.getString(R.string.orbit_cxf_import_done, result.added, result.same, result.taken + result.invalid)
                            .also { details = importDetails(resources, it, result) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: OrbitVault.VaultFull) {
                        resources.getString(R.string.orbit_totp_import_full, OrbitVault.MAX_ENTRIES, e.room)
                    } catch (e: OrbitVault.VaultTooBig) {
                        resources.getString(R.string.orbit_vault_too_big)
                    } catch (e: Exception) {
                        resources.getString(R.string.orbit_cxf_import_failed)
                    } finally {
                        importing = false
                        found = null
                        busy = false
                    }
                    if (details != null) done = details else Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                }
            },
        )
    }
    return remember(context) {
        start@{
            if (busy) return@start
            val activity = context.findActivity() ?: return@start
            busy = true
            scope.launch {
                var batch: OrbitCxf.Batch? = null
                val problem: String? = try {
                    val response = ProviderEventsManager.create(activity)
                        .importCredentials(activity, ImportCredentialsRequest(OrbitCxf.TYPES, emptySet()))
                    val json = response.response.responseJson
                    val parsed = withContext(Dispatchers.Default) {
                        if (json.length > MAX_EXCHANGE_CHARS) throw OrbitCxf.NotExchange()
                        OrbitCxf.parse(json)
                    }
                    batch = parsed
                    when {
                        !parsed.isEmpty -> null
                        parsed.skipped > 0 -> {
                            nothingKept = parsed
                            null
                        }
                        else -> resources.getString(R.string.orbit_cxf_import_empty)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    busy = false
                    throw e
                } catch (e: ImportCredentialsCancellationException) {
                    null
                } catch (e: ImportCredentialsProviderConfigurationException) {
                    unsupported = true
                    null
                } catch (e: ImportCredentialsNoExportOptionException) {
                    resources.getString(R.string.orbit_cxf_import_no_source)
                } catch (e: OrbitCxf.TooMany) {
                    resources.getString(R.string.orbit_cxf_import_too_many, OrbitVault.MAX_FOUND)
                } catch (e: Exception) {
                    resources.getString(R.string.orbit_cxf_import_failed)
                }
                if (problem == null && batch?.isEmpty == false) {
                    found = batch
                } else {
                    busy = false
                    problem?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                }
            }
        }
    }
}

/** What is left out and why, each reason with its count. */
private fun skipReasons(resources: android.content.res.Resources, batch: OrbitCxf.Batch): String =
    batch.skips.entries.joinToString(resources.getString(R.string.orbit_cxf_skip_separator)) { (why, count) ->
        resources.getString(when (why) {
            OrbitCxf.Skip.NO_PLACE -> R.string.orbit_cxf_skip_no_place
            OrbitCxf.Skip.NO_PASSWORD -> R.string.orbit_cxf_skip_no_password
            OrbitCxf.Skip.TOO_LONG -> R.string.orbit_cxf_skip_too_long
            OrbitCxf.Skip.PASSKEY -> R.string.orbit_cxf_skip_passkey
            OrbitCxf.Skip.TOTP -> R.string.orbit_cxf_skip_totp
            OrbitCxf.Skip.OTHER -> R.string.orbit_cxf_skip_other
        }, count)
    }

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
