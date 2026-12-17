package com.ai.assistance.operit.features.orbit.modules

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.DownloadGroup
import com.ai.assistance.operit.util.DownloadItem
import com.ai.assistance.operit.util.DownloadResource
import com.ai.assistance.operit.util.OnDemandResources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Orbit's modules, downloaded from where they are published: a small list of what is there, then
 * the module file for this phone's CPU, installed like an imported one. The list is not trusted
 * for anything but where to look: every module is checked against Orbit's signing key on install,
 * so a file someone swapped in is refused just as an imported one would be.
 */
object NativeModuleDownloads {
    /** The release holding the modules and their list (`modules.json`). */
    private const val BASE = "https://github.com/CATMIAOZHI/OperitResources/releases/download/orbit-modules/"
    private const val CATALOG = "modules.json"
    private const val TAG = "NativeModuleDownloads"
    /** As an imported module file, at most. */
    private const val MAX_BYTES = 800L * 1024 * 1024
    private const val CATALOG_MAX_BYTES = 256L * 1024
    private const val CATALOG_FRESH_MS = 10 * 60 * 1000L

    /** A module file in the list. */
    data class Entry(
        val id: String,
        val version: String,
        val versionCode: Long,
        val abi: String,
        val file: String,
        val bytes: Long,
        val sha256: String,
        /** Where to get it: GitHub, or the mirror the list itself came through. */
        val url: String = "",
    )

    /** How a module download ended. */
    sealed class Outcome {
        data class Installed(val manifest: NativeModuleManifest) : Outcome()
        data class Failed(val error: Throwable) : Outcome()
    }

