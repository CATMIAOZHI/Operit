@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.ai.assistance.operit.ui.features.orbit

// FlClash's list rows, form page, selection sheet and rule screens (lib/features/form, lib/ui,
// lib/views/config/rules.dart; GPL-3.0), in Compose and Orbit's colors.

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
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
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyProfile
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyRule
import kotlin.math.abs

/** Where a row sits among its siblings (FlClash's `ItemPosition`): outer corners round, inner ones tight. */
internal enum class ItemPos {
    ONLY, FIRST, MIDDLE, LAST;

    val shape: Shape
        get() {
            val top = if (this == ONLY || this == FIRST) 20.dp else 6.dp
            val bottom = if (this == ONLY || this == LAST) 20.dp else 6.dp
            return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
        }

    companion object {
        fun of(index: Int, count: Int): ItemPos = when {
            count <= 1 -> ONLY
            index == 0 -> FIRST
            index == count - 1 -> LAST
            else -> MIDDLE
        }
    }
}

/** The gap between rows of one group. */
internal val ItemGap = 2.dp

/** A rule row is one height, so a dragged one knows where it lands (FlClash's `ruleItemHeight`). */
internal val RuleRowHeight = 64.dp

/** A group's small heading, as FlClash's `generateSection`. */
@Composable
internal fun DashSection(title: String, modifier: Modifier = Modifier) {
    Text(
        title,
        style = DashText.style(13, FontWeight.SemiBold, MaterialTheme.colorScheme.onSurfaceVariant),
        modifier = modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
    )
}

/** FlClash's `DecorationListItem`: a row of a group, picked rows tinted with a check in front. */
@Composable
internal fun DashListItem(
    pos: ItemPos,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    invalid: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    minHeight: androidx.compose.ui.unit.Dp = 56.dp,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val background = when {
        selected -> c.primary.copy(alpha = if (d.dark) 0.24f else 0.12f).compositeOver(d.card)
        invalid -> c.error.copy(alpha = 0.08f).compositeOver(d.card)
        else -> d.card
    }
    Row(
        modifier.fillMaxWidth().heightIn(min = minHeight).clip(pos.shape).background(background)
            .then(
                if (onClick != null || onLongClick != null) Modifier.combinedClickable(onClick = { onClick?.invoke() }, onLongClick = onLongClick)
                else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center, content = content)
        trailing?.invoke()
    }
}

/** The round check FlClash puts on a picked row; an empty ring while picking others. */
@Composable
internal fun SelectionCheck(checked: Boolean) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    Box(
        Modifier.size(24.dp).clip(CircleShape)
            .background(if (checked) c.primary else Color.Transparent)
            .then(if (checked) Modifier else Modifier.padding(2.dp).clip(CircleShape).background(c.outline).padding(2.dp).clip(CircleShape).background(d.card)),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) Icon(orbitIcon("check"), null, Modifier.size(15.dp), tint = d.onAccent)
    }
}

/** FlClash's `ListItem.options`: a title, the value picked at the end; tapping opens the choices. */
@Composable
internal fun DashOptionItem(
    pos: ItemPos,
    title: String,
    value: String,
    onClick: () -> Unit,
    mono: Boolean = false,
    invalid: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val c = MaterialTheme.colorScheme
    DashListItem(pos, modifier, invalid = invalid, onClick = onClick, trailing = {
        Row(Modifier.widthIn(max = 200.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                value,
                style = DashText.style(15, color = c.onSurfaceVariant).let { if (mono) it.copy(fontFamily = FontFamily.Monospace) else it },
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
            Icon(orbitIcon("chevrons-up-down"), null, Modifier.size(16.dp), tint = c.onSurfaceVariant)
        }
    }) {
        Text(title, style = DashText.style(16), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** FlClash's `FormRow` with a `FormRowTextField`: the title, then the text typed in at the end. */
@Composable
internal fun DashTextFieldItem(
    pos: ItemPos,
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    invalid: Boolean,
    password: Boolean = false,
    onDone: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    DashListItem(pos, invalid = invalid) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(title, style = DashText.style(16, color = if (invalid) c.error else Color.Unspecified), maxLines = 1)
            val style = DashText.style(15, color = c.onSurface).copy(fontFamily = FontFamily.Monospace, textAlign = TextAlign.End)
            BasicTextField(
                value = value,
                onValueChange = { onValueChange(it.replace("\n", "")) },
                singleLine = true,
                textStyle = style,
                cursorBrush = SolidColor(c.primary),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onDone() }),
                visualTransformation = if (password) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                modifier = Modifier.weight(1f).semantics { contentDescription = title },
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterEnd) {
                        if (value.isEmpty()) Text(hint, style = style.copy(color = c.onSurfaceVariant.copy(alpha = 0.6f)), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        inner()
                    }
                },
            )
        }
    }
}

