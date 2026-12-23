package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitMijiaBox
import com.ai.assistance.operit.features.orbit.OrbitMijiaHome
import com.ai.assistance.operit.features.orbit.OrbitServiceAccount
import com.ai.assistance.operit.features.orbit.OrbitServiceAccounts
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val SCENES = "scenes"
private const val ALL = "all"
private const val ROOM = "room:"
private const val REFRESH_MS = 30_000L

/** A lamp that is on; dark ink on it stays readable in both themes. */

/**
 * The user's Mi Home, laid out as Xiaomi's app: the rooms, the sums on top, all lights together, and
 * a card for each device to switch or open. Works with the accounts connected in Settings → Connectors.
 * [startAccount]: the account to open with, by its id.
 */
@Composable
internal fun OrbitMijiaPage(orbit: OrbitProfile, startAccount: String?, onBack: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by OrbitServiceAccounts.changes.collectAsState()
    var attempt by remember { mutableIntStateOf(0) }
    var unread by remember { mutableStateOf(false) }
    val accounts by produceState(OrbitServiceAccounts.cached(orbit.id, OrbitMijiaBox.CONNECTOR_ID), orbit.id, version, attempt) {
        try {
            value = OrbitServiceAccounts.list(context, orbit.id, OrbitMijiaBox.CONNECTOR_ID)
            unread = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unread = value == null
        }
    }
    var chosen by rememberSaveable(orbit.id, startAccount) { mutableStateOf(startAccount) }
    val account = accounts?.let { all -> all.firstOrNull { it.id == chosen } ?: all.firstOrNull { !it.needsSignIn } ?: all.firstOrNull() }
    // Signing in: "" for a first account, else the account signed in to again.
    var signingIn by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        if (account != null && !account.needsSignIn) {
            val panel = remember(orbit.id, account.id, account.revision) { OrbitMijiaPanel(context, orbit.id, account, scope) }
            HomePanel(orbit, panel, accounts.orEmpty(), account, onBack) { chosen = it }
        } else {
            OrbitPageHeader(stringResource(R.string.orbit_mijia_title), onBack, Modifier.padding(start = 20.dp, end = 16.dp, top = 8.dp))
            when {
                unread -> Notice(stringResource(R.string.orbit_connectors_err_other), null, stringResource(R.string.orbit_mijia_retry), onAction = { attempt++ })
                accounts == null -> OrbitDelayedSpinner()
                account == null -> Notice(stringResource(R.string.orbit_mijia_connect_title), stringResource(R.string.orbit_mijia_connect_text),
                    stringResource(R.string.orbit_mijia_connect), onAction = { signingIn = "" })
                else -> Notice(stringResource(R.string.orbit_mijia_relogin_title), stringResource(R.string.orbit_mijia_relogin_text, account.label),
                    stringResource(R.string.orbit_mijia_relogin), onAction = { signingIn = account.id }) {
                    accounts.orEmpty().filter { it.id != account.id }.forEach { other ->
                        Spacer(Modifier.height(10.dp))
                        OrbitDialogAction(onClick = { chosen = other.id }, secondary = true) {
                            Text(stringResource(R.string.orbit_mijia_use_account, other.label))
                        }
                    }
                }
            }
        }
    }

    val connector = remember { OrbitConnectorCatalog.byId(OrbitMijiaBox.CONNECTOR_ID) }
    val wanted = signingIn
    if (wanted != null && connector != null && accounts != null) {
        OrbitMijiaConnectDialog(orbit.id, connector, accounts?.firstOrNull { it.id == wanted }, onDismiss = { signingIn = null },
            onConnected = { saved -> chosen = saved.id; signingIn = null })
    }
}

