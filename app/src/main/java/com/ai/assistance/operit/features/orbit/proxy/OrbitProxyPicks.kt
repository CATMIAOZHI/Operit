package com.ai.assistance.operit.features.orbit.proxy

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * The groups of the running core as one reading of `proxy.groups`, with what it takes to keep
 * them from going direct where the user did not choose it. [saved] are the user's picks; [ask]
 * calls the core. Runs in the proxy process, beside the core: a large subscription's groups and
 * nodes are read there at every health check, and only the outcome goes to the app.
 */
internal class OrbitProxyPicks(
    private val saved: Map<String, String>,
    private val ask: (method: String, params: JsonElement?) -> JsonElement,
) {
    /** No way out but direct ones the user did not pick. */
    private class Unsafe(message: String) : Exception(message)

    private class Group(val name: String, val selectable: Boolean, var now: String?, val members: List<String>)

    private val groups: List<Group>
    private val byName: Map<String, Group>
    /** Each node's type as Concord tells it ("Direct", "Reject", "Vless"...): any name may be a direct one. */
    private val kinds: Map<String, String>
    /** The picks made by [secure], for the user to be told. */
    private val made = ArrayList<String>()
    /** Whether any group was switched here, a refusal too. */
    private var switched = false

    init {
        val answer = ask("proxy.groups", null) as? JsonObject
        groups = (answer?.get("groups") as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>().mapNotNull { group ->
                val type = group["type"]?.text().orEmpty()
                Group(
                    name = group["name"]?.text() ?: return@mapNotNull null,
                    selectable = type.equals("Selector", ignoreCase = true) || type.equals("select", ignoreCase = true),
                    now = group["now"]?.text(),
                    members = (group["all"] as? JsonArray).orEmpty().mapNotNull { it.text() },
                )
            }
        byName = groups.associateBy { it.name }
        kinds = (answer?.get("nodes") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { node ->
            (node["name"]?.text() ?: return@mapNotNull null) to node["type"]?.text().orEmpty()
        }.toMap()
    }

    /** A way out that is not a proxy: Concord's own DIRECT, or a node of a direct kind by any name. */
    private fun direct(member: String): Boolean =
        kinds[member]?.let { it in DIRECT_KINDS } ?: (member.uppercase() in BUILTIN_TARGETS && member.uppercase() !in REFUSING)

    /**
     * The user picked going direct in [group]: Concord's own DIRECT, which no profile can
     * redefine. A pick is remembered by name only, and a node of that name may since have
     * become a direct one; so another direct node never counts as chosen.
     */
    private fun userDirect(group: Group, now: String): Boolean =
        now == "DIRECT" && saved[group.name] == now

    private fun refusing(member: String): Boolean =
        kinds[member]?.let { it in REFUSING_KINDS } ?: (member.uppercase() in REFUSING)

    /**
     * Whether sending to [member] never goes direct unless the user picked DIRECT on the way:
     * a node, a refusal, a picking group whose pick is safe, or a group that picks by itself
     * (url-test, fallback, load-balance) whose every member is, since it may take any of them.
     */
    private fun safe(member: String, depth: Int = 0): Boolean {
        if (depth > 10) return false
        val group = byName[member]
        if (group == null) {
            if (refusing(member)) return true
            // A name Concord does not list as a node or group is refused by it.
            return !direct(member)
        }
        if (!group.selectable) return group.members.all { safe(it, depth + 1) }
        val now = group.now ?: return false
        // The user picked this direct way here: theirs to choose.
        if (byName[now] == null && direct(now)) return userDirect(group, now)
        return safe(now, depth + 1)
    }

    /** A member that is a real, safe way out: a proxy node, or a group that safely ends at one. */
    private fun usable(group: Group): String? = group.members.firstOrNull { member ->
        if (byName[member] != null) safe(member) else kinds[member]?.let { it !in DIRECT_KINDS && it !in REFUSING_KINDS } == true
    }

    private fun select(group: Group, member: String) {
        switched = true
        ask("proxy.select", buildJsonObject { put("group", group.name); put("proxy", member) })
        group.now = member
    }

    /** The group refuses (REJECT); false when it has no such member. */
    private fun refuse(group: Group): Boolean {
        if (group.now?.let { byName[it] == null && refusing(it) } == true) return true
        val reject = group.members.firstOrNull { byName[it] == null && refusing(it) } ?: return false
        select(group, reject)
        return true
    }

    /**
     * Makes [member] safe by picking in the picking groups on its way (for now, not
     * remembered): a pick the user made is kept when what is under it can be made safe, else
     * the group takes its first safe member, else refuses. False when that cannot be done.
     */
    private fun secure(member: String, depth: Int = 0): Boolean {
        if (safe(member)) return true
        val group = byName[member] ?: return false
        if (!group.selectable || depth > 10) return false
        val now = group.now ?: return false
        if (saved[group.name] != null && byName[now] != null && secure(now, depth + 1)) return true
        val instead = usable(group)
        if (instead != null) {
            select(group, instead)
            made += instead
            return true
        }
        return refuse(group)
    }

    /**
     * - A node picked in a group that the subscription no longer has: Concord would take the
     *   group's first entry, which may be DIRECT. Its first safe node is picked, to be remembered
     *   (`selection`); with none, the group refuses (REJECT) until the user picks again.
     * - Global mode: [guarded] is GLOBAL, which through the picks on its way must be [safe]; else
     *   picks are made so it is ([secure]). Rule mode: the same for the group Orbit's own last
     *   rule sends unmatched traffic to; the subscription's own rules are its choice.
     * Answers `safe` with `warnings` to tell the user, or `unsafe` with why it cannot be made so;
     * `switched` when any group now goes another way.
     */
    fun guard(guarded: String?): JsonObject {
        val next = saved.toMutableMap()
        val warnings = ArrayList<String>()
        var repicked = false
        val unsafe = try {
            groups.filter { it.selectable }.forEach { group ->
                val wanted = saved[group.name] ?: return@forEach
                // Still there, and still what was picked: a proxy, or DIRECT itself.
                if (wanted in group.members && (wanted == "DIRECT" || byName[wanted] != null || !direct(wanted))) return@forEach
                val instead = usable(group)
                if (instead != null) {
                    select(group, instead)
                    next[group.name] = instead
                    warnings += OrbitModuleText.get(R.string.orbit_proxy_msg_pick_replaced, group.name, wanted, instead)
                } else {
                    // Remembered as it was: the group refuses until the user picks or the node comes back.
                    val why = OrbitModuleText.get(R.string.orbit_proxy_msg_pick_gone, group.name, wanted)
                    if (group.now?.let(::refusing) != true) warnings += why
                    if (!refuse(group)) throw Unsafe(why)
                }
            }
            repicked = next != saved
            if (guarded != null) {
                if (byName[guarded] == null || !secure(guarded)) throw Unsafe(OrbitModuleText.get(R.string.orbit_proxy_msg_global_no_node))
                made.forEach { warnings += OrbitModuleText.get(R.string.orbit_proxy_msg_global_direct, it) }
            }
            null
        } catch (e: Unsafe) {
            e.message.orEmpty()
        }
        return buildJsonObject {
            if (repicked) put("selection", JsonObject(next.mapValues { JsonPrimitive(it.value) }))
            put("switched", switched)
            if (unsafe != null) {
                put("unsafe", unsafe)
            } else {
                put("safe", true)
                put("warnings", JsonArray(warnings.map(::JsonPrimitive)))
            }
        }
    }

    /**
     * Before [node] is picked in [group] ([saved] already has it so): what GLOBAL (global mode) or
     * Orbit's fallback (rule mode), [guarded], would then reach is made safe under [node] (its own
     * picks, not the user's), or the pick is refused.
     */
    fun check(guarded: String?, group: String, node: String): JsonObject {
        val refused = buildJsonObject { put("unsafe", OrbitModuleText.get(R.string.orbit_proxy_msg_pick_unsafe, node)) }
        val fine = buildJsonObject { put("safe", true) }
        // Going direct is picked as DIRECT itself: a direct node of another name would not count
        // as the user's choice later and be taken back.
        if (node != "DIRECT" && byName[node] == null && direct(node)) return refused
        if (guarded == null) return fine
        byName[group]?.now = node
        return if (safe(guarded) || (secure(node) && safe(guarded))) fine else refused
    }

    private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

    companion object {
        /** The proxy process's methods answered by [guard] and [check]. */
        const val GUARD = "orbit.guardPicks"
        const val CHECK = "orbit.checkPick"

        private val BUILTIN_TARGETS = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE")
        private val REFUSING = setOf("REJECT", "REJECT-DROP")
        val DIRECT_KINDS = setOf("Direct", "Pass", "PassRule", "Compatible", "Dns", "Rematch")
        val REFUSING_KINDS = setOf("Reject", "RejectDrop")

        /** Answers [GUARD] or [CHECK] with what the app sent and [ask] for the core. */
        fun answer(method: String, params: JsonObject, ask: (String, JsonElement?) -> JsonElement): JsonObject {
            fun text(key: String) = (params[key] as? JsonPrimitive)?.contentOrNull
            val saved = (params["saved"] as? JsonObject ?: throw IllegalArgumentException("No picks"))
                .mapNotNull { (group, node) -> (node as? JsonPrimitive)?.contentOrNull?.let { group to it } }.toMap()
            val picks = OrbitProxyPicks(saved, ask)
            return if (method == CHECK) {
                picks.check(text("guarded"), text("group") ?: throw IllegalArgumentException("No group"), text("node") ?: throw IllegalArgumentException("No node"))
            } else {
                picks.guard(text("guarded"))
            }
        }
    }
}
