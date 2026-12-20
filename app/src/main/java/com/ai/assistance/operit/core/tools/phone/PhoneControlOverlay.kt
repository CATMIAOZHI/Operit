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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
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
                val content: @Composable () -> Unit = { ControlGlow(orbit, status, cornerRadius()) }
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

    /** Right before an Orbit gesture (one touch each), so its touch is not taken for the user's. Any thread. */
    fun ownInputStart(): LongArray = synchronized(awaited) {
        val now = SystemClock.uptimeMillis()
        prune(now)
        longArrayOf(now, Long.MAX_VALUE).also { awaited += it }
    }

    /** The gesture of [mark] was sent; its touch is waited for a little longer only. Any thread. */
    fun ownInputEnd(mark: LongArray) = synchronized(awaited) {
        mark[1] = SystemClock.uptimeMillis() + OWN_TAIL_MS
    }

    private fun prune(now: Long) {
        awaited.removeAll { it[1] < now }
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

    /** Every touch that starts anywhere on the screen arrives here once (and goes on to where it was meant). */
    @SuppressLint("ClickableViewAccessibility")
    private fun outsideTouch(@Suppress("UNUSED_PARAMETER") view: View, event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_OUTSIDE) return false
        val at = event.eventTime
        // The latest gesture begun by the time of this touch is the one it belongs to; any older one
        // still waiting lost its touch (touches come in order), so it is dropped too.
        val own = synchronized(awaited) {
            prune(at)
            val match = awaited.indexOfLast { it[0] <= at }
            if (match >= 0) awaited.subList(0, match + 1).clear()
            match >= 0
        }
        // Orbit's own touch; a tap of the user's just before it still counts toward their double tap.
        if (own) return false
        val gap = at - lastTap
        if (lastTap != 0L && gap in MIN_GAP_MS..DOUBLE_TAP_MS) {
            lastTap = 0L
            onStop()
        } else lastTap = at
        return false
    }

    /** The whole screen, bars and corners included. Above a set opacity Android would block touches through it. */
    private fun glowParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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

    /** The screen's own corner rounding, so the light follows the glass. */
    private fun cornerRadius(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val corner = windowManager.currentWindowMetrics.windowInsets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
            if (corner != null && corner.radius > 0) return corner.radius.toFloat()
        }
        val metrics = context.resources.displayMetrics
        return minOf(metrics.widthPixels, metrics.heightPixels) * 0.07f
    }

    private companion object {
        const val DOUBLE_TAP_MS = 350L
        const val MIN_GAP_MS = 40L
        const val OWN_TAIL_MS = 350L
        /** Below Android's 0.8 limit for touches through another app's window, with room to spare. */
        const val MAX_ALPHA = 0.75f
    }
}

@Composable
private fun ControlGlow(orbit: OrbitProfile?, status: String, corner: Float) {
    val accent = MaterialTheme.colorScheme.primary
    val turn by rememberInfiniteTransition(label = "phoneControlGlow").animateFloat(
        0f, 360f, infiniteRepeatable(tween(3600, easing = LinearEasing), RepeatMode.Restart), label = "turn",
    )
    val bright = lerp(accent, Color.White, 0.55f)
    val matrix = remember { Matrix() }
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
                val topLeft = Offset(inset, inset)
                val area = Size(size.width - 2 * inset, size.height - 2 * inset)
                val radius = CornerRadius((corner - inset).coerceAtLeast(0f))
                val stroke = Stroke(step * 1.25f)
                // A soft ring all the way round, and the running light over it.
                drawRoundRect(color = accent, topLeft = topLeft, size = area, cornerRadius = radius, style = stroke, alpha = 0.22f * fade)
                drawRoundRect(brush = running, topLeft = topLeft, size = area, cornerRadius = radius, style = stroke, alpha = fade)
            }
        }
        val name = orbit?.name?.takeIf { it.isNotBlank() } ?: "Orbit"
        Box(Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = 28.dp, start = 32.dp, end = 32.dp),
            contentAlignment = Alignment.BottomCenter) {
            val style = TextStyle(
                color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp,
                shadow = Shadow(Color.Black.copy(alpha = 0.45f), Offset(0f, 1f), blurRadius = 8f),
            )
            // Only who and what shortens; how to stop always shows whole.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$name $status · ", Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = style)
                Text(stringResource(R.string.phone_control_hint), maxLines = 1, softWrap = false, style = style)
            }
        }
    }
}
