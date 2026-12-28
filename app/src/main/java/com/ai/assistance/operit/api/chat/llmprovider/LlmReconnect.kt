package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.annotation.StringRes
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.chat.OrbitDevRecorder
import com.ai.assistance.operit.core.chat.currentLlmPerf
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager
import com.ai.assistance.operit.util.AppLogger
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.http2.StreamResetException

/** One go of a model request, tagged on it: how far it got, as [LlmNetworkEventListener] sees it. */
internal class LlmAttempt(val stream: Boolean, private val onConnected: () -> Unit = {}) {
    /** Its client tells how far it gets. One that does not leaves [connected] false whatever happens. */
    @Volatile var observed = false

    /** It had a connection to send over, new or kept from before. */
    @Volatile var connected = false
        private set

    fun connected() {
        connected = true
        onConnected()
    }
}

/** The network the phone is on: equal while nothing about it changed. */
internal data class PhoneNetwork(val id: Any?, /** Android reached the internet over it. */ val validated: Boolean)

/** What a request waits for. */
internal enum class LlmWait(@param:StringRes val label: Int) {
    /** The phone to have internet again. */
    NETWORK(R.string.orbit_run_wait_network),
    /** The model's server, while the phone's network is fine. */
    SERVER(R.string.orbit_run_wait_server),
}

/** The chat whose request this is, for one that carries no [com.ai.assistance.operit.core.chat.LlmRequestPerf]: its summary. */
internal class LlmChat(
    val id: String,
    /** Written ahead in the background: the chat waits for it only while it is being compacted. */
    val ahead: Boolean = false,
) : AbstractCoroutineContextElement(LlmChat) {
    companion object Key : CoroutineContext.Key<LlmChat>
}

/** What the requests of one chat wait for: those it needs [now], and a summary written [ahead]. */
internal data class ChatWait(val now: LlmWait?, val ahead: LlmWait?)

/** The chats whose request waits for a connection now, and which servers have answered since the app started. */
internal object LlmNetwork {
    /** A connection that does not answer this often is gone, and so are the requests on it (HTTP/2). */
    const val PING_SECONDS = 30L
    const val CONNECT_SECONDS = 20L
    /** For a connection to be ready to use: the proxy's tunnel and TLS too, which OkHttp gives the read timeout. */
    const val OPEN_SECONDS = 30L
    /** How long a stream may bring nothing at all, not even a sign of life. */
    const val SILENCE_SECONDS = 300L

    private val answered: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun answered(host: String) {
        answered += host
        if (!isLocal(host)) OrbitProxyManager.gotOut()
    }
    fun hasAnswered(host: String): Boolean = host in answered

    private val owners = LinkedHashMap<Any, Pair<LlmChat, LlmWait>>()
    private val _waiting = MutableStateFlow(emptyMap<String, ChatWait>())
    /** The chats with a request that waits, and for what, for them to say so. */
    val waiting: StateFlow<Map<String, ChatWait>> = _waiting.asStateFlow()

    /** [owner], a request of [chat], waits for [what] from now on. */
    fun wait(owner: Any, chat: LlmChat, what: LlmWait) = synchronized(owners) {
        owners[owner] = chat to what
        show()
    }

    fun done(owner: Any) = synchronized(owners) {
        if (owners.remove(owner) != null) show()
    }

    private fun show() {
        _waiting.value = owners.values.groupBy { it.first.id }.mapValues { (_, waits) ->
            ChatWait(now = waits.lastOrNull { !it.first.ahead }?.second, ahead = waits.lastOrNull { it.first.ahead }?.second)
        }
    }

