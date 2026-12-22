package com.ai.assistance.operit.ui.features.orbit

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.clickable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyData
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxySettings
import com.ai.assistance.operit.features.orbit.proxy.OrbitUsageRow
import com.ai.assistance.operit.features.orbit.proxy.OrbitUsageSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.text.DateFormat
import java.util.Date

/** The pages that open over the proxy page, one over another (FlClash's pushed pages). */
internal sealed class ProxyScreen {
    data class ProfileEdit(val id: String) : ProxyScreen()
    data class RawEditor(val id: String) : ProxyScreen()
    object Preview : ProxyScreen()
    data class ProfileRules(val id: String) : ProxyScreen()
    data class CustomNodes(val id: String) : ProxyScreen()
    data class CustomGroups(val id: String) : ProxyScreen()
    data class Script(val id: String) : ProxyScreen()
    object Paste : ProxyScreen()
    object Connections : ProxyScreen()
    object Logs : ProxyScreen()
    object Dns : ProxyScreen()
    object Resources : ProxyScreen()
    object Backup : ProxyScreen()
    object Wifi : ProxyScreen()
    object Usage : ProxyScreen()
    object Providers : ProxyScreen()
    object RuleSets : ProxyScreen()
    object Mitm : ProxyScreen()
    object ProxySettings : ProxyScreen()
    object DashboardEdit : ProxyScreen()
}

/** What the pushed pages need from the proxy page. */
internal class ProxyEnv(
    val ready: Boolean,
    val plan: OrbitProxyPlan,
    val savePlan: (OrbitProxyPlan) -> Unit,
    /** Where a rule may send: groups, nodes, then DIRECT, REJECT... */
    val targets: List<String>,
    /** The groups and nodes of the running proxy, for a group's members. */
    val members: List<String>,
    val scopes: List<Pair<String, String>>,
    val targetLabel: @Composable (String) -> String,
    val open: (ProxyScreen) -> Unit,
    val close: () -> Unit,
    val toast: (String) -> Unit,
) {
    /** The same, opening and closing for one pushed page only (see [ProxyStackPage]). */
    fun withNav(open: (ProxyScreen) -> Unit, close: () -> Unit) =
        ProxyEnv(ready, plan, savePlan, targets, members, scopes, targetLabel, open, close, toast)
}

/**
 * One pushed page. Each push is its own instance, so a page still sliding away (or a save
 * finishing late) can tell it is no longer on top and close or open nothing.
 */
internal class ProxyStackPage(val screen: ProxyScreen)

/**
 * A page pushed over the proxy page: a back button, the title, its actions, then its rows. Its
 * back is the proxy page's push host's (sliding it away with the predictive back gesture), which
 * does what [onBack] does: close the top page.
 */
@Composable
internal fun PxPage(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    OrbitPageBack(onBack = onBack)
    Column(
        Modifier.fillMaxSize().background(dashColors().page)
            // Covers the page under it: no touch goes through to the rows below.
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } }
            .statusBarsPadding().navigationBarsPadding().imePadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DashHeaderButton("arrow-left", stringResource(R.string.back), onBack)
            Text(title, style = DashText.style(22, FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 4.dp))
            actions()
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(ItemGap),
            content = content,
        )
    }
}

/** Several lines typed in, in a card (servers, hosts, rewrites, a script). */
@Composable
internal fun PxTextArea(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier, minHeight: Int = 120, mono: Boolean = true) {
    val c = MaterialTheme.colorScheme
    val style = DashText.style(14, color = c.onSurface).let { if (mono) it.copy(fontFamily = FontFamily.Monospace) else it }
    BasicTextField(
        value = value,
        onValueChange = onChange,
        textStyle = style,
        cursorBrush = SolidColor(c.primary),
        modifier = modifier.fillMaxWidth().heightIn(min = minHeight.dp).clip(RoundedCornerShape(20.dp)).background(dashColors().card).padding(16.dp),
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) Text(hint, style = style.copy(color = c.onSurfaceVariant.copy(alpha = 0.6f)))
                inner()
            }
        },
    )
}

