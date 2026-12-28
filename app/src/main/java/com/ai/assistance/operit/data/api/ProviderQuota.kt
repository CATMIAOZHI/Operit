package com.ai.assistance.operit.data.api

import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The subscription windows Operit knows how to display. [MODEL] is one group of models' own
 * allowance (Antigravity's Gemini and Claude), named by its label.
 */
enum class QuotaWindow { FIVE_HOUR, WEEKLY, MONTHLY, MODEL }

/** One window exactly as the provider reports it, normalized to a 0–100 percentage. */
data class ProviderQuotaWindow(
    val window: QuotaWindow,
    val percent: Double,
    /** Rollover time, or null when the provider sent no usable clock (0 and negative are sentinels). */
    val resetAtEpochMillis: Long? = null,
    /** The name shown for a [QuotaWindow.MODEL] window, such as "Gemini". */
    val label: String? = null,
)

/** Account-level quota for a subscription provider, as reported by that provider. */
data class ProviderQuota(
    val windows: List<ProviderQuotaWindow> = emptyList(),
    val creditsUsedUsd: Double? = null,
    val creditsLimitUsd: Double? = null,
    val creditsRemainingUsd: Double? = null,
) {
    val isEmpty: Boolean get() = windows.isEmpty() && creditsLimitUsd == null
}

/**
 * Shared normalization for provider quota payloads. Providers disagree on units and on how they
 * express "no reset"; these helpers are the single place that decides what a number means.
 */
internal object QuotaParsing {
    fun number(value: Any?): Double? = when (value) {
        is Number -> value.toDouble().takeIf { it.isFinite() }
        is String -> value.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    /** Clamp provider-reported percentages: a few surfaces send values outside 0–100. */
    fun percent(value: Any?): Double? = number(value)?.coerceIn(0.0, 100.0)

    /**
     * Accepts epoch milliseconds, epoch seconds, or an ISO-8601 string. Unix 0 and negative values
     * are sentinels for "no reset" rather than a real clock (Command Code sends fiveHour.resetAt: 0).
     */
    fun resetAt(value: Any?): Long? {
        val direct = number(value)
        if (direct != null) return millis(direct)
        val text = (value as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        // RFC-3339 with a "Z" first; some providers emit a numeric offset instead of UTC.
        val parsed = runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()
            ?: runCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
            ?: return null
        return millis(parsed.toDouble())
    }

    fun millis(value: Double): Long? {
        if (!value.isFinite() || value <= 0) return null
        return if (value > 10_000_000_000.0) value.toLong() else (value * 1000).toLong()
    }

    /** Rolling windows carry `{ cap, used, resetAt }`; percent is derived, not reported. */
    fun windowFromUsage(limit: JSONObject?): Pair<Double, Long?>? {
        val row = limit ?: return null
        val cap = number(row.opt("cap")) ?: return null
        val used = number(row.opt("used")) ?: return null
        if (cap <= 0 || used < 0) return null
        val percent = percent(used / cap * 100) ?: return null
        return percent to resetAt(row.opt("resetTime") ?: row.opt("resetAt"))
    }
}

/**
 * Command Code's billing rules, split away from the network calls so the two decisions that are
 * easy to get silently wrong — how `orgId` joins a query string, and when a USD figure is
 * meaningful at all — are directly testable.
 */
internal object CommandCodeQuota {
    data class Spend(val used: Double, val limit: Double, val remaining: Double)

    /** `orgId` is optional: an account without one still answers, just unscoped. Encoded by caller. */
    fun orgIdQuery(encodedOrgId: String?): String =
        encodedOrgId?.takeIf { it.isNotEmpty() }?.let { "?orgId=$it" }.orEmpty()

    /** Appends a query parameter to a URL that may or may not already carry one. */
    fun appendQuery(url: String, parameter: String): String =
        "$url${if (url.contains('?')) "&" else "?"}$parameter"

    /** Rolling windows carry `{ cap, used, resetAt }`; a malformed window is dropped, not zeroed. */
    fun windows(limits: JSONObject?): List<ProviderQuotaWindow> = listOf(
        QuotaWindow.FIVE_HOUR to limits?.optJSONObject("fiveHour"),
        QuotaWindow.WEEKLY to limits?.optJSONObject("weekly"),
    ).mapNotNull { (window, row) ->
        val parsed = QuotaParsing.windowFromUsage(row) ?: return@mapNotNull null
        ProviderQuotaWindow(window, parsed.first, parsed.second)
    }

    /**
     * Spend against the remaining credit pools. An unscoped usage summary is lifetime spend, so
     * "used" only has a denominator once a billing period start scopes the query; without one the
     * whole USD figure is omitted rather than measured against the wrong baseline.
     */
    fun spend(pools: JSONObject?, periodStart: String?, summary: JSONObject?): Spend? {
        if (pools == null) return null
        if (periodStart.isNullOrBlank()) return null
        val used = summary?.let {
            QuotaParsing.number(it.opt("totalCost")) ?: QuotaParsing.number(it.opt("totalMonthlyCredits"))
        } ?: return null
        if (used < 0) return null
        // A pool counts only when it carries a number: an exhausted all-zero account still reports
        // zero remaining, while a non-numeric or absent field means there is nothing to meter.
        val present = listOf("monthlyCredits", "purchasedCredits", "freeCredits")
            .mapNotNull { key -> QuotaParsing.number(pools.opt(key)) }
        if (present.isEmpty()) return null
        val remaining = present.sumOf { it.coerceAtLeast(0.0) }
        val limit = used + remaining
        // A fully spent period (used 0, pools 0) is still a real balance to report, not missing
        // data: the reference shows it against a 0 denominator rather than hiding the row.
        return Spend(used, limit, remaining)
    }
}

/**
 * Grok's billing rules. The weekly credits window is the meter that actually gates prompting, so it
 * is preferred; the legacy monthly dollar pool is the fallback when the weekly envelope is absent.
 */
internal object GrokQuota {
    private const val WEEKLY_PERIOD = "USAGE_PERIOD_TYPE_WEEKLY"

    /**
     * The weekly-credits call is scoped by the JWT subject. The stored account row has no such
     * field, so it is read from the access token itself; without it there is no weekly meter.
     */
    fun userIdFromAccessToken(accessToken: String): String? {
        val payload = accessToken.split('.').getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
        val decoded = try {
            java.util.Base64.getUrlDecoder().decode(padded)
        } catch (_: IllegalArgumentException) {
            return null
        }
        // Read as a raw value, not optString: JSON null would stringify to "null" and be sent as a
        // user id, and a numeric subject is not a user id either.
        val subject = try {
            JSONObject(String(decoded, Charsets.UTF_8)).opt("sub") as? String
        } catch (_: Exception) {
            return null
        }
        return subject?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Weekly credits envelope: `{ config: { creditUsagePercent?, currentPeriod: { type, end } } }`.
     * An omitted percentage is the proto3 default, i.e. nothing used yet, but a period that is not
     * weekly carries no weekly meter at all.
     */
    fun weeklyCredits(body: JSONObject?): Pair<Double, Long?>? {
        val config = body?.optJSONObject("config") ?: return null
        val period = config.optJSONObject("currentPeriod") ?: return null
        if (period.optString("type") != WEEKLY_PERIOD) return null
        val resetAt = QuotaParsing.resetAt(period.opt("end")) ?: return null
        val percent = if (config.has("creditUsagePercent")) {
            QuotaParsing.percent(config.opt("creditUsagePercent")) ?: return null
        } else {
            0.0
        }
        return percent to resetAt
    }

    /** Legacy monthly pool: money arrives as `{ val: <cents> }`; a zero limit is not a meter. */
    fun monthlyDollars(body: JSONObject?): Pair<Double, Long?>? {
        val config = body?.optJSONObject("config") ?: return null
        val limit = cents(config.optJSONObject("monthlyLimit")) ?: return null
        val used = cents(config.optJSONObject("used")) ?: return null
        if (limit <= 0) return null
        val percent = QuotaParsing.percent(used / limit * 100) ?: return null
        return percent to QuotaParsing.resetAt(config.opt("billingPeriodEnd"))
    }

    private fun cents(value: JSONObject?): Double? = QuotaParsing.number(value?.opt("val"))
}

/**
 * OpenCode Go publishes the signed-in key's own subscription windows as JSON, so the app can show
 * usage without scraping the dashboard HTML or handling browser cookies.
 */
class OpenCodeGoQuotaClient(private val client: OkHttpClient = quotaHttpClient()) {
    suspend fun fetch(apiKey: String, endpoint: String): ProviderQuota {
        val url = usageUrl(endpoint) ?: throw IOException("Unexpected OpenCode Go endpoint")
        val json = get(url.toString(), apiKey)
        val usage = json.optJSONObject("usage") ?: throw IOException("OpenCode Go usage is missing")
        // The wire calls the 5-hour window "rolling"; the other two are already named for their span.
        val windows = listOf(
            QuotaWindow.FIVE_HOUR to usage.optJSONObject("rolling"),
            QuotaWindow.WEEKLY to usage.optJSONObject("weekly"),
            QuotaWindow.MONTHLY to usage.optJSONObject("monthly"),
        ).mapNotNull { (window, row) ->
            val percent = QuotaParsing.percent(row?.opt("percent")) ?: return@mapNotNull null
            ProviderQuotaWindow(window, percent, QuotaParsing.resetAt(row.opt("resetsAt")))
        }
        if (windows.isEmpty()) throw IOException("OpenCode Go reported no quota windows")
        return ProviderQuota(windows)
    }

    private suspend fun get(url: String, apiKey: String): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, error: IOException) {
                continuation.resumeWithException(error)
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                try {
                    val json = response.use {
                        if (!it.isSuccessful) throw AccountHttpException(it.code)
                        val source = it.body?.source() ?: throw IOException("Empty quota response")
                        if (source.request(MAX_RESPONSE_BYTES + 1)) throw IOException("Quota response too large")
                        try { JSONObject(source.readUtf8()) }
                        catch (_: JSONException) { throw IOException("Invalid quota response") }
                    }
                    continuation.resume(json)
                } catch (error: Exception) { continuation.resumeWithException(error) }
            }
        })
    }

    companion object {
        private const val QUOTA_PATH = "/zen/go/v1/usage"
        private const val MAX_RESPONSE_BYTES = 512L * 1024

        /**
         * Rewrites any Go endpoint under the official host into the usage endpoint. Returns null for
         * anything else so a user-edited host never receives the configured key.
         */
        fun usageUrl(endpoint: String): HttpUrl? {
            val parsed = endpoint.trim().toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "https" || parsed.host != "opencode.ai") return null
            // Ports other than the https default are not the provider we validated against.
            if (parsed.port != 443) return null
            // Matches what the request path itself accepts, so a config that can chat can also meter.
            if (parsed.encodedPath != "/zen/go" && !parsed.encodedPath.startsWith("/zen/go/")) return null
            return parsed.newBuilder().encodedPath(QUOTA_PATH).query(null).fragment(null).build()
        }
    }
}

