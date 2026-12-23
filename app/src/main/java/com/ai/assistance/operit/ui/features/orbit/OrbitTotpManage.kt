package com.ai.assistance.operit.ui.features.orbit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitTotp
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitVaultBackup
import kotlinx.coroutines.launch

/**
 * Copies [text] marked as sensitive, so keyboards and the system's clipboard preview do not show it
 * or keep it in their history. Older Android versions ignore the mark.
 */
internal fun copySensitive(context: Context, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("", text)
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    runCatching { manager.setPrimaryClip(clip) }
}

/**
 * Whatever is copied or cut from [content], by its buttons or by selecting text, is marked as
 * sensitive like [copySensitive], so Orbit's browser does not read it either.
 */
@Suppress("DEPRECATION")
@Composable
internal fun SensitiveCopies(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val manager = androidx.compose.ui.platform.LocalClipboardManager.current
    val marked = remember(clipboard) {
        object : androidx.compose.ui.platform.Clipboard by clipboard {
            override suspend fun setClipEntry(clipEntry: androidx.compose.ui.platform.ClipEntry?) {
                clipEntry?.clipData?.description?.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                clipboard.setClipEntry(clipEntry)
            }
        }
    }
    val markedManager = remember(manager, context) {
        object : androidx.compose.ui.platform.ClipboardManager by manager {
            override fun setText(annotatedString: androidx.compose.ui.text.AnnotatedString) = copySensitive(context, annotatedString.text)
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalClipboard provides marked,
        androidx.compose.ui.platform.LocalClipboardManager provides markedManager,
        content = content,
    )
}

/** The note beside a login or two-step key, in its edit sheet. Orbit never sees it. */
@Composable
internal fun VaultNoteField(note: String, orbitName: String, enabled: Boolean, onChange: (String) -> Unit) {
    val tooLong = noteTooLong(note)
    SensitiveCopies {
        OutlinedTextField(
            note, onChange,
            label = { Text(stringResource(R.string.orbit_vault_note)) },
            enabled = enabled, modifier = Modifier.fillMaxWidth(), maxLines = 5,
            // It may hold recovery codes: the keyboard does not correct them.
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            isError = tooLong,
            supportingText = {
                Text(if (tooLong) stringResource(R.string.orbit_vault_login_too_long, OrbitVault.MAX_NOTE)
                    else stringResource(R.string.orbit_vault_note_private, orbitName))
            },
        )
    }
}

internal fun noteTooLong(note: String): Boolean = note.length > OrbitVault.MAX_NOTE && note.trim().length > OrbitVault.MAX_NOTE

/** Copies the current code of [entry] and says so. */
internal fun copyTotpCode(context: Context, entry: OrbitVault.Entry) {
    val code = runCatching { OrbitVault.totpCode(entry).first }.getOrNull() ?: return
    copySensitive(context, code)
    Toast.makeText(context, context.getString(R.string.orbit_totp_copied), Toast.LENGTH_SHORT).show()
}

/** Copies the key itself, which the user asked for; Orbit's browser will not read it back for Orbit. */
internal fun copyTotpKey(context: Context, entry: OrbitVault.Entry) {
    OrbitTotp.rememberCopied(entry.secret)
    copySensitive(context, entry.secret)
    Toast.makeText(context, context.getString(R.string.orbit_totp_key_copied), Toast.LENGTH_LONG).show()
}

private val badgeColors = listOf(
    Color(0xFFD9534F), Color(0xFFE67E22), Color(0xFFC9A227), Color(0xFF4CAF50), Color(0xFF26A69A),
    Color(0xFF2E86DE), Color(0xFF5C6BC0), Color(0xFF8E44AD), Color(0xFFD81B60), Color(0xFF795548),
)

/** The site's first letter in a colour of its own, made on the phone, so keys are easy to tell apart. */
@Composable
internal fun TotpBadge(name: String, size: Dp = 40.dp) {
    val letter = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
    val color = badgeColors[Math.floorMod(name.trim().lowercase().hashCode(), badgeColors.size)]
    Box(Modifier.size(size).clip(CircleShape).background(color.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
        Text(letter, color = color, fontWeight = FontWeight.Bold,
            style = if (size >= 56.dp) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun SheetRow(icon: String, label: String, destructive: Boolean = false, onClick: () -> Unit) {
    val color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(orbitIcon(icon), null, Modifier.size(22.dp), tint = color)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.titleMedium, color = color)
    }
}

/** What a long press on a two-step key offers. [onAllow] lets Orbit use the user's own key, or stops it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TotpActionsSheet(
    entry: OrbitVault.Entry,
    orbitName: String,
    onDismiss: () -> Unit,
    onAllow: (Boolean) -> Unit,
    onPin: () -> Unit,
    onEdit: () -> Unit,
    onCopyKey: () -> Unit,
    onDelete: () -> Unit,
) {
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(horizontal = 12.dp).padding(bottom = 16.dp)) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                EntryIcon(entry)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(entry.site, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (entry.username.isNotBlank()) Text(entry.username, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(8.dp))
            if (OrbitVault.needsConsent(entry)) SheetRow(if (entry.orbitAllowed) "shield-off" else "shield-check",
                stringResource(if (entry.orbitAllowed) R.string.orbit_totp_disallow else R.string.orbit_totp_allow, orbitName)) {
                onAllow(!entry.orbitAllowed)
            }
            SheetRow(if (entry.pinned) "pin-off" else "pin",
                stringResource(if (entry.pinned) R.string.orbit_totp_unpin else R.string.orbit_totp_pin), onClick = onPin)
            SheetRow("pencil", stringResource(R.string.orbit_totp_edit), onClick = onEdit)
            SheetRow("key-round", stringResource(R.string.orbit_totp_copy_key), onClick = onCopyKey)
            SheetRow("trash-2", stringResource(R.string.delete), destructive = true, onClick = onDelete)
        }
    }
}

/** How a key makes codes, for the few sites that differ from 6 digits every 30 seconds with SHA-1. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun TotpAdvanced(params: OrbitTotp.Params, enabled: Boolean, onChange: (OrbitTotp.Params) -> Unit) {
    var open by remember { mutableStateOf(params != OrbitTotp.Params()) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { open = !open }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.orbit_totp_advanced), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Icon(orbitIcon(if (open) "chevron-up" else "chevron-down"), null, Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!open) return@Column
        Text(stringResource(R.string.orbit_totp_advanced_note), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        @Composable
        fun <T> choices(label: Int, options: List<T>, current: T, text: (T) -> String, pick: (T) -> OrbitTotp.Params) {
            Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (if (current in options) options else options + current).forEach { option ->
                    FilterChip(selected = option == current, enabled = enabled, onClick = { onChange(pick(option)) },
                        label = { Text(text(option)) })
                }
            }
        }
        choices(R.string.orbit_totp_digits, listOf(6, 7, 8), params.digits, { "$it" }) { params.copy(digits = it) }
        val seconds = stringResource(R.string.orbit_totp_seconds)
        choices(R.string.orbit_totp_period, listOf(30, 60), params.period, { "$it $seconds" }) { params.copy(period = it) }
        choices(R.string.orbit_totp_algorithm, listOf("SHA1", "SHA256", "SHA512"), params.algorithm, { it }) { params.copy(algorithm = it) }
    }
}

/** The sites a key fills codes into, as typed; null when the text is not a list of sites. */
internal fun sitesOf(text: String): List<String>? = OrbitTotp.siteHosts(text)

@Composable
internal fun TotpSitesField(text: String, enabled: Boolean, onChange: (String) -> Unit) {
    val bad = text.isNotBlank() && sitesOf(text) == null
    OutlinedTextField(
        text, { onChange(it.take(300)) },
        label = { Text(stringResource(R.string.orbit_totp_sites)) },
        placeholder = { Text(stringResource(R.string.orbit_totp_sites_hint)) },
        supportingText = {
            Text(stringResource(if (bad) R.string.orbit_totp_sites_bad else R.string.orbit_totp_sites_desc))
        },
        isError = bad,
        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
    )
}

/**
 * Edits a saved two-step key on the phone: name, account, linked sites, the key, how it makes codes
 * and its note. The key can be shown and copied here. It keeps its id, so Orbit's cards still find it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitTotpEditSheet(orbit: OrbitProfile, entry: OrbitVault.Entry, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    SecureWindow()
    androidx.compose.runtime.DisposableEffect(Unit) {
        OrbitTotp.adding.incrementAndGet()
        onDispose { OrbitTotp.adding.decrementAndGet() }
    }
    var name by remember(entry.id) { mutableStateOf(entry.site) }
    var account by remember(entry.id) { mutableStateOf(entry.username) }
    var sites by remember(entry.id) { mutableStateOf(entry.apiHosts.joinToString(", ")) }
    var key by remember(entry.id) { mutableStateOf(entry.secret) }
    var params by remember(entry.id) { mutableStateOf(OrbitTotp.decodeParams(entry.placement)) }
    var note by remember(entry.id) { mutableStateOf(entry.note) }
    var visible by remember(entry.id) { mutableStateOf(false) }
    var saving by remember(entry.id) { mutableStateOf(false) }
    var confirmKey by remember(entry.id) { mutableStateOf(false) }
    val normalized = remember(key) { OrbitTotp.normalizeKey(key) }
    val siteList = sitesOf(sites)
    val canSave = !saving && name.isNotBlank() && normalized != null && siteList != null && !noteTooLong(note)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun save() {
        val secret = normalized ?: return
        val linked = siteList ?: return
        if (saving) return
        saving = true
        scope.launch {
            try {
                val saved = OrbitVault.updateTotp(context, orbit.id, entry.id, name, account, secret, params, linked, note)
                Toast.makeText(context, resources.getString(if (saved == null) R.string.orbit_vault_entry_gone
                    else R.string.orbit_totp_edit_saved), Toast.LENGTH_SHORT).show()
                runCatching { sheetState.hide() }
                onClose()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OrbitVault.TotpExists) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_totp_edit_taken), Toast.LENGTH_LONG).show()
            } catch (e: OrbitVault.TotpNameHasKey) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_totp_err_name_has_key), Toast.LENGTH_LONG).show()
            } catch (e: OrbitVault.VaultTooBig) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_vault_too_big), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                saving = false
                Toast.makeText(context, resources.getString(R.string.orbit_totp_edit_failed), Toast.LENGTH_SHORT).show()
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
            Text(stringResource(R.string.orbit_totp_edit_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            OutlinedTextField(name, { name = it.take(OrbitTotp.MAX_NAME) }, label = { Text(stringResource(R.string.orbit_totp_name)) },
                singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(account, { account = it.take(OrbitTotp.MAX_NAME) },
                label = { Text(stringResource(R.string.orbit_totp_account)) },
                singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth())
            TotpSitesField(sites, !saving) { sites = it }
            OutlinedTextField(
                key, { key = it.take(300) },
                label = { Text(stringResource(R.string.orbit_totp_key)) },
                singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                isError = key.isNotBlank() && normalized == null,
                trailingIcon = {
                    Row {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(orbitIcon(if (visible) "eye-off" else "eye"),
                                stringResource(if (visible) R.string.orbit_vault_hide else R.string.orbit_vault_show))
                        }
                        IconButton(enabled = normalized != null, onClick = {
                            normalized?.let { copyTotpKey(context, entry.copy(secret = it)) }
                        }) {
                            Icon(orbitIcon("copy"), stringResource(R.string.orbit_totp_copy_key))
                        }
                    }
                },
            )
            if (key.isNotBlank() && normalized == null) Text(stringResource(R.string.orbit_totp_err_import_key),
                style = MaterialTheme.typography.bodySmall, color = colors.error)
            TotpAdvanced(params, !saving) { params = it }
            VaultNoteField(note, orbit.name, !saving) { note = it }
            normalized?.let { secret ->
                val preview = remember(secret, params) {
                    OrbitVault.Entry("", OrbitVault.TOTP, "", "", secret, emptyList(), params.encode(), 0)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.orbit_totp_preview), style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant)
                    TotpCode(preview, rememberTotpClock(), large = false)
                }
            }
            Button(
                enabled = canSave, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth().height(52.dp),
                onClick = {
                    // A new key or other settings make other codes; the user says so once.
                    if (normalized != entry.secret || params.encode() != entry.placement) confirmKey = true else save()
                },
            ) {
                if (saving) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(R.string.orbit_totp_edit_save), style = MaterialTheme.typography.titleMedium)
            }
            TextButton(onClick = { if (!saving) onClose() }, enabled = !saving, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            }
        }
    }
    if (confirmKey) TaskConfirmSheet(
        icon = "triangle-alert",
        title = stringResource(R.string.orbit_totp_edit_key_title),
        message = stringResource(R.string.orbit_totp_edit_key_confirm),
        confirmText = stringResource(R.string.orbit_totp_edit_save),
        dismissText = stringResource(R.string.cancel),
        destructive = true,
        onDismiss = { confirmKey = false },
        onConfirm = {
            confirmKey = false
            save()
        },
    )
}

/** Help for codes a site keeps refusing: the usual causes, and a way to the phone's time settings. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TotpHelpSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(horizontal = 24.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.orbit_totp_help_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            listOf(R.string.orbit_totp_help_1, R.string.orbit_totp_help_2, R.string.orbit_totp_help_3, R.string.orbit_totp_help_4)
                .forEachIndexed { i, text ->
                    Row {
                        Text("${i + 1}.", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(24.dp))
                        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            Button(
                shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth().height(52.dp),
                onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_DATE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure {
                            Toast.makeText(context, context.getString(R.string.orbit_totp_help_no_settings), Toast.LENGTH_SHORT).show()
                        }
                },
            ) { Text(stringResource(R.string.orbit_totp_help_time), style = MaterialTheme.typography.titleMedium) }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(stringResource(R.string.orbit_totp_help_ok), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

/**
 * Orbit's request to delete a two-step key: nothing is deleted until the user confirms here, since
 * losing the key can lock them out of the site.
 */
@Composable
internal fun OrbitTotpDeleteCard(card: org.json.JSONObject) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val orbitId = card.optString("orbit_id")
    val id = card.optString("credential_id")
    if (orbitId.isBlank() || id.isBlank()) return
    val valid by produceState<Boolean?>(null, card) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            com.ai.assistance.operit.features.orbit.OrbitChatCards.totpCodeValid(card) &&
                card.optString("kind") == com.ai.assistance.operit.features.orbit.OrbitChatCards.VAULT_TOTP_DELETE
        }
    }
    val version by OrbitVault.version.collectAsState()
    var retry by remember(id) { mutableStateOf(0) }
    val lookup by produceState<Result<OrbitVault.Entry?>?>(null, orbitId, id, version, valid, retry) {
        if (valid != true) return@produceState
        value = runCatching { totpEntries(context, orbitId, version).firstOrNull { it.id == id } }
    }
    com.ai.assistance.operit.ui.common.markdown.MarkdownSnapshotWork(valid == null || valid == true && lookup == null)
    if (valid != true) return
    val entry = lookup?.getOrNull()
    val failed = lookup?.isFailure == true
    val gone = lookup?.isSuccess == true && entry == null
    var confirming by remember(id) { mutableStateOf(false) }
    var busy by remember(id) { mutableStateOf(false) }
    Column(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp)).orbitCardGestures().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CardTile("trash-2")
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.orbit_totp_delete_card_title), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        failed -> stringResource(R.string.orbit_totp_card_failed)
                        gone -> stringResource(R.string.orbit_totp_card_gone)
                        entry != null -> totpLabel(entry)
                        else -> card.optString("site")
                    },
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (entry != null || failed) {
            Spacer(Modifier.height(14.dp))
            Surface(
                shape = RoundedCornerShape(50), color = colors.surface,
                modifier = Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(50))
                    .orbitCardGestures(onClick = { if (failed) retry++ else if (!busy) confirming = true }),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(if (failed) R.string.orbit_vault_retry else R.string.orbit_totp_delete_card_button),
                        style = MaterialTheme.typography.titleMedium, color = if (failed) colors.onSurface else colors.error)
                }
            }
        }
    }
    if (confirming && entry != null) TaskConfirmSheet(
        icon = "trash-2",
        title = stringResource(R.string.orbit_totp_delete_title),
        message = stringResource(R.string.orbit_totp_delete_confirm, totpLabel(entry)),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        destructive = true,
        onDismiss = { if (!busy) confirming = false },
        onConfirm = {
            if (busy) return@TaskConfirmSheet
            busy = true
            scope.launch {
                val ok = try {
                    // Only a two-step key goes from this card, whatever is saved under the id by now.
                    OrbitVault.delete(context, orbitId, entry.id) { it.kind == OrbitVault.TOTP }
                    true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                busy = false
                confirming = false
                if (!ok) Toast.makeText(context, resources.getString(R.string.orbit_vault_delete_failed), Toast.LENGTH_SHORT).show()
            }
        },
    )
}

