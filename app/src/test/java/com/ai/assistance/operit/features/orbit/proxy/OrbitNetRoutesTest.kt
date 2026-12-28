package com.ai.assistance.operit.features.orbit.proxy

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** After another node is picked, no request goes over a connection that still leads to the one before. */
class OrbitNetRoutesTest {
    private val proxy = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val connections = AtomicInteger()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val slowAsked = CountDownLatch(1)
    private val slowMayEnd = CountDownLatch(1)

    @Before fun start() {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { proxy.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                thread(isDaemon = true) {
                    runCatching {
                        val reader = socket.getInputStream().bufferedReader()
                        while (true) {
                            val asked = reader.readLine() ?: break
                            requests += asked.substringBefore(" HTTP").replace("http://orbit.test", "")
                            while (!reader.readLine().isNullOrEmpty()) Unit
                            if ("/slow" in asked) {
                                slowAsked.countDown()
                                slowMayEnd.await(10, TimeUnit.SECONDS)
                            }
                            val answer = if ("/moved" in asked) "HTTP/1.1 303 See Other\r\nLocation: /landed\r\nContent-Length: 2\r\n\r\nok"
                                else "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                            socket.getOutputStream().apply { write(answer.toByteArray()); flush() }
                        }
                    }
                }
            }
        }
        OrbitNet.setMode(OrbitNet.Mode.Ready(proxy.localPort, proxy.localPort, mapOf("model" to "secret")))
    }

    @After fun stop() {
        OrbitNet.setMode(OrbitNet.Mode.Off)
        proxy.close()
    }

    private val client = OrbitNet.client(OrbitNet.Feature.MODEL)
    private fun get(path: String) = client.newCall(Request.Builder().url("http://orbit.test$path").build()).execute().use { it.body!!.string() }

    @Test fun aKeptConnectionIsUsedUntilTheRoutesChange() {
        get("/a")
        get("/b")
        assertEquals(1, connections.get())
        OrbitNet.routesChanged()
        get("/c")
        get("/d")
        assertEquals(2, connections.get())
    }

    @Test fun aRequestUnderWayEndsButItsConnectionIsNotUsedAgain() {
        var answer: String? = null
        val slow = thread { answer = get("/slow") }
        slowAsked.await(10, TimeUnit.SECONDS)
        OrbitNet.routesChanged()
        slowMayEnd.countDown()
        slow.join(10_000)
        assertEquals("ok", answer)
        get("/after")
        assertEquals(2, connections.get())
    }

    /** Changes the routes the first [times], when a request for [path] has its connection but was not sent yet. */
    private fun changedAt(path: String, times: Int = 1) = OrbitNet.builder(OrbitNet.Feature.MODEL).apply {
        var left = times
        networkInterceptors().add(0, Interceptor { chain ->
            if (chain.request().url.encodedPath == path && left-- > 0) OrbitNet.routesChanged()
            chain.proceed(chain.request())
        })
    }.build()

    @Test fun aRequestNotSentYetTakesANewConnection() {
        changedAt("/a").newCall(Request.Builder().url("http://orbit.test/a").build()).execute().close()
        assertEquals(2, connections.get())
        assertEquals(listOf("GET /a"), requests.toList())
    }

    @Test fun whatWasSentIsNotSentAgain() {
        changedAt("/landed").newCall(Request.Builder().url("http://orbit.test/moved").post("".toRequestBody()).build()).execute().close()
        assertEquals(listOf("POST /moved", "GET /landed"), requests.toList())
    }

    @Test fun routesThatKeepChangingEndARequestUnsent() {
        val call = changedAt("/a", times = 100).newCall(Request.Builder().url("http://orbit.test/a").build())
        assertThrows(OrbitNet.BlockedException::class.java) { call.execute().close() }
        assertEquals(3, connections.get())
        assertEquals(emptyList<String>(), requests.toList())
    }
}