/**
 * What the OpenCode Go balance panel remembers between visits. A key is checked automatically only
 * after the user has checked it once by hand and opencode.ai accepted it, so a key left over from
 * another provider is never sent there unasked. Only a SHA-256 fingerprint of key and endpoint is
 * kept on disk; the last result stays in memory so scrolling the settings page does not refetch.
 */
object OpenCodeGoQuotaMemory {
    private const val PREFS = "opencode_go_quota"
    private const val VERIFIED = "verified"
    private const val MAX_VERIFIED = 8
    /** How long a shown balance counts as fresh before an automatic check runs again. */
    const val FRESH_MS = 5 * 60_000L

    private val last = java.util.concurrent.ConcurrentHashMap<String, Pair<ProviderQuota, Long>>()
    private val attempted = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val fetched = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /**
     * Keys whose latest check failed after the balance shown, so coming back still says so; the
     * value is whether opencode.ai refused the key itself (401/403).
     */
    private val failed = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun noteFailure(fingerprint: String, rejected: Boolean) { failed[fingerprint] = rejected }

    fun lastFailed(fingerprint: String): Boolean = failed.containsKey(fingerprint)
    fun lastRejected(fingerprint: String): Boolean = failed[fingerprint] == true
    private const val HEX = "0123456789abcdef"

