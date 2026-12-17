package com.ai.assistance.operit.features.orbit.proxy

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * A rule the user adds: where an address goes, optionally only for one part of Orbit. IP rules
 * skip resolving host names unless [resolve] is set, as they always did.
 */
@Serializable
data class OrbitProxyRule(
    val type: String,
    val value: String,
    val target: String,
    val feature: String? = null,
    val resolve: Boolean = false,
)

/** What the user chose, turned into Concord's profile by [OrbitProxyProfile.build]. */
@Serializable
data class OrbitProxyPlan(
    /** rule, global or direct, as Clash's `mode`. */
    val mode: String = "rule",
    /** Addresses on this phone and the local network go straight there. */
    val lanDirect: Boolean = true,
    val rules: List<OrbitProxyRule> = emptyList(),
    /** Per part of Orbit ([OrbitNet.Feature.user]): the group, node, DIRECT or REJECT it always uses. */
    val featureRoutes: Map<String, String> = emptyMap(),
)

/**
 * Builds the profile and overlay Concord runs from a subscription's parsed config. Whatever the
 * subscription says, the result listens only on this phone's loopback, behind a password per part
 * of Orbit, opens no other door (TUN, LAN, controller, DNS server, extra listeners), and has no
 * hidden way out: an address no rule matches goes to the default group, an empty group refuses
 * rather than going direct, a rule naming a group that is gone refuses too, and what every rule
 * passes over (UDP a node cannot carry) is refused at the end instead of going direct.
 */
object OrbitProxyProfile {
    const val PROBE_USER = "probe"
    /** The health check's own door: it refuses everything, whatever the mode, without reaching out. */
    const val PROBE_LISTENER = "orbit-probe"
    private const val GLOBAL = "GLOBAL"
    /** Concord's own targets: a group starting with one of them would default to it. */
    private val builtins = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE")

    /**
     * The rule types one can add, in FlClash's order, without those that need data Orbit does not
     * ship (GEOIP, GEOSITE, ASN), a process (Orbit is one), or Orbit's own doors (IN-*, SRC-*).
     */
    val ruleTypes = listOf(
        "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-REGEX", "DOMAIN-WILDCARD",
        "IP-CIDR", "IP-CIDR6", "IP-SUFFIX", "DST-PORT", "NETWORK", "AND", "OR", "NOT",
    )

    /** Types that match an IP, so may skip resolving names (FlClash's `hasParams`). */
    val ipTypes = setOf("IP-CIDR", "IP-CIDR6", "IP-SUFFIX")

    /** Where an added rule may send things, besides the profile's groups and nodes. */
    val builtinTargets = listOf("DIRECT", "REJECT", "REJECT-DROP")

    enum class RuleIssue { EMPTY, TYPE, PAYLOAD }

    /** What is wrong with a rule's [type] and [value], or null when Concord will take it. */
    fun ruleIssue(type: String, value: String): RuleIssue? {
        val t = type.uppercase()
        if (value.isEmpty()) return RuleIssue.EMPTY
        if (t !in ruleTypes) return RuleIssue.TYPE
        return if (payloadOk(t, value, 0)) null else RuleIssue.PAYLOAD
    }

    // As Rust's `Ipv4Addr` parses: no octet with a leading zero.
    private val ipv4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")
    private val port = Regex("""^\d{1,5}(-\d{1,5})?(/\d{1,5}(-\d{1,5})?)*$""")
    private val bitsText = Regex("""^(0|[1-9]\d{0,2})$""")

    /** Concord's `parse_prefix`: `addr/bits`, the bits decimal without a leading zero. */
    private fun prefix(value: String, max: Int): String? {
        val parts = value.split('/')
        if (parts.size != 2 || !bitsText.matches(parts[1])) return null
        val bits = parts[1].toIntOrNull() ?: return null
        return parts[0].takeIf { bits in 0..max }
    }

    private fun ipv6(text: String): Boolean =
        ':' in text && text.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' } &&
            runCatching { java.net.InetAddress.getByName(text) is java.net.Inet6Address }.getOrDefault(false)

