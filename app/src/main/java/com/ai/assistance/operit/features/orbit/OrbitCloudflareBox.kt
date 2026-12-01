package com.ai.assistance.operit.features.orbit

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct HTTPS client for Cloudflare API v4 (https://api.cloudflare.com/client/v4).
 * API tokens stay encrypted in [OrbitServiceAccounts] and are never logged or returned.
 */
internal object OrbitCloudflareBox {
    const val CONNECTOR_ID = "cloudflare"
    private const val API = "https://api.cloudflare.com/client/v4"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val ID_RE = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val NAME_RE = Regex("^[A-Za-z0-9._-]{1,128}$")
    private const val VERIFY_MAX_BYTES = 256L * 1024

    data class Verified(
        val label: String,
        val accountId: String,
        val tokenId: String,
        val subtitle: String,
    )

    private fun checkId(value: String, field: String): String {
        val clean = value.trim()
        require(ID_RE.matches(clean)) { "Invalid $field" }
        return clean
    }

    private fun checkName(value: String, field: String): String {
        val clean = value.trim()
        require(NAME_RE.matches(clean) && !clean.contains("..")) { "Invalid $field" }
        return clean
    }

    private fun request(token: String, url: HttpUrl): Request.Builder = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .header("User-Agent", "Orbit-Android")

    private fun cfError(answer: OrbitConnectorHttp.Answer, what: String): IllegalStateException {
        val msg = runCatching {
            JSONObject(answer.body).optJSONArray("errors")?.optJSONObject(0)?.optString("message")
        }.getOrNull()?.replace(Regex("[\\r\\n]+"), " ")?.trim()?.takeIf { it.isNotBlank() }?.take(140)
        return IllegalStateException(
            "$what failed (HTTP ${answer.status}${if (msg != null) ": $msg" else ""})"
        )
    }

    /** Verifies a Cloudflare API Token and discovers a friendly account/zone label. */
    suspend fun verify(token: String): Verified {
        val clean = token.trim()
        require(clean.isNotEmpty()) { "API Token is required" }
        val verifyAns = OrbitConnectorHttp.call(request(clean, "$API/user/tokens/verify".toHttpUrl()).get().build(), VERIFY_MAX_BYTES)
        if (verifyAns.status == 401) throw IllegalArgumentException("Cloudflare rejected this API token (HTTP 401)")
        if (!verifyAns.ok) throw cfError(verifyAns, "Cloudflare token verification")
        val fullTokenId = withContext(Dispatchers.Default) {
            val vObj = JSONObject(verifyAns.body)
            val status = vObj.optJSONObject("result")?.optString("status").orEmpty()
            require(vObj.optBoolean("success") && status.equals("active", ignoreCase = true)) {
                "Cloudflare token is not active (status: ${status.ifBlank { "unknown" }})"
            }
            vObj.optJSONObject("result")?.optString("id").orEmpty().trim()
        }
        val shortTokenId = fullTokenId.take(8)

        // Best-effort account discovery; only store a default accountId when strictly unique.
        var accountId = ""
        var accountName = ""
        var multiAccount = false
        try {
            val accAns = OrbitConnectorHttp.call(
                request(clean, "$API/accounts".toHttpUrl().newBuilder().addQueryParameter("per_page", "5").build()).get().build(),
                VERIFY_MAX_BYTES,
            )
            if (accAns.ok) {
                withContext(Dispatchers.Default) {
                    val root = JSONObject(accAns.body)
                    val arr = root.optJSONArray("result")
                    val count = arr?.length() ?: 0
                    val total = root.optJSONObject("result_info")?.optInt("total_count", count) ?: count
                    if (count == 1 && total <= 1) {
                        val first = arr!!.getJSONObject(0)
                        accountId = first.optString("id").trim()
                        accountName = first.optString("name").trim()
                    } else if (count > 1 || total > 1) {
                        multiAccount = true
                        val first = arr?.optJSONObject(0)?.optString("name").orEmpty().trim()
                        val totalAccounts = maxOf(count, total)
                        accountName = if (first.isNotEmpty()) "$first (+${totalAccounts - 1})" else "Cloudflare ($totalAccounts accounts)"
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        if (accountName.isBlank() && !multiAccount) {
            try {
                val zAns = OrbitConnectorHttp.call(
                    request(clean, "$API/zones".toHttpUrl().newBuilder().addQueryParameter("per_page", "5").build()).get().build(),
                    VERIFY_MAX_BYTES,
                )
                if (zAns.ok) {
                    withContext(Dispatchers.Default) {
                        val root = JSONObject(zAns.body)
                        val arr = root.optJSONArray("result")
                        val count = arr?.length() ?: 0
                        val total = root.optJSONObject("result_info")?.optInt("total_count", count) ?: count
                        if (count > 0 && arr != null) {
                            accountName = arr.getJSONObject(0).optString("name").trim()
                            val accountIds = LinkedHashSet<String>()
                            for (i in 0 until count) {
                                arr.getJSONObject(i).optJSONObject("account")?.optString("id")
                                    ?.trim()?.takeIf { it.isNotEmpty() }?.let { accountIds += it }
                            }
                            // Only pin default accountId if we saw every zone and they all share one account.
                            if (accountIds.size == 1 && total <= count) {
                                accountId = accountIds.first()
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        val label = accountName.ifBlank { "Cloudflare ($shortTokenId)" }
        val subtitle = when {
            accountId.isNotBlank() -> "Account ${accountId.take(8)}…"
            multiAccount -> "Multi-account token"
            else -> "API Token"
        }
        return Verified(label = label, accountId = accountId, tokenId = fullTokenId, subtitle = subtitle)
    }

    private suspend fun callWithToken(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        token: String,
        what: String,
        req: Request,
    ): JSONObject {
        val ans = OrbitConnectorHttp.call(req)
        if (ans.status == 401) {
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, account.id, account.revision)
            throw OrbitServiceSignInNeeded(
                "${account.label}'s Cloudflare token is no longer valid. Ask the user to reconnect it in Settings → Connectors."
            )
        }
        if (!ans.ok) throw cfError(ans, what)
        val json = JSONObject(ans.body)
        if (!json.optBoolean("success", true)) throw cfError(ans, what)
        return json
    }

    private suspend fun authorized(
        context: Context,
        orbitId: String,
        accountId: String,
        what: String,
        expectedRevision: Long? = null,
        build: (String) -> Request,
    ): JSONObject {
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val token = loaded.secret("token")
        return callWithToken(context, orbitId, loaded.account, token, what, build(token))
    }

    suspend fun cfAccounts(context: Context, orbitId: String, account: OrbitServiceAccount): JSONArray {
        val res = authorized(context, orbitId, account.id, "List Cloudflare accounts") {
            request(it, "$API/accounts".toHttpUrl().newBuilder().addQueryParameter("per_page", "20").build()).get().build()
        }
        val arr = res.optJSONArray("result") ?: JSONArray()
        return JSONArray().apply {
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                put(JSONObject().put("id", a.optString("id")).put("name", a.optString("name")).put("type", a.optString("type")))
            }
        }
    }

    internal suspend fun resolveAccountId(context: Context, orbitId: String, account: OrbitServiceAccount, explicit: String?): String {
        explicit?.trim()?.takeIf { it.isNotEmpty() }?.let { return checkId(it, "account_id") }
        account.config["account_id"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return checkId(it, "account_id") }
        val list = cfAccounts(context, orbitId, account)
        check(list.length() > 0) { "No Cloudflare account_id found; pass account_id or grant Account:Read permission to the token" }
        require(list.length() == 1) {
            "Multiple Cloudflare accounts exist; pass account_id explicitly"
        }
        return checkId(list.getJSONObject(0).optString("id"), "account_id")
    }

    /** Resolves a zone by 32-char hex id or domain name. */
    internal suspend fun resolveZone(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        zone: String,
    ): Pair<String, String> {
        val clean = zone.trim().lowercase()
        require(clean.isNotEmpty()) { "zone (domain or zone id) is required" }
        if (clean.matches(Regex("^[0-9a-f]{32}$"))) {
            val res = authorized(context, orbitId, account.id, "Find zone $clean") {
                request(it, "$API/zones/$clean".toHttpUrl()).get().build()
            }
            val name = res.optJSONObject("result")?.optString("name").orEmpty().ifBlank { clean }
            return clean to name
        }
        val url = "$API/zones".toHttpUrl().newBuilder().addQueryParameter("name", clean).build()
        val res = authorized(context, orbitId, account.id, "Find zone $clean") { request(it, url).get().build() }
        val arr = res.optJSONArray("result") ?: JSONArray()
        require(arr.length() > 0) { "Zone not found: $clean" }
        require(arr.length() == 1) { "Multiple zones match \"$clean\"; pass the 32-character zone_id explicitly" }
        val first = arr.getJSONObject(0)
        return first.optString("id") to first.optString("name")
    }

    /** Fetches one DNS record by ID so delete approval cards can display its type, name and content. */
    internal suspend fun getDnsRecord(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        zoneId: String,
        recordId: String,
    ): JSONObject {
        val zId = checkId(zoneId, "zone_id")
        val rId = checkId(recordId, "record_id")
        val res = authorized(context, orbitId, account.id, "Read DNS record") {
            request(it, "$API/zones/$zId/dns_records/$rId".toHttpUrl()).get().build()
        }
        return res.optJSONObject("result") ?: throw IllegalArgumentException("DNS record not found: $rId")
    }

    suspend fun zones(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        query: String?,
        limit: Int,
    ): JSONObject {
        val max = limit.coerceIn(1, 50)
        val url = "$API/zones".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", max.toString())
            .apply { if (!query.isNullOrBlank()) addQueryParameter("name", "contains:${query.trim()}") }
            .build()
        val res = authorized(context, orbitId, account.id, "List zones") { request(it, url).get().build() }
        val arr = res.optJSONArray("result") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val z = arr.getJSONObject(i)
            val plan = z.optJSONObject("plan")
            out.put(JSONObject()
                .put("id", z.optString("id"))
                .put("name", z.optString("name"))
                .put("status", z.optString("status"))
                .put("plan", plan?.optString("name").orEmpty())
                .put("plan_price", plan?.optInt("price", 0) ?: 0)
                .put("account_id", z.optJSONObject("account")?.optString("id").orEmpty()))
        }
        return JSONObject().put("zones", out).put("count", out.length())
    }

    suspend fun dnsRecords(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        zone: String,
        type: String?,
        name: String?,
        limit: Int,
    ): JSONObject {
        val (zoneId, zoneName) = resolveZone(context, orbitId, account, zone)
        val max = limit.coerceIn(1, 100)
        val url = "$API/zones/$zoneId/dns_records".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", max.toString())
            .apply {
                if (!type.isNullOrBlank()) addQueryParameter("type", type.trim().uppercase())
                if (!name.isNullOrBlank()) addQueryParameter("name", name.trim())
            }
            .build()
        val res = authorized(context, orbitId, account.id, "List DNS records") { request(it, url).get().build() }
        val arr = res.optJSONArray("result") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            out.put(JSONObject()
                .put("id", r.optString("id"))
                .put("type", r.optString("type"))
                .put("name", r.optString("name"))
                .put("content", r.optString("content"))
                .put("proxied", r.optBoolean("proxied"))
                .put("ttl", r.optInt("ttl")))
        }
        return JSONObject().put("zone", zoneName).put("zone_id", zoneId).put("records", out).put("count", out.length())
    }

    suspend fun workers(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        explicitAccountId: String?,
    ): JSONObject {
        val accId = resolveAccountId(context, orbitId, account, explicitAccountId)
        val res = authorized(context, orbitId, account.id, "List Workers") {
            request(it, "$API/accounts/$accId/workers/scripts".toHttpUrl()).get().build()
        }
        val arr = res.optJSONArray("result") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length().coerceAtMost(50)) {
            val w = arr.getJSONObject(i)
            out.put(JSONObject()
                .put("name", w.optString("id"))
                .put("usage_model", w.optString("usage_model"))
                .put("modified_on", w.optString("modified_on")))
        }
        return JSONObject().put("account_id", accId).put("workers", out).put("count", out.length())
    }

    suspend fun pages(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        explicitAccountId: String?,
        project: String?,
    ): JSONObject {
        val accId = resolveAccountId(context, orbitId, account, explicitAccountId)
        if (!project.isNullOrBlank()) {
            val proj = checkName(project, "project")
            val url = "$API/accounts/$accId/pages/projects/$proj/deployments".toHttpUrl().newBuilder()
                .addQueryParameter("per_page", "10").build()
            val res = authorized(context, orbitId, account.id, "List Pages deployments") { request(it, url).get().build() }
            val arr = res.optJSONArray("result") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                out.put(JSONObject()
                    .put("id", d.optString("id"))
                    .put("environment", d.optString("environment"))
                    .put("url", d.optString("url"))
                    .put("status", d.optJSONObject("latest_stage")?.optString("status").orEmpty())
                    .put("created_on", d.optString("created_on")))
            }
            return JSONObject().put("account_id", accId).put("project", proj).put("deployments", out)
        }
        val res = authorized(context, orbitId, account.id, "List Pages projects") {
            request(it, "$API/accounts/$accId/pages/projects".toHttpUrl()).get().build()
        }
        val arr = res.optJSONArray("result") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length().coerceAtMost(50)) {
            val p = arr.getJSONObject(i)
            val latest = p.optJSONObject("latest_deployment")
            out.put(JSONObject()
                .put("name", p.optString("name"))
                .put("subdomain", p.optString("subdomain"))
                .put("production_branch", p.optString("production_branch"))
                .put("latest_status", latest?.optJSONObject("latest_stage")?.optString("status").orEmpty())
                .put("latest_url", latest?.optString("url").orEmpty()))
        }
        return JSONObject().put("account_id", accId).put("projects", out).put("count", out.length())
    }

    /** Free-tier & resource summary across zones, Workers, Pages, and R2 (skips scopes the token lacks). */
    suspend fun overview(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        explicitAccountId: String?,
    ): JSONObject {
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, account.id)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val token = loaded.secret("token")
        val out = JSONObject()
        val errors = JSONArray()
        try {
            val zUrl = "$API/zones".toHttpUrl().newBuilder().addQueryParameter("per_page", "50").build()
            val zArr = callWithToken(context, orbitId, loaded.account, token, "List zones", request(token, zUrl).get().build())
                .optJSONArray("result") ?: JSONArray()
            val zOut = JSONArray()
            for (i in 0 until zArr.length()) {
                val z = zArr.getJSONObject(i)
                val plan = z.optJSONObject("plan")
                zOut.put(JSONObject().put("id", z.optString("id")).put("name", z.optString("name"))
                    .put("status", z.optString("status")).put("plan", plan?.optString("name").orEmpty())
                    .put("plan_price", plan?.optInt("price", 0) ?: 0))
            }
            out.put("zones", zOut)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OrbitServiceSignInNeeded) {
            throw e
        } catch (e: Exception) {
            errors.put("zones: ${e.message}")
        }

        val accId = try {
            explicitAccountId?.trim()?.takeIf { it.isNotEmpty() }?.let { checkId(it, "account_id") }
                ?: loaded.account.config["account_id"]?.trim()?.takeIf { it.isNotEmpty() }?.let { checkId(it, "account_id") }
                ?: run {
                    val aUrl = "$API/accounts".toHttpUrl().newBuilder().addQueryParameter("per_page", "5").build()
                    val arr = callWithToken(context, orbitId, loaded.account, token, "List Cloudflare accounts", request(token, aUrl).get().build())
                        .optJSONArray("result") ?: JSONArray()
                    if (arr.length() == 1) checkId(arr.getJSONObject(0).optString("id"), "account_id") else null
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OrbitServiceSignInNeeded) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (accId != null) {
            out.put("account_id", accId)
            try {
                val res = callWithToken(context, orbitId, loaded.account, token, "List Workers",
                    request(token, "$API/accounts/$accId/workers/scripts".toHttpUrl()).get().build())
                val arr = res.optJSONArray("result") ?: JSONArray()
                val wOut = JSONArray()
                for (i in 0 until arr.length().coerceAtMost(50)) {
                    val w = arr.getJSONObject(i)
                    wOut.put(JSONObject().put("name", w.optString("id")).put("usage_model", w.optString("usage_model")))
                }
                out.put("workers", wOut)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OrbitServiceSignInNeeded) {
                throw e
            } catch (e: Exception) {
                errors.put("workers: ${e.message}")
            }
            try {
                val res = callWithToken(context, orbitId, loaded.account, token, "List Pages projects",
                    request(token, "$API/accounts/$accId/pages/projects".toHttpUrl()).get().build())
                val arr = res.optJSONArray("result") ?: JSONArray()
                val pOut = JSONArray()
                for (i in 0 until arr.length().coerceAtMost(50)) {
                    val p = arr.getJSONObject(i)
                    pOut.put(JSONObject().put("name", p.optString("name")).put("subdomain", p.optString("subdomain")))
                }
                out.put("pages", pOut)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OrbitServiceSignInNeeded) {
                throw e
            } catch (e: Exception) {
                errors.put("pages: ${e.message}")
            }
        }
        if (errors.length() > 0) out.put("skipped", errors)
        return out
    }

    // ---- approved write actions ----

    suspend fun purgeCache(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        zoneId: String,
        zoneName: String,
        everything: Boolean,
        urls: List<String>,
    ): JSONObject {
        val zId = checkId(zoneId, "zone_id")
        val payload = if (everything) JSONObject().put("purge_everything", true)
        else {
            require(urls.isNotEmpty() && urls.size <= 30) { "Provide 1-30 URLs or set everything=true" }
            JSONObject().put("files", JSONArray(urls))
        }
        authorized(context, orbitId, accountId, "Purge cache", expectedRevision) {
            request(it, "$API/zones/$zId/purge_cache".toHttpUrl())
                .post(payload.toString().toRequestBody(JSON_MEDIA)).build()
        }
        return JSONObject().put("purged", true).put("zone", zoneName.ifBlank { zId }).put("everything", everything)
    }

    suspend fun upsertDns(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        zoneId: String,
        zoneName: String,
        recordId: String?,
        type: String,
        name: String,
        content: String,
        proxied: Boolean?,
        ttl: Int?,
    ): JSONObject {
        val zId = checkId(zoneId, "zone_id")
        val cleanType = type.trim().uppercase()
        require(cleanType in setOf("A", "AAAA", "CNAME", "TXT", "MX", "NS", "SRV", "CAA")) {
            "Unsupported DNS record type: $cleanType"
        }
        val bodyObj = JSONObject()
            .put("type", cleanType)
            .put("name", name.trim())
            .put("content", content.trim())
            .put("ttl", ttl?.coerceIn(1, 86400) ?: 1)
        if (proxied != null) bodyObj.put("proxied", proxied)
        val reqBody = bodyObj.toString().toRequestBody(JSON_MEDIA)
        val res = if (recordId.isNullOrBlank()) {
            authorized(context, orbitId, accountId, "Create DNS record", expectedRevision) {
                request(it, "$API/zones/$zId/dns_records".toHttpUrl()).post(reqBody).build()
            }
        } else {
            val id = checkId(recordId, "record_id")
            authorized(context, orbitId, accountId, "Update DNS record", expectedRevision) {
                request(it, "$API/zones/$zId/dns_records/$id".toHttpUrl()).put(reqBody).build()
            }
        }
        val r = res.optJSONObject("result") ?: JSONObject()
        return JSONObject().put("saved", true).put("zone", zoneName.ifBlank { zId }).put("id", r.optString("id"))
            .put("type", r.optString("type")).put("name", r.optString("name")).put("content", r.optString("content"))
    }

    suspend fun deleteDns(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        zoneId: String,
        zoneName: String,
        recordId: String,
        expectedType: String,
        expectedName: String,
        expectedContent: String,
    ): JSONObject {
        val zId = checkId(zoneId, "zone_id")
        val id = checkId(recordId, "record_id")
        require(expectedType.isNotBlank() && expectedName.isNotBlank() && expectedContent.isNotBlank()) {
            "This approval card is missing DNS record details; ask Orbit to request deletion again"
        }
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val token = loaded.secret("token")
        val current = callWithToken(
            context, orbitId, loaded.account, token, "Verify DNS record $id",
            request(token, "$API/zones/$zId/dns_records/$id".toHttpUrl()).get().build(),
        ).optJSONObject("result") ?: throw IllegalStateException("DNS record no longer exists")
        val curType = current.optString("type").trim()
        val curName = current.optString("name").trim()
        val curContent = current.optString("content").trim()
        check(
            curType.equals(expectedType.trim(), ignoreCase = true) &&
                curName.equals(expectedName.trim(), ignoreCase = true) &&
                curContent == expectedContent.trim()
        ) {
            "DNS record changed after the approval card was created ($curType $curName -> $curContent); ask Orbit to request deletion again"
        }
        callWithToken(
            context, orbitId, loaded.account, token, "Delete DNS record",
            request(token, "$API/zones/$zId/dns_records/$id".toHttpUrl()).delete().build(),
        )
        return JSONObject().put("deleted", true).put("zone", zoneName.ifBlank { zId }).put("id", id)
    }

    suspend fun retryPagesDeployment(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        cfAccountId: String,
        project: String,
        deploymentId: String,
    ): JSONObject {
        val accId = checkId(cfAccountId, "cf_account_id")
        val proj = checkName(project, "project")
        val depId = checkId(deploymentId, "deployment_id")
        val res = authorized(context, orbitId, accountId, "Retry Pages deployment", expectedRevision) {
            request(it, "$API/accounts/$accId/pages/projects/$proj/deployments/$depId/retry".toHttpUrl())
                .post("{}".toRequestBody(JSON_MEDIA)).build()
        }
        val d = res.optJSONObject("result") ?: JSONObject()
        return JSONObject().put("triggered", true).put("project", proj).put("id", d.optString("id"))
            .put("url", d.optString("url"))
    }
}
