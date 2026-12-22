package com.ai.assistance.operit.features.orbit.proxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** No group may go direct unless the user picked DIRECT in it. */
class OrbitProxyPicksTest {
    private class Core(private val groups: String) {
        val picked = ArrayList<Pair<String, String>>()

        fun ask(method: String, params: JsonElement?): JsonElement = when (method) {
            "proxy.groups" -> Json.parseToJsonElement(groups)
            "proxy.select" -> {
                val o = params!!.jsonObject
                picked += (o["group"] as JsonPrimitive).content to (o["proxy"] as JsonPrimitive).content
                JsonObject(emptyMap())
            }
            else -> error(method)
        }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun core(globalNow: String, members: String = """"DIRECT","Node","REJECT"""") = Core(
        """{"groups":[{"name":"GLOBAL","type":"Selector","now":"$globalNow","all":[$members]}],
            "nodes":[{"name":"DIRECT","type":"Direct"},{"name":"Node","type":"Vless"},{"name":"REJECT","type":"Reject"},{"name":"Alias","type":"Direct"}]}"""
    )

    private fun guard(core: Core, saved: Map<String, String>, guarded: String? = "GLOBAL") =
        OrbitProxyPicks(saved, core::ask).guard(guarded)

    @Test
    fun directNobodyPickedIsReplaced() {
        val core = core("DIRECT")
        assertEquals("true", guard(core, emptyMap()).text("safe"))
        assertEquals(listOf("GLOBAL" to "Node"), core.picked)
    }

    @Test
    fun directTheUserPickedStays() {
        val core = core("DIRECT")
        assertEquals("true", guard(core, mapOf("GLOBAL" to "DIRECT")).text("safe"))
        assertEquals(emptyList<Any>(), core.picked)
    }

    @Test
    fun aGoneNodeIsReplacedAndRemembered() {
        val core = core("DIRECT")
        val answer = guard(core, mapOf("GLOBAL" to "Gone"))
        assertEquals("Node", (answer["selection"] as JsonObject).text("GLOBAL"))
        assertEquals(listOf("GLOBAL" to "Node"), core.picked)
    }

    @Test
    fun withoutANodeItRefusesAndWithoutARefusalItIsUnsafe() {
        val refusing = core("DIRECT", """"DIRECT","REJECT"""")
        assertEquals("true", guard(refusing, emptyMap()).text("safe"))
        assertEquals(listOf("GLOBAL" to "REJECT"), refusing.picked)

        val unsafe = guard(core("DIRECT", """"DIRECT""""), emptyMap())
        assertNull(unsafe.text("safe"))
        assertNotNull(unsafe.text("unsafe"))
    }

    @Test
    fun aDirectNodeByAnotherNameIsNotAPick() {
        val core = core("Node", """"Node","Alias"""")
        val answer = OrbitProxyPicks(mapOf("GLOBAL" to "Alias"), core::ask).check("GLOBAL", "GLOBAL", "Alias")
        assertNull(answer.text("safe"))
        assertNotNull(answer.text("unsafe"))
    }

    @Test
    fun aCoreThatDoesNotAnswerIsNoAnswer() {
        assertThrows(IllegalStateException::class.java) {
            OrbitProxyPicks(emptyMap()) { _, _ -> throw IllegalStateException("timeout") }
        }
    }
}
