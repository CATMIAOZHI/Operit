package com.ai.assistance.operit.ui.features.orbit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.text.format.DateUtils
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.proxy.OrbitCustomGroup
import com.ai.assistance.operit.features.orbit.proxy.OrbitProfileEntry
import com.ai.assistance.operit.features.orbit.proxy.OrbitProfileExtras
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyLibrary
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyRule
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

/** A profile's name as its card shows it: its label, else its subscription's host, else "local". */
@Composable
internal fun profileTitle(entry: OrbitProfileEntry): String = when {
    entry.label.isNotBlank() -> entry.label
    entry.url.isNotEmpty() -> hostOf(entry.url)
    else -> stringResource(R.string.orbit_proxy_dash_local_profile)
}

private fun usageOf(raw: String): Triple<Long, Long, Long>? {
    if (raw.isBlank()) return null
    val f = raw.split(';').mapNotNull { part ->
        val p = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
        p[0].trim().lowercase(Locale.ROOT) to (p[1].trim().toDoubleOrNull()?.toLong() ?: return@mapNotNull null)
    }.toMap()
    val total = f["total"] ?: 0L
    val expire = f["expire"] ?: 0L
    if (total <= 0 && expire <= 0) return null
    return Triple((f["upload"] ?: 0L) + (f["download"] ?: 0L), total, expire)
}

/** FlClash's profiles page: every saved profile, the one in use checked; tap one to use it. */
internal fun LazyListScope.profilesList(
    entries: List<OrbitProfileEntry>,
    currentId: String,
    busy: Set<String>,
    onUse: (OrbitProfileEntry) -> Unit,
    onMenu: (OrbitProfileEntry) -> Unit,
) {
    itemsIndexed(entries, key = { _, e -> "profile_${e.id}" }) { _, entry ->
        // A profile added or deleted fades in or out, the others sliding into place.
        Box(Modifier.animateItem().padding(bottom = 10.dp)) {
            LibraryProfileItem(entry, entry.id == currentId, entry.id in busy, { onUse(entry) }, { onMenu(entry) })
        }
    }
}

