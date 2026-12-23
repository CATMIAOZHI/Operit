package com.ai.assistance.operit.features.orbit

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

/**
 * What one kind of Mi Home device can do, from Xiaomi's public MIoT description of it: the
 * properties to read or set and the actions to run, each by its "service.property" number.
 */
internal class OrbitMijiaSpec(val type: String, val props: List<Prop>, val actions: List<Action>) {
    class Option(val value: Long, val name: String, val english: String)

    class Prop(
        val siid: Int, val piid: Int,
        /** The name in the description, the same in every language: "on", "target-temperature". */
        val key: String,
        val name: String,
        val serviceKey: String, val service: String,
        val format: String,
        val read: Boolean, val write: Boolean,
        val unit: String,
        /** Lowest, highest and step. */
        val range: List<BigDecimal>?,
        val options: List<Option>,
        /** From the public MIoT standard, not something the maker made up for this model. */
        val standard: Boolean = true,
    ) {
        val id: String get() = "$siid.$piid"
        val whole: Boolean get() = format.startsWith("int") || format.startsWith("uint")
        /**
         * What 100% is, for a brightness said to be a percentage but told on a scale of the lamp's own:
         * Bluetooth Mesh lamps go to 65535. Null for a real percentage.
         */
        val hundred: BigDecimal? get() = range?.get(1)?.takeIf { unit == "percentage" && "brightness" in key && it > BigDecimal(100) }

        /** [value] in the user's words, for a confirmation card. */
        fun show(value: Any, english: Boolean): String = when {
            value is Boolean -> if (english) (if (value) "on" else "off") else if (value) "开" else "关"
            hundred != null && value is Number -> "${percent(value)}%"
            else -> options.firstOrNull { it.value == (value as? Number)?.toLong() }?.name
                ?: (value.toString() + when (unit) {
                    "percentage" -> "%"
                    "celsius" -> "℃"
                    "kelvin" -> "K"
                    "arcdegrees" -> "°"
                    "lux" -> " lx"
                    "watt" -> " W"
                    "seconds" -> if (english) " s" else " 秒"
                    "minutes" -> if (english) " min" else " 分钟"
                    "hours" -> if (english) " h" else " 小时"
                    "days" -> if (english) " d" else " 天"
                    "ppm", "ppb", "μg/m3", "mg/m3", "kWh", "V", "A", "mV", "mA", "L", "mL", "B/s" -> " $unit"
                    else -> ""
                })
        }

        /** [value] on a scale to 100; what is lit at all is at least 1. */
        private fun percent(value: Number): Int {
            val share = Math.round(value.toDouble() * 100 / hundred!!.toDouble()).toInt()
            return if (value.toDouble() > 0) share.coerceIn(1, 100) else 0
        }

        /** [raw] as the value the device takes; fails saying what it may be. */
        fun value(raw: Any): Any = when {
            format == "bool" -> when (raw.toString().trim().lowercase()) {
                "true", "1", "on", "开" -> true
                "false", "0", "off", "关" -> false
                else -> throw IllegalArgumentException("$id ($name) must be true or false")
            }
            whole || format == "float" -> number(raw)
            else -> raw.toString()
        }

        private fun number(raw: Any): Any {
            val text = raw.toString().trim()
            val number = text.toBigDecimalOrNull()
                ?: options.firstOrNull { it.name.equals(text, true) || it.english.equals(text, true) }?.let { BigDecimal(it.value) }
                ?: throw IllegalArgumentException("$id ($name) must be ${allowed()}")
            val fits = when {
                options.isNotEmpty() -> options.any { BigDecimal(it.value).compareTo(number) == 0 }
                range != null -> number >= range[0] && number <= range[1] &&
                    (range[2].signum() <= 0 || (number - range[0]).remainder(range[2]).signum() == 0)
                else -> true
            }
            if (whole) {
                val exact = runCatching { number.longValueExact() }.getOrNull()
                require(fits && exact != null && exact in bounds()) { "$id ($name) must be ${allowed()}" }
                return exact
            }
            val decimal = number.toDouble()
            require(fits && !decimal.isInfinite()) { "$id ($name) must be ${allowed()}" }
            return decimal
        }

        /** What the format itself can hold: "uint8" is 0 to 255. */
        private fun bounds(): LongRange {
            val bits = format.dropWhile { !it.isDigit() }.toIntOrNull()?.coerceIn(1, 64) ?: 64
            return if (format.startsWith("uint")) 0L..(if (bits >= 63) Long.MAX_VALUE else (1L shl bits) - 1)
            else if (bits == 64) Long.MIN_VALUE..Long.MAX_VALUE
            else -(1L shl (bits - 1))..(1L shl (bits - 1)) - 1
        }

        private fun allowed(): String = when {
            options.isNotEmpty() -> "one of " + options.joinToString { "${it.value}=${it.name}" }
            range != null -> "from ${range[0].toPlainString()} to ${range[1].toPlainString()}, step ${range[2].toPlainString()}"
            whole -> "a whole number from ${bounds().first} to ${bounds().last}"
            else -> "a number"
        }
    }

