package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitPasswordCsv
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Largest password export read; a whole password manager is far smaller. */
private const val MAX_CSV_BYTES = 8 * 1024 * 1024

/**
 * Adds a login by hand ([entry] null) or changes a saved one: its site, user name, password and note.
 * One the user adds is theirs, so Orbit asks before using it. Screenshots are blocked while it shows.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitLoginSheet(orbit: OrbitProfile, entry: OrbitVault.Entry?, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    SecureWindow()
    var address by remember(entry?.id) { mutableStateOf(entry?.site.orEmpty()) }
    var username by remember(entry?.id) { mutableStateOf(entry?.username.orEmpty()) }
    var password by remember(entry?.id) { mutableStateOf(entry?.secret.orEmpty()) }
    var note by remember(entry?.id) { mutableStateOf(entry?.note.orEmpty()) }
    var visible by remember(entry?.id) { mutableStateOf(false) }
    var saving by remember(entry?.id) { mutableStateOf(false) }
    // Another app's login stays bound to that app; only a website's address can change.
    val appLogin = entry?.appPackage?.isNotEmpty() == true
    val siteOk = remember(address) { appLogin || OrbitVault.loginSite(address) != null }
    // Too long is shown and refused, never cut short: a shortened password would not sign in.
    val userTooLong = username.trim().length > MAX_USERNAME
    val passwordTooLong = password.length > MAX_PASSWORD
    val canSave = !saving && siteOk && password.isNotEmpty() && !userTooLong && !passwordTooLong && !noteTooLong(note)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun save() {
        if (!canSave) return
        saving = true
        val login = OrbitVault.UserLogin(address, username, password, note)
        scope.launch {
            try {
                val saved = if (entry == null) OrbitVault.saveUserLogin(context, orbit.id, login)
                    else OrbitVault.editLogin(context, orbit.id, entry.id, login)?.id
                Toast.makeText(context, resources.getString(if (saved == null) R.string.orbit_vault_entry_gone
                    else R.string.orbit_vault_login_saved), Toast.LENGTH_SHORT).show()
                runCatching { sheetState.hide() }
                onClose()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OrbitVault.VaultFull) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_save_failed, OrbitVault.MAX_ENTRIES),
                    Toast.LENGTH_LONG).show()
            } catch (e: OrbitVault.VaultTooBig) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_too_big), Toast.LENGTH_LONG).show()
            } catch (e: OrbitVault.NoteTooLong) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_note_full), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_login_save_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    OrbitModalBottomSheet(
        onDismissRequest = { if (!saving) onClose() },
        dismissEnabled = !saving,
        sheetState = sheetState,
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
                .padding(horizontal = 24.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(if (entry == null) R.string.orbit_vault_login_add_title else R.string.orbit_vault_login_edit_title),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            OutlinedTextField(
                address, { address = it },
                label = { Text(stringResource(if (appLogin) R.string.orbit_vault_login_app else R.string.orbit_vault_login_site)) },
                placeholder = { Text(stringResource(R.string.orbit_vault_login_site_hint)) },
                singleLine = true, enabled = !saving && !appLogin, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                isError = address.isNotBlank() && !siteOk,
                supportingText = if (address.isNotBlank() && !siteOk) {
                    { Text(stringResource(R.string.orbit_vault_login_site_invalid)) }
                } else null,
            )
            OutlinedTextField(
                username, { username = it },
                label = { Text(stringResource(R.string.orbit_vault_username)) },
                singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
                isError = userTooLong,
                supportingText = if (userTooLong) {
                    { Text(stringResource(R.string.orbit_vault_login_too_long, MAX_USERNAME)) }
                } else null,
            )
            OutlinedTextField(
                password, { password = it },
                label = { Text(stringResource(R.string.orbit_vault_password)) },
                singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                isError = passwordTooLong,
                supportingText = if (passwordTooLong) {
                    { Text(stringResource(R.string.orbit_vault_login_too_long, MAX_PASSWORD)) }
                } else null,
                trailingIcon = {
                    IconButton(onClick = { visible = !visible }) {
                        Icon(orbitIcon(if (visible) "eye-off" else "eye"),
                            stringResource(if (visible) R.string.orbit_vault_hide else R.string.orbit_vault_show))
                    }
                },
            )
            VaultNoteField(note, orbit.name, !saving) { note = it }
            Button(enabled = canSave, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth().height(52.dp),
                onClick = ::save) {
                if (saving) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(R.string.orbit_vault_login_save), style = MaterialTheme.typography.titleMedium)
            }
            TextButton(onClick = { if (!saving) onClose() }, enabled = !saving, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            }
        }
    }
}

/**
 * Importing a password export: the returned function opens the file picker; what the file holds is
 * shown for the user to agree to before anything is saved.
 */
