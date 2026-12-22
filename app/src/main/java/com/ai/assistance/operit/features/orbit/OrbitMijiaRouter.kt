package com.ai.assistance.operit.features.orbit

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** What is connected to a Xiaomi router, from Xiaomi's router service behind the Mi Home cloud. Read only. */
internal object OrbitMijiaRouter {
    enum class Link { WIRED, WIFI_2_4, WIFI_5, WIFI }

    class Peer(
        val mac: String,
        /** What to call it; empty when nothing tells. */
        val name: String,
        /** The Mi Home device it is, if it is one. */
        val device: OrbitMijiaBox.Device?,
        /** What the router takes it for, in Latin letters: "redmi_phone_^Redmi-K60". */
        val hint: String,
        val link: Link?,
        val ip: String,
        /** Bytes per second. */
        val down: Long, val up: Long,
    )

    /** The devices connected to [router] now; [known] are the account's Mi Home devices. */
    suspend fun peers(client: OrbitMijiaBox.Client, router: OrbitMijiaBox.Device, known: List<OrbitMijiaBox.Device>): List<Peer> {
        val id = router.partner
        val answer = client.whole("/appgateway/third/miwifi/app/s/api/device_list", JSONObject().put("method", "GET").put("params",
            JSONObject().put("routerID", id).put("deviceId", id).put("locale", "zh_CN").put("v", "2").put("refresh", "1")))
        return parse(answer, known)
    }

    internal fun parse(answer: JSONObject, known: List<OrbitMijiaBox.Device>): List<Peer> {
        val list = answer.optJSONArray("devices") ?: throw IllegalStateException("The router's answer has no list of devices")
        val byMac = byMac(known)
        return sorted((0 until list.length()).mapNotNull { list.optJSONObject(it) }.filter { it.optInt("online", 1) == 1 }.mapNotNull { json ->
            val mac = json.optString("mac").trim().ifEmpty { return@mapNotNull null }
            fun text(key: String) = if (json.isNull(key)) "" else json.optString(key).trim()
            val device = byMac[mac.uppercase()]
            val name = text("name")
            // A name of the user's own first; what a device calls itself on the network says less than Mi Home does.
            val own = name.takeIf { it.isNotEmpty() && !it.equals(text("originName"), true) }
            Peer(
                mac = mac, name = own ?: device?.name?.ifEmpty { null } ?: name.ifEmpty { listOf(text("company"), text("product")).filter { it.isNotEmpty() }.distinct().joinToString(" ") },
                device = device,
                hint = listOf(text("model"), text("product"), name).joinToString(" ").lowercase(),
                link = when (json.optInt("connectionType", -1)) {
                    0 -> Link.WIRED
                    1 -> Link.WIFI_2_4
                    2 -> Link.WIFI_5
                    -1 -> null
                    else -> Link.WIFI
                },
                ip = text("ip"), down = json.optLong("dSpeed").coerceAtLeast(0), up = json.optLong("uSpeed").coerceAtLeast(0),
            )
        }.distinctBy { it.mac.uppercase() })
    }

    /**
     * The same from the router's own property, which tells only addresses: `[ "aa:bb:…", … ]`.
     * [before], an older list, still tells what some of them are.
     */
    fun addresses(text: String, known: List<OrbitMijiaBox.Device>, before: List<Peer> = emptyList()): List<Peer>? {
        val list = try {
            JSONArray(text)
        } catch (e: JSONException) {
            return null
        }
        val byMac = byMac(known)
        val old = before.associateBy { it.mac.uppercase() }
        return sorted((0 until list.length()).map { list.optString(it).trim() }.filter { it.isNotEmpty() }.distinctBy { it.uppercase() }.map { mac ->
            val device = byMac[mac.uppercase()]
            val was = old[mac.uppercase()]
            Peer(mac, was?.name?.ifEmpty { null } ?: device?.name.orEmpty(), device, was?.hint.orEmpty(), null, "", 0, 0)
        })
    }

    private fun byMac(known: List<OrbitMijiaBox.Device>) = known.filter { it.mac.isNotEmpty() }.associateBy { it.mac.uppercase() }

    /** Phones and computers before the smart home; the same order every time, so rows do not jump. */
    private fun sorted(peers: List<Peer>) = peers.sortedWith(compareBy({ it.device != null }, { it.name.isEmpty() }, { it.name }, { it.mac }))
}
