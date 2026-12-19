package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitRuntimeRestart

/**
 * The small "Restart" pill next to Orbit's status on its profile. For when Orbit seems stuck: it
 * stops all it is doing and starts clean, after one confirmation; chats and memory stay.
 */
@Composable
internal fun OrbitRestartButton(orbit: OrbitProfile, onBeforeRestart: () -> Unit) {
    val context = LocalContext.current
    val restarting by OrbitRuntimeRestart.restarting.collectAsState()
    val busy = orbit.id in restarting
    var asking by remember { mutableStateOf(false) }
    Surface(
        onClick = { if (!busy) asking = true },
        enabled = !busy,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            else Icon(orbitIcon("rotate-ccw"), contentDescription = null, modifier = Modifier.size(14.dp))
            Text(
                stringResource(if (busy) R.string.orbit_restart_working else R.string.orbit_restart_button),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
    if (asking) {
        OrbitConfirmDialog(
            title = stringResource(R.string.orbit_restart_title, orbitName(orbit)),
            message = stringResource(R.string.orbit_restart_message),
            confirmLabel = stringResource(R.string.orbit_restart_confirm),
            onConfirm = {
                asking = false
                onBeforeRestart()
                OrbitRuntimeRestart.start(context, orbit) { done ->
                    Toast.makeText(context.applicationContext,
                        if (done) R.string.orbit_restart_done else R.string.orbit_restart_partial, Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { asking = false },
        )
    }
}
