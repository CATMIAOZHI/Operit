package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitTotp
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitVaultNotice
import kotlinx.coroutines.launch

/**
 * A Google Authenticator export read so far: [size] QR codes share [batchId]; [parts] holds the
 * ones read, by number, and [texts] what they said, so the clipboard can be cleared after.
 */
internal data class TotpExport(
    val batchId: Int,
    val size: Int,
    val parts: Map<Int, OrbitTotp.Migration> = emptyMap(),
    val last: Int = 0,
    val texts: Set<String> = emptySet(),
)

/**
 * Adds a two-step key: from the camera, a screenshot, the page open in Orbit's browser, a pasted
 * `otpauth://` link, or the key typed in. A Google Authenticator export (one or more QR codes) adds
 * all its accounts at once. [request] is Orbit's card when it asked; Orbit hears once it is saved.
 * [locked]: the page it was opened from is locked again (the app left the screen); nothing typed
 * shows until [onUnlock] passes the check, but it is kept, and a picture being read still arrives.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitTotpAddSheet(
    orbit: OrbitProfile,
    request: OrbitVault.Request?,
    onClose: () -> Unit,
    locked: Boolean = false,
    onUnlock: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    SecureWindow()
    androidx.compose.runtime.DisposableEffect(Unit) {
        OrbitTotp.adding.incrementAndGet()
        onDispose { OrbitTotp.adding.decrementAndGet() }
    }
    var name by remember(request) { mutableStateOf(request?.site.orEmpty()) }
    var account by remember(request) { mutableStateOf(request?.usernameHint.orEmpty()) }
    var key by remember(request) { mutableStateOf("") }
    var visible by remember(request) { mutableStateOf(false) }
    // How codes are made: from the last QR code or link read, or set by hand under the advanced settings.
    var params by remember(request) { mutableStateOf(OrbitTotp.Params()) }
    // The sites the key may fill codes into; Orbit's card offers the page it was asked from.
    var sites by remember(request) { mutableStateOf(request?.pageUrl?.let { OrbitVault.httpsHost(it) }.orEmpty()) }
    // A Google Authenticator export being read, code by code: its accounts by code number.
    var export by remember(request) { mutableStateOf<TotpExport?>(null) }
    // What went wrong reading a QR code or link; saving waits until it is read again or the key is typed over.
    var problem by remember(request) { mutableStateOf<Int?>(null) }
    var reading by remember(request) { mutableStateOf(false) }
    var scanning by remember(request) { mutableStateOf(false) }
    var saving by remember(request) { mutableStateOf(false) }
    var closing by remember(request) { mutableStateOf(false) }
    var finishing by remember(request) { mutableStateOf(false) }
    // What an authenticator export came to, when the user should read it before the sheet closes.
    var outcome by remember(request) { mutableStateOf<String?>(null) }
    // Another key is saved under this name and account: replace it only once the user says so.
    var confirmReplace by remember(request) { mutableStateOf(false) }
    val busy = saving || reading || closing || scanning
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = remember(request) {
            { value: androidx.compose.material3.SheetValue ->
                value != androidx.compose.material3.SheetValue.Hidden || !saving || finishing || outcome != null
            }
        },
    )
    fun close() {
        request?.let { OrbitVault.close(it) }
        onClose()
    }
    /** Reads a link or key; true when it was one. */
    fun use(text: String): Boolean {
        if (OrbitTotp.isMigration(text)) {
            return try {
                val part = OrbitTotp.parseMigration(text)
                val current = export
                // A code of another export would drop what was read so far; the user ends this one first.
                if (current != null && (current.batchId != part.batchId || current.size != part.batchSize)) {
                    problem = R.string.orbit_totp_export_other
                    return false
                }
                export = (current ?: TotpExport(part.batchId, part.batchSize))
                    .let { it.copy(parts = it.parts + (part.batchIndex to part), last = part.batchIndex, texts = it.texts + text.trim()) }
                problem = null
                true
            } catch (e: OrbitTotp.Invalid) {
                problem = R.string.orbit_totp_err_link
                false
            }
        }
        if (export != null) {
            problem = R.string.orbit_totp_export_other
            return false
        }
        return try {
            val parsed = OrbitTotp.parse(text)
            key = parsed.secret
            params = parsed.params
            if (parsed.issuer.isNotEmpty()) name = parsed.issuer
            if (parsed.account.isNotEmpty()) account = parsed.account
            problem = null
            true
        } catch (e: OrbitTotp.Invalid) {
            problem = when (e.reason) {
                OrbitTotp.Reason.NOT_TIME_BASED -> R.string.orbit_totp_err_hotp
                OrbitTotp.Reason.UNSUPPORTED -> R.string.orbit_totp_err_unsupported
                OrbitTotp.Reason.BAD_LINK -> R.string.orbit_totp_err_link
                OrbitTotp.Reason.BAD_KEY -> R.string.orbit_totp_err_import_key
            }
            false
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        reading = true
        problem = null
        scope.launch {
            val text = decodeQr(context, uri)
            reading = false
            if (text == null) problem = R.string.orbit_totp_err_no_qr else use(text)
        }
    }
    val normalized = remember(key) { OrbitTotp.normalizeKey(key) }
    val badChars = key.isNotBlank() && !OrbitTotp.keyChars(key)
    val siteList = sitesOf(sites)
    val canSave = !busy && problem == null && name.isNotBlank() && normalized != null && siteList != null
    /** Reads a QR code on the page open in this Orbit's browser; the picture stays in memory. */
    fun readPage() {
        reading = true
        problem = null
        scope.launch {
            val text = try {
                val profile = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.ai.assistance.operit.core.tools.defaultTool.websession.browser.OrbitBrowserPicture.profile(context, orbit.id)
                }
                val picture = com.ai.assistance.operit.core.tools.defaultTool.websession.browser.OrbitBrowserPicture.capture(profile)
                picture?.let { bitmap ->
                    try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { decodeQrBitmap(bitmap) }
                    } finally {
                        bitmap.recycle()
                    }
                }.also { if (picture == null) problem = R.string.orbit_totp_err_no_page }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            reading = false
            when {
                text != null -> use(text)
                problem == null -> problem = R.string.orbit_totp_err_page_no_qr
            }
        }
    }
    /** Saves every account of the export read so far, all at once. */
    fun importExport(current: TotpExport) {
        if (saving) return
        saving = true
        val unnamed = resources.getString(R.string.orbit_totp_unnamed)
        val items = current.parts.values.flatMap { it.accounts }.map { parsed ->
            // The account always stays in the account field so Orbit only ever sees it masked.
            OrbitVault.TotpImport(parsed.issuer.ifEmpty { unnamed }, parsed.account, parsed)
        }
        scope.launch {
            try {
                val result = OrbitVault.saveTotps(context, orbit.id, items, card = request?.requestedAt ?: 0)
                runCatching {
                    val clip = clipboard.getText()?.text?.trim().orEmpty()
                    if (clip in current.texts) clipboard.setText(AnnotatedString(""))
                }
                // Orbit's card hears exactly which keys were added.
                if (request != null) OrbitVaultNotice.sendTotpImport(context, orbit, request, result.ids)
                val message = resources.getString(R.string.orbit_totp_import_done, result.added, result.same)
                val details = importDetails(resources, message, result)
                if (details != null) {
                    outcome = details + (if (result.invalid > 0) "\n" + resources.getString(R.string.orbit_totp_import_invalid, result.invalid) else "")
                    return@launch
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                finishing = true
                runCatching { sheetState.hide() }
                close()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OrbitVault.VaultFull) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_totp_import_full, OrbitVault.MAX_ENTRIES, e.room),
                    Toast.LENGTH_LONG).show()
            } catch (e: OrbitVault.VaultTooBig) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_too_big), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_save_failed, OrbitVault.MAX_ENTRIES),
                    Toast.LENGTH_SHORT).show()
            }
        }
    }
    fun save(replace: Boolean) {
        val secret = normalized ?: return
        val linkedSites = siteList ?: return
        if (saving || reading || closing) return
        saving = true
        scope.launch {
            try {
                val savedName = name.trim()
                val id = OrbitVault.saveTotp(context, orbit.id, savedName, account,
                    OrbitTotp.Parsed(secret, "", "", params), card = request?.requestedAt ?: 0, replace = replace,
                    sites = linkedSites)
                key = ""
                // This key still on the clipboard could be read by other apps, Orbit's browser included.
                // Anything else there (another account's link) is left alone.
                runCatching {
                    val clip = clipboard.getText()?.text.orEmpty()
                    if (OrbitTotp.clipHolds(clip, secret)) clipboard.setText(AnnotatedString(""))
                }
                runCatching {
                    com.ai.assistance.operit.features.orbit.OrbitApprovals.recordVaultSave(
                        context, orbit.id, request?.chatId.orEmpty(), savedName, login = false, kind = OrbitVault.TOTP)
                }
                finishing = true
                runCatching { sheetState.hide() }
                Toast.makeText(context, resources.getString(R.string.orbit_totp_saved), Toast.LENGTH_SHORT).show()
                close()
                // Only Orbit's own card is answered; one added on the page tells nobody.
                request?.let { OrbitVaultNotice.send(context, orbit, it.copy(site = savedName), id) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OrbitVault.TotpExists) {
                saving = false
                confirmReplace = true
            } catch (e: OrbitVault.TotpNameHasKey) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_totp_err_name_has_key), Toast.LENGTH_LONG).show()
            } catch (e: OrbitVault.VaultTooBig) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_too_big), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                finishing = false
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_save_failed, OrbitVault.MAX_ENTRIES),
                    Toast.LENGTH_SHORT).show()
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    if (!locked) outcome?.let { message ->
        ImportDoneSheet(message) {
            outcome = null
            finishing = true
            scope.launch {
                runCatching { sheetState.hide() }
                close()
            }
        }
    }
    OrbitModalBottomSheet(
        // Imported already, it may close even locked, with the result unread.
        onDismissRequest = { if (!saving || outcome != null) close() },
        dismissEnabled = !saving || outcome != null,
        sheetState = sheetState,
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
                .padding(horizontal = 24.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.orbit_totp_add_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            if (locked) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    androidx.compose.material3.Icon(orbitIcon("lock"), null, Modifier.size(40.dp), tint = colors.onSurfaceVariant)
                    Text(stringResource(R.string.orbit_totp_locked), style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                    androidx.compose.material3.Button(onClick = onUnlock, shape = RoundedCornerShape(50)) {
                        Text(stringResource(R.string.orbit_totp_unlock))
                    }
                }
                return@Column
            }
            Text(stringResource(R.string.orbit_totp_add_desc), style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TotpSource("scan-qr-code", stringResource(R.string.orbit_totp_scan_camera), Modifier.weight(1f), enabled = !busy) {
                    // An earlier failed import keeps blocking saving until a code is read or the key is typed.
                    scanning = true
                }
                TotpSource("image", stringResource(R.string.orbit_totp_scan), Modifier.weight(1f), enabled = !busy) {
                    picker.launch("image/*")
                }
                TotpSource("globe", stringResource(R.string.orbit_totp_scan_page), Modifier.weight(1f), enabled = !busy) {
                    readPage()
                }
                TotpSource("clipboard-paste", stringResource(R.string.orbit_totp_paste), Modifier.weight(1f), enabled = !busy) {
                    val text = clipboard.getText()?.text?.trim().orEmpty()
                    if (text.isEmpty()) problem = R.string.orbit_totp_err_clipboard else use(text)
                }
            }
            if (reading) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.orbit_totp_reading), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            export?.let { current ->
                // An authenticator export replaces the form: its accounts are saved as they are.
                val accounts = current.parts.values.sumOf { it.accounts.size }
                val unsupported = current.parts.values.sumOf { it.unsupported }
                val missing = current.size - current.parts.size
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.surface).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(stringResource(R.string.orbit_totp_export_title), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.orbit_totp_export_progress, current.parts.size, current.size, accounts),
                        style = MaterialTheme.typography.bodyMedium)
                    if (unsupported > 0) Text(stringResource(R.string.orbit_totp_export_unsupported, unsupported),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    if (missing > 0) Text(stringResource(R.string.orbit_totp_export_missing, missing),
                        style = MaterialTheme.typography.bodySmall, color = colors.error)
                    current.parts.values.flatMap { it.accounts }.take(8).forEach { parsed ->
                        Text("· " + parsed.issuer.ifEmpty { parsed.account } +
                            (parsed.account.takeIf { parsed.issuer.isNotEmpty() && it.isNotEmpty() }?.let { " · $it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    if (accounts > 8) Text(stringResource(R.string.orbit_totp_export_more, accounts - 8),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.Top) {
                    Icon(orbitIcon("shield-check"), null, Modifier.size(16.dp).padding(top = 2.dp), tint = colors.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(if (request == null) R.string.orbit_totp_export_consent_user else R.string.orbit_totp_export_consent, orbit.name),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (problem != null) Text(stringResource(problem!!), style = MaterialTheme.typography.bodySmall, color = colors.error)
                Button(
                    enabled = !busy && accounts > 0,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    onClick = { importExport(current) },
                ) {
                    if (saving) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(if (missing > 0) R.string.orbit_totp_export_import_partial else R.string.orbit_totp_export_import,
                        accounts), style = MaterialTheme.typography.titleMedium)
                }
                TextButton(onClick = { export = null; problem = null }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(48.dp)) {
                    Text(stringResource(R.string.orbit_totp_export_cancel), style = MaterialTheme.typography.titleMedium,
                        color = colors.onSurface)
                }
            }
            if (export == null) {
            OutlinedTextField(
                name, { name = it.take(OrbitTotp.MAX_NAME) },
                label = { Text(stringResource(R.string.orbit_totp_name)) },
                placeholder = { Text(stringResource(R.string.orbit_totp_name_hint)) },
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                account, { account = it.take(OrbitTotp.MAX_NAME) },
                label = { Text(stringResource(R.string.orbit_totp_account)) },
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
            )
            TotpSitesField(sites, !busy) { sites = it }
            OutlinedTextField(
                key,
                {
                    key = it.take(300)
                    // Typing the key over is the user's own fix for a link that could not be read.
                    problem = null
                },
                label = { Text(stringResource(R.string.orbit_totp_key)) },
                placeholder = { Text(stringResource(R.string.orbit_totp_key_hint)) },
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                ),
                isError = badChars,
                trailingIcon = {
                    IconButton(onClick = { visible = !visible }) {
                        Icon(orbitIcon(if (visible) "eye-off" else "eye"),
                            stringResource(if (visible) R.string.orbit_vault_hide else R.string.orbit_vault_show))
                    }
                },
            )
            when {
                problem != null -> Text(stringResource(problem!!), style = MaterialTheme.typography.bodySmall, color = colors.error)
                badChars -> Text(stringResource(R.string.orbit_totp_err_key), style = MaterialTheme.typography.bodySmall,
                    color = colors.error)
                // Still being typed: not an error yet, just not a whole key.
                key.isNotBlank() && normalized == null -> Text(stringResource(R.string.orbit_totp_key_incomplete),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                normalized != null -> {
                    // The code now, to check against the site before saving.
                    val preview = remember(normalized, params) {
                        OrbitVault.Entry("", OrbitVault.TOTP, "", "", normalized, emptyList(), params.encode(), 0)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.orbit_totp_preview), style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant)
                        TotpCode(preview, rememberTotpClock(), large = false)
                    }
                }
            }
            TotpAdvanced(params, !busy) { params = it }
            Row(verticalAlignment = Alignment.Top) {
                Icon(orbitIcon("shield-check"), null, Modifier.size(16.dp).padding(top = 2.dp), tint = colors.primary)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (request == null) R.string.orbit_totp_promise_user else R.string.orbit_totp_promise, orbit.name),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.Top) {
                Icon(orbitIcon("triangle-alert"), null, Modifier.size(16.dp).padding(top = 2.dp), tint = colors.error)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.orbit_totp_recovery_note), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            Button(
                enabled = canSave,
                shape = RoundedCornerShape(50),
                modifier = Modifier.fillMaxWidth().height(52.dp),
                onClick = { if (canSave) save(replace = false) },
            ) {
                if (saving) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(R.string.orbit_vault_add), style = MaterialTheme.typography.titleMedium)
            }
            }
            TextButton(onClick = {
                if (saving || closing) return@TextButton
                closing = true
                scope.launch {
                    runCatching { sheetState.hide() }
                    close()
                }
            }, enabled = !saving && !closing, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            }
        }
    }
    // Locked again: the camera and the replace question wait too, and come back after the check.
    if (scanning && !locked) OrbitQrScanner(
        onResult = { text ->
            // Cancelled meanwhile: a frame read just before is dropped.
            if (!scanning) return@OrbitQrScanner
            scanning = false
            use(text)
        },
        onDismiss = { scanning = false },
    )
    if (confirmReplace && !locked) {
        val who = name.trim() + (account.trim().takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "")
        TaskConfirmSheet(
            icon = "triangle-alert",
            title = stringResource(R.string.orbit_totp_replace_title),
            message = stringResource(R.string.orbit_totp_replace_confirm, who),
            confirmText = stringResource(R.string.orbit_totp_replace),
            dismissText = stringResource(R.string.cancel),
            destructive = true,
            onDismiss = { confirmReplace = false },
            onConfirm = {
                confirmReplace = false
                save(replace = true)
            },
        )
    }
}
