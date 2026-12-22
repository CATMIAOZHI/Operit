package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.core.tools.OrbitConnectorPackages
import com.ai.assistance.operit.ui.permissions.PermissionLevel
import com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

class OrbitMijiaTest {
    private fun prop(iid: Int, key: String, format: String, extra: String = "", access: String = "\"read\",\"write\"") =
        """{"iid":$iid,"type":"urn:miot-spec-v2:property:$key:00000006:x-1:1","description":"$key","format":"$format","access":[$access]$extra}"""

    private fun spec(kind: String, words: JSONObject? = null) = OrbitMijiaSpec.parse(JSONObject("""
        {"type":"urn:miot-spec-v2:device:$kind:0000A001:x-1:1","services":[
          {"iid":1,"type":"urn:miot-spec-v2:service:device-information:00007801:x-1:1","properties":[${prop(1, "model", "string")}]},
          {"iid":2,"type":"urn:miot-spec-v2:service:$kind:00007802:x-1:1","description":"Main","properties":[
            ${prop(1, "on", "bool")},
            ${prop(2, "brightness", "uint8", ""","unit":"percentage","value-range":[1,100,1]""")},
            ${prop(3, "mode", "uint8", ""","value-list":[{"value":0,"description":"Cool"},{"value":2,"description":"Heat"}]""")},
            ${prop(4, "target-temperature", "float", ""","value-range":[16,30,0.5]""")},
            ${prop(5, "temperature", "float", "", "\"read\"")},
            ${prop(6, "raw", "uint8")}],
           "actions":[{"iid":1,"type":"urn:miot-spec-v2:action:start:00002811:x-1:1","description":"Start","in":[2],"out":[]},
                      {"iid":2,"type":"urn:miot-spec-v2:action:stop:00002812:x-1:1","description":"Stop","in":[],"out":[]}]},
          {"iid":3,"type":"urn:miot-spec-v2:service:indicator-light:00007803:x-1:1","description":"Indicator","properties":[${prop(1, "on", "bool")}]}
        ]}"""), words)

    private fun device(did: String, name: String, room: String = "") =
        OrbitMijiaBox.Device(did, name, "x.1", "urn:miot-spec-v2:device:light:0000A001:x-1:1", true, "家", room)