    private val timer by lazy {
        ScheduledThreadPoolExecutor(1) { Thread(it, "LlmConnectTimer").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    }

    /** Ends [call] unless its connection is ready in time (the returned task cancelled). */
    fun limitOpening(call: Call): ScheduledFuture<*> = timer.schedule({ call.cancel() }, OPEN_SECONDS, TimeUnit.SECONDS)

    /**
     * The phone's network now, null without one. One Android could not validate still counts: there are
     * networks where it never can, and the internet works.
     */
    fun current(context: Context): PhoneNetwork? = try {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (connectivity == null) PhoneNetwork(null, validated = true)
        else connectivity.activeNetwork?.let { network ->
            PhoneNetwork(network, connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        }
    } catch (_: Exception) {
        PhoneNetwork(null, validated = true)
    }

    /** Has Android look again whether the network it uses still has internet, and move to another if not. */
    fun doubt(context: Context) {
        runCatching {
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivity.activeNetwork?.let { connectivity.reportNetworkConnectivity(it, false) }
        }
    }

    /** A server on this phone or beside it, which needs no internet. */
    fun isLocal(host: String): Boolean {
        val h = host.trim('[', ']').lowercase()
        if ('.' !in h && ':' !in h || h.endsWith(".local") || h.endsWith(".lan")) return true
        if (':' in h) return h == "::1" || h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
        val parts = h.split('.').map { it.toIntOrNull() ?: return false }
        return parts.size == 4 && (parts[0] == 127 || parts[0] == 10 || parts[0] == 192 && parts[1] == 168 ||
            parts[0] == 172 && parts[1] in 16..31 || parts[0] == 169 && parts[1] == 254)
    }
}

/**
 * Whether a connection to the server of [url] can be opened. It is kept, so the request that follows goes over it.
 * Throws [OrbitNet.BlockedException] when Orbit's proxy lets nothing out.
 */
private suspend fun opens(client: OkHttpClient, url: HttpUrl): Boolean {
    val attempt = LlmAttempt(stream = false)
    val call = client.newCall(Request.Builder().url(url.newBuilder().encodedPath("/").query(null).build()).head().tag(LlmAttempt::class.java, attempt).build())
    call.timeout().timeout(LlmNetwork.OPEN_SECONDS, TimeUnit.SECONDS)
    suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (e is OrbitNet.BlockedException) waiting.resumeWithException(e) else waiting.resume(Unit)
            }
            override fun onResponse(call: Call, response: Response) {
                response.close()
                waiting.resume(Unit)
            }
        })
    }
    return attempt.connected
}

/**
 * Carries one model request to [endpoint] over a lost network, as Codex does: while the phone has none it waits, and
 * while the server cannot be reached it looks for it again and again. Neither spends one of the request's retries,
 * which are for a server that is reached and fails.
 */
