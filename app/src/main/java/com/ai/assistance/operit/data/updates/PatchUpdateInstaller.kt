package com.ai.assistance.operit.data.updates

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.api.GitHubApiService
import com.ai.assistance.operit.util.GithubReleaseUtil
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.math.min

object PatchUpdateInstaller {
    private const val TAG = "PatchUpdateInstaller"
    private const val MAX_CHAIN_STEPS = 64

    private const val COPY_BUFFER_BYTES = 1024 * 1024

    enum class Stage {
        SELECTING_MIRROR,
        DOWNLOADING_META,
        DOWNLOADING_PATCH,
        APPLYING_PATCH,
        VERIFYING_APK,
        READY_TO_INSTALL
    }

    data class MirrorProbeSummary(
        val ok: Boolean,
        val latencyMs: Long?,
        val speedBytesPerSec: Long?
    )

    sealed class ProgressEvent {
        data class StageChanged(val stage: Stage, val message: String) : ProgressEvent()
        data class MirrorProbeStarted(val total: Int) : ProgressEvent()
        data class MirrorProbeResult(
            val name: String,
            val summary: MirrorProbeSummary,
            val completed: Int,
            val total: Int
        ) : ProgressEvent()
        data class MirrorSelected(val name: String) : ProgressEvent()
        data class ChainScanProgress(
            val scanned: Int,
            val total: Int
        ) : ProgressEvent()
        data class DownloadProgress(
            val readBytes: Long,
            val totalBytes: Long?,
            /** Null while nothing comes. */
            val speedBytesPerSec: Long?
        ) : ProgressEvent()
    }


    private val releaseAssetUrlRegex =
        Regex("^https?://github\\.com/([^/]+)/([^/]+)/releases/download/[^/]+/[^?]+(?:\\?.*)?$", RegexOption.IGNORE_CASE)


    private const val WORK_DIR_NAME = "patch_update"

    private data class PatchStep(
        val patchUrl: String,
        val metaUrl: String,
        val baseSha256: String,
        val targetSha256: String,
        val toVersion: String,
        val toPatchIndex: Int,
        val targetVersionLabel: String
    )

    fun installApk(context: Context, apkFile: File) {
        if (BuildConfig.PERSONAL_DEV_UPDATE_CHANNEL) {
            verifyPersonalDevApk(context, apkFile)
        }
        val apkUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
        } else {
            Uri.fromFile(apkFile)
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        context.startActivity(com.ai.assistance.operit.util.ApkInstallIntent.toInstaller(context, intent))
    }

    suspend fun downloadAndPreparePatchUpdateWithProgress(
        context: Context,
        patchUrl: String,
        metaUrl: String,
        onEvent: (ProgressEvent) -> Unit
    ): File = withContext(Dispatchers.IO) {
        onEvent(
            ProgressEvent.StageChanged(
                Stage.SELECTING_MIRROR,
                context.getString(R.string.patch_update_stage_selecting_mirror)
            )
        )
        val mirrorKey = selectFastestMirrorKeyWithProgress(
            patchUrl = patchUrl,
            metaUrl = metaUrl,
            onEvent = onEvent
        )
        onEvent(ProgressEvent.MirrorSelected(mirrorKey))

        downloadAndPreparePatchUpdateInternal(
            context = context,
            patchUrl = patchUrl,
            metaUrl = metaUrl,
            mirrorKey = mirrorKey,
            onEvent = onEvent
        )
    }

    suspend fun downloadAndPreparePatchUpdateWithProgressUsingMirror(
        context: Context,
        patchUrl: String,
        metaUrl: String,
        mirrorKey: String,
        onEvent: (ProgressEvent) -> Unit
    ): File = withContext(Dispatchers.IO) {
        downloadAndPreparePatchUpdateInternal(
            context = context,
            patchUrl = patchUrl,
            metaUrl = metaUrl,
            mirrorKey = mirrorKey,
            onEvent = onEvent
        )
    }

