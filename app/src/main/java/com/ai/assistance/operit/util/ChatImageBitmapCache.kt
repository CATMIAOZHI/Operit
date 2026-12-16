package com.ai.assistance.operit.util

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Base64
import android.util.LruCache
import java.io.File
import java.lang.ref.WeakReference

/**
 * Decoded chat images by image id, so a message drawn again (a waiting copy turning into the
 * sent message, a row scrolled back in) shows its picture at once instead of loading it again.
 */
object ChatImageBitmapCache {
    // Pushed out of the cache but maybe still on screen: found again while something still shows it.
    private val evicted = HashMap<String, WeakReference<Bitmap>>()

    private val cache =
        object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 16).coerceAtMost(64L * 1024 * 1024).toInt()) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount

            override fun entryRemoved(evictedByLimit: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
                if (newValue == null) synchronized(evicted) {
                    evicted.values.removeAll { it.get() == null }
                    evicted[key] = WeakReference(oldValue)
                }
            }
        }

    fun get(id: String): Bitmap? =
        cache.get(id) ?: synchronized(evicted) { evicted[id]?.get() }

    /** Decodes the image from the pool (call off the main thread) and keeps it. */
    fun load(id: String, sourcePath: String?): Bitmap? {
        get(id)?.let { return it }
        val data = ImagePoolManager.resolveImage(id, sourcePath) ?: return null
        val bitmap = runCatching {
            ImageBitmapLimiter.decodeDownsampledBitmap(Base64.decode(data.base64, Base64.DEFAULT))
        }.getOrNull() ?: return null
        cache.put(id, bitmap)
        return bitmap
    }

    /** A small copy of the image for a grid tile, no larger than [maxSide] pixels on its long side. */
    fun loadThumbnail(id: String, sourcePath: String?, maxSide: Int): Bitmap? {
        val key = "thumb:$maxSide:$id"
        get(key)?.let { return it }
        val data = ImagePoolManager.resolveImage(id, sourcePath) ?: return null
        val bitmap = runCatching {
            ImageBitmapLimiter.decodeDownsampledBitmap(
                Base64.decode(data.base64, Base64.DEFAULT),
                maxPixels = maxSide.toLong() * maxSide,
                maxDimension = maxSide,
            )
        }.getOrNull() ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * A small still of the video [file] for a grid tile (call off the main thread), no larger
     * than [maxSide] pixels on its long side; null when the file is gone or holds no picture.
     */
    fun loadVideoThumbnail(file: File, maxSide: Int): Bitmap? {
        val key = videoKey(file, maxSide)
        get(key)?.let { return it }
        if (!file.isFile) return null
        val bitmap = frameOf(file, maxSide) ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * The same still for a video kept in the media pool as [mediaId], decoded for the moment into
     * a file under [scratchDir] that is removed again.
     */
    fun loadPoolVideoThumbnail(mediaId: String, scratchDir: File, maxSide: Int): Bitmap? {
        val key = poolVideoKey(mediaId, maxSide)
        get(key)?.let { return it }
        if (!scratchDir.isDirectory && !scratchDir.mkdirs()) return null
        val scratch = File(scratchDir, "${java.util.UUID.randomUUID()}.video")
        val bitmap = try {
            if (!MediaPoolManager.writeDecoded(mediaId, scratch)) return null
            frameOf(scratch, maxSide)
        } finally {
            scratch.delete()
        } ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    fun videoKey(file: File, maxSide: Int): String = "video:$maxSide:${file.absolutePath}"

    fun poolVideoKey(mediaId: String, maxSide: Int): String = "video:$maxSide:pool:$mediaId"

    private fun frameOf(file: File, maxSide: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxSide, maxSide)
            } else {
                retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaleDown(it, maxSide) }
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleDown(frame: Bitmap, maxSide: Int): Bitmap {
        val long = maxOf(frame.width, frame.height)
        if (long <= maxSide) return frame
        val scale = maxSide.toFloat() / long
        val scaled = Bitmap.createScaledBitmap(
            frame, (frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1), true,
        )
        if (scaled !== frame) frame.recycle()
        return scaled
    }
}
