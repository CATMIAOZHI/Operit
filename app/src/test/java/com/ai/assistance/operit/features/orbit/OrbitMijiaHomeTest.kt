package com.ai.assistance.operit.features.orbit

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitMijiaHomeTest {
    private fun prop(iid: Int, key: String, format: String = "bool", extra: String = "", access: String = "\"read\",\"write\"", from: String = "miot-spec-v2") =
        """{"iid":$iid,"type":"urn:$from:property:$key:00000006:x-1:1","description":"$key","format":"$format","access":[$access]$extra}"""
    private fun service(iid: Int, key: String, vararg props: String) =
        """{"iid":$iid,"type":"urn:miot-spec-v2:service:$key:00007802:x-1:1","description":"$key","properties":[${props.joinToString(",")}]}"""
    private fun type(kind: String) = "urn:miot-spec-v2:device:$kind:0000A001:x-$kind:1"
    private fun spec(kind: String, vararg services: String) =
        OrbitMijiaSpec.parse(JSONObject("""{"type":"${type(kind)}","services":[${services.joinToString(",")}]}"""), null)
    private fun device(did: String, kind: String, name: String, room: String = "客厅", online: Boolean? = true) =
        OrbitMijiaBox.Device(did, name, "x.1", type(kind), online, "家", room, homeId = "1")
    private fun tile(spec: OrbitMijiaSpec, device: OrbitMijiaBox.Device) = OrbitMijiaHome.tiles(listOf(device), mapOf(device.type to spec)).single()

    private val light = spec("light",
        service(2, "light", prop(1, "on"), prop(2, "brightness", "uint8", ""","unit":"percentage","value-range":[1,100,1]""")),
        service(3, "indicator-light", prop(1, "on")))
    private val wall = spec("switch", service(2, "switch", prop(1, "on")), service(3, "switch", prop(1, "on")), service(4, "indicator-light", prop(1, "on")))
    private val conditioner = spec("air-conditioner", service(2, "air-conditioner", prop(1, "on")),
        service(4, "environment", prop(1, "temperature", "float", ""","unit":"celsius"""", "\"read\"")))
    private val curtain = spec("curtain", service(2, "curtain",
        prop(1, "motor-control", "uint8", ""","value-list":[{"value":0,"description":"Pause"},{"value":1,"description":"Open"},{"value":2,"description":"Close"}]""", "\"write\""),
        prop(2, "current-position", "uint8", ""","value-range":[0,100,1]""", "\"read\"")))

    @Test
    fun `each key of a wall switch is a card of its own`() {
        val devices = listOf(device("7", "switch", "墙壁开关"), device("7.s3", "switch", "射灯", "卧室"), device("9.s2", "switch", "孤儿"))
        val tiles = OrbitMijiaHome.tiles(devices, mapOf(type("switch") to wall))
        // The key the user named is shown so, in its own room; the other one by its number.
        assertEquals(listOf("墙壁开关 · switch 1", "射灯"), tiles.take(2).map { it.name })
        assertEquals(listOf("客厅", "卧室"), tiles.take(2).map { it.room })
        // Both keys are switched through the switch itself.
        assertEquals(listOf("7", "7"), tiles.take(2).map { it.device.did })
        assertEquals(listOf("2.1", "3.1"), tiles.take(2).map { it.switch?.id })
        // A key whose switch is not listed stays.
        assertTrue(tiles.any { it.device.did == "9.s2" })
        assertEquals(tiles.size, tiles.map { it.key }.distinct().size)
        // Before its description is read, a switch is one card.
        assertEquals(1, OrbitMijiaHome.tiles(devices.take(2), emptyMap()).size)
    }

    @Test
    fun `the button switches the device, not its indicator`() {
        assertEquals("2.1", tile(light, device("1", "light", "灯")).switch?.id)
        val sensor = spec("motion-sensor", service(3, "indicator-light", prop(1, "on")))
        assertNull(tile(sensor, device("1", "motion-sensor", "人体")).switch)
        // What the maker added on its own is not taken for the device's switch.
        val odd = spec("speaker", service(2, "other", prop(1, "on", from = "maker-spec")))
        assertNull(tile(odd, device("1", "speaker", "音箱")).switch)
        assertFalse(odd.props.single().standard)
        // A curtain goes by its motor or, better, to a position.
        assertEquals("2.1" to 2L, OrbitMijiaHome.curtainMove(curtain, false)!!.let { it.first.id to it.second })
        val placed = spec("curtain", service(2, "curtain", prop(3, "target-position", "uint8", ""","value-range":[0,100,1]""")))
        assertEquals("2.3" to 100L, OrbitMijiaHome.curtainMove(placed, true)!!.let { it.first.id to it.second })
        // Steps that miss the end stop at the last one before it.
        val coarse = spec("curtain", service(2, "curtain", prop(3, "target-position", "uint8", ""","value-range":[0,100,3]""")))
        assertEquals(99L, OrbitMijiaHome.curtainMove(coarse, true)!!.second)
    }

    @Test
    fun `the sums count what is there`() {
        val devices = listOf(device("1", "light", "灯"), device("2", "light", "灯2", online = false), device("3", "air-conditioner", "空调"),
            device("4", "curtain", "窗帘"), device("5", "switch", "开关"))
        val tiles = OrbitMijiaHome.tiles(devices, listOf(light, conditioner, curtain, wall).associateBy { it.type })
        val values = mapOf("1" to mapOf<String, Any>("2.1" to true), "2" to mapOf<String, Any>("2.1" to true),
            "3" to mapOf<String, Any>("2.1" to true, "4.1" to 21.299999), "4" to mapOf<String, Any>("2.2" to 0),
            "5" to mapOf<String, Any>("2.1" to true, "3.1" to true))
        fun ids(sum: OrbitMijiaHome.Sum) = tiles.filter { OrbitMijiaHome.counts(sum, it, values[it.device.did]) }.map { it.device.did }
        assertEquals(listOf("1"), ids(OrbitMijiaHome.Sum.LIGHTS))
        assertEquals(listOf("3"), ids(OrbitMijiaHome.Sum.RUNNING))
        assertEquals(listOf("4"), ids(OrbitMijiaHome.Sum.CURTAINS))
        assertEquals(false, tiles.first { it.device.did == "4" }.on(values["4"]))
        assertEquals(21.299999 to 21.299999, OrbitMijiaHome.range(OrbitMijiaHome.Sum.TEMPERATURE, tiles, values))
        assertNull(OrbitMijiaHome.range(OrbitMijiaHome.Sum.HUMIDITY, tiles, values))
        val temperature = conditioner.prop("temperature")
        assertEquals("21.3℃", temperature.show(OrbitMijiaHome.rounded(21.299999), false))
        assertEquals("20℃", temperature.show(OrbitMijiaHome.rounded(20.0), false))
    }

    @Test
    fun `a slider only gives what the device takes`() {
        val warm = spec("heater", service(2, "heater", prop(1, "target-temperature", "float", ""","value-range":[16,28.2,0.5]"""),
            prop(2, "level", "uint8", ""","value-range":[0,255,0]"""))).props
        assertEquals(20.5, OrbitMijiaHome.snapped(warm[0], 20.4f))
        // Never past the last step, even when the top itself is not one.
        assertEquals(28.0, OrbitMijiaHome.snapped(warm[0], 28.2f))
        assertEquals(16.0, OrbitMijiaHome.snapped(warm[0], 3f))
        assertEquals(13L, OrbitMijiaHome.snapped(warm[1], 12.6f))
        // A range the format cannot hold offers nothing instead of failing.
        val odd = spec("heater", service(2, "heater", prop(1, "level", "uint8", ""","value-range":[300,400,1]"""))).props.single()
        assertNull(OrbitMijiaHome.snapped(odd, 350f))
    }

    @Test
    fun `a reading does not undo what the user just switched`() {
        val shown = mapOf<String, Any>("2.1" to true, "2.2" to 50, "9.9" to "kept")
        assertEquals(mapOf<String, Any>("2.1" to true, "2.2" to 60, "9.9" to "kept"),
            OrbitMijiaHome.settled(shown, setOf("2.1", "2.2"), mapOf("2.1" to false, "2.2" to 60)) { it == "2.1" })
        // Asked for without an answer: no longer known, unless just changed; what was not asked for stays.
        assertEquals(mapOf<String, Any>("2.1" to true, "2.3" to 1),
            OrbitMijiaHome.settled(mapOf("2.1" to true, "2.2" to 40, "2.3" to 1), setOf("2.1", "2.2"), emptyMap()) { it == "2.1" })
    }

    @Test
    fun `lights are all off only when each is known to be`() {
        assertEquals(true, OrbitMijiaHome.lit(listOf(null, true)))
        assertNull(OrbitMijiaHome.lit(listOf(false, null)))
        assertEquals(false, OrbitMijiaHome.lit(listOf(false, false)))
    }

    @Test
    fun `refused changes go back to what the device last confirmed`() {
        val edits = OrbitMijiaHome.Edits(hold = 100)
        // Off; the user taps on, then off again, and both are refused.
        edits.begin("a", false)
        edits.begin("a", true)
        assertNull(edits.end("a", true, taken = false, now = 10))
        assertFalse(edits.accepts("a", 11))
        assertEquals(false, edits.end("a", false, taken = false, now = 20)!!.value)
        // On is taken, the off after it is not: it is on.
        edits.begin("a", false)
        edits.begin("a", true)
        assertNull(edits.end("a", true, taken = true, now = 1_000))
        assertEquals(true, edits.end("a", false, taken = false, now = 1_010)!!.value)
        // A reading that began before the device had time to follow is not believed, however late it ends.
        assertFalse(edits.accepts("a", 1_099))
        assertTrue(edits.accepts("a", 1_100))
        assertTrue(edits.accepts("never changed", 0))
    }

    @Test
    fun `lights switched together are sent as one change`() {
        val change = listOf("1", "2").map { OrbitMijiaBox.Change(device(it, "light", "灯$it"), light, listOf(light.prop("2.1") to false)) }
        val plan = OrbitMijiaBox.planOf(change, false)
        assertFalse(plan.guarded)
        assertEquals(2, plan.requests.length())
        assertEquals(listOf(0L, null), OrbitMijiaBox.codes(plan, listOf(JSONObject("""{"did":"1","siid":2,"piid":1,"code":0}"""))))
    }

    @Test
    fun `a lamp with a scale of its own still shows a percentage`() {
        val mesh = spec("light", service(2, "light", prop(2, "brightness", "uint16", ""","unit":"percentage","value-range":[1,65535,1]"""))).props.single()
        assertEquals("100%", mesh.show(65535, false))
        assertEquals("50%", mesh.show(32768L, false))
        // Lit, however little, is not 0.
        assertEquals("1%", mesh.show(1, false))
        assertEquals("60%", light.prop("brightness").show(60, false))
    }

    @Test
    fun `an alarm clock or a lamp inside is not the device's switch`() {
        val speaker = spec("speaker", service(2, "speaker"), service(6, "clock", prop(1, "on")))
        assertNull(tile(speaker, device("1", "speaker", "音箱")).switch)
        val airer = spec("airer", service(2, "airer"), service(3, "light", prop(1, "on")))
        assertNull(tile(airer, device("1", "airer", "晾衣机")).switch)
    }

    @Test
    fun `names Xiaomi left untranslated are Chinese all the same`() {
        val body = JSONObject("""{"type":"${type("curtain")}","services":[{"iid":2,"type":"urn:miot-spec-v2:service:curtain:00007816:x-1:1","description":"","properties":[
            {"iid":1,"type":"urn:miot-spec-v2:property:motor-control:00000038:x-1:1","description":"Motor Control","format":"uint8","access":["write"],"value-list":[{"value":1,"description":"Open"},{"value":2,"description":"Level3"},{"value":3,"description":"Odd One"}]},
            {"iid":2,"type":"urn:x-spec:property:odd:00000001:x-1:1","description":"Odd","comment":"厂家备注","format":"bool","access":["read"]},
            {"iid":3,"type":"urn:miot-spec-v2:property:mode:00000008:x-1:1","description":"Mode","format":"bool","access":["read"]}]}]}""")
        val words = JSONObject("""{"service:002:property:003":"窗帘模式"}""")
        val zh = OrbitMijiaSpec.parse(body, words, chinese = true)
        assertEquals("窗帘", zh.props[0].service)
        assertEquals(listOf("窗帘控制", "厂家备注", "窗帘模式"), zh.props.map { it.name })
        assertEquals(listOf("打开", "3 档", "Odd One"), zh.props[0].options.map { it.name })
        // The English of an option is kept for telling what it does.
        assertEquals("Open", zh.props[0].options[0].english)
        assertEquals("Motor Control", OrbitMijiaSpec.parse(body, null).props[0].name)
        assertEquals("设定位置", OrbitMijiaHome.brief("设定位置（窗帘备注：0全遮住，100全拉开）"))
    }

    @Test
    fun `what is connected to a router is told by the best name known`() {
        val answer = JSONObject("""{"code":0,"devices":[
            {"mac":"AA:01","name":"lumi-acpartner","originName":"lumi-acpartner","connectionType":1,"ip":"192.168.31.20","online":1},
            {"mac":"aa:02","name":"我的电脑","originName":"DESKTOP-1","connectionType":0,"ip":"192.168.31.9","dSpeed":692051,"uSpeed":5,"online":1},
            {"mac":"aa:03","name":"","originName":"","connectionType":2,"online":1},
            {"mac":"aa:04","name":"gone","online":0}]}""")
        val known = listOf(device("5", "air-conditioner", "空调伴侣").copy(mac = "aa:01"))
        val peers = OrbitMijiaRouter.parse(answer, known)
        assertEquals(listOf("我的电脑", "", "空调伴侣"), peers.map { it.name })
        assertEquals(listOf(OrbitMijiaRouter.Link.WIRED, OrbitMijiaRouter.Link.WIFI_5, OrbitMijiaRouter.Link.WIFI_2_4), peers.map { it.link })
        assertEquals(692051L, peers[0].down)
        // Without the list, the addresses still tell the Mi Home devices.
        assertEquals(listOf("", "空调伴侣"), OrbitMijiaRouter.addresses("""[ "aa:01", "aa:09" ]""", known)!!.map { it.name })
        assertNull(OrbitMijiaRouter.addresses("none", known))
        // An older list still names them, but tells nothing of how they are connected now.
        val named = OrbitMijiaRouter.addresses("""["AA:02"]""", known, peers)!!.single()
        assertEquals("我的电脑", named.name)
        assertNull(named.link)
        assertEquals(0L, named.down)
    }

    @Test
    fun `sizes read as people say them`() {
        assertEquals(listOf("0 B", "38.4 KB", "349 KB", "1 MB", "4.4 TB"), listOf(0.0, 38438.0, 349179.0, 999_900.0, 4.420633e12).map(OrbitMijiaHome::size))
    }
}
