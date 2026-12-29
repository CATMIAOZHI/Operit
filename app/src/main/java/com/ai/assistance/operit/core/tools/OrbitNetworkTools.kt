package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitApprovalActions
import com.ai.assistance.operit.features.orbit.OrbitApprovals
import com.ai.assistance.operit.features.orbit.OrbitChatCards
import com.ai.assistance.operit.features.orbit.OrbitMemoryScope
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.features.orbit.proxy.OrbitProfileEntry
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyLibrary
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyPlan
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyProfile
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyRule
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxySettings
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject

/**
 * Orbit looks at and sets up the app's network proxy (the proxy module's page), the way it sets
 * up models: reading is free; switching a profile, a node or the mode, updating a subscription,
 * and adding or removing a rule or a route each wait for the user's approval on a card, and the
 * app makes the change. Turning the proxy on or off, adding a subscription (its link is a secret)
 * and the rest stay on the page, which a card opens.
 */
internal object OrbitNetworkTools {
    const val NAME = "orbit_proxy"
    /** The approval action this tool's cards carry ([OrbitApprovalActions.run]). */
    const val ACTION = "proxy_change"
    private const val MAX_MEMBERS = 80
    private const val MAX_TESTS = 40
    private const val TESTS_AT_ONCE = 6
    /** A rule's value at most this long, so the card always shows all of it. */
    private const val MAX_VALUE = 200

    private val modes = listOf("rule", "global", "direct")
    /** The parts of Orbit a route can be set for, as the page's "routes": the name Orbit passes and the proxy's. */
    private val routeFeatures = linkedMapOf(
        "model" to OrbitNet.Feature.MODEL.user,
        "tool" to OrbitNet.Feature.TOOL.user,
        "terminal" to OrbitNet.Feature.TERMINAL.user,
        "other" to OrbitNet.BROWSER,
    )
    private val changes = listOf("use_profile", "update_profile", "select_node", "mode", "add_rule", "remove_rule", "route", "lan_direct")
    /** The changes that edit the saved plan; their cards carry its fingerprint. */
    private val planChanges = setOf("mode", "add_rule", "remove_rule", "route", "lan_direct")

    val prompt = ToolPrompt(
        name = NAME,
        description = "Look at the app's network proxy (whether it runs, profiles, nodes and their delay, rules, connections, logs) " +
            "and ask the user to change it: switch profile or node, update a subscription, change the outbound mode, add or remove a rule or route. " +
            "查看网络代理（运行状态、配置、节点和延迟、规则、连接、日志），申请切换配置或节点、更新订阅、改出站模式、加删规则或分流（都要用户批准）。",
        parametersStructured = listOf(
            ToolParameterSchema("action", description = "status / profiles / nodes / test / rules / connections / logs / request_change / open_page", required = true),
            ToolParameterSchema("change", description = "request_change: ${changes.joinToString(" / ")}", required = false),
            ToolParameterSchema("profile", description = "use_profile, update_profile: a profile's select from profiles", required = false),
            ToolParameterSchema("group", description = "nodes: optional group; test: a group to test all its nodes; select_node: the group", required = false),
            ToolParameterSchema("node", description = "test: one node; select_node: the node to pick in group", required = false),
            ToolParameterSchema("query", description = "nodes, connections, logs: optional word to filter by", required = false),
            ToolParameterSchema("mode", description = "change=mode: rule, global or direct", required = false),
            ToolParameterSchema("rule_type", description = "add_rule: ${OrbitProxyProfile.ruleTypes.joinToString()}", required = false),
            ToolParameterSchema("value", description = "add_rule: what it matches, e.g. example.com for DOMAIN-SUFFIX, 1.2.3.0/24 for IP-CIDR; lan_direct: true or false", required = false),
            ToolParameterSchema("target", description = "add_rule, route: a group from nodes (not a single node), or DIRECT / REJECT / REJECT-DROP; route also takes default (no fixed route)", required = false),
            ToolParameterSchema("feature", description = "route (required), add_rule (optional, all when left out): model, tool, terminal or other", required = false),
            ToolParameterSchema("rule", description = "remove_rule: the rule's number from rules", required = false),
            ToolParameterSchema("level", description = "logs: all (default), info, warning or error", required = false),
            ToolParameterSchema("limit", description = "connections, logs: how many, newest first (default 30, at most 100)", required = false),
            ToolParameterSchema("reason", description = "request_change: one sentence telling the user why", required = false),
        ),
        details = """
  - status: whether the proxy is on and running, why not, the profile in use, the outbound mode, the node most of Orbit goes through, and each part's route. When Orbit cannot reach something, look here first, then logs and connections.
  - profiles lists the saved profiles (never their links). Pass a profile's select as profile; it is its name, or name#1, name#2 … when names repeat.
  - nodes lists the groups, the node each uses now, and their nodes. test measures delay in ms (one node, or up to $MAX_TESTS nodes of a group); timeout means it did not answer. Only while the proxy runs.
  - rules lists the added rules (numbered), rule sets and routes; route sends one part of Orbit (model = model calls, with what else runs on a Codex or Grok login: codex_search, codex_draw, grok_search, grok_draw, grok_video; tool = the other tools, terminal = the terminal, other = the browser and the rest: pictures, downloads, app updates, voice, mail) to one group, DIRECT or REJECT when no added rule or rule set matched first.
  - connections shows what goes out now: host, the rule it matched and the node chain. logs shows the proxy's recent log lines.
  - request_change puts one approval card in the chat for one change; end the turn with one short line. After approval the app makes it and sends you a hidden note. A change the proxy cannot run (it does not come up with it) is undone at once, so the network keeps working; the note says why. A card applies only to the settings it was made for: if they changed before approval, nothing is done and you are told to look again.
    use_profile switches the profile (a new one that fails falls back to the old). update_profile downloads a subscription again. select_node picks a node in a group. mode: rule (by rules), global (everything through the proxy) or direct (nothing through it). add_rule / remove_rule add or remove one of the user's rules. route sets or clears (target=default) one part's route. lan_direct=true lets local network addresses skip the proxy.
  - open_page puts a card that opens the proxy page. Use it for what you cannot do: turning the proxy on or off (Orbit restarts), adding a subscription or file (its link is a secret: never ask for it in chat), editing a profile, DNS, backups, HTTPS decryption, or installing the proxy module.
  - DIRECT sends traffic without the proxy and REJECT blocks it; say so in reason when a change uses them. Do not change things the user did not ask for.
  - 代理开关、添加订阅（链接是秘密，别在聊天里要）、DNS、备份等用 open_page 让用户自己在代理页面操作。
""",
    )

