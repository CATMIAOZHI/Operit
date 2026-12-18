@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.ai.assistance.operit.ui.features.orbit

// FlClash's phone dashboard (lib/views/dashboard and lib/views/proxies, GPL-3.0), drawn again in
// Compose with Orbit's colors: the same cards, corners, shapes, motion and type scale.

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInCubic
import androidx.compose.animation.core.EaseOutBack
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.toPath
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/** FlClash's dashboard corners (style.dart `DashboardCorner`). */
internal object DashCorner {
    val card = 34.dp
    val block = 22.dp
    val tile = 20.dp
    val badge = 14.dp
    val proxyCard = 16.dp
    val section = 28.dp
}

/** FlClash's dashboard surfaces (style.dart `DashboardColors`), taken from Orbit's theme. */
@Immutable
internal data class DashColors(
    val page: Color,
    val card: Color,
    val tone: Color,
    val tone2: Color,
    val series2: Color,
    val ok: Color,
    val okFill: Color,
    val onOkFill: Color,
    val warn: Color,
    val warnFill: Color,
    val onWarnFill: Color,
    val dark: Boolean,
    /** What reads on Orbit's accent fill: white on its pink, whatever the theme's onPrimary says. */
    val onAccent: Color,
)

@Composable
internal fun dashColors(): DashColors {
    val c = MaterialTheme.colorScheme
    val dark = c.background.luminance() < 0.4f
    val card = c.surface
    val ok = if (dark) Color(0xFF63D08F) else Color(0xFF2E9E5B)
    val warn = if (dark) Color(0xFFF2B65C) else Color(0xFFC9790E)
    return DashColors(
        page = c.background,
        card = card,
        tone = c.onSurface.copy(alpha = if (dark) 0.07f else 0.045f).compositeOver(card),
        tone2 = c.onSurface.copy(alpha = if (dark) 0.12f else 0.085f).compositeOver(card),
        series2 = c.primary.copy(alpha = 0.45f).compositeOver(card),
        ok = ok,
        okFill = ok.copy(alpha = 0.16f).compositeOver(card),
        onOkFill = if (dark) ok else Color(0xFF1D6B3C),
        warn = warn,
        warnFill = warn.copy(alpha = 0.16f).compositeOver(card),
        onWarnFill = if (dark) warn else Color(0xFF8A5206),
        dark = dark,
        onAccent = if (c.primary.luminance() > 0.55f) Color.Black else Color.White,
    )
}

/** FlClash's type scale (Apple's sizes and leading), in Orbit's font. */
internal object DashText {
    private fun leading(size: Int): Int = when (size) {
        34 -> 41; 28 -> 34; 22 -> 28; 20 -> 25; 17 -> 22; 16 -> 21; 15 -> 20; 13 -> 18; 12 -> 16; 11 -> 13
        else -> (size * 1.3f).toInt()
    }

    @Composable
    fun style(size: Int, weight: FontWeight = FontWeight.Normal, color: Color = Color.Unspecified, tabular: Boolean = false): TextStyle =
        MaterialTheme.typography.bodyMedium.copy(
            fontSize = size.sp,
            lineHeight = leading(size).sp,
            fontWeight = weight,
            color = color,
            fontFeatureSettings = if (tabular) "tnum" else null,
        )

    @Composable
    fun cardTitle(): TextStyle = style(15, FontWeight.SemiBold)

    @Composable
    fun label(color: Color = MaterialTheme.colorScheme.onSurfaceVariant): TextStyle = style(12, color = color, tabular = true)

    @Composable
    fun figure(size: Int, color: Color = Color.Unspecified, tight: Boolean = true): TextStyle =
        style(size, FontWeight.SemiBold, color, tabular = true).copy(letterSpacing = if (tight) (-0.02f * size).sp else 0.sp)

    @Composable
    fun unit(size: Int = 15): TextStyle = style(size, FontWeight.SemiBold, MaterialTheme.colorScheme.onSurfaceVariant)

    @Composable
    fun rowTitle(): TextStyle = style(15, FontWeight.SemiBold)
}

/** The M3 Expressive shapes FlClash draws with, each in the unit square. */
internal object DashShapes {
    private fun path(polygon: RoundedPolygon): Path = polygon.normalized().toPath().asComposePath()

    val cookie12: Path by lazy { path(MaterialShapes.Cookie12Sided) }
    val cookie9: Path by lazy { path(MaterialShapes.Cookie9Sided) }
    val cookie6: Path by lazy { path(MaterialShapes.Cookie6Sided) }

