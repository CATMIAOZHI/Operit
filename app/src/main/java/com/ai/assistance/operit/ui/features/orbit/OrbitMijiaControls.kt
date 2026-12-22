@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.delay

// The parts the page of one Mi Home device is made of.

internal val LampOn = Color(0xFFF6BD45)
internal val LampInk = Color(0xFF3B2A00)

/** From candle light to a cloudy sky. */
internal val Warmth = Brush.horizontalGradient(listOf(Color(0xFFFFB35C), Color(0xFFFFF1DC), Color(0xFFBFDcFF)))

/** In the order of the names in orbit_mijia_colors. */
private val swatches = listOf(0xFFFFFFL, 0xFF3B30L, 0xFF9500L, 0xFFD60AL, 0x34C759L, 0x0A84FFL, 0xAF52DEL, 0xFF5CA8L)

@Composable
internal fun MijiaCard(title: String? = null, content: @Composable ColumnScope.() -> Unit) =
    Surface(color = settingsCardColor(false), shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            if (title != null) {
                MijiaTitle(title)
                Spacer(Modifier.height(10.dp))
            }
            content()
        }
    }

@Composable
internal fun MijiaTitle(text: String, modifier: Modifier = Modifier) = Text(text, modifier.semantics { heading() },
    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** A round symbol, tinted with [accent] when the thing is on. */
@Composable
internal fun MijiaBadge(icon: String, accent: Color? = null, size: Int = 44) = Box(
    Modifier.size(size.dp).clip(CircleShape).background(accent?.copy(alpha = 0.22f) ?: MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
    contentAlignment = Alignment.Center,
) { Icon(orbitIcon(icon), null, Modifier.size((size / 2).dp), tint = MaterialTheme.colorScheme.onSurface) }

/**
 * A thick bar to drag. The device is told once the finger lets go; [text] says where the finger is.
 * With [scale] the bar shows its colors and a knob instead of filling up.
 */
@Composable
internal fun MijiaBar(label: String, value: Float?, range: ClosedFloatingPointRange<Float>, text: (Float) -> String, icon: String?,
    accent: Color, enabled: Boolean, tall: Boolean = true, scale: Brush? = null, onDone: (Float) -> Unit) {
    var drag by remember(label) { mutableStateOf<Float?>(null) }
    val at = drag ?: value
    val shown = at?.let(text) ?: "—"
    val colors = MaterialTheme.colorScheme
    val high = if (!tall) 30.dp else if (scale != null) 40.dp else 54.dp
    Column(Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = if (tall) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.width(12.dp))
            Text(shown, style = if (tall) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                fontWeight = if (tall) FontWeight.SemiBold else null, color = if (tall) colors.onSurface else colors.onSurfaceVariant)
        }
        Spacer(Modifier.height(if (tall) 10.dp else 2.dp))
        val state = remember(range.start, range.endInclusive) { SliderState((at ?: range.start).coerceIn(range), trackRange = range) }
        state.value = (at ?: range.start).coerceIn(range)
        Slider(
            state = state,
            onValueChange = { drag = it },
            onValueChangeFinished = {
                drag?.let(onDone)
                drag = null
            },
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = label; stateDescription = shown },
            thumb = {
                if (scale == null) Spacer(Modifier.size(1.dp))
                else Box(Modifier.size(32.dp).clip(CircleShape).background(Color.White).border(3.dp, colors.onSurface.copy(alpha = 0.55f), CircleShape))
            },
            track = {
                val part = ((it.value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)
                val shape = RoundedCornerShape(if (tall) 18.dp else 10.dp)
                Box(
                    Modifier.fillMaxWidth().height(high).clip(shape)
                        .then(if (scale != null) Modifier.background(scale) else Modifier.background(colors.onSurface.copy(alpha = 0.07f))),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (scale == null) {
                        if (at != null) Box(Modifier.fillMaxHeight().fillMaxWidth(part).clip(shape).background(accent.copy(alpha = 0.55f)))
                        if (icon != null) Icon(orbitIcon(icon), null, Modifier.padding(start = 16.dp).size(22.dp), tint = colors.onSurface)
                    }
                }
            },
        )
    }
}

/** A change still waiting for more taps; whatever else is done sends it first, so the device gets both in order. */
internal class MijiaLate {
    var send: (() -> Unit)? = null
}