    fun execute(context: Context, tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext {
        try {
            val caller = ToolExecutionManager.currentToolRuntimeContext()?.callerChatId
            val orbit = checkNotNull(OrbitMemoryScope.owner(context, caller)) { "This is not an Orbit chat" }
            val args = tool.parameters.associate { it.name to it.value }
            fun arg(name: String) = args[name]?.trim().orEmpty()
            suspend fun inChat() = check(OrbitPreferences.getInstance(context).current().orbitForChat(caller) != null) {
                "Approval cards only work in a chat with the user; ask the user in chat"
            }
            OrbitProxyLibrary.bind(context)
            val settings = OrbitProxySettings.get(context)
            val result: JSONObject = when (arg("action")) {
                "status" -> status(context, settings)
                "profiles" -> {
                    val list = OrbitProxyLibrary.list()
                    val picks = selectors(list)
                    val current = settings.activeProfileId
                    JSONObject().put("profiles", JSONArray().apply {
                        list.forEach { e ->
                            put(JSONObject().put("select", picks[e.id]).put("in_use", e.id == current)
                                .put("kind", if (e.url.isNotEmpty()) "subscription" else "file")
                                .apply { if (e.url.isNotEmpty()) put("host", hostOf(e.url)) }
                                .put("updated", if (e.updatedAt > 0) java.text.DateFormat.getDateTimeInstance().format(java.util.Date(e.updatedAt)) else "")
                                .put("auto_update_minutes", e.autoUpdateMinutes)
                                .apply { usage(e.info)?.let { put("usage", it) } })
                        }
                    }).put("note", if (list.isEmpty()) "No profile yet: the user adds a subscription or file on the proxy page (open_page)." else
                        "Pass select as profile to request_change use_profile or update_profile.")
                }
                "nodes" -> {
                    val groups = groups()
                    val wanted = arg("group")
                    val query = arg("query")
                    val plan = settings.plan
                    val shown = groups.filter { g ->
                        (wanted.isEmpty() || g.name == wanted) &&
                            (g.name != "GLOBAL" || plan.mode == "global" || wanted == "GLOBAL") && (!g.hidden || wanted == g.name)
                    }
                    require(wanted.isEmpty() || shown.isNotEmpty()) { "No group \"$wanted\"; leave group out to see them all" }
                    var total = 0
                    JSONObject().put("mode", plan.mode).put("groups", JSONArray().apply {
                        shown.forEach { g ->
                            val members = g.all.filter { query.isEmpty() || it.contains(query, ignoreCase = true) }
                            val listed = members.take((MAX_MEMBERS * 3 - total).coerceIn(0, MAX_MEMBERS))
                            total += listed.size
                            put(JSONObject().put("group", g.name).put("type", g.type).put("now", g.now ?: "")
                                .put("you_can_pick", g.selectable).put("count", members.size).put("nodes", JSONArray(listed)))
                        }
                    }).put("note", "Groups other groups list are groups too. Only groups with you_can_pick=true take select_node; the others choose by themselves.")
                }
                "test" -> {
                    val node = arg("node")
                    val group = arg("group")
                    val nodes = when {
                        node.isNotEmpty() -> {
                            // Only a real proxy node of a group: never a group, nor a direct or refusing one by any name.
                            val kinds = nodeKinds()
                            require(groups().any { node in it.all } && OrbitProxyManager.proxyKind(kinds[node])) {
                                "\"$node\" is not a proxy node of any group (groups, DIRECT and the like cannot be tested); see nodes"
                            }
                            listOf(node)
                        }
                        group.isNotEmpty() -> {
                            val g = groups().firstOrNull { it.name == group } ?: error("No group \"$group\"; see nodes")
                            val kinds = nodeKinds()
                            g.all.filter { OrbitProxyManager.proxyKind(kinds[it]) }
                        }
                        else -> error("Give node, or group to test its nodes")
                    }
                    val tested = nodes.distinct().take(MAX_TESTS)
                    val delays = testDelays(settings, tested)
                    JSONObject().put("delay_ms", JSONObject().apply { delays.forEach { (n, ms) -> put(n, ms ?: "timeout") } })
                        .apply { if (nodes.size > tested.size) put("note", "Tested the first $MAX_TESTS of ${nodes.size}.") }
                }
                "rules" -> {
                    val plan = settings.plan
                    JSONObject().put("mode", plan.mode).put("lan_direct", plan.lanDirect)
                        .put("rules", JSONArray().apply {
                            plan.rules.forEachIndexed { i, r ->
                                put(JSONObject().put("rule", i + 1).put("type", r.type).put("value", r.value).put("target", r.target)
                                    .put("for", featureName(r.feature) ?: "all"))
                            }
                        })
                        .put("rule_sets", JSONArray().apply {
                            plan.ruleSets.forEach { s -> put(JSONObject().put("name", s.name).put("target", s.target).put("host", hostOf(s.url))) }
                        })
                        .put("routes", JSONObject().apply {
                            routeFeatures.forEach { (name, user) -> put(name, plan.featureRoutes[user] ?: "default") }
                        })
                        .put("note", "Order: local network direct (lan_direct), then these rules in order, then rule sets, then routes, then the profile's own rules (not listed). " +
                            "Pass a rule's number as rule to remove_rule.")
                }
                "connections" -> {
                    requireRunning()
                    val answer = OrbitProxyManager.call("connection.watch", JsonObject(emptyMap()), 8_000).getOrThrow()
                    val snapshot = (answer as? JsonObject)?.get("snapshot") as? JsonObject ?: answer as? JsonObject
                    val query = arg("query")
                    val all = (snapshot?.get("connections") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                        .sortedByDescending { it.num("start") }
                    val rows = all.map { o ->
                        val host = (o.str("host")?.takeIf { it.isNotEmpty() } ?: o.str("sniffHost")?.takeIf { it.isNotEmpty() }
                            ?: o.str("destinationIp") ?: "?") + ":" + o.num("destinationPort")
                        val chain = (o["chains"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.reversed().joinToString(" → ")
                        val rule = listOfNotNull(o.str("rule"), o.str("rulePayload")?.takeIf { it.isNotEmpty() }).joinToString(" · ")
                        val who = o.str("inboundUser")?.takeIf { it.isNotEmpty() } ?: o.str("inboundName").orEmpty()
                        JSONObject().put("host", host).put("rule", rule).put("chain", chain).put("from", featureName(who) ?: who)
                            .put("up_bytes", o.num("upload")).put("down_bytes", o.num("download"))
                    }.filter { row -> query.isEmpty() || listOf("host", "rule", "chain", "from").any { row.optString(it).contains(query, ignoreCase = true) } }
                    val limit = limit(arg("limit"))
                    JSONObject().put("open", rows.size).put("connections", JSONArray(rows.take(limit)))
                }
                "logs" -> {
                    requireRunning()
                    val answer = OrbitProxyManager.call("orbit.logs", buildJsonObject { put("after", 0) }, 8_000).getOrThrow() as? JsonObject
                    fun rank(l: String?) = when (l?.lowercase()) { "debug" -> 0; "info" -> 1; "warning", "warn" -> 2; "error" -> 3; else -> 1 }
                    val level = arg("level").lowercase().ifEmpty { "all" }
                    require(level in setOf("all", "info", "warning", "error")) { "level must be all, info, warning or error" }
                    val query = arg("query")
                    val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
                    // Hidden first, then searched: a search never tells what was hidden.
                    val lines = (answer?.get("entries") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                        .filter { e -> level == "all" || rank(e.str("level")) >= rank(level) }
                        .map { e -> "${time.format(java.util.Date(e.num("time")))} [${e.str("level").orEmpty()}] ${scrub(e.str("text").orEmpty())}" }
                        .filter { query.isEmpty() || it.contains(query, ignoreCase = true) }
                        .takeLast(limit(arg("limit"))).asReversed()
                    JSONObject().put("lines", JSONArray(lines))
                }
                "request_change" -> {
                    inChat()
                    val english = LocaleUtils.usesEnglishPrompt(context)
                    val request = request(context, settings, english, ::arg)
                    val reason = arg("reason").take(300)
                    val detail = buildString {
                        append(request.detail)
                        if (reason.isNotBlank()) append("\n\n").append(context.getString(com.ai.assistance.operit.R.string.orbit_approval_reason, reason.trim()))
                    }
                    val approval = OrbitApprovals.request(context, orbit.id, caller.orEmpty(),
                        request.title.take(OrbitApprovals.MAX_TITLE), detail.also {
                            require(it.length <= OrbitApprovals.MAX_DETAIL) { "Too long for the user to review on one card; shorten reason" }
                        }, request.action.toString())
                    JSONObject().put("approval_id", approval.id).put("state", approval.state)
                        .put("note", "An approval card is now in the chat. End this turn now with one short line. " +
                            "Once the user approves, the app makes the change and you get a hidden note with the result.")
                        .put(OrbitChatCards.KEY, OrbitChatCards.approval(orbit.id, approval))
                }
                "open_page" -> {
                    inChat()
                    JSONObject().put("card", "placed")
                        .put("note", "A card that opens the proxy page is now in the chat. End this turn with one short line; the user changes it there.")
                        .put(OrbitChatCards.KEY, OrbitChatCards.openPage(orbit.id, OrbitChatCards.PAGE_PROXY))
                }
                else -> error("action must be status, profiles, nodes, test, rules, connections, logs, request_change or open_page")
            }
            ToolResult(NAME, true, StringResultData(result.toString()))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(NAME, false, StringResultData(""), error = scrub(e.message ?: e.javaClass.simpleName))
        }
    }

    /**
     * What the proxy said, fit for the chat: a script's own error (it may hold anything the
     * profile has) only as "the script failed", and passwords, keys and URL paths hidden.
     */
    private fun scrub(text: String): String {
        val scriptFailed = com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
            .get(com.ai.assistance.operit.R.string.orbit_proxy_msg_script_failed, "").trim()
        if (scriptFailed.isNotEmpty() && scriptFailed in text) return scriptFailed
        return com.ai.assistance.operit.features.orbit.proxy.OrbitProxyEngine.maskSecrets(text).take(300)
    }

    /** A fingerprint of the saved plan: an approved card applies only to the plan it was made for. */
    private fun planHash(plan: OrbitProxyPlan): String = sha(kotlinx.serialization.json.Json.encodeToString(OrbitProxyPlan.serializer(), plan))

    private fun sha(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)

    private class Request(val title: String, val detail: String, val action: JSONObject)

    /** One change checked against what is there now, with the card's title and lines. */
    private suspend fun request(context: Context, settings: OrbitProxySettings, english: Boolean, arg: (String) -> String): Request {
        check(!OrbitProxyManager.restoring) { "A backup is being restored; try again once it is done" }
        fun t(en: String, zh: String) = if (english) en else zh
        val change = arg("change")
        // What the card was made for: approved later, it applies only if these still hold.
        val action = JSONObject().put("type", ACTION).put("change", change).put("profile_id", settings.activeProfileId)
        val plan = settings.plan
        if (change in planChanges) {
            check(settings.planReadable) { "The saved proxy rules cannot be read; the user has to fix them on the proxy page (open_page)" }
            action.put("plan", planHash(plan))
        }
        fun mode(m: String) = when (m) {
            "rule" -> t("Rule", "规则")
            "global" -> t("Global", "全局")
            else -> t("Direct", "直连")
        }
        val restartNote = if (settings.enabled) t("The proxy reconnects for a few seconds; if it cannot run with this, it goes back as it was.",
            "改完代理会重新连接几秒；如果连不上，会自动改回原来的。") else t("The proxy is off; this applies when it is turned on.", "代理现在关着，打开后生效。")
        return when (change) {
            "use_profile", "update_profile" -> {
                val list = OrbitProxyLibrary.list()
                val name = arg("profile")
                require(name.isNotEmpty()) { "Give profile: a select from profiles" }
                val picks = selectors(list)
                val entry = list.firstOrNull { picks[it.id] == name } ?: error(
                    if (list.any { title(it) == name }) "Several profiles are named \"$name\"; pass it as profiles' select shows it, e.g. \"$name#1\""
                    else "No profile \"$name\"; use a select from profiles")
                action.put("id", entry.id).put("name", name)
                if (change == "use_profile") {
                    require(entry.id != settings.activeProfileId || settings.restorePending) { "\"$name\" is already in use" }
                    action.put("pending", settings.restorePending)
                    val now = OrbitProxyLibrary.current()?.let { picks[it.id] } ?: t("none", "无")
                    Request(t("Switch the proxy to $name", "代理切换到「$name」"),
                        t("Use profile \"$name\" (now \"$now\"). If it does not connect, the old one comes back.",
                            "改用配置「$name」（现在用「$now」）。新配置连不上会自动换回原来的。"), action)
                } else {
                    require(entry.url.isNotEmpty()) { "\"$name\" is a file, not a subscription; nothing to download" }
                    action.put("url", sha(entry.url))
                    Request(t("Update subscription $name", "更新订阅「$name」"),
                        t("Download subscription \"$name\" (${hostOf(entry.url)}) again." + if (entry.id == settings.activeProfileId) " It is in use: the new version runs only if it connects." else "",
                            "重新下载订阅「$name」（${hostOf(entry.url)}）。" + if (entry.id == settings.activeProfileId) "它正在使用，新版本能连上才会换上。" else ""), action)
                }
            }
            "select_node" -> {
                val group = arg("group")
                val node = arg("node")
                require(group.isNotEmpty() && node.isNotEmpty()) { "Give group and node from nodes" }
                val g = groups().firstOrNull { it.name == group } ?: error("No group \"$group\"; see nodes")
                require(g.selectable) { "\"$group\" chooses its node by itself; pick in a group with you_can_pick=true" }
                require(node in g.all) { "\"$group\" has no node \"$node\"; see nodes group=$group" }
                require(g.now != node) { "\"$group\" already uses \"$node\"" }
                action.put("group", group).put("node", node).put("from", g.now.orEmpty())
                Request(t("Use $node", "节点切换到「$node」"),
                    t("In group \"$group\": \"${g.now ?: "none"}\" → \"$node\"." + if (node == "DIRECT") " DIRECT sends this group's traffic without the proxy." else "",
                        "在分组「$group」里：「${g.now ?: "无"}」→「$node」。" + if (node == "DIRECT") "DIRECT 表示这个分组不走代理、直接连。" else ""), action)
            }
            "mode" -> {
                val m = arg("mode").lowercase()
                require(m in modes) { "mode must be rule, global or direct" }
                require(m != plan.mode) { "The mode is already $m" }
                action.put("mode", m)
                val what = when (m) {
                    "rule" -> t("traffic goes by the rules.", "按规则决定走不走代理。")
                    "global" -> t("everything goes through the proxy.", "所有请求都走代理。")
                    else -> t("nothing goes through the proxy.", "所有请求都不走代理、直接连。")
                }
                Request(t("Outbound mode: ${mode(m)}", "出站模式改成「${mode(m)}」"),
                    t("Outbound mode \"${mode(plan.mode)}\" → \"${mode(m)}\": $what $restartNote",
                        "出站模式「${mode(plan.mode)}」→「${mode(m)}」：$what$restartNote"), action)
            }
            "add_rule" -> {
                val type = arg("rule_type").uppercase()
                val value = arg("value")
                require(value.length <= MAX_VALUE) { "value is longer than $MAX_VALUE characters" }
                when (OrbitProxyProfile.ruleIssue(type, value)) {
                    null -> Unit
                    OrbitProxyProfile.RuleIssue.EMPTY -> error("Give value: what the rule matches")
                    OrbitProxyProfile.RuleIssue.TYPE -> error("rule_type must be one of ${OrbitProxyProfile.ruleTypes.joinToString()}")
                    OrbitProxyProfile.RuleIssue.PAYLOAD -> error("\"$value\" is not a valid $type value")
                }
                val target = target(arg("target"), allowDefault = false)
                val feature = arg("feature").takeIf { it.isNotEmpty() }?.let { routeFeatures[it.lowercase()] ?: error("feature must be model, tool, terminal or other") }
                val rule = OrbitProxyRule(type, value, target, feature)
                require(plan.rules.none { it.type == type && it.value == value && it.feature == feature }) { "A rule for $type,$value already exists; remove it first" }
                action.put("rule", ruleJson(rule))
                Request(t("Add rule $type,$value", "添加规则 $type,$value"),
                    t("New rule: $type,$value → $target${featureLabel(feature, true)}. ${coverNote(feature, true)}${targetNote(target, true)}$restartNote",
                        "新规则：$type,$value → $target${featureLabel(feature, false)}。${coverNote(feature, false)}${targetNote(target, false)}$restartNote"), action)
            }
            "remove_rule" -> {
                val n = arg("rule").toIntOrNull() ?: error("Give rule: its number from rules")
                val rule = plan.rules.getOrNull(n - 1) ?: error("There is no rule $n; see rules")
                action.put("rule", ruleJson(rule))
                Request(t("Remove rule $n", "删除第 $n 条规则"),
                    t("Remove rule $n: ${rule.type},${rule.value} → ${rule.target}${featureLabel(rule.feature, true).ifEmpty { " (all)" }}. $restartNote",
                        "删除第 $n 条规则：${rule.type},${rule.value} → ${rule.target}${featureLabel(rule.feature, false).ifEmpty { "（全部）" }}。$restartNote"), action)
            }
            "route" -> {
                val featureName = arg("feature").lowercase()
                val user = routeFeatures[featureName] ?: error("feature must be model, tool, terminal or other")
                val target = target(arg("target"), allowDefault = true)
                val now = plan.featureRoutes[user] ?: "default"
                require(target != now) { "That route is already $now" }
                action.put("feature", user).put("target", target)
                val label = featureLabel(user, english).trim('（', '）', ' ', '(', ')')
                fun shown(v: String) = if (v == "default") t("by the rules", "按规则") else v
                Request(t("Route for $label: ${shown(target)}", "${label}的分流改成「${shown(target)}」"),
                    t("$label: \"${shown(now)}\" → \"${shown(target)}\". ${coverNote(user, true)}${targetNote(target, true)}$restartNote",
                        "$label：「${shown(now)}」→「${shown(target)}」。${coverNote(user, false)}${targetNote(target, false)}$restartNote"), action)
            }
            "lan_direct" -> {
                val on = when (arg("value").lowercase()) { "true" -> true; "false" -> false; else -> error("value must be true or false") }
                require(on != plan.lanDirect) { "lan_direct is already $on" }
                action.put("on", on)
                Request(t("Local network ${if (on) "skips" else "goes through"} the proxy", if (on) "局域网直连" else "局域网也走代理"),
                    t(if (on) "Addresses on this phone and the local network (router, NAS) skip the proxy first. " else "Local network addresses are no longer sent direct first; they go by the rules like anything else. ",
                        if (on) "本机和局域网地址（路由器、NAS）优先不走代理。" else "局域网地址不再优先直连，和其他地址一样按规则走。") + restartNote, action)
            }
            else -> error("change must be ${changes.joinToString(", ")}")
        }
    }

    /**
     * A rule or route target: one of the profile's groups, or a built-in one; default clears a
     * route. Single nodes are left out (as on the page): one from a provider may go, and the rule
     * would quietly turn into REJECT.
     */
    private suspend fun target(raw: String, allowDefault: Boolean): String {
        require(raw.isNotEmpty()) { "Give target: a group from nodes, or DIRECT / REJECT" + if (allowDefault) " / default" else "" }
        if (allowDefault && raw.equals("default", ignoreCase = true)) return "default"
        OrbitProxyProfile.builtinTargets.firstOrNull { it.equals(raw, ignoreCase = true) }?.let { return it }
        val known = groups().filter { !it.hidden && it.name != "GLOBAL" }.map { it.name }.toSet()
        require(raw in known) { "\"$raw\" is not one of the profile's groups; pass a group from nodes (not a single node), or DIRECT / REJECT" }
        return raw
    }

    private fun ruleJson(rule: OrbitProxyRule) = JSONObject().put("type", rule.type).put("value", rule.value).put("target", rule.target)
        .apply { rule.feature?.let { put("feature", it) } }.put("resolve", rule.resolve)

    private fun ruleOf(o: JSONObject) = OrbitProxyRule(o.getString("type"), o.getString("value"), o.getString("target"),
        o.optString("feature").takeIf { it.isNotEmpty() }, o.optBoolean("resolve"))

    private fun featureName(user: String?): String? = routeFeatures.entries.firstOrNull { it.value == user }?.key

    private fun featureLabel(user: String?, english: Boolean): String = when (featureName(user)) {
        "model" -> if (english) " (model calls)" else "（模型调用）"
        "tool" -> if (english) " (tools)" else "（工具）"
        "terminal" -> if (english) " (terminal)" else "（终端）"
        "other" -> if (english) " (browser and the rest)" else "（浏览器和其他）"
        else -> ""
    }

    private fun targetNote(target: String, english: Boolean): String = when (target) {
        "DIRECT" -> if (english) "DIRECT means without the proxy. " else "DIRECT 表示不走代理、直接连。"
        "REJECT", "REJECT-DROP" -> if (english) "$target blocks it. " else "$target 表示直接拦截。"
        else -> ""
    }

    /** What goes with a part of Orbit that its name does not say. */
    private fun coverNote(user: String?, english: Boolean): String = when (featureName(user)) {
        "model" -> if (english) "This includes Codex and Grok search, drawing and video, account sign-in, model lists and quota checks. "
            else "也包括 Codex、Grok 的搜索、绘图和视频，以及账号登录、模型列表和额度查询。"
        "tool" -> if (english) "Codex and Grok search, drawing and video are not included; they go with model calls. "
            else "不包括 Codex、Grok 的搜索、绘图和视频，它们跟模型调用走。"
        else -> ""
    }

    /**
     * Makes an approved change, checking again that it still fits, and says what happened. A
     * change the proxy does not come up with is undone (see [OrbitProxyManager.applyPlan]).
     */
    suspend fun applyApproved(context: Context, orbit: OrbitProfile, action: JSONObject, english: Boolean): String {
        fun t(en: String, zh: String) = if (english) en else zh
        OrbitProxyLibrary.bind(context)
        if (OrbitProxyManager.restoring) return t("A backup was being restored, so nothing was changed; ask again once it is done.",
            "当时正在恢复备份，什么都没改。等恢复完再申请一次。")
        val settings = OrbitProxySettings.get(context)
        val stale = t("Things changed since you asked (another profile, rule or node), so nothing was done. Look again and ask again if still needed.",
            "申请之后代理的设置变了（换了配置、规则或节点），所以什么都没做。重新看一下，还需要的话再申请。")
        fun failed(e: Throwable): String {
            if (e is OrbitProxyManager.Outdated) return stale
            val why = scrub(e.message ?: e.javaClass.simpleName)
            return if (e is OrbitProxyManager.PlanRejected && !e.restored) {
                t("The proxy did not come up with it, and not with the settings before either, so the network stays closed: $why. Tell the user to check the proxy page.",
                    "代理用新设置连不上，改回原设置后也没连上，网络暂时断开：$why。请用户去代理页面看看。")
            } else t("It did not work, so nothing changed: $why", "没成功，什么都没改：$why")
        }
        fun after(): String {
            if (!settings.enabled) return t(" The proxy is off; it applies once turned on.", "代理现在关着，打开后生效。")
            val s = OrbitProxyManager.status.value
            return if (s.state == OrbitProxyManager.State.READY) t(" The proxy is running.", "代理正在运行。")
            else t(" The proxy is not running: ${scrub(s.message.orEmpty())}", "代理没在运行：${scrub(s.message.orEmpty())}")
        }
        val change = action.optString("change")
        val madeWith = action.optString("profile_id")
        // A rule's or route's group: still there when the change is made (a new version of the
        // subscription may have dropped it), in the profile the card was made with.
        val wantedTarget = when (change) {
            "add_rule" -> action.optJSONObject("rule")?.optString("target")
            "route" -> action.optString("target")
            else -> null
        }?.takeIf { it != "default" && it !in OrbitProxyProfile.builtinTargets }
        suspend fun plan(next: (OrbitProxyPlan) -> OrbitProxyPlan?, done: String, same: String): String {
            val madeFor = action.optString("plan")
            var outdated = false
            // Read, checked and changed in one step with the manager's plan lock held: the plan,
            // the profile and the group are those the card was made for.
            val result = OrbitProxyManager.applyPlan({ now ->
                val still = planHash(now) == madeFor && madeWith == settings.activeProfileId &&
                    (wantedTarget == null || !settings.enabled || runCatching { groups() }.getOrNull()?.any { it.name == wantedTarget } == true)
                if (!still) { outdated = true; null } else next(now)
            }, verify = {
                // Once it runs: still the profile the card was made with, and the group is in what
                // runs (otherwise the rule would quietly refuse instead).
                when {
                    madeWith != settings.activeProfileId -> t("The profile changed meanwhile", "期间换了配置")
                    wantedTarget != null && runCatching { groups() }.getOrNull()?.any { it.name == wantedTarget } != true ->
                        t("The group \"$wantedTarget\" is not in the profile running now", "当前运行的配置里没有分组「$wantedTarget」")
                    else -> null
                }
            })
            if (outdated) return stale
            return result.fold({ changed -> if (changed) done + after() else same }, ::failed)
        }
        return when (change) {
            "use_profile" -> {
                val id = action.getString("id")
                val name = action.optString("name")
                if (OrbitProxyLibrary.get(id) == null) return t("Profile \"$name\" no longer exists; nothing changed.", "配置「$name」已经不在了，什么都没改。")
                val pending = action.optBoolean("pending")
                // Checked as part of the switch: the profile in use is the one the card showed, and a
                // card from before a restore was cut off (or after it was settled) does not decide it.
                OrbitProxyLibrary.use(id) { settings.restorePending == pending && settings.activeProfileId == madeWith }
                    .fold({ t("Switched the proxy to \"$name\".", "代理已经换成配置「$name」。") + after() }, ::failed)
            }
            "update_profile" -> {
                val id = action.getString("id")
                val name = action.optString("name")
                if (OrbitProxyLibrary.get(id) == null) return t("Profile \"$name\" no longer exists; nothing changed.", "配置「$name」已经不在了，什么都没改。")
                val url = action.optString("url")
                // Checked as part of the update: a link changed since was not approved for downloading.
                OrbitProxyLibrary.update(id) { sha(it.url) == url }.fold({ changed ->
                    (if (changed) t("Updated subscription \"$name\".", "订阅「$name」已经更新。") else t("Subscription \"$name\" had no changes.", "订阅「$name」没有变化。")) + after()
                }, ::failed)
            }
            "select_node" -> {
                val group = action.getString("group")
                val node = action.getString("node")
                val from = action.optString("from")
                if (settings.enabled && OrbitProxyManager.status.value.state != OrbitProxyManager.State.READY) {
                    return t("The proxy is not running, so no node was picked.", "代理没在运行，没有切换节点。")
                }
                // Checked with the pick's lock held: same profile, and the group as the card showed it.
                OrbitProxyManager.select(group, node) {
                    madeWith == settings.activeProfileId &&
                        groups().firstOrNull { it.name == group }?.let { g -> g.selectable && node in g.all && g.now.orEmpty() == from } == true
                }.fold({ t("\"$group\" now uses \"$node\".", "分组「$group」已经换成「$node」。") }, ::failed)
            }
            "mode" -> {
                val m = action.getString("mode")
                plan({ if (it.mode == m) null else it.copy(mode = m) },
                    t("The outbound mode is now $m.", "出站模式已经改成 $m。"), t("The mode was already $m.", "出站模式本来就是 $m。"))
            }
            "add_rule" -> {
                val rule = ruleOf(action.getJSONObject("rule"))
                plan({ p -> if (p.rules.any { it.type == rule.type && it.value == rule.value && it.feature == rule.feature }) null else p.copy(rules = p.rules + rule) },
                    t("Added the rule ${rule.type},${rule.value} → ${rule.target}.", "已添加规则 ${rule.type},${rule.value} → ${rule.target}。"),
                    t("That rule was already there.", "这条规则本来就有。"))
            }
            "remove_rule" -> {
                val rule = ruleOf(action.getJSONObject("rule"))
                plan({ p -> val i = p.rules.indexOf(rule); if (i < 0) null else p.copy(rules = p.rules.filterIndexed { n, _ -> n != i }) },
                    t("Removed the rule ${rule.type},${rule.value}.", "已删除规则 ${rule.type},${rule.value}。"),
                    t("That rule was no longer there.", "这条规则已经不在了。"))
            }
            "route" -> {
                val feature = action.getString("feature")
                val target = action.getString("target")
                val name = featureName(feature) ?: feature
                plan({ p ->
                    val now = p.featureRoutes[feature] ?: "default"
                    when {
                        now == target -> null
                        target == "default" -> p.copy(featureRoutes = p.featureRoutes - feature)
                        else -> p.copy(featureRoutes = p.featureRoutes + (feature to target))
                    }
                }, t("The $name route is now $target.", "${name}的分流已经改成 $target。"), t("That route was already $target.", "这个分流本来就是 $target。"))
            }
            "lan_direct" -> {
                val on = action.getBoolean("on")
                plan({ if (it.lanDirect == on) null else it.copy(lanDirect = on) },
                    t("Local network direct is now ${if (on) "on" else "off"}.", if (on) "已开启局域网直连。" else "已关闭局域网直连，局域网地址按规则走。"),
                    t("It was already ${if (on) "on" else "off"}.", "本来就是这样。"))
            }
            else -> error("Unknown proxy change")
        }
    }

    private suspend fun status(context: Context, settings: OrbitProxySettings): JSONObject {
        val s = OrbitProxyManager.status.value
        val plan = settings.plan
        val installed = runCatching { NativeModuleStore.get(context).installed(NativeModuleTrust.PROXY) != null }.getOrDefault(false)
        val list = OrbitProxyLibrary.list()
        val current = OrbitProxyLibrary.current()
        val out = JSONObject()
            .put("module_installed", installed)
            .put("enabled", settings.enabled)
            .put("state", if (!settings.enabled) "off" else s.state.name.lowercase())
            .apply { s.message?.takeIf { it.isNotBlank() }?.let { put("problem", scrub(it)) } }
            .apply { if (s.warnings.isNotEmpty()) put("warnings", JSONArray(s.warnings.take(5).map(::scrub))) }
            .put("profile", current?.let { selectors(list)[it.id] } ?: "")
            .put("mode", plan.mode)
            .put("lan_direct", plan.lanDirect)
            .put("wifi_direct_now", OrbitProxyManager.wifiDirect.value)
            .put("rules", plan.rules.size)
            .put("routes", JSONObject().apply { routeFeatures.forEach { (name, user) -> put(name, plan.featureRoutes[user] ?: "default") } })
        if (settings.restorePending) out.put("restore_unfinished", true)
        if (plan.mode == "direct" || OrbitProxyManager.wifiDirect.value) {
            // Nothing goes through a node then, whatever the groups say.
            out.put("main_node", "DIRECT")
        } else if (settings.enabled && s.state == OrbitProxyManager.State.READY) {
            runCatching { groups() }.getOrNull()?.let { groups ->
                val byName = groups.associateBy { it.name }
                val main = if (plan.mode == "global") byName["GLOBAL"]
                else groups.firstOrNull { !it.hidden && it.selectable && it.name != "GLOBAL" } ?: groups.firstOrNull { !it.hidden && it.name != "GLOBAL" }
                var node = main?.now
                var hops = 0
                while (node != null && hops < 8) { node = byName[node]?.now ?: break; hops++ }
                if (main != null) out.put("main_group", main.name).put("main_node", node ?: "")
            }
        }
        out.put("note", when {
            !installed -> "The proxy module is not installed; open_page lets the user install it."
            !settings.enabled -> "The proxy is off; only the user can turn it on (open_page)."
            settings.restorePending -> "A backup restore did not finish, so the network is closed; request use_profile, or let the user restore again."
            s.state != OrbitProxyManager.State.READY -> "Not running; see problem and logs."
            else -> "Running. Mode direct: nothing goes through the proxy; global: everything does; rule: by rules."
        })
        return out
    }

    private data class Group(val name: String, val type: String, val now: String?, val all: List<String>, val hidden: Boolean) {
        val selectable: Boolean get() = type.equals("Selector", ignoreCase = true) || type.equals("select", ignoreCase = true)
    }

    private fun requireRunning() {
        check(OrbitProxyManager.enabled) { "The proxy is off" }
        check(OrbitProxyManager.status.value.state == OrbitProxyManager.State.READY) {
            "The proxy is not running" + (OrbitProxyManager.status.value.message?.let { ": $it" } ?: "")
        }
    }

    private suspend fun groups(): List<Group> {
        requireRunning()
        val result = OrbitProxyManager.call("proxy.groups").getOrThrow()
        return ((result as? JsonObject)?.get("groups") as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            Group(o.str("name") ?: return@mapNotNull null, o.str("type").orEmpty(), o.str("now"),
                (o["all"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                (o["hidden"] as? JsonPrimitive)?.booleanOrNull == true)
        }.distinctBy { it.name }
    }

    /** Each node's type as the proxy says it ("Vless", "Direct", "Reject"...): a name tells nothing. */
    private suspend fun nodeKinds(): Map<String, String> {
        val result = OrbitProxyManager.call("proxy.groups").getOrThrow()
        return ((result as? JsonObject)?.get("nodes") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { node ->
            (node.str("name") ?: return@mapNotNull null) to node.str("type").orEmpty()
        }.toMap()
    }

    private suspend fun testDelays(settings: OrbitProxySettings, nodes: List<String>): List<Pair<String, Int?>> = coroutineScope {
        requireRunning()
        val gate = Semaphore(TESTS_AT_ONCE)
        val timeout = settings.delayTimeoutMs
        val url = settings.delayTestUrl.trim()
        nodes.map { node ->
            async {
                node to gate.withPermit {
                    val params = buildJsonObject {
                        put("proxy", node)
                        put("timeout", timeout)
                        if (url.isNotEmpty()) put("url", url)
                    }
                    (OrbitProxyManager.call("delay.test", params, timeout + 5_000L).getOrNull() as? JsonObject)
                        ?.get("value")?.let { (it as? JsonPrimitive)?.intOrNull }?.takeIf { it > 0 }
                }
            }
        }.awaitAll()
    }

    /** How Orbit names each profile: its title, or title#1, title#2 … when several share it. */
    private fun selectors(all: List<OrbitProfileEntry>): Map<String, String> {
        val counts = all.groupingBy { title(it) }.eachCount()
        val picks = LinkedHashMap<String, String>()
        all.filter { counts[title(it)] == 1 }.forEach { picks[it.id] = title(it) }
        val used = picks.values.toMutableSet()
        all.filter { counts[title(it)] != 1 }.groupBy { title(it) }.forEach { (name, same) ->
            var n = 1
            same.forEach { entry ->
                while ("$name#$n" in used) n++
                picks[entry.id] = "$name#$n"
                used += "$name#$n"
            }
        }
        return picks
    }

    private fun title(entry: OrbitProfileEntry): String = when {
        entry.label.isNotBlank() -> entry.label.trim()
        entry.url.isNotEmpty() -> hostOf(entry.url)
        else -> "profile"
    }

    /** Only the host: a subscription's path and query carry its secret token. */
    private fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "?"

    /** The subscription's traffic and expiry, from its `subscription-userinfo`. */
    private fun usage(info: String): JSONObject? {
        if (info.isBlank()) return null
        val f = info.split(';').mapNotNull { part ->
            val p = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            p[0].trim().lowercase() to (p[1].trim().toDoubleOrNull()?.toLong() ?: return@mapNotNull null)
        }.toMap()
        if (f.isEmpty()) return null
        fun gb(v: Long) = "%.2f GB".format(java.util.Locale.ROOT, v / 1024.0 / 1024.0 / 1024.0)
        return JSONObject().apply {
            put("used", gb((f["upload"] ?: 0) + (f["download"] ?: 0)))
            f["total"]?.takeIf { it > 0 }?.let { put("total", gb(it)) }
            f["expire"]?.takeIf { it > 0 }?.let { put("expires", java.text.DateFormat.getDateInstance().format(java.util.Date(it * 1000))) }
        }
    }

    private fun limit(raw: String): Int = (raw.toIntOrNull() ?: 30).coerceIn(1, 100)
    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.num(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L
}
