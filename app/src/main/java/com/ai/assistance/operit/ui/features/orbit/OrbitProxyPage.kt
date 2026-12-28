@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.ai.assistance.operit.ui.features.orbit

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInCubic
import androidx.compose.animation.core.EaseOutBack
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.features.orbit.proxy.OrbitProfileEntry
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyData
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyLibrary
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyProfile
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyRule
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxySettings
import com.ai.assistance.operit.features.orbit.proxy.OrbitUsageSummary
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogStyle
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private tailrec fun Context.proxyActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.proxyActivity()
    else -> null
}

/** A proxy group as the page shows it. */
private data class ProxyGroup(val name: String, val type: String, val now: String?, val all: List<String>, val hidden: Boolean) {
    val selectable: Boolean get() = type.equals("Selector", ignoreCase = true) || type.equals("select", ignoreCase = true)
}

private fun parseGroups(result: JsonElement): List<ProxyGroup> {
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
    }.distinctBy { it.name } // nodes are picked by group name, and the list keys on it
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

/** The parts of Orbit a route can be set for, by their login at the proxy, with their icons. */
private val routeFeatures = listOf(
    Triple(OrbitNet.Feature.MODEL.user, R.string.orbit_proxy_feature_model, "sparkles"),
    Triple(OrbitNet.Feature.TOOL.user, R.string.orbit_proxy_feature_tool, "wrench"),
    Triple(OrbitNet.Feature.TERMINAL.user, R.string.orbit_proxy_feature_terminal, "terminal"),
    Triple(OrbitNet.BROWSER, R.string.orbit_proxy_feature_other, "globe"),
)

private val ruleTypeLabels = listOf(
    "DOMAIN-SUFFIX" to R.string.orbit_proxy_rule_suffix,
    "DOMAIN" to R.string.orbit_proxy_rule_domain,
    "DOMAIN-KEYWORD" to R.string.orbit_proxy_rule_keyword,
    "IP-CIDR" to R.string.orbit_proxy_rule_ip,
)

/** FlClash's three outbound modes and their glyphs. */
private val proxyModes = listOf(
    Triple("rule", R.string.orbit_proxy_mode_rule_short, "list-tree"),
    Triple("global", R.string.orbit_proxy_mode_global_short, "globe"),
    Triple("direct", R.string.orbit_proxy_mode_direct_short, "target"),
)

@Composable
private fun targetLabel(target: String): String = when (target) {
    "DIRECT" -> stringResource(R.string.orbit_proxy_target_direct)
    "REJECT" -> stringResource(R.string.orbit_proxy_target_reject)
    "REJECT-DROP" -> stringResource(R.string.orbit_proxy_target_reject_drop)
    "" -> stringResource(R.string.orbit_proxy_target_follow)
    else -> target
}

/** FlClash's phone pages, in its order: the dashboard, proxies, profiles; Orbit's rules; FlClash's tools. */
private enum class ProxyTab(val icon: String, val label: Int) {
    OVERVIEW("layout-dashboard", R.string.orbit_proxy_tab_overview),
    NODES("globe", R.string.orbit_proxy_tab_nodes),
    PROFILE("file-text", R.string.orbit_proxy_tab_profile),
    RULES("route", R.string.orbit_proxy_tab_rules),
    TOOLS("wrench", R.string.orbit_px_tools),
}

/** FlClash's orders for the proxies page. */
private enum class NodeSort(val label: Int) {
    NONE(R.string.orbit_proxy_sort_none),
    DELAY(R.string.orbit_proxy_sort_delay),
    NAME(R.string.orbit_proxy_sort_name),
}

private const val GROUPS_REFRESH_MS = 5_000L
private const val DELAY_TESTS_AT_ONCE = 8
private const val DELAYS_SHOWN_EVERY_MS = 120L

/** Bytes per second now, and since the proxy started.  */
private data class Speed(val up: Long, val down: Long, val totalUp: Long, val totalDown: Long)

/** Where Orbit is seen from: the address and its two-letter country code. */
private data class ExitIp(val ip: String, val country: String?)

/** What the status card's line shows, held as it was so the line fading out keeps it. */
private data class StatusLine(
    val ready: Boolean,
    val exitIp: ExitIp?,
    val checking: Boolean,
    val enabled: Boolean,
    val state: OrbitProxyManager.State,
    val hint: String,
)

/** Asked through the proxy, the first that answers wins (as FlClash does). */
private val exitIpSources = listOf(
    "https://www.cloudflare.com/cdn-cgi/trace",
    "https://api.ip.sb/geoip",
    "https://ipinfo.io/json",
    "https://ipwho.is",
)

private fun parseExitIp(url: String, body: String): ExitIp? = runCatching {
    if ("cloudflare" in url) {
        val fields = body.lineSequence().mapNotNull { line ->
            line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() }
        }.toMap()
        ExitIp(fields["ip"] ?: return null, fields["loc"])
    } else {
        val o = Json.parseToJsonElement(body) as? JsonObject ?: return null
        fun s(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
        ExitIp(s("ip") ?: return null, s("country_code") ?: s("country")?.takeIf { it.length == 2 })
    }
}.getOrNull()

/** "Japan" for "JP", in the phone's language. */
private fun countryName(code: String?): String? {
    val c = code?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 && it.all { ch -> ch in 'A'..'Z' } } ?: return null
    return runCatching { Locale.Builder().setRegion(c).build().displayCountry }.getOrNull().orEmpty().ifBlank { c }
}

/** What the subscription's `subscription-userinfo` header says: bytes used, bytes in all, expiry (seconds). */
private data class SubInfo(val used: Long, val total: Long, val expire: Long)

private fun parseSubInfo(raw: String): SubInfo? {
    if (raw.isBlank()) return null
    val fields = raw.split(';').mapNotNull { part ->
        val pair = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
        val value = pair[1].trim().toDoubleOrNull()?.toLong() ?: return@mapNotNull null
        pair[0].trim().lowercase(Locale.ROOT) to value
    }.toMap()
    val total = fields["total"] ?: 0L
    val expire = fields["expire"] ?: 0L
    if (total <= 0 && expire <= 0) return null
    return SubInfo((fields["upload"] ?: 0L) + (fields["download"] ?: 0L), total, expire)
}

private fun subscriptionHost(url: String): String =
    runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

private fun daysLeft(expireSeconds: Long): Int =
    ((expireSeconds * 1000 - System.currentTimeMillis()) / DateUtils.DAY_IN_MILLIS).toInt().coerceAtLeast(0)