@Composable
private fun HomePanel(orbit: OrbitProfile, panel: OrbitMijiaPanel, accounts: List<OrbitServiceAccount>, account: OrbitServiceAccount,
    onBack: () -> Unit, onAccount: (String) -> Unit) {
    var tab by rememberSaveable(account.id, panel.home) { mutableStateOf(ALL) }
    var opened by rememberSaveable(account.id) { mutableStateOf<String?>(null) }
    // A sum tapped on top, with the cards it stood for then: switching one off must not take it away.
    var picked by remember(panel.home, tab) { mutableStateOf<Pair<OrbitMijiaHome.Sum, Set<String>>?>(null) }
    // A refresh the user asked for: it reads the list of devices (or the scenes) too, and the button turns meanwhile.
    var asked by remember(panel) { mutableStateOf(false) }
    var scenesAsked by remember(panel) { mutableStateOf(false) }
    var asks by remember(panel) { mutableIntStateOf(0) }
    var sceneAsks by remember(panel) { mutableIntStateOf(0) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycle.isAtLeast(Lifecycle.State.STARTED) && LocalOrbitPageActive.current
    LaunchedEffect(panel, visible, panel.home, asks) {
        if (!visible) return@LaunchedEffect
        while (true) {
            panel.refresh(devices = asked)
            asked = false
            delay(REFRESH_MS)
        }
    }
    LaunchedEffect(panel, tab, visible, sceneAsks) {
        if (visible && tab == SCENES && (scenesAsked || panel.scenes == null)) {
            panel.readScenes()
            scenesAsked = false
        }
    }
    fun ask() {
        if (tab == SCENES && panel.listing != null) {
            if (!scenesAsked) {
                scenesAsked = true
                sceneAsks++
            }
        } else if (!asked) {
            asked = true
            asks++
        }
    }

    val listing = panel.listing
    val tiles = panel.tiles
    val home = listing?.homes?.firstOrNull { it.id == panel.home }
    val rooms = remember(tiles, home) {
        val used = tiles.mapTo(LinkedHashSet()) { it.room }.filter { it.isNotEmpty() }
        home?.roomNames.orEmpty().filter { it in used }.let { known -> known + used.filter { it !in known } }
    }
    val room = tab.removePrefix(ROOM).takeIf { tab.startsWith(ROOM) && it in rooms }
    val scenesShown = tab == SCENES

    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.back), onBack)
        Spacer(Modifier.width(8.dp))
        HomeTitle(panel, accounts, account, Modifier.weight(1f), onAccount)
        Box(contentAlignment = Alignment.Center) {
            OrbitCircleButton(orbitIcon("refresh-cw"), stringResource(R.string.orbit_mijia_refresh), onClick = ::ask)
            if (if (scenesShown) scenesAsked else asked) CircularProgressIndicator(Modifier.size(52.dp), strokeWidth = 2.dp)
        }
    }
    if (listing == null) {
        val problem = panel.problem
        if (problem == null || asked) OrbitDelayedSpinner()
        else Notice(stringResource(problem), null, stringResource(R.string.orbit_mijia_retry), onAction = ::ask)
        return
    }
    Tabs(rooms, if (scenesShown) SCENES else if (room != null) tab else ALL) { tab = it }

    val here = if (room == null) tiles else tiles.filter { it.room == room }
    val cardColor = settingsCardColor(false)
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val grid = rememberSaveable(panel.home, tab, saver = LazyGridState.Saver) { LazyGridState() }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(150.dp),
        state = grid,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottom + 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (scenesShown) {
            scenes(panel, cardColor, retrying = scenesAsked, onRetry = ::ask)
            return@LazyVerticalGrid
        }
        panel.problem?.let { problem -> wide("problem") { MijiaNote(stringResource(R.string.orbit_mijia_stale, stringResource(problem))) } }
        if (listing.note != null && panel.problem == null) wide("note") { MijiaNote(stringResource(R.string.orbit_mijia_shared_unread)) }
        if (tiles.isEmpty()) {
            wide("empty") { Empty(stringResource(R.string.orbit_mijia_no_devices)) }
            return@LazyVerticalGrid
        }
        wide("sums") { Sums(panel, here, picked?.first) { sum, keys -> picked = if (picked?.first == sum) null else sum to keys } }
        val lights = if (room == null && picked == null) tiles.filter { it.light && it.switch != null && it.online } else emptyList()
        if (lights.size > 1) wide("lights") { Lights(panel, lights, rooms, cardColor) }
        val shown = here.filter { t -> picked?.second?.contains(t.key) ?: true }.sortedBy { !it.online }
        items(shown, key = { "d_" + it.key }) { tile ->
            DeviceCard(panel, tile, showRoom = room == null, cardColor, Modifier.animateItem()) { opened = tile.key }
        }
    }

    opened?.let { key ->
        val tile = tiles.firstOrNull { it.key == key } ?: tiles.firstOrNull { it.device.did == key.substringBefore('/') }
        if (tile == null) LaunchedEffect(key) { opened = null }
        else OrbitMijiaDeviceSheet(orbit, panel, tile, visible) { opened = null }
    }
    panel.asking?.let { asking ->
        key(asking) {
            OrbitConfirmDialog(
                title = stringResource(R.string.orbit_mijia_confirm_title),
                message = asking.lines.joinToString("\n"),
                confirmLabel = stringResource(R.string.orbit_mijia_confirm),
                onDismiss = { panel.answer(asking, false) },
                onConfirm = { panel.answer(asking, true) },
            )
        }
    }
}

