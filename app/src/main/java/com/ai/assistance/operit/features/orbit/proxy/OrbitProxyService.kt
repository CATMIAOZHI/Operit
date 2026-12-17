package com.ai.assistance.operit.features.orbit.proxy

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/** What the app asks the proxy process to run. */
@Serializable
data class OrbitProxyStart(
    /** The subscription or profile file, inside [OrbitProxyEngine.home]. */
    val source: String,
    val plan: OrbitProxyPlan,
    val port: Int,
    val webPort: Int,
    /** The health check's door ([OrbitProxyProfile.PROBE_LISTENER]); 0 for the one after [webPort]. */
    val probePort: Int = 0,
    val users: Map<String, String>,
    val selection: Map<String, String> = emptyMap(),
    val generation: Long,
    val appVersion: String = "",
)

/**
 * Runs Concord in the `:proxy` process: loads the Orbit Proxy module, starts the core once for the
 * life of the process and applies the profile the app sends. A process whose core will not run
 * again ends itself, so the app's next bind starts a fresh one.
 */
object OrbitProxyEngine {
    private const val TAG = "OrbitProxy"
    const val PROFILE = "orbit-profile.json"
    /** A newly downloaded or imported subscription, used from the next start if Concord can read it. */
    const val NEXT = "source.next.yaml"
    private const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private var coreStarted = false
    private var initialized = false
    /** The loaded module's folder, for the files it brings besides its libraries. */
    private var moduleDir: File? = null
    @Volatile private var client: ConcordClient? = null
    @Volatile var port = 0
        private set
    @Volatile var generation = 0L
        private set
    @Volatile var running = false
        private set
    @Volatile var lastError: String? = null
        private set

    fun home(context: Context): File = File(context.filesDir, "orbit-proxy").apply { mkdirs() }

    @Synchronized
    fun start(context: Context, start: OrbitProxyStart): JsonObject {
        running = false
        return try {
            val (applied, source) = apply(context, start)
            port = start.port
            generation = start.generation
            running = true
            lastError = null
            buildJsonObject {
                put("ok", true)
                put("warnings", JsonArray(applied.warnings.map(::JsonPrimitive)))
                source?.let { put("source", it) }
                applied.fallback?.let { put("fallback", it) }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "start failed", e)
            lastError = e.message ?: e.javaClass.simpleName
            buildJsonObject {
                put("ok", false)
                put("error", lastError)
            }
        }
    }

    /**
     * Applies the profile; with a new subscription waiting, that one first. It replaces the one
     * before only once Concord runs it: one it cannot read or apply is dropped and the one before
     * runs on. The second value says which ran: "new", "kept" (the new one failed), or null.
     */
    private fun apply(context: Context, start: OrbitProxyStart): Pair<Applied, String?> {
        val client = client(context, start.appVersion)
        val home = home(context)
        // Each start, not only the first: a copy that failed before is tried again.
        placeGeoData(home)
        if (!initialized) {
            client.call("core.init", buildJsonObject {
                put("home", home.absolutePath)
                put("sdkInt", Build.VERSION.SDK_INT)
            })
            initialized = true
        }
        val next = File(home, NEXT)
        val source = File(home, start.source)
        if (!next.isFile) return applySource(client, home, source, start) to null
        return try {
            val applied = applySource(client, home, next, start)
            check(next.renameTo(source)) { OrbitModuleText.get(R.string.orbit_proxy_msg_source_switch) }
            applied to "new"
        } catch (e: Throwable) {
            // With nothing before it, a broken new subscription stops the start and says why.
            if (!source.isFile) throw e
            Log.w(TAG, "new subscription not used", e)
            next.delete()
            val kept = OrbitModuleText.get(R.string.orbit_proxy_msg_source_kept, e.message.orEmpty())
            val applied = applySource(client, home, source, start)
            Applied(listOf(kept) + applied.warnings, applied.fallback) to "kept"
        }
    }

    /** What applying a profile tells the app: [OrbitProxyProfile.Built.fallback] and what to say. */
    private class Applied(val warnings: List<String>, val fallback: String?)