private fun runTime(millis: Long): String {
    val s = (millis / 1000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}

/** A tonal pill button inside a card. */
@Composable
private fun DashPill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    Box(
        modifier.height(44.dp).clip(CircleShape)
            .background(if (primary) c.primary else d.tone)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        val ink = if (primary) d.onAccent else c.onSurface
        Text(text, style = DashText.style(15, FontWeight.SemiBold, if (enabled) ink else ink.copy(alpha = 0.38f)), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The gap FlClash leaves between dashboard cards on a phone. */
private val CardGap = 12.dp

private fun LazyListScope.card(key: String, content: @Composable () -> Unit) {
    // Cards shown, hidden or moved (the dashboard's own order) slide and fade into place.
    item(key) { Box(Modifier.animateItem().padding(bottom = CardGap)) { content() } }
}

/**
 * Orbit Proxy, drawn as FlClash's phone app: a dashboard of cards (status with the start button,
 * network speed, outbound mode, profile, proxy groups), the proxies page, the profiles page, and
 * Orbit's own routing rules, under a floating dock. With it on, Orbit goes online only through it.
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
    var tab by rememberSaveable { mutableStateOf(ProxyTab.OVERVIEW) }
    // How far a back swipe from another tab has gone (0 to 1), and from which side; how far a tab
    // shown anew has come in (1 once in).
    val tabBack = remember { Animatable(0f) }
    var tabBackSide by remember { mutableStateOf(1f) }
    val tabEnter = remember { Animatable(1f) }
    var plan by remember { mutableStateOf(OrbitProxyManager.shownPlan()) }
    // FlClash's profiles: every saved one, and the one in use (read again on each change or start).
    val libraryChanges by OrbitProxyLibrary.changes.collectAsState()
    // Rules, routes or mode changed elsewhere (Orbit's tool, a restored backup): shown as saved.
    val planVersion by OrbitProxyManager.planVersion.collectAsState()
    LaunchedEffect(planVersion, libraryChanges) { plan = OrbitProxyManager.shownPlan() }
    val entries = remember(libraryChanges, status) { OrbitProxyLibrary.list() }
    val currentEntry = remember(libraryChanges, status) { OrbitProxyLibrary.current() }
    val currentId = currentEntry?.id.orEmpty()
    val url = currentEntry?.url ?: settings.subscriptionUrl
    val label = currentEntry?.label ?: settings.profileLabel
    val updatedAt = currentEntry?.updatedAt ?: settings.sourceUpdatedAt
    val subInfo = remember(currentEntry) { parseSubInfo(currentEntry?.info ?: settings.subscriptionInfo) }
    val hasSource = remember(libraryChanges, status) { settings.hasSource }
    // The profiles being put in use or updated.
    var using by remember { mutableStateOf(setOf<String>()) }
    var menuFor by remember { mutableStateOf<OrbitProfileEntry?>(null) }
    // The pages pushed over this one, the top one shown.
    var stack by remember { mutableStateOf(listOf<ProxyStackPage>()) }
    var pasteText by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf<OrbitProfileEntry?>(null) }
    // Bumped when a display setting changes, so what reads them reads again.
    var uiTick by remember { mutableIntStateOf(0) }
    val cardOrder = remember(uiTick) { dashboardOrder(settings) }
    val hideTimeouts = remember(uiTick) { settings.hideTimeoutNodes }
    val columns = remember(uiTick) { settings.nodeColumns.coerceIn(1, 3) }
    val compactCards = remember(uiTick) { settings.compactCards }
    var connCount by remember { mutableStateOf<Int?>(null) }
    var todayUsage by remember { mutableStateOf<OrbitUsageSummary?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmSwitch by remember { mutableStateOf(false) }
    var editingUrl by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var emptyAddMenu by remember { mutableStateOf(false) }
    // The rule being edited: its index, -1 for a new one, null when the form is shut.
    var editingRule by remember { mutableStateOf<Int?>(null) }
    // Counts each opening of a form, so a new one never reuses the last one's fields.
    var formSession by remember { mutableIntStateOf(0) }
    var showPresets by remember { mutableStateOf(false) }
    var ruleQuery by remember { mutableStateOf<String?>(null) }
    // The proxies page's search, as the rules page's; and how its nodes are ordered (FlClash's
    // sort: as the profile lists them, by delay, by name).
    var nodeQuery by remember { mutableStateOf<String?>(null) }
    var nodeSort by rememberSaveable { mutableStateOf(NodeSort.NONE) }
    var nodesMenu by remember { mutableStateOf(false) }
    var selectedRules by remember { mutableStateOf(setOf<Int>()) }
    var confirmDeleteRules by remember { mutableStateOf(false) }
    var dragFrom by remember { mutableIntStateOf(-1) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var pickingRoute by remember { mutableStateOf<String?>(null) }
    var groups by remember { mutableStateOf<List<ProxyGroup>>(emptyList()) }
    var unfolded by remember { mutableStateOf(setOf<String>()) }
    var folded by remember { mutableStateOf(setOf<String>()) }
    var delays by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var testing by remember { mutableStateOf<Set<String>>(emptySet()) }
    var groupsError by remember { mutableStateOf<String?>(null) }
    var speed by remember { mutableStateOf<Speed?>(null) }
    var history by remember { mutableStateOf<List<Speed>>(emptyList()) }
    var exitIp by remember { mutableStateOf<ExitIp?>(null) }
    var exitChecking by remember { mutableStateOf(false) }
    var exitRefresh by remember { mutableIntStateOf(0) }
    // What [exitIp] was checked for, so coming back to the page does not check the same again.
    var exitFor by remember { mutableStateOf<List<Any?>>(emptyList()) }
    var clock by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val ready = enabled && status.state == OrbitProxyManager.State.READY
    // On screen: Orbit in front, this page not under another Orbit page, and none of its own pushed
    // pages over it. The polls below wait meanwhile, keeping what they last showed.
    val visible = proxyPageOnScreen() && stack.isEmpty()
    val listStates = ProxyTab.entries.associateWith { rememberLazyListState() }

    // The core's own mark of the groups shown: unchanged ones are not sent and read again.
    val groupsId = remember { mutableStateOf<String?>(null) }
    val groupsAt = remember { mutableLongStateOf(0L) }
    suspend fun loadGroups() {
        groupsAt.longValue = SystemClock.elapsedRealtime()
        OrbitProxyManager.call("orbit.groups", JsonObject(groupsId.value?.let { mapOf("known" to JsonPrimitive(it)) }.orEmpty()))
            .onSuccess { answer ->
                val o = answer as? JsonObject
                o?.get("groups")?.let { fresh ->
                    groups = withContext(Dispatchers.Default) { parseGroups(fresh) }
                    groupsId.value = (o["id"] as? JsonPrimitive)?.contentOrNull
                }
                groupsError = null
            }
            .onFailure { groupsError = it.message.orEmpty() }
    }
    LaunchedEffect(status.state) {
        if (status.state == OrbitProxyManager.State.READY) loadGroups()
    }
    // A group that picks by itself (url-test, fallback) or a provider's refresh changes the nodes
    // shown: read again every few seconds while the dashboard or the proxies page is on screen.
    LaunchedEffect(ready, visible, tab) {
        if (!ready || !visible || (tab != ProxyTab.OVERVIEW && tab != ProxyTab.NODES)) return@LaunchedEffect
        while (true) {
            // Since they were last read, not since the page came back: at once when that is long ago.
            delay(groupsAt.longValue + GROUPS_REFRESH_MS - SystemClock.elapsedRealtime())
            loadGroups()
        }
    }
    fun savePlan(next: OrbitProxyPlan) {
        val base = plan
        plan = next
        OrbitProxyManager.updatePlan(next, base)
    }

    val byName = remember(groups) { groups.associateBy { it.name } }
    // GLOBAL only in global mode, where it is the one in use: shown then even if marked hidden.
    val shownGroups = remember(groups, plan.mode) {
        groups.filter { if (it.name == "GLOBAL") plan.mode == "global" else !it.hidden }
    }
    // The group most of Orbit goes through: GLOBAL when all goes through the proxy, else the
    // subscription's first group one picks a node in.
    val mainGroup = remember(groups, plan.mode) {
        if (plan.mode == "global") byName["GLOBAL"]
        else shownGroups.firstOrNull { it.selectable && it.name != "GLOBAL" } ?: shownGroups.firstOrNull { it.name != "GLOBAL" }
    }
    // The node a group ends at, through the groups it picks.
    fun resolve(group: ProxyGroup?): String? {
        var node = group?.now
        var hops = 0
        while (node != null && hops < 8) {
            node = byName[node]?.now ?: break
            hops++
        }
        return node
    }
    val mainNode = remember(mainGroup, byName) { resolve(mainGroup) }
    val nodeCount = remember(groups) {
        groups.flatMap { it.all }.filter { it !in byName && it != "DIRECT" && it != "REJECT" && it != "REJECT-DROP" && it != "PASS" }.distinct().size
    }

    // One limit for the whole page, and each node tested once at a time however many groups list
    // it; the results show as they come, those of the same moment together.
    val delayGate = remember { Semaphore(DELAY_TESTS_AT_ONCE) }
    val delaysMeasured = remember { HashMap<String, Int>() }
    fun showDelays() {
        if (delaysMeasured.isEmpty()) return
        delays = delays + delaysMeasured
        delaysMeasured.clear()
    }
    val delayJobs = remember { HashMap<String, kotlinx.coroutines.Deferred<Unit>>() }
    fun testDelays(key: String, nodes: List<String>) {
        if (key in testing || nodes.isEmpty()) return
        testing = testing + key
        // FlClash's test settings: how long to wait, and the address tried.
        val timeout = settings.delayTimeoutMs
        val testUrl = settings.delayTestUrl.trim()
        scope.launch {
            nodes.distinct().map { node ->
                delayJobs[node]?.takeIf { it.isActive } ?: scope.async {
                    val value = delayGate.withPermit {
                        val params = buildMap {
                            put("proxy", JsonPrimitive(node))
                            put("timeout", JsonPrimitive(timeout))
                            if (testUrl.isNotEmpty()) put("url", JsonPrimitive(testUrl))
                        }
                        (OrbitProxyManager.call("delay.test", JsonObject(params), timeout + 5_000L).getOrNull() as? JsonObject)
                            ?.get("value")?.let { (it as? JsonPrimitive)?.intOrNull }
                    }
                    if (delaysMeasured.isEmpty()) scope.launch { delay(DELAYS_SHOWN_EVERY_MS); showDelays() }
                    delaysMeasured[node] = value ?: -2
                }.also { delayJobs[node] = it }
            }.awaitAll()
            showDelays()
            testing = testing - key
        }
    }
    // The nodes of a group as the page lists them: those the search finds, in the chosen order.
    fun listed(group: ProxyGroup): List<String> {
        val query = nodeQuery.orEmpty().trim()
        val searched = if (query.isEmpty()) group.all else group.all.filter { it.contains(query, ignoreCase = true) }
        // FlClash's "hide timeout proxies": those whose last test failed; the picked one stays.
        val found = if (hideTimeouts) searched.filter { it == group.now || (delays[it] ?: 1) > 0 } else searched
        return when (nodeSort) {
            NodeSort.NONE -> found
            NodeSort.NAME -> found.sortedWith(String.CASE_INSENSITIVE_ORDER)
            // Measured first, fastest first; then failed ones; then those not tested yet.
            NodeSort.DELAY -> found.sortedBy { node -> delays[node]?.let { if (it > 0) it else Int.MAX_VALUE - 1 } ?: Int.MAX_VALUE }
        }
    }
    val nodeSearch = nodeQuery.orEmpty().isNotBlank()
    fun nodesExpanded(group: ProxyGroup) =
        nodeQuery.orEmpty().isNotBlank() || group.name in unfolded || (group.name == mainGroup?.name && group.name !in folded)
    // FlClash's "scroll to selected": the group in use opens and its picked node comes into view.
    fun locateCurrent() {
        val group = mainGroup?.takeIf { it in shownGroups } ?: shownGroups.firstOrNull { it.now != null } ?: return
        val now = group.now ?: return
        nodeQuery = null
        unfolded = unfolded + group.name
        folded = folded - group.name
        scope.launch {
            // Once the list shows the opened group.
            androidx.compose.runtime.withFrameNanos { }
            androidx.compose.runtime.withFrameNanos { }
            var index = if (groupsError != null) 1 else 0
            for (g in shownGroups) {
                val rows = listed(g).chunked(columns)
                if (g.name == group.name) {
                    index += 1 + rows.indexOfFirst { now in it }.coerceAtLeast(0)
                    break
                }
                index += 1 + if (nodesExpanded(g)) maxOf(rows.size, 1) else 0
            }
            listStates.getValue(ProxyTab.NODES).animateScrollToItem(index)
        }
    }
    fun pick(group: ProxyGroup, node: String) {
        if (group.now == node) return
        scope.launch {
            OrbitProxyManager.select(group.name, node)
                .onFailure { message = resources.getString(R.string.orbit_proxy_failed, it.message.orEmpty()) }
            loadGroups()
        }
    }
    suspend fun checkExit() {
        val through = if (plan.mode == "direct") "DIRECT" else mainGroup?.name ?: return
        exitChecking = true
        val answer = OrbitProxyManager.call("probe.outboundIp", JsonObject(mapOf(
            "proxy" to JsonPrimitive(through),
            "urls" to JsonArray(exitIpSources.map { JsonPrimitive(it) }),
            "timeout" to JsonPrimitive(6000),
        )), 15_000).getOrNull() as? JsonObject
        fun s(key: String) = (answer?.get(key) as? JsonPrimitive)?.contentOrNull
        exitIp = s("url")?.let { found -> s("body")?.let { parseExitIp(found, it) } }
        exitChecking = false
    }
    // Again whenever the way out changes, or on a tap; a newer check cancels an older one. Only
    // while the dashboard shows it: it asks sites on the internet.
    val exitKey = listOf(ready, mainGroup?.name, mainNode, plan.mode, status.since, exitRefresh)
    val exitShown = visible && tab == ProxyTab.OVERVIEW
    LaunchedEffect(exitKey, exitShown) {
        exitChecking = false
        if (exitFor == exitKey) return@LaunchedEffect
        exitIp = null
        exitFor = emptyList()
        if (!ready || !exitShown) return@LaunchedEffect
        checkExit()
        exitFor = exitKey
    }
    // The run time, once a second while it runs.
    LaunchedEffect(ready, visible, tab) {
        while (ready && visible && tab == ProxyTab.OVERVIEW) {
            clock = SystemClock.elapsedRealtime()
            delay(1000)
        }
    }
    // The speed, while the dashboard shows it: the core's counters once a second, the last
    // SPEED_HISTORY kept for the curves. Not while Orbit is in the background.
    LaunchedEffect(ready, tab, visible, cardOrder) {
        if (!ready) {
            speed = null
            history = emptyList()
            return@LaunchedEffect
        }
        if (tab != ProxyTab.OVERVIEW || !visible || "speed" !in cardOrder) return@LaunchedEffect
        var last: Pair<Long, Speed>? = null
        while (true) {
            val answer = OrbitProxyManager.call("traffic.watch", JsonObject(emptyMap()), 5_000).getOrNull() as? JsonObject
            val sample = (answer?.get("snapshot") as? JsonObject) ?: answer
            if (sample != null) {
                fun n(key: String) = (sample[key] as? JsonPrimitive)?.longOrNull ?: 0L
                val at = SystemClock.elapsedRealtime()
                val totalUp = n("totalUp")
                val totalDown = n("totalDown")
                val before = last
                val now = if (before != null && at > before.first && totalUp >= before.second.totalUp && totalDown >= before.second.totalDown) {
                    val seconds = (at - before.first) / 1000.0
                    Speed(((totalUp - before.second.totalUp) / seconds).toLong(), ((totalDown - before.second.totalDown) / seconds).toLong(), totalUp, totalDown)
                } else {
                    Speed(n("up"), n("down"), totalUp, totalDown)
                }
                last = at to now
                speed = now
                history = (history + now).takeLast(SPEED_HISTORY)
            }
            delay(1000)
        }
    }

    val targets = remember(groups, plan) {
        (groups.filter { !it.hidden && it.name != "GLOBAL" }.map { it.name } +
            plan.rules.map { it.target } + plan.featureRoutes.values)
            .filter { it.isNotEmpty() && it !in OrbitProxyProfile.builtinTargets }.distinct() + OrbitProxyProfile.builtinTargets
    }
    fun toast(text: String) = android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    fun fail(error: Throwable) { message = resources.getString(R.string.orbit_proxy_failed, error.message.orEmpty()) }
    fun sourceSaved() {
        toast(resources.getString(if (enabled) R.string.orbit_proxy_source_saved_applying else R.string.orbit_proxy_source_saved))
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = OrbitProxyManager.importProfile(uri)
            busy = false
            result.onSuccess { sourceSaved() }.onFailure { fail(it) }
        }
    }
    /** Adds the subscription at [address] as a new profile, named [name] (else by its file or host). */
    fun addLink(address: String, name: String) {
        if (busy) return
        busy = true
        scope.launch {
            val result = OrbitProxyLibrary.addSubscription(address, name)
            busy = false
            result.onSuccess { sourceSaved() }.onFailure { fail(it) }
        }
    }
    /** Downloads a profile's subscription again (FlClash's sync). */
    fun sync(id: String) {
        if (id.isEmpty() || id in using) return
        using = using + id
        scope.launch {
            val result = OrbitProxyLibrary.update(id)
            using = using - id
            result.onSuccess { changed -> toast(resources.getString(if (changed) R.string.orbit_px_updated else R.string.orbit_px_unchanged)) }
                .onFailure { fail(it) }
        }
    }
    /** Puts a profile in use: the proxy starts again with it, and keeps the last one if it fails. */
    fun useProfile(id: String) {
        // After a cut-off restore the one in use may be applied again, to start from it.
        if ((id == currentId && !settings.restorePending) || id in using) return
        using = using + id
        scope.launch {
            val result = OrbitProxyLibrary.use(id)
            using = using - id
            result.onSuccess { sourceSaved() }.onFailure { fail(it) }
        }
    }
    fun open(next: ProxyScreen) { stack = stack + ProxyStackPage(next) }
    // FlClash's scan: a QR code in a photo or screenshot, then the batch add with what it says.
    val qrPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = decodeQr(context, uri)
            if (text.isNullOrBlank()) toast(resources.getString(R.string.orbit_px_qr_none))
            else { pasteText = text; open(ProxyScreen.Paste) }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-yaml")) { uri ->
        val entry = exporting
        exporting = null
        if (uri == null || entry == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out -> OrbitProxyLibrary.file(entry.id).inputStream().use { it.copyTo(out) } }
                        ?: error("no output")
                }.isSuccess
            }
            toast(resources.getString(if (ok) R.string.orbit_px_exported else R.string.orbit_proxy_msg_save_failed))
        }
    }
    fun exportProfile(entry: OrbitProfileEntry) {
        exporting = entry
        val name = entry.label.ifBlank { entry.url.let { runCatching { java.net.URI(it).host }.getOrNull() }.orEmpty() }.ifBlank { "profile" }
        exportLauncher.launch(name.replace(Regex("""[\\/:*?"<>|]"""), "_").removeSuffix(".yaml").removeSuffix(".yml") + ".yaml")
    }
    // The dashboard's connections card: how many are open, every two seconds while it shows.
    LaunchedEffect(ready, tab, visible, cardOrder) {
        // Kept while only paused (another tab, a page over this one), so it does not blink on return.
        if (!ready || "connections" !in cardOrder) connCount = null
        if (!ready || tab != ProxyTab.OVERVIEW || !visible || "connections" !in cardOrder) return@LaunchedEffect
        while (true) {
            OrbitProxyManager.call("orbit.connectionCount", null, 8_000).onSuccess { connCount = (it as? JsonPrimitive)?.intOrNull ?: 0 }
            delay(2_000)
        }
    }
    // The dashboard's traffic card: today's, read again every minute while it shows.
    LaunchedEffect(ready, tab, visible, cardOrder) {
        if (tab != ProxyTab.OVERVIEW || !visible || "usage" !in cardOrder) return@LaunchedEffect
        while (true) {
            if (ready) OrbitProxyManager.call("orbit.usage", JsonObject(emptyMap()), 20_000)
            todayUsage = OrbitProxyData.usage(context, 1)
            delay(60_000)
        }
    }

    val c = MaterialTheme.colorScheme
    val d = dashColors()
    // The start button and the cookie behind it move together.
    val lit by animateFloatAsState(
        if (enabled) 1f else 0f,
        tween(450, easing = if (enabled) EaseOutBack else EaseInCubic),
        label = "backdrop",
    )
    val canSwitch = enabled || (moduleReady && hasSource)
    val stateHint = when {
        !enabled && module == null -> stringResource(R.string.orbit_proxy_needs_module)
        !enabled && !moduleReady -> stringResource(R.string.orbit_proxy_module_off)
        !enabled && !hasSource -> stringResource(R.string.orbit_proxy_needs_source)
        !enabled -> stringResource(R.string.orbit_proxy_off_note)
        status.state == OrbitProxyManager.State.READY -> stringResource(R.string.orbit_proxy_on_note)
        status.state == OrbitProxyManager.State.FAILED -> stringResource(R.string.orbit_proxy_failed_state, status.message.orEmpty())
        else -> stringResource(R.string.orbit_proxy_starting)
    }
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val closes = LocalOrbitModalRoot.current
    val haptics = LocalHapticFeedback.current
    val clipboard = LocalClipboardManager.current
    val ruleStride = with(LocalDensity.current) { (RuleRowHeight + ItemGap).toPx() }
    val selectingRules = tab == ProxyTab.RULES && selectedRules.isNotEmpty()
    val searchingRules = tab == ProxyTab.RULES && ruleQuery != null
    val searchingNodes = tab == ProxyTab.NODES && nodeQuery != null
    // As FlClash: back first leaves picking, then searching; then from another tab it goes to the
    // dashboard, and only from the dashboard does it leave the page.
    // From another tab the page follows the back swipe (predictive back) and settles on the
    // dashboard, or back in place when the swipe is let go before the edge.
    // The tab last brought in by [tabEnter]; the dashboard a back swipe settles on grows back instead.
    var enteredTab by remember { mutableStateOf(tab) }
    PredictiveBackHandler(enabled = tab != ProxyTab.OVERVIEW && !selectingRules && !searchingRules && !searchingNodes) { events ->
        try {
            events.collect { event ->
                tabBackSide = if (event.swipeEdge == androidx.activity.BackEventCompat.EDGE_RIGHT) -1f else 1f
                tabBack.snapTo(event.progress)
            }
            enteredTab = ProxyTab.OVERVIEW
            tab = ProxyTab.OVERVIEW
            // The dashboard takes the page's place and grows back to its size.
            scope.launch { tabBack.animateTo(0f, tween(OrbitMotion.PUSH_MS, easing = OrbitMotion.Easing)) }
        } catch (e: CancellationException) {
            scope.launch { tabBack.animateTo(0f, tween(220, easing = OrbitMotion.Easing)) }
            throw e
        }
    }
    BackHandler(enabled = selectingRules || searchingRules || searchingNodes) {
        when {
            selectingRules -> selectedRules = emptySet()
            searchingRules -> ruleQuery = null
            else -> nodeQuery = null
        }
    }
    // A tab shown anew (from the dock, a card, the back button) fades and rises in; not on first opening.
    LaunchedEffect(tab) {
        if (tab == enteredTab) {
            // A back right after switching cuts the tab's entrance short: the dashboard shows whole.
            tabEnter.snapTo(1f)
            return@LaunchedEffect
        }
        enteredTab = tab
        tabEnter.snapTo(0f)
        tabEnter.animateTo(1f, tween(260, easing = OrbitMotion.Easing))
    }
    LaunchedEffect(tab) {
        selectedRules = emptySet()
        ruleQuery = null
        nodeQuery = null
    }
    fun openRule(index: Int) {
        formSession++
        editingRule = index
    }
    fun openAddLink() {
        formSession++
        editingUrl = true
    }
    // What the pushed pages need from this one.
    val members = remember(groups) { (groups.map { it.name } + groups.flatMap { it.all }).distinct() }
    val scopes = listOf("" to stringResource(R.string.orbit_proxy_rule_for_all)) + routeFeatures.map { it.first to stringResource(it.second) }
    val env = ProxyEnv(
        ready = ready,
        plan = plan,
        savePlan = { savePlan(it) },
        targets = targets,
        members = members,
        scopes = scopes,
        targetLabel = { targetLabel(it) },
        open = { open(it) },
        close = { stack = stack.dropLast(1) },
        toast = { toast(it) },
    )
    // The rules the list shows (all, or those the search finds), by their place in the plan.
    val ruleSearch = ruleQuery.orEmpty().trim()
    val shownRules = plan.rules.withIndex().filter { (_, rule) ->
        ruleSearch.isEmpty() || listOf(rule.type, rule.value, rule.target).any { it.contains(ruleSearch, ignoreCase = true) }
    }
    fun moveRule(from: Int, to: Int) {
        val rules = plan.rules.toMutableList()
        val picked = rules.indices.map { it in selectedRules }.toMutableList()
        rules.add(to, rules.removeAt(from))
        picked.add(to, picked.removeAt(from))
        selectedRules = picked.indices.filter { picked[it] }.toSet()
        savePlan(plan.copy(rules = rules))
    }

    SettingsDialogs(SettingsDialogStyle.ORBIT) {
        // FlClash's pushed pages (a profile's editor, the tools) slide in over the page and go back
        // with the predictive back gesture; the page under them stays as it was.
        OrbitPushHost(
            entries = stack,
            onPop = { stack = stack.dropLast(1) },
            base = {
        Box(Modifier.fillMaxSize().background(d.page)) {
            Column(
                Modifier.fillMaxSize().statusBarsPadding().graphicsLayer {
                    // A back from another tab follows the finger (shrinks a little, moves away
                    // from the edge swiped from), and a tab shown anew comes in.
                    val back = tabBack.value
                    val enter = tabEnter.value
                    val scale = 1f - 0.08f * back
                    scaleX = scale
                    scaleY = scale
                    translationX = size.width * 0.06f * back * tabBackSide
                    translationY = (1f - enter) * 20.dp.toPx()
                    // From a third, not from nothing: the page under never shows through blank.
                    alpha = (0.35f + 0.65f * enter) * (1f - 0.2f * back)
                },
            ) {
                // FlClash's app bar: the page's title and actions; a search field while searching;
                // the count and what to do with them while rules are picked.
                Row(
                    Modifier.fillMaxWidth().height(68.dp).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when {
                        selectingRules -> {
                            DashHeaderButton("x", stringResource(R.string.close), { selectedRules = emptySet() })
                            Text(stringResource(R.string.orbit_proxy_selected_count, selectedRules.size), style = DashText.style(22, FontWeight.Bold),
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 6.dp))
                            DashHeaderButton("trash-2", stringResource(R.string.orbit_proxy_rule_delete), { confirmDeleteRules = true })
                            DashHeaderButton("list-checks", stringResource(R.string.orbit_proxy_select_all), {
                                // As FlClash: all of those the list shows, not those a search hid.
                                val all = shownRules.map { it.index }.toSet()
                                selectedRules = if (selectedRules.containsAll(all)) emptySet() else all
                            })
                        }
                        searchingRules || searchingNodes -> {
                            val query = (if (searchingNodes) nodeQuery else ruleQuery).orEmpty()
                            fun setQuery(value: String?) { if (searchingNodes) nodeQuery = value else ruleQuery = value }
                            DashHeaderButton("arrow-left", stringResource(R.string.back), { setQuery(null) })
                            val focus = remember { FocusRequester() }
                            LaunchedEffect(Unit) { focus.requestFocus() }
                            BasicTextField(
                                value = query,
                                onValueChange = { setQuery(it.replace("\n", "")) },
                                singleLine = true,
                                textStyle = DashText.style(16, color = c.onSurface),
                                cursorBrush = SolidColor(c.primary),
                                modifier = Modifier.weight(1f).height(48.dp).focusRequester(focus),
                                decorationBox = { inner ->
                                    Row(
                                        Modifier.fillMaxSize().clip(CircleShape).background(d.card).padding(horizontal = 16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(orbitIcon("search"), null, Modifier.size(18.dp), tint = c.onSurfaceVariant)
                                        Spacer(Modifier.width(10.dp))
                                        Box(Modifier.weight(1f)) {
                                            if (query.isEmpty()) Text(stringResource(R.string.orbit_proxy_search), style = DashText.style(16, color = c.onSurfaceVariant))
                                            inner()
                                        }
                                    }
                                },
                            )
                        }
                        else -> {
                            OrbitCircleButton(
                                orbitIcon(if (closes) "x" else "chevron-left"),
                                stringResource(if (closes) R.string.close else R.string.back),
                                // A close button shuts the page; a back one goes to the dashboard first.
                                { if (!closes && tab != ProxyTab.OVERVIEW) tab = ProxyTab.OVERVIEW else onBack() },
                            )
                            Text(stringResource(tab.label), style = DashText.style(28, FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(start = 6.dp))
                            when (tab) {
                                ProxyTab.RULES -> {
                                    DashHeaderButton("search", stringResource(R.string.orbit_proxy_search), { ruleQuery = "" })
                                    DashHeaderButton("wand-sparkles", stringResource(R.string.orbit_proxy_rule_quick), { showPresets = true })
                                    DashHeaderButton("circle-plus", stringResource(R.string.orbit_proxy_rule_add), { openRule(-1) })
                                }
                                ProxyTab.PROFILE -> if (currentEntry?.url?.isNotEmpty() == true) {
                                    DashHeaderButton("refresh-cw", stringResource(R.string.orbit_proxy_profile_sync), { sync(currentId) }, enabled = currentId !in using)
                                }
                                ProxyTab.NODES -> if (ready && shownGroups.isNotEmpty()) {
                                    DashHeaderButton("search", stringResource(R.string.orbit_proxy_search), { nodeQuery = "" })
                                    DashHeaderButton("zap", stringResource(R.string.orbit_proxy_test_delay), {
                                        shownGroups.forEach { g -> testDelays(g.name, listed(g)) }
                                    })
                                    Box {
                                        DashHeaderButton("ellipsis-vertical", stringResource(R.string.orbit_proxy_more), { nodesMenu = true })
                                        OrbitDropdownMenu(expanded = nodesMenu, onDismissRequest = { nodesMenu = false }) {
                                            MenuRow("locate-fixed", stringResource(R.string.orbit_proxy_locate)) {
                                                nodesMenu = false
                                                locateCurrent()
                                            }
                                            NodeSort.entries.forEach { sort ->
                                                MenuRow(if (sort == nodeSort) "check" else "arrow-down-up", stringResource(R.string.orbit_proxy_sort_by, stringResource(sort.label))) {
                                                    nodesMenu = false
                                                    nodeSort = sort
                                                }
                                            }
                                            MenuRow("sliders-horizontal", stringResource(R.string.orbit_px_proxy_settings)) {
                                                nodesMenu = false
                                                open(ProxyScreen.ProxySettings)
                                            }
                                        }
                                    }
                                }
                                else -> Unit
                            }
                        }
                    }
                }
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    state = listStates.getValue(tab),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = navBottom + 104.dp),
                ) {
                    when (tab) {
                        ProxyTab.OVERVIEW -> {
                            card("status") {
                                DashSurface {
                                    Row(
                                        Modifier.fillMaxWidth().dashCookieBackdrop({ lit }, d.tone, c.primary.copy(alpha = 0.10f).compositeOver(d.card)),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f).padding(start = 20.dp, top = 18.dp, bottom = 18.dp)) {
                                            DashCardHeader("activity", stringResource(R.string.orbit_proxy_dash_status), leading = {
                                                // Starting, running, error: the chip changes with a crossfade.
                                                AnimatedContent(
                                                    targetState = if (enabled) status.state else null,
                                                    transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                                                    label = "statusChip",
                                                ) { state ->
                                                    when (state) {
                                                        null -> DashChip(stringResource(R.string.orbit_proxy_dash_stopped))
                                                        OrbitProxyManager.State.READY -> DashChip(stringResource(R.string.orbit_proxy_dash_running), DashTone.OK, dot = true)
                                                        OrbitProxyManager.State.FAILED -> DashChip(stringResource(R.string.orbit_proxy_dash_error), DashTone.ERROR, dot = true)
                                                        else -> DashChip(stringResource(R.string.orbit_proxy_dash_starting), DashTone.WARN, dot = true)
                                                    }
                                                }
                                            })
                                            Spacer(Modifier.height(12.dp))
                                            // The exit address (once running) and the state line before it swap with a crossfade.
                                            // Each side draws from its own snapshot, so the one fading out keeps what
                                            // it showed (stopping clears the address at once); only running and not
                                            // running crossfade, a new address or state just shows.
                                            AnimatedContent(
                                                targetState = StatusLine(ready, exitIp, exitChecking, enabled, status.state, stateHint),
                                                contentKey = { it.ready },
                                                transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(160)) },
                                                label = "statusLine",
                                            ) { line ->
                                            if (line.ready) {
                                                val ip = line.exitIp
                                                DashExitRow(
                                                    flag = flagEmoji(ip?.country),
                                                    badgeIcon = "globe",
                                                    headline = ip?.ip,
                                                    headlineIsAddress = true,
                                                    failedText = if (ip == null && !line.checking) stringResource(R.string.orbit_proxy_dash_exit_failed) else null,
                                                    checking = line.checking,
                                                    active = true,
                                                    refreshDescription = stringResource(R.string.orbit_proxy_exit_refresh),
                                                    onRefresh = { exitRefresh++ },
                                                ) {
                                                    when {
                                                        ip != null -> {
                                                            countryName(ip.country)?.let { DashChip(it) }
                                                            DashChip(stringResource(proxyModes.firstOrNull { it.first == plan.mode }?.second ?: R.string.orbit_proxy_mode_rule_short))
                                                        }
                                                        !line.checking -> Text(stringResource(R.string.orbit_proxy_dash_retry), style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        else -> DashSkeleton(48.dp, 24.dp)
                                                    }
                                                }
                                            } else {
                                                val failed = line.enabled && line.state == OrbitProxyManager.State.FAILED
                                                DashExitRow(
                                                    flag = null,
                                                    badgeIcon = if (failed) "triangle-alert" else "wifi-off",
                                                    headline = stringResource(when {
                                                        !line.enabled -> R.string.orbit_proxy_state_off
                                                        failed -> R.string.orbit_proxy_state_failed
                                                        else -> R.string.orbit_proxy_state_starting
                                                    }),
                                                    headlineIsAddress = false,
                                                    failedText = null,
                                                    checking = line.enabled && !failed,
                                                    active = false,
                                                    refreshDescription = "",
                                                    onRefresh = null,
                                                ) {
                                                    Text(line.hint, style = DashText.label(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                            }
                                            Spacer(Modifier.height(16.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                                                DashCell(stringResource(R.string.orbit_proxy_dash_run_time), if (ready && status.since > 0) runTime(clock - status.since) else "—")
                                                DashCell(
                                                    stringResource(R.string.orbit_proxy_current_node),
                                                    when {
                                                        !ready -> "—"
                                                        plan.mode == "direct" -> stringResource(R.string.orbit_proxy_target_direct)
                                                        else -> mainNode ?: mainGroup?.name ?: "—"
                                                    },
                                                    Modifier.weight(1f),
                                                )
                                            }
                                        }
                                        Box(Modifier.padding(start = 10.dp, end = 16.dp).width(88.dp), contentAlignment = Alignment.Center) {
                                            DashStartToggle(
                                                running = enabled,
                                                enabled = canSwitch,
                                                busy = enabled && status.state == OrbitProxyManager.State.STARTING,
                                                failed = enabled && status.state == OrbitProxyManager.State.FAILED,
                                                description = stringResource(R.string.orbit_proxy_switch),
                                                onClick = { confirmSwitch = true },
                                            )
                                        }
                                    }
                                }
                            }
                            val needsModule = !moduleReady
                            val needsSource = moduleReady && !hasSource
                            val unreadable = enabled && status.selectionUnreadable
                            val warnings = status.warnings.takeIf { enabled }.orEmpty()
                            val failure = enabled && status.state == OrbitProxyManager.State.FAILED
                            val badGroups = ready && groupsError != null
                            if (needsModule || needsSource || unreadable || warnings.isNotEmpty() || failure || badGroups) {
                                card("attention") {
                                    DashCard {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (failure) {
                                                Text(stateHint, style = DashText.style(13, color = c.error))
                                            }
                                            if (needsModule) {
                                                DashNavRow("blocks", stringResource(R.string.orbit_modules_title),
                                                    stringResource(if (module == null) R.string.orbit_proxy_install_module else R.string.orbit_proxy_module_off), onOpenModules)
                                            }
                                            if (needsSource) {
                                                DashNavRow("rss", stringResource(R.string.orbit_proxy_go_subscription), stringResource(R.string.orbit_proxy_needs_source), { tab = ProxyTab.PROFILE })
                                            }
                                            if (unreadable) {
                                                DashNavRow("rotate-ccw", stringResource(R.string.orbit_proxy_clear_selection), stringResource(R.string.orbit_proxy_clear_selection_note), {
                                                    if (!OrbitProxyManager.clearSelection()) {
                                                        android.widget.Toast.makeText(context, R.string.orbit_proxy_msg_save_failed, android.widget.Toast.LENGTH_LONG).show()
                                                    }
                                                })
                                            }
                                            if (badGroups) {
                                                DashNavRow("triangle-alert", stringResource(R.string.orbit_proxy_groups_failed), groupsError, { scope.launch { loadGroups() } })
                                            }
                                            if (warnings.isNotEmpty()) {
                                                Text(warnings.joinToString("\n"), style = DashText.label())
                                            }
                                        }
                                    }
                                }
                            }
                            // FlClash's editable dashboard: the cards picked, in the order picked.
                            cardOrder.forEach { key -> when (key) {
                            "speed" -> card("speed") {
                                DashCard {
                                    DashCardHeader("gauge", stringResource(R.string.orbit_proxy_dash_speed))
                                    Spacer(Modifier.height(12.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        DashSpeedTile(
                                            "arrow-up", stringResource(R.string.orbit_proxy_upload), c.onSurfaceVariant, d.series2,
                                            speed?.up ?: 0L, stringResource(R.string.orbit_proxy_dash_total, trafficText(speed?.totalUp ?: 0L)),
                                            history.map { it.up }, Modifier.weight(1f),
                                        )
                                        DashSpeedTile(
                                            "arrow-down", stringResource(R.string.orbit_proxy_download_speed), c.primary, c.primary,
                                            speed?.down ?: 0L, stringResource(R.string.orbit_proxy_dash_total, trafficText(speed?.totalDown ?: 0L)),
                                            history.map { it.down }, Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                            "mode" -> card("mode") {
                                DashCard {
                                    DashCardHeader("split", stringResource(R.string.orbit_proxy_dash_outbound))
                                    Spacer(Modifier.height(12.dp))
                                    DashConnectedButtons(
                                        proxyModes.map { (mode, label, icon) -> Triple(mode, icon, stringResource(label)) },
                                        plan.mode,
                                    ) { mode -> if (mode != plan.mode) savePlan(plan.copy(mode = mode)) }
                                }
                            }
                            "profile" -> card("profile") {
                                ProfileCard(
                                    url = url, label = label, hasSource = hasSource, updatedAt = updatedAt, subInfo = subInfo, busy = busy,
                                    syncing = currentId in using,
                                    groupCount = if (ready) shownGroups.count { it.name != "GLOBAL" } else null,
                                    nodeCount = if (ready) nodeCount else null,
                                    ruleCount = plan.rules.size,
                                    onSync = { sync(currentId) },
                                    onClick = { tab = ProxyTab.PROFILE },
                                )
                            }
                            "groups" -> card("groups") {
                                val list = shownGroups.filter { it.name != "GLOBAL" }
                                val timeouts = list.count { g -> resolve(g)?.let { delays[it] }?.let { it <= 0 } == true }
                                DashCard(onClick = if (ready && list.isNotEmpty()) ({ tab = ProxyTab.NODES }) else null) {
                                    DashCardHeader(
                                        "layers", stringResource(R.string.orbit_proxy_dash_groups),
                                        chevron = ready && list.isNotEmpty(),
                                        leading = { if (timeouts > 0) DashChip(stringResource(R.string.orbit_proxy_dash_timeouts, timeouts), DashTone.WARN) },
                                    )
                                    Spacer(Modifier.height(12.dp))
                                    if (!ready || list.isEmpty()) {
                                        DashEmpty(
                                            "layers",
                                            stringResource(if (ready) R.string.orbit_proxy_dash_groups_none else R.string.orbit_proxy_dash_core_off),
                                            if (ready) null else stringResource(R.string.orbit_proxy_dash_groups_after),
                                        )
                                    } else {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            DashFigure("${list.size}", stringResource(R.string.orbit_proxy_dash_groups_unit), 34, 15, Modifier.weight(1f))
                                            DashIconStack(list.map { it.name })
                                        }
                                    }
                                }
                            }
                            "connections" -> card("connections") {
                                DashCard(onClick = { open(ProxyScreen.Connections) }) {
                                    DashCardHeader("activity", stringResource(R.string.orbit_px_card_connections), chevron = true)
                                    Spacer(Modifier.height(12.dp))
                                    if (!ready) {
                                        DashEmpty("activity", stringResource(R.string.orbit_proxy_dash_core_off), null)
                                    } else {
                                        DashFigure(connCount?.toString() ?: "—", stringResource(R.string.orbit_px_conn_unit), 34, 15)
                                    }
                                }
                            }
                            "usage" -> card("usage") {
                                DashCard(onClick = { open(ProxyScreen.Usage) }) {
                                    DashCardHeader("chart-column", stringResource(R.string.orbit_px_card_usage), chevron = true)
                                    Spacer(Modifier.height(12.dp))
                                    val today = todayUsage
                                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                                        DashCell(stringResource(R.string.orbit_proxy_upload), trafficText(today?.up ?: 0L))
                                        DashCell(stringResource(R.string.orbit_proxy_download_speed), trafficText(today?.down ?: 0L))
                                    }
                                }
                            }
                            } }
                        }

                        ProxyTab.NODES -> {
                            if (!ready) {
                                card("nodes_off") {
                                    DashCard { DashEmpty("globe", stringResource(R.string.orbit_proxy_dash_core_off), stringResource(R.string.orbit_proxy_nodes_off)) }
                                }
                            } else {
                                groupsError?.let { error ->
                                    card("groups_failed") {
                                        DashCard { DashNavRow("triangle-alert", stringResource(R.string.orbit_proxy_groups_failed), error, { scope.launch { loadGroups() } }) }
                                    }
                                }
                                if (shownGroups.isEmpty() && groupsError == null) {
                                    card("groups_none") { DashCard { DashEmpty("layers", stringResource(R.string.orbit_proxy_dash_groups_none), null) } }
                                }
                                val listedGroups = shownGroups.map { it to listed(it) }.filter { (_, nodes) -> !nodeSearch || nodes.isNotEmpty() }
                                if (nodeSearch && listedGroups.isEmpty()) {
                                    card("nodes_none_found") { DashCard { DashEmpty("search", stringResource(R.string.orbit_proxy_nodes_none_found), null) } }
                                }
                                listedGroups.forEach { (group, nodes) ->
                                    val expanded = nodesExpanded(group)
                                    item("head_${group.name}") {
                                        Box(Modifier.animateItem().padding(bottom = if (expanded) 0.dp else CardGap)) {
                                            DashGroupHeader(
                                                name = group.name,
                                                picked = group.now?.let { now -> resolve(group)?.takeIf { it != now }?.let { "$now · $it" } ?: now },
                                                typeText = group.type,
                                                expanded = expanded,
                                                testing = group.name in testing,
                                                testDescription = stringResource(R.string.orbit_proxy_test_delay),
                                                onToggle = {
                                                    if (expanded) { folded = folded + group.name; unfolded = unfolded - group.name }
                                                    else { unfolded = unfolded + group.name; folded = folded - group.name }
                                                },
                                                onTest = { testDelays(group.name, nodes) },
                                            )
                                        }
                                    }
                                    if (expanded) {
                                        val rows = nodes.chunked(columns)
                                        rows.forEachIndexed { index, row ->
                                            item("nodes_${group.name}_$index") {
                                                val last = index == rows.lastIndex
                                                // A group unfolding shows its rows fading in, the groups below sliding down.
                                                Box(Modifier.animateItem().padding(bottom = if (last) CardGap else 0.dp)) {
                                                    DashGroupPiece(last) {
                                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                            row.forEach { node ->
                                                                // Each card is its node's: after a search or sort none shows another's delay or check.
                                                                androidx.compose.runtime.key(node) {
                                                                DashProxyCard(
                                                                    name = node,
                                                                    selected = group.now == node,
                                                                    delay = delays[node],
                                                                    testing = group.name in testing || node in testing,
                                                                    failedText = stringResource(R.string.orbit_proxy_delay_failed),
                                                                    testDescription = stringResource(R.string.orbit_proxy_test_delay),
                                                                    onClick = if (group.selectable) ({ pick(group, node) }) else null,
                                                                    onTest = { testDelays(node, listOf(node)) },
                                                                    modifier = Modifier.weight(1f),
                                                                    compact = compactCards,
                                                                )
                                                                }
                                                            }
                                                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (rows.isEmpty()) {
                                            item("nodes_${group.name}_empty") {
                                                Box(Modifier.animateItem().padding(bottom = CardGap)) { DashGroupPiece(true) { Spacer(Modifier.height(1.dp)) } }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        ProxyTab.PROFILE -> {
                            if (entries.isEmpty()) {
                                item("profiles_none") {
                                    DashNullStatus("file-text", stringResource(R.string.orbit_proxy_profiles_none)) {
                                        Box {
                                            DashPill(stringResource(R.string.orbit_proxy_dash_add_profile), { emptyAddMenu = true }, primary = true, enabled = !busy)
                                            AddProfileMenu(
                                                emptyAddMenu, { emptyAddMenu = false },
                                                onLink = { openAddLink() },
                                                onFile = { filePicker.launch(arrayOf("*/*")) },
                                                onPaste = { pasteText = ""; open(ProxyScreen.Paste) },
                                                onQr = { qrPicker.launch("image/*") },
                                            )
                                        }
                                    }
                                }
                            } else {
                                // As FlClash: tap one to use it, hold it for what else it can do.
                                profilesList(entries, currentId, using, onUse = { useProfile(it.id) }, onMenu = { menuFor = it })
                            }
                            item("subscription_hint") {
                                Text(stringResource(R.string.orbit_proxy_subscription_hint), style = DashText.label(),
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp))
                            }
                        }

                        ProxyTab.TOOLS -> proxyToolsList(env)

                        ProxyTab.RULES -> {
                            val query = ruleSearch
                            val shown = shownRules
                            // Hidden only while searching, so picking rules does not shift the list.
                            if (ruleQuery == null) {
                                item("routing_title") { DashSection(stringResource(R.string.orbit_proxy_dash_routing)) }
                                item("lan") {
                                    DashSwitchItem(ItemPos.FIRST, stringResource(R.string.orbit_proxy_lan), stringResource(R.string.orbit_proxy_lan_note), plan.lanDirect) {
                                        savePlan(plan.copy(lanDirect = it))
                                    }
                                }
                                routeFeatures.forEachIndexed { i, (feature, label, _) ->
                                    item("route_$feature") {
                                        DashOptionItem(
                                            if (i == routeFeatures.lastIndex) ItemPos.LAST else ItemPos.MIDDLE,
                                            stringResource(label), targetLabel(plan.featureRoutes[feature].orEmpty()), { pickingRoute = feature },
                                            modifier = Modifier.padding(top = ItemGap),
                                        )
                                    }
                                }
                                item("routing_note") {
                                    Text(stringResource(R.string.orbit_proxy_feature_note), style = DashText.label(),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp))
                                }
                            }
                            item("rules_title") { DashSection(stringResource(R.string.orbit_proxy_rules_added), Modifier.padding(top = 12.dp)) }
                            if (shown.isEmpty()) {
                                item("rules_none") { DashNullStatus("list-tree", stringResource(R.string.orbit_proxy_rules_none)) }
                            }
                            val reorder = query.isEmpty() && ruleQuery == null
                            val dragTo = if (dragFrom !in plan.rules.indices) -1 else (dragFrom + (dragOffset / ruleStride).roundToInt()).coerceIn(0, plan.rules.lastIndex)
                            shown.forEachIndexed { at, (index, rule) ->
                                item("rule_$index") {
                                    val interaction = remember { MutableInteractionSource() }
                                    val dragged = dragFrom == index
                                    val target = when {
                                        dragFrom < 0 || dragged -> 0f
                                        index in (dragFrom + 1)..dragTo -> -ruleStride
                                        index in dragTo until dragFrom -> ruleStride
                                        else -> 0f
                                    }
                                    val shift by animateFloatAsState(target, if (dragFrom < 0) snap() else tween(180), label = "ruleShift")
                                    val pos = ItemPos.of(at, shown.size)
                                    val scope0 = routeFeatures.firstOrNull { it.first == rule.feature }?.second
                                    Box(
                                        Modifier.padding(top = if (at == 0) 0.dp else ItemGap)
                                            .zIndex(if (dragged) 1f else 0f)
                                            .graphicsLayer {
                                                translationY = if (dragged) dragOffset else shift
                                                if (dragged) {
                                                    shadowElevation = 12.dp.toPx()
                                                    shape = pos.shape
                                                    clip = true
                                                }
                                            },
                                    ) {
                                        DashRuleItem(
                                            pos, rule, targetLabel(rule.target), scope0?.let { stringResource(it) },
                                            selecting = selectedRules.isNotEmpty(), selected = index in selectedRules,
                                            modifier = Modifier.clip(pos.shape).tapHoldDrag(
                                                key = index,
                                                interaction = interaction,
                                                dragEnabled = reorder,
                                                onTap = {
                                                    if (selectedRules.isNotEmpty()) selectedRules = selectedRules.toggle(index)
                                                    else openRule(index)
                                                },
                                                onHoldStart = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                                                onHold = { selectedRules = selectedRules.toggle(index) },
                                                onDragStart = { dragFrom = index; dragOffset = 0f },
                                                onDrag = { dragOffset += it },
                                                onDragEnd = {
                                                    val from = dragFrom
                                                    dragFrom = -1
                                                    val moved = dragOffset
                                                    dragOffset = 0f
                                                    if (from in plan.rules.indices) {
                                                        val to = (from + (moved / ruleStride).roundToInt()).coerceIn(0, plan.rules.lastIndex)
                                                        if (to != from) moveRule(from, to)
                                                    }
                                                },
                                                onDragCancel = { dragFrom = -1; dragOffset = 0f },
                                            ),
                                        )
                                    }
                                }
                            }
                            if (reorder && selectedRules.isEmpty()) {
                                item("rules_note") {
                                    Text(stringResource(R.string.orbit_proxy_note), style = DashText.label(),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp))
                                }
                            }
                        }
                    }
                }
            }
            if (tab == ProxyTab.PROFILE && !busy) {
                Box(Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = navBottom + 96.dp)) {
                    DashFab("plus", stringResource(R.string.orbit_proxy_dash_add_profile), { addMenu = true })
                    AddProfileMenu(
                        addMenu, { addMenu = false },
                        onLink = { openAddLink() },
                        onFile = { filePicker.launch(arrayOf("*/*")) },
                        onPaste = { pasteText = ""; open(ProxyScreen.Paste) },
                        onQr = { qrPicker.launch("image/*") },
                    )
                }
            }
            DashDock(
                ProxyTab.entries.map { it.icon to stringResource(it.label) },
                tab.ordinal,
                { tab = ProxyTab.entries[it] },
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            )
            // FlClash's form sheets, over the whole page.
            AnimatedVisibility(
                editingRule != null,
                enter = slideInVertically { it / 3 } + fadeIn(),
                exit = slideOutVertically { it / 3 } + fadeOut(),
            ) {
                // The rule and opening shown; kept while the form slides away, so it stays the same form.
                var shownForm by remember { mutableStateOf((editingRule ?: -1) to formSession) }
                editingRule?.let { if (shownForm != (it to formSession)) shownForm = it to formSession }
                val (index, session) = shownForm
                androidx.compose.runtime.key(session) {
                    DashRuleForm(
                        initial = plan.rules.getOrNull(index),
                        targets = targets,
                        targetLabel = { targetLabel(it) },
                        scopes = listOf("" to stringResource(R.string.orbit_proxy_rule_for_all)) +
                            routeFeatures.map { it.first to stringResource(it.second) },
                        onClose = { if (formSession == session) editingRule = null },
                        onSave = save@{ rule ->
                            // A form already closed, or replaced by a newer one, saves nothing.
                            if (editingRule == null || formSession != session) return@save
                            editingRule = null
                            val rules = plan.rules
                            savePlan(plan.copy(rules = if (index in rules.indices) rules.toMutableList().also { it[index] = rule } else rules + rule))
                        },
                    )
                }
            }
            AnimatedVisibility(
                editingUrl,
                enter = slideInVertically { it / 3 } + fadeIn(),
                exit = slideOutVertically { it / 3 } + fadeOut(),
            ) {
                var session by remember { mutableIntStateOf(formSession) }
                if (editingUrl && session != formSession) session = formSession
                androidx.compose.runtime.key(session) {
                    val opened = session
                    DashUrlForm(
                        stringResource(R.string.orbit_proxy_dash_add_profile),
                        "",
                        // A new one is named by its subscription (its file name, else its host).
                        initialName = null,
                        namePlaceholder = "",
                        onClose = { if (formSession == opened) editingUrl = false },
                        onSave = save@{ address, name ->
                            if (!editingUrl || formSession != opened) return@save
                            editingUrl = false
                            addLink(address, name.orEmpty())
                        },
                    )
                }
            }
        }
            },
        ) { page ->
            // Each pushed page is its own: another profile's editor at the same place starts afresh.
            androidx.compose.runtime.key(page) {
            // This page opens and closes only while it is on top: once backed out of, a late
            // save closes nothing under it.
            val env = env.withNav(
                open = { if (stack.lastOrNull() === page) open(it) },
                close = { if (stack.lastOrNull() === page) stack = stack.dropLast(1) },
            )
            when (val top = page.screen) {
                is ProxyScreen.ProfileEdit -> ProfileEditScreen(env, top.id, currentId, onExport = { exportProfile(it) }, onDeleted = { env.close() })
                is ProxyScreen.RawEditor -> RawEditorScreen(env, top.id)
                ProxyScreen.Preview -> PreviewScreen(env)
                is ProxyScreen.ProfileRules -> ProfileRulesScreen(env, top.id)
                is ProxyScreen.CustomNodes -> CustomNodesScreen(env, top.id)
                is ProxyScreen.CustomGroups -> CustomGroupsScreen(env, top.id)
                is ProxyScreen.Script -> ScriptScreen(env, top.id)
                ProxyScreen.Paste -> PasteScreen(env, pasteText)
                ProxyScreen.Connections -> ConnectionsScreen(env)
                ProxyScreen.Logs -> LogsScreen(env)
                ProxyScreen.Dns -> DnsScreen(env)
                ProxyScreen.Resources -> ResourcesScreen(env)
                ProxyScreen.Backup -> BackupScreen(env)
                ProxyScreen.Wifi -> WifiScreen(env)
                ProxyScreen.Usage -> UsageScreen(env)
                ProxyScreen.Providers -> ProvidersScreen(env)
                ProxyScreen.RuleSets -> RuleSetsScreen(env)
                ProxyScreen.Mitm -> MitmScreen(env)
                ProxyScreen.ProxySettings -> ProxySettingsScreen(env) { uiTick++ }
                ProxyScreen.DashboardEdit -> DashboardEditScreen(env) { uiTick++ }
            }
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
                        val activity = context.proxyActivity()
                        if (OrbitProxyManager.restoring) {
                            android.widget.Toast.makeText(context, R.string.orbit_proxy_msg_restoring_wait, android.widget.Toast.LENGTH_LONG).show()
                        } else if (activity != null && !OrbitProxyManager.setEnabledAndRestart(activity, !enabled)) {
                            android.widget.Toast.makeText(context, R.string.orbit_proxy_msg_save_failed, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }) { Text(stringResource(R.string.orbit_proxy_restart)) }
                },
                dismissButton = {
                    OrbitDialogAction(secondary = true, onClick = { confirmSwitch = false }) { Text(stringResource(android.R.string.cancel)) }
                },
            )
        }
        pickingRoute?.let { feature ->
            DashSelectionSheet(
                stringResource(routeFeatures.first { it.first == feature }.second),
                listOf("") + targets,
                plan.featureRoutes[feature].orEmpty(),
                { targetLabel(it) },
                onDismiss = { pickingRoute = null },
                onPick = { target ->
                    pickingRoute = null
                    savePlan(plan.copy(featureRoutes = if (target.isEmpty()) plan.featureRoutes - feature else plan.featureRoutes + (feature to target)))
                },
            )
        }
        if (showPresets) {
            DashPresetSheet(onDismiss = { showPresets = false }) { rules ->
                showPresets = false
                val added = rules.filter { it !in plan.rules }
                if (added.isNotEmpty()) savePlan(plan.copy(rules = plan.rules + added))
            }
        }
        if (confirmDeleteRules) {
            OrbitDialog(
                onDismissRequest = { confirmDeleteRules = false },
                title = stringResource(R.string.orbit_proxy_rule_delete),
                text = { Text(stringResource(R.string.orbit_proxy_rule_delete_selected)) },
                confirmButton = {
                    OrbitDialogAction(destructive = true, onClick = {
                        confirmDeleteRules = false
                        // As FlClash: only the picked rules the list shows.
                        val gone = shownRules.map { it.index }.filter { it in selectedRules }.toSet()
                        selectedRules = emptySet()
                        savePlan(plan.copy(rules = plan.rules.filterIndexed { i, _ -> i !in gone }))
                    }) { Text(stringResource(R.string.orbit_proxy_rule_delete)) }
                },
                dismissButton = {
                    OrbitDialogAction(secondary = true, onClick = { confirmDeleteRules = false }) { Text(stringResource(android.R.string.cancel)) }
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
        // What a held profile can do (FlClash's profile menu).
        menuFor?.let { entry ->
            OrbitDialog(
                onDismissRequest = { menuFor = null },
                title = profileTitle(entry),
                text = {
                    Column {
                        fun act(action: () -> Unit): () -> Unit = { menuFor = null; action() }
                        if (entry.id != currentId || settings.restorePending) MenuRow("circle-check", stringResource(R.string.orbit_px_use), act { useProfile(entry.id) })
                        MenuRow("pencil", stringResource(R.string.orbit_proxy_profile_edit), act { open(ProxyScreen.ProfileEdit(entry.id)) })
                        if (entry.url.isNotEmpty()) {
                            MenuRow("refresh-cw", stringResource(R.string.orbit_proxy_profile_sync), act { sync(entry.id) })
                            MenuRow("copy", stringResource(R.string.orbit_proxy_profile_copy_link), act {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(entry.url))
                                toast(resources.getString(R.string.orbit_proxy_copied))
                            })
                        }
                        MenuRow("download", stringResource(R.string.orbit_px_export_file), act { exportProfile(entry) })
                    }
                },
                confirmButton = { OrbitDialogAction(secondary = true, onClick = { menuFor = null }) { Text(stringResource(android.R.string.cancel)) } },
            )
        }
    }
}

/** The name of what the proxy uses, as the profile cards title it: FlClash's label, else the host. */
@Composable
private fun profileName(url: String, label: String, hasSource: Boolean): String = when {
    label.isNotBlank() && hasSource -> label
    url.isNotEmpty() -> subscriptionHost(url)
    hasSource -> stringResource(R.string.orbit_proxy_dash_local_profile)
    else -> stringResource(R.string.orbit_proxy_dash_add_profile)
}

@Composable
private fun updatedText(updatedAt: Long): String? = updatedAt.takeIf { it > 0 }?.let {
    stringResource(R.string.orbit_proxy_dash_updated,
        DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString())
}

/** FlClash's `_UsageMeter`: the share used big, the bytes at the end, the wavy bar under. */
@Composable
private fun UsageMeter(info: SubInfo) {
    val c = MaterialTheme.colorScheme
    val d = dashColors()
    val share = (info.used.toDouble() / info.total).toFloat().coerceIn(0f, 1f)
    Column {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DashFigure("${(share * 100).toInt()}%", stringResource(R.string.orbit_proxy_dash_used), 20, 13)
            Text(
                "${trafficText(info.used)} / ${trafficText(info.total)}",
                style = DashText.style(13, color = c.onSurfaceVariant, tabular = true),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.weight(1f).padding(bottom = 2.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        DashWavyProgress(share, if (share >= 0.9f) d.warn else c.primary, d.tone2)
    }
}

/** FlClash's dashboard `ProfilesCard`. */
@Composable
private fun ProfileCard(
    url: String,
    label: String,
    hasSource: Boolean,
    updatedAt: Long,
    subInfo: SubInfo?,
    busy: Boolean,
    syncing: Boolean,
    groupCount: Int?,
    nodeCount: Int?,
    ruleCount: Int,
    onSync: () -> Unit,
    onClick: () -> Unit,
) {
    val d = dashColors()
    DashCard(onClick = onClick) {
        DashCardHeader("file-text", stringResource(R.string.orbit_proxy_dash_profile), chevron = true, trailing = {
            if (url.isNotEmpty()) DashIconButton("refresh-cw", stringResource(R.string.orbit_proxy_update_now), onSync, busy = busy || syncing)
        })
        Spacer(Modifier.height(12.dp))
        Text(profileName(url, label, hasSource), style = DashText.style(17, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (hasSource) {
            val info = subInfo?.takeIf { url.isNotEmpty() }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(updatedText(updatedAt).orEmpty(), style = DashText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (info != null && info.expire > 0) {
                    val left = daysLeft(info.expire)
                    Text(stringResource(R.string.orbit_proxy_dash_days_left, left), style = DashText.label(if (left <= 7) d.warn else MaterialTheme.colorScheme.onSurfaceVariant), maxLines = 1)
                } else {
                    Text(stringResource(if (url.isNotEmpty()) R.string.orbit_proxy_dash_remote else R.string.orbit_proxy_dash_local), style = DashText.label(), maxLines = 1)
                }
            }
            Spacer(Modifier.height(14.dp))
            if (info != null && info.total > 0) {
                UsageMeter(info)
            } else {
                // FlClash's `_ConfigStats`: groups, proxies, rules.
                Row(Modifier.fillMaxWidth()) {
                    listOf(
                        groupCount to R.string.orbit_proxy_dash_groups,
                        nodeCount to R.string.orbit_proxy_dash_proxies,
                        ruleCount to R.string.orbit_proxy_dash_my_rules,
                    ).forEachIndexed { index, (value, label) ->
                        Column(
                            Modifier.weight(1f),
                            horizontalAlignment = when (index) {
                                0 -> Alignment.Start
                                1 -> Alignment.CenterHorizontally
                                else -> Alignment.End
                            },
                        ) {
                            Text(value?.toString() ?: "—", style = DashText.figure(20, tight = false), maxLines = 1)
                            Text(stringResource(label), style = DashText.label(), maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** Adds the item when it is not there, takes it out when it is. */
private fun <T> Set<T>.toggle(item: T): Set<T> = if (item in this) this - item else this + item

/** FlClash's add-profile choices: a link, a file, pasted links, a QR code. */
@Composable
private fun AddProfileMenu(expanded: Boolean, onDismiss: () -> Unit, onLink: () -> Unit, onFile: () -> Unit, onPaste: () -> Unit, onQr: () -> Unit) {
    OrbitDropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        MenuRow("link", stringResource(R.string.orbit_proxy_add_link)) { onDismiss(); onLink() }
        MenuRow("file-text", stringResource(R.string.orbit_proxy_add_file)) { onDismiss(); onFile() }
        MenuRow("clipboard-paste", stringResource(R.string.orbit_px_add_paste)) { onDismiss(); onPaste() }
        MenuRow("qr-code", stringResource(R.string.orbit_px_add_qr)) { onDismiss(); onQr() }
    }
}

@Composable
private fun MenuRow(icon: String, label: String, onClick: () -> Unit) {
    androidx.compose.material3.DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(orbitIcon(icon), null, Modifier.size(18.dp)) },
        onClick = onClick,
    )
}
