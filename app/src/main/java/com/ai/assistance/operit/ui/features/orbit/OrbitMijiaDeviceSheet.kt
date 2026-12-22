@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitMijiaBox
import com.ai.assistance.operit.features.orbit.OrbitMijiaHome
import com.ai.assistance.operit.features.orbit.OrbitMijiaRouter
import com.ai.assistance.operit.features.orbit.OrbitMijiaSpec
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.delay

private const val DETAIL_REFRESH_MS = 15_000L
/** How long a curtain may take to get where it was sent. */
private const val CURTAIN_MS = 25_000L

/** Whether the page can show [p] or offer it. */
private fun usable(p: OrbitMijiaSpec.Prop) = p.read || (p.write && (p.format == "bool" || p.options.isNotEmpty()))

/**
 * Which part of a device goes where on its page: what is used every day large on top, the rest as
 * rows below. Each property has one place.
 */
private class Plan(val spec: OrbitMijiaSpec, keys: List<OrbitMijiaHome.Tile>) {
    private val used = HashSet<String>()
    private val all = spec.props.filter { it.standard && usable(it) && it.serviceKey !in HIDDEN_SERVICES && it.key !in HIDDEN }
        .sortedBy { it.serviceKey != spec.kind }
    private val curtain = keys.firstOrNull()?.curtain == true

    private fun take(vararg keys: String, fits: (OrbitMijiaSpec.Prop) -> Boolean = { true }): OrbitMijiaSpec.Prop? =
        keys.firstNotNullOfOrNull { key -> all.firstOrNull { it.key == key && it.id !in used && fits(it) } }?.also { used += it.id }
    private fun OrbitMijiaSpec.Prop.own() = serviceKey == spec.kind
    private fun OrbitMijiaSpec.Prop.sets() = read && write && range != null && range[1] > range[0]

    /** The keys of a wall switch, when it has several. */
    val keys: List<Pair<OrbitMijiaHome.Tile, OrbitMijiaSpec.Prop>> =
        if (keys.size < 2) emptyList() else keys.mapNotNull { t -> t.switch?.let { t to it } }.also { k -> used += k.map { it.second.id } }
    /** The device's one switch, at the top. */
    val switch: OrbitMijiaSpec.Prop? = keys.singleOrNull()?.switch?.also { used += it.id }

    val faults = all.filter { it.key == "fault" && it.read }.also { f -> used += f.map { it.id } }
    val battery = take("battery-level") { !it.write }
    val charging = if (battery != null) take("charging-state") else null

    val place = if (curtain) take("target-position") { it.sets() } else null
    val placeNow = if (place != null) take("current-position") else null
    val motor = if (curtain) take("motor-control") { it.write && it.options.isNotEmpty() } else null
    init { if (curtain) take("status") }

    val goal = take("target-temperature") { it.sets() }
    val bars = listOfNotNull(
        take("brightness") { it.sets() && it.own() }, take("volume") { it.sets() && it.own() }, take("target-humidity") { it.sets() })
    val warmth = take("color-temperature") { it.sets() }
    val color = take("color") { it.write && it.whole && it.range != null && it.range[1].toLong() >= 0xFFFFFFL }
    val mode = take("mode") { it.write && it.own() && it.options.size in 2..8 }
    val speed = take("fan-level") { it.write && it.options.size in 2..8 } ?: take("fan-level") { it.sets() }

    // Only when they add up to something; else they stay plain readings.
    private fun OrbitMijiaSpec.Prop.sized() = !write && OrbitMijiaHome.bytes(this, 1) != null
    private fun room(key: String) = all.any { it.key == key && it.sized() }
    private val roomy = room("storage-total-space") && (room("storage-used-space") || room("storage-free-space"))
    val spaceAll = if (roomy) take("storage-total-space") { it.sized() } else null
    val spaceUsed = if (roomy) take("storage-used-space") { it.sized() } else null
    val spaceFree = if (roomy) take("storage-free-space") { it.sized() } else null
    val down = take("download-speed") { !it.write }
    val up = take("upload-speed") { !it.write }
    val connected = take("connected-device-number") { !it.write }
    init { if (spec.kind == "router") spec.props.firstOrNull { it.key == ADDRESSES }?.let { used += it.id } }
    // One by one: what does not fit here is not taken, and goes to the rows below.
    val stats = READINGS.keys.asSequence().mapNotNull { key -> take(key) { !it.write } }.take(6).toList()