    private suspend fun downloadAndPreparePatchUpdateInternal(
        context: Context,
        patchUrl: String,
        metaUrl: String,
        mirrorKey: String,
        onEvent: (ProgressEvent) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val workDir = prepareCleanWorkDir(context)
        try {
            preparePatchIn(context, workDir, patchUrl, metaUrl, mirrorKey, onEvent)
        } catch (e: Throwable) {
            // A failed patch leaves a copy of the installed APK behind; free it before any full download.
            runCatching { workDir.deleteRecursively() }
            throw e
        }
    }

    private suspend fun preparePatchIn(
        context: Context,
        workDir: File,
        patchUrl: String,
        metaUrl: String,
        mirrorKey: String,
        onEvent: (ProgressEvent) -> Unit
    ): File {
        val targetMetaFile = File(workDir, "target_patch_meta.json")
        val currentApk = File(workDir, "current.apk")
        val nextApk = File(workDir, "next.apk")
        val outApk = File(workDir, "rebuilt.apk")
        val baseApk = File(context.applicationInfo.sourceDir)
        baseApk.copyTo(currentApk, overwrite = true)

        val selectedTargetMetaUrl = selectMirrorUrl(metaUrl, mirrorKey)

        onEvent(
            ProgressEvent.StageChanged(
                Stage.DOWNLOADING_META,
                context.getString(R.string.patch_update_stage_downloading_meta)
            )
        )
        UpdateNet.downloadSmall(selectedTargetMetaUrl, targetMetaFile)
        val targetMeta = JSONObject(targetMetaFile.readText())
        validatePersonalDevMetadata(context, targetMeta)

        val format = targetMeta.optString("format", "")
        if (format != "apkraw-1") {
            throw IllegalStateException("Unsupported patch format: $format")
        }

        val baseShaActual = sha256Hex(currentApk)
        onEvent(
            ProgressEvent.StageChanged(
                Stage.VERIFYING_APK,
                context.getString(R.string.patch_update_stage_resolving_chain)
            )
        )
        val chain = resolvePatchChain(
            context = context,
            patchUrl = patchUrl,
            metaUrl = metaUrl,
            currentBaseSha = baseShaActual,
            targetMeta = targetMeta,
            onEvent = onEvent
        )

        if (chain.isEmpty()) {
            throw IllegalStateException("No applicable patch steps")
        }

        for ((index, step) in chain.withIndex()) {
            coroutineContext.ensureActive()

            val stepNo = index + 1
            val total = chain.size
            val stepMetaFile = File(workDir, "patch_meta_$stepNo.json")
            val stepPatchFile = File(workDir, "patch_$stepNo.zip")

            onEvent(
                ProgressEvent.StageChanged(
                    Stage.DOWNLOADING_META,
                    context.getString(
                        R.string.patch_update_stage_downloading_meta_step,
                        stepNo,
                        total
                    )
                )
            )
            UpdateNet.downloadSmall(selectMirrorUrl(step.metaUrl, mirrorKey), stepMetaFile)
            val stepMeta = JSONObject(stepMetaFile.readText())
            validatePersonalDevMetadata(context, stepMeta)

            val stepFormat = stepMeta.optString("format", "")
            if (stepFormat != "apkraw-1") {
                throw IllegalStateException("Unsupported patch format: $stepFormat")
            }

            val stepBaseExpected = stepMeta.optString("baseSha256", "")
            if (stepBaseExpected.isNotBlank()) {
                val stepBaseActual = sha256Hex(currentApk)
                if (!stepBaseActual.equals(stepBaseExpected, ignoreCase = true)) {
                    throw IllegalStateException("Base sha256 mismatch")
                }
            }

            onEvent(
                ProgressEvent.StageChanged(
                    Stage.DOWNLOADING_PATCH,
                    context.getString(
                        R.string.patch_update_stage_downloading_patch_step,
                        stepNo,
                        total
                    )
                )
            )

            UpdateNet.download(selectMirrorUrl(step.patchUrl, mirrorKey), stepPatchFile) { read, size, speed ->
                onEvent(ProgressEvent.DownloadProgress(read, size, speed))
            }

            val patchShaExpected = stepMeta.optString("patchSha256", "")
            if (patchShaExpected.isNotBlank()) {
                onEvent(
                    ProgressEvent.StageChanged(
                        Stage.VERIFYING_APK,
                        context.getString(
                            R.string.patch_update_stage_verifying_patch_step,
                            stepNo,
                            total
                        )
                    )
                )
                val patchShaActual = sha256Hex(stepPatchFile)
                if (!patchShaActual.equals(patchShaExpected, ignoreCase = true)) {
                    throw IllegalStateException("Patch sha256 mismatch")
                }
            }

            onEvent(
                ProgressEvent.StageChanged(
                    Stage.APPLYING_PATCH,
                    context.getString(
                        R.string.patch_update_stage_applying_patch_step,
                        stepNo,
                        total
                    )
                )
            )
            applyApkrawPatch(currentApk, stepPatchFile, stepMeta, nextApk, coroutineContext)

            val targetShaExpected = stepMeta.optString("targetSha256", "")
            if (targetShaExpected.isNotBlank()) {
                onEvent(
                    ProgressEvent.StageChanged(
                        Stage.VERIFYING_APK,
                        context.getString(
                            R.string.patch_update_stage_verifying_new_apk_step,
                            stepNo,
                            total
                        )
                    )
                )
                val targetShaActual = sha256Hex(nextApk)
                if (!targetShaActual.equals(targetShaExpected, ignoreCase = true)) {
                    throw IllegalStateException("Target sha256 mismatch")
                }
            }

            if (currentApk.exists()) currentApk.delete()
            if (!nextApk.renameTo(currentApk)) {
                throw IllegalStateException("Failed to advance patch chain at step $stepNo")
            }
        }

        currentApk.copyTo(outApk, overwrite = true)

        cleanupPatchWorkDir(workDir, outApk)
        onEvent(
            ProgressEvent.StageChanged(
                Stage.READY_TO_INSTALL,
                context.getString(R.string.full_update_ready_to_install)
            )
        )
        return outApk
    }