/** Asks for the backup password: twice when making a backup, once when restoring one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultBackupPasswordSheet(
    restoring: Boolean,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (CharArray) -> Unit,
) {
    SecureWindow()
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val short = first.length < OrbitVaultBackup.MIN_PASSWORD
    val mismatch = !restoring && second.isNotEmpty() && second != first
    val ok = !busy && if (restoring) first.isNotEmpty() else !short && second == first
    val colors = MaterialTheme.colorScheme
    OrbitModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        dismissEnabled = !busy,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
                .padding(horizontal = 24.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(if (restoring) R.string.orbit_vault_restore_title else R.string.orbit_vault_backup_title),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            Text(stringResource(if (restoring) R.string.orbit_vault_restore_desc else R.string.orbit_vault_backup_desc),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            val transform = if (visible) VisualTransformation.None else PasswordVisualTransformation()
            val options = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
            OutlinedTextField(
                first, { first = it.take(200) },
                label = { Text(stringResource(R.string.orbit_vault_backup_password)) },
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                visualTransformation = transform, keyboardOptions = options,
                supportingText = if (!restoring) ({ Text(stringResource(R.string.orbit_vault_backup_password_hint,
                    OrbitVaultBackup.MIN_PASSWORD)) }) else null,
                trailingIcon = {
                    IconButton(onClick = { visible = !visible }) {
                        Icon(orbitIcon(if (visible) "eye-off" else "eye"),
                            stringResource(if (visible) R.string.orbit_vault_hide else R.string.orbit_vault_show))
                    }
                },
            )
            if (!restoring) OutlinedTextField(
                second, { second = it.take(200) },
                label = { Text(stringResource(R.string.orbit_vault_backup_password_again)) },
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                visualTransformation = transform, keyboardOptions = options, isError = mismatch,
                supportingText = if (mismatch) ({ Text(stringResource(R.string.orbit_vault_backup_mismatch)) }) else null,
            )
            if (!restoring) Text(stringResource(R.string.orbit_vault_backup_warning), style = MaterialTheme.typography.bodySmall,
                color = colors.error)
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
            Button(
                enabled = ok, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth().height(52.dp),
                onClick = { if (ok) onConfirm(first.toCharArray()) },
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(if (restoring) R.string.orbit_vault_restore_button else R.string.orbit_vault_backup_button),
                    style = MaterialTheme.typography.titleMedium)
            }
            TextButton(onClick = { if (!busy) onDismiss() }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            }
        }
    }
}
