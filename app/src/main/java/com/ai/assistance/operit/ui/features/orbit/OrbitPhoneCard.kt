package com.ai.assistance.operit.ui.features.orbit

import android.graphics.BitmapFactory
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.agent.ShowerController
import com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitName
import com.ai.assistance.operit.ui.features.chat.components.ORBIT_BUBBLE_EDGE
import com.ai.assistance.operit.ui.features.chat.components.OrbitCardSlot
import com.ai.assistance.operit.ui.features.chat.components.SummaryAction
import com.ai.assistance.showerclient.ui.ShowerSurfaceView
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

private const val PHONE_PREVIEW_MS = 2_000L
private val sanitizePhoneLabel = Regex("[\\r\\n\\[\\]<>]")

/**
 * Orbit's background screens in its chat: a live picture of the screen while it is open, and
 * "closed" after. Each card stays after the message it first showed after, like browser cards.
 */
@Composable
internal fun OrbitPhoneCardItems(
    mine: List<PhoneBackgroundControl.Card>,
    bubbleColor: Color,
    visible: Boolean,
    slot: OrbitCardSlot,
) {
    LaunchedEffect(mine, slot.anchor) {
        mine.filter { it.anchorAt == null }.forEach { PhoneBackgroundControl.place(it, slot.anchor) }
    }
    Column {
        mine.forEach { card ->
            androidx.compose.runtime.key(card.screenId) {
                PhoneScreenCardSlot(card, bubbleColor, visible)
            }
        }
    }
}

@Composable
private fun PhoneScreenCardSlot(
    card: PhoneBackgroundControl.Card,
    bubbleColor: Color,
    visible: Boolean,
) {
    val screenFlow = remember(card.screenId) {
        PhoneBackgroundControl.screens.map { it[card.screenId]?.takeIf { s -> !s.stopping } }.distinctUntilChanged()
    }
    val initialScreen = remember(card.screenId) {
        PhoneBackgroundControl.screens.value[card.screenId]?.takeIf { !it.stopping }
    }
    val screen by screenFlow.collectAsState(initial = initialScreen)
    PhoneScreenCard(card, screen, bubbleColor, visible)
}