    // Through Orbit's proxy when it is on, as every download. Each read of the list ends within
    // its call timeout, however slowly a server trickles bytes.
    private val client by lazy {
        com.ai.assistance.operit.features.orbit.proxy.OrbitNet.builder(com.ai.assistance.operit.features.orbit.proxy.OrbitNet.Feature.DOWNLOAD)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val mirrorClient by lazy { client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build() }
    // Outlives the page that started it: leaving the page must not stop a download half done.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var cached: Pair<Long, List<Entry>>? = null

    private val _active = MutableStateFlow<Set<String>>(emptySet())
    /** Modules being downloaded and installed now. */
    val active: StateFlow<Set<String>> = _active

    /** The id of a module's download on the shared download card. */
    fun downloadId(id: String) = "orbit-module-$id"

    private val fileName = Regex("""^[A-Za-z0-9._-]{1,120}\.orbitmod$""")
    private val hex64 = Regex("""^[0-9a-f]{64}$""")

    /**
     * The published modules, read again when the last read is older than ten minutes or [fresh].
     * GitHub and every GitHub mirror Orbit's own updates use, all at once (GitHub is often cut off\n     * in China); the first good list wins, within six seconds. The files then come
     * the same way the list did. A mirror is not trusted with anything: each file's hash and
     * Orbit's signature are checked all the same.
     */
    suspend fun catalog(fresh: Boolean = false): List<Entry> = withContext(Dispatchers.IO) {
        cached?.takeIf { !fresh && System.currentTimeMillis() - it.first < CATALOG_FRESH_MS }?.let { return@withContext it.second }
        val direct = BASE + CATALOG
        // GitHub and its mirrors at once: where GitHub is cut off, nobody waits for it to time out.
        val entries = firstMirror(listOf(direct) + com.ai.assistance.operit.util.GithubReleaseUtil.getMirroredUrls(direct).values)
            ?: error("No address reached the module list")
        entries.also { cached = System.currentTimeMillis() to it }
    }

    /** Reads the list through all [urls] at once; the first good one wins and the rest are let go. */
    private suspend fun firstMirror(urls: Collection<String>): List<Entry>? = kotlinx.coroutines.coroutineScope {
        val winner = kotlinx.coroutines.CompletableDeferred<List<Entry>?>()
        val calls = java.util.concurrent.ConcurrentLinkedQueue<okhttp3.Call>()
        val reads = urls.map { url ->
            launch(Dispatchers.IO) {
                // A request that only starts after the winner is cut off at once, too.
                read(url, mirrorClient) { call -> calls.add(call); if (winner.isCompleted) call.cancel() }?.let { list ->
                    val prefix = url.removeSuffix(CATALOG)
                    winner.complete(list.map { it.copy(url = prefix + it.file) })
                }
            }
        }
        launch { reads.forEach { it.join() }; winner.complete(null) }
        val result = winner.await()
        // Cut the other requests off, so this scope (which waits for its children) ends now.
        calls.forEach { it.cancel() }
        coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        result
    }

    /**
     * The list at [url], or null when it cannot be had there, or what came is not a list with a
     * module in it (a mirror's error page, even one in JSON), so the next address is tried.
     */
    private fun read(url: String, http: OkHttpClient = client, register: (okhttp3.Call) -> Unit = {}): List<Entry>? {
        val call = http.newCall(Request.Builder().url(url).build())
        return runCatching {
        register(call)
        val text = call.execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = response.body ?: error("Empty response")
            // Read no more than the limit, whatever length the server claims (or does not).
            val out = java.io.ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    check(out.size() <= CATALOG_MAX_BYTES) { "List too large" }
                }
            }
            out.toString(Charsets.UTF_8.name())
        }
        parse(text).also { check(it.isNotEmpty()) { "No modules" } }
    }.onFailure {
        // Cut off because another address already answered: nothing went wrong.
        if (call.isCanceled()) return@onFailure
        // Only where and what kind of failure: a message could quote what the mirror sent.
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: "?"
        AppLogger.w(TAG, "Module list not read from $host: ${it.javaClass.simpleName}")
    }.getOrNull()
    }

    /** Entries the list holds for modules Orbit knows; anything else in it is skipped. */
    internal fun parse(text: String): List<Entry> {
        val root = Json.parseToJsonElement(text).jsonObject
        return root["modules"]?.jsonArray.orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            fun s(key: String) = o[key]?.jsonPrimitive?.contentOrNull
            val entry = Entry(
                id = s("id") ?: return@mapNotNull null,
                version = s("version") ?: return@mapNotNull null,
                versionCode = o["versionCode"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null,
                abi = s("abi") ?: return@mapNotNull null,
                file = s("file") ?: return@mapNotNull null,
                bytes = o["bytes"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null,
                sha256 = s("sha256")?.lowercase() ?: return@mapNotNull null,
            )
            entry.takeIf {
                it.id in NativeModuleTrust.KNOWN && fileName.matches(it.file) && hex64.matches(it.sha256) &&
                    it.bytes in 1..MAX_BYTES
            }
        }
    }

    /** The entry for [id] this phone can run. */
    fun entryFor(context: Context, entries: List<Entry>, id: String): Entry? {
        val abi = NativeModuleStore.processAbi(context)
        return entries.filter { it.id == id && it.abi == abi }.maxByOrNull { it.versionCode }
    }

    /**
     * Downloads and installs [entry], then says how it went with [describe] in a toast, so the
     * result is heard on whichever page the user is on by then. Does nothing if it is already going.
     */
    fun start(context: Context, entry: Entry, labelRes: Int, describe: (Outcome) -> String) {
        val app = context.applicationContext
        var started = false
        _active.update { if (entry.id in it) it else { started = true; it + entry.id } }
        if (!started) return
        scope.launch {
            // Named by its hash, so a newer file never resumes an older one's bytes.
            val target = File(app.cacheDir, "orbit-module-downloads/${entry.sha256.take(16)}-${entry.file}")
            val outcome = try {
                val resource = DownloadResource("${entry.sha256.take(16)}-${entry.file}", entry.url.ifEmpty { BASE + entry.file }, entry.bytes, entry.sha256)
                OnDemandResources.downloadNow(
                    app,
                    DownloadGroup(downloadId(entry.id), labelRes, listOf(DownloadItem(target, resource))),
                    retryJob = { start(app, entry, labelRes, describe) },
                )
                val store = NativeModuleStore.get(app)
                val result = store.install(target, expectedId = entry.id, expectedVersionCode = entry.versionCode)
                target.delete()
                result.fold(
                    onSuccess = { manifest ->
                        if (manifest.id == NativeModuleTrust.PROXY) OrbitProxyManager.reloadModule()
                        Outcome.Installed(manifest)
                    },
                    onFailure = { Outcome.Failed(it) },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Could not get ${entry.id}: ${e.message}")
                Outcome.Failed(e)
            } finally {
                _active.update { it - entry.id }
            }
            val text = describe(outcome)
            withContext(Dispatchers.Main) { android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show() }
        }
    }
}
