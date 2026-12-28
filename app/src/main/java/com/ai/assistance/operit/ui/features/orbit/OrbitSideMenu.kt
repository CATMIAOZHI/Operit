package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.data.preferences.OrbitSideChat
import com.ai.assistance.operit.data.preferences.canAddSideChat
import com.ai.assistance.operit.data.preferences.openSideChats
import com.ai.assistance.operit.features.orbit.OrbitCompanion
import com.ai.assistance.operit.ui.features.chat.components.TranscriptJumpHost
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Orbit's own side menu, like Muse's: it slides in from the left when the round menu button is
 * tapped (never by a swipe), with the Orbit's name, a button back to Operit, the main chat, the
 * side chats, and settings, search and "new side chat" at the bottom. Long press a side chat to
 * rename, pin, archive or delete it; the archive button by "Side chats" lists the archived ones.
 * The search box opens a full-screen search of everything said in the main chat and side chats.
 * Tapping outside, Back, or a swipe to the left closes it.
 *
 * [docked] is the tablet sidebar, like Muse's: always at the left beside the page, with the tabs
 * listed above the side chats ([selectedTab], [onSelectTab]). Picking something keeps it open;
 * only the page's menu button folds it away ([visible] false), at once and without a dim.
 */
@Composable
internal fun OrbitSideMenu(
    visible: Boolean,
    orbit: OrbitProfile,
    currentChatId: String,
    unread: Set<String>,
    /** The WeChat channel's chat, listed under "Channels" instead of with the side chats; null when not linked. */
    channelChatId: String?,
    /** False until the WeChat link is read: the side chats wait, so the channel never shows among them. */
    channelRead: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    docked: Boolean = false,
    selectedTab: OrbitTab? = null,
    onSelectTab: (OrbitTab) -> Unit = {},
    /** Told when the full-screen search covers the page, so the chat under it counts as unseen. */
    onSearchShown: (Boolean) -> Unit = {},
    /** True while something modal (the tablet settings card) is over the sidebar: it is not read out then. */
    blocked: Boolean = false,
    /** The pinned shortcuts' keys ([OrbitShortcut.key]), in their order. */
    shortcuts: List<String> = emptyList(),
    onShortcut: (OrbitShortcut) -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var renaming by remember { mutableStateOf<OrbitSideChat?>(null) }
    var deleting by remember { mutableStateOf<OrbitSideChat?>(null) }
    // A side chat linked to WeChat cannot be deleted; this explains why instead.
    var weixinLinked by remember { mutableStateOf<OrbitSideChat?>(null) }
    var busy by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var archiveOpen by remember { mutableStateOf(false) }
    var editShortcuts by remember { mutableStateOf(false) }
    val pinned = remember(shortcuts) { shortcuts.mapNotNull(OrbitShortcut::of).take(OrbitSettings.MAX_SIDEBAR_SHORTCUTS) }
    val searchShown = searching && visible
    val latestSearchShown by androidx.compose.runtime.rememberUpdatedState(onSearchShown)
    LaunchedEffect(searchShown) { latestSearchShown(searchShown) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { latestSearchShown(false) } }
    var query by rememberSaveable { mutableStateOf("") }
    // How far the panel was dragged to the left, in pixels (0 or less).
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var panelPx by remember { mutableFloatStateOf(0f) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(visible) {
        // A shortcut editor left open when the menu folded away must not come back with it.
        if (!visible) editShortcuts = false
        // The docked sidebar sits beside the chat; folding it must not take the chat's typing away.
        if (docked) return@LaunchedEffect
        // The chat's text box sits under the menu: drop its focus so typing never goes there.
        focusManager.clearFocus(force = true)
        keyboard?.hide()
        if (visible) dragOffset = 0f
    }

    val sliding by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(if (visible) OrbitMotion.PUSH_MS else OrbitMotion.DISMISS_MS, easing = OrbitMotion.Easing),
        label = "orbitSideMenu",
    )
    // The sidebar moves with the page beside it, which changes width at once, so it does not slide.
    val progress = if (docked) (if (visible) 1f else 0f) else sliding
    // Search and the archive list start fresh only once the panel is fully gone, so nothing moves
    // while it slides out.
    val gone = progress == 0f
    LaunchedEffect(gone) {
        if (gone) {
            query = ""
            searching = false
            archiveOpen = false
        }
    }
    // The back swipe slides the panel away under the finger, like a drag; let go early and it returns.
    // The search page and the archive list take back first while they are open.
    PredictiveBackHandler(enabled = !docked && visible && !searching && !archiveOpen) { events ->
        try {
            events.collect { event -> dragOffset = -panelPx * event.progress }
            val rest = (OrbitMotion.DISMISS_MS * (1f + dragOffset / panelPx.coerceAtLeast(1f))).toInt().coerceAtLeast(90)
            animate(dragOffset, -panelPx, animationSpec = tween(rest, easing = OrbitMotion.Easing)) { value, _ ->
                dragOffset = value
            }
            onDismiss()
        } catch (e: kotlinx.coroutines.CancellationException) {
            scope.launch {
                animate(dragOffset, 0f, animationSpec = tween(220, easing = OrbitMotion.Easing)) { value, _ ->
                    dragOffset = value
                }
            }
            throw e
        }
    }

    // The overlay menu closes once something is picked; the sidebar stays, but its search page and
    // archive list close so what was picked shows.
    fun closeMenu() {
        if (!docked) onDismiss() else {
            searching = false
            archiveOpen = false
        }
    }

    fun open(chatId: String) {
        onSelect(chatId)
        closeMenu()
    }

    fun act(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: com.ai.assistance.operit.features.orbit.OrbitWeixin.ChatBoundException) {
                weixinLinked = deleting
                deleting = null
            } catch (e: Exception) {
                Toast.makeText(context, resources.getString(R.string.orbit_chats_failed), Toast.LENGTH_SHORT).show()
            } finally {
                busy = false
            }
        }
    }

    /** Asks to delete [side], or explains why not when WeChat is linked to it. */
    fun askDelete(side: OrbitSideChat) {
        scope.launch {
            val linked = runCatching {
                com.ai.assistance.operit.features.orbit.OrbitWeixin.boundChatId(context, orbit.id)
            }.getOrNull() == side.chatId
            if (linked) weixinLinked = side else deleting = side
        }
    }

    fun newSideChat() {
        when {
            orbit.openSideChats.size >= OrbitSettings.MAX_SIDE_CHATS -> Toast.makeText(
                context, resources.getString(R.string.orbit_chats_limit, OrbitSettings.MAX_SIDE_CHATS), Toast.LENGTH_SHORT,
            ).show()
            !orbit.canAddSideChat -> Toast.makeText(
                context, resources.getString(R.string.orbit_chats_limit_all, OrbitSettings.MAX_ALL_SIDE_CHATS), Toast.LENGTH_SHORT,
            ).show()
            // No title to type: it is named after the first message, like any chat.
            else -> act {
                val id = OrbitCompanion.createSideChat(context, orbit.id, resources.getString(R.string.new_conversation))
                open(id)
            }
        }
    }

    fun setArchived(side: OrbitSideChat, archived: Boolean) {
        if (!archived && orbit.openSideChats.size >= OrbitSettings.MAX_SIDE_CHATS) {
            Toast.makeText(
                context, resources.getString(R.string.orbit_chats_unarchive_limit, OrbitSettings.MAX_SIDE_CHATS), Toast.LENGTH_SHORT,
            ).show()
            return
        }
        // An archived chat leaves the menu, so the screen goes back to the main chat first.
        if (archived && currentChatId == side.chatId) onSelect(orbit.chatId)
        act { OrbitCompanion.setSideChatArchived(context, orbit.id, side.chatId, archived) }
    }

    // The menu's rows and its archive list, the same in the overlay and the sidebar.
    val panelContent: @Composable () -> Unit = {
        // Followed only while the menu is there to show it.
        val runtimes = remember(context) { com.ai.assistance.operit.api.chat.ChatRuntimeHolder.getInstance(context.applicationContext) }
        val running by remember(runtimes) { runtimes.streamingChatIds }.collectAsState(runtimes.streamingChatIdsNow())
        // Under the archive list or the search page, the menu is not read out.
        Box(Modifier.fillMaxSize().then(if (archiveOpen || searching) Modifier.clearAndSetSemantics { } else Modifier)) {
            MenuContent(
                orbit = orbit, currentChatId = currentChatId, unread = unread, busy = busy,
                // No circle keeps turning under the page that covers the menu.
                running = if (archiveOpen || searching) emptySet() else running,
                channelChatId = channelChatId,
                channelRead = channelRead,
                selectedTab = if (docked) selectedTab else null,
                onSelectTab = onSelectTab,
                onOpen = ::open,
                onRename = { renaming = it },
                onTogglePin = { side -> act { OrbitCompanion.setSideChatPinned(context, orbit.id, side.chatId, !side.pinned) } },
                onArchive = { setArchived(it, true) },
                onDelete = ::askDelete,
                onNew = ::newSideChat,
                onSearch = { searching = true },
                onOpenArchive = { archiveOpen = true },
                onOpenSettings = {
                    closeMenu()
                    onOpenSettings()
                },
                shortcuts = pinned,
                onShortcut = { shortcut ->
                    // Under the tablet's settings card the grid can still take a key press.
                    if (!blocked) {
                        closeMenu()
                        onShortcut(shortcut)
                    }
                },
                onEditShortcuts = { if (!blocked) editShortcuts = true },
            )
        }
        // The archived side chats slide in over the menu, inside the panel.
        OrbitCoverPage(visible = archiveOpen && visible, onDismiss = { archiveOpen = false }) {
            ArchivePage(
                sides = if (!channelRead) emptyList()
                    else orbit.sideChats.filter { it.archived && it.chatId != channelChatId }.sortedByDescending { it.createdAt },
                currentChatId = currentChatId, unread = unread, running = running,
                onBack = { archiveOpen = false },
                onOpen = ::open,
                onUnarchive = { setArchived(it, false) },
                onDelete = ::askDelete,
            )
        }
    }

    if (docked && progress > 0f) {
        val menuTitle = stringResource(R.string.menu)
        // A card at the left, inside the system bars, like Muse's sidebar; the page sits beside it.
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(28.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            modifier = Modifier.width(ORBIT_SIDEBAR_WIDTH).fillMaxHeight()
                .then(if (searching || blocked) Modifier.clearAndSetSemantics { } else Modifier)
                .statusBarsPadding().navigationBarsPadding()
                .padding(start = 12.dp, top = 8.dp, bottom = 12.dp)
                .semantics { paneTitle = menuTitle; isTraversalGroup = true },
        ) {
            Box(Modifier.fillMaxSize()) { panelContent() }
        }
    } else if (progress > 0f) {
        // Under the full-screen search, neither the menu nor its close scrim is read out or reachable.
        BoxWithConstraints(Modifier.fillMaxSize().then(if (searching) Modifier.clearAndSetSemantics { } else Modifier)) {
            val panelWidth = min(maxWidth * 0.84f, 380.dp)
            val panelWidthPx = with(LocalDensity.current) { panelWidth.toPx() }
            SideEffect { panelPx = panelWidthPx }
            Box(
                Modifier.fillMaxSize()
                    // Read while drawing, so a drag or back swipe fades it without recomposing.
                    .drawBehind {
                        val shown = (1f + dragOffset / panelWidthPx).coerceIn(0f, 1f)
                        drawRect(Color.Black.copy(alpha = 0.28f * progress * shown))
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = stringResource(R.string.close),
                        onClick = onDismiss,
                    )
            )
            val menuTitle = stringResource(R.string.menu)
            Surface(
                // A step apart from the page, so it still reads as a panel in dark mode.
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                shadowElevation = 8.dp,
                modifier = Modifier.width(panelWidth).fillMaxHeight()
                    .semantics { paneTitle = menuTitle; isTraversalGroup = true }
                    .graphicsLayer { translationX = -size.width * (1f - progress) + dragOffset }
                    .draggable(
                        state = rememberDraggableState { delta -> dragOffset = (dragOffset + delta).coerceAtMost(0f) },
                        orientation = Orientation.Horizontal,
                        // The archive list goes back on its own; a drag there must not close the whole menu.
                        enabled = !archiveOpen && !searching,
                        onDragStopped = {
                            if (dragOffset < -panelWidthPx * 0.25f) {
                                onDismiss()
                            } else {
                                animate(dragOffset, 0f, animationSpec = tween(220, easing = OrbitMotion.Easing)) { value, _ ->
                                    dragOffset = value
                                }
                            }
                        },
                    ),
            ) {
                panelContent()
            }
        }
    }
    // The search covers the whole screen and fades in where the menu is, like Muse's.
    OrbitCoverPage(visible = searching && visible, onDismiss = { searching = false }, fade = true) {
        OrbitSearchPage(
            orbit = orbit, active = searching && visible, query = query, onQueryChange = { query = it },
            onOpenHit = { hit ->
                TranscriptJumpHost.requestMessage(hit.chatId, hit.timestamp)
                open(hit.chatId)
            },
            onOpenSettings = {
                closeMenu()
                onOpenSettings()
            },
            onClose = { searching = false },
        )
    }

    if (editShortcuts && visible) {
        val keys = pinned.map { it.key }
        OrbitFavoritesSheet(
            links = remember { OrbitShortcut.entries.map { OrbitSettingsLink(it.key, it.label, it.icon, onClick = {}) } },
            favorites = keys,
            onChange = { picked ->
                scope.launch {
                    com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).setSidebarShortcuts(picked)
                }
            },
            onDismiss = { editShortcuts = false },
            title = R.string.orbit_shortcuts_sheet_title,
            hint = R.string.orbit_shortcuts_sheet_hint,
            max = OrbitSettings.MAX_SIDEBAR_SHORTCUTS,
            defaults = OrbitSettings.DEFAULT_SIDEBAR_SHORTCUTS,
        )
    }

    renaming?.let { side ->
        TitleDialog(
            title = stringResource(R.string.rename), initial = side.title, busy = busy,
            onDismiss = { if (!busy) renaming = null },
            onSave = { text -> act { OrbitCompanion.renameSideChat(context, orbit.id, side.chatId, text); renaming = null } },
        )
    }
    deleting?.let { side ->
        OrbitDialog(
            onDismissRequest = { if (!busy) deleting = null },
            dismissEnabled = !busy,
            title = stringResource(R.string.orbit_chats_delete),
            text = { Text(stringResource(R.string.orbit_chats_delete_confirm, side.title)) },
            confirmButton = {
                OrbitDialogAction(enabled = !busy, destructive = true, onClick = {
                    // Show the main chat first, so the screen never sits on a chat being deleted.
                    if (currentChatId == side.chatId) onSelect(orbit.chatId)
                    act {
                        OrbitCompanion.deleteSideChat(context, orbit.id, side.chatId)
                        deleting = null
                    }
                }) {
                    if (busy) BusyMark()
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = { OrbitDialogAction(enabled = !busy, secondary = true, onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    weixinLinked?.let { side ->
        OrbitDialog(
            onDismissRequest = { weixinLinked = null },
            title = stringResource(R.string.orbit_chats_delete_weixin_title),
            text = { Text(stringResource(R.string.orbit_chats_delete_weixin_text, side.title)) },
            confirmButton = {
                OrbitDialogAction(onClick = {
                    weixinLinked = null
                    closeMenu()
                    onOpenSettings()
                }) { Text(stringResource(R.string.orbit_chats_delete_weixin_settings)) }
            },
            dismissButton = {
                OrbitDialogAction(secondary = true, onClick = { weixinLinked = null }) { Text(stringResource(R.string.orbit_chats_delete_weixin_ok)) }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MenuContent(
    orbit: OrbitProfile,
    currentChatId: String,
    unread: Set<String>,
    /** The chats Orbit is answering or working in right now. */
    running: Set<String>,
    busy: Boolean,
    /** The WeChat channel's chat, shown under "Channels" instead of with the side chats; null when not linked. */
    channelChatId: String?,
    channelRead: Boolean,
    /** On the tablet sidebar: the tab showing, with every tab listed above the side chats. */
    selectedTab: OrbitTab?,
    onSelectTab: (OrbitTab) -> Unit,
    onOpen: (String) -> Unit,
    onRename: (OrbitSideChat) -> Unit,
    onTogglePin: (OrbitSideChat) -> Unit,
    onArchive: (OrbitSideChat) -> Unit,
    onDelete: (OrbitSideChat) -> Unit,
    onNew: () -> Unit,
    onSearch: () -> Unit,
    onOpenArchive: () -> Unit,
    onOpenSettings: () -> Unit,
    shortcuts: List<OrbitShortcut>,
    onShortcut: (OrbitShortcut) -> Unit,
    onEditShortcuts: () -> Unit,
) {
    // Pinned side chats first, the newest pin on top; then the rest, newest first.
    val sides = remember(orbit.sideChats, channelChatId, channelRead) {
        if (!channelRead) emptyList() else orbit.openSideChats.filter { it.chatId != channelChatId }.sortedWith(
            compareByDescending<OrbitSideChat> { it.pinnedAt }.thenByDescending { it.createdAt },
        )
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp)) {
        // The tablet sidebar's rows are denser, like Muse's.
        val sidebar = selectedTab != null
        // As tall as Muse's row with its round "Invite" button, so the list starts where it did.
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp, start = 4.dp).heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                orbit.name.ifBlank { stringResource(R.string.nav_orbit) },
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(if (sidebar) 8.dp else 12.dp))
        // A chat counts as shown only while the chat tab is.
        val onChat = selectedTab == null || selectedTab == OrbitTab.CHAT
        // "Channels": apps Orbit is talked to from, like Muse's WhatsApp. Read here, answered there.
        val channelRows: @Composable () -> Unit = {
            if (channelChatId != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        stringResource(R.string.orbit_channels_section),
                        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 4.dp)
                            .semantics { heading() },
                    )
                    ChatRow(
                        icon = "message-circle", title = stringResource(R.string.orbit_weixin),
                        selected = onChat && currentChatId == channelChatId, unread = channelChatId in unread,
                        running = channelChatId in running,
                        compact = sidebar,
                        onClick = { onOpen(channelChatId) },
                        leading = { OrbitWeixinMark(20.dp) },
                    )
                    androidx.compose.material3.HorizontalDivider(
                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    )
                }
            }
        }
        // [tabs] of them; the main chat comes first under the title, the pinned tools right after it.
        val tabRows: @Composable (tabs: List<OrbitTab>) -> Unit = { tabs ->
            // "Tabs": the main chat and the other pages, like the top of Muse's sidebar.
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (OrbitTab.CHAT in tabs) Text(
                    stringResource(R.string.orbit_sidebar_tabs),
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                )
                tabs.forEach { tab ->
                    ChatRow(
                        icon = tab.icon,
                        title = stringResource(if (tab == OrbitTab.CHAT) R.string.orbit_chats_main else tab.label),
                        selected = selectedTab == tab && (tab != OrbitTab.CHAT || currentChatId == orbit.chatId),
                        unread = tab == OrbitTab.CHAT && orbit.chatId in unread,
                        running = tab == OrbitTab.CHAT && orbit.chatId in running,
                        compact = true,
                        onClick = { onSelectTab(tab) },
                    )
                }
                if (OrbitTab.CHAT !in tabs) androidx.compose.material3.HorizontalDivider(
                    Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
            }
        }
        // "Side chats", with the archive button on the right, like Muse's.
        val sideHeader: @Composable () -> Unit = {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.orbit_chats_side_section),
                        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    val archiveLabel = stringResource(R.string.orbit_chats_archived_open)
                    Box(
                        Modifier.size(40.dp).clip(CircleShape)
                            // Until the WeChat link is read, an archived channel could pass for a side chat.
                            .clickable(enabled = channelRead, role = Role.Button, onClickLabel = archiveLabel, onClick = onOpenArchive)
                            .semantics { contentDescription = archiveLabel },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(orbitIcon("archive"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (sides.isNotEmpty()) {
                    Text(
                        stringResource(R.string.orbit_chats_long_press), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
            }
        }
        val sideRows: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
            items(sides, key = { it.chatId }) { side ->
                var menu by remember(side.chatId) { mutableStateOf(false) }
                Box(Modifier.animateItem(fadeInSpec = tween(220), placementSpec = tween(320, easing = OrbitMotion.Easing), fadeOutSpec = tween(180))) {
                    ChatRow(
                        icon = "message-circle", title = side.title, selected = onChat && currentChatId == side.chatId,
                        unread = side.chatId in unread, pinned = side.pinned, highlighted = menu,
                        running = side.chatId in running,
                        compact = sidebar,
                        onClick = { onOpen(side.chatId) }, onLongClick = { menu = true },
                        longClickLabel = stringResource(R.string.orbit_library_more_actions),
                    )
                    SideChatActions(
                        expanded = menu, createdAt = side.createdAt, onDismiss = { menu = false },
                        actions = listOf(
                            MenuAction("pencil", stringResource(R.string.rename)) { onRename(side) },
                            if (side.pinned) MenuAction("pin-off", stringResource(R.string.orbit_chats_unpin)) { onTogglePin(side) }
                            else MenuAction("pin", stringResource(R.string.orbit_chats_pin)) { onTogglePin(side) },
                            MenuAction("archive", stringResource(R.string.orbit_chats_archive)) { onArchive(side) },
                            MenuAction("trash-2", stringResource(R.string.delete), danger = true) { onDelete(side) },
                        ),
                    )
                }
            }
        }
        if (selectedTab == null) {
            // Everything above the bottom row scrolls together, so a short screen still shows it all.
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                item(key = "main") {
                    ChatRow(
                        icon = "house", title = stringResource(R.string.orbit_chats_main),
                        selected = currentChatId == orbit.chatId, unread = orbit.chatId in unread,
                        running = orbit.chatId in running,
                        onClick = { onOpen(orbit.chatId) },
                    )
                }
                // The pinned tools sit right under the main chat.
                item(key = "shortcuts") { ShortcutGrid(shortcuts, onShortcut, onEditShortcuts) }
                item(key = "channels") { channelRows() }
                item(key = "side-header") { sideHeader() }
                if (sides.isEmpty() && channelRead) {
                    item(key = "side-empty") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 16.dp)) { EmptySideChats(onNew = onNew, enabled = !busy) }
                    }
                } else sideRows()
            }
        } else {
            // On the sidebar the tabs scroll with the side chats, so a short window still shows them all.
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                item(key = "tab-main") { tabRows(listOf(OrbitTab.CHAT)) }
                item(key = "shortcuts") { ShortcutGrid(shortcuts, onShortcut, onEditShortcuts) }
                item(key = "tabs") { tabRows(OrbitTab.entries - OrbitTab.CHAT) }
                item(key = "channels") { channelRows() }
                item(key = "side-header") { sideHeader() }
                if (sides.isEmpty() && channelRead) {
                    item(key = "side-empty") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 16.dp)) { EmptySideChats(onNew = onNew, enabled = !busy) }
                    }
                } else sideRows()
            }
        }
        // Settings, search and new side chat, like the bottom of Muse's menu.
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OrbitMenuRoundAction("settings", stringResource(R.string.settings), onOpenSettings)
            val searchLabel = stringResource(R.string.orbit_chats_search_label)
            // Looks like the search box; tapping it opens the full-screen search.
            Row(
                Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                    .clickable(role = Role.Button, onClickLabel = searchLabel, onClick = onSearch)
                    .semantics { contentDescription = searchLabel }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(orbitIcon("search"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.search), style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            OrbitMenuRoundAction("square-pen", stringResource(R.string.orbit_chats_new), onNew, enabled = !busy)
        }
    }
}

