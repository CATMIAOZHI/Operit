package com.ai.assistance.operit.ui.features.websession.browser

import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserAdBlock
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserClearRequest
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserDarkPages
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserOwnActions
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSearchEngine
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSettings
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSettingsStore
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSiteAnswer
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSiteData
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.DefaultBrowser
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionBrowserSheetRoute
import com.ai.assistance.operit.ui.features.orbit.OrbitCircleButton
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val RESET_CONFIRM_MS = 3_000L
/** The engine may still be starting; past this it is not going to answer. */
private const val SITES_TIMEOUT_MS = 10_000L

private fun BrowserSearchEngine.nameRes(): Int =
    when (this) {
        BrowserSearchEngine.BING -> R.string.web_session_engine_bing
        BrowserSearchEngine.GOOGLE -> R.string.web_session_engine_google
        BrowserSearchEngine.BAIDU -> R.string.web_session_engine_baidu
        BrowserSearchEngine.SOGOU -> R.string.web_session_engine_sogou
        BrowserSearchEngine.DUCKDUCKGO -> R.string.web_session_engine_duckduckgo
        BrowserSearchEngine.CUSTOM -> R.string.web_session_engine_custom
    }

/** The browser's settings. Each change is kept at once and reaches the open tabs. */
@Composable
internal fun WebSessionSettingsPage(
    settings: BrowserSettings,
    own: BrowserOwnActions,
    incognito: Boolean,
    isDesktopMode: Boolean,
    onToggleDesktopMode: () -> Unit,
    /** A page shows, so the developer tools have something to look into. */
    hasPage: Boolean,
    onOpen: (WebSessionBrowserSheetRoute) -> Unit,
    onOpenDevTools: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val change: ((BrowserSettings) -> BrowserSettings) -> Unit = { BrowserSettingsStore.update(context, it) }
    SettingsFrame(stringResource(R.string.web_session_settings), onBack, modifier) {
        ScrollingSettings {
            SettingsGroup(null) {
                val isDefault by DefaultBrowser.isDefault.collectAsState()
                val declined by DefaultBrowser.declined.collectAsState()
                LaunchedEffect(Unit) { DefaultBrowser.refresh(context) }
                LinkRow(
                    "compass",
                    stringResource(if (isDefault) R.string.web_session_default_browser_on else R.string.web_session_default_browser),
                    stringResource(
                        when {
                            isDefault -> R.string.web_session_default_browser_on_desc
                            declined -> R.string.web_session_default_browser_pick
                            else -> R.string.web_session_default_browser_desc
                        }
                    ),
                ) { DefaultBrowser.openRequest(context) }
            }
            SettingsGroup(stringResource(R.string.web_session_settings_search_group)) {
                LinkRow("search", stringResource(R.string.web_session_settings_engine), stringResource(settings.searchEngine.nameRes())) {
                    onOpen(WebSessionBrowserSheetRoute.SETTINGS_SEARCH)
                }
            }
            SettingsGroup(stringResource(R.string.web_session_settings_privacy_group)) {
                LinkRow("trash-2", stringResource(R.string.web_session_settings_clear), stringResource(R.string.web_session_settings_clear_desc)) {
                    onOpen(WebSessionBrowserSheetRoute.SETTINGS_CLEAR)
                }
                LinkRow("globe", stringResource(R.string.web_session_settings_sites), stringResource(R.string.web_session_settings_sites_desc)) {
                    onOpen(WebSessionBrowserSheetRoute.SETTINGS_SITES)
                }
                if (own.hasEngine) {
                    val rules by BrowserAdBlock.state.collectAsState()
                    SwitchRow(
                        "shield-check",
                        stringResource(R.string.web_session_settings_ads),
                        stringResource(
                            when {
                                !settings.blockAds -> R.string.web_session_settings_ads_desc
                                rules == BrowserAdBlock.State.READY -> R.string.web_session_settings_ads_ready
                                rules == BrowserAdBlock.State.FAILED -> R.string.web_session_settings_ads_failed
                                else -> R.string.web_session_settings_ads_loading
                            }
                        ),
                        settings.blockAds,
                    ) { on ->
                        change { it.copy(blockAds = on) }
                        if (on) BrowserAdBlock.ensure(context, retry = true)
                    }
                    SwitchRow(
                        "volume-x",
                        stringResource(R.string.web_session_settings_autoplay),
                        stringResource(R.string.web_session_settings_autoplay_desc),
                        settings.blockAutoplay,
                    ) { on -> change { it.copy(blockAutoplay = on) } }
                }
            }
            SettingsGroup(stringResource(R.string.web_session_settings_look_group)) {
                if (own.hasEngine) DarkRow(settings.darkPages) { dark -> change { it.copy(darkPages = dark) } }
                ZoomRow(settings.zoomPercent) { zoom -> change { it.copy(zoomPercent = zoom) } }
                SwitchRow(
                    "monitor",
                    stringResource(R.string.web_session_desktop_site),
                    stringResource(R.string.web_session_desktop_site_desc),
                    isDesktopMode,
                ) { onToggleDesktopMode() }
            }
            SettingsGroup(stringResource(R.string.web_session_settings_more_group)) {
                SwitchRow(
                    "braces",
                    stringResource(R.string.web_session_settings_javascript),
                    stringResource(R.string.web_session_settings_javascript_desc),
                    settings.javaScript,
                ) { on -> change { it.copy(javaScript = on) } }
                if (own.hasEngine) {
                    LinkRow(
                        "puzzle",
                        stringResource(R.string.web_session_extensions),
                        stringResource(
                            if (incognito) R.string.web_session_extensions_incognito else R.string.web_session_extensions_desc
                        ),
                    ) { onOpen(WebSessionBrowserSheetRoute.SETTINGS_EXTENSIONS) }
                }
                LinkRow(
                    "file-code",
                    stringResource(R.string.web_session_settings_scripts),
                    stringResource(
                        if (incognito) R.string.web_session_settings_scripts_incognito else R.string.web_session_settings_scripts_desc
                    ),
                ) { onOpen(WebSessionBrowserSheetRoute.SETTINGS_SCRIPTS) }
                LinkRow(
                    "code-xml",
                    stringResource(R.string.web_session_dev_tools),
                    stringResource(if (hasPage) R.string.web_session_dev_tools_desc else R.string.web_session_dev_tools_later_desc),
                    onClick = onOpenDevTools,
                )
                ResetRow {
                    // The sites on the new tab page are the user's own list, not a setting.
                    change { BrowserSettings(shortcuts = it.shortcuts, hiddenSites = it.hiddenSites) }
                    if (isDesktopMode) onToggleDesktopMode()
                }
                if (own.hasEngine && own.engineVersion.isNotBlank()) {
                    SettingsRow("info", stringResource(R.string.web_session_settings_engine_version), "Chromium ${own.engineVersion}")
                }
            }
            Text(
                stringResource(
                    if (own.hasEngine) R.string.web_session_settings_scope_extensions_note else R.string.web_session_settings_scope_note
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 18.dp),
            )
        }
    }
}