/** An item over the whole width. */
private fun LazyGridScope.wide(key: String, content: @Composable () -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }

/** The home shown; with several homes or accounts it opens the choice. */
@Composable
private fun HomeTitle(panel: OrbitMijiaPanel, accounts: List<OrbitServiceAccount>, account: OrbitServiceAccount, modifier: Modifier, onAccount: (String) -> Unit) {
    val listing = panel.listing
    val shared = stringResource(R.string.orbit_mijia_shared)
    val homes = remember(listing, shared) {
        listing?.homes.orEmpty().map { it.id to it.name } + if (listing?.devices.orEmpty().any { it.homeId.isEmpty() }) listOf("" to shared) else emptyList()
    }
    val name = homes.firstOrNull { it.first == panel.home }?.second?.takeIf { it.isNotBlank() } ?: stringResource(R.string.orbit_mijia_title)
    val others = accounts.filter { it.id != account.id }
    val choice = homes.size > 1 || others.isNotEmpty()
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
                .then(if (choice) Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.orbit_mijia_choose_home)) { open = true } else Modifier)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                // Homes of two accounts may have the same name.
                if (others.isNotEmpty()) Text(account.label, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (choice) {
                Spacer(Modifier.width(4.dp))
                Icon(orbitIcon("chevron-down"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            homes.forEach { (id, label) ->
                val on = id == panel.home
                DropdownMenuItem(
                    text = { Text(label.ifBlank { id }) },
                    trailingIcon = { if (on) Icon(orbitIcon("check"), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) },
                    onClick = { open = false; panel.showHome(id) },
                    modifier = Modifier.semantics { selected = on },
                )
            }
            others.forEach { other ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(other.label)
                            if (other.subtitle.isNotEmpty()) Text(other.subtitle, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    leadingIcon = { Icon(orbitIcon("users"), null, Modifier.size(18.dp)) },
                    onClick = { open = false; onAccount(other.id) },
                )
            }
        }
    }
}

@Composable
private fun Tabs(rooms: List<String>, selected: String, onSelect: (String) -> Unit) {
    val scenes = stringResource(R.string.orbit_mijia_tab_scenes)
    val all = stringResource(R.string.orbit_mijia_tab_all)
    val ink = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup().padding(horizontal = 12.dp)) {
        (listOf(SCENES to scenes, ALL to all) + rooms.map { ROOM + it to it }).forEach { (key, label) ->
            val on = key == selected
            Column(
                Modifier.clip(RoundedCornerShape(14.dp)).selectable(selected = on, role = Role.Tab) { onSelect(key) }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) ink.onSurface else ink.onSurfaceVariant, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                Box(Modifier.width(20.dp).height(3.dp).clip(CircleShape).background(if (on) ink.primary else Color.Transparent))
            }
        }
    }
}

