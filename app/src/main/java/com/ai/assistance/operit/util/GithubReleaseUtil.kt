package com.ai.assistance.operit.util

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.data.api.GitHubApiService
import com.ai.assistance.operit.data.updates.UpdateNet
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * GitHub Release 工具类
 * 使用统一的 GitHubApiService 来获取 Release 信息
 * 支持自动添加认证头以提高 API 配额
 */
class GithubReleaseUtil(private val context: Context) {
    private val TAG = "GithubReleaseUtil"
    private val githubApiService = GitHubApiService()

    data class ReleaseInfo(
        val version: String,
        val downloadUrl: String,
        val releaseNotes: String,
        val releasePageUrl: String
    )

    data class ProbeResult(
        val ok: Boolean,
        val latencyMs: Long?,
        val bytesPerSec: Long? = null,
        val sampledBytes: Long? = null
    )

    companion object {
        private val GITHUB_MIRRORS = linkedMapOf(
            "Ghfast" to "https://ghfast.top/",
            "GhProxy" to "https://ghproxy.com/",
            "GhProxyNet" to "https://ghproxy.net/",
            "GhProxyMirror" to "https://mirror.ghproxy.com/",
            "Gh-Proxy" to "https://gh-proxy.com/",
            "GitMirror" to "https://hub.gitmirror.com/",
            "Moeyy" to "https://github.moeyy.xyz/",
            "Workers" to "https://github.abskoop.workers.dev/",
            "H233" to "https://gh.h233.eu.org/",
            "Gh1888866" to "https://ghproxy.1888866.xyz/",
            "GhProxyCfd" to "https://ghproxy.cfd/",
            "BokiMoe" to "https://github.boki.moe/",
            "GhProxyNetHyphen" to "https://gh-proxy.net/",
            "JasonZeng" to "https://gh.jasonzeng.dev/",
            "Monlor" to "https://gh.monlor.com/",
            "FastGitCc" to "https://fastgit.cc/",
            "Tbedu" to "https://github.tbedu.top/",
            "FirewallLxstd" to "https://firewall.lxstd.org/",
            "Ednovas" to "https://github.ednovas.xyz/",
            "GeekerTao" to "https://ghfile.geekertao.top/",
            "Chjina" to "https://gh.chjina.com/",
            "Hwinzniej" to "https://ghpxy.hwinzniej.top/",
            "CrashMc" to "https://cdn.crashmc.com/",
            "Yylx" to "https://git.yylx.win/",
            "Mrhjx" to "https://gitproxy.mrhjx.cn/",
            "Cxkpro" to "https://ghproxy.cxkpro.top/",
            "Xxooo" to "https://gh.xxooo.cf/",
            "Limoruirui" to "https://github.limoruirui.com/",
            "Llkk" to "https://gh.llkk.cc/",
            "Npee" to "https://down.npee.cn/?",
            "Nxnow" to "https://gh.nxnow.top/",
            "Zwy" to "https://gh.zwy.one/",
            "Monkeyray" to "https://ghproxy.monkeyray.net/",
            "Xx9527" to "https://gh.xx9527.cn/"
        )

        /**
         * 获取镜像加速 URL
         * 用于加速 GitHub 下载
         */
        fun getMirroredUrls(originalUrl: String): Map<String, String> {
            if (!originalUrl.contains("github.com") || !originalUrl.contains("/releases/download/")) {
                return emptyMap()
            }

            return GITHUB_MIRRORS.mapValues { entry ->
                "${entry.value}$originalUrl"
            }
        }

        /** Tries all [urls] at once. */
        suspend fun probeMirrorUrls(urls: Map<String, String>): Map<String, ProbeResult> = coroutineScope {
            urls.entries.map { (name, url) -> async { name to probeUrl(url) } }.awaitAll().toMap()
        }

        /** The source that answered fastest, or null when none could be reached. */
        fun fastest(results: Map<String, ProbeResult>): String? =
            results.entries.filter { it.value.ok }.maxWithOrNull(
                compareBy<Map.Entry<String, ProbeResult>> { it.value.bytesPerSec ?: -1L }
                    .thenByDescending { it.value.latencyMs ?: Long.MAX_VALUE }
            )?.key

        /** [originalUrl] through the source that answers fastest; GitHub itself when none could be reached. */
        suspend fun fastestUrl(originalUrl: String): String {
            val sources = getMirroredUrls(originalUrl) + ("GitHub" to originalUrl)
            return fastest(probeMirrorUrls(sources))?.let(sources::get) ?: originalUrl
        }

        private const val SPEED_TEST_BYTES = 256 * 1024L
        /** A source still sending after this long is measured by what it has brought. */
        private const val SPEED_TEST_MS = 6_000L

        private val prober by lazy {
            UpdateNet.client.newBuilder()
                .connectTimeout(2_500, TimeUnit.MILLISECONDS)
                .readTimeout(2_500, TimeUnit.MILLISECONDS)
                // The limit above starts anew with every byte; this one bounds the whole try.
                .callTimeout(SPEED_TEST_MS + 2_500, TimeUnit.MILLISECONDS)
                .build()
        }

        /** Whether and how fast [url] can be downloaded, known within seconds however slow the source is. */
        suspend fun probeUrl(url: String): ProbeResult {
            val startNs = System.nanoTime()
            fun elapsedMs() = ((System.nanoTime() - startNs) / 1_000_000).coerceAtLeast(1)
            fun failed(why: String): ProbeResult {
                AppLogger.w("GithubReleaseUtil", "Source not usable ($why): $url")
                return ProbeResult(ok = false, latencyMs = null)
            }
            val request = Request.Builder().url(url)
                .header("User-Agent", "Operit")
                .header("Range", "bytes=0-${SPEED_TEST_BYTES - 1}")
                .build()
            return try {
                UpdateNet.fetch(prober.newCall(request)) { response ->
                    if (!response.isSuccessful) return@fetch failed("HTTP ${response.code}")
                    if (UpdateNet.isPage(response)) return@fetch failed("a page")
                    val body = response.body!!.byteStream()
                    val buffer = ByteArray(16 * 1024)
                    var sampled = 0L
                    while (sampled < SPEED_TEST_BYTES && elapsedMs() < SPEED_TEST_MS) {
                        val read = body.read(buffer, 0, minOf(buffer.size.toLong(), SPEED_TEST_BYTES - sampled).toInt())
                        if (read < 0) break
                        sampled += read
                    }
                    if (sampled == 0L) return@fetch failed("EMPTY_BODY")
                    val ms = elapsedMs()
                    ProbeResult(ok = true, latencyMs = ms, bytesPerSec = sampled * 1000L / ms, sampledBytes = sampled)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e.javaClass.simpleName)
            }
        }
    }

