package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.credentials.OrbitCredentialPreferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Makes Orbit the phone's preferred password and passkey service with ADB debugging (Shizuku) or
 * Root, for phones such as Xiaomi's that keep their own service first. Without either, it shows the
 * steps that turn one on. A change keeps running when the sheet closes and says how it ended.
 */
@RequiresApi(34)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultPreferredSheet(orbitName: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val colors = MaterialTheme.colorScheme
    var tick by remember { mutableIntStateOf(0) }
    // Back from Shizuku or the system's settings, the steps read again.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val setup = rememberDeviceSetup(tick)
    val working = setup?.access?.working == true
    val running by OrbitCredentialPreferred.running.collectAsState()
    // Null while it is being read; the buttons wait for a fresh answer.
    var status by remember { mutableStateOf<OrbitCredentialPreferred.Status?>(null) }
    var saved by remember { mutableStateOf(false) }
    LaunchedEffect(tick, working, running) {
        status = null
        if (running != null) return@LaunchedEffect
        saved = withContext(Dispatchers.IO) { OrbitCredentialPreferred.hasSaved(app) }
        status = if (working) OrbitCredentialPreferred.status(app) else OrbitCredentialPreferred.Status.NO_ACCESS
    }
    val preferred = status == OrbitCredentialPreferred.Status.PREFERRED
    val ready = working && running == null &&
        (status == OrbitCredentialPreferred.Status.PREFERRED || status == OrbitCredentialPreferred.Status.NOT_PREFERRED)
    fun start(action: OrbitCredentialPreferred.Action) {
        OrbitCredentialPreferred.start(app, action) { result ->
            val message = when (result) {
                OrbitCredentialPreferred.Result.DONE -> if (action == OrbitCredentialPreferred.Action.RESTORE)
                    R.string.orbit_vault_preferred_restored else R.string.orbit_vault_preferred_done
                OrbitCredentialPreferred.Result.NO_ACCESS -> R.string.orbit_vault_preferred_no_access
                OrbitCredentialPreferred.Result.FAILED -> R.string.orbit_vault_preferred_failed
            }
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
    }
    OrbitModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(horizontal = 24.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.orbit_vault_preferred_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            Text(stringResource(R.string.orbit_vault_preferred_desc), style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant)
            when {
                setup == null -> OrbitDelayedSpinner()
                !working -> {
                    Text(stringResource(R.string.orbit_vault_preferred_needs_access), style = MaterialTheme.typography.titleSmall)
                    DeviceAccessSteps(orbitName, setup, onRefresh = { tick++ }, onBeginGrant = {})
                }
                preferred && running == null -> Text(stringResource(R.string.orbit_vault_preferred_already),
                    style = MaterialTheme.typography.bodyMedium, color = colors.primary)
            }
            Spacer(Modifier.size(4.dp))
            Button(
                enabled = ready && !preferred, shape = RoundedCornerShape(50), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                onClick = { start(OrbitCredentialPreferred.Action.APPLY) },
            ) {
                SheetButtonLabel(
                    stringResource(if (preferred && running == null) R.string.orbit_vault_preferred_set else R.string.orbit_vault_preferred_button),
                    busy = running == OrbitCredentialPreferred.Action.APPLY,
                )
            }
            if (saved || running == OrbitCredentialPreferred.Action.RESTORE) TextButton(
                onClick = { start(OrbitCredentialPreferred.Action.RESTORE) }, enabled = ready,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                SheetButtonLabel(stringResource(R.string.orbit_vault_preferred_restore),
                    busy = running == OrbitCredentialPreferred.Action.RESTORE)
            }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text(stringResource(R.string.close), style = MaterialTheme.typography.titleMedium, color = colors.onSurface,
                    textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun SheetButtonLabel(text: String, busy: Boolean) {
    androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp,
                color = androidx.compose.material3.LocalContentColor.current)
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}
