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
import kotlinx.coroutines.async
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
    /**
     * What the proxy was given when a start last failed for a reason trying again cannot fix
     * (no module, a broken profile), and when: the health check leaves it until that changes, or
     * for [STUCK_RETRY_MS], instead of starting the process again and again for nothing.
     */
    @Volatile private var stuck: Pair<String, Long>? = null
    private const val STUCK_RETRY_MS = 10 * 60_000L
    /** The group Orbit's own last rule sends unmatched traffic to (the profile had no MATCH); null if none. */
    @Volatile private var fallbackGroup: String? = null
    private var webViewTouched = false

    /**
     * Called first thing in a process of the app (on its main thread). With the proxy on the
     * process is guarded at once, before anything can go out; only the main process runs the proxy.
     */
    fun init(context: Context, mainProcess: Boolean) {
        this.context = context.applicationContext
        OrbitModuleText.bind(context)
        OrbitProxyLibrary.bind(context)
        // Subscriptions update on their own whether the proxy is on or off (FlClash's auto update).
        // Off the main thread: the first run copies the old profile into the library.
        if (mainProcess) scope.launch { runCatching { OrbitProxyLibrary.ensureAutoUpdate() } }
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
        // Orbit's own connections trust Concord's CA only while HTTPS decryption is on, and only for its hosts.
        applyCaTrust(OrbitProxySettings.get(context).plan)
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
        // Known before the first start, so it starts with the right mode.
        _wifiDirect.value = OrbitProxySettings.get(context).wifiExceptions.let { list -> list.isNotEmpty() && currentSsid()?.let { it in list } == true }
        start()
        watchNetwork()
    }

    private val _wifiDirect = MutableStateFlow(false)
    /** On a Wi-Fi the user listed, Orbit goes direct (FlClash's on-demand rule, the other way round). */
    val wifiDirect: StateFlow<Boolean> = _wifiDirect

    /**
     * The name of the Wi-Fi Orbit goes out through, when Android tells it (location permission and
     * location on). Null when the default network is not that Wi-Fi (mobile data, a VPN on top,
     * none): a Wi-Fi still joined but not in use never counts.
     */
    @Suppress("DEPRECATION")
    fun currentSsid(): String? = runCatching {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val active = connectivity.activeNetwork ?: return null
        val caps = connectivity.getNetworkCapabilities(active) ?: return null
        if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) return null
        // Android 12+ tells it with the network itself; before, only the Wi-Fi manager does.
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            (caps.transportInfo as? android.net.wifi.WifiInfo)?.ssid?.removeSurrounding("\"")
                ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }?.let { return it }
        }
        val wifi = context.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java) ?: return null
        wifi.connectionInfo?.ssid?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }.getOrNull()

    /**
     * Checks the Wi-Fi against the user's list; a change applies at once. Leaving a listed Wi-Fi
     * (or no longer being sure of it) closes the network first, before the proxy starts again
     * with the rules: nothing goes out direct meanwhile.
     */
    @Synchronized
    fun checkWifi(restartNow: Boolean = true) {
        val list = OrbitProxySettings.get(context).wifiExceptions
        val now = list.isNotEmpty() && currentSsid()?.let { it in list } == true
        if (now != _wifiDirect.value) {
            // Every opening started before this one is no longer valid ([openIf]).
            netEpoch++
            if (!now && OrbitProxySettings.get(context).enabled) {
                OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
                _status.value = _status.value.copy(state = State.STARTING, message = null)
            }
            _wifiDirect.value = now
            AppLogger.i(TAG, if (now) "Listed Wi-Fi: going direct" else "Left listed Wi-Fi: rules again")
            if (restartNow) restart() else restartPending = true
        }
    }

    /** The plan the proxy runs: the user's, direct on a listed Wi-Fi. */
    private fun effectivePlan(settings: OrbitProxySettings): OrbitProxyPlan =
        settings.plan.let { if (_wifiDirect.value) it.copy(mode = "direct") else it }

    /** Bumped whenever the Wi-Fi exception changes (under this object's lock, as [checkWifi]). */
    @Volatile private var netEpoch = 0L

    /** Opens the network as [ready] only if the Wi-Fi exception did not change since [epoch]. */
    @Synchronized
    private fun openIf(epoch: Long, ready: OrbitNet.Mode.Ready): Boolean {
        // During a restore only its own start may open the network.
        if (netEpoch != epoch || (restartsHeld && !restoreStart)) {
            OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
            return false
        }
        OrbitNet.setMode(ready)
        return true
    }

    /**
     * Updates a proxy provider now (FlClash's providers page), then makes sure no group goes
     * direct that the user did not pick, as after a start: a node gone from it may have been
     * picked. When that cannot be made sure, the network closes and the proxy starts afresh.
     */
    suspend fun updateProvider(name: String): Result<Unit> = withContext(Dispatchers.IO) {
        lock.withLock {
            val settings = OrbitProxySettings.get(context)
            val proxy = service ?: return@withLock Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_not_running)))
            // Closed while the nodes change: a group whose picked node went could take DIRECT
            // before the picks are checked again.
            val epoch = netEpoch
            val ready = OrbitNet.mode as? OrbitNet.Mode.Ready
            OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
            val updated = runCatching {
                val answer = Json.parseToJsonElement(proxy.call("provider.update", "{\"name\":${JsonPrimitive(name)}}", 120_000)).jsonObject
                if (answer["ok"]?.bool() != true) throw IllegalStateException(answer["error"]?.text() ?: OrbitModuleText.get(R.string.orbit_proxy_msg_failed))
            }
            val guarded = runCatching { guardPicks(proxy, settings) }
            guarded.onSuccess { news -> if (news.isNotEmpty()) _status.value = _status.value.copy(warnings = (_status.value.warnings + news).distinct()) }
            if (guarded.isFailure || ready == null || !probe(ready)) {
                OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
                stopProcess()
                delay(800)
                startLocked()
                return@withLock Result.failure(guarded.exceptionOrNull() ?: IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_probe_failed)))
            }
            // Left the listed Wi-Fi meanwhile: stays closed for the start that follows.
            openIf(epoch, ready)
            updated
        }
    }

    /** Concord's CA for HTTPS decryption, made first when [generate]: its PEM and fingerprint. */
    suspend fun mitmCertificate(generate: Boolean): Result<Pair<String, String>?> =
        call(if (generate) "mitm.generateCertificate" else "mitm.certificate", JsonObject(emptyMap()), 60_000).map { result ->
            val cert = (result as? JsonObject)?.get("certificate") as? JsonObject ?: return@map null
            val pem = cert["pem"]?.text() ?: return@map null
            pem to cert["fingerprint"]?.text().orEmpty()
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
        // Every new shell asks for this: the same status is not written and synced to disk again.
        val bytes = text.toByteArray()
        if (terminalNetFile.isFile && terminalNetFile.length() == bytes.size.toLong() &&
            runCatching { terminalNetFile.readBytes().contentEquals(bytes) }.getOrDefault(false)
        ) return
        if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("Cannot create $dir")
        val next = java.io.File(dir, "status.next")
        java.io.FileOutputStream(next).use { out ->
            out.write(bytes)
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
    @Synchronized
    fun setEnabledAndRestart(activity: android.app.Activity, enabled: Boolean): Boolean {
        // Not in the middle of a restore: Orbit killed then would leave it half done.
        if (restartsHeld) return false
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
        // Held while a restore runs: it starts the proxy itself, once, when it is done.
        if (restartsHeld) {
            restartPending = true
            return
        }
        start()
    }

    /** Restores running now (guarded by this object): two in a row each keep starts held. */
    @Volatile private var holds = 0
    private val restartsHeld: Boolean get() = holds > 0
    /** A backup is being restored now: the proxy switch waits for it. */
    val restoring: Boolean get() = restartsHeld
    @Volatile private var restartPending = false
    /** Set while the restore's own start runs (under [lock]): the one start that may open then. */
    @Volatile private var restoreStart = false
    /** Set while the user's pick after a cut-off restore starts (under [lock]): it may run then. */
    @Volatile private var pendingStart = false

    /**
     * Runs [block] (a restore) with the network closed and no other start: only the starts it
     * makes itself run. A start asked for meanwhile runs once it is done.
     */
    suspend fun <T> holdingStarts(block: suspend () -> T): T {
        // Under the same lock as the proxy switch, which kills Orbit: never both at once.
        synchronized(this) {
            if (holds == 0) restartPending = false
            holds++
        }
        if (OrbitProxySettings.get(context).enabled) {
            OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
        }
        try {
            // No plan change runs alongside: the restore writes the plan too.
            return planLock.withLock { block() }
        } finally {
            val last = synchronized(this) { --holds == 0 }
            // Asked for meanwhile, or the network still closed (the restore stopped before its start).
            if (last && (restartPending || OrbitNet.mode !is OrbitNet.Mode.Ready)) {
                restartPending = false
                restart()
            }
        }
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
     * Keeps a profile for the proxy ([write] saves it as the waiting one) and applies it. Not
     * while a start reads the waiting one: it would take this one unchecked, or drop it.
     */
    suspend fun keepSource(strict: Boolean = false, allowPending: Boolean = false, write: () -> Unit): Boolean =
        // Run by the manager, not the page: a page closed meanwhile never leaves a start half done.
        scope.async(Dispatchers.IO) {
            val settings = OrbitProxySettings.get(context)
            val ok = lock.withLock {
                write()
                // Off: it waits for the next start, and is checked then.
                if (!settings.enabled) return@withLock true
                newSourceRejected = false
                startValidated = false
                holdOnReject = strict
                restoreStart = strict && restartsHeld
                pendingStart = allowPending
                try {
                    startLocked()
                } finally {
                    holdOnReject = false
                    restoreStart = false
                    pendingStart = false
                }
                // Passed every check (the network may still wait for a Wi-Fi change's start).
                val taken = !newSourceRejected && startValidated
                // It did not come up: the waiting one is not left to run unchecked later, and the
                // one before is in use again; one already run but failing its checks (when it was
                // not run back already) gives way to the one before's file from the library.
                if (!taken) {
                    val next = java.io.File(OrbitProxyEngine.home(context), OrbitProxyEngine.NEXT)
                    if (next.isFile) {
                        if (next.delete()) settings.sourceKept()
                    } else {
                        settings.previousProfileId?.takeIf { it.isNotEmpty() }
                            ?.let { prev -> runCatching { OrbitProxyLibrary.file(prev).takeIf { it.isFile && it.length() > 0 }?.readBytes() }.getOrNull() }
                            ?.let { bytes -> if (runCatching { OrbitProxyEngine.saveNext(context, bytes) }.isSuccess) settings.sourceKept() }
                    }
                }
                taken
            }
            if (settings.enabled) ensureWatcher()
            ok
        }.await()

    /** Starts the proxy again with what is saved now and waits: whether it came up. */
    suspend fun applyNow(): Boolean = keepSource {}

    /** Why the last start did not come up, for the user. */
    val lastFailure: String? get() = _status.value.message

    /**
     * Updates the profile in use from its subscription, or adds [url] as a new one and puts it in
     * use. Through the proxy when it is on (never around it), directly only while it is off.
     */
    suspend fun updateSubscription(url: String, label: String? = null): Result<Unit> {
        val current = OrbitProxyLibrary.current()
        return if (current != null && current.url == url.trim() && label == null) OrbitProxyLibrary.update(current.id).map { }
        else OrbitProxyLibrary.addSubscription(url, label.orEmpty()).map { }
    }

    /**
     * The file name in a Content-Disposition header, as FlClash reads it: `filename*` (RFC 5987,
     * UTF-8) first, ignored when it does not decode; then `filename`, quoted or a single token.
     */
    internal fun dispositionName(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val params = HashMap<String, String?>()
        var i = header.indexOf(';').takeIf { it >= 0 } ?: return null
        while (i < header.length) {
            i++ // past ';'
            while (i < header.length && header[i] == ' ') i++
            val eq = header.indexOf('=', i)
            val semi = header.indexOf(';', i).let { if (it < 0) header.length else it }
            if (eq < 0 || eq > semi) { i = semi; continue }
            val key = header.substring(i, eq).trim().lowercase()
            var j = eq + 1
            val value: String?
            if (j < header.length && header[j] == '"') {
                val out = StringBuilder()
                j++
                var closed = false
                while (j < header.length) {
                    val c = header[j]
                    if (c == '\\' && j + 1 < header.length) { out.append(header[j + 1]); j += 2; continue }
                    if (c == '"') { closed = true; j++; break }
                    out.append(c); j++
                }
                value = out.toString().takeIf { closed }
                i = header.indexOf(';', j).let { if (it < 0) header.length else it }
            } else {
                val raw = header.substring(j, semi).trim()
                // A bare value with a space is not one token: no name (as FlClash).
                value = raw.takeIf { it.isNotEmpty() && ' ' !in raw }
                i = semi
            }
            params.putIfAbsent(key, value)
        }
        params["filename*"]?.split("''", limit = 2)?.takeIf { it.size == 2 }?.let { (_, encoded) ->
            decodeUtf8Percent(encoded)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return params["filename"]?.takeIf { it.isNotBlank() }
    }

    /** Percent-decodes [text] as UTF-8; null when an escape is broken or the bytes are not UTF-8. */
    private fun decodeUtf8Percent(text: String): String? {
        val bytes = java.io.ByteArrayOutputStream()
        var k = 0
        while (k < text.length) {
            val c = text[k]
            if (c == '%') {
                if (k + 2 >= text.length) return null
                // Two hex digits exactly: toIntOrNull would also take a sign ("%+1").
                val pair = text.substring(k + 1, k + 3)
                if (!pair.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                val hex = pair.toInt(16)
                bytes.write(hex)
                k += 3
            } else {
                bytes.write(c.toString().toByteArray(Charsets.UTF_8))
                k++
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString() }.getOrNull()
    }

    /** Keeps an imported Clash profile file ([uri]) as a new profile in use, read with the size limit. */
    suspend fun importProfile(uri: android.net.Uri): Result<Unit> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use(OrbitProxyEngine::readLimited)
                ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_open_file))
            // As FlClash: the file's name.
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull().orEmpty().take(120)
            OrbitProxyLibrary.addFile(bytes, name).getOrThrow()
            Unit
        }
    }

    /**
     * Saves new rules or picked nodes and applies them: one plan change at a time ([planLock]),
     * in the order the page made them (a quick switch back never ends with the older one).
     */
    fun updatePlan(plan: OrbitProxyPlan, base: OrbitProxyPlan? = null) {
        planQueue.trySend(plan to base)
    }

    /**
     * The page's edit ([base] → [next]) made on the plan as it is now ([latest]): only the parts
     * the page changed are taken, so a change approved meanwhile (Orbit's tool) is kept. Routes
     * merge by part; a list both changed (rules, rule sets) keeps the approved one, and the page
     * shows it again ([planVersion]).
     */
    private fun merge(base: OrbitProxyPlan, next: OrbitProxyPlan, latest: OrbitProxyPlan): OrbitProxyPlan {
        fun <T> list(b: List<T>, n: List<T>, l: List<T>): List<T> = if (n == b || l != b) l else n
        val routes = latest.featureRoutes.toMutableMap()
        (base.featureRoutes.keys + next.featureRoutes.keys).forEach { key ->
            val wanted = next.featureRoutes[key]
            if (wanted != base.featureRoutes[key]) { if (wanted == null) routes.remove(key) else routes[key] = wanted }
        }
        return latest.copy(
            mode = if (next.mode != base.mode) next.mode else latest.mode,
            lanDirect = if (next.lanDirect != base.lanDirect) next.lanDirect else latest.lanDirect,
            rules = list(base.rules, next.rules, latest.rules),
            featureRoutes = routes,
            ruleSets = list(base.ruleSets, next.ruleSets, latest.ruleSets),
            dns = if (next.dns != base.dns) next.dns else latest.dns,
            geo = if (next.geo != base.geo) next.geo else latest.geo,
            mitm = if (next.mitm != base.mitm) next.mitm else latest.mitm,
        )
    }

    private val planQueue by lazy {
        kotlinx.coroutines.channels.Channel<Pair<OrbitProxyPlan, OrbitProxyPlan?>>(kotlinx.coroutines.channels.Channel.UNLIMITED).also { queue ->
            scope.launch {
                for ((next, base) in queue) planLock.withLock {
                    val settings = OrbitProxySettings.get(context)
                    val plan = if (base == null || !settings.planReadable) next else merge(base, next, settings.plan)
                    settings.plan = plan
                    _planVersion.value++
                    applyCaTrust(plan)
                    restart()
                }
            }
        }
    }

    private val _planVersion = MutableStateFlow(0)
    /** Bumped whenever the plan the page shows ([shownPlan]) changes. */
    val planVersion: StateFlow<Int> = _planVersion
    /** One change of the plan at a time: the page's, Orbit's approved ones, and a restore's. */
    private val planLock by lazy { Mutex() }
    /** While an approved change is tried: the plan before it, the one the page shows and edits. */
    @Volatile private var planOnTrial: OrbitProxyPlan? = null

    /** The plan as confirmed: never one still being tried, which may yet be undone. */
    fun shownPlan(): OrbitProxyPlan = planOnTrial ?: OrbitProxySettings.get(context).plan

    /** An approved plan change the proxy did not come up with; [restored]: the plan before runs again. */
    class PlanRejected(message: String, val restored: Boolean) : IllegalStateException(message)

    /**
     * Makes [change] of the plan as one step: read, changed, saved and, with the proxy on, started
     * with it and waited for. When it does not come up (a rule or route the profile cannot run),
     * the plan before is put back and started again, so a change never leaves Orbit without its
     * network. Run by the manager (a cancelled caller never stops it halfway). Answers whether
     * anything changed ([change] returns null for nothing to do). Not while a restore runs, and
     * not over saved rules that cannot be read.
     */
    suspend fun applyPlan(
        change: suspend (OrbitProxyPlan) -> OrbitProxyPlan?,
        /** Checked once the proxy runs with it (the profile it runs may have changed meanwhile): false undoes it. */
        verify: (suspend () -> String?)? = null,
    ): Result<Boolean> = scope.async {
        // No profile switch, update or restore between the checks, the start and the verify.
        planLock.withLock { OrbitProxyLibrary.serialized {
            if (restartsHeld) return@serialized Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_restoring_wait)))
            val settings = OrbitProxySettings.get(context)
            if (!settings.planReadable) return@serialized Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_plan_unreadable)))
            val before = settings.plan
            val plan = change(before) ?: return@serialized Result.success(false)
            planOnTrial = before
            try {
                settings.plan = plan
                applyCaTrust(plan)
                if (!settings.enabled) return@serialized Result.success(true)
                val started = runCatching { keepSource {} }.getOrDefault(false)
                val wrong = if (started && verify != null) runCatching { verify() }.getOrElse { it.message ?: "?" } else null
                if (started && wrong == null) return@serialized Result.success(true)
                val why = wrong ?: lastFailure ?: OrbitModuleText.get(R.string.orbit_proxy_msg_failed)
                settings.plan = before
                applyCaTrust(before)
                val back = runCatching { keepSource {} }.getOrDefault(false)
                Result.failure(PlanRejected(why, back))
            } finally {
                planOnTrial = null
                _planVersion.value++
            }
        } }
    }.await()

    /** Concord's CA is trusted only while decryption is on, and only for the hosts listed. */
    fun applyCaTrust(plan: OrbitProxyPlan) {
        val mitm = plan.mitm
        OrbitNet.trustCa(mitm.caPem.takeIf { mitm.enabled && OrbitProxySettings.get(context).enabled }, mitm.hosts)
    }

    /** Forgets every picked node (after they could not be read): each group starts at its first again. */
    fun clearSelection(): Boolean {
        if (!OrbitProxySettings.get(context).saveSelection(emptyMap())) return false
        restart()
        return true
    }

    /** Whether a node of [type] (as `proxy.groups`' nodes say) goes out through a proxy: not direct, not a refusal. */
    fun proxyKind(type: String?): Boolean = !type.isNullOrEmpty() && type !in DIRECT_KINDS && type !in REFUSING_KINDS

    /** A card's change found things no longer as they were when it was made. */
    class Outdated : IllegalStateException("outdated")

    /**
     * Picks [node] in [group] at once and remembers it for the next start. [still], checked with
     * the pick's lock held, says whether things are still as the asker saw them.
     */
    suspend fun select(group: String, node: String, still: (suspend () -> Boolean)? = null): Result<Unit> = withContext(Dispatchers.IO) { lock.withLock {
        if (still != null && !runCatching { still() }.getOrDefault(false)) return@withLock Result.failure(Outdated())
        // One pick at a time, remembered first: what runs is always what a restart brings back.
        val settings = OrbitProxySettings.get(context)
        // Unreadable saved choices are not written over: the page offers to clear them instead.
        if (!settings.selectionReadable) {
            return@withLock Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_selection_unreadable)))
        }
        val before = settings.selection
        // In global mode, a pick that would send everything direct (a group that defaults to
        // DIRECT) is made safe or refused before it takes effect.
        val running = service ?: return@withLock Result.failure(IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_not_running)))
        checkPick(running, settings, group, node).onFailure { return@withLock Result.failure(it) }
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

    /** Set when a start ran the profile before instead of a new one that failed. */
    @Volatile private var newSourceRejected = false

    /** Set when a start passed every check, whether or not the network opened right then. */
    @Volatile private var startValidated = false

    /**
     * While set, a new profile that fails leaves the network closed instead of running the one
     * before: the caller (a restore) still has to put the settings before back first.
     */
    @Volatile private var holdOnReject = false

    private suspend fun startLocked(mayRollBack: Boolean = true) {
        val settings = OrbitProxySettings.get(context)
        if (!settings.enabled) return
        val given = inputs(settings)
        stuck = null
        OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_net_starting)))
        _status.value = _status.value.copy(state = State.STARTING, message = null, selectionUnreadable = false)
        val problem = when {
            NativeModuleStore.get(context).installed(NativeModuleTrust.PROXY) == null -> OrbitModuleText.get(R.string.orbit_proxy_msg_no_module)
            !NativeModuleStore.get(context).isUsable(NativeModuleTrust.PROXY) -> OrbitModuleText.get(R.string.orbit_proxy_msg_module_off)
            !settings.hasSource -> OrbitModuleText.get(R.string.orbit_proxy_msg_no_source)
            // A restore cut off: neither the old nor the new as a whole, so nothing runs.
            settings.restorePending && !restoreStart && !pendingStart -> OrbitModuleText.get(R.string.orbit_proxy_msg_restore_interrupted)
            !settings.planReadable -> OrbitModuleText.get(R.string.orbit_proxy_msg_plan_unreadable)
            !settings.selectionReadable ||
                (settings.selectionPending && !settings.rollbackSelection()) -> OrbitModuleText.get(R.string.orbit_proxy_msg_selection_unreadable)
            OrbitNet.urlConnectionsUnpinned -> OrbitModuleText.get(R.string.orbit_proxy_msg_url_unpinned)
            else -> null
        }
        // A core still running from before must not carry on with the old settings.
        if (problem != null) {
            fail(problem, endProcess = true)
            stuck = given to android.os.SystemClock.elapsedRealtime()
            if (!settings.selectionReadable || settings.selectionPending) _status.value = _status.value.copy(selectionUnreadable = true)
            return
        }
        val proxy = bind() ?: return fail(OrbitModuleText.get(R.string.orbit_proxy_msg_no_process), endProcess = true)
        generation = System.currentTimeMillis()
        // Direct on a listed Wi-Fi, else the rules: a change while it starts starts it again.
        val epoch = netEpoch
        var port = settings.port
        var answer = startWith(proxy, settings, port)
        if (answer?.get("ok")?.bool() != true && answer?.get("error")?.text()?.contains("in use", ignoreCase = true) == true) {
            port = settings.newPort()
            answer = startWith(proxy, settings, port)
        }
        if (answer == null) return fail(OrbitModuleText.get(R.string.orbit_proxy_msg_no_answer), endProcess = true)
        if (answer["ok"]?.bool() != true) {
            // The core said why (the profile, the module): the same again would fail the same way.
            fail(answer["error"]?.text() ?: OrbitModuleText.get(R.string.orbit_proxy_msg_no_answer), endProcess = true)
            stuck = given to android.os.SystemClock.elapsedRealtime()
            return
        }
        // A new profile is kept only once it passed everything below; until then the one before
        // stays known, to go back to.
        val tookNew = answer["source"]?.text() == "new"
        if (answer["source"]?.text() == "kept") {
            settings.sourceKept()
            newSourceRejected = true
            if (holdOnReject) return fail(OrbitModuleText.get(R.string.orbit_proxy_msg_failed), endProcess = true)
        }
        /** The new profile ran but failed a check: the one before it runs again, once. */
        suspend fun rollBack(): Boolean {
            if (!tookNew || !mayRollBack || holdOnReject) return false
            val prevId = settings.previousProfileId?.takeIf { it.isNotEmpty() } ?: return false
            val prevFile = OrbitProxyLibrary.file(prevId).takeIf { it.isFile && it.length() > 0 } ?: return false
            val bytes = runCatching { prevFile.readBytes() }.getOrNull() ?: return false
            settings.sourceKept()
            if (!runCatching { OrbitProxyEngine.saveNext(context, bytes) }.isSuccess) return false
            newSourceRejected = true
            AppLogger.w(TAG, "New profile failed its checks; the one before runs again")
            delay(800)
            startLocked(mayRollBack = false)
            return true
        }
        fallbackGroup = answer["fallback"]?.text()
        val fixed = runCatching { guardPicks(proxy, settings) }.getOrElse {
            fail(it.message ?: OrbitModuleText.get(R.string.orbit_proxy_msg_failed), endProcess = true)
            if (rollBack()) return
            // The profile leaves no safe way: the same again would end the same.
            if (it is Unsafe) stuck = given to android.os.SystemClock.elapsedRealtime()
            return
        }
        val warnings = (answer["warnings"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty() + fixed
        val ready = OrbitNet.Mode.Ready(port, port + 1, settings.users)
        if (!probe(ready)) {
            fail(OrbitModuleText.get(R.string.orbit_proxy_msg_probe_failed), endProcess = true)
            rollBack()
            return
        }
        if (tookNew) settings.sourceTaken()
        failures = 0
        startValidated = true
        // The Wi-Fi exception changed while it started: the network stays closed for the start queued after.
        if (!openIf(epoch, ready)) return
        _status.value = Status(State.READY, null, warnings, since = android.os.SystemClock.elapsedRealtime())
        AppLogger.i(TAG, "Proxy ready on $port")
    }

    /** What a start is given, as a string that changes whenever any of it does. */
    private fun inputs(settings: OrbitProxySettings): String {
        val home = OrbitProxyEngine.home(context)
        val source = java.io.File(home, OrbitProxySettings.SOURCE)
        val next = java.io.File(home, OrbitProxyEngine.NEXT)
        val module = runCatching { NativeModuleStore.get(context).installed(NativeModuleTrust.PROXY) }.getOrNull()
        return listOf(
            source.lastModified(), source.length(), next.lastModified(), next.length(),
            module?.manifest?.versionCode, module?.enabled,
            settings.planReadable, effectivePlan(settings), settings.selectionReadable, settings.selection, settings.selectionPending,
            OrbitProxyLibrary.current()?.extras,
            OrbitNet.urlConnectionsUnpinned,
        ).joinToString("|")
    }

    /** The profile leaves no way out but direct ones the user did not pick. */
    private class Unsafe(message: String) : Exception(message)

    private class PickGroup(val name: String, val selectable: Boolean, var now: String?, val members: List<String>)

    /**
     * The groups of the running core as one reading of `proxy.groups`, with what it takes to keep
     * them from going direct where the user did not choose it. [saved] are the user's picks.
     */
    private class Picks(private val proxy: IOrbitProxy, val saved: Map<String, String>) {
        val groups: List<PickGroup>
        val byName: Map<String, PickGroup>
        /** Each node's type as Concord tells it ("Direct", "Reject", "Vless"...): any name may be a direct one. */
        val kinds: Map<String, String>
        /** The picks made here, for the user to be told. */
        val made = ArrayList<String>()

        init {
            val answer = ask("proxy.groups", null) as? JsonObject
            groups = (answer?.get("groups") as? JsonArray).orEmpty()
                .filterIsInstance<JsonObject>().mapNotNull { group ->
                    val type = group["type"]?.text().orEmpty()
                    PickGroup(
                        name = group["name"]?.text() ?: return@mapNotNull null,
                        selectable = type.equals("Selector", ignoreCase = true) || type.equals("select", ignoreCase = true),
                        now = group["now"]?.text(),
                        members = (group["all"] as? JsonArray).orEmpty().mapNotNull { it.text() },
                    )
                }
            byName = groups.associateBy { it.name }
            kinds = (answer?.get("nodes") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { node ->
                (node["name"]?.text() ?: return@mapNotNull null) to node["type"]?.text().orEmpty()
            }.toMap()
        }

        private fun ask(method: String, params: JsonElement?): JsonElement {
            val answer = Json.parseToJsonElement(proxy.call(method, params?.toString(), 15_000)).jsonObject
            if (answer["ok"]?.bool() != true) throw IllegalStateException(answer["error"]?.text() ?: OrbitModuleText.get(R.string.orbit_proxy_msg_failed))
            return answer["result"] ?: JsonObject(emptyMap())
        }

        /** A way out that is not a proxy: Concord's own DIRECT, or a node of a direct kind by any name. */
        fun direct(member: String): Boolean =
            kinds[member]?.let { it in DIRECT_KINDS } ?: (member.uppercase() in BUILTIN_TARGETS && member.uppercase() !in REFUSING)

        /**
         * The user picked going direct in [group]: Concord's own DIRECT, which no profile can
         * redefine. A pick is remembered by name only, and a node of that name may since have
         * become a direct one; so another direct node never counts as chosen.
         */
        fun userDirect(group: PickGroup, now: String): Boolean =
            now == "DIRECT" && saved[group.name] == now

        fun refusing(member: String): Boolean =
            kinds[member]?.let { it in REFUSING_KINDS } ?: (member.uppercase() in REFUSING)

        /**
         * Whether sending to [member] never goes direct unless the user picked DIRECT on the way:
         * a node, a refusal, a picking group whose pick is safe, or a group that picks by itself
         * (url-test, fallback, load-balance) whose every member is, since it may take any of them.
         */
        fun safe(member: String, depth: Int = 0): Boolean {
            if (depth > 10) return false
            val group = byName[member]
            if (group == null) {
                if (refusing(member)) return true
                // A name Concord does not list as a node or group is refused by it.
                return !direct(member)
            }
            if (!group.selectable) return group.members.all { safe(it, depth + 1) }
            val now = group.now ?: return false
            // The user picked this direct way here: theirs to choose.
            if (byName[now] == null && direct(now)) return userDirect(group, now)
            return safe(now, depth + 1)
        }

        /** A member that is a real, safe way out: a proxy node, or a group that safely ends at one. */
        fun usable(group: PickGroup): String? = group.members.firstOrNull { member ->
            if (byName[member] != null) safe(member) else kinds[member]?.let { it !in DIRECT_KINDS && it !in REFUSING_KINDS } == true
        }

        fun select(group: PickGroup, member: String) {
            ask("proxy.select", kotlinx.serialization.json.buildJsonObject {
                put("group", JsonPrimitive(group.name)); put("proxy", JsonPrimitive(member))
            })
            group.now = member
        }

        /** The group refuses (REJECT); false when it has no such member. */
        fun refuse(group: PickGroup): Boolean {
            if (group.now?.let { byName[it] == null && refusing(it) } == true) return true
            val reject = group.members.firstOrNull { byName[it] == null && refusing(it) } ?: return false
            select(group, reject)
            return true
        }

        /**
         * Makes [member] safe by picking in the picking groups on its way (for now, not
         * remembered): a pick the user made is kept when what is under it can be made safe, else
         * the group takes its first safe member, else refuses. False when that cannot be done.
         */
        fun secure(member: String, depth: Int = 0): Boolean {
            if (safe(member)) return true
            val group = byName[member] ?: return false
            if (!group.selectable || depth > 10) return false
            val now = group.now ?: return false
            if (saved[group.name] != null && byName[now] != null && secure(now, depth + 1)) return true
            val instead = usable(group)
            if (instead != null) {
                select(group, instead)
                made += instead
                return true
            }
            return refuse(group)
        }
    }

    /**
     * Makes sure no group goes direct unless the user chose it, before the network opens and at
     * every health check:
     * - A node picked in a group that the subscription no longer has: Concord would take the
     *   group's first entry, which may be DIRECT. Its first safe node is picked and remembered;
     *   with none, the group refuses (REJECT) until the user picks again.
     * - Global mode: GLOBAL, through the picks on its way, must be [Picks.safe]; else picks are
     *   made so it is ([Picks.secure]). Rule mode: the same for the group Orbit's own last rule
     *   sends unmatched traffic to ([fallbackGroup]); the subscription's own rules are its choice.
     * Returns what to tell the user; throws when it cannot be made safe, so the network stays closed.
     */
    private fun guardPicks(proxy: IOrbitProxy, settings: OrbitProxySettings): List<String> {
        val saved = settings.selection
        val guarded = guardedGroup(settings)
        if (saved.isEmpty() && guarded == null) return emptyList()
        val picks = Picks(proxy, saved)
        val next = saved.toMutableMap()
        val warnings = ArrayList<String>()
        picks.groups.filter { it.selectable }.forEach { group ->
            val wanted = saved[group.name] ?: return@forEach
            // Still there, and still what was picked: a proxy, or DIRECT itself.
            if (wanted in group.members && (wanted == "DIRECT" || picks.byName[wanted] != null || !picks.direct(wanted))) return@forEach
            val instead = picks.usable(group)
            if (instead != null) {
                picks.select(group, instead)
                next[group.name] = instead
                warnings += OrbitModuleText.get(R.string.orbit_proxy_msg_pick_replaced, group.name, wanted, instead)
            } else {
                // Remembered as it was: the group refuses until the user picks or the node comes back.
                val why = OrbitModuleText.get(R.string.orbit_proxy_msg_pick_gone, group.name, wanted)
                if (group.now?.let(picks::refusing) != true) warnings += why
                if (!picks.refuse(group)) throw Unsafe(why)
            }
        }
        if (next != saved && !settings.saveSelection(next)) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_save_failed))
        if (guarded != null) {
            if (picks.byName[guarded] == null || !picks.secure(guarded)) throw Unsafe(OrbitModuleText.get(R.string.orbit_proxy_msg_global_no_node))
            picks.made.forEach { warnings += OrbitModuleText.get(R.string.orbit_proxy_msg_global_direct, it) }
        }
        return warnings
    }

    /** The group everything goes to that the user did not route themselves: GLOBAL, or Orbit's fallback. */
    private fun guardedGroup(settings: OrbitProxySettings): String? = when (effectivePlan(settings).mode) {
        "global" -> "GLOBAL"
        "direct" -> null
        else -> fallbackGroup
    }

    /**
     * Before [node] is picked in [group]: what GLOBAL (global mode) or Orbit's fallback (rule
     * mode) would then reach is made safe under [node] (its own picks, not the user's), or the
     * pick is refused.
     */
    private fun checkPick(proxy: IOrbitProxy, settings: OrbitProxySettings, group: String, node: String): Result<Unit> = runCatching {
        val picks = Picks(proxy, settings.selection + (group to node))
        // Going direct is picked as DIRECT itself: a direct node of another name would not count
        // as the user's choice later and be taken back.
        if (node != "DIRECT" && picks.byName[node] == null && picks.direct(node)) {
            throw Unsafe(OrbitModuleText.get(R.string.orbit_proxy_msg_pick_unsafe, node))
        }
        val guarded = guardedGroup(settings) ?: return@runCatching
        picks.byName[group]?.now = node
        if (picks.safe(guarded)) return@runCatching
        if (!picks.secure(node) || !picks.safe(guarded)) throw Unsafe(OrbitModuleText.get(R.string.orbit_proxy_msg_pick_unsafe, node))
    }

    private val BUILTIN_TARGETS = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE")
    private val REFUSING = setOf("REJECT", "REJECT-DROP")
    private val DIRECT_KINDS = setOf("Direct", "Pass", "PassRule", "Compatible", "Dns", "Rematch")
    private val REFUSING_KINDS = setOf("Reject", "RejectDrop")

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

    private fun startWith(proxy: IOrbitProxy, settings: OrbitProxySettings, port: Int): JsonObject? {
        val pending = java.io.File(OrbitProxyEngine.home(context), OrbitProxyEngine.NEXT).isFile
        val start = OrbitProxyStart(
            source = OrbitProxySettings.SOURCE,
            plan = effectivePlan(settings),
            port = port,
            webPort = port + 1,
            probePort = port + 2,
            users = settings.users,
            selection = settings.selection,
            generation = generation,
            // The build's own version: the browser engine rewrites the cached PackageInfo.versionName.
            appVersion = com.ai.assistance.operit.BuildConfig.VERSION_NAME,
            extras = runCatching { OrbitProxyLibrary.current()?.extras }.getOrNull() ?: OrbitProfileExtras(),
            keptExtras = if (!pending) null else runCatching {
                settings.previousProfileId?.takeIf { it.isNotEmpty() }?.let { OrbitProxyLibrary.get(it)?.extras }
            }.getOrNull() ?: OrbitProfileExtras(),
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
        // A script's own error text may hold anything it read: only that the script failed is logged.
        val scriptFailed = OrbitModuleText.get(R.string.orbit_proxy_msg_script_failed, "").trim()
        AppLogger.w(TAG, "Proxy not ready: " + if (scriptFailed.isNotEmpty() && scriptFailed in reason) scriptFailed else OrbitProxyEngine.maskSecrets(reason).take(300))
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
        val settings = OrbitProxySettings.get(context)
        if (!settings.enabled) return
        // A start in progress is not checked: it opens the network itself once it passes.
        if (_status.value.state == State.STARTING) return
        // Closed on purpose while a restore runs: it starts the proxy itself when done.
        if (restartsHeld) return
        // Failed for a reason a new try cannot fix: not again until what it is given changes.
        stuck?.let { (given, at) ->
            if (given == inputs(settings) && android.os.SystemClock.elapsedRealtime() - at < STUCK_RETRY_MS) return
        }
        val checked = generation
        val healthy = lock.withLock {
            val ready = OrbitNet.mode as? OrbitNet.Mode.Ready ?: return@withLock false
            val proxy = service ?: return@withLock false
            val status = runCatching { Json.parseToJsonElement(proxy.status()).jsonObject }.getOrNull()
            val running = status?.get("running")?.bool() == true &&
                (status["port"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() == ready.port &&
                probe(ready)
            // No group goes direct that the user did not pick, whatever changed while it ran.
            running && runCatching { guardPicks(proxy, settings) }
                .onSuccess { news -> if (news.isNotEmpty()) _status.value = _status.value.copy(warnings = (_status.value.warnings + news).distinct()) }
                .onFailure { AppLogger.w(TAG, "Picks not safe: ${it.message}") }
                .isSuccess
        }
        if (healthy) return
        val stopped = lock.withLock {
            // A start since this check began (new settings, after a crash) runs another process,
            // checked on its own: this check is not about it.
            if (generation != checked || _status.value.state == State.STARTING || !settings.enabled) return@withLock false
            failures++
            AppLogger.w(TAG, "Proxy check failed ($failures)")
            OrbitNet.setMode(OrbitNet.Mode.Blocked(OrbitModuleText.get(R.string.orbit_proxy_msg_recovering)))
            // A core that failed its check is ended at once, with every connection it still holds
            // (the terminal's too); the next start makes a new process.
            stopProcess()
            // The page says so at once, and no other check stops anything while this one waits.
            _status.value = _status.value.copy(state = State.STARTING, message = null)
            true
        }
        if (!stopped) return
        delay(minOf(30_000L, 1_000L shl minOf(failures, 5)))
        lock.withLock { if (generation == checked) startLocked() }
    }

    /**
     * The proxy asks for a login at its door, refuses the probe at the probe's own door (before
     * any mode or rule, so without reaching out, in every mode), and the browsers' door takes
     * connections.
     */
    private fun probe(ready: OrbitNet.Mode.Ready): Boolean = runCatching {
        val login = Base64.getEncoder().encodeToString(
            "${OrbitProxyProfile.PROBE_USER}:${ready.users[OrbitProxyProfile.PROBE_USER]}".toByteArray()
        )
        fun ask(port: Int, auth: String?): Int? = Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
            socket.soTimeout = 5_000
            socket.getOutputStream().write(
                ("GET http://orbit-probe.invalid/ HTTP/1.1\r\nHost: orbit-probe.invalid\r\n" +
                    (auth?.let { "Proxy-Authorization: Basic $it\r\n" } ?: "") + "Connection: close\r\n\r\n").toByteArray()
            )
            val line = socket.getInputStream().bufferedReader().readLine().orEmpty()
            if (line.startsWith("HTTP/1.")) line.split(' ').getOrNull(1)?.toIntOrNull() else null
        }
        // Without a password the proxy must ask for one; the probe's door must refuse it.
        val anonymous = ask(ready.port, null)
        val refused = ask(ready.port + 2, login)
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
                    scope.launch { checkWifi() }
                    // The first call is the network already there; only a change matters.
                    if (OrbitNet.mode is OrbitNet.Mode.Ready) scope.launch {
                        // Connections of the network before are gone; the core is told and checked.
                        call("network.update", JsonObject(mapOf("interfaceChanged" to JsonPrimitive(true))), 10_000)
                        check()
                    }
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: android.net.NetworkCapabilities) {
                    // A Wi-Fi's name may be known only once it is fully up; any other network ends the exception.
                    scope.launch { checkWifi() }
                }

                override fun onLost(network: Network) {
                    scope.launch { checkWifi() }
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