    private fun payloadOk(type: String, value: String, depth: Int): Boolean {
        if (value.isEmpty() || value.any { it.isWhitespace() }) return false
        val plain = value.none { it == ',' || it == '(' || it == ')' }
        return when (type) {
            "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-WILDCARD" -> plain
            // Concord keeps a regex's commas (`^a{1,3}\.com$`). Its brackets must pair, even escaped
            // ones: Concord counts them when the rule sits inside AND, as a rule for one part does.
            "DOMAIN-REGEX" -> balanced(value) && runCatching { Regex(value) }.isSuccess
            "IP-CIDR" -> plain && prefix(value, 32)?.let { ipv4.matches(it) } == true
            "IP-CIDR6" -> plain && prefix(value, 128)?.let(::ipv6) == true
            "IP-SUFFIX" -> plain && (prefix(value, 32)?.let { ipv4.matches(it) } == true || prefix(value, 128)?.let(::ipv6) == true)
            // At most 28 ranges, as Concord's `parse_unsigned_ranges`.
            "DST-PORT" -> port.matches(value) && value.split('/').size <= 28 &&
                value.split('/', '-').all { (it.toIntOrNull() ?: -1) in 0..65535 }
            "NETWORK" -> value.equals("tcp", true) || value.equals("udp", true)
            "AND", "OR", "NOT" -> depth < 4 && logicOk(type, value, depth)
            else -> false
        }
    }

    private fun balanced(value: String): Boolean {
        var open = 0
        for (c in value) {
            if (c == '(') open++
            if (c == ')' && --open < 0) return false
        }
        return open == 0
    }

    /** `((TYPE,value),(TYPE,value))`, each part a rule one could add on its own. */
    private fun logicOk(type: String, value: String, depth: Int): Boolean {
        if (value.length < 4 || !value.startsWith("(") || !value.endsWith(")") || !balanced(value)) return false
        val inner = value.substring(1, value.length - 1)
        val parts = ArrayList<String>()
        var open = 0
        var start = 0
        inner.forEachIndexed { i, c ->
            when (c) {
                '(' -> open++
                ')' -> open--
                ',' -> if (open == 0) { parts += inner.substring(start, i); start = i + 1 }
            }
        }
        parts += inner.substring(start)
        if (parts.isEmpty() || (type == "NOT" && parts.size != 1) || (type != "NOT" && parts.size < 2)) return false
        return parts.all { part ->
            if (!part.startsWith("(") || !part.endsWith(")")) return@all false
            val rule = part.substring(1, part.length - 1)
            val comma = rule.indexOf(',')
            if (comma <= 0) return@all false
            val t = rule.substring(0, comma).uppercase()
            // An IP part may carry its own `no-resolve`, as Concord reads it.
            val payload = rule.substring(comma + 1).let { p ->
                if (t in ipTypes && p.endsWith(",no-resolve")) p.dropLast(",no-resolve".length) else p
            }
            t in ruleTypes && payloadOk(t, payload, depth + 1)
        }
    }

    /** [fallback]: the group Orbit's own last rule sends what no rule matched to; null when the subscription has its MATCH. */
    class Built(val profile: JsonObject, val overlay: JsonObject, val warnings: List<String>, val defaultGroup: String, val fallback: String?)

    class Invalid(message: String) : Exception(message)

    /** Keys of the subscription carried into the overlay; everything else is set by Orbit or dropped. */
    private val carried = setOf(
        "dns", "hosts", "proxy-providers", "rule-providers", "geodata-mode", "geodata-loader", "geox-url",
        "geo-auto-update", "geo-update-interval", "ipv6", "unified-delay", "tcp-concurrent",
        "global-client-fingerprint", "keep-alive-idle", "keep-alive-interval", "disable-keep-alive",
    )

    private val lanRules = listOf(
        "DOMAIN,localhost,DIRECT",
        "IP-CIDR,127.0.0.0/8,DIRECT,no-resolve",
        "IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
        "IP-CIDR,172.16.0.0/12,DIRECT,no-resolve",
        "IP-CIDR,192.168.0.0/16,DIRECT,no-resolve",
        "IP-CIDR,169.254.0.0/16,DIRECT,no-resolve",
        "IP-CIDR6,::1/128,DIRECT,no-resolve",
        "IP-CIDR6,fc00::/7,DIRECT,no-resolve",
        "IP-CIDR6,fe80::/10,DIRECT,no-resolve",
    )