/** The archived side chats, newest first. Long press one to bring it back or delete it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArchivePage(
    sides: List<OrbitSideChat>,
    currentChatId: String,
    unread: Set<String>,
    running: Set<String>,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onUnarchive: (OrbitSideChat) -> Unit,
    onDelete: (OrbitSideChat) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)
            .statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.back), onBack)
            Spacer(Modifier.width(12.dp))
            Text(
                stringResource(R.string.orbit_chats_archived_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (sides.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(orbitIcon("archive"), null, Modifier.size(32.dp))
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.orbit_chats_archived_empty), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.orbit_chats_archived_empty_hint), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(sides, key = { it.chatId }) { side ->
                    var menu by remember(side.chatId) { mutableStateOf(false) }
                    Box(Modifier.animateItem(fadeInSpec = tween(220), placementSpec = tween(320, easing = OrbitMotion.Easing), fadeOutSpec = tween(180))) {
                        ChatRow(
                            icon = "message-circle", title = side.title, selected = currentChatId == side.chatId,
                            unread = side.chatId in unread, highlighted = menu,
                            running = side.chatId in running,
                            onClick = { onOpen(side.chatId) }, onLongClick = { menu = true },
                            longClickLabel = stringResource(R.string.orbit_library_more_actions),
                        )
                        SideChatActions(
                            expanded = menu, createdAt = side.createdAt, onDismiss = { menu = false },
                            actions = listOf(
                                MenuAction("archive-restore", stringResource(R.string.orbit_chats_unarchive)) { onUnarchive(side) },
                                MenuAction("trash-2", stringResource(R.string.delete), danger = true) { onDelete(side) },
                            ),
                        )
                    }
                }
            }
        }
    }
}

private class MenuAction(val icon: String, val label: String, val danger: Boolean = false, val onClick: () -> Unit)

/** The long-press menu of a side chat: when it was started, then the actions. */
@Composable
private fun SideChatActions(expanded: Boolean, createdAt: Long, actions: List<MenuAction>, onDismiss: () -> Unit) {
    OrbitDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        offset = DpOffset(8.dp, 6.dp),
    ) {
        val started = remember(createdAt) {
            val locale = Locale.getDefault()
            SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, "yMMMdjmm"), locale)
                .format(Date(createdAt))
        }
        Text(
            started, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 4.dp),
        )
        actions.forEach { action ->
            val tint = if (action.danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            DropdownMenuItem(
                text = { Text(action.label, style = MaterialTheme.typography.titleMedium, color = tint) },
                leadingIcon = { Icon(orbitIcon(action.icon), null, Modifier.size(24.dp), tint = tint) },
                onClick = {
                    onDismiss()
                    action.onClick()
                },
                contentPadding = PaddingValues(horizontal = 24.dp),
                modifier = Modifier.heightIn(min = 52.dp).widthIn(min = 210.dp),
            )
        }
    }
}

