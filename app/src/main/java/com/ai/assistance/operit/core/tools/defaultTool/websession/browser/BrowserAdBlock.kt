package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.Request

/**
 * The rules ad blocking works with: EasyList with its Chinese part, kept on the phone and asked for
 * again after a week. The app fetches them itself, so the request follows Orbit's proxy.
 */
internal object BrowserAdBlock {
    enum class State { IDLE, LOADING, READY, FAILED }

    private const val TAG = "BrowserAdBlock"
    private const val FILE = "browser_adblock/rules.txt"
    private const val WEEK_MS = 7L * 24 * 3600 * 1000
    private const val MAX_BYTES = 20L * 1024 * 1024
    private val SOURCES = listOf(
        "https://easylist-downloads.adblockplus.org/easylistchina+easylist.txt",
        "https://easylist.to/easylist/easylist.txt",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state
    private var job: Job? = null
    /** When the last fetch failed; tabs opened soon after do not ask again. */
    @Volatile private var failedAt = 0L
    private const val RETRY_MS = 10L * 60 * 1000

    /**
     * Gives the engine the rules, fetching them first when needed. Does nothing once they are in.
     * [retry]: the user asks, so a fetch that just failed is tried again at once.
     */
    fun ensure(context: Context, retry: Boolean = false) = synchronized(this) {
        if (_state.value == State.READY || job?.isActive == true) return@synchronized
        if (!retry && _state.value == State.FAILED && android.os.SystemClock.elapsedRealtime() - failedAt < RETRY_MS) return@synchronized
        val engine = BrowserEngines.current ?: return@synchronized
        val file = File(context.applicationContext.filesDir, FILE)
        _state.value = State.LOADING
        job = scope.launch {
            val kept = file.isFile && load(engine, file)
            if (kept) _state.value = State.READY
            if (kept && System.currentTimeMillis() - file.lastModified() in 0 until WEEK_MS) return@launch
            val fresh = fetch(file) && load(engine, file)
            if (!kept && !fresh) failedAt = android.os.SystemClock.elapsedRealtime()
            _state.value = if (kept || fresh) State.READY else State.FAILED
        }
    }

    private fun load(engine: BrowserEngine, file: File): Boolean =
        runCatching { engine.loadAdBlockRules(file) }
            .onFailure { AppLogger.w(TAG, "The rules could not be loaded: ${it.message}") }
            .getOrDefault(0) > 0

    private fun fetch(file: File): Boolean {
        val client = OrbitNet.builder(OrbitNet.Feature.DOWNLOAD)
            .connectTimeout(15, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
        for (source in SOURCES) {
            val part = File(file.path + ".part")
            try {
                client.newCall(Request.Builder().url(source).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("empty answer")
                    part.parentFile?.mkdirs()
                    part.outputStream().use { out ->
                        val input = body.byteStream()
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_BYTES) throw IOException("the list is too long")
                            out.write(buffer, 0, count)
                        }
                    }
                }
                // A sign-in or error page answered with 200 is no list.
                if (part.bufferedReader().use { it.readLine() }?.startsWith("[Adblock") != true) {
                    throw IOException("not a rule list")
                }
                if (part.renameTo(file)) return true
                throw IOException("could not be saved")
            } catch (e: Exception) {
                AppLogger.w(TAG, "Rules from ${siteForLog(source)} failed: ${e.message}")
                part.delete()
            }
        }
        return false
    }
}
