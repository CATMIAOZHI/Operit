package com.ai.assistance.operit.core.tools.phone

import android.content.Context
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.pet.PetActivity
import com.ai.assistance.operit.services.ServiceLifecycleOwner
import com.ai.assistance.operit.ui.features.orbit.OrbitAppearanceTheme
import com.ai.assistance.operit.ui.features.orbit.OrbitLogoAvatar
import com.ai.assistance.operit.ui.features.orbit.orbitLogoColor
import com.ai.assistance.operit.ui.theme.RainyPinkHover

/**
 * The card on screen while an Orbit controls the phone: who is at it, what it is doing, and Stop.
 * It stays on screen the whole time (screenshots include it, so it never blinks out for them) and
 * moves away from where a gesture lands. Main thread only.
 */
internal class PhoneControlOverlay(
    private val context: Context,
    private val orbit: OrbitProfile?,
    private val onStop: () -> Unit,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private val margin = (16 * density).toInt()
    private var view: ComposeView? = null
    /** Whether the window is added now (a just-added one is not "attached" until its first layout). */
    private var added = false
    private var lifecycle: ServiceLifecycleOwner? = null
    private var status by mutableStateOf(context.getString(R.string.phone_control_observing))
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        y = (28 * density).toInt()
    }
    /** Turning the phone: the card keeps fitting the screen and stays reachable. */
    private val rotation = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            view?.post { fit(); if (added) view?.let { windowManager.updateViewLayout(it, params) } }
        }
        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    init {
        fit()
    }

    /** As wide as the screen allows minus the margins (never wider than on a phone), and on screen. */
    private fun fit() {
        val metrics = context.resources.displayMetrics
        params.width = minOf(metrics.widthPixels - 2 * margin, (420 * density).toInt())
        val height = view?.height?.takeIf { it > 0 } ?: (72 * density).toInt()
        params.y = params.y.coerceIn(margin, (metrics.heightPixels - height - 2 * margin).coerceAtLeast(margin))
    }

    fun show() {
        if (view != null) return
        val owner = ServiceLifecycleOwner().apply {
            handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            handleLifecycleEvent(Lifecycle.Event.ON_START)
            handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        // Composed anew whenever the window is added again; what it shows lives in this class.
        val card = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val content: @Composable () -> Unit = { ControlCard(orbit, status, onStop, ::moveBy) }
                if (orbit != null) OrbitAppearanceTheme(orbit, updateAppAppearance = false, content = content)
                else MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFFB8766E)), content = content)
            }
        }
        try {
            windowManager.addView(card, params)
        } catch (e: Exception) {
            owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            throw IllegalStateException("Unable to display phone control status.", e)
        }
        view = card
        added = true
        lifecycle = owner
        context.registerComponentCallbacks(rotation)
    }

    fun updateStatus(text: String) {
        status = text
    }

    /** Moves out of the gesture's vertical span; false when there is no room for that. */
    fun avoidGesture(minY: Int, maxY: Int, height: Int): Boolean {
        val card = view ?: return true
        val top = top(card) ?: return true
        if (maxY < top || minY >= top + card.height) return true
        val statusBar = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            .takeIf { it > 0 }?.let { context.resources.getDimensionPixelSize(it) } ?: 0
        val target = listOf(statusBar + margin, height - card.height - margin)
            .firstOrNull { it >= 0 && (maxY + margin < it || minY - margin >= it + card.height) } ?: return false
        params.y -= target - top
        windowManager.updateViewLayout(card, params)
        return true
    }

    fun intersectsGesture(minY: Int, maxY: Int): Boolean {
        val card = view ?: return false
        val top = top(card) ?: return false
        return maxY >= top && minY < top + card.height
    }

    /** Takes the window off screen input entirely while a gesture runs under where it was. */
    fun detachForInput() {
        val card = view ?: return
        if (!added) return
        windowManager.removeViewImmediate(card)
        added = false
    }

    fun restoreAfterInput() {
        val card = view ?: return
        if (added) return
        windowManager.addView(card, params)
        added = true
    }

    fun close() {
        val card = view
        view = null
        if (card != null) {
            context.unregisterComponentCallbacks(rotation)
            if (added) runCatching { windowManager.removeViewImmediate(card) }
        }
        added = false
        lifecycle?.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        lifecycle = null
    }

    private fun top(card: ComposeView): Int? {
        if (!card.isAttachedToWindow) return null
        val position = IntArray(2)
        card.getLocationOnScreen(position)
        return position[1]
    }

    private fun moveBy(dy: Float) {
        val card = view ?: return
        if (!card.isAttachedToWindow) return
        val screen = context.resources.displayMetrics.heightPixels
        // Bottom gravity: y counts up from the bottom edge.
        params.y = (params.y - dy.toInt()).coerceIn(margin, (screen - card.height - 2 * margin).coerceAtLeast(margin))
        windowManager.updateViewLayout(card, params)
    }
}

@Composable
private fun ControlCard(orbit: OrbitProfile?, status: String, onStop: () -> Unit, onDrag: (Float) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // Room for the shadow inside the window.
    Box(Modifier.padding(6.dp)) {
        Surface(
            modifier = Modifier.fillMaxWidth().pointerInput(Unit) {
                detectVerticalDragGestures { change, dy -> change.consume(); onDrag(dy) }
            },
            shape = RoundedCornerShape(28.dp),
            color = scheme.surface,
            contentColor = scheme.onSurface,
            shadowElevation = 6.dp,
            border = BorderStroke(0.5.dp, scheme.outlineVariant),
        ) {
            Row(
                Modifier.padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SpinningLogo(orbit)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        orbit?.name?.takeIf { it.isNotBlank() } ?: "Orbit",
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    AnimatedContent(
                        status,
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                        label = "phoneControlStatus",
                    ) {
                        Text(it, fontSize = 13.sp, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Box(
                    Modifier.clip(CircleShape).background(scheme.primary).clickable(onClick = onStop)
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                ) {
                    Text(
                        stringResource(R.string.phone_control_stop_short),
                        color = scheme.onPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

/** The Orbit mark turning slowly, as in the chat's own working line. */
@Composable
private fun SpinningLogo(orbit: OrbitProfile?) {
    val turn by rememberInfiniteTransition(label = "phoneControlLogo").animateFloat(
        0f, 360f, infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart), label = "angle",
    )
    val appearance = orbit?.appearance
    // The pink launcher mark unless the Orbit chose its own logo colors.
    val brand = appearance == null || (appearance.logoUserColor == null && appearance.logoOrbitColor == null)
    OrbitLogoAvatar(
        PetActivity.IDLE, animate = false,
        userColor = if (brand) RainyPinkHover else orbitLogoColor(appearance?.logoUserColor),
        orbitColor = if (brand) RainyPinkHover else orbitLogoColor(appearance?.logoOrbitColor),
        modifier = Modifier.size(26.dp).graphicsLayer { rotationZ = turn },
    )
}
