package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toSize
import com.ai.assistance.operit.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val BALL = 48.dp
private val CROSS = 60.dp
/** Left free around both. What fades is drawn as a picture as large as itself: a shadow, or the cross grown larger, that reached past it was cut off to a dark square. */
private val AROUND = 24.dp

/** Where the ball rests: at the [right] edge or the left one, [height] of the way down the page (0 to 1). */
@Stable
internal class OrbitMailBallState(right: Boolean = true, height: Float = 0.3f) {
    var right by mutableStateOf(right)
    var height by mutableFloatStateOf(height)
    /** The mail page is shrinking into the ball or growing out of it, in place of the page stack's slide. */
    var zooming by mutableStateOf(false)
    /** How high the chat's input box is, in pixels; it only counts while the ball is [overChat]. */
    val composer = mutableIntStateOf(0)
    var overChat by mutableStateOf(true)

    companion object {
        val Saver = listSaver<OrbitMailBallState, Any>(
            save = { listOf(it.right, it.height) }, restore = { OrbitMailBallState(it[0] as Boolean, it[1] as Float) })
    }
}

/**
 * The page as the ball sees it, in pixels; places are those of the ball's top left corner. It rests at an [edge]
 * between [top] and [bottom], and is let go of for good within [reach] of the [cross].
 */
internal class MailBallArea(
    private val page: Size, val ball: Float, private val edge: Float, private val top: Float, bottom: Float, val cross: Offset, private val reach: Float,
) {
    private val bottom = bottom.coerceAtLeast(top)
    private val half = Offset(ball / 2, ball / 2)

    /** The ball lying on the cross. */
    val onCross: Offset get() = cross - half

    fun rest(right: Boolean, height: Float) = Offset(if (right) page.width - edge - ball else edge, (page.height * height).coerceIn(top, bottom))

    /** [at], kept on the page. */
    fun hold(at: Offset) = Offset(at.x.coerceIn(0f, (page.width - ball).coerceAtLeast(0f)), at.y.coerceIn(0f, (page.height - ball).coerceAtLeast(0f)))

    fun closes(at: Offset): Boolean = (at + half - cross).getDistance() <= reach

    /** The side and the height the ball goes to when it is let go at [at]. */
    fun settle(at: Offset): Pair<Boolean, Float> =
        (at.x + ball / 2 >= page.width / 2) to at.y.coerceIn(top, bottom) / page.height.coerceAtLeast(1f)
}

/** Read it while laying out or drawing: it follows the keyboard and the input box. */
private fun OrbitMailBallState.area(page: Size, density: Density, bars: WindowInsets, keyboard: WindowInsets): MailBallArea = with(density) {
    val ball = BALL.toPx()
    val under = bars.getBottom(this)
    val typing = keyboard.getBottom(this)
    // The input box, and the settings button just above it.
    val input = if (overChat && composer.intValue > 0) composer.intValue + 44.dp.toPx() else 0f
    MailBallArea(
        page, ball, edge = 10.dp.toPx(),
        // Clear of the round buttons at the top, and at the bottom of the tabs or the keyboard with the input box on them.
        top = bars.getTop(this) + 72.dp.toPx(),
        bottom = page.height - maxOf(under + 88.dp.toPx(), typing + 12.dp.toPx()) - input - ball,
        cross = Offset(page.width / 2, page.height - maxOf(under, typing) - 72.dp.toPx()), reach = 72.dp.toPx(),
    )
}

/**
 * The mail page put aside: a small round button over the chat. A tap brings the mail back ([onOpen]); it can be
 * dragged to another place, and onto the cross that shows meanwhile at the bottom to close the mail ([onClose]).
 * [covered]: another page lies over it.
 */
