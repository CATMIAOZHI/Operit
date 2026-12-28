package com.ai.assistance.operit.api.chat.llmprovider

import android.app.Application
import android.content.Context
import java.io.IOException
import java.net.UnknownHostException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LlmReconnectTest {
    private val wifi = PhoneNetwork("wifi", validated = true)
    private var network: PhoneNetwork? = wifi
    private var reachable = true
    private var stopped = false
    private val chat = LlmChat("chat")
    private val told get() = LlmNetwork.waiting.value["chat"]?.now
    private val lost = UnknownHostException("gone")

    private fun TestScope.reconnect(host: String, enabled: Boolean = true) = LlmReconnect(
        context = mock<Context> { on { getString(any()) } doReturn "waiting" },
        client = OkHttpClient(),
        endpoint = "https://$host/v1/chat",
        enabled = enabled,
        stopped = { stopped },
        network = { network },
        now = { currentTime },
        opens = { reachable },
    )

    private fun LlmReconnect.send(host: String): LlmAttempt =
        sending(Request.Builder().url("https://$host/v1/chat").build(), stream = true).tag(LlmAttempt::class.java)!!.also { it.observed = true }

    @Test fun `waits while the phone has no network and goes on when it is back`() = runTest {
        network = null
        val reconnect = reconnect("offline.example")
        val waiting = launch(chat) { reconnect.ready() }
        advanceTimeBy(20 * 60_000)
        assertTrue(waiting.isActive)
        assertEquals(LlmWait.NETWORK, told)
        network = wifi
        advanceTimeBy(1_001)
        assertTrue(waiting.isCompleted)
        assertNull(told)
    }

    @Test fun `a moment between two networks is not told of`() = runTest {
        network = null
        val waiting = launch(chat) { reconnect("switch.example").ready() }
        runCurrent()
        network = PhoneNetwork("cellular", validated = true)
        advanceTimeBy(1_001)
        assertTrue(waiting.isCompleted)
        assertNull(told)
    }

    @Test fun `looks for a server that answered before until it can be reached`() = runTest {
        LlmNetwork.answered("known.example")
        val reconnect = reconnect("known.example")
        reconnect.ready()
        reconnect.send("known.example")
        reachable = false
        val again = async(chat) { reconnect.again(lost) }
        advanceTimeBy(5 * 60_000)
        assertTrue(again.isActive)
        // The phone's own network is fine.
        assertEquals(LlmWait.SERVER, told)
        reachable = true
        // The same Wi-Fi with internet again cuts the pause short.
        network = wifi.copy(validated = false)
        advanceTimeBy(1_001)
        assertTrue(again.await())
    }

    @Test fun `gives up in the end and does not start over for the retries after it`() = runTest {
        LlmNetwork.answered("down.example")
        val reconnect = reconnect("down.example")
        reconnect.send("down.example")
        reachable = false
        assertFalse(reconnect.again(lost))
        val gaveUpAt = currentTime
        assertTrue(gaveUpAt in 10 * 60_000L..11 * 60_000L)
        reconnect.ready()
        reconnect.send("down.example")
        assertFalse(reconnect.again(lost))
        assertEquals(gaveUpAt, currentTime)
    }

    @Test fun `a server only the request cannot reach does not hold it forever`() = runTest {
        LlmNetwork.answered("odd.example")
        val reconnect = reconnect("odd.example")
        var rounds = 0
        do reconnect.send("odd.example") while (reconnect.again(lost) && ++rounds < 100)
        assertEquals(3, rounds)
    }

    @Test fun `a network that keeps coming and going does not hold it forever`() = runTest {
        val reconnect = reconnect("flaky.example")
        // It is back for just long enough to try, each time.
        val waiting = launch {
            while (true) {
                reconnect.ready()
                reconnect.send("flaky.example")
                network = null
                if (!reconnect.again(lost)) break
            }
        }
        while (waiting.isActive && currentTime < 60 * 60_000L) {
            network = null
            advanceTimeBy(60_000)
            network = wifi
            advanceTimeBy(1_001)
        }
        assertTrue(waiting.isCompleted)
        assertTrue(currentTime < 35 * 60_000L)
    }

    @Test fun `losing the network during the reply waits without spending a retry`() = runTest(chat) {
        val reconnect = reconnect("reply.example")
        reconnect.send("reply.example").connected()
        network = null
        assertTrue(reconnect.again(java.net.SocketException("aborted")))
        // The Wi-Fi is still there, but not what is behind it.
        network = wifi.copy(validated = false)
        reconnect.send("reply.example").connected()
        assertTrue(reconnect.again(java.net.SocketException("aborted")))
        assertEquals(LlmWait.NETWORK, told)
        network = wifi
        reconnect.ready()
        assertNull(told)
        // An answer that could not be read is no matter of the network.
        reconnect.send("reply.example").connected()
        assertFalse(reconnect.again(IOException("not a reply")))
    }

    @Test fun `each loss is told of and timed anew once there was a connection`() = runTest {
        val reconnect = reconnect("anew.example")
        val waiting = launch(chat) {
            repeat(2) {
                reconnect.ready()
                reconnect.send("anew.example").connected()
                // The server answered with an error of its own; the next go follows the usual way.
                network = null
            }
        }
        network = null
        repeat(2) {
            advanceTimeBy(20 * 60_000)
            assertEquals(LlmWait.NETWORK, told)
            network = wifi
            advanceTimeBy(1_001)
        }
        assertTrue(waiting.isCompleted)
        assertNull(told)
    }

    @Test fun `ordinary failures keep to the usual retries`() = runTest {
        LlmNetwork.answered("plain.example")
        // It got to the server.
        reconnect("plain.example").run {
            send("plain.example").connected()
            assertFalse(again(lost))
        }
        // Nothing ever answered there, and the network is fine: maybe a wrong address.
        reconnect("never.example").run {
            send("never.example")
            assertFalse(again(lost))
        }
        // Its client does not tell whether it got to the server.
        reconnect("plain.example").run {
            send("plain.example").observed = false
            assertFalse(again(lost))
        }
        // It was not sent, and not for the network's sake.
        assertFalse(reconnect("plain.example").again(IOException("no such file")))
        assertFalse(reconnect("plain.example", enabled = false).run { send("plain.example"); again(lost) })
        assertFalse(reconnect("192.168.1.5").run { send("192.168.1.5"); again(lost) })
        assertEquals(0L, currentTime)
    }

    @Test fun `an unvalidated network is doubted before the address`() = runTest {
        network = wifi.copy(validated = false)
        val reconnect = reconnect("fresh.example")
        reconnect.send("fresh.example")
        assertTrue(reconnect.again(lost))
    }

    @Test fun `a stopped request waits no longer`() = runTest {
        LlmNetwork.answered("stop.example")
        val reconnect = reconnect("stop.example")
        reconnect.send("stop.example")
        reachable = false
        val again = async { reconnect.again(lost) }
        advanceTimeBy(60_000)
        stopped = true
        advanceTimeBy(1_001)
        assertTrue(again.isCompleted)
        network = null
        val ready = launch { reconnect.ready() }
        runCurrent()
        assertTrue(ready.isCompleted)
    }
}
