package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitSiteIcons
import com.ai.assistance.operit.features.orbit.OrbitVault
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

/** The vault's entries, read again on every save or delete. Null while loading. */
@Composable
private fun vaultEntries(orbitId: String, reload: Int): Result<List<OrbitVault.Entry>>? {
    val context = LocalContext.current
    val resources = LocalResources.current
    val saved by OrbitVault.version.collectAsState()
    val entries by produceState<Result<List<OrbitVault.Entry>>?>(null, orbitId, reload, saved) {
        value = runCatching { OrbitVault.entries(context, orbitId) }
    }
    return entries
}

private fun OrbitVault.Entry.isLogin() = kind == OrbitVault.LOGIN

private fun OrbitVault.Entry.icon() = when (kind) {
    OrbitVault.LOGIN -> "key-round"
    OrbitVault.TOTP -> "rectangle-ellipsis"
    OrbitVault.PASSKEY -> "fingerprint"
    else -> "plug"
}

/**
 * What the search looks in, lowercased: the site, the user name as the list masks it, the terminal
 * name and API hosts. The full user name is shown only on the entry's own page.
 */
private fun OrbitVault.Entry.searchText(): String =
    (listOf(site, OrbitVault.masked(username), envName) + apiHosts).joinToString("\n").lowercase()

/** The vault's four tabs at the bottom, like Microsoft Authenticator. */
internal enum class VaultTab(val icon: String, val label: Int) {
    PASSWORDS("key-round", R.string.orbit_vault_tab_passwords),
    TOTP("rectangle-ellipsis", R.string.orbit_vault_tab_totp),
    KEYS("plug", R.string.orbit_vault_tab_keys),
    SETTINGS("settings", R.string.orbit_vault_tab_settings),
}

/**
 * The vault: passwords (with passkeys), two-step codes, API keys (with OAuth logins) and the
 * vault's settings, one tab each. [initialTab] is the tab it opens on; the one picked stays when
 * the user comes back from an entry. A page set to ask for the user's check stays closed until
 * they pass it ([lock] keeps what they passed for this visit).
 */
@Composable
internal fun OrbitVaultPage(
    orbit: OrbitProfile,
    lock: VaultLockSession,
    onBack: () -> Unit,
    onOpenEntry: (String) -> Unit,
    initialTab: VaultTab = VaultTab.PASSWORDS,
) {
    OrbitPageBack(onBack = onBack)
    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initialTab) }
    val check = rememberVaultCheck(lock)
    val locked = lock.locked(tab)
    // Asked on the way into a locked page; cancelled, the page offers the check again.
    androidx.compose.runtime.LaunchedEffect(tab, lock.loading) {
        if (!lock.loading && lock.locked(tab)) check.unlock(tab)
    }
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        Box(Modifier.weight(1f)) {
            when (tab) {
                VaultTab.PASSWORDS -> VaultListTab(orbit, keys = false, onBack, onOpenEntry, locked, lock.loading) { check.unlock(tab) }
                VaultTab.TOTP -> OrbitTotpTab(orbit, onBack, locked, lock.loading) { action -> check.guard(VaultTab.TOTP, action) }
                VaultTab.KEYS -> VaultListTab(orbit, keys = true, onBack, onOpenEntry, locked, lock.loading) { check.unlock(tab) }
                VaultTab.SETTINGS -> VaultSettingsTab(orbit, onBack, locked, lock, check)
            }
        }
        VaultTabBar(tab) { tab = it }
    }
}

