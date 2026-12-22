package com.ai.assistance.operit.ui.features.orbit

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.proxy.OrbitDnsPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitGeoPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitMitmPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyData
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyEngine
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyProfile
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxySettings
import com.ai.assistance.operit.features.orbit.proxy.OrbitRuleSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.text.DateFormat
import java.util.Date

private fun lines(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

/** FlClash's DNS page: the user's own servers, fixed addresses, the answers as they come, a lookup. */
@Composable
internal fun DnsScreen(env: ProxyEnv) {
    val scope = rememberCoroutineScope()
    val dns = env.plan.dns
    var enabled by remember { mutableStateOf(dns.enabled) }
    var servers by remember { mutableStateOf(dns.nameservers.joinToString("\n")) }
    var fallback by remember { mutableStateOf(dns.fallback.joinToString("\n")) }
    var defaults by remember { mutableStateOf(dns.defaultNameservers.joinToString("\n")) }
    var ipv6 by remember { mutableStateOf(dns.ipv6) }
    var hosts by remember { mutableStateOf(dns.hosts.entries.joinToString("\n") { "${it.key} ${it.value}" }) }
    var lookup by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf<String?>(null) }
    var records by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var seq by remember { mutableLongStateOf(0L) }
    val onScreen = proxyPageOnScreen()
    LaunchedEffect(env.ready, onScreen) {
        while (env.ready && onScreen) {
            var more = false
            OrbitProxyManager.call("orbit.dns", buildJsonObject { put("after", seq) }, 8_000).onSuccess { result ->
                val o = result as? JsonObject ?: return@onSuccess
                val fresh = o["entries"].arr().filterIsInstance<JsonObject>()
                if (fresh.isNotEmpty()) records = (records + fresh).takeLast(300)
                seq = o.n("seq").coerceAtLeast(seq)
                more = (o["more"] as? JsonPrimitive)?.contentOrNull == "true"
            }
            if (!more) delay(1500)
        }
    }
    fun save() {
        val hostMap = lines(hosts).mapNotNull { line ->
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2) parts[0] to parts[1].trim() else null
        }.toMap()
        env.savePlan(env.plan.copy(dns = OrbitDnsPlan(enabled, lines(servers), lines(fallback), lines(defaults), ipv6, hostMap)))
        env.toast(env.str(R.string.orbit_px_saved_applying))
    }
    PxPage(stringResource(R.string.orbit_px_dns), env.close, actions = {
        DashHeaderButton("check", stringResource(R.string.orbit_proxy_rule_save), ::save, filled = true)
    }) {
        item("own") {
            DashSwitchItem(ItemPos.ONLY, stringResource(R.string.orbit_px_dns_own), stringResource(R.string.orbit_px_dns_own_note), enabled) { enabled = it }
        }
        if (enabled) {
            item("servers_t") { DashSection(stringResource(R.string.orbit_px_dns_servers)) }
            item("servers") { PxTextArea(servers, { servers = it }, "https://223.5.5.5/dns-query") }
            item("fallback_t") { DashSection(stringResource(R.string.orbit_px_dns_fallback)) }
            item("fallback") { PxTextArea(fallback, { fallback = it }, "https://1.1.1.1/dns-query", minHeight = 72) }
            item("defaults_t") { DashSection(stringResource(R.string.orbit_px_dns_default)) }
            item("defaults") { PxTextArea(defaults, { defaults = it }, "223.5.5.5", minHeight = 72) }
            item("ipv6") { DashSwitchItem(ItemPos.ONLY, stringResource(R.string.orbit_px_ipv6), null, ipv6) { ipv6 = it } }
        }
        item("hosts_t") { DashSection(stringResource(R.string.orbit_px_hosts), Modifier.padding(top = 8.dp)) }
        item("hosts") { PxTextArea(hosts, { hosts = it }, "example.com 1.2.3.4", minHeight = 72) }
        item("tools_t") { DashSection(stringResource(R.string.orbit_px_dns_tools), Modifier.padding(top = 8.dp)) }
        item("lookup") {
            DashTextFieldItem(ItemPos.FIRST, stringResource(R.string.orbit_px_dns_lookup), lookup, { lookup = it }, "example.com", false) {
                if (lookup.isBlank()) return@DashTextFieldItem
                scope.launch {
                    answer = OrbitProxyManager.call("dns.query", buildJsonObject { put("name", lookup.trim()) }, 15_000).fold({ r ->
                        (r as? JsonObject)?.get("answers").arr().filterIsInstance<JsonObject>().joinToString("\n") { a -> "${a.s("data")}  (TTL ${a.n("ttl")})" }
                            .ifEmpty { env.str(R.string.orbit_px_dns_no_answer) }
                    }, { it.message.orEmpty() })
                }
            }
        }
        answer?.let { text -> item("answer") { DashListItem(ItemPos.MIDDLE) { Text(text, style = DashText.style(13).copy(fontFamily = FontFamily.Monospace)) } } }
        item("flush") {
            PxAction(ItemPos.LAST, "eraser", stringResource(R.string.orbit_px_dns_clear_cache), enabled = env.ready) {
                scope.launch {
                    OrbitProxyManager.call("dns.clearCache", JsonObject(emptyMap()), 8_000)
                        .onSuccess { env.toast(env.str(R.string.orbit_px_done)) }.onFailure { env.toast(it.message.orEmpty()) }
                }
            }
        }
        item("records_t") { DashSection(stringResource(R.string.orbit_px_dns_records), Modifier.padding(top = 8.dp)) }
        if (!env.ready) item("off") { DashNullStatus("globe", stringResource(R.string.orbit_proxy_dash_core_off)) }
        val shown = records.asReversed().take(150)
        itemsIndexed(shown, key = { _, r -> "d_${r.n("seq")}" }) { index, r ->
            DashListItem(ItemPos.of(index, shown.size), minHeight = 44.dp) {
                Text("${r.s("domain")}  ${r.s("type")}", style = DashText.style(14, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(r["answers"].arr().mapNotNull { it.str() }.joinToString(", ").ifEmpty { r.s("error").orEmpty().ifEmpty { r.s("rcode").orEmpty() } },
                        r.s("upstream").orEmpty(), "${r.n("delay")} ms", if (r["cached"].str() == "true") env.str(R.string.orbit_px_cached) else "")
                        .filter { it.isNotEmpty() }.joinToString(" · "),
                    style = DashText.label(), maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** FlClash's rule providers: rule sets by link, each sending its addresses one way. */
@Composable
internal fun RuleSetsScreen(env: ProxyEnv) {
    var editing by remember { mutableStateOf<Int?>(null) }
    val sets = env.plan.ruleSets
    PxPage(stringResource(R.string.orbit_px_rule_sets), env.close, actions = {
        DashHeaderButton("circle-plus", stringResource(R.string.orbit_proxy_rule_add), { editing = -1 })
    }) {
        item("note") { Text(stringResource(R.string.orbit_px_rule_sets_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        if (sets.isEmpty()) item("none") { DashNullStatus("list-tree", stringResource(R.string.orbit_px_rule_sets_none)) }
        itemsIndexed(sets, key = { i, s -> "rs_${i}_${s.name}" }) { index, set ->
            DashListItem(ItemPos.of(index, sets.size), onClick = { editing = index }, trailing = {
                DashIconButton("trash-2", stringResource(R.string.orbit_proxy_rule_delete), {
                    env.savePlan(env.plan.copy(ruleSets = sets.filterIndexed { i, _ -> i != index }))
                })
            }) {
                Text(set.name, style = DashText.style(16, FontWeight.SemiBold))
                Text("${set.behavior} · ${set.format} → ${env.targetLabel(set.target)}", style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(set.url, style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    editing?.let { index ->
        RuleSetForm(env, sets.getOrNull(index), onClose = { editing = null }) { set ->
            editing = null
            env.savePlan(env.plan.copy(ruleSets = if (index in sets.indices) sets.toMutableList().also { it[index] = set } else sets + set))
        }
    }
}

@Composable
private fun RuleSetForm(env: ProxyEnv, initial: OrbitRuleSet?, onClose: () -> Unit, onSave: (OrbitRuleSet) -> Unit) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var url by remember { mutableStateOf(initial?.url.orEmpty()) }
    var behavior by remember { mutableStateOf(initial?.behavior ?: "domain") }
    var format by remember { mutableStateOf(initial?.format ?: "yaml") }
    var target by remember { mutableStateOf(initial?.target ?: env.targets.firstOrNull().orEmpty()) }
    var hours by remember { mutableStateOf((initial?.intervalHours ?: 24).toString()) }
    var sheet by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val nameBad = !OrbitProxyProfile.ruleSetName.matches(name.trim())
    val urlBad = !(url.trim().startsWith("https://") || url.trim().startsWith("http://"))
    DashFormPage(stringResource(if (initial == null) R.string.orbit_px_rule_set_add else R.string.orbit_px_rule_set_edit), error, onClose, {
        if (nameBad) error = env.str(R.string.orbit_px_rule_set_name_bad)
        else if (urlBad) error = env.str(R.string.orbit_proxy_url_bad)
        else onSave(OrbitRuleSet(name.trim(), url.trim(), behavior, format, target, hours.toIntOrNull()?.coerceIn(1, 720) ?: 24))
    }) {
        DashTextFieldItem(ItemPos.FIRST, stringResource(R.string.orbit_proxy_profile_name), name, { name = it }, "my-set", false) {}
        DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_proxy_profile_url), url, { url = it.trim() }, "https://", false) {}
        DashOptionItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_behavior), behavior, { sheet = "behavior" })
        DashOptionItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_format), format, { sheet = "format" })
        DashOptionItem(ItemPos.MIDDLE, stringResource(R.string.orbit_proxy_rule_strategy), env.targetLabel(target), { sheet = "target" })
        DashTextFieldItem(ItemPos.LAST, stringResource(R.string.orbit_px_interval_hours), hours, { hours = it.filter(Char::isDigit) }, "24", false) {}
    }
    when (sheet) {
        "behavior" -> DashSelectionSheet(stringResource(R.string.orbit_px_behavior), listOf("domain", "ipcidr", "classical"), behavior, { it }, { sheet = null }, onPick = { behavior = it; sheet = null })
        "format" -> DashSelectionSheet(stringResource(R.string.orbit_px_format), listOf("yaml", "text", "mrs"), format, { it }, { sheet = null }, onPick = { format = it; sheet = null })
        "target" -> DashSelectionSheet(stringResource(R.string.orbit_proxy_rule_strategy), env.targets, target, { env.targetLabel(it) }, { sheet = null }, onPick = { target = it; sheet = null })
    }
}

/** FlClash's resources page: the geo databases, updated now or on a schedule, from where the user says. */
@Composable
internal fun ResourcesScreen(env: ProxyEnv) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val geo = env.plan.geo
    var auto by remember { mutableStateOf(geo.autoUpdate) }
    var hours by remember { mutableStateOf(geo.intervalHours.toString()) }
    var mmdb by remember { mutableStateOf(geo.mmdbUrl) }
    var geosite by remember { mutableStateOf(geo.geositeUrl) }
    var geoip by remember { mutableStateOf(geo.geoipUrl) }
    var asn by remember { mutableStateOf(geo.asnUrl) }
    var busy by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    LaunchedEffect(refresh) {
        files = withContext(Dispatchers.IO) {
            val home = OrbitProxyEngine.home(context)
            listOf("GEOIP.metadb", "geoip.metadb", "Country.mmdb", "geoip.db", "GEOSITE.dat", "GeoSite.dat", "ASN.mmdb", "GeoIP.dat")
                .map { File(home, it) }.filter { it.isFile }
        }
    }
    PxPage(stringResource(R.string.orbit_px_resources), env.close, actions = {
        DashHeaderButton("check", stringResource(R.string.orbit_proxy_rule_save), {
            env.savePlan(env.plan.copy(geo = OrbitGeoPlan(auto, hours.toIntOrNull()?.coerceIn(1, 720) ?: 24, geoip.trim(), geosite.trim(), mmdb.trim(), asn.trim())))
            env.toast(env.str(R.string.orbit_px_saved_applying))
        }, filled = true)
    }) {
        item("files_t") { DashSection(stringResource(R.string.orbit_px_geo_files)) }
        if (files.isEmpty()) item("files_none") { DashNullStatus("database", stringResource(R.string.orbit_px_geo_none)) }
        itemsIndexed(files, key = { _, f -> f.name }) { index, file ->
            DashListItem(ItemPos.of(index, files.size)) {
                Text(file.name, style = DashText.style(15, FontWeight.SemiBold))
                Text("${trafficText(file.length())} · ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(file.lastModified()))}", style = DashText.label())
            }
        }
        item("update_t") { DashSection(stringResource(R.string.orbit_px_geo_update_now), Modifier.padding(top = 8.dp)) }
        val kinds = listOf("MMDB" to R.string.orbit_px_geo_mmdb, "GEOSITE" to R.string.orbit_px_geo_geosite, "ASN" to R.string.orbit_px_geo_asn)
        itemsIndexed(kinds, key = { _, k -> "u_${k.first}" }) { index, (kind, label) ->
            PxAction(ItemPos.of(index, kinds.size), if (busy == kind) "loader" else "refresh-cw", stringResource(label), enabled = env.ready && busy == null) {
                busy = kind
                scope.launch {
                    OrbitProxyManager.call("geo.update", buildJsonObject { put("type", kind) }, 180_000)
                        .onSuccess { env.toast(env.str(R.string.orbit_px_done)) }.onFailure { env.toast(it.message.orEmpty()) }
                    busy = null
                    refresh++
                }
            }
        }
        item("auto_t") { DashSection(stringResource(R.string.orbit_px_geo_auto), Modifier.padding(top = 8.dp)) }
        item("auto") { DashSwitchItem(ItemPos.FIRST, stringResource(R.string.orbit_px_geo_auto_switch), null, auto) { auto = it } }
        item("hours") { DashTextFieldItem(ItemPos.LAST, stringResource(R.string.orbit_px_interval_hours), hours, { hours = it.filter(Char::isDigit) }, "24", false) {} }
        item("urls_t") { DashSection(stringResource(R.string.orbit_px_geo_urls), Modifier.padding(top = 8.dp)) }
        item("mmdb") { DashTextFieldItem(ItemPos.FIRST, "MMDB", mmdb, { mmdb = it }, stringResource(R.string.orbit_px_default), false) {} }
        item("geosite") { DashTextFieldItem(ItemPos.MIDDLE, "GeoSite", geosite, { geosite = it }, stringResource(R.string.orbit_px_default), false) {} }
        item("geoip") { DashTextFieldItem(ItemPos.MIDDLE, "GeoIP", geoip, { geoip = it }, stringResource(R.string.orbit_px_default), false) {} }
        item("asn") { DashTextFieldItem(ItemPos.LAST, "ASN", asn, { asn = it }, stringResource(R.string.orbit_px_default), false) {} }
    }
}

/** FlClash's on-demand settings, the other way round: on these Wi-Fi networks Orbit goes direct. */
@Composable
internal fun WifiScreen(env: ProxyEnv) {
    val context = LocalContext.current
    val settings = remember { OrbitProxySettings.get(context) }
    var list by remember { mutableStateOf(settings.wifiExceptions) }
    var adding by remember { mutableStateOf("") }
    var ssid by remember { mutableStateOf(OrbitProxyManager.currentSsid()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ssid = OrbitProxyManager.currentSsid()
        OrbitProxyManager.checkWifi()
    }
    fun save(next: List<String>) {
        list = next.distinct()
        settings.wifiExceptions = list
        OrbitProxyManager.checkWifi()
    }
    PxPage(stringResource(R.string.orbit_px_wifi), env.close) {
        item("note") { Text(stringResource(R.string.orbit_px_wifi_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        item("current") {
            val name = ssid
            if (name == null) {
                PxAction(ItemPos.ONLY, "map-pin", stringResource(R.string.orbit_px_wifi_unknown), stringResource(R.string.orbit_px_wifi_permission)) {
                    permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            } else {
                PxAction(ItemPos.ONLY, "wifi", stringResource(R.string.orbit_px_wifi_add_current, name), enabled = name !in list) { save(list + name) }
            }
        }
        item("add") {
            DashTextFieldItem(ItemPos.ONLY, stringResource(R.string.orbit_px_wifi_add), adding, { adding = it }, stringResource(R.string.orbit_px_wifi_name), false) {
                if (adding.isNotBlank()) { save(list + adding.trim()); adding = "" }
            }
        }
        item("list_t") { DashSection(stringResource(R.string.orbit_px_wifi_list), Modifier.padding(top = 8.dp)) }
        if (list.isEmpty()) item("none") { DashNullStatus("wifi", stringResource(R.string.orbit_px_wifi_none)) }
        itemsIndexed(list, key = { _, s -> "w_$s" }) { index, name ->
            DashListItem(ItemPos.of(index, list.size), trailing = {
                DashIconButton("trash-2", stringResource(R.string.orbit_proxy_rule_delete), { save(list - name) })
            }) {
                Text(name, style = DashText.style(16))
                if (name == ssid) Text(stringResource(R.string.orbit_px_wifi_here), style = DashText.label())
            }
        }
    }
}

/** FlClash's backup and restore: to a file, or a WebDAV folder. */
@Composable
internal fun BackupScreen(env: ProxyEnv) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { OrbitProxySettings.get(context) }
    var url by remember { mutableStateOf(settings.webDavUrl) }
    var user by remember { mutableStateOf(settings.webDavUser) }
    var password by remember { mutableStateOf(settings.webDavPassword) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun run(block: suspend () -> Result<Unit>) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                runCatching { block().getOrThrow() }
                    .onSuccess { env.toast(env.str(R.string.orbit_px_done)) }
                    .onFailure { env.toast(env.str(R.string.orbit_proxy_failed, it.message.orEmpty())) }
            } finally {
                busy = false
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) run {
            withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri)?.use { OrbitProxyData.backup(context, it) } ?: error(env.str(R.string.orbit_proxy_msg_save_failed)) }.map { }
            }
        }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) confirm = {
            run {
                // Opened, read and closed off the main thread, any failure answered (a file gone, access lost).
                withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openInputStream(uri) ?: error(env.str(R.string.orbit_proxy_msg_backup_bad)) }
                        .mapCatching { input -> input.use { OrbitProxyData.restore(context, it).getOrThrow() } }
                }
            }
        }
    }
    fun saveDav() {
        settings.webDavUrl = url
        settings.webDavUser = user
        settings.webDavPassword = password
    }
    PxPage(stringResource(R.string.orbit_px_backup), env.close) {
        item("note") { Text(stringResource(R.string.orbit_px_backup_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        item("local_t") { DashSection(stringResource(R.string.orbit_px_backup_local)) }
        item("export") { PxAction(ItemPos.FIRST, "download", stringResource(R.string.orbit_px_backup_export), enabled = !busy) { export.launch("orbit-proxy-backup.zip") } }
        item("import") { PxAction(ItemPos.LAST, "upload", stringResource(R.string.orbit_px_backup_import), enabled = !busy) { import.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) } }
        item("dav_t") { DashSection("WebDAV", Modifier.padding(top = 8.dp)) }
        item("dav_url") { DashTextFieldItem(ItemPos.FIRST, stringResource(R.string.orbit_px_dav_url), url, { url = it; saveDav() }, "https://dav.example.com/orbit", false) {} }
        item("dav_user") { DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_dav_user), user, { user = it; saveDav() }, "", false) {} }
        item("dav_pass") { DashTextFieldItem(ItemPos.LAST, stringResource(R.string.orbit_px_dav_password), password, { password = it; saveDav() }, "", false, password = true) {} }
        item("dav_up") { PxAction(ItemPos.FIRST, "cloud-upload", stringResource(R.string.orbit_px_dav_upload), enabled = !busy) { saveDav(); run { OrbitProxyData.uploadWebDav(context) } } }
        item("dav_down") {
            PxAction(ItemPos.LAST, "cloud-download", stringResource(R.string.orbit_px_dav_restore), enabled = !busy) {
                saveDav()
                confirm = { run { OrbitProxyData.restoreWebDav(context) } }
            }
        }
    }
    confirm?.let { action ->
        OrbitDialog(onDismissRequest = { confirm = null }, title = stringResource(R.string.orbit_px_restore_title),
            text = { Text(stringResource(R.string.orbit_px_restore_text)) },
            confirmButton = { OrbitDialogAction(onClick = { confirm = null; action() }, destructive = true) { Text(stringResource(R.string.orbit_px_restore)) } },
            dismissButton = { OrbitDialogAction(onClick = { confirm = null }, secondary = true) { Text(stringResource(R.string.cancel)) } })
    }
}

/** FlClash's providers page: the subscription's node and rule providers, each updated on its own. */
@Composable
internal fun ProvidersScreen(env: ProxyEnv) {
    val scope = rememberCoroutineScope()
    var providers by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<Set<String>>(emptySet()) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(env.ready, refresh) {
        if (!env.ready) return@LaunchedEffect
        OrbitProxyManager.call("provider.list", JsonObject(emptyMap()), 15_000)
            .onSuccess { providers = (it as? JsonObject)?.get("providers").arr().filterIsInstance<JsonObject>(); error = null }
            .onFailure { error = it.message }
    }
    fun update(p: JsonObject) {
        val name = p.s("name") ?: return
        busy = busy + name
        scope.launch {
            val result = if (p.s("type") == "proxy") OrbitProxyManager.updateProvider(name)
                else OrbitProxyManager.call("provider.update", buildJsonObject { put("name", name) }, 120_000).map { }
            result.onSuccess { env.toast(env.str(R.string.orbit_px_done)) }.onFailure { env.toast(it.message.orEmpty()) }
            busy = busy - name
            refresh++
        }
    }
    PxPage(stringResource(R.string.orbit_px_providers), env.close, actions = {
        DashHeaderButton("refresh-cw", stringResource(R.string.orbit_px_update_all), { providers.forEach(::update) }, enabled = env.ready && providers.isNotEmpty() && busy.isEmpty())
    }) {
        if (!env.ready) item("off") { DashNullStatus("server", stringResource(R.string.orbit_proxy_dash_core_off)) }
        error?.let { item("err") { DashErrorBanner(it) } }
        listOf("proxy" to R.string.orbit_px_proxy_providers, "rule" to R.string.orbit_px_rule_providers).forEach { (type, title) ->
            val list = providers.filter { (it.s("type") ?: "proxy") == type }
            item("t_$type") { DashSection(stringResource(title), Modifier.padding(top = 8.dp)) }
            if (env.ready && list.isEmpty()) item("n_$type") { DashNullStatus("server", stringResource(R.string.orbit_px_none)) }
            itemsIndexed(list, key = { _, p -> "p_${type}_${p.s("name")}" }) { index, p ->
                val name = p.s("name").orEmpty()
                DashListItem(ItemPos.of(index, list.size), trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (type == "proxy") DashIconButton("zap", stringResource(R.string.orbit_px_health_check), {
                            scope.launch {
                                OrbitProxyManager.call("provider.healthCheck", buildJsonObject { put("name", name) }, 60_000)
                                    .onSuccess { env.toast(env.str(R.string.orbit_px_done)) }.onFailure { env.toast(it.message.orEmpty()) }
                            }
                        })
                        DashIconButton("refresh-cw", stringResource(R.string.orbit_px_update), { update(p) }, busy = name in busy,
                            enabled = !p.s("vehicleType").orEmpty().equals("Inline", true))
                    }
                }) {
                    Text(name, style = DashText.style(16, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val updated = p.n("updatedAt").takeIf { it > 0 }?.let { at ->
                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(if (at < 10_000_000_000L) at * 1000 else at))
                    }
                    Text(listOfNotNull(p.s("vehicleType"), env.str(R.string.orbit_px_count, p.n("count").toInt()), updated).joinToString(" · "), style = DashText.label())
                    (p["subscriptionInfo"] as? JsonObject)?.let { info ->
                        val used = info.n("upload") + info.n("download")
                        if (info.n("total") > 0) Text("${trafficText(used)} / ${trafficText(info.n("total"))}", style = DashText.label())
                    }
                }
            }
        }
    }
}

/** FlClash's MITM settings and HTTP capture: decrypt the chosen hosts, rewrite, and see what went. */
@Composable
internal fun MitmScreen(env: ProxyEnv) {
    val scope = rememberCoroutineScope()
    val mitm = env.plan.mitm
    var enabled by remember { mutableStateOf(mitm.enabled) }
    var capture by remember { mutableStateOf(mitm.capture) }
    var hosts by remember { mutableStateOf(mitm.hosts.joinToString("\n")) }
    var urlRewrite by remember { mutableStateOf(mitm.urlRewrite.joinToString("\n")) }
    var headerRewrite by remember { mutableStateOf(mitm.headerRewrite.joinToString("\n")) }
    var mapLocal by remember { mutableStateOf(mitm.mapLocal.joinToString("\n")) }
    var ca by remember { mutableStateOf(mitm.caPem to mitm.caFingerprint) }
    var exchanges by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var detail by remember { mutableStateOf<String?>(null) }
    val onScreen = proxyPageOnScreen()
    LaunchedEffect(env.ready, mitm.enabled, mitm.capture, onScreen) {
        while (env.ready && mitm.enabled && mitm.capture && onScreen) {
            OrbitProxyManager.call("mitm.query", buildJsonObject { put("limit", 64) }, 10_000)
                .onSuccess { exchanges = (it as? JsonObject)?.get("exchanges").arr().filterIsInstance<JsonObject>() }
            delay(2000)
        }
    }
    fun plan() = OrbitMitmPlan(enabled, lines(hosts), capture, lines(urlRewrite), lines(headerRewrite), lines(mapLocal), ca.second, ca.first)
    PxPage(stringResource(R.string.orbit_px_mitm), env.close, actions = {
        DashHeaderButton("check", stringResource(R.string.orbit_proxy_rule_save), {
            env.savePlan(env.plan.copy(mitm = plan()))
            env.toast(env.str(R.string.orbit_px_mitm_saved))
        }, filled = true)
    }) {
        item("note") { Text(stringResource(R.string.orbit_px_mitm_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        item("on") { DashSwitchItem(ItemPos.FIRST, stringResource(R.string.orbit_px_mitm_switch), null, enabled) { enabled = it } }
        item("capture") { DashSwitchItem(ItemPos.LAST, stringResource(R.string.orbit_px_mitm_capture), stringResource(R.string.orbit_px_mitm_capture_note), capture) { capture = it } }
        item("ca_t") { DashSection(stringResource(R.string.orbit_px_mitm_ca), Modifier.padding(top = 8.dp)) }
        item("ca") {
            PxAction(ItemPos.ONLY, "badge-check",
                if (ca.second.isNotEmpty()) stringResource(R.string.orbit_px_mitm_ca_ready) else stringResource(R.string.orbit_px_mitm_ca_make),
                if (ca.second.isNotEmpty()) ca.second else stringResource(R.string.orbit_px_mitm_ca_make_note), enabled = env.ready) {
                scope.launch {
                    val existing = OrbitProxyManager.mitmCertificate(false).getOrNull()
                    val made = existing ?: OrbitProxyManager.mitmCertificate(true).getOrElse { env.toast(it.message.orEmpty()); null }
                    if (made != null) { ca = made; env.toast(env.str(R.string.orbit_px_mitm_ca_saved)) }
                }
            }
        }
        item("hosts_t") { DashSection(stringResource(R.string.orbit_px_mitm_hosts), Modifier.padding(top = 8.dp)) }
        item("hosts") { PxTextArea(hosts, { hosts = it }, "api.example.com\n*.example.org", minHeight = 96) }
        item("rw_t") { DashSection("URL Rewrite", Modifier.padding(top = 8.dp)) }
        item("rw") { PxTextArea(urlRewrite, { urlRewrite = it }, "^https://a.example.com/x https://b.example.com/x 302", minHeight = 72) }
        item("hr_t") { DashSection("Header Rewrite", Modifier.padding(top = 8.dp)) }
        item("hr") { PxTextArea(headerRewrite, { headerRewrite = it }, "^https://api.example.com header-del Cookie", minHeight = 72) }
        item("ml_t") { DashSection("Map Local", Modifier.padding(top = 8.dp)) }
        item("ml") { PxTextArea(mapLocal, { mapLocal = it }, "^https://ads.example.com data-type=text data=\"\"", minHeight = 72) }
        item("cap_t") { DashSection(stringResource(R.string.orbit_px_mitm_requests), Modifier.padding(top = 8.dp)) }
        if (!(mitm.enabled && mitm.capture)) item("cap_off") { DashNullStatus("lock-keyhole-open", stringResource(R.string.orbit_px_mitm_requests_off)) }
        itemsIndexed(exchanges, key = { _, e -> "x_${e.n("id")}" }) { index, e ->
            DashListItem(ItemPos.of(index, exchanges.size), onClick = {
                scope.launch {
                    detail = OrbitProxyManager.call("mitm.exchange", buildJsonObject { put("id", e.n("id")) }, 10_000)
                        .fold({ r -> prettyJson((r as? JsonObject)?.get("result")) }, { it.message.orEmpty() })
                }
            }) {
                Text("${e.s("method")} ${e.s("host")}", style = DashText.style(15, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(e.s("path").orEmpty(), style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOf(e.n("status").takeIf { it > 0 }?.toString() ?: "…", "${e.n("duration")} ms", trafficText(e.n("response-size")), e.s("error").orEmpty())
                    .filter { it.isNotEmpty() }.joinToString(" · "), style = DashText.label())
            }
        }
    }
    detail?.let { text ->
        OrbitDialog(onDismissRequest = { detail = null }, title = stringResource(R.string.orbit_px_mitm_request),
            text = { Text(text, style = DashText.style(12).copy(fontFamily = FontFamily.Monospace)) },
            confirmButton = { OrbitDialogAction(onClick = { detail = null }) { Text(stringResource(R.string.close)) } })
    }
}

internal fun prettyJson(element: kotlinx.serialization.json.JsonElement?): String =
    if (element == null) "—" else runCatching { kotlinx.serialization.json.Json { prettyPrint = true }.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), element) }
        .getOrDefault(element.toString())
