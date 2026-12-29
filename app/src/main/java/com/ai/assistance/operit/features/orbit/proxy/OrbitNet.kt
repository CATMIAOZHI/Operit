package com.ai.assistance.operit.features.orbit.proxy

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Authenticator
import okhttp3.Connection
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.internal.connection.RealConnection
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.net.UnknownHostException

/**
 * Every network request of Orbit's own goes through here. Whether the proxy is used is decided
 * once, when the process starts ([guard]); turning it on or off restarts Orbit, so no connection
 * made before can be reused. With the proxy off nothing changes. With it on, every request goes
 * only through Orbit Proxy on this phone's loopback; while the proxy is not ready they fail.
 * Nothing goes out directly: Java's default proxy and Android's own http(s) connections are both
 * pinned to the proxy, and clients made with [attach] also check each connection before sending.
 */
object OrbitNet {
    /** A part of Orbit, by the login it uses at the proxy (Concord's IN-USER). */
    enum class Feature(val user: String) {
        MODEL("model"),
        AGENT("agent"),
        MCP("mcp"),
        TOOL("tool"),
        DOWNLOAD("download"),
        MEDIA("media"),
        VOICE("voice"),
        UPDATE("update"),
        SUBSCRIPTION("subscription"),
        /** Everything the terminal's Ubuntu sends (its PRoot relays it, see TerminalManager.NetworkGuard). */
        TERMINAL("terminal"),
        OTHER("other"),
    }

    /** The login of the browsers, which reach the proxy through their own door (Concord's IN-NAME). */
    const val BROWSER = "browser"
    const val WEB_LISTENER = "orbit-web"

    /** The logins that go where [BROWSER] is sent: every part of Orbit the user cannot send somewhere of its own. */
    val restUsers: List<String> =
        (Feature.entries - setOf(Feature.MODEL, Feature.TOOL, Feature.TERMINAL, Feature.SUBSCRIPTION)).map { it.user }

    sealed class Mode {
        /** The proxy is off: requests go as they always did. */
        object Off : Mode()
        /** The proxy is on but not ready: every request fails, none goes direct. */
        data class Blocked(val reason: String) : Mode()
        data class Ready(val port: Int, val webPort: Int, val users: Map<String, String>) : Mode()
    }

    class BlockedException(message: String) : IOException(message)

    /** A port nothing can listen on without root, for requests that must fail. */
    const val CLOSED_PORT = 1
    private val loopback: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

    private val _mode = MutableStateFlow<Mode>(Mode.Off)
    val modeFlow: StateFlow<Mode> = _mode
    val mode: Mode get() = _mode.value
    /** Whether this process started with the proxy on, ready or not: what cannot go through it must not run. */
    @Volatile var active: Boolean = false
        private set
    /**
     * Set when Java's URL connections could not be pinned to the proxy: they would go direct when
     * it fails, so the proxy is never declared ready in this process.
     */
    @Volatile var urlConnectionsUnpinned: Boolean = false
        private set

    /**
     * Called first thing in a process that must follow the proxy: from now on, until the process
     * ends, nothing goes out unless the proxy is ready.
     */
    @Synchronized
    fun guard() {
        if (active) return
        active = true
        webOpen = false
        _mode.value = Mode.Blocked(OrbitModuleText.get(R.string.orbit_net_starting))
        installJavaDefaults()
        installUrlHandlers()
    }

    fun setMode(mode: Mode) {
        // A guarded process stays guarded: "off" there means blocked.
        val next = if (active && mode is Mode.Off) Mode.Blocked(OrbitModuleText.get(R.string.orbit_net_stopped)) else mode
        // New pages wait from this moment on, not from when the WebViews are told; together with
        // the change, so a late "applied" of the proxy before cannot open them in between.
        synchronized(webWaiting) {
            if (next !is Mode.Ready && active) webOpen = false
            _mode.value = next
            if (next is Mode.Ready) routesChanged()
        }
        modeListener?.invoke(next)
    }

    /**
     * Changes whenever new requests may go another way than before (the proxy ready again, a node
     * picked): a connection kept open from before still goes the old way, so it is not used again.
     */
    val routeEpoch: Int get() = _routeEpoch.get()
    private val _routeEpoch = java.util.concurrent.atomic.AtomicInteger()

    fun routesChanged() {
        _routeEpoch.incrementAndGet()
        synchronized(used) {
            for (connection in used.keys) retire(connection)
            used.clear()
        }
    }

