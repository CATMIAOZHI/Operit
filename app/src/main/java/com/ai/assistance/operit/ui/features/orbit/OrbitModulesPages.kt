package com.ai.assistance.operit.ui.features.orbit

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.NativeModuleDownloads
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyProfile
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyRule
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxySettings
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
import com.ai.assistance.operit.ui.components.resourceDownloadFraction
import com.ai.assistance.operit.ui.components.resourceDownloadProgressText
import com.ai.assistance.operit.util.OnDemandResources
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogStyle
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogs
import com.ai.assistance.operit.ui.features.settings.components.SettingsNavRow
import com.ai.assistance.operit.ui.features.settings.components.SettingsRowDivider
import com.ai.assistance.operit.ui.features.settings.components.SettingsSwitchRow
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.text.DateFormat
import java.util.Date

private fun moduleTitle(id: String): Int = when (id) {
    NativeModuleTrust.PROXY -> R.string.orbit_module_proxy
    else -> R.string.orbit_module_live2d
}

private fun moduleDesc(id: String): Int = when (id) {
    NativeModuleTrust.PROXY -> R.string.orbit_module_proxy_desc
    else -> R.string.orbit_module_live2d_desc
}

/** A module file that would not install, said simply. */
private fun Context.moduleFailure(error: Throwable): String {
    val text = error.message.orEmpty()
    val reason = when {
        "older than" in text -> R.string.orbit_modules_error_older
        "signed" in text || "signature" in text || "trusted key" in text -> R.string.orbit_modules_error_unsigned
        " is for " in text || "Android API" in text || "Orbit version" in text -> R.string.orbit_modules_error_phone
        "does not know" in text -> R.string.orbit_modules_error_unknown
        else -> R.string.orbit_modules_error_damaged
    }
    return getString(R.string.orbit_modules_failed, getString(reason))
}

/** What installing [manifest] means for the user, a restart included when one is due. */
private fun Context.moduleInstalledText(manifest: com.ai.assistance.operit.features.orbit.modules.NativeModuleManifest): String {
    val name = getString(moduleTitle(manifest.id))
    return if (manifest.id != NativeModuleTrust.PROXY && NativeModuleStore.get(this).needsRestart(manifest.id)) {
        getString(R.string.orbit_modules_installed_restart, name, manifest.version)
    } else {
        getString(R.string.orbit_modules_installed, name, manifest.version)
    }
}

/** How a module download ended, said simply. */
private fun Context.moduleOutcomeText(outcome: NativeModuleDownloads.Outcome): String = when (outcome) {
    is NativeModuleDownloads.Outcome.Installed -> moduleInstalledText(outcome.manifest)
    is NativeModuleDownloads.Outcome.Failed -> when (val e = outcome.error) {
        // Already written for the user by the downloader (cancelled, no space, no network…).
        is com.ai.assistance.operit.util.ResourceDownloadException ->
            getString(R.string.orbit_modules_download_failed, e.message.orEmpty())
        else -> moduleFailure(e)
    }
}

/**
 * Getting [id] from where Orbit's modules are published: "download and install" (with its size)
 * when it is missing, "update" when a newer one is out, the progress while it comes, and a way to
 * look again when the list could not be read. How it ended shows as a toast, on whatever page.
 */
