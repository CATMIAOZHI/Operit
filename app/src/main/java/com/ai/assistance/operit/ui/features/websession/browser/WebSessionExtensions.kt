package com.ai.assistance.operit.ui.features.websession.browser

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionAbout
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionAccess
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionItem
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionLink
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionNotice
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionPower
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionPreview
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionProblem
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionStore
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionWork
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensions
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserExtensionsState
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserOwnActions
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.extensionOfText
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_ICON_SIDE = 1024
private const val MAX_SITES_SHOWN = 6
private const val EXTENSION_PAGE = "chrome-extension://"

/**
 * What the address bar calls an extension's page; null for any other page. Always said to be an
 * extension, by the name it was installed with: the page's own title could pass for a website.
 */
@Composable
internal fun extensionPageName(url: String): String? {
    if (!url.startsWith(EXTENSION_PAGE, ignoreCase = true)) return null
    val id = url.drop(EXTENSION_PAGE.length).substringBefore('/')
    val state by BrowserExtensions.state.collectAsState()
    return stringResource(R.string.web_session_extensions_page, state.items?.firstOrNull { it.id == id }?.about?.name ?: id)
}

/** The extensions over the page, from the browser's menu or a store's page. */
@Composable
internal fun WebSessionExtensionsSheet(own: BrowserOwnActions, incognito: Boolean, onOpenTab: (String) -> Unit) {
    WebSessionSheetScaffold(title = stringResource(R.string.web_session_extensions)) {
        Column(Modifier.heightIn(max = 600.dp).weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            WebSessionExtensionsContent(own, incognito, onOpenTab)
        }
    }
}

/** What is going on or waits for an answer, the installed extensions, and the ways to add one. */
@Composable
internal fun WebSessionExtensionsContent(own: BrowserOwnActions, incognito: Boolean, onOpenTab: (String) -> Unit) {
    val context = LocalContext.current
    val state by BrowserExtensions.state.collectAsState()
    val profile = own.extensionProfile
    LaunchedEffect(profile) { BrowserExtensions.show(context, profile) }
    // What went well or wrong was read here; the next visit starts without it.
    DisposableEffect(Unit) { onDispose { BrowserExtensions.dismiss() } }
    // What was read for other logins never shows.
    val shown = state.takeIf { it.profile == profile } ?: BrowserExtensionsState(profile = profile)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (incognito) Note(stringResource(R.string.web_session_extensions_incognito))
        ExtensionStatus(shown)
        InstalledExtensions(shown, onOpenTab)
        AddExtension(own, busy = shown.work != null, onOpenTab)
        Note(stringResource(R.string.web_session_extensions_orbit_note))
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 18.dp),
    )
}

/** How the last thing went, and the work under way or the package to say yes to; scrolled into view when it comes. */
@Composable
private fun ExtensionStatus(state: BrowserExtensionsState) {
    val context = LocalContext.current
    val view = remember { BringIntoViewRequester() }
    val work = state.work
    val preview = state.preview
    val problem = state.problem
    // Said once the work is over, together with the list that shows it.
    val notice = state.notice.takeIf { work == null }
    if (work == null && preview == null && problem == null && notice == null) return
    val head = with(LocalDensity.current) { 120.dp.toPx() }
    LaunchedEffect(work, preview, problem, notice) {
        // Its place is known once it was laid out.
        withFrameNanos { }
        // The top: what just came is said there, and a long list of permissions may not fit the screen.
        view.bringIntoView(Rect(0f, 0f, 1f, head))
    }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(view), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (problem != null) {
            ResultCard(problemText(problem), "circle-alert", MaterialTheme.colorScheme.error, LiveRegionMode.Assertive)
        } else if (notice != null) {
            ResultCard(noticeText(notice, state.updates.size), "circle-check", MaterialTheme.colorScheme.primary, LiveRegionMode.Polite)
        }
        if (work != null) {
            SettingsCard { WorkRow(work, state.progress, state.slow, onCancel = BrowserExtensions::cancel) }
        } else if (preview != null) {
            PreviewCard(
                preview = preview,
                installed = state.items?.firstOrNull { it.id == preview.id },
                onConfirm = { BrowserExtensions.confirm(context) },
                onCancel = BrowserExtensions::cancel,
            )
        }
    }
}