    private val ready = spec.actions.filter { it.standard && it.inputs.isEmpty() && it.serviceKey !in HIDDEN_SERVICES && it.key != "toggle" }
    private fun playing(key: String) = ready.firstOrNull { it.key == key && it.serviceKey == "play-control" }
    val previous = playing("previous")
    val play = playing("play")
    val pause = playing("pause")
    val next = playing("next")
    /** Only for what cannot pause. */
    val stop = if (play != null && pause == null) playing("stop") else null
    val state = if (play != null || pause != null) take("playing-state") { !it.write } else null

    val settings = all.filter { it.id !in used && it.write }
    val facts = all.filter { it.id !in used && !it.write }
    val actions = ready.filter { it !in setOf(previous, play, pause, next) && !(play != null && it.serviceKey == "play-control" && it.key == "stop") }

    val made = spec.props.filter { !it.standard && usable(it) }
    val madeActions = spec.actions.filter { !it.standard && it.inputs.isEmpty() }
    /** Something has to be said along with it, which Orbit can do. */
    val detailed = spec.actions.any { it.inputs.isNotEmpty() && it.serviceKey !in HIDDEN_SERVICES }

    /** Nothing to see or set, but what the maker added. */
    val empty = settings.isEmpty() && facts.isEmpty() && actions.isEmpty() && used.isEmpty() && play == null && pause == null

    private val names: Map<String, String> = run {
        val plain = (settings + facts + made).associate { p ->
            val name = OrbitMijiaHome.brief(p.name)
            // "Switch" alone does not tell of what.
            p to if (p.key == "on" || p.key == "status") p.service + (if (p.key == "on") "" else " · $name") else name
        }
        val often = plain.values.groupingBy { it }.eachCount()
        plain.entries.associate { (p, name) ->
            p.id to if ((often[name] ?: 0) > 1 && p.key != "on") "${OrbitMijiaHome.brief(p.service)} · ${OrbitMijiaHome.brief(p.name)}" else name
        }
    }
    fun name(p: OrbitMijiaSpec.Prop): String = names[p.id] ?: OrbitMijiaHome.brief(p.name)

    companion object {
        const val ADDRESSES = "connect-device-ids"
        /** For Mi Home's own inner workings. */
        private val HIDDEN_SERVICES = setOf("virtual-service", "message-router", "ble-control", "customized-service-for-ble", "p2p-stream",
            "air-condition-outlet-matching", "idm", "find-device")
        private val HIDDEN = setOf("device-inactive-time", "device-inactive-config", "audio-id", "text-content", "silent-execution",
            "common-params", "name", "current-time", "operation-id", "power-consumption-accumulation-way")
        val READINGS = linkedMapOf("temperature" to "thermometer", "relative-humidity" to "droplets", "occupancy-status" to "person-standing",
            "motion-state" to "person-standing", "contact-state" to "door-open", "submersion-state" to "droplet", "pm2.5-density" to "wind",
            "co2-density" to "wind", "tvoc-density" to "wind", "hcho-density" to "wind", "illumination" to "sun", "electric-power" to "zap",
            "filter-life-level" to "circle-dot")
    }
}

/** What the page does; [set] and [run] go through the panel, which asks first where it has to. */
internal class MijiaDeviceActions(
    val set: (OrbitMijiaSpec.Prop, Any) -> Unit,
    val run: (OrbitMijiaSpec.Action) -> Unit,
    val moveCurtain: (Boolean) -> Unit,
    val running: (OrbitMijiaSpec.Action) -> Boolean,
)

