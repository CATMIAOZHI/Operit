package com.ai.assistance.operit.features.orbit

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Direct HTTPS client for GitHub REST API (https://api.github.com) using the user's personal
 * access token kept encrypted in [OrbitServiceAccounts]. Tokens are never logged or returned.
 */
internal object OrbitGitHubBox {
    const val CONNECTOR_ID = "github"
    private const val API = "https://api.github.com"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val REPO_RE = Regex("^[A-Za-z0-9._-]{1,100}/[A-Za-z0-9._-]{1,100}$")
    private const val MAX_SNIPPET = 4000
    private const val VERIFY_MAX_BYTES = 256L * 1024

    data class Verified(val login: String, val name: String)

    internal fun validateRepo(repo: String): Pair<String, String> {
        val clean = repo.trim().removePrefix("https://github.com/").removeSuffix(".git").trim('/')
        require(REPO_RE.matches(clean) && !clean.contains("..")) {
            "repo must be in owner/name format"
        }
        val slash = clean.indexOf('/')
        return clean.substring(0, slash) to clean.substring(slash + 1)
    }

    private fun request(token: String, url: okhttp3.HttpUrl): Request.Builder = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("User-Agent", "Orbit-Android")

    private fun githubError(answer: OrbitConnectorHttp.Answer, what: String): IllegalStateException {
        val msg = runCatching { JSONObject(answer.body).optString("message") }.getOrNull()
            ?.replace(Regex("[\\r\\n]+"), " ")?.trim()?.takeIf { it.isNotBlank() }?.take(140)
        return IllegalStateException(
            "$what failed (HTTP ${answer.status}${if (msg != null) ": $msg" else ""})"
        )
    }

    /** Verifies a GitHub PAT before saving. */
    suspend fun verify(token: String): Verified {
        val clean = token.trim()
        require(clean.isNotEmpty()) { "Token is required" }
        val answer = OrbitConnectorHttp.call(request(clean, "$API/user".toHttpUrl()).get().build(), VERIFY_MAX_BYTES)
        if (answer.status == 401) throw IllegalArgumentException("GitHub rejected this token (HTTP 401)")
        if (!answer.ok) throw githubError(answer, "GitHub verification")
        return withContext(Dispatchers.Default) {
            val obj = JSONObject(answer.body)
            val login = obj.optString("login").trim()
            check(login.isNotEmpty()) { "GitHub did not return a username" }
            Verified(login = login, name = obj.optString("name").trim())
        }
    }

    private suspend fun authorized(
        context: Context,
        orbitId: String,
        accountId: String,
        what: String,
        expectedRevision: Long? = null,
        build: (String) -> Request,
    ): OrbitConnectorHttp.Answer {
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val token = loaded.secret("token")
        val answer = OrbitConnectorHttp.call(build(token))
        if (answer.status == 401) {
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, accountId, loaded.account.revision)
            throw OrbitServiceSignInNeeded(
                "${loaded.account.label}'s GitHub token is no longer valid. Ask the user to reconnect it in Settings → Connectors."
            )
        }
        if (!answer.ok) throw githubError(answer, what)
        return answer
    }

    suspend fun repos(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        query: String?,
        limit: Int,
    ): JSONObject {
        val max = limit.coerceIn(1, 50)
        val url = "$API/user/repos".toHttpUrl().newBuilder()
            .addQueryParameter("sort", "updated")
            .addQueryParameter("per_page", (if (query.isNullOrBlank()) max else 50).toString())
            .build()
        val arr = JSONArray(authorized(context, orbitId, account.id, "List repositories") { request(it, url).get().build() }.body)
        val q = query?.trim()?.lowercase().orEmpty()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            if (out.length() >= max) break
            val r = arr.getJSONObject(i)
            val full = r.optString("full_name")
            val desc = r.optString("description")
            if (q.isNotEmpty() && q !in full.lowercase() && q !in desc.lowercase()) continue
            out.put(JSONObject()
                .put("repo", full)
                .put("private", r.optBoolean("private"))
                .put("description", desc.take(200))
                .put("default_branch", r.optString("default_branch"))
                .put("open_issues", r.optInt("open_issues_count"))
                .put("updated_at", r.optString("updated_at"))
                .put("url", r.optString("html_url")))
        }
        return JSONObject().put("repos", out).put("count", out.length())
    }

    suspend fun notifications(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        all: Boolean,
        limit: Int,
    ): JSONObject {
        val max = limit.coerceIn(1, 50)
        val url = "$API/notifications".toHttpUrl().newBuilder()
            .addQueryParameter("all", all.toString())
            .addQueryParameter("per_page", max.toString())
            .build()
        val arr = JSONArray(authorized(context, orbitId, account.id, "List notifications") { request(it, url).get().build() }.body)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val n = arr.getJSONObject(i)
            val subj = n.optJSONObject("subject")
            val repo = n.optJSONObject("repository")?.optString("full_name").orEmpty()
            out.put(JSONObject()
                .put("id", n.optString("id"))
                .put("repo", repo)
                .put("unread", n.optBoolean("unread"))
                .put("reason", n.optString("reason"))
                .put("type", subj?.optString("type").orEmpty())
                .put("title", subj?.optString("title").orEmpty())
                .put("updated_at", n.optString("updated_at")))
        }
        return JSONObject().put("notifications", out).put("count", out.length())
    }

    suspend fun issues(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        repo: String,
        state: String?,
        kind: String?,
        limit: Int,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        val st = state?.lowercase()?.takeIf { it in setOf("open", "closed", "all") } ?: "open"
        val max = limit.coerceIn(1, 50)
        val url = "$API/repos/$owner/$name/issues".toHttpUrl().newBuilder()
            .addQueryParameter("state", st)
            .addQueryParameter("per_page", max.toString())
            .build()
        val arr = JSONArray(authorized(context, orbitId, account.id, "List issues") { request(it, url).get().build() }.body)
        val filter = kind?.lowercase().orEmpty()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val isPr = item.has("pull_request")
            if (filter == "issue" && isPr) continue
            if (filter == "pr" && !isPr) continue
            val labels = JSONArray()
            item.optJSONArray("labels")?.let { ls ->
                for (j in 0 until ls.length()) labels.put(ls.optJSONObject(j)?.optString("name").orEmpty())
            }
            out.put(JSONObject()
                .put("number", item.optInt("number"))
                .put("kind", if (isPr) "pr" else "issue")
                .put("state", item.optString("state"))
                .put("title", item.optString("title"))
                .put("author", item.optJSONObject("user")?.optString("login").orEmpty())
                .put("comments", item.optInt("comments"))
                .put("labels", labels)
                .put("updated_at", item.optString("updated_at"))
                .put("url", item.optString("html_url")))
        }
        return JSONObject().put("repo", "$owner/$name").put("items", out).put("count", out.length())
    }

    suspend fun issueDetail(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        repo: String,
        number: Int,
        commentLimit: Int,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        require(number > 0) { "number must be positive" }
        val maxComments = commentLimit.coerceIn(0, 30)
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, account.id)
        check(!loaded.account.needsSignIn) { "${loaded.account.label} needs to be connected again in Orbit settings → Connectors" }
        val token = loaded.secret("token")
        suspend fun fetch(url: okhttp3.HttpUrl, what: String): String {
            val ans = OrbitConnectorHttp.call(request(token, url).get().build())
            if (ans.status == 401) {
                OrbitServiceAccounts.markNeedsSignIn(context, orbitId, account.id, loaded.account.revision)
                throw OrbitServiceSignInNeeded("${loaded.account.label}'s GitHub token is no longer valid. Ask the user to reconnect it in Settings → Connectors.")
            }
            if (!ans.ok) throw githubError(ans, what)
            return ans.body
        }
        val item = JSONObject(fetch("$API/repos/$owner/$name/issues/$number".toHttpUrl(), "Read issue #$number"))
        val comments = JSONArray()
        if (maxComments > 0 && item.optInt("comments") > 0) {
            val cUrl = "$API/repos/$owner/$name/issues/$number/comments".toHttpUrl().newBuilder()
                .addQueryParameter("per_page", maxComments.toString())
                .build()
            val arr = JSONArray(fetch(cUrl, "Read issue comments"))
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                comments.put(JSONObject()
                    .put("author", c.optJSONObject("user")?.optString("login").orEmpty())
                    .put("created_at", c.optString("created_at"))
                    .put("body", c.optString("body").take(2000)))
            }
        }
        return JSONObject()
            .put("repo", "$owner/$name")
            .put("number", item.optInt("number"))
            .put("kind", if (item.has("pull_request")) "pr" else "issue")
            .put("state", item.optString("state"))
            .put("title", item.optString("title"))
            .put("author", item.optJSONObject("user")?.optString("login").orEmpty())
            .put("created_at", item.optString("created_at"))
            .put("updated_at", item.optString("updated_at"))
            .put("body", item.optString("body").take(MAX_SNIPPET))
            .put("comments", comments)
            .put("url", item.optString("html_url"))
    }

    suspend fun prFiles(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        repo: String,
        number: Int,
        limit: Int,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        require(number > 0) { "number must be positive" }
        val max = limit.coerceIn(1, 30)
        val url = "$API/repos/$owner/$name/pulls/$number/files".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", max.toString())
            .build()
        val arr = JSONArray(authorized(context, orbitId, account.id, "List PR files") { request(it, url).get().build() }.body)
        val files = JSONArray()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            files.put(JSONObject()
                .put("filename", f.optString("filename"))
                .put("status", f.optString("status"))
                .put("additions", f.optInt("additions"))
                .put("deletions", f.optInt("deletions"))
                .put("patch", f.optString("patch").take(1500)))
        }
        return JSONObject().put("repo", "$owner/$name").put("number", number).put("files", files)
    }

    suspend fun runs(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        repo: String,
        status: String?,
        limit: Int,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        val max = limit.coerceIn(1, 30)
        val url = "$API/repos/$owner/$name/actions/runs".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", max.toString())
            .apply { if (!status.isNullOrBlank()) addQueryParameter("status", status.trim()) }
            .build()
        val obj = JSONObject(authorized(context, orbitId, account.id, "List workflow runs") { request(it, url).get().build() }.body)
        val arr = obj.optJSONArray("workflow_runs") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            out.put(JSONObject()
                .put("id", r.optLong("id"))
                .put("name", r.optString("name"))
                .put("branch", r.optString("head_branch"))
                .put("event", r.optString("event"))
                .put("status", r.optString("status"))
                .put("conclusion", r.optString("conclusion"))
                .put("created_at", r.optString("created_at"))
                .put("url", r.optString("html_url")))
        }
        return JSONObject().put("repo", "$owner/$name").put("runs", out).put("count", out.length())
    }

    suspend fun file(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        repo: String,
        path: String?,
        ref: String?,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        val cleanPath = path?.trim().orEmpty().trim('/')
        require(!cleanPath.split('/').any { it == ".." }) { "Invalid path" }
        val builder = "$API/repos/$owner/$name/contents".toHttpUrl().newBuilder()
        if (cleanPath.isNotEmpty()) cleanPath.split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        if (!ref.isNullOrBlank()) builder.addQueryParameter("ref", ref.trim())
        val body = authorized(context, orbitId, account.id, "Read repository content") {
            request(it, builder.build()).get().build()
        }.body.trim()
        return if (body.startsWith("[")) {
            val arr = JSONArray(body)
            val entries = JSONArray()
            for (i in 0 until arr.length().coerceAtMost(100)) {
                val e = arr.getJSONObject(i)
                entries.put(JSONObject()
                    .put("name", e.optString("name"))
                    .put("type", e.optString("type"))
                    .put("size", e.optLong("size"))
                    .put("path", e.optString("path")))
            }
            JSONObject().put("repo", "$owner/$name").put("path", cleanPath).put("type", "dir").put("entries", entries)
        } else {
            val obj = JSONObject(body)
            val content = if (obj.optString("encoding") == "base64") {
                val raw = obj.optString("content").replace("\n", "").replace("\r", "")
                String(Base64.getDecoder().decode(raw), Charsets.UTF_8)
            } else obj.optString("content")
            JSONObject()
                .put("repo", "$owner/$name")
                .put("path", obj.optString("path"))
                .put("type", obj.optString("type"))
                .put("size", obj.optLong("size"))
                .put("content", content.take(MAX_SNIPPET))
                .apply { if (content.length > MAX_SNIPPET) put("truncated", true) }
        }
    }

    suspend fun search(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        query: String,
        type: String?,
        limit: Int,
    ): JSONObject {
        val q = query.trim()
        require(q.isNotEmpty()) { "search needs query" }
        val max = limit.coerceIn(1, 30)
        val kind = if (type.equals("repos", true)) "repositories" else "issues"
        val url = "$API/search/$kind".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("per_page", max.toString())
            .build()
        val obj = JSONObject(authorized(context, orbitId, account.id, "GitHub search") { request(it, url).get().build() }.body)
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val itObj = arr.getJSONObject(i)
            if (kind == "repositories") {
                out.put(JSONObject()
                    .put("repo", itObj.optString("full_name"))
                    .put("description", itObj.optString("description").take(200))
                    .put("stars", itObj.optInt("stargazers_count"))
                    .put("url", itObj.optString("html_url")))
            } else {
                out.put(JSONObject()
                    .put("number", itObj.optInt("number"))
                    .put("state", itObj.optString("state"))
                    .put("title", itObj.optString("title"))
                    .put("repo_url", itObj.optString("repository_url").removePrefix("$API/repos/"))
                    .put("url", itObj.optString("html_url")))
            }
        }
        return JSONObject().put("type", kind).put("total", obj.optInt("total_count")).put("items", out)
    }

    // ---- approved write actions ----

    suspend fun comment(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        repo: String,
        number: Int,
        body: String,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        require(number > 0) { "number must be positive" }
        require(body.isNotBlank()) { "body is required" }
        val payload = JSONObject().put("body", body).toString().toRequestBody(JSON_MEDIA)
        val ans = authorized(context, orbitId, accountId, "Post GitHub comment", expectedRevision) {
            request(it, "$API/repos/$owner/$name/issues/$number/comments".toHttpUrl()).post(payload).build()
        }
        val res = JSONObject(ans.body)
        return JSONObject().put("posted", true).put("repo", "$owner/$name").put("number", number)
            .put("url", res.optString("html_url"))
    }

    suspend fun createIssue(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        repo: String,
        title: String,
        body: String,
        labels: List<String>,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        require(title.isNotBlank()) { "title is required" }
        val payloadObj = JSONObject().put("title", title).put("body", body)
        if (labels.isNotEmpty()) payloadObj.put("labels", JSONArray(labels))
        val ans = authorized(context, orbitId, accountId, "Create GitHub issue", expectedRevision) {
            request(it, "$API/repos/$owner/$name/issues".toHttpUrl())
                .post(payloadObj.toString().toRequestBody(JSON_MEDIA)).build()
        }
        val res = JSONObject(ans.body)
        return JSONObject().put("created", true).put("repo", "$owner/$name")
            .put("number", res.optInt("number")).put("url", res.optString("html_url"))
    }

    suspend fun setIssueState(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        repo: String,
        number: Int,
        state: String,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        require(number > 0) { "number must be positive" }
        require(state in setOf("open", "closed")) { "state must be open or closed" }
        val payload = JSONObject().put("state", state).toString().toRequestBody(JSON_MEDIA)
        val ans = authorized(context, orbitId, accountId, "Update issue state", expectedRevision) {
            request(it, "$API/repos/$owner/$name/issues/$number".toHttpUrl()).patch(payload).build()
        }
        val res = JSONObject(ans.body)
        return JSONObject().put("updated", true).put("repo", "$owner/$name")
            .put("number", number).put("state", res.optString("state"))
    }

    suspend fun rerunWorkflow(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        repo: String,
        runId: Long,
        failedOnly: Boolean,
    ): JSONObject {
        val (owner, name) = validateRepo(repo)
        require(runId > 0L) { "run_id must be positive" }
        val endpoint = if (failedOnly) "rerun-failed-jobs" else "rerun"
        authorized(context, orbitId, accountId, "Rerun workflow", expectedRevision) {
            request(it, "$API/repos/$owner/$name/actions/runs/$runId/$endpoint".toHttpUrl())
                .post("{}".toRequestBody(JSON_MEDIA)).build()
        }
        return JSONObject().put("triggered", true).put("repo", "$owner/$name").put("run_id", runId)
            .put("failed_only", failedOnly)
    }
}