/** A row that turns a setting on or off with a switch at the end. */
@Composable
internal fun DashSwitchItem(pos: ItemPos, title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    DashListItem(pos, onClick = { onChange(!checked) }, trailing = { Switch(checked = checked, onCheckedChange = onChange) }) {
        Text(title, style = DashText.style(16), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (subtitle != null) Text(subtitle, style = DashText.label(), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** FlClash's `ErrorBanner`: why the last save was refused. */
@Composable
internal fun DashErrorBanner(message: String) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.errorContainer).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(orbitIcon("circle-alert"), null, Modifier.size(18.dp), tint = c.onErrorContainer)
        Text(message, style = DashText.style(14, color = c.onErrorContainer))
    }
}

/** A round header button: plain, or filled for the action that saves. */
@Composable
internal fun DashHeaderButton(icon: String, description: String, onClick: () -> Unit, filled: Boolean = false, enabled: Boolean = true) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .background(if (filled) c.primary else d.card)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        val tint = if (filled) d.onAccent else c.onSurface
        Icon(orbitIcon(icon), null, Modifier.size(22.dp), tint = if (enabled) tint else tint.copy(alpha = 0.38f))
    }
}

/** FlClash's `SelectionSheet`: every choice as a row, the one in use checked; tapping picks and closes. */
@Composable
internal fun <T> DashSelectionSheet(
    title: String,
    options: List<T>,
    selected: T?,
    label: @Composable (T) -> String,
    onDismiss: () -> Unit,
    onPick: (T) -> Unit,
    mono: Boolean = false,
) {
    val d = dashColors()
    OrbitModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = d.page,
    ) {
        Text(title, style = DashText.style(20, FontWeight.SemiBold), modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp))
        LazyColumn(
            Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(ItemGap),
        ) {
            itemsIndexed(options) { index, option ->
                val isSelected = option == selected
                DashListItem(
                    ItemPos.of(index, options.size),
                    selected = isSelected,
                    onClick = { onPick(option) },
                    trailing = { if (isSelected) SelectionCheck(true) },
                ) {
                    Text(
                        label(option),
                        style = DashText.style(16, if (isSelected) FontWeight.SemiBold else FontWeight.Normal).let { if (mono) it.copy(fontFamily = FontFamily.Monospace) else it },
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** A press that ends quickly is a tap; a held one, a hold; a held one that then moves, a drag. */
@Composable
internal fun Modifier.tapHoldDrag(
    key: Any?,
    interaction: MutableInteractionSource,
    dragEnabled: Boolean,
    onTap: () -> Unit,
    onHoldStart: () -> Unit,
    onHold: () -> Unit,
    onDragStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
): Modifier {
    // The gesture outlives a recomposition; it always calls what the latest one passed.
    val tap by rememberUpdatedState(onTap)
    val holdStart by rememberUpdatedState(onHoldStart)
    val hold by rememberUpdatedState(onHold)
    val dragStart by rememberUpdatedState(onDragStart)
    val dragBy by rememberUpdatedState(onDrag)
    val dragEnd by rememberUpdatedState(onDragEnd)
    val dragCancel by rememberUpdatedState(onDragCancel)
    return indication(interaction, ripple()).pointerInput(key, dragEnabled) {
    awaitEachGesture {
        val down = awaitFirstDown()
        val press = PressInteraction.Press(down.position)
        interaction.tryEmit(press)
        val quick: Boolean? = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() != null }
        if (quick != null) {
            interaction.tryEmit(if (quick) PressInteraction.Release(press) else PressInteraction.Cancel(press))
            if (quick) tap()
            return@awaitEachGesture
        }
        holdStart()
        var moved = 0f
        var dragging = false
        var settled = false
        val slop = viewConfiguration.touchSlop
        try {
            val ended = drag(down.id) { change ->
                val dy = change.positionChange().y
                moved += dy
                if (!dragging && dragEnabled && abs(moved) > slop) {
                    dragging = true
                    interaction.tryEmit(PressInteraction.Cancel(press))
                    dragStart()
                    dragBy(moved)
                } else if (dragging) {
                    dragBy(dy)
                }
                change.consume()
            }
            settled = true
            when {
                dragging && ended -> dragEnd()
                dragging -> dragCancel()
                else -> {
                    interaction.tryEmit(if (ended) PressInteraction.Release(press) else PressInteraction.Cancel(press))
                    if (ended) hold()
                }
            }
        } finally {
            // The row went away or the gesture was cut off mid-drag: put everything back.
            if (!settled) {
                interaction.tryEmit(PressInteraction.Cancel(press))
                if (dragging) dragCancel()
            }
        }
    }
    }
}

/** The color FlClash gives a rule's target: direct green, refused amber, a group the accent. */
@Composable
private fun targetColor(target: String): Color {
    val d = dashColors()
    return when (target.uppercase()) {
        "DIRECT" -> d.ok
        "REJECT", "REJECT-DROP" -> d.warn
        else -> MaterialTheme.colorScheme.primary
    }
}

/** FlClash's `RuleItem`: the type over its content in a fixed-width face, where it goes at the end. */
@Composable
internal fun DashRuleItem(
    pos: ItemPos,
    rule: OrbitProxyRule,
    targetText: String,
    scopeText: String?,
    selecting: Boolean,
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val invalid = OrbitProxyProfile.ruleIssue(rule.type, rule.value) != null
    val background = when {
        selected -> c.primary.copy(alpha = if (d.dark) 0.24f else 0.12f).compositeOver(d.card)
        invalid -> c.error.copy(alpha = 0.08f).compositeOver(d.card)
        else -> d.card
    }
    Row(
        modifier.fillMaxWidth().height(RuleRowHeight).clip(pos.shape).background(background).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            SelectionCheck(selected)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            val mono = DashText.style(15, color = if (invalid) c.error else c.onSurface).copy(fontFamily = FontFamily.Monospace)
            Text(rule.type, style = mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(rule.value, style = mono.copy(fontSize = 13.sp, color = mono.color.copy(alpha = 0.6f)), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.widthIn(max = 150.dp), horizontalAlignment = Alignment.End) {
            Text(
                targetText,
                style = DashText.style(15, color = targetColor(rule.target)).copy(fontFamily = FontFamily.Monospace),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (scopeText != null) Text(scopeText, style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** FlClash's `NullStatus`: an empty list's picture and words. */
@Composable
internal fun DashNullStatus(icon: String, label: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        DashShapeBadge(DashShapes.cookie12, dashColors().tone2, 96.dp) {
            Icon(orbitIcon(icon), null, Modifier.size(36.dp), tint = c.onSurfaceVariant)
        }
        Spacer(Modifier.height(16.dp))
        Text(label, style = DashText.style(16, FontWeight.SemiBold, c.onSurfaceVariant))
        if (action != null) {
            Spacer(Modifier.height(16.dp))
            action()
        }
    }
}

/** An example of what each rule type takes, shown as the hint and when what was typed is wrong. */
internal fun ruleExample(type: String): String = when (type.uppercase()) {
    "DOMAIN" -> "www.example.com"
    "DOMAIN-SUFFIX" -> "example.com"
    "DOMAIN-KEYWORD" -> "example"
    "DOMAIN-REGEX" -> "^.+\\.example\\.com$"
    "DOMAIN-WILDCARD" -> "*.example.com"
    "IP-CIDR" -> "1.2.3.0/24"
    "IP-CIDR6" -> "2001:db8::/32"
    "IP-SUFFIX" -> "8.8.8.8/24"
    "DST-PORT" -> "443"
    "NETWORK" -> "udp"
    "NOT" -> "((DOMAIN,example.com))"
    else -> "((NETWORK,UDP),(DST-PORT,443))"
}

private enum class RuleSheet { TYPE, TARGET, SCOPE }

/** FlClash's `FormPage`: a close button, the title, a check that saves; why a save was refused; the rows. */
@Composable
internal fun DashFormPage(
    title: String,
    error: String?,
    onClose: () -> Unit,
    onSave: () -> Unit,
    /** A pushed page (in the page stack) leaves back to the stack, so it goes with the gesture. */
    hostedBack: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (hostedBack) OrbitPageBack(onBack = onClose) else BackHandler(onBack = onClose)
    Column(
        Modifier.fillMaxSize().background(dashColors().page)
            // Covers the page under it: no touch goes through to the rows below.
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } }
            .statusBarsPadding().navigationBarsPadding().imePadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DashHeaderButton("x", stringResource(R.string.close), onClose)
            Text(title, style = DashText.style(22, FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            DashHeaderButton("check", stringResource(R.string.orbit_proxy_rule_save), onSave, filled = true)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(ItemGap),
        ) {
            if (error != null) {
                DashErrorBanner(error)
                Spacer(Modifier.height(8.dp))
            }
            content()
        }
    }
}

/** FlClash's profile form, for Orbit's one subscription: its link. */
@Composable
internal fun DashUrlForm(
    title: String,
    /** The subscription's URL; null for a profile from a file, which has only a name to edit. */
    initial: String?,
    onClose: () -> Unit,
    onSave: (url: String, name: String?) -> Unit,
    /** The profile's name when one is edited (FlClash's form: name, then URL); null hides the field. */
    initialName: String? = null,
    namePlaceholder: String = "",
) {
    val withUrl = initial != null
    var url by rememberSaveable { mutableStateOf(initial.orEmpty()) }
    var name by rememberSaveable { mutableStateOf(initialName.orEmpty()) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    val ok = !withUrl || url.startsWith("http://") || url.startsWith("https://")
    fun save() {
        if (ok) onSave(url, if (initialName != null) name else null) else attempted = true
    }
    DashFormPage(title, if (attempted && !ok) stringResource(R.string.orbit_proxy_url_bad) else null, onClose, ::save) {
        DashSection(stringResource(R.string.orbit_proxy_rule_basic))
        if (initialName != null) {
            DashTextFieldItem(if (withUrl) ItemPos.FIRST else ItemPos.ONLY, stringResource(R.string.orbit_proxy_profile_name), name, { name = it.replace("\n", "") }, namePlaceholder, false, onDone = ::save)
        }
        if (withUrl) {
            DashTextFieldItem(if (initialName != null) ItemPos.LAST else ItemPos.ONLY, stringResource(R.string.orbit_proxy_profile_url), url, { url = it.trim() }, "https://", attempted && !ok, onDone = ::save)
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.orbit_proxy_subscription_hint), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp))
        }
    }
}

/**
 * FlClash's `RuleForm` on its `FormPage`: the bar with a close button and a check that saves, why
 * the last save was refused, then the rule's type, content and target, Orbit's "for whom", and the
 * extra parameter IP rules take.
 */
@Composable
internal fun DashRuleForm(
    initial: OrbitProxyRule?,
    targets: List<String>,
    targetLabel: @Composable (String) -> String,
    scopes: List<Pair<String, String>>,
    onClose: () -> Unit,
    onSave: (OrbitProxyRule) -> Unit,
) {
    var type by rememberSaveable { mutableStateOf(initial?.type ?: OrbitProxyProfile.ruleTypes[1]) }
    var content by rememberSaveable { mutableStateOf(initial?.value.orEmpty()) }
    var target by rememberSaveable { mutableStateOf(initial?.target ?: targets.firstOrNull().orEmpty()) }
    var scope by rememberSaveable { mutableStateOf(initial?.feature.orEmpty()) }
    var resolve by rememberSaveable { mutableStateOf(initial?.resolve ?: false) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<RuleSheet?>(null) }
    val issue = OrbitProxyProfile.ruleIssue(type, content.trim())
    val message = when {
        !attempted -> null
        issue == OrbitProxyProfile.RuleIssue.EMPTY -> stringResource(R.string.orbit_proxy_rule_empty)
        issue != null -> stringResource(R.string.orbit_proxy_rule_bad, ruleExample(type))
        target.isEmpty() -> stringResource(R.string.orbit_proxy_rule_no_target)
        else -> null
    }
    fun save() {
        if (issue != null || target.isEmpty()) {
            attempted = true
            return
        }
        onSave(OrbitProxyRule(type, content.trim(), target, scope.ifEmpty { null }, resolve && type in OrbitProxyProfile.ipTypes))
    }
    DashFormPage(stringResource(if (initial == null) R.string.orbit_proxy_rule_add else R.string.orbit_proxy_rule_edit), message, onClose, ::save) {
            DashSection(stringResource(R.string.orbit_proxy_rule_basic))
            DashOptionItem(ItemPos.FIRST, stringResource(R.string.orbit_proxy_rule_type), type, { sheet = RuleSheet.TYPE }, mono = true)
            DashTextFieldItem(
                ItemPos.MIDDLE, stringResource(R.string.orbit_proxy_rule_content), content, { content = it },
                hint = ruleExample(type), invalid = attempted && issue != null, onDone = ::save,
            )
            DashOptionItem(ItemPos.MIDDLE, stringResource(R.string.orbit_proxy_rule_strategy), if (target.isEmpty()) "—" else targetLabel(target), { sheet = RuleSheet.TARGET },
                invalid = attempted && target.isEmpty())
            DashOptionItem(ItemPos.LAST, stringResource(R.string.orbit_proxy_rule_for), scopes.firstOrNull { it.first == scope }?.second ?: scopes.first().second, { sheet = RuleSheet.SCOPE })
            if (type in OrbitProxyProfile.ipTypes) {
                Spacer(Modifier.height(8.dp))
                DashSection(stringResource(R.string.orbit_proxy_rule_params))
                DashSwitchItem(ItemPos.ONLY, stringResource(R.string.orbit_proxy_rule_no_resolve), null, !resolve) { resolve = !it }
            }
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.orbit_proxy_rule_form_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp))
    }
    when (sheet) {
        RuleSheet.TYPE -> DashSelectionSheet(
            stringResource(R.string.orbit_proxy_rule_type), OrbitProxyProfile.ruleTypes, type, { it },
            onDismiss = { sheet = null }, onPick = { type = it; sheet = null }, mono = true,
        )
        RuleSheet.TARGET -> DashSelectionSheet(
            stringResource(R.string.orbit_proxy_rule_strategy), targets, target, targetLabel,
            onDismiss = { sheet = null }, onPick = { target = it; sheet = null },
        )
        RuleSheet.SCOPE -> DashSelectionSheet(
            stringResource(R.string.orbit_proxy_rule_for), scopes.map { it.first }, scope, { key -> scopes.first { it.first == key }.second },
            onDismiss = { sheet = null }, onPick = { scope = it; sheet = null },
        )
        null -> Unit
    }
}

/** FlClash's `RulePreset`, those Orbit can run: each adds its rules at once. */
internal enum class RulePreset(val icon: String, val label: Int, val rules: List<OrbitProxyRule>) {
    BLOCK_QUIC("ban", R.string.orbit_proxy_preset_quic, listOf(OrbitProxyRule("AND", "((NETWORK,UDP),(DST-PORT,443))", "REJECT-DROP"))),
    BLOCK_STUN("eye-off", R.string.orbit_proxy_preset_stun, listOf(OrbitProxyRule("AND", "((NETWORK,UDP),(DST-PORT,3478/19302))", "REJECT-DROP"))),
    BLOCK_DOT("server", R.string.orbit_proxy_preset_dot, listOf(OrbitProxyRule("DST-PORT", "853", "REJECT"))),
}

/** FlClash's `RulePresetSheet`: tap to pick presets, the check adds them all. */
@Composable
internal fun DashPresetSheet(onDismiss: () -> Unit, onAdd: (List<OrbitProxyRule>) -> Unit) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    var picked by remember { mutableStateOf(setOf<RulePreset>()) }
    OrbitModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = d.page,
    ) {
        Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 24.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.orbit_proxy_rule_quick), style = DashText.style(20, FontWeight.SemiBold), modifier = Modifier.weight(1f))
            if (picked.isNotEmpty()) {
                DashHeaderButton("check", stringResource(android.R.string.ok), {
                    onAdd(RulePreset.entries.filter { it in picked }.flatMap { it.rules })
                }, filled = true)
            }
        }
        Spacer(Modifier.height(12.dp))
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(ItemGap),
        ) {
            RulePreset.entries.forEachIndexed { index, preset ->
                val isPicked = preset in picked
                DashListItem(
                    ItemPos.of(index, RulePreset.entries.size),
                    selected = isPicked,
                    onClick = { picked = if (isPicked) picked - preset else picked + preset },
                    leading = { Icon(orbitIcon(preset.icon), null, Modifier.size(22.dp), tint = c.onSurfaceVariant) },
                    trailing = { if (isPicked) SelectionCheck(true) },
                ) {
                    Text(stringResource(preset.label), style = DashText.style(16, FontWeight.SemiBold))
                    preset.rules.forEach { rule ->
                        Text(
                            "${rule.type},${rule.value},${rule.target}",
                            style = DashText.style(12, color = c.primary).copy(fontFamily = FontFamily.Monospace),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