    private suspend fun resolvePatchChain(
        context: Context,
        patchUrl: String,
        metaUrl: String,
        currentBaseSha: String,
        targetMeta: JSONObject,
        onEvent: (ProgressEvent) -> Unit
    ): List<PatchStep> {
        val targetFormat = targetMeta.optString("format", "")
        if (targetFormat != "apkraw-1") {
            throw IllegalStateException("Unsupported patch format: $targetFormat")
        }

        val targetSha = targetMeta.optString("targetSha256", "").trim().lowercase()
        if (targetSha.isBlank()) {
            throw IllegalStateException("Patch meta missing targetSha256")
        }

        val targetToVersion = targetMeta.optString("toVersion", "").trim()
        val targetToPatchIndex = if (targetMeta.has("toPatchIndex")) targetMeta.optInt("toPatchIndex", -1) else -1

        val targetCandidate = parsePatchStep(
            meta = targetMeta,
            patchUrl = patchUrl,
            metaUrl = metaUrl,
            tag = targetMeta.optString("tag", "")
        )
        // The patch starts from the installed build: one step, no need to page through every release.
        if (targetCandidate != null &&
            targetCandidate.baseSha256 == currentBaseSha.trim().lowercase() &&
            targetCandidate.targetSha256 == targetSha
        ) {
            return listOf(targetCandidate)
        }

        val repo = parseRepoFromReleaseAssetUrl(metaUrl) ?: parseRepoFromReleaseAssetUrl(patchUrl)
            ?: throw IllegalStateException("Unsupported patch source URL")

        val api = GitHubApiService()
        val releases = api.getAllRepositoryReleases(
            owner = repo.first,
            repo = repo.second
        ).getOrElse { e ->
            throw IllegalStateException("Failed to query patch releases: ${e.message ?: e.javaClass.simpleName}")
        }

        val stepsByEdge = LinkedHashMap<String, PatchStep>()
        val scannableReleases = releases.filterNot { it.draft }
        if (scannableReleases.isNotEmpty()) {
            onEvent(ProgressEvent.ChainScanProgress(scanned = 0, total = scannableReleases.size))
        }

        if (targetCandidate != null) {
            val edge = "${targetCandidate.baseSha256}->${targetCandidate.targetSha256}"
            stepsByEdge[edge] = targetCandidate
        }

        var scannedReleases = 0
        for (release in releases) {
            coroutineContext.ensureActive()
            if (release.draft) continue

            scannedReleases += 1
            onEvent(ProgressEvent.ChainScanProgress(scanned = scannedReleases, total = scannableReleases.size))

            val metaAsset =
                release.assets.firstOrNull { it.name.startsWith("patch_") && it.name.endsWith(".json") }
                    ?: release.assets.firstOrNull { it.name.endsWith(".json") }
            val patchAsset =
                release.assets.firstOrNull { it.name.startsWith("apkrawpatch_") && it.name.endsWith(".zip") }
                    ?: release.assets.firstOrNull { it.name.endsWith(".zip") }
            if (metaAsset == null || patchAsset == null) continue

            val meta = parseReleaseBodyAsPatchMeta(release.body) ?: continue
            val candidate = parsePatchStep(
                meta = meta,
                patchUrl = patchAsset.browser_download_url,
                metaUrl = metaAsset.browser_download_url,
                tag = release.tag_name
            ) ?: continue

            val edge = "${candidate.baseSha256}->${candidate.targetSha256}"
            val existing = stepsByEdge[edge]
            if (existing == null) {
                stepsByEdge[edge] = candidate
            } else {
                val replace = candidate.toPatchIndex > existing.toPatchIndex ||
                    (candidate.toPatchIndex == existing.toPatchIndex &&
                        UpdateManager.compareVersions(candidate.targetVersionLabel, existing.targetVersionLabel) > 0)
                if (replace) {
                    stepsByEdge[edge] = candidate
                }
            }
        }

        var currentSha = currentBaseSha.trim().lowercase()
        val chain = mutableListOf<PatchStep>()
        val seenEdges = HashSet<String>()

        while (currentSha != targetSha) {
            coroutineContext.ensureActive()
            val candidates = stepsByEdge.values.filter { step ->
                step.baseSha256 == currentSha &&
                    (targetToVersion.isBlank() || step.toVersion.isBlank() || step.toVersion == targetToVersion) &&
                    (targetToPatchIndex < 0 || step.toPatchIndex < 0 || step.toPatchIndex <= targetToPatchIndex)
            }
            if (candidates.isEmpty()) {
                throw IllegalStateException("No applicable next patch for base sha ${currentSha.take(12)}")
            }

            var selected = candidates.first()
            for (candidate in candidates.drop(1)) {
                val betterByIndex = candidate.toPatchIndex > selected.toPatchIndex
                val betterByVersion =
                    candidate.toPatchIndex == selected.toPatchIndex &&
                        UpdateManager.compareVersions(candidate.targetVersionLabel, selected.targetVersionLabel) > 0
                if (betterByIndex || betterByVersion) {
                    selected = candidate
                }
            }

            val edge = "${selected.baseSha256}->${selected.targetSha256}"
            if (!seenEdges.add(edge)) {
                throw IllegalStateException("Patch chain loop detected")
            }

            chain.add(selected)
            currentSha = selected.targetSha256
            if (chain.size > MAX_CHAIN_STEPS) {
                throw IllegalStateException("Patch chain exceeds $MAX_CHAIN_STEPS steps")
            }
        }

        return chain
    }