/** Where words typed in the address bar are searched. */
@Composable
internal fun WebSessionSearchEnginePage(settings: BrowserSettings, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // Picked but without a usable address yet: the last engine keeps working until there is one.
    var custom by rememberSaveable { mutableStateOf(settings.searchEngine == BrowserSearchEngine.CUSTOM) }
    var address by rememberSaveable { mutableStateOf(settings.customSearch) }
    val selected = if (custom) BrowserSearchEngine.CUSTOM else settings.searchEngine
    SettingsFrame(stringResource(R.string.web_session_settings_engine), onBack, modifier) {
        ScrollingSettings {
            SettingsGroup(null, Modifier.selectableGroup()) {
                BrowserSearchEngine.entries.forEach { engine ->
                    SettingsRow(
                        icon = null,
                        title = stringResource(engine.nameRes()),
                        modifier = Modifier.selectable(selected = selected == engine, role = Role.RadioButton) {
                            custom = engine == BrowserSearchEngine.CUSTOM
                            if (!custom || BrowserSettings.isSearchAddress(address)) {
                                BrowserSettingsStore.update(context) { it.copy(searchEngine = engine) }
                            }
                        },
                        trailing = { RadioButton(selected = selected == engine, onClick = null) },
                    )
                }
            }
            if (custom) {
                val valid = BrowserSettings.isSearchAddress(address)
                OutlinedTextField(
                    value = address,
                    onValueChange = { text ->
                        address = text
                        if (BrowserSettings.isSearchAddress(text)) {
                            BrowserSettingsStore.update(context) {
                                it.copy(searchEngine = BrowserSearchEngine.CUSTOM, customSearch = text.trim())
                            }
                        }
                    },
                    label = { Text(stringResource(R.string.web_session_engine_custom_address)) },
                    supportingText = { Text(stringResource(R.string.web_session_engine_custom_hint)) },
                    isError = address.isNotBlank() && !valid,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** [content] as a page of the settings: going back returns to them. */
@Composable
internal fun WebSessionSettingsDetail(title: String, onBack: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    SettingsFrame(title, onBack, modifier) {
        ScrollingSettings { content() }
    }
}

private enum class ClearStep { PICK, WORKING, DONE, FAILED }

/** From the private window: these pages are about the other tabs. */
@Composable
private fun RegularDataNote() {
    Text(
        stringResource(R.string.web_session_settings_regular_note),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 18.dp),
    )
}

@Composable
internal fun WebSessionClearDataPage(own: BrowserOwnActions, incognito: Boolean, onBack: () -> Unit, modifier: Modifier = Modifier) {
    // From the private window nothing is picked beforehand: it is not these tabs' data.
    var history by rememberSaveable { mutableStateOf(!incognito) }
    var cache by rememberSaveable { mutableStateOf(!incognito) }
    // These sign the user out or ask them again, so they are picked on purpose.
    var siteData by rememberSaveable { mutableStateOf(false) }
    var permissions by rememberSaveable { mutableStateOf(false) }
    var step by remember { mutableStateOf(ClearStep.PICK) }
    val working = step == ClearStep.WORKING
    val pick: (() -> Unit) -> Unit = { set ->
        if (!working) {
            set()
            step = ClearStep.PICK
        }
    }
    SettingsFrame(stringResource(R.string.web_session_settings_clear), onBack, modifier) {
        ScrollingSettings {
            if (incognito) RegularDataNote()
            SettingsGroup(null) {
                CheckRow(stringResource(R.string.web_session_history), stringResource(R.string.web_session_clear_history_desc), history) {
                    pick { history = it }
                }
                CheckRow(stringResource(R.string.web_session_clear_cache), stringResource(R.string.web_session_clear_cache_desc), cache) {
                    pick { cache = it }
                }
                CheckRow(
                    stringResource(R.string.web_session_clear_site_data),
                    stringResource(
                        if (own.orbitUsesLogins) R.string.web_session_clear_site_data_orbit_desc else R.string.web_session_clear_site_data_desc
                    ),
                    siteData,
                ) {
                    pick { siteData = it }
                }
                CheckRow(stringResource(R.string.web_session_clear_permissions), stringResource(R.string.web_session_clear_permissions_desc), permissions) {
                    pick { permissions = it }
                }
            }
            Button(
                onClick = {
                    step = ClearStep.WORKING
                    own.clearData(BrowserClearRequest(history, siteData, cache, permissions)) { ok ->
                        step = if (ok) ClearStep.DONE else ClearStep.FAILED
                    }
                },
                enabled = !working && (history || cache || siteData || permissions),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Text(stringResource(if (working) R.string.web_session_clear_working else R.string.web_session_clear_action))
            }
            if (step == ClearStep.DONE || step == ClearStep.FAILED) {
                val failed = step == ClearStep.FAILED
                Text(
                    stringResource(if (failed) R.string.web_session_clear_failed else R.string.web_session_clear_done),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 18.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

/** What the sites of one host keep, and what the user answered them. */
private class SiteEntry(val host: String, val data: List<BrowserSiteData>, val answers: List<BrowserSiteAnswer>) {
    val bytes = data.sumOf { it.storageBytes }
    val cookies = data.sumOf { it.cookies }
}

@Composable
internal fun WebSessionSitesPage(own: BrowserOwnActions, incognito: Boolean, onBack: () -> Unit, modifier: Modifier = Modifier) {
    // Null while asked for; asked again after each change, with the old list still showing.
    var data by remember { mutableStateOf<List<BrowserSiteData>?>(null) }
    var entries by remember { mutableStateOf<List<SiteEntry>?>(null) }
    var failed by remember { mutableStateOf(false) }
    /** The host whose data could not be deleted. */
    var clearFailed by remember { mutableStateOf<String?>(null) }
    var round by remember { mutableIntStateOf(0) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(round) {
        failed = false
        var answered = false
        val asked = round
        own.listSiteData {
            // Too late: the list was asked for again meanwhile.
            if (asked != round) return@listSiteData
            answered = true
            failed = it == null
            if (it != null) data = it
        }
        delay(SITES_TIMEOUT_MS)
        if (!answered) failed = true
    }
    // There may be hundreds of sites: they are put together off the main thread.
    LaunchedEffect(data, round) {
        val listed = data ?: return@LaunchedEffect
        val answers = own.siteAnswers()
        entries = withContext(Dispatchers.Default) {
            // The engine may name a site without its scheme.
            val byHost = listed.groupBy { siteHost(if ("://" in it.site) it.site else "https://${it.site}") }
            val asked = answers.groupBy { siteHost(it.first) }
            (byHost.keys + asked.keys).map { SiteEntry(it, byHost[it].orEmpty(), asked[it].orEmpty()) }
                .sortedWith(compareByDescending<SiteEntry> { it.bytes }.thenBy { it.host })
        }
    }
    SettingsFrame(stringResource(R.string.web_session_settings_sites), onBack, modifier) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (incognito) item(key = "regular") { RegularDataNote() }
            if (failed) {
                item(key = "failed") {
                    Row(Modifier.fillMaxWidth().padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.web_session_sites_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { round++ }) { Text(stringResource(R.string.web_session_sites_retry)) }
                    }
                }
            } else if (entries == null) {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                    }
                }
            } else if (entries.isNullOrEmpty()) {
                item(key = "note") {
                    Text(
                        stringResource(R.string.web_session_sites_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(18.dp),
                    )
                }
            }
            items(entries.orEmpty(), key = { "site-${it.host}" }) { entry ->
                SiteCard(
                    entry = entry,
                    open = open == entry.host,
                    clearFailed = clearFailed == entry.host,
                    onToggle = { open = if (open == entry.host) null else entry.host },
                    onClear = {
                        clearFailed = null
                        var left = entry.data.size
                        entry.data.forEach { site ->
                            own.clearSiteData(site.site) { worked ->
                                if (!worked) clearFailed = entry.host
                                if (--left == 0) round++
                            }
                        }
                    },
                    onForget = {
                        entry.answers.forEach { (origin, kind, _) -> own.forgetSiteAnswer(origin, kind) }
                        round++
                    },
                )
            }
        }
    }
}

@Composable
private fun SiteCard(
    entry: SiteEntry,
    open: Boolean,
    clearFailed: Boolean,
    onToggle: () -> Unit,
    onClear: () -> Unit,
    onForget: () -> Unit,
) {
    val context = LocalContext.current
    val parts = buildList {
        if (entry.bytes > 0) add(Formatter.formatShortFileSize(context, entry.bytes))
        if (entry.cookies > 0) add(stringResource(R.string.web_session_sites_cookies, entry.cookies.toInt()))
        if (entry.answers.isNotEmpty()) add(stringResource(R.string.web_session_sites_permissions, entry.answers.size))
    }
    SettingsCard {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Letters only: most of these are not places the user chose, so nothing is asked from them.
            SiteAvatar(entry.host, size = 36.dp)
            Column(Modifier.weight(1f)) {
                Text(entry.host, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (parts.isNotEmpty()) RowDetail(parts.joinToString(" · "))
            }
            Icon(
                orbitIcon(if (open) "chevron-up" else "chevron-down"),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        AnimatedVisibility(open) {
            Column(
                Modifier.fillMaxWidth().padding(start = 66.dp, end = 16.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                entry.answers.forEach { (_, kind, allowed) ->
                    Text(
                        stringResource(
                            if (allowed) R.string.web_session_sites_allowed else R.string.web_session_sites_blocked,
                            sitePermissionName(kind),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (entry.answers.isNotEmpty()) {
                    TextButton(onClick = onForget) { Text(stringResource(R.string.web_session_sites_forget)) }
                }
                if (entry.data.isNotEmpty()) {
                    RowDetail(stringResource(R.string.web_session_sites_clear_desc))
                    ClearSiteButton(onClear = onClear)
                    if (clearFailed) {
                        Text(
                            stringResource(R.string.web_session_clear_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
        }
    }
}

/**
 * "Clear data" of one site, which asks before it does. "Cancel" takes the button's place, so a quick
 * second tap never confirms.
 */
@Composable
internal fun ClearSiteButton(working: Boolean = false, onClear: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    val noPadding = PaddingValues(0.dp)
    if (!asking) {
        TextButton(onClick = { asking = true }, enabled = !working, contentPadding = noPadding) {
            Text(
                stringResource(if (working) R.string.web_session_clear_working else R.string.web_session_sites_clear),
                color = MaterialTheme.colorScheme.error,
            )
        }
        return
    }
    Text(
        stringResource(R.string.web_session_sites_clear_confirm),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        TextButton(onClick = { asking = false }, contentPadding = noPadding) { Text(stringResource(R.string.cancel)) }
        TextButton(onClick = { asking = false; onClear() }, contentPadding = noPadding) {
            Text(stringResource(R.string.web_session_clear_action), color = MaterialTheme.colorScheme.error)
        }
    }
}

/** A settings page over the whole window, sliding in from the side. */
@Composable
private fun SettingsFrame(title: String, onBack: () -> Unit, modifier: Modifier, content: @Composable () -> Unit) {
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) { enter.animateTo(1f, tween(220)) }
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = modifier.fillMaxSize()
            .graphicsLayer {
                translationX = size.width * 0.2f * (1f - enter.value)
                alpha = enter.value
            }
            // Taps beside the rows never reach the page underneath.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {}),
    ) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().browserKeyboardPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.web_session_back), onBack)
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
            }
            Box(Modifier.weight(1f).widthIn(max = 640.dp).fillMaxWidth()) { content() }
        }
    }
}

@Composable
private fun ScrollingSettings(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

@Composable
internal fun SettingsGroup(title: String?, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 18.dp).semantics { heading() },
            )
        }
        SettingsCard(content)
    }
}

@Composable
internal fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 4.dp), content = content)
    }
}

@Composable
internal fun RowDetail(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SettingsRow(
    icon: String?,
    title: String,
    detail: String? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) RowIcon(icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) RowDetail(detail)
        }
        trailing?.invoke()
    }
}

@Composable
private fun RowIcon(name: String) {
    Icon(
        orbitIcon(name),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(22.dp),
    )
}

@Composable
internal fun LinkRow(icon: String, title: String, detail: String, enabled: Boolean = true, onClick: () -> Unit) {
    SettingsRow(
        icon, title, detail,
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else 0.38f),
    ) {
        Icon(
            orbitIcon("chevron-right"),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun SwitchRow(icon: String, title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingsRow(icon, title, detail, Modifier.toggleable(checked, role = Role.Switch, onValueChange = onChange)) {
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun CheckRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingsRow(null, title, detail, Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = onChange)) {
        Checkbox(checked = checked, onCheckedChange = null)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DarkRow(dark: BrowserDarkPages, onPick: (BrowserDarkPages) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        SettingsRow("moon", stringResource(R.string.web_session_settings_dark), stringResource(R.string.web_session_settings_dark_desc))
        FlowRow(
            Modifier.padding(start = 56.dp, end = 18.dp).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                BrowserDarkPages.OFF to R.string.web_session_settings_dark_off,
                BrowserDarkPages.ON to R.string.web_session_settings_dark_on,
                BrowserDarkPages.SYSTEM to R.string.web_session_settings_dark_system,
            ).forEach { (choice, label) ->
                FilterChip(selected = dark == choice, onClick = { onPick(choice) }, label = { Text(stringResource(label), maxLines = 1) })
            }
        }
    }
}

@Composable
private fun ZoomRow(zoom: Int, onZoom: (Int) -> Unit) {
    val smaller = BrowserSettings.ZOOMS.lastOrNull { it < zoom }
    val larger = BrowserSettings.ZOOMS.firstOrNull { it > zoom }
    SettingsRow("zoom-in", stringResource(R.string.web_session_settings_zoom)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { smaller?.let(onZoom) }, enabled = smaller != null) {
                Icon(orbitIcon("minus"), stringResource(R.string.web_session_settings_zoom_out), Modifier.size(20.dp))
            }
            Text(
                "$zoom%",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.widthIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite },
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            IconButton(onClick = { larger?.let(onZoom) }, enabled = larger != null) {
                Icon(orbitIcon("plus"), stringResource(R.string.web_session_settings_zoom_in), Modifier.size(20.dp))
            }
        }
    }
}

/** Back to the defaults; the second tap does it. */
@Composable
private fun ResetRow(onReset: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(confirm) {
        if (confirm) {
            delay(RESET_CONFIRM_MS)
            confirm = false
        }
    }
    SettingsRow(
        "rotate-ccw",
        stringResource(if (confirm) R.string.web_session_settings_reset_confirm else R.string.web_session_settings_reset),
        stringResource(R.string.web_session_settings_reset_desc),
        Modifier.clickable(role = Role.Button) {
            if (confirm) onReset()
            confirm = !confirm
        },
    )
}
