package com.ai.assistance.operit.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import org.json.JSONObject

enum class ImageOutputFormat {
    PNG,
    JPEG,
    AUTO
}

data class ImageRegistrationOptions(
    val scalePercent: Int? = null,
    val outputFormat: ImageOutputFormat = ImageOutputFormat.AUTO,
    val jpegQuality: Int? = null,
    val normalizeExif: Boolean = true,
    val maxLongEdge: Int? = null
)

/**
 * 全局图片池管理器
 * 支持内存缓存和本地持久化缓存，使用LRU策略。
 *
 * 图片在注册入池时会被统一解码、方向归一、缩放、格式转换，
 * 池中仅保存最终发送用的唯一标准图。
 */
object ImagePoolManager {
    private const val TAG = "ImagePoolManager"
    private const val DEFAULT_SCALE_PERCENT = 100
    private const val DEFAULT_JPEG_QUALITY = 85
    private const val DEFAULT_MAX_LONG_EDGE = 2048
    /** 单张图片编码后的上限。超出时先降 JPEG 质量，再缩小长边，避免一张图把请求撑爆。 */
    internal const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

    private val DEFAULT_REGISTRATION_OPTIONS =
        ImageRegistrationOptions(
            scalePercent = DEFAULT_SCALE_PERCENT,
            outputFormat = ImageOutputFormat.AUTO,
            jpegQuality = DEFAULT_JPEG_QUALITY,
            normalizeExif = true,
            maxLongEdge = DEFAULT_MAX_LONG_EDGE
        )

    var maxPoolSize = 20
        set(value) {
            if (value > 0) {
                field = value
                AppLogger.d(TAG, "池子大小限制已更新为: $value")
            }
        }

    private var cacheDir: File? = null

    data class ImageData(
        val base64: String,
        val mimeType: String,
        val width: Int,
        val height: Int
    )

    private data class ResolvedRegistrationOptions(
        val scalePercent: Int,
        val outputFormat: ImageOutputFormat,
        val jpegQuality: Int,
        val normalizeExif: Boolean,
        val maxLongEdge: Int?
    )

    private data class NormalizedBase64Input(
        val base64: String,
        val mimeType: String
    )

