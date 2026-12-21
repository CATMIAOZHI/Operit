package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.features.orbit.OrbitVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Which of an Orbit's vault pages ask for the user's fingerprint or screen lock on the way in: the
 * whole vault, or the passwords, two-step and API key pages one by one. The two-step page's own
 * switch of earlier versions is its setting here.
 */
internal object VaultLock {
    data class Setting(val all: Boolean, val tabs: Set<VaultTab>) {
        fun locks(tab: VaultTab) = all || tab in tabs
    }

    /** The pages that can be locked one by one; the settings page only with the whole vault. */
    val pages = listOf(VaultTab.PASSWORDS, VaultTab.TOTP, VaultTab.KEYS)

    private fun prefs(context: Context) = context.getSharedPreferences("orbit_totp", Context.MODE_PRIVATE)

    private fun key(tab: VaultTab, orbitId: String) = when (tab) {
        VaultTab.TOTP -> "lock_$orbitId"
        else -> "lock_${tab.name.lowercase()}_$orbitId"
    }

    fun read(context: Context, orbitId: String): Setting {
        val p = prefs(context)
        return Setting(p.getBoolean("lock_all_$orbitId", false), pages.filterTo(mutableSetOf()) { p.getBoolean(key(it, orbitId), false) })
    }

    fun save(context: Context, orbitId: String, setting: Setting): Boolean =
        prefs(context).edit().putBoolean("lock_all_$orbitId", setting.all).apply {
            pages.forEach { putBoolean(key(it, orbitId), it in setting.tabs) }
        }.commit()
}

/** The vault page an entry is listed on, and so the lock it is behind. */
internal fun OrbitVault.Entry.vaultTab(): VaultTab = when (kind) {
    OrbitVault.LOGIN, OrbitVault.PASSKEY -> VaultTab.PASSWORDS
    OrbitVault.TOTP -> VaultTab.TOTP
    else -> VaultTab.KEYS
}

/**
 * One visit to an Orbit's vault, shared by its pages and the entries opened from them. A page the
 * user passed the check for stays open until they leave the vault or the app leaves the screen;
 * with the whole vault locked one check opens every page.
 */
@Stable
internal class VaultLockSession(private val orbitId: String, private val scope: CoroutineScope) {
    /** Null until read; every page stays closed till then. */
    var setting by mutableStateOf<VaultLock.Setting?>(null)
        private set
    /** Without a screen lock there is nothing to check with, so nothing is ever closed. */
    var secure by mutableStateOf(true)
        internal set
    var saving by mutableStateOf(false)
        private set
    private var passedAll by mutableStateOf(false)
    private var passed by mutableStateOf(emptySet<VaultTab>())
    /** Counts the times the vault closed, so a save that ends after a close opens nothing. */
    private var visit = 0
    /** The page waiting on the system check and what it runs once passed; one at a time. */
    internal var pending: Pair<Any, () -> Unit>? = null
    /** The app left the screen while the check showed: unless the check is passed, the vault closes. */
    internal var stoppedWhileChecking = false

    val loading get() = setting == null

    /** Whether [tab] shows nothing until the user passes the check. */
    fun locked(tab: VaultTab): Boolean {
        val s = setting ?: return true
        return s.locks(tab) && secure && !passedAll && tab !in passed
    }

    /** Whether the user passed the check for [tab] on this visit (or there is nothing to check). */
    fun passed(tab: VaultTab) = !secure || passedAll || tab in passed

    fun pass(tab: VaultTab) {
        if (setting?.all == true) passedAll = true else passed = passed + tab
    }

    fun close() {
        visit++
        passedAll = false
        passed = emptySet()
    }

    suspend fun load(context: Context) {
        if (setting == null) setting = withContext(Dispatchers.IO) { VaultLock.read(context, orbitId) }
    }

