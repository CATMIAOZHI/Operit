package com.ai.assistance.operit.features.orbit.proxy

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.Process
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.ai.assistance.operit.features.orbit.modules.NativeModuleStore
import com.ai.assistance.operit.features.orbit.modules.NativeModuleTrust
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/**
 * Keeps Orbit Proxy running while it is on, in the app process: starts the `:proxy` process,
 * hands it the profile, opens the network only once a check through it passes, and watches it.
 * Whenever it is not sure the proxy works (starting, a crash, a change of network) the network
 * stays closed until it is again. Only the user turning the proxy off opens it without the proxy.
 */
object OrbitProxyManager {
    private const val TAG = "OrbitProxy"
    private const val HEALTH_EVERY_MS = 20_000L

    enum class State { OFF, STARTING, READY, FAILED }

    data class Status(
        val state: State = State.OFF,
        val message: String? = null,
        val warnings: List<String> = emptyList(),
        /** The picked nodes could not be read: the page offers to clear them. */
        val selectionUnreadable: Boolean = false,
        /** When it last became ready ([android.os.SystemClock.elapsedRealtime]); 0 if it is not. */
        val since: Long = 0L,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    // Made only once the proxy is used: a process with it off pays for none of this.
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    private val lock by lazy { Mutex() }
    private lateinit var context: Context
    @Volatile private var service: IOrbitProxy? = null
    private var connection: ServiceConnection? = null
    private var watcher: Job? = null
    private var generation = 0L
    private var failures = 0
    private var webViewTouched = false

    /**
     * Called first thing in a process of the app (on its main thread). With the proxy on the
     * process is guarded at once, before anything can go out; only the main process runs the proxy.
     */
    fun init(context: Context, mainProcess: Boolean) {
        this.context = context.applicationContext
        OrbitModuleText.bind(context)
        if (!OrbitProxySettings.isEnabled(context)) {
            // SSH files left from when it was on go before the next shell starts.
            if (mainProcess && OrbitProxySettings.hasSshFiles(context)) {
                com.ai.assistance.operit.terminal.TerminalManager.setExtraEnvironmentProvider {
                    removeSshProxySetup()
                    emptyMap()
                }
            }
            return
        }
        OrbitNet.guard()
        if (!mainProcess) {
            // The other processes (crash and repair screens) never get the proxy: they show no web pages.
            if (android.os.Build.VERSION.SDK_INT >= 28) runCatching { android.webkit.WebView.disableWebView() }
            return
        }
        // Every program of the terminal goes out only through the proxy: the shell starts in the
        // PRoot that relays all its network there, or not at all. The SSH files an older Orbit
        // wrote for this are not needed any more: they go before the next shell starts.
        com.ai.assistance.operit.terminal.TerminalManager.setExtraEnvironmentProvider {
            removeSshProxySetup()
            emptyMap()
        }
        OrbitNet.modeListener = { mode ->
            // A shell starting now writes it again, and does not start if it cannot. When the new
            // one cannot be written, the old one must not stay: without it PRoot takes the proxy
            // as not ready.
            synchronized(OrbitProxyManager) {
                runCatching { writeTerminalNet(mode) }.onFailure {
                    AppLogger.w(TAG, "Terminal network status not written: ${it.message}")
                    if (terminalNetFile.exists() && !terminalNetFile.delete()) {
                        AppLogger.e(TAG, "Stale terminal network status could not be removed")
                    }
                }
            }
        }
        com.ai.assistance.operit.terminal.TerminalManager.setNetworkGuardProvider {
            writeTerminalNet(OrbitNet.mode)
            com.ai.assistance.operit.terminal.TerminalManager.Companion.NetworkGuard(
                statusFile = terminalNetFile.absolutePath,
                refusedMessage = OrbitModuleText.get(R.string.orbit_proxy_msg_terminal_chroot),
                missingMessage = OrbitModuleText.get(R.string.orbit_proxy_msg_terminal_guard_missing),
            )
        }
        // Orbit's own SSH connections (the SSH terminal, its files) go through the same door;
        // only one to this device itself does not, as in the shells (no_proxy).
        com.ai.assistance.operit.terminal.TerminalManager.setSshProxyProvider { host ->
            if (host.trim().lowercase().removeSurrounding("[", "]") in LOCAL_HOSTS) null
            else "127.0.0.1" to ((OrbitNet.mode as? OrbitNet.Mode.Ready)?.webPort ?: OrbitNet.CLOSED_PORT)
        }
        // Pages wait until the WebViews are pinned to the ready proxy (OrbitWebView); where they
        // cannot be pinned, no page opens and each says why.
        if (!webViewCanFollow()) {
            OrbitNet.refuseWeb(OrbitModuleText.get(R.string.orbit_net_web_unsupported))
            AppLogger.w(TAG, "This WebView cannot follow a proxy; web pages are off while the proxy is on")
        } else {
            applyToWebViews(OrbitNet.mode)
            scope.launch {
                OrbitNet.modeFlow.collect { mode -> mainHandler.post { applyToWebViews(mode) } }
            }
        }
        start()
        watchNetwork()
    }

    /**
     * What the terminal's PRoot reads before each connection: whether the proxy is ready, and its
     * door and login for the terminal. Anything but a complete "ready=1" stops new connections.
     */
    private val terminalNetFile: java.io.File get() = java.io.File(context.filesDir, "orbit-terminal-net/status")

    /**
     * Writes [terminalNetFile] for the mode now (whichever change called it, the latest wins),
     * replacing it whole so PRoot never reads half of it. Throws when it cannot be written.
     */
    @Synchronized
    private fun writeTerminalNet(@Suppress("UNUSED_PARAMETER") changed: OrbitNet.Mode) {
        val ready = OrbitNet.mode as? OrbitNet.Mode.Ready
        val user = OrbitNet.Feature.TERMINAL.user
        val password = ready?.users?.get(user)
        val text = if (ready != null && !password.isNullOrEmpty()) {
            "ready=1\nport=${ready.port}\nuser=$user\npass=$password\n"
        } else {
            "ready=0\n"
        }
        val dir = terminalNetFile.parentFile!!
        if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("Cannot create $dir")
        val next = java.io.File(dir, "status.next")
        java.io.FileOutputStream(next).use { out ->
            out.write(text.toByteArray())
            out.fd.sync()
        }
        next.setReadable(false, false)
        next.setReadable(true, true)
        if (!next.renameTo(terminalNetFile)) throw java.io.IOException("Cannot replace $terminalNetFile")
    }

    /** This device itself: reached directly by Orbit's own SSH, as by the terminal's programs. */
    private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "::1")
    private const val UBUNTU = "usr/var/lib/proot-distro/installed-rootfs/ubuntu"

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** One at a time: a local and an SSH terminal may start together. */
    private val sshFilesLock = Any()

