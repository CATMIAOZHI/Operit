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
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyProfile
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyRule
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxySettings
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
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
                val name = context.getString(moduleTitle(manifest.id))
                when {
                    manifest.id == NativeModuleTrust.PROXY -> {
                        OrbitProxyManager.reloadModule()
                        context.getString(R.string.orbit_modules_installed, name, manifest.version)
                    }
                    store.needsRestart(manifest.id) -> context.getString(R.string.orbit_modules_installed_restart, name, manifest.version)
                    else -> context.getString(R.string.orbit_modules_installed, name, manifest.version)
                }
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
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                            if (id == NativeModuleTrust.PROXY) {
                                TextButton(onClick = onOpenProxy) { Text(stringResource(R.string.orbit_modules_settings)) }
                            }
                            if (installed != null) {
                                TextButton(enabled = !busy, onClick = {
                                    if (id == NativeModuleTrust.PROXY && OrbitProxyManager.enabled) {
                                        message = context.getString(R.string.orbit_modules_proxy_in_use)
                                    } else {
                                        store.setEnabled(id, !installed.enabled)
                                    }
                                }) {
                                    Text(stringResource(if (installed.enabled) R.string.orbit_modules_disable else R.string.orbit_modules_enable))
                                }
                                TextButton(enabled = !busy, onClick = {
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
                OrbitDialogAction(enabled = !busy, onClick = importModule) {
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

/** A proxy group as the settings page shows it. */
private data class ProxyGroup(val name: String, val type: String, val now: String?, val all: List<String>, val hidden: Boolean) {
    val selectable: Boolean get() = type.equals("Selector", ignoreCase = true) || type.equals("select", ignoreCase = true)
}

private fun parseGroups(result: kotlinx.serialization.json.JsonElement): List<ProxyGroup> {
    val groups = ((result as? JsonObject)?.get("groups") as? JsonArray).orEmpty()
    return groups.mapNotNull { element ->
        val o = element as? JsonObject ?: return@mapNotNull null
        fun s(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
        ProxyGroup(
            name = s("name") ?: return@mapNotNull null,
            type = s("type").orEmpty(),
            now = s("now"),
            all = (o["all"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            hidden = (o["hidden"] as? JsonPrimitive)?.booleanOrNull == true,
        )
    }
}

private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()

/** The parts of Orbit a route can be set for, by their login at the proxy. */
private val routeFeatures = listOf(
    OrbitNet.Feature.MODEL.user to R.string.orbit_proxy_feature_model,
    OrbitNet.Feature.TOOL.user to R.string.orbit_proxy_feature_tool,
    OrbitNet.BROWSER to R.string.orbit_proxy_feature_other,
)

private val ruleTypeLabels = listOf(
    "DOMAIN-SUFFIX" to R.string.orbit_proxy_rule_suffix,
    "DOMAIN" to R.string.orbit_proxy_rule_domain,
    "DOMAIN-KEYWORD" to R.string.orbit_proxy_rule_keyword,
    "IP-CIDR" to R.string.orbit_proxy_rule_ip,
)

@Composable
private fun targetLabel(target: String): String = when (target) {
    "DIRECT" -> stringResource(R.string.orbit_proxy_target_direct)
    "REJECT" -> stringResource(R.string.orbit_proxy_target_reject)
    "" -> stringResource(R.string.orbit_proxy_target_follow)
    else -> target
}

/**
 * Orbit Proxy: on or off (a restart of Orbit), the subscription, how addresses are routed and the
 * node each group uses. With it on, Orbit goes online only through it.
 */
@Composable
internal fun OrbitProxyPage(onBack: () -> Unit, onOpenModules: () -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val settings = remember { OrbitProxySettings.get(context) }
    val status by OrbitProxyManager.status.collectAsState()
    val store = remember { NativeModuleStore.get(context) }
    val changes by store.changes.collectAsState()
    // Installed, and whether it is turned on; null while it is being read.
    val module by androidx.compose.runtime.produceState<NativeModuleStore.Installed?>(null, changes) {
        value = withContext(Dispatchers.IO) { store.installed(NativeModuleTrust.PROXY) }
    }
    val moduleReady = module?.enabled == true
    // Fixed for this run of Orbit: the switch takes effect on a restart.
    val enabled = remember { settings.enabled }
    var plan by remember { mutableStateOf(settings.plan) }
    var url by remember { mutableStateOf(settings.subscriptionUrl) }
    var updatedAt by remember { mutableStateOf(settings.sourceUpdatedAt) }
    var hasSource by remember { mutableStateOf(settings.hasSource) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmSwitch by remember { mutableStateOf(false) }
    var editingUrl by remember { mutableStateOf(false) }
    var addingRule by remember { mutableStateOf(false) }
    var pickingMode by remember { mutableStateOf(false) }
    var pickingRoute by remember { mutableStateOf<String?>(null) }
    var openGroup by remember { mutableStateOf<ProxyGroup?>(null) }
    var groups by remember { mutableStateOf<List<ProxyGroup>>(emptyList()) }
    var delays by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var testing by remember { mutableStateOf(false) }
    var groupsError by remember { mutableStateOf<String?>(null) }
    suspend fun loadGroups() {
        OrbitProxyManager.call("proxy.groups")
            .onSuccess { groups = parseGroups(it); groupsError = null }
            .onFailure { groupsError = it.message.orEmpty() }
    }
    LaunchedEffect(status.state) {
        if (status.state == OrbitProxyManager.State.READY) loadGroups()
    }
    fun savePlan(next: OrbitProxyPlan) {
        plan = next
        OrbitProxyManager.updatePlan(next)
    }
    val targets = remember(groups, plan) {
        (groups.filter { !it.hidden && it.name != "GLOBAL" }.map { it.name } +
            plan.rules.map { it.target } + plan.featureRoutes.values)
            .filter { it.isNotEmpty() && it != "DIRECT" && it != "REJECT" }.distinct() + listOf("DIRECT", "REJECT")
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = OrbitProxyManager.importProfile(uri)
            busy = false
            result.onSuccess {
                url = ""
                hasSource = true
                updatedAt = settings.sourceUpdatedAt
                message = resources.getString(if (enabled) R.string.orbit_proxy_source_saved_applying else R.string.orbit_proxy_source_saved)
            }.onFailure { message = resources.getString(R.string.orbit_proxy_failed, it.message.orEmpty()) }
        }
    }
    fun updateFrom(address: String) {
        busy = true
        scope.launch {
            val result = OrbitProxyManager.updateSubscription(address)
            busy = false
            result.onSuccess {
                url = settings.subscriptionUrl
                hasSource = true
                updatedAt = settings.sourceUpdatedAt
                message = resources.getString(if (enabled) R.string.orbit_proxy_source_saved_applying else R.string.orbit_proxy_source_saved)
            }.onFailure { message = resources.getString(R.string.orbit_proxy_failed, it.message.orEmpty()) }
        }
    }
    val cardColor = settingsCardColor(false)
    SettingsDialogs(SettingsDialogStyle.ORBIT) {
        LazyColumn(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding(),
            contentPadding = PaddingValues(20.dp, 8.dp, 20.dp, 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("header") { OrbitPageHeader(stringResource(R.string.orbit_proxy_title), onBack) }
            item("switch") {
                SettingsCard(backgroundColor = cardColor) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.orbit_proxy_switch),
                        subtitle = when {
                            !enabled && module == null -> stringResource(R.string.orbit_proxy_needs_module)
                            !enabled && !moduleReady -> stringResource(R.string.orbit_proxy_module_off)
                            !enabled && !hasSource -> stringResource(R.string.orbit_proxy_needs_source)
                            !enabled -> stringResource(R.string.orbit_proxy_off_note)
                            status.state == OrbitProxyManager.State.READY -> stringResource(R.string.orbit_proxy_ready)
                            status.state == OrbitProxyManager.State.FAILED ->
                                stringResource(R.string.orbit_proxy_failed_state, status.message.orEmpty())
                            else -> stringResource(R.string.orbit_proxy_starting)
                        },
                        checked = enabled,
                        enabled = enabled || (moduleReady && hasSource),
                        onCheckedChange = { confirmSwitch = true },
                        searchable = false,
                    )
                    status.warnings.takeIf { enabled && it.isNotEmpty() }?.let { warnings ->
                        Text(warnings.joinToString("\n"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
                    }
                    if (enabled && status.selectionUnreadable) {
                        SettingsRowDivider(inset = false)
                        SettingsNavRow(title = stringResource(R.string.orbit_proxy_clear_selection),
                            subtitle = stringResource(R.string.orbit_proxy_clear_selection_note),
                            onClick = {
                                if (!OrbitProxyManager.clearSelection()) {
                                    android.widget.Toast.makeText(context, R.string.orbit_proxy_msg_save_failed, android.widget.Toast.LENGTH_LONG).show()
                                }
                            }, searchable = false)
                    }
                    if (!moduleReady) {
                        SettingsRowDivider(inset = false)
                        SettingsNavRow(title = stringResource(R.string.orbit_modules_title),
                            subtitle = stringResource(if (module == null) R.string.orbit_proxy_install_module else R.string.orbit_proxy_module_off),
                            onClick = onOpenModules, searchable = false)
                    }
                }
            }
            item("source") {
                SettingsCard(backgroundColor = cardColor) {
                    SettingsNavRow(
                        title = stringResource(R.string.orbit_proxy_subscription),
                        subtitle = url.ifEmpty {
                            stringResource(if (hasSource) R.string.orbit_proxy_from_file else R.string.orbit_proxy_not_set)
                        },
                        onClick = { editingUrl = true },
                        searchable = false,
                    )
                    if (url.isNotEmpty()) {
                        SettingsRowDivider(inset = false)
                        SettingsNavRow(
                            title = stringResource(R.string.orbit_proxy_update_now),
                            subtitle = updatedAt.takeIf { it > 0 }?.let {
                                stringResource(R.string.orbit_proxy_updated_at, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)))
                            },
                            onClick = { if (!busy) updateFrom(url) },
                            searchable = false,
                        )
                    }
                    SettingsRowDivider(inset = false)
                    SettingsNavRow(title = stringResource(R.string.orbit_proxy_import_file), onClick = { if (!busy) filePicker.launch(arrayOf("*/*")) }, searchable = false)
                    if (busy) CircularProgressIndicator(Modifier.padding(8.dp).size(20.dp), strokeWidth = 2.dp)
                }
            }
            item("routing") {
                SettingsCard(backgroundColor = cardColor) {
                    SettingsNavRow(
                        title = stringResource(R.string.orbit_proxy_mode),
                        subtitle = stringResource(when (plan.mode) {
                            "global" -> R.string.orbit_proxy_mode_global
                            "direct" -> R.string.orbit_proxy_mode_direct
                            else -> R.string.orbit_proxy_mode_rule
                        }),
                        onClick = { pickingMode = true },
                        searchable = false,
                    )
                    SettingsRowDivider(inset = false)
                    SettingsSwitchRow(
                        title = stringResource(R.string.orbit_proxy_lan),
                        subtitle = stringResource(R.string.orbit_proxy_lan_note),
                        checked = plan.lanDirect,
                        onCheckedChange = { savePlan(plan.copy(lanDirect = it)) },
                        searchable = false,
                    )
                    routeFeatures.forEach { (feature, label) ->
                        SettingsRowDivider(inset = false)
                        SettingsNavRow(
                            title = stringResource(label),
                            subtitle = targetLabel(plan.featureRoutes[feature].orEmpty()),
                            onClick = { pickingRoute = feature },
                            searchable = false,
                        )
                    }
                }
            }
            item("rules_title") {
                Text(stringResource(R.string.orbit_proxy_rules), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
            }
            item("rules") {
                SettingsCard(backgroundColor = cardColor) {
                    if (plan.rules.isEmpty()) {
                        Text(stringResource(R.string.orbit_proxy_rules_empty), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
                    }
                    plan.rules.forEachIndexed { index, rule ->
                        if (index > 0) SettingsRowDivider(inset = false)
                        Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                Text(rule.value, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val type = ruleTypeLabels.firstOrNull { it.first == rule.type }?.second ?: R.string.orbit_proxy_rule_suffix
                                val who = routeFeatures.firstOrNull { it.first == rule.feature }?.second
                                Text(
                                    stringResource(type) + " → " + targetLabel(rule.target) + (who?.let { " · " + stringResource(it) } ?: ""),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { savePlan(plan.copy(rules = plan.rules.filterIndexed { i, _ -> i != index })) }) {
                                Text(stringResource(R.string.orbit_proxy_rule_delete))
                            }
                        }
                    }
                    SettingsRowDivider(inset = false)
                    SettingsNavRow(title = stringResource(R.string.orbit_proxy_rule_add), onClick = { addingRule = true }, searchable = false)
                }
            }
            val selectable = groups.filter { it.selectable && !it.hidden && (it.name != "GLOBAL" || plan.mode == "global") }
            groupsError?.takeIf { enabled && status.state == OrbitProxyManager.State.READY }?.let { error ->
                item("groups_failed") {
                    SettingsCard(backgroundColor = cardColor) {
                        SettingsNavRow(title = stringResource(R.string.orbit_proxy_groups_failed), subtitle = error,
                            onClick = { scope.launch { loadGroups() } }, searchable = false)
                    }
                }
            }
            if (enabled && selectable.isNotEmpty()) {
                item("groups_title") {
                    Text(stringResource(R.string.orbit_proxy_groups), style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
                }
                item("groups") {
                    SettingsCard(backgroundColor = cardColor) {
                        selectable.forEachIndexed { index, group ->
                            if (index > 0) SettingsRowDivider(inset = false)
                            SettingsNavRow(title = group.name, subtitle = group.now, onClick = { openGroup = group }, searchable = false)
                        }
                    }
                }
            }
            item("note") {
                Text(stringResource(R.string.orbit_proxy_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
            }
        }

        if (confirmSwitch) {
            OrbitDialog(
                onDismissRequest = { confirmSwitch = false },
                title = stringResource(if (enabled) R.string.orbit_proxy_turn_off_title else R.string.orbit_proxy_turn_on_title),
                text = { Text(stringResource(if (enabled) R.string.orbit_proxy_turn_off_text else R.string.orbit_proxy_turn_on_text)) },
                confirmButton = {
                    OrbitDialogAction(onClick = {
                        confirmSwitch = false
                        val activity = context.findActivity()
                        if (activity != null && !OrbitProxyManager.setEnabledAndRestart(activity, !enabled)) {
                            android.widget.Toast.makeText(context, R.string.orbit_proxy_msg_save_failed, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }) { Text(stringResource(R.string.orbit_proxy_restart)) }
                },
                dismissButton = {
                    OrbitDialogAction(secondary = true, onClick = { confirmSwitch = false }) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
        if (editingUrl) {
            var text by remember { mutableStateOf(url) }
            OrbitDialog(
                onDismissRequest = { editingUrl = false },
                title = stringResource(R.string.orbit_proxy_subscription),
                text = {
                    Column {
                        Text(stringResource(R.string.orbit_proxy_subscription_hint), style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(bottom = 8.dp))
                        OutlinedTextField(text, { text = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                            placeholder = { Text("https://") }, shape = RoundedCornerShape(14.dp))
                    }
                },
                confirmButton = {
                    OrbitDialogAction(enabled = text.startsWith("http://") || text.startsWith("https://"), onClick = {
                        editingUrl = false
                        updateFrom(text)
                    }) { Text(stringResource(R.string.orbit_proxy_download)) }
                },
                dismissButton = {
                    OrbitDialogAction(secondary = true, onClick = { editingUrl = false }) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
        if (pickingMode) {
            OrbitDialog(
                onDismissRequest = { pickingMode = false },
                title = stringResource(R.string.orbit_proxy_mode),
                text = {
                    Column {
                        listOf(
                            "rule" to R.string.orbit_proxy_mode_rule,
                            "global" to R.string.orbit_proxy_mode_global,
                            "direct" to R.string.orbit_proxy_mode_direct,
                        ).forEach { (mode, label) ->
                            Choice(stringResource(label), plan.mode == mode) {
                                pickingMode = false
                                savePlan(plan.copy(mode = mode))
                            }
                        }
                    }
                },
            )
        }
        pickingRoute?.let { feature ->
            OrbitDialog(
                onDismissRequest = { pickingRoute = null },
                title = stringResource(routeFeatures.first { it.first == feature }.second),
                text = {
                    Column {
                        (listOf("") + targets).forEach { target ->
                            Choice(targetLabel(target), plan.featureRoutes[feature].orEmpty() == target) {
                                pickingRoute = null
                                savePlan(plan.copy(featureRoutes = if (target.isEmpty()) plan.featureRoutes - feature else plan.featureRoutes + (feature to target)))
                            }
                        }
                    }
                },
            )
        }
        if (addingRule) {
            var type by remember { mutableStateOf("DOMAIN-SUFFIX") }
            var value by remember { mutableStateOf("") }
            var target by remember { mutableStateOf(targets.first()) }
            var feature by remember { mutableStateOf<String?>(null) }
            val valid = value.isNotBlank() && value.none { it == ',' || it == '(' || it == ')' || it.isWhitespace() }
            OrbitDialog(
                onDismissRequest = { addingRule = false },
                title = stringResource(R.string.orbit_proxy_rule_add),
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChipRow(ruleTypeLabels.map { it.first to stringResource(it.second) }, type) { type = it }
                        OutlinedTextField(value, { value = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                            placeholder = { Text(if (type == "IP-CIDR") "1.2.3.0/24" else "example.com") }, shape = RoundedCornerShape(14.dp))
                        Text(stringResource(R.string.orbit_proxy_rule_goes_to), style = MaterialTheme.typography.bodySmall)
                        ChipRow(targets.map { it to targetLabel(it) }, target) { target = it }
                        Text(stringResource(R.string.orbit_proxy_rule_for), style = MaterialTheme.typography.bodySmall)
                        ChipRow(listOf("" to stringResource(R.string.orbit_proxy_rule_for_all)) +
                            routeFeatures.map { it.first to stringResource(it.second) }, feature.orEmpty()) { feature = it.ifEmpty { null } }
                    }
                },
                confirmButton = {
                    OrbitDialogAction(enabled = valid, onClick = {
                        addingRule = false
                        savePlan(plan.copy(rules = plan.rules + OrbitProxyRule(type, value, target, feature)))
                    }) { Text(stringResource(R.string.orbit_proxy_rule_save)) }
                },
                dismissButton = {
                    OrbitDialogAction(secondary = true, onClick = { addingRule = false }) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
        openGroup?.let { group ->
            OrbitDialog(
                onDismissRequest = { openGroup = null },
                title = group.name,
                text = {
                    Column {
                        group.all.forEach { node ->
                            val delay = delays[node]
                            Choice(
                                title = node,
                                selected = group.now == node,
                                trailing = when {
                                    delay == null -> null
                                    delay > 0 -> "$delay ms"
                                    else -> stringResource(R.string.orbit_proxy_delay_failed)
                                },
                            ) {
                                scope.launch {
                                    OrbitProxyManager.select(group.name, node)
                                        .onFailure { message = resources.getString(R.string.orbit_proxy_failed, it.message.orEmpty()) }
                                    loadGroups()
                                    // Only while that group is still open: a closed dialog stays closed.
                                    if (openGroup?.name == group.name) openGroup = groups.firstOrNull { it.name == group.name }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    OrbitDialogAction(enabled = !testing, onClick = {
                        testing = true
                        scope.launch {
                            val gate = Semaphore(6)
                            val results = group.all.map { node ->
                                async {
                                    gate.withPermit {
                                        node to (OrbitProxyManager.call("delay.test", JsonObject(mapOf(
                                            "proxy" to JsonPrimitive(node), "timeout" to JsonPrimitive(5000),
                                        )), 10_000).getOrNull() as? JsonObject)?.get("value")?.let { (it as? JsonPrimitive)?.intOrNull }
                                    }
                                }
                            }.awaitAll()
                            delays = delays + results.associate { (node, value) -> node to (value ?: -2) }
                            testing = false
                        }
                    }) {
                        if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(stringResource(R.string.orbit_proxy_test_delay))
                    }
                },
            )
        }
        message?.let { text ->
            OrbitDialog(
                onDismissRequest = { message = null },
                title = stringResource(R.string.orbit_proxy_title),
                text = { Text(text) },
                confirmButton = { OrbitDialogAction(onClick = { message = null }) { Text(stringResource(android.R.string.ok)) } },
            )
        }
    }
}

@Composable
private fun Choice(title: String, selected: Boolean, trailing: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        trailing?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (key, label) ->
            FilterChip(selected = key == selected, onClick = { onPick(key) }, label = { Text(label, maxLines = 1) })
        }
    }
}
