package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.content.Context
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class HttpCancellationTest {
    /** With ignore_ssl anyone may be answering: it gets no cookies of normal requests, and its own stay out of those. */
    @Test
    fun requestsThatSkipCertificateChecksKeepTheirOwnCookies() = runBlocking {
        StandardHttpTools.clearSharedCookies()
        val received = java.util.Collections.synchronizedList(mutableListOf<String?>())
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        server.accept().use { socket ->
                            val input = socket.getInputStream().bufferedReader()
                            var cookie: String? = null
                            var line = input.readLine().orEmpty()
                            while (line.isNotEmpty()) {
                                if (line.startsWith("Cookie:", ignoreCase = true)) cookie = line.substringAfter(':').trim()
                                line = input.readLine().orEmpty()
                            }
                            received += cookie
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 200 OK\r\nSet-Cookie: n=${received.size}\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                                flush()
                            }
                        }
                    }
                }
            }
            for (ignoreSsl in listOf("false", "true", "true", "false")) {
                val tool = AITool(
                    name = "http_request",
                    parameters = listOf(
                        ToolParameter("url", "http://127.0.0.1:${server.localPort}/"),
                        ToolParameter("ignore_ssl", ignoreSsl),
                    )
                )
                withTimeout(5000) {
                    runCatching { StandardHttpTools(Mockito.mock(Context::class.java)).httpRequest(tool) }
                }
            }
        }
        StandardHttpTools.clearSharedCookies()
        org.junit.Assert.assertEquals(listOf(null, null, "n=2", "n=1"), received.toList())
    }

    /** GETs of one site share a connection; a POST gets its own, so OkHttp never sends it twice. */
    @Test
    fun repeatableRequestsShareAConnectionAndPostsDoNot() = runBlocking {
        for ((method, connections) in listOf("GET" to 1, "POST" to 2)) {
            val accepted = java.util.concurrent.atomic.AtomicInteger()
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                thread(isDaemon = true) {
                    runCatching {
                        while (true) {
                            val socket = server.accept()
                            accepted.incrementAndGet()
                            thread(isDaemon = true) {
                                runCatching {
                                    val input = socket.getInputStream().bufferedReader()
                                    while (true) {
                                        var length = 0
                                        var line = input.readLine() ?: break
                                        while (line.isNotEmpty()) {
                                            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                                            line = input.readLine() ?: break
                                        }
                                        repeat(length) { input.read() }
                                        socket.getOutputStream().apply {
                                            write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
                                            flush()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                repeat(2) {
                    val tool = AITool(
                        name = "http_request",
                        parameters = listOf(
                            ToolParameter("url", "http://127.0.0.1:${server.localPort}/"),
                            ToolParameter("method", method),
                            ToolParameter("body", "{}"),
                        )
                    )
                    // A new instance each time, as the tools are made. The answer, read by then, is
                    // turned into Android's Base64, which these tests do not have.
                    withTimeout(5000) {
                        runCatching { StandardHttpTools(Mockito.mock(Context::class.java)).httpRequest(tool) }
                    }
                }
                org.junit.Assert.assertEquals(method, connections, accepted.get())
            }
        }
    }

    @Test
    fun cancellingClosesTheSocketWhileWaitingForHeadersOrBody() = runBlocking {
        for (mode in listOf("ordinary", "streaming", "multipart")) {
            for (sendHeaders in listOf(false, true)) {
                val arrived = CompletableDeferred<Unit>()
                val disconnected = CompletableDeferred<Unit>()
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                    server.soTimeout = 5000
                    val peer = thread(isDaemon = true) {
                        try {
                            server.accept().use { socket ->
                                socket.soTimeout = 5000
                                val input = socket.getInputStream().bufferedReader()
                                var contentLength = 0
                                while (true) {
                                    val header = input.readLine()
                                    if (header.isNullOrEmpty()) break
                                    if (header.startsWith("Content-Length:", ignoreCase = true)) {
                                        contentLength = header.substringAfter(':').trim().toInt()
                                    }
                                }
                                repeat(contentLength) { check(input.read() != -1) }
                                if (sendHeaders) {
                                    socket.getOutputStream().apply {
                                        write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nx".toByteArray())
                                        flush()
                                    }
                                }
                                arrived.complete(Unit)
                                check(input.read() == -1)
                                disconnected.complete(Unit)
                            }
                        } catch (error: Exception) {
                            arrived.completeExceptionally(error)
                            disconnected.completeExceptionally(error)
                        }
                    }
                    val tools = StandardHttpTools(Mockito.mock(Context::class.java))
                    val tool = AITool(
                        name = if (mode == "multipart") "multipart_request" else "http_request",
                        parameters = listOf(
                            ToolParameter("url", "http://127.0.0.1:${server.localPort}/"),
                            ToolParameter("form_data", "{\"test\":\"value\"}")
                        )
                    )
                    val request = launch(Dispatchers.IO) {
                        when (mode) {
                            "streaming" -> tools.httpRequestStream(tool).collect()
                            // Match the JS bridge and the blocking ToolRegistration entry.
                            else -> runInterruptible(Dispatchers.IO) {
                                runBlocking(Dispatchers.IO) {
                                    if (mode == "multipart") tools.multipartRequest(tool)
                                    else tools.httpRequest(tool)
                                }
                            }
                        }
                    }
                    try {
                        withTimeout(5000) { arrived.await() }
                        withTimeout(2000) {
                            request.cancelAndJoin()
                            disconnected.await()
                        }
                        assertTrue(request.isCancelled)
                    } finally {
                        request.cancel()
                        peer.join(1000)
                    }
                }
            }
        }
    }
}
