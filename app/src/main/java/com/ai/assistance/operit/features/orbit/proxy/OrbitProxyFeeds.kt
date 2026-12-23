package com.ai.assistance.operit.features.orbit.proxy

import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * What the `:proxy` process keeps of the core's streams for the pages (FlClash's logs, DNS
 * records and traffic statistics): the latest log lines and DNS answers, in memory, and the
 * traffic by day, node and domain, in files under the proxy's home that the app reads.
 */
object OrbitProxyFeeds {
    private const val TAG = "OrbitProxyFeeds"
    private const val MAX_LOGS = 1500
    private const val MAX_DNS = 800
    private const val PAGE = 600
    private const val USAGE_EVERY_S = 60L
    private const val USAGE_DAYS = 90
    const val USAGE_DIR = "usage"

    /**
     * How long the core gathers log lines or DNS answers into one batch (its own default is 16 ms):
     * while much goes on, several times fewer batches wake this process. Well within what the core
     * keeps meanwhile (1024 of each), so none is lost for it.
     */
    private const val BATCH_MS = 100

    private class Ring(private val name: String, private val max: Int) {
        private val items = ArrayDeque<Pair<Long, JsonObject>>()
        /** Goes on from the time since boot, so a page that saw an earlier process's entries takes the new ones too. */
        private var seq = android.os.SystemClock.elapsedRealtimeNanos()

        /** A batch of the core's; [dropped] did not fit in the core's own buffer before it. */
        fun take(entries: List<JsonObject>, dropped: Int) {
            if (dropped > 0) Log.w(TAG, "The core dropped $dropped of its $name entries")
            add(entries)
        }

        @Synchronized private fun add(entries: List<JsonObject>) {
            entries.forEach { items.addLast(++seq to it) }
            while (items.size > max) items.removeFirst()
        }

        /**
         * The entries after [after], [PAGE] at most: the oldest ones not seen yet, with `more` when
         * others follow. From 0 (nothing seen) the newest ones.
         */
        @Synchronized fun after(after: Long): JsonObject {
            val from = if (after <= 0L) (items.size - PAGE).coerceAtLeast(0) else newer(after)
            val to = minOf(items.size, from + PAGE)
            val fresh = items.subList(from, to).toList()
            return buildJsonObject {
                put("seq", if (to < items.size) items[to - 1].first else seq)
                put("more", to < items.size)
                put("entries", JsonArray(fresh.map { (n, e) -> JsonObject(e + ("seq" to JsonPrimitive(n))) }))
            }
        }

        /** Where the entries after [after] begin: they are numbered in order without gaps. */
        private fun newer(after: Long): Int =
            items.firstOrNull()?.let { (after + 1 - it.first).coerceIn(0L, items.size.toLong()).toInt() } ?: 0

        @Synchronized fun clear() = items.clear()
    }

    private val logs = Ring("log", MAX_LOGS)
    private val dns = Ring("DNS", MAX_DNS)
    @Volatile private var client: ConcordClient? = null
    private var watches: List<ConcordClient.Watch> = emptyList()
    @Volatile private var home: File? = null
    private var timer: ScheduledExecutorService? = null

