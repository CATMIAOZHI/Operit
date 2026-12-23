package com.ai.assistance.operit.features.orbit

import java.math.BigDecimal
import java.math.RoundingMode

/** How the Mi Home page shows the devices: which cards, what each says and switches, and the sums on top. */
internal object OrbitMijiaHome {
    /** One card: a device, or one key of a switch that has several. */
    class Tile(
        val device: OrbitMijiaBox.Device,
        val spec: OrbitMijiaSpec?,
        /** What the card's button switches; null when the device has no such switch. */
        val switch: OrbitMijiaSpec.Prop?,
        val name: String,
        val room: String,
    ) {
        val key: String = device.did + (switch?.let { "/" + it.id } ?: "")
        val kind: String = OrbitMijiaSpec.kindOf(device.type)
        val online: Boolean get() = device.online != false
        val light: Boolean get() = kind == "light"
        val curtain: Boolean get() = kind in CURTAINS
        /** The few properties the card and the sums read. */
        val glance: List<OrbitMijiaSpec.Prop> = spec?.let { (listOfNotNull(switch) + glanceOf(it)).distinctBy { p -> p.id } }.orEmpty()

        fun value(key: String, values: Map<String, Any>?): Pair<OrbitMijiaSpec.Prop, Any>? =
            glance.firstOrNull { it.key == key }?.let { p -> values?.get(p.id)?.let { p to it } }

        /** Whether it is on; for a curtain, whether it is open. Null when not known. */
        fun on(values: Map<String, Any>?): Boolean? =
            if (curtain) position(values)?.let { it > 0 } else switch?.let { values?.get(it.id) as? Boolean }

        fun position(values: Map<String, Any>?): Int? =
            (value("current-position", values) ?: value("target-position", values))?.let { (it.second as? Number)?.toInt() }
    }

    private val CURTAINS = setOf("curtain", "window-opener", "airer")
    private val SWITCHES = setOf("switch", "outlet")
    /** What a card may tell. */
    private val GLANCE = listOf("status", "mode", "target-temperature", "brightness", "current-position", "target-position",
        "temperature", "relative-humidity", "contact-state", "occupancy-status", "motion-state", "submersion-state",
        "illumination", "pm2.5-density", "electric-power", "connected-device-number", "download-speed",
        "storage-used-space", "storage-total-space", "playing-state", "volume")
    private const val MAX_GLANCE = 7
    /** Parts of a device, whose switches are never the device's own. */
    private val PARTS = setOf("indicator-light", "screen", "alarm", "physical-controls-locked", "battery", "speaker", "ambient-light")
    /** Services other than the device's own whose switch is the whole device's. An alarm clock's or a lamp's in it is not. */
    private val WHOLE = setOf("camera-control", "switch")
    private val CHILD = Regex("(.+)\\.s(\\d+)")

    private fun mine(spec: OrbitMijiaSpec, p: OrbitMijiaSpec.Prop) = p.serviceKey == spec.kind || (spec.kind in SWITCHES && p.serviceKey in SWITCHES)

    /** The properties that switch the device: one, or one for each key of a wall switch. */
    internal fun switches(spec: OrbitMijiaSpec): List<OrbitMijiaSpec.Prop> {
        if (spec.kind in CURTAINS) return emptyList()
        val all = spec.props.filter { it.key == "on" && it.format == "bool" && it.read && it.write && it.standard }
        val own = all.filter { mine(spec, it) }
        if (own.isNotEmpty()) return if (spec.kind in SWITCHES) own.distinctBy { it.siid } else own.take(1)
        return all.filter { it.serviceKey in WHOLE }.take(1)
    }

    private fun glanceOf(spec: OrbitMijiaSpec): List<OrbitMijiaSpec.Prop> = GLANCE.mapNotNull { key ->
        val named = spec.props.filter { it.key == key && it.read && it.standard }
        named.firstOrNull { mine(spec, it) } ?: named.firstOrNull { it.serviceKey !in PARTS }
    }.take(MAX_GLANCE)