/** A floating pill of the four tabs, each an icon over its name; the picked one sits on a soft pill. */
@Composable
private fun VaultTabBar(selected: VaultTab, onSelect: (VaultTab) -> Unit) {
    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 10.dp)) {
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
            shadowElevation = 3.dp,
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 480.dp).fillMaxWidth(),
        ) {
            Row(Modifier.padding(6.dp)) {
                VaultTab.entries.forEach { tab ->
                    val picked = tab == selected
                    val tint = if (picked) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    Column(
                        Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(50))
                            .background(if (picked) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
                                else androidx.compose.ui.graphics.Color.Transparent)
                            .selectable(selected = picked, role = Role.Tab) { onSelect(tab) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(orbitIcon(tab.icon), contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.height(2.dp))
                        Text(stringResource(tab.label), style = MaterialTheme.typography.labelSmall, color = tint,
                            fontWeight = if (picked) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** A wide round button at the top of a tab, such as "Add a password". */
@Composable
internal fun VaultAddButton(text: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp).clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(Modifier.padding(vertical = 14.dp), horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon("plus"), null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.titleMedium)
        }
    }
}

/**
 * Saved passwords and passkeys, or (with [keys]) API keys and OAuth logins, newest first. A tap
 * opens the entry. Passwords can be added here; Orbit asks with a card in the chat when it needs a
 * login or key.
 */
@Composable
private fun VaultListTab(
    orbit: OrbitProfile,
    keys: Boolean,
    onBack: () -> Unit,
    onOpenEntry: (String) -> Unit,
    locked: Boolean,
    loading: Boolean,
    onUnlock: () -> Unit,
) {
    var reload by remember { mutableStateOf(0) }
    // Not saved with the page's state: what is typed here may be part of a login.
    var query by remember(orbit.id, keys) { mutableStateOf("") }
    val loaded = vaultEntries(orbit.id, reload)
    val kinds = if (keys) setOf(OrbitVault.API_KEY, OrbitVault.OAUTH) else setOf(OrbitVault.LOGIN, OrbitVault.PASSKEY)
    // Worked out once per load, so typing in the search box only filters (an import can bring thousands).
    val all = remember(loaded, keys) { loaded?.getOrNull()?.filter { it.kind in kinds }?.sortedByDescending { it.savedAt } }
    val searchText = remember(all) { all?.map { it.searchText() } }
    // Kept while an entry is open.
    var pickedFilter by androidx.compose.runtime.saveable.rememberSaveable(orbit.id, keys) { mutableStateOf(VaultFilter.ALL) }
    val grants = rememberPasskeyGrants()
    val filters = remember(all, keys, grants) { VaultFilter.offered(if (keys) VaultTab.KEYS else VaultTab.PASSWORDS, all.orEmpty()) }
    val filter = pickedFilter.takeIf { it in filters } ?: VaultFilter.ALL
    // Its last entry is gone: the filter is off for good, not back when another entry matches.
    androidx.compose.runtime.LaunchedEffect(all, filter) { if (all != null) pickedFilter = filter }
    // What the search finds; the filter menu counts these, so its numbers are what each choice will show.
    val found = remember(all, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty() || all == null || searchText == null) all
        else all.filterIndexed { i, _ -> searchText[i].contains(q) }
    }
    val list = remember(found, filter, grants) { if (filter == VaultFilter.ALL) found else found?.filter(filter.matches) }
    // A new password keeps the old one, so one user can have two rows; their save time tells them apart.
    val twins = remember(all) { all.orEmpty().groupingBy { Triple(it.kind, it.site, it.username) }.eachCount() }
    var adding by remember { mutableStateOf(false) }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
    ) {
        item(key = "header") {
            OrbitPageHeader(stringResource(if (keys) R.string.orbit_vault_tab_keys else R.string.orbit_vault_tab_passwords), onBack)
            Text(
                stringResource(if (keys) R.string.orbit_vault_keys_desc else R.string.orbit_vault_passwords_desc, orbit.name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 16.dp),
            )
            if (!keys && !locked) VaultAddButton(stringResource(R.string.orbit_vault_add_row)) { adding = true }
        }
        if (locked) {
            item(key = "locked") { VaultLockedView(loading, onUnlock) }
            return@LazyColumn
        }
        // The search shows once there is something to search.
        if (!all.isNullOrEmpty()) item(key = "search") {
            VaultSearchRow(query, { query = it }, stringResource(R.string.orbit_vault_search_hint), orbit.name,
                found.orEmpty(), filters, filter, list.orEmpty().size) { pickedFilter = it }
        }
        when {
            loaded == null -> item(key = "loading") { OrbitDelayedSpinner() }
            list == null -> item(key = "failed") {
                Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.orbit_vault_load_failed), style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = { reload++ }) { Text(stringResource(R.string.orbit_vault_retry)) }
                }
            }
            all.isNullOrEmpty() -> item(key = "empty") {
                VaultEmpty(stringResource(if (keys) R.string.orbit_vault_keys_empty else R.string.orbit_vault_passwords_empty, orbit.name))
            }
            list.isEmpty() -> item(key = "no_match") {
                Text(
                    stringResource(if (found.isNullOrEmpty()) R.string.orbit_vault_no_match else R.string.orbit_vault_filter_no_match),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 32.dp, start = 24.dp, end = 24.dp),
                )
            }
            else -> itemsIndexed(list, key = { _, entry -> entry.id }) { index, entry ->
                FolderSlice(first = index == 0, last = index == list.lastIndex) {
                    if (index > 0) HorizontalDivider(
                        modifier = Modifier.padding(start = 70.dp, end = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    val once = remember(entry, grants) { com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants.openOnce(entry) }
                    VaultRow(entry, orbit.name, once, (twins[Triple(entry.kind, entry.site, entry.username)] ?: 0) > 1) { onOpenEntry(entry.id) }
                }
            }
        }
    }
    // Locked again (the app left the screen): the sheet closes with what was typed in it.
    if (adding && !locked) OrbitLoginSheet(orbit, null, onClose = { adding = false })
    androidx.compose.runtime.LaunchedEffect(locked) { if (locked) adding = false }
}

/**
 * The vault's settings: which pages ask for the user's check, import passwords, use the vault in
 * other apps (and the browsers the user trusted), and an encrypted backup to move it to a new phone.
 * Locked with the whole vault, it shows nothing but keeps its pickers, so a backup being written or
 * a file being picked is not lost.
 */
