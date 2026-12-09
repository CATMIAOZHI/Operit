package com.ai.assistance.operit.services

import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.View
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import com.ai.assistance.operit.core.application.ForegroundServiceCompat
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.AIForegroundService
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.api.speech.SpeechServiceFactory
import com.ai.assistance.operit.api.voice.VoiceServiceFactory
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.WakeWordPreferences
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.data.model.SerializableColorScheme
import com.ai.assistance.operit.data.model.SerializableTypography
import com.ai.assistance.operit.data.model.toComposeColorScheme
import com.ai.assistance.operit.data.model.toComposeTypography
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.pet.FloatingPetEntry
import com.ai.assistance.operit.services.floating.FloatingWindowCallback
import com.ai.assistance.operit.services.floating.FloatingWindowManager
import com.ai.assistance.operit.services.floating.FloatingWindowState
import com.ai.assistance.operit.services.floating.StatusIndicatorStyle
import com.ai.assistance.operit.ui.floating.isReadOnlyTranscript
import com.ai.assistance.operit.ui.floating.FloatingComposerTarget
import com.ai.assistance.operit.ui.floating.FloatingSendResult
import com.ai.assistance.operit.ui.floating.FloatContext
import com.ai.assistance.operit.services.floating.FloatingOrbit
import com.ai.assistance.operit.ui.floating.FloatingMode
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.FileUtils
import com.ai.assistance.operit.util.WaifuMessageProcessor
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.system.exitProcess

class FloatingChatService : Service(), FloatingWindowCallback {
    private val TAG = "FloatingChatService"
    private val binder = LocalBinder()

    private val NOTIFICATION_ID = 1001

    private val PREF_KEY_STATUS_INDICATOR_STYLE = "status_indicator_style"
    private val PREF_KEY_COLOR_SCHEME = "floating_color_scheme_json"
    private val PREF_KEY_TYPOGRAPHY = "floating_typography_json"

    lateinit var windowState: FloatingWindowState
    private lateinit var windowManager: FloatingWindowManager
    private lateinit var prefs: SharedPreferences
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var lifecycleOwner: ServiceLifecycleOwner
    private val chatMessages = mutableStateOf<List<ChatMessage>>(emptyList())
    private val attachments = mutableStateOf<List<AttachmentInfo>>(emptyList())
    private val inputProcessingState = mutableStateOf<InputProcessingState>(InputProcessingState.Idle)

    // 聊天服务核心 - 整合所有业务逻辑
    private var selectedCore by mutableStateOf<ChatServiceCore?>(null)
    private val boundCore: ChatServiceCore get() = checkNotNull(selectedCore)
    /** True while this window shares the app's runtime only because it shows Orbit's chat. */
    private var boundForOrbit = false
    /** Choosing Orbit's chat for a window opened without one; a later explicit chat cancels it. */
    private var orbitRouting: kotlinx.coroutines.Job? = null
    private var pendingWindowRoute by mutableStateOf<Any?>(null)
    internal var routeGeneration by androidx.compose.runtime.mutableLongStateOf(0L)
        private set
    var currentChatSlot: ChatRuntimeSlot = ChatRuntimeSlot.FLOATING
        private set
    private var coreObservation: kotlinx.coroutines.Job? = null

    private var isServiceReady = false
    private val defaultExceptionHandler = Thread.getDefaultUncaughtExceptionHandler()
    private val customExceptionHandler =
            Thread.UncaughtExceptionHandler { thread, throwable ->
                handleServiceCrash(thread, throwable)
            }

    private val colorScheme = mutableStateOf<ColorScheme?>(null)
    private val typography = mutableStateOf<Typography?>(null)
    private val gson = Gson()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var hasHandledStartCommand = false

    companion object {
        private val routeIds = java.util.concurrent.atomic.AtomicLong()
        private const val ACTION_CLOSE = "com.ai.assistance.operit.action.CLOSE_FLOATING_CHAT"
        private const val ACTION_RESTORE = "com.ai.assistance.operit.action.RESTORE_FLOATING_CHAT"
        private const val BRING_INTO_VIEW_UNPLACED_MESSAGE =
            "Expected BringIntoViewRequester to not be used before parents are placed."
        @Volatile
        private var instance: FloatingChatService? = null

        const val ACTION_FLOATING_CHAT_SERVICE_STARTED = "com.ai.assistance.operit.action.FLOATING_CHAT_SERVICE_STARTED"
        const val ACTION_FLOATING_CHAT_SERVICE_STOPPED = "com.ai.assistance.operit.action.FLOATING_CHAT_SERVICE_STOPPED"
        const val ACTION_FLOATING_CHAT_WINDOW_SHOWN = "com.ai.assistance.operit.action.FLOATING_CHAT_WINDOW_SHOWN"
        const val ACTION_FLOATING_CHAT_WINDOW_SHOW_FAILED = "com.ai.assistance.operit.action.FLOATING_CHAT_WINDOW_SHOW_FAILED"

        const val EXTRA_AUTO_ENTER_VOICE_CHAT = "AUTO_ENTER_VOICE_CHAT"
        const val EXTRA_WAKE_LAUNCHED = "WAKE_LAUNCHED"
        const val EXTRA_AUTO_EXIT_AFTER_MS = "AUTO_EXIT_AFTER_MS"
        const val EXTRA_CHAT_SLOT = "PET_CHAT_SLOT"
        const val EXTRA_CHAT_ID = "PET_CHAT_ID"
        const val EXTRA_KEEP_IF_EXISTS = "KEEP_IF_EXISTS"
        /** Set by the app's own floating buttons: the window starts from the chat on screen. */
        const val EXTRA_OPENED_FROM_APP = "OPENED_FROM_APP"

        fun getInstance(): FloatingChatService? = instance
    }