    /**
     * The cards for [devices]. Mi Home lists each key of a wall switch ("123.s2", its service 2) beside
     * the switch itself: those become the switch's cards, named and placed as the user did.
     */
    fun tiles(devices: List<OrbitMijiaBox.Device>, specs: Map<String, OrbitMijiaSpec>): List<Tile> {
        val whole = devices.mapTo(HashSet()) { it.did }
        val keys = HashMap<String, OrbitMijiaBox.Device>()
        val own = devices.filter { d ->
            val parent = CHILD.matchEntire(d.did)?.groupValues?.get(1)
            if (parent != null && parent in whole) {
                keys[d.did] = d
                false
            } else true
        }
        return own.flatMap { d ->
            val spec = specs[d.type]
            val switches = spec?.let(::switches).orEmpty()
            if (switches.size < 2) return@flatMap listOf(Tile(d, spec, switches.firstOrNull(), d.name, d.room))
            val repeated = switches.map { it.service }.distinct().size < switches.size
            switches.mapIndexed { i, p ->
                val key = keys["${d.did}.s${p.siid}"]
                Tile(d, spec, p, key?.name?.takeIf { it.isNotBlank() } ?: "${d.name} · ${p.service}${if (repeated) " ${i + 1}" else ""}",
                    key?.room?.takeIf { it.isNotEmpty() } ?: d.room)
            }
        }
    }

    /** What the button of a curtain's card sends: all the way open or shut; null when it cannot. */
    fun curtainMove(spec: OrbitMijiaSpec, open: Boolean): Pair<OrbitMijiaSpec.Prop, Any>? {
        spec.props.firstOrNull { it.key == "target-position" && it.write && mine(spec, it) && it.range != null }?.let { p ->
            snapped(p, p.range!![if (open) 1 else 0].toFloat())?.let { return p to it }
        }
        val motor = spec.props.firstOrNull { it.key == "motor-control" && it.write } ?: return null
        val word = if (open) "open" else "close"
        return motor.options.firstOrNull { it.english.trim().equals(word, true) }?.let { motor to it.value }
    }

    // ---- the sums on top ----

    enum class Sum { TEMPERATURE, HUMIDITY, LIGHTS, CURTAINS, RUNNING }

    /** Only air: a fridge or a kettle has a temperature too. */
    private val AIR = setOf("environment", "temperature-humidity-sensor")
    private fun air(tile: Tile, key: String, values: Map<String, Any>?): Double? =
        tile.value(key, values)?.takeIf { it.first.serviceKey in AIR }?.let { (it.second as? Number)?.toDouble() }

    /** Whether [tile] is among what [sum] counts. */
    fun counts(sum: Sum, tile: Tile, values: Map<String, Any>?): Boolean = tile.online && when (sum) {
        Sum.TEMPERATURE -> air(tile, "temperature", values) != null
        Sum.HUMIDITY -> air(tile, "relative-humidity", values) != null
        Sum.LIGHTS -> tile.light && tile.on(values) == true
        Sum.CURTAINS -> tile.curtain && tile.position(values) != null
        // Wall switches and sockets are on all day; what matters is what they feed.
        Sum.RUNNING -> !tile.light && !tile.curtain && tile.kind !in SWITCHES && tile.on(values) == true
    }

    /** Lowest and highest of [sum] (temperature, humidity). */
    fun range(sum: Sum, tiles: List<Tile>, values: Map<String, Map<String, Any>>): Pair<Double, Double>? {
        val key = if (sum == Sum.TEMPERATURE) "temperature" else "relative-humidity"
        val all = tiles.filter { it.online }.mapNotNull { air(it, key, values[it.device.did]) }
        return if (all.isEmpty()) null else all.min() to all.max()
    }

    // ---- values ----

