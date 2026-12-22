package com.ai.assistance.operit.features.orbit.credentials

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.appLanguageContext
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitAppLock
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.ui.features.orbit.OrbitAppearanceTheme
import com.ai.assistance.operit.ui.features.orbit.OrbitModalBottomSheet
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import com.ai.assistance.operit.ui.features.websession.browser.SiteIcon
import com.ai.assistance.operit.ui.theme.OperitTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Asks the user about a page's passkey request on a sheet over the browser, one request at a time. */
internal object OrbitPagePasskeyPrompt {
    sealed interface Choice {
        /** Sign in with [entry]; the user passed the check. */
        class Use(val entry: OrbitVault.Entry) : Choice
        /** Make the passkey; the user passed the check. */
        object Create : Choice
        /** Leave it to the phone's other password services. */
        object Elsewhere : Choice
        object Cancelled : Choice
    }

    /** [accounts] to sign in with, or [newAccount] (its name, maybe empty) to make a passkey for. */
    class Ask(val orbit: OrbitProfile, val site: String, val accounts: List<OrbitVault.Entry>, val newAccount: String?) {
        internal val shown = CompletableDeferred<Unit>()
        internal val answer = CompletableDeferred<Choice>()
        /** Completed when nobody waits for the answer any more: the sheet goes away. */
        internal val over = CompletableDeferred<Unit>()
    }

    internal const val EXTRA_ID = "orbit_page_passkey_id"
    /** A sheet the system kept from showing counts as cancelled. */
    private const val SHOW_TIMEOUT_MS = 5_000L
    private const val ANSWER_TIMEOUT_MS = 5 * 60_000L
    private const val RECHECK_MS = 500L

    private val turn = Mutex()
    private val asks = ConcurrentHashMap<String, Ask>()

    internal fun find(id: String?): Ask? = id?.let(asks::get)

    /** The user's choice; [Choice.Cancelled] when they closed the sheet or the page moved on ([stillWanted]). */
    suspend fun ask(context: Context, ask: Ask, stillWanted: () -> Boolean): Choice = turn.withLock {
        if (!stillWanted()) return@withLock Choice.Cancelled
        val id = UUID.randomUUID().toString()
        asks[id] = ask
        try {
            if (!withContext(Dispatchers.Main) { open(context, id) }) return@withLock Choice.Cancelled
            if (withTimeoutOrNull(SHOW_TIMEOUT_MS) { ask.shown.await() } == null) return@withLock Choice.Cancelled
            var waited = 0L
            while (waited < ANSWER_TIMEOUT_MS) {
                withTimeoutOrNull(RECHECK_MS) { ask.answer.await() }
                if (!stillWanted()) return@withLock Choice.Cancelled
                if (ask.answer.isCompleted) return@withLock ask.answer.await()
                waited += RECHECK_MS
            }
            Choice.Cancelled
        } finally {
            asks.remove(id)
            ask.over.complete(Unit)
            withContext(NonCancellable + Dispatchers.Main) {
                StandardBrowserSessionTools.browserHost?.stepAsideForSystemScreen(false)
            }
        }
    }

