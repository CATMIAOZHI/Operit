package com.ai.assistance.operit.ui.features.orbit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.common.markdown.rememberLocalFilePaths
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Goes to a place in the Orbit's own folder on its System files page, as OrbitNavigation.SystemFile names it. Null where
 * that page cannot come to the front: outside Orbit, and in a window over its pages.
 */
internal val LocalOrbitPathOpener = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** [own]: its place in the Orbit's own folder, as [LocalOrbitPathOpener] takes it; null outside of it. */
private class PathTarget(val file: File?, val isFolder: Boolean, val own: String?)

private fun placeOf(file: File, isFolder: Boolean, orbitFolder: File?): String? {
    val root = orbitFolder?.canonicalFile ?: return null
    val real = file.canonicalFile
    if (!real.startsWith(root)) return null
    return real.relativeTo(root).invariantSeparatorsPath + if (isFolder) "/" else ""
}

/**
 * What a tapped [path] shows. One in the Orbit's own folder opens on its System files page; another right here: its file
 * in Orbit's own viewer, what its folder holds, or that nothing is there.
 */
@Composable
internal fun OrbitPathScreen(path: String, onDismiss: () -> Unit) {
    val paths = rememberLocalFilePaths()
    val opener = LocalOrbitPathOpener.current
    // Read off the main thread; back gives up on it.
    val target by produceState<PathTarget?>(null, path, paths) {
        value = withContext(Dispatchers.IO) {
            val file = runCatching { paths.find(path) }.getOrNull()
            val isFolder = file?.isDirectory == true
            PathTarget(file, isFolder, file?.let { runCatching { placeOf(it, isFolder, paths.orbitFolder) }.getOrNull() })
        }
    }
    val found = target
    if (found == null) {
        BackHandler(onBack = onDismiss)
        if (rememberLate()) OrbitModalWindow(onDismissRequest = onDismiss) { Reading(Modifier.fillMaxSize()) }
        return
    }
    if (opener != null && found.own != null) {
        LaunchedEffect(found) {
            onDismiss()
            opener(found.own)
        }
        return
    }
    when {
        found.file == null -> NothingThere(path, onDismiss)
        found.isFolder -> FolderScreen(found.file, onDismiss)
        else -> OrbitMediaPreview.Screen(found.file, onDismiss = onDismiss)
    }
}

@Composable
private fun NothingThere(path: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    OrbitDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.orbit_path_missing_title),
        text = {
            Text(path, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.orbit_path_missing_text))
        },
        confirmButton = { OrbitDialogAction(onClick = onDismiss) { Text(stringResource(R.string.orbit_dialog_got_it)) } },
        dismissButton = {
            OrbitDialogAction(onClick = { onDismiss(); copyOrbitText(context, path) }, secondary = true) {
                Text(stringResource(R.string.orbit_path_copy))
            }
        },
    )
}

/** Whether what shows this has been waiting long enough to say so; a quick read shows nothing in between. */
@Composable
private fun rememberLate(): Boolean {
    val late by produceState(false) {
        delay(300)
        value = true
    }
    return late
}

@Composable
private fun Reading(modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp) }
}

private class FolderItem(val file: File, val isFolder: Boolean, val size: Long) {
    val order = file.name.lowercase()
}

/** A folder that was opened: what it holds, null until read, and how far down its list was. */
private class OpenFolder(val file: File) {
    val list = LazyListState()
    var items by mutableStateOf<Result<List<FolderItem>>?>(null)

    suspend fun read() {
        items = withContext(Dispatchers.IO) {
            try {
                val files = file.listFiles() ?: throw IOException("Cannot list $file")
                Result.success(files.map {
                    ensureActive()
                    // Kind and size in one look; a link that leads nowhere has neither.
                    val about = runCatching { Files.readAttributes(it.toPath(), BasicFileAttributes::class.java) }.getOrNull()
                    FolderItem(it, about?.isDirectory == true, about?.size() ?: 0)
                }.sortedWith(compareBy({ !it.isFolder }, { it.order })))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
}

/** What [root] holds: a folder in it opens here too, and back leads up to [root] before it closes. */
@Composable
private fun FolderScreen(root: File, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    // From [root] down to the one shown; those above keep their place in the list.
    var open by remember(root) { mutableStateOf(listOf(OpenFolder(root))) }
    var opened by remember(root) { mutableStateOf<File?>(null) }
    val here = open.last()
    val folder = here.file
    val up: () -> Unit = { if (open.size > 1) open = open.dropLast(1) else onDismiss() }
    LaunchedEffect(here) { here.read() }
    OrbitModalWindow(onDismissRequest = onDismiss) {
        BackHandler(enabled = open.size > 1) { up() }
        Column(Modifier.fillMaxSize().background(colors.background).statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                OrbitCircleButton(orbitIcon("arrow-left"), stringResource(R.string.back), up)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(folder.name.ifEmpty { folder.path }, style = MaterialTheme.typography.titleMedium, color = colors.onBackground,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(folder.path, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.StartEllipsis)
                }
                Spacer(Modifier.width(8.dp))
                OrbitCircleButton(orbitIcon("copy"), stringResource(R.string.orbit_path_copy), { copyOrbitText(context, folder.path) })
            }
            val items = here.items
            val listed = items?.getOrNull()
            // Its own for each folder, so a list still moving never carries into the next.
            key(here) {
                when {
                    items == null -> if (rememberLate()) Reading(Modifier.fillMaxWidth().padding(24.dp))
                    listed.isNullOrEmpty() -> Text(
                        stringResource(if (listed == null) R.string.orbit_path_folder_failed else R.string.orbit_path_folder_empty),
                        Modifier.fillMaxWidth().padding(24.dp), color = colors.onSurfaceVariant,
                    )
                    else -> LazyColumn(
                        Modifier.weight(1f).navigationBarsPadding(), here.list, PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        items(listed, key = { it.file.name }) { item ->
                            OrbitListRow(
                                icon = orbitIcon(if (item.isFolder) "folder" else orbitFileIcon(item.file.name)),
                                title = item.file.name,
                                detail = null,
                                meta = if (item.isFolder) stringResource(R.string.orbit_path_folder)
                                    else android.text.format.Formatter.formatShortFileSize(context, item.size),
                                onClick = { if (item.isFolder) open = open + OpenFolder(item.file) else opened = item.file },
                                showChevron = true,
                            )
                        }
                    }
                }
            }
        }
    }
    opened?.let { file -> OrbitMediaPreview.Screen(file) { opened = null } }
}
