package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** The user's Mi Home: its homes, devices and scenes, read and controlled through [OrbitMijiaCloud]. */
internal object OrbitMijiaBox {
    const val CONNECTOR_ID = "mijia"
    private const val TAG = "OrbitMijia"
    private const val READ_BATCH = 50
    private const val MAX_PROPS = 80
    private const val MAX_SPECS = 24
    /** How long the device list serves to find a device by name; its online state is always read anew. */
    private const val LIST_MS = 5 * 60_000L

    class Home(val id: String, val owner: Long, val name: String, val rooms: Map<String, String>,
        /** The room names in the user's own order. */
        val roomNames: List<String> = emptyList())
    data class Device(
        val did: String, val name: String, val model: String, val type: String,
        val online: Boolean?, val home: String, val room: String,
        /** Another device has the same name in the same room of a home of the same name. */
        val twin: Boolean = false,
        /** Empty for a device someone shared by itself. */
        val homeId: String = "",
        /** Its network address, which tells it among what a router reports. */
        val mac: String = "",
        /** A router's name in Xiaomi's router service. */
        val partner: String = "",
    ) {
        /** What the user is told is being controlled: enough to tell it from every other device. */
        val full: String get() = listOf(home, room, name).filter { it.isNotBlank() }.joinToString(" · ") + if (twin) " ($did)" else ""
        val label: String get() = if (room.isEmpty()) name else "$room · $name"
    }
    class Listing(val homes: List<Home>, val devices: List<Device>, val note: String?)
    class Scene(val id: String, val name: String, val home: Home)

    /** One account's session, renewed by itself when it runs out. */
    class Client internal constructor(
        private val context: Context,
        private val orbitId: String,
        val account: OrbitServiceAccount,
        @Volatile private var session: OrbitMijiaCloud.Session,
    ) {
        internal val cacheKey get() = "$orbitId/${account.id}/${account.revision}"

        /** A refused request did nothing, so it is safe to send again once the session is renewed. */
        suspend fun call(path: String, data: JSONObject, change: Boolean = false): Any? =
            asked(change) { OrbitMijiaCloud.call(it, path, data, change) }

        /** As [call], but the whole answer ([OrbitMijiaCloud.whole]). */
        suspend fun whole(path: String, data: JSONObject): JSONObject = asked(false) { OrbitMijiaCloud.whole(it, path, data) }

        private suspend fun <T> asked(change: Boolean, ask: suspend (OrbitMijiaCloud.Session) -> T): T {
            // Working out a change takes a while; the user may have disconnected the account meanwhile.
            if (change) check(!stored().account.needsSignIn) { "${account.label} needs to be connected again in Orbit settings → Connectors" }
            val used = session
            return try {
                ask(used)
            } catch (e: OrbitMijiaCloud.SessionRefused) {
                renew(used)
                try {
                    ask(session)
                } catch (e: OrbitMijiaCloud.SessionRefused) {
                    signInNeeded()
                }
            }
        }

        private suspend fun stored() =
            OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, account.id, account.revision)

        private suspend fun renew(refused: OrbitMijiaCloud.Session) = renewing.withLock {
            // Another call may have renewed it meanwhile.
            val stored = OrbitMijiaCloud.Session.from(stored())
            if (stored.serviceToken != refused.serviceToken) {
                session = stored
                return@withLock
            }
            val fresh = OrbitMijiaCloud.renew(stored) ?: signInNeeded()
            check(OrbitServiceAccounts.renewSecrets(context, orbitId, account.id, account.revision, fresh.toSecrets())) {
                "That account is no longer connected"
            }
            session = fresh
        }