    /** Opens the streams on [client] (once for each core session) and starts keeping the traffic. */
    @Synchronized
    fun attach(client: ConcordClient, home: File) {
        this.home = home
        if (this.client === client && watches.all { it.active }) return
        watches.forEach { it.cancel() }
        this.client = client
        // Every line from info up, whatever level the profile logs at; an older core that does not
        // take the switch gets the profile's level.
        val log = client.watch("log.watch", buildJsonObject { put("level", "info"); put("ignoreLogLevel", true); put("maxBatchMs", BATCH_MS) }, logs::take)
            ?: client.watch("log.watch", buildJsonObject { put("level", "info"); put("maxBatchMs", BATCH_MS) }, logs::take)
        val answers = client.watch("dns.watch", buildJsonObject { put("maxBatchMs", BATCH_MS) }, dns::take)
        watches = listOfNotNull(log, answers)
        if (timer == null) {
            timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "orbit-usage").apply { isDaemon = true } }.also {
                it.scheduleWithFixedDelay({ runCatching { collectUsage() } }, USAGE_EVERY_S, USAGE_EVERY_S, TimeUnit.SECONDS)
            }
        }
        // Concord counts only once asked the first time: asked at once, so nothing goes uncounted.
        timer?.schedule({ runCatching { collectUsage() } }, 2, TimeUnit.SECONDS)
    }

    fun logs(after: Long): JsonObject = logs.after(after)
    fun dns(after: Long): JsonObject = dns.after(after)
    fun clearLogs() = logs.clear()
    fun clearDns() = dns.clear()

    /**
     * Takes what the core counted since the last time and adds it to the day's file, then tells
     * the core it is kept. A batch is acknowledged only once it is on disk, so none is lost or
     * counted twice when the process ends between the two.
     */
    @Synchronized
    fun collectUsage() {
        val c = client?.takeIf { !it.closed } ?: return
        val dir = home?.let { File(it, USAGE_DIR) } ?: return
        repeat(4) {
            val batch = c.call("usage.take", JsonObject(emptyMap()), 15_000) as? JsonObject ?: return
            val id = (batch["id"] as? JsonPrimitive)?.longOrNull ?: 0L
            if (id == 0L) return
            val entries = (batch["entries"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            if (!store(dir, id, entries)) return
            c.call("usage.ack", buildJsonObject { put("id", id) }, 15_000)
        }
    }

    private fun store(dir: File, id: Long, entries: List<JsonObject>): Boolean = runCatching {
        if (!dir.isDirectory && !dir.mkdirs()) return false
        // A batch kept before the process ended, then taken again: counted once.
        val seen = File(dir, "last-batch")
        if (seen.isFile && seen.readText().trim() == id.toString()) return true
        val byDay = entries.groupBy { dayOf((it["slot"] as? JsonPrimitive)?.longOrNull ?: System.currentTimeMillis()) }
        byDay.forEach { (day, items) -> addToDay(File(dir, "$day.json"), items) }
        seen.writeText(id.toString())
        prune(dir)
        true
    }.onFailure { Log.w(TAG, "usage not kept", it) }.getOrDefault(false)

    private fun dayOf(millis: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        return "%04d%02d%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }

    private fun hourOf(millis: Long): Int = Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.HOUR_OF_DAY)

    /** One day's file: `rows` of node, domain, direct, up, down; `hours` of up and down. */
    private fun addToDay(file: File, items: List<JsonObject>) {
        val before = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull()
        val rows = LinkedHashMap<String, LongArray>()
        (before?.get("rows") as? JsonArray).orEmpty().filterIsInstance<JsonArray>().forEach { row ->
            val key = row.take(3).joinToString("\u0001") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
            rows[key] = longArrayOf(row.getOrNull(3).long(), row.getOrNull(4).long())
        }
        val hours = Array(24) { h ->
            val pair = ((before?.get("hours") as? JsonArray)?.getOrNull(h) as? JsonArray)
            longArrayOf(pair?.getOrNull(0).long(), pair?.getOrNull(1).long())
        }
        items.forEach { e ->
            fun s(key: String) = (e[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val up = (e["up"] as? JsonPrimitive)?.longOrNull ?: 0L
            val down = (e["down"] as? JsonPrimitive)?.longOrNull ?: 0L
            val direct = (e["direct"] as? JsonPrimitive)?.booleanOrNull == true
            val domain = s("domain").ifEmpty { s("host") }
            val key = listOf(s("node"), domain, if (direct) "1" else "0").joinToString("\u0001")
            val sum = rows.getOrPut(key) { longArrayOf(0, 0) }
            sum[0] += up
            sum[1] += down
            val hour = hours[hourOf((e["slot"] as? JsonPrimitive)?.longOrNull ?: System.currentTimeMillis())]
            hour[0] += up
            hour[1] += down
        }
        val out = buildJsonObject {
            put("rows", buildJsonArray {
                rows.forEach { (key, sum) ->
                    val parts = key.split("\u0001")
                    add(buildJsonArray {
                        add(JsonPrimitive(parts.getOrElse(0) { "" }))
                        add(JsonPrimitive(parts.getOrElse(1) { "" }))
                        add(JsonPrimitive(parts.getOrElse(2) { "0" }))
                        add(JsonPrimitive(sum[0]))
                        add(JsonPrimitive(sum[1]))
                    })
                }
            })
            put("hours", buildJsonArray { hours.forEach { add(buildJsonArray { add(JsonPrimitive(it[0])); add(JsonPrimitive(it[1])) }) } })
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(out.toString())
        check(tmp.renameTo(file)) { "Could not save ${file.name}" }
    }

    private fun prune(dir: File) {
        val keep = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -USAGE_DAYS) }.timeInMillis
        val oldest = dayOf(keep)
        dir.listFiles { f -> f.name.matches(Regex("""\d{8}\.json""")) && f.name.take(8) < oldest }?.forEach { it.delete() }
    }

    private fun JsonElement?.long(): Long = (this as? JsonPrimitive)?.longOrNull ?: 0L

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