    private fun open(context: Context, id: String): Boolean = runCatching {
        // A browser floating over everything would cover the sheet.
        StandardBrowserSessionTools.browserHost?.stepAsideForSystemScreen(true)
        val front = ActivityLifecycleManager.getCurrentActivity()?.takeIf { !it.isFinishing && !it.isDestroyed }
        val from = front ?: context.applicationContext
        from.startActivity(Intent(from, OrbitPagePasskeyActivity::class.java).putExtra(EXTRA_ID, id).apply {
            if (front == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }.isSuccess
}

/**
 * The sheet of [OrbitPagePasskeyPrompt]: which account to sign in with, or the passkey about to be
 * made, then the user's fingerprint, face or screen lock.
 */
class OrbitPagePasskeyActivity : ComponentActivity() {
    private var ask: OrbitPagePasskeyPrompt.Ask? = null

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(appLanguageContext(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // The request ended, or the app restarted meanwhile: nothing to ask.
        val current = OrbitPagePasskeyPrompt.find(intent.getStringExtra(OrbitPagePasskeyPrompt.EXTRA_ID)) ?: return leave()
        ask = current
        current.shown.complete(Unit)
        enableEdgeToEdge()
        setContent {
            OperitTheme(updateSystemBars = false) {
                OrbitAppearanceTheme(current.orbit, updateAppAppearance = false) {
                    PasskeySheet(current, verify = { title ->
                        OrbitAppLock.checkStrong(this, title, getString(R.string.orbit_credential_prompt_note))
                    }, onGone = ::leave)
                }
            }
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) ask?.answer?.complete(OrbitPagePasskeyPrompt.Choice.Cancelled)
        super.onDestroy()
    }

    private fun leave() {
        if (isFinishing) return
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PasskeySheet(ask: OrbitPagePasskeyPrompt.Ask, verify: suspend (String) -> Boolean, onGone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var checking by remember { mutableStateOf(false) }
    val creating = ask.newAccount != null
    val unnamed = stringResource(R.string.orbit_page_passkey_unnamed)
    val title = if (creating) stringResource(R.string.orbit_credential_create_title, ask.site)
        else stringResource(R.string.orbit_page_passkey_use_title, ask.site)

    fun close() {
        scope.launch {
            try { sheetState.hide() } finally { onGone() }
        }
    }
    fun choose(choice: OrbitPagePasskeyPrompt.Choice) {
        ask.answer.complete(choice)
        close()
    }
    // A check the user backs out of leaves the sheet, so they can try again or pick another way.
    fun check(choice: OrbitPagePasskeyPrompt.Choice) {
        if (checking || ask.answer.isCompleted) return
        checking = true
        scope.launch {
            val ok = verify(title)
            checking = false
            if (ok) choose(choice)
        }
    }
    // The page moved on: nothing to answer any more.
    LaunchedEffect(ask) {
        ask.over.await()
        if (ask.answer.complete(OrbitPagePasskeyPrompt.Choice.Cancelled)) close()
    }

    OrbitModalBottomSheet(
        onDismissRequest = {
            ask.answer.complete(OrbitPagePasskeyPrompt.Choice.Cancelled)
            onGone()
        },
        dismissEnabled = !checking,
        sheetState = sheetState,
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(horizontal = 24.dp).padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            SiteIcon("https://${ask.site}", 56.dp)
            Spacer(Modifier.height(16.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(when {
                    creating -> R.string.orbit_page_passkey_create_desc
                    ask.accounts.size > 1 -> R.string.orbit_page_passkey_use_desc_several
                    else -> R.string.orbit_page_passkey_use_desc
                }, ask.orbit.name),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            Surface(shape = RoundedCornerShape(22.dp), color = colors.surface, modifier = Modifier.fillMaxWidth()) {
                Column {
                    if (creating) AccountRow(ask.newAccount.orEmpty().ifBlank { unnamed }, onClick = null)
                    else ask.accounts.forEachIndexed { index, entry ->
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = colors.outlineVariant.copy(alpha = 0.5f))
                        val name = entry.username.ifBlank { entry.passkey?.displayName.orEmpty() }.ifBlank { unnamed }
                        AccountRow(name, onClick = if (ask.accounts.size > 1) {
                            { check(OrbitPagePasskeyPrompt.Choice.Use(entry)) }
                        } else null)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
            // With several accounts the tap on one is the choice.
            if (creating || ask.accounts.size == 1) {
                Button(
                    onClick = {
                        check(if (creating) OrbitPagePasskeyPrompt.Choice.Create
                            else OrbitPagePasskeyPrompt.Choice.Use(ask.accounts.single()))
                    },
                    enabled = !checking, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) {
                    Text(stringResource(if (creating) R.string.orbit_page_passkey_create else R.string.orbit_page_passkey_use),
                        style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(8.dp))
            }
            Surface(
                onClick = { choose(OrbitPagePasskeyPrompt.Choice.Elsewhere) }, enabled = !checking,
                shape = RoundedCornerShape(50), color = colors.surface, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Box(Modifier.padding(horizontal = 20.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.orbit_page_passkey_elsewhere), style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun AccountRow(name: String, onClick: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 60.dp).padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(orbitIcon("fingerprint"), null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
        Spacer(Modifier.width(14.dp))
        // In full: accounts of one site may differ only at the end.
        Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (onClick != null) Icon(orbitIcon("chevron-right"), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
    }
}