    private val imagePool =
        object : LinkedHashMap<String, ImageData>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, ImageData>?): Boolean {
                trimPool(this)
                return false
            }
        }

    /**
     * The memory copy is a cache of the disk one: keep it within a count (as before) and a size,
     * dropping the least recently used first. Over the size alone, only an image already on disk
     * leaves, so one whose save failed is never lost; one image bigger than the whole size is only
     * read from disk, so it never pushes the others out.
     */
    private fun trimPool(pool: LinkedHashMap<String, ImageData>) {
        var chars = 0L
        val oversized = pool.entries.iterator()
        while (oversized.hasNext()) {
            val entry = oversized.next()
            if (entry.value.base64.length > MAX_POOL_CHARS && isOnDisk(entry.key)) {
                oversized.remove()
                savedIds.remove(entry.key)
                AppLogger.d(TAG, "图片过大，只留在磁盘: ${entry.key}")
            } else {
                chars += entry.value.base64.length
            }
        }
        val iterator = pool.entries.iterator()
        while ((pool.size > maxPoolSize || chars > MAX_POOL_CHARS) && iterator.hasNext()) {
            val entry = iterator.next()
            val newest = !iterator.hasNext()
            val overCount = pool.size > maxPoolSize && !newest
            if (!overCount && !isOnDisk(entry.key)) continue
            chars -= entry.value.base64.length
            iterator.remove()
            savedIds.remove(entry.key)
            AppLogger.d(TAG, "释放图片内存，保留聊天附件: ${entry.key}")
        }
        pooledChars = chars
    }

    /** Base64 text kept in memory at most (ASCII, so about this many bytes). */
    private const val MAX_POOL_CHARS = 32L * 1024 * 1024

    /** Last counted size of the memory copies; read without the lock that image work holds. */
    @Volatile private var pooledChars = 0L

    /** For memory diagnostics only (as of the last image added). */
    fun memoryChars(): Long = pooledChars

    /**
     * Memory is short: drops every memory copy that can be read back from disk. One whose save
     * failed stays. Waits for image work under way, so not for the main thread.
     */
    @Synchronized
    fun releaseMemory() {
        val before = imagePool.size
        imagePool.keys.removeAll { isOnDisk(it) }
        savedIds.clear()
        pooledChars = imagePool.values.sumOf { it.base64.length.toLong() }
        if (imagePool.size < before) AppLogger.d(TAG, "内存紧张，释放 ${before - imagePool.size} 张图片的内存缓存")
    }

    private fun isOnDisk(id: String): Boolean {
        return id in savedIds
    }

    /**
     * Images in memory whose disk copy is known whole: written to the end here, or read back in
     * full. A mark leaves with its memory copy, so this never outgrows the pool.
     */
    private val savedIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Writes to disk first, then keeps the memory copy. An image already on disk that is over the
     * size is dropped from memory as it comes in, before it can push other images out.
     */
    private fun storeImage(id: String, data: ImageData) {
        saveToDisk(id, data)
        imagePool[id] = data
        if (data.base64.length > MAX_POOL_CHARS && isOnDisk(id)) {
            imagePool.remove(id)
            savedIds.remove(id)
        }
        pooledChars = imagePool.values.sumOf { it.base64.length.toLong() }
    }

    fun defaultRegistrationOptions(): ImageRegistrationOptions = DEFAULT_REGISTRATION_OPTIONS.copy()

    /** Disk storage is durable; source recovery is only for media lost by older versions. */
    fun resolveImage(id: String, sourcePath: String? = null): ImageData? {
        getImage(id)?.let { return it }
        if (!sourcePath.isNullOrBlank() && ensureImageFromSource(id, sourcePath)) {
            return getImage(id)
        }
        return null
    }

    @Synchronized
    fun initialize(cacheDirPath: File, preloadNow: Boolean = true) {
        val targetDir = OperitPaths.imagePoolDir(cacheDirPath)
        if (!targetDir.exists()) {
            targetDir.mkdirs()
            AppLogger.d(TAG, "创建图片缓存目录: ${targetDir.absolutePath}")
        }

        if (cacheDir?.absolutePath != targetDir.absolutePath) {
            imagePool.clear()
            savedIds.clear()
            pooledChars = 0
        }
        cacheDir = targetDir

        if (preloadNow) {
            loadAllFromDisk()
        }
    }

    @Synchronized
    fun addImage(filePath: String, options: ImageRegistrationOptions? = null): String {
        return try {
            val file = File(filePath)
            if (!file.exists() || !file.isFile) {
                AppLogger.e(TAG, "文件不存在或不是文件: $filePath")
                return "error"
            }

            val resolved = resolveOptions(options)
            // Percentage scaling is relative to original pixels; keep that path unchanged.
            val decodeLimit = resolved.maxLongEdge.takeIf { resolved.scalePercent == 100 }
            val bitmap = decodeBitmapFromFile(file.absolutePath, decodeLimit) ?: run {
                AppLogger.e(TAG, "无法将文件解码为位图: $filePath")
                return "error"
            }

            val sourceMimeType = getMimeTypeFromFile(file) ?: "image/png"
            registerBitmap(
                sourceBitmap = bitmap,
                sourceMimeType = sourceMimeType,
                options = options,
                sourcePath = file.absolutePath,
                recycleSource = true
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "添加图片时发生异常: $filePath", e)
            "error"
        }
    }

    @Synchronized
    fun addImageFromBase64(
        base64: String,
        mimeType: String,
        options: ImageRegistrationOptions? = null
    ): String {
        return try {
            val normalized = normalizeBase64Input(base64, mimeType)
            val bytes = Base64.decode(normalized.base64, Base64.DEFAULT)
            val resolved = resolveOptions(options)
            val decodeLimit = resolved.maxLongEdge.takeIf { resolved.scalePercent == 100 }
            val bitmap = decodeBitmapFromBytes(bytes, decodeLimit) ?: run {
                AppLogger.e(TAG, "无法将 base64 解码为位图")
                return "error"
            }

            registerBitmap(
                sourceBitmap = bitmap,
                sourceMimeType = normalized.mimeType,
                options = options,
                recycleSource = true
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "从base64添加图片时发生异常", e)
            "error"
        }
    }

    @Synchronized
    fun addImageFromBitmap(
        bitmap: Bitmap,
        mimeType: String,
        options: ImageRegistrationOptions? = null
    ): String {
        return try {
            registerBitmap(
                sourceBitmap = bitmap,
                sourceMimeType = mimeType.ifBlank { "image/png" },
                options = options,
                recycleSource = false
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "从bitmap添加图片时发生异常", e)
            "error"
        }
    }

    /** Size of this registered model input, without decoding it or opening a source path. */
    fun base64Length(id: String): Long? {
        if (!isSimplePoolCacheId(id)) return null
        val dir = synchronized(this) {
            imagePool[id]?.let { return it.base64.length.toLong() }
            cacheDir ?: return null
        }
        return File(dir, "$id.dat").length().takeIf { it > 0 && File(dir, "$id.meta").isFile }
    }

    /** Exported backups contain the original encoded bytes. For legacy sources this is an
     * estimate before resizing. A single unusual source cannot evict a whole history by size alone. */
    fun sourceBase64Length(path: String): Long? {
        val file = File(path)
        if (!file.isFile) return null
        val bytes = file.length().takeIf { it > 0 } ?: return null
        return (bytes.coerceAtMost(12L shl 20) + 2) / 3 * 4
    }

    @Synchronized
    fun getImage(id: String): ImageData? {
        imagePool[id]?.let {
            val normalized = normalizeImageDataMimeTypeIfNeeded(id, it)
            if (normalized !== it) {
                storeImage(id, normalized)
            }
            AppLogger.d(TAG, "从内存缓存获取图片: $id")
            return normalized
        }

        val imageData = loadFromDisk(id)
        if (imageData != null) {
            val normalized = normalizeImageDataMimeTypeIfNeeded(id, imageData)
            AppLogger.d(TAG, "从磁盘缓存加载图片到内存: $id")
            if (normalized !== imageData) {
                storeImage(id, normalized)
            } else {
                imagePool[id] = normalized
            }
            return normalized
        }

        AppLogger.w(TAG, "图片不存在: $id")
        return null
    }

    /**
     * 从原始文件恢复一张已经不在池里的图片，并沿用原来的 [id]。
     *
     * 池子在进程启动时会被清空、也会按 LRU 淘汰并删除磁盘缓存，所以历史消息里的图片
     * 只剩一个 id。链接上带了源路径时用这个方法重新入池，避免整条记录一直显示“图片已过期”。
     * 源文件已经不存在时返回 false，调用方按找不到处理。
     *
     * 解码放在锁外：恢复可能发生在主线程正调用 [getImage] 的时刻，锁内解码大图会阻塞主线程。
     */
    fun ensureImageFromSource(id: String, sourcePath: String): Boolean {
        if (sourcePath.isBlank()) {
            return false
        }
        // id 直接作为磁盘缓存文件名使用，来自消息标签时必须是简单名字。
        if (!isSimplePoolCacheId(id)) {
            AppLogger.w(TAG, "忽略非法图片 id: $id")
            return false
        }

        synchronized(this) {
            if (imagePool.containsKey(id)) {
                return true
            }
            val cached = loadFromDisk(id)
            if (cached != null) {
                imagePool[id] = cached
                return true
            }
        }

        val file = File(sourcePath)
        if (!file.exists() || !file.isFile) {
            return false
        }

        val bitmap = decodeBitmapFromFile(file.absolutePath) ?: return false
        val sourceMimeType = getMimeTypeFromFile(file) ?: "image/png"

        synchronized(this) {
            // 解码期间可能已被别的调用恢复，这里只要保证不重复解码。
            if (imagePool.containsKey(id)) {
                bitmap.recycle()
                return true
            }

            // Sources exported by us already contain the exact model input. Re-encoding after
            // eviction/restart would change historical request bytes and lose prefix cache reuse.
            if (runCatching { File("$sourcePath.image-id").readText() == id }.getOrDefault(false)) {
                try {
                    val data = ImageData(Base64.encodeToString(file.readBytes(), Base64.NO_WRAP),
                        sourceMimeType, bitmap.width, bitmap.height)
                    storeImage(id, data)
                    return true
                } catch (error: Exception) {
                    AppLogger.w(TAG, "Unable to restore encoded image: $id", error)
                    return false
                } finally { bitmap.recycle() }
            }

            val restored =
                try {
                    registerBitmap(
                        sourceBitmap = bitmap,
                        sourceMimeType = sourceMimeType,
                        options = null,
                        sourcePath = file.absolutePath,
                        recycleSource = true,
                        idOverride = id
                    )
                } catch (e: Throwable) {
                    // 恢复只是让历史消息里的图能再显示一次，失败就退回“已过期”，
                    // 不把解码/压缩的异常抛给调用方（渲染侧在 Compose 协程里调用）。
                    AppLogger.e(TAG, "从源文件恢复图片失败: $id, path=$sourcePath", e)
                    bitmap.recycle()
                    return false
                }

            if (restored == "error") {
                AppLogger.w(TAG, "从源文件恢复图片失败: $id, path=$sourcePath")
                return false
            }

            AppLogger.d(TAG, "已从源文件恢复图片到池子: $id, path=$sourcePath")
            return true
        }
    }

    /** Persist exactly the encoded image sent to the model, for stable history rehydration. */
    @Synchronized
    fun exportImageSource(id: String, file: File) {
        val data = checkNotNull(getImage(id)) { "Image is unavailable." }
        file.writeBytes(Base64.decode(data.base64, Base64.DEFAULT))
        File("${file.absolutePath}.image-id").writeText(id)
    }

    @Synchronized
    fun getImageMimeType(id: String): String? = getImage(id)?.mimeType

    @Synchronized
    fun removeImage(id: String) {
        if (imagePool.remove(id) != null) {
            AppLogger.d(TAG, "从内存缓存移除图片: $id")
        }
        savedIds.remove(id)
        pooledChars = imagePool.values.sumOf { it.base64.length.toLong() }
        deleteFromDisk(id)
    }

    @Synchronized
    fun clear() {
        imagePool.clear()
        savedIds.clear()
        pooledChars = 0
        clearDiskCache()
        AppLogger.d(TAG, "清空图片池和磁盘缓存")
    }

    @Synchronized
    fun size(): Int = imagePool.size

    @Synchronized
    fun preloadFromDisk() {
        loadAllFromDisk()
    }

    private fun registerBitmap(
        sourceBitmap: Bitmap,
        sourceMimeType: String,
        options: ImageRegistrationOptions?,
        sourcePath: String? = null,
        recycleSource: Boolean,
        idOverride: String? = null
    ): String {
        val resolvedOptions = resolveOptions(options)
        var workingBitmap = sourceBitmap
        var ownsWorkingBitmap = recycleSource

        try {
            if (resolvedOptions.normalizeExif && sourcePath != null) {
                val normalizedBitmap = normalizeBitmapOrientationIfNeeded(workingBitmap, sourcePath)
                if (normalizedBitmap !== workingBitmap) {
                    if (ownsWorkingBitmap) {
                        workingBitmap.recycle()
                    }
                    workingBitmap = normalizedBitmap
                    ownsWorkingBitmap = true
                }
            }

            val scaledBitmap = scaleBitmapIfNeeded(workingBitmap, resolvedOptions.scalePercent)
            if (scaledBitmap !== workingBitmap) {
                if (ownsWorkingBitmap) {
                    workingBitmap.recycle()
                }
                workingBitmap = scaledBitmap
                ownsWorkingBitmap = true
            }

            val longEdgeLimitedBitmap =
                limitBitmapLongEdgeIfNeeded(workingBitmap, resolvedOptions.maxLongEdge)
            if (longEdgeLimitedBitmap !== workingBitmap) {
                if (ownsWorkingBitmap) {
                    workingBitmap.recycle()
                }
                workingBitmap = longEdgeLimitedBitmap
                ownsWorkingBitmap = true
            }

            val finalFormat = resolveOutputFormat(workingBitmap, resolvedOptions.outputFormat)
            val outputBitmap =
                if (finalFormat == ImageOutputFormat.JPEG && workingBitmap.hasAlpha()) {
                    val flattened = flattenAlphaForJpeg(workingBitmap)
                    if (flattened !== workingBitmap) {
                        if (ownsWorkingBitmap) {
                            workingBitmap.recycle()
                        }
                        workingBitmap = flattened
                        ownsWorkingBitmap = true
                    }
                    workingBitmap
                } else {
                    workingBitmap
                }

            val firstBytes =
                encodeBitmap(
                    bitmap = outputBitmap,
                    outputFormat = finalFormat,
                    jpegQuality = resolvedOptions.jpegQuality
                )
            val fitted =
                fitWithinByteLimit(outputBitmap, finalFormat, resolvedOptions.jpegQuality, firstBytes)
            val finalBytes = fitted.bytes

            val declaredFinalMimeType =
                when (fitted.format) {
                    ImageOutputFormat.PNG -> "image/png"
                    ImageOutputFormat.JPEG -> "image/jpeg"
                    ImageOutputFormat.AUTO -> error("AUTO must be resolved before encoding")
                }
            val detectedFinalMimeType = detectImageMimeTypeFromBytes(finalBytes)
            val finalMimeType = detectedFinalMimeType ?: declaredFinalMimeType
            if (detectedFinalMimeType != null &&
                !detectedFinalMimeType.equals(declaredFinalMimeType, ignoreCase = true)
            ) {
                AppLogger.w(
                    TAG,
                    "图片编码结果与声明格式不一致，已按真实编码修正: declared=$declaredFinalMimeType, detected=$detectedFinalMimeType, sourceMime=$sourceMimeType"
                )
            }

            val imageData =
                ImageData(
                    base64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP),
                    mimeType = finalMimeType,
                    width = fitted.width,
                    height = fitted.height
                )

            val id = idOverride ?: UUID.randomUUID().toString()
            storeImage(id, imageData)

            AppLogger.d(
                TAG,
                "成功添加图片到池子: $id, mime=$finalMimeType, size=${imageData.width}x${imageData.height}, sourceMime=$sourceMimeType"
            )
            return id
        } catch (e: Exception) {
            AppLogger.e(TAG, "处理图片入池失败, sourceMime=$sourceMimeType", e)
            return "error"
        } finally {
            if (ownsWorkingBitmap) {
                try {
                    workingBitmap.recycle()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun resolveOptions(options: ImageRegistrationOptions?): ResolvedRegistrationOptions {
        val merged = options ?: DEFAULT_REGISTRATION_OPTIONS
        return ResolvedRegistrationOptions(
            scalePercent =
                (merged.scalePercent ?: DEFAULT_SCALE_PERCENT)
                    .coerceIn(1, 100),
            outputFormat = merged.outputFormat,
            jpegQuality =
                (merged.jpegQuality ?: DEFAULT_JPEG_QUALITY)
                    .coerceIn(1, 100),
            normalizeExif = merged.normalizeExif,
            maxLongEdge =
                when {
                    options == null -> DEFAULT_MAX_LONG_EDGE
                    options.maxLongEdge != null -> options.maxLongEdge.takeIf { it > 0 }
                    else -> DEFAULT_MAX_LONG_EDGE
                }
        )
    }

    private fun normalizeBase64Input(base64: String, mimeType: String): NormalizedBase64Input {
        val trimmed = base64.trim()
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            val commaIndex = trimmed.indexOf(',')
            if (commaIndex > 0) {
                val header = trimmed.substring(5, commaIndex)
                val headerMimeType = header.substringBefore(';').trim()
                return NormalizedBase64Input(
                    base64 = trimmed.substring(commaIndex + 1),
                    mimeType = headerMimeType.ifBlank { mimeType.ifBlank { "image/png" } }
                )
            }
        }
        return NormalizedBase64Input(
            base64 = trimmed,
            mimeType = mimeType.ifBlank { "image/png" }
        )
    }

    private fun decodeBitmapFromFile(filePath: String, maxLongEdge: Int? = null): Bitmap? {
        val options =
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        return try {
            if (maxLongEdge != null) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(filePath, bounds)
                options.inSampleSize = imageDecodeSampleSize(bounds.outWidth, bounds.outHeight, maxLongEdge)
            }
            BitmapFactory.decodeFile(filePath, options)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeBitmapFromBytes(bytes: ByteArray, maxLongEdge: Int? = null): Bitmap? {
        val options =
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        return try {
            if (maxLongEdge != null) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                options.inSampleSize = imageDecodeSampleSize(bounds.outWidth, bounds.outHeight, maxLongEdge)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: Throwable) {
            null
        }
    }

    private fun detectImageMimeTypeFromBytes(bytes: ByteArray): String? {
        val options =
            BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            options.outMimeType?.takeIf { it.startsWith("image/", ignoreCase = true) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeImageDataMimeTypeIfNeeded(id: String, imageData: ImageData): ImageData {
        if (!imageData.mimeType.startsWith("image/", ignoreCase = true)) {
            return imageData
        }
        val bytes = try {
            Base64.decode(imageData.base64, Base64.DEFAULT)
        } catch (_: Throwable) {
            return imageData
        }
        val detectedMimeType = detectImageMimeTypeFromBytes(bytes) ?: return imageData
        if (detectedMimeType.equals(imageData.mimeType, ignoreCase = true)) {
            return imageData
        }
        AppLogger.w(
            TAG,
            "检测到图片MIME与真实编码不一致，已修正: id=$id, stored=${imageData.mimeType}, detected=$detectedMimeType"
        )
        return imageData.copy(mimeType = detectedMimeType)
    }

    private fun normalizeBitmapOrientationIfNeeded(bitmap: Bitmap, filePath: String): Bitmap {
        val orientation =
            try {
                ExifInterface(filePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } catch (e: Exception) {
                AppLogger.w(TAG, "读取 EXIF 方向失败: $filePath", e)
                ExifInterface.ORIENTATION_NORMAL
            }

        if (orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED
        ) {
            return bitmap
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }

        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap, scalePercent: Int): Bitmap {
        if (scalePercent >= 100) {
            return bitmap
        }

        val newWidth = (bitmap.width * scalePercent / 100f).toInt().coerceAtLeast(1)
        val newHeight = (bitmap.height * scalePercent / 100f).toInt().coerceAtLeast(1)

        if (newWidth == bitmap.width && newHeight == bitmap.height) {
            return bitmap
        }

        return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
    }

    private fun limitBitmapLongEdgeIfNeeded(bitmap: Bitmap, maxLongEdge: Int?): Bitmap {
        val targetLongEdge = maxLongEdge?.takeIf { it > 0 } ?: return bitmap
        val currentLongEdge = maxOf(bitmap.width, bitmap.height)
        if (currentLongEdge <= targetLongEdge) {
            return bitmap
        }

        val scale = targetLongEdge.toFloat() / currentLongEdge.toFloat()
        val newWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val newHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
        if (newWidth == bitmap.width && newHeight == bitmap.height) {
            return bitmap
        }

        return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
    }

    private fun resolveOutputFormat(
        bitmap: Bitmap,
        outputFormat: ImageOutputFormat
    ): ImageOutputFormat {
        return when (outputFormat) {
            ImageOutputFormat.PNG -> ImageOutputFormat.PNG
            ImageOutputFormat.JPEG -> ImageOutputFormat.JPEG
            ImageOutputFormat.AUTO ->
                if (bitmap.hasAlpha()) ImageOutputFormat.PNG else ImageOutputFormat.JPEG
        }
    }

    private class FittedImage(
        val bytes: ByteArray,
        val format: ImageOutputFormat,
        val width: Int,
        val height: Int
    )

    /**
     * 编码结果超过 [MAX_IMAGE_BYTES] 时逐步压小：先降 JPEG 质量，再缩小长边；
     * 透明 PNG 缩到 1024 仍超限才转成白底 JPEG。都不够时返回最小的那一份。
     */
    private fun fitWithinByteLimit(
        bitmap: Bitmap,
        format: ImageOutputFormat,
        quality: Int,
        bytes: ByteArray
    ): FittedImage {
        var best = FittedImage(bytes, format, bitmap.width, bitmap.height)
        if (bytes.size <= MAX_IMAGE_BYTES) return best
        fun consider(candidate: FittedImage): Boolean {
            if (candidate.bytes.size < best.bytes.size) best = candidate
            return candidate.bytes.size <= MAX_IMAGE_BYTES
        }
        if (format == ImageOutputFormat.JPEG) {
            for (q in listOf(70, 55)) {
                if (q >= quality) continue
                val encoded = encodeBitmap(bitmap, ImageOutputFormat.JPEG, q)
                if (consider(FittedImage(encoded, format, bitmap.width, bitmap.height))) return best
            }
        }
        for (edge in listOf(1536, 1280, 1024)) {
            if (edge >= maxOf(bitmap.width, bitmap.height)) continue
            val scaled = limitBitmapLongEdgeIfNeeded(bitmap, edge)
            try {
                val encoded =
                    encodeBitmap(scaled, format, if (format == ImageOutputFormat.JPEG) minOf(quality, 70) else 100)
                if (consider(FittedImage(encoded, format, scaled.width, scaled.height))) return best
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        }
        val small = limitBitmapLongEdgeIfNeeded(bitmap, 1024)
        val flat = flattenAlphaForJpeg(small)
        try {
            for (q in listOf(70, 50)) {
                val encoded = encodeBitmap(flat, ImageOutputFormat.JPEG, q)
                if (consider(FittedImage(encoded, ImageOutputFormat.JPEG, flat.width, flat.height))) return best
            }
        } finally {
            if (flat !== small) flat.recycle()
            if (small !== bitmap) small.recycle()
        }
        AppLogger.w(TAG, "图片压到最小仍超过上限: ${best.bytes.size} bytes")
        return best
    }

    private fun flattenAlphaForJpeg(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) {
            return bitmap
        }
        val flattened = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(flattened)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return flattened
    }

    private fun encodeBitmap(
        bitmap: Bitmap,
        outputFormat: ImageOutputFormat,
        jpegQuality: Int
    ): ByteArray {
        val compressFormat =
            when (outputFormat) {
                ImageOutputFormat.PNG -> Bitmap.CompressFormat.PNG
                ImageOutputFormat.JPEG -> Bitmap.CompressFormat.JPEG
                ImageOutputFormat.AUTO -> error("AUTO must be resolved before encoding")
            }

        val quality =
            when (compressFormat) {
                Bitmap.CompressFormat.PNG -> 100
                else -> jpegQuality
            }

        return ByteArrayOutputStream().use { output ->
            if (!bitmap.compress(compressFormat, quality, output)) {
                error("Bitmap compress failed")
            }
            output.toByteArray()
        }
    }

    private fun getMimeTypeFromFile(file: File): String? {
        val extension = file.extension.lowercase()
        return when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "ico" -> "image/x-ico"
            else -> {
                try {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, options)
                    options.outMimeType
                } catch (e: Exception) {
                    AppLogger.e(TAG, "无法通过文件头识别MIME类型", e)
                    null
                }
            }
        }
    }

    private fun saveToDisk(id: String, imageData: ImageData) {
        savedIds.remove(id)
        if (!isSimplePoolCacheId(id)) {
            AppLogger.w(TAG, "忽略非法图片 id，不写入磁盘: $id")
            return
        }
        val dir = cacheDir
        if (dir == null) {
            AppLogger.w(TAG, "缓存目录未初始化，跳过磁盘保存")
            return
        }

        try {
            val dataFile = File(dir, "$id.dat")
            val metaFile = File(dir, "$id.meta")
            FileOutputStream(dataFile).use { it.write(imageData.base64.toByteArray()) }
            val meta =
                JSONObject()
                    .put("mimeType", imageData.mimeType)
                    .put("width", imageData.width)
                    .put("height", imageData.height)
            FileOutputStream(metaFile).use { it.write(meta.toString().toByteArray()) }
            AppLogger.d(TAG, "图片已保存到磁盘: $id")
            savedIds.add(id)
        } catch (e: Exception) {
            AppLogger.e(TAG, "保存图片到磁盘失败: $id", e)
        }
    }

    private fun loadFromDisk(id: String): ImageData? {
        if (!isSimplePoolCacheId(id)) {
            return null
        }
        val dir = cacheDir ?: return null

        return try {
            val dataFile = File(dir, "$id.dat")
            val metaFile = File(dir, "$id.meta")

            if (!dataFile.exists() || !metaFile.exists()) {
                return null
            }

            val base64 = dataFile.readText()
            val meta = JSONObject(metaFile.readText())
            val data = ImageData(
                base64 = base64,
                mimeType = meta.optString("mimeType", "image/png"),
                width = meta.optInt("width", 0),
                height = meta.optInt("height", 0)
            )
            savedIds.add(id)
            data
        } catch (e: Exception) {
            AppLogger.e(TAG, "从磁盘加载图片失败: $id", e)
            null
        }
    }

    @Synchronized
    private fun loadAllFromDisk() {
        val dir = cacheDir ?: return
        if (!dir.exists()) return

        try {
            val files = dir.listFiles { file -> file.extension == "meta" } ?: return
            var loadedCount = 0
            // The newest images, put in oldest first: the size limit drops the least recent.
            for (file in files.sortedByDescending { it.lastModified() }.take(maxPoolSize).asReversed()) {
                val id = file.nameWithoutExtension
                val imageData = loadFromDisk(id) ?: continue
                imagePool[id] = imageData
                loadedCount++
            }
            AppLogger.d(TAG, "从磁盘加载了 $loadedCount 张图片到内存")
        } catch (e: Exception) {
            AppLogger.e(TAG, "从磁盘加载图片失败", e)
        }
    }

    private fun deleteFromDisk(id: String) {
        if (!isSimplePoolCacheId(id)) {
            AppLogger.w(TAG, "忽略非法图片 id，不删除磁盘文件: $id")
            return
        }
        val dir = cacheDir ?: return

        try {
            File(dir, "$id.dat").delete()
            File(dir, "$id.meta").delete()
            AppLogger.d(TAG, "从磁盘删除图片: $id")
        } catch (e: Exception) {
            AppLogger.e(TAG, "从磁盘删除图片失败: $id", e)
        }
    }

    private fun clearDiskCache() {
        val dir = cacheDir ?: return
        if (!dir.exists()) return

        try {
            dir.listFiles()?.forEach { it.deleteRecursively() }
            AppLogger.d(TAG, "已清空磁盘缓存")
        } catch (e: Exception) {
            AppLogger.e(TAG, "清空磁盘缓存失败", e)
        }
    }
}