    /**
     * Every Go endpoint of the official host reads the same usage page, so the key is remembered
     * against that page: two configurations with one key share one check.
     */
    fun fingerprint(apiKey: String, endpoint: String): String {
        val target = OpenCodeGoQuotaClient.usageUrl(endpoint)?.toString() ?: endpoint.trim()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$target\n${apiKey.trim()}".toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        digest.forEachIndexed { i, b ->
            out[i * 2] = HEX[(b.toInt() shr 4) and 0xf]
            out[i * 2 + 1] = HEX[b.toInt() and 0xf]
        }
        return String(out)
    }

    /** A refresh the user asked for counts as the latest attempt, so no automatic one follows it. */
    fun noteAttempt(fingerprint: String) {
        attempted[fingerprint] = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * True at most once per [FRESH_MS] for a key: an automatic check that was cancelled (the page
     * scrolled away) or failed (401, 429, timeout) is not repeated on every return. A refresh the
     * user asks for is not limited.
     */
    fun claimAutoProbe(fingerprint: String): Boolean {
        // Measured on the boot clock, so changing the phone's time neither skips nor stretches the wait.
        val now = android.os.SystemClock.elapsedRealtime()
        val since = listOfNotNull(attempted[fingerprint], fetched[fingerprint]).maxOrNull()
        if (since != null && now - since < FRESH_MS) return false
        attempted[fingerprint] = now
        return true
    }

    fun isVerified(context: android.content.Context, fingerprint: String): Boolean =
        prefs(context).getString(VERIFIED, "").orEmpty().split(',').contains(fingerprint)

    /** The last balance for this key and when it was fetched, if any. */
    fun cached(fingerprint: String): Pair<ProviderQuota, Long>? = last[fingerprint]

    /** Records a balance opencode.ai returned for this key, which also marks the key as checked. */
    fun remember(context: android.content.Context, fingerprint: String, quota: ProviderQuota) {
        last[fingerprint] = quota to System.currentTimeMillis()
        fetched[fingerprint] = android.os.SystemClock.elapsedRealtime()
        failed -= fingerprint
        val prefs = prefs(context)
        synchronized(this) {
            val kept = prefs.getString(VERIFIED, "").orEmpty().split(',').filter { it.isNotEmpty() && it != fingerprint }
            prefs.edit().putString(VERIFIED, (listOf(fingerprint) + kept).take(MAX_VERIFIED).joinToString(",")).apply()
        }
    }

    private fun prefs(context: android.content.Context) =
        context.applicationContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
}