    /** The start button: a circle while off, a 9-sided cookie while on. */
    val toggle: Morph by lazy { Morph(MaterialShapes.Circle.normalized(), MaterialShapes.Cookie9Sided.normalized()) }
}

/** Draws a unit-square [path] [extent] wide at the origin, turned and grown about its middle. */
internal fun DrawScope.drawUnitShape(path: Path, extent: Float, color: Color, rotation: Float = 0f, grow: Float = 1f) {
    val middle = Offset(extent / 2f, extent / 2f)
    withTransform({
        rotate(rotation, pivot = middle)
        scale(grow, grow, pivot = middle)
        scale(extent, extent, pivot = Offset.Zero)
    }) {
        drawPath(path, color)
    }
}

/** FlClash's `ShapeBadge`: a filled shape with something centered on it. */
@Composable
internal fun DashShapeBadge(path: Path, color: Color, size: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit = {}) {
    Box(
        modifier.size(size).drawBehind { drawUnitShape(path, this.size.minDimension, color) },
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** The soft lift FlClash's cards cast (`DashboardShadows.e1`). */
private fun Modifier.dashLift(shape: androidx.compose.ui.graphics.Shape, dark: Boolean): Modifier =
    shadow(
        elevation = if (dark) 4.dp else 10.dp,
        shape = shape,
        clip = false,
        ambientColor = Color.Black.copy(alpha = if (dark) 0.5f else 0.05f),
        spotColor = Color.Black.copy(alpha = if (dark) 0.55f else 0.12f),
    )

/** FlClash's `DashboardCard` underneath: the big rounded card, its shadow and an optional tap. */
@Composable
internal fun DashSurface(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    corner: Dp = DashCorner.card,
    content: @Composable () -> Unit,
) {
    val colors = dashColors()
    val shape = RoundedCornerShape(corner)
    Box(
        modifier.fillMaxWidth()
            .dashLift(shape, colors.dark)
            .clip(shape)
            .background(colors.card)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    ) { content() }
}

/** FlClash's `DashboardCard`, with its narrow insets (20 by 18). */
@Composable
internal fun DashCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    padding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    DashSurface(modifier, onClick) {
        Column(Modifier.fillMaxWidth().padding(padding), content = content)
    }
}

/** FlClash's `DashboardCardHeader`. */
@Composable
internal fun DashCardHeader(
    icon: String?,
    title: String,
    modifier: Modifier = Modifier,
    chevron: Boolean = false,
    leading: @Composable RowScope.() -> Unit = {},
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val variant = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier.fillMaxWidth().height(26.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) Icon(orbitIcon(icon), null, Modifier.size(18.dp), tint = variant)
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = DashText.cardTitle(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            leading()
        }
        trailing()
        if (chevron) Icon(orbitIcon("chevron-right"), null, Modifier.size(18.dp), tint = variant)
    }
}

internal enum class DashTone { IDLE, OK, WARN, ERROR }

