package com.ai.assistance.operit.ui.features.orbit

import android.Manifest
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitMailAccounts
import com.ai.assistance.operit.features.orbit.OrbitMailBox
import com.ai.assistance.operit.features.orbit.OrbitMailClient
import com.ai.assistance.operit.features.orbit.OrbitMailContent
import com.ai.assistance.operit.features.orbit.OrbitMailFolder
import com.ai.assistance.operit.features.orbit.OrbitMailItem
import com.ai.assistance.operit.features.orbit.OrbitMailOutbox
import com.ai.assistance.operit.features.orbit.OrbitMailRoles
import com.ai.assistance.operit.features.orbit.OrbitMailSettings
import com.ai.assistance.operit.features.orbit.OrbitMailStore
import com.ai.assistance.operit.features.orbit.OrbitMailWatch
import com.ai.assistance.operit.features.orbit.OrbitPostbox
import com.ai.assistance.operit.features.orbit.OrbitNavigation
import com.ai.assistance.operit.features.orbit.OrbitServiceAccounts
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Date
import java.util.UUID

/** Which mail the list shows: a known folder of every mailbox together ([box] null), or one folder of one mailbox. */
internal data class MailView(val box: String? = null, val folder: String = OrbitMailRoles.INBOX, val role: String? = OrbitMailRoles.INBOX) : java.io.Serializable

/** What [view] reads of [boxes], or searches for [query]: a known folder by its role in each, whatever they call it. */
internal fun mailPlaces(view: MailView, boxes: List<OrbitPostbox>, query: String?): List<OrbitMailStore.Place> =
    boxes.filter { view.box == null || it.id == view.box }.map { box ->
        // Gmail and Outlook search the whole mailbox; other servers one folder at a time.
        val role = if (query != null && box.web != null && view.role == OrbitMailRoles.INBOX) OrbitMailRoles.ALL else view.role
        OrbitMailStore.Place(box.id, role ?: view.folder, query, known = role != null)
    }

/** The folders to choose over all [boxes] together: those one of them has, and any that may be there while its [folders] are not known yet. */
internal fun mergedRoles(boxes: List<OrbitPostbox>, folders: (String) -> List<OrbitMailFolder>?): List<String> = OrbitMailRoles.order.filter { role ->
    boxes.any { box -> folders(box.id)?.any { it.role == role } ?: true }
}

/** What each mailbox is called where mail of several stands together: its service, or as much of its address as tells it apart. */
internal fun mailBoxNames(boxes: List<OrbitPostbox>): Map<String, String> {
    val short = boxes.map { box -> if (boxes.count { it.service == box.service } == 1) box.service else box.email.substringBefore('@') }
    return boxes.indices.associate { at ->
        boxes[at].id to if (short.count { it.equals(short[at], ignoreCase = true) } == 1) short[at] else boxes[at].email
    }
}

/** A page over the list. [role]: the known folder a mail was opened from. */
internal data class MailRoute(val kind: Kind, val box: String = "", val id: String = "", val role: String? = null) : java.io.Serializable {
    enum class Kind { READ, WRITE, DRAFTS, SETTINGS }
}

private enum class MailFilter { ALL, UNREAD, FILES }

private const val STALE_MS = 60_000L
private const val LOOK_EVERY_MS = 120_000L

/** A new mail to write from [box], with what a reply or a forwarded mail brings along. */
internal fun mailEntry(box: String, composed: OrbitMailBox.Composed? = null, body: String = "", replaces: String? = null,
    bring: List<OrbitMailOutbox.Bring> = emptyList(), signature: String? = null) = OrbitMailOutbox.Entry(
    id = UUID.randomUUID().toString(), state = OrbitMailOutbox.State.DRAFT, box = box,
    to = composed?.to.orEmpty().joinToString(", "), cc = composed?.cc.orEmpty().joinToString(", "), bcc = composed?.bcc.orEmpty().joinToString(", "),
    subject = composed?.subject.orEmpty(), body = body, quote = composed?.quote, inReplyTo = composed?.inReplyTo,
    references = composed?.references, answerId = composed?.answerId, replaces = replaces, bring = bring,
    signature = signature,
)

/**
 * The user's mail: every connected mailbox (Gmail, Outlook, IMAP) in one list, a mail to read, and one
 * to write. [start] asks for one mail, a draft or just the list, from a notification or a card in the chat;
 * [onStarted] clears it.
 * [onAsk] hands a mail over to Orbit in the chat, with true to have it answered; the page then waits as [OrbitMailBall].
 * [onConnect] opens the connectors page, for one mailbox when it has to be signed in to again.
 */