/** Everything one device tells and can do, over the Mi Home page. */
@Composable
internal fun OrbitMijiaDeviceSheet(orbit: OrbitProfile, panel: OrbitMijiaPanel, tile: OrbitMijiaHome.Tile, visible: Boolean, onDismiss: () -> Unit) {
    val device = tile.device
    val spec = tile.spec
    var more by rememberSaveable(device.did) { mutableStateOf(false) }
    // Null until a first reading ended.
    var read by remember(device.did, more) { mutableStateOf<Boolean?>(null) }
    // Of the same round: whether the list was read, and if not, the router's own addresses.
    var peersRead by remember(device.did) { mutableStateOf<Boolean?>(null) }
    var addresses by remember(device.did) { mutableStateOf<String?>(null) }
    LaunchedEffect(device.did, spec, more, visible, tile.online) {
        if (spec == null || !visible || !tile.online) return@LaunchedEffect
        while (true) {
            read = panel.readAll(device, spec, more)
            delay(DETAIL_REFRESH_MS)
        }
    }
    // On its own: neither waits for the other.
    val router = spec?.kind == "router"
    LaunchedEffect(device.did, device.partner, spec, visible, tile.online) {
        if (!router || !visible || !tile.online) return@LaunchedEffect
        peersRead = null
        addresses = null
        val property = spec?.props?.firstOrNull { it.key == Plan.ADDRESSES && it.read }
        while (true) {
            val done = device.partner.isNotEmpty() && panel.readPeers(device)
            addresses = if (done || property == null) null else panel.readText(device, property)
            peersRead = done
            delay(DETAIL_REFRESH_MS)
        }
    }
    val actions = remember(panel, device, spec) {
        MijiaDeviceActions(
            set = { prop, value -> if (spec != null) panel.set(listOf(OrbitMijiaBox.Change(device, spec, listOf(prop to value)))) },
            run = { action -> if (spec != null) panel.run(device, spec, action) },
            moveCurtain = { open -> panel.moveCurtain(tile, open) },
            running = { action -> "${device.did}/${action.id}" in panel.running },
        )
    }
    val values = panel.values[device.did].orEmpty()
    val listed = panel.peers[device.did]
    val devices = panel.listing?.devices
    // Without the list, the router's own addresses are at least of now; an older list comes last.
    val now = remember(addresses, devices, listed) {
        addresses?.let { OrbitMijiaRouter.addresses(it, devices.orEmpty(), listed.orEmpty()) }
    }
    val peers = now ?: listed
    val keys = panel.tiles.filter { it.device.did == device.did }.ifEmpty { listOf(tile) }

    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background) {
        MijiaDevicePage(keys, values, panel.moving[device.did], peers, read = read, peersRead = peersRead,
            peersOld = peersRead == false && now == null, unknown = device.type in panel.unknown,
            english = panel.english, more = more, onMore = { more = !more }, orbitName = orbit.name, actions = actions)
    }
}

