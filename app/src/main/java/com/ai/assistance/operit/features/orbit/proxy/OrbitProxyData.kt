package com.ai.assistance.operit.features.orbit.proxy

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Calendar
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Traffic by what moved it: a name, up and down bytes. */
data class OrbitUsageRow(val name: String, val up: Long, val down: Long) {
    val total: Long get() = up + down
}

/** The traffic of some days (FlClash's traffic statistics). */
data class OrbitUsageSummary(
    val up: Long,
    val down: Long,
    /** By day, oldest first, as yyyyMMdd. */
    val days: List<OrbitUsageRow>,
    val domains: List<OrbitUsageRow>,
    val nodes: List<OrbitUsageRow>,
    /** Today's, by hour. */
    val hours: List<OrbitUsageRow>,
    val directBytes: Long,
)

/** The proxy's data the pages read and keep: traffic statistics and backups. */
object OrbitProxyData {
    private const val BACKUP_FILE = "orbit-proxy-backup.zip"
    private const val MANIFEST = "orbit-proxy-backup.json"
    private const val FORMAT = 1

    private fun usageDir(context: Context) = File(OrbitProxyEngine.home(context), OrbitProxyFeeds.USAGE_DIR)

    private fun day(offset: Int): String {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -offset) }
        return "%04d%02d%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }

    /** The last [days] days, today included. */
    suspend fun usage(context: Context, days: Int): OrbitUsageSummary = withContext(Dispatchers.IO) {
        val dir = usageDir(context)
        val dayRows = ArrayList<OrbitUsageRow>()
        val domains = HashMap<String, LongArray>()
        val nodes = HashMap<String, LongArray>()
        var hours = List(24) { OrbitUsageRow("$it", 0, 0) }
        var direct = 0L
        for (offset in days - 1 downTo 0) {
            val name = day(offset)
            val o = runCatching { Json.parseToJsonElement(File(dir, "$name.json").readText()) as? JsonObject }.getOrNull()
            var up = 0L
            var down = 0L
            (o?.get("rows") as? JsonArray).orEmpty().filterIsInstance<JsonArray>().forEach { row ->
                fun s(i: Int) = (row.getOrNull(i) as? JsonPrimitive)?.contentOrNull.orEmpty()
                fun n(i: Int) = (row.getOrNull(i) as? JsonPrimitive)?.longOrNull ?: 0L
                val u = n(3)
                val d = n(4)
                up += u
                down += d
                if (s(2) == "1") direct += u + d
                domains.getOrPut(s(1).ifEmpty { "-" }) { longArrayOf(0, 0) }.let { it[0] += u; it[1] += d }
                val node = if (s(2) == "1") "DIRECT" else s(0).ifEmpty { "-" }
                nodes.getOrPut(node) { longArrayOf(0, 0) }.let { it[0] += u; it[1] += d }
            }
            if (offset == 0) {
                hours = (o?.get("hours") as? JsonArray).orEmpty().mapIndexed { h, pair ->
                    val p = pair as? JsonArray
                    OrbitUsageRow("$h", (p?.getOrNull(0) as? JsonPrimitive)?.longOrNull ?: 0L, (p?.getOrNull(1) as? JsonPrimitive)?.longOrNull ?: 0L)
                }.ifEmpty { hours }
            }
            dayRows += OrbitUsageRow(name, up, down)
        }
        fun top(map: Map<String, LongArray>) = map.map { OrbitUsageRow(it.key, it.value[0], it.value[1]) }.sortedByDescending { it.total }.take(50)
        OrbitUsageSummary(dayRows.sumOf { it.up }, dayRows.sumOf { it.down }, dayRows, top(domains), top(nodes), hours, direct)
    }

    /** Forgets every day's traffic. */
    suspend fun clearUsage(context: Context) = withContext(Dispatchers.IO) {
        usageDir(context).listFiles()?.forEach { if (it.name != "last-batch") it.delete() }
    }

    /** Writes a backup (FlClash's backup): the settings and every profile, without this phone's ports and logins. */
    suspend fun backup(context: Context, out: OutputStream) = withContext(Dispatchers.IO) {
        val settings = OrbitProxySettings.get(context)
        val entries = OrbitProxyLibrary.list()
        ZipOutputStream(out).use { zip ->
            val manifest = buildJsonObject {
                put("format", FORMAT)
                put("active", settings.activeProfileId)
                put("settings", JsonObject(settings.backupValues()))
                put("profiles", OrbitProxyEngine.json.encodeToJsonElement(ListSerializer(OrbitProfileEntry.serializer()), entries))
            }
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest.toString().toByteArray())
            zip.closeEntry()
            entries.forEach { entry ->
                val file = OrbitProxyLibrary.file(entry.id)
                if (!file.isFile) return@forEach
                zip.putNextEntry(ZipEntry("profiles/${entry.id}.yaml"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /** Puts a backup back: its settings, then its profiles, the one in use put in use again. */
    suspend fun restore(context: Context, input: InputStream): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            var manifest: JsonObject? = null
            val files = HashMap<String, ByteArray>()
            var total = 0L
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val bytes = readLimited(zip, 64L * 1024 * 1024 - total)
                    total += bytes.size
                    when {
                        entry.name == MANIFEST -> manifest = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
                        entry.name.startsWith("profiles/") && entry.name.endsWith(".yaml") ->
                            files[entry.name.removePrefix("profiles/").removeSuffix(".yaml")] = bytes
                    }
                }
            }
            fun bad(): Nothing = throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_backup_bad))
            val m = manifest ?: bad()
            if (((m["format"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0) != FORMAT) bad()
            val list = m["profiles"] as? JsonArray ?: bad()
            val entries = runCatching {
                OrbitProxyEngine.json.decodeFromJsonElement(ListSerializer(OrbitProfileEntry.serializer()), list)
            }.getOrElse { bad() }
            // Checked whole before anything changes: profiles, each with its file, ids unique and plain.
            val ids = entries.map { it.id }
            if (entries.isEmpty() || ids.toSet().size != ids.size ||
                ids.any { !it.matches(Regex("""^[A-Za-z0-9]{1,40}$""")) || files[it]?.isNotEmpty() != true }) bad()
            // The one in use must be one of them; only a backup naming none starts with the first.
            val named = (m["active"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            if (named != null && named !in ids) bad()
            val active = named ?: ids.first()
            // One transaction, run on its own (a page closed meanwhile does not stop it halfway),
            // with the network closed and no other start until it is done.
            OrbitProxyLibrary.detached {
                OrbitProxyManager.holdingStarts {
                    val settings = OrbitProxySettings.get(context)
                    var before: Map<String, Any?> = emptyMap()
                    // Settings and profiles as one change of the library: the one in use started;
                    // anything failing puts the settings back too (the proxy then starts as it was
                    // once this is done).
                    OrbitProxyLibrary.restore(
                        entries, files, active,
                        applySettings = {
                            before = settings.snapshotBackupKeys()
                            settings.restoreValues((m["settings"] as? JsonObject).orEmpty())
                            OrbitProxyManager.applyCaTrust(settings.plan)
                            // Its Wi-Fi exceptions count at once, for the start below.
                            OrbitProxyManager.checkWifi(restartNow = false)
                        },
                        putBackSettings = {
                            if (before.isNotEmpty()) settings.putBackSnapshot(before)
                            OrbitProxyManager.applyCaTrust(settings.plan)
                            OrbitProxyManager.checkWifi(restartNow = false)
                        },
                    ).onFailure {
                        OrbitProxyManager.restart()
                        throw it
                    }
                }
            }
            Unit
        }
    }

    private fun readLimited(input: InputStream, left: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size().toLong() + n > left) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_backup_bad))
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun webDav(context: Context): Triple<String, okhttp3.OkHttpClient, String?> {
        val settings = OrbitProxySettings.get(context)
        val base = settings.webDavUrl.trimEnd('/')
        require(base.startsWith("https://") || base.startsWith("http://")) { OrbitModuleText.get(R.string.orbit_proxy_msg_webdav_url) }
        // The password goes in the clear over http: only to this phone or the local network.
        if (base.startsWith("http://") && !localHost(runCatching { java.net.URI(base).host }.getOrNull().orEmpty())) {
            throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_webdav_https))
        }
        val login = settings.webDavUser.takeIf { it.isNotEmpty() }?.let { okhttp3.Credentials.basic(it, settings.webDavPassword) }
        // As every download of the proxy's: through it when it is on, never around it.
        if (settings.enabled && OrbitNet.mode !is OrbitNet.Mode.Ready) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_sub_not_ready))
        return Triple(base, OrbitNet.client(OrbitNet.Feature.SUBSCRIPTION), login)
    }

    /** Uploads a backup to the WebDAV folder (FlClash's WebDAV backup). */
    suspend fun uploadWebDav(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client, login) = webDav(context)
            val bytes = ByteArrayOutputStream().also { backup(context, it) }.toByteArray()
            // The folder may not be there yet: made first, an answer that it is already there is fine.
            runCatching {
                client.newCall(okhttp3.Request.Builder().url("$base/").method("MKCOL", null)
                    .apply { login?.let { header("Authorization", it) } }.build()).execute().close()
            }
            val request = okhttp3.Request.Builder().url("$base/$BACKUP_FILE")
                .put(bytes.toRequestBody("application/zip".toMediaTypeOrNull()))
                .apply { login?.let { header("Authorization", it) } }.build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_sub_http, response.code))
            }
        }
    }

    /** Downloads the WebDAV folder's backup and puts it back. */
    suspend fun restoreWebDav(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client, login) = webDav(context)
            val request = okhttp3.Request.Builder().url("$base/$BACKUP_FILE").apply { login?.let { header("Authorization", it) } }.build()
            val bytes = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_sub_http, response.code))
                response.body!!.byteStream().use { readLimited(it, 64L * 1024 * 1024) }
            }
            restore(context, bytes.inputStream()).getOrThrow()
        }
    }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

    /** This phone, or an address of a home or office network. */
    private fun localHost(host: String): Boolean {
        val h = host.lowercase().removeSurrounding("[", "]")
        if (h == "localhost" || h.endsWith(".local") || h == "::1") return true
        // Only an address written as one: a name that looks like one may point anywhere.
        if (':' in h) return h.startsWith("fd") || h.startsWith("fe80:")
        if (!h.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$"""))) return false
        val parts = h.split('.').map { it.toInt() }
        if (parts.any { it > 255 }) return false
        return parts[0] == 10 || parts[0] == 127 || (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 172 && parts[1] in 16..31) || (parts[0] == 169 && parts[1] == 254)
    }
    private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()
}
