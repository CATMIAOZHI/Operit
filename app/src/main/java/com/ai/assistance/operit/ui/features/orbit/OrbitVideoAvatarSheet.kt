package com.ai.assistance.operit.ui.features.orbit

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitVideoAvatar
import kotlinx.coroutines.launch

private fun OrbitVideoAvatar.State.label(): Int = when (this) {
    OrbitVideoAvatar.State.IDLE -> R.string.orbit_avatar_video_idle
    OrbitVideoAvatar.State.THINKING -> R.string.orbit_avatar_video_thinking
    OrbitVideoAvatar.State.TOOL -> R.string.orbit_avatar_video_tool
}

/**
 * Picks a short clip for each state of a video avatar. The clips are made ready on the phone, then
 * a request with the set's number goes to Orbit's chat box, and Orbit changes its own avatar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitVideoAvatarSheet(orbit: OrbitProfile, onDraft: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // Picked clips by state, as strings so they survive the page being rebuilt.
    var picks by rememberSaveable(orbit.id) { mutableStateOf(mapOf<String, String>()) }
    // Read permissions this sheet asked for; ones the app already held for another use stay.
    var owned by rememberSaveable(orbit.id) { mutableStateOf(setOf<String>()) }
    var working by remember { mutableStateOf<OrbitVideoAvatar.State?>(null) }
    var busy by remember { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf(OrbitVideoAvatar.State.IDLE) }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { value -> value != SheetValue.Hidden || !busy },
    )
    /** Gives back [uri]'s permission once no state uses it, if this sheet took it. */
    fun release(uri: String, stillPicked: Map<String, String>) {
        if (uri !in owned || uri in stillPicked.values) return
        owned = owned - uri
        runCatching {
            context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    fun setPick(key: String, uri: String?) {
        val old = picks[key]
        val next = if (uri == null) picks - key else picks + (key to uri)
        picks = next
        if (old != null && old != uri) release(old, next)
    }
    fun close() {
        val all = picks.values.toSet()
        picks = emptyMap()
        all.forEach { release(it, emptyMap()) }
        onDismiss()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        val text = uri.toString()
        val held = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        if (!held) {
            // Kept readable while the sheet is open, also after the app is rebuilt.
            val took = runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isSuccess
            if (took) owned = owned + text
        }
        setPick(picking.key, text)
    }
    fun submit() {
        if (busy || picks[OrbitVideoAvatar.State.IDLE.key] == null) return
        busy = true
        scope.launch {
            val chosen = OrbitVideoAvatar.State.entries.mapNotNull { state -> picks[state.key]?.let { state to Uri.parse(it) } }.toMap()
            val message = try {
                val id = OrbitVideoAvatar.import(context.applicationContext, orbit.id, chosen) { working = it }
                resources.getString(R.string.orbit_avatar_draft_video, id)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                val reason = (error as? OrbitVideoAvatar.ImportException)?.reason
                android.widget.Toast.makeText(
                    context,
                    resources.getString(
                        when (reason) {
                            OrbitVideoAvatar.Reason.TOO_LARGE -> R.string.orbit_avatar_video_too_large
                            OrbitVideoAvatar.Reason.TOO_LONG -> R.string.orbit_avatar_video_too_long
                            OrbitVideoAvatar.Reason.UNREADABLE -> R.string.orbit_avatar_video_unreadable
                            else -> R.string.orbit_avatar_video_failed
                        },
                    ),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                null
            } finally {
                busy = false
                working = null
            }
            if (message != null) {
                // The request reaches the chat box first, so closing the sheet cannot lose it.
                onDraft(message)
                try {
                    sheetState.hide()
                } finally {
                    close()
                }
            }
        }
    }

    OrbitModalBottomSheet(onDismissRequest = { if (!busy) close() }, sheetState = sheetState, dismissEnabled = !busy) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
        ) {
            Text(
                stringResource(R.string.orbit_avatar_video),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            Text(
                stringResource(R.string.orbit_avatar_video_note, orbitName(orbit), OrbitVideoAvatar.MAX_SECONDS),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 16.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OrbitVideoAvatar.State.entries.forEach { state ->
                    val picked = picks[state.key]
                    val name by androidx.compose.runtime.produceState(picked?.let { Uri.parse(it).lastPathSegment }, picked) {
                        value = picked?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { displayName(context, Uri.parse(it)) } }
                    }
                    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(state.label()), style = MaterialTheme.typography.titleSmall)
                                Text(
                                    name ?: stringResource(
                                        if (state == OrbitVideoAvatar.State.IDLE) R.string.orbit_avatar_video_idle_hint
                                        else R.string.orbit_avatar_video_optional
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (working == state) {
                                CircularProgressIndicator(Modifier.padding(horizontal = 12.dp).size(20.dp), strokeWidth = 2.dp)
                            } else {
                                if (picked != null && state != OrbitVideoAvatar.State.IDLE) {
                                    TextButton(enabled = !busy, onClick = { setPick(state.key, null) }) {
                                        Text(stringResource(R.string.orbit_avatar_video_remove))
                                    }
                                }
                                TextButton(enabled = !busy, onClick = {
                                    picking = state
                                    picker.launch(arrayOf("video/*", "image/webp", "image/gif"))
                                }) {
                                    Text(stringResource(if (picked == null) R.string.orbit_avatar_video_pick else R.string.orbit_avatar_video_change))
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.size(20.dp))
            Button(
                onClick = ::submit,
                enabled = !busy && picks[OrbitVideoAvatar.State.IDLE.key] != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.orbit_avatar_video_working))
                } else {
                    Text(stringResource(R.string.orbit_avatar_video_submit, orbitName(orbit)))
                }
            }
        }
    }
}

private fun displayName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull() ?: uri.lastPathSegment
