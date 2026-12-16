package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.pet.PetActivity
import com.ai.assistance.operit.util.AppLogger
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * A video avatar: one short clip for each of a few states (resting, thinking, using a tool).
 * Every clip the user picks (MP4 and other videos, WebM with or without transparency, GIF or
 * animated WebP) becomes a small looping animated WebP when it is picked, so the avatar plays the
 * same way whatever it came from and keeps its transparency. Animated WebP needs Android 9.
 *
 * A picked set waits in a pending folder until Orbit takes it with `orbit_set_avatar source=video`;
 * only then does it move into the Orbit's own folder and become its avatar.
 */
internal object OrbitVideoAvatar {
    enum class State(val key: String) { IDLE("idle"), THINKING("thinking"), TOOL("tool") }

    /** Tidying the context counts as thinking; waiting for the user or stopped is resting. */
    fun stateOf(activity: PetActivity): State = when (activity) {
        PetActivity.THINKING, PetActivity.SUMMARIZING -> State.THINKING
        PetActivity.TOOL -> State.TOOL
        else -> State.IDLE
    }

    /** Animated WebP plays only through Android 9's ImageDecoder. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 28

    class AvatarSet(val id: String, val transparent: Boolean, private val files: Map<State, File>) {
        /** The clip for [state], or the resting one when that state has none. */
        fun fileFor(state: State): File = files[state] ?: files.getValue(State.IDLE)
        val distinctFiles: Collection<File> get() = files.values.distinct()
    }

    class ImportException(val reason: Reason) : Exception(reason.name)
    enum class Reason { TOO_LARGE, TOO_LONG, UNREADABLE, CONVERT_FAILED }

    /** Only the first seconds of a longer video are kept; an animated WebP may not be longer. */
    const val MAX_SECONDS = 10
    private const val MAX_INPUT_BYTES = 200L * 1024 * 1024
    private const val MAX_OUTPUT_BYTES = 16L * 1024 * 1024
    private const val SIDE = 384
    /** The largest picture an animated WebP is taken as is. */
    private const val MAX_WEBP_SIDE = 512
    private const val PENDING_DIR = "orbit_avatar_video_pending"
    private const val ACTIVE_DIR = "avatar_video"
    private const val MANIFEST = "set.json"
    private const val COVER = "cover.png"
    private const val PENDING_KEEP_MS = 24L * 60 * 60 * 1000
    private const val TAG = "OrbitVideoAvatar"

    private fun pendingRoot(context: Context) = File(context.filesDir, PENDING_DIR)

    private fun safeId(id: String): String? = id.takeIf { it.matches(Regex("[a-z0-9]{8,32}")) }

    private fun activeDir(context: Context, orbitId: String, id: String): File? = safeId(id)?.let {
        File(OrbitPreferences.getInstance(context).orbitDir(orbitId), "$ACTIVE_DIR/$it")
    }

    /**
     * Turns the picked clips into a pending set for [orbitId] and returns its id. [picks] needs a
     * resting clip; [onStep] tells which one is being made. Throws [ImportException]; cancelling
     * stops the conversion and leaves nothing behind.
     */
    suspend fun import(context: Context, orbitId: String, picks: Map<State, Uri>, onStep: (State) -> Unit = {}): String =
        withContext(Dispatchers.IO) {
            check(supported) { "Video avatars need Android 9" }
            require(State.IDLE in picks) { "A resting clip is needed" }
            cleanupPending(context)
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            val dir = File(pendingRoot(context), id)
            check(dir.mkdirs()) { "Could not make $dir" }
            try {
                var transparent = false
                val files = JSONObject()
                for (state in State.entries) {
                    val uri = picks[state] ?: continue
                    withContext(Dispatchers.Main) { onStep(state) }
                    val out = File(dir, "${state.key}.webp")
                    transparent = convert(context, uri, out, dir) || transparent
                    // Every clip must open as a picture here, or it would show as a broken avatar.
                    if (firstFrame(out)?.also(Bitmap::recycle) == null) throw ImportException(Reason.CONVERT_FAILED)
                    files.put(state.key, out.name)
                }
                if (!writeCover(File(dir, "${State.IDLE.key}.webp"), File(dir, COVER))) {
                    throw ImportException(Reason.CONVERT_FAILED)
                }
                ensureActive()
                File(dir, MANIFEST).writeText(
                    JSONObject().put("version", 1).put("orbitId", orbitId).put("createdAt", System.currentTimeMillis())
                        .put("transparent", transparent).put("files", files).toString()
                )
                // Checked after the set is listed, so deleting the Orbit at the same time finds it
                // either way; when the Orbit is gone, nothing is kept for it.
                check(OrbitPreferences.getInstance(context).current().orbits.any { it.id == orbitId && !it.deleting }) {
                    "This Orbit is gone"
                }
                id
            } catch (error: Throwable) {
                dir.deleteRecursively()
                throw error
            }
        }

    /**
     * Moves the pending set [id] made for [orbitId] into that Orbit's folder and returns a copy of
     * its cover in the app's files, named like Orbit's other pictures so it is cleaned up the same
     * way. Throws when there is no such set for this Orbit, or it is too old. Call [discard] with
     * both if the avatar could then not be saved.
     */
    @Synchronized
    fun activate(context: Context, orbitId: String, id: String): File {
        check(supported) { "Video avatars need Android 9" }
        val clean = requireNotNull(safeId(id)) { "No video avatar $id; ask the user to pick the videos again" }
        val pending = File(pendingRoot(context), clean)
        val manifest = File(pending, MANIFEST)
        val target = checkNotNull(activeDir(context, orbitId, clean))
        if (!manifest.isFile) {
            require(!target.exists()) { "Video avatar $id is already in use" }
            throw IllegalArgumentException("No video avatar $id; it may have expired. Ask the user to pick the videos again")
        }
        val json = JSONObject(manifest.readText())
        require(json.optString("orbitId") == orbitId) { "This video avatar was picked for another Orbit" }
        if (System.currentTimeMillis() - json.optLong("createdAt") > PENDING_KEEP_MS) {
            pending.deleteRecursively()
            throw IllegalArgumentException("Video avatar $id has expired. Ask the user to pick the videos again")
        }
        check(!target.exists()) { "Video avatar $id is already in use" }
        target.parentFile?.mkdirs()
        if (!pending.renameTo(target)) {
            try {
                check(pending.copyRecursively(target)) { "Could not keep the video avatar" }
            } catch (error: Throwable) {
                target.deleteRecursively()
                throw error
            }
            pending.deleteRecursively()
        }
        val copy = File(context.filesDir, "${OrbitPreferences.AVATAR_FILE_PREFIX}${UUID.randomUUID()}.png")
        try {
            File(target, COVER).copyTo(copy)
        } catch (error: Throwable) {
            copy.delete()
            target.deleteRecursively()
            throw error
        }
        return copy
    }

    /** Undoes [activate] when the avatar could not be saved: the set and its cover copy go. */
    fun discard(context: Context, orbitId: String, id: String, cover: File?) {
        cover?.delete()
        delete(context, orbitId, id)
    }

    /** The set [id] [orbitId] uses, or null when it is gone. Reads files: not on the main thread. */
    fun load(context: Context, orbitId: String, id: String): AvatarSet? {
        val dir = activeDir(context, orbitId, id) ?: return null
        return runCatching {
            val json = JSONObject(File(dir, MANIFEST).readText())
            val names = json.getJSONObject("files")
            val files = State.entries.mapNotNull { state ->
                names.optString(state.key).takeIf { it.isNotBlank() }
                    ?.let { File(dir, File(it).name) }?.takeIf { it.isFile }?.let { state to it }
            }.toMap()
            if (State.IDLE !in files) null else AvatarSet(id, json.optBoolean("transparent"), files)
        }.getOrNull()
    }

    /** Deletes the set [id] of [orbitId]; for when Orbit changes to another avatar. */
    fun delete(context: Context, orbitId: String, id: String) {
        activeDir(context, orbitId, id)?.deleteRecursively()
    }

    /** Sets picked for [orbitId] and never sent go with it. */
    fun deletePending(context: Context, orbitId: String) {
        cleanupPending(context)
        pendingRoot(context).listFiles()?.forEach { dir ->
            val owner = runCatching { JSONObject(File(dir, MANIFEST).readText()).optString("orbitId") }.getOrNull()
            if (owner == orbitId) dir.deleteRecursively()
        }
    }

    /** Pending sets nobody sent to Orbit within a day go. */
    private fun cleanupPending(context: Context) {
        val now = System.currentTimeMillis()
        pendingRoot(context).listFiles()?.forEach { dir ->
            if (now - dir.lastModified() > PENDING_KEEP_MS) dir.deleteRecursively()
        }
    }

    /** Makes [out] from [uri]; true when the result may be transparent. */
    private suspend fun convert(context: Context, uri: Uri, out: File, work: File): Boolean {
        val input = File(work, "input.tmp")
        try {
            copyLimited(context, uri, input)
            val head = ByteArray(32).also { bytes -> input.inputStream().use { it.read(bytes) } }
            if (head.startsWith("RIFF") && String(head, 8, 4, Charsets.US_ASCII) == "WEBP") {
                // Already the format the avatar plays (FFmpeg cannot read animated WebP), so it is
                // only checked: not too large, not too long.
                if (input.length() > MAX_OUTPUT_BYTES) throw ImportException(Reason.TOO_LARGE)
                val info = WebpInfo.read(input) ?: throw ImportException(Reason.UNREADABLE)
                if (info.width > MAX_WEBP_SIDE || info.height > MAX_WEBP_SIDE) throw ImportException(Reason.TOO_LARGE)
                if (info.durationMs > MAX_SECONDS * 1000L) throw ImportException(Reason.TOO_LONG)
                check(input.renameTo(out)) { "Could not keep the WebP" }
                return true
            }
            val isGif = head.startsWith("GIF8")
            val isWebm = head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
            // FFmpeg's own VP8/VP9 decoders drop the alpha layer of a WebM; libvpx keeps it.
            val decoders = if (isWebm) listOf("libvpx-vp9", "libvpx", null) else listOf(null)
            val alpha = isGif || isWebm
            for ((fps, side, quality) in listOf(Triple(15, SIDE, 75), Triple(10, 320, 55))) {
                var made = false
                for (decoder in decoders) {
                    if (encode(input, out, decoder, fps, side, quality, alpha)) { made = true; break }
                }
                if (!made) throw ImportException(Reason.CONVERT_FAILED)
                if (out.length() <= MAX_OUTPUT_BYTES) return alpha
            }
            out.delete()
            throw ImportException(Reason.TOO_LARGE)
        } finally {
            input.delete()
        }
    }

    /** Runs FFmpeg once; cancelling the caller cancels the run. */
    private suspend fun encode(input: File, out: File, decoder: String?, fps: Int, side: Int, quality: Int, alpha: Boolean): Boolean {
        out.delete()
        val args = buildList {
            add("-y")
            if (decoder != null) { add("-c:v"); add(decoder) }
            addAll(listOf("-t", MAX_SECONDS.toString(), "-i", input.path, "-an"))
            addAll(listOf("-vf", "fps=$fps,scale=$side:$side:force_original_aspect_ratio=decrease"))
            addAll(listOf("-c:v", "libwebp_anim", "-loop", "0", "-q:v", quality.toString()))
            addAll(listOf("-pix_fmt", if (alpha) "yuva420p" else "yuv420p", out.path))
        }
        val ok = try {
            suspendCancellableCoroutine { continuation ->
                val session = FFmpegKit.executeWithArgumentsAsync(args.toTypedArray()) { done ->
                    val success = ReturnCode.isSuccess(done.returnCode)
                    if (!success) AppLogger.w(TAG, "Converting with ${decoder ?: "default"} decoder failed: ${done.returnCode}")
                    if (continuation.isActive) continuation.resume(success)
                }
                continuation.invokeOnCancellation { FFmpegKit.cancel(session.sessionId) }
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Throwable) {
            AppLogger.w(TAG, "Converting failed: ${error.message}")
            false
        }
        return ok && out.isFile && out.length() > 0
    }

    private suspend fun copyLimited(context: Context, uri: Uri, target: File) {
        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (error: Exception) {
            null
        } ?: throw ImportException(Reason.UNREADABLE)
        val job = kotlin.coroutines.coroutineContext
        stream.use { from ->
            target.outputStream().use { to ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    job.ensureActive()
                    val read = from.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_INPUT_BYTES) throw ImportException(Reason.TOO_LARGE)
                    to.write(buffer, 0, read)
                }
            }
        }
    }

    private fun firstFrame(clip: File): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(clip)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > SIDE) decoder.setTargetSampleSize((longest + SIDE - 1) / SIDE)
        }
    }.getOrNull()

    /** The resting clip's first frame as a small PNG, for the places that show a still picture. */
    private fun writeCover(clip: File, cover: File): Boolean {
        val frame = firstFrame(clip) ?: return false
        return try {
            cover.outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (error: Exception) {
            false
        } finally {
            frame.recycle()
        }
    }

    private fun ByteArray.startsWith(text: String): Boolean =
        size >= text.length && text.indices.all { this[it] == text[it].code.toByte() }
}

