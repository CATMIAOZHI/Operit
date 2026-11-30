package com.ai.assistance.operit.ui.features.orbit

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.chat.components.attachments.VideoAttachmentPlayer
import java.io.File

/**
 * Pictures, videos and sounds shown inside the app, with share and "open in another app" at the
 * top. Any other file gets a page of its own first (name, size, open in another app, share), the
 * way a chat app shows a file before handing it on.
 */
internal object OrbitMediaPreview {
    private val IMAGE = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic")
    private val PLAYABLE = setOf("mp4", "webm", "mkv", "mov", "3gp", "m4v", "mp3", "wav", "m4a", "ogg", "aac", "flac", "opus")

    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isImage(name: String) = ext(name) in IMAGE

    /** True when the file opens in one of Orbit's own viewers (picture, player, web page or plain text). */
    fun canPreview(name: String) =
        ext(name) in IMAGE || ext(name) in PLAYABLE || OrbitWebPreview.canShow(name) || OrbitTextPreview.canShow(name)

    /**
     * Which viewer goes by the stored copy's own name; [name], the one the user knows the file by,
     * is the title of the file page, and [mime], its type when known, goes to the app it opens in.
     */
    @Composable
    fun Screen(file: File, name: String = file.name, mime: String? = null, onDismiss: () -> Unit) {
        when {
            !canPreview(file.name) -> FilePage(file, name, mime, onDismiss)
            isImage(file.name) -> OrbitImageViewer(file, file.name, onDismiss)
            ext(file.name) in PLAYABLE -> Player(file, onDismiss)
            OrbitWebPreview.canShow(file.name) -> OrbitWebPreview.Screen(file, onDismiss)
            else -> OrbitTextPreview.Screen(file, onDismiss)
        }
    }

    @Composable
    private fun FilePage(file: File, name: String, mime: String?, onDismiss: () -> Unit) {
        val context = LocalContext.current
        val colors = MaterialTheme.colorScheme
        // Read off the main thread; the size shows once known.
        val size by androidx.compose.runtime.produceState<Long?>(null, file) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { file.takeIf { it.isFile }?.length() }
        }
        val ext = ext(name).uppercase().take(5)
        OrbitModalWindow(
            onDismissRequest = onDismiss,
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Column(Modifier.fillMaxSize().background(colors.background).statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Surface(onClick = onDismiss, shape = CircleShape, color = colors.surface, modifier = Modifier.size(44.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(orbitIcon("arrow-left"), stringResource(R.string.common_close), Modifier.size(22.dp))
                        }
                    }
                }
                // Centered in the room left; scrolls when that is too low (landscape, large text).
                androidx.compose.foundation.layout.BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight).padding(horizontal = 32.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Surface(shape = RoundedCornerShape(24.dp), color = colors.surface, modifier = Modifier.size(96.dp)) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Icon(orbitIcon(orbitFileIcon(name)), null, Modifier.size(36.dp), tint = colors.onSurface)
                            if (ext.isNotEmpty()) {
                                Text(ext, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurfaceVariant, maxLines = 1)
                            }
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                    Text(name, style = MaterialTheme.typography.titleMedium, color = colors.onBackground, textAlign = TextAlign.Center,
                        maxLines = 4, overflow = TextOverflow.Ellipsis)
                    size?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(android.text.format.Formatter.formatShortFileSize(context, it),
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.orbit_file_page_hint), style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OrbitDialogAction(onClick = { openOrbitFile(context, mime) { file } }) {
                        Text(stringResource(R.string.orbit_chat_text_open_other))
                    }
                    OrbitDialogAction(onClick = { shareOrbitFile(context, mime) { file } }, secondary = true) {
                        Text(stringResource(R.string.orbit_file_share))
                    }
                }
            }
        }
    }

    @Composable
    private fun Player(file: File, onDismiss: () -> Unit) {
        val context = LocalContext.current
        OrbitModalWindow(
            onDismissRequest = onDismiss,
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                VideoAttachmentPlayer(
                    uri = Uri.fromFile(file),
                    modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(top = 76.dp),
                    autoPlay = true,
                )
                OrbitViewerButton(Icons.Default.Close, stringResource(R.string.common_close),
                    Modifier.align(Alignment.TopStart).statusBarsPadding().padding(16.dp), onClick = onDismiss)
                Row(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(16.dp)) {
                    OrbitViewerButton(orbitIcon("share-2"), stringResource(R.string.orbit_file_share)) {
                        shareOrbitFile(context) { file }
                    }
                    Spacer(Modifier.width(10.dp))
                    OrbitViewerButton(orbitIcon("external-link"), stringResource(R.string.orbit_chat_text_open_other)) {
                        openOrbitFile(context) { file }
                    }
                }
            }
        }
    }
}

/** A round see-through button on a dark full-screen viewer. */
@Composable
internal fun OrbitViewerButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(onClick = onClick, enabled = enabled, shape = CircleShape, color = Color.Black.copy(alpha = 0.5f),
        modifier = modifier.size(44.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(22.dp), tint = if (enabled) Color.White else Color.White.copy(alpha = 0.38f))
        }
    }
}
