package com.ai.assistance.operit.data.updates

import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Fetches the app's own updates, through Orbit Proxy when it is on. No source is waited on for long:
 * one that says nothing is asked again from where it stopped, and a cancelled download ends at once.
 */
internal object UpdateNet {
    private const val PARTS = 6
    /** Times a source is asked for something small, or for how long the file is. */
    private const val ASKS = 2
    /** Times in a row a part may break off without having brought [PROGRESS_BYTES]. */
    private const val PART_TRIES = 4
    private const val PROGRESS_BYTES = 512 * 1024L
    private const val BUFFER_BYTES = 128 * 1024
    private const val REPORT_MS = 300L
    /** A download that brings nothing for this long is reported as stopped. */
    private const val STOPPED_MS = 3_000L
    /** A source has to start answering within this. */
    private const val ANSWER_MS = 30_000L
    /** All of something small has to be here within this. */
    private const val SMALL_SECONDS = 30L
    private const val SMALL_BYTES = 16 * 1024 * 1024L
    /** What has to come at least in every [PACE_SECONDS]; a source slower than that is given up on. */
    private const val PACE_BYTES = 16 * 1024L
    private const val PACE_SECONDS = 30L

    /** The source answered with something that is not the update; asking it again would not help. */
    class SourceException(message: String) : Exception(message)

    /** The phone could not keep what was downloaded. */
    class StorageException(cause: IOException) : Exception(cause.message, cause)

    val client: OkHttpClient by lazy {
        OrbitNet.builder(OrbitNet.Feature.UPDATE)
            .connectTimeout(15, TimeUnit.SECONDS)
            // The proxy says "connected" before it has reached the server, so a server that cannot be
            // reached through it shows only as silence: this, not the limit above, is what ends the wait.
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** Runs [call] and has [read] take its answer. Cancelled, it ends at once, even while the server is silent. */
    suspend fun <T> fetch(call: Call, read: suspend (Response) -> T): T = coroutineScope {
        val ender = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        val late = AtomicBoolean()
        val waiter = launch(Dispatchers.Default) {
            delay(ANSWER_MS)
            late.set(true)
            call.cancel()
        }
        try {
            withContext(Dispatchers.IO) {
                call.execute().use {
                    waiter.cancel()
                    read(it)
                }
            }
        } catch (e: IOException) {
            // Ended because it was cancelled: not a failure of the source.
            ensureActive()
            throw if (late.get()) SocketTimeoutException("The source did not answer") else e
        } finally {
            waiter.cancel()
            ender.cancel()
        }
    }

    /** Downloads the small file at [url] to [out]. */
    suspend fun downloadSmall(url: String, out: File) = again(ASKS) {
        fetch(small(Request.Builder().url(url).build())) { response ->
            checkWhole(response)
            val body = response.body!!.source()
            if (body.request(SMALL_BYTES + 1)) throw SourceException("The source sent far more than was asked for")
            val bytes = body.buffer.readByteArray()
            onDisk {
                out.parentFile?.mkdirs()
                out.writeBytes(bytes)
            }
        }
    }

    /**
     * Downloads the file at [url] to [out], in [PARTS] parts at once from a source that can send them.
     * [onProgress] is told how much there is in all once the source says so, and no speed at all while
     * nothing comes.
     */
    suspend fun download(url: String, out: File, onProgress: (readBytes: Long, totalBytes: Long?, bytesPerSecond: Long?) -> Unit) {
        val total = AtomicLong()
        val done = AtomicLong()
        coroutineScope {
            val reporter = launch {
                var last = 0L
                var lastAt = System.nanoTime()
                var cameAt = lastAt
                while (isActive) {
                    delay(REPORT_MS)
                    val now = System.nanoTime()
                    val read = done.get()
                    if (read != last) cameAt = now
                    val speed = (read - last).coerceAtLeast(0) * 1_000_000_000L / (now - lastAt).coerceAtLeast(1)
                    onProgress(read, total.get().takeIf { it > 0 }, speed.takeIf { now - cameAt < STOPPED_MS * 1_000_000 })
                    last = read
                    lastAt = now
                }
            }
            // Null when the source answers with the whole file whatever part it is asked for.
            val source = again(ASKS) {
                fetch(small(part(url, 0, 0))) { response ->
                    if (response.code == 200) {
                        checkWhole(response)
                        total.set(response.body!!.contentLength())
                        null
                    } else {
                        sourceOf(response, 0, 0).also { total.set(it.total) }
                    }
                }
            }
            onDisk { out.parentFile?.mkdirs() }
            if (source == null) {
                downloadWhole(url, out, done)
            } else {
                onDisk { RandomAccessFile(out, "rw").use { it.setLength(source.total) } }
                val size = (source.total + PARTS - 1) / PARTS
                (0 until source.total step size).map { start ->
                    async { downloadPart(url, out, start, minOf(start + size, source.total) - 1, source, done) }
                }.awaitAll()
            }
            reporter.cancel()
        }
        onProgress(done.get(), done.get(), 0)
    }

    /** Asked again, such a source starts over: it cannot go on from where it stopped. */
    private suspend fun downloadWhole(url: String, out: File, done: AtomicLong) = again(ASKS) {
        done.set(0)
        fetch(client.newCall(Request.Builder().url(url).header("Accept-Encoding", "identity").build())) { response ->
            checkWhole(response)
            val body = response.body!!.byteStream()
            val buffer = ByteArray(BUFFER_BYTES)
            val pace = Pace()
            onDisk { out.outputStream() }.use { file ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = body.read(buffer)
                    if (read < 0) break
                    onDisk { file.write(buffer, 0, read) }
                    done.addAndGet(read.toLong())
                    pace.brought(read)
                }
            }
        }
    }