    @Test
    fun `requests are coded as the cloud expects`() {
        // RC4 with 1024 bytes dropped: the RFC 6229 stream of key 0102030405 at offset 1024.
        val key = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4, 5))
        val stream = OrbitMijiaCloud.rc4(key, ByteArray(16)).joinToString("") { "%02x".format(it) }
        assertEquals("30abbcc7c20b01609f23ee2d5f6bb7df", stream)

        val secret = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
        val nonce = Base64.getEncoder().encodeToString(ByteArray(12) { 7 })
        val signed = OrbitMijiaCloud.signedNonce(secret, nonce)
        val form = OrbitMijiaCloud.signedForm("/x", "{\"a\":\"灯\"}", signed, secret, nonce)
        assertEquals(listOf("data", "rc4_hash__", "signature", "ssecurity", "_nonce"), form.map { it.first })
        assertEquals("{\"a\":\"灯\"}", String(OrbitMijiaCloud.rc4(signed, Base64.getDecoder().decode(form[0].second))))

        // Answers come coded, coded and zipped, or plain; anything else is refused.
        val body = "{\"code\":0,\"result\":\"好\"}"
        fun coded(bytes: ByteArray) = Base64.getEncoder().encodeToString(OrbitMijiaCloud.rc4(signed, bytes))
        val zipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(body.toByteArray()) } }.toByteArray()
        for (answer in listOf(coded(body.toByteArray()), coded(zipped), body)) {
            assertEquals("好", OrbitMijiaCloud.answer(answer, signed)?.getString("result"))
        }
        assertNull(OrbitMijiaCloud.answer("<html>", signed))
    }

    @Test
    fun `a session only goes to Xiaomi's own addresses`() {
        assertNotNull(OrbitMijiaCloud.xiaomiUrl("https://sts.api.mijia.tech/mijia/sts?a=1"))
        assertNotNull(OrbitMijiaCloud.xiaomiUrl("https://c3.lp.account.xiaomi.com/lp/s?k=1"))
        assertNull(OrbitMijiaCloud.xiaomiUrl("http://account.xiaomi.com/"))
        assertNull(OrbitMijiaCloud.xiaomiUrl("https://account.xiaomi.com.evil.com/"))
        assertNull(OrbitMijiaCloud.xiaomiUrl("https://evilxiaomi.com/"))
        assertEquals(mapOf("serviceToken" to "a=b"),
            OrbitMijiaCloud.cookies(listOf("serviceToken=a=b; path=/", "old=EXPIRED; path=/", "none=; path=/")))
    }

    @Test
    fun `values are checked against what the device takes`() {
        val words = JSONObject("""{"service:002":"空调","service:002:property:001":"开关","service:002:property:003:valuelist:001":"制热"}""")
        val spec = spec("air-conditioner", words)
        assertTrue(spec.props.none { it.key == "model" })
        // "on" is the air conditioner's, not its indicator light's.
        assertEquals("2.1", spec.prop("on").id)
        assertEquals("2.1", spec.prop("开关").id)
        assertEquals(true, spec.prop("2.1").value("开"))
        assertEquals(2L, spec.prop("mode").value("制热"))
        assertEquals(2L, spec.prop("mode").value("Heat"))
        assertEquals("制热", spec.prop("mode").show(2L, false))
        assertEquals(26.5, spec.prop("target_temperature").value(26.5))
        assertEquals(50L, spec.prop("brightness").value(50))
        for ((key, bad) in listOf("mode" to 1, "brightness" to 101, "brightness" to 1.5, "target-temperature" to 26.3, "on" to "maybe",
            "raw" to -1, "raw" to 256, "raw" to "18446744073709551617")) {
            assertTrue("$key=$bad", runCatching { spec.prop(key).value(bad) }.isFailure)
        }
        val only = listOf(device("1", "空调") to spec)
        assertTrue(runCatching { OrbitMijiaBox.planSet(only, JSONObject("{\"temperature\":20}"), false) }.isFailure)
        assertTrue(runCatching { OrbitMijiaBox.planSet(only, JSONObject("{\"on\":true,\"2.1\":false}"), false) }.isFailure)
        assertTrue(runCatching { OrbitMijiaBox.planRun(only[0].first, spec, "start", JSONArray(), false) }.isFailure)
        assertEquals("[50]", OrbitMijiaBox.planRun(only[0].first, spec, "start", JSONArray("[50]"), false)
            .requests.getJSONObject(0).getJSONArray("in").toString())
    }

    @Test
    fun `locks and stoves ask first, lights do not`() {
        fun set(kind: String, values: String) = OrbitMijiaBox.planSet(listOf(device("1", "d") to spec(kind)), JSONObject(values), false).guarded
        fun run(kind: String, action: String, inputs: String) =
            OrbitMijiaBox.planRun(device("1", "d"), spec(kind), action, JSONArray(inputs), false).guarded
        assertFalse(set("light", "{\"on\":true}"))
        assertFalse(run("vacuum", "start", "[1]"))
        assertTrue(set("lock", "{\"on\":false}"))
        assertTrue(set("camera", "{\"on\":false}"))
        assertTrue(set("oven", "{\"on\":true}"))
        assertFalse(set("oven", "{\"on\":false}"))
        assertTrue(set("oven", "{\"on\":false,\"brightness\":5}"))
        assertTrue(run("oven", "start", "[1]"))
        assertFalse(run("oven", "stop", "[]"))
        // One guarded device among several puts all of them on the card.
        assertTrue(OrbitMijiaBox.planSet(listOf(device("1", "a") to spec("light"), device("2", "b") to spec("lock")),
            JSONObject("{\"on\":true}"), false).guarded)
    }

    @Test
    fun `devices are found by id, name or several ids`() {
        val devices = listOf(device("1", "台灯", "卧室"), device("2", "台灯", "书房"), device("3", "主灯, 大", "客厅"))
        assertEquals("1", OrbitMijiaBox.pick(devices, "卧室台灯", true).single().did)
        assertEquals("3", OrbitMijiaBox.pick(devices, "主灯, 大", true).single().did)
        assertEquals("3", OrbitMijiaBox.pick(devices, "主灯", false).single().did)
        assertEquals(listOf("1", "2"), OrbitMijiaBox.pick(devices, "1,2", true).map { it.did })
        assertTrue(runCatching { OrbitMijiaBox.pick(devices, "台灯", false) }.exceptionOrNull()!!.message!!.contains("did 2"))
        assertTrue(runCatching { OrbitMijiaBox.pick(devices, "1,9", true) }.isFailure)
        // Part of a name is enough to read a device, never to change it.
        assertTrue(runCatching { OrbitMijiaBox.pick(devices, "主灯", true) }.isFailure)
        // Two readings of one name are not guessed between, and ids win over a device named like a list of them.
        val tricky = listOf(device("1", "灯", "卧室"), device("2", "卧室灯", "客厅"), device("4", "1,2"))
        assertTrue(runCatching { OrbitMijiaBox.pick(tricky, "卧室灯", true) }.isFailure)
        assertTrue(runCatching { OrbitMijiaBox.pick(tricky, "卧室灯", false) }.isFailure)
        assertEquals(listOf("1", "2"), OrbitMijiaBox.pick(tricky, "1,2", true).map { it.did })
        // A card tells devices of the same name apart.
        val twins = OrbitMijiaBox.marked(listOf(device("1", "摄像头", "客厅"), device("2", "摄像头", "客厅"), device("3", "灯", "客厅")))
        assertEquals(listOf("家 · 客厅 · 摄像头 (1)", "家 · 客厅 · 摄像头 (2)", "家 · 客厅 · 灯"), twins.map { it.full })
        assertEquals(listOf("on"), OrbitMijiaBox.narrowed(listOf("on", "mode-one", "ion"), listOf("on")) { listOf(it) })
        val home = OrbitMijiaBox.parseHomes(JSONObject(
            """{"homelist":[{"id":"5","uid":99,"name":"家","roomlist":[{"name":"客厅","dids":["7"]}]}]}""")).single()
        assertEquals("客厅", home.rooms["7"])
    }

    @Test
    fun `each change is reported as the device answered it`() {
        fun told(plan: OrbitMijiaBox.Plan, answers: List<JSONObject>) = OrbitMijiaBox.outcome(plan, OrbitMijiaBox.codes(plan, answers).map { OrbitMijiaBox.State(it) })
        val plan = OrbitMijiaBox.planSet(listOf(device("1", "a") to spec("light"), device("2", "b") to spec("light"), device("3", "c") to spec("light")),
            JSONObject("{\"on\":true}"), false)
        val restored = OrbitMijiaBox.Plan.from(plan.toJson())
        val outcome = told(restored, listOf(
            JSONObject("""{"did":"2","siid":2,"piid":1,"code":-704042011}"""), JSONObject("""{"did":"1","siid":2,"piid":1,"code":0}""")))
        assertEquals(1, outcome.getJSONArray("done").length())
        assertEquals("The device is offline", outcome.getJSONArray("failed").getJSONObject(0).getString("reason"))
        // Silence is neither success nor failure.
        assertTrue(outcome.getJSONArray("unknown").getJSONObject(0).getString("change").contains("c"))
        // What only the gateway took is told apart, by device.
        val half = told(restored, listOf(
            JSONObject("""{"did":"1","siid":2,"piid":1,"code":0}"""), JSONObject("""{"did":"2","siid":2,"piid":1,"code":1}""")))
        assertEquals(1, half.getJSONArray("done").length())
        assertTrue(half.getJSONArray("sent").getJSONObject(0).getString("change").contains("b"))
        // Nor is an answer without a code, for a property or an action.
        val vague = told(restored, listOf(JSONObject("""{"did":"1","siid":2,"piid":1}""")))
        assertEquals(3, vague.getJSONArray("unknown").length())
        val action = OrbitMijiaBox.planRun(device("1", "a"), spec("light"), "stop", JSONArray(), false)
        assertEquals(1, told(action, listOf(JSONObject())).getJSONArray("unknown").length())
        assertNull(OrbitMijiaCloud.codeOf(JSONObject("{\"code\":0.5}")))
        assertNull(OrbitMijiaCloud.codeOf(JSONObject("{\"code\":null}")))
        assertEquals(0L, OrbitMijiaCloud.codeOf(JSONObject("{\"code\":\"0\"}")))
        // The HTTP client may not send a command again by itself.
        assertTrue(OrbitMijiaCloud.Once(okhttp3.FormBody.Builder().add("a", "b").build()).isOneShot())
    }

    @Test
    fun `a change on its way is told as done once the device shows it`() = runBlocking {
        val plan = OrbitMijiaBox.planSet(listOf(device("1", "a") to spec("light"), device("2", "b") to spec("light"), device("3", "c") to spec("light")),
            JSONObject("{\"on\":true}"), false)
        fun names(states: List<OrbitMijiaBox.State>): List<String> = OrbitMijiaBox.outcome(plan, states).let { told ->
            listOf("a", "b", "c").map { name ->
                told.keys().asSequence().single { key -> told.getJSONArray(key).let { all ->
                    (0 until all.length()).any { all.getJSONObject(it).getString("change").contains(" · $name：") }
                } }
            }
        }
        val asked = mutableListOf<List<String>>()
        // One on its way, one that gave no answer in time, one offline.
        val states = OrbitMijiaBox.watched(plan, listOf(1L, -704053036L, -704042011L)) { left ->
            asked += left.map { it.getString("did") }
            // The second bulb still tells its old state at first.
            mapOf("1" to mapOf("2.1" to true), "2" to mapOf("2.1" to (asked.size > 1)))
        }
        assertEquals(listOf("done", "done", "failed"), names(states))
        assertEquals(listOf(listOf("1", "2"), listOf("2")), asked)
        // Not readable, or the connection gone.
        assertEquals(listOf("sent", "unknown", "done"), names(OrbitMijiaBox.watched(plan, listOf(1L, null, 0L)) { emptyMap() }))
        assertEquals(listOf("sent", "unknown", "done"), names(OrbitMijiaBox.watched(plan, listOf(1L, null, 0L)) { null }))
        // A slow reading does not hold the answer up, and what was seen before it stays.
        var readings = 0
        val slow = OrbitMijiaBox.watched(plan, listOf(1L, 1L, 0L), limit = 1_000) {
            if (readings++ > 0) kotlinx.coroutines.delay(60_000)
            mapOf("1" to mapOf("2.1" to true), "2" to mapOf("2.1" to false))
        }
        assertEquals(listOf("done", "unchanged", "done"), names(slow))
        val still = OrbitMijiaBox.outcome(plan, slow).getJSONArray("unchanged").getJSONObject(0)
        assertTrue(still.getBoolean("wanted"))
        assertFalse(still.getBoolean("reads"))
    }

    @Test
    fun `the connector is found and its tools keep their rules`() {
        assertEquals("mijia", OrbitConnectorCatalog.search("米家").first().id)
        assertEquals("mijia", OrbitConnectorCatalog.search("mi home").first().id)
        for (tool in listOf("orbit_mijia:home", "orbit_mijia:control")) {
            assertFalse(OrbitConnectorSend.confirmsEach(tool))
            assertEquals(PermissionLevel.ALLOW, orbitDefaultPermissionLevel(tool, false) { false })
        }
        assertTrue(OrbitConnectorSend.confirmsEach("orbit_mijia:control_confirm"))
        assertEquals(PermissionLevel.ASK, orbitDefaultPermissionLevel("orbit_mijia:control_confirm", true) { false })
        assertNotNull(OrbitConnectorPackages.specForCanonical("orbit_mijia_control_confirm")?.runApproved)
        assertTrue(OrbitMijiaSpec.validType("urn:miot-spec-v2:device:light:0000A001:yeelink-lamp4:1"))
        assertFalse(OrbitMijiaSpec.validType("urn:miot-spec-v2:device:light:0000A001:x&type=1:1"))
    }
}
