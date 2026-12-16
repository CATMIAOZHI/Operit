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
        // Every shell the terminal starts gets the proxy's open door; while the proxy is not
        // ready, a closed one, so programs that follow it fail instead of going direct.
        com.ai.assistance.operit.terminal.TerminalManager.setExtraEnvironmentProvider(::terminalEnvironment)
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

    /** The proxy variables of a shell started now (on a background thread, as it starts). */
    private fun terminalEnvironment(): Map<String, String> {
        val port = (OrbitNet.mode as? OrbitNet.Mode.Ready)?.webPort ?: OrbitNet.CLOSED_PORT
        val url = "http://127.0.0.1:$port"
        val local = "localhost,127.0.0.1,::1"
        // ssh reads no proxy variable: its own files send it through this one. Written before the
        // shell starts; if they cannot be, the shell does not start.
        writeSshProxySetup()
        return listOf("http_proxy", "https_proxy", "all_proxy", "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY")
            .associateWith { url } + mapOf("no_proxy" to local, "NO_PROXY" to local, SSH_PROXY_VARIABLE to "127.0.0.1:$port")
    }

    private const val SSH_PROXY_VARIABLE = "ORBIT_SSH_PROXY"
    /** This device itself: reached directly by SSH, as the shells' no_proxy says. */
    private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "::1")
    private const val UBUNTU = "usr/var/lib/proot-distro/installed-rootfs/ubuntu"
    /** Orbit's own folder in Ubuntu: nothing of the user's is in it or replaced by it. */
    private const val SSH_DIR = "usr/local/lib/orbit-proxy"

    /**
     * The files that send ssh through the proxy in Ubuntu; they exist only while the proxy is on.
     * - The helper connects only through the proxy: [SSH_PROXY_VARIABLE] of the shell, or this
     *   proxy's port when something cleared it; never directly.
     * - Orbit's ssh, scp and sftp, first on PATH in login shells, put the helper first on the
     *   command line, above any ssh setting of the user's.
     * - ssh's system setting sends a real ssh started any other way through the helper too.
     * If the helper cannot run, ssh fails; it never falls back to a direct connection.
     */
    private fun sshProxyFiles(webPort: Int): List<Triple<String, String, Boolean>> {
        // Each goes into the scripts in single quotes.
        fun quoted(id: Int, vararg args: Any) = OrbitModuleText.get(id, *args).replace("'", "'\\''")
        val unavailable = quoted(R.string.orbit_proxy_msg_ssh_unavailable)
        val refused = quoted(R.string.orbit_proxy_msg_ssh_refused)
        val helperPath = "/$SSH_DIR/orbit-ssh-proxy"
        val helper = """
            |#!/bin/bash
            |# Written by Orbit while Orbit Proxy is on; removed when it is turned off.
            |# Connects ssh to host $1, port $2 through Orbit Proxy only.
            |# This device itself (localhost) is reached directly, as with no_proxy; nothing else is.
            |host="${'$'}1"; port="${'$'}2"
            |case "${'$'}host" in *:*) target="[${'$'}host]:${'$'}port" ;; *) target="${'$'}host:${'$'}port" ;; esac
            |case "${'$'}host" in
            |  localhost|127.0.0.1|::1) exec 3<>"/dev/tcp/${'$'}host/${'$'}port" || exit 1 ;;
            |  *)
            |    proxy="${'$'}{$SSH_PROXY_VARIABLE:-127.0.0.1:$webPort}"
            |    # Braces: only this one error is silenced, not all after it.
            |    { exec 3<>"/dev/tcp/${'$'}{proxy%:*}/${'$'}{proxy##*:}"; } 2>/dev/null || { echo '$unavailable' >&2; exit 1; }
            |    printf 'CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n' "${'$'}target" "${'$'}target" >&3
            |    IFS= read -r status <&3
            |    case "${'$'}status" in
            |      "HTTP/1."?" 200"*) ;;
            |      *) echo '$refused' "${'$'}{status%${'$'}'\r'}" >&2; exit 1 ;;
            |    esac
            |    while IFS= read -r line <&3; do [ -z "${'$'}{line%${'$'}'\r'}" ] && break; done ;;
            |esac
            |# A job in the background reads nothing unless given ssh's input by another handle.
            |exec 4<&0
            |cat <&4 >&3 &
            |exec cat <&3 4<&-
            |""".trimMargin()
        val config = """
            |# Written by Orbit while Orbit Proxy is on; removed when it is turned off.
            |Host *
            |    ProxyCommand $helperPath %h %p
            |""".trimMargin()
        val path = """
            |# Written by Orbit while Orbit Proxy is on; removed when it is turned off.
            |case ":${'$'}PATH:" in
            |  *":/$SSH_DIR/bin:"*) ;;
            |  *) PATH="/$SSH_DIR/bin:${'$'}PATH"; export PATH ;;
            |esac
            |""".trimMargin()
        fun front(tool: String) = """
            |#!/bin/bash
            |# Written by Orbit while Orbit Proxy is on; removed when it is turned off.
            |real=/usr/bin/$tool
            |[ -x "${'$'}real" ] || { echo '${quoted(R.string.orbit_proxy_msg_ssh_no_client, tool)}' >&2; exit 127; }
            |exec "${'$'}real" -o "ProxyCommand=$helperPath %h %p" "${'$'}@"
            |""".trimMargin()
        return listOf(
            Triple("$SSH_DIR/orbit-ssh-proxy", helper, true),
            Triple("etc/ssh/ssh_config.d/orbit-proxy.conf", config, false),
            Triple("etc/profile.d/orbit-proxy.sh", path, false),
        ) + listOf("ssh", "scp", "sftp").map { Triple("$SSH_DIR/bin/$it", front(it), true) }
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Writes [sshProxyFiles] into Ubuntu before a shell starts; a failure keeps the shell from
     * starting. What is written is recorded first, so turning the proxy off removes exactly that.
     * A file at one of these places that Orbit did not write is the user's and is left alone.
     */
    /** One at a time: a local and an SSH terminal may start together. */
    private val sshFilesLock = Any()

    private fun writeSshProxySetup() = synchronized(sshFilesLock) {
        val rootfs = java.io.File(context.filesDir, UBUNTU)
        // No Ubuntu yet means no ssh yet either; the next shell after it is set up writes these.
        if (!java.io.File(rootfs, "etc").isDirectory) return@synchronized
        val failed = OrbitModuleText.get(R.string.orbit_proxy_msg_ssh_write_failed)
        try {
            writeSshFiles(rootfs, failed)
        } catch (e: java.io.IOException) {
            // The reason, in the log; the user is told in words of the app's language.
            AppLogger.w(TAG, "SSH proxy files not written: ${e.message}")
            throw IllegalStateException(failed, e)
        }
    }

    private fun isLink(file: java.io.File) = java.nio.file.Files.isSymbolicLink(file.toPath())

    private fun writeSshFiles(rootfs: java.io.File, failed: String) {
        val settings = OrbitProxySettings.get(context)
        val files = sshProxyFiles(settings.port + 1)
        val recorded = settings.sshFiles
        val pending = files.filter { (path, text, executable) ->
            val file = java.io.File(rootfs, path)
            // A link is never Orbit's (it writes none), whatever it points to.
            isLink(file) || !(file.isFile && file.readText() == text && (!executable || file.canExecute()))
        }
        if (pending.isEmpty()) return
        pending.forEach { (path, _, _) ->
            val file = java.io.File(rootfs, path)
            if (isLink(file) || file.exists()) {
                val ours = !isLink(file) && file.isFile && sha256(file.readBytes()) in recorded[path].orEmpty()
                check(ours) { OrbitModuleText.get(R.string.orbit_proxy_msg_ssh_file_conflict, "/$path") }
            }
        }
        val record = recorded.toMutableMap()
        pending.forEach { (path, text, _) ->
            val hash = sha256(text.toByteArray())
            if (hash !in record[path].orEmpty()) record[path] = record[path].orEmpty() + hash
        }
        // Recorded before written: whatever of it reaches the disk can be removed again.
        if (record != recorded) check(settings.saveSshFiles(record)) { failed }
        pending.forEach { (path, text, executable) ->
            val file = java.io.File(rootfs, path)
            val dir = file.parentFile!!
            check(dir.isDirectory || dir.mkdirs()) { failed }
            // A new file of its own (created only if no file has the name), then put in place.
            val tmp = java.io.File.createTempFile(".${file.name}.", ".orbit.tmp", dir)
            try {
                tmp.writeText(text)
                if (executable) check(tmp.setExecutable(true, false)) { failed }
                check(tmp.renameTo(file)) { failed }
            } finally {
                tmp.delete()
            }
        }
    }

    /**
     * With the proxy off: removes the SSH files Orbit wrote, those still exactly as written, so
     * ssh is again as it was. Runs before the next shell starts; nothing at all when none were.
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
        _status.value = Status(State.READY, null, warnings)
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