/** The page itself, from what is known of the device: [keys] are its cards, several for a wall switch. [peersOld]: [peers] are from before. */
@Composable
internal fun MijiaDevicePage(
    keys: List<OrbitMijiaHome.Tile>, values: Map<String, Any>, moving: Boolean?, peers: List<OrbitMijiaRouter.Peer>?,
    read: Boolean?, peersRead: Boolean?, peersOld: Boolean, unknown: Boolean, english: Boolean, more: Boolean, onMore: () -> Unit, orbitName: String,
    actions: MijiaDeviceActions,
) {
    val context = LocalContext.current
    val late = remember { MijiaLate() }
    val direct = actions
    @Suppress("NAME_SHADOWING")
    val actions = remember(direct) {
        MijiaDeviceActions(
            set = { prop, value -> late.send?.invoke(); direct.set(prop, value) },
            run = { action -> late.send?.invoke(); direct.run(action) },
            moveCurtain = { open -> late.send?.invoke(); direct.moveCurtain(open) },
            running = direct.running,
        )
    }
    val tile = keys.first()
    val spec = tile.spec
    val online = tile.online
    // Not read yet: what has no value may still get one.
    val known = read != null || !online
    val plan = remember(spec, keys.map { it.key }) { spec?.let { Plan(it, keys) } }
    val colors = MaterialTheme.colorScheme
    val accent = if (tile.light) LampOn else colors.primary
    val ink = if (tile.light) LampInk else colors.onPrimary
    fun say(p: OrbitMijiaSpec.Prop, value: Any) = mijiaValue(context, p, value, english)
    fun said(p: OrbitMijiaSpec.Prop): String = values[p.id]?.let { say(p, it) }?.ifBlank { null } ?: "—"

    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
    ) {
        fun part(key: String, content: @Composable () -> Unit) = item(key = key) { Box(Modifier.padding(top = 12.dp)) { content() } }

        item(key = "header") {
            Header(keys, plan, values, moving, english, known, accent, actions)
        }
        if (!online) part("offline") { MijiaNote(stringResource(R.string.orbit_mijia_detail_offline)) }
        else if (read == false) part("unread") { MijiaNote(stringResource(R.string.orbit_mijia_detail_unread)) }
        if (plan == null) {
            part("unknown") { if (unknown) MijiaNote(stringResource(R.string.orbit_mijia_detail_unknown)) else OrbitDelayedSpinner() }
            return@LazyColumn
        }
        plan.faults.forEach { fault ->
            val value = values[fault.id]
            if ((value as? Number)?.toLong() ?: 0L != 0L) part("fault_" + fault.id) {
                Surface(color = colors.errorContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(orbitIcon("triangle-alert"), null, Modifier.size(20.dp), tint = colors.onErrorContainer)
                        Spacer(Modifier.width(12.dp))
                        Text(say(fault, value!!).ifBlank { stringResource(R.string.orbit_mijia_fault) }, style = MaterialTheme.typography.bodyLarge, color = colors.onErrorContainer)
                    }
                }
            }
        }

        if (plan.keys.isNotEmpty()) part("keys") {
            MijiaCard {
                plan.keys.forEach { (key, prop) -> SettingRow(prop, key.name.removePrefix(key.device.name + " · "), values[prop.id], known, online, english) { actions.set(prop, it) } }
            }
        }
        if (plan.place != null || plan.motor != null) part("curtain") { Curtain(tile, plan, values, accent, online, actions) }
        plan.goal?.let { p ->
            part("goal") {
                MijiaCard {
                    val range = p.range!!
                    MijiaStepper(OrbitMijiaHome.brief(p.name), number(values[p.id]), range[0].toFloat()..range[1].toFloat(),
                        range[2].toFloat().takeIf { it > 0f } ?: 1f, { say(p, OrbitMijiaHome.snapped(p, it) ?: it) }, online, late) { at ->
                        OrbitMijiaHome.snapped(p, at)?.let { direct.set(p, it) }
                    }
                }
            }
        }
        if (plan.previous != null || plan.play != null || plan.pause != null || plan.next != null) part("play") { Player(plan, values, online, actions) }
        if (plan.bars.isNotEmpty() || plan.warmth != null || plan.color != null) part("bars") {
            MijiaCard {
                Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    plan.bars.forEach { p -> PropBar(p, OrbitMijiaHome.brief(p.name), values[p.id], barIcon(p.key), accent, online, english, onSet = { actions.set(p, it) }) }
                    plan.warmth?.let { p -> PropBar(p, OrbitMijiaHome.brief(p.name), values[p.id], null, accent, online, english, scale = true, onSet = { actions.set(p, it) }) }
                    plan.color?.let { p ->
                        Column {
                            Text(OrbitMijiaHome.brief(p.name), style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(4.dp))
                            MijiaColors((values[p.id] as? Number)?.toLong(), online) { actions.set(p, it) }
                        }
                    }
                }
            }
        }
        listOfNotNull(plan.mode, plan.speed).forEach { p ->
            part("choice_" + p.id) {
                if (p.options.isEmpty()) MijiaCard { PropBar(p, OrbitMijiaHome.brief(p.name), values[p.id], "wind", accent, online, english, onSet = { actions.set(p, it) }) }
                else MijiaCard(OrbitMijiaHome.brief(p.name)) {
                    MijiaPills(p.options.map { Triple(it.value, it.name, if (p === plan.mode) modeIcon(it.english) else null) },
                        (values[p.id] as? Number)?.toLong(), accent, ink, online) { actions.set(p, it) }
                }
            }
        }
        // Offline, nothing more will be read.
        if (plan.spaceAll != null) space(plan, values).let { room -> if (room != null || online) part("space") { Space(room, accent, known) } }
        if (online && (plan.down != null || plan.up != null)) part("speeds") {
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOfNotNull(plan.down?.let { "arrow-down" to it }, plan.up?.let { "arrow-up" to it }).forEach { (icon, p) ->
                    val rate = values[p.id]?.let { OrbitMijiaHome.bytes(p, it) }?.let { OrbitMijiaHome.size(it) + "/s" } ?: said(p)
                    MijiaStat(icon, OrbitMijiaHome.brief(p.name), rate, Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
        // A reading that never came says nothing.
        plan.stats.filter { !known || it.id in values }.chunked(2).forEach { pair ->
            part("stat_" + pair.first().id) {
                Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    pair.forEach { p -> MijiaStat(Plan.READINGS.getValue(p.key), OrbitMijiaHome.brief(p.name), said(p), Modifier.weight(1f).fillMaxHeight()) }
                }
            }
        }
        if (spec!!.kind == "router" && online) peers(plan, values, peers, peersRead, peersOld)

        val settings = plan.settings.filter { it.id in values || !known || it.format == "bool" || it.options.isNotEmpty() || it.range != null }
        if (settings.isNotEmpty()) part("settings") {
            MijiaCard(stringResource(R.string.orbit_mijia_settings)) {
                settings.forEach { p -> SettingRow(p, plan.name(p), values[p.id], known, online, english) { actions.set(p, it) } }
            }
        }
        val facts = plan.facts.filter { p -> if (!known) p.format != "string" else values[p.id]?.let { readable(say(p, it)) } == true }
        if (facts.isNotEmpty()) part("facts") {
            MijiaCard(stringResource(R.string.orbit_mijia_facts)) { facts.forEach { p -> MijiaValueRow(plan.name(p), said(p)) } }
        }
        if (plan.actions.isNotEmpty()) part("actions") {
            MijiaCard(stringResource(R.string.orbit_mijia_actions)) { Actions(plan.actions, online, actions) }
        }
        if (plan.made.isNotEmpty() || plan.madeActions.isNotEmpty()) {
            part("more") { TextButton(onClick = onMore) { Text(stringResource(if (more) R.string.orbit_mijia_less else R.string.orbit_mijia_more)) } }
            if (more) part("made") {
                MijiaCard {
                    plan.made.filter { it.write || !known || it.id in values }.forEach { p ->
                        if (p.write) SettingRow(p, plan.name(p), values[p.id], known, online, english) { actions.set(p, it) }
                        else MijiaValueRow(plan.name(p), said(p))
                    }
                    if (plan.madeActions.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Actions(plan.madeActions, online, actions)
                    }
                }
            }
        }
        if (plan.empty) part("empty") { MijiaNote(stringResource(R.string.orbit_mijia_detail_empty)) }
        if (plan.detailed) part("ask") { MijiaNote(stringResource(R.string.orbit_mijia_ask_orbit, orbitName)) }
    }
}