/** How something went, until the user puts it away. */
@Composable
private fun ResultCard(text: String, icon: String, color: Color, mode: LiveRegionMode) {
    SettingsCard {
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(orbitIcon(icon), contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).semantics { liveRegion = mode })
            IconButton(onClick = BrowserExtensions::dismiss) {
                Icon(orbitIcon("x"), stringResource(R.string.web_session_extensions_dismiss), Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun noticeText(notice: BrowserExtensionNotice, newer: Int): String =
    when (notice) {
        BrowserExtensionNotice.INSTALLED -> stringResource(R.string.web_session_extensions_notice_installed)
        BrowserExtensionNotice.UPDATED -> stringResource(R.string.web_session_extensions_notice_updated)
        BrowserExtensionNotice.NEWER -> stringResource(R.string.web_session_extensions_notice_newer, newer)
        BrowserExtensionNotice.LATEST -> stringResource(R.string.web_session_extensions_latest)
    }

@Composable
private fun problemText(problem: BrowserExtensionProblem): String =
    stringResource(
        when (problem) {
            BrowserExtensionProblem.NOT_FOUND -> R.string.web_session_extensions_not_found
            BrowserExtensionProblem.DOWNLOAD -> R.string.web_session_extensions_download_failed
            BrowserExtensionProblem.FILES -> R.string.web_session_extensions_files_failed
            BrowserExtensionProblem.NOT_A_PACKAGE -> R.string.web_session_extensions_not_a_package
            BrowserExtensionProblem.BAD_SIGNATURE -> R.string.web_session_extensions_bad_signature
            BrowserExtensionProblem.TOO_LARGE -> R.string.web_session_extensions_too_large
            BrowserExtensionProblem.UNSUPPORTED -> R.string.web_session_extensions_unsupported
            BrowserExtensionProblem.NEEDS_NEWER -> R.string.web_session_extensions_needs_newer
            BrowserExtensionProblem.CONTROLS_NETWORK -> R.string.web_session_extensions_controls_network
            BrowserExtensionProblem.OWN_PAGES -> R.string.web_session_extensions_own_pages
            BrowserExtensionProblem.ENGINE -> R.string.web_session_extensions_engine_failed
        }
    )

@Composable
private fun workText(work: BrowserExtensionWork, slow: Boolean): String =
    stringResource(
        when (work) {
            BrowserExtensionWork.DOWNLOADING -> R.string.web_session_extensions_downloading
            BrowserExtensionWork.READING -> R.string.web_session_extensions_reading
            BrowserExtensionWork.INSTALLING -> if (slow) R.string.web_session_extensions_slow else R.string.web_session_extensions_installing
            BrowserExtensionWork.CHECKING -> R.string.web_session_extensions_checking
        }
    )

@Composable
private fun WorkRow(work: BrowserExtensionWork, progress: Float?, slow: Boolean, onCancel: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 18.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (progress == null) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
        } else {
            CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
        }
        Text(
            workText(work, slow),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        // An installation runs to its end: the engine takes it whole or not at all.
        if (work != BrowserExtensionWork.INSTALLING) TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
    }
}

@Composable
private fun sourceName(store: BrowserExtensionStore?): String =
    stringResource(
        when (store) {
            BrowserExtensionStore.CHROME -> R.string.web_session_extensions_chrome
            BrowserExtensionStore.EDGE -> R.string.web_session_extensions_edge
            null -> R.string.web_session_extensions_from_file
        }
    )

/** What the extension is, where it is from and what it may do, before it is installed. */
@Composable
private fun PreviewCard(
    preview: BrowserExtensionPreview,
    installed: BrowserExtensionItem?,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val about = preview.about
    SettingsCard {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(
                    if (installed == null) R.string.web_session_extensions_install_question else R.string.web_session_extensions_update_question
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                ExtensionIcon(about, 44.dp)
                Column(Modifier.weight(1f)) {
                    Text(about.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val version =
                        if (installed == null || installed.about.version == about.version) about.version
                        else "${installed.about.version} → ${about.version}"
                    RowDetail("$version · ${sourceName(preview.store)}")
                }
            }
            if (preview.store == null) {
                Text(
                    stringResource(R.string.web_session_extensions_unsigned),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            AccessList(about.access)
            Text(
                stringResource(R.string.web_session_extensions_orbit_too),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.cancel))
                }
                Button(onClick = onConfirm, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(
                        stringResource(if (installed == null) R.string.web_session_extensions_install else R.string.web_session_extensions_update)
                    )
                }
            }
        }
    }
}

@Composable
private fun AccessList(access: BrowserExtensionAccess) {
    val lines = buildList {
        if (access.allSites) add(stringResource(R.string.web_session_extensions_access_all))
        if (access.sites.isNotEmpty()) {
            val sites = access.sites.take(MAX_SITES_SHOWN).joinToString(stringResource(R.string.web_session_site_permission_separator))
            add(
                if (access.sites.size > MAX_SITES_SHOWN) {
                    stringResource(R.string.web_session_extensions_access_more_sites, sites, access.sites.size)
                } else {
                    stringResource(R.string.web_session_extensions_access_sites, sites)
                }
            )
        }
        access.powers.forEach { power ->
            add(
                stringResource(
                    when (power) {
                        BrowserExtensionPower.ACTIVE_PAGE -> R.string.web_session_extensions_access_active_page
                        BrowserExtensionPower.BLOCKING -> R.string.web_session_extensions_access_blocking
                        BrowserExtensionPower.SIGN_INS -> R.string.web_session_extensions_access_sign_ins
                        BrowserExtensionPower.HISTORY -> R.string.web_session_extensions_access_history
                        BrowserExtensionPower.BOOKMARKS -> R.string.web_session_extensions_access_bookmarks
                        BrowserExtensionPower.DOWNLOADS -> R.string.web_session_extensions_access_downloads
                        BrowserExtensionPower.CLIPBOARD -> R.string.web_session_extensions_access_clipboard
                        BrowserExtensionPower.CLIPBOARD_WRITE -> R.string.web_session_extensions_access_clipboard_write
                        BrowserExtensionPower.NOTIFICATIONS -> R.string.web_session_extensions_access_notifications
                        BrowserExtensionPower.LOCATION -> R.string.web_session_extensions_access_location
                        BrowserExtensionPower.EXTENSIONS -> R.string.web_session_extensions_access_extensions
                        BrowserExtensionPower.CONTROL -> R.string.web_session_extensions_access_control
                    }
                )
            )
        }
        if (access.others.isNotEmpty()) {
            add(
                stringResource(
                    R.string.web_session_extensions_access_others,
                    access.others.joinToString(stringResource(R.string.web_session_site_permission_separator)),
                )
            )
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(if (lines.isEmpty()) R.string.web_session_extensions_access_none else R.string.web_session_extensions_access),
            style = MaterialTheme.typography.bodyMedium,
        )
        lines.forEach { line ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("·", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun InstalledExtensions(state: BrowserExtensionsState, onOpenTab: (String) -> Unit) {
    val context = LocalContext.current
    val items = state.items
    val updates = state.updates
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsGroup(stringResource(R.string.web_session_extensions_installed)) {
        when {
            items == null && state.listFailed -> SettingsRow(null, stringResource(R.string.web_session_extensions_list_failed)) {
                TextButton(onClick = { BrowserExtensions.show(context, state.profile) }) { Text(stringResource(R.string.web_session_sites_retry)) }
            }
            items == null -> Box(Modifier.fillMaxWidth().padding(18.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp))
            }
            items.isEmpty() -> SettingsRow(
                "puzzle",
                stringResource(R.string.web_session_extensions_none),
                stringResource(R.string.web_session_extensions_none_desc),
            )
            else -> {
                items.forEach { item ->
                    key(item.id) {
                        ExtensionRow(
                            item = item,
                            newer = updates[item.id],
                            work = state.work,
                            open = open == item.id,
                            onToggleOpen = { open = if (open == item.id) null else item.id },
                            onOpenTab = onOpenTab,
                        )
                    }
                }
                if (items.any { it.store != null }) {
                    // A package that waits for the user is answered first.
                    val enabled = state.work == null && state.preview == null
                    SettingsRow(
                        "refresh-cw",
                        stringResource(R.string.web_session_extensions_check),
                        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { BrowserExtensions.checkUpdates(context) }
                            .alpha(if (enabled) 1f else 0.38f),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtensionRow(
    item: BrowserExtensionItem,
    newer: String?,
    work: BrowserExtensionWork?,
    open: Boolean,
    onToggleOpen: () -> Unit,
    onOpenTab: (String) -> Unit,
) {
    val context = LocalContext.current
    val about = item.about
    val busy = work != null
    val shown = stringResource(if (open) R.string.expanded else R.string.collapsed)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggleOpen).semantics { stateDescription = shown }
            .padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ExtensionIcon(about, 36.dp)
        Column(Modifier.weight(1f)) {
            Text(about.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            RowDetail("${about.version} · ${sourceName(item.store)}")
            if (newer != null) {
                Text(
                    stringResource(R.string.web_session_extensions_new_version, newer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Icon(
            orbitIcon(if (open) "chevron-up" else "chevron-down"),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Switch(
            checked = item.enabled,
            onCheckedChange = { BrowserExtensions.setEnabled(context, item.id, it) },
            enabled = work != BrowserExtensionWork.INSTALLING,
            modifier = Modifier.semantics { contentDescription = about.name },
        )
    }
    AnimatedVisibility(open) {
        Column(
            Modifier.fillMaxWidth().padding(start = 68.dp, end = 18.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (about.description.isNotBlank()) RowDetail(about.description)
            AccessList(about.access)
            var asking by remember { mutableStateOf(false) }
            if (asking) {
                Text(
                    stringResource(R.string.web_session_extensions_remove_question),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (asking) {
                    // Takes the place of the first button, so a quick second tap never removes.
                    TextButton(onClick = { asking = false }) { Text(stringResource(R.string.cancel)) }
                    RemoveButton(enabled = !busy) { asking = false; BrowserExtensions.remove(context, item.id) }
                } else {
                    val store = item.store
                    if (newer != null && store != null) {
                        TextButton(onClick = { BrowserExtensions.fetch(context, BrowserExtensionLink(store, item.id)) }, enabled = !busy) {
                            Text(stringResource(R.string.web_session_extensions_update))
                        }
                    }
                    // A switched off extension has no pages.
                    about.popupUrl?.takeIf { item.enabled }?.let { url ->
                        TextButton(onClick = { onOpenTab(url) }) { Text(stringResource(R.string.web_session_extensions_open)) }
                    }
                    about.optionsUrl?.takeIf { item.enabled }?.let { url ->
                        TextButton(onClick = { onOpenTab(url) }) { Text(stringResource(R.string.web_session_settings)) }
                    }
                    RemoveButton(enabled = !busy) { asking = true }
                }
            }
        }
    }
}

@Composable
private fun RemoveButton(enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
        Text(stringResource(R.string.web_session_extensions_remove))
    }
}

@Composable
private fun AddExtension(own: BrowserOwnActions, busy: Boolean, onOpenTab: (String) -> Unit) {
    val context = LocalContext.current
    var address by rememberSaveable { mutableStateOf("") }
    var unknown by rememberSaveable { mutableStateOf(false) }
    val install = {
        val link = extensionOfText(address)
        unknown = link == null
        if (link != null) {
            address = ""
            BrowserExtensions.fetch(context, link)
        }
    }
    SettingsGroup(stringResource(R.string.web_session_extensions_add)) {
        LinkRow("store", stringResource(R.string.web_session_extensions_chrome), stringResource(R.string.web_session_extensions_store_desc)) {
            onOpenTab(BrowserExtensionStore.CHROME.home)
        }
        LinkRow("store", stringResource(R.string.web_session_extensions_edge), stringResource(R.string.web_session_extensions_store_desc)) {
            onOpenTab(BrowserExtensionStore.EDGE.home)
        }
        LinkRow(
            "file-up", stringResource(R.string.web_session_extensions_file), stringResource(R.string.web_session_extensions_file_desc),
            enabled = !busy,
        ) {
            own.pickExtensionFile { path -> BrowserExtensions.open(context, path) }
        }
        val noLink = stringResource(R.string.web_session_extensions_no_link)
        OutlinedTextField(
            value = address,
            onValueChange = { address = it; unknown = false },
            label = { Text(stringResource(R.string.web_session_extensions_link)) },
            isError = unknown,
            supportingText = if (unknown) {
                { Text(noLink, Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
            } else {
                null
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { if (address.isNotBlank() && !busy) install() }),
            trailingIcon = {
                TextButton(onClick = install, enabled = address.isNotBlank() && !busy) {
                    Text(stringResource(R.string.web_session_extensions_install))
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp)
                .semantics { if (unknown) error(noLink) },
        )
    }
}

/** The extension's own icon; its first letter when it has none that can be read. */
@Composable
private fun ExtensionIcon(about: BrowserExtensionAbout, size: Dp) {
    val file = about.icon
    if (file == null) {
        SiteAvatar(about.name, size)
        return
    }
    // Null until read, so the letter does not flash before the icon.
    val read by key(file) {
        produceState<Result<ImageBitmap>?>(null) { value = withContext(Dispatchers.IO) { runCatching { readIcon(file) } } }
    }
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        read?.fold(
            onSuccess = { Image(it, contentDescription = null, modifier = Modifier.size(size).clip(RoundedCornerShape(8.dp))) },
            onFailure = { SiteAvatar(about.name, size) },
        )
    }
}

private fun readIcon(file: File): ImageBitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    require(bounds.outWidth in 1..MAX_ICON_SIDE && bounds.outHeight in 1..MAX_ICON_SIDE) { "no usable icon" }
    return requireNotNull(BitmapFactory.decodeFile(file.path)).asImageBitmap()
}

/** Over the bottom of an extension's page in a store: the store's own button cannot install it here. */
@Composable
internal fun ExtensionInstallBar(
    link: BrowserExtensionLink,
    own: BrowserOwnActions,
    onOpenExtensions: () -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by BrowserExtensions.state.collectAsState()
    val profile = own.extensionProfile
    LaunchedEffect(profile) { BrowserExtensions.show(context, profile) }
    // Waits until it is known whether the extension is installed already.
    if (state.profile != profile || (state.items == null && !state.listFailed)) return
    val installed = state.items?.any { it.id == link.id } == true
    val work = state.work
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 6.dp,
    ) {
        Row(
            Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(orbitIcon("puzzle"), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
            Text(
                when {
                    // The panel says more; the bar stays small over the page.
                    work == BrowserExtensionWork.INSTALLING -> stringResource(R.string.web_session_extensions_bar_installing)
                    work != null -> workText(work, state.slow)
                    installed -> stringResource(R.string.web_session_extensions_bar_installed)
                    else -> stringResource(R.string.web_session_extensions_bar)
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            // While something is under way the panel shows it; a new one starts after.
            val manage = installed || work != null
            FilledTonalButton(
                onClick = {
                    if (!manage && state.preview?.id != link.id) BrowserExtensions.fetch(context, link)
                    onOpenExtensions()
                }
            ) {
                Text(stringResource(if (manage) R.string.web_session_extensions_manage else R.string.web_session_extensions_install))
            }
            IconButton(onClick = onHide) {
                Icon(orbitIcon("x"), stringResource(R.string.web_session_extensions_dismiss), Modifier.size(20.dp))
            }
        }
    }
}