    private suspend fun downloadPart(url: String, out: File, start: Long, end: Long, source: Source, done: AtomicLong) {
        var at = start
        var failures = 0
        while (at <= end) {
            val from = at
            try {
                fetch(client.newCall(part(url, at, end))) { response ->
                    // Parts of two different files must not end up as one.
                    if (!sourceOf(response, at, end).sameAs(source)) throw SourceException("The file changed while it was downloaded")
                    val body = response.body!!.byteStream()
                    val buffer = ByteArray(BUFFER_BYTES)
                    val pace = Pace()
                    onDisk { RandomAccessFile(out, "rw") }.use { file ->
                        onDisk { file.seek(at) }
                        while (at <= end) {
                            currentCoroutineContext().ensureActive()
                            val read = body.read(buffer, 0, minOf(buffer.size.toLong(), end - at + 1).toInt())
                            if (read < 0) throw EOFException("The source stopped before the end")
                            onDisk { file.write(buffer, 0, read) }
                            at += read
                            done.addAndGet(read.toLong())
                            pace.brought(read)
                        }
                    }
                }
            } catch (e: IOException) {
                if (at - from >= PROGRESS_BYTES) failures = 0
                if (++failures >= PART_TRIES) throw e
                delay(failures * 1_000L)
            }
        }
    }

    /** The read limit starts anew with every byte, so a source that only trickles never meets it; it meets this. */
    private class Pace {
        private var since = System.nanoTime()
        private var bytes = 0L

        fun brought(count: Int) {
            bytes += count
            val now = System.nanoTime()
            if (now - since < PACE_SECONDS * 1_000_000_000) return
            if (bytes < PACE_BYTES) throw SocketTimeoutException("The source is too slow")
            since = now
            bytes = 0
        }
    }

    /** What fails on the phone's side is not the source's fault: it is not asked again for that. */
    private inline fun <T> onDisk(work: () -> T): T = try {
        work()
    } catch (e: IOException) {
        throw StorageException(e)
    }

    private fun part(url: String, start: Long, end: Long): Request =
        Request.Builder().url(url).header("Range", "bytes=$start-$end").build()

    private fun small(request: Request): Call =
        client.newCall(request).apply { timeout().timeout(SMALL_SECONDS, TimeUnit.SECONDS) }

    /** Whether [response] is a page about the file (an error, a sign-in) sent in its place. */
    fun isPage(response: Response): Boolean = response.body?.contentType()?.subtype == "html"

    private fun checkWhole(response: Response) {
        if (response.code != 200) refused(response)
        refusePage(response)
    }

    private fun refusePage(response: Response) {
        if (isPage(response)) throw SourceException("The source sent a page instead of the file")
    }

    /** What a source sends parts of: how long the file is and, if it says, which one (a strong ETag). */
    private class Source(val total: Long, val tag: String?) {
        fun sameAs(other: Source) = total == other.total && (tag == null || other.tag == null || tag == other.tag)
    }

    private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""")

    /** The file [response] is a part of, once it is sure to be its bytes [start] to [end] and no others. */
    private fun sourceOf(response: Response, start: Long, end: Long): Source {
        if (!response.isSuccessful) refused(response)
        refusePage(response)
        val range = contentRange.matchEntire(response.header("Content-Range").orEmpty().trim())
            ?.groupValues?.drop(1)?.map { it.toLongOrNull() ?: -1 }
        if (response.code != 206 || range == null || range[0] != start || range[1] != end || range[2] <= end) {
            throw SourceException("The source sent another part than it was asked for")
        }
        return Source(range[2], response.header("ETag")?.takeIf { it.startsWith('"') })
    }

    /** A busy or failing server may do better the next time; any other refusal stays one. */
    private fun refused(response: Response): Nothing {
        val what = "HTTP ${response.code}"
        throw if (response.code == 429 || response.code >= 500) IOException(what) else SourceException(what)
    }

    private suspend fun <T> again(times: Int, block: suspend () -> T): T {
        repeat(times - 1) {
            try {
                return block()
            } catch (_: IOException) {
                delay(1_000)
            }
        }
        return block()
    }
}