@Composable
internal fun OrbitMailPage(
    orbit: OrbitProfile,
    start: OrbitNavigation.Mail?,
    onStarted: () -> Unit,
    onConnect: (OrbitPostbox?) -> Unit,
    onAsk: (OrbitPostbox, String, OrbitMailContent, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(orbit.id) { OrbitMailStore.of(context, orbit.id) }
    val outbox = remember(orbit.id) { OrbitMailOutbox.of(context, orbit.id) }
    val webVersion by OrbitMailAccounts.changes.collectAsState()
    val serviceVersion by OrbitServiceAccounts.changes.collectAsState()
    var attempt by remember { mutableIntStateOf(0) }
    var unreadable by remember { mutableStateOf(false) }
    val boxes by produceState(remember(orbit.id) { OrbitMailClient.cachedBoxes(orbit.id) }, orbit.id, webVersion, serviceVersion, attempt) {
        try {
            value = OrbitMailClient.boxes(context, orbit.id)
            unreadable = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unreadable = value == null
        }
    }
    LaunchedEffect(store) {
        store.load()
        runCatching { outbox.resume() }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    }
    var routes by rememberSaveable(orbit.id) { mutableStateOf(emptyList<MailRoute>()) }
    /** The editor of [id] closed: says whether there is a draft of it, and opens it again when it could not be kept. */
    fun left(id: String) {
        scope.launch {
            when (outbox.leave(id)) {
                OrbitMailOutbox.Left.KEPT -> Toast.makeText(context, R.string.orbit_mail_draft_kept, Toast.LENGTH_SHORT).show()
                OrbitMailOutbox.Left.FAILED -> {
                    Toast.makeText(context, R.string.orbit_mail_draft_not_kept, Toast.LENGTH_LONG).show()
                    if (routes.none { it.kind == MailRoute.Kind.WRITE && it.id == id }) routes = routes + MailRoute(MailRoute.Kind.WRITE, id = id)
                }
                OrbitMailOutbox.Left.NOTHING -> Unit
            }
        }
    }
    fun pop() {
        val top = routes.lastOrNull() ?: return
        routes = routes.dropLast(1)
        if (top.kind == MailRoute.Kind.WRITE) left(top.id)
    }
    fun write(entry: OrbitMailOutbox.Entry) {
        // Going on with a mailbox's draft a second time opens what was written the first time.
        val again = entry.replaces?.let { old -> outbox.entries.value?.firstOrNull { it.replaces == old && it.box == entry.box && it.state == OrbitMailOutbox.State.DRAFT } }
        if (again != null) {
            routes = routes + MailRoute(MailRoute.Kind.WRITE, id = again.id)
            return
        }
        outbox.begin(entry)
        routes = routes + MailRoute(MailRoute.Kind.WRITE, id = entry.id)
    }
    val started by rememberUpdatedState(onStarted)
    LaunchedEffect(start) {
        val asked = start ?: return@LaunchedEffect
        // The mail already open stays as it was left, with the list under it.
        if (asked.id != null && routes.lastOrNull()?.let { it.kind == MailRoute.Kind.READ && it.box == asked.box && it.id == asked.id } == true) {
            started()
            return@LaunchedEffect
        }
        // A mail being written is kept as a draft and makes way.
        val written = routes.filter { it.kind == MailRoute.Kind.WRITE && it.id != asked.draft }
        routes = when {
            asked.draft != null -> listOf(MailRoute(MailRoute.Kind.WRITE, id = asked.draft))
            asked.box != null && asked.id != null ->
                listOf(MailRoute(MailRoute.Kind.READ, asked.box, asked.id, OrbitMailRoles.INBOX.takeIf { asked.inInbox }))
            else -> emptyList()
        }
        written.forEach { left(it.id) }
        started()
    }

    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycle.isAtLeast(Lifecycle.State.STARTED) && LocalOrbitPageActive.current
    DisposableEffect(visible, store) {
        OrbitMailWatch.pageInFront = visible
        if (visible) OrbitMailWatch.dismiss(context, orbit.id)
        onDispose {
            OrbitMailWatch.pageInFront = false
            // Nobody can take the last move back any more.
            store.commitMove()
        }
    }
    val failure by store.failure.collectAsState()
    LaunchedEffect(failure) {
        failure?.let {
            Toast.makeText(context, context.getString(R.string.orbit_mail_failed, context.getString(it.action), context.getString(it.reason)), Toast.LENGTH_LONG).show()
            store.consume(it)
        }
    }

    val entries by outbox.entries.collectAsState()
    val known = boxes
    fun openSettings() { routes = routes + MailRoute(MailRoute.Kind.SETTINGS) }
    Surface(color = MaterialTheme.colorScheme.background) { Box(Modifier.fillMaxSize()) {
        OrbitPushHost(
            entries = routes,
            onPop = ::pop,
            base = {
                // Under an open mail the list does not read the mailboxes again.
                val listVisible = visible && LocalOrbitPageActive.current
                if (known.isNullOrEmpty()) Column(Modifier.fillMaxSize().statusBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp), verticalAlignment = Alignment.Top) {
                        OrbitPageHeader(stringResource(R.string.orbit_mail_title), onBack, Modifier.weight(1f))
                        OrbitCircleButton(orbitIcon("settings-2"), stringResource(R.string.orbit_mail_settings), ::openSettings)
                    }
                    when {
                        unreadable -> MailNotice("mail", stringResource(R.string.orbit_connectors_err_other), null,
                            stringResource(R.string.orbit_mail_retry)) { attempt++ }
                        known == null -> OrbitDelayedSpinner()
                        else -> MailNotice("mail", stringResource(R.string.orbit_mail_connect_title), stringResource(R.string.orbit_mail_connect_text),
                            stringResource(R.string.orbit_mail_connect)) { onConnect(null) }
                    }
                } else MailList(orbit, store, known, entries.orEmpty(), listVisible, onBack = onBack, onConnect = onConnect,
                    onOpen = { item, role -> routes = routes + MailRoute(MailRoute.Kind.READ, item.box, item.id, role) },
                    onWrite = ::write, onDrafts = { routes = routes + MailRoute(MailRoute.Kind.DRAFTS) },
                    onSettings = ::openSettings)
            },
        ) { route -> key(route) {
            // Each mail a page of its own: another one opened in its place starts with nothing of the last.
            when (route.kind) {
                MailRoute.Kind.READ -> {
                    val box = known?.firstOrNull { it.id == route.box }
                    if (box != null) OrbitMailReader(orbit, store, box, known, route.id, route.role, onBack = ::pop, onConnect = { onConnect(box) },
                        onWrite = ::write, onAsk = { mail, reply -> onAsk(box, route.id, mail, reply) },
                        onMove = { item, role -> pop(); store.move(known, listOf(item), role) })
                    else Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
                        OrbitPageHeader(stringResource(R.string.orbit_mail_title), ::pop, Modifier.padding(start = 20.dp, end = 16.dp, top = 8.dp))
                        if (known == null) OrbitDelayedSpinner() else MailEmpty(stringResource(R.string.orbit_mail_box_gone))
                    }
                }
                MailRoute.Kind.WRITE -> OrbitMailWriter(outbox, store, known.orEmpty(), route.id,
                    onDrafts = { routes = routes + MailRoute(MailRoute.Kind.DRAFTS) }, onClose = ::pop)
                // One being written under this list is not opened a second time over itself.
                MailRoute.Kind.DRAFTS -> OrbitMailDrafts(entries?.filter { e -> routes.none { it.kind == MailRoute.Kind.WRITE && it.id == e.id } },
                    known.orEmpty(), onBack = ::pop,
                    onOpen = { entry ->
                        scope.launch {
                            // One still waiting is taken back first; once it is going out it cannot be opened.
                            val open = if (entry.state != OrbitMailOutbox.State.WAITING) entry
                                else runCatching { outbox.takeBack(entry.id) }.getOrNull()
                            if (open != null) routes = routes + MailRoute(MailRoute.Kind.WRITE, id = open.id)
                        }
                    },
                    onDelete = { entry -> scope.launch { runCatching { outbox.delete(entry.id) } } })
                MailRoute.Kind.SETTINGS -> OrbitMailSettingsPage(orbit, known.orEmpty(), onConnect = { onConnect(null) }, onBack = ::pop)
            }
        } }
        if (routes.lastOrNull()?.kind != MailRoute.Kind.WRITE) MailPills(store, outbox, entries.orEmpty(),
            Modifier.align(Alignment.BottomCenter), onTakenBack = { routes = routes + MailRoute(MailRoute.Kind.WRITE, id = it) })
    } }
}

