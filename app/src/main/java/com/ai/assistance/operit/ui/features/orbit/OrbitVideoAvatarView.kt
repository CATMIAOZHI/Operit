package com.ai.assistance.operit.ui.features.orbit

import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.request.repeatCount
import com.ai.assistance.operit.features.orbit.OrbitVideoAvatar
import com.ai.assistance.operit.pet.PetActivity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A state is shown at least this long, so a quick think between two tool calls does not flicker. */
private const val MIN_STATE_MS = 350L

/** The video avatar [videoId] of [orbitId]: whether it may be see-through, once it is read. */
@Composable
internal fun rememberOrbitVideoAvatar(orbitId: String, videoId: String?): OrbitVideoAvatar.AvatarSet? {
    val context = LocalContext.current.applicationContext
    val set by produceState<OrbitVideoAvatar.AvatarSet?>(null, orbitId, videoId) {
        value = null
        if (videoId != null) value = withContext(Dispatchers.IO) { OrbitVideoAvatar.load(context, orbitId, videoId) }
    }
    return set
}

/**
 * Plays [set]'s clip for what Orbit is doing ([activity]). All clips are loaded once and only the
 * one shown runs; it stops while [playing] is false or the screen is not in front. Until a clip is
 * ready, [placeholder] (the still picture) shows.
 */
@Composable
internal fun OrbitVideoAvatarMotion(
    set: OrbitVideoAvatar.AvatarSet,
    activity: PetActivity,
    playing: Boolean,
    modifier: Modifier,
    placeholder: @Composable () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    var resumed by remember(owner) { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, _ -> resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val target = OrbitVideoAvatar.stateOf(activity)
    var shown by remember(set) { mutableStateOf(target) }
    // On the steady clock, so changing the phone's time never stretches a wait.
    var shownAt by remember(set) { mutableLongStateOf(android.os.SystemClock.uptimeMillis()) }
    // Restarts when a clip first shows, so the wait counts from then.
    LaunchedEffect(target, set, shownAt) {
        if (target == shown) return@LaunchedEffect
        val wait = MIN_STATE_MS - (android.os.SystemClock.uptimeMillis() - shownAt)
        if (wait > 0) delay(wait)
        shown = target
    }
    // Nothing is decoded for an avatar that was never on screen (a hidden page, say).
    var seen by remember(set) { mutableStateOf(false) }
    if (playing && !seen) seen = true
    val clips by produceState<Map<File, Drawable>>(emptyMap(), set, seen) {
        if (!seen) return@produceState
        val loaded = mutableMapOf<File, Drawable>()
        // The clip for the current state first, so the avatar moves as soon as possible.
        for (file in set.distinctFiles.sortedByDescending { it == set.fileFor(shown) }) {
            val request = ImageRequest.Builder(context).data(file).size(512).allowHardware(false).crossfade(false)
                .repeatCount(-1)
                // Each avatar keeps its own animation, so one paused copy never pauses another.
                .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()
            (context.imageLoader.execute(request) as? SuccessResult)?.drawable?.let { loaded[file] = it }
            value = loaded.toMap()
        }
    }
    // Until the new state's clip is ready, the one shown stays instead of the still picture.
    var lastImage by remember(set) { mutableStateOf<Drawable?>(null) }
    val image = clips[set.fileFor(shown)] ?: lastImage
    androidx.compose.runtime.SideEffect {
        // A state's time on screen counts from when its clip actually shows.
        if (image != null && image !== lastImage) {
            lastImage = image
            shownAt = android.os.SystemClock.uptimeMillis()
        }
    }
    val run = playing && resumed
    DisposableEffect(image, run) {
        val animation = image as? Animatable
        if (run) animation?.start() else animation?.stop()
        onDispose { animation?.stop() }
    }
    Box(modifier) {
        if (image == null) {
            placeholder()
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ImageView(it) },
                update = {
                    it.scaleType = if (set.transparent) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                    if (it.drawable !== image) it.setImageDrawable(image)
                },
            )
        }
    }
}