    /** [bytes] as people say it: "349 KB", "4.4 TB". */
    fun size(bytes: Double): String {
        var left = bytes
        var unit = 0
        while (left >= 999.5 && unit < SIZES.lastIndex) {
            left /= 1000
            unit++
        }
        val digits = if (unit == 0 || left >= 99.95) 0 else 1
        return BigDecimal(left).setScale(digits, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " " + SIZES[unit]
    }
    private val SIZES = listOf("B", "KB", "MB", "GB", "TB", "PB")

    /** The value of [prop] in bytes (or bytes per second), by its unit; routers often leave out that it is bytes. */
    fun bytes(prop: OrbitMijiaSpec.Prop, value: Any): Double? = (value as? Number)?.toDouble()?.let {
        when (prop.unit.lowercase()) {
            "", "byte", "b/s" -> it
            "kbyte", "kbyte/s", "kb/s" -> it * 1e3
            "mbyte", "mbyte/s", "mb/s" -> it * 1e6
            "gbyte" -> it * 1e9
            else -> null
        }
    }?.takeIf { it >= 0 }

    /** A name without the maker's remarks: "设定位置（窗帘备注：0全遮住，100全拉开）" is "设定位置". */
    fun brief(name: String): String {
        val head = name.split('（', '(', '，', '。', '；', '\n', limit = 2).first().trim()
        return if (head.length >= 2) head else name
    }

    /** A reading without the noise of its last digits: 21.299999 is 21.3. */
    fun rounded(value: Any): Any = when (value) {
        is Double, is Float, is BigDecimal ->
            value.toString().toBigDecimalOrNull()?.setScale(1, RoundingMode.HALF_UP)?.stripTrailingZeros()
                ?.let { BigDecimal(it.toPlainString()) } ?: value
        else -> value
    }

    /** The value of [prop] nearest to [wanted] that the device takes; null when its description allows none. */
    fun snapped(prop: OrbitMijiaSpec.Prop, wanted: Float): Any? {
        val (low, high, given) = prop.range ?: return null
        if (high < low) return null
        val step = if (given.signum() > 0) given else if (prop.whole) BigDecimal.ONE else BigDecimal("0.1")
        val most = (high - low).divide(step, 0, RoundingMode.DOWN)
        val steps = (BigDecimal(wanted.toDouble()) - low).divide(step, 0, RoundingMode.HALF_UP).coerceIn(BigDecimal.ZERO, most)
        return try {
            prop.value((low + step * steps).toPlainString())
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * What to show after a reading of [asked]: [read] over what was shown ([old]); what was asked for but
     * not told is no longer known. What [held] says the user has just changed stays, for a reading may
     * not know it yet.
     */
    fun settled(old: Map<String, Any>, asked: Set<String>, read: Map<String, Any>, held: (String) -> Boolean): Map<String, Any> =
        old.filterKeys { it !in asked || held(it) } + read.filterKeys { !held(it) }

    /** Whether any of some lights is lit, by the state of each: null when none is known to be but some may. */
    fun lit(states: List<Boolean?>): Boolean? = if (true in states) true else if (null in states) null else false

    /**
     * The changes on their way, by property. What a device last confirmed is kept apart from what is
     * shown meanwhile, so refused changes go back to the truth; and a reading counts only when it
     * began [hold] after the last change was taken, for the cloud may tell the old state until then.
     */
    class Edits(private val hold: Long) {
        class Settled(val value: Any?)
        private class Entry(var known: Any?, var pending: Int = 0, var freeAt: Long = 0)
        private val entries = HashMap<String, Entry>()

        /** A change of [key] starts; [shown] is what stood there. */
        fun begin(key: String, shown: Any?) {
            val entry = entries.getOrPut(key) { Entry(shown) }
            if (entry.pending++ == 0) entry.known = shown
        }

        /** The change of [key] to [value] ended. What to show now; null while a later one is on its way. */
        fun end(key: String, value: Any, taken: Boolean, now: Long): Settled? {
            val entry = entries.getValue(key)
            entry.pending--
            if (taken) entry.known = value
            entry.freeAt = maxOf(entry.freeAt, if (taken) now + hold else now)
            return if (entry.pending > 0) null else Settled(entry.known)
        }

        /** Whether a reading that started at [began] may tell [key]. */
        fun accepts(key: String, began: Long): Boolean = entries[key]?.let { it.pending == 0 && began >= it.freeAt } ?: true
    }
}
