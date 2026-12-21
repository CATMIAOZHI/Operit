package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitMailAuth
import com.ai.assistance.operit.features.orbit.OrbitMijiaBox
import com.ai.assistance.operit.features.orbit.OrbitMijiaCloud
import com.ai.assistance.operit.features.orbit.OrbitServiceAccount
import com.ai.assistance.operit.features.orbit.OrbitServiceAccounts
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private sealed interface MijiaStep {
    object Getting : MijiaStep
    class Waiting(val url: String) : MijiaStep
    object Reading : MijiaStep
    object Saving : MijiaStep
    class Failed(val message: String) : MijiaStep
}

/**
 * Connects Mi Home: the user signs in on Xiaomi's page, in this phone's browser or on another phone
 * by scanning the code, while this waits for Xiaomi to say they did.
 */
@Composable
internal fun OrbitMijiaConnectDialog(
    orbitId: String,
    connector: OrbitConnectorCatalog.Connector,
    existing: OrbitServiceAccount?,
    onDismiss: () -> Unit,
    onConnected: (OrbitServiceAccount) -> Unit,
) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var step by remember { mutableStateOf<MijiaStep>(MijiaStep.Getting) }
    var showQr by remember { mutableStateOf(false) }
    val connected by rememberUpdatedState(onConnected)

    LaunchedEffect(attempt) {
        step = MijiaStep.Getting
        try {
            val login = withContext(Dispatchers.IO) { OrbitMijiaCloud.startLogin() }
            step = MijiaStep.Waiting(login.url)
            val session = withContext(Dispatchers.IO) { OrbitMijiaCloud.awaitLogin(login) }
            step = MijiaStep.Reading
            val before = existing?.config?.get("user_id")
            if (before != null && before != session.userId) {
                step = MijiaStep.Failed(context.getString(R.string.orbit_connectors_err_wrong_service_account, session.userId, existing.label))
                return@LaunchedEffect
            }
            val homes = withContext(Dispatchers.IO) { OrbitMijiaBox.verify(session) }
            // From here on it cannot be dismissed, so a saved account is always reported.
            step = MijiaStep.Saving
            val saved = withContext(NonCancellable) {
                OrbitServiceAccounts.save(
                    context = context, orbitId = orbitId, connectorId = connector.id,
                    label = session.userId, subtitle = homes.filter { it.isNotBlank() }.take(3).joinToString("、"),
                    config = mapOf("user_id" to session.userId), secrets = session.toSecrets(),
                    replaceId = existing?.id, identityKey = "user:${session.userId}",
                )
            }
            connected(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OrbitMijiaCloud.LoginExpired) {
            step = MijiaStep.Failed(context.getString(R.string.orbit_connectors_mijia_expired))
        } catch (e: Exception) {
            // Only what failed: an address or answer here could carry the sign-in.
            AppLogger.w("OrbitConnectors", "Mi Home sign-in failed: ${e.javaClass.simpleName}")
            step = MijiaStep.Failed(context.getString(when {
                e is java.io.IOException -> R.string.orbit_connectors_err_network
                e is OrbitMijiaCloud.LoginUnfinished || e is OrbitMijiaCloud.SessionRefused ||
                    e is OrbitMijiaCloud.CloudError || e is OrbitMijiaCloud.Unclear -> R.string.orbit_connectors_mijia_unfinished
                "at most" in e.message.orEmpty().lowercase() -> R.string.orbit_connectors_err_too_many_service
                else -> R.string.orbit_connectors_err_other
            }))
        }
    }

    val saving = step is MijiaStep.Saving
    val url = (step as? MijiaStep.Waiting)?.url
    // The code takes the place of the text and of the other button; the buttons left scroll with it,
    // so a small screen can still show the code whole.
    val scanning = showQr && url != null
    val polite = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    val actions: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (val now = step) {
                is MijiaStep.Failed -> Text(stringResource(R.string.orbit_connectors_failed, now.message),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    modifier = polite.padding(horizontal = 4.dp))
                else -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(when (now) {
                        MijiaStep.Getting -> R.string.orbit_connectors_mijia_getting
                        MijiaStep.Reading -> R.string.orbit_connectors_mijia_reading
                        MijiaStep.Saving -> R.string.orbit_connectors_saving
                        else -> R.string.orbit_connectors_mijia_waiting
                    }), style = MaterialTheme.typography.bodySmall, modifier = polite)
                }
            }
            if (step is MijiaStep.Failed) {
                OrbitDialogAction(onClick = { attempt++ }) { Text(stringResource(R.string.orbit_connectors_retry)) }
            } else {
                if (!scanning) OrbitDialogAction(enabled = url != null, onClick = {
                    if (url != null) try {
                        OrbitMailAuth.openInBrowser(context, url)
                    } catch (_: Exception) {
                        Toast.makeText(context, R.string.orbit_connectors_err_open_browser, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.orbit_connectors_mijia_open)) }
                OrbitDialogAction(enabled = url != null, secondary = true, onClick = { showQr = !showQr }) {
                    Text(stringResource(if (scanning) R.string.orbit_connectors_mijia_qr_hide else R.string.orbit_connectors_mijia_qr))
                }
            }
        }
    }
    val cancel: @Composable () -> Unit = {
        TextButton(onClick = onDismiss, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.cancel))
        }
    }
    OrbitDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        dismissEnabled = !saving,
        title = stringResource(if (existing != null) R.string.orbit_connector_card_relogin_title else R.string.orbit_connector_card_title,
            connector.name),
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                existing?.let { Text(it.label, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium) }
                if (scanning) {
                    QrCode(url.orEmpty())
                    actions()
                    cancel()
                } else {
                    Text(stringResource(R.string.orbit_connectors_mijia_hint), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.orbit_connectors_mijia_note), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = actions.takeUnless { scanning },
        dismissButton = cancel.takeUnless { scanning },
    )
}

@Composable
private fun QrCode(url: String) {
    // null while it is drawn, then the code or why there is none.
    val drawn by produceState<Result<android.graphics.Bitmap>?>(null, url) {
        value = withContext(Dispatchers.Default) { runCatching { linkQrBitmap(url, 600) } }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val bitmap = drawn?.getOrNull()
        if (drawn?.isFailure == true) {
            Text(stringResource(R.string.orbit_connectors_mijia_qr_failed), style = MaterialTheme.typography.bodyMedium)
        } else {
            if (bitmap != null) Image(bitmap.asImageBitmap(), stringResource(R.string.orbit_connectors_mijia_qr_image),
                Modifier.size(200.dp).clip(RoundedCornerShape(16.dp)))
            else Spacer(Modifier.size(200.dp))
            Text(stringResource(R.string.orbit_connectors_mijia_qr_note), style = MaterialTheme.typography.bodySmall)
        }
    }
}