/** The small cards on top: air, lights, curtains, what runs. A tap leaves only the devices behind one. */
@Composable
private fun Sums(panel: OrbitMijiaPanel, tiles: List<OrbitMijiaHome.Tile>, picked: OrbitMijiaHome.Sum?, onPick: (OrbitMijiaHome.Sum, Set<String>) -> Unit) {
    val values = panel.values
    val found = OrbitMijiaHome.Sum.entries.associateWith { sum -> tiles.filter { OrbitMijiaHome.counts(sum, it, values[it.device.did]) } }
    fun range(sum: OrbitMijiaHome.Sum, unit: String) = OrbitMijiaHome.range(sum, tiles, values)?.let { (low, high) ->
        val a = OrbitMijiaHome.rounded(low).toString()
        val b = OrbitMijiaHome.rounded(high).toString()
        if (a == b) a + unit else "$a–$b$unit"
    }
    val sums = OrbitMijiaHome.Sum.entries.mapNotNull { sum ->
        val some = found.getValue(sum)
        /** Whether any of these is on or open; null too when there are none. */
        fun any(kind: (OrbitMijiaHome.Tile) -> Boolean): Boolean? =
            tiles.filter { it.online && kind(it) }.map { it.on(values[it.device.did]) }.takeIf { it.isNotEmpty() }?.let(OrbitMijiaHome::lit)
        val (icon, text) = when (sum) {
            OrbitMijiaHome.Sum.TEMPERATURE -> "thermometer" to range(sum, "°")
            OrbitMijiaHome.Sum.HUMIDITY -> "droplet" to range(sum, "%")
            OrbitMijiaHome.Sum.LIGHTS -> "lightbulb" to
                // None lit, or all shut, is only said when each is known to be.
                if (any { it.light } != null) stringResource(R.string.orbit_mijia_sum_lights, some.size) else null
            OrbitMijiaHome.Sum.CURTAINS -> {
                val open = some.count { it.on(values[it.device.did]) == true }
                "blinds" to when (any { it.curtain }) {
                    null -> null
                    true -> stringResource(R.string.orbit_mijia_sum_curtains, open)
                    false -> stringResource(R.string.orbit_mijia_sum_curtains_shut)
                }
            }
            OrbitMijiaHome.Sum.RUNNING ->
                "activity" to if (some.isNotEmpty() || picked == sum) stringResource(R.string.orbit_mijia_sum_running, some.size) else null
        }
        text?.let { Triple(sum, icon, it) }
    }
    // Without its card, what is picked could not be taken off again.
    if (picked != null && sums.none { it.first == picked }) LaunchedEffect(picked) { onPick(picked, emptySet()) }
    if (sums.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        sums.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (sum, icon, text) ->
                    val on = sum == picked
                    val some = found.getValue(sum)
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(20.dp))
                            .background(if (on) colors.primary else colors.primary.copy(alpha = 0.12f))
                            .selectable(selected = on, enabled = on || some.isNotEmpty(), role = Role.Button) { onPick(sum, some.mapTo(HashSet()) { it.key }) }
                            .heightIn(min = 68.dp).padding(horizontal = 6.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        val ink = if (on) colors.onPrimary else colors.onSurface
                        Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = if (on) ink else colors.primary)
                        Spacer(Modifier.height(6.dp))
                        Text(text, style = MaterialTheme.typography.labelLarge, color = ink, textAlign = TextAlign.Center,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** All lights: one button for the home and one for each room. Where it is not known whether any is lit, a button offers both ways. */
@Composable
private fun Lights(panel: OrbitMijiaPanel, lights: List<OrbitMijiaHome.Tile>, rooms: List<String>, color: Color) {
    fun state(tile: OrbitMijiaHome.Tile) = tile.on(panel.values[tile.device.did])
    fun lit(some: List<OrbitMijiaHome.Tile>) = OrbitMijiaHome.lit(some.map(::state))
    fun turn(some: List<OrbitMijiaHome.Tile>, on: Boolean) = panel.switch(some.filter { state(it) != on }, on)
    val noRoom = stringResource(R.string.orbit_mijia_no_room)
    val byRoom = remember(lights, rooms) {
        (rooms + "").mapNotNull { r -> lights.filter { it.room == r }.takeIf { it.isNotEmpty() }?.let { r to it } }
    }
    val count = byRoom.count { lit(it.second) == true }
    val whole = lit(lights)
    val missing = lights.count { state(it) == null }
    val summary = listOfNotNull(
        if (whole == null) null else if (count == 0) stringResource(R.string.orbit_mijia_lights_off) else stringResource(R.string.orbit_mijia_lights_rooms, count),
        if (missing == 0) null else if (panel.readOnce) stringResource(R.string.orbit_mijia_lights_unknown, missing) else stringResource(R.string.orbit_mijia_reading),
    ).joinToString(" · ")
    Surface(color = color, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 14.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(orbitIcon("lamp-ceiling"), null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.orbit_mijia_lights), style = MaterialTheme.typography.titleMedium)
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val all = stringResource(R.string.orbit_mijia_lights_all)
                if (whole != null) RoundSwitch(whole, "lightbulb", all, lamp = true) { turn(lights, it) }
                else if (panel.readOnce) BothWays({ turn(lights, it) }) { open ->
                    RoundButton("ellipsis", stringResource(R.string.orbit_mijia_unknown_choose, all), open)
                }
            }
            Spacer(Modifier.height(12.dp))
            LazyRow(contentPadding = PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(byRoom, key = { it.first }) { (room, some) ->
                    val known = lit(some)
                    val on = known == true
                    val name = room.ifEmpty { noRoom }
                    val label = stringResource(R.string.orbit_mijia_lights_room, name)
                    val unknown = stringResource(R.string.orbit_mijia_unknown_choose, label)
                    val back by animateColorAsState(if (on) LampOn.copy(alpha = 0.28f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), label = "room")
                    BothWays({ turn(some, it) }) { open ->
                        Row(
                            Modifier.clip(CircleShape).background(back)
                                .then(
                                    if (known != null) Modifier.toggleable(on, role = Role.Switch) { turn(some, it) }
                                    else if (panel.readOnce) Modifier.clickable(role = Role.Button, onClick = open)
                                    else Modifier.alpha(0.55f)
                                )
                                .semantics { contentDescription = if (known == null && panel.readOnce) unknown else label }
                                .heightIn(min = 48.dp).padding(start = 6.dp, end = 18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LampDot(on)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                                if (known == null && panel.readOnce) Text(stringResource(R.string.orbit_mijia_unknown),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** [button] opens a choice between on and off; by default of all lights. */
@Composable
internal fun BothWays(onChoose: (Boolean) -> Unit, on: Int = R.string.orbit_mijia_lights_turn_on, off: Int = R.string.orbit_mijia_lights_turn_off,
    button: @Composable (open: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        button { open = true }
        OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(true to on, false to off).forEach { (choice, label) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { open = false; onChoose(choice) })
            }
        }
    }
}

@Composable
private fun LampDot(on: Boolean) = Box(
    Modifier.size(36.dp).clip(CircleShape).background(if (on) LampOn else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
    contentAlignment = Alignment.Center,
) { Icon(orbitIcon("lightbulb"), null, Modifier.size(18.dp), tint = if (on) LampInk else MaterialTheme.colorScheme.onSurfaceVariant) }

/** The round switch of a card. */
@Composable
internal fun RoundSwitch(on: Boolean, icon: String, label: String, lamp: Boolean, size: Int = 48, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val back by animateColorAsState(if (!on) colors.onSurface.copy(alpha = 0.08f) else if (lamp) LampOn else colors.primary, label = "switch")
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(back)
            .toggleable(on, role = Role.Switch, onValueChange = onChange).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(orbitIcon(icon), null, Modifier.size(20.dp),
            tint = if (!on) colors.onSurfaceVariant else if (lamp) LampInk else colors.onPrimary)
    }
}

@Composable
internal fun RoundButton(icon: String, label: String, onClick: () -> Unit) = Box(
    Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
        .clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
) { Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }

@Composable
private fun DeviceCard(panel: OrbitMijiaPanel, tile: OrbitMijiaHome.Tile, showRoom: Boolean, color: Color, modifier: Modifier, onOpen: () -> Unit) {
    val context = LocalContext.current
    val values = panel.values[tile.device.did]
    val state = mijiaState(context, tile, values, panel.moving[tile.device.did], panel.english)
    val colors = MaterialTheme.colorScheme
    Surface(color = color, shape = RoundedCornerShape(24.dp), modifier = modifier.fillMaxWidth()) {
        Column(
            Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.orbit_mijia_details), onClick = onOpen)
                .alpha(if (tile.online) 1f else 0.55f).padding(14.dp),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(orbitIcon(mijiaIcon(tile.kind)), null, Modifier.size(28.dp), tint = colors.onSurface)
                Spacer(Modifier.weight(1f))
                val spec = tile.spec
                if (tile.online && spec != null) {
                    if (tile.curtain) {
                        val can = remember(spec) { OrbitMijiaHome.curtainMove(spec, true) != null && OrbitMijiaHome.curtainMove(spec, false) != null }
                        if (can) {
                            RoundButton("chevrons-left-right", stringResource(R.string.orbit_mijia_open_curtain, tile.name)) { panel.moveCurtain(tile, true) }
                            Spacer(Modifier.width(6.dp))
                            RoundButton("chevrons-right-left", stringResource(R.string.orbit_mijia_close_curtain, tile.name)) { panel.moveCurtain(tile, false) }
                        }
                    } else if (tile.switch != null) {
                        val on = tile.on(values)
                        if (on != null) RoundSwitch(on, if (tile.light) "lightbulb" else "power", tile.name, tile.light) { panel.switch(listOf(tile), it) }
                        // A switch would have to guess which way to go; the sheet offers both.
                        else if (panel.readOnce) RoundButton("ellipsis", stringResource(R.string.orbit_mijia_unknown_open, tile.name), onOpen)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(tile.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val unknown = panel.readOnce && tile.online && tile.switch != null && tile.on(values) == null
            Text(listOf(if (showRoom) tile.room else "", if (unknown) stringResource(R.string.orbit_mijia_unknown) else state)
                .filter { it.isNotEmpty() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun LazyGridScope.scenes(panel: OrbitMijiaPanel, color: Color, retrying: Boolean, onRetry: () -> Unit) {
    val all = panel.scenes
    val problem = panel.scenesProblem
    if (all == null) {
        wide("scenes") {
            if (problem == null || retrying) OrbitDelayedSpinner()
            else Notice(stringResource(problem), null, stringResource(R.string.orbit_mijia_retry), Modifier, onRetry)
        }
        return
    }
    if (problem != null) wide("scenes_problem") { MijiaNote(stringResource(R.string.orbit_mijia_stale, stringResource(problem))) }
    val here = all.filter { it.home.id == panel.home }
    if (here.isEmpty()) wide("scenes_none") { Empty(stringResource(R.string.orbit_mijia_no_scenes)) }
    items(here, key = { "s_" + it.id }) { scene ->
        val busy = "scene/${scene.id}" in panel.running
        Surface(
            onClick = { panel.run(scene) }, enabled = !busy, color = color, shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.heightIn(min = 72.dp).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(orbitIcon("play"), stringResource(R.string.orbit_mijia_run_scene), Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.width(12.dp))
                Text(scene.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun MijiaNote(text: String) = Text(text, Modifier.fillMaxWidth().padding(horizontal = 4.dp),
    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Empty(text: String) = Text(text, Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp), textAlign = TextAlign.Center,
    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** What is in the way, and the button past it, with [more] ways below. It scrolls by itself; inside a list the list does. */
@Composable
private fun Notice(title: String, text: String?, action: String,
    modifier: Modifier = Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding(),
    onAction: () -> Unit, more: @Composable () -> Unit = {}) = Column(
    modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Icon(orbitIcon("house-plug"), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(16.dp))
    Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    if (text != null) {
        Spacer(Modifier.height(6.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
    Spacer(Modifier.height(20.dp))
    OrbitDialogAction(onClick = onAction) { Text(action) }
    more()
}

/** A card's one line on how the device stands. */
internal fun mijiaState(context: Context, tile: OrbitMijiaHome.Tile, values: Map<String, Any>?, moving: Boolean?, english: Boolean): String {
    fun text(id: Int, vararg with: Any) = context.getString(id, *with)
    if (!tile.online) return text(R.string.orbit_mijia_offline)
    fun shown(key: String): String? = tile.value(key, values)?.let { (prop, value) -> mijiaValue(context, prop, value, english) }
    if (tile.curtain) {
        if (moving != null) return text(if (moving) R.string.orbit_mijia_opening else R.string.orbit_mijia_closing)
        return when (val at = tile.position(values)) {
            null -> shown("status").orEmpty()
            0 -> text(R.string.orbit_mijia_contact_shut)
            100 -> text(R.string.orbit_mijia_contact_open)
            else -> text(R.string.orbit_mijia_opened, at)
        }
    }
    val on = tile.on(values)
    if (on == false) return text(R.string.orbit_mijia_off)
    val parts = when {
        tile.light -> listOf(shown("brightness")?.let { text(R.string.orbit_mijia_brightness, it) })
        on == true -> listOf(shown("mode"), shown("target-temperature"), shown("electric-power"))
        tile.kind == "router" -> listOf(
            (tile.value("connected-device-number", values)?.second as? Number)?.let { text(R.string.orbit_mijia_peers_card, it.toInt()) },
            tile.value("download-speed", values)?.let { (p, v) -> OrbitMijiaHome.bytes(p, v) }?.let { "↓ " + OrbitMijiaHome.size(it) + "/s" })
        tile.kind == "nas" -> {
            fun size(key: String) = tile.value(key, values)?.let { (p, v) -> OrbitMijiaHome.bytes(p, v) }?.let(OrbitMijiaHome::size)
            val used = size("storage-used-space")
            val all = size("storage-total-space")
            listOf(if (used != null && all != null) text(R.string.orbit_mijia_space_card, used, all) else null)
        }
        tile.kind == "speaker" -> listOf(shown("playing-state"), shown("volume")?.let { text(R.string.orbit_mijia_volume, it) })
        else -> listOf(shown("contact-state"), shown("occupancy-status"), shown("motion-state"), shown("submersion-state"),
            shown("temperature"), shown("relative-humidity"), shown("pm2.5-density"), shown("status"), shown("illumination"))
    }.filterNotNull().filter { it.isNotBlank() }.take(2)
    return if (parts.isEmpty() && on == true) text(R.string.orbit_mijia_on) else parts.joinToString(" · ")
}

internal fun mijiaIcon(kind: String): String = when (kind) {
    "light" -> "lamp-ceiling"
    "curtain", "window-opener" -> "blinds"
    "airer" -> "shirt"
    "air-conditioner", "air-condition-outlet", "ir-aircondition-control" -> "air-vent"
    "switch" -> "toggle-right"
    "outlet" -> "plug"
    "fan", "ceiling-fan", "fan-light" -> "fan"
    "vacuum", "mopping-machine" -> "bot"
    "temperature-humidity-sensor" -> "thermometer"
    "motion-sensor", "occupancy-sensor" -> "person-standing"
    "magnet-sensor", "door" -> "door-open"
    "lock" -> "lock-keyhole"
    "camera", "video-doorbell" -> "cctv"
    "router", "repeater", "gateway" -> "router"
    "nas" -> "hard-drive"
    "remote-control" -> "circle-dot"
    "speaker" -> "speaker"
    "television", "tv-box" -> "tv"
    "washer", "dryer" -> "washing-machine"
    "fridge" -> "refrigerator"
    "humidifier", "dehumidifier", "submersion-sensor" -> "droplets"
    "air-purifier", "air-fresh", "hood", "air-monitor" -> "wind"
    "heater", "bath-heater" -> "heater"
    "water-heater", "kettle", "thermostat" -> "flame"
    "cooker", "pressure-cooker", "induction-cooker", "oven", "microwave-oven", "air-fryer", "multifunction-cooking-pot" -> "cooking-pot"
    "smoke-sensor", "gas-sensor", "alertor" -> "bell"
    else -> "house-plug"
}