    class Action(
        val siid: Int, val aiid: Int, val key: String, val name: String,
        val serviceKey: String, val service: String,
        /** What it asks for, in order. */
        val inputs: List<Prop>,
        val standard: Boolean = true,
    ) {
        val id: String get() = "$siid.$aiid"
    }

    /** The device's kind: "light", "air-conditioner", "lock". */
    val kind: String = kindOf(type)

    fun prop(wanted: String): Prop = find("property", wanted, props, { it.id }, { it.key }, { it.name }, { it.serviceKey }, { it.service })
    fun action(wanted: String): Action = find("action", wanted, actions, { it.id }, { it.key }, { it.name }, { it.serviceKey }, { it.service })

    /** By number, else by name; a name several services have means the one of the device's main service. */
    private fun <T> find(what: String, wanted: String, all: List<T>, id: (T) -> String, key: (T) -> String,
        name: (T) -> String, serviceKey: (T) -> String, service: (T) -> String): T {
        val word = wanted.trim()
        all.firstOrNull { id(it) == word }?.let { return it }
        val named = all.filter { key(it).equals(word.replace('_', '-'), true) }.ifEmpty { all.filter { name(it).equals(word, true) } }
        named.singleOrNull()?.let { return it }
        named.filter { serviceKey(it) == kind }.singleOrNull()?.let { return it }
        throw IllegalArgumentException(
            if (named.isEmpty()) "This device has no $what \"$word\"; read it with home action=device to see what it has"
            else "Several match \"$word\": " + named.joinToString { "${id(it)} ${service(it)} ${name(it)}" } + ". Give the number"
        )
    }

    /**
     * Whether a change needs the user's OK on a card: what guards the home or the user's privacy
     * always does; what cooks, heats food or moves a person does unless it is only switched off.
     */
    fun guarded(changes: List<Pair<Prop, Any>>): Boolean {
        if (kind in SECURITY || changes.any { it.first.serviceKey in SECURITY_SERVICES }) return true
        return kind in HAZARD && !changes.all { (prop, value) -> prop.key == "on" && value == false }
    }

    fun guarded(action: Action): Boolean {
        if (kind in SECURITY || action.serviceKey in SECURITY_SERVICES) return true
        return kind in HAZARD && action.key !in STOPS
    }