    /**
     * 获取最新的 Release 信息
     * 如果用户已登录，会自动带上认证头以提高 API 配额
     */
    suspend fun fetchLatestReleaseInfo(repoOwner: String, repoName: String): ReleaseInfo? = withContext(Dispatchers.IO) {
        try {
            val result = githubApiService.getRepositoryReleases(
                owner = repoOwner,
                repo = repoName,
                page = 1,
                perPage = 1
            )

            result.fold(
                onSuccess = { releases ->
                    if (releases.isEmpty()) {
                        AppLogger.e(TAG, "No releases found for $repoOwner/$repoName")
                        return@withContext null
                    }

                    val latestRelease = releases.first()
                    val tagName = latestRelease.tag_name
                    val version = tagName.removePrefix("v")

                    // 查找 APK 资源
                    val apkAsset = latestRelease.assets.find { it.name.endsWith(".apk") }
                    val downloadUrl = apkAsset?.browser_download_url ?: latestRelease.html_url

                    ReleaseInfo(
                        version = version,
                        downloadUrl = downloadUrl,
                        releaseNotes = latestRelease.body ?: "",
                        releasePageUrl = latestRelease.html_url
                    )
                },
                onFailure = { exception ->
                    AppLogger.e(TAG, "Failed to get release info for $repoOwner/$repoName", exception)
                    null
                }
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error fetching latest release info for $repoOwner/$repoName", e)
            null
        }
    }
} 
