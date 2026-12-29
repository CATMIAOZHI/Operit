package com.ai.assistance.operit.data.api

import android.os.SystemClock
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.*

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable
data class GitHubRelease(
    val id: Long,
    val tag_name: String,
    val name: String?,
    val body: String?,
    val html_url: String,
    val upload_url: String? = null,
    val published_at: String? = null,
    val created_at: String,
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val assets: List<GitHubReleaseAsset> = emptyList()
)

@Serializable
data class GitHubReleaseAsset(
    val id: Long,
    val name: String,
    val browser_download_url: String,
    val size: Long,
    val download_count: Int,
    val content_type: String
)

/** Reads a public repository's releases, for the app's own updates. */
class GitHubApiService {
    
    private val client = OrbitNet.builder(OrbitNet.Feature.UPDATE)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
                .addHeader("User-Agent", "Operit-MCP-Client")
            if (request.header("Accept") == null) {
                builder.addHeader("Accept", "application/vnd.github.v3+json")
            }
            val newRequest = builder.build()
            chain.proceed(newRequest)
        }
        .build()
    
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    
    companion object {
        // 补丁检查与补丁安装之间共享的 release 列表缓存：检查阶段已经翻完全部分页，
        // 用户紧接着点击安装时不应再重复消耗一次全量 API 配额。缓存只保留很短时间，
        // 避免长期持有陈旧列表。
        private const val RELEASES_CACHE_TTL_MS = 60_000L
        // 拉 release 列表的一次请求最多等这么久（含读响应体）。只有读/连超时的话，
        // 慢网一直零星来数据时会一直等下去，检查更新就一直停在“检查中”。
        private const val RELEASES_CALL_TIMEOUT_SECONDS = 60L
        private val releasesCache = ConcurrentHashMap<String, CachedReleases>()

        private data class CachedReleases(
            val releases: List<GitHubRelease>,
            val cachedAt: Long
        )
    }
    
    /**
     * 获取仓库的Releases
     */
    suspend fun getRepositoryReleases(
        owner: String,
        repo: String,
        page: Int = 1,
        perPage: Int = 30
    ): Result<List<GitHubRelease>> = withContext(Dispatchers.IO) {
        try {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host("api.github.com")
                .addPathSegment("repos")
                .addPathSegment(owner)
                .addPathSegment(repo)
                .addPathSegment("releases")
                .addQueryParameter("page", page.toString())
                .addQueryParameter("per_page", perPage.toString())
                .build()
            
            val requestBuilder = Request.Builder()
                .url(url)

            val call = client.newCall(requestBuilder.build())
            call.timeout().timeout(RELEASES_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val response = fetchCancellable(call)
            if (response.isSuccessful) {
                val responseBody = response.body
                if (responseBody != null) {
                    val releases = json.decodeFromString<List<GitHubRelease>>(responseBody)
                    Result.success(releases)
                } else {
                    Result.failure(Exception("Empty response body"))
                }
            } else {
                Result.failure(Exception("HTTP ${response.code}: ${response.message}"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 获取仓库的全部 Releases（自动翻页直到取完）。
     *
     * 增量补丁链依赖“能看见完整 release 列表”：GitHub 的 /releases 是分页接口，
     * 只取第一页会把发布顺序靠后的历史 release（例如被 daily dev 版本挤到后面的
     * 正式版首跳补丁）漏掉，导致补丁链断链。这里循环翻页直到返回不足一页为止，
     * 并用最大页数保护异常仓库（例如长期存在大量 release 的仓库）。
     */
    suspend fun getAllRepositoryReleases(
        owner: String,
        repo: String,
        perPage: Int = 100
    ): Result<List<GitHubRelease>> = withContext(Dispatchers.IO) {
        try {
            val cacheKey = "$owner/$repo/$perPage"
            releasesCache[cacheKey]?.let { cached ->
                if (SystemClock.elapsedRealtime() - cached.cachedAt <= RELEASES_CACHE_TTL_MS) {
                    return@withContext Result.success(cached.releases)
                }
                // 条件删除：避免并发下把另一个协程刚写入的新值删掉。
                releasesCache.remove(cacheKey, cached)
            }

            val releases = mutableListOf<GitHubRelease>()
            val seenIds = mutableSetOf<Long>()
            var page = 1
            var finished = false
            // GitHub 通过 Link 头给出 rel="last" 总页数，优先用它精确翻到最后一页，
            // 避免“翻到空页才停”在最后一页恰好满 perPage 时多请求一次空页。
            // 解析失败时退回按返回不足一页判断，并保留最大页数保护异常仓库。
            val maxPages = 50
            var lastPage: Int? = null
            while (page <= maxPages) {
                val url = HttpUrl.Builder()
                    .scheme("https")
                    .host("api.github.com")
                    .addPathSegment("repos")
                    .addPathSegment(owner)
                    .addPathSegment(repo)
                    .addPathSegment("releases")
                    .addQueryParameter("page", page.toString())
                    .addQueryParameter("per_page", perPage.toString())
                    .build()

                val requestBuilder = Request.Builder().url(url)

                coroutineContext.ensureActive()
                val call = client.newCall(requestBuilder.build())
                call.timeout().timeout(RELEASES_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                val response = fetchCancellable(call)
                run page@{
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            Exception("HTTP ${response.code}: ${response.message}")
                        )
                    }
                    if (lastPage == null) {
                        lastPage = parseLastPageFromLinkHeader(response.linkHeader)
                    }
                    val responseBody = response.body
                    if (responseBody.isNullOrBlank()) {
                        return@withContext Result.failure(Exception("Empty response body"))
                    }
                    val pageReleases = json.decodeFromString<List<GitHubRelease>>(responseBody)
                    if (pageReleases.isEmpty()) {
                        finished = true
                        return@page
                    }
                    for (release in pageReleases) {
                        if (seenIds.add(release.id)) {
                            releases.add(release)
                        }
                    }
                    if (pageReleases.size < perPage) {
                        finished = true
                        return@page
                    }
                    if (lastPage != null && page >= lastPage) {
                        finished = true
                        return@page
                    }
                }
                if (finished) break
                page += 1
            }
            releasesCache[cacheKey] =
                CachedReleases(releases = releases, cachedAt = SystemClock.elapsedRealtime())
            Result.success(releases)
        } catch (e: CancellationException) {
            // 协程取消必须继续向上传播，不能转成普通网络失败。
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 从 GitHub API 的 Link 响应头解析 rel="last" 指向的总页数。
     * 例如 `<https://api.github.com/repositories/123/releases?per_page=100&page=5>; rel="last"` -> 5。
     * 解析失败返回 null，调用方退回按返回不足一页判断。
     */
    private fun parseLastPageFromLinkHeader(linkHeader: String?): Int? {
        if (linkHeader.isNullOrBlank()) return null
        for (part in linkHeader.split(",")) {
            val segments = part.split(";")
            if (segments.size < 2) continue
            val urlPart = segments[0].trim()
            if (!urlPart.startsWith("<") || !urlPart.endsWith(">")) continue
            val rel = segments.drop(1).map { it.trim() }.firstOrNull { it.startsWith("rel=") } ?: continue
            if (rel.removePrefix("rel=").trim('"') != "last") continue
            val url = urlPart.substring(1, urlPart.length - 1)
            val pageParam = Regex("[?&]page=(\\d+)").find(url)?.groupValues?.get(1) ?: continue
            return pageParam.toIntOrNull()
        }
        return null
    }

    /** 一次请求读完后的结果：成功时响应体已经读完；响应都已关闭。 */
    private class FetchedResponse(
        val isSuccessful: Boolean,
        val code: Int,
        val message: String,
        val linkHeader: String?,
        val body: String?,
    )

    /**
     * 以可取消的方式执行 OkHttp 请求，并在回调里读完响应体再交回：协程取消（包括检查更新的
     * 整体超时）时取消底层 Call，连正在读的响应体也会被打断，不用等这次请求自己的超时。
     */
    private suspend fun fetchCancellable(call: Call): FetchedResponse =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // 已取消时恢复会被忽略。
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    val fetched =
                        try {
                            response.use {
                                FetchedResponse(
                                    isSuccessful = it.isSuccessful,
                                    code = it.code,
                                    message = it.message,
                                    linkHeader = it.header("Link"),
                                    // 失败只用状态码；不读错误正文，免得慢的错误正文拖延或盖掉 HTTP 状态。
                                    body = if (it.isSuccessful) it.body?.string() else null,
                                )
                            }
                        } catch (e: Exception) {
                            continuation.resumeWithException(e)
                            return
                        }
                    continuation.resume(fetched)
                }
            })
        }
}