    private val autoEnterVoiceChat = mutableStateOf(false)
    private val wakeLaunched = mutableStateOf(false)

    private val autoExitHandler = Handler(Looper.getMainLooper())
    private var autoExitRunnable: Runnable? = null

    private val wakePrefs by lazy { WakeWordPreferences(applicationContext) }

    fun hasPendingVoiceChat(): Boolean = autoEnterVoiceChat.value

    fun consumeAutoEnterVoiceChat(): Boolean {
        val value = autoEnterVoiceChat.value
        if (value) {
            autoEnterVoiceChat.value = false
        }
        return value
    }

    fun isWakeLaunched(): Boolean = wakeLaunched.value

    private fun scheduleAutoExit(timeoutMs: Long?) {
        val previous = autoExitRunnable
        if (previous != null) {
            autoExitHandler.removeCallbacks(previous)
        }
        autoExitRunnable = null

        val effectiveTimeout = timeoutMs?.takeIf { it > 0 }
        if (effectiveTimeout != null) {
            val r = Runnable {
                AppLogger.d(TAG, "Auto exit triggered after ${effectiveTimeout}ms")
                onClose()
            }
            autoExitRunnable = r
            autoExitHandler.postDelayed(r, effectiveTimeout)
        }
    }

    inner class LocalBinder : Binder() {
        private val closeCallbacks = mutableListOf<() -> Unit>()

        fun getService(): FloatingChatService = this@FloatingChatService
        fun getChatCore(): ChatServiceCore = boundCore

        fun setCloseCallback(callback: () -> Unit) {
            closeCallbacks.add(callback)
        }

        fun notifyClose() {
            closeCallbacks.toList().forEach { it.invoke() }
        }

        fun clearCallbacks() {
            closeCallbacks.clear()
        }
    }

    override fun onBind(intent: Intent): IBinder? = if (isServiceReady) binder else null

    private fun handleServiceCrash(thread: Thread, throwable: Throwable) {
        if (isRecoverableRelocationFailure(throwable)) {
            // Compose failed a bring-into-view relocation that raced with a layout change of the
            // floating window. It is raised from inside a coroutine body, so kotlinx routes it to
            // this handler directly (CoroutineExceptionHandlerImplKt) instead of unwinding the
            // main Looper: returning here keeps the process and its UI thread alive, at the cost
            // of one skipped scroll-into-view. It must not reach defaultExceptionHandler, which
            // shows the crash report, exits the process and feeds the service-disable fuse.
            AppLogger.e(TAG, "Ignoring recoverable Compose relocation failure", throwable)
            return
        }
        try {
            AppLogger.e(TAG, "Service crashed: ${throwable.message}", throwable)
            val currentTime = System.currentTimeMillis()
            val lastCrashTime = prefs.getLong("last_crash_time", 0L)
            val previousCount = if (currentTime - lastCrashTime in 0..60000) prefs.getInt("crash_count", 0) else 0
            val crashCount = previousCount + 1
            // The default handler will terminate this process; persist the fuse synchronously.
            if (!prefs.edit()
                    .putInt("crash_count", crashCount)
                    .putLong("last_crash_time", currentTime)
                    .putBoolean("service_disabled_due_to_crashes", crashCount > 3)
                    .commit()) {
                AppLogger.e(TAG, "Failed to persist floating service crash state")
            }

            if (crashCount > 3) {
                AppLogger.e(TAG, "Too many crashes in short time, stopping service")
                stopSelf()
                return
            }

            saveState()
            restartCurrentWindow()
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error handling crash", e)
        } finally {
            defaultExceptionHandler?.uncaughtException(thread, throwable)
        }
    }

    /**
     * The floating window hides and resizes itself while Compose still has queued focus/scroll
     * work; a bring-into-view that lands on a not-yet-placed scroll container throws
     * [IllegalStateException]. It is a UI-only race, so it is logged instead of crashing.
     */
    private fun isRecoverableRelocationFailure(throwable: Throwable): Boolean {
        if (throwable !is IllegalStateException) return false
        return throwable.message?.contains(BRING_INTO_VIEW_UNPLACED_MESSAGE) == true
    }