@Composable
private fun EmptySideChats(onNew: () -> Unit, enabled: Boolean) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(orbitIcon("messages-square"), null, Modifier.size(32.dp))
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onNew, enabled = enabled) {
            Text(stringResource(R.string.orbit_chats_empty_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        }
        Text(
            stringResource(R.string.orbit_chats_empty_hint), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
    }
}

/** A tool that can be pinned at the top of Orbit's menu; [key] is what the settings store. */
internal enum class OrbitShortcut(val key: String, val icon: String, val label: Int) {
    VAULT("vault", "key-round", R.string.orbit_shortcut_vault),
    TOTP("totp", "shield-check", R.string.orbit_shortcut_totp),
    PROXY("proxy", "globe-lock", R.string.orbit_shortcut_proxy),
    TASKS("tasks", "list-todo", R.string.orbit_shortcut_tasks),
    AGENTS("agents", "bot", R.string.orbit_agents_title),
    FILES("files", "folder", R.string.orbit_shortcut_files),
    MEMORY("memory", "library", R.string.orbit_shortcut_memory),
    USAGE("usage", "chart-column", R.string.orbit_shortcut_usage),
    APPROVALS("approvals", "clipboard-check", R.string.orbit_shortcut_approvals),
    MODULES("modules", "puzzle", R.string.orbit_shortcut_modules),
    BACKUP("backup", "database-backup", R.string.orbit_shortcut_backup),
    MIJIA("mijia", "house-plug", R.string.orbit_shortcut_mijia),
    MAIL("mail", "mail", R.string.orbit_shortcut_mail),
    BROWSER("browser", "globe", R.string.orbit_profile_tab_browser);

    companion object {
        fun of(key: String): OrbitShortcut? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The pinned tools, four to a row under a "Shortcuts" title with its edit button. With none pinned
 * only the title and a line saying how to pin one show.
 */
@Composable
private fun ShortcutGrid(shortcuts: List<OrbitShortcut>, onOpen: (OrbitShortcut) -> Unit, onEdit: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.orbit_shortcuts_section),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            val editLabel = stringResource(R.string.orbit_shortcuts_edit_label)
            Box(
                Modifier.size(40.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = editLabel, onClick = onEdit)
                    .semantics { contentDescription = editLabel },
                contentAlignment = Alignment.Center,
            ) {
                Icon(orbitIcon("pencil"), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (shortcuts.isEmpty()) {
            Text(
                stringResource(R.string.orbit_shortcuts_empty), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
            )
        } else {
            shortcuts.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { shortcut ->
                        val label = stringResource(shortcut.label)
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                                .clickable(role = Role.Button, onClick = { onOpen(shortcut) })
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                Modifier.size(40.dp).clip(RoundedCornerShape(14.dp))
                                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(orbitIcon(shortcut.icon), null, Modifier.size(20.dp))
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 2.dp))
                        }
                    }
                    // Short rows keep the same column widths.
                    repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        androidx.compose.material3.HorizontalDivider(
            Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
    }
}

/** A round button at the bottom of the menu and the search page. */
@Composable
internal fun OrbitMenuRoundAction(icon: String, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
        modifier = Modifier.size(48.dp).graphicsLayer { alpha = if (enabled) 1f else 0.4f },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(orbitIcon(icon), contentDescription = label, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun BusyMark() {
    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
    Spacer(Modifier.width(8.dp))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(
    icon: String,
    title: String,
    selected: Boolean,
    unread: Boolean,
    /** A turn of the chat is going on. */
    running: Boolean = false,
    pinned: Boolean = false,
    highlighted: Boolean = false,
    /** The tablet sidebar's denser rows, like Muse's. */
    compact: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    /** Drawn instead of [icon]: an app's own mark, say. */
    leading: (@Composable () -> Unit)? = null,
) {
    val unreadLabel = stringResource(R.string.orbit_chats_unread)
    val runningLabel = stringResource(R.string.orbit_chats_running)
    val pinnedLabel = stringResource(R.string.orbit_chats_pinned)
    Row(
        Modifier.fillMaxWidth().heightIn(min = if (compact) 40.dp else 48.dp).clip(RoundedCornerShape(50))
            .background(if (selected || highlighted) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f) else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = longClickLabel)
            .semantics { this.selected = selected }
            .padding(horizontal = 14.dp, vertical = if (compact) 4.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) leading() else Icon(orbitIcon(icon), null, Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        if (pinned) {
            Icon(
                orbitIcon("pin"), null,
                Modifier.padding(start = 8.dp).size(16.dp).semantics { contentDescription = pinnedLabel },
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (unread) {
            Box(
                Modifier.padding(start = 8.dp).size(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary)
                    .semantics { contentDescription = unreadLabel },
            )
        }
        if (running) {
            CircularProgressIndicator(
                Modifier.padding(start = 8.dp).size(16.dp).semantics { contentDescription = runningLabel },
                strokeWidth = 2.dp,
            )
        }
    }
}

@Composable
private fun TitleDialog(title: String, initial: String, busy: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    OrbitDialog(
        onDismissRequest = onDismiss,
        dismissEnabled = !busy,
        title = title,
        text = {
            OutlinedTextField(
                text, { if (it.length <= OrbitSettings.MAX_SIDE_CHAT_TITLE) text = it }, singleLine = true, enabled = !busy,
                label = { Text(stringResource(R.string.orbit_chats_title_label)) },
                placeholder = { Text(stringResource(R.string.orbit_chats_title_hint)) },
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            OrbitDialogAction(enabled = text.isNotBlank() && !busy, onClick = { onSave(text.trim()) }) {
                if (busy) BusyMark()
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { OrbitDialogAction(enabled = !busy, secondary = true, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