@Composable
internal fun rememberPasswordImport(orbit: OrbitProfile, locked: Boolean = false): () -> Unit {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // Held only in memory while the user decides; never saved with the page's state.
    var parsed by remember { mutableStateOf<OrbitPasswordCsv.Parsed?>(null) }
    // From picking a file until the import ends or is cancelled: a second file cannot replace the first.
    var busy by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf<String?>(null) }
    if (!locked) done?.let { ImportDoneSheet(it) { done = null } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            busy = false
            return@rememberLauncherForActivityResult
        }
        // The page may have been rebuilt while the picker was open; the flow is locked again here.
        busy = true
        scope.launch {
            val read: Result<OrbitPasswordCsv.Parsed> = try {
                // Read on the IO threads (a cloud file can be slow), then decoded and parsed off them.
                val bytes = withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openInputStream(uri)) { "No file" }.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (out.size() <= MAX_CSV_BYTES) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                        out.toByteArray()
                    }
                }
                withContext(Dispatchers.Default) {
                    if (bytes.size > MAX_CSV_BYTES) throw FileTooLarge()
                    // A byte that is not UTF-8 would turn into a different character in a password.
                    val text = try {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                    } catch (e: java.nio.charset.CharacterCodingException) {
                        throw OrbitPasswordCsv.NotPasswords()
                    }
                    Result.success(OrbitPasswordCsv.parse(text))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val problem = when (val e = read.exceptionOrNull()) {
                null -> if (read.getOrThrow().logins.isEmpty()) R.string.orbit_vault_import_empty else null
                is FileTooLarge -> R.string.orbit_vault_import_too_large
                is OrbitPasswordCsv.TooMany -> R.string.orbit_vault_import_too_many
                is OrbitPasswordCsv.NotPasswords -> R.string.orbit_vault_import_not_csv
                else -> R.string.orbit_vault_import_read_failed
            }
            if (problem != null) {
                busy = false
                Toast.makeText(context, if (problem == R.string.orbit_vault_import_too_many)
                    resources.getString(problem, OrbitPasswordCsv.MAX_LOGINS) else resources.getString(problem),
                    Toast.LENGTH_LONG).show()
            } else {
                parsed = read.getOrThrow()
            }
        }
    }
    val hasNotes = remember(parsed) { parsed?.logins?.any { it.note.isNotEmpty() } == true }
    // Locked again while the file was picked: the confirm waits for the user's check; an import
    // already started still finishes.
    if (!locked) parsed?.let { found ->
        TaskConfirmSheet(
            icon = "upload",
            title = stringResource(R.string.orbit_vault_import_title),
            message = stringResource(R.string.orbit_vault_import_confirm, found.logins.size, orbit.name) +
                (if (hasNotes) "\n" + stringResource(R.string.orbit_vault_import_notes, orbit.name) else "") +
                (if (found.longNotes > 0) "\n" + stringResource(R.string.orbit_vault_import_long_notes, found.longNotes, OrbitVault.MAX_NOTE) else "") +
                (if (found.skipped > 0) "\n" + stringResource(R.string.orbit_vault_import_skipped, found.skipped) else ""),
            confirmText = stringResource(R.string.orbit_vault_import_action),
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            busyText = if (importing) stringResource(R.string.orbit_vault_import_working) else null,
            onDismiss = {
                if (!importing) {
                    parsed = null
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
                        val result = OrbitVault.importLogins(app, orbit.id, found.logins)
                        resources.getString(R.string.orbit_vault_import_done, result.added, result.same, result.invalid)
                            .also { details = importDetails(resources, it, result) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: OrbitVault.VaultFull) {
                        resources.getString(R.string.orbit_totp_import_full, OrbitVault.MAX_ENTRIES, e.room)
                    } catch (e: OrbitVault.VaultTooBig) {
                        resources.getString(R.string.orbit_vault_too_big)
                    } catch (e: Exception) {
                        resources.getString(R.string.orbit_vault_import_failed)
                    } finally {
                        importing = false
                        parsed = null
                        busy = false
                    }
                    if (details != null) done = details else Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                }
            },
        )
    }
    return remember(picker) {
        {
            if (!busy) {
                busy = true
                if (runCatching { picker.launch(arrayOf("*/*")) }.isFailure) busy = false
            }
        }
    }
}

/**
 * Opens the phone's setting for choosing its password, passkey and autofill service, where the
 * user can pick Orbit: on Android 14 and later the one page for all of them. When the phone has
 * neither page, its main settings open with a hint of what to look for.
 */
internal fun openCredentialSettings(context: android.content.Context) {
    val intents = buildList {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            // The page asks to turn Orbit on as a password and passkey service; it needs the package named.
            add(android.content.Intent(android.provider.Settings.ACTION_CREDENTIAL_PROVIDER)
                .setData(android.net.Uri.parse("package:" + context.packageName)))
        }
        add(android.content.Intent(android.provider.Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE)
            .setData(android.net.Uri.parse("package:" + context.packageName)))
    }
    for ((index, intent) in intents.withIndex()) {
        if (runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) {
            // Android 14+ landed on the autofill list instead: passkeys need Orbit's own switch there.
            if (android.os.Build.VERSION.SDK_INT >= 34 && index > 0) {
                android.widget.Toast.makeText(context, R.string.orbit_credential_settings_fallback, android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
    }
    runCatching {
        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    android.widget.Toast.makeText(context, if (android.os.Build.VERSION.SDK_INT >= 34) R.string.orbit_credential_settings_fallback
        else R.string.orbit_credential_settings_missing, android.widget.Toast.LENGTH_LONG).show()
}

private class FileTooLarge : IllegalStateException("Too large")
private const val MAX_USERNAME = 200
private const val MAX_PASSWORD = 4000