private fun number(value: Any?): Float? = (value as? Number)?.toFloat()

/** Whether a text reading is for people: lists and codes for machines are not. */
private fun readable(text: String) = text.isNotBlank() && text.length <= 40 && text.first() !in "[{"

@Composable
private fun Header(keys: List<OrbitMijiaHome.Tile>, plan: Plan?, values: Map<String, Any>, moving: Boolean?, english: Boolean, known: Boolean,
    accent: androidx.compose.ui.graphics.Color, actions: MijiaDeviceActions) {
    val tile = keys.first()
    val device = tile.device
    val on = tile.on(values)
    val context = LocalContext.current
    val state = when {
        tile.online && tile.switch != null && on == null -> if (known) stringResource(R.string.orbit_mijia_unknown) else ""
        keys.size > 1 && tile.online -> ""
        // Its speeds and what is connected are told below, and read at other times.
        tile.kind == "router" && tile.online -> ""
        else -> mijiaState(context, tile, values, moving, english)
    }
    Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        MijiaBadge(mijiaIcon(tile.kind), accent.takeIf { tile.online && on == true && keys.size == 1 }, 56)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(if (keys.size > 1) device.name else tile.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val line = listOf(tile.room, state).filter { it.isNotEmpty() }.joinToString(" · ")
            if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            plan?.battery?.let { p ->
                val level = values[p.id] as? Number ?: return@let
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val charging = plan.charging?.let { (values[it.id] as? Number)?.toInt() == 1 } == true
                    val tint = if (level.toInt() <= 20 && !charging) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    Icon(orbitIcon(if (charging) "battery-charging" else "battery-medium"), null, Modifier.size(18.dp), tint = tint)
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.orbit_mijia_battery, level.toInt()), style = MaterialTheme.typography.bodySmall, color = tint)
                }
            }
        }
        val switch = plan?.switch
        if (switch != null && tile.online) {
            Spacer(Modifier.width(12.dp))
            val icon = if (tile.light) "lightbulb" else "power"
            if (on != null) RoundSwitch(on, icon, tile.name, tile.light, 56) { actions.set(switch, it) }
            else if (known) BothWays({ actions.set(switch, it) }, R.string.orbit_mijia_turn_on, R.string.orbit_mijia_turn_off) { open ->
                RoundButton("ellipsis", stringResource(R.string.orbit_mijia_unknown_choose, tile.name), open)
            }
        }
    }
}

@Composable
private fun PropBar(p: OrbitMijiaSpec.Prop, label: String, value: Any?, icon: String?, accent: androidx.compose.ui.graphics.Color, enabled: Boolean, english: Boolean,
    tall: Boolean = true, scale: Boolean = false, onSet: (Any) -> Unit) {
    val context = LocalContext.current
    val range = p.range!!
    MijiaBar(label, number(value), range[0].toFloat()..range[1].toFloat(), { mijiaValue(context, p, OrbitMijiaHome.snapped(p, it) ?: it, english) },
        icon, accent, enabled, tall, if (scale) Warmth else null) { at -> OrbitMijiaHome.snapped(p, at)?.let(onSet) }
}

