package com.ai.assistance.operit.ui.features.orbit

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.ui.common.dynamicui.CardIcons
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private tailrec fun Context.lockActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.lockActivity()
    else -> null
}

/**
 * The system check (fingerprint, face or the screen lock). The returned function shows it with the
 * given title; [onResult] gets true only when the user passed it.
 */
@Composable
internal fun rememberOrbitDeviceCheck(onResult: (Boolean) -> Unit): (title: String) -> Unit {
    val context = LocalContext.current
    val latest by rememberUpdatedState(onResult)
    val subtitle = stringResource(R.string.orbit_app_lock_prompt_note)
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        latest(result.resultCode == Activity.RESULT_OK)
    }
    return remember(context, subtitle, legacy) {
        { title ->
            val activity = context.lockActivity()
            val shown = activity != null && OrbitAppLock.showSystemPrompt(activity, title, subtitle) { ok -> latest(ok) }
            if (!shown) {
                val intent = OrbitAppLock.legacyIntent(context, title, subtitle)
                if (intent == null || runCatching { legacy.launch(intent) }.isFailure) latest(false)
            }
        }
    }
}

/**
 * Whether the lock shows now, and whether the page is in front (the check shows by itself then).
 */
private data class OrbitLockState(val locked: Boolean, val resumed: Boolean)

@Composable
private fun rememberOrbitLock(enabled: Boolean): OrbitLockState {
    val context = LocalContext.current
    val unlocked by OrbitAppLock.unlocked.collectAsState()
    val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    // Read again on each return: a phone whose screen lock was removed has nothing left to check
    // against, and the user must not be shut out of Orbit (and of the switch that turns this off).
    val secure = remember(enabled, resumed) { !enabled || OrbitAppLock.deviceSecure(context) }
    return OrbitLockState(enabled && !unlocked && secure, resumed)
}

/**
 * A record of an Orbit (its memory learning, or a subagent it ran) opened outside Orbit stays
 * behind Orbit's app lock. The record page keeps running under the lock, so going back still hands
 * back the chat it borrowed. [content] tells which record it shows once checked, and gets the
 * record the lock let through: only that one may be opened or shown. The Orbit is found through
 * the record's parents too, since an older subagent's chat may not be listed under it (finding it
 * also lists it there, for the floating window's own lock); until the settings are read and, with
 * the lock on, the record's Orbit is found, nothing is let through. Back on the lock leaves the page.
 */
@Composable
internal fun OrbitRecordLock(
    onBack: () -> Unit,
    content: @Composable (unlockedRecord: String?, onRecordShown: (String?) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember(context) {
        com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context.applicationContext)
    }
    val appLock by remember(preferences) { preferences.settingsFlow.map { it.appLock }.distinctUntilChanged() }
        .collectAsState(initial = preferences.loadedSnapshot()?.appLock)
    var record by remember { mutableStateOf<String?>(null) }
    // The record and whose it is; a failed look-up keeps the lock (with no Orbit to name).
    val found by produceState<Pair<String, Result<OrbitProfile?>>?>(null, record, appLock) {
        val id = record ?: return@produceState
        if (appLock != true) return@produceState
        value = id to try {
            Result.success(com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context.applicationContext, id))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
    val result = found?.takeIf { it.first == record }?.second
    val owner = result?.getOrNull()
    val known = appLock == false || (appLock == true && result != null)
    val enabled = appLock == true && result != null && (result.isFailure || owner != null)
    val lock = rememberOrbitLock(enabled)
    val unlockedRecord = record?.takeIf { known && !lock.locked }
    Box(Modifier.fillMaxSize()) {
        content(unlockedRecord) { record = it }
        if (enabled) {
            OrbitLockRecentsGuard(enabled = true)
            OrbitLockCover(orbit = owner, lock = lock, onBack = onBack)
        }
    }
}

/**
 * Keeps Orbit behind the app lock while it is on and not yet passed. The pages keep their saved
 * state while locked, so passing the check returns to where the user was.
 */
@Composable
internal fun OrbitAppLockGate(enabled: Boolean, orbit: OrbitProfile?, content: @Composable () -> Unit) {
    OrbitLockRecentsGuard(enabled)
    val lock = rememberOrbitLock(enabled)
    val holder = rememberSaveableStateHolder()
    if (!lock.locked) {
        holder.SaveableStateProvider("orbit") { content() }
        return
    }
    OrbitLockCover(orbit = orbit, lock = lock, onBack = null)
}

/** Keeps the recent apps view from showing what the lock covers, while the lock is on. */
@Composable
private fun OrbitLockRecentsGuard(enabled: Boolean) {
    val context = LocalContext.current
    val activity = context.lockActivity()
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(activity, enabled, lifecycle) {
        val window = activity?.window
        val secureFlag = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val alreadySecure = (window?.attributes?.flags?.and(secureFlag) ?: 0) != 0
        fun protectRecents() {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                activity?.setRecentsScreenshotEnabled(!enabled)
            } else if (enabled) {
                window?.addFlags(secureFlag)
            }
        }
        protectRecents()
        // Another protected page may remove its own flag when closing; restore ours before backgrounding.
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_RESUME) protectRecents()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (android.os.Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(true)
            else if (enabled && !alreadySecure) window?.clearFlags(secureFlag)
        }
    }
}