/**
 * Shared OkHttp client for quota probes; short timeout because these are best-effort reads.
 * Redirects are refused rather than followed: a quota probe carries a live API key, so it must not
 * be replayed to whatever host a redirect names.
 */
internal fun quotaHttpClient(): OkHttpClient = OrbitNet.builder(OrbitNet.Feature.MODEL)
    .callTimeout(15, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/**
 * Antigravity reports what is left per model in its model list (`fetchAvailableModels`), not per
 * account. Models share an allowance by family, so one row each for Gemini and Claude, as opencodex
 * shows it: the first model of a family that reports a remaining share decides it.
 */
internal object AntigravityQuota {
    private val argon = Regex("(?:^|[^a-z0-9])argon(?:[^a-z0-9]|$)", RegexOption.IGNORE_CASE)
    private val gemini = Regex("(?:^|[^a-z0-9])gemini(?:[^a-z0-9]|$)", RegexOption.IGNORE_CASE)
    private val claude = Regex("(?:^|[^a-z0-9])(?:claude|3p|gpt|opus|sonnet)(?:[^a-z0-9]|$)", RegexOption.IGNORE_CASE)

    /**
     * The account's allowance from `retrieveUserQuotaSummary`, as opencodex reads it: groups of
     * models (Gemini, Claude and other models, Gemini 4 Argon), each with a 5-hour and a weekly
     * bucket. One row per family and window, Gemini first; empty when the body has none.
     */
    fun summaryWindows(body: JSONObject?): List<ProviderQuotaWindow> {
        val groups = body?.optJSONArray("groups") ?: return emptyList()
        val found = LinkedHashMap<Pair<String, QuotaWindow>, ProviderQuotaWindow>()
        for (g in 0 until groups.length()) {
            val group = groups.optJSONObject(g) ?: continue
            val groupName = group.optString("displayName")
            val groupText = "$groupName ${group.optString("description")}".lowercase()
            // A description that only mentions Argon does not move a whole Gemini group.
            // The shared third-party group names the models it covers (Claude and GPT-OSS).
            val otherModels = if ("gpt" in groupText) "Claude / GPT" else "Claude"
            val groupFamily = when {
                argon.containsMatchIn(groupName) -> "Argon"
                "gemini" in groupText -> "Gemini"
                "claude" in groupText || "3p" in groupText || "gpt" in groupText -> otherModels
                else -> null
            }
            val buckets = group.optJSONArray("buckets") ?: continue
            for (b in 0 until buckets.length()) {
                val bucket = buckets.optJSONObject(b) ?: continue
                val id = "${bucket.optString("bucketId")} ${bucket.optString("displayName")}"
                val text = "${bucket.optString("window")} $id".lowercase()
                val window = when {
                    "week" in text -> QuotaWindow.WEEKLY
                    "5h" in text || "five" in text -> QuotaWindow.FIVE_HOUR
                    else -> continue
                }
                val percent = usedPercent(bucket.optJSONObject("remaining") ?: bucket) ?: continue
                val family = when {
                    argon.containsMatchIn(id) -> "Argon"
                    gemini.containsMatchIn(id) -> "Gemini"
                    claude.containsMatchIn(id) -> otherModels
                    else -> groupFamily ?: groupName.ifBlank { "Antigravity" }
                }
                found.putIfAbsent(family to window,
                    ProviderQuotaWindow(window, percent, QuotaParsing.resetAt(bucket.opt("resetTime")), family))
            }
        }
        val order = listOf("Gemini", "Claude", "Claude / GPT", "Argon")
        return found.values.sortedWith(compareBy<ProviderQuotaWindow>(
            { order.indexOf(it.label).let { i -> if (i < 0) order.size else i } }, { it.label }, { it.window.ordinal },
        ))
    }

    fun windows(body: JSONObject?): List<ProviderQuotaWindow> {
        val models = body?.optJSONObject("models") ?: return emptyList()
        val found = LinkedHashMap<String, ProviderQuotaWindow>()
        for (id in models.keys()) {
            val model = models.optJSONObject(id) ?: continue
            for (info in quotaInfos(model)) {
                val family = family(id, model, info) ?: continue
                val resetAt = QuotaParsing.resetAt(info.opt("resetTime"))
                val known = found[family]
                if (known != null) {
                    // The first share stands; a later entry with the very same share (the same
                    // allowance listed again) may still give it the reset time.
                    if (known.resetAtEpochMillis == null && resetAt != null && usedPercent(info) == known.percent) {
                        found[family] = known.copy(resetAtEpochMillis = resetAt)
                    }
                    continue
                }
                val percent = usedPercent(info) ?: continue
                found[family] = ProviderQuotaWindow(QuotaWindow.MODEL, percent, resetAt, family)
            }
        }
        return listOf("Gemini", "Claude").mapNotNull { found[it] }
    }

    /**
     * The quota entries of one model, in the shapes opencodex reads: `quotaInfo` (one or a list),
     * `quotaInfos` (a list), `quotaInfoByTier` (one or a list per tier). Lists are one level deep.
     */
    private fun quotaInfos(model: JSONObject): List<JSONObject> {
        val found = ArrayList<JSONObject>()
        fun one(value: Any?, tier: String? = null) {
            if (value is JSONObject) found += if (tier == null) value else JSONObject(value.toString()).put("tier", tier)
        }
        fun list(value: Any?, tier: String? = null) {
            if (value is org.json.JSONArray) for (i in 0 until value.length()) one(value.opt(i), tier)
        }
        model.opt("quotaInfo").let { if (it is org.json.JSONArray) list(it) else one(it) }
        list(model.opt("quotaInfos"))
        model.optJSONObject("quotaInfoByTier")?.let { byTier ->
            for (tier in byTier.keys()) byTier.opt(tier).let { if (it is org.json.JSONArray) list(it, tier) else one(it, tier) }
        }
        return found
    }

    private fun family(id: String, model: JSONObject, info: JSONObject): String? {
        val name = model.opt("displayName") as? String ?: ""
        val tier = info.opt("tier") as? String ?: ""
        val text = "$id $name $tier".lowercase()
        return when {
            "gemini" in text -> "Gemini"
            listOf("claude", "opus", "sonnet", "gpt-oss", "gpt_oss").any { it in text } -> "Claude"
            else -> null
        }
    }

    /** Used share from the remaining one (`remainingFraction`, else `remainingPercentage`, both 0–1). */
    private fun usedPercent(info: JSONObject): Double? {
        val remaining = QuotaParsing.number(info.opt("remainingFraction"))
            ?: QuotaParsing.number(info.opt("remainingPercentage"))
            ?: return null
        // Worked out in decimals: 0.55 left is 45% used, not 44.999… shown as 44%.
        val used = java.math.BigDecimal.ONE.subtract(java.math.BigDecimal.valueOf(remaining.coerceIn(0.0, 1.0)))
            .multiply(java.math.BigDecimal(100))
        return QuotaParsing.percent(used.toDouble())
    }
}