/** A value set step by step, such as a temperature. Quick taps are sent as one change. */
@Composable
internal fun MijiaStepper(label: String, value: Float?, range: ClosedFloatingPointRange<Float>, step: Float, text: (Float) -> String,
    enabled: Boolean, late: MijiaLate, onDone: (Float) -> Unit) {
    var wanted by remember(label) { mutableStateOf<Float?>(null) }
    val done by rememberUpdatedState(onDone)
    fun send() {
        val to = wanted ?: return
        wanted = null
        done(to)
    }
    LaunchedEffect(wanted) {
        if (wanted == null) return@LaunchedEffect
        delay(700)
        send()
    }
    DisposableEffect(label, late) {
        late.send = ::send
        onDispose {
            // Closing the page does not lose the last taps.
            send()
            late.send = null
        }
    }
    val at = wanted ?: value
    fun move(by: Float) { wanted = ((at ?: range.start) + by).coerceIn(range) }
    Column(Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f), horizontalAlignment = Alignment.CenterHorizontally) {
        MijiaTitle(label)
        Spacer(Modifier.height(6.dp))
        val shown: @Composable (Modifier) -> Unit = { modifier ->
            Text(at?.let(text) ?: "—", modifier.semantics { liveRegion = LiveRegionMode.Polite }, textAlign = TextAlign.Center,
                style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // With large letters the value goes above the buttons.
            val above = maxWidth - 112.dp < with(LocalDensity.current) { 130.sp.toDp() }
            Column {
                if (above) {
                    shown(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    MijiaRound("minus", stringResource(R.string.orbit_mijia_less_of, label), enabled && at != null && at > range.start, 56) { move(-step) }
                    if (above) Spacer(Modifier.weight(1f)) else shown(Modifier.weight(1f))
                    MijiaRound("plus", stringResource(R.string.orbit_mijia_more_of, label), enabled && at != null && at < range.endInclusive, 56) { move(step) }
                }
            }
        }
    }
}

@Composable
internal fun MijiaRound(icon: String, label: String, enabled: Boolean, size: Int = 52, accent: Color? = null, onClick: () -> Unit) = Box(
    Modifier.size(size.dp).clip(CircleShape).background(accent ?: MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label }.alpha(if (enabled) 1f else 0.35f),
    contentAlignment = Alignment.Center,
) { Icon(orbitIcon(icon), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurface) }

/** A button with its name below the symbol, one of a few side by side. */
@Composable
internal fun RowScope.MijiaBigButton(icon: String, label: String, enabled: Boolean, onClick: () -> Unit) = Column(
    Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 68.dp).padding(horizontal = 6.dp, vertical = 10.dp)
        .alpha(if (enabled) 1f else 0.5f),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
) {
    Icon(orbitIcon(icon), null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface)
    Spacer(Modifier.height(6.dp))
    Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** A few choices side by side, one of them on. */
@Composable
internal fun MijiaPills(options: List<Triple<Any, String, String?>>, now: Any?, accent: Color, ink: Color, enabled: Boolean, onSet: (Any) -> Unit) =
    FlowRow(Modifier.selectableGroup().alpha(if (enabled) 1f else 0.5f), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, name, icon) ->
            val on = value == now
            val back by animateColorAsState(if (on) accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), label = "pill")
            val front = if (on) ink else MaterialTheme.colorScheme.onSurface
            Row(
                Modifier.clip(RoundedCornerShape(16.dp)).background(back)
                    .selectable(on, enabled = enabled, role = Role.RadioButton) { onSet(value) }
                    .heightIn(min = 48.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (icon != null) {
                    Icon(orbitIcon(icon), null, Modifier.size(18.dp), tint = front)
                    Spacer(Modifier.width(8.dp))
                }
                Text(name, style = MaterialTheme.typography.labelLarge, color = front)
            }
        }
    }

/** One reading, large; two of them fit side by side. */
@Composable
internal fun MijiaStat(icon: String, label: String, value: String, modifier: Modifier) = Surface(
    color = settingsCardColor(false), shape = RoundedCornerShape(24.dp), modifier = modifier) {
    Column(Modifier.semantics(mergeDescendants = true) {}.padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon(icon), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(8.dp))
        // With large letters the unit goes below the number.
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

private val row = Modifier.fillMaxWidth().heightIn(min = 52.dp)

@Composable
internal fun MijiaValueRow(label: String, value: String) = Row(row.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
    Text(label, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.width(16.dp))
    Text(value, Modifier.widthIn(max = 200.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun MijiaSwitchRow(label: String, on: Boolean, enabled: Boolean, onSet: (Boolean) -> Unit) =
    Row(Modifier.toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onSet).then(row), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.width(12.dp))
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }

/** A setting with choices: what it is now, and a menu to change it. */
@Composable
internal fun MijiaChoiceRow(label: String, choices: List<Pair<Any, String>>, now: Any?, enabled: Boolean, onSet: (Any) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.clickable(enabled = enabled, role = Role.DropdownList) { open = true }.then(row), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.width(12.dp))
            Text(choices.firstOrNull { it.first == now }?.second ?: stringResource(R.string.orbit_mijia_choose), Modifier.widthIn(max = 180.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(orbitIcon("chevron-down"), null, Modifier.padding(start = 6.dp).size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.align(Alignment.BottomEnd)) {
            OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                choices.forEach { (choice, name) ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        trailingIcon = { if (choice == now) Icon(orbitIcon("check"), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) },
                        onClick = { open = false; onSet(choice) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun MijiaColors(now: Long?, enabled: Boolean, onSet: (Long) -> Unit) {
    val names = stringArrayResource(R.array.orbit_mijia_colors)
    FlowRow(Modifier.selectableGroup().alpha(if (enabled) 1f else 0.5f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        swatches.forEachIndexed { i, rgb ->
            val on = now == rgb
            Box(
                Modifier.size(48.dp).clip(CircleShape).selectable(on, enabled = enabled, role = Role.RadioButton) { onSet(rgb) }
                    .semantics { contentDescription = names[i] },
                contentAlignment = Alignment.Center,
            ) {
                val ring = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                Box(Modifier.size(36.dp).clip(CircleShape).background(Color(0xFF000000L or rgb)).border(if (on) 3.dp else 1.dp, ring, CircleShape))
            }
        }
    }
}

/** How full something is. */
@Composable
internal fun MijiaMeter(part: Float, accent: Color) = Box(
    Modifier.fillMaxWidth().height(16.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))) {
    Box(Modifier.fillMaxHeight().fillMaxWidth(part.coerceIn(0f, 1f)).clip(CircleShape).background(accent))
}
