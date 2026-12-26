package com.ai.assistance.operit.ui.features.orbit

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Largest transfer read; a whole password manager is far smaller. */
private const val MAX_EXCHANGE_CHARS = 16 * 1024 * 1024

/**
 * [counts] with what else the user should know of an import, for [ImportDoneSheet]; null when all of
 * it went in as it was, which a toast of [counts] says.
 */
internal fun importDetails(resources: Resources, counts: String, result: OrbitVault.ImportResult): String? {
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

/** After this long a transfer without an answer is given up, so it does not hold on to the screen it started from. */
private const val EXCHANGE_GIVE_UP_MS = 30 * 60_000L

/** An import from another password manager, from asking the phone until it is saved. */
@Stable
internal class VaultExchangeImport(scope: CoroutineScope) : VaultImport<OrbitCxf.Batch>(scope) {
    /** Everything that came over was left out: how many, and why. */
    var nothingKept by mutableStateOf<OrbitCxf.Batch?>(null)
        private set
    var unsupported by mutableStateOf(false)
        private set
    /** The other app has answered; what it sent is being read. */
    private var answered = false

    override val waiting get() = super.waiting || nothingKept != null || unsupported

    override fun dismiss() {
        super.dismiss()
        nothingKept = null
        unsupported = false
    }

    override fun forget() {
        super.forget()
        answered = false
        nothingKept = null
        unsupported = false
    }

    /** Opens the phone's list of apps to import from. */
    fun start(activity: Activity, resources: Resources, session: VaultLockSession) {
        // While the list is still opening, a second tap does nothing. Coming back through the home
        // screen closes it without an answer: tapping again then starts a new one in its place.
        if (waiting || answered || importing || session.out) return
        reading?.cancel()
        session.goOut()
        val app = activity.applicationContext
        reading = scope.launch {
            val problem: String? = try {
                val response = withTimeoutOrNull(EXCHANGE_GIVE_UP_MS) {
                    ProviderEventsManager.create(activity)
                        .importCredentials(activity, ImportCredentialsRequest(OrbitCxf.TYPES, emptySet()))
                }
                if (response == null) null else {
                    answered = true
                    val json = response.response.responseJson
                    val batch = withContext(Dispatchers.Default) {
                        if (json.length > MAX_EXCHANGE_CHARS) throw OrbitCxf.NotExchange()
                        OrbitCxf.parse(json)
                    }
                    when {
                        !batch.isEmpty -> found = batch
                        batch.skipped > 0 -> nothingKept = batch
                    }
                    if (waiting) null else resources.getString(R.string.orbit_cxf_import_empty)
                }
            } catch (e: CancellationException) {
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
            session.comeBack()
            answered = false
            problem?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
        }
    }

    fun save(app: Context, resources: Resources, orbitId: String) =
        save(app, resources, R.string.orbit_cxf_import_failed) { batch ->
            val result = OrbitVault.importExchange(app, orbitId, batch)
            resources.getString(R.string.orbit_cxf_import_done, result.added, result.same, result.taken + result.invalid) to result
        }
}

/**
 * Importing straight from another password manager on the phone (Google Password Manager, Bitwarden
 * and others) through the FIDO credential exchange: the returned function opens the phone's list of
 * apps to import from. What comes back is shown for the user to agree to before anything is saved;
 * behind the vault's lock it waits for the check, asked for by itself ([onUnlock]).
 * A phone that cannot transfer offers [onUseCsv], the CSV import, instead.
 */
@Composable
internal fun rememberExchangeImport(
    orbit: OrbitProfile,
    session: VaultLockSession,
    locked: Boolean,
    onUnlock: () -> Unit,
    onUseCsv: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val resources = LocalResources.current
    val exchange = session.errands.exchange
    VaultAskToShow(exchange.waiting, locked, session, onUnlock)
    if (!locked) exchange.done?.let { ImportDoneSheet(it, exchange::dismiss) }
    if (!locked) exchange.nothingKept?.let { batch ->
        TaskConfirmSheet(
            icon = "info",
            title = stringResource(R.string.orbit_cxf_import_none_title),
            message = stringResource(R.string.orbit_cxf_import_all_skipped, batch.skipped, skipReasons(resources, batch)),
            confirmText = stringResource(R.string.orbit_cxf_import_none_ok),
            dismissText = null,
            destructive = false,
            onDismiss = exchange::dismiss,
            onConfirm = exchange::dismiss,
        )
    }
    if (exchange.unsupported && !locked) {
        TaskConfirmSheet(
            icon = "smartphone",
            title = stringResource(R.string.orbit_cxf_import_unsupported_title),
            message = stringResource(R.string.orbit_cxf_import_unsupported),
            confirmText = stringResource(R.string.orbit_cxf_import_use_csv),
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            onDismiss = exchange::dismiss,
            onConfirm = {
                exchange.dismiss()
                onUseCsv()
            },
        )
    }
    val hasNotes = remember(exchange.found) { exchange.found?.hasNotes == true }
    if (!locked) exchange.found?.let { batch ->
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
            busyText = if (exchange.importing) stringResource(R.string.orbit_vault_import_working) else null,
            onDismiss = exchange::dismiss,
            onConfirm = { exchange.save(context.applicationContext, resources, orbit.id) },
        )
    }
    return remember(context, resources, session) {
        { context.vaultActivity()?.let { exchange.start(it, resources, session) } }
    }
}

/** What is left out and why, each reason with its count. */
private fun skipReasons(resources: Resources, batch: OrbitCxf.Batch): String =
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

internal tailrec fun Context.vaultActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.vaultActivity()
    else -> null
}