/** FlClash's `DashboardChip`. */
@Composable
internal fun DashChip(label: String, tone: DashTone = DashTone.IDLE, dot: Boolean = false, large: Boolean = false) {
    val d = dashColors()
    val c = MaterialTheme.colorScheme
    val (background, foreground) = when (tone) {
        DashTone.IDLE -> d.tone to c.onSurfaceVariant
        DashTone.OK -> d.okFill to d.onOkFill
        DashTone.WARN -> d.warnFill to d.onWarnFill
        DashTone.ERROR -> c.errorContainer to c.onErrorContainer
    }
    Row(
        Modifier.height(if (large) 28.dp else 24.dp).clip(CircleShape).background(background)
            .padding(horizontal = if (large) 12.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (dot) Box(Modifier.size(6.dp).clip(CircleShape).background(foreground))
        Text(label, style = DashText.style(12, FontWeight.SemiBold, foreground, tabular = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** FlClash's `DashboardBlock`: a block inside a card, one tone off the card. */
@Composable
internal fun DashBlock(
    modifier: Modifier = Modifier,
    corner: Dp = DashCorner.block,
    color: Color? = null,
    onClick: (() -> Unit)? = null,
    padding: PaddingValues = PaddingValues(0.dp),
    content: @Composable () -> Unit,
) {
    val fill = color ?: dashColors().tone
    Box(
        modifier.clip(RoundedCornerShape(corner)).background(fill)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(padding),
    ) { content() }
}

/** FlClash's `DashboardIconButton`: a 32 circle in a card's header. */
@Composable
internal fun DashIconButton(icon: String, description: String, onClick: () -> Unit, enabled: Boolean = true, busy: Boolean = false) {
    val variant = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        Modifier.size(32.dp).clip(CircleShape)
            .clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = variant)
        else Icon(orbitIcon(icon), null, Modifier.size(18.dp), tint = if (enabled) variant else variant.copy(alpha = 0.38f))
    }
}

/** A press that gives a little, as FlClash's `ElasticPress`. */
@Composable
private fun elasticScale(interaction: MutableInteractionSource, pressedScale: Float = 0.92f): Float {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) pressedScale else 1f,
        spring(dampingRatio = 0.45f, stiffness = 700f),
        label = "press",
    )
    return scale
}

/**
 * FlClash's classic start button (`OutboundStartToggle`): a circle that, while on, turns into a
 * 9-sided cookie a ninth of a turn round, with play becoming pause on it.
 */
@Composable
internal fun DashStartToggle(
    running: Boolean,
    enabled: Boolean,
    busy: Boolean,
    failed: Boolean,
    description: String,
    onClick: () -> Unit,
    size: Dp = 88.dp,
) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val progress by animateFloatAsState(
        if (running) 1f else 0f,
        tween(450, easing = if (running) EaseOutBack else EaseInCubic),
        label = "toggle",
    )
    val fill by animateColorAsState(
        when {
            !enabled -> d.tone2
            failed -> c.error
            else -> c.primary
        },
        label = "toggleFill",
    )
    val ink by animateColorAsState(
        when {
            !enabled -> c.onSurfaceVariant
            failed -> c.onError
            else -> d.onAccent
        },
        label = "toggleInk",
    )
    val glow = if (enabled) (if (failed) c.error else c.primary).copy(alpha = 0.3f) else Color.Transparent
    val interaction = remember { MutableInteractionSource() }
    val scale = elasticScale(interaction)
    val shape = remember { android.graphics.Path() }
    val matrix = remember { android.graphics.Matrix() }
    val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
    Box(
        Modifier.size(size)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .toggleable(value = running, interactionSource = interaction, indication = null, enabled = enabled, role = Role.Switch) { onClick() }
            .semantics { contentDescription = description }
            .drawBehind {
                val extent = this.size.minDimension
                shape.reset()
                DashShapes.toggle.toPath(progress.coerceIn(0f, 1f), shape)
                matrix.reset()
                matrix.setScale(extent, extent)
                matrix.postRotate(40f * progress, extent / 2f, extent / 2f)
                shape.transform(matrix)
                paint.color = fill.toArgb()
                paint.setShadowLayer(7.dp.toPx(), 0f, 6.dp.toPx(), glow.toArgb())
                drawIntoCanvas { it.nativeCanvas.drawPath(shape, paint) }
            },
        contentAlignment = Alignment.Center,
    ) {
        val glyph = size * 0.34f
        if (busy) {
            CircularProgressIndicator(Modifier.size(glyph), color = ink, strokeWidth = 3.dp)
        } else {
            Canvas(Modifier.size(glyph)) { drawPlayPause(progress.coerceIn(0f, 1f), ink) }
        }
    }
}