@Composable
internal fun OrbitMailBall(state: OrbitMailBallState, shown: Boolean, covered: Boolean, onOpen: () -> Unit, onClose: () -> Unit) {
    val look = remember { Animatable(if (shown) 1f else 0f) }
    var there by remember { mutableStateOf(shown) }
    var page by remember { mutableStateOf(IntSize.Zero) }
    /** Under the finger or on its way back to an edge; null while it rests. */
    var spot by remember { mutableStateOf<Offset?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var over by remember { mutableStateOf(false) }
    var home by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(shown) {
        if (shown) {
            there = true
            // Once the page shrinking into it is nearly there.
            look.animateTo(1f, tween(220, delayMillis = if (state.zooming) 160 else 0, easing = OrbitMotion.Easing))
        } else {
            dragging = false
            look.animateTo(0f, tween(140))
            home?.cancel()
            there = false
            spot = null
            over = false
        }
    }
    if (!there) return

    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val bars = WindowInsets.systemBars
    val keyboard = WindowInsets.ime
    val live by rememberUpdatedState(shown)
    val close by rememberUpdatedState(onClose)
    // On the cross it lies still, however the finger moves around there.
    val pull by animateFloatAsState(if (over) 1f else 0f, spring(stiffness = Spring.StiffnessMediumLow), label = "mailBallPull")
    fun area() = state.area(page.toSize(), density, bars, keyboard)
    fun place(): Offset {
        val area = area()
        val at = spot?.let(area::hold) ?: area.rest(state.right, state.height)
        return if (pull == 0f) at else lerp(at, area.onCross, pull)
    }
    fun letGo(mayClose: Boolean) {
        dragging = false
        val at = spot
        if (at == null || !live) return
        if (mayClose && over) {
            close()
            return
        }
        over = false
        val from = area().hold(at)
        val (right, height) = area().settle(from)
        state.right = right
        state.height = height
        home = scope.launch {
            animate(Offset.VectorConverter, from, area().rest(right, height), animationSpec = spring(0.75f, Spring.StiffnessMediumLow)) { value, _ -> spot = value }
            spot = null
        }
    }

    Box(Modifier.fillMaxSize().onSizeChanged { page = it }.then(if (covered) Modifier.clearAndSetSemantics { } else Modifier),
        contentAlignment = AbsoluteAlignment.TopLeft) {
        if (page == IntSize.Zero) return@Box
        // Closed, they are gone before the ball is, which takes them all away.
        val leave = fadeOut(tween(120))
        // Over the keyboard, as the cross is.
        AnimatedVisibility(dragging, Modifier.align(Alignment.BottomCenter).absoluteOffset { IntOffset(0, -keyboard.getBottom(this)) },
            enter = fadeIn(tween(160)), exit = leave) {
            Box(Modifier.fillMaxWidth().height(220.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.32f)))))
        }
        AnimatedVisibility(dragging, Modifier.absoluteOffset { (CROSS / 2 + AROUND).toPx().let { area().cross - Offset(it, it) }.round() },
            enter = fadeIn(tween(160)), exit = leave) {
            Surface(shape = CircleShape, color = if (over) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.inverseSurface,
                contentColor = if (over) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 4.dp,
                modifier = Modifier.padding(AROUND).size(CROSS).graphicsLayer { scaleX = 1f + 0.25f * pull; scaleY = scaleX }.clearAndSetSemantics { }) {
                Box(contentAlignment = Alignment.Center) { Icon(orbitIcon("x"), null, Modifier.size(26.dp)) }
            }
        }
        val label = stringResource(R.string.orbit_mail_ball_open)
        val closeLabel = stringResource(R.string.orbit_mail_ball_close)
        Surface(
            shape = CircleShape, color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.absoluteOffset { (place() - Offset(AROUND.toPx(), AROUND.toPx())).round() }
                .graphicsLayer {
                    // Smaller on the cross, which stays visible around it.
                    val scale = (0.4f + 0.6f * look.value) * (1f - 0.35f * pull)
                    scaleX = scale
                    scaleY = scale
                    alpha = look.value
                }
                .padding(AROUND).size(BALL)
                .shadow(6.dp, CircleShape, clip = false)
                .pointerInput(density) {
                    detectDragGestures(
                        onDragStart = {
                            if (live) {
                                val at = place()
                                home?.cancel()
                                spot = at
                                dragging = true
                            }
                        },
                        onDragEnd = { letGo(mayClose = true) },
                        onDragCancel = { letGo(mayClose = false) },
                    ) { change, amount ->
                        change.consume()
                        val at = spot?.takeIf { dragging } ?: return@detectDragGestures
                        val next = at + amount
                        spot = next
                        val area = area()
                        val now = area.closes(area.hold(next))
                        if (now != over) {
                            over = now
                            if (now) OrbitHaptics.threshold(haptic)
                        }
                    }
                }
                .clip(CircleShape)
                .clickable(enabled = shown, role = Role.Button, onClick = onOpen)
                .semantics {
                    contentDescription = label
                    customActions = listOf(CustomAccessibilityAction(closeLabel) { close(); true })
                },
        ) {
            Box(contentAlignment = Alignment.Center) { Icon(orbitIcon("mail"), null, Modifier.size(22.dp)) }
        }
    }
}

/**
 * A page that can be put aside shows itself in [place] under [name], which keeps it while the page itself is gone.
 * Once it is no longer [kept], neither open nor aside, that goes too ([onLeft]), however it was left: the page starts
 * anew next time. [push] moves the stack it is a page of.
 */
@Composable
internal fun OrbitForgetLeftPage(place: SaveableStateHolder, name: String, kept: Boolean, push: OrbitPushState, onLeft: () -> Unit) {
    var used by rememberSaveable { mutableStateOf(false) }
    val left by rememberUpdatedState(onLeft)
    LaunchedEffect(place, name, kept) {
        if (kept) used = true
        else if (used) {
            // It still shows while it slides away, if it does: by the next frame the stack moves.
            withFrameNanos { }
            snapshotFlow { push.moving }.first { it == OrbitPushState.MOVE_NONE }
            used = false
            place.removeState(name)
            left()
        }
    }
}

/**
 * While [OrbitMailBallState.zooming], the mail page in the stack moved by [push] shrinks into its ball, or grows out
 * of it, where other pages slide; any other time it is left alone.
 */
@Composable
internal fun Modifier.mailBallZoom(state: OrbitMailBallState, push: OrbitPushState): Modifier {
    val bars = WindowInsets.systemBars
    val keyboard = WindowInsets.ime
    return graphicsLayer {
        val gone = push.offset
        if (!state.zooming || gone == 0f || size.width <= 0f || size.height <= 0f) return@graphicsLayer
        val area = state.area(size, this, bars, keyboard)
        val middle = area.rest(state.right, state.height) + Offset(area.ball / 2, area.ball / 2)
        // The stack slides the page to the right by as much.
        translationX = -size.width * gone
        transformOrigin = TransformOrigin(middle.x / size.width, middle.y / size.height)
        val scale = 1f + (area.ball / size.width - 1f) * gone
        scaleX = scale
        scaleY = scale
        alpha = 1f - ((gone - 0.6f) / 0.4f).coerceIn(0f, 1f)
        shape = RoundedCornerShape(size.width / 2 * gone)
        clip = true
    }
}