@Composable
internal fun ModuleDownloadAction(
    id: String,
    installed: NativeModuleStore.Installed?,
    enabled: Boolean,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    // null while it is read; a failure is told apart from "nothing newer".
    var entries by remember { mutableStateOf<Result<List<NativeModuleDownloads.Entry>>?>(null) }
    var checking by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entries = runCatching { NativeModuleDownloads.catalog() } }
    val active by NativeModuleDownloads.active.collectAsState()
    val downloads by OnDemandResources.downloads.collectAsState()
    if (id in active) {
        val state = downloads[NativeModuleDownloads.downloadId(id)]
        Column(modifier.fillMaxWidth()) {
            Text(
                if (state != null && state.error == null) stringResource(R.string.orbit_modules_downloading, resourceDownloadProgressText(state))
                else stringResource(R.string.orbit_modules_installing),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state != null && state.error == null) {
                LinearProgressIndicator(progress = { resourceDownloadFraction(state) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
            }
        }
        return
    }
    val listed = entries?.getOrNull()
    val entry = listed?.let { NativeModuleDownloads.entryFor(context, it, id) }
    val newer = entry != null && installed != null && entry.versionCode > installed.manifest.versionCode
    val listFailed = entries?.isFailure == true
    // Installed and the newest, or installed and the list still coming: nothing to offer.
    if (installed != null && !newer && !listFailed) return
    fun begin(found: NativeModuleDownloads.Entry) =
        NativeModuleDownloads.start(app, found, moduleTitle(id)) { app.moduleOutcomeText(it) }
    OrbitDialogAction(
        enabled = enabled && !checking,
        secondary = installed != null && !newer,
        modifier = modifier.fillMaxWidth(),
        onClick = {
            if (entry != null && (installed == null || newer)) {
                begin(entry)
                return@OrbitDialogAction
            }
            // The list did not come (or is old): ask again now that the user wants it.
            checking = true
            scope.launch {
                val fresh = runCatching { NativeModuleDownloads.catalog(fresh = true) }
                checking = false
                entries = fresh
                val found = fresh.getOrNull()?.let { NativeModuleDownloads.entryFor(context, it, id) }
                when {
                    fresh.isFailure -> onMessage(context.getString(R.string.orbit_modules_list_failed))
                    found == null -> onMessage(context.getString(R.string.orbit_modules_none_for_phone))
                    installed != null && found.versionCode <= installed.manifest.versionCode ->
                        onMessage(context.getString(R.string.orbit_modules_up_to_date))
                    // A newer one: the button now says "update to …" with its size; the user taps it.
                    installed != null -> Unit
                    else -> begin(found)
                }
            }
        },
    ) {
        if (checking) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            val size = entry?.let { android.text.format.Formatter.formatShortFileSize(context, it.bytes) }
            Text(
                when {
                    newer && entry != null && size != null -> stringResource(R.string.orbit_modules_update, entry.version, size)
                    installed != null -> stringResource(R.string.orbit_modules_check_update)
                    size != null -> stringResource(R.string.orbit_modules_download_size, size)
                    else -> stringResource(R.string.orbit_modules_download)
                },
            )
        }
    }
}


/** The largest module file taken in (a module may hold up to 768 MB of files, packed smaller). */
private const val MAX_MODULE_FILE = 800L * 1024 * 1024

/** Copies the picked file aside, installs it as a module and says what happened. */
private fun installModule(context: Context, uri: Uri): String {
    val copy = File(context.cacheDir, "module-import-${System.nanoTime()}.orbitmod")
    val damaged = context.getString(R.string.orbit_modules_failed, context.getString(R.string.orbit_modules_error_damaged))
    return try {
        val opened = context.contentResolver.openInputStream(uri)?.use { input ->
            copy.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_MODULE_FILE) return damaged
                    out.write(buffer, 0, n)
                }
            }
            true
        } ?: false
        if (!opened) return damaged
        val store = NativeModuleStore.get(context)
        store.install(copy).fold(
            onSuccess = { manifest ->
                if (manifest.id == NativeModuleTrust.PROXY) OrbitProxyManager.reloadModule()
                context.moduleInstalledText(manifest)
            },
            onFailure = { context.moduleFailure(it) },
        )
    } catch (e: java.io.IOException) {
        context.getString(R.string.orbit_proxy_failed, context.getString(R.string.orbit_proxy_file_unreadable))
    } catch (e: SecurityException) {
        context.getString(R.string.orbit_proxy_failed, context.getString(R.string.orbit_proxy_file_unreadable))
    } finally {
        copy.delete()
    }
}