    private fun isLink(file: java.io.File) = java.nio.file.Files.isSymbolicLink(file.toPath())

    /**
     * Removes the SSH files an older Orbit wrote for the proxy, those still exactly as written, so
     * ssh is again as it was (the terminal's PRoot sends it through the proxy now). Runs before the next shell starts; nothing at all when none were.
     */
    private fun removeSshProxySetup() = synchronized(sshFilesLock) {
        val settings = OrbitProxySettings.get(context)
        val recorded = settings.sshFiles
        if (recorded.isEmpty()) return@synchronized
        val rootfs = java.io.File(context.filesDir, UBUNTU)
        runCatching {
            // Kept: those still as Orbit wrote them that could not be removed, to try again next time.
            val left = recorded.filter { (path, hashes) ->
                val file = java.io.File(rootfs, path)
                val ours = !isLink(file) && file.isFile && sha256(file.readBytes()) in hashes
                ours && !file.delete()
            }
            // Its folders stay: empty, and nothing in them is run once these files are gone.
            settings.saveSshFiles(left)
            if (left.isNotEmpty()) AppLogger.w(TAG, "SSH proxy files not removed yet: ${left.keys}")
        }.onFailure { AppLogger.w(TAG, "SSH proxy files not removed: ${it.message}") }
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    val enabled: Boolean get() = OrbitProxySettings.get(context).enabled

    /**
     * Turns the proxy on or off. It takes effect on a fresh start of Orbit, which this does at once
     * ([activity] comes back): no connection of the old setting survives into the new one.
     */
    fun setEnabledAndRestart(activity: android.app.Activity, enabled: Boolean): Boolean {
        // Not written, no restart: a restart would come back with the old setting.
        if (!OrbitProxySettings.get(context).saveEnabled(enabled)) return false
        if (!enabled) stopProcess()
        val intent = Intent(activity, activity.javaClass)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val pending = android.app.PendingIntent.getActivity(
            activity, 0x0b17, intent,
            android.app.PendingIntent.FLAG_CANCEL_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        activity.getSystemService(android.app.AlarmManager::class.java)
            ?.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 300, pending)
        activity.finishAffinity()
        Process.killProcess(Process.myPid())
        return true
    }

    /** Applies changed settings (a new subscription, rules): the network waits until they run. */
    fun restart() {
        if (!OrbitProxySettings.get(context).enabled) return
        start()
    }

    /** After the proxy module is updated: a new proxy process loads the new version. */
    fun reloadModule() {
        if (!OrbitProxySettings.get(context).enabled) {
            stopProcess()
            return
        }
        scope.launch {
            lock.withLock {
                OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_switching_module)))
                stopProcess()
                // Let the old process go before a new one is bound.
                delay(800)
                startLocked()
            }
            ensureWatcher()
        }
    }

    /**
     * Downloads the subscription at [url] and keeps it for the proxy: through the proxy when it is
     * on (never around it), directly only while the proxy is off.
     */
    suspend fun updateSubscription(url: String): Result<Unit> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        runCatching {
            val address = url.trim()
            require(address.startsWith("https://") || address.startsWith("http://")) { OrbitModuleText.get(R.string.orbit_proxy_msg_sub_address) }
            val settings = OrbitProxySettings.get(context)
            if (settings.enabled && OrbitNet.mode !is OrbitNet.Mode.Ready) {
                throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_sub_not_ready))
            }
            // With the proxy off this client goes direct; with it on, only through it.
            val request = okhttp3.Request.Builder().url(address).header("User-Agent", OrbitProxyEngine.USER_AGENT).build()
            OrbitNet.client(OrbitNet.Feature.SUBSCRIPTION).newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_sub_http, response.code))
                settings.saveSource(response.body!!.byteStream().use(OrbitProxyEngine::readLimited))
                settings.subscriptionInfo = response.header("subscription-userinfo").orEmpty().take(512)
            }
            settings.subscriptionUrl = address
            restart()
        }
    }

    /** Keeps an imported Clash profile file ([uri]) as the subscription, read with the size limit. */
    suspend fun importProfile(uri: android.net.Uri): Result<Unit> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use(OrbitProxyEngine::readLimited)
                ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_open_file))
            val settings = OrbitProxySettings.get(context)
            settings.saveSource(bytes)
            settings.subscriptionUrl = ""
            settings.subscriptionInfo = ""
            restart()
        }
    }

    /** Saves new rules or picked nodes and applies them. */
    fun updatePlan(plan: OrbitProxyPlan) {
        OrbitProxySettings.get(context).plan = plan
        restart()
    }

    /** Forgets every picked node (after they could not be read): each group starts at its first again. */
    fun clearSelection(): Boolean {
        if (!OrbitProxySettings.get(context).saveSelection(emptyMap())) return false
        restart()
        return true
    }

    /** Picks [node] in [group] at once and remembers it for the next start. */
    suspend fun select(group: String, node: String): Result<Unit> = withContext(Dispatchers.IO) { lock.withLock {
        // One pick at a time, remembered first: what runs is always what a restart brings back.
        val settings = OrbitProxySettings.get(context)
        // Unreadable saved choices are not written over: the page offers to clear them instead.
        if (!settings.selectionReadable) {
            return@withLock Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_selection_unreadable)))
        }
        val before = settings.selection
        if (settings.selectionPending || !settings.beginSelection(before + (group to node))) {
            return@withLock Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_save_failed)))
        }
        var result = runCatching {
            call("proxy.select", kotlinx.serialization.json.buildJsonObject {
                put("group", JsonPrimitive(group)); put("proxy", JsonPrimitive(node))
            }).getOrThrow()
            Unit
        }
        // Switched but not confirmed on disk: a restart would go back, so it is taken back now.
        if (result.isSuccess && !settings.confirmSelection()) {
            result = Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_save_failed)))
        }
        if (result.isFailure) {
            // Whether the core switched is not known (an error, a timeout, a cancel): the network
            // closes, the choice before is remembered again and the proxy starts afresh with it,
            // all before anything else may start or pick.
            withContext(kotlinx.coroutines.NonCancellable) {
                OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
                if (settings.rollbackSelection()) {
                    stopProcess()
                    // Let the old process go before a new one is bound.
                    delay(800)
                    startLocked()
                } else {
                    // Still pending on disk: nothing starts (here or after a restart of Orbit) until
                    // the choice before is put back or the user clears the choices.
                    AppLogger.w(TAG, "Picked node not taken back")
                    fail(OrbitModuleText.get(R.string.orbit_proxy_msg_selection_unreadable), endProcess = true)
                    _status.value = _status.value.copy(selectionUnreadable = true)
                }
            }
            (result.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { throw it }
        }
        result
    } }


    private fun start() {
        scope.launch {
            lock.withLock { startLocked() }
            ensureWatcher()
        }
    }

    private suspend fun startLocked() {
        val settings = OrbitProxySettings.get(context)
        if (!settings.enabled) return
        OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_net_starting)))
        _status.value = _status.value.copy(state = State.STARTING, message = null, selectionUnreadable = false)
        val problem = when {
            NativeModuleStore.get(context).installed(NativeModuleTrust.PROXY) == null -> OrbitModuleText.get(R.string.orbit_proxy_msg_no_module)
            !NativeModuleStore.get(context).isUsable(NativeModuleTrust.PROXY) -> OrbitModuleText.get(R.string.orbit_proxy_msg_module_off)
            !settings.hasSource -> OrbitModuleText.get(R.string.orbit_proxy_msg_no_source)
            !settings.planReadable -> OrbitModuleText.get(R.string.orbit_proxy_msg_plan_unreadable)
            !settings.selectionReadable ||
                (settings.selectionPending && !settings.rollbackSelection()) -> OrbitModuleText.get(R.string.orbit_proxy_msg_selection_unreadable)
            OrbitNet.urlConnectionsUnpinned -> OrbitModuleText.get(R.string.orbit_proxy_msg_url_unpinned)
            else -> null
        }
        // A core still running from before must not carry on with the old settings.
        if (problem != null) {
            fail(problem, endProcess = true)
            if (!settings.selectionReadable || settings.selectionPending) _status.value = _status.value.copy(selectionUnreadable = true)
            return
        }
        val proxy = bind() ?: return fail(OrbitModuleText.get(R.string.orbit_proxy_msg_no_process), endProcess = true)
        generation = System.currentTimeMillis()
        var port = settings.port
        var answer = startWith(proxy, settings, port)
        if (answer?.get("ok")?.bool() != true && answer?.get("error")?.text()?.contains("in use", ignoreCase = true) == true) {
            port = settings.newPort()
            answer = startWith(proxy, settings, port)
        }
        if (answer?.get("ok")?.bool() != true) {
            return fail(answer?.get("error")?.text() ?: OrbitModuleText.get(R.string.orbit_proxy_msg_no_answer), endProcess = true)
        }
        val warnings = (answer["warnings"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val ready = OrbitNet.Mode.Ready(port, port + 1, settings.users)
        if (!probe(ready)) return fail(OrbitModuleText.get(R.string.orbit_proxy_msg_probe_failed), endProcess = true)
        failures = 0
        OrbitNet.setMode(ready)
        _status.value = Status(State.READY, null, warnings, since = android.os.SystemClock.elapsedRealtime())
        AppLogger.i(TAG, "Proxy ready on $port")
    }

    private fun startWith(proxy: IOrbitProxy, settings: OrbitProxySettings, port: Int): JsonObject? {
        val start = OrbitProxyStart(
            source = OrbitProxySettings.SOURCE,
            plan = settings.plan,
            port = port,
            webPort = port + 1,
            users = settings.users,
            selection = settings.selection,
            generation = generation,
            appVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty(),
        )
        return runCatching {
            Json.parseToJsonElement(proxy.start(OrbitProxyEngine.json.encodeToString(OrbitProxyStart.serializer(), start))).jsonObject
        }.onFailure { AppLogger.e(TAG, "start call failed", it) }.getOrNull()
    }

    /** Closes the network; with [endProcess] a core that may still run from before goes too. */
    private fun fail(reason: String, endProcess: Boolean = false) {
        OrbitNet.setMode(OrbitNet.Mode.Blocked(reason))
        if (endProcess) stopProcess()
        _status.value = _status.value.copy(state = State.FAILED, message = reason)
        AppLogger.w(TAG, "Proxy not ready: $reason")
    }

    /** A Concord call for the settings page (groups, picking a node, delay tests). */
    suspend fun call(method: String, params: JsonElement? = null, timeoutMs: Long = 30_000): Result<JsonElement> = withContext(Dispatchers.IO) {
        val proxy = service ?: return@withContext Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_not_running)))
        runCatching {
            val answer = Json.parseToJsonElement(proxy.call(method, params?.toString(), timeoutMs)).jsonObject
            if (answer["ok"]?.bool() == true) answer["result"] ?: JsonObject(emptyMap())
            else throw IllegalStateException(answer["error"]?.text() ?: OrbitModuleText.get(R.string.orbit_proxy_msg_failed))
        }
    }

    private fun ensureWatcher() {
        if (watcher?.isActive == true) return
        watcher = scope.launch {
            while (true) {
                delay(HEALTH_EVERY_MS)
                check()
            }
        }
    }

    /** Checks the running proxy; anything wrong closes the network and starts it again. */
    private suspend fun check() {
        if (!OrbitProxySettings.get(context).enabled) return
        // A start in progress is not checked: it opens the network itself once it passes.
        if (_status.value.state == State.STARTING) return
        val healthy = lock.withLock {
            val ready = OrbitNet.mode as? OrbitNet.Mode.Ready ?: return@withLock false
            val status = runCatching { service?.status()?.let { Json.parseToJsonElement(it).jsonObject } }.getOrNull()
            status?.get("running")?.bool() == true &&
                (status["port"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() == ready.port &&
                probe(ready)
        }
        if (healthy) return
        failures++
        AppLogger.w(TAG, "Proxy check failed ($failures)")
        lock.withLock {
            OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
            // A core that failed its check is ended at once, with every connection it still holds
            // (the terminal's too); the next start makes a new process.
            stopProcess()
        }
        delay(minOf(30_000L, 1_000L shl minOf(failures, 5)))
        lock.withLock { startLocked() }
    }

    /**
     * The proxy answers its own probe login on loopback without reaching out (its rule refuses
     * it there), and the browsers' door takes connections.
     */
    private fun probe(ready: OrbitNet.Mode.Ready): Boolean = runCatching {
        val login = Base64.getEncoder().encodeToString(
            "${OrbitProxyProfile.PROBE_USER}:${ready.users[OrbitProxyProfile.PROBE_USER]}".toByteArray()
        )
        fun ask(auth: String?): Int? = Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", ready.port), 3_000)
            socket.soTimeout = 5_000
            socket.getOutputStream().write(
                ("GET http://orbit-probe.invalid/ HTTP/1.1\r\nHost: orbit-probe.invalid\r\n" +
                    (auth?.let { "Proxy-Authorization: Basic $it\r\n" } ?: "") + "Connection: close\r\n\r\n").toByteArray()
            )
            val line = socket.getInputStream().bufferedReader().readLine().orEmpty()
            if (line.startsWith("HTTP/1.")) line.split(' ').getOrNull(1)?.toIntOrNull() else null
        }
        // Without a password the proxy must ask for one; the probe login must be refused by its rule.
        val anonymous = ask(null)
        val refused = ask(login)
        if (anonymous != 407 || refused != 502) AppLogger.w(TAG, "Probe answered $anonymous / $refused")
        val web = Socket().use { it.connect(InetSocketAddress("127.0.0.1", ready.webPort), 3_000); true }
        anonymous == 407 && refused == 502 && web
    }.getOrDefault(false)

    private suspend fun bind(): IOrbitProxy? {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        return withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine { continuation ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        // A late answer to a bind given up on is let go.
                        if (connection !== this) return
                        val proxy = IOrbitProxy.Stub.asInterface(binder)
                        service = proxy
                        runCatching {
                            binder?.linkToDeath({
                                if (service === proxy) service = null
                                if (OrbitProxySettings.get(context).enabled && connection === this) {
                                    OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_process_exited)))
                                    _status.value = _status.value.copy(state = State.STARTING)
                                    start()
                                }
                            }, 0)
                        }
                        if (continuation.isActive) continuation.resume(proxy)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        service = null
                    }

                    override fun onBindingDied(name: ComponentName?) {
                        service = null
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onNullBinding(name: ComponentName?) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
                connection = conn
                continuation.invokeOnCancellation {
                    // Timed out: the half-made binding is dropped so the next try starts clean.
                    if (connection === conn) {
                        connection = null
                        runCatching { context.unbindService(conn) }
                    }
                }
                val bound = context.bindService(
                    Intent(context, OrbitProxyService::class.java), conn,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT or Context.BIND_ABOVE_CLIENT,
                )
                if (!bound && continuation.isActive) continuation.resume(null)
            }
        }
    }

    /** Ends the proxy process, freeing its memory; a later start makes a new one. */
    private fun stopProcess() {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        service = null
        val manager = context.getSystemService(ActivityManager::class.java)
        manager?.runningAppProcesses?.firstOrNull { it.processName == "${context.packageName}:proxy" }?.let {
            Process.killProcess(it.pid)
        }
    }

    private fun watchNetwork() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // The first call is the network already there; only a change matters.
                    if (OrbitNet.mode is OrbitNet.Mode.Ready) scope.launch {
                        // Connections of the network before are gone; the core is told and checked.
                        call("network.update", JsonObject(mapOf("interfaceChanged" to JsonPrimitive(true))), 10_000)
                        check()
                    }
                }
            })
        }
    }

    /** The app's WebViews follow the proxy too (pages Orbit shows, sign-in windows). */
    private fun applyToWebViews(mode: OrbitNet.Mode) {
        if (mode is OrbitNet.Mode.Off && !webViewTouched) return
        if (!webViewCanFollow()) return
        runCatching {
            webViewTouched = true
            val executor = Executor { it.run() }
            // The address and the check after it come from the same state.
            val address = OrbitNet.browserProxy(mode)
            if (address == null) {
                ProxyController.getInstance().clearProxyOverride(executor) {}
            } else {
                // Pages load only once this ready proxy is applied, and only if it is still the one
                // running: before, or for a proxy since gone, they would only fail.
                if (mode !is OrbitNet.Mode.Ready) OrbitNet.closeWeb()
                ProxyController.getInstance().setProxyOverride(
                    ProxyConfig.Builder().addProxyRule(address).build(), executor,
                ) { if (mode is OrbitNet.Mode.Ready) OrbitNet.openWeb(mode) }
            }
        }.onFailure {
            AppLogger.e(TAG, "WebView proxy not applied", it)
            // Never pinned: no page may open in this process (once pinned, the last pin stays).
            OrbitNet.refuseWeb(OrbitModuleText.get(R.string.orbit_net_web_unsupported))
        }
    }

    /**
     * Whether the installed WebView can be pinned to a proxy (version 72 and later), read without
     * loading it, so that a too old one can still be turned off for the process.
     */
    private val webViewFollows: Boolean by lazy {
        val info = if (android.os.Build.VERSION.SDK_INT >= 26) runCatching { android.webkit.WebView.getCurrentWebViewPackage() }.getOrNull() else null
        val major = info?.versionName?.substringBefore('.')?.toIntOrNull()
        // The version first: a WebView below 72 is never loaded here, so it can still be turned off.
        major != null && major >= 72 && runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)
    }

    private fun webViewCanFollow(): Boolean = webViewFollows

    private fun JsonElement.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
    private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.contentOrNull
}