/** What just happened and can still be undone, at the bottom over the page: mail moved away, and mail going out. */
@Composable
private fun MailPills(store: OrbitMailStore, outbox: OrbitMailOutbox, entries: List<OrbitMailOutbox.Entry>, modifier: Modifier, onTakenBack: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val move by store.move.collectAsState()
    val sent by outbox.sent.collectAsState()
    val sentBefore = remember(outbox) { intArrayOf(outbox.sent.value) }
    var justSent by remember { mutableStateOf(false) }
    LaunchedEffect(sent) {
        if (sent == sentBefore[0]) return@LaunchedEffect
        sentBefore[0] = sent
        justSent = true
        try { delay(2_500) } finally { justSent = false }
    }
    val waiting = entries.firstOrNull { it.state == OrbitMailOutbox.State.WAITING }
    val sending = entries.any { it.state == OrbitMailOutbox.State.SENDING }
    // Still waiting well after the time to take it back: there is no network.
    var offline by remember(waiting?.id) { mutableStateOf(false) }
    val context = LocalContext.current
    LaunchedEffect(waiting?.id) {
        if (waiting != null) {
            delay((waiting.changedAt + OrbitMailSettings.undoSeconds(context, store.orbitId) * 1_000L + 6_000L - System.currentTimeMillis()).coerceAtLeast(0L))
            offline = true
        }
    }
    val moved = move
    Column(modifier.navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 84.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Pill(when {
            waiting != null -> stringResource(if (offline) R.string.orbit_mail_pill_offline else R.string.orbit_mail_pill_waiting)
            sending -> stringResource(R.string.orbit_mail_pill_sending)
            justSent -> stringResource(R.string.orbit_mail_pill_sent)
            else -> null
        }, stringResource(R.string.orbit_mail_take_back), waiting?.let { mail ->
            { scope.launch { runCatching { outbox.takeBack(mail.id) }.getOrNull()?.let { onTakenBack(it.id) } } }
        })
        Pill(moved?.let {
            pluralStringResource(when (it.role) {
                OrbitMailRoles.TRASH -> R.plurals.orbit_mail_moved_trash
                OrbitMailRoles.ARCHIVE -> R.plurals.orbit_mail_moved_archive
                else -> R.plurals.orbit_mail_moved_inbox
            }, it.items.size, it.items.size)
        }, stringResource(R.string.orbit_mail_undo), if (moved != null) ({ store.undoMove() }) else null)
    }
}

