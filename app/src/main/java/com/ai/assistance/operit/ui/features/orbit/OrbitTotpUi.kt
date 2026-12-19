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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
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
import kotlinx.coroutines.async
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
 * copies the code; a long press offers to pin, edit, copy the key or delete. Keys are added here or
 * from Orbit's card. The page can ask for the system check each time it opens.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OrbitTotpPage(orbit: OrbitProfile, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    // Only short-lived codes are on this page, so screenshots are allowed; the keys stay on screens that block them.
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val saved by OrbitVault.version.collectAsState()
    var reload by remember { mutableStateOf(0) }
    val loaded by produceState<Result<List<OrbitVault.Entry>>?>(null, orbit.id, saved, reload) {
        value = runCatching {
            OrbitVault.entries(context, orbit.id).filter { it.kind == OrbitVault.TOTP }
                .sortedWith(compareByDescending<OrbitVault.Entry> { it.pinned }.thenBy { it.site.lowercase() }.thenBy { it.username })
        }
    }
    var query by remember(orbit.id) { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<OrbitVault.Entry?>(null) }
    var editing by remember { mutableStateOf<OrbitVault.Entry?>(null) }
    var deleting by remember { mutableStateOf<OrbitVault.Entry?>(null) }
    var help by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    // The page lock: once checked, the page stays open until the app leaves the screen. Read off the
    // main thread; until then the page stays closed.
    var lockSetting by remember(orbit.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(orbit.id) {
        lockSetting = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { TotpPageLock.isOn(context, orbit.id) }
    }
    val lockOn = lockSetting == true
    var unlocked by remember(orbit.id) { mutableStateOf(false) }
    var secure by remember { mutableStateOf(com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                // Leaving the app ends the check; a sheet showing a key closes and must be opened again.
                Lifecycle.Event.ON_STOP -> {
                    unlocked = false
                    editing = null
                    menu = null
                }
                Lifecycle.Event.ON_RESUME -> secure = com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Without a screen lock there is nothing to check with, so the user is never shut out.
    val locked = lockSetting == null || lockOn && secure && !unlocked
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val check = rememberOrbitDeviceCheck { ok ->
        val action = pending
        pending = null
        if (ok) {
            unlocked = true
            action?.invoke()
        }
    }
    val checkTitle = stringResource(R.string.orbit_totp_title)
    /** Runs [action] once the user passes the check; at once when already checked or there is no screen lock. */
    fun checked(action: () -> Unit) {
        if (!secure || unlocked) action() else {
            pending = action
            check(checkTitle)
        }
    }
    var asked by remember(orbit.id) { mutableStateOf(false) }
    if (lockOn && locked && !asked) LaunchedEffect(Unit) {
        asked = true
        checked {}
    }
    val clock = rememberTotpClock()
    val all = loaded?.getOrNull()
    val list = remember(all, query) {
        query.trim().let { q ->
            if (q.isEmpty()) all else all?.filter { e ->
                e.site.contains(q, true) || e.username.contains(q, true) || e.apiHosts.any { it.contains(q, true) }
            }
        }
    }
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
            if (!locked) Surface(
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
            lockSetting == null -> item(key = "loading") { OrbitDelayedSpinner() }
            locked -> item(key = "locked") {
                Column(
                    Modifier.fillMaxWidth().padding(top = 40.dp, start = 24.dp, end = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Icon(orbitIcon("lock"), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.orbit_totp_locked), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                    Button(onClick = { checked {} }, shape = RoundedCornerShape(50)) {
                        Text(stringResource(R.string.orbit_totp_unlock))
                    }
                }
            }
            loaded == null -> item(key = "loading") { OrbitDelayedSpinner() }
            all == null -> item(key = "failed") {
                Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.orbit_vault_load_failed), style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = { reload++ }) { Text(stringResource(R.string.orbit_vault_retry)) }
                }
            }
            all.isEmpty() -> item(key = "empty") {
                Text(
                    stringResource(R.string.orbit_totp_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 32.dp, start = 24.dp, end = 24.dp),
                )
            }
            else -> {
                item(key = "search") {
                    OrbitSearchField(query, onChange = { query = it }, stringResource(R.string.orbit_totp_search_hint),
                        Modifier.padding(bottom = 16.dp))
                }
                val shown = list.orEmpty()
                if (shown.isEmpty()) item(key = "no_match") {
                    Text(
                        stringResource(R.string.orbit_vault_no_match),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
                    )
                }
                itemsIndexed(shown, key = { _, e -> e.id }) { index, entry ->
                    FolderSlice(first = index == 0, last = index == shown.lastIndex) {
                        if (index > 0) HorizontalDivider(
                            modifier = Modifier.padding(start = 70.dp, end = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 72.dp)
                                .combinedClickable(
                                    role = Role.Button,
                                    onClickLabel = stringResource(R.string.orbit_totp_copy),
                                    onLongClickLabel = stringResource(R.string.orbit_totp_more),
                                    onClick = { copyTotpCode(context, entry) },
                                    onLongClick = { menu = entry },
                                )
                                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TotpBadge(entry.site)
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(entry.site, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                    if (entry.pinned) {
                                        Spacer(Modifier.width(6.dp))
                                        Icon(orbitIcon("pin"), stringResource(R.string.orbit_totp_pinned), Modifier.size(14.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                if (entry.username.isNotBlank()) Text(
                                    entry.username,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                TotpCode(entry, clock)
                            }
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
        if (!locked) item(key = "more") {
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FolderSlice(first = true, last = true) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { help = true }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(orbitIcon("circle-help"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(14.dp))
                        Text(stringResource(R.string.orbit_totp_help_title), style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f))
                        Icon(orbitIcon("chevron-right"), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 64.dp)
                            .toggleable(value = lockOn, role = Role.Switch) { on ->
                                secure = com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)
                                when {
                                    // Turning it on needs something to check with; turning it off is always let through then.
                                    on && !secure -> Toast.makeText(context, resources.getString(R.string.orbit_totp_card_no_lock),
                                        Toast.LENGTH_LONG).show()
                                    else -> checked {
                                        TotpPageLock.set(context, orbit.id, on)
                                        lockSetting = on
                                    }
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(orbitIcon("lock"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.orbit_totp_lock), style = MaterialTheme.typography.bodyLarge)
                            Text(stringResource(R.string.orbit_totp_lock_desc), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        androidx.compose.material3.Switch(checked = lockOn, onCheckedChange = null)
                    }
                }
                Text(
                    stringResource(R.string.orbit_totp_backup_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
    if (adding) OrbitTotpAddSheet(orbit, null, onClose = { adding = false })
    // Locked again (the app left the screen): the sheets that show or change keys wait for the check.
    if (!locked) menu?.let { entry ->
        TotpActionsSheet(
            entry = entry,
            onDismiss = { menu = null },
            onPin = {
                menu = null
                scope.launch {
                    val ok = runCatching { OrbitVault.setPinned(context, orbit.id, entry.id, !entry.pinned) }.getOrDefault(false)
                    if (!ok) Toast.makeText(context, resources.getString(R.string.orbit_totp_edit_failed), Toast.LENGTH_SHORT).show()
                }
            },
            onEdit = {
                menu = null
                checked { editing = entry }
            },
            onCopyKey = {
                menu = null
                checked { copyTotpKey(context, entry) }
            },
            onDelete = {
                menu = null
                deleting = entry
            },
        )
    }
    if (!locked) editing?.let { entry -> OrbitTotpEditSheet(orbit, entry, onClose = { editing = null }) }
    if (help) TotpHelpSheet(onDismiss = { help = false })
    if (!locked) deleting?.let { entry ->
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

/** How long a code stays on a card after the check, before it hides again. */
private const val CARD_SHOW_MS = 60_000L

/**
 * One read of the vault for all code cards on screen: cards of one Orbit at one vault version
 * share a read while it runs, so a chat with many cards does not read the file once per card.
 * Only two-step entries come back, and nothing is kept once the read is done.
 */
private object TotpCardReads {
    private var key: Pair<String, Int>? = null
    private var pending: kotlinx.coroutines.Deferred<List<OrbitVault.Entry>>? = null
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    @Synchronized
    fun get(context: android.content.Context, orbitId: String, version: Int): kotlinx.coroutines.Deferred<List<OrbitVault.Entry>> {
        val wanted = orbitId to version
        val current = pending
        if (wanted == key && current != null && !current.isCompleted) return current
        key = wanted
        val app = context.applicationContext
        val read = scope.async { OrbitVault.entries(app, orbitId).filter { it.kind == OrbitVault.TOTP } }
        pending = read
        read.invokeOnCompletion { synchronized(this) { if (pending === read) { pending = null; key = null } } }
        return read
    }
}

/** The two-step entries of [orbitId] at vault [version], sharing a read with the cards on screen. */
internal suspend fun totpEntries(context: android.content.Context, orbitId: String, version: Int): List<OrbitVault.Entry> =
    TotpCardReads.get(context, orbitId, version).await()

/**
 * Orbit's verification code card: the code shows only after a fingerprint (or screen lock) check,
 * live with its countdown and a copy button, and hides again after a minute or when the app leaves.
 */
@Composable
internal fun OrbitTotpCodeCard(card: org.json.JSONObject) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboardManager.current
    val colors = MaterialTheme.colorScheme
    val orbitId = card.optString("orbit_id")
    val id = card.optString("credential_id")
    if (orbitId.isBlank() || id.isBlank()) return
    // Only a card the vault tool made may look a key up; checked off the main thread like the other vault cards.
    val valid by produceState<Boolean?>(null, card) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            com.ai.assistance.operit.features.orbit.OrbitChatCards.totpCodeValid(card)
        }
    }
    val version by OrbitVault.version.collectAsState()
    var retry by remember(id) { mutableStateOf(0) }
    // Null while reading; read again on every vault change, so a deleted key shows as gone.
    val lookup by produceState<Result<OrbitVault.Entry?>?>(null, orbitId, id, version, retry, valid) {
        if (valid != true) return@produceState
        value = runCatching {
            TotpCardReads.get(context, orbitId, version).await().firstOrNull { it.id == id && it.kind == OrbitVault.TOTP }
        }
    }
    com.ai.assistance.operit.ui.common.markdown.MarkdownSnapshotWork(valid == null || valid == true && lookup == null)
    // Nothing from the card shows until it is known to be the vault tool's own.
    if (valid != true) return
    val entry = lookup?.getOrNull()
    val failed = lookup?.isFailure == true
    val gone = lookup?.isSuccess == true && entry == null
    var shownUntil by remember(id) { mutableLongStateOf(0L) }
    // A failed read or a deleted key ends the showing; seeing it again takes the check again.
    if (shownUntil > 0 && entry == null && lookup != null) shownUntil = 0
    val shown = shownUntil > 0 && entry != null
    val check = rememberOrbitDeviceCheck { ok -> if (ok) shownUntil = System.currentTimeMillis() + CARD_SHOW_MS }
    val checkTitle = stringResource(R.string.orbit_totp_card_check, entry?.site ?: card.optString("site"))
    // Read again when tapped and on coming back: a screen lock set in system settings meanwhile counts.
    val lockable = remember { mutableStateOf(com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                // Leaving the app hides the code; coming back takes the check again.
                Lifecycle.Event.ON_STOP -> shownUntil = 0
                Lifecycle.Event.ON_RESUME ->
                    lockable.value = com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Runs on the time alone, whatever the vault read is doing.
    if (shownUntil > 0) LaunchedEffect(shownUntil) {
        delay((shownUntil - System.currentTimeMillis()).coerceAtLeast(0))
        shownUntil = 0
    }
    Column(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp)).orbitCardGestures().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CardTile("rectangle-ellipsis")
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(entry?.site ?: card.optString("site"), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        failed -> stringResource(R.string.orbit_totp_card_failed)
                        gone -> stringResource(R.string.orbit_totp_card_gone)
                        entry != null && entry.username.isNotBlank() -> OrbitVault.masked(entry.username)
                        else -> stringResource(R.string.orbit_totp_title)
                    },
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        if (shown && entry != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { TotpCode(entry, rememberTotpClock(), large = false) }
                Surface(
                    shape = RoundedCornerShape(50), color = colors.surface,
                    modifier = Modifier.clip(RoundedCornerShape(50)).orbitCardGestures(onClick = {
                        copyTotpCode(context, entry)
                    }),
                ) {
                    Text(stringResource(R.string.orbit_totp_copy), style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                }
            }
        } else if (entry != null || failed) {
            Surface(
                shape = RoundedCornerShape(50), color = colors.surface,
                modifier = Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(50)).orbitCardGestures(onClick = {
                    lockable.value = com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)
                    when {
                        failed -> retry++
                        // Without a screen lock there is nothing to check with, so the code is not shown.
                        !lockable.value -> Toast.makeText(context, resources.getString(R.string.orbit_totp_card_no_lock),
                            Toast.LENGTH_LONG).show()
                        else -> check(checkTitle)
                    }
                }),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(when {
                        failed -> R.string.orbit_vault_retry
                        lockable.value -> R.string.orbit_totp_card_show
                        else -> R.string.orbit_totp_card_need_lock
                    }), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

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