    /**
     * Saves the setting [change] makes of the current one, one save at a time, on the vault's own
     * scope so leaving the settings page does not drop it. The user has just passed the check, so
     * pages they turned on stay open this visit.
     */
    fun save(context: Context, change: (VaultLock.Setting) -> VaultLock.Setting, onDone: (Boolean) -> Unit) {
        val old = setting ?: return
        if (saving) return
        val next = change(old)
        saving = true
        val startedIn = visit
        val app = context.applicationContext
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { VaultLock.save(app, orbitId, next) }.getOrDefault(false) }
            if (ok) {
                setting = next
                if (visit == startedIn) {
                    if (next.all && !old.all) passedAll = true
                    passed = passed + (next.tabs - old.tabs)
                }
            }
            saving = false
            onDone(ok)
        }
    }
}

/**
 * The vault visit of the Orbit screen. [open]: one of the vault's pages is in the page stack;
 * leaving them all closes the vault again. The app leaving the screen closes it too, unless it
 * left for the system's own check.
 */
@Composable
internal fun rememberVaultLockSession(orbitId: String, open: Boolean): VaultLockSession {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = remember(orbitId) { VaultLockSession(orbitId, scope) }
    LaunchedEffect(session, open) {
        if (!open) {
            session.close()
            return@LaunchedEffect
        }
        session.secure = OrbitAppLock.deviceSecure(context)
        session.load(context)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                // The system's PIN screen stops the app too; its answer decides then.
                Lifecycle.Event.ON_STOP -> if (session.pending == null) session.close() else session.stoppedWhileChecking = true
                Lifecycle.Event.ON_RESUME -> session.secure = OrbitAppLock.deviceSecure(context)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return session
}

/** A vault page's way to ask for the user's check. */
internal class VaultCheck(private val session: VaultLockSession, private val owner: Any, private val launch: () -> Unit) {
    /** Runs [action] once the user passes the check; at once without a screen lock. A second ask while one shows is dropped. */
    fun ask(action: () -> Unit) {
        if (!session.secure) {
            action()
            return
        }
        if (session.pending != null) return
        session.pending = owner to action
        launch()
    }

    /** Opens [tab] once the user passes the check. */
    fun unlock(tab: VaultTab) = ask { session.pass(tab) }

    /** Runs [action] on [tab]: at once when the user passed the check for it this visit, else after the check (which opens it). */
    fun guard(tab: VaultTab, action: () -> Unit) {
        if (session.passed(tab)) action() else ask {
            session.pass(tab)
            action()
        }
    }
}

@Composable
internal fun rememberVaultCheck(session: VaultLockSession): VaultCheck {
    val title = stringResource(R.string.orbit_vault_title)
    val owner = remember(session) { Any() }
    val check = rememberOrbitDeviceCheck { ok ->
        val waiting = session.pending
        // An answer to a check this page did not ask (it asked one, left, and another page asks now) is not its own.
        if (waiting?.first !== owner) return@rememberOrbitDeviceCheck
        session.pending = null
        if (!ok && session.stoppedWhileChecking) session.close()
        session.stoppedWhileChecking = false
        if (ok) waiting?.second?.invoke()
    }
    // A page gone while its check shows leaves no ask behind to block the next page's.
    DisposableEffect(session, owner) {
        onDispose {
            if (session.pending?.first === owner) {
                session.pending = null
                if (session.stoppedWhileChecking) session.close()
                session.stoppedWhileChecking = false
            }
        }
    }
    return remember(session, owner, check, title) { VaultCheck(session, owner) { check(title) } }
}

/** A closed page: what it holds shows once the user passes the check ([loading]: the setting is still being read). */
@Composable
internal fun VaultLockedView(loading: Boolean, onUnlock: () -> Unit) {
    if (loading) {
        OrbitDelayedSpinner()
        return
    }
    Column(
        Modifier.fillMaxWidth().padding(top = 40.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(orbitIcon("lock"), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.orbit_vault_locked), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Button(onClick = onUnlock, shape = RoundedCornerShape(50)) {
            Text(stringResource(R.string.orbit_totp_unlock))
        }
    }
}