/** [text] while there is any; [label] is a button when there is an [action]. */
@Composable
private fun Pill(text: String?, label: String, action: (() -> Unit)?) {
    // The words stay while the pill leaves.
    var last by remember { mutableStateOf("") }
    if (text != null && last != text) last = text
    AnimatedVisibility(text != null, Modifier.padding(top = 8.dp),
        enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 }) {
        Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 6.dp) {
            Row(Modifier.heightIn(min = 48.dp).padding(start = 20.dp, end = if (action != null) 6.dp else 20.dp).semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically) {
                Text(last, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                action?.let {
                    TextButton(onClick = it) {
                        Text(label, color = MaterialTheme.colorScheme.inverseOnSurface, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MailList(
    orbit: OrbitProfile, store: OrbitMailStore, boxes: List<OrbitPostbox>, entries: List<OrbitMailOutbox.Entry>, visible: Boolean,
    onBack: () -> Unit, onConnect: (OrbitPostbox?) -> Unit, onOpen: (OrbitMailItem, String?) -> Unit,
    onWrite: (OrbitMailOutbox.Entry) -> Unit, onDrafts: () -> Unit, onSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var chosen by rememberSaveable(orbit.id) { mutableStateOf(MailView()) }
    val view = chosen.takeIf { v -> v.box == null || boxes.any { it.id == v.box } } ?: MailView()
    val single = boxes.firstOrNull { it.id == view.box } ?: boxes.singleOrNull()
    var searching by rememberSaveable(orbit.id) { mutableStateOf(false) }
    var typed by rememberSaveable(orbit.id) { mutableStateOf("") }
    var query by rememberSaveable(orbit.id) { mutableStateOf("") }
    LaunchedEffect(typed, searching) {
        if (!searching) { query = ""; return@LaunchedEffect }
        if (typed.trim() == query) return@LaunchedEffect
        delay(600)
        store.forgetSearches()
        query = typed.trim()
    }
    var filter by rememberSaveable(orbit.id) { mutableStateOf(MailFilter.ALL) }
    var folders by rememberSaveable { mutableStateOf(false) }
    var picked by remember(view, query, filter) { mutableStateOf(emptySet<String>()) }
    var refreshing by remember { mutableStateOf(false) }

    val looking = searching && query.isNotEmpty()
    val places = remember(boxes, view, query, searching) {
        if (searching && query.isEmpty()) emptyList() else mailPlaces(view, boxes, query.takeIf { looking })
    }
    val together = view.box == null && boxes.size > 1
    val names = remember(boxes) { mailBoxNames(boxes) }
    val slots by store.slots.collectAsState()
    val shown = places.map { slots[it] }
    // Not every mailbox has every folder: over several, that is no failure of the one without.
    val without = if (!together) emptyList()
        else places.zip(shown).filter { it.second?.problem == R.string.orbit_mail_err_folder }.map { it.first.box }
    val firstLook = shown.any { (it == null || it.checkedAt == 0L) && it?.problem == null }
    val all = remember(shown) { OrbitMailStore.merge(shown.filterNotNull()) }
    val items = remember(all, filter) {
        when (filter) {
            MailFilter.ALL -> all
            MailFilter.UNREAD -> all.filter { it.unread }
            MailFilter.FILES -> all.filter { it.attachments }
        }
    }
    val current by rememberUpdatedState(boxes)
    // Reads what is old while the page is in view, and looks again now and then.
    LaunchedEffect(places, visible, boxes.map { it.id to it.needsSignIn }) {
        if (!visible || places.isEmpty()) return@LaunchedEffect
        while (true) {
            store.load()
            val now = System.currentTimeMillis()
            // A search is read once: again from the top, it would lose how far it got.
            store.refresh(current, places.filter { place ->
                val at = store.slots.value[place]?.checkedAt ?: 0L
                at == 0L || place.query == null && now - at !in 0 until STALE_MS
            }, asked = false)
            delay(LOOK_EVERY_MS)
        }
    }
    // Gmail and Outlook always have a folder with all mail. Of others only their list of folders tells, for the choice above.
    LaunchedEffect(boxes, visible) {
        if (!visible || boxes.size < 2 || boxes.any { it.web != null }) return@LaunchedEffect
        boxes.forEach { box ->
            if (box.needsSignIn || store.heldFolders(box.id) != null) return@forEach
            try {
                store.folders(box)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitMailPage", "Could not read the folders: ${e.javaClass.simpleName}")
            }
        }
    }
    fun refresh() {
        if (refreshing) return
        refreshing = true
        scope.launch { try { store.refresh(boxes, places, asked = true) } finally { refreshing = false } }
    }
    fun leaveSearch() { searching = false; typed = ""; query = ""; store.forgetSearches() }

    val list = rememberLazyListState()
    // To the top for another list; coming back from a mail it stays where it was.
    val listed = "$view $filter $query"
    var stood by rememberSaveable { mutableStateOf(listed) }
    LaunchedEffect(listed) {
        if (stood != listed) list.scrollToItem(0)
        stood = listed
    }
    // Picked mail may leave the list by itself: what is no longer there is not picked any more.
    val chosenItems = remember(items, picked) { if (picked.isEmpty()) emptyList() else items.filter { it.key in picked } }
    val selecting = chosenItems.isNotEmpty()
    LaunchedEffect(chosenItems) { if (chosenItems.size < picked.size) picked = chosenItems.mapTo(HashSet()) { it.key } }
    BackHandler(enabled = searching) { leaveSearch() }
    BackHandler(enabled = selecting) { picked = emptySet() }
    val sentFolder = view.role == OrbitMailRoles.SENT || view.role == OrbitMailRoles.DRAFTS
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp, bottom = 8.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                when {
                    selecting -> SelectionBar(chosenItems, view.role, onClose = { picked = emptySet() },
                        onMark = { read ->
                            chosenItems.groupBy { it.box }.forEach { (box, some) ->
                                boxes.firstOrNull { it.id == box }?.let { store.mark(it, some.map { m -> m.id }, read) }
                            }
                            picked = emptySet()
                        },
                        onMove = { role -> store.move(boxes, chosenItems, role); picked = emptySet() })
                    searching -> {
                        val focus = remember { FocusRequester() }
                        LaunchedEffect(Unit) { if (typed.isEmpty()) runCatching { focus.requestFocus() } }
                        OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.orbit_mail_search_close), ::leaveSearch)
                        Spacer(Modifier.width(10.dp))
                        OrbitSearchField(typed, { typed = it }, stringResource(R.string.orbit_mail_search_hint), Modifier.weight(1f).focusRequester(focus))
                    }
                    else -> {
                        OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.back), onBack)
                        Spacer(Modifier.width(8.dp))
                        ListTitle(view, single, Modifier.weight(1f)) { folders = true }
                        OrbitCircleButton(orbitIcon("search"), stringResource(R.string.orbit_mail_search), { searching = true })
                        Spacer(Modifier.width(8.dp))
                        MoreMenu(refreshing, unread = items.filter { it.unread }, onRefresh = ::refresh,
                            onReadAll = { unread ->
                                unread.groupBy { it.box }.forEach { (box, some) ->
                                    boxes.firstOrNull { it.id == box }?.let { store.mark(it, some.map { m -> m.id }, read = true) }
                                }
                            },
                            onDrafts = onDrafts, onSettings = onSettings)
                    }
                }
            }
            PullToRefreshBox(refreshing, ::refresh, Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = bottom + 96.dp)) {
                    item(key = "filter") {
                        OrbitFilterChips(MailFilter.entries, filter, { filter = it }) {
                            stringResource(when (it) {
                                MailFilter.ALL -> R.string.orbit_mail_filter_all
                                MailFilter.UNREAD -> R.string.orbit_mail_filter_unread
                                MailFilter.FILES -> R.string.orbit_mail_filter_files
                            })
                        }
                    }
                    val unsent = entries.count { it.state == OrbitMailOutbox.State.FAILED || it.state == OrbitMailOutbox.State.UNKNOWN }
                    if (unsent > 0 && !looking) item(key = "unsent") {
                        MailBanner("circle-alert", pluralStringResource(R.plurals.orbit_mail_unsent_banner, unsent, unsent),
                            stringResource(R.string.orbit_mail_look), onDrafts)
                    }
                    if (without.isNotEmpty()) item(key = "without") {
                        Text(stringResource(R.string.orbit_mail_without_folder, without.mapNotNull { names[it] }.joinToString("、")),
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    places.zip(shown).forEach { (place, slot) ->
                        val problem = slot?.problem ?: return@forEach
                        if (place.box in without) return@forEach
                        val box = boxes.firstOrNull { it.id == place.box } ?: return@forEach
                        item(key = "problem-${place.box}") {
                            val signIn = problem == R.string.orbit_mail_err_sign_in
                            MailBanner("circle-alert", (if (boxes.size > 1) box.email + "\n" else "") + stringResource(problem),
                                stringResource(if (signIn) R.string.orbit_mail_sign_in else R.string.orbit_mail_retry)) {
                                if (signIn) onConnect(box) else refresh()
                            }
                        }
                    }
                    if (!looking && view.role == OrbitMailRoles.INBOX && all.isNotEmpty()) item(key = "ask") { ReminderOffer(orbit.id) }
                    items(items, key = { it.key }) { item ->
                        MailRow(item, box = if (together) names[item.box] else null,
                            written = sentFolder, picked = item.key in picked, selecting = selecting, modifier = Modifier.animateItem(),
                            onLongClick = { picked = if (item.key in picked) picked - item.key else picked + item.key }) {
                            if (selecting) picked = if (item.key in picked) picked - item.key else picked + item.key
                            // An inbox search may find mail anywhere; one in another folder stays in it.
                            else onOpen(item, view.role.takeIf { !looking || it != OrbitMailRoles.INBOX })
                        }
                    }
                    // The one whose mail ends first holds the others back; it is read on.
                    val unended = places.zip(shown).filter { it.second?.next != null }
                    fun List<Pair<OrbitMailStore.Place, OrbitMailStore.Slot?>>.nearest() = maxByOrNull { OrbitMailStore.edge(it.second) }
                    // A mailbox where a search found nothing so far holds nobody back: it comes last.
                    val further = unended.filterNot { (place, slot) -> place.query != null && slot?.dry == true && slot.items.isEmpty() }.nearest() ?: unended.nearest()
                    val loading = shown.any { it == null || it.loading }
                    val none = when {
                        looking -> R.string.orbit_mail_found_none
                        filter == MailFilter.UNREAD -> R.string.orbit_mail_none_unread
                        filter == MailFilter.FILES -> R.string.orbit_mail_none_files
                        else -> R.string.orbit_mail_none
                    }
                    when {
                        further != null -> item(key = "more") {
                            val (place, slot) = further
                            val box = boxes.firstOrNull { it.id == place.box }
                            val busy = slot?.loadingMore == true
                            // By itself only while each page brings something to see: a filter may hide page after
                            // page, and a search may find nothing in a whole mailbox.
                            if (filter == MailFilter.ALL && slot?.problem == null && slot?.dry != true && box != null) {
                                if (visible) LaunchedEffect(place, slot?.next) { store.more(box, place) }
                                Busy()
                            } else if (busy) Busy()
                            else Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                if (items.isEmpty()) MailEmpty(stringResource(none))
                                TextButton(onClick = { box?.let { scope.launch { store.more(it, place) } } }) { Text(stringResource(R.string.orbit_mail_older)) }
                            }
                        }
                        items.isEmpty() && places.isNotEmpty() && (firstLook || loading && all.isEmpty()) -> item(key = "loading") { OrbitDelayedSpinner() }
                        items.isEmpty() && places.isNotEmpty() && places.zip(shown).none { (place, slot) -> slot?.problem != null && place.box !in without } -> item(key = "empty") {
                            MailEmpty(stringResource(none))
                        }
                    }
                }
                // Mail of the others still comes in between, or newer mail on top: said where nothing moves for it.
                if (firstLook && items.isNotEmpty()) LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(2.dp))
            }
        }
        if (!selecting && !searching) Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            VaultAddButton(stringResource(R.string.orbit_mail_write), icon = "pen-line") {
                // In one mailbox mail is written from that one; over all of them, from the one the user chose.
                val (from, alias) = OrbitMailSettings.senderIn(context, orbit.id, boxes)?.takeIf { view.box == null || view.box == it.first.id }
                    ?: ((single ?: boxes.firstOrNull { !it.needsSignIn } ?: boxes.first()) to null)
                onWrite(mailEntry(from.id, signature = OrbitMailSettings.signature(context, orbit.id, from.id)).copy(from = alias))
            }
        }
    }

    if (folders) FolderSheet(store, boxes, view, entries.size, onDismiss = { folders = false },
        onPick = { chosen = it; folders = false }, onDrafts = { folders = false; onDrafts() }, onConnect = { folders = false; onConnect(null) })
}