        private suspend fun signInNeeded(): Nothing {
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, account.id, account.revision)
            throw OrbitServiceSignInNeeded("The Mi Home sign-in of ${account.label} ran out. Ask the user to sign in again: " +
                "orbit_connectors action=request_connect connector=$CONNECTOR_ID account=${account.label}")
        }
    }

    private val renewing = Mutex()

    suspend fun open(context: Context, orbitId: String, accountId: String, expectedRevision: Long? = null): Client {
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        return Client(context.applicationContext, orbitId, loaded.account, OrbitMijiaCloud.Session.from(loaded))
    }

    // ---- homes, devices, scenes ----

    /** The names of the homes a new sign-in reaches; also proves that it works. */
    suspend fun verify(session: OrbitMijiaCloud.Session): List<String> =
        homes { path, data -> OrbitMijiaCloud.call(session, path, data) }.map { it.name }

    private suspend fun homes(call: suspend (String, JSONObject) -> Any?): List<Home> {
        val result = call("/v2/homeroom/gethome_merged", JSONObject()
            .put("fg", true).put("fetch_share", true).put("fetch_share_dev", true).put("fetch_cariot", true)
            .put("limit", 300).put("app_ver", 7).put("plat_form", 0)) as? JSONObject ?: return emptyList()
        return parseHomes(result)
    }

    internal fun parseHomes(result: JSONObject): List<Home> =
        (result.optJSONArray("homelist").objects() + result.optJSONArray("share_home_list").objects()).mapNotNull { h ->
            val id = h.optString("id").ifEmpty { return@mapNotNull null }
            val rooms = HashMap<String, String>()
            val names = LinkedHashSet<String>()
            h.optJSONArray("roomlist").objects().forEach { room ->
                val dids = room.optJSONArray("dids") ?: return@forEach
                room.optString("name").takeIf { it.isNotEmpty() }?.let(names::add)
                for (i in 0 until dids.length()) rooms[dids.optString(i)] = room.optString("name")
            }
            Home(id, h.optLong("uid"), h.optString("name"), rooms, names.toList())
        }.distinctBy { it.id }

    private fun device(json: JSONObject, home: String, room: String, homeId: String = "") = Device(
        did = json.optString("did"), name = json.optString("name"), model = json.optString("model"),
        type = json.optString("spec_type"),
        online = if (json.has("isOnline")) json.optBoolean("isOnline") else null,
        home = home, room = room, homeId = homeId, mac = json.optString("mac"), partner = json.optString("partner_id"),
    )

    private suspend fun homeDevices(client: Client, home: Home): List<Device> {
        val devices = mutableListOf<Device>()
        var start = ""
        for (page in 0 until 20) {
            val result = client.call("/home/home_device_list", JSONObject()
                .put("home_owner", home.owner).put("home_id", home.id.toLongOrNull() ?: home.id)
                .put("limit", 200).put("start_did", start).put("get_split_device", true)
                .put("support_smart_home", true).put("get_cariot_device", true).put("get_third_device", true)) as? JSONObject ?: break
            devices += result.optJSONArray("device_info").objects().map {
                val did = it.optString("did")
                // One channel of a device ("123.s2") is in its device's room when it has none itself.
                device(it, home.name, (home.rooms[did] ?: home.rooms[did.substringBefore(".s")]).orEmpty(), home.id)
            }
            val next = result.optString("max_did")
            if (!result.optBoolean("has_more") || next.isEmpty() || next == start) break
            start = next
        }
        return devices
    }

    /** Devices other people shared one by one, which belong to none of the homes. */
    private suspend fun sharedDevices(client: Client): List<Device> {
        val result = client.call("/v2/home/device_list_page", JSONObject()
            .put("getVirtualModel", true).put("getHuamiDevices", 1).put("get_split_device", true)
            .put("support_smart_home", true).put("get_third_device", true)) as? JSONObject ?: return emptyList()
        return result.optJSONArray("list").objects().filter { it.opt("owner")?.toString() !in setOf(null, "", "false", "0", "null") }
            .map { device(it, "", "") }
    }

    private class Kept(val at: Long, val listing: Listing)
    private val listings = ConcurrentHashMap<String, Kept>()

    suspend fun listing(client: Client): Listing = coroutineScope {
        val homes = homes { path, data -> client.call(path, data) }
        val shared = async {
            try {
                sharedDevices(client)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OrbitServiceSignInNeeded) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Shared devices not read: ${e.javaClass.simpleName}")
                null
            }
        }
        val own = homes.map { async { homeDevices(client, it) } }.awaitAll().flatten()
        val others = shared.await()
        val devices = marked((own + others.orEmpty()).filter { it.did.isNotEmpty() }.distinctBy { it.did })
        Listing(homes, devices, if (others == null) "Devices other people shared could not be read" else null).also {
            val now = System.nanoTime() / 1_000_000
            listings.values.removeAll { kept -> now - kept.at > LIST_MS }
            listings[client.cacheKey] = Kept(now, it)
        }
    }

    internal fun marked(devices: List<Device>): List<Device> {
        val names = devices.groupingBy { it.full }.eachCount()
        return devices.map { if ((names[it.full] ?: 0) > 1) it.copy(twin = true) else it }
    }

    /**
     * The devices named by [wanted]: a device id, a name, or several ids with commas between. To
     * [change] one, its name must be given exactly; to read one, part of it will do.
     */
    suspend fun find(client: Client, wanted: String, change: Boolean): List<Device> {
        val kept = listings[client.cacheKey]?.takeIf { System.nanoTime() / 1_000_000 - it.at < LIST_MS }?.listing
        if (kept != null) runCatching { pick(kept.devices, wanted, change) }.getOrNull()?.let { return it }
        return pick(listing(client).devices, wanted, change)
    }

    internal fun pick(devices: List<Device>, wanted: String, change: Boolean): List<Device> {
        val word = wanted.trim()
        require(word.isNotEmpty()) { "device is required" }
        fun several(found: List<Device>, text: String): Nothing = throw IllegalArgumentException(
            "Several devices match \"$text\": " + found.take(10).joinToString { "${it.full} (did ${it.did})" } + ". Give the did")
        /** The one device [text] names; null when none does. */
        fun exact(text: String): Device? {
            devices.firstOrNull { it.did == text }?.let { return it }
            val named = devices.filter { d -> listOf(d.name, d.label, d.room + d.name, d.full).any { it.equals(text, true) } }
            if (named.size > 1) several(named, text)
            return named.singleOrNull()
        }
        val parts = word.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val ids = parts.mapNotNull { part -> devices.firstOrNull { it.did == part } }
        if (parts.size > 1 && ids.size == parts.size) {
            require(ids.size <= MAX_AT_ONCE) { "At most $MAX_AT_ONCE devices at once" }
            return ids
        }
        exact(word)?.let { return listOf(it) }
        if (parts.size > 1) {
            require(parts.size <= MAX_AT_ONCE) { "At most $MAX_AT_ONCE devices at once" }
            return parts.map { exact(it) ?: throw IllegalArgumentException("No device is called \"$it\"; use the did from home action=devices") }
                .distinctBy { it.did }
        }
        val near = devices.filter { it.label.contains(word, true) }
        if (near.isEmpty()) throw IllegalArgumentException("No device matches \"$word\"; list them with home action=devices")
        if (change || near.size > 1) several(near, word)
        return near
    }
    const val MAX_AT_ONCE = 20

    suspend fun scenes(client: Client): List<Scene> = coroutineScope {
        homes { path, data -> client.call(path, data) }.map { home ->
            async {
                val result = client.call("/appgateway/miot/appsceneservice/AppSceneService/GetSimpleSceneList", JSONObject()
                    .put("app_version", 12).put("get_type", 2).put("home_id", home.id).put("owner_uid", home.owner)) as? JSONObject
                result?.optJSONArray("manual_scene_info_list").objects().map { Scene(it.optString("scene_id"), it.optString("name"), home) }
            }
        }.awaitAll().flatten().filter { it.id.isNotEmpty() }
    }

    suspend fun runScene(client: Client, wanted: String): Scene {
        val all = scenes(client)
        val word = wanted.trim()
        val matches = all.filter { it.id == word }.ifEmpty { all.filter { it.name.equals(word, true) } }
        val scene = matches.singleOrNull() ?: throw IllegalArgumentException(
            if (matches.isEmpty()) "No scene matches \"$word\"; list them with home action=scenes"
            else "Several scenes are called \"$word\": " + matches.joinToString { "${it.id} (${it.home.name})" } + ". Give the id")
        runScene(client, scene)
        return scene
    }

    suspend fun runScene(client: Client, scene: Scene) {
        val result = acting {
            client.call("/appgateway/miot/appsceneservice/AppSceneService/NewRunScene", JSONObject()
                .put("scene_id", scene.id).put("scene_type", 2).put("phone_id", "null")
                .put("home_id", scene.home.id).put("owner_uid", scene.home.owner), change = true)
        }
        check(result != false) { "Mi Home did not run the scene" }
    }

    // ---- what a device can do ----

    private val specs = object : LinkedHashMap<String, OrbitMijiaSpec>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OrbitMijiaSpec>?) = size > MAX_SPECS
    }
    private val specHttp by lazy { OrbitNet.client(OrbitNet.Feature.TOOL) }

    /** The public description of [device]'s kind, kept on the phone: a published version never changes. */
    suspend fun spec(context: Context, device: Device): OrbitMijiaSpec {
        require(OrbitMijiaSpec.validType(device.type)) {
            "${device.name} (${device.model}) has no public description, so Orbit cannot read or control it; use the Mi Home app"
        }
        val english = LocaleUtils.usesEnglishPrompt(context)
        val key = (if (english) "en " else "zh ") + device.type
        synchronized(specs) { specs[key] }?.let { return it }
        return withContext(Dispatchers.IO) {
            val digest = MessageDigest.getInstance("SHA-256").digest(device.type.toByteArray())
            val file = File(File(context.cacheDir, "orbit-mijia-specs"), digest.joinToString("") { "%02x".format(it) }.take(40) + ".json")
            // The kind decides what needs the user's OK, so a description of anything else is refused.
            fun ofThis(json: JSONObject?) = json?.optString("type") == device.type
            val kept = runCatching { JSONObject(file.readText()) }.getOrNull()?.takeIf { ofThis(it.optJSONObject("spec")) }
            val json: JSONObject
            if (kept != null) json = kept else {
                val body = fetch("https://miot-spec.org/miot-spec-v2/instance", "type", device.type)
                if (!ofThis(body)) throw IOException("The device description is of another device")
                val words = try {
                    fetch("https://miot-spec.org/instance/v2/multiLanguage", "urn", device.type).optJSONObject("data")
                } catch (e: IOException) {
                    null
                }
                json = JSONObject().put("spec", body).put("words", JSONObject()
                    .put("zh", words?.optJSONObject("zh_cn") ?: JSONObject()).put("en", words?.optJSONObject("en") ?: JSONObject()))
                // Without its names it is used this once and read again next time.
                if (words != null) runCatching {
                    file.parentFile?.mkdirs()
                    val part = File.createTempFile("spec", ".part", file.parentFile)
                    part.writeText(json.toString())
                    if (!part.renameTo(file)) part.delete()
                }
                if (words == null) return@withContext OrbitMijiaSpec.parse(body, null, chinese = !english)
            }
            val spec = OrbitMijiaSpec.parse(json.getJSONObject("spec"), json.getJSONObject("words").optJSONObject(if (english) "en" else "zh"), chinese = !english)
            synchronized(specs) { specs[key] = spec }
            spec
        }
    }

    private suspend fun fetch(address: String, name: String, value: String): JSONObject {
        val url = address.toHttpUrl().newBuilder().addQueryParameter(name, value).build()
        val call = specHttp.newCall(Request.Builder().url(url).header("User-Agent", "Orbit-Android").build())
        val text = kotlinx.coroutines.runInterruptible {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("The device description answered HTTP ${response.code}")
                val source = response.body?.source() ?: throw IOException("The device description is empty")
                source.request(MAX_SPEC + 1)
                if (source.buffer.size > MAX_SPEC) throw IOException("The device description is too large")
                source.readUtf8()
            }
        }
        return try {
            JSONObject(text)
        } catch (e: org.json.JSONException) {
            throw IOException("The device description cannot be read")
        }
    }
    private const val MAX_SPEC = 2L * 1024 * 1024

    /** The descriptions of all [devices], each kind read once and a few at a time. */
    suspend fun specs(context: Context, devices: List<Device>): List<Pair<Device, OrbitMijiaSpec>> = coroutineScope {
        val slots = Semaphore(4)
        val byType = devices.distinctBy { it.type }.map { async { it.type to slots.withPermit { spec(context, it) } } }.awaitAll().toMap()
        devices.map { it to byType.getValue(it.type) }
    }

    /** The items [words] name: those with that number, key or name, else those with the word in them. */
    internal fun <T> narrowed(items: List<T>, words: List<String>, names: (T) -> List<String>): List<T> {
        if (words.isEmpty()) return items
        val chosen = words.flatMapTo(LinkedHashSet()) { word ->
            items.filter { item -> names(item).any { it.equals(word, true) } }
                .ifEmpty { items.filter { item -> names(item).any { it.contains(word, true) } } }
        }
        return items.filter { it in chosen }
    }

    /** How the properties [wanted], each of the device with that did, stand now; what cannot be read is left out. */
    suspend fun read(client: Client, wanted: List<Pair<String, OrbitMijiaSpec.Prop>>): Map<String, Map<String, Any>> =
        readParts(client, wanted.map { (did, p) -> Part(did, p.siid, p.piid) })

    /** One property of one device. */
    private class Part(val did: String, val siid: Int, val piid: Int)

    private suspend fun readParts(client: Client, wanted: List<Part>): Map<String, Map<String, Any>> = coroutineScope {
        val slots = Semaphore(4)
        val values = HashMap<String, HashMap<String, Any>>()
        wanted.chunked(READ_BATCH).map { batch ->
            async {
                slots.withPermit {
                    val params = JSONArray()
                    batch.forEach { params.put(JSONObject().put("did", it.did).put("siid", it.siid).put("piid", it.piid)) }
                    client.call("/miotspec/prop/get", JSONObject().put("params", params).put("datasource", 1)) as? JSONArray
                }
            }
        }.awaitAll().forEach { got ->
            got.objects().forEach { r ->
                if (OrbitMijiaCloud.codeOf(r) == 0L && !r.isNull("value")) {
                    values.getOrPut(r.optString("did")) { HashMap() }["${r.optInt("siid")}.${r.optInt("piid")}"] = r.get("value")
                }
            }
        }
        values
    }

    /** What [device] has and how it stands now; [wanted] narrows it to some numbers, names or words. */
    suspend fun describe(client: Client, device: Device, spec: OrbitMijiaSpec, wanted: String?): JSONObject {
        val words = wanted?.split(',', '，')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val matching = narrowed(spec.props.filter { it.read || it.write }, words) { listOf(it.id, it.key, it.name, it.service) }
        val actions = narrowed(spec.actions, words) { listOf(it.id, it.key, it.name, it.service) }
        val asked = matching.take(MAX_PROPS)
        val values = read(client, asked.filter { it.read }.map { device.did to it })[device.did].orEmpty()
        var room = MAX_TEXT
        /** Adds [items] until the answer is as long as it may be. */
        fun <T> listed(items: List<T>, show: (T) -> JSONObject) = JSONArray().apply {
            for (item in items) {
                val json = show(item)
                room -= json.toString().length
                if (room < 0) break
                put(json)
            }
        }
        val props = listed(asked) { p ->
            shown(p).apply { values[p.id]?.let { put("value", short(it)) } }
        }
        val does = listed(actions) { a ->
            JSONObject().put("id", a.id).put("key", a.key).put("name", a.name).put("service", a.service)
                .apply { if (a.inputs.isNotEmpty()) put("in", JSONArray().apply { a.inputs.forEach { put(shown(it)) } }) }
        }
        return JSONObject().put("device", device.full).put("did", device.did)
            .apply { device.online?.let { put("online", it) } }
            .put("kind", spec.kind).put("props", props).put("actions", does)
            .apply {
                if (props.length() < matching.size || does.length() < actions.size) {
                    put("note", "Shown: ${props.length()} of ${matching.size} properties, ${does.length()} of ${actions.size} actions. " +
                        "Give words in props (such as a service name) to see others")
                }
            }
    }
    /** About 5,000 tokens. */
    private const val MAX_TEXT = 14_000
    private const val MAX_VALUE = 200
    private fun short(value: Any, limit: Int = MAX_VALUE): Any = if (value is String && value.length > limit) value.take(limit) + "…" else value

    private fun shown(p: OrbitMijiaSpec.Prop) = JSONObject().put("id", p.id).put("key", p.key).put("name", p.name)
        .put("service", p.service).put("rw", (if (p.read) "r" else "") + (if (p.write) "w" else "")).put("type", p.format)
        .apply {
            if (p.unit.isNotEmpty()) put("unit", p.hundred?.let { "none; ${it.toPlainString()} is 100%" } ?: p.unit)
            p.range?.let { r -> put("range", r.joinToString(",") { it.toPlainString() }) }
            if (p.options.isNotEmpty()) put("options", p.options.joinToString(", ") { "${it.value}=${it.name}" })
        }

    // ---- changes ----

    /** One worked-out change: exactly what is sent, and how a card tells it. */
    class Plan(val requests: JSONArray, val action: Boolean, val lines: List<String>, val guarded: Boolean,
        val devices: List<String> = emptyList()) {
        fun toJson(): String = JSONObject().put("action", action).put("requests", requests).put("lines", JSONArray(lines)).toString()

        companion object {
            fun from(text: String): Plan = JSONObject(text).let { json ->
                val lines = json.getJSONArray("lines")
                Plan(json.getJSONArray("requests"), json.getBoolean("action"), (0 until lines.length()).map { lines.getString(it) }, true)
            }
        }
    }

    /** [values] by property number or name, as JSON, for each of [devices]. */
    internal fun planSet(devices: List<Pair<Device, OrbitMijiaSpec>>, values: JSONObject, english: Boolean): Plan {
        require(values.length() in 1..20) { "values must have 1 to 20 properties" }
        return planOf(devices.map { (device, spec) ->
            val changes = values.keys().asSequence().toList().map { key ->
                val prop = try {
                    spec.prop(key)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("${device.full}: ${e.message}")
                }
                require(prop.write) { "${device.full}: ${prop.id} (${prop.name}) can only be read" }
                prop to prop.value(values.get(key))
            }
            require(changes.distinctBy { it.first.id }.size == changes.size) { "The same property is set twice" }
            Change(device, spec, changes)
        }, english)
    }

    /** What one device's properties are to become; the values as the device takes them ([OrbitMijiaSpec.Prop.value]). */
    class Change(val device: Device, val spec: OrbitMijiaSpec, val values: List<Pair<OrbitMijiaSpec.Prop, Any>>)

    internal fun planOf(all: List<Change>, english: Boolean): Plan {
        val requests = JSONArray()
        val lines = mutableListOf<String>()
        for (change in all) {
            val device = change.device
            change.values.forEach { (prop, value) ->
                requests.put(JSONObject().put("did", device.did).put("siid", prop.siid).put("piid", prop.piid).put("value", value))
                val name = if (prop.service == prop.name) prop.name else "${prop.service} ${prop.name}"
                lines += device.full + (if (english) ": " else "：") + "$name → ${prop.show(value, english)}"
            }
        }
        return Plan(requests, false, lines, all.any { it.spec.guarded(it.values) }, all.map { it.device.full })
    }

    /** Running [wanted] on one device with [inputs] in the order it asks for them. */
    internal fun planRun(device: Device, spec: OrbitMijiaSpec, wanted: String, inputs: JSONArray, english: Boolean): Plan {
        val action = spec.action(wanted)
        require(inputs.length() == action.inputs.size) {
            "${action.id} (${action.name}) needs ${action.inputs.size} inputs" +
                if (action.inputs.isEmpty()) "" else ": " + action.inputs.joinToString { it.name }
        }
        val given = action.inputs.mapIndexed { i, prop -> prop to prop.value(inputs.get(i)) }
        val request = JSONObject().put("did", device.did).put("siid", action.siid).put("aiid", action.aiid)
            .put("in", JSONArray().apply { given.forEach { put(it.second) } })
        val line = device.full + (if (english) ": " else "：") + "${action.service} ${action.name}" +
            if (given.isEmpty()) "" else given.joinToString(prefix = " (", postfix = ")") { (p, v) -> "${p.name} ${p.show(v, english)}" }
        return Plan(JSONArray().put(request), true, listOf(line), spec.guarded(action), listOf(device.full))
    }

    /**
     * Sends [plan] once and says for each change what became of it. Where Mi Home's answer leaves that
     * open (bulbs behind a gateway say only that it is on its way), the device is watched for a while.
     */
    suspend fun carryOut(client: Client, plan: Plan): JSONObject {
        val codes = try {
            codes(client, plan)
        } catch (e: Uncertain) {
            List(plan.requests.length()) { null }
        }
        if (plan.action) return outcome(plan, codes.map { State(it) })
        return outcome(plan, watched(plan, codes) { parts ->
            try {
                readParts(client, parts.map { Part(it.getString("did"), it.getInt("siid"), it.getInt("piid")) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // It was sent all the same; only how it ended stays open.
                AppLogger.w(TAG, "A Mi Home change was not read back: ${e.javaClass.simpleName}")
                null
            }
        })
    }

    /** How a change stands: the code it got, 0 once the device shows it; [reads] is what the device last showed instead. */
    internal class State(val code: Long?, val reads: Any? = null)

    /** Whether [code] leaves open what the device did. */
    private fun open(code: Long?) = code == 1L || code in NO_ANSWER

    /** Follows the changes [codes] leave open for up to [limit]; [read] gives null when it cannot tell. */
    internal suspend fun watched(plan: Plan, codes: List<Long?>, limit: Long = WATCH_FOR_MS,
        read: suspend (List<JSONObject>) -> Map<String, Map<String, Any>>?): List<State> {
        val now = codes.map { State(it) }.toMutableList()
        var left = codes.indices.filter { open(codes[it]) }
        // Slow readings count too, and what was seen before the time ran out stays.
        withTimeoutOrNull(limit) {
            for (pause in WATCH_MS) {
                if (left.isEmpty()) break
                delay(pause)
                val values = read(left.map { plan.requests.getJSONObject(it) }) ?: break
                left = left.filter { i ->
                    val sent = plan.requests.getJSONObject(i)
                    // What cannot be read will not show either.
                    val value = values[sent.getString("did")]?.get("${sent.getInt("siid")}.${sent.getInt("piid")}") ?: return@filter false
                    val done = same(sent.get("value"), value)
                    now[i] = if (done) State(0L) else State(codes[i], value)
                    !done
                }
            }
        }
        return now
    }
    /** Between readings. */
    private val WATCH_MS = listOf(300L, 400L, 600L, 800L, 1_000L)
    private const val WATCH_FOR_MS = 4_000L

    private fun same(sent: Any, read: Any): Boolean =
        if (sent is Number && read is Number) Math.abs(sent.toDouble() - read.toDouble()) < 1e-6 else sent == read

    /** The code each change of [plan] got, in its order; null where Mi Home said nothing of it. */
    suspend fun codes(client: Client, plan: Plan): List<Long?> = codes(plan, send(client, plan))

    private suspend fun send(client: Client, plan: Plan): List<JSONObject> = acting {
        if (plan.action) listOfNotNull(client.call("/miotspec/action", JSONObject().put("params", plan.requests.getJSONObject(0)), change = true) as? JSONObject)
        else (client.call("/miotspec/prop/set", JSONObject().put("params", plan.requests), change = true) as? JSONArray).objects()
    }

    internal fun codes(plan: Plan, answers: List<JSONObject>): List<Long?> = (0 until plan.requests.length()).map { i ->
        val sent = plan.requests.getJSONObject(i)
        val answer = if (plan.action) answers.firstOrNull() else answers.firstOrNull {
            it.optString("did") == sent.optString("did") && it.optInt("siid") == sent.optInt("siid") && it.optInt("piid") == sent.optInt("piid")
        }
        answer?.let(OrbitMijiaCloud::codeOf)
    }

    /** What became of each change of [plan], under one of five states (explained in the control tool's prompt). */
    internal fun outcome(plan: Plan, states: List<State>): JSONObject {
        val told = JSONObject()
        states.forEachIndexed { i, state ->
            val change = JSONObject().put("change", short(plan.lines[i], 2 * MAX_VALUE))
            val name = when {
                state.code == 0L -> "done"
                state.reads != null -> {
                    change.put("wanted", short(plan.requests.getJSONObject(i).get("value"))).put("reads", short(state.reads))
                    "unchanged"
                }
                // A gateway took it for a device that cannot be asked.
                state.code == 1L -> "sent"
                else -> {
                    change.put("reason", reason(state.code))
                    if (open(state.code)) "unknown" else "failed"
                }
            }
            told.put(name, (told.optJSONArray(name) ?: JSONArray()).put(change))
        }
        return told
    }

    val OFFLINE = setOf(-704042011L, -10007L)
    /** The device may have done it all the same. */
    val NO_ANSWER = setOf(null, -704053036L, -704083036L, -10006L)
    val NOT_ALLOWED = setOf(-704010000L, -10005L)

    private fun reason(code: Long?): String = when (code) {
        null -> "Mi Home did not say whether it worked"
        in OFFLINE -> "The device is offline"
        in NO_ANSWER -> "The device did not answer in time"
        -704053100L -> "The device cannot do this in its present state"
        -704030023L, -705201023L, -706012023L -> "This property cannot be changed"
        -704220043L, -706012043L -> "The device refused this value"
        in NOT_ALLOWED -> "This account may not control the device"
        -704042001L, -704090001L -> "The device is no longer there"
        else -> "Mi Home error $code"
    }

    /** A change whose answer got lost may have happened, so it must not simply be sent again. */
    class Uncertain(message: String) : IllegalStateException(message)

    private suspend fun <T> acting(block: suspend () -> T): T = try {
        block()
    } catch (e: OrbitNet.BlockedException) {
        throw e
    } catch (e: OrbitMijiaCloud.Unclear) {
        throw Uncertain("Mi Home did not say whether this was done. Read the device before trying again")
    } catch (e: IOException) {
        throw Uncertain("The connection to Mi Home dropped, so it is unknown whether this was done. Read the device before trying again")
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
}