/** A full-width button row in a list. */
@Composable
internal fun PxAction(pos: ItemPos, icon: String, title: String, subtitle: String? = null, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ink = when {
        !enabled -> c.onSurfaceVariant.copy(alpha = 0.5f)
        danger -> c.error
        else -> c.onSurface
    }
    DashListItem(pos, onClick = if (enabled) onClick else null, leading = { Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = ink) }) {
        Text(title, style = DashText.style(16, color = ink), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (subtitle != null) Text(subtitle, style = DashText.label(), maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

/** A small tonal choice among a few (FlClash's chips). */
@Composable
internal fun PxChips(options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (key, label) ->
            val on = key == selected
            Box(
                Modifier.height(36.dp).clip(CircleShape).background(if (on) c.primary else d.card)
                    .clickable(role = Role.Button) { onPick(key) }.padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = DashText.style(14, FontWeight.SemiBold, if (on) d.onAccent else c.onSurface), maxLines = 1)
            }
        }
    }
}

internal fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull
internal fun JsonElement?.num(): Long = (this as? JsonPrimitive)?.longOrNull ?: 0L
internal fun JsonObject.s(key: String): String? = this[key].str()
internal fun JsonObject.n(key: String): Long = this[key].num()
internal fun JsonElement?.arr(): List<JsonElement> = (this as? JsonArray) ?: emptyList()

/** FlClash's tools page: the views first, then the settings. */
internal fun LazyListScope.proxyToolsList(env: ProxyEnv) {
    item("tools_views") { DashSection(stringResource(R.string.orbit_px_tools_views)) }
    val views = listOf(
        Triple("activity", R.string.orbit_px_connections, ProxyScreen.Connections),
        Triple("scroll-text", R.string.orbit_px_logs, ProxyScreen.Logs),
        Triple("chart-column", R.string.orbit_px_usage, ProxyScreen.Usage),
        Triple("server", R.string.orbit_px_providers, ProxyScreen.Providers),
        Triple("lock-keyhole-open", R.string.orbit_px_mitm, ProxyScreen.Mitm),
    )
    itemsIndexed(views, key = { _, v -> "tool_${v.second}" }) { index, (icon, label, screen) ->
        DashNavRowItem(ItemPos.of(index, views.size), icon, stringResource(label)) { env.open(screen) }
    }
    item("tools_settings") { DashSection(stringResource(R.string.orbit_px_tools_settings), Modifier.padding(top = 12.dp)) }
    val settings = listOf(
        Triple("globe", R.string.orbit_px_dns, ProxyScreen.Dns),
        Triple("list-tree", R.string.orbit_px_rule_sets, ProxyScreen.RuleSets),
        Triple("database", R.string.orbit_px_resources, ProxyScreen.Resources),
        Triple("wifi", R.string.orbit_px_wifi, ProxyScreen.Wifi),
        Triple("sliders-horizontal", R.string.orbit_px_proxy_settings, ProxyScreen.ProxySettings),
        Triple("layout-dashboard", R.string.orbit_px_dashboard_edit, ProxyScreen.DashboardEdit),
        Triple("archive", R.string.orbit_px_backup, ProxyScreen.Backup),
    )
    itemsIndexed(settings, key = { _, v -> "tool_${v.second}" }) { index, (icon, label, screen) ->
        DashNavRowItem(ItemPos.of(index, settings.size), icon, stringResource(label)) { env.open(screen) }
    }
}