internal class LlmReconnect(
    private val context: Context,
    private val client: OkHttpClient,
    endpoint: String,
    /** False for a request that is to fail at once, as a connection test is. */
    private val enabled: Boolean,
    /** The user stopped the request. */
    private val stopped: () -> Boolean = { false },
    private val network: () -> PhoneNetwork? = { LlmNetwork.current(context) },
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val opens: suspend (HttpUrl) -> Boolean = { opens(client, it) },
) {
    private var server: HttpUrl? = endpoint.toHttpUrlOrNull()
    private val local = server?.host?.let(LlmNetwork::isLocal) == true
    private var attempt: LlmAttempt? = null
    /** Since when the request has had no connection, however often the network came and went meanwhile. */
    private var lostSince: Long? = null
    /** Times in a row the server could be reached, but not by the request. */
    private var reachable = 0
    /** Times the phone lost its internet while the server was answering. */
    private var cutOff = 0
    /** Waited or looked for long enough: what fails now fails the usual way. */
    private var gaveUp = false
    private var doubted = false
    private var watched = false
    private var said: LlmWait? = null

    private fun lostFor(): Long = now().let { it - (lostSince ?: it.also { since -> lostSince = since }) }

    /** Call before each attempt: returns once the phone has a network, or has had none for too long. */
    suspend fun ready() {
        if (attempt?.connected == true) reached() else attempt = null
        if (!enabled || local) return
        while (network() == null) {
            if (stopped() || gaveUp) return
            if (lostFor() >= OFFLINE_MS) {
                gaveUp = true
                return
            }
            delay(LOOK_MS)
            // Moving from one network to another takes a moment too, which is nothing to tell of.
            if (network() == null) say(LlmWait.NETWORK)
        }
        if (network()?.validated == true) networkIsBack()
    }

    /** An attempt had a connection: whatever is lost after it is lost anew. */
    private fun reached() {
        lostSince = null
        reachable = 0
        gaveUp = false
        said = null
        attempt = null
    }

    /** The chat is not to say any longer that the network is gone, though the server is still to be reached. */
    private fun networkIsBack() {
        if (said == LlmWait.NETWORK) ended()
    }

    /** [request] as it goes out for this attempt. */
    fun sending(request: Request, stream: Boolean): Request {
        server = request.url
        val going = LlmAttempt(stream) { LlmNetwork.done(this) }
        attempt = going
        return request.newBuilder().tag(LlmAttempt::class.java, going).build()
    }

    /**
     * After the attempt failed with [error]. True: the phone has no network ([ready] waits for it), or the attempt
     * never got to the server, which can be reached again now. False: an ordinary failure, or this has gone on for
     * too long.
     */
    suspend fun again(error: Exception): Boolean {
        if (!enabled || local || error is CancellationException || error !is IOException || error is HttpStatusCodeException) return false
        val failed = attempt
        if (failed?.connected == true) {
            reached()
            if (!error.isOfNetwork()) return ended()
            // A connection that was lost may still be kept for the next request.
            withContext(Dispatchers.IO) { runCatching { client.connectionPool.evictAll() } }
            val phone = network()
            if (phone?.validated == true || ++cutOff > MAX_FREE) return ended()
            if (phone != null) {
                say(LlmWait.NETWORK)
                delay(LOOK_MS)
            }
            return true
        }
        val url = server
        if (url == null || gaveUp || error is OrbitNet.BlockedException) return ended()
        // Not known to have missed the server: an ordinary failure.
        if (failed?.observed == false) return ended()
        // Before it was sent, only what the network did to it (renewing the login, say) is for here.
        if (failed == null && !error.isOfNetwork()) return ended()
        val phone = network() ?: return lostFor() < OFFLINE_MS || ended()
        // One that never answered may just as well be a wrong address.
        if (phone.validated && !LlmNetwork.hasAnswered(url.host)) return ended()
        AppLogger.w("LlmReconnect", "Could not reach the model's server (${error.javaClass.simpleName}); looking for it")
        if (!phone.validated) say(LlmWait.NETWORK)
        val since = now()
        var pause = LOOK_MS
        while (now() - since < UNREACHABLE_MS && lostFor() < OFFLINE_MS && !stopped()) {
            val seen = network() ?: return true
            val until = now() + pause
            // Another network, or the same one with internet again: no need to wait any longer.
            while (now() < until && network() == seen && !stopped()) delay(minOf(LOOK_MS, until - now()).coerceAtLeast(1L))
            if (stopped()) return true
            if (network()?.validated == true) networkIsBack()
            val found = try {
                opens(url)
            } catch (_: OrbitNet.BlockedException) {
                // Orbit's own proxy refuses: that is what the request is to say.
                return ended()
            }
            if (found) {
                if (++reachable <= MAX_FREE) return true
                break
            }
            say(if (network()?.validated == true) LlmWait.SERVER else LlmWait.NETWORK)
            if (!doubted) {
                doubted = true
                LlmNetwork.doubt(context)
            }
            OrbitProxyManager.cannotGetOut()
            pause = (pause * 2).coerceAtMost(PAUSE_MS)
        }
        if (stopped()) return true
        gaveUp = true
        return ended()
    }

    private fun ended(): Boolean {
        said = null
        LlmNetwork.done(this)
        return false
    }

    private suspend fun say(what: LlmWait) {
        if (said == what) return
        said = what
        if (!watched) {
            watched = true
            // However the request ends, stopped by the user too, it waits no more.
            currentCoroutineContext()[Job]?.invokeOnCompletion { LlmNetwork.done(this) }
        }
        val perf = currentLlmPerf()
        (currentCoroutineContext()[LlmChat] ?: perf?.chatId?.let { LlmChat(it) })?.let { LlmNetwork.wait(this, it, what) }
        perf?.devEvent(OrbitDevRecorder.EVENT_RETRY, context.getString(what.label))
    }

    private fun Throwable.isOfNetwork(): Boolean = generateSequence(this) { it.cause }.take(5).any {
        it is UnknownHostException || it is SocketException || it is SocketTimeoutException || it is SSLException ||
            it is EOFException || it is StreamResetException
    }

    private companion object {
        const val LOOK_MS = 1_000L
        const val PAUSE_MS = 15_000L
        /** For how long at a stretch a request goes without a connection. */
        const val OFFLINE_MS = 30 * 60_000L
        /** For how long one search for the server goes on. */
        const val UNREACHABLE_MS = 10 * 60_000L
        const val MAX_FREE = 3
    }
}