/** A file picker that installs the picked module file; returns what to call to open it. */
@Composable
internal fun rememberModuleImporter(onBusy: (Boolean) -> Unit, onResult: (String) -> Unit): () -> Unit {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            onBusy(true)
            val text = try {
                withContext(Dispatchers.IO) { installModule(context, uri) }
            } finally {
                onBusy(false)
            }
            onResult(text)
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Orbit's optional modules: which are installed, adding or updating one from a file, removing one. */
@Composable
internal fun OrbitModulesPage(onBack: () -> Unit, onOpenProxy: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val store = remember { NativeModuleStore.get(context) }
    val changes by store.changes.collectAsState()
    val modules by androidx.compose.runtime.produceState<List<Pair<String, NativeModuleStore.Installed?>>?>(null, changes) {
        value = withContext(Dispatchers.IO) { NativeModuleTrust.KNOWN.toList().sorted().map { it to store.installed(it) } }
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }
    val importModule = rememberModuleImporter(onBusy = { busy = it }, onResult = { message = it })
    val scope = rememberCoroutineScope()
    val cardColor = settingsCardColor(false)
    val downloading by NativeModuleDownloads.active.collectAsState()
    SettingsDialogs(SettingsDialogStyle.ORBIT) {
        LazyColumn(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding(),
            contentPadding = PaddingValues(20.dp, 8.dp, 20.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("header") { OrbitPageHeader(stringResource(R.string.orbit_modules_title), onBack) }
            item("intro") {
                Text(stringResource(R.string.orbit_modules_intro), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
            }
            if (modules == null) item("loading") {
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
            modules.orEmpty().forEach { (id, installed) ->
                item(id) {
                    SettingsCard(backgroundColor = cardColor) {
                        Text(stringResource(moduleTitle(id)), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(moduleDesc(id)), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                        Text(
                            when {
                                installed == null -> stringResource(R.string.orbit_modules_not_installed)
                                !installed.enabled -> stringResource(R.string.orbit_modules_installed_off, installed.manifest.version)
                                else -> stringResource(R.string.orbit_modules_installed_on, installed.manifest.version)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (installed?.enabled == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        ModuleDownloadAction(id, installed, enabled = !busy, onMessage = { message = it }, modifier = Modifier.padding(top = 12.dp))
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                            if (id == NativeModuleTrust.PROXY) {
                                TextButton(onClick = onOpenProxy) { Text(stringResource(R.string.orbit_modules_settings)) }
                            }
                            if (installed != null) {
                                TextButton(enabled = !busy && id !in downloading, onClick = {
                                    if (id == NativeModuleTrust.PROXY && OrbitProxyManager.enabled) {
                                        message = context.getString(R.string.orbit_modules_proxy_in_use)
                                    } else {
                                        store.setEnabled(id, !installed.enabled)
                                    }
                                }) {
                                    Text(stringResource(if (installed.enabled) R.string.orbit_modules_disable else R.string.orbit_modules_enable))
                                }
                                TextButton(enabled = !busy && id !in downloading, onClick = {
                                    if (id == NativeModuleTrust.PROXY && OrbitProxyManager.enabled) {
                                        message = context.getString(R.string.orbit_modules_proxy_in_use)
                                    } else {
                                        removing = id
                                    }
                                }) {
                                    Text(stringResource(R.string.orbit_modules_remove), color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
            item("import") {
                OrbitDialogAction(enabled = !busy, onClick = importModule, secondary = true) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Text(stringResource(R.string.orbit_modules_import))
                }
            }
        }
        message?.let { text ->
            OrbitDialog(
                onDismissRequest = { message = null },
                title = stringResource(R.string.orbit_modules_title),
                text = { Text(text) },
                confirmButton = { OrbitDialogAction(onClick = { message = null }) { Text(stringResource(android.R.string.ok)) } },
            )
        }
        removing?.let { id ->
            OrbitDialog(
                onDismissRequest = { removing = null },
                title = stringResource(R.string.orbit_modules_remove_title, stringResource(moduleTitle(id))),
                text = { Text(stringResource(R.string.orbit_modules_remove_text)) },
                confirmButton = {
                    OrbitDialogAction(destructive = true, onClick = {
                        removing = null
                        // An update that started meanwhile would put it back: let it finish first.
                        if (id in NativeModuleDownloads.active.value) return@OrbitDialogAction
                        busy = true
                        scope.launch {
                            withContext(Dispatchers.IO) { store.uninstall(id) }
                            busy = false
                        }
                    }) { Text(stringResource(R.string.orbit_modules_remove)) }
                },
                dismissButton = {
                    OrbitDialogAction(secondary = true, onClick = { removing = null }) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
    }
}