@Composable
internal fun DashNavRowItem(pos: ItemPos, icon: String, title: String, subtitle: String? = null, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    DashListItem(pos, onClick = onClick,
        leading = { Icon(orbitIcon(icon), null, Modifier.size(20.dp), tint = c.onSurfaceVariant) },
        trailing = { Icon(orbitIcon("chevron-right"), null, Modifier.size(18.dp), tint = c.onSurfaceVariant) },
    ) {
        Text(title, style = DashText.style(16), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (subtitle != null) Text(subtitle, style = DashText.label(), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** The cards the dashboard may show, in FlClash's default order; status always comes first. */
internal val dashboardCardKeys = listOf("speed", "mode", "profile", "groups", "connections", "usage")

internal fun dashboardOrder(settings: OrbitProxySettings): List<String> =
    if (!settings.dashboardCardsSet) listOf("speed", "mode", "profile", "groups")
    else settings.dashboardCards.filter { it in dashboardCardKeys }

@Composable
internal fun dashboardCardLabel(key: String): String = stringResource(when (key) {
    "speed" -> R.string.orbit_proxy_dash_speed
    "mode" -> R.string.orbit_proxy_dash_outbound
    "profile" -> R.string.orbit_proxy_tab_profile
    "groups" -> R.string.orbit_proxy_dash_groups
    "connections" -> R.string.orbit_px_card_connections
    else -> R.string.orbit_px_card_usage
})

/** FlClash's dashboard editor: which cards show, and in what order. */
@Composable
internal fun DashboardEditScreen(env: ProxyEnv, onChanged: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { OrbitProxySettings.get(context) }
    var order by remember { mutableStateOf(dashboardOrder(settings)) }
    fun save(next: List<String>) {
        order = next
        settings.dashboardCards = next
        onChanged()
    }
    val all = order + dashboardCardKeys.filter { it !in order }
    PxPage(stringResource(R.string.orbit_px_dashboard_edit), env.close) {
        item("note") { Text(stringResource(R.string.orbit_px_dashboard_note), style = DashText.label(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
        itemsIndexed(all, key = { _, k -> k }) { index, key ->
            val shown = key in order
            DashListItem(ItemPos.of(index, all.size), trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (shown) {
                        val at = order.indexOf(key)
                        DashIconButton("arrow-up", stringResource(R.string.orbit_px_move_up), {
                            save(order.toMutableList().also { it.add(at - 1, it.removeAt(at)) })
                        }, enabled = at > 0)
                        DashIconButton("arrow-down", stringResource(R.string.orbit_px_move_down), {
                            save(order.toMutableList().also { it.add(at + 1, it.removeAt(at)) })
                        }, enabled = at < order.lastIndex)
                    }
                    androidx.compose.material3.Switch(checked = shown, onCheckedChange = { on -> save(if (on) order + key else order - key) })
                }
            }) {
                Text(dashboardCardLabel(key), style = DashText.style(16))
            }
        }
    }
}

/** FlClash's proxies settings: what the proxies page shows and how it tests. */
@Composable
internal fun ProxySettingsScreen(env: ProxyEnv, onChanged: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { OrbitProxySettings.get(context) }
    var hide by remember { mutableStateOf(settings.hideTimeoutNodes) }
    var timeout by remember { mutableIntStateOf(settings.delayTimeoutMs) }
    var columns by remember { mutableIntStateOf(settings.nodeColumns) }
    var compact by remember { mutableStateOf(settings.compactCards) }
    var testUrl by remember { mutableStateOf(settings.delayTestUrl) }
    var sheet by remember { mutableStateOf(false) }
    PxPage(stringResource(R.string.orbit_px_proxy_settings), env.close) {
        item("show") { DashSection(stringResource(R.string.orbit_px_show)) }
        item("hide") {
            DashSwitchItem(ItemPos.FIRST, stringResource(R.string.orbit_px_hide_timeout), stringResource(R.string.orbit_px_hide_timeout_note), hide) {
                hide = it; settings.hideTimeoutNodes = it; onChanged()
            }
        }
        item("compact") {
            DashSwitchItem(ItemPos.MIDDLE, stringResource(R.string.orbit_px_compact), null, compact) {
                compact = it; settings.compactCards = it; onChanged()
            }
        }
        item("columns") {
            DashListItem(ItemPos.LAST) {
                Text(stringResource(R.string.orbit_px_columns), style = DashText.style(16))
                Spacer(Modifier.height(8.dp))
                PxChips(listOf("1" to "1", "2" to "2", "3" to "3"), "$columns") { v ->
                    columns = v.toInt(); settings.nodeColumns = columns; onChanged()
                }
            }
        }
        item("test") { DashSection(stringResource(R.string.orbit_px_delay_test), Modifier.padding(top = 12.dp)) }
        item("timeout") {
            DashOptionItem(ItemPos.FIRST, stringResource(R.string.orbit_px_delay_timeout), "$timeout ms", { sheet = true })
        }
        item("url") {
            DashTextFieldItem(ItemPos.LAST, stringResource(R.string.orbit_px_test_url), testUrl, { testUrl = it; settings.delayTestUrl = it; onChanged() },
                "https://www.gstatic.com/generate_204", false) {}
        }
    }
    if (sheet) {
        DashSelectionSheet(stringResource(R.string.orbit_px_delay_timeout), listOf(2000, 3000, 5000, 8000, 10000, 15000), timeout, { "$it ms" },
            { sheet = false }, onPick = { v -> timeout = v; settings.delayTimeoutMs = v; sheet = false; onChanged() })
    }
}

private fun durationText(millis: Long): String {
    val s = (millis / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m ${s % 60}s"
        else -> "${s / 3600}h ${s / 60 % 60}m"
    }
}

/**
 * On screen: Orbit in front and this page not under another Orbit page. What a page reads again
 * and again waits meanwhile, keeping what it last showed.
 */
@Composable
internal fun proxyPageOnScreen(): Boolean {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    return lifecycle.isAtLeast(Lifecycle.State.STARTED) && LocalOrbitPageActive.current
}

/** A connection as FlClash's requests page shows it. */
private data class Conn(val o: JsonObject, val closedAt: Long = 0L) {
    val id: Long get() = o.n("id")
    val host: String get() = (o.s("host")?.takeIf { it.isNotEmpty() } ?: o.s("sniffHost")?.takeIf { it.isNotEmpty() } ?: o.s("destinationIp") ?: "?") +
        ":" + o.n("destinationPort")
    val chain: String get() = o["chains"].arr().mapNotNull { it.str() }.reversed().joinToString(" → ")
    val rule: String get() = listOfNotNull(o.s("rule"), o.s("rulePayload")?.takeIf { it.isNotEmpty() }).joinToString(" · ")
    val who: String get() = o.s("inboundUser")?.takeIf { it.isNotEmpty() } ?: o.s("inboundName").orEmpty()
}

/** FlClash's requests page: what goes out now and what went out, by rule and node; each can be cut. */
@Composable
internal fun ConnectionsScreen(env: ProxyEnv) {
    val scope = rememberCoroutineScope()
    var live by remember { mutableStateOf<List<Conn>>(emptyList()) }
    var closed by remember { mutableStateOf<List<Conn>>(emptyList()) }
    var showClosed by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<Conn?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val onScreen = proxyPageOnScreen()
    LaunchedEffect(env.ready, paused, onScreen) {
        while (env.ready && !paused && onScreen) {
            OrbitProxyManager.call("connection.watch", JsonObject(emptyMap()), 8_000).onSuccess { result ->
                val snapshot = (result as? JsonObject)?.get("snapshot") as? JsonObject ?: result as? JsonObject
                val next = snapshot?.get("connections").arr().filterIsInstance<JsonObject>().map { Conn(it) }
                val ids = next.map { it.id }.toSet()
                val gone = live.filter { it.id !in ids }.map { it.copy(closedAt = System.currentTimeMillis()) }
                if (gone.isNotEmpty()) closed = (gone + closed).take(300)
                live = next.sortedByDescending { it.o.n("start") }
                error = null
            }.onFailure { error = it.message }
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val shown = (if (showClosed) closed else live).filter { c ->
        query.isBlank() || listOf(c.host, c.chain, c.rule, c.who).any { it.contains(query.trim(), ignoreCase = true) }
    }
    PxPage(stringResource(R.string.orbit_px_connections), env.close, actions = {
        DashHeaderButton(if (paused) "play" else "pause", stringResource(if (paused) R.string.orbit_px_resume else R.string.orbit_px_pause), { paused = !paused })
        DashHeaderButton("circle-x", stringResource(R.string.orbit_px_close_all), {
            scope.launch {
                OrbitProxyManager.call("connection.close", buildJsonObject { put("all", true) }, 8_000)
                    .onSuccess { env.toast(env.str(R.string.orbit_px_closed_all)) }.onFailure { env.toast(it.message.orEmpty()) }
            }
        }, enabled = env.ready && !showClosed)
    }) {
        item("mode") {
            PxChips(listOf("live" to env.str(R.string.orbit_px_live, live.size), "closed" to env.str(R.string.orbit_px_ended, closed.size)),
                if (showClosed) "closed" else "live") { showClosed = it == "closed" }
        }
        item("search") { DashTextFieldItem(ItemPos.ONLY, stringResource(R.string.orbit_proxy_search), query, { query = it }, stringResource(R.string.orbit_px_search_hint), false) {} }
        if (!env.ready) item("off") { DashNullStatus("activity", stringResource(R.string.orbit_proxy_dash_core_off)) }
        error?.let { item("error") { DashErrorBanner(it) } }
        if (env.ready && shown.isEmpty()) item("none") { DashNullStatus("activity", stringResource(R.string.orbit_px_none)) }
        itemsIndexed(shown, key = { _, c -> "c_${c.id}_${c.closedAt}" }) { index, conn ->
            DashListItem(ItemPos.of(index, shown.size), onClick = { detail = conn }) {
                Text(conn.host, style = DashText.style(15, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOf(conn.who, conn.chain).filter { it.isNotEmpty() }.joinToString(" · "), style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(conn.rule, "↑ ${trafficText(conn.o.n("upload"))}", "↓ ${trafficText(conn.o.n("download"))}",
                        durationText((if (conn.closedAt > 0) conn.closedAt else now) - conn.o.n("start"))).filter { it.isNotEmpty() }.joinToString(" · "),
                    style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    detail?.let { conn ->
        OrbitDialog(
            onDismissRequest = { detail = null },
            title = conn.host,
            text = {
                val rows = listOf(
                    env.str(R.string.orbit_px_conn_who) to conn.who,
                    env.str(R.string.orbit_px_conn_chain) to conn.chain,
                    env.str(R.string.orbit_px_conn_rule) to conn.rule,
                    env.str(R.string.orbit_px_conn_network) to conn.o.s("network").orEmpty(),
                    env.str(R.string.orbit_px_conn_ip) to listOfNotNull(conn.o.s("destinationIp"), conn.o.s("remoteDestination")).joinToString(" / "),
                    env.str(R.string.orbit_px_conn_traffic) to "↑ ${trafficText(conn.o.n("upload"))}  ↓ ${trafficText(conn.o.n("download"))}",
                    env.str(R.string.orbit_px_conn_start) to DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(conn.o.n("start"))),
                    env.str(R.string.orbit_px_conn_error) to ((conn.o["failure"] as? JsonObject)?.s("message")).orEmpty(),
                ).filter { it.second.isNotEmpty() }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.forEach { (k, v) ->
                        Column {
                            Text(k, style = DashText.label())
                            Text(v, style = DashText.style(14).copy(fontFamily = FontFamily.Monospace))
                        }
                    }
                }
            },
            confirmButton = {
                if (conn.closedAt == 0L && env.ready) OrbitDialogAction(onClick = {
                    scope.launch { OrbitProxyManager.call("connection.close", buildJsonObject { put("ids", JsonArray(listOf(JsonPrimitive(conn.id)))) }, 8_000) }
                    detail = null
                }, destructive = true) { Text(stringResource(R.string.orbit_px_close_conn)) }
            },
            dismissButton = { OrbitDialogAction(onClick = { detail = null }, secondary = true) { Text(stringResource(R.string.close)) } },
        )
    }
}

private val logLevels = listOf("all", "debug", "info", "warning", "error")

/** FlClash's logs page: the core's lines as they come, by level, searchable, to keep as a file. */
@Composable
internal fun LogsScreen(env: ProxyEnv) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var seq by remember { mutableLongStateOf(0L) }
    var level by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var paused by remember { mutableStateOf(false) }
    val onScreen = proxyPageOnScreen()
    LaunchedEffect(env.ready, paused, onScreen) {
        while (env.ready && !paused && onScreen) {
            var more = false
            OrbitProxyManager.call("orbit.logs", buildJsonObject { put("after", seq) }, 8_000).onSuccess { result ->
                val o = result as? JsonObject ?: return@onSuccess
                val fresh = o["entries"].arr().filterIsInstance<JsonObject>()
                if (fresh.isNotEmpty()) entries = (entries + fresh).takeLast(1500)
                seq = o.n("seq").coerceAtLeast(seq)
                more = (o["more"] as? JsonPrimitive)?.contentOrNull == "true"
            }
            // Back after a while: what came meanwhile is read to its end at once.
            if (!more) delay(1000)
        }
    }
    fun rank(l: String?) = when (l?.lowercase()) { "debug" -> 0; "info" -> 1; "warning", "warn" -> 2; "error" -> 3; else -> 1 }
    val shown = entries.filter { e ->
        (level == "all" || rank(e.s("level")) >= rank(level)) && (query.isBlank() || e.s("text").orEmpty().contains(query.trim(), ignoreCase = true))
    }.asReversed()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        shown.asReversed().forEach { e ->
                            out.write("${DateFormat.getDateTimeInstance().format(Date(e.n("time")))} [${e.s("level")}] ${e.s("text")}\n".toByteArray())
                        }
                    }
                }
            }.onSuccess { env.toast(env.str(R.string.orbit_px_exported)) }.onFailure { env.toast(it.message.orEmpty()) }
        }
    }
    PxPage(stringResource(R.string.orbit_px_logs), env.close, actions = {
        DashHeaderButton(if (paused) "play" else "pause", stringResource(if (paused) R.string.orbit_px_resume else R.string.orbit_px_pause), { paused = !paused })
        DashHeaderButton("download", stringResource(R.string.orbit_px_export), { export.launch("orbit-proxy-log.txt") }, enabled = entries.isNotEmpty())
        DashHeaderButton("trash-2", stringResource(R.string.orbit_px_clear), {
            entries = emptyList()
            scope.launch { OrbitProxyManager.call("orbit.clearLogs", JsonObject(emptyMap()), 5_000) }
        })
    }) {
        item("levels") {
            PxChips(logLevels.map { it to if (it == "all") env.str(R.string.orbit_px_all) else it.uppercase() }, level) { level = it }
        }
        item("search") { DashTextFieldItem(ItemPos.ONLY, stringResource(R.string.orbit_proxy_search), query, { query = it }, stringResource(R.string.orbit_px_search_hint), false) {} }
        if (!env.ready) item("off") { DashNullStatus("scroll-text", stringResource(R.string.orbit_proxy_dash_core_off)) }
        if (env.ready && shown.isEmpty()) item("none") { DashNullStatus("scroll-text", stringResource(R.string.orbit_px_none)) }
        itemsIndexed(shown, key = { _, e -> "l_${e.n("seq")}" }) { index, e ->
            val c = MaterialTheme.colorScheme
            val tint = when (rank(e.s("level"))) { 3 -> c.error; 2 -> dashColors().warn; else -> c.onSurfaceVariant }
            DashListItem(ItemPos.of(index, shown.size), minHeight = 40.dp) {
                Text("${DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(e.n("time")))} · ${e.s("level").orEmpty().uppercase()}", style = DashText.label(tint))
                Text(e.s("text").orEmpty(), style = DashText.style(13).copy(fontFamily = FontFamily.Monospace))
            }
        }
    }
}

/** FlClash's traffic statistics: totals, by day and hour, and what moved most, by site and node. */
@Composable
internal fun UsageScreen(env: ProxyEnv) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var days by remember { mutableIntStateOf(1) }
    var summary by remember { mutableStateOf<OrbitUsageSummary?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    LaunchedEffect(days, refresh) {
        // What the core counted since the last minute first.
        if (env.ready) OrbitProxyManager.call("orbit.usage", JsonObject(emptyMap()), 20_000)
        summary = OrbitProxyData.usage(context, days)
    }
    PxPage(stringResource(R.string.orbit_px_usage), env.close, actions = {
        DashHeaderButton("refresh-cw", stringResource(R.string.orbit_px_refresh), { refresh++ })
        DashHeaderButton("trash-2", stringResource(R.string.orbit_px_clear), { confirmClear = true })
    }) {
        item("range") {
            PxChips(listOf("1" to env.str(R.string.orbit_px_today), "7" to env.str(R.string.orbit_px_days, 7), "30" to env.str(R.string.orbit_px_days, 30), "90" to env.str(R.string.orbit_px_days, 90)), "$days") { days = it.toInt() }
        }
        val s = summary
        if (s == null) return@PxPage
        item("total") {
            DashCard {
                DashCardHeader("chart-column", stringResource(R.string.orbit_px_usage_total))
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    DashCell(stringResource(R.string.orbit_proxy_upload), trafficText(s.up))
                    DashCell(stringResource(R.string.orbit_proxy_download_speed), trafficText(s.down))
                    DashCell(stringResource(R.string.orbit_proxy_target_direct), trafficText(s.directBytes))
                }
                Spacer(Modifier.height(16.dp))
                val bars = if (days == 1) s.hours else s.days
                UsageBars(bars)
                Text(stringResource(if (days == 1) R.string.orbit_px_by_hour else R.string.orbit_px_by_day), style = DashText.label(), modifier = Modifier.padding(top = 6.dp))
            }
        }
        if (s.up + s.down == 0L) {
            item("empty") { DashNullStatus("chart-column", stringResource(R.string.orbit_px_usage_none)) }
            return@PxPage
        }
        usageList("domains", env.str(R.string.orbit_px_top_sites), s.domains)
        usageList("nodes", env.str(R.string.orbit_px_top_nodes), s.nodes)
    }
    if (confirmClear) {
        OrbitDialog(onDismissRequest = { confirmClear = false }, title = stringResource(R.string.orbit_px_usage_clear),
            confirmButton = { OrbitDialogAction(onClick = {
                confirmClear = false
                scope.launch { OrbitProxyData.clearUsage(context); refresh++ }
            }, destructive = true) { Text(stringResource(R.string.orbit_px_clear)) } },
            dismissButton = { OrbitDialogAction(onClick = { confirmClear = false }, secondary = true) { Text(stringResource(R.string.cancel)) } })
    }
}

private fun LazyListScope.usageList(key: String, title: String, rows: List<OrbitUsageRow>) {
    item("${key}_title") { DashSection(title, Modifier.padding(top = 12.dp)) }
    val top = rows.take(20)
    val max = top.maxOfOrNull { it.total }?.coerceAtLeast(1) ?: 1
    itemsIndexed(top, key = { i, r -> "${key}_${i}_${r.name}" }) { index, row ->
        val c = MaterialTheme.colorScheme
        DashListItem(ItemPos.of(index, top.size)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(row.name, style = DashText.style(15), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(trafficText(row.total), style = DashText.style(14, FontWeight.SemiBold))
            }
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(dashColors().tone)) {
                Box(Modifier.fillMaxWidth(row.total.toFloat() / max).height(4.dp).clip(CircleShape).background(c.primary))
            }
        }
    }
}

@Composable
private fun UsageBars(rows: List<OrbitUsageRow>) {
    val c = MaterialTheme.colorScheme
    val track = dashColors().tone
    val max = rows.maxOfOrNull { it.total }?.coerceAtLeast(1) ?: 1
    Canvas(Modifier.fillMaxWidth().height(96.dp)) {
        if (rows.isEmpty()) return@Canvas
        val gap = 3.dp.toPx()
        val w = ((size.width - gap * (rows.size - 1)) / rows.size).coerceAtLeast(1f)
        rows.forEachIndexed { i, row ->
            val x = i * (w + gap)
            drawRoundRect(track, Offset(x, 0f), Size(w, size.height), androidx.compose.ui.geometry.CornerRadius(w / 3))
            val h = size.height * row.total / max
            if (h > 0) drawRoundRect(c.primary, Offset(x, size.height - h), Size(w, h), androidx.compose.ui.geometry.CornerRadius(w / 3))
        }
    }
}

/** A string resource outside composition, for messages. */
internal fun ProxyEnv.str(id: Int, vararg args: Any): String =
    com.ai.assistance.operit.features.orbit.modules.OrbitModuleText.get(id, *args)