/** A WebP's picture size and, for an animated one, how long one loop lasts. */
internal data class WebpInfo(val width: Int, val height: Int, val durationMs: Long) {
    companion object {
        /** Reads the RIFF chunks of [file]; null when it is not a WebP it can follow. */
        fun read(file: File): WebpInfo? = runCatching { parse(file.readBytes()) }.getOrNull()

        fun parse(bytes: ByteArray): WebpInfo? {
            fun u16(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
            fun u24(at: Int) = u16(at) or ((bytes[at + 2].toInt() and 0xFF) shl 16)
            fun u32(at: Int) = u24(at).toLong() or ((bytes[at + 3].toLong() and 0xFF) shl 24)
            if (bytes.size < 20 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(bytes, 8, 4, Charsets.US_ASCII) != "WEBP") return null
            var width = 0
            var height = 0
            var duration = 0L
            var at = 12
            while (at + 8 <= bytes.size) {
                val type = String(bytes, at, 4, Charsets.US_ASCII)
                val size = u32(at + 4)
                val data = at + 8
                if (data + size > bytes.size) return null
                when (type) {
                    "VP8X" -> if (size >= 10) { width = u24(data + 4) + 1; height = u24(data + 7) + 1 }
                    "ANMF" -> if (size >= 16) duration += u24(data + 12)
                    "VP8 " -> if (width == 0 && size >= 10) { width = u16(data + 6) and 0x3FFF; height = u16(data + 8) and 0x3FFF }
                    "VP8L" -> if (width == 0 && size >= 5) {
                        val bits = u32(data + 1)
                        width = (bits and 0x3FFF).toInt() + 1
                        height = ((bits shr 14) and 0x3FFF).toInt() + 1
                    }
                }
                at = data + size.toInt() + (size.toInt() and 1)
            }
            if (width <= 0 || height <= 0) return null
            return WebpInfo(width, height, duration)
        }
    }
}
