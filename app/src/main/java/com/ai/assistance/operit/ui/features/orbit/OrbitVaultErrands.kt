package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.content.res.Resources
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitVaultBackup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the user leaves the vault's settings for and brings back: an import from another app or a
 * file, a backup file. Kept apart from the page, because Orbit's own app lock can take the page away
 * and build it again meanwhile. Held only in memory, until the user leaves the vault ([forget]).
 */
@Stable
internal class VaultErrands : ViewModel() {
    val exchange = VaultExchangeImport(viewModelScope)
    val csv = VaultCsvImport(viewModelScope)
    val backup = VaultBackupFiles(viewModelScope)

    fun forget() {
        exchange.forget()
        csv.forget()
        backup.forget()
    }
}

/** An import: what was found waits for the user to agree, then is saved. */
@Stable
internal abstract class VaultImport<T : Any>(protected val scope: CoroutineScope) {
    /** What came over, for the user to agree to. */
    var found by mutableStateOf<T?>(null)
        protected set
    /** How the import went, when a toast is too short for it. */
    var done by mutableStateOf<String?>(null)
        private set
    var importing by mutableStateOf(false)
        private set
    /** Getting and reading what comes over. */
    protected var reading: Job? = null
    /** Counts the times the user left, so an import that ends after that brings nothing back up. */
    protected var visit = 0
        private set

    /** Something waits for the user to see it. */
    open val waiting get() = found != null || done != null

    /** Closes whatever shows; not while it is being saved. */
    open fun dismiss() {
        if (importing) return
        found = null
        done = null
    }

    /** The user left the vault: what is still to come is dropped; a save already running finishes. */
    open fun forget() {
        visit++
        reading?.cancel()
        found = null
        done = null
    }

    /** Saves what was found with [work], which gives what to say and the outcome; [failed] says it did not work. */
    protected fun save(app: Context, resources: Resources, failed: Int, work: suspend (T) -> Pair<String, OrbitVault.ImportResult>) {
        val batch = found ?: return
        if (importing) return
        importing = true
        val startedIn = visit
        scope.launch {
            var details: String? = null
            val message = try {
                val (counts, result) = work(batch)
                details = importDetails(resources, counts, result)
                counts
            } catch (e: CancellationException) {
                throw e
            } catch (e: OrbitVault.VaultFull) {
                resources.getString(R.string.orbit_totp_import_full, OrbitVault.MAX_ENTRIES, e.room)
            } catch (e: OrbitVault.VaultTooBig) {
                resources.getString(R.string.orbit_vault_too_big)
            } catch (e: Exception) {
                resources.getString(failed)
            } finally {
                importing = false
                found = null
            }
            if (details != null && visit == startedIn) done = details
            else Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
    }
}

/** The vault's encrypted backup, on its way to a file or back from one. */
@Stable
internal class VaultBackupFiles(private val scope: CoroutineScope) {
    /** The password of a backup being saved, while the user picks where. */
    private var savePassword: CharArray? = null
    /** A backup file picked to restore, waiting for its password. */
    var restoreFrom by mutableStateOf<ByteArray?>(null)
        private set
    var restoring by mutableStateOf(false)
        private set
    /** Why the last try to restore did not work. */
    var error by mutableStateOf<String?>(null)
        private set
    /** How the restore went, when a toast is too short for it. */
    var done by mutableStateOf<String?>(null)
        private set
    private var reading: Job? = null
    /** A picked file is still being read (one in the cloud can be slow); another cannot take its place. */
    var readingFile by mutableStateOf(false)
        private set
    /** Counts the times the user left, so a restore that ends after that brings nothing back up. */
    private var visit = 0

    fun keepPassword(password: CharArray) {
        dropPassword()
        savePassword = password
    }

    fun takePassword(): CharArray? = savePassword.also { savePassword = null }

    fun dropPassword() {
        takePassword()?.fill(' ')
    }

    /** Reads the picked file, if it is a backup. */
    fun read(app: Context, resources: Resources, uri: Uri) {
        if (readingFile || restoring || restoreFrom != null) return
        readingFile = true
        val startedIn = visit
        reading = scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        input.readNBytesCompat(OrbitVaultBackup.MAX_BYTES + 1).takeIf { it.size <= OrbitVaultBackup.MAX_BYTES }
                    }
                }.getOrNull()?.takeIf { OrbitVaultBackup.isBackup(it) }
            }
            // Left meanwhile: a newer read may be under way.
            if (visit != startedIn) return@launch
            readingFile = false
            if (bytes == null) {
                Toast.makeText(app, resources.getString(R.string.orbit_vault_restore_not_backup), Toast.LENGTH_LONG).show()
            } else {
                error = null
                restoreFrom = bytes
            }
        }
    }

    /** Puts what the picked file holds into the vault, opened with [password]. */
    fun restore(app: Context, resources: Resources, orbitId: String, password: CharArray) {
        val bytes = restoreFrom ?: return
        if (restoring) return
        restoring = true
        val startedIn = visit
        scope.launch {
            var problem: String? = null
            try {
                val result = OrbitVault.importBackup(app, orbitId, bytes, password)
                restoreFrom = null
                val message = resources.getString(R.string.orbit_vault_restore_done, result.added, result.same, result.taken)
                val details = importDetails(resources, message, result)
                if (details != null && visit == startedIn) done = details
                else Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OrbitVaultBackup.WrongPassword) {
                problem = resources.getString(R.string.orbit_vault_restore_wrong)
            } catch (e: OrbitVaultBackup.NotBackup) {
                problem = resources.getString(R.string.orbit_vault_restore_damaged)
            } catch (e: OrbitVault.VaultFull) {
                problem = resources.getString(R.string.orbit_totp_import_full, OrbitVault.MAX_ENTRIES, e.room)
            } catch (e: OrbitVault.VaultTooBig) {
                problem = resources.getString(R.string.orbit_vault_too_big)
            } catch (e: Exception) {
                problem = resources.getString(R.string.orbit_vault_restore_failed)
            } finally {
                password.fill(' ')
                restoring = false
            }
            if (visit == startedIn) error = problem
            else problem?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
        }
    }

    /** Closes whatever shows; not while a restore runs. */
    fun dismiss() {
        if (restoring) return
        restoreFrom = null
        error = null
        done = null
    }

    fun forget() {
        visit++
        dropPassword()
        reading?.cancel()
        readingFile = false
        restoreFrom = null
        error = null
        done = null
    }
}

/** Reads at most [limit] bytes, so an unexpectedly huge file is noticed without reading it all. */
internal fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/**
 * Asks for the check by itself when something the user went out for ([waiting]) is back but the
 * page is [locked]: hidden behind the lock it would look as if nothing came. Once the user turned a
 * check down, only the page's own button asks again.
 */
@Composable
internal fun VaultAskToShow(waiting: Boolean, locked: Boolean, session: VaultLockSession, onUnlock: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ask by rememberUpdatedState(onUnlock)
    LaunchedEffect(waiting, locked, session.loading) {
        if (waiting && locked && !session.loading) lifecycle.withResumed { if (!session.declined) ask() }
    }
}