    /** Connections [attach]ed clients used since the routes last changed; held weakly. */
    private val used = java.util.WeakHashMap<Connection, Unit>()

    /** [connection] takes no new requests; those on it, a chat being answered say, go on to their end. */
    private fun retire(connection: Connection) {
        val real = connection as? RealConnection ?: return
        synchronized(real) { real.noNewExchanges = true }
    }

    /**
     * Whether [connection] goes the way new requests go now. One opened before the routes changed takes no
     * new requests from here on: it may not have been in [used] yet when they changed.
     */
    private fun current(connection: Connection): Boolean {
        val opened = (connection.route().proxy as? Way)?.epoch
        synchronized(used) {
            if (opened == routeEpoch) {
                used[connection] = Unit
                return true
            }
        }
        retire(connection)
        return false
    }

    /** The proxy as the way out of one new connection, with the [routeEpoch] it was chosen at. */
    private class Way(val epoch: Int, address: InetSocketAddress) : Proxy(Proxy.Type.HTTP, address)

    /** Told of every change of [mode], on the thread that made it, before anything else is. */
    @Volatile var modeListener: ((Mode) -> Unit)? = null

    /**
     * Web pages wait for this: with the proxy on, until it is ready and the app's WebViews are
     * pinned to it. Changing the proxy for WebViews takes effect a moment after it is asked for,
     * and a page loaded in that moment would go direct.
     */
    @Volatile private var webOpen = true
    /** Why pages are never shown in this process (WebViews cannot follow the proxy), or null. */
    @Volatile var webRefused: String? = null
        private set

    /** A WebView with loads waiting; held weakly, so a view let go is not kept for them. */
    interface WebWaiter {
        /** Pages may load now (called from any thread). */
        fun webOpened()
        /** No page will load in this process; [reason] says why (called from any thread). */
        fun webRefused(reason: String)
    }

    private val webWaiting = java.util.WeakHashMap<WebWaiter, Unit>()

    /** True when [waiter] may load now; otherwise it is told by [WebWaiter.webOpened] (unless refused). */
    fun webMayLoad(waiter: WebWaiter): Boolean {
        if (webOpen) return true
        synchronized(webWaiting) {
            if (webOpen) return true
            if (webRefused == null) webWaiting[waiter] = Unit
        }
        return false
    }

    /** [waiter] is gone (destroyed): it waits no more. */
    fun webCancel(waiter: WebWaiter) {
        synchronized(webWaiting) { webWaiting.remove(waiter) }
    }

    /** Called once the WebViews follow [applied]: the pages waiting load, if it is still the proxy running. */
    fun openWeb(applied: Mode.Ready) {
        val waiting = synchronized(webWaiting) {
            if (webOpen || webRefused != null || _mode.value != applied) return
            webOpen = true
            webWaiting.keys.toList().also { webWaiting.clear() }
        }
        waiting.forEach { runCatching { it.webOpened() } }
    }

    /** The proxy is not ready (again): new pages wait until it is. */
    fun closeWeb() {
        synchronized(webWaiting) { if (active) webOpen = false }
    }

    /** No page may load in this process while the proxy is on; [reason] is shown instead. */
    fun refuseWeb(reason: String) {
        val waiting = synchronized(webWaiting) {
            webOpen = false
            webRefused = reason
            webWaiting.keys.toList().also { webWaiting.clear() }
        }
        waiting.forEach { runCatching { it.webRefused(reason) } }
    }

    /**
     * For Java's own URL connections ([URL.openConnection]): with the proxy on they are only
     * safe through the handlers [guard] installs; without them they would go direct when the
     * proxy fails, so they are refused.
     */
    fun openConnection(url: URL): URLConnection {
        if (active && urlConnectionsUnpinned) throw BlockedException(OrbitModuleText.get(R.string.orbit_net_unsure))
        return url.openConnection()
    }

    fun blockedMessage(): String = (mode as? Mode.Blocked)?.reason?.let { OrbitModuleText.get(R.string.orbit_net_blocked_reason, it) }
        ?: OrbitModuleText.get(R.string.orbit_net_blocked)

    /** For parts that cannot go through the proxy (the terminal, local MCP): an error while it is on. */
    fun directDenied(what: String): String? =
        if (active) OrbitModuleText.get(R.string.orbit_net_direct_denied, what) else null

    fun builder(feature: Feature): OkHttpClient.Builder = attach(OkHttpClient.Builder(), feature)

    fun client(feature: Feature): OkHttpClient = builder(feature).build()