    private fun parsePatchStep(
        meta: JSONObject,
        patchUrl: String,
        metaUrl: String,
        tag: String
    ): PatchStep? {
        val format = meta.optString("format", "")
        if (format != "apkraw-1") return null

        val baseSha = meta.optString("baseSha256", "").trim().lowercase()
        val targetSha = meta.optString("targetSha256", "").trim().lowercase()
        if (baseSha.isBlank() || targetSha.isBlank()) return null

        val toVersion = meta.optString("toVersion", "").trim()
        val toPatchIndex = if (meta.has("toPatchIndex")) meta.optInt("toPatchIndex", -1) else -1
        val targetVersionLabel = when {
            tag.isNotBlank() -> tag.removePrefix("v")
            toVersion.isNotBlank() && toPatchIndex >= 0 -> "$toVersion+$toPatchIndex"
            else -> toVersion
        }

        return PatchStep(
            patchUrl = patchUrl,
            metaUrl = metaUrl,
            baseSha256 = baseSha,
            targetSha256 = targetSha,
            toVersion = toVersion,
            toPatchIndex = toPatchIndex,
            targetVersionLabel = targetVersionLabel
        )
    }

    private fun parseRepoFromReleaseAssetUrl(url: String): Pair<String, String>? {
        val match = releaseAssetUrlRegex.find(url.trim()) ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    private fun parseReleaseBodyAsPatchMeta(body: String?): JSONObject? {
        val text = body?.trim().orEmpty()
        // A stable release's notes are Markdown; its patch is found from its own meta file.
        if (!text.startsWith("{")) {
            return null
        }
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Skip patch release with invalid JSON body", e)
            null
        }
    }