/** Play at 0, pause at 1, the one giving way to the other. */
private fun DrawScope.drawPlayPause(progress: Float, color: Color) {
    val w = size.width
    val h = size.height
    if (progress < 1f) {
        val play = Path().apply {
            moveTo(w * 0.2f, h * 0.1f)
            lineTo(w * 0.92f, h * 0.5f)
            lineTo(w * 0.2f, h * 0.9f)
            close()
        }
        val s = 1f - 0.3f * progress
        withTransform({ scale(s, s, pivot = center) }) {
            drawPath(play, color.copy(alpha = color.alpha * (1f - progress)))
            drawPath(play, color.copy(alpha = color.alpha * (1f - progress)), style = Stroke(width = w * 0.12f, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
    }
    if (progress > 0f) {
        val s = 0.7f + 0.3f * progress
        val bar = Size(w * 0.24f, h * 0.8f)
        val corner = CornerRadius(w * 0.08f)
        withTransform({ scale(s, s, pivot = center) }) {
            val tint = color.copy(alpha = color.alpha * progress)
            drawRoundRect(tint, Offset(w * 0.18f, h * 0.1f), bar, corner)
            drawRoundRect(tint, Offset(w * 0.58f, h * 0.1f), bar, corner)
        }
    }
}

/** FlClash's `CookieBackdrop`: the 12-sided cookie behind the start button, lit while on. */
internal fun Modifier.dashCookieBackdrop(progress: () -> Float, idle: Color, lit: Color): Modifier = drawBehind {
    val extent = 240.dp.toPx()
    val p = progress()
    translate(left = size.width - extent + 60.dp.toPx(), top = -66.dp.toPx()) {
        drawUnitShape(
            DashShapes.cookie12,
            extent,
            lerp(idle, lit, p.coerceIn(0f, 1f)),
            rotation = 30f * p,
            grow = 1f + 0.12f * p,
        )
    }
}

/** A grey stand-in while something loads, as FlClash's skeletons. */
@Composable
internal fun DashSkeleton(width: Dp, height: Dp, modifier: Modifier = Modifier) {
    val pulse by rememberInfiniteTransition(label = "skeleton").animateFloat(
        0.55f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "skeletonAlpha",
    )
    Box(modifier.size(width, height).graphicsLayer { alpha = pulse }.clip(CircleShape).background(dashColors().tone2))
}

/** "🇯🇵" for "JP". */
internal fun flagEmoji(code: String?): String? {
    val c = code?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 && it.all { ch -> ch in 'A'..'Z' } } ?: return null
    return String(Character.toChars(0x1F1E6 + (c[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (c[1] - 'A')))
}

/**
 * FlClash's `OutboundExitRow`: the round flag (tap to check again, ringed while checking), the
 * address big, chips under it.
 */
@Composable
internal fun DashExitRow(
    flag: String?,
    badgeIcon: String,
    headline: String?,
    headlineIsAddress: Boolean,
    failedText: String?,
    checking: Boolean,
    active: Boolean,
    refreshDescription: String,
    onRefresh: (() -> Unit)?,
    chips: @Composable RowScope.() -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val foreground = if (active) c.onSurface else c.onSurfaceVariant
    val interaction = remember { MutableInteractionSource() }
    val scale = elasticScale(interaction)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.size(48.dp).graphicsLayer { scaleX = scale; scaleY = scale }
                .then(
                    if (onRefresh != null) Modifier.clickable(interactionSource = interaction, indication = null, enabled = !checking, role = Role.Button, onClick = onRefresh)
                        .semantics { contentDescription = refreshDescription }
                    else Modifier
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(48.dp).shadow(3.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.14f))
                    .clip(CircleShape).background(d.tone2),
                contentAlignment = Alignment.Center,
            ) {
                if (flag != null) {
                    // A flag a little wider than the circle, cut round as FlClash's circle flags.
                    Text(flag, fontSize = 60.sp, lineHeight = 64.sp, maxLines = 1, softWrap = false, modifier = Modifier.requiredSize(96.dp, 76.dp), textAlign = TextAlign.Center)
                } else {
                    Icon(orbitIcon(badgeIcon), null, Modifier.size(20.dp), tint = foreground)
                }
            }
            if (checking) {
                CircularProgressIndicator(Modifier.requiredSize(60.dp), color = c.primary, strokeWidth = 3.dp, trackColor = Color.Transparent, strokeCap = StrokeCap.Round)
            }
        }
        Column(Modifier.weight(1f)) {
            Box(Modifier.height(28.dp), contentAlignment = Alignment.CenterStart) {
                when {
                    headline != null -> Text(
                        headline,
                        style = DashText.figure(22, foreground, tight = !headlineIsAddress),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    failedText != null -> Text(failedText, style = DashText.figure(22, c.error, tight = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    else -> DashSkeleton(140.dp, 20.dp)
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), content = chips)
        }
    }
}

/** One figure under the exit row: a small label over its value. */
@Composable
internal fun DashCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, style = DashText.style(15, FontWeight.SemiBold, tabular = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Bytes as FlClash's `TrafficShow`: the number and its unit apart. */
internal fun trafficShow(bytes: Long): Pair<String, String> {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = max(bytes, 0L).toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    val text = when {
        unit == 0 -> value.toLong().toString()
        value < 100 -> String.format(Locale.ROOT, "%.1f", value)
        else -> String.format(Locale.ROOT, "%.0f", value)
    }
    return text to units[unit]
}

internal fun trafficText(bytes: Long): String = trafficShow(bytes).let { (value, unit) -> "$value $unit" }

/** A figure and its unit, as FlClash's `_Figure`. */
@Composable
internal fun DashFigure(value: String, unit: String, size: Int, unitSize: Int, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    val figure = DashText.figure(size, color)
    val unitStyle = DashText.unit(unitSize)
    Text(
        buildAnnotatedString {
            withStyle(figure.toSpanStyle()) { append(value) }
            withStyle(unitStyle.toSpanStyle()) { append(" $unit") }
        },
        style = figure,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
        modifier = modifier,
    )
}

private const val MIN_SPEED_SCALE = 8 * 1024f
internal const val SPEED_HISTORY = 30

/** FlClash's monotone line chart, the newest point at the right edge, filled to the bottom. */
@Composable
private fun DashSpeedChart(values: List<Long>, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        if (values.size < 2) return@Canvas
        val top = values.maxOrNull()?.toFloat()?.coerceAtLeast(MIN_SPEED_SCALE) ?: MIN_SPEED_SCALE
        val step = size.width / (SPEED_HISTORY - 1)
        val startX = size.width - step * (values.size - 1)
        val pad = 3.dp.toPx()
        val points = values.mapIndexed { i, v ->
            Offset(startX + step * i, size.height - pad - (size.height - pad * 2) * (v / top).coerceIn(0f, 1f) * 0.8f)
        }
        val line = monotonePath(points)
        val area = Path().apply {
            addPath(line)
            lineTo(points.last().x, size.height)
            lineTo(points.first().x, size.height)
            close()
        }
        drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.28f), color.copy(alpha = 0f))))
        drawPath(line, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}

/** A curve through [points] that never overshoots them (Fritsch–Carlson). */
private fun monotonePath(points: List<Offset>): Path {
    val n = points.size
    val path = Path().apply { moveTo(points[0].x, points[0].y) }
    val slopes = FloatArray(n - 1) { i ->
        val dx = points[i + 1].x - points[i].x
        if (dx == 0f) 0f else (points[i + 1].y - points[i].y) / dx
    }
    val tangents = FloatArray(n) { i ->
        when (i) {
            0 -> slopes[0]
            n - 1 -> slopes[n - 2]
            else -> if (slopes[i - 1] * slopes[i] <= 0f) 0f else (slopes[i - 1] + slopes[i]) / 2f
        }
    }
    for (i in 0 until n - 1) {
        if (slopes[i] == 0f) {
            tangents[i] = 0f
            tangents[i + 1] = 0f
        } else {
            val a = tangents[i] / slopes[i]
            val b = tangents[i + 1] / slopes[i]
            val h = a * a + b * b
            if (h > 9f) {
                val t = 3f / kotlin.math.sqrt(h)
                tangents[i] = t * a * slopes[i]
                tangents[i + 1] = t * b * slopes[i]
            }
        }
    }
    for (i in 0 until n - 1) {
        val p0 = points[i]
        val p1 = points[i + 1]
        val dx = (p1.x - p0.x) / 3f
        path.cubicTo(p0.x + dx, p0.y + tangents[i] * dx, p1.x - dx, p1.y - tangents[i + 1] * dx, p1.x, p1.y)
    }
    return path
}

/** FlClash's `_SpeedTile`: one direction, its curve behind the figure, one shape at every width. */
@Composable
internal fun DashSpeedTile(
    icon: String,
    label: String,
    glyphColor: Color,
    lineColor: Color,
    speed: Long,
    total: String,
    history: List<Long>,
    modifier: Modifier = Modifier,
) {
    val d = dashColors()
    BoxWithConstraints(modifier) {
        val minHeight = maxWidth / 1.45f
        Box(Modifier.fillMaxWidth().heightIn(min = minHeight).clip(RoundedCornerShape(DashCorner.block)).background(d.tone)) {
            DashSpeedChart(history, lineColor, Modifier.matchParentSize().padding(top = 36.dp).offset(y = 2.dp))
            Column(Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(orbitIcon(icon), null, Modifier.size(16.dp), tint = glyphColor)
                    Text(label, style = DashText.style(13, FontWeight.SemiBold, MaterialTheme.colorScheme.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(4.dp))
                val (value, unit) = trafficShow(speed)
                DashFigure(value, "$unit/s", 28, 13)
                Text(total, style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * FlClash's `ConnectedButtonGroup`: buttons side by side, the outer corners round, the inner ones
 * tight, the picked one round all over and filled.
 */
@Composable
internal fun DashConnectedButtons(
    options: List<Triple<String, String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        options.forEachIndexed { index, (key, icon, label) ->
            val isSelected = key == selected
            val outer = 26.dp
            val inner = 12.dp
            val start by animateDpAsState(if (isSelected || index == 0) outer else inner, label = "start")
            val end by animateDpAsState(if (isSelected || index == options.lastIndex) outer else inner, label = "end")
            val background by animateColorAsState(if (isSelected) c.primary else d.tone, label = "bg")
            val foreground by animateColorAsState(if (isSelected) d.onAccent else c.onSurfaceVariant, label = "fg")
            val interaction = remember { MutableInteractionSource() }
            val scale = elasticScale(interaction, 0.95f)
            Column(
                Modifier.weight(1f).height(52.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .clip(RoundedCornerShape(topStart = start, bottomStart = start, topEnd = end, bottomEnd = end))
                    .background(background)
                    .selectable(isSelected, interactionSource = interaction, indication = null, role = Role.RadioButton) { onSelect(key) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            ) {
                Icon(orbitIcon(icon), null, Modifier.size(18.dp), tint = foreground)
                Text(label, style = DashText.style(13, FontWeight.SemiBold, foreground), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** FlClash's M3 Expressive wavy progress: a wave up to [value], a gap, a flat track, a stop dot. */
@Composable
internal fun DashWavyProgress(value: Float, active: Color, track: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxWidth().height(12.dp)) {
        val stroke = 4.dp.toPx()
        val amplitude = 3.dp.toPx()
        val wavelength = 12.dp.toPx()
        val gap = 6.dp.toPx()
        val stop = 4.dp.toPx()
        val mid = size.height / 2f
        val start = stroke / 2f
        val end = size.width - stroke / 2f
        val split = start + (end - start) * value.coerceIn(0f, 1f)
        if (value > 0f) {
            val wave = Path().apply {
                moveTo(start, mid)
                var x = start
                while (x <= split) {
                    lineTo(x, mid + amplitude * sin(((x - start) / wavelength * 2 * PI).toFloat()))
                    x += 1f
                }
            }
            drawPath(wave, active, style = Stroke(width = stroke, cap = StrokeCap.Round))
        }
        val trackStart = if (value > 0f) split + gap + stroke else start
        if (trackStart < end - stop - gap) {
            drawLine(track, Offset(trackStart, mid), Offset(end - stop - gap, mid), strokeWidth = stroke, cap = StrokeCap.Round)
        }
        if (value < 1f) drawCircle(active, stop / 2f, Offset(end - stop / 2f, mid))
    }
}

/** The first letter or emoji of a group's name, as FlClash's `GroupMonogram`. */
internal fun monogram(name: String): String {
    val text = name.trim()
    if (text.isEmpty()) return "?"
    val it = BreakIterator.getCharacterInstance()
    it.setText(text)
    val end = it.next().takeIf { e -> e != BreakIterator.DONE } ?: text.length
    return text.substring(0, end).uppercase(Locale.getDefault())
}

/** FlClash's group icon: the monogram on a rounded tile, ringed in the card's color when stacked. */
@Composable
internal fun DashGroupIcon(name: String, size: Dp, corner: Dp, ring: Color? = null) {
    val d = dashColors()
    val shape = RoundedCornerShape(corner)
    Box(
        Modifier.size(size)
            .then(if (ring != null) Modifier.border(3.dp, ring, shape).padding(0.dp) else Modifier)
            .clip(shape).background(d.tone2),
        contentAlignment = Alignment.Center,
    ) {
        Text(monogram(name), style = DashText.style(if (size >= 40.dp) 17 else 15, FontWeight.SemiBold, MaterialTheme.colorScheme.onSurfaceVariant), maxLines = 1)
    }
}

/** FlClash's `_IconStack`: up to four group icons overlapping, then "+n". */
@Composable
internal fun DashIconStack(names: List<String>, size: Dp = 40.dp) {
    val d = dashColors()
    val shown = names.take(4)
    val rest = names.size - shown.size
    val overlap = 8.dp
    val count = shown.size + if (rest > 0) 1 else 0
    Box(Modifier.width(size * count - overlap * (count - 1)).height(size)) {
        shown.forEachIndexed { index, name ->
            Box(Modifier.offset(x = (size - overlap) * index)) { DashGroupIcon(name, size, DashCorner.badge, ring = d.card) }
        }
        if (rest > 0) {
            val shape = RoundedCornerShape(DashCorner.badge)
            Box(
                Modifier.offset(x = (size - overlap) * shown.size).size(size).border(3.dp, d.card, shape).clip(shape).background(d.tone),
                contentAlignment = Alignment.Center,
            ) {
                Text("+$rest", style = DashText.style(12, FontWeight.SemiBold, MaterialTheme.colorScheme.onSurfaceVariant, tabular = true))
            }
        }
    }
}

/** FlClash's empty groups: a 9-sided cookie with the icon, a title and a line under it. */
@Composable
internal fun DashEmpty(icon: String, title: String, subtitle: String?, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        DashShapeBadge(DashShapes.cookie9, dashColors().tone, 64.dp) {
            Icon(orbitIcon(icon), null, Modifier.size(26.dp), tint = c.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
        Text(title, style = DashText.style(15, FontWeight.SemiBold), textAlign = TextAlign.Center)
        if (subtitle != null) {
            Spacer(Modifier.height(6.dp))
            Text(subtitle, style = DashText.style(13, color = c.onSurfaceVariant), textAlign = TextAlign.Center)
        }
    }
}

/** FlClash's `DashboardSwitchRow`: a 6-sided cookie icon while on, a plain circle while off. */
@Composable
internal fun DashSwitchRow(icon: String, title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    DashBlock(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange),
        padding = PaddingValues(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val fill by animateColorAsState(if (checked) c.primary else d.card, label = "switchIcon")
            val ink by animateColorAsState(if (checked) d.onAccent else c.onSurfaceVariant, label = "switchInk")
            val turn by animateFloatAsState(if (checked) 1f else 0f, tween(450, easing = EaseOutBack), label = "switchTurn")
            Box(
                Modifier.size(40.dp).drawBehind {
                    val extent = size.minDimension
                    val cookie = DashShapes.cookie6
                    if (turn > 0.5f) drawUnitShape(cookie, extent, fill, rotation = 30f * turn)
                    else drawCircle(fill)
                },
                contentAlignment = Alignment.Center,
            ) { Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = ink) }
            Column(Modifier.weight(1f)) {
                Text(title, style = DashText.rowTitle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = DashText.label(), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}

/** A row inside a card: an icon on a card-colored circle, a title, a value and a chevron. */
@Composable
internal fun DashNavRow(icon: String, title: String, value: String?, onClick: (() -> Unit)?, trailing: (@Composable () -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    DashBlock(Modifier.fillMaxWidth(), onClick = onClick, padding = PaddingValues(start = 12.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(d.card), contentAlignment = Alignment.Center) {
                Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = c.onSurfaceVariant)
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = DashText.rowTitle(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (value != null) Text(value, style = DashText.label(), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (trailing != null) trailing() else Icon(orbitIcon("chevron-right"), null, Modifier.size(18.dp), tint = c.onSurfaceVariant)
        }
    }
}

/** FlClash's proxies-page delay: green, amber or red by how long, a bolt to test it. */
@Composable
internal fun DashDelay(delay: Int?, testing: Boolean, failedText: String, testDescription: String, onTest: (() -> Unit)?) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val tap = if (onTest != null && !testing) Modifier.clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button, onClick = onTest) else Modifier
    Box(Modifier.height(18.dp).then(tap), contentAlignment = Alignment.CenterEnd) {
        // Testing, untested and each result swap with a quick fade and pop.
        AnimatedContent(
            targetState = if (testing) null else (delay ?: Int.MIN_VALUE),
            transitionSpec = {
                (fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.8f)) togetherWith fadeOut(tween(120))
            },
            contentAlignment = Alignment.CenterEnd,
            label = "delay",
        ) { shown ->
            when (shown) {
                null -> CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = c.onSurfaceVariant)
                Int.MIN_VALUE -> Icon(orbitIcon("zap"), testDescription, Modifier.size(16.dp), tint = c.onSurfaceVariant)
                else -> {
                    val color = when {
                        shown <= 0 -> c.error
                        shown < 300 -> d.ok
                        shown < 800 -> d.warn
                        else -> c.error
                    }
                    Text(if (shown > 0) "$shown ms" else failedText, style = DashText.style(11, FontWeight.SemiBold, color, tabular = true), maxLines = 1)
                }
            }
        }
    }
}

/** FlClash's `ProxyCard`: the name over two lines, a check badge when in use, the delay under. */
@Composable
internal fun DashProxyCard(
    name: String,
    selected: Boolean,
    delay: Int?,
    testing: Boolean,
    failedText: String,
    testDescription: String,
    onClick: (() -> Unit)?,
    onTest: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val background by animateColorAsState(if (selected) c.primary.copy(alpha = if (d.dark) 0.24f else 0.13f).compositeOver(d.card) else d.tone, label = "proxyCard")
    val interaction = remember { MutableInteractionSource() }
    val scale = elasticScale(interaction, 0.96f)
    if (compact) {
        // FlClash's minimal card: the name on one line, the delay at its end.
        Row(
            modifier.graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(RoundedCornerShape(DashCorner.proxyCard)).background(background)
                .then(if (onClick != null) Modifier.selectable(selected, interactionSource = interaction, indication = androidx.compose.material3.ripple(), role = Role.RadioButton, onClick = onClick) else Modifier)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(name, style = DashText.style(14, if (selected) FontWeight.SemiBold else FontWeight.Normal), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            DashDelay(delay, testing, failedText, testDescription, onTest)
        }
        return
    }
    Column(
        modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(DashCorner.proxyCard)).background(background)
            .then(if (onClick != null) Modifier.selectable(selected, interactionSource = interaction, indication = androidx.compose.material3.ripple(), role = Role.RadioButton, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, style = DashText.style(15), maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            // The node picked gets its check with a pop; the one left loses it the same way.
            AnimatedVisibility(
                selected,
                enter = scaleIn(spring(dampingRatio = 0.55f, stiffness = 500f)) + fadeIn(tween(120)),
                exit = scaleOut(tween(140)) + fadeOut(tween(140)),
            ) {
                Box(Modifier.size(20.dp).clip(CircleShape).background(c.primary), contentAlignment = Alignment.Center) {
                    Icon(orbitIcon("check"), null, Modifier.size(13.dp), tint = d.onAccent)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            DashDelay(delay, testing, failedText, testDescription, onTest)
        }
    }
}

/**
 * FlClash's proxies-page group header (`ListHeader`): icon tile, name, what it picked, the test and
 * fold buttons. Unfolded, its bottom goes square and the proxies follow on the same surface.
 */
@Composable
internal fun DashGroupHeader(
    name: String,
    picked: String?,
    typeText: String,
    expanded: Boolean,
    testing: Boolean,
    testDescription: String,
    onToggle: () -> Unit,
    onTest: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val turn by animateFloatAsState(if (expanded) 180f else 0f, tween(300), label = "caret")
    val bottom by animateDpAsState(if (expanded) 0.dp else DashCorner.section, label = "headerBottom")
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(topStart = DashCorner.section, topEnd = DashCorner.section, bottomStart = bottom, bottomEnd = bottom))
            .background(d.card).padding(8.dp),
    ) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(DashCorner.section - 8.dp)).clickable(onClick = onToggle).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DashGroupIcon(name, 44.dp, DashCorner.section - 16.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, style = DashText.style(16, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!picked.isNullOrEmpty()) {
                        Spacer(Modifier.height(2.dp))
                        Text(picked, style = DashText.style(12, FontWeight.SemiBold, c.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (expanded) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(d.tone)
                            .clickable(enabled = !testing, role = Role.Button, onClick = onTest)
                            .semantics { contentDescription = testDescription },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (testing) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.onSurfaceVariant)
                        else Icon(orbitIcon("zap"), null, Modifier.size(20.dp), tint = c.onSurface)
                    }
                } else {
                    Text(typeText, style = DashText.style(12, FontWeight.SemiBold, c.onSurfaceVariant), maxLines = 1)
                }
                Spacer(Modifier.width(6.dp))
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(orbitIcon("chevron-down"), null, Modifier.size(20.dp).rotate(turn), tint = c.onSurface)
                }
            }
    }
}

/** A row of an unfolded group, on the header's surface; the [last] one rounds the bottom off. */
@Composable
internal fun DashGroupPiece(last: Boolean, content: @Composable () -> Unit) {
    val corner = if (last) DashCorner.section else 0.dp
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(bottomStart = corner, bottomEnd = corner))
            .background(dashColors().card)
            .padding(start = 16.dp, end = 16.dp, bottom = if (last) 16.dp else 8.dp),
    ) { content() }
}

/** FlClash's floating navigation dock, in Orbit's look: a white pill, the page in use lit. */
@Composable
internal fun DashDock(items: List<Pair<String, String>>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val shape = RoundedCornerShape(50)
    Row(
        modifier.fillMaxWidth().dashLift(shape, d.dark).clip(shape).background(d.card).padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEachIndexed { index, (icon, label) ->
            val isSelected = index == selected
            val background by animateColorAsState(if (isSelected) c.onSurface.copy(alpha = 0.07f) else Color.Transparent, label = "dock")
            val tint by animateColorAsState(if (isSelected) c.onSurface else c.onSurfaceVariant, label = "dockTint")
            Column(
                Modifier.weight(1f).height(56.dp).clip(shape).background(background)
                    .selectable(isSelected, role = Role.Tab) { onSelect(index) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            ) {
                Icon(orbitIcon(icon), null, Modifier.size(22.dp), tint = tint)
                Text(label, style = DashText.style(11, if (isSelected) FontWeight.SemiBold else FontWeight.Medium, tint), maxLines = 1)
            }
        }
    }
}

/** FlClash's add button (an M3 FAB), in Orbit's dark fill. */
@Composable
internal fun DashFab(icon: String, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val interaction = remember { MutableInteractionSource() }
    val scale = elasticScale(interaction)
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier.size(58.dp).graphicsLayer { scaleX = scale; scaleY = scale }
            .dashLift(shape, d.dark).clip(shape).background(c.primary)
            .clickable(interactionSource = interaction, indication = androidx.compose.material3.ripple(), role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { Icon(orbitIcon(icon), null, Modifier.size(24.dp), tint = d.onAccent) }
}