    private fun applySource(client: ConcordClient, home: File, file: File, start: OrbitProxyStart): Applied {
        val config = readSource(client, file)
        val probePort = start.probePort.takeIf { it > 0 } ?: (start.webPort + 1)
        val built = OrbitProxyProfile.build(config, start.plan, start.port, start.webPort, start.users, probePort)
        val profile = File(home, PROFILE)
        profile.writeText(built.profile.toString())
        val applied = client.call("config.apply", buildJsonObject {
            // Concord opens a caller's path as given: relative ones would be read from "/", not its home.
            put("profile", buildJsonObject { put("path", profile.absolutePath) })
            put("overlay", built.overlay)
            put("selection", JsonObject(start.selection.mapValues { JsonPrimitive(it.value) }))
        }, 120_000)
        val state = runCatching { client.snapshot("engine.state") }.getOrNull()
        if (!engineRunning(state)) client.call("engine.start", buildJsonObject {}, 60_000)
        val applyWarnings = ((applied as? JsonObject)?.get("warnings") as? JsonArray).orEmpty()
            .mapNotNull { ((it as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull }
            // About Orbit's last rule (OrbitProxyProfile.FINAL_RULE), which is reached when the
            // rules before pass something over: not the user's to fix.
            .filterNot { DEAD_AFTER_MATCH.matches(it) }
        return Applied(built.warnings + applyWarnings, built.fallback)
    }

    private val DEAD_AFTER_MATCH = Regex("""\d+ rules after MATCH are never reached""")

    /**
     * As FlClash: the GeoIP and GeoSite data the module brings go into Concord's home when it has
     * none, so rules by country work at once instead of Concord first downloading them from GitHub
     * (which times out where GitHub is out of reach, and keeps the proxy from starting).
     */
    private fun placeGeoData(home: File) {
        val dir = moduleDir ?: return
        GEO_FILES.forEach { name ->
            val target = File(home, name)
            val bundled = File(dir, "assets/geo/$name")
            if (target.isFile || !bundled.isFile) return@forEach
            val tmp = File(home, "$name.tmp")
            runCatching {
                bundled.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                check(tmp.renameTo(target)) { "Could not place $name" }
            }.onFailure {
                tmp.delete()
                Log.w(TAG, "geo data $name not placed", it)
            }
        }
    }

    private val GEO_FILES = listOf("GEOIP.metadb", "GEOSITE.dat")

    /** What subscriptions are asked with, so they answer with a Clash profile. */
    const val USER_AGENT = "clash.meta FlClash/v0.9.6 Orbit"

    fun readLimited(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            // Checked before the copy grows, so an oversized file never takes more than the limit.
            if (out.size().toLong() + n > MAX_SOURCE_BYTES) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_source_large))
            out.write(buffer, 0, n)
        }
        if (out.size() == 0) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_source_empty))
        return out.toByteArray()
    }

    fun saveNext(context: Context, bytes: ByteArray) {
        val home = home(context)
        val tmp = File(home, "$NEXT.tmp")
        tmp.writeBytes(bytes)
        check(tmp.renameTo(File(home, NEXT))) { OrbitModuleText.get(R.string.orbit_proxy_msg_source_not_saved) }
    }

    /** A Clash profile as it is, or a list of share links turned into nodes. */
    private fun readSource(client: ConcordClient, source: File): JsonObject {
        val read = runCatching {
            client.call("config.read", buildJsonObject { put("profile", buildJsonObject { put("path", source.absolutePath) }) }, 60_000)
        }
        val config = (read.getOrNull() as? JsonObject)?.get("config") as? JsonObject
        if (config != null && (config["proxies"] as? JsonArray).orEmpty().isNotEmpty() || config?.containsKey("proxy-providers") == true) {
            return config!!
        }
        val converted = runCatching {
            client.call("convert.subscription", buildJsonObject { put("profile", buildJsonObject { put("path", source.absolutePath) }) }, 60_000)
        }.getOrNull() as? JsonObject
        val proxies = converted?.get("proxies") as? JsonArray
        if (!proxies.isNullOrEmpty()) return buildJsonObject { put("proxies", proxies) }
        throw OrbitProxyProfile.Invalid(read.exceptionOrNull()?.message?.let { OrbitModuleText.get(R.string.orbit_proxy_msg_source_unreadable, it) } ?: OrbitModuleText.get(R.string.orbit_proxy_msg_source_no_usable))
    }

    private fun engineRunning(state: JsonElement?): Boolean {
        // A stream's first answer: {"snapshot": {"state": "running", ...}}.
        val snapshot = (state as? JsonObject)?.get("snapshot") as? JsonObject ?: return false
        return (snapshot["state"] as? JsonPrimitive)?.contentOrNull == "running"
    }

    private fun client(context: Context, version: String): ConcordClient {
        client?.takeIf { !it.closed }?.let { return it }
        if (!coreStarted) {
            val loaded = NativeModuleStore.get(context).load(NativeModuleTrust.PROXY)
            if (loaded !is NativeModuleStore.LoadResult.Loaded) {
                throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_module_load, (loaded as NativeModuleStore.LoadResult.Failed).reason))
            }
            val core = loaded.manifest.libraries.first { it.endsWith("/libconcord.so") }
            val code = ConcordNative.nativeStart(File(loaded.dir, core).absolutePath)
            if (code != 0) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_core_start, code))
            moduleDir = loaded.dir
            coreStarted = true
        }
        return ConcordClient.open(version).also { client = it }
    }

    /** Not under the start lock: the client takes calls side by side (delay tests of many nodes). */
    fun call(method: String, params: JsonElement?, timeoutMs: Long): JsonObject = try {
        val c = client ?: throw IllegalStateException("The proxy is not running")
        buildJsonObject {
            put("ok", true)
            // The page reads the speed now and then: the stream's first sample, then it ends.
            put("result", if (method in SNAPSHOTS) c.snapshot(method, params as? JsonObject ?: JsonObject(emptyMap()), timeoutMs)
                else c.call(method, params, timeoutMs))
        }
    } catch (e: Throwable) {
        buildJsonObject {
            put("ok", false)
            put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    fun status(): JsonObject = buildJsonObject {
        put("running", running && client?.closed == false)
        put("port", port)
        put("generation", generation)
        lastError?.let { put("error", it) }
    }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

    /** Stream methods the page may read once: their first answer, `{"snapshot": ...}`. */
    private val SNAPSHOTS = setOf("traffic.watch")
}

/** The `:proxy` process's bound service; only this app can bind it. */
class OrbitProxyService : Service() {
    private val binder = object : IOrbitProxy.Stub() {
        override fun start(params: String): String {
            val start = runCatching { OrbitProxyEngine.json.decodeFromString(OrbitProxyStart.serializer(), params) }
                .getOrElse { return buildJsonObject { put("ok", false); put("error", "Bad start parameters") }.toString() }
            return OrbitProxyEngine.start(applicationContext, start).toString()
        }

        override fun call(method: String, params: String?, timeoutMs: Long): String {
            val element = params?.takeIf { it.isNotBlank() }?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
            return OrbitProxyEngine.call(method, element, timeoutMs.coerceIn(1_000, 300_000)).toString()
        }

        override fun status(): String = OrbitProxyEngine.status().toString()
    }

    override fun onCreate() {
        super.onCreate()
        OrbitModuleText.bind(this)
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