    private fun validatePersonalDevMetadata(context: Context, metadata: JSONObject) {
        if (!BuildConfig.PERSONAL_DEV_UPDATE_CHANNEL) return
        check(metadata.optString("channel") == "personal-dev") {
            "Patch is not from the personal dev channel"
        }
        check(metadata.optString("applicationId") == context.packageName) {
            "Patch package does not match ${context.packageName}"
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyPersonalDevApk(context: Context, apkFile: File) {
        val packageManager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = packageManager.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: error("Downloaded file is not a valid APK")
        check(archiveInfo.packageName == context.packageName) {
            "Update package does not match ${context.packageName}"
        }

        val installedInfo = packageManager.getPackageInfo(context.packageName, flags)
        check(packageVersionCode(archiveInfo) >= packageVersionCode(installedInfo)) {
            "Update versionCode must not be lower than the installed development build"
        }
        val archiveSignatures = packageSignatures(archiveInfo)
        val installedSignatures = packageSignatures(installedInfo)
        check(archiveSignatures.isNotEmpty() && archiveSignatures == installedSignatures) {
            "Update signing certificate does not match the installed development build"
        }
    }

    @Suppress("DEPRECATION")
    private fun packageVersionCode(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun packageSignatures(info: android.content.pm.PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners.orEmpty()
        } else {
            info.signatures.orEmpty()
        }
        return signatures.map { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun cleanupPatchWorkDir(workDir: File, keepFile: File) {
        val keep = runCatching { keepFile.canonicalFile }.getOrElse { keepFile.absoluteFile }
        val files = workDir.listFiles() ?: return
        for (f in files) {
            val fc = runCatching { f.canonicalFile }.getOrElse { f.absoluteFile }
            if (fc.path == keep.path) continue
            runCatching {
                if (f.isDirectory) {
                    f.deleteRecursively()
                } else {
                    f.delete()
                }
            }.onFailure { e ->
                AppLogger.w(TAG, "Failed to cleanup patch work file: ${f.absolutePath}", e)
            }
        }
    }


    private fun prepareCleanWorkDir(context: Context): File {
        // One folder per attempt: a cancelled attempt that is still unwinding deletes only its own.
        val baseDir = File(context.cacheDir, WORK_DIR_NAME)
        if (baseDir.exists()) {
            runCatching { baseDir.deleteRecursively() }
        }
        val workDir = File(baseDir, "attempt_${System.nanoTime()}")
        workDir.mkdirs()
        return workDir
    }

    private fun selectMirrorUrl(originalUrl: String, mirrorKey: String): String {
        if (mirrorKey == "GitHub") return originalUrl
        val mirrors = GithubReleaseUtil.getMirroredUrls(originalUrl)
        return mirrors[mirrorKey] ?: originalUrl
    }

    private suspend fun selectFastestMirrorKeyWithProgress(
        patchUrl: String,
        metaUrl: String,
        onEvent: (ProgressEvent) -> Unit
    ): String {
        val keys = GithubReleaseUtil.getMirroredUrls(patchUrl).keys + GithubReleaseUtil.getMirroredUrls(metaUrl).keys + "GitHub"
        onEvent(ProgressEvent.MirrorProbeStarted(keys.size))
        // Each source is told of as soon as it is known, not all of them once the slowest is.
        val telling = Mutex()
        val results = LinkedHashMap<String, MirrorProbeSummary>()
        coroutineScope {
            for (key in keys) launch {
                val summary = probeMirror(selectMirrorUrl(patchUrl, key), selectMirrorUrl(metaUrl, key))
                telling.withLock {
                    results[key] = summary
                    onEvent(ProgressEvent.MirrorProbeResult(name = key, summary = summary, completed = results.size, total = keys.size))
                }
            }
        }
        return fastestMirror(results) ?: "GitHub"
    }

    /** How one source does for a patch: it has to bring both of its files. */
    internal suspend fun probeMirror(patchUrl: String, metaUrl: String): MirrorProbeSummary {
        val patch = GithubReleaseUtil.probeUrl(patchUrl)
        if (!patch.ok) return MirrorProbeSummary(ok = false, latencyMs = null, speedBytesPerSec = null)
        val meta = GithubReleaseUtil.probeUrl(metaUrl)
        return MirrorProbeSummary(
            ok = meta.ok,
            latencyMs = listOfNotNull(patch.latencyMs, meta.latencyMs).maxOrNull(),
            speedBytesPerSec = if (meta.ok) listOfNotNull(patch.bytesPerSec, meta.bytesPerSec).minOrNull() else null,
        )
    }

    /** The source that answered fastest, or null when none could be reached. */
    internal fun fastestMirror(results: Map<String, MirrorProbeSummary>): String? =
        results.entries.filter { it.value.ok }.maxWithOrNull(
            compareBy<Map.Entry<String, MirrorProbeSummary>> { it.value.speedBytesPerSec ?: -1L }
                .thenByDescending { it.value.latencyMs ?: Long.MAX_VALUE }
        )?.key

    private fun applyApkrawPatch(baseApk: File, patchZip: File, meta: JSONObject, outApk: File, coroutine: CoroutineContext) {
        val entriesJson = meta.optJSONArray("apkRawEntries") ?: JSONArray()
        val tailName = meta.optString("apkRawTailFile", "tail.bin")

        val baseMap = RandomAccessFile(baseApk, "r").use { raf ->
            readCentralDirectory(raf)
        }

        if (outApk.exists()) outApk.delete()
        outApk.parentFile?.mkdirs()

        val md = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(BufferedOutputStream(FileOutputStream(outApk)), md).use { dout ->
            RandomAccessFile(baseApk, "r").use { raf ->
                ZipFile(patchZip).use { pz ->
                    // One for the whole APK: a new one per entry was gigabytes of garbage.
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    for (i in 0 until entriesJson.length()) {
                        coroutine.ensureActive()
                        val ent = entriesJson.getJSONObject(i)
                        val name = ent.optString("name", "")
                        val mode = ent.optString("mode", "")
                        if (name.isBlank()) throw IllegalStateException("Bad apkRawEntries")

                        if (mode == "copy") {
                            val cd = baseMap[name] ?: throw IllegalStateException("Base apk missing entry: $name")
                            copyLocalRecord(raf, cd, dout, buffer)
                        } else if (mode == "add") {
                            val recordPath = ent.optString("recordPath", "")
                            if (recordPath.isBlank()) throw IllegalStateException("apkraw add missing recordPath")
                            val ze = pz.getEntry(recordPath) ?: throw IllegalStateException("patch zip missing $recordPath")
                            pz.getInputStream(ze).use { ins ->
                                ins.copyTo(dout)
                            }
                        } else {
                            throw IllegalStateException("Bad apkraw mode: $mode")
                        }
                    }

                    val tailEntry = pz.getEntry(tailName) ?: throw IllegalStateException("patch zip missing $tailName")
                    pz.getInputStream(tailEntry).use { ins ->
                        ins.copyTo(dout)
                    }
                }
            }
            dout.flush()
        }
    }

    private data class CdEntry(
        val localHeaderOffset: Long,
        val compressedSize: Long
    )

    private fun readCentralDirectory(raf: RandomAccessFile): Map<String, CdEntry> {
        val fileLen = raf.length()
        val readLen = min(65557L, fileLen).toInt()
        val buf = ByteArray(readLen)
        raf.seek(fileLen - readLen)
        raf.readFully(buf)

        var eocdIndex = -1
        for (i in readLen - 22 downTo 0) {
            if (buf[i] == 0x50.toByte() &&
                buf[i + 1] == 0x4b.toByte() &&
                buf[i + 2] == 0x05.toByte() &&
                buf[i + 3] == 0x06.toByte()
            ) {
                eocdIndex = i
                break
            }
        }
        if (eocdIndex < 0) throw IllegalStateException("EOCD not found")

        val eocdOffset = (fileLen - readLen + eocdIndex).toLong()
        raf.seek(eocdOffset)
        val eocd = ByteArray(22)
        raf.readFully(eocd)

        val totalEntries = readUShortLE(eocd, 10)
        val cdOffset = readUIntLE(eocd, 16)

        raf.seek(cdOffset)
        val out = LinkedHashMap<String, CdEntry>(totalEntries)
        repeat(totalEntries) {
            val hdr = ByteArray(46)
            raf.readFully(hdr)
            val sig = readUIntLE(hdr, 0)
            if (sig != 0x02014b50L) throw IllegalStateException("Bad central directory signature")

            val flags = readUShortLE(hdr, 8)
            val compressedSize = readUIntLE(hdr, 20)
            val fileNameLen = readUShortLE(hdr, 28)
            val extraLen = readUShortLE(hdr, 30)
            val commentLen = readUShortLE(hdr, 32)
            val localHeaderOffset = readUIntLE(hdr, 42)

            val nameBytes = ByteArray(fileNameLen)
            raf.readFully(nameBytes)
            val charset = if ((flags and 0x800) != 0) Charsets.UTF_8 else Charsets.ISO_8859_1
            val name = String(nameBytes, charset)

            if (extraLen > 0) raf.skipBytes(extraLen)
            if (commentLen > 0) raf.skipBytes(commentLen)

            if (!name.endsWith("/")) {
                out[name] = CdEntry(localHeaderOffset = localHeaderOffset, compressedSize = compressedSize)
            }
        }

        return out
    }

    private fun copyLocalRecord(raf: RandomAccessFile, cd: CdEntry, out: java.io.OutputStream, buffer: ByteArray) {
        raf.seek(cd.localHeaderOffset)

        val lfh = ByteArray(30)
        raf.readFully(lfh)
        val sig = readUIntLE(lfh, 0)
        if (sig != 0x04034b50L) throw IllegalStateException("Bad local header signature")

        val flags = readUShortLE(lfh, 6)
        val fileNameLen = readUShortLE(lfh, 26)
        val extraLen = readUShortLE(lfh, 28)

        out.write(lfh)

        if (fileNameLen + extraLen > 0) {
            val nameExtra = ByteArray(fileNameLen + extraLen)
            raf.readFully(nameExtra)
            out.write(nameExtra)
        }

        copyBytes(raf, out, cd.compressedSize, buffer)

        if ((flags and 0x08) != 0) {
            val first4 = ByteArray(4)
            raf.readFully(first4)
            out.write(first4)
            val ddSig = readUIntLE(first4, 0)
            if (ddSig == 0x08074b50L) {
                val rest = ByteArray(12)
                raf.readFully(rest)
                out.write(rest)
            } else {
                val rest = ByteArray(8)
                raf.readFully(rest)
                out.write(rest)
            }
        }
    }

    private fun copyBytes(raf: RandomAccessFile, out: java.io.OutputStream, count: Long, buffer: ByteArray) {
        var remaining = count
        while (remaining > 0) {
            val toRead = min(remaining, buffer.size.toLong()).toInt()
            val read = raf.read(buffer, 0, toRead)
            if (read <= 0) throw IllegalStateException("Unexpected EOF")
            out.write(buffer, 0, read)
            remaining -= read.toLong()
        }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val r = ins.read(buf)
                if (r <= 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { b -> "%02x".format(b) }
    }

    private fun readUShortLE(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xff) or ((buf[off + 1].toInt() and 0xff) shl 8)
    }

    private fun readUIntLE(buf: ByteArray, off: Int): Long {
        return (buf[off].toLong() and 0xff) or
            ((buf[off + 1].toLong() and 0xff) shl 8) or
            ((buf[off + 2].toLong() and 0xff) shl 16) or
            ((buf[off + 3].toLong() and 0xff) shl 24)
    }
}