/** A curtain shows where it is; once moved, where it is going until it gets there. */
@Composable
private fun Curtain(tile: OrbitMijiaHome.Tile, plan: Plan, values: Map<String, Any>, accent: androidx.compose.ui.graphics.Color, enabled: Boolean, actions: MijiaDeviceActions) =
    MijiaCard {
        val place = plan.place
        val now = number((plan.placeNow ?: place)?.let { values[it.id] })
        val target = number(place?.let { values[it.id] })
        var sent by remember { mutableStateOf<Float?>(null) }
        LaunchedEffect(sent) {
            if (sent != null) {
                delay(CURTAIN_MS)
                sent = null
            }
        }
        // It got there, or did not take the change.
        LaunchedEffect(now, target) { if (sent != null && (now == sent || target != sent)) sent = null }
        if (place != null) {
            val range = place.range!!
            MijiaBar(stringResource(R.string.orbit_mijia_curtain_place), sent ?: now, range[0].toFloat()..range[1].toFloat(), { "${Math.round(it)}%" },
                "blinds", accent, enabled) { at ->
                OrbitMijiaHome.snapped(place, at)?.let {
                    actions.set(place, it)
                    sent = number(it)
                }
            }
            Spacer(Modifier.height(14.dp))
        }
        val moves = tile.spec?.let { OrbitMijiaHome.curtainMove(it, true) != null && OrbitMijiaHome.curtainMove(it, false) != null } == true
        val orders = plan.motor?.options.orEmpty().map { it.english.trim().lowercase() to it }
        val stop = orders.firstOrNull { it.first == "pause" || it.first == "stop" }?.second
        // Whatever else its motor can do keeps its own name.
        val others = orders.filter { (word, option) -> option !== stop && !(moves && (word == "open" || word == "close")) }
        val buttons = buildList<Triple<String, String, () -> Unit>> {
            if (moves) add(Triple("chevrons-left-right", stringResource(R.string.orbit_mijia_curtain_open)) { actions.moveCurtain(true) })
            if (stop != null) add(Triple("pause", stringResource(R.string.orbit_mijia_curtain_stop)) { actions.set(plan.motor!!, stop.value) })
            if (moves) add(Triple("chevrons-right-left", stringResource(R.string.orbit_mijia_curtain_shut)) { actions.moveCurtain(false) })
            others.forEach { (word, option) -> add(Triple(motorIcon(word), option.name) { actions.set(plan.motor!!, option.value) }) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            buttons.chunked(if (buttons.size == 4) 4 else 3).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    line.forEach { (icon, label, go) -> MijiaBigButton(icon, label, enabled) { sent = null; go() } }
                }
            }
        }
    }

@Composable
private fun Player(plan: Plan, values: Map<String, Any>, enabled: Boolean, actions: MijiaDeviceActions) = MijiaCard {
    // 1 is "playing" in the MIoT standard; without it both ways are offered.
    val playing = plan.state?.let { values[it.id] as? Number }?.let { it.toInt() == 1 }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOfNotNull(
            plan.previous?.let { "skip-back" to it },
            plan.play?.takeIf { playing != true || plan.pause == null }?.let { "play" to it },
            plan.pause?.takeIf { playing != false || plan.play == null }?.let { "pause" to it },
            plan.stop?.let { "square" to it },
            plan.next?.let { "skip-forward" to it },
        ).forEach { (icon, action) -> MijiaBigButton(icon, action.name, enabled && !actions.running(action)) { actions.run(action) } }
    }
}

/** Used, all and free, in bytes; null while they are not known. */
private fun space(plan: Plan, values: Map<String, Any>): Triple<Double, Double, Double>? {
    fun size(p: OrbitMijiaSpec.Prop?): Double? = p?.let { values[it.id]?.let { v -> OrbitMijiaHome.bytes(p, v) } }
    val all = size(plan.spaceAll)?.takeIf { it > 0 } ?: return null
    val free = size(plan.spaceFree)
    val used = size(plan.spaceUsed) ?: free?.let { (all - it).coerceAtLeast(0.0) } ?: return null
    return Triple(used, all, free ?: (all - used).coerceAtLeast(0.0))
}