@Composable
private fun Busy() = Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
}

/** The folder shown and whose it is; a tap opens the choice. */
@Composable
private fun ListTitle(view: MailView, single: OrbitPostbox?, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.orbit_mail_choose_folder), onClick = onClick).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f, fill = false)) {
            Text(mailFolderLabel(view.role, view.folder),
                Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(single?.email ?: stringResource(R.string.orbit_mail_all_boxes), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(4.dp))
        Icon(orbitIcon("chevron-down"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MoreMenu(refreshing: Boolean, unread: List<OrbitMailItem>, onRefresh: () -> Unit, onReadAll: (List<OrbitMailItem>) -> Unit,
    onDrafts: () -> Unit, onSettings: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OrbitCircleButton(orbitIcon("ellipsis"), stringResource(R.string.orbit_mail_more), { open = true })
        OrbitDropdownMenu(open, { open = false }) {
            MailMenuItem("refresh-cw", stringResource(R.string.orbit_mail_refresh), enabled = !refreshing) { open = false; onRefresh() }
            MailMenuItem("mail-open", stringResource(R.string.orbit_mail_read_all), enabled = unread.isNotEmpty()) { open = false; onReadAll(unread) }
            MailMenuItem("file-pen-line", stringResource(R.string.orbit_mail_drafts)) { open = false; onDrafts() }
            MailMenuItem("settings-2", stringResource(R.string.orbit_mail_settings)) { open = false; onSettings() }
        }
    }
}

@Composable
internal fun MailMenuItem(icon: String, text: String, enabled: Boolean = true, onClick: () -> Unit) = DropdownMenuItem(
    text = { Text(text) }, onClick = onClick, enabled = enabled, leadingIcon = { Icon(orbitIcon(icon), null, Modifier.size(20.dp)) })

/** In place of the header while mails are picked. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.SelectionBar(items: List<OrbitMailItem>, role: String?, onClose: () -> Unit,
    onMark: (Boolean) -> Unit, onMove: (String) -> Unit) {
    OrbitCircleButton(orbitIcon("x"), stringResource(R.string.orbit_mail_pick_end), onClose)
    Spacer(Modifier.width(12.dp))
    Text(pluralStringResource(R.plurals.orbit_mail_picked, items.size, items.size), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
    val unread = items.any { it.unread }
    OrbitCircleButton(orbitIcon(if (unread) "mail-open" else "mail"),
        stringResource(if (unread) R.string.orbit_mail_mark_read else R.string.orbit_mail_mark_unread), { onMark(unread) })
    if (mailCanArchive(role)) {
        Spacer(Modifier.width(8.dp))
        OrbitCircleButton(orbitIcon("archive"), stringResource(R.string.orbit_mail_archive), { onMove(OrbitMailRoles.ARCHIVE) })
    } else if (mailCanReturn(role)) {
        Spacer(Modifier.width(8.dp))
        OrbitCircleButton(orbitIcon("inbox"), stringResource(R.string.orbit_mail_to_inbox), { onMove(OrbitMailRoles.INBOX) })
    }
    if (role != OrbitMailRoles.TRASH) {
        Spacer(Modifier.width(8.dp))
        OrbitCircleButton(orbitIcon("trash-2"), stringResource(R.string.orbit_mail_trash), { onMove(OrbitMailRoles.TRASH) })
    }
}

/** Mail the user wrote stays where it is; what is archived or thrown away can come back. */
internal fun mailCanArchive(role: String?): Boolean =
    role != OrbitMailRoles.ARCHIVE && role != OrbitMailRoles.TRASH && role != OrbitMailRoles.SPAM && role != OrbitMailRoles.SENT && role != OrbitMailRoles.DRAFTS

internal fun mailCanReturn(role: String?): Boolean =
    role == OrbitMailRoles.ARCHIVE || role == OrbitMailRoles.TRASH || role == OrbitMailRoles.SPAM

/** The first letter of a sender on a color of their own. */
@Composable
internal fun MailMark(name: String, picked: Boolean = false, size: Int = 40) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val hue = remember(name) { (name.lowercase().hashCode() and 0x7fffffff) % 360 }
    val back = if (picked) MaterialTheme.colorScheme.primary else Color.hsl(hue.toFloat(), 0.35f, if (dark) 0.28f else 0.88f)
    val ink = if (picked) MaterialTheme.colorScheme.onPrimary else Color.hsl(hue.toFloat(), 0.45f, if (dark) 0.82f else 0.30f)
    Box(Modifier.size(size.dp).clip(CircleShape).background(back), contentAlignment = Alignment.Center) {
        if (picked) Icon(orbitIcon("check"), null, Modifier.size(20.dp), tint = ink)
        else Text(name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?", color = ink, style = MaterialTheme.typography.titleMedium)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MailRow(item: OrbitMailItem, box: String?, written: Boolean, picked: Boolean, selecting: Boolean, modifier: Modifier,
    onLongClick: () -> Unit, onClick: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val name = remember(item.from, item.to, written) {
        if (written) OrbitMailClient.addresses(item.to).joinToString("、") { it.personal?.trim()?.ifEmpty { null } ?: it.address }.ifEmpty { item.to }
        else OrbitMailClient.nameOf(item.from)
    }
    val state = listOfNotNull(stringResource(R.string.orbit_mail_state_unread).takeIf { item.unread }, stringResource(R.string.orbit_mail_state_picked).takeIf { picked })
        .joinToString("，")
    Row(
        modifier.fillMaxWidth().background(if (picked) colors.primary.copy(alpha = 0.10f) else Color.Transparent)
            .combinedClickable(role = Role.Button, onClickLabel = stringResource(if (selecting) R.string.orbit_mail_pick else R.string.orbit_mail_open),
                onLongClickLabel = stringResource(R.string.orbit_mail_pick), onLongClick = onLongClick, onClick = onClick)
            .semantics { if (state.isNotEmpty()) stateDescription = state }
            .padding(horizontal = 16.dp, vertical = 11.dp),
    ) {
        MailMark(name, picked)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (item.unread) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(colors.primary))
                    Spacer(Modifier.width(6.dp))
                }
                Text(if (written) stringResource(R.string.orbit_mail_to_name, name) else name, Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium, fontWeight = if (item.unread) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.width(8.dp))
                Text(mailTime(context, item.date), style = MaterialTheme.typography.labelMedium,
                    color = if (item.unread) colors.onSurface else colors.onSurfaceVariant, maxLines = 1)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item.subject.ifBlank { stringResource(R.string.orbit_mail_no_subject) }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (item.unread) FontWeight.Medium else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (item.attachments) {
                    Spacer(Modifier.width(6.dp))
                    Icon(orbitIcon("paperclip"), stringResource(R.string.orbit_mail_has_files), Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                }
                // Not beside the time: who wrote needs the room there.
                if (box != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(box, Modifier.widthIn(max = 104.dp), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (item.preview.isNotEmpty()) Text(item.preview, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A line about something that needs the user, with the way to it. */
@Composable
internal fun MailBanner(icon: String, text: String, action: String?, onAction: () -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = settingsCardColor(false), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(text, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            if (action != null) TextButton(onClick = onAction) { Text(action) } else Spacer(Modifier.width(10.dp))
        }
    }
}

/** Asked once: whether to tell about new mail. */
@Composable
private fun ReminderOffer(orbitId: String) {
    val context = LocalContext.current
    val version by OrbitMailWatch.changes.collectAsState()
    val asked = remember(orbitId, version) { OrbitMailWatch.wasAsked(context, orbitId) }
    if (asked) return
    val turnOn = rememberReminderSwitch(orbitId)
    Surface(shape = RoundedCornerShape(20.dp), color = settingsCardColor(false), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 4.dp)) {
            Text(stringResource(R.string.orbit_mail_offer_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.orbit_mail_reminders_text), Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { OrbitMailWatch.setOn(context, orbitId, false) }) { Text(stringResource(R.string.orbit_mail_offer_no)) }
                TextButton(onClick = { turnOn(true) }) { Text(stringResource(R.string.orbit_mail_offer_yes)) }
            }
        }
    }
}

/** Turns reminders on or off, asking the phone for notifications when it has not allowed them yet. */
@Composable
internal fun rememberReminderSwitch(orbitId: String): (Boolean) -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return { on ->
        OrbitMailWatch.setOn(context, orbitId, on)
        if (on && Build.VERSION.SDK_INT >= 33 && !OrbitMailWatch.notificationsOn(context)) runCatching { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
}

/** The folders of all mailboxes together, each mailbox with its own, and the mail written here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderSheet(store: OrbitMailStore, boxes: List<OrbitPostbox>, view: MailView, drafts: Int, onDismiss: () -> Unit,
    onPick: (MailView) -> Unit, onDrafts: () -> Unit, onConnect: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(view.box ?: boxes.singleOrNull()?.id) }
    // As it is when it opens: a row does not come or go under the finger.
    val roles = remember { mergedRoles(boxes, store::heldFolders) }
    OrbitModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).navigationBarsPadding().padding(bottom = 16.dp)) {
            if (boxes.size > 1) {
                SheetLabel(stringResource(R.string.orbit_mail_all_boxes))
                roles.forEach { role ->
                    FolderRow(mailFolderIcon(role), mailFolderLabel(role, ""), view.box == null && view.role == role) { onPick(MailView(null, role, role)) }
                }
                SheetLabel(stringResource(R.string.orbit_mail_one_box))
            }
            boxes.forEach { box ->
                val expanded = open == box.id
                if (boxes.size > 1) Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button) { open = if (expanded) null else box.id }
                        .heightIn(min = 56.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(box.email, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(box.service, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(orbitIcon(if (expanded) "chevron-up" else "chevron-down"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // The only mailbox is the same as all of them.
                if (expanded) BoxFolders(store, box, if (boxes.size == 1) view.copy(box = box.id) else view, onPick)
            }
            FolderRow("file-pen-line", stringResource(R.string.orbit_mail_drafts), false, count = drafts) { onDrafts() }
            FolderRow("plus", stringResource(R.string.orbit_mail_add_box), false) { onConnect() }
        }
    }
}

@Composable
private fun SheetLabel(text: String) = Text(text, Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun BoxFolders(store: OrbitMailStore, box: OrbitPostbox, view: MailView, onPick: (MailView) -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf<Int?>(null) }
    val folders by produceState<List<OrbitMailFolder>?>(store.heldFolders(box.id), box.id, attempt) {
        problem = null
        try {
            value = store.folders(box)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (value == null) problem = OrbitMailClient.problem(e)
        }
    }
    FolderRow("inbox", mailFolderLabel(OrbitMailRoles.INBOX, ""), view.box == box.id && view.role == OrbitMailRoles.INBOX) { onPick(MailView(box.id)) }
    folders?.filter { it.role != OrbitMailRoles.INBOX }?.forEach { folder ->
        val on = view.box == box.id && view.role == folder.role && (folder.role != null || view.folder == folder.name)
        FolderRow(mailFolderIcon(folder.role), mailFolderLabel(folder.role, folder.name), on) { onPick(MailView(box.id, folder.name, folder.role)) }
    }
    if (folders == null) problem?.let { MailBanner("circle-alert", stringResource(it), stringResource(R.string.orbit_mail_retry)) { attempt++ } } ?: Busy()
}

@Composable
private fun FolderRow(icon: String, label: String, on: Boolean, count: Int = 0, onClick: () -> Unit) {
    val chosen = stringResource(R.string.orbit_mail_state_picked)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (on) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f) else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick).semantics { if (on) stateDescription = chosen }.heightIn(min = 48.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(14.dp))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count > 0) Text("$count", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun mailFolderIcon(role: String?) = when (role) {
    OrbitMailRoles.INBOX -> "inbox"
    OrbitMailRoles.SENT -> "send"
    OrbitMailRoles.DRAFTS -> "file-pen-line"
    OrbitMailRoles.ARCHIVE -> "archive"
    OrbitMailRoles.TRASH -> "trash-2"
    OrbitMailRoles.SPAM -> "octagon-alert"
    OrbitMailRoles.ALL -> "mails"
    else -> "folder"
}

@Composable
internal fun mailFolderLabel(role: String?, name: String): String = when (role) {
    OrbitMailRoles.INBOX -> stringResource(R.string.orbit_mail_folder_inbox)
    OrbitMailRoles.SENT -> stringResource(R.string.orbit_mail_folder_sent)
    OrbitMailRoles.DRAFTS -> stringResource(R.string.orbit_mail_folder_drafts)
    OrbitMailRoles.ARCHIVE -> stringResource(R.string.orbit_mail_folder_archive)
    OrbitMailRoles.TRASH -> stringResource(R.string.orbit_mail_folder_trash)
    OrbitMailRoles.SPAM -> stringResource(R.string.orbit_mail_folder_spam)
    OrbitMailRoles.ALL -> stringResource(R.string.orbit_mail_folder_all)
    else -> name
}

@Composable
internal fun MailEmpty(text: String) = Text(text, Modifier.fillMaxWidth().padding(vertical = 64.dp, horizontal = 32.dp), textAlign = TextAlign.Center,
    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** What is in the way, and the button past it. */
@Composable
internal fun MailNotice(icon: String, title: String, text: String?, action: String, onAction: () -> Unit) = Column(
    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 32.dp, vertical = 48.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Icon(orbitIcon(icon), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(16.dp))
    Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    if (text != null) {
        Spacer(Modifier.height(6.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
    Spacer(Modifier.height(20.dp))
    OrbitDialogAction(onClick = onAction, modifier = Modifier.widthIn(max = 420.dp)) { Text(action) }
}

/** Today the time, else the day; the year only when it is another one. */
internal fun mailTime(context: Context, time: Long, now: Long = System.currentTimeMillis()): String {
    if (time <= 0L) return ""
    val then = Calendar.getInstance().apply { timeInMillis = time }
    val today = Calendar.getInstance().apply { timeInMillis = now }
    val sameYear = then.get(Calendar.YEAR) == today.get(Calendar.YEAR)
    if (sameYear && then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)) return android.text.format.DateFormat.getTimeFormat(context).format(Date(time))
    today.add(Calendar.DAY_OF_YEAR, -1)
    if (then.get(Calendar.YEAR) == today.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)) {
        return context.getString(R.string.orbit_mail_yesterday)
    }
    val locale = context.resources.configuration.locales[0]
    return java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, if (sameYear) "MMMd" else "yMMMd"), locale).format(Date(time))
}
