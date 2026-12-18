package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitTotp
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitVaultNotice
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The clock, ticking each second while the screen shows. Read only where a code is drawn, so the
 * rest of the page is not redrawn every second.
 */
@Composable
internal fun rememberTotpClock(): State<Long> {
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val time = System.currentTimeMillis()
                now.longValue = time
                delay(1_000 - time % 1_000)
            }
        }
    }
    return now
}

/** The current code of [entry] at [now], worked out again only when it changes. */
@Composable
private fun totpCode(entry: OrbitVault.Entry, now: Long): Pair<String, Int>? {
    val params = remember(entry.placement) { OrbitTotp.decodeParams(entry.placement) }
    val step = now / 1000 / params.period
    val code = remember(entry.id, entry.secret, entry.placement, step) {
        runCatching { OrbitVault.totpCode(entry, now).first }.getOrNull()
    }
    return code?.let { it to OrbitTotp.secondsLeft(params, now) }
}

/** The code, large and spaced, with a ring that empties as it runs out and a word when it is about to change. */
@Composable
internal fun TotpCode(entry: OrbitVault.Entry, clock: State<Long>, large: Boolean = true) {
    val current = totpCode(entry, clock.value) ?: return
    val (code, left) = current
    val period = OrbitTotp.decodeParams(entry.placement).period
    val colors = MaterialTheme.colorScheme
    val ending = left <= 5
    val spoken = stringResource(if (ending) R.string.orbit_totp_spoken_ending else R.string.orbit_totp_spoken, code, left)
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.clearAndSetSemantics { contentDescription = spoken }) {
        Text(
            OrbitTotp.grouped(code),
            style = if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = if (ending) colors.error else colors.onSurface,
        )
        Spacer(Modifier.width(12.dp))
        Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                progress = { left / period.toFloat() },
                modifier = Modifier.size(26.dp),
                strokeWidth = 3.dp,
                color = if (ending) colors.error else colors.primary,
                trackColor = colors.outlineVariant.copy(alpha = 0.4f),
            )
            Text("$left", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        if (ending) {
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.orbit_totp_changing), style = MaterialTheme.typography.labelMedium, color = colors.error)
        }
    }
}

/**
 * The two-step verification page: every saved key's current code, worked out on the phone. A tap
 * copies the code; a long press offers to delete. Keys are added here or from Orbit's card.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OrbitTotpPage(orbit: OrbitProfile, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    SecureWindow()
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val saved by OrbitVault.version.collectAsState()
    var reload by remember { mutableStateOf(0) }
    val loaded by produceState<Result<List<OrbitVault.Entry>>?>(null, orbit.id, saved, reload) {
        value = runCatching { OrbitVault.entries(context, orbit.id).filter { it.kind == OrbitVault.TOTP }.sortedBy { it.site.lowercase() } }
    }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<OrbitVault.Entry?>(null) }
    var busy by remember { mutableStateOf(false) }
    val clock = rememberTotpClock()
    val list = loaded?.getOrNull()
    LazyColumn(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 40.dp),
    ) {
        item(key = "header") {
            OrbitPageHeader(stringResource(R.string.orbit_totp_title), onBack)
            Text(
                stringResource(R.string.orbit_totp_desc, orbit.name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 16.dp),
            )
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp).clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button) { adding = true },
            ) {
                Row(Modifier.padding(vertical = 14.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(orbitIcon("plus"), null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.orbit_totp_add), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        when {
            loaded == null -> item(key = "loading") { OrbitDelayedSpinner() }
            list == null -> item(key = "failed") {
                Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.orbit_vault_load_failed), style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = { reload++ }) { Text(stringResource(R.string.orbit_vault_retry)) }
                }
            }
            list.isEmpty() -> item(key = "empty") {
                Text(
                    stringResource(R.string.orbit_totp_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 32.dp, start = 24.dp, end = 24.dp),
                )
            }
            else -> {
                itemsIndexed(list, key = { _, e -> e.id }) { index, entry ->
                    FolderSlice(first = index == 0, last = index == list.lastIndex) {
                        if (index > 0) HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                        Column(
                            Modifier.fillMaxWidth().heightIn(min = 72.dp)
                                .combinedClickable(
                                    role = Role.Button,
                                    onClickLabel = stringResource(R.string.orbit_totp_copy),
                                    onLongClickLabel = stringResource(R.string.delete),
                                    onClick = {
                                        val code = runCatching { OrbitVault.totpCode(entry).first }.getOrNull() ?: return@combinedClickable
                                        clipboard.setText(AnnotatedString(code))
                                        Toast.makeText(context, resources.getString(R.string.orbit_totp_copied), Toast.LENGTH_SHORT).show()
                                    },
                                    onLongClick = { deleting = entry },
                                )
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                entry.site + (entry.username.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            TotpCode(entry, clock)
                        }
                    }
                }
                item(key = "hint") {
                    Text(
                        stringResource(R.string.orbit_totp_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 10.dp),
                    )
                }
            }
        }
    }
    if (adding) OrbitTotpAddSheet(orbit, null, onClose = { adding = false })
    deleting?.let { entry ->
        TaskConfirmSheet(
            icon = "trash-2",
            title = stringResource(R.string.orbit_totp_delete_title),
            message = stringResource(R.string.orbit_totp_delete_confirm, totpLabel(entry)),
            confirmText = stringResource(R.string.delete),
            dismissText = stringResource(R.string.cancel),
            destructive = true,
            onDismiss = { if (!busy) deleting = null },
            onConfirm = {
                if (busy) return@TaskConfirmSheet
                busy = true
                scope.launch {
                    val ok = try {
                        OrbitVault.delete(context, orbit.id, entry.id)
                        true
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                    busy = false
                    deleting = null
                    if (!ok) Toast.makeText(context, resources.getString(R.string.orbit_vault_delete_failed), Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

/** "GitHub · cat@example.com", or just the name when no account was saved. */
internal fun totpLabel(entry: OrbitVault.Entry) =
    entry.site + (entry.username.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")

@Composable
internal fun TotpSource(icon: String, label: String, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier.clip(RoundedCornerShape(18.dp)).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Column(Modifier.padding(vertical = 14.dp, horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center) {
                Icon(orbitIcon(icon), null, Modifier.size(20.dp))
            }
            Text(label, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
    }
}