    override fun onCreate() {
        super.onCreate()
        // Global migration gate: if a migration is pending or was interrupted, do NOT initialize
        // the application. Stop the service and exit the process so the next cold start routes
        // through MainActivity, which drives the migration or recovery surface.
        val initResult = (application as OperitApplication).initializeMainApplication()
        when (initResult) {
            OperitApplication.MainApplicationInitResult.Initialized -> { /* proceed */ }
            OperitApplication.MainApplicationInitResult.MigrationInProgress -> {
                // This process may own the migration. Killing it when Android restores this
                // sticky service would terminate the migration mid-run.
                AppLogger.w(TAG, "Migration in progress, stopping service without killing process")
                stopSelf()
                return
            }
            OperitApplication.MainApplicationInitResult.MigrationNeedsRecovery -> {
                // Data may be partially replaced or corrupt; exit so the next cold start routes
                // through MainActivity's recovery surface.
                AppLogger.w(TAG, "Migration needs recovery, stopping service and exiting process")
                stopSelf()
                exitProcess(0)
                return
            }
            is OperitApplication.MainApplicationInitResult.CompatibilityInitializationFailed -> {
                AppLogger.e(TAG, "Legacy compatibility initialization failed; stopping service")
                stopSelf()
                return
            }
        }
        AppLogger.d(TAG, "onCreate")

        instance = this

        try {
            sendBroadcast(
                Intent(ACTION_FLOATING_CHAT_SERVICE_STARTED)
                    .setPackage(packageName)
            )
        } catch (_: Exception) {
        }

        prefs = getSharedPreferences("floating_chat_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("service_disabled_due_to_crashes", false)) {
            AppLogger.w(TAG, "Service was disabled due to frequent crashes")
            stopSelf()
            return
        }
        Thread.setDefaultUncaughtExceptionHandler(customExceptionHandler)

        try {

            bindChatCore(ChatRuntimeSlot.FLOATING)

            lifecycleOwner = ServiceLifecycleOwner()
            lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            windowState = FloatingWindowState(this)
            windowManager =
                    FloatingWindowManager(
                            this,
                            windowState,
                            lifecycleOwner,
                            lifecycleOwner,
                            lifecycleOwner,
                            this
                    )
            serviceScope.launch {
                val holder = ChatRuntimeHolder.getInstance(applicationContext)
                val activeRuns = holder.activeConversationCount
                combine(activeRuns, snapshotFlow { windowState.currentMode.value }) { active, mode ->
                    active > 0 || mode == FloatingMode.VOICE_BALL || mode == FloatingMode.FULLSCREEN
                }.collect { needsWakeLock ->
                    if (needsWakeLock) acquireWakeLock() else releaseWakeLock()
                }
            }
            val notification = com.ai.assistance.operit.core.application.CompanionNotification.fallback(this)
            com.ai.assistance.operit.core.application.CompanionNotification.startForeground(
                service = this,
                notificationId = NOTIFICATION_ID,
                notification = notification,
                types = ForegroundServiceCompat.buildTypes(dataSync = true)
            )
            isServiceReady = true

        } catch (e: Exception) {
            AppLogger.e(TAG, "Error in onCreate", e)
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock =
                        powerManager.newWakeLock(
                                PowerManager.PARTIAL_WAKE_LOCK,
                                "OperitApp:FloatingChatServiceWakeLock"
                        )
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(10 * 60 * 1000L)
                AppLogger.d(TAG, "WakeLock acquired")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error acquiring WakeLock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                AppLogger.d(TAG, "WakeLock released")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error releasing WakeLock", e)
        }
    }

    /** Observe the existing runtime; opening a window must not restart or copy an active turn. */
    private fun bindChatCore(slot: ChatRuntimeSlot) {
        val core = ChatRuntimeHolder.getInstance(applicationContext).getCore(slot)
        if (selectedCore === core) return
        routeGeneration = routeIds.incrementAndGet()
        coreObservation?.cancel()
        selectedCore = core
        currentChatSlot = slot
        inputProcessingState.value = core.inputProcessingStateByChatId.value[core.currentChatId.value] ?: InputProcessingState.Idle
        chatMessages.value = core.chatHistory.value
        attachments.value = core.attachments.value
        coreObservation = serviceScope.launch {
            launch { core.chatHistory.collect { chatMessages.value = it } }
            launch { core.attachments.collect { attachments.value = it } }
            // The pet needs the conversation this window shows, not the one it last opened.
            launch { core.currentChatId.collect { FloatingPetEntry.chatId.value = it } }
            launch {
                combine(core.currentChatId, core.inputProcessingStateByChatId) { id, states ->
                    states[id] ?: InputProcessingState.Idle
                }.collect { inputProcessingState.value = it }
            }
        }
    }

