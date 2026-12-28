package com.ai.assistance.operit.data.updates

import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.GithubReleaseUtil
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Updates arrive whole through Orbit Proxy, whatever the source does, and end when they are cancelled. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class UpdateNetTest {
    private class Asked(val target: String, val range: LongRange?, val login: String?)

    private val file = Random(1).nextBytes(300_000)
    private val out = File.createTempFile("update", ".apk")
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val asked: MutableList<Asked> = Collections.synchronizedList(mutableListOf())

    /** Answers every request with [answer], which ends the connection when it returns. */
    private fun serve(answer: OutputStream.(Asked) -> Unit) {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            val reader = it.getInputStream().bufferedReader()
                            val target = reader.readLine().split(" ")[1]
                            val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }
                                .associate { line -> line.substringBefore(":").lowercase() to line.substringAfter(":").trim() }
                            val range = headers["range"]?.removePrefix("bytes=")?.split("-")?.let { (from, to) -> from.toLong()..to.toLong() }
                            val request = Asked(target, range, headers["proxy-authorization"])
                            asked += request
                            it.getOutputStream().answer(request)
                        }
                    }
                }
            }
        }
    }

    private fun OutputStream.head(status: String, length: Long, vararg more: String) {
        write((listOf("HTTP/1.1 $status", "Content-Length: $length", "Connection: close") + more).joinToString("\r\n", postfix = "\r\n\r\n").toByteArray())
        flush()
    }

    private fun OutputStream.part(range: LongRange, tag: String = "\"one\"", bytes: Int = Int.MAX_VALUE) {
        val length = range.last - range.first + 1
        head("206 Partial Content", length, "Content-Range: bytes ${range.first}-${range.last}/${file.size}", "ETag: $tag")
        write(file, range.first.toInt(), minOf(length, bytes.toLong()).toInt())
        flush()
    }

    private fun download(url: String = "http://127.0.0.1:${server.localPort}/app.apk") =
        runBlocking { withTimeout(30_000) { UpdateNet.download(url, out) { _, _, _ -> } } }

    @After fun stop() {
        OrbitNet.setMode(OrbitNet.Mode.Off)
        server.close()
        out.delete()
    }

    @Test fun withTheProxyOnTheWholeDownloadGoesThroughIt() {
        serve { part(it.range!!) }
        OrbitNet.setMode(OrbitNet.Mode.Ready(server.localPort, 1, mapOf("update" to "secret")))
        download("http://updates.test/app.apk")
        assertArrayEquals(file, out.readBytes())
        assertEquals(setOf("http://updates.test/app.apk"), asked.map { it.target }.toSet())
        assertEquals(setOf(okhttp3.Credentials.basic("update", "secret")), asked.map { it.login }.toSet())
    }

    @Test fun aPartThatBreaksOffGoesOnFromWhereItStopped() {
        val broken = Collections.synchronizedSet(mutableSetOf<Long>())
        serve { request ->
            val range = request.range!!
            // Each part's first answer stops after 1000 bytes.
            if (range.last - range.first > 10_000 && broken.add(range.last)) part(range, bytes = 1_000) else part(range)
        }
        download()
        assertArrayEquals(file, out.readBytes())
        val starts = asked.mapNotNull { it.range?.first }
        assertTrue(starts.toString(), listOf(1_000L, 51_000L, 251_000L).all { it in starts })
    }

    @Test fun aSourceThatCannotSendPartsIsTakenWhole() {
        serve {
            head("200 OK", file.size.toLong())
            write(file)
        }
        download()
        assertArrayEquals(file, out.readBytes())
    }

    @Test fun partsOfTwoFilesAreNotPutTogether() {
        serve { part(it.range!!, tag = if (it.range.first < 200_000) "\"one\"" else "\"two\"") }
        assertThrows(UpdateNet.SourceException::class.java) { download() }
    }

    @Test fun aPageSentInPlaceOfTheFileIsRefused() {
        serve {
            val page = "<html>Sign in</html>".toByteArray()
            head("200 OK", page.size.toLong(), "Content-Type: text/html; charset=utf-8")
            write(page)
        }
        val url = "http://127.0.0.1:${server.localPort}/app.apk"
        assertFalse(runBlocking { GithubReleaseUtil.probeUrl(url) }.ok)
        assertThrows(UpdateNet.SourceException::class.java) { download(url) }
        assertThrows(UpdateNet.SourceException::class.java) { runBlocking { UpdateNet.downloadSmall(url, out) } }
    }

    @Test fun aPageSentAsPartsIsRefused() {
        serve {
            val range = it.range!!
            head("206 Partial Content", range.last - range.first + 1, "Content-Type: text/html", "Content-Range: bytes ${range.first}-${range.last}/${file.size}")
            write(file, range.first.toInt(), (range.last - range.first + 1).toInt())
        }
        assertThrows(UpdateNet.SourceException::class.java) { download() }
    }

    @Test fun whatThePhoneCannotKeepIsNotDownloadedAgain() {
        serve {
            head("200 OK", file.size.toLong())
            write(file)
        }
        val folder = kotlin.io.path.createTempDirectory().toFile()
        val url = "http://127.0.0.1:${server.localPort}/app.apk"
        assertThrows(UpdateNet.StorageException::class.java) { runBlocking { UpdateNet.download(url, folder) { _, _, _ -> } } }
        assertEquals(2, asked.size)
        folder.delete()
    }

    @Test fun cancellingEndsItWhileTheSourceIsSilent() {
        val silent = CountDownLatch(1)
        val over = CountDownLatch(1)
        serve {
            silent.countDown()
            over.await(30, TimeUnit.SECONDS)
        }
        runBlocking {
            val stopped = CountDownLatch(1)
            val job = launch(Dispatchers.Default) {
                UpdateNet.download("http://127.0.0.1:${server.localPort}/app.apk", out) { _, _, speed -> if (speed == null) stopped.countDown() }
            }
            assertTrue(silent.await(10, TimeUnit.SECONDS))
            assertTrue(stopped.await(6, TimeUnit.SECONDS))
            withTimeout(3_000) { job.cancelAndJoin() }
        }
        over.countDown()
    }

    @Test fun aSourceThatOnlyTricklesIsMeasuredWithinSeconds() {
        serve { request ->
            val range = request.range!!
            head("206 Partial Content", range.last + 1, "Content-Range: bytes 0-${range.last}/9000000")
            while (true) {
                write(1)
                flush()
                Thread.sleep(100)
            }
        }
        val started = System.nanoTime()
        val result = runBlocking { GithubReleaseUtil.probeUrl("http://127.0.0.1:${server.localPort}/app.apk") }
        assertTrue(result.ok)
        assertTrue(result.bytesPerSec!! < 100)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 9_000)
    }
}