@Composable
private fun LibraryProfileItem(entry: OrbitProfileEntry, current: Boolean, busy: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val info = usageOf(entry.info).takeIf { entry.url.isNotEmpty() }
    DashSurface {
        Row(
            Modifier.fillMaxWidth()
                .background(if (current) c.primary.copy(alpha = if (d.dark) 0.14f else 0.06f).compositeOver(d.card) else d.card)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(profileTitle(entry), style = DashText.style(17, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (info != null && info.second > 0) "${trafficText(info.first)} / ${trafficText(info.second)}"
                    else stringResource(if (entry.url.isNotEmpty()) R.string.orbit_proxy_dash_remote else R.string.orbit_proxy_dash_local),
                    style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (info != null && info.third > 0) {
                    val left = ((info.third * 1000 - System.currentTimeMillis()) / DateUtils.DAY_IN_MILLIS).toInt().coerceAtLeast(0)
                    Text(
                        stringResource(R.string.orbit_proxy_sub_expire, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(info.third * 1000))) +
                            " · " + stringResource(R.string.orbit_proxy_dash_days_left, left),
                        style = DashText.label(if (left <= 7) d.warn else c.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                val extras = entry.extras
                val notes = listOfNotNull(
                    entry.autoUpdateMinutes.takeIf { it > 0 }?.let { stringResource(R.string.orbit_px_auto_every, pxIntervalText(it)) },
                    extras.rules.size.takeIf { it > 0 }?.let { stringResource(R.string.orbit_px_n_rules, it) },
                    (extras.proxies.size + extras.groups.size).takeIf { it > 0 }?.let { stringResource(R.string.orbit_px_n_custom, it) },
                    stringResource(R.string.orbit_px_script).takeIf { extras.script.isNotBlank() },
                )
                if (notes.isNotEmpty()) Text(notes.joinToString(" · "), style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (busy) {
                androidx.compose.material3.CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
            } else if (entry.updatedAt > 0) {
                Text(DateUtils.getRelativeTimeSpanString(entry.updatedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString(),
                    style = DashText.label(), maxLines = 1)
            }
            SelectionCheck(current)
        }
    }
}

@Composable
private fun pxIntervalText(minutes: Int): String = when {
    minutes % 1440 == 0 -> stringResource(R.string.orbit_px_n_days, minutes / 1440)
    minutes % 60 == 0 -> stringResource(R.string.orbit_px_n_hours, minutes / 60)
    else -> stringResource(R.string.orbit_px_n_minutes, minutes)
}

private val autoChoices = listOf(0, 30, 60, 180, 360, 720, 1440, 4320)

/** FlClash's profile editor: name, link, update interval, and what the profile adds to its subscription. */
@Composable
internal fun ProfileEditScreen(env: ProxyEnv, id: String, currentId: String, onExport: (OrbitProfileEntry) -> Unit, onDeleted: () -> Unit) {
    val scope = rememberCoroutineScope()
    val changes by OrbitProxyLibrary.changes.collectAsState()
    val entry = remember(changes) { OrbitProxyLibrary.get(id) } ?: run { LaunchedEffect(Unit) { env.close() }; return }
    var label by remember { mutableStateOf(entry.label) }
    var url by remember { mutableStateOf(entry.url) }
    var minutes by remember { mutableStateOf(entry.autoUpdateMinutes) }
    var sheet by remember { mutableStateOf(false) }
    var qr by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val current = id == currentId
    PxPage(profileTitle(entry), env.close, actions = {
        DashHeaderButton("check", stringResource(R.string.orbit_proxy_rule_save), {
            if (busy) return@DashHeaderButton
            busy = true
            scope.launch {
                OrbitProxyLibrary.edit(id, label, url, minutes)
                    .onSuccess { env.toast(env.str(R.string.orbit_px_saved)); env.close() }
                    .onFailure { env.toast(env.str(R.string.orbit_proxy_failed, it.message.orEmpty())) }
                busy = false
            }
        }, filled = true, enabled = !busy)
    }) {
        item("basic") { DashSection(stringResource(R.string.orbit_proxy_rule_basic)) }
        item("name") { DashTextFieldItem(ItemPos.FIRST, stringResource(R.string.orbit_proxy_profile_name), label, { label = it }, if (entry.url.isNotEmpty()) hostOf(entry.url) else "", false) {} }
        if (entry.url.isNotEmpty()) {
            item("url") { DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_proxy_profile_url), url, { url = it.trim() }, "https://", false) {} }
            item("auto") { DashOptionItem(ItemPos.LAST, stringResource(R.string.orbit_px_auto_update), if (minutes == 0) stringResource(R.string.orbit_px_off) else pxIntervalText(minutes), { sheet = true }) }
        } else {
            item("local") { DashListItem(ItemPos.LAST) { Text(stringResource(R.string.orbit_px_local_note), style = DashText.label()) } }
        }
        item("content") { DashSection(stringResource(R.string.orbit_px_profile_content), Modifier.padding(top = 8.dp)) }
        item("raw") { DashNavRowItem(ItemPos.FIRST, "file-code", stringResource(R.string.orbit_px_raw_edit)) { env.open(ProxyScreen.RawEditor(id)) } }
        item("preview") {
            DashNavRowItem(ItemPos.LAST, "eye", stringResource(R.string.orbit_px_preview),
                if (current && env.ready) null else stringResource(R.string.orbit_px_preview_note)) {
                if (current && env.ready) env.open(ProxyScreen.Preview) else env.toast(env.str(R.string.orbit_px_preview_note))
            }
        }
        item("extend") { DashSection(stringResource(R.string.orbit_px_extend), Modifier.padding(top = 8.dp)) }
        item("rules") { DashNavRowItem(ItemPos.FIRST, "list-plus", stringResource(R.string.orbit_px_profile_rules), stringResource(R.string.orbit_px_n_rules, entry.extras.rules.size)) { env.open(ProxyScreen.ProfileRules(id)) } }
        item("nodes") { DashNavRowItem(ItemPos.MIDDLE, "server", stringResource(R.string.orbit_px_custom_nodes), stringResource(R.string.orbit_px_count, entry.extras.proxies.size)) { env.open(ProxyScreen.CustomNodes(id)) } }
        item("groups") { DashNavRowItem(ItemPos.MIDDLE, "layers", stringResource(R.string.orbit_px_custom_groups), stringResource(R.string.orbit_px_count, entry.extras.groups.size)) { env.open(ProxyScreen.CustomGroups(id)) } }
        item("script") {
            DashNavRowItem(ItemPos.LAST, "code", stringResource(R.string.orbit_px_script),
                stringResource(if (entry.extras.script.isNotBlank()) R.string.orbit_px_on else R.string.orbit_px_off)) { env.open(ProxyScreen.Script(id)) }
        }
        item("share") { DashSection(stringResource(R.string.orbit_px_share), Modifier.padding(top = 8.dp)) }
        item("export") { PxAction(ItemPos.FIRST, "download", stringResource(R.string.orbit_px_export_file)) { onExport(entry) } }
        item("qr") { PxAction(ItemPos.LAST, "qr-code", stringResource(R.string.orbit_px_share_qr), if (entry.url.isEmpty()) stringResource(R.string.orbit_px_share_qr_local) else null, enabled = entry.url.isNotEmpty()) { qr = true } }
        item("delete") {
            Spacer(Modifier.height(12.dp))
            PxAction(ItemPos.ONLY, "trash-2", stringResource(R.string.orbit_px_delete_profile), if (current) stringResource(R.string.orbit_proxy_msg_profile_in_use) else null, enabled = !current, danger = true) { confirmDelete = true }
        }
    }
    if (sheet) {
        DashSelectionSheet(stringResource(R.string.orbit_px_auto_update), autoChoices, minutes, { if (it == 0) stringResource(R.string.orbit_px_off) else pxIntervalText(it) }, { sheet = false }, onPick = {
            minutes = it; sheet = false
        })
    }
    if (qr) QrDialog(entry.url, profileTitle(entry)) { qr = false }
    if (confirmDelete) {
        OrbitDialog(onDismissRequest = { confirmDelete = false }, title = stringResource(R.string.orbit_px_delete_profile_title, profileTitle(entry)),
            confirmButton = { OrbitDialogAction(onClick = {
                confirmDelete = false
                scope.launch { OrbitProxyLibrary.delete(id).onSuccess { onDeleted() }.onFailure { env.toast(it.message.orEmpty()) } }
            }, destructive = true) { Text(stringResource(R.string.orbit_proxy_rule_delete)) } },
            dismissButton = { OrbitDialogAction(onClick = { confirmDelete = false }, secondary = true) { Text(stringResource(R.string.cancel)) } })
    }
}

/** A text to edit and save (the profile's file, its script); [readOnly] only to read. */
@Composable
private fun TextEditorPage(title: String, initial: String?, tooLarge: String?, onBack: () -> Unit, readOnly: Boolean = false, hint: String = "", onSave: (String) -> Unit = {}) {
    var text by remember(initial) { mutableStateOf(initial.orEmpty()) }
    PxPage(title, onBack, actions = {
        if (!readOnly && initial != null) DashHeaderButton("check", stringResource(R.string.orbit_proxy_rule_save), { onSave(text) }, filled = true)
    }) {
        when {
            tooLarge != null -> item("large") { DashNullStatus("file-warning", tooLarge) }
            initial == null -> item("loading") { DashNullStatus("loader", stringResource(R.string.orbit_px_loading)) }
            readOnly -> item("text") {
                Text(text, style = DashText.style(12).copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(dashColors().card).padding(16.dp))
            }
            else -> item("text") { PxTextArea(text, { text = it }, hint, minHeight = 420) }
        }
    }
}

@Composable
internal fun RawEditorScreen(env: ProxyEnv, id: String) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf<String?>(null) }
    var large by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(id) {
        val read = withContext(Dispatchers.IO) { OrbitProxyLibrary.readText(id, 1024 * 1024) }
        if (read == null) large = env.str(R.string.orbit_px_too_large) else text = read
    }
    TextEditorPage(stringResource(R.string.orbit_px_raw_edit), text, large, env.close) { edited ->
        scope.launch {
            OrbitProxyLibrary.writeText(id, edited)
                .onSuccess { env.toast(env.str(R.string.orbit_px_saved)); env.close() }
                .onFailure { env.toast(env.str(R.string.orbit_proxy_failed, it.message.orEmpty())) }
        }
    }
}

/** FlClash's preview: what Orbit gave Concord, as one profile, its passwords hidden. */
@Composable
internal fun PreviewScreen(env: ProxyEnv) {
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        text = OrbitProxyManager.call("orbit.preview", JsonObject(emptyMap()), 60_000)
            .fold({ (it as? JsonObject)?.s("text").orEmpty() }, { it.message.orEmpty() })
    }
    TextEditorPage(stringResource(R.string.orbit_px_preview), text, null, env.close, readOnly = true)
}

@Composable
internal fun ScriptScreen(env: ProxyEnv, id: String) {
    val scope = rememberCoroutineScope()
    val entry = remember { OrbitProxyLibrary.get(id) } ?: return
    TextEditorPage(stringResource(R.string.orbit_px_script), entry.extras.script, null, env.close, hint = SCRIPT_TEMPLATE) { script ->
        scope.launch {
            OrbitProxyLibrary.setExtras(id, entry.extras.copy(script = script.trim()))
                .onSuccess { env.toast(env.str(R.string.orbit_px_saved)); env.close() }
                .onFailure { env.toast(it.message.orEmpty()) }
        }
    }
}

private const val SCRIPT_TEMPLATE = "function main(config) {\n  // config.rules = ['DOMAIN-SUFFIX,example.com,DIRECT', ...(config.rules || [])]\n  return config\n}"

/** The profile's own rules (FlClash's added rules of a profile), before the subscription's. */
@Composable
internal fun ProfileRulesScreen(env: ProxyEnv, id: String) {
    val scope = rememberCoroutineScope()
    val changes by OrbitProxyLibrary.changes.collectAsState()
    val entry = remember(changes) { OrbitProxyLibrary.get(id) } ?: return
    var editing by remember { mutableStateOf<Int?>(null) }
    val rules = entry.extras.rules
    fun save(next: List<OrbitProxyRule>) {
        scope.launch { OrbitProxyLibrary.setExtras(id, entry.extras.copy(rules = next)).onFailure { env.toast(it.message.orEmpty()) } }
    }
    PxPage(stringResource(R.string.orbit_px_profile_rules), env.close, actions = {
        DashHeaderButton("circle-plus", stringResource(R.string.orbit_proxy_rule_add), { editing = -1 })
    }) {
        item("note") { Text(stringResource(R.string.orbit_px_profile_rules_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        if (rules.isEmpty()) item("none") { DashNullStatus("list-tree", stringResource(R.string.orbit_proxy_rules_none)) }
        itemsIndexed(rules, key = { i, r -> "r_${i}_${r.value}" }) { index, rule ->
            DashListItem(ItemPos.of(index, rules.size), onClick = { editing = index }, trailing = {
                DashIconButton("trash-2", stringResource(R.string.orbit_proxy_rule_delete), { save(rules.filterIndexed { i, _ -> i != index }) })
            }) {
                Text(rule.value, style = DashText.style(15, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${rule.type} → ${env.targetLabel(rule.target)}", style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    editing?.let { index ->
        DashRuleForm(
            initial = rules.getOrNull(index),
            targets = env.targets,
            targetLabel = { env.targetLabel(it) },
            scopes = env.scopes,
            onClose = { editing = null },
            onSave = { rule ->
                editing = null
                save(if (index in rules.indices) rules.toMutableList().also { it[index] = rule } else rules + rule)
            },
        )
    }
}

private val nodeTypes = listOf("ss", "vmess", "vless", "trojan", "hysteria2", "tuic", "socks5", "http")

/** The profile's own nodes (FlClash's custom proxies): from share links, or typed in. */
@Composable
internal fun CustomNodesScreen(env: ProxyEnv, id: String) {
    val scope = rememberCoroutineScope()
    val changes by OrbitProxyLibrary.changes.collectAsState()
    val entry = remember(changes) { OrbitProxyLibrary.get(id) } ?: return
    val nodes = entry.extras.proxies
    var form by remember { mutableStateOf<Int?>(null) }
    var links by remember { mutableStateOf<String?>(null) }
    fun save(next: List<JsonObject>) {
        scope.launch { OrbitProxyLibrary.setExtras(id, entry.extras.copy(proxies = next)).onFailure { env.toast(it.message.orEmpty()) } }
    }
    PxPage(stringResource(R.string.orbit_px_custom_nodes), env.close, actions = {
        DashHeaderButton("link", stringResource(R.string.orbit_px_from_links), { links = "" })
        DashHeaderButton("circle-plus", stringResource(R.string.orbit_px_add_node), { form = -1 })
    }) {
        item("note") { Text(stringResource(R.string.orbit_px_custom_nodes_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        if (nodes.isEmpty()) item("none") { DashNullStatus("server", stringResource(R.string.orbit_px_none)) }
        itemsIndexed(nodes, key = { i, n -> "n_${i}_${n.s("name")}" }) { index, node ->
            DashListItem(ItemPos.of(index, nodes.size), onClick = { form = index }, trailing = {
                DashIconButton("trash-2", stringResource(R.string.orbit_proxy_rule_delete), { save(nodes.filterIndexed { i, _ -> i != index }) })
            }) {
                Text(node.s("name").orEmpty(), style = DashText.style(15, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${node.s("type")} · ${node.s("server")}:${node["port"].str()}", style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    form?.let { index ->
        NodeForm(env, nodes.getOrNull(index), onClose = { form = null }) { node ->
            form = null
            save(if (index in nodes.indices) nodes.toMutableList().also { it[index] = node } else nodes + node)
        }
    }
    links?.let { text ->
        DashFormPage(stringResource(R.string.orbit_px_from_links), null, { links = null }, {
            scope.launch {
                val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                OrbitProxyManager.call("convert.decodeLinks", buildJsonObject { put("lines", JsonArray(lines.map(::JsonPrimitive))) }, 20_000)
                    .onSuccess { r ->
                        val found = (r as? JsonObject)?.get("results").arr().flatMap { it.arr() }.filterIsInstance<JsonObject>()
                        if (found.isEmpty()) env.toast(env.str(R.string.orbit_proxy_msg_paste_nothing))
                        else { save(nodes + found); links = null; env.toast(env.str(R.string.orbit_px_added_n, found.size)) }
                    }
                    .onFailure { env.toast(env.str(R.string.orbit_px_links_need_core, it.message.orEmpty())) }
            }
        }) {
            PxTextArea(text, { links = it }, "vless://…\nss://…", minHeight = 220)
            Text(stringResource(R.string.orbit_px_links_note), style = DashText.label(), modifier = Modifier.padding(12.dp))
        }
    }
}

@Composable
private fun NodeForm(env: ProxyEnv, initial: JsonObject?, onClose: () -> Unit, onSave: (JsonObject) -> Unit) {
    val fixed = setOf("name", "type", "server", "port", "password", "uuid", "cipher", "username", "sni", "tls")
    var name by remember { mutableStateOf(initial?.s("name").orEmpty()) }
    var type by remember { mutableStateOf(initial?.s("type") ?: "ss") }
    var server by remember { mutableStateOf(initial?.s("server").orEmpty()) }
    var port by remember { mutableStateOf(initial?.get("port").str().orEmpty()) }
    var secret by remember { mutableStateOf(initial?.s("password") ?: initial?.s("uuid").orEmpty()) }
    var cipher by remember { mutableStateOf(initial?.s("cipher") ?: "aes-128-gcm") }
    var user by remember { mutableStateOf(initial?.s("username").orEmpty()) }
    var sni by remember { mutableStateOf(initial?.s("sni").orEmpty()) }
    var extra by remember { mutableStateOf(initial?.let { o -> JsonObject(o.filterKeys { it !in fixed }).takeIf { it.isNotEmpty() }?.let(::prettyJson) }.orEmpty()) }
    var sheet by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val usesUuid = type in setOf("vmess", "vless", "tuic")
    DashFormPage(stringResource(if (initial == null) R.string.orbit_px_add_node else R.string.orbit_px_edit_node), error, onClose, {
        val p = port.toIntOrNull()
        val more = extra.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        when {
            name.isBlank() || server.isBlank() -> error = env.str(R.string.orbit_px_node_missing)
            p == null || p !in 1..65535 -> error = env.str(R.string.orbit_px_node_port_bad)
            extra.isNotBlank() && more == null -> error = env.str(R.string.orbit_px_node_extra_bad)
            else -> onSave(buildJsonObject {
                more?.forEach { (k, v) -> put(k, v) }
                put("name", name.trim())
                put("type", type)
                put("server", server.trim())
                put("port", p)
                if (secret.isNotBlank()) put(if (usesUuid) "uuid" else "password", secret.trim())
                if (type == "ss") put("cipher", cipher.trim())
                if (user.isNotBlank() && type in setOf("socks5", "http")) put("username", user.trim())
                if (sni.isNotBlank()) put("sni", sni.trim())
                if (type in setOf("vmess", "vless", "trojan") && more?.containsKey("tls") != true && type != "trojan") put("tls", sni.isNotBlank())
                if (type == "vmess" && more?.containsKey("alterId") != true) put("alterId", 0)
                if (type == "vmess" && more?.containsKey("cipher") != true) put("cipher", "auto")
            })
        }
    }) {
        DashTextFieldItem(ItemPos.FIRST, stringResource(R.string.orbit_proxy_profile_name), name, { name = it }, "my-node", false) {}
        DashOptionItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_node_type), type, { sheet = true })
        DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_node_server), server, { server = it.trim() }, "1.2.3.4", false) {}
        DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_node_port), port, { port = it.filter(Char::isDigit) }, "443", false) {}
        if (type in setOf("socks5", "http")) DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_dav_user), user, { user = it }, "", false) {}
        DashTextFieldItem(ItemPos.MIDDLE, if (usesUuid) "UUID" else stringResource(R.string.orbit_px_dav_password), secret, { secret = it }, "", false) {}
        if (type == "ss") DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_node_cipher), cipher, { cipher = it.trim() }, "aes-128-gcm", false) {}
        DashTextFieldItem(ItemPos.LAST, "SNI", sni, { sni = it.trim() }, "", false) {}
        DashSection(stringResource(R.string.orbit_px_node_extra), Modifier.padding(top = 8.dp))
        PxTextArea(extra, { extra = it }, "{\"network\": \"ws\", \"ws-opts\": {\"path\": \"/\"}}", minHeight = 96)
    }
    if (sheet) DashSelectionSheet(stringResource(R.string.orbit_px_node_type), nodeTypes, type, { it }, { sheet = false }, onPick = { type = it; sheet = false })
}

/** The profile's own groups (FlClash's custom groups): a name, how it picks, and its members. */
@Composable
internal fun CustomGroupsScreen(env: ProxyEnv, id: String) {
    val scope = rememberCoroutineScope()
    val changes by OrbitProxyLibrary.changes.collectAsState()
    val entry = remember(changes) { OrbitProxyLibrary.get(id) } ?: return
    val groups = entry.extras.groups
    var form by remember { mutableStateOf<Int?>(null) }
    fun save(next: List<OrbitCustomGroup>) {
        scope.launch { OrbitProxyLibrary.setExtras(id, entry.extras.copy(groups = next)).onFailure { env.toast(it.message.orEmpty()) } }
    }
    PxPage(stringResource(R.string.orbit_px_custom_groups), env.close, actions = {
        DashHeaderButton("circle-plus", stringResource(R.string.orbit_px_add_group), { form = -1 })
    }) {
        item("note") { Text(stringResource(R.string.orbit_px_custom_groups_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        if (groups.isEmpty()) item("none") { DashNullStatus("layers", stringResource(R.string.orbit_px_none)) }
        itemsIndexed(groups, key = { i, g -> "g_${i}_${g.name}" }) { index, group ->
            DashListItem(ItemPos.of(index, groups.size), onClick = { form = index }, trailing = {
                DashIconButton("trash-2", stringResource(R.string.orbit_proxy_rule_delete), { save(groups.filterIndexed { i, _ -> i != index }) })
            }) {
                Text(group.name, style = DashText.style(15, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${group.type} · ${group.proxies.joinToString(", ")}", style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    form?.let { index ->
        val choices = (env.members + entry.extras.proxies.mapNotNull { it.s("name") } + groups.map { it.name } + listOf("DIRECT", "REJECT")).distinct()
        GroupForm(env, groups.getOrNull(index), choices, onClose = { form = null }) { group ->
            form = null
            save(if (index in groups.indices) groups.toMutableList().also { it[index] = group } else groups + group)
        }
    }
}

@Composable
private fun GroupForm(env: ProxyEnv, initial: OrbitCustomGroup?, choices: List<String>, onClose: () -> Unit, onSave: (OrbitCustomGroup) -> Unit) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var type by remember { mutableStateOf(initial?.type ?: "select") }
    var members by remember { mutableStateOf(initial?.proxies.orEmpty()) }
    var url by remember { mutableStateOf(initial?.url.orEmpty()) }
    var interval by remember { mutableStateOf((initial?.interval ?: 300).toString()) }
    var sheet by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    DashFormPage(stringResource(if (initial == null) R.string.orbit_px_add_group else R.string.orbit_px_edit_group), error, onClose, {
        when {
            name.isBlank() -> error = env.str(R.string.orbit_px_node_missing)
            members.isEmpty() -> error = env.str(R.string.orbit_px_group_empty)
            else -> onSave(OrbitCustomGroup(name.trim(), type, members, url.trim(), interval.toIntOrNull() ?: 300))
        }
    }) {
        DashTextFieldItem(ItemPos.FIRST, stringResource(R.string.orbit_proxy_profile_name), name, { name = it }, "My Group", false) {}
        DashOptionItem(if (type == "select") ItemPos.LAST else ItemPos.MIDDLE, stringResource(R.string.orbit_px_group_type), type, { sheet = true })
        if (type != "select") {
            DashTextFieldItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_test_url), url, { url = it.trim() }, "https://www.gstatic.com/generate_204", false) {}
            DashTextFieldItem(ItemPos.LAST, stringResource(R.string.orbit_px_interval_seconds), interval, { interval = it.filter(Char::isDigit) }, "300", false) {}
        }
        DashSection(stringResource(R.string.orbit_px_group_members), Modifier.padding(top = 8.dp))
        if (choices.size <= 2) Text(stringResource(R.string.orbit_px_group_members_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp))
        choices.forEachIndexed { index, choice ->
            val on = choice in members
            DashListItem(ItemPos.of(index, choices.size), selected = on, onClick = { members = if (on) members - choice else members + choice },
                trailing = { SelectionCheck(on) }) {
                Text(env.targetLabel(choice), style = DashText.style(15), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (sheet) DashSelectionSheet(stringResource(R.string.orbit_px_group_type), listOf("select", "url-test", "fallback", "load-balance"), type, { it }, { sheet = false }, onPick = { type = it; sheet = false })
}

/** FlClash's batch add: paste links to subscriptions and node share links, one a line. */
@Composable
internal fun PasteScreen(env: ProxyEnv, initial: String = "") {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    DashFormPage(stringResource(R.string.orbit_px_paste), null, env.close, {
        if (busy || text.isBlank()) return@DashFormPage
        busy = true
        scope.launch {
            OrbitProxyLibrary.addText(text, env.str(R.string.orbit_px_pasted_nodes))
                .onSuccess { env.toast(env.str(R.string.orbit_px_added_n, it)); env.close() }
                .onFailure { env.toast(env.str(R.string.orbit_proxy_failed, it.message.orEmpty())) }
            busy = false
        }
    }, hostedBack = true) {
        PxTextArea(text, { text = it }, "https://example.com/sub?token=…\nvless://…", minHeight = 260)
        Text(stringResource(R.string.orbit_px_paste_note), style = DashText.label(), modifier = Modifier.padding(12.dp))
    }
}

/** A link as a QR code to scan from another phone (FlClash's share). */
@Composable
internal fun QrDialog(text: String, title: String, onDismiss: () -> Unit) {
    val bitmap = remember(text) { runCatching { linkQrBitmap(text, 720) }.getOrNull() }
    OrbitDialog(onDismissRequest = onDismiss, title = title,
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (bitmap != null) Image(bitmap.asImageBitmap(), null, Modifier.size(260.dp).clip(RoundedCornerShape(12.dp)))
                Spacer(Modifier.height(8.dp))
                Text(text, style = DashText.label(), maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        },
        confirmButton = { OrbitDialogAction(onClick = onDismiss) { Text(stringResource(R.string.close)) } })
}

internal fun linkQrBitmap(text: String, size: Int): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8"))
    val pixels = IntArray(size * size) { i -> if (matrix[i % size, i / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

/** Reads a QR code in a photo or screenshot (FlClash's scan); null when none is found. */
internal suspend fun decodeQr(context: android.content.Context, uri: Uri): String? = withContext(Dispatchers.IO) {
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2000) sample *= 2
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@runCatching null
        decodeQrBitmap(bitmap)
    }.getOrNull()
}

/** The text of a QR code in [bitmap], or null when there is none. Slow; call off the main thread. */
internal fun decodeQrBitmap(bitmap: android.graphics.Bitmap): String? = runCatching {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
    MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)),
        mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))).text
}.getOrNull()