    /** Makes [builder] follow the proxy for [feature]; a client built from it keeps doing so. */
    fun attach(builder: OkHttpClient.Builder, feature: Feature): OkHttpClient.Builder {
        builder.interceptors().removeAll { it is Gate }
        builder.networkInterceptors().removeAll { it is RouteCheck }
        caTrust?.let { (factory, manager) -> builder.sslSocketFactory(factory, manager) }
        return builder
            .proxySelector(Selector(feature))
            .proxyAuthenticator(Login(feature))
            .dns(GuardDns)
            .addInterceptor(Gate)
            .addNetworkInterceptor(RouteCheck(feature))
    }

    /** Concord's CA and the hosts it may vouch for, while HTTPS decryption is on; null otherwise. */
    @Volatile private var caOwn: Pair<javax.net.ssl.X509TrustManager, List<String>>? = null

    /** The socket factory [attach]ed clients use once decryption was on: it asks [caOwn] as it is now. */
    @Volatile private var caTrust: Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager>? = null

    private fun hostListed(host: String?, hosts: List<String>): Boolean {
        val h = host?.trim()?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return false
        return hosts.any { pattern ->
            val p = pattern.trim().lowercase().trimEnd('.')
            when {
                p.isEmpty() -> false
                p.startsWith("*.") -> h.endsWith(p.substring(1)) && h.length > p.length - 1
                p.startsWith("+.") -> h == p.substring(2) || h.endsWith(p.substring(1))
                else -> h == p
            }
        }
    }

