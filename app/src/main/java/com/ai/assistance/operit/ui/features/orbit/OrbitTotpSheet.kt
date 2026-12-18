package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
 * Adds a two-step key: from a screenshot of the site's QR code, a pasted `otpauth://` link, or the
 * key typed in. [request] is Orbit's card when it asked; Orbit hears once it is saved.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitTotpAddSheet(orbit: OrbitProfile, request: OrbitVault.Request?, onClose: () -> Unit) {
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
    // The last QR code or link read: its key and how its codes are made. Any other key uses the usual 6 digits every 30 s.
    var linked by remember(request) { mutableStateOf<OrbitTotp.Parsed?>(null) }
    // What went wrong reading a QR code or link; saving waits until it is read again or the key is typed over.
    var problem by remember(request) { mutableStateOf<Int?>(null) }
    var reading by remember(request) { mutableStateOf(false) }
    var scanning by remember(request) { mutableStateOf(false) }
    var saving by remember(request) { mutableStateOf(false) }
    var closing by remember(request) { mutableStateOf(false) }
    var finishing by remember(request) { mutableStateOf(false) }
    // Another key is saved under this name and account: replace it only once the user says so.
    var confirmReplace by remember(request) { mutableStateOf(false) }
    val busy = saving || reading || closing || scanning
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = remember(request) {
            { value: androidx.compose.material3.SheetValue ->
                value != androidx.compose.material3.SheetValue.Hidden || !saving || finishing
            }
        },
    )
    fun close() {
        request?.let { OrbitVault.close(it) }
        onClose()
    }
    /** Reads a link or key; true when it was one. */
    fun use(text: String): Boolean {
        return try {
            val parsed = OrbitTotp.parse(text)
            key = parsed.secret
            linked = parsed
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
    // The link's settings apply while its key is the one in the box.
    val params = linked?.takeIf { it.secret == normalized }?.params ?: OrbitTotp.Params()
    val badChars = key.isNotBlank() && !OrbitTotp.keyChars(key)
    val canSave = !busy && problem == null && name.isNotBlank() && normalized != null
    fun save(replace: Boolean) {
        val secret = normalized ?: return
        if (saving || reading || closing) return
        saving = true
        scope.launch {
            try {
                val savedName = name.trim()
                val id = OrbitVault.saveTotp(context, orbit.id, savedName, account,
                    OrbitTotp.Parsed(secret, "", "", params), card = request?.requestedAt ?: 0, replace = replace)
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
            } catch (e: Exception) {
                finishing = false
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_save_failed, OrbitVault.MAX_ENTRIES),
                    Toast.LENGTH_SHORT).show()
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    OrbitModalBottomSheet(
        onDismissRequest = { if (!saving) close() },
        dismissEnabled = !saving,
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
            Text(stringResource(R.string.orbit_totp_add_desc), style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TotpSource("scan-qr-code", stringResource(R.string.orbit_totp_scan_camera), Modifier.weight(1f), enabled = !busy) {
                    // An earlier failed import keeps blocking saving until a code is read or the key is typed.
                    scanning = true
                }
                TotpSource("image", stringResource(R.string.orbit_totp_scan), Modifier.weight(1f), enabled = !busy) {
                    picker.launch("image/*")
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
            Row(verticalAlignment = Alignment.Top) {
                Icon(orbitIcon("shield-check"), null, Modifier.size(16.dp).padding(top = 2.dp), tint = colors.primary)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.orbit_totp_promise, orbit.name), style = MaterialTheme.typography.bodySmall,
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
    if (scanning) OrbitQrScanner(
        onResult = { text ->
            // Cancelled meanwhile: a frame read just before is dropped.
            if (!scanning) return@OrbitQrScanner
            scanning = false
            use(text)
        },
        onDismiss = { scanning = false },
    )
    if (confirmReplace) {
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
