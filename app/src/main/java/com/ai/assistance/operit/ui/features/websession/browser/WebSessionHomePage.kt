package com.ai.assistance.operit.ui.features.websession.browser

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSettings
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserSettingsStore
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserShortcut
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.WebSessionHistoryEntry
import com.ai.assistance.operit.ui.features.orbit.orbitIcon

private const val FREQUENT_COUNT = 8
private const val CONTINUE_COUNT = 4

/** A site on the new tab page; [pinned] ones the user put there. */
private data class HomeSite(val url: String, val title: String, val pinned: Boolean)

/** The user's own sites first, then the ones visited most. */
private fun homeSites(history: List<WebSessionHistoryEntry>, settings: BrowserSettings): List<HomeSite> {
    val pinned = settings.shortcuts.map { HomeSite(it.url, it.title, pinned = true) }
    val shown = pinned.mapTo(HashSet()) { siteHost(it.url) }
    val frequent = history.filterNot { isBlankPage(it.url) }.groupBy { siteHost(it.url) }
        .filterKeys { it !in shown && it !in settings.hiddenSites }
        .entries.sortedByDescending { it.value.size }
        .take(FREQUENT_COUNT)
        // The newest visit's page: the one the user would go back to.
        .map { (_, visits) -> HomeSite(visits.first().url, visits.first().title, pinned = false) }
    return pinned + frequent
}

/** Puts [url] on the new tab page, replacing the same address there. */
internal fun BrowserSettings.withShortcut(url: String, title: String): BrowserSettings =
    copy(
        shortcuts = shortcuts.filterNot { it.url == url } + BrowserShortcut(url, title.trim().ifEmpty { siteHost(url) }),
        hiddenSites = hiddenSites - siteHost(url),
    )

/**
 * The new tab page: a search box, the user's sites and the pages looked at last. Private tabs say
 * what stays private instead, and show nothing of the user's browsing.
 */