/** The lock screen, while [lock] says it shows. [onBack] is what back does on it; without it back leaves the app. */
@Composable
private fun OrbitLockCover(orbit: OrbitProfile?, lock: OrbitLockState, onBack: (() -> Unit)?) {
    if (!lock.locked) return
    // The lock has nothing to wait for; the launch mark opens onto it at once.
    com.ai.assistance.operit.ui.main.MarkLaunchReadyAfterFrame()
    // The lock wears Orbit's own look (its light or dark mode and colors), like the pages behind it.
    if (orbit != null) {
        OrbitAppearanceTheme(orbit) { OrbitLockScreen(orbit = orbit, resumed = lock.resumed, onBack = onBack) }
    } else {
        OrbitLockScreen(orbit = null, resumed = lock.resumed, onBack = onBack)
    }
}

@Composable
private fun OrbitLockScreen(orbit: OrbitProfile?, resumed: Boolean, onBack: (() -> Unit)?) {
    val context = LocalContext.current
    val name = orbit?.let { orbitName(it) } ?: stringResource(R.string.nav_orbit)
    val title = stringResource(R.string.orbit_app_lock_prompt_title, name)
    val check = rememberOrbitDeviceCheck { ok -> if (ok) OrbitAppLock.markUnlocked() }
    // The check shows by itself once per lock; after a cancel it waits for the button.
    LaunchedEffect(resumed) {
        if (resumed && !OrbitAppLock.autoPrompted) {
            OrbitAppLock.autoPrompted = true
            check(title)
        }
    }
    // Back leaves the app as it would from Orbit's first page (or leaves the locked page it covers);
    // it never skips the lock.
    // The lock's content follows the back swipe; its background stays, so nothing behind shows.
    val leaveBack = rememberOrbitBackMotion()
    OrbitBackHandler(leaveBack) {
        if (onBack != null) onBack() else context.lockActivity()?.moveTaskToBack(true)
    }
    com.ai.assistance.operit.ui.theme.FillsCaptionStrips(MaterialTheme.colorScheme.background)
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
    androidx.compose.foundation.layout.BoxWithConstraints(
        Modifier.fillMaxSize()
            .orbitDismissLayer(leaveBack)
            // Taps never reach anything behind the lock.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        val windowHeight = maxHeight
        // Centered when it fits; short windows and large text scroll, so the unlock button stays reachable.
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = windowHeight)
                .padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
        Column(
            Modifier.widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (orbit != null) {
                OrbitAvatar(orbit = orbit, size = 96)
            } else {
                Icon(CardIcons.get("lucide:lock-keyhole") ?: return@Column, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp))
            }
            Spacer(Modifier.height(20.dp))
            Text(name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.orbit_app_lock_locked_note), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            Spacer(Modifier.height(32.dp))
            OrbitDialogAction(onClick = { check(title) }) {
                Icon(CardIcons.get("lucide:fingerprint") ?: return@OrbitDialogAction, contentDescription = null,
                    modifier = Modifier.size(20.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.orbit_app_lock_unlock))
            }
        }
        }
    }
    }
}