@Composable
private fun Space(space: Triple<Double, Double, Double>?, accent: androidx.compose.ui.graphics.Color, known: Boolean) = MijiaCard(stringResource(R.string.orbit_mijia_space)) {
    if (space == null) {
        Text(stringResource(if (known) R.string.orbit_mijia_space_unread else R.string.orbit_mijia_reading), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return@MijiaCard
    }
    val (used, all, free) = space
    val part = (used / all).toFloat().coerceIn(0f, 1f)
    Row(verticalAlignment = Alignment.Bottom) {
        FlowRow(Modifier.weight(1f)) {
            Text(OrbitMijiaHome.size(used), Modifier.padding(end = 8.dp), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.orbit_mijia_space_of, OrbitMijiaHome.size(all)), Modifier.align(Alignment.Bottom).padding(bottom = 6.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("${Math.round(part * 100)}%", Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.titleMedium)
    }
    Spacer(Modifier.height(12.dp))
    MijiaMeter(part, if (part >= 0.9f) MaterialTheme.colorScheme.error else accent)
    Spacer(Modifier.height(10.dp))
    Text(stringResource(R.string.orbit_mijia_space_free, OrbitMijiaHome.size(free)), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** What is connected to a router, as one card with a row for each. [old]: this is an older list, for no newer one could be read. */
private fun LazyListScope.peers(plan: Plan, values: Map<String, Any>, all: List<OrbitMijiaRouter.Peer>?, read: Boolean?, old: Boolean) {
    // That nothing was connected before says nothing of now.
    val peers = all?.takeUnless { it.isEmpty() && (old || read == null) }
    val count = peers?.size ?: plan.connected?.let { (values[it.id] as? Number)?.toInt() }
    item(key = "peers") {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 22.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            MijiaTitle(stringResource(R.string.orbit_mijia_peers), Modifier.weight(1f))
            if (count != null) Text(stringResource(R.string.orbit_mijia_peers_count, count), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (peers.isNullOrEmpty()) {
        item(key = "peers_none") {
            if (peers == null && read == null) OrbitDelayedSpinner()
            else MijiaNote(stringResource(if (peers == null) R.string.orbit_mijia_peers_unread else R.string.orbit_mijia_peers_none))
        }
        return
    }
    if (old) item(key = "peers_stale") { Box(Modifier.padding(start = 4.dp, bottom = 8.dp)) { MijiaNote(stringResource(R.string.orbit_mijia_peers_stale)) } }
    itemsIndexed(peers, key = { _, p -> "peer_" + p.mac }) { i, peer ->
        val top = if (i == 0) 24.dp else 0.dp
        val bottom = if (i == peers.lastIndex) 24.dp else 0.dp
        Surface(color = settingsCardColor(false), shape = RoundedCornerShape(top, top, bottom, bottom), modifier = Modifier.fillMaxWidth()) { PeerRow(peer) }
    }
}

@Composable
private fun PeerRow(peer: OrbitMijiaRouter.Peer) = Row(
    Modifier.semantics(mergeDescendants = true) {}.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
    MijiaBadge(peerIcon(peer), size = 40)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
        Text(peer.name.ifEmpty { stringResource(R.string.orbit_mijia_peer_unnamed) }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val link = when (peer.link) {
            OrbitMijiaRouter.Link.WIRED -> stringResource(R.string.orbit_mijia_wired)
            OrbitMijiaRouter.Link.WIFI_2_4 -> "2.4G"
            OrbitMijiaRouter.Link.WIFI_5 -> "5G"
            OrbitMijiaRouter.Link.WIFI -> "Wi-Fi"
            null -> ""
        }
        Text(listOf(link, peer.ip.ifEmpty { peer.mac }).filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    // Only what is busy now: the usual few bytes are noise.
    if (peer.down + peer.up >= 1000) {
        Spacer(Modifier.width(12.dp))
        Column(horizontalAlignment = Alignment.End) {
            Rate("arrow-down", stringResource(R.string.orbit_mijia_down), peer.down)
            Rate("arrow-up", stringResource(R.string.orbit_mijia_up), peer.up)
        }
    }
}

@Composable
private fun Rate(icon: String, label: String, bytes: Long) = Row(verticalAlignment = Alignment.CenterVertically) {
    Icon(orbitIcon(icon), label, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.width(3.dp))
    Text(OrbitMijiaHome.size(bytes.toDouble()) + "/s", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun peerIcon(peer: OrbitMijiaRouter.Peer): String {
    peer.device?.let { return mijiaIcon(OrbitMijiaSpec.kindOf(it.type)) }
    fun has(vararg words: String) = words.any { it in peer.hint }
    return when {
        has("phone", "iphone", "redmi-k", "redmi-n", "galaxy", "pixel", "huawei", "honor", "oppo", "vivo", "oneplus") -> "smartphone"
        has("ipad", "_pad", "-pad", "tablet") -> "tablet"
        has("macbook", "laptop", "notebook", "desktop", "windows", "-pc", "_pc", "computer") -> "laptop"
        has("watch", "band") -> "watch"
        has("_tv", "-tv", "mitv", "tvbox", "television") -> "tv"
        has("printer") -> "printer"
        peer.link == OrbitMijiaRouter.Link.WIRED -> "cable"
        else -> "wifi"
    }
}

@Composable
private fun Actions(all: List<OrbitMijiaSpec.Action>, enabled: Boolean, actions: MijiaDeviceActions) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        all.forEach { action ->
            val can = enabled && !actions.running(action)
            Box(
                Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = if (can) 0.14f else 0.06f))
                    .clickable(enabled = can, role = Role.Button) { actions.run(action) }.heightIn(min = 48.dp).padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(OrbitMijiaHome.brief(action.name), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (can) 1f else 0.5f))
            }
        }
    }

/** One thing to set. [known]: the first reading ended, so what still has no value has none to show. */
@Composable
private fun SettingRow(p: OrbitMijiaSpec.Prop, label: String, value: Any?, known: Boolean, enabled: Boolean, english: Boolean, onSet: (Any) -> Unit) {
    val range = p.range
    when {
        p.format == "bool" && value is Boolean -> MijiaSwitchRow(label, value, enabled, onSet)
        // Not read yet: neither on nor off.
        p.format == "bool" && p.read && !known -> MijiaValueRow(label, "—")
        p.format == "bool" -> MijiaChoiceRow(label, listOf(true to stringResource(R.string.orbit_mijia_turn_on), false to stringResource(R.string.orbit_mijia_turn_off)),
            null, enabled, onSet)
        p.options.isNotEmpty() -> MijiaChoiceRow(label, p.options.map { it.value to it.name }, (value as? Number)?.toLong(), enabled, onSet)
        p.key == "color" && p.whole && range != null && range[1].toLong() >= 0xFFFFFFL -> Column(Modifier.padding(vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            MijiaColors((value as? Number)?.toLong(), enabled, onSet)
        }
        p.read && range != null && range[1] > range[0] -> Box(Modifier.padding(vertical = 8.dp)) {
            PropBar(p, label, value, null, MaterialTheme.colorScheme.primary, enabled, english, tall = false, onSet = onSet)
        }
        else -> MijiaValueRow(label, value?.let { mijiaValue(LocalContext.current, p, it, english) }?.ifBlank { null } ?: "—")
    }
}

private fun barIcon(key: String): String = when (key) {
    "brightness" -> "sun"
    "volume" -> "volume-2"
    else -> "droplets"
}

private fun motorIcon(word: String): String = when (word) {
    "open" -> "chevrons-left-right"
    "close" -> "chevrons-right-left"
    "up", "rise" -> "chevron-up"
    "down", "fall" -> "chevron-down"
    "pause", "stop" -> "pause"
    "auto" -> "sparkles"
    else -> "circle-dot"
}

private fun modeIcon(english: String): String? {
    val word = english.trim().lowercase()
    return when {
        word.startsWith("auto") || word == "smart" -> "sparkles"
        word == "cool" -> "snowflake"
        word == "heat" || word == "warmth" -> "flame"
        word == "dry" || word.startsWith("constant") -> "droplets"
        word == "fan" || word == "air-dry" -> "wind"
        word == "sleep" || word.startsWith("night") -> "moon"
        word == "strong" || word == "turbo" -> "zap"
        word == "lighting" || word == "day" -> "sun"
        word == "tv" || word == "movie" -> "tv"
        word == "reading" -> "book-open"
        else -> null
    }
}

/** A reading in the user's words: a sensor's yes or no says what it found. Blank for a number that means nothing. */
internal fun mijiaValue(context: Context, prop: OrbitMijiaSpec.Prop, value: Any, english: Boolean): String {
    val yes = value as? Boolean
        ?: (value as? Number)?.takeIf { prop.key == "occupancy-status" && prop.options.isEmpty() }?.let { it.toLong() != 0L }
    if (yes == null || prop.write) {
        if (value is Number && prop.options.isNotEmpty() && prop.options.none { it.value == value.toLong() }) return ""
        return prop.show(OrbitMijiaHome.rounded(value), english)
    }
    val (whenYes, whenNo) = when (prop.key) {
        "contact-state" -> R.string.orbit_mijia_contact_shut to R.string.orbit_mijia_contact_open
        "occupancy-status" -> R.string.orbit_mijia_someone to R.string.orbit_mijia_no_one
        "motion-state" -> R.string.orbit_mijia_motion to R.string.orbit_mijia_still
        "submersion-state" -> R.string.orbit_mijia_wet to R.string.orbit_mijia_dry
        else -> R.string.orbit_mijia_yes to R.string.orbit_mijia_no
    }
    return context.getString(if (yes) whenYes else whenNo)
}