@Composable
internal fun WebSessionHomePage(
    history: List<WebSessionHistoryEntry>,
    settings: BrowserSettings,
    incognito: Boolean,
    canGoIncognito: Boolean,
    onSearch: () -> Unit,
    onMinimize: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onIncognito: () -> Unit,
    onLeaveIncognito: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onAddShortcut: () -> Unit,
    scroll: ScrollState,
    sitesScroll: LazyListState,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    // Covers the blank page: taps here never reach it.
    Box(
        modifier.fillMaxSize().background(colors.background)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {}),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(onClick = onMinimize) {
                    Icon(orbitIcon("minus"), stringResource(R.string.web_session_minimize), Modifier.size(24.dp))
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(orbitIcon("settings"), stringResource(R.string.web_session_settings), Modifier.size(24.dp))
                }
            }
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(
                    Modifier.padding(top = 20.dp, bottom = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        orbitIcon(if (incognito) "venetian-mask" else "orbit"),
                        contentDescription = null,
                        tint = if (incognito) colors.onBackground else colors.primary,
                        modifier = Modifier.size(52.dp),
                    )
                    Text(
                        stringResource(if (incognito) R.string.web_session_incognito else R.string.web_session_home_name),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                Surface(
                    onClick = onSearch,
                    shape = RoundedCornerShape(28.dp),
                    color = colors.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Row(
                        Modifier.padding(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(orbitIcon("search"), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
                        Text(
                            stringResource(R.string.web_session_search_or_url),
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (incognito) {
                    HomePill("log-out", stringResource(R.string.web_session_incognito_leave), onLeaveIncognito, Modifier.fillMaxWidth())
                    HomeCard {
                        Column(Modifier.padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                stringResource(R.string.web_session_incognito_note_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                stringResource(R.string.web_session_incognito_note),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        HomePill("star", stringResource(R.string.web_session_bookmarks), onOpenBookmarks, Modifier.weight(1f))
                        if (canGoIncognito) {
                            HomePill("venetian-mask", stringResource(R.string.web_session_incognito), onIncognito, Modifier.weight(1f))
                        } else {
                            HomePill("history", stringResource(R.string.web_session_history), onOpenHistory, Modifier.weight(1f))
                        }
                    }
                    SitesCard(history, settings, sitesScroll, onOpenUrl, onAddShortcut)
                    ContinueCard(history, onOpenUrl, onOpenHistory)
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun SitesCard(
    history: List<WebSessionHistoryEntry>,
    settings: BrowserSettings,
    scroll: LazyListState,
    onOpenUrl: (String) -> Unit,
    onAddShortcut: () -> Unit,
) {
    val context = LocalContext.current
    val sites = remember(history, settings.shortcuts, settings.hiddenSites) { homeSites(history, settings) }
    var editing by remember { mutableStateOf(false) }
    if (sites.isEmpty()) editing = false
    HomeCard {
        if (editing) {
            Row(
                Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.web_session_home_edit_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { editing = false }) { Text(stringResource(R.string.web_session_home_edit_done)) }
            }
        }
        LazyRow(Modifier.fillMaxWidth(), state = scroll, contentPadding = PaddingValues(horizontal = 8.dp)) {
            items(sites, key = { "${it.pinned}-${it.url}" }) { site ->
                HomeSiteTile(
                    site = site,
                    editing = editing,
                    onOpen = { onOpenUrl(site.url) },
                    onEdit = { editing = true },
                    onRemove = {
                        BrowserSettingsStore.update(context) { current ->
                            if (site.pinned) {
                                // Its visits may count as frequent: it was taken off, so it stays off.
                                current.copy(
                                    shortcuts = current.shortcuts.filterNot { it.url == site.url },
                                    hiddenSites = current.hiddenSites + siteHost(site.url),
                                )
                            } else {
                                current.copy(hiddenSites = current.hiddenSites + siteHost(site.url))
                            }
                        }
                    },
                )
            }
            // No key: it is all there is until the history loads, and the row would stay at it.
            item {
                HomeTile(stringResource(R.string.web_session_home_add), Modifier.clickable(role = Role.Button, onClick = onAddShortcut)) {
                    Box(
                        Modifier.size(52.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            orbitIcon("plus"),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeSiteTile(site: HomeSite, editing: Boolean, onOpen: () -> Unit, onEdit: () -> Unit, onRemove: () -> Unit) {
    val name = site.title.ifBlank { siteHost(site.url) }
    val editLabel = stringResource(R.string.web_session_home_edit)
    val removeLabel = stringResource(R.string.web_session_home_remove, name)
    HomeTile(
        name,
        if (editing) {
            Modifier.clickable(onClickLabel = removeLabel, role = Role.Button, onClick = onRemove)
        } else {
            Modifier.combinedClickable(role = Role.Button, onLongClickLabel = editLabel, onLongClick = onEdit, onClick = onOpen)
        },
    ) {
        SiteIcon(site.url, size = 52.dp)
        if (editing) {
            Box(
                Modifier.align(Alignment.TopEnd).size(22.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error),
                contentAlignment = Alignment.Center,
            ) {
                Icon(orbitIcon("x"), contentDescription = null, tint = MaterialTheme.colorScheme.onError, modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
private fun HomeTile(label: String, modifier: Modifier, picture: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    Column(
        Modifier.width(80.dp).clip(RoundedCornerShape(16.dp)).then(modifier).padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(60.dp), contentAlignment = Alignment.Center, content = picture)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ContinueCard(history: List<WebSessionHistoryEntry>, onOpenUrl: (String) -> Unit, onOpenHistory: () -> Unit) {
    val pages = remember(history) {
        history.asSequence().filterNot { isBlankPage(it.url) }.distinctBy { it.url }.take(CONTINUE_COUNT).toList()
    }
    if (pages.isEmpty()) return
    HomeCard {
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.web_session_home_continue),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            TextButton(onClick = onOpenHistory) { Text(stringResource(R.string.web_session_home_all)) }
        }
        pages.forEach { page ->
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpenUrl(page.url) }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SiteIcon(page.url, size = 36.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        page.title.ifBlank { siteHost(page.url) },
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        siteHost(page.url),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 12.dp), content = content)
    }
}

@Composable
private fun HomePill(icon: String, label: String, onClick: () -> Unit, modifier: Modifier) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(orbitIcon(icon), contentDescription = null, modifier = Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Adds a site to the new tab page; [url] and [title] are the page the user came from, if any. */
@Composable
internal fun WebSessionShortcutSheet(url: String, title: String, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var address by rememberSaveable { mutableStateOf(url.takeUnless(::isBlankPage).orEmpty()) }
    var name by rememberSaveable { mutableStateOf(if (isBlankPage(url)) "" else title) }
    val target = address.trim().takeIf { it.isNotEmpty() && navigationTargetIsAddress(it) }
        ?.let(::normalizeNavigationUrl)
        ?.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
    val save = {
        if (target != null) {
            BrowserSettingsStore.update(context) { it.withShortcut(target, name) }
            onDone()
        }
    }
    // On its side with the keyboard up, the phone has little height left: the form scrolls.
    WebSessionSheetScaffold(
        title = stringResource(R.string.web_session_home_add),
        modifier = modifier.verticalScroll(rememberScrollState()),
    ) {
        OutlinedTextField(
            value = address,
            onValueChange = { address = it },
            label = { Text(stringResource(R.string.web_session_home_add_url)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(stringResource(R.string.web_session_home_add_name)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = save, enabled = target != null, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.web_session_home_add_save))
        }
    }
}