    /**
     * Has Orbit's own connections ([attach]ed clients) trust Concord's CA besides the system's,
     * only for the [hosts] the user chose to decrypt; the system's CAs are always tried first.
     * [pem] null (or no hosts) takes the trust back at once, for clients made before too.
     */
    fun trustCa(pem: String?, hosts: List<String>) {
        caOwn = pem?.takeIf { it.isNotBlank() && hosts.isNotEmpty() }?.let { text ->
            runCatching {
                val cert = java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(text.byteInputStream()) as java.security.cert.X509Certificate
                trustManagerOf(java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("orbit-concord-ca", cert)
                }) to hosts.toList()
            }.getOrNull()
        }
        if (caOwn != null && caTrust == null) caTrust = runCatching { caFactory() }.getOrNull()
    }

    private fun trustManagerOf(store: java.security.KeyStore?): javax.net.ssl.X509TrustManager =
        javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(store) }.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()

    private fun caFactory(): Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager> {
        val system = trustManagerOf(null)
        val systemExt = system as? javax.net.ssl.X509ExtendedTrustManager
        val manager = object : javax.net.ssl.X509ExtendedTrustManager() {
            private fun orOwn(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, host: String?, systemCheck: () -> Unit) {
                try {
                    systemCheck()
                } catch (e: java.security.cert.CertificateException) {
                    val own = caOwn?.takeIf { hostListed(host, it.second) }?.first ?: throw e
                    own.checkServerTrusted(chain, authType)
                }
            }

            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, socket: java.net.Socket?) {
                val host = (socket as? javax.net.ssl.SSLSocket)?.handshakeSession?.peerHost
                orOwn(chain, authType, host) {
                    if (systemExt != null) systemExt.checkServerTrusted(chain, authType, socket) else system.checkServerTrusted(chain, authType)
                }
            }

            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) {
                orOwn(chain, authType, engine?.peerHost) {
                    if (systemExt != null) systemExt.checkServerTrusted(chain, authType, engine) else system.checkServerTrusted(chain, authType)
                }
            }

            // Without the host the CA is never asked.
            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) =
                system.checkServerTrusted(chain, authType)

            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, socket: java.net.Socket?) =
                if (systemExt != null) systemExt.checkClientTrusted(chain, authType, socket) else system.checkClientTrusted(chain, authType)

            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) =
                if (systemExt != null) systemExt.checkClientTrusted(chain, authType, engine) else system.checkClientTrusted(chain, authType)

            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) =
                system.checkClientTrusted(chain, authType)

            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = system.acceptedIssuers
        }
        val context = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        return context.socketFactory to manager
    }
    /** The login door of the proxy as [java.net.Proxy] (for [attach]ed clients), or null when it is off. */
    fun javaProxy(): Proxy? = when (val m = mode) {
        Mode.Off -> null
        is Mode.Blocked -> Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, CLOSED_PORT))
        is Mode.Ready -> Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, m.port))
    }

    /**
     * The open door of the proxy (no login, loopback only), for everything that is not [attach]ed:
     * the browsers, image and video loaders, Java's own connections. Null when it is off.
     */
    fun openProxy(): Proxy? = when (val m = mode) {
        Mode.Off -> null
        is Mode.Blocked -> Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, CLOSED_PORT))
        is Mode.Ready -> Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, m.webPort))
    }

    /** host, port, user, password of the proxy for [feature]; null when it is off; throws when not ready. */
    fun endpoint(feature: Feature): Endpoint? = when (val m = mode) {
        Mode.Off -> null
        is Mode.Blocked -> throw BlockedException(blockedMessage())
        is Mode.Ready -> Endpoint("127.0.0.1", m.port, feature.user, m.users[feature.user].orEmpty())
    }

    data class Endpoint(val host: String, val port: Int, val user: String, val password: String)

    /** The browsers' proxy address, "http://127.0.0.1:port"; null when it is off. */
    fun browserProxy(): String? = browserProxy(mode)

    /** The browsers' proxy address for [m]. */
    fun browserProxy(m: Mode): String? = when (m) {
        Mode.Off -> null
        is Mode.Blocked -> "http://127.0.0.1:$CLOSED_PORT"
        is Mode.Ready -> "http://127.0.0.1:${m.webPort}"
    }

    private fun isOurs(address: SocketAddress?, port: Int): Boolean {
        val a = address as? InetSocketAddress ?: return false
        return a.port == port && (a.address?.isLoopbackAddress == true || a.hostString == "127.0.0.1")
    }

    /** How a command made by [shellCommand] starts. */
    const val SHELL_PROXY = "export http_proxy="

    /**
     * [command] for the phone's own shell, with the proxy named the way curl and most programs look for
     * it. That is all one can do there: a program that does not look (ping, nc) goes out by itself.
     */
    fun shellCommand(command: String): String {
        val proxy = browserProxy() ?: return command
        return "$SHELL_PROXY$proxy https_proxy=$proxy all_proxy=$proxy no_proxy=localhost,127.0.0.1,::1; $command"
    }

    // Equal for the same feature: clients made one by one can then share connections (OkHttp
    // compares these), while two features never do, each having its own login.
    private data class Selector(private val feature: Feature) : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            // Read first: should the routes change meanwhile, the connection counts as an old one.
            val epoch = routeEpoch
            return when (val m = mode) {
                Mode.Off -> systemSelector?.select(uri)?.takeIf { it.isNotEmpty() } ?: listOf(Proxy.NO_PROXY)
                is Mode.Blocked -> listOf(Way(epoch, InetSocketAddress(loopback, CLOSED_PORT)))
                is Mode.Ready -> listOf(Way(epoch, InetSocketAddress(loopback, m.port)))
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            if (mode is Mode.Off) systemSelector?.connectFailed(uri, sa, ioe)
        }
    }

    private data class Login(private val feature: Feature) : Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            val m = mode as? Mode.Ready ?: return null
            if (route == null || !isOurs(route.proxy.address(), m.port)) return null
            val credential = Credentials.basic(feature.user, m.users[feature.user].orEmpty())
            // Already refused once with this login: give up instead of asking forever.
            if (response.request.header("Proxy-Authorization") == credential) return null
            return response.request.newBuilder().header("Proxy-Authorization", credential).build()
        }
    }

    /** Fails a call at once while the proxy is on but not ready; starts it again when it met an outdated connection. */
    private object Gate : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var starts = 0
            while (true) {
                if (mode is Mode.Blocked) throw BlockedException(blockedMessage())
                if (mode is Mode.Off) return chain.proceed(chain.request())
                try {
                    return chain.proceed(chain.request().newBuilder().tag(Attempt::class.java, Attempt()).build())
                } catch (_: OutdatedException) {
                    // Nothing was sent, and that connection is not offered again. The routes can change each time one opens, though.
                    if (++starts == MAX_STARTS) throw BlockedException(OrbitModuleText.get(R.string.orbit_net_routes_changing))
                }
            }
        }
    }

    private const val MAX_STARTS = 3

    /** One start of a request by [Gate]; [sent] once any of it (or of a request it led to) may have gone out. */
    private class Attempt { @Volatile var sent = false }

    /** The request was about to go over a connection that still goes the way before; nothing of it was sent. */
    private class OutdatedException : IOException("The proxy's routes changed")

    /**
     * Runs on the open connection, before the request is sent: with the proxy on, the connection
     * must be to the proxy that is running now, or the request does not go.
     */
    private class RouteCheck(private val feature: Feature) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val m = mode
            if (m is Mode.Off) return chain.proceed(chain.request())
            if (m !is Mode.Ready) throw BlockedException(blockedMessage())
            val connection = chain.connection()
            val proxy = connection?.route()?.proxy
            if (connection == null || proxy == null || proxy.type() != Proxy.Type.HTTP || !isOurs(proxy.address(), m.port)) {
                // A connection opened before the proxy was on: closed, so it is not offered again.
                runCatching { connection?.socket()?.close() }
                throw BlockedException(OrbitModuleText.get(R.string.orbit_net_bypass))
            }
            val request = chain.request()
            val attempt = request.tag(Attempt::class.java)
            // One that already sent something is never started again: that could do the same thing twice.
            if (!current(connection) && attempt?.sent == false) throw OutdatedException()
            attempt?.sent = true
            // A plain http:// request carries its login itself; https logs in on the tunnel.
            if (!request.isHttps && request.header("Proxy-Authorization") == null) {
                return chain.proceed(
                    request.newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(feature.user, m.users[feature.user].orEmpty()))
                        .build()
                )
            }
            return chain.proceed(request)
        }
    }

    /** With the proxy on, names are looked up by the proxy, never by the phone directly. */
    private object GuardDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (mode is Mode.Off) return Dns.SYSTEM.lookup(hostname)
            if (hostname == "127.0.0.1" || hostname.equals("localhost", ignoreCase = true)) return listOf(loopback)
            throw UnknownHostException(OrbitModuleText.get(R.string.orbit_net_no_dns, hostname))
        }
    }

    /** The selector Java had before Orbit's, which requests use while the proxy is off. */
    @Volatile private var systemSelector: ProxySelector? = ProxySelector.getDefault()

    /**
     * Makes the proxy's open door the default of everything in this process that uses Java's own
     * proxy settings: every OkHttp client built without [attach], and Java's connections.
     */
    private fun installJavaDefaults() {
        val previous = ProxySelector.getDefault()
        if (previous is DefaultSelector) return
        systemSelector = previous
        ProxySelector.setDefault(DefaultSelector)
    }

    private object DefaultSelector : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> =
            openProxy()?.let(::listOf) ?: (systemSelector?.select(uri)?.takeIf { it.isNotEmpty() } ?: listOf(Proxy.NO_PROXY))

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            if (mode is Mode.Off) systemSelector?.connectFailed(uri, sa, ioe)
        }
    }

    /**
     * Android's own http(s) connections (HttpURLConnection, which Glide and ExoPlayer use) try a
     * direct connection when the proxy the selector names fails. So in a guarded process every
     * http(s) URL opens through a handler that names the proxy itself, which they never step
     * around. Without Android's handler to hand the connection to, they do not connect at all.
     */
    private fun installUrlHandlers() {
        val platform = mapOf(
            "http" to platformHandler("com.android.okhttp.HttpHandler"),
            "https" to platformHandler("com.android.okhttp.HttpsHandler"),
        )
        runCatching {
            URL.setURLStreamHandlerFactory { protocol ->
                if (protocol == "http" || protocol == "https") PinnedHandler(protocol, platform[protocol]) else null
            }
        }.onFailure {
            urlConnectionsUnpinned = true
            com.ai.assistance.operit.util.AppLogger.e("OrbitProxy", "URL handlers not installed", it)
        }
    }

    private fun platformHandler(name: String): URLStreamHandler? = runCatching {
        Class.forName(name).getDeclaredConstructor().newInstance() as URLStreamHandler
    }.onFailure { com.ai.assistance.operit.util.AppLogger.e("OrbitProxy", "No platform handler $name", it) }.getOrNull()

    private class PinnedHandler(private val protocol: String, private val platform: URLStreamHandler?) : URLStreamHandler() {
        override fun openConnection(u: URL): URLConnection = open(u)

        override fun openConnection(u: URL, p: Proxy?): URLConnection = open(u)

        private fun open(u: URL): URLConnection {
            val handler = platform ?: throw BlockedException(OrbitModuleText.get(R.string.orbit_net_unsure))
            if (mode is Mode.Blocked) throw BlockedException(blockedMessage())
            val proxy = openProxy() ?: throw BlockedException(blockedMessage())
            // The same address, on Android's handler, told to use only this proxy.
            return URL(u, u.toExternalForm(), handler).openConnection(proxy)
        }

        override fun getDefaultPort(): Int = if (protocol == "https") 443 else 80
    }
}
