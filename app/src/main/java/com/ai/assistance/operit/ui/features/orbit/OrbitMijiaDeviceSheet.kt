@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitMijiaBox
import com.ai.assistance.operit.features.orbit.OrbitMijiaHome
import com.ai.assistance.operit.features.orbit.OrbitMijiaSpec
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.delay

private const val DETAIL_REFRESH_MS = 15_000L
/** More choices than this go into a menu. */
private const val MAX_CHIPS = 6
/** In the order of the names in orbit_mijia_colors. */
private val swatches = listOf(0xFFFFFFL, 0xFF3B30L, 0xFF9500L, 0xFFD60AL, 0x34C759L, 0x0A84FFL, 0xAF52DEL, 0xFF5CA8L)

/** One part of a device: what can be seen, set and run in it. */
private class Part(val siid: Int, val key: String, val name: String,
    val props: List<OrbitMijiaSpec.Prop>, val actions: List<OrbitMijiaSpec.Action>)

/** Whether the sheet can show [p] or offer it. */
private fun usable(p: OrbitMijiaSpec.Prop) = p.read || (p.write && (p.format == "bool" || p.options.isNotEmpty()))

private fun parts(spec: OrbitMijiaSpec, more: Boolean): List<Part> {
    val props = spec.props.filter { (it.standard || more) && usable(it) }.groupBy { it.siid }
    val actions = spec.actions.filter { (it.standard || more) && it.inputs.isEmpty() }.groupBy { it.siid }
    return (props.keys + actions.keys).sorted().map { siid ->
        val own = props[siid].orEmpty()
        val does = actions[siid].orEmpty()
        Part(siid, own.firstOrNull()?.serviceKey ?: does.first().serviceKey, own.firstOrNull()?.service ?: does.first().service, own, does)
    }.sortedBy { it.key != spec.kind }
}

