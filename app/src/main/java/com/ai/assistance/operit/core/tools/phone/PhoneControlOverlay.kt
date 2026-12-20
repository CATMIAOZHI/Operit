package com.ai.assistance.operit.core.tools.phone

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.SweepGradient
import android.hardware.input.InputManager
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.services.ServiceLifecycleOwner
import com.ai.assistance.operit.ui.features.orbit.OrbitAppearanceTheme
import kotlin.math.pow

/**
 * What the user sees while an Orbit controls the phone: a light running round the screen's edge
 * and one faint line saying who is at it and that a double tap on the screen stops it. Nothing of
 * it takes a touch, so it never stands in the way of the Orbit's taps or the user's. Main thread
 * only, except [ownInput].
 */
internal class PhoneControlOverlay(
    private val context: Context,
    private val orbit: OrbitProfile?,
    private val onStop: () -> Unit,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var glow: ComposeView? = null
    private var watcher: View? = null
    private var lifecycle: ServiceLifecycleOwner? = null
    private var status by mutableStateOf(context.getString(R.string.phone_control_observing))

    /**
     * Orbit's own touches are told apart by count, not by blocking a stretch of time: each Orbit
     * gesture starts with one touch, so that many touches are passed over. One that never comes (it
     * landed on the keyboard or a system bar) stops being waited for shortly after its own gesture.
     * Each is [start, deadline] (deadline Long.MAX_VALUE while it is still being sent).
     */
    private val awaited = ArrayList<LongArray>()
    private var lastTap = 0L

    fun show() {
        if (glow != null) return
        val owner = ServiceLifecycleOwner().apply {
            handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            handleLifecycleEvent(Lifecycle.Event.ON_START)
            handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        val edge = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val content: @Composable () -> Unit = { ControlGlow(orbit, status, cornerRadii()) }
                if (orbit != null) OrbitAppearanceTheme(orbit, updateAppAppearance = false, content = content)
                else MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFFB8766E)), content = content)
            }
        }
        val tapWatcher = View(context).apply { setOnTouchListener(::outsideTouch) }
        // Its own tap marks off while the light shows (together they would make the system drop taps).
        com.ai.assistance.operit.ui.common.displays.UIOperationOverlay.mute(true)
        try {
            windowManager.addView(edge, glowParams())
            glow = edge
            windowManager.addView(tapWatcher, watcherParams())
            watcher = tapWatcher
        } catch (e: Exception) {
            glow?.let { runCatching { windowManager.removeViewImmediate(it) } }
            glow = null
            com.ai.assistance.operit.ui.common.displays.UIOperationOverlay.mute(false)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            throw IllegalStateException("Unable to display phone control status.", e)
        }
        lifecycle = owner
    }

    fun updateStatus(text: String) {
        status = text
    }

    /**
     * Right before an Orbit gesture (one touch each), so its touch is not taken for the user's. Each
     * is [start, end, deadline]: its touch happens between start and end (the sending returns once
     * the touch went in) and may be reported up to the deadline. Any thread.
     */
    fun ownInputStart(): LongArray = synchronized(awaited) {
        val now = SystemClock.uptimeMillis()
        prune(now)
        longArrayOf(now, Long.MAX_VALUE, Long.MAX_VALUE).also { awaited += it }
    }

    /**
     * The gesture of [mark] is over; its touch, if any (a failed or cancelled one may still have gone
     * in), may still be reported a little later. Only touches from before now can be it. Any thread.
     */
    fun ownInputEnd(mark: LongArray) = synchronized(awaited) {
        val now = SystemClock.uptimeMillis()
        mark[1] = now
        mark[2] = now + OWN_TAIL_MS
    }

    private fun prune(now: Long) {
        awaited.removeAll { it[2] < now }
    }

    fun close() {
        if (lifecycle == null) return
        watcher?.let { runCatching { windowManager.removeViewImmediate(it) } }
        watcher = null
        glow?.let { runCatching { windowManager.removeViewImmediate(it) } }
        glow = null
        com.ai.assistance.operit.ui.common.displays.UIOperationOverlay.mute(false)
        lifecycle?.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        lifecycle = null
    }

    /** The user's double tap stopped control: said briefly, so it does not look like the light just vanished. */
    private fun stoppedByUser() {
        onStop()
        android.widget.Toast.makeText(context, R.string.phone_control_stopped, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** Every touch that starts anywhere on the screen arrives here once (and goes on to where it was meant). */
    @SuppressLint("ClickableViewAccessibility")
    private fun outsideTouch(@Suppress("UNUSED_PARAMETER") view: View, event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_OUTSIDE) return false
        val at = event.eventTime
        // The latest gesture under way at the time of this touch is the one it belongs to; any older
        // one still waiting lost its touch (touches come in order), so it is dropped too. A touch after
        // a gesture had ended is not that gesture's.
        val own = synchronized(awaited) {
            prune(at)
            val match = awaited.indexOfLast { it[0] <= at && at <= it[1] }
            if (match >= 0) awaited.subList(0, match + 1).clear()
            match >= 0
        }
        // Orbit's own touch; a tap of the user's just before it still counts toward their double tap.
        if (own) return false
        val gap = at - lastTap
        if (lastTap != 0L && gap in MIN_GAP_MS..DOUBLE_TAP_MS) {
            lastTap = 0L
            stoppedByUser()
        } else lastTap = at
        return false
    }

    /** The whole screen, bars and corners included. Above a set opacity Android would block touches through it. */
    private fun glowParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            // A window added outside an activity is drawn by the CPU unless asked; the light redraws every frame.
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            minOf(MAX_ALPHA, context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch)
        } else MAX_ALPHA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    /**
     * One transparent pixel in the top-left corner that is told about every touch outside it, which it
     * lets through. That pixel lies in the screen's rounded corner (and under the status bar), out of a
     * finger's reach, so it takes no touch itself.
     */
    private fun watcherParams() = WindowManager.LayoutParams(
        1, 1,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSPARENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    /**
     * The screen's own corner rounding (top left, top right, bottom right, bottom left), so the light
     * follows the glass; square where the screen tells none (and before Android 12, which cannot tell).
     */
    private fun cornerRadii(): FloatArray {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return FloatArray(4)
        val insets = windowManager.currentWindowMetrics.windowInsets
        return intArrayOf(RoundedCorner.POSITION_TOP_LEFT, RoundedCorner.POSITION_TOP_RIGHT,
            RoundedCorner.POSITION_BOTTOM_RIGHT, RoundedCorner.POSITION_BOTTOM_LEFT)
            .map { insets.getRoundedCorner(it)?.radius?.toFloat() ?: 0f }.toFloatArray()
    }

    private companion object {
        const val DOUBLE_TAP_MS = 350L
        const val MIN_GAP_MS = 40L
        const val OWN_TAIL_MS = 350L
        /** Below Android's 0.8 limit for touches through another app's window, with room to spare. */
        const val MAX_ALPHA = 0.75f
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlGlow(orbit: OrbitProfile?, status: String, corners: FloatArray) {
    val accent = MaterialTheme.colorScheme.primary
    val turn by rememberInfiniteTransition(label = "phoneControlGlow").animateFloat(
        0f, 360f, infiniteRepeatable(tween(3600, easing = LinearEasing), RepeatMode.Restart), label = "turn",
    )
    val bright = lerp(accent, Color.White, 0.55f)
    val matrix = remember { Matrix() }
    val ring = remember { Path() }
    // A comet of light: bright head, fading tail, then nothing for the rest of the way round.
    val shaderCache = remember(accent) { arrayOfNulls<SweepGradient>(1) }
    val running = remember(accent) {
        object : ShaderBrush() {
            override fun createShader(size: Size): Shader = SweepGradient(
                size.width / 2, size.height / 2,
                intArrayOf(Color.Transparent.toArgb(), accent.copy(alpha = 0.55f).toArgb(), accent.toArgb(),
                    bright.toArgb(), Color.Transparent.toArgb(), Color.Transparent.toArgb()),
                floatArrayOf(0f, 0.16f, 0.27f, 0.31f, 0.34f, 1f),
            ).also { shaderCache[0] = it }
        }
    }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            // Read every frame, so the light keeps turning even before the shader exists.
            val angle = turn
            val width = 14.dp.toPx()
            val passes = 10
            val step = width / passes
            shaderCache[0]?.let {
                matrix.setRotate(angle, size.width / 2, size.height / 2)
                it.setLocalMatrix(matrix)
            }
            for (i in 0 until passes) {
                val inset = step * i + step / 2
                val fade = (1f - i / passes.toFloat()).pow(1.8f)
                fun r(at: Int) = CornerRadius((corners[at] - inset).coerceAtLeast(0f))
                ring.reset()
                ring.addRoundRect(RoundRect(inset, inset, size.width - inset, size.height - inset, r(0), r(1), r(2), r(3)))
                val stroke = Stroke(step * 1.25f)
                // A soft ring all the way round, and the running light over it.
                drawPath(ring, color = accent, style = stroke, alpha = 0.3f * fade)
                drawPath(ring, brush = running, style = stroke, alpha = fade)
            }
        }
        val name = orbit?.name?.takeIf { it.isNotBlank() } ?: "Orbit"
        // Just below the status bar: a keyboard never covers it there (this window is not told where
        // another app's keyboard is). One line where it fits; else how to stop goes whole on the next
        // line, and who and what shortens.
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout))
            .padding(top = 6.dp, start = 20.dp, end = 20.dp),
            contentAlignment = Alignment.TopCenter) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                HintText("$name $status", maxLines = 1)
                HintText(stringResource(R.string.phone_control_hint), maxLines = 2)
            }
        }
    }
}

/** Faint white text with a dark outline hugging the letters, readable on white and on black. */
@Composable
private fun HintText(text: String, maxLines: Int) {
    val base = TextStyle(fontSize = 13.sp, textAlign = TextAlign.Center,
        shadow = Shadow(Color.Black.copy(alpha = 0.6f), Offset(0f, 1f), blurRadius = 6f))
    Box {
        Text(text, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
            style = base.copy(color = Color.Black.copy(alpha = 0.7f), drawStyle = Stroke(width = 3f, join = StrokeJoin.Round)))
        Text(text, maxLines = maxLines, overflow = TextOverflow.Ellipsis, style = base.copy(color = Color.White.copy(alpha = 0.9f), shadow = null))
    }
}