    fun build(
        config: JsonObject, plan: OrbitProxyPlan, port: Int, webPort: Int, users: Map<String, String>,
        probePort: Int = webPort + 1,
    ): Built {
        val warnings = ArrayList<String>()
        val proxies = (config["proxies"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val proxyNames = proxies.mapNotNull { it.string("name") }
        // A provider reading a file on the phone: Concord reloads it whenever the file changes,
        // while it runs, which could drop a picked node unchecked (its group would then take its
        // first entry, maybe DIRECT). A subscription's such file is not on the phone anyway.
        val providerDefs = (config["proxy-providers"] as? JsonObject).orEmpty()
        val fileProviders = providerDefs.filterValues { (it as? JsonObject)?.string("type")?.equals("file", ignoreCase = true) == true }.keys
        fileProviders.forEach { warnings += OrbitModuleText.get(R.string.orbit_proxy_msg_provider_file, it) }
        val providers = providerDefs.keys - fileProviders
        if (proxyNames.isEmpty() && providers.isEmpty()) throw Invalid(OrbitModuleText.get(R.string.orbit_proxy_msg_no_nodes))
        var groups = (config["proxy-groups"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        if (fileProviders.isNotEmpty()) {
            groups = groups.map { group ->
                val use = group["use"] as? JsonArray ?: return@map group
                val kept = use.filter { (it as? JsonPrimitive)?.contentOrNull !in fileProviders }
                when {
                    kept.isNotEmpty() -> JsonObject(group + ("use" to JsonArray(kept)))
                    // Nothing left in it: it refuses (a group must list something).
                    (group["proxies"] as? JsonArray).isNullOrEmpty() && group["include-all"] == null &&
                        group["include-all-proxies"] == null -> JsonObject(group - "use" + ("proxies" to JsonArray(listOf(JsonPrimitive("REJECT")))))
                    else -> JsonObject(group - "use")
                }
            }
        }
        if (groups.isEmpty()) {
            groups = listOf(buildJsonObject {
                put("name", JsonPrimitive("Orbit"))
                put("type", JsonPrimitive("select"))
                if (proxyNames.isNotEmpty()) put("proxies", JsonArray(proxyNames.map(::JsonPrimitive)))
                if (providers.isNotEmpty()) put("use", JsonArray(providers.map(::JsonPrimitive)))
            })
        }
        // Global mode sends everything to GLOBAL. Concord's own one lists DIRECT first and so picks
        // it until one chooses, and the page cannot show it (it is hidden): Orbit's lists the
        // groups first, so it starts at the default one. A subscription's own GLOBAL keeps its
        // members, with the built-in ones moved last for the same reason.
        val subscriptionGroups = groups.mapNotNull { it.string("name") }
        groups = if (GLOBAL in subscriptionGroups) {
            groups.map { group ->
                val members = group["proxies"] as? JsonArray
                if (group.string("name") != GLOBAL || members == null) return@map group
                val (fixed, rest) = members.partition { (it as? JsonPrimitive)?.contentOrNull?.uppercase() in builtins }
                JsonObject(group + ("proxies" to JsonArray(rest + fixed)))
            }
        } else {
            groups + buildJsonObject {
                put("name", JsonPrimitive(GLOBAL))
                put("type", JsonPrimitive("select"))
                put("proxies", JsonArray((subscriptionGroups + proxyNames + listOf("DIRECT", "REJECT")).map(::JsonPrimitive)))
                if (providers.isNotEmpty()) put("use", JsonArray(providers.map(::JsonPrimitive)))
            }
        }
        // An empty group (all its nodes gone or skipped) refuses instead of going direct, whatever
        // the subscription asks for: running out of nodes is a broken proxy, not a choice.
        groups = groups.map { group -> JsonObject(group + ("empty-fallback" to JsonPrimitive("REJECT"))) }
        val groupNames = groups.mapNotNull { it.string("name") }
        val defaultGroup = groupNames.first()
        val targets = groupNames.toSet() + proxyNames + builtinTargets

        val profileRules = (config["rules"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        val hasMatch = profileRules.any { it.trim().startsWith("MATCH,", ignoreCase = true) }
        // Concord passes over a rule whose node cannot carry UDP, and past the last rule it goes
        // direct: this last one refuses instead.
        val rules = (if (hasMatch) profileRules else profileRules + "MATCH,$defaultGroup") + FINAL_RULE
        val profile = buildJsonObject {
            put("proxies", JsonArray(proxies))
            put("proxy-groups", JsonArray(groups))
            config["sub-rules"]?.let { put("sub-rules", it) }
            put("rules", JsonArray(rules.map(::JsonPrimitive)))
        }

        // The browsers come in through their own door; every other part by its login.
        fun inbound(feature: String): String? = when {
            feature == OrbitNet.BROWSER -> "IN-NAME,${OrbitNet.WEB_LISTENER}"
            feature in users -> "IN-USER,$feature"
            else -> null
        }

        fun target(name: String, what: String): String =
            if (name in targets) name else "REJECT".also { warnings += OrbitModuleText.get(R.string.orbit_proxy_msg_group_gone, what, name) }

        val ourRules = ArrayList<String>()
        if (plan.lanDirect) ourRules += lanRules
        plan.rules.forEach { rule ->
            val type = rule.type.uppercase()
            val value = rule.value.trim()
            if (ruleIssue(type, value) != null) {
                warnings += OrbitModuleText.get(R.string.orbit_proxy_msg_bad_rule, rule.value)
                return@forEach
            }
            val to = target(rule.target, OrbitModuleText.get(R.string.orbit_proxy_msg_rule, value))
            val who = rule.feature?.let(::inbound)
            val noResolve = type in ipTypes && !rule.resolve
            val cond = if (noResolve) "$type,$value,no-resolve" else "$type,$value"
            ourRules += when {
                who != null -> "AND,(($who),($cond)),$to"
                noResolve -> "$type,$value,$to,no-resolve"
                else -> "$type,$value,$to"
            }
        }
        plan.featureRoutes.forEach { (feature, route) ->
            val who = inbound(feature)
            if (who != null && feature != PROBE_USER) ourRules += "$who,${target(route, feature)}"
        }

        val overlay = buildJsonObject {
            config.forEach { (key, value) ->
                if (key !in carried) return@forEach
                put(key, when {
                    // The subscription's DNS settings resolve for the proxy; its DNS server
                    // (`listen`) would be one more door, open to the network.
                    key == "dns" && value is JsonObject -> JsonObject(value - "listen")
                    // Read when the proxy starts, never again while it runs: a refresh dropping the
                    // node picked in a group would make the group take its first entry, maybe
                    // DIRECT, before anything could check. A new subscription restarts the proxy.
                    key == "proxy-providers" && value is JsonObject -> JsonObject(value.filterKeys { it !in fileProviders }.mapValues { (_, provider) ->
                        if (provider is JsonObject) JsonObject(provider + ("interval" to JsonPrimitive(0))) else provider
                    })
                    else -> value
                })
            }
            put("mixed-port", JsonPrimitive(port))
            listOf("port", "socks-port", "redir-port", "tproxy-port").forEach { put(it, JsonPrimitive(0)) }
            put("allow-lan", JsonPrimitive(false))
            put("bind-address", JsonPrimitive("127.0.0.1"))
            put("lan-allowed-ips", buildJsonArray { add(JsonPrimitive("127.0.0.1/32")); add(JsonPrimitive("::1/128")) })
            put("authentication", JsonArray(users.filterKeys { it != PROBE_USER }.map { (user, password) -> JsonPrimitive("$user:$password") }))
            put("skip-auth-prefixes", JsonArray(emptyList()))
            put("mode", JsonPrimitive(plan.mode.takeIf { it in setOf("rule", "global", "direct") } ?: "rule"))
            put("log-level", JsonPrimitive("warning"))
            put("external-controller", JsonPrimitive(""))
            put("find-process-mode", JsonPrimitive("off"))
            put("tun", buildJsonObject { put("enable", JsonPrimitive(false)) })
            // The browsers cannot log in to a proxy, so theirs is a door of its own, open on loopback
            // only. The health check has one too: it refuses everything there before any mode or
            // rule is read, so the check never reaches out and means the same in every mode.
            put("listeners", buildJsonArray {
                add(buildJsonObject {
                    put("name", JsonPrimitive(OrbitNet.WEB_LISTENER))
                    put("type", JsonPrimitive("http"))
                    put("listen", JsonPrimitive("127.0.0.1"))
                    put("port", JsonPrimitive(webPort))
                    put("users", JsonArray(emptyList()))
                })
                add(buildJsonObject {
                    put("name", JsonPrimitive(PROBE_LISTENER))
                    put("type", JsonPrimitive("http"))
                    put("listen", JsonPrimitive("127.0.0.1"))
                    put("port", JsonPrimitive(probePort))
                    put("proxy", JsonPrimitive("REJECT"))
                    put("users", buildJsonArray {
                        add(buildJsonObject {
                            put("username", JsonPrimitive(PROBE_USER))
                            put("password", JsonPrimitive(users[PROBE_USER].orEmpty()))
                        })
                    })
                })
            })
            put("rules", JsonArray(ourRules.map(::JsonPrimitive)))
        }
        return Built(profile, overlay, warnings, defaultGroup, defaultGroup.takeIf { !hasMatch })
    }

    /** The last rule of every profile; Concord's note that nothing after a MATCH is reached is about this one. */
    const val FINAL_RULE = "MATCH,REJECT"

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