    /**
     * A window opened without a chosen chat: Orbit's chat open in the app is shared live; in Orbit
     * mode a window opened from outside goes to Orbit. Otherwise a window that only showed Orbit
     * goes back to its own runtime.
     */
    private fun routeOrbit(openedFromApp: Boolean, screenOcr: com.ai.assistance.operit.ui.floating.FloatingScreenOcrEntry? = null) {
        val request = Any()
        routeGeneration = routeIds.incrementAndGet()
        pendingWindowRoute = request
        orbitRouting?.cancel()
        val main = ChatRuntimeHolder.getInstance(applicationContext).getCore(ChatRuntimeSlot.MAIN)
        val mainChatId = main.currentChatId.value
        // Settings are usually loaded already, so this finishes before the window draws.
        orbitRouting = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val target = com.ai.assistance.operit.services.floating.FloatingOrbit.target(
                applicationContext, mainChatId, openedFromApp,
            )
            if (pendingWindowRoute !== request) return@launch
            if (target == null) {
                if (boundForOrbit) {
                    boundForOrbit = false
                    bindChatCore(ChatRuntimeSlot.FLOATING)
                }
                screenOcr?.routed(boundCore, boundCore.getChatHistoryDelegate().openingChatId.value ?: boundCore.currentChatId.value)
                return@launch
            }
            val (slot, chatId) = target
            boundForOrbit = true
            bindChatCore(slot)
            screenOcr?.routed(boundCore, chatId)
            if (boundCore.currentChatId.value != chatId) boundCore.switchChatLocal(chatId)
        }.also { job ->
            job.invokeOnCompletion {
                if (pendingWindowRoute === request) pendingWindowRoute = null
            }
        }
    }

    /** The app opened the window again while it was running: show what an opening from the app shows. */
    fun routeOpenedFromApp() = routeOrbit(openedFromApp = true)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isServiceReady) {
            sendLifecycleBroadcast(ACTION_FLOATING_CHAT_WINDOW_SHOW_FAILED)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CLOSE) {
            onClose()
            return START_NOT_STICKY
        }
        val modeName = intent?.getStringExtra("INITIAL_MODE")
        val requestedMode = FloatingMode.entries.firstOrNull { it.name == modeName }
        // Android can restart a sticky service with no intent. Only restore an allowed mode.
        val restoring = if (intent == null || intent.action == ACTION_RESTORE) windowState.currentMode.value else null
        if (!FloatingMode.canStart(requestedMode, restoring)) {
            val reason = getString(R.string.floating_chat_temporarily_disabled)
            AppLogger.w(TAG, reason)
            if (!hasHandledStartCommand) {
                sendBroadcast(Intent(ACTION_FLOATING_CHAT_WINDOW_SHOW_FAILED).setPackage(packageName)
                    .putExtra("error", reason))
                stopSelfResult(startId)
            }
            return if (hasHandledStartCommand) START_STICKY else START_NOT_STICKY
        }
        if (restoring != null && hasHandledStartCommand) return START_STICKY
        AppLogger.d(TAG, "onStartCommand")
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        try {

            val keepIfExists = intent?.getBooleanExtra(EXTRA_KEEP_IF_EXISTS, false) == true
            val isFirstStart = !hasHandledStartCommand
            val screenOcr = if ((requestedMode ?: restoring) == FloatingMode.SCREEN_OCR &&
                (isFirstStart || !keepIfExists)) {
                com.ai.assistance.operit.ui.floating.FloatingScreenOcrEntry()
                    .also { windowState.screenOcrEntry.value = it }
            } else null
            intent?.getStringExtra(EXTRA_CHAT_SLOT)?.let { name ->
                pendingWindowRoute = null
                orbitRouting?.cancel()
                orbitRouting = null
                boundForOrbit = false
                ChatRuntimeSlot.entries.firstOrNull { it.name == name }?.let(::bindChatCore)
                intent.getStringExtra(EXTRA_CHAT_ID)?.takeIf { it != boundCore.currentChatId.value }?.let {
                    boundCore.switchChatLocal(it)
                }
                if (intent.getStringExtra(EXTRA_CHAT_ID).isNullOrBlank() && boundCore.currentChatId.value == null) boundCore.createNewChat()
                screenOcr?.routed(boundCore, intent.getStringExtra(EXTRA_CHAT_ID)
                    ?: boundCore.getChatHistoryDelegate().openingChatId.value ?: boundCore.currentChatId.value)
            }

            if ((intent != null || screenOcr != null) && intent?.hasExtra(EXTRA_CHAT_SLOT) != true && !(keepIfExists && !isFirstStart)) {
                routeOrbit(openedFromApp = intent?.getBooleanExtra(EXTRA_OPENED_FROM_APP, false) == true, screenOcr = screenOcr)
            }
            if (keepIfExists && instance != null && !isFirstStart) {
                AppLogger.d(TAG, "Service already running; keep_if_exists=true, skip mode change")
            } else {
                // Handle initial mode from intent
                requestedMode?.let { mode ->
                    if (isFirstStart) {
                        if (mode == FloatingMode.SCREEN_OCR && windowState.currentMode.value != mode) {
                            windowState.previousMode = windowState.currentMode.value
                        }
                        windowState.setMode(mode)
                    } else switchToMode(mode)
                    AppLogger.d(TAG, "Set mode from intent: $mode")
                }
            }

            hasHandledStartCommand = true

            val isFullscreenMode =
                windowState.currentMode.value == FloatingMode.FULLSCREEN ||
                    windowState.currentMode.value == FloatingMode.SCREEN_OCR
            AIForegroundService.setWakeListeningSuspendedForFloatingFullscreen(
                applicationContext,
                isFullscreenMode
            )

            val autoEnterVoiceChatExtra = intent?.getBooleanExtra(EXTRA_AUTO_ENTER_VOICE_CHAT, false) == true
            if (autoEnterVoiceChatExtra) {
                autoEnterVoiceChat.value = true
            }
            val wakeLaunchedExtra = if (intent?.hasExtra(EXTRA_WAKE_LAUNCHED) == true) {
                intent.getBooleanExtra(EXTRA_WAKE_LAUNCHED, false)
            } else {
                false
            }
            if (intent?.hasExtra(EXTRA_WAKE_LAUNCHED) == true) {
                wakeLaunched.value = wakeLaunchedExtra
            }

            if (wakeLaunchedExtra) {
                val routing = orbitRouting
                serviceScope.launch {
                    routing?.join()
                    val enabled = wakePrefs.wakeCreateNewChatOnWakeEnabledFlow.first()
                    // Orbit keeps one conversation; waking it never starts a normal chat. The routing
                    // decision counts at once: the switch to Orbit's chat may still be on its way.
                    val showingOrbit = boundForOrbit || com.ai.assistance.operit.services.floating.FloatingOrbit.owner(
                        com.ai.assistance.operit.services.floating.FloatingOrbit.settings(applicationContext),
                        boundCore.currentChatId.value,
                    ) != null
                    if (enabled && !showingOrbit) {
                        val currentChatId = boundCore.currentChatId.value
                        if (currentChatId != null) {
                            var history = boundCore.chatHistory.value
                            var waitCount = 0
                            while (history.isEmpty() && waitCount < 6) {
                                kotlinx.coroutines.delay(80)
                                waitCount++
                                history = boundCore.chatHistory.value
                            }

                            val hasAnyUserMessage = history.any { it.sender == "user" }
                            if (!hasAnyUserMessage) {
                                AppLogger.d(
                                    TAG,
                                    "Skip auto createNewChat on wake: current chat has no user messages"
                                )
                                return@launch
                            }
                        }

                        val group = wakePrefs.autoNewChatGroupFlow.first().trim().ifBlank {
                            WakeWordPreferences.DEFAULT_AUTO_NEW_CHAT_GROUP
                        }
                        val activePrompt =
                            ActivePromptManager.getInstance(applicationContext).getActivePrompt()
                        val activeCard =
                            when (activePrompt) {
                                is ActivePrompt.CharacterCard ->
                                    CharacterCardManager.getInstance(applicationContext)
                                        .getCharacterCard(activePrompt.id)
                                is ActivePrompt.CharacterGroup -> null
                            }
                        val folderId =
                            ChatHistoryManager.getInstance(applicationContext)
                                .resolveOrCreateLegacyFolderId(group, activeCard?.name)
                        boundCore.createNewChat(
                            folderId = folderId,
                            inheritGroupFromCurrent = false,
                            characterCardId = activeCard?.id,
                        )
                    }
                }
            }

            if (intent?.hasExtra(EXTRA_AUTO_EXIT_AFTER_MS) == true) {
                val timeoutMs = intent.getLongExtra(EXTRA_AUTO_EXIT_AFTER_MS, -1L)
                scheduleAutoExit(timeoutMs)
            } else {
                scheduleAutoExit(null)
            }

            val hasColorSchemeExtra = intent?.hasExtra("COLOR_SCHEME") == true
            if (hasColorSchemeExtra) {
                val serializableColorScheme =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent?.getParcelableExtra(
                            "COLOR_SCHEME",
                            SerializableColorScheme::class.java
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        intent?.getParcelableExtra<SerializableColorScheme>("COLOR_SCHEME")
                    }
                serializableColorScheme?.let {
                    colorScheme.value = it.toComposeColorScheme()
                    try {
                        prefs.edit().putString(PREF_KEY_COLOR_SCHEME, gson.toJson(it)).apply()
                    } catch (_: Exception) {
                    }
                }
            } else {
                val saved = prefs.getString(PREF_KEY_COLOR_SCHEME, null)
                if (!saved.isNullOrBlank()) {
                    try {
                        val restored = gson.fromJson(saved, SerializableColorScheme::class.java)
                        colorScheme.value = restored.toComposeColorScheme()
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Failed to restore COLOR_SCHEME", e)
                    }
                }
            }

            val hasTypographyExtra = intent?.hasExtra("TYPOGRAPHY") == true
            if (hasTypographyExtra) {
                val serializableTypography =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent?.getParcelableExtra(
                            "TYPOGRAPHY",
                            SerializableTypography::class.java
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        intent?.getParcelableExtra<SerializableTypography>("TYPOGRAPHY")
                    }
                serializableTypography?.let {
                    typography.value = it.toComposeTypography()
                    try {
                        prefs.edit().putString(PREF_KEY_TYPOGRAPHY, gson.toJson(it)).apply()
                    } catch (_: Exception) {
                    }
                }
            } else {
                val saved = prefs.getString(PREF_KEY_TYPOGRAPHY, null)
                if (!saved.isNullOrBlank()) {
                    try {
                        val restored = gson.fromJson(saved, SerializableTypography::class.java)
                        typography.value = restored.toComposeTypography()
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Failed to restore TYPOGRAPHY", e)
                    }
                }
            }
            val windowShown = windowManager.show()
            if (windowShown) {
                if (isFirstStart) windowState.saveState()
                windowManager.setFloatingWindowPersistentHidden(false)
                windowManager.setFloatingWindowVisible(true)
            }
            sendLifecycleBroadcast(
                if (windowShown) ACTION_FLOATING_CHAT_WINDOW_SHOWN
                else ACTION_FLOATING_CHAT_WINDOW_SHOW_FAILED
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error in onStartCommand", e)
            sendLifecycleBroadcast(ACTION_FLOATING_CHAT_WINDOW_SHOW_FAILED)
        }
        return START_STICKY
    }

    private fun sendLifecycleBroadcast(action: String) {
        try {
            sendBroadcast(Intent(action).setPackage(packageName))
        } catch (_: Exception) {
        }
    }

    override fun onTaskRemoved(rootIntent: Intent) {
        super.onTaskRemoved(rootIntent)
        AppLogger.d(TAG, "onTaskRemoved")
        restartCurrentWindow()
    }

    private fun restartCurrentWindow() {
        if (isServiceReady && hasHandledStartCommand && windowState.currentMode.value.available) {
            startService(Intent(this, FloatingChatService::class.java).setAction(ACTION_RESTORE))
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AppLogger.d(TAG, "onLowMemory: 系统内存不足")
        saveState()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppLogger.d(TAG, "onTrimMemory: level=$level")
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
        ) {
            saveState()
        }
    }

    internal fun acceptsComposerTarget(target: FloatingComposerTarget): Boolean =
        isServiceReady && target.matchesRoute(getChatCoreOrNull(), routeGeneration)

    override fun onAttachmentRequest(target: FloatingComposerTarget, request: String) {
        if (!acceptsComposerTarget(target)) return
        val empty = target.chatId == null
        if (empty) synchronized(emptyImportLock) { emptyImportsInFlight.merge(target, 1, Int::plus) }
        serviceScope.launch {
            val files = target.core.getAttachmentDelegate()
            val added = java.util.Collections.synchronizedList(mutableListOf<AttachmentInfo>())
            try {
                if (acceptsComposerTarget(target)) files.importAttachment(request, target.chatId, added)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error handling attachment request", e)
            } finally {
                if (empty) settleEmptyImport(target, files, synchronized(added) { added.toList() })
            }
        }
    }

    /*
     * A file still being imported for an empty composer when its first message went out lands in
     * the empty box only after that chat was made; it follows the message into that chat instead
     * of waiting in the next empty composer. Keyed by the composer it was picked in; only what
     * that import itself added moves, and never what the message already took.
     */
    private class EmptySend(submitted: List<AttachmentInfo>) {
        val submitted: MutableSet<AttachmentInfo> =
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AttachmentInfo, Boolean>()).apply { addAll(submitted) }
        var opening = true
        var chatId: String? = null
        val late = mutableListOf<AttachmentInfo>()
    }
    private val emptyImportLock = Any()
    private val emptyImportsInFlight = mutableMapOf<FloatingComposerTarget, Int>()
    private val emptySends = mutableMapOf<FloatingComposerTarget, EmptySend>()

    private fun startEmptySend(target: FloatingComposerTarget, submitted: List<AttachmentInfo>) {
        synchronized(emptyImportLock) { emptySends[target] = EmptySend(submitted) }
    }

    private fun settleEmptyImport(
        target: FloatingComposerTarget,
        files: com.ai.assistance.operit.services.core.AttachmentDelegate,
        added: List<AttachmentInfo>,
    ) {
        val route = synchronized(emptyImportLock) {
            val left = (emptyImportsInFlight[target] ?: 1) - 1
            if (left > 0) emptyImportsInFlight[target] = left else emptyImportsInFlight.remove(target)
            val send = emptySends[target] ?: return
            val late = added.filterNot(send.submitted::contains)
            if (left <= 0 && !send.opening) emptySends.remove(target)
            if (send.opening) {
                send.late += late
                null
            } else {
                send.chatId?.let { it to late }
            }
        }
        if (route != null && route.second.isNotEmpty()) files.moveSubmittedAttachments(null, route.first, route.second)
    }

    /** The first message's chat is [chatId] (null when none was made); imports picked before follow. */
    private fun claimEmptyImports(target: FloatingComposerTarget, chatId: String?) {
        val late = synchronized(emptyImportLock) {
            val send = emptySends[target] ?: return
            send.opening = false
            send.chatId = chatId
            if (!emptyImportsInFlight.containsKey(target)) emptySends.remove(target)
            send.late.toList().also { send.late.clear() }
        }
        if (chatId != null && late.isNotEmpty()) {
            target.core.getAttachmentDelegate().moveSubmittedAttachments(null, chatId, late)
        }
    }

    override fun onRemoveAttachment(target: FloatingComposerTarget, filePath: String) {
        if (acceptsComposerTarget(target)) target.core.getAttachmentDelegate().discardAttachment(filePath, target.chatId)
    }

    override fun onDestroy() {
        isServiceReady = false
        com.ai.assistance.operit.core.application.CompanionNotification.release(this)
        try {
            AIForegroundService.setWakeListeningSuspendedForFloatingFullscreen(
                applicationContext,
                false
            )
            scheduleAutoExit(null)
            releaseWakeLock()

            try {
                binder.clearCallbacks()
            } catch (_: Exception) {
            }


            try {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        try {
                            SpeechServiceFactory.getInstance(applicationContext).cancelRecognition()
                        } catch (_: Exception) {
                        }
                        try {
                            VoiceServiceFactory.stopAll()
                        } catch (_: Exception) {
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
            
            serviceScope.cancel()
            if (::windowState.isInitialized) {
                try {
                    saveState()
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error saving floating window state on destroy", e)
                }
            }
            AppLogger.d(TAG, "onDestroy")
            if (::lifecycleOwner.isInitialized) {
                lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            }
            if (::windowManager.isInitialized) {
                windowManager.destroy()
            }
            if (::prefs.isInitialized) prefs.edit().putInt("view_creation_retry", 0).apply()
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error in onDestroy", e)
        } finally {
            if (Thread.getDefaultUncaughtExceptionHandler() === customExceptionHandler) {
                Thread.setDefaultUncaughtExceptionHandler(defaultExceptionHandler)
            }
            super.onDestroy()
        }

        try {
            sendBroadcast(
                Intent(ACTION_FLOATING_CHAT_SERVICE_STOPPED)
                    .setPackage(packageName)
            )
        } catch (_: Exception) {
        }
        instance = null
    }

    override fun onClose() {
        isServiceReady = false
        AppLogger.d(TAG, "Close request from window manager")
        try {
            AIForegroundService.setWakeListeningSuspendedForFloatingFullscreen(
                applicationContext,
                false
            )
        } catch (_: Exception) {
        }
        try {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    try {
                        SpeechServiceFactory.getInstance(applicationContext).cancelRecognition()
                    } catch (_: Exception) {
                    }
                    VoiceServiceFactory.stopAll()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                windowManager.prepareForExit()
            } else {
                Handler(Looper.getMainLooper()).post {
                    try {
                        windowManager.prepareForExit()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
        binder.notifyClose()
        stopSelf()
    }

    private val pendingComposerSends = mutableSetOf<FloatingComposerTarget>()

    override fun onSendMessage(target: FloatingComposerTarget, message: String, promptType: PromptFunctionType,
                               onResult: FloatingSendResult): Boolean {
        var reported = false
        var rejectionHint: String? = null
        fun report(owner: FloatingComposerTarget, accepted: Boolean): Boolean {
            if (!reported) {
                reported = true
                onResult(owner, accepted, rejectionHint)
            }
            return accepted
        }
        if (!acceptsComposerTarget(target)) return report(target, false)
        val modeGeneration = windowState.modeGeneration
        fun canAdmit(route: FloatingComposerTarget) =
            windowState.modeGeneration == modeGeneration && acceptsComposerTarget(route)
        val targetCore = target.core
        val files = targetCore.getAttachmentDelegate()
        val submitted = files.attachmentsFor(target.chatId)
        if (message.isBlank() && submitted.isEmpty() || !pendingComposerSends.add(target)) return report(target, false)
        fun dispatch(chatId: String, route: FloatingComposerTarget) = FloatingOrbit.launch {
            if (route != target && !pendingComposerSends.add(route)) {
                pendingComposerSends.remove(target)
                files.moveSubmittedAttachments(null, chatId, submitted)
                report(route, false)
                return@launch
            }
            var awaitingAdmission = false
            fun finish(accepted: Boolean) {
                if (reported) return
                pendingComposerSends.remove(target)
                pendingComposerSends.remove(route)
                if (accepted) {
                    files.removeSubmittedAttachments(target.chatId, submitted)
                } else if (target.chatId == null) {
                    files.moveSubmittedAttachments(null, chatId, submitted)
                }
                report(route, accepted)
            }
            try {
                if (!canAdmit(route)) return@launch
                val metadata = targetCore.getChatMetadata(chatId) ?: return@launch
                if (metadata.isReadOnlyTranscript()) return@launch
                val orbitSettings = FloatingOrbit.settings(applicationContext)
                if (FloatingOrbit.isWeixinChannel(applicationContext, orbitSettings, chatId)) {
                    rejectionHint = getString(R.string.orbit_weixin_continue_there)
                    return@launch
                }
                if (com.ai.assistance.operit.features.orbit.OrbitAppLock.isLocked(applicationContext, orbitSettings, chatId)) {
                    if (canAdmit(route)) FloatingOrbit.openInApp(applicationContext, chatId)
                    return@launch
                }
                if (!canAdmit(route)) return@launch
                val orbit = FloatingOrbit.owner(orbitSettings, chatId)
                val busy = orbit != null && FloatingOrbit.busyRuntime(applicationContext, chatId) != null
                if (!canAdmit(route) || FloatingOrbit.isWeixinChannelNow(chatId)) return@launch
                if (busy) {
                    FloatingOrbit.sendWhileBusy(
                        applicationContext, targetCore, chatId, message, submitted,
                    ) {
                        val restored = !FloatContext.hasDraft(chatId) && files.attachmentsFor(chatId).isEmpty()
                        if (restored) {
                            FloatContext.restoreDraft(chatId, message)
                            files.addAttachments(submitted, chatId)
                        }
                        android.widget.Toast.makeText(
                            applicationContext,
                            if (restored) getString(R.string.orbit_send_lost_restored)
                            else getString(R.string.orbit_send_lost, message.ifBlank { submitted.joinToString("、") { it.fileName } }),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                    finish(true)
                    return@launch
                }
                awaitingAdmission = targetCore.getMessageCoordinationDelegate().trySendUserMessageToExistingChat(
                    promptFunctionType = if (orbit != null) PromptFunctionType.CHAT else promptType,
                    chatId = chatId, messageText = message, attachments = submitted,
                    turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(useComposerReply = false),
                    admissionAllowed = { canAdmit(route) },
                    onComposerResult = { ok -> FloatingOrbit.launch { finish(ok) } },
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "发送消息时出错", e)
            } finally {
                if (!awaitingAdmission) finish(false)
            }
        }
        val chatId = target.chatId
        if (chatId != null) {
            dispatch(chatId, target)
            return true
        }
        val history = targetCore.getChatHistoryDelegate()
        startEmptySend(target, submitted)
        return history.createChatForEmptyComposer(
            onReady = { id ->
                claimEmptyImports(target, id)
                dispatch(id, target.copy(chatId = id, selectionGeneration = history.selectionGeneration.value))
            },
            onUnavailable = { id ->
                claimEmptyImports(target, id)
                FloatingOrbit.launch {
                    pendingComposerSends.remove(target)
                    if (id != null) files.moveSubmittedAttachments(null, id, submitted)
                    report(target.copy(chatId = id), false)
                }
            },
        )
    }

    override fun onCancelMessage() {
        AppLogger.d(TAG, "onCancelMessage")
        
        // 直接使用 boundCore 取消消息，不再通过 SharedFlow
        boundCore.cancelCurrentMessage()
    }

    override fun getMessages(): List<ChatMessage> = chatMessages.value

    override fun getAttachments(): List<AttachmentInfo> = attachments.value

    override fun getInputProcessingState(): State<InputProcessingState> = inputProcessingState

    override fun getColorScheme(): ColorScheme? = colorScheme.value

    override fun getTypography(): Typography? = typography.value

    override fun saveState() {
        windowState.saveState()
    }

    override fun getStatusIndicatorStyle(): StatusIndicatorStyle {
        val defaultStyleName = StatusIndicatorStyle.FULLSCREEN_RAINBOW.name
        val stored = prefs.getString(PREF_KEY_STATUS_INDICATOR_STYLE, defaultStyleName)
        return try {
            StatusIndicatorStyle.valueOf(stored ?: defaultStyleName)
        } catch (e: IllegalArgumentException) {
            AppLogger.e(TAG, "Invalid status indicator style in prefs: $stored, fallback to default", e)
            StatusIndicatorStyle.FULLSCREEN_RAINBOW
        }
    }

    fun setStatusIndicatorStyle(style: StatusIndicatorStyle) {
        prefs.edit().putString(PREF_KEY_STATUS_INDICATOR_STYLE, style.name).apply()
        AppLogger.d(TAG, "Status indicator style set to: $style")
    }

    /**
     * 获取悬浮窗的ComposeView实例，用于申请输入法焦点
     * @return ComposeView? 当前悬浮窗的ComposeView实例，如果未初始化则返回null
     */
    fun getComposeView(): View? {
        return if (::windowManager.isInitialized) {
            windowManager.getComposeView()
        } else {
            null
        }
    }

    fun switchToMode(mode: FloatingMode) {
        windowManager.switchMode(mode)
        AppLogger.d(TAG, "Switching to mode: $mode")
    }

    fun minimizeToPet() {
        windowManager.prepareForExit()
        windowManager.minimizeToPet()
    }

    suspend fun setFloatingWindowVisible(visible: Boolean) {
        if (::windowManager.isInitialized) {
            withContext(Dispatchers.Main) {
                windowManager.setFloatingWindowVisible(visible)
                AppLogger.d(TAG, "Floating window visible set to: $visible")
            }
        } else {
            AppLogger.w(TAG, "WindowManager not initialized, cannot set floating window visibility.")
        }
    }

    suspend fun setFloatingWindowPersistentHidden(hidden: Boolean) {
        if (::windowManager.isInitialized) {
            withContext(Dispatchers.Main) {
                windowManager.setFloatingWindowPersistentHidden(hidden)
                AppLogger.d(TAG, "Floating window persistent hidden set to: $hidden")
            }
        } else {
            AppLogger.w(TAG, "WindowManager not initialized, cannot set floating window persistent hidden.")
        }
    }

    suspend fun setStatusIndicatorVisible(visible: Boolean) {
        if (::windowManager.isInitialized) {
            withContext(Dispatchers.Main) {
                windowManager.setStatusIndicatorVisible(visible)
                AppLogger.d(TAG, "Status indicator visible set to: $visible")
            }
        } else {
            AppLogger.w(TAG, "WindowManager not initialized, cannot set status indicator visibility.")
        }
    }

    suspend fun setStatusIndicatorPersistentVisible(visible: Boolean) {
        if (::windowManager.isInitialized) {
            withContext(Dispatchers.Main) {
                windowManager.setStatusIndicatorPersistentVisible(visible)
                AppLogger.d(TAG, "Status indicator persistent visible set to: $visible")
            }
        } else {
            AppLogger.w(TAG, "WindowManager not initialized, cannot set persistent status indicator visibility.")
        }
    }

    /**
     * 获取 ChatServiceCore 实例
     * @return ChatServiceCore 聊天服务核心实例
     */
    fun getChatCore(): ChatServiceCore = boundCore
    internal fun getChatCoreOrNull(): ChatServiceCore? = selectedCore.takeIf { pendingWindowRoute == null }

    /** A reply option tapped in Orbit's chat in this window; false when that chat is not shown. */
    fun sendOrbitOption(target: FloatingComposerTarget, text: String, waiting: () -> Boolean, onLost: () -> Unit): Boolean {
        val chatId = target.chatId ?: return false
        if (!acceptsComposerTarget(target) || text.isBlank()) return false
        if (com.ai.assistance.operit.services.floating.FloatingOrbit.isWeixinChannelNow(chatId)) return false
        if (com.ai.assistance.operit.features.orbit.OrbitAppLock.isLocked(
                applicationContext, com.ai.assistance.operit.data.preferences.OrbitPreferences
                    .getInstance(applicationContext).loadedSnapshot(), chatId,
            )) return false
        val modeGeneration = windowState.modeGeneration
        FloatingOrbit.sendOption(applicationContext, target.core, chatId, text,
            { windowState.modeGeneration == modeGeneration && acceptsComposerTarget(target) }, waiting, onLost)
        return true
    }

}