@Composable
private fun PhoneScreenCard(
    card: PhoneBackgroundControl.Card,
    screen: PhoneBackgroundControl.Screen?,
    bubbleColor: Color,
    visible: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val name = LocalOrbitName.current.ifBlank { card.orbitName }.ifBlank { stringResource(R.string.nav_orbit) }
    var preview by remember(card.screenId) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(card.screenId, screen != null, visible, lifecycle) {
        if (!visible || screen == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val bytes = PhoneBackgroundControl.preview(card.screenId)
                if (bytes != null) withContext(Dispatchers.Default) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 3 })
                }?.let { preview = it.asImageBitmap() }
                delay(PHONE_PREVIEW_MS)
            }
        }
    }
    val label = (screen?.appLabel ?: card.appLabel).replace(sanitizePhoneLabel, " ").trim()
    val title = label.ifBlank { stringResource(R.string.orbit_phone_card_title) }
    val status = when {
        screen == null -> stringResource(R.string.orbit_phone_card_closed)
        screen.control == PhoneBackgroundControl.Control.USER -> stringResource(R.string.orbit_browser_watch_yours)
        screen.control == PhoneBackgroundControl.Control.WAITING && screen.doneAt != null -> stringResource(R.string.orbit_phone_watch_taking)
        screen.control == PhoneBackgroundControl.Control.WAITING -> stringResource(R.string.orbit_browser_watch_waiting, name)
        screen.doneAt != null -> stringResource(R.string.orbit_phone_card_done, name)
        else -> stringResource(R.string.orbit_phone_card_working, name)
    }
    val summary = stringResource(R.string.orbit_phone_card_summary, title)
    OrbitCardPiece(summary, "phone:${card.createdAt}:${card.screenId}", card.createdAt) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = bubbleColor,
            modifier = Modifier.padding(vertical = ORBIT_BUBBLE_EDGE).widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = RoundedCornerShape(14.dp), color = colors.surface, modifier = Modifier.size(52.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.PhoneAndroid, null, Modifier.size(26.dp),
                                tint = if (screen != null) colors.onSurface else colors.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (screen != null) colors.onSurface else colors.onSurfaceVariant)
                        Text(status, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (screen != null) {
                    Spacer(Modifier.height(12.dp))
                    Box(
                        Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(14.dp))
                            .background(colors.surface.copy(alpha = 0.6f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        preview?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                    }
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        onClick = { PhoneBackgroundControl.watch(screen.id) },
                        shape = RoundedCornerShape(50),
                        color = colors.surface,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.orbit_phone_card_watch), style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The background screen in full, laid out like Orbit's browser: the user watches; after "Control"
 * their touches go to it (a finished screen too), and only "Hand back" returns it to Orbit.
 * Closing the view keeps control with the user: the chat card shows it and opens the view again.
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun OrbitPhoneWatchHost() {
    val watching by PhoneBackgroundControl.watching.collectAsState()
    val screens by PhoneBackgroundControl.screens.collectAsState()
    val screen = watching?.let { screens[it] }?.takeIf { !it.stopping } ?: return
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val name = LocalOrbitName.current.ifBlank { screen.orbitName }.ifBlank { stringResource(R.string.nav_orbit) }
    val control by rememberUpdatedState(screen.control)
    val key = screen.key
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val id = screen.id
    // The user's touches go out one by one, in order, and stop the moment they hand the screen back.
    // None is left out: a finger whose lifting got lost would stay down there.
    val touches = remember(key) { Channel<MotionEvent>(Channel.UNLIMITED) }
    val app = LocalContext.current.applicationContext
    val typing = remember(key) { OrbitPhoneTyping(app, scope, id, key) }
    val filling by PhoneBackgroundControl.filling.collectAsState()
    LaunchedEffect(key, screen.control) {
        if (screen.control != PhoneBackgroundControl.Control.USER) typing.reset()
    }
    val slop = LocalViewConfiguration.current.touchSlop
    fun mapX(x: Float, size: IntSize) = ((x / size.width).coerceIn(0f, 1f) * (screen.width - 1)).roundToInt()
    fun mapY(y: Float, size: IntSize) = ((y / size.height).coerceIn(0f, 1f) * (screen.height - 1)).roundToInt()
    LaunchedEffect(key) {
        withContext(Dispatchers.IO) {
            var from = Offset.Zero
            for (copied in touches) {
                try {
                    val action = copied.actionMasked
                    val size = viewSize
                    if (size.width <= 0 || size.height <= 0) continue
                    fun mapX(x: Float) = mapX(x, size).toFloat()
                    fun mapY(y: Float) = mapY(y, size).toFloat()
                    PhoneBackgroundControl.userInput(id) { target ->
                        if (action == MotionEvent.ACTION_MOVE) {
                            for (i in 0 until copied.historySize) {
                                ShowerController.injectTouchEvent(target, MotionEvent.ACTION_MOVE,
                                    mapX(copied.getHistoricalX(0, i)), mapY(copied.getHistoricalY(0, i)),
                                    copied.downTime, copied.getHistoricalEventTime(i),
                                    copied.getHistoricalPressure(0, i), copied.getHistoricalSize(0, i),
                                    copied.metaState, 1f, 1f, copied.deviceId, copied.edgeFlags)
                            }
                        }
                        ShowerController.injectTouchEvent(target, action, mapX(copied.getX(0)), mapY(copied.getY(0)),
                            copied.downTime, copied.eventTime, copied.getPressure(0), copied.getSize(0),
                            copied.metaState, 1f, 1f, copied.deviceId, copied.edgeFlags)
                    }
                    val at = Offset(copied.x, copied.y)
                    if (action == MotionEvent.ACTION_DOWN) from = at
                    else if (action == MotionEvent.ACTION_UP && copied.eventTime - copied.downTime < ViewConfiguration.getLongPressTimeout() &&
                        (at - from).getDistance() < slop) {
                        val x = mapX(at.x, size)
                        val y = mapY(at.y, size)
                        scope.launch { if (control == PhoneBackgroundControl.Control.USER) typing.tapped(x, y) }
                    }
                } finally {
                    copied.recycle()
                }
            }
        }
    }
    // Orbit's window: the back swipe shrinks it under the finger before it closes.
    OrbitModalWindow(
        onDismissRequest = { PhoneBackgroundControl.watch(null) },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        // The page makes room for the keyboard itself, in one step, so the picture is not laid out anew for every frame of it.
        DisposableEffect(window) {
            window?.setSoftInputMode(if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            onDispose { }
        }
        BackHandler(enabled = typing.open) { typing.close() }
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().windowInsetsPadding(WindowInsets.imeAnimationTarget)) {
                // The keyboard leaves little height: the picture gets what the title had.
                if (!typing.open) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    val closeLabel = stringResource(R.string.orbit_browser_watch_close)
                    Surface(
                        onClick = { PhoneBackgroundControl.watch(null) },
                        shape = CircleShape,
                        color = colors.surfaceVariant,
                        modifier = Modifier.size(48.dp).semantics { contentDescription = closeLabel },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Close, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(26.dp))
                        }
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            stringResource(when {
                                screen.control == PhoneBackgroundControl.Control.USER -> R.string.orbit_browser_watch_yours
                                screen.doneAt != null -> R.string.orbit_browser_watch_finished
                                else -> R.string.orbit_browser_watch_working
                            }),
                            color = colors.onBackground, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                        )
                        Text(
                            screen.appLabel.replace(sanitizePhoneLabel, " ").trim().ifBlank { stringResource(R.string.orbit_phone_card_title) },
                            color = colors.onSurfaceVariant, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.size(48.dp))
                }
                // Once the user drives the screen, they get its back key, where the browser has its own.
                if (screen.control == PhoneBackgroundControl.Control.USER) {
                    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = if (typing.open) 8.dp else 0.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { scope.launch { PhoneBackgroundControl.userInput(id) { target -> ShowerController.key(target, KeyEvent.KEYCODE_BACK) } } },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.orbit_phone_watch_back), Modifier.size(22.dp))
                        }
                        Spacer(Modifier.weight(1f))
                        val on = typing.open || typing.opening
                        SummaryAction("keyboard", stringResource(R.string.orbit_phone_watch_keyboard), on = on) {
                            if (on) typing.close() else typing.open()
                        }
                        SummaryAction("clipboard-paste", stringResource(R.string.orbit_phone_watch_paste), enabled = id !in filling) { typing.paste() }
                    }
                }
                var skipping by remember { mutableStateOf(false) }
                Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.aspectRatio(screen.width.toFloat() / screen.height.toFloat())
                            .clip(RoundedCornerShape(16.dp)).background(colors.surfaceVariant),
                    ) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize().onSizeChanged { viewSize = it }.pointerInteropFilter { event ->
                                // Watching only until the user takes over.
                                if (control != PhoneBackgroundControl.Control.USER) return@pointerInteropFilter true
                                if (event.pointerCount != 1) return@pointerInteropFilter true
                                val action = event.actionMasked
                                if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE &&
                                    action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) return@pointerInteropFilter true
                                val size = viewSize
                                if (size.width <= 0 || size.height <= 0) return@pointerInteropFilter true
                                // A touch would move the cursor while text is going in; one begun before that is finished.
                                if (action == MotionEvent.ACTION_DOWN) skipping = id in PhoneBackgroundControl.filling.value
                                if (skipping) return@pointerInteropFilter true
                                val copied = MotionEvent.obtain(event)
                                if (touches.trySend(copied).isFailure) copied.recycle()
                                true
                            },
                            factory = { context ->
                                ShowerSurfaceView(context).also { it.bindController(ShowerController.getInstance(key)) }
                            },
                        )
                    }
                }
                if (typing.open) OrbitPhoneTypingBar(typing, busy = id in filling)
                else Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val waiting = screen.control == PhoneBackgroundControl.Control.WAITING
                    WatchButton(
                        when {
                            screen.control == PhoneBackgroundControl.Control.USER -> stringResource(R.string.orbit_browser_watch_hand_back, name)
                            screen.control == PhoneBackgroundControl.Control.AI -> stringResource(R.string.orbit_phone_watch_take_over)
                            // A finished screen has no call in flight to wait for: it is only a moment.
                            screen.doneAt != null -> stringResource(R.string.orbit_phone_watch_taking)
                            else -> stringResource(R.string.orbit_browser_watch_waiting, name)
                        },
                        primary = true, busy = waiting,
                    ) {
                        when (screen.control) {
                            PhoneBackgroundControl.Control.USER -> PhoneBackgroundControl.handBack(screen.id)
                            PhoneBackgroundControl.Control.AI -> PhoneBackgroundControl.takeOver(screen.id)
                            PhoneBackgroundControl.Control.WAITING -> Unit
                        }
                    }
                    WatchButton(
                        stringResource(if (screen.doneAt != null) R.string.orbit_phone_watch_close_screen else R.string.orbit_browser_watch_stop),
                        primary = false, busy = false,
                    ) {
                        PhoneBackgroundControl.stopByUser(screen.id)
                    }
                }
            }
        }
    }
}

@Composable
private fun WatchButton(text: String, primary: Boolean, busy: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val textColor = if (primary) colors.onPrimary else colors.onSurfaceVariant
    Surface(
        onClick = onClick,
        enabled = !busy,
        shape = RoundedCornerShape(50),
        color = if (primary) colors.primary else colors.surfaceVariant,
        modifier = Modifier.fillMaxWidth().height(54.dp),
    ) {
        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(18.dp), color = textColor, strokeWidth = 2.dp)
                Spacer(Modifier.size(10.dp))
            }
            Text(text, color = textColor, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