/** Everything one device tells and can do, over the Mi Home page. */
@Composable
internal fun OrbitMijiaDeviceSheet(orbit: OrbitProfile, panel: OrbitMijiaPanel, tile: OrbitMijiaHome.Tile, visible: Boolean, onDismiss: () -> Unit) {
    val device = tile.device
    val spec = tile.spec
    var more by rememberSaveable(device.did) { mutableStateOf(false) }
    // Null until a first reading ended.
    var read by remember(device.did, more) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(device.did, spec, more, visible, tile.online) {
        if (spec == null || !visible || !tile.online) return@LaunchedEffect
        while (true) {
            read = panel.readAll(device, spec, more)
            delay(DETAIL_REFRESH_MS)
        }
    }
    val values = panel.values[device.did].orEmpty()
    val shown = remember(spec, more) { spec?.let { parts(it, more) }.orEmpty() }
    val hidden = remember(spec) { spec != null && (spec.props.any { !it.standard && usable(it) } || spec.actions.any { !it.standard && it.inputs.isEmpty() }) }
    val detailed = remember(spec) { spec?.actions.orEmpty().any { it.inputs.isNotEmpty() } }
    val card = settingsCardColor(false)

    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background) {
        LazyColumn(
            Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "header") {
                Row(Modifier.padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(orbitIcon(mijiaIcon(tile.kind)), null, Modifier.size(32.dp))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(device.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val place = listOf(device.home, device.room).filter { it.isNotEmpty() }.joinToString(" · ")
                        if (place.isNotEmpty()) Text(place, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (!tile.online) item(key = "offline") { MijiaNote(stringResource(R.string.orbit_mijia_detail_offline)) }
            else if (read == false) item(key = "unread") { MijiaNote(stringResource(R.string.orbit_mijia_detail_unread)) }
            if (spec == null) {
                item(key = "unknown") {
                    if (device.type in panel.unknown) MijiaNote(stringResource(R.string.orbit_mijia_detail_unknown)) else OrbitDelayedSpinner()
                }
                return@LazyColumn
            }
            if (shown.isEmpty()) item(key = "empty") { MijiaNote(stringResource(R.string.orbit_mijia_detail_empty)) }
            items(shown, key = { "p_" + it.siid }) { part ->
                PartCard(panel, device, spec, part, values, known = read != null || !tile.online, enabled = tile.online, card)
            }
            if (hidden) item(key = "more") {
                TextButton(onClick = { more = !more }) {
                    Text(stringResource(if (more) R.string.orbit_mijia_less else R.string.orbit_mijia_more))
                }
            }
            if (detailed) item(key = "ask") { MijiaNote(stringResource(R.string.orbit_mijia_ask_orbit, orbit.name)) }
        }
    }
}

/** [known]: the first reading ended, so what still has no value has none to show. */
@Composable
private fun PartCard(panel: OrbitMijiaPanel, device: OrbitMijiaBox.Device, spec: OrbitMijiaSpec, part: Part, values: Map<String, Any>,
    known: Boolean, enabled: Boolean, color: Color) {
    val rows = part.props.filter { it.write || !known || it.id in values }
    if (rows.isEmpty() && part.actions.isEmpty()) return
    Surface(color = color, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 8.dp)) {
            if (rows.size + part.actions.size > 1 || rows.singleOrNull()?.name != part.name) {
                Text(part.name, Modifier.padding(horizontal = 16.dp, vertical = 6.dp).semantics { heading() },
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            rows.forEach { prop ->
                PropRow(prop, values[prop.id], known, enabled, panel.english) { value ->
                    panel.set(listOf(OrbitMijiaBox.Change(device, spec, listOf(prop to value))))
                }
            }
            if (part.actions.isNotEmpty()) {
                FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    part.actions.forEach { action ->
                        val can = enabled && "${device.did}/${action.id}" !in panel.running
                        Surface(onClick = { panel.run(device, spec, action) }, enabled = can, shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = if (can) 0.14f else 0.06f)) {
                            Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
                                Text(action.name, style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (can) 1f else 0.5f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PropRow(prop: OrbitMijiaSpec.Prop, value: Any?, known: Boolean, enabled: Boolean, english: Boolean, onSet: (Any) -> Unit) {
    val context = LocalContext.current
    val range = prop.range
    val label: @Composable (Modifier) -> Unit = { m -> Text(prop.name, m, style = MaterialTheme.typography.bodyLarge) }
    val row = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp)
    when {
        // Not read yet: neither on nor off. Read without an answer: both are offered below.
        prop.write && prop.format == "bool" && prop.read && (value is Boolean || !known) -> {
            val on = value == true
            Row((if (value == null) Modifier else Modifier.toggleable(on, enabled = enabled, role = Role.Switch) { onSet(it) }).then(row),
                verticalAlignment = Alignment.CenterVertically) {
                label(Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                if (value == null) Text("—", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else Switch(checked = on, onCheckedChange = null, enabled = enabled)
            }
        }
        prop.write && (prop.format == "bool" || prop.options.isNotEmpty()) -> {
            val choices: List<Pair<Any, String>> = if (prop.format == "bool") listOf(true, false).map { it to prop.show(it, english) }
                else prop.options.map { it.value to it.name }
            val now = (value as? Number)?.toLong()
            if (choices.size > MAX_CHIPS) Choice(prop.name, choices, now, enabled, row, onSet)
            else Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                label(Modifier)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    choices.forEach { (choice, name) ->
                        FilterChip(selected = choice == now, onClick = { onSet(choice) }, enabled = enabled, label = { Text(name) })
                    }
                }
            }
        }
        prop.write && prop.key == "color" && prop.whole && range != null && range[1].toLong() >= 0xFFFFFFL ->
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                label(Modifier)
                val names = stringArrayResource(R.array.orbit_mijia_colors)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    swatches.forEachIndexed { i, rgb ->
                        val on = (value as? Number)?.toLong() == rgb
                        Box(
                            Modifier.size(48.dp).clip(CircleShape).selectable(on, enabled = enabled, role = Role.RadioButton) { onSet(rgb) }
                                .semantics { contentDescription = names[i] },
                            contentAlignment = Alignment.Center,
                        ) {
                            val ring = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                            Box(Modifier.size(34.dp).clip(CircleShape).background(Color(0xFF000000L or rgb)).border(if (on) 3.dp else 1.dp, ring, CircleShape))
                        }
                    }
                }
            }
        prop.write && prop.read && range != null && range[1] > range[0] -> {
            // Where the finger is while it drags; the device is told once it lets go.
            var drag by remember(prop.id) { mutableStateOf<Float?>(null) }
            val at = drag?.let { OrbitMijiaHome.snapped(prop, it) } ?: value
            val text = at?.let { mijiaValue(context, prop, it, english) } ?: "—"
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    label(Modifier.weight(1f))
                    Spacer(Modifier.width(12.dp))
                    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val low = range[0].toFloat()
                val high = range[1].toFloat()
                Slider(
                    value = (drag ?: (value as? Number)?.toFloat() ?: low).coerceIn(low, high),
                    onValueChange = { drag = it },
                    onValueChangeFinished = {
                        drag?.let { OrbitMijiaHome.snapped(prop, it) }?.let(onSet)
                        drag = null
                    },
                    valueRange = low..high,
                    enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = prop.name; stateDescription = text },
                )
            }
        }
        prop.read -> Row(row, verticalAlignment = Alignment.CenterVertically) {
            label(Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            Text(value?.let { mijiaValue(context, prop, it, english) }?.ifBlank { null } ?: "—", Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A setting with many choices: what it is now, and a menu to change it. */
@Composable
private fun Choice(name: String, choices: List<Pair<Any, String>>, now: Any?, enabled: Boolean, row: Modifier, onSet: (Any) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.clickable(enabled = enabled, role = Role.DropdownList) { open = true }.then(row), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.width(12.dp))
            Text(choices.firstOrNull { it.first == now }?.second ?: stringResource(R.string.orbit_mijia_choose), Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(orbitIcon("chevron-down"), null, Modifier.padding(start = 4.dp).size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { (choice, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = { if (choice == now) Icon(orbitIcon("check"), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) },
                    onClick = { open = false; onSet(choice) },
                )
            }
        }
    }
}

/** A reading in the user's words: a sensor's yes or no says what it found. */
internal fun mijiaValue(context: Context, prop: OrbitMijiaSpec.Prop, value: Any, english: Boolean): String {
    val yes = value as? Boolean
        ?: (value as? Number)?.takeIf { prop.key == "occupancy-status" && prop.options.isEmpty() }?.let { it.toLong() != 0L }
    if (yes == null || prop.write) return prop.show(OrbitMijiaHome.rounded(value), english)
    val (whenYes, whenNo) = when (prop.key) {
        "contact-state" -> R.string.orbit_mijia_contact_shut to R.string.orbit_mijia_contact_open
        "occupancy-status" -> R.string.orbit_mijia_someone to R.string.orbit_mijia_no_one
        "motion-state" -> R.string.orbit_mijia_motion to R.string.orbit_mijia_still
        "submersion-state" -> R.string.orbit_mijia_wet to R.string.orbit_mijia_dry
        else -> R.string.orbit_mijia_yes to R.string.orbit_mijia_no
    }
    return context.getString(if (yes) whenYes else whenNo)
}
