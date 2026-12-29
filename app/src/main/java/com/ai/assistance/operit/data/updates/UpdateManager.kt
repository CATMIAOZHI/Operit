package com.ai.assistance.operit.data.updates

import android.content.Context
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.util.AppLogger
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.config.DistributionConfig
import com.ai.assistance.operit.data.api.GitHubApiService
import com.ai.assistance.operit.data.api.GitHubRelease
import com.ai.assistance.operit.data.api.GitHubReleaseAsset
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// 更新状态 - 移除下载相关状态
sealed class UpdateStatus {
    object Initial : UpdateStatus()
    object Checking : UpdateStatus()
    data class Available(
            val newVersion: String,
            val updateUrl: String,
            val releaseNotes: String,
            val downloadUrl: String = "" // 保留下载URL字段用于浏览器打开
    ) : UpdateStatus()
    data class PatchAvailable(
            val newVersion: String,
            val updateUrl: String,
            val releaseNotes: String,
            val patchUrl: String,
            val metaUrl: String,
            /** The same version as a whole APK, downloaded instead if the patch cannot be applied. */
            val fullApkUrl: String = ""
    ) : UpdateStatus()
    object UpToDate : UpdateStatus()
    data class Error(val message: String) : UpdateStatus()
}

/** UpdateManager - 处理应用更新的核心类 负责检查更新 */
class UpdateManager private constructor(private val context: Context) {
    private val TAG = "UpdateManager"

    // 更新状态LiveData，可从UI中观察
    private val _updateStatus = MutableLiveData<UpdateStatus>(UpdateStatus.Initial)
    val updateStatus: LiveData<UpdateStatus> = _updateStatus

    init {
        AppLogger.d(TAG, "UpdateManager initialized")
    }

    companion object {
        @Volatile private var INSTANCE: UpdateManager? = null

        fun getInstance(context: Context): UpdateManager {
            return INSTANCE
                    ?: synchronized(this) {
                        INSTANCE ?: UpdateManager(context.applicationContext).also { INSTANCE = it }
                    }
        }

        /**
         * 比较两个版本号
         * @return -1 如果v1 < v2, 0 如果 v1 == v2, 1 如果 v1 > v2
         */
        private data class ParsedVersion(
            val major: Int,
            val minor: Int,
            val patch: Int,
            val patchIndex: Int,
            val ryRevision: Int,
            val devBuild: Int
        )

        private fun baseVersionOf(v: String): String {
            val s = v.trim().removePrefix("v")
            val plusIdx = s.indexOf('+')
            val base = if (plusIdx >= 0) s.substring(0, plusIdx) else s
            return base.substringBefore("-ry.")
        }

        private fun parseVersion(v: String): ParsedVersion {
            val s = v.trim().removePrefix("v")
            val plusIdx = s.indexOf('+')
            val baseWithRy = if (plusIdx >= 0) s.substring(0, plusIdx) else s
            val base = baseWithRy.substringBefore("-ry.")
            val buildSuffix = if (plusIdx >= 0) s.substring(plusIdx + 1) else ""
            val patchIndex = buildSuffix.substringBefore('-').toIntOrNull() ?: 0
            val ryRevision =
                (if (buildSuffix.contains("-ry.")) buildSuffix else baseWithRy)
                    .substringAfter("-ry.", missingDelimiterValue = "")
                    .substringBefore('-')
                    .toIntOrNull() ?: 0
            val devBuild =
                s.substringAfter("-dev.", missingDelimiterValue = "")
                    .substringBefore('-')
                    .toIntOrNull() ?: 0

            val parts = base.split(".")
            val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0

            return ParsedVersion(
                major = major,
                minor = minor,
                patch = patch,
                patchIndex = patchIndex,
                ryRevision = ryRevision,
                devBuild = devBuild
            )
        }

        fun compareVersions(v1: String, v2: String): Int {
            val p1 = parseVersion(v1)
            val p2 = parseVersion(v2)

            if (p1.major != p2.major) return p1.major.compareTo(p2.major)
            if (p1.minor != p2.minor) return p1.minor.compareTo(p2.minor)
            if (p1.patch != p2.patch) return p1.patch.compareTo(p2.patch)
            if (p1.patchIndex != p2.patchIndex) return p1.patchIndex.compareTo(p2.patchIndex)
            if (p1.ryRevision != p2.ryRevision) return p1.ryRevision.compareTo(p2.ryRevision)
            return p1.devBuild.compareTo(p2.devBuild)
        }

        /** 检查更新，返回更新状态 用于从MainActivity直接检查更新 */
        suspend fun checkForUpdates(context: Context, currentVersion: String): UpdateStatus {
            val manager = getInstance(context)
            return manager.checkForUpdatesInternal(currentVersion)
        }
    }