    companion object {
        private val SECURITY = setOf(
            "lock", "door", "safe-box", "roller-shutter", "electronic-valve", "camera", "video-doorbell", "doorbell",
            "intercom", "alertor", "gateway", "router", "repeater", "nas", "car", "scooter", "charging-pile",
        )
        private val SECURITY_SERVICES = setOf("lock", "arming", "door", "garage-door", "safe-box", "camera-control")
        private val HAZARD = setOf(
            "oven", "microwave-oven", "induction-cooker", "integrated-stove", "smart-stove", "cooker", "pressure-cooker",
            "multifunction-cooking-pot", "cooking-machine", "electric-steamer", "air-fryer", "boiler", "moxibustion",
            "treadmill", "walking-pad",
        )
        private val STOPS = setOf("stop", "pause", "turn-off", "stop-cook", "stop-cooking", "cancel-cooking", "stop-working")
        private val TYPE = Regex("urn:[A-Za-z0-9-]+:device:[A-Za-z0-9-]+:[0-9A-Fa-f]{8}:[A-Za-z0-9._-]+:[0-9]+(:[0-9A-Za-z-]+)*")

        fun validType(type: String): Boolean = type.length <= 200 && TYPE.matches(type)
        fun kindOf(type: String): String = type.split(':').getOrElse(3) { "" }

        /**
         * Reads a description; [words] are Xiaomi's names for its parts in the user's language. For
         * [chinese], what those lack is named from [OrbitMijiaWords] or the description's own notes.
         */
        fun parse(json: JSONObject, words: JSONObject?, chinese: Boolean = false): OrbitMijiaSpec {
            val translated = HashMap<String, String>()
            words?.keys()?.forEach { translated[it.lowercase()] = words.optString(it).trim() }
            fun key(type: String) = type.split(':').getOrElse(3) { type }
            fun standard(type: String) = type.startsWith("urn:miot-spec-v2:")
            fun n(number: Int) = number.toString().padStart(3, '0')
            val props = mutableListOf<Prop>()
            val actions = mutableListOf<Action>()
            for (service in json.getJSONArray("services").objects()) {
                val siid = service.getInt("iid")
                val serviceKey = key(service.getString("type"))
                val known = standard(service.getString("type"))
                if (serviceKey == "device-information") continue
                val at = "service:${n(siid)}"
                fun name(path: String, fallback: String) = translated[path]?.takeIf { it.isNotEmpty() } ?: fallback
                /** The name of [part], a service, property or action. */
                fun named(path: String, part: JSONObject): String {
                    val given = name(path, part.optString("description").trim().ifEmpty { key(part.getString("type")) })
                    if (!chinese || OrbitMijiaWords.chinese(given)) return given
                    return (if (standard(part.getString("type"))) OrbitMijiaWords.key(key(part.getString("type"))) else null)
                        ?: part.optString("comment").trim().takeIf { OrbitMijiaWords.chinese(it) } ?: given
                }
                val serviceName = named(at, service)
                val own = service.optJSONArray("properties").objects().map { p ->
                    val piid = p.getInt("iid")
                    val access = p.optJSONArray("access")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
                    val path = "$at:property:${n(piid)}"
                    Prop(
                        siid = siid, piid = piid, key = key(p.getString("type")),
                        name = named(path, p),
                        serviceKey = serviceKey, service = serviceName, format = p.optString("format"),
                        read = "read" in access, write = "write" in access,
                        unit = p.optString("unit").takeIf { it != "none" }.orEmpty(),
                        range = p.optJSONArray("value-range")?.takeIf { it.length() >= 2 }?.let { r ->
                            (0..2).map { r.opt(it)?.toString()?.toBigDecimalOrNull() ?: BigDecimal.ZERO }
                        },
                        options = p.optJSONArray("value-list").objects().mapIndexed { i, o ->
                            val english = o.optString("description")
                            val given = name("$path:valuelist:${n(i)}", english)
                            val own = if (chinese && !OrbitMijiaWords.chinese(given)) OrbitMijiaWords.option(english) else null
                            Option(o.getLong("value"), own ?: given, english)
                        },
                        standard = known && standard(p.getString("type")),
                    )
                }
                props += own
                service.optJSONArray("actions").objects().forEach { a ->
                    val aiid = a.getInt("iid")
                    val wanted = a.optJSONArray("in")?.let { i -> (0 until i.length()).map { i.getInt(it) } }.orEmpty()
                    actions += Action(
                        siid = siid, aiid = aiid, key = key(a.getString("type")),
                        name = named("$at:action:${n(aiid)}", a),
                        serviceKey = serviceKey, service = serviceName,
                        inputs = wanted.map { piid -> own.firstOrNull { it.piid == piid } ?: error("The device description is incomplete") },
                        standard = known && standard(a.getString("type")),
                    )
                }
            }
            return OrbitMijiaSpec(json.optString("type"), props, actions)
        }

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    }
}
