package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A WATCH on notifications reads what arrived since its last handled check from the notification
 * history, so one the user cleared in between is still seen. The place it reached rides in the
 * task's fingerprint, which becomes the baseline only once Orbit handled the result: a check that
 * fails or is not handled reads the same notifications again next time.
 *
 * `notifications`, `notifications:<package>,<package>`, either followed by `?match=<query>` and/or
 * `&skip=<words>` (`?skip=` when alone), with the words of [OrbitNotificationHistory.Filter].
 */
internal object OrbitNotificationWatch {
    private const val NAME = "notifications"
    private const val CURSOR = "notifications-after:"
    /** The listed notifications; with the header and the per-app count it stays inside what a chat wake shows of a source (6000 characters). */
    private const val TEXT_BUDGET = 4_400
    /** Apps named in the count of those not listed; the rest are counted together. */
    private const val COUNTED_APPS = 8
    private const val ITEM_CHARS = 500
    private const val SHOWN_MAX = 100
    /** How far back a watch's first check (or an older watch's first check after the update) looks. */
    const val FIRST_LOOK_BACK_MS = 24 * 3_600_000L
    private val PACKAGE = Regex("[A-Za-z0-9_.]{1,120}")
    /** Words may not hold the characters that separate the parts of the source. */
    private val WORDS = Regex("[^?&=]{1,200}")

    data class Spec(val apps: List<String>, val match: String, val skip: String) {
        val filter get() = OrbitNotificationHistory.Filter(apps, match, skip, exactApps = true)
    }

    /** [fingerprint] is where the next check starts once this one is handled. */
    data class Check(val wake: Boolean, val observation: String, val fingerprint: String)

    fun isNotifications(source: String) = source == NAME || source.startsWith("$NAME:") || source.startsWith("$NAME?")

    fun parse(source: String): Spec {
        require(isNotifications(source)) { "not a notifications watch" }
        val head = source.substringBefore('?')
        val apps = head.substringAfter(':', "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        require(apps.all { PACKAGE.matches(it) }) { "notifications:<package>,<package> takes app package names" }
        var match = ""
        var skip = ""
        source.substringAfter('?', "").takeIf { it.isNotEmpty() }?.split('&')?.forEach { part ->
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "").trim()
            require(WORDS.matches(value)) { "$key needs words without ?, & or =" }
            when (key) {
                "match" -> { require(match.isEmpty()) { "match is given twice" }; match = value }
                "skip" -> { require(skip.isEmpty()) { "skip is given twice" }; skip = value }
                else -> error("A notifications watch takes ?match=<words>&skip=<words>; \"$key\" is not one of them")
            }
        }
        return Spec(apps, match, skip).also { it.filter.check() }
    }

    /** Where a handled check of this source reached; null before its first check. */
    fun cursor(fingerprint: String): Long? = fingerprint.takeIf { it.startsWith(CURSOR) }
        ?.removePrefix(CURSOR)?.toLongOrNull()?.takeIf { it >= 0 }

    fun fingerprint(id: Long) = CURSOR + id

    private fun time(millis: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(millis))

    /**
     * [firstSince] is where a check without a place reached starts: when the task was made, or for a
     * watch from before this way of reading, its last handled check; at most [FIRST_LOOK_BACK_MS] ago.
     * It is only asked for when there is no place reached.
     */
    suspend fun check(context: Context, task: OrbitTaskEntity, firstSince: suspend () -> Long): Check {
        val spec = parse(task.source)
        // Kept only while the listener is connected: not ready means this check is skipped, not "nothing new".
        OrbitWatchSources.ensureNotificationsReadable(context)
        val io = kotlinx.coroutines.Dispatchers.IO
        val latest = kotlinx.coroutines.withContext(io) { OrbitNotificationHistory.latestId(context) }
        val always = task.notifyPolicy == "ALWAYS"
        // A place past the newest row means the history was wiped: it starts over like a first check.
        val reached = cursor(task.lastFingerprint)?.takeIf { it <= latest }
        val since = if (reached == null) maxOf(firstSince(), System.currentTimeMillis() - FIRST_LOOK_BACK_MS) else 0L
        val after = reached ?: 0L
        // Nothing kept since the last check: no query at all.
        if (after == latest) return describe(spec, always, latest, emptyList(), emptyList(), since.takeIf { reached == null })
        return kotlinx.coroutines.withContext(io) {
            val counts = OrbitNotificationHistory.countAfter(context, after, latest, spec.filter, since)
            val newest = if (counts.isEmpty()) emptyList()
                else OrbitNotificationHistory.newestAfter(context, after, latest, spec.filter, SHOWN_MAX, since)
            describe(spec, always, latest, counts, newest, since.takeIf { reached == null })
        }
    }

    /**
     * What Orbit is told: the newest that fit, oldest first, and per app how many earlier ones were left
     * out, so a busy app cannot make each check lag further behind. [startedAt] is set on a first check:
     * the time the read actually starts from.
     */
    internal fun describe(spec: Spec, always: Boolean, latest: Long, counts: List<OrbitNotificationHistory.AppCount>,
        newest: List<OrbitNotificationHistory.Item>, startedAt: Long? = null): Check {
        val total = counts.sumOf { it.count }
        val filtered = !spec.filter.empty
        val window = if (startedAt != null) "since ${time(startedAt)}" else "since the last check"
        if (total == 0) {
            val none = if (filtered) "No new notifications matched this watch $window."
                else "No new notifications $window."
            return Check(always, none, fingerprint(latest))
        }
        val shown = mutableListOf<String>()
        val shownPerApp = mutableMapOf<String, Int>()
        var used = 0
        for (item in newest) {
            val title = item.title.replace('\n', ' ')
            val text = item.body.replace('\n', ' ').let { if (it.length > ITEM_CHARS) it.take(ITEM_CHARS) + "…" else it }
            val line = "[${time(item.time)}] ${item.app}" + (if (title.isNotEmpty()) " · $title" else "") +
                (if (text.isNotEmpty()) ": $text" else "") + (if (item.body.length > ITEM_CHARS || item.storedCut) " (cut; id ${item.id})" else "")
            if (shown.isNotEmpty() && used + line.length > TEXT_BUDGET) break
            used += line.length
            shown += line
            shownPerApp[item.pkg] = (shownPerApp[item.pkg] ?: 0) + 1
        }
        val leftApps = counts.mapNotNull { app -> (app.count - (shownPerApp[app.pkg] ?: 0)).takeIf { it > 0 }?.let { app.app to it } }
        val left = leftApps.take(COUNTED_APPS).map { (app, count) -> "${app.take(40)} $count" } +
            leftApps.drop(COUNTED_APPS).takeIf { it.isNotEmpty() }
                ?.let { rest -> listOf("${rest.size} other apps ${rest.sumOf { it.second }}") }.orEmpty()
        val out = StringBuilder()
        out.append(if (filtered) "New notifications matching this watch $window: $total" else
            "New notifications $window: $total")
        if (left.isNotEmpty()) out.append("; the newest ${shown.size} are listed")
        out.append(" (oldest first).\n")
        shown.asReversed().forEach { out.append(it).append('\n') }
        if (left.isNotEmpty()) {
            out.append("Earlier ones not listed: ${left.joinToString(", ")}. ")
                .append("If they may matter, read them with orbit_device notifications.search.\n")
        }
        return Check(true, out.toString().trimEnd(), fingerprint(latest))
    }
}