    // 检查由 UpdateManager 自己跑完，不跟着页面取消：离开页面再回来，要么还在查，要么已有结果，
    // 不会停在 Checking 点不动。只在主线程读写。
    private val checkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runningCheck: Deferred<UpdateStatus>? = null

    // 一次检查最多转这么久：分页、Beta 失败后再查正式版都算在内。超时算失败，可以重试。
    private val checkTimeoutMs = 60_000L

    /**
     * 开始一次更新检查（已有检查在跑就等它），返回结果。
     *
     * 状态在主线程直接设置，每次都会先经过 Checking 再给结果。调用方被取消只是不再等，检查照常跑完。
     */
    suspend fun checkForUpdates(currentVersion: String): UpdateStatus {
        val check =
            withContext(Dispatchers.Main.immediate) {
                runningCheck?.takeIf { it.isActive }
                    ?: checkScope.async { runCheck(currentVersion) }.also { runningCheck = it }
            }
        return check.await()
    }

    /** 渠道切换过几次。检查途中变了，那次的结果就作废，见 [runCheck]。只在主线程读写。 */
    private var channelChanges = 0

    /** 切换 Beta 渠道：丢掉旧渠道的结果，按新渠道重新检查。 */
    fun setBetaPlan(enabled: Boolean) {
        checkScope.launch {
            UserPreferencesManager.getInstance(context).saveBetaPlanEnabled(enabled)
            channelChanges++
            if (_updateStatus.value !is UpdateStatus.Checking) _updateStatus.value = UpdateStatus.Initial
            withContext(Dispatchers.IO) { AppUpdateOffer.forget(context) }
            checkForUpdates(BuildConfig.VERSION_NAME)
        }
    }

    private suspend fun runCheck(currentVersion: String): UpdateStatus {
        AppLogger.d(TAG, "checkForUpdates() start: currentVersion=$currentVersion")
        val previous = _updateStatus.value?.takeUnless { it is UpdateStatus.Checking } ?: UpdateStatus.Initial
        _updateStatus.value = UpdateStatus.Checking
        try {
            while (true) {
                val channel = channelChanges
                val result =
                    try {
                        withTimeoutOrNull(checkTimeoutMs) { checkForUpdatesInternal(currentVersion) }
                            ?: UpdateStatus.Error(
                                context.getString(R.string.update_check_failed, context.getString(R.string.request_timeout))
                            ).also { AppLogger.w(TAG, "Update check timed out after ${checkTimeoutMs}ms") }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Update check failed", e)
                        UpdateStatus.Error(context.getString(R.string.update_check_failed, e.message))
                    }
                AppLogger.d(TAG, "checkForUpdates() done: status=${result::class.java.simpleName}")
                // 查的时候换了渠道：这次不算，等着的人都拿新渠道的结果。
                if (channel != channelChanges) continue
                withContext(Dispatchers.IO) { AppUpdateOffer.onChecked(context, result) }
                if (channel == channelChanges) {
                    _updateStatus.value = result
                    AppUpdateDownload.onChecked(context, result)
                    return result
                }
                // 刚写下就换了渠道：写下的也不算。
                withContext(Dispatchers.IO) { AppUpdateOffer.forget(context) }
            }
        } finally {
            // 正常不会走到这里还是 Checking；万一被取消，也别留在 Checking。
            if (_updateStatus.value is UpdateStatus.Checking) _updateStatus.value = previous
        }
    }

