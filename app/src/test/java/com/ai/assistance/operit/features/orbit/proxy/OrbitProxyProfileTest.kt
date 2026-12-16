package com.ai.assistance.operit.features.orbit.proxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The profile Orbit hands Concord never leaves a way to go out directly that the user did not ask for. */
class OrbitProxyProfileTest {
    private val users = mapOf("model" to "m".repeat(32), "tool" to "t".repeat(32), "probe" to "p".repeat(32))

    private fun config(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private val subscription = config(
        """
        {"proxies":[{"name":"us-1","type":"ss"},{"name":"jp-1","type":"ss"}],
         "proxy-groups":[{"name":"Auto","type":"select","proxies":["us-1","jp-1"]},{"name":"US","type":"select","proxies":["us-1"]}],
         "rules":["DOMAIN-SUFFIX,cn,DIRECT"],
         "dns":{"enable":true},"tun":{"enable":true},"allow-lan":true,"external-controller":"0.0.0.0:9090",
         "listeners":[{"name":"open","type":"socks","port":7891,"listen":"0.0.0.0"}]}
        """
    )

    private fun rules(json: JsonObject) = json["rules"]!!.jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun unmatchedAddressesGoToTheDefaultGroupAndEmptyGroupsRefuse() {
        val built = OrbitProxyProfile.build(subscription, OrbitProxyPlan(), 20000, 20001, users)
        assertEquals("MATCH,Auto", rules(built.profile).last())
        built.profile["proxy-groups"]!!.jsonArray.forEach {
            assertEquals("REJECT", it.jsonObject["empty-fallback"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun onlyLoopbackDoorsAreOpenWhateverTheSubscriptionSays() {
        val overlay = OrbitProxyProfile.build(subscription, OrbitProxyPlan(), 20000, 20001, users).overlay
        assertEquals(20000, overlay["mixed-port"]!!.jsonPrimitive.content.toInt())
        assertEquals("false", overlay["allow-lan"]!!.jsonPrimitive.content)
        assertEquals("127.0.0.1", overlay["bind-address"]!!.jsonPrimitive.content)
        assertEquals("false", overlay["tun"]!!.jsonObject["enable"]!!.jsonPrimitive.content)
        assertEquals("", overlay["external-controller"]!!.jsonPrimitive.content)
        val listeners = overlay["listeners"]!!.jsonArray
        assertEquals(1, listeners.size)
        assertEquals("127.0.0.1", listeners[0].jsonObject["listen"]!!.jsonPrimitive.content)
        assertEquals(20001, listeners[0].jsonObject["port"]!!.jsonPrimitive.content.toInt())
        // Carried over from the subscription: only what is about resolving, not about doors.
        assertTrue(overlay.containsKey("dns"))
        listOf("port", "socks-port", "redir-port", "tproxy-port").forEach {
            assertEquals(0, overlay[it]!!.jsonPrimitive.content.toInt())
        }
        // Every login has a password; the probe login is refused at once, never sent anywhere.
        assertEquals(users.size, (overlay["authentication"] as JsonArray).size)
        assertEquals("IN-USER,probe,REJECT", rules(overlay).first())
    }

    @Test
    fun userRulesRouteAddressesAndGoneGroupsRefuse() {
        val plan = OrbitProxyPlan(
            rules = listOf(
                OrbitProxyRule("DOMAIN-SUFFIX", "openai.com", "US"),
                OrbitProxyRule("DOMAIN-SUFFIX", "anthropic.com", "Gone"),
                OrbitProxyRule("DOMAIN", "api.example.com", "DIRECT", feature = "tool"),
                OrbitProxyRule("DOMAIN", "bad value", "US"),
            ),
            featureRoutes = mapOf("model" to "US", "browser" to "DIRECT"),
        )
        val built = OrbitProxyProfile.build(subscription, plan, 20000, 20001, users)
        val ours = rules(built.overlay)
        assertTrue("DOMAIN-SUFFIX,openai.com,US" in ours)
        assertTrue("DOMAIN-SUFFIX,anthropic.com,REJECT" in ours)
        assertTrue("AND,((IN-USER,tool),(DOMAIN,api.example.com)),DIRECT" in ours)
        assertTrue("IN-USER,model,US" in ours)
        assertTrue("IN-NAME,${OrbitNet.WEB_LISTENER},DIRECT" in ours)
        assertFalse(ours.any { "bad value" in it })
        assertEquals(2, built.warnings.size)
    }

    @Test
    fun aSubscriptionWithoutGroupsGetsOne() {
        val bare = config("""{"proxies":[{"name":"a","type":"ss"}]}""")
        val built = OrbitProxyProfile.build(bare, OrbitProxyPlan(lanDirect = false), 20000, 20001, users)
        val group = built.profile["proxy-groups"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("Orbit"), group["name"])
        assertEquals("MATCH,Orbit", rules(built.profile).last())
    }

    @Test(expected = OrbitProxyProfile.Invalid::class)
    fun aSubscriptionWithoutNodesIsRefused() {
        OrbitProxyProfile.build(config("""{"proxies":[]}"""), OrbitProxyPlan(), 20000, 20001, users)
    }
}