@Composable
private fun VaultSettingsTab(
    orbit: OrbitProfile,
    onBack: () -> Unit,
    locked: Boolean,
    session: VaultLockSession,
    check: VaultCheck,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // Backup to a file sealed with the user's own password, for a new phone; restore from one.
    // The password comes first, so a cancelled export leaves no empty file behind.
    var askingExport by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf<CharArray?>(null) }
    var restoreFrom by remember { mutableStateOf<ByteArray?>(null) }
    // An export keeps running when the user switches tabs; coming back still shows it busy.
    val exportBusy by backupExporting.collectAsState()
    var restoreBusy by remember { mutableStateOf(false) }
    val backupBusy = exportBusy || restoreBusy
    var backupError by remember { mutableStateOf<String?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val password = exportPassword ?: run {
            // The password is gone (the app was restarted meanwhile): the empty file is not left behind.
            if (uri != null) scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
            }
            return@rememberLauncherForActivityResult
        }
        exportPassword = null
        if (uri == null) {
            password.fill(' ')
            return@rememberLauncherForActivityResult
        }
        backupExporting.value = true
        val app = context.applicationContext
        // Runs past the page: leaving it must not stop a backup halfway and leave a broken file.
        backupScope.launch {
            val ok = try {
                val bytes = OrbitVault.exportBackup(app, orbit.id, password)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "No file" }.use { it.write(bytes) }
                }
                true
            } catch (e: Exception) {
                // A half-written file is not a backup; remove it where the provider allows.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) }
                }
                false
            } finally {
                password.fill(' ')
                backupExporting.value = false
            }
            Toast.makeText(app, app.getString(if (ok) R.string.orbit_vault_backup_done else R.string.orbit_vault_backup_failed),
                Toast.LENGTH_LONG).show()
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = input.readNBytesCompat(com.ai.assistance.operit.features.orbit.OrbitVaultBackup.MAX_BYTES + 1)
                        buffer.takeIf { it.size <= com.ai.assistance.operit.features.orbit.OrbitVaultBackup.MAX_BYTES }
                    }
                }.getOrNull()?.takeIf { com.ai.assistance.operit.features.orbit.OrbitVaultBackup.isBackup(it) }
            }
            if (bytes == null) {
                Toast.makeText(context, resources.getString(R.string.orbit_vault_restore_not_backup), Toast.LENGTH_LONG).show()
            } else {
                backupError = null
                restoreFrom = bytes
            }
        }
    }
    val backupName = stringResource(R.string.orbit_vault_backup_file, orbit.name.ifBlank { "Orbit" })
    val exportCheck = rememberOrbitDeviceCheck { ok -> if (ok) askingExport = true }
    val exportCheckTitle = stringResource(R.string.orbit_vault_backup_title)
    val importPasswords = rememberPasswordImport(orbit, locked)
    val importExchange = rememberExchangeImport(orbit, locked, onUseCsv = importPasswords)
    // Browsers the user trusted themselves (name, package), read off the main thread.
    val trustVersion by com.ai.assistance.operit.features.orbit.credentials.OrbitCredentialTrust.changes.collectAsState()
    val trustedBrowsers by produceState(emptyList<Pair<String, String>>(), trustVersion) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.ai.assistance.operit.features.orbit.credentials.OrbitCredentialTrust.userTrusted(context).keys.sorted().map { name ->
                runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(name, 0)).toString() }
                    .getOrDefault(name) to name
            }
        }
    }
    var untrusting by remember { mutableStateOf<Pair<String, String>?>(null) }
    var choosingPreferred by remember { mutableStateOf(false) }
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    /** Saves a new lock setting once the user passes the check, each time; turning one on needs a screen lock. */
    fun changeLock(on: Boolean, change: (VaultLock.Setting) -> VaultLock.Setting) {
        if (on && !com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)) {
            Toast.makeText(context, resources.getString(R.string.orbit_totp_card_no_lock), Toast.LENGTH_LONG).show()
            return
        }
        if (session.saving) return
        val app = context.applicationContext
        check.ask {
            session.save(app, change) { ok ->
                if (!ok) Toast.makeText(app, app.getString(R.string.orbit_vault_orbit_allowed_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }
    val lock = session.setting
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
    ) {
        OrbitPageHeader(stringResource(R.string.orbit_vault_tab_settings), onBack)
        Spacer(Modifier.height(8.dp))
        if (locked) {
            VaultLockedView(session.loading) { check.unlock(VaultTab.SETTINGS) }
            return@Column
        }
        if (lock != null) {
            Text(stringResource(R.string.orbit_vault_lock_title), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
            FolderSlice(first = true, last = true) {
                VaultSwitchRow(stringResource(R.string.orbit_vault_lock_all), stringResource(R.string.orbit_vault_lock_all_desc),
                    lock.all, enabled = !session.saving) { on -> changeLock(on) { it.copy(all = on) } }
                // With the whole vault locked, the pages need no switches of their own.
                if (!lock.all) VaultLock.pages.forEach { page ->
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                    VaultSwitchRow(stringResource(page.label), stringResource(R.string.orbit_vault_lock_page_desc),
                        page in lock.tabs, enabled = !session.saving) { on ->
                        changeLock(on) { it.copy(tabs = if (on) it.tabs + page else it.tabs - page) }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        FolderSlice(first = true, last = true) {
            VaultActionRow("file-up", stringResource(R.string.orbit_vault_import_row),
                stringResource(R.string.orbit_vault_import_row_desc), importPasswords)
            HorizontalDivider(Modifier.padding(start = 70.dp, end = 16.dp), color = divider)
            VaultActionRow("arrow-right-left", stringResource(R.string.orbit_cxf_import_row),
                stringResource(R.string.orbit_cxf_import_row_desc), importExchange)
            // Filling other apps needs Android 11 (a strong fingerprint check); passkeys need Android 14.
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                HorizontalDivider(Modifier.padding(start = 70.dp, end = 16.dp), color = divider)
                VaultActionRow("smartphone", stringResource(R.string.orbit_vault_system_row),
                    stringResource(if (android.os.Build.VERSION.SDK_INT >= 34) R.string.orbit_vault_system_row_desc
                        else R.string.orbit_vault_system_row_desc_autofill)) { openCredentialSettings(context) }
                // Passkey services are chosen this way from Android 14 on.
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    HorizontalDivider(Modifier.padding(start = 70.dp, end = 16.dp), color = divider)
                    VaultActionRow("star", stringResource(R.string.orbit_vault_preferred_row),
                        stringResource(R.string.orbit_vault_preferred_row_desc)) { choosingPreferred = true }
                }
                trustedBrowsers.forEach { browser ->
                    HorizontalDivider(Modifier.padding(start = 70.dp, end = 16.dp), color = divider)
                    VaultActionRow("globe", stringResource(R.string.orbit_vault_trusted_browser, browser.first),
                        stringResource(R.string.orbit_vault_trusted_browser_desc, browser.second)) { untrusting = browser }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        FolderSlice(first = true, last = true) {
            VaultActionRow("download", stringResource(R.string.orbit_vault_backup_row),
                stringResource(if (backupBusy && restoreFrom == null) R.string.orbit_vault_backup_working else R.string.orbit_vault_backup_row_desc)) {
                if (backupBusy) return@VaultActionRow
                // Taking every saved value off the phone asks for the same check as the app lock.
                if (com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)) exportCheck(exportCheckTitle)
                else askingExport = true
            }
            HorizontalDivider(Modifier.padding(start = 70.dp, end = 16.dp), color = divider)
            VaultActionRow("upload", stringResource(R.string.orbit_vault_restore_row), stringResource(R.string.orbit_vault_restore_row_desc)) {
                // A backup still being written shares the busy state; wait for it to finish first.
                if (backupBusy) return@VaultActionRow
                importer.launch(arrayOf("*/*"))
            }
        }
    }
    // Locked again (the app left the screen): the sheets wait for the check.
    if (choosingPreferred && !locked) VaultPreferredSheet(orbit.name) { choosingPreferred = false }
    if (!locked) untrusting?.let { (label, name) ->
        TaskConfirmSheet(
            icon = "globe",
            title = stringResource(R.string.orbit_vault_untrust_title, label),
            message = stringResource(R.string.orbit_vault_untrust_message, name),
            confirmText = stringResource(R.string.orbit_vault_untrust_action),
            dismissText = stringResource(R.string.cancel),
            destructive = true,
            onDismiss = { untrusting = null },
            onConfirm = {
                untrusting = null
                scope.launch {
                    val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.ai.assistance.operit.features.orbit.credentials.OrbitCredentialTrust.untrustBrowser(context, name)
                    }
                    if (!ok) Toast.makeText(context, R.string.orbit_vault_orbit_allowed_failed, Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
    if (askingExport && !locked) VaultBackupPasswordSheet(
        restoring = false, busy = false, error = null,
        onDismiss = { askingExport = false },
        onConfirm = { password ->
            askingExport = false
            exportPassword?.fill(' ')
            exportPassword = password
            // Where to save comes next; the file is written once the user picks a place.
            if (runCatching { exporter.launch(backupName) }.isFailure) {
                password.fill(' ')
                exportPassword = null
                Toast.makeText(context, resources.getString(R.string.orbit_vault_backup_failed), Toast.LENGTH_LONG).show()
            }
        },
    )
    var restored by remember { mutableStateOf<String?>(null) }
    if (!locked) restored?.let { ImportDoneSheet(it) { restored = null } }
    if (!locked) restoreFrom?.let { bytes ->
        VaultBackupPasswordSheet(
            restoring = true, busy = backupBusy, error = backupError,
            onDismiss = { restoreFrom = null },
            onConfirm = { password ->
                restoreBusy = true
                scope.launch {
                    try {
                        val result = OrbitVault.importBackup(context, orbit.id, bytes, password)
                        restoreFrom = null
                        val message = resources.getString(R.string.orbit_vault_restore_done, result.added, result.same, result.taken)
                        restored = importDetails(resources, message, result)
                        if (restored == null) Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: com.ai.assistance.operit.features.orbit.OrbitVaultBackup.WrongPassword) {
                        backupError = resources.getString(R.string.orbit_vault_restore_wrong)
                    } catch (e: com.ai.assistance.operit.features.orbit.OrbitVaultBackup.NotBackup) {
                        backupError = resources.getString(R.string.orbit_vault_restore_damaged)
                    } catch (e: OrbitVault.VaultFull) {
                        backupError = resources.getString(R.string.orbit_totp_import_full, OrbitVault.MAX_ENTRIES, e.room)
                    } catch (e: OrbitVault.VaultTooBig) {
                        backupError = resources.getString(R.string.orbit_vault_too_big)
                    } catch (e: Exception) {
                        backupError = resources.getString(R.string.orbit_vault_restore_failed)
                    } finally {
                        password.fill(' ')
                        restoreBusy = false
                    }
                }
            },
        )
    }
}

/** Vault backups being written; outlives the page so a backup is never cut off halfway. */
private val backupScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
/** Whether a backup is being written now, kept past the page like [backupScope]. */
private val backupExporting = kotlinx.coroutines.flow.MutableStateFlow(false)

/** Reads at most [limit] bytes, so an unexpectedly huge file is noticed without reading it all. */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

@Composable
private fun VaultActionRow(icon: String, title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VaultIcon(icon, 40.dp, 20.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(orbitIcon("chevron-right"), contentDescription = null, modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** One switch for the whole row, so TalkBack reads its name with its state. */
@Composable
private fun VaultSwitchRow(title: String, subtitle: String, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.material3.Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun VaultEmpty(text: String) {
    Column(
        Modifier.fillMaxWidth().padding(top = 48.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        VaultIcon("shield-check", 64.dp, 28.dp)
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun VaultIcon(name: String, size: androidx.compose.ui.unit.Dp, iconSize: androidx.compose.ui.unit.Dp) {
    Box(
        Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        Icon(orbitIcon(name), contentDescription = null, modifier = Modifier.size(iconSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * The picture in front of an entry: its website's or service's own icon, or the app's for a login
 * saved from an app. Until that is there (or when there is none), the first letter of its name.
 */
@Composable
internal fun EntryIcon(entry: OrbitVault.Entry, size: androidx.compose.ui.unit.Dp = 40.dp, iconSize: androidx.compose.ui.unit.Dp = 20.dp) {
    val context = LocalContext.current
    if (entry.appPackage.isNotEmpty()) {
        val app by produceState(OrbitSiteIcons.cachedApp(entry.appPackage), entry.appPackage) {
            value = OrbitSiteIcons.loadApp(context, entry.appPackage)
        }
        val icon = app
        // Not installed: its name is a package name, whose first letter says nothing.
        if (icon == null) VaultIcon(entry.icon(), size, iconSize)
        else Image(remember(icon) { icon.asImageBitmap() }, contentDescription = null, modifier = Modifier.size(size))
        return
    }
    // A website login or passkey is named by its host; what is in that name is never taken for a service.
    val byHost = entry.isLogin() || entry.kind == OrbitVault.PASSKEY
    val name = if (byHost) "" else entry.site
    val hosts = remember(entry) {
        (if (byHost) listOf(entry.site) else entry.apiHosts) +
            listOfNotNull(entry.oauth?.authorizationUrl, entry.oauth?.tokenUrl).filter { it.isNotBlank() }
    }
    // An entry renamed to another service drops the old icon at once.
    val bitmap by androidx.compose.runtime.key(name, hosts) {
        produceState(OrbitSiteIcons.cached(name, hosts)) {
            if (value == null) value = OrbitSiteIcons.load(context, name, hosts)
        }
    }
    // The name is next to it, so it is not read out.
    Box(Modifier.size(size).clip(CircleShape).clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        val shown = bitmap
        if (shown == null) TotpBadge(entry.site, size) else SiteIconImage(shown, size)
    }
}

/** A website's own icon in a circle. */
@Composable
internal fun SiteIconImage(icon: android.graphics.Bitmap, size: androidx.compose.ui.unit.Dp) {
    val image = remember(icon) { icon.asImageBitmap() }
    // An app-style icon with its own background fills the circle; a bare logo sits on white,
    // which sites draw it for, in the dark theme too.
    val fills = remember(icon) {
        val right = icon.width - 1
        val bottom = icon.height - 1
        icon.width >= 96 && icon.width == icon.height &&
            listOf(0 to 0, right to 0, 0 to bottom, right to bottom).all { (x, y) -> icon.getPixel(x, y) ushr 24 == 255 }
    }
    Box(
        Modifier.size(size).clip(CircleShape).background(androidx.compose.ui.graphics.Color.White),
        contentAlignment = Alignment.Center,
    ) {
        Image(image, contentDescription = null, modifier = Modifier.size(if (fills) size else size * 0.6f))
    }
}

@Composable
private fun VaultRow(entry: OrbitVault.Entry, orbitName: String, allowedOnce: Int, showTime: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EntryIcon(entry, 40.dp, 20.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.site, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                (when (entry.kind) {
                    OrbitVault.LOGIN -> OrbitVault.masked(entry.username).ifBlank { stringResource(R.string.orbit_vault_password) }
                    OrbitVault.TOTP -> stringResource(R.string.orbit_totp_title) +
                        (OrbitVault.masked(entry.username).takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                    OrbitVault.OAUTH -> stringResource(R.string.orbit_oauth_login)
                    OrbitVault.PASSKEY -> stringResource(R.string.orbit_vault_passkey) +
                        (OrbitVault.masked(entry.username).takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                    else -> stringResource(R.string.orbit_vault_api_key)
                }) +
                    (if (entry.envName.isNotEmpty()) " · " + stringResource(R.string.orbit_vault_env_badge) else "") +
                    (when {
                        OrbitVault.usableByOrbit(entry) -> ""
                        allowedOnce > 0 -> " · " + allowedOnceText(allowedOnce)
                        else -> " · " + stringResource(R.string.orbit_vault_needs_permission, orbitName)
                    }) +
                    (if (showTime) " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                        .format(Date(entry.savedAt)) else ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(orbitIcon("chevron-right"), contentDescription = null, modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** That a passkey may be used once by each of [chats] chats. */
@Composable
private fun allowedOnceText(chats: Int): String =
    if (chats > 1) stringResource(R.string.orbit_vault_allowed_several, chats) else stringResource(R.string.orbit_vault_allowed_once)

/**
 * One saved login or key, read-only. The user can see and copy what they typed, or delete it;
 * to change it they delete it and let Orbit ask again with a card. Screenshots are blocked here.
 */
@Composable
internal fun OrbitVaultEntryPage(
    orbit: OrbitProfile,
    lock: VaultLockSession,
    entryId: String,
    onBack: () -> Unit,
    onDraft: (String) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var reload by remember { mutableStateOf(0) }
    val loaded = vaultEntries(orbit.id, reload)
    val entry = loaded?.getOrNull()?.firstOrNull { it.id == entryId }
    var revealed by remember(entryId) { mutableStateOf(false) }
    var noteShown by remember(entryId) { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var editingTotp by remember(entryId) { mutableStateOf(false) }
    var editingLogin by remember(entryId) { mutableStateOf(false) }
    var allowing by remember(entryId) { mutableStateOf(false) }
    // Behind the lock of the page it is listed on; locked again, nothing of it stays open.
    val entryTab = entry?.vaultTab()
    val locked = entryTab != null && lock.locked(entryTab)
    val check = rememberVaultCheck(lock)
    val grants = rememberPasskeyGrants()
    androidx.compose.runtime.LaunchedEffect(entryTab, lock.loading) {
        if (entryTab != null && !lock.loading && lock.locked(entryTab)) check.unlock(entryTab)
    }
    androidx.compose.runtime.LaunchedEffect(locked) {
        if (locked) {
            revealed = false
            noteShown = false
            editingTotp = false
            editingLogin = false
        }
    }
    fun setAllowed(on: Boolean) {
        allowing = true
        scope.launch {
            val ok = try {
                OrbitVault.setOrbitAllowed(context, orbit.id, entryId, on)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!ok) Toast.makeText(context, resources.getString(R.string.orbit_vault_orbit_allowed_failed), Toast.LENGTH_SHORT).show()
            allowing = false
            reload++
        }
    }
    // Letting Orbit use a password asks for the same check as the app lock; stopping it does not.
    val allowCheck = rememberOrbitDeviceCheck { ok -> if (ok) setAllowed(true) }
    val allowCheckTitle = stringResource(when (entry?.kind) {
        OrbitVault.TOTP -> R.string.orbit_vault_orbit_allowed_check_totp
        OrbitVault.PASSKEY -> R.string.orbit_vault_orbit_allowed_check_passkey
        else -> R.string.orbit_vault_orbit_allowed_check
    }, orbit.name)
    var deleting by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(locked) { if (locked && !deleting) confirming = false }
    // Going back is off while a delete runs; a finished delete leaves by itself. [onBack] only
    // leaves while this page is on top, so it is safe to ask twice.
    OrbitPageBack(intercept = deleting) { if (!deleting) onBack() }
    SecureWindow()
    val copiedText = stringResource(R.string.orbit_vault_copied)
    fun copy(text: String) {
        clipboard.setText(AnnotatedString(text))
        Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
    }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 40.dp),
    ) {
        // Locked, not even the site shows.
        OrbitPageHeader(entry?.site?.takeIf { !locked } ?: stringResource(R.string.orbit_vault_title), { if (!deleting) onBack() })
        when {
            loaded == null -> OrbitDelayedSpinner()
            loaded.isFailure -> Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.orbit_vault_load_failed), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { reload++ }) { Text(stringResource(R.string.orbit_vault_retry)) }
            }
            // Deleted here or elsewhere: nothing left to show.
            entry == null -> Text(
                stringResource(R.string.orbit_vault_entry_gone),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 16.dp),
            )
            locked -> VaultLockedView(lock.loading) { check.unlock(entry.vaultTab()) }
            else -> {
                Column(
                    Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    EntryIcon(entry, 64.dp, 28.dp)
                    Spacer(Modifier.height(4.dp))
                    Text(entry.site, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center)
                    Text(
                        stringResource(
                            R.string.orbit_vault_saved_on,
                            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(entry.savedAt)),
                        ) + if (entry.source == OrbitVault.SOURCE_USER) " · " + stringResource(R.string.orbit_vault_source_user) else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)) {
                    Column {
                        val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        if (entry.isLogin() || entry.kind == OrbitVault.PASSKEY ||
                            entry.kind == OrbitVault.TOTP && entry.username.isNotBlank()) {
                            VaultField(
                                label = stringResource(if (entry.kind == OrbitVault.TOTP) R.string.orbit_totp_account else R.string.orbit_vault_username),
                                value = entry.username.ifBlank { "—" },
                                onCopy = entry.username.takeIf { it.isNotBlank() }?.let { { copy(it) } },
                                copyLabel = stringResource(if (entry.kind == OrbitVault.TOTP) R.string.orbit_totp_copy_account
                                    else R.string.orbit_vault_copy_username),
                            )
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                        }
                        if (entry.kind == OrbitVault.TOTP) {
                            val clock = rememberTotpClock()
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(stringResource(R.string.orbit_totp_current), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    TotpCode(entry, clock, large = false)
                                }
                                IconButton(onClick = { copyTotpCode(context, entry) }) {
                                    Icon(orbitIcon("copy"), contentDescription = stringResource(R.string.orbit_totp_copy),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                        }
                        if (entry.kind == OrbitVault.OAUTH) {
                            VaultField(label = stringResource(R.string.orbit_oauth_login),
                                value = stringResource(R.string.orbit_oauth_protected))
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                            VaultField(
                                label = stringResource(R.string.orbit_oauth_expires),
                                value = entry.oauth?.expiresAt?.takeIf { it > 0 }?.let {
                                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
                                } ?: stringResource(R.string.orbit_oauth_expiry_unknown),
                            )
                        } else if (entry.kind == OrbitVault.PASSKEY) {
                            // The private key never shows and is never copied; it only signs.
                            VaultField(label = stringResource(R.string.orbit_vault_passkey),
                                value = stringResource(R.string.orbit_vault_passkey_value))
                        } else {
                            VaultField(
                                label = stringResource(when (entry.kind) {
                                    OrbitVault.LOGIN -> R.string.orbit_vault_password
                                    OrbitVault.TOTP -> R.string.orbit_totp_key
                                    else -> R.string.orbit_vault_api_key
                                }),
                                value = if (revealed) entry.secret else "••••••••",
                                monospace = revealed,
                                // A two-step key is copied marked sensitive, and Orbit's browser will not read it back.
                                onCopy = if (entry.kind == OrbitVault.TOTP) ({ copyTotpKey(context, entry) }) else ({ copy(entry.secret) }),
                                copyLabel = stringResource(if (entry.isLogin()) R.string.orbit_vault_copy_password
                                    else if (entry.kind == OrbitVault.TOTP) R.string.orbit_totp_copy_key else R.string.orbit_vault_copy_key),
                                reveal = revealed,
                                onToggleReveal = { revealed = !revealed },
                            )
                        }
                        // What the user wrote beside it; it may hold recovery codes, so it is covered like a password.
                        if (entry.note.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                            SensitiveCopies {
                                VaultField(
                                    label = stringResource(R.string.orbit_vault_note),
                                    value = if (noteShown) entry.note else "••••••••",
                                    onCopy = {
                                        copySensitive(context, entry.note)
                                        Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                                    },
                                    copyLabel = stringResource(R.string.orbit_vault_note_copy),
                                    reveal = noteShown,
                                    revealLabel = stringResource(if (noteShown) R.string.orbit_vault_note_hide else R.string.orbit_vault_note_show),
                                    onToggleReveal = { noteShown = !noteShown },
                                )
                            }
                        }
                        if (entry.kind != OrbitVault.LOGIN && entry.kind != OrbitVault.TOTP && entry.apiHosts.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                            VaultField(
                                label = stringResource(R.string.orbit_vault_hosts_label),
                                value = entry.apiHosts.joinToString("\n"),
                            )
                        }
                        if (entry.envName.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                            VaultField(
                                label = stringResource(R.string.orbit_vault_env_label),
                                value = "$" + entry.envName,
                                monospace = true,
                            )
                        }
                        // Only keys allowed in the terminal can be loaded by a hook; one already on can always be turned off.
                        if (entry.envName.isNotEmpty() || entry.hookAlways) {
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                            var saving by remember(entry.id) { mutableStateOf(false) }
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                    .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(stringResource(R.string.orbit_vault_hook_always), style = MaterialTheme.typography.bodyLarge)
                                    Text(stringResource(R.string.orbit_vault_hook_always_desc), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                androidx.compose.material3.Switch(
                                    checked = entry.hookAlways,
                                    enabled = !saving && !deleting,
                                    onCheckedChange = { on ->
                                        saving = true
                                        scope.launch {
                                            try {
                                                OrbitVault.setHookAlways(context, orbit.id, entry.id, on)
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                Toast.makeText(context, resources.getString(R.string.orbit_vault_hook_always_failed),
                                                    Toast.LENGTH_SHORT).show()
                                            }
                                            saving = false
                                            reload++
                                        }
                                    },
                                )
                            }
                        }
                        // The user's own login, two-step key or passkey: Orbit uses it only once they turn this on.
                        if (OrbitVault.needsConsent(entry)) {
                            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                            val lockNeeded = stringResource(R.string.orbit_vault_orbit_allowed_lock_needed)
                            // One switch for the whole row, so TalkBack reads its name with its state.
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                    .toggleable(value = entry.orbitAllowed, enabled = !allowing && !deleting, role = Role.Switch) { on ->
                                        when {
                                            !on -> setAllowed(false)
                                            com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context) ->
                                                allowCheck(allowCheckTitle)
                                            // Without a screen lock nothing proves it is the user; it stays off.
                                            else -> Toast.makeText(context, lockNeeded, Toast.LENGTH_LONG).show()
                                        }
                                    }
                                    .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(stringResource(R.string.orbit_vault_orbit_allowed, orbit.name),
                                        style = MaterialTheme.typography.bodyLarge)
                                    Text(stringResource(when {
                                        entry.kind == OrbitVault.TOTP -> R.string.orbit_vault_orbit_allowed_desc_totp
                                        entry.kind == OrbitVault.PASSKEY -> R.string.orbit_vault_orbit_allowed_desc_passkey
                                        entry.appPackage.isNotEmpty() -> R.string.orbit_vault_orbit_allowed_desc_app
                                        else -> R.string.orbit_vault_orbit_allowed_desc
                                    }, orbit.name),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                androidx.compose.material3.Switch(
                                    checked = entry.orbitAllowed,
                                    enabled = !allowing && !deleting,
                                    onCheckedChange = null,
                                )
                            }
                            // A yes for one sign-in from an approval card, until it is used or runs out.
                            val once = remember(entry, grants) { com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants.openOnce(entry) }
                            if (!entry.orbitAllowed && once > 0) {
                                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = divider)
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                        .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(allowedOnceText(once), style = MaterialTheme.typography.bodyLarge)
                                        Text(if (once > 1) stringResource(R.string.orbit_vault_allowed_several_desc, once)
                                            else stringResource(R.string.orbit_vault_allowed_once_desc, orbit.name),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    androidx.compose.material3.TextButton(onClick = {
                                        com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants.forget(orbit.id, entry.id)
                                    }) {
                                        Text(stringResource(if (once > 1) R.string.orbit_vault_allowed_several_revoke
                                            else R.string.orbit_vault_allowed_once_revoke))
                                    }
                                }
                            }
                        }
                    }
                }
                Text(
                    when (entry.kind) {
                        OrbitVault.TOTP -> stringResource(R.string.orbit_totp_entry_note, orbit.name)
                        OrbitVault.LOGIN -> stringResource(when {
                            entry.appPackage.isEmpty() -> R.string.orbit_vault_login_note
                            entry.appSigners.isEmpty() -> R.string.orbit_vault_login_note_app_unsigned
                            else -> R.string.orbit_vault_login_note_app
                        })
                        OrbitVault.PASSKEY -> stringResource(R.string.orbit_vault_passkey_note, orbit.name)
                        else -> stringResource(R.string.orbit_vault_readonly_note, orbit.name)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 24.dp),
                )
                // Orbit does the change: the prompt waits in the main chat's input box, and once sent
                // Orbit shows the update card (or reconnects an OAuth login).
                val draft = stringResource(
                    if (entry.kind == OrbitVault.OAUTH) R.string.orbit_credential_reconnect_draft
                    else R.string.orbit_credential_edit_draft,
                    entry.site, entry.id,
                )
                // A two-step key or a login is edited right here; anything else is changed by Orbit with a card.
                // A passkey cannot be edited.
                if (entry.kind != OrbitVault.PASSKEY) Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(50))
                        .clickable(enabled = !deleting, role = Role.Button) {
                            when (entry.kind) {
                                OrbitVault.TOTP -> editingTotp = true
                                OrbitVault.LOGIN -> {
                                    revealed = false
                                    editingLogin = true
                                }
                                else -> onDraft(draft)
                            }
                        },
                ) {
                    Text(
                        stringResource(R.string.orbit_vault_edit),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 15.dp),
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                        .clickable(enabled = !deleting, role = Role.Button) { confirming = true },
                ) {
                    Text(
                        stringResource(R.string.delete),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 15.dp),
                    )
                }
            }
        }
    }

    if (editingTotp && !locked && entry != null && entry.kind == OrbitVault.TOTP) {
        OrbitTotpEditSheet(orbit, entry, onClose = { editingTotp = false })
    }
    if (editingLogin && !locked && entry != null && entry.isLogin()) {
        OrbitLoginSheet(orbit, entry, onClose = { editingLogin = false; reload++ })
    }
    // Locked, the sheet hides; a delete already started still finishes.
    if (confirming && entry != null && !locked) {
        TaskConfirmSheet(
            icon = "trash-2",
            title = stringResource(R.string.orbit_vault_delete_title),
            message = if (entry.kind == OrbitVault.TOTP) stringResource(R.string.orbit_totp_delete_confirm, totpLabel(entry))
                else if (entry.kind == OrbitVault.PASSKEY) stringResource(if (entry.passkey?.unlocksData == true)
                    R.string.orbit_vault_passkey_delete_confirm_data else R.string.orbit_vault_passkey_delete_confirm, entry.site)
                else stringResource(R.string.orbit_vault_delete_confirm, entry.site),
            confirmText = stringResource(R.string.delete),
            dismissText = stringResource(R.string.cancel),
            destructive = true,
            onDismiss = { if (!deleting) confirming = false },
            onConfirm = {
                if (deleting) return@TaskConfirmSheet
                deleting = true
                scope.launch {
                    val ok = try {
                        OrbitVault.delete(context, orbit.id, entry.id)
                        true
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                    deleting = false
                    confirming = false
                    if (ok) onBack()
                    else Toast.makeText(context, resources.getString(R.string.orbit_vault_delete_failed), Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

@Composable
private fun VaultField(
    label: String,
    value: String,
    monospace: Boolean = false,
    onCopy: (() -> Unit)? = null,
    copyLabel: String? = null,
    reveal: Boolean? = null,
    revealLabel: String? = null,
    onToggleReveal: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer {
                Text(
                    value,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = if (monospace) FontFamily.Monospace else null,
                )
            }
        }
        if (onToggleReveal != null && reveal != null) {
            IconButton(onClick = onToggleReveal) {
                Icon(
                    orbitIcon(if (reveal) "eye-off" else "eye"),
                    contentDescription = revealLabel ?: stringResource(if (reveal) R.string.orbit_vault_hide else R.string.orbit_vault_show),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (onCopy != null) {
            IconButton(onClick = onCopy) {
                Icon(orbitIcon("copy"), contentDescription = copyLabel ?: stringResource(R.string.orbit_vault_copy),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