    /** 检查更新的内部实现 */
    private suspend fun checkForUpdatesInternal(currentVersion: String): UpdateStatus {
        return withContext(Dispatchers.IO) {
            try {
                val betaEnabled = try {
                    UserPreferencesManager.getInstance(context).isBetaPlanEnabled()
                } catch (_: Exception) {
                    false
                }
                val isPersonalDev = BuildConfig.PERSONAL_DEV_UPDATE_CHANNEL

                AppLogger.d(TAG, "checkForUpdatesInternal(): currentVersion=$currentVersion betaEnabled=$betaEnabled personalDev=$isPersonalDev")

                // Beta 渠道没查成：正式版有新版本照样给，没有就不能说“已是最新”。
                var patchError: Exception? = null
                val patchUpdate: UpdateStatus? =
                    if (isPersonalDev || betaEnabled) {
                        AppLogger.d(TAG, "patch channel enabled, trying patch update releases...")
                        val patch =
                            try {
                                tryFetchLatestPatchUpdate(currentVersion)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // 开发版只看这个渠道：拿不到就是检查失败。
                                if (isPersonalDev) throw e
                                patchError = e
                                null
                            }
                        if (patch != null) {
                            val p = patch as? UpdateStatus.PatchAvailable
                            AppLogger.i(
                                TAG,
                                "patch update found: newVersion=${p?.newVersion} patchUrl=${p?.patchUrl} metaUrl=${p?.metaUrl}"
                            )
                        } else {
                            AppLogger.d(TAG, "no patch update found")
                        }
                        patch
                    } else {
                        null
                    }

                if (isPersonalDev) {
                    return@withContext patchUpdate ?: UpdateStatus.UpToDate
                }

                val repoOwner = DistributionConfig.OWNER
                val repoName = DistributionConfig.SOURCE_REPOSITORY

                val latestRelease = GitHubApiService()
                    .getRepositoryReleases(owner = repoOwner, repo = repoName, page = 1, perPage = 1)
                    .onFailure { AppLogger.e(TAG, "Failed to get release info for $repoOwner/$repoName", it) }
                    .getOrNull()?.firstOrNull()

                AppLogger.d(
                    TAG,
                    "normal release check: repo=$repoOwner/$repoName latest=${latestRelease?.tag_name}"
                )

                if (latestRelease != null) {
                    val latestVersion = latestRelease.tag_name.removePrefix("v")
                    val apkAsset = latestRelease.assets.firstOrNull { it.name.endsWith(".apk") }
                    val normalUpdate: UpdateStatus =
                        if (compareVersions(latestVersion, currentVersion) > 0) {
                            stablePatchFor(latestRelease, latestVersion, apkAsset) ?: UpdateStatus.Available(
                            newVersion = latestVersion,
                            updateUrl = latestRelease.html_url,
                            releaseNotes = latestRelease.body ?: "",
                            downloadUrl = apkAsset?.browser_download_url ?: latestRelease.html_url
                            )
                        } else {
                            UpdateStatus.UpToDate
                        }

                    // 两个渠道都可能给出补丁（PatchAvailable）或完整 APK（Available），统一按
                    // newVersion 比较，避免任何一种无条件压过更高版本的另一渠道更新。
                    val normal = when (normalUpdate) {
                        is UpdateStatus.PatchAvailable -> normalUpdate.newVersion
                        is UpdateStatus.Available -> normalUpdate.newVersion
                        else -> null
                    }
                    val nightly = when (patchUpdate) {
                        is UpdateStatus.PatchAvailable -> patchUpdate.newVersion
                        is UpdateStatus.Available -> patchUpdate.newVersion
                        else -> null
                    }
                    if (nightly != null && normal != null) {
                        val finalStatus = if (compareVersions(normal, nightly) >= 0) {
                            normalUpdate
                        } else {
                            patchUpdate!!
                        }

                        return@withContext finalStatus
                    }

                    patchError?.takeIf { normalUpdate is UpdateStatus.UpToDate }?.let { throw it }
                    val finalStatus = patchUpdate ?: normalUpdate
                    finalStatus
                } else {
                    val finalStatus = patchUpdate ?: UpdateStatus.Error(context.getString(R.string.update_cannot_fetch_info))
                    finalStatus
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error checking for updates", e)
                return@withContext UpdateStatus.Error(context.getString(R.string.update_check_failed, e.message))
            }
        }
    }

    /**
     * The latest stable release as a patch, when it carries one made from exactly the build that is
     * installed (the previous release). A user further behind downloads the whole APK, which is
     * quicker than rebuilding the app once per release they skipped.
     */
    private suspend fun stablePatchFor(
        release: GitHubRelease,
        version: String,
        apkAsset: GitHubReleaseAsset?,
    ): UpdateStatus.PatchAvailable? {
        val patches = release.assets.filter { it.name.startsWith("apkrawpatch_") && it.name.endsWith(".zip") }
        if (patches.isEmpty()) return null
        val installed =
            try {
                sha256Hex(File(context.applicationInfo.sourceDir))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return null
            }
        // tools/hotbuild/build_patch.py names them ..._<base sha256, 12>_<target sha256, 12>.zip, with
        // the meta file patch_<same>.json; the installer checks the whole hashes again.
        val patch = patches.firstOrNull { asset ->
            asset.name.removeSuffix(".zip").split('_').let { it.getOrNull(it.size - 2) }
                ?.lowercase()?.takeIf { it.length == 12 }?.let(installed::startsWith) == true
        } ?: return null
        val metaName = "patch_" + patch.name.removePrefix("apkrawpatch_").removeSuffix(".zip") + ".json"
        val meta = release.assets.firstOrNull { it.name == metaName } ?: return null
        AppLogger.i(TAG, "stable patch found: version=$version patch=${patch.name}")
        return UpdateStatus.PatchAvailable(
            newVersion = version,
            updateUrl = release.html_url,
            releaseNotes = release.body ?: "",
            patchUrl = patch.browser_download_url,
            metaUrl = meta.browser_download_url,
            fullApkUrl = apkAsset?.browser_download_url.orEmpty(),
        )
    }

    private suspend fun tryFetchLatestPatchUpdate(currentVersion: String): UpdateStatus? {
        val api = GitHubApiService()

        val owner = DistributionConfig.OWNER
        val repo = DistributionConfig.NIGHTLY_REPOSITORY

        AppLogger.d(TAG, "tryFetchLatestPatchUpdate(): currentVersion=$currentVersion repo=$owner/$repo")
        val result = api.getAllRepositoryReleases(owner = owner, repo = repo)

        result.exceptionOrNull()?.let { e ->
            AppLogger.w(TAG, "tryFetchLatestPatchUpdate(): api getRepositoryReleases failed", e)
            // 拿不到就是没查成，不能当成没有新版本。
            throw e as? Exception ?: IllegalStateException(e)
        }

        val releases = result.getOrNull() ?: return null

        AppLogger.d(TAG, "tryFetchLatestPatchUpdate(): fetched releases=${releases.size}")
        val currentBase = baseVersionOf(currentVersion)

        var matchedBase = 0
        var newerThanCurrent = 0
        var withAssets = 0
        var best: UpdateStatus.PatchAvailable? = null
        var bestFull: UpdateStatus.Available? = null
        var bestVersion = ""
        var bestTargetSha = ""
        var bestFullVersion = ""
        val isPersonalDev = BuildConfig.PERSONAL_DEV_UPDATE_CHANNEL
        val patchEdges = mutableMapOf<String, MutableSet<String>>()

        for (r in releases) {
            if (r.draft) continue

            val metadata = runCatching { JSONObject(r.body.orEmpty()) }.getOrNull()
            val channel = metadata?.optString("channel", "").orEmpty()
            val applicationId = metadata?.optString("applicationId", "").orEmpty()
            if (isPersonalDev) {
                if (channel != "personal-dev" || applicationId != context.packageName) continue
            } else if (channel == "personal-dev") {
                continue
            }

            val tag = r.tag_name
            val version = tag.removePrefix("v")

            // Patch updates are only valid within the same base version (x.y.z).
            // This prevents cases like 1.7.0+1 being offered 1.7.1+3 (should take 1.7.1 full APK first).
            if (!isPersonalDev && baseVersionOf(version) != currentBase) {
                continue
            }

            matchedBase += 1

            if (compareVersions(version, currentVersion) <= 0) {
                continue
            }

            newerThanCurrent += 1

            // 完整 APK 回退必须与当前安装包同 applicationId，否则安装器无法覆盖更新
            // （例如把 com.rainy.operitry.dev 的 APK 回退给正式版 com.rainy.operitry）。
            // 不能只依赖 channel 过滤：元数据缺失或异常时 channel 为空，会漏过不匹配包。
            val apkAsset = r.assets.firstOrNull { it.name.endsWith(".apk") }
            val apkMatchesPackage = applicationId.isNotBlank() && applicationId == context.packageName
            if (apkAsset != null && apkMatchesPackage &&
                (bestFull == null || compareVersions(version, bestFullVersion) > 0)
            ) {
                bestFullVersion = version
                bestFull = UpdateStatus.Available(
                    newVersion = version,
                    updateUrl = r.html_url,
                    releaseNotes = r.body ?: "",
                    downloadUrl = apkAsset.browser_download_url
                )
            }

            val metaAsset =
                r.assets.firstOrNull { it.name.startsWith("patch_") && it.name.endsWith(".json") }
                    ?: r.assets.firstOrNull { it.name.endsWith(".json") }
            val patchAsset =
                r.assets.firstOrNull { it.name.startsWith("apkrawpatch_") && it.name.endsWith(".zip") }
                    ?: r.assets.firstOrNull { it.name.endsWith(".zip") }
            if (metaAsset == null || patchAsset == null) {
                AppLogger.d(
                    TAG,
                    "patch skip: tag=$tag version=$version hasPatch=${patchAsset != null} hasMeta=${metaAsset != null}"
                )
                continue
            }

            withAssets += 1
            val baseSha = metadata?.optString("baseSha256", "")?.lowercase().orEmpty()
            val targetSha = metadata?.optString("targetSha256", "")?.lowercase().orEmpty()
            if (baseSha.isNotBlank() && targetSha.isNotBlank()) {
                patchEdges.getOrPut(baseSha) { mutableSetOf() } += targetSha
            }

            AppLogger.d(
                TAG,
                "patch candidate: tag=$tag version=$version patch=${patchAsset.name} meta=${metaAsset.name}"
            )

            if (best == null || compareVersions(version, bestVersion) > 0) {
                bestVersion = version
                bestTargetSha = targetSha
                best = UpdateStatus.PatchAvailable(
                    newVersion = version,
                    updateUrl = r.html_url,
                    releaseNotes = r.body ?: "",
                    patchUrl = patchAsset.browser_download_url,
                    metaUrl = metaAsset.browser_download_url,
                    // The same release's whole APK, for when the patch cannot be used after all.
                    fullApkUrl = apkAsset?.takeIf { apkMatchesPackage }?.browser_download_url.orEmpty()
                )
            }
        }

        AppLogger.d(
            TAG,
            "tryFetchLatestPatchUpdate(): scan done matchedBase=$matchedBase newerThanCurrent=$newerThanCurrent withAssets=$withAssets best=$bestVersion"
        )

        if (best == null) {
            AppLogger.d(TAG, "tryFetchLatestPatchUpdate(): no valid patch candidates")
        }
        // 补丁链可达性预检：当前安装 APK 的 SHA-256 必须能通过补丁边到达目标，
        // 否则回退到完整 APK（bestFull），避免安装阶段才失败。
        // 读整个 APK 较慢，只在确实有补丁候选时才算。
        val patchIsReachable =
            best != null && canReachSha(sha256Hex(File(context.applicationInfo.sourceDir)), bestTargetSha, patchEdges)
        return if (patchIsReachable) best ?: bestFull else bestFull
    }

    private fun canReachSha(
        fromSha: String,
        targetSha: String,
        edges: Map<String, Set<String>>
    ): Boolean {
        if (fromSha.isBlank() || targetSha.isBlank()) return false
        val queue = ArrayDeque<String>()
        val visited = mutableSetOf(fromSha.lowercase())
        queue.add(fromSha.lowercase())
        val target = targetSha.lowercase()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current == target) return true
            for (next in edges[current].orEmpty()) {
                if (visited.add(next)) queue.add(next)
            }
        }
        return false
    }

    /** 安装包的 SHA-256；每读一块就看一下是否已取消（检查更新超时或被取消时不再读完整个 APK）。 */
    private suspend fun sha256Hex(file: File): String {
        val coroutine = currentCoroutineContext()
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                coroutine.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
