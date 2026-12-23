package com.ai.assistance.operit.core.application

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.system.Os
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.MemoryDiagnostics
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.work.Configuration as WorkConfiguration
import androidx.work.WorkManager
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.request.CachePolicy
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.agent.AgentProfileRepository
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.api.chat.AIForegroundService
import com.ai.assistance.operit.api.chat.library.MemoryAutoSaveScheduler
import com.ai.assistance.operit.plugins.PluginRegistry
import com.ai.assistance.operit.plugins.lifecycle.AppLifecycleEvent
import com.ai.assistance.operit.plugins.lifecycle.AppLifecycleHookParams
import com.ai.assistance.operit.plugins.lifecycle.AppLifecycleHookPluginRegistry
import com.ai.assistance.operit.core.config.SystemPromptConfig
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.system.AndroidShellExecutor
import com.ai.assistance.operit.core.tools.system.Terminal
import com.ai.assistance.operit.core.workflow.WorkflowSchedulerInitializer
import com.ai.assistance.operit.data.backup.MigrationStatePolicy
import com.ai.assistance.operit.data.backup.MigrationStateStore
import com.ai.assistance.operit.data.backup.RawSnapshotBackupManager
import com.ai.assistance.operit.data.backup.RoomDatabaseBackupPreferences
import com.ai.assistance.operit.data.backup.RoomDatabaseBackupScheduler
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.ExternalHttpApiPreferences
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.preferences.WakeWordPreferences
import com.ai.assistance.operit.data.preferences.LegacyStorageInitializer
import com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences
import com.ai.assistance.operit.data.preferences.initUserPreferencesManager
import com.ai.assistance.operit.data.preferences.preferencesManager
import com.ai.assistance.operit.data.repository.CustomEmojiRepository
import com.ai.assistance.operit.data.repository.SubagentRunRepository
import com.ai.assistance.operit.data.stats.TokenStatsStartupCoordinator
import com.ai.assistance.operit.data.pricing.ModelPricingCatalogRepository
import com.ai.assistance.operit.ui.features.chat.webview.LocalWebServer
import com.ai.assistance.operit.ui.features.chat.webview.workspace.editor.language.LanguageFactory
import com.ai.assistance.operit.util.GlobalExceptionHandler
import com.ai.assistance.operit.util.ImagePoolManager
import com.ai.assistance.operit.util.LocaleUtils
import com.ai.assistance.operit.util.MediaPoolManager
import com.ai.assistance.operit.util.CrashRecoveryState
import com.ai.assistance.operit.util.OperitPaths
import com.ai.assistance.operit.util.SkillRepoZipPoolManager
import com.ai.assistance.operit.util.SerializationSetup
import com.ai.assistance.operit.util.WaifuMessageProcessor
import com.ai.assistance.operit.core.tools.agent.ShowerController
import com.ai.assistance.operit.ui.common.displays.VirtualDisplayOverlay
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.ai.assistance.operit.core.tools.system.shower.OperitShowerShellRunner
import com.ai.assistance.showerclient.ShowerEnvironment
import com.ai.assistance.showerclient.ShowerLogSink
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/** Application class for Operit */
class OperitApplication : Application(), ImageLoaderFactory, WorkConfiguration.Provider {

    companion object {
        /** Global JSON instance with custom serializers */
        lateinit var json: Json
            private set

        @Volatile
        var appStartupTimeMs: Long = 0L
            private set

        // 全局应用实例
        lateinit var instance: OperitApplication
            private set

        // 全局ImageLoader实例，用于高效缓存图片
        lateinit var globalImageLoader: ImageLoader
            private set

        private const val TAG = "OperitApplication"
        /** A log kept after a crash is still cleared past this, so a run of crashes cannot grow it without end. */
        private const val MAX_KEPT_CRASH_LOG_BYTES = 48L * 1024 * 1024

        fun initializeMainApplication(context: Context): MainApplicationInitResult {
            val application = context.applicationContext as OperitApplication
            return application.initializeMainApplication()
        }

        fun isMainDataAccessAllowed(context: Context): Boolean =
            MigrationStateStore.isMainDataAccessAllowed(context)
    }

    // 应用级协程作用域
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var memoryAutoSaveScheduler: MemoryAutoSaveScheduler? = null
    private val mainInitializationLock = Any()
    /** The start's log reset and ANR check were done (see initializeMainApplicationLocked). */
    private val logHandedOver = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var mainApplicationInitialized = false

    // 懒加载数据库实例
    private val database by lazy { AppDatabase.getDatabase(this) }

    private fun configureOpenMpEnvironment() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Os.setenv("KMP_AFFINITY", "disabled", true)
                Os.setenv("OMP_PROC_BIND", "false", true)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        // The browser engine's page and GPU processes run this class too; the app has nothing to
        // do there, and the page ones are sandboxed and crash on most of it (registerReceiver).
        if (isEngineChildProcess()) return
        // Orbit Proxy's own process only runs the proxy core; it must reach the network itself.
        if (currentProcessName()?.endsWith(":proxy") == true) return
        // With Orbit Proxy on, nothing may go out before it works: decided before anything else runs.
        com.ai.assistance.operit.features.orbit.proxy.OrbitProxyManager.init(this, isMainAppProcess())
        val startTime = System.currentTimeMillis()
        appStartupTimeMs = startTime
        instance = this
        com.ai.assistance.operit.terminal.TerminalManager.setUbuntuArchivePreparer { context, target ->
            com.ai.assistance.operit.util.OnDemandResources.ensureUbuntu(context, target)
        }
        // Once Orbit used the terminal, the next terminal it asks for is already started.
        com.ai.assistance.operit.terminal.TerminalManager.setSessionPrewarm(true)
        // Point the terminal screens' project card and update check at this distribution instead
        // of the upstream project the terminal module names by default.
        com.ai.assistance.operit.terminal.utils.TerminalProjectInfo.configure(
            com.ai.assistance.operit.core.config.DistributionConfig.TERMINAL_OWNER,
            com.ai.assistance.operit.core.config.DistributionConfig.TERMINAL_REPOSITORY,
            // The build's own version: the browser engine rewrites the cached PackageInfo.versionName.
            appVersion = BuildConfig.VERSION_NAME,
        )
        com.ai.assistance.operit.util.AppActivityTracker.register(this)
        com.ai.assistance.operit.features.orbit.OrbitAppLock.register(this)

        configureOpenMpEnvironment()
        Thread.setDefaultUncaughtExceptionHandler(
            GlobalExceptionHandler(this, currentProcessName(), Thread.getDefaultUncaughtExceptionHandler())
        )

        json = Json {
            serializersModule = SerializationSetup.module
            ignoreUnknownKeys = true
            isLenient = true
            prettyPrint = false
            encodeDefaults = true
        }

        globalImageLoader = ImageLoader.Builder(this).build()

        // Logins of deleted Orbits can only be removed before any tab loads them, so do it now.
        // Other processes never open browser tabs and must not start WebView.
        if (isMainAppProcess()) {
            // Notifications show the home-screen name and icon; read which one it is, off the main thread.
            AppLauncherIdentity.load(this)
            // Only Orbit is on the home screen now; one picked as Operit Ry turns back while no
            // window is open: each time the app goes to the background, and once after start-up
            // for a start by a service or notification alone.
            com.ai.assistance.operit.util.AppActivityTracker.onBackground = {
                AppLauncherIdentity.restoreOrbit(this)
            }
            AppLauncherIdentity.restoreOrbit(this, delayMs = 10_000L)
            runCatching {
                com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserProfiles
                    .deletePendingAtStartup(this)
            }
        }
    }

    private fun isMainAppProcess(): Boolean {
        val name = currentProcessName()
        return name == null || name == packageName
    }

    private fun currentProcessName(): String? =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            runCatching { java.io.File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n') }.getOrNull()
        }

    /** The Cefrium engine's child processes (pages, GPU, network), declared by its library. */
    private fun isEngineChildProcess(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P && android.os.Process.isIsolated()) {
            return true
        }
        val suffix = currentProcessName()?.substringAfter(':', "") ?: return false
        return suffix.startsWith("sandboxed_process") || suffix.startsWith("privileged_process")
    }

    /**
     * Result of [initializeMainApplication].
     *
     * - [Initialized]: the application was initialized normally and the caller can proceed.
     * - [MigrationInProgress]: a pending or process-owned official Operit migration was observed.
     *   The caller MUST NOT proceed with normal initialization. Activities should route to the
     *   migration surface; services should stop themselves without exiting the process because
     *   this process may own the active migration.
     * - [MigrationNeedsRecovery]: the migration was interrupted (PREPARING / REPLACING / FAILED
     *   / NEEDS_RECOVERY) and the data directory may be partially replaced or the state file is
     *   corrupt. The caller MUST NOT initialize normally. Activities should route to the
     *   recovery surface; services should stop themselves and exit the process.
     * - [CompatibilityInitializationFailed]: legacy visibility could not be seeded. Its message
     *   belongs to this immutable attempt result so a concurrent retry cannot invalidate it.
     */
    sealed class MainApplicationInitResult {
        data object Initialized : MainApplicationInitResult()
        data object MigrationInProgress : MainApplicationInitResult()
        data object MigrationNeedsRecovery : MainApplicationInitResult()
        data class CompatibilityInitializationFailed(val message: String) :
            MainApplicationInitResult()
    }

    fun initializeMainApplication(): MainApplicationInitResult {
        synchronized(mainInitializationLock) {
            if (mainApplicationInitialized) {
                return MainApplicationInitResult.Initialized
            }
            // Global migration gate: any process entry point (Activity, Service, Receiver,
            // Worker) that calls initializeMainApplication must respect the migration state.
            // This guarantees that even if Android restores a sticky Service before creating
            // MainActivity, WorkManager, DataStore, repositories and background coroutines are
            // not started before the migration completes or recovery is entered.
            val migrationState = RawSnapshotBackupManager.officialOperitMigrationState(applicationContext)
            return when (
                MigrationStatePolicy.mainInitializationAction(
                    state = migrationState.state,
                    processRestartRequired = RawSnapshotBackupManager.isProcessRestartRequired(),
                    migrationRunningInProcess =
                        RawSnapshotBackupManager.isPendingRestoreOperationRunningInProcess()
                )
            ) {
                MigrationStatePolicy.MainInitializationAction.MIGRATION_IN_PROGRESS ->
                    MainApplicationInitResult.MigrationInProgress
                MigrationStatePolicy.MainInitializationAction.SHOW_RECOVERY ->
                    MainApplicationInitResult.MigrationNeedsRecovery
                MigrationStatePolicy.MainInitializationAction.INITIALIZE -> {
                    val compatibilityFailure = initializeMainApplicationLocked()
                    if (compatibilityFailure == null) {
                        mainApplicationInitialized = true
                        MemoryDiagnostics.start(this, mainProcess = isMainAppProcess())
                        if (isMainAppProcess()) applicationScope.launch {
                            com.ai.assistance.operit.ui.features.toolbox.screens.logcat.LogcatExportHelper
                                .cleanUpSavedCrashes(applicationContext)
                        }
                        MainApplicationInitResult.Initialized
                    } else {
                        MainApplicationInitResult.CompatibilityInitializationFailed(
                            compatibilityFailure
                        )
                    }
                }
            }
        }
    }

    private fun initializeMainApplicationLocked(): String? {
        val startTime = System.currentTimeMillis()

        configureOpenMpEnvironment()

        // 每次应用冷启动时重置上一轮日志，避免日志无限增长。崩溃后的第一次启动保留它，
        // 方便之后导出；连续崩溃时日志超过上限也照样清掉。
        val isCrashReportRecoveryStartup = CrashRecoveryState.consumePendingCrashReportLaunch(this)
        val keepCrashLog = isCrashReportRecoveryStartup &&
            (AppLogger.getLogFile()?.length() ?: 0L) <= MAX_KEPT_CRASH_LOG_BYTES
        // A run the system ended as not responding (ANR) leaves no crash mark: the reset moves its
        // log aside instead of deleting it, and in the background the system's records say whether
        // it is kept (with the record and the stacks) or deleted. Nothing here waits on either.
        // Once per process: an initialization tried again (after a failed step below) must not reset
        // again and take this run's own log for the run before's.
        if (logHandedOver.compareAndSet(false, true)) {
            val recordAnrs = isMainAppProcess() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
            if (!keepCrashLog) {
                AppLogger.resetLogFile(keepAsPreviousRun = recordAnrs)
            }
            if (recordAnrs) {
                val logOfRunBefore = !keepCrashLog
                applicationScope.launch { AnrExitRecorder.record(applicationContext, logOfRunBefore) }
            }
        }

        // Legacy compatibility flags must be seeded before WorkManager, plugin hooks, services,
        // or repositories can snapshot them. This runs only after the migration gate above has
        // allowed main-data access; the one-shot initializer moves its file work to Dispatchers.IO.
        val legacyStartTime = System.currentTimeMillis()
        var compatibilityError: Exception? = null
        val compatibilityReady = runRequiredCompatibilityInitialization(
            initialize = {
                runBlocking {
                    LegacyStorageInitializer.initializeIfNeeded(applicationContext)
                }
            },
            onFailure = { error ->
                compatibilityError = error
                AppLogger.e(TAG, "Legacy storage initializer failed", error)
            },
        )
        if (!compatibilityReady) {
            return compatibilityError?.message ?: compatibilityError?.javaClass?.name
                ?: "Unknown compatibility initialization failure"
        }
        AppLogger.d(
            TAG,
            "【启动计时】旧版存储兼容开关初始化完成 - ${System.currentTimeMillis() - legacyStartTime}ms"
        )

        // Local prices must be available before workers/plugins can freeze token costs.
        // Initialization reads bundled/applied files only; the daily cloud check runs later, in the background.
        runCatching {
            runBlocking(Dispatchers.IO) {
                ModelPricingCatalogRepository.getInstance(applicationContext)
            }
        }.onFailure { AppLogger.w(TAG, "Pricing catalog initialization failed", it) }
        if (isMainAppProcess()) applicationScope.launch {
            // Prices are checked once the app has settled, so startup is not slowed.
            kotlinx.coroutines.delay(20_000)
            runCatching { ModelPricingCatalogRepository.autoUpdateIfDue() }
                .onFailure { AppLogger.w(TAG, "Automatic price check failed to start", it) }
        }

        ensureWorkManagerInitialized()

        if (keepCrashLog) {
            AppLogger.w(TAG, "检测到崩溃报告启动，保留上一轮日志供崩溃页导出")
        }

        AppLogger.d(TAG, "【启动计时】应用启动开始")
        AppLogger.d(TAG, "【启动计时】实例初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        launchCleanOnExitCleanup()
        AppLogger.d(TAG, "【启动计时】cleanOnExit 清理任务已提交（异步IO） - ${System.currentTimeMillis() - startTime}ms")

        val defaultProfileName = applicationContext.getString(R.string.default_profile)
        initUserPreferencesManager(applicationContext, defaultProfileName)
        AppLogger.d(TAG, "【启动计时】用户偏好管理器初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        initAndroidPermissionPreferences(applicationContext)
        AppLogger.d(TAG, "【启动计时】Android权限偏好管理器初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        AgentProfileRepository.instance.initialize(applicationContext)
        AppLogger.d(TAG, "【启动计时】AgentProfile配置初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // 在最早时机初始化并应用语言设置（必须在获取字符串资源之前）
        initializeAppLanguage()
        AppLogger.d(TAG, "【启动计时】语言设置初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // Initialize ActivityLifecycleManager to track the current activity
        ActivityLifecycleManager.initialize(this)
        AppLogger.d(TAG, "【启动计时】ActivityLifecycleManager初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // Initialize AIMessageManager
        AIMessageManager.initialize(this)
        PluginRegistry.initializeBuiltins()
        AppLifecycleHookPluginRegistry.dispatchAsync(
            event = AppLifecycleEvent.APPLICATION_CREATE,
            params =
                AppLifecycleHookParams(
                    context = applicationContext,
                    extras =
                        mapOf(
                            "startupTimeMs" to startTime
                        )
                )
        )
        AppLogger.d(TAG, "【启动计时】AIMessageManager初始化完成 - ${System.currentTimeMillis() - startTime}ms")
        startGlobalAIForegroundServiceIfNeeded()
        AppLogger.d(TAG, "【启动计时】AIForegroundService 持久后台职责检查完成 - ${System.currentTimeMillis() - startTime}ms")

        // Initialize ANR monitor
        // AnrMonitor.start()

        AppLogger.d(TAG, "【启动计时】全局异常处理器设置完成 - ${System.currentTimeMillis() - startTime}ms")

        AppLogger.d(TAG, "【启动计时】JSON序列化器初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // The old memory graph is read-only, so its extraction scheduler no longer runs.
        com.ai.assistance.operit.api.chat.library.MemoryLearningCoordinator.resumePending(applicationContext)
        AppLogger.d(TAG, "【启动计时】长期记忆自动保存轮询器启动完成 - ${System.currentTimeMillis() - startTime}ms")

        // 初始化功能提示词管理器
        // Orbit's page waits for its settings before it draws anything; reading them now means a
        // cold start shows Orbit at once instead of a blank page first.
        if (isMainAppProcess()) applicationScope.launch {
            runCatching { com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(applicationContext).current() }
        }

        applicationScope.launch {
            val characterStartTime = System.currentTimeMillis()
            CharacterCardManager.getInstance(applicationContext).initializeIfNeeded()
            AppLogger.d(TAG, "【启动计时】功能提示词管理器初始化完成（异步） - ${System.currentTimeMillis() - characterStartTime}ms")
        }

        // 初始化当前活跃角色目标的自定义表情
        applicationScope.launch {
            val emojiStartTime = System.currentTimeMillis()
            CustomEmojiRepository.getInstance(applicationContext).initializeBuiltinEmojis()
            AppLogger.d(TAG, "【启动计时】当前角色自定义表情初始化完成（异步） - ${System.currentTimeMillis() - emojiStartTime}ms")
        }

        // Once a week, fetch the newest model catalogs and fill in what they know about each saved
        // model (protocol, inputs, context window); a failed download is tried again a day later.
        // Checked at each start and once a day in the background.
        if (isMainAppProcess()) {
            runCatching { com.ai.assistance.operit.data.model.ModelAutoConfig.schedule(applicationContext) }
                .onFailure { AppLogger.w(TAG, "Could not schedule the model catalog refresh: ${it.message}") }
            // Once a day, look for a new version while the user has it on (About page).
            applicationScope.launch {
                runCatching { com.ai.assistance.operit.data.updates.AppUpdateAutoCheck.sync(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Could not schedule the update check: ${it.message}") }
            }
            applicationScope.launch {
                runCatching { com.ai.assistance.operit.data.model.ModelAutoConfig.refreshIfStale(applicationContext) }
                    .onFailure { AppLogger.w(TAG, "Model catalog refresh failed: ${it.message}") }
            }
        }

        // 初始化AndroidShellExecutor上下文
        AndroidShellExecutor.setContext(applicationContext)
        AppLogger.d(TAG, "【启动计时】AndroidShellExecutor初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // 初始化 Shower 虚拟屏客户端的 ShellRunner 环境
        ShowerEnvironment.shellRunner = OperitShowerShellRunner
        ShowerEnvironment.logSink =
            ShowerLogSink { priority, tag, message, throwable ->
                when (priority) {
                    AppLogger.VERBOSE ->
                        if (throwable != null) AppLogger.v(tag, message, throwable) else AppLogger.v(tag, message)
                    AppLogger.DEBUG ->
                        if (throwable != null) AppLogger.d(tag, message, throwable) else AppLogger.d(tag, message)
                    AppLogger.INFO ->
                        if (throwable != null) AppLogger.i(tag, message, throwable) else AppLogger.i(tag, message)
                    AppLogger.WARN ->
                        if (throwable != null) AppLogger.w(tag, message, throwable) else AppLogger.w(tag, message)
                    AppLogger.ERROR ->
                        if (throwable != null) AppLogger.e(tag, message, throwable) else AppLogger.e(tag, message)
                    AppLogger.ASSERT ->
                        if (throwable != null) AppLogger.wtf(tag, message, throwable) else AppLogger.wtf(tag, message)
                    else ->
                        if (throwable != null) {
                            AppLogger.println(priority, tag, "$message\n${AppLogger.getStackTraceString(throwable)}")
                        } else {
                            AppLogger.println(priority, tag, message)
                        }
                }
            }
        // Shower logs are already mirrored to AppLogger; avoid duplicate system log entries.
        ShowerEnvironment.emitToSystemLog = false
        AppLogger.d(TAG, "【启动计时】ShowerEnvironment.shellRunner 已配置 - ${System.currentTimeMillis() - startTime}ms")
        AppLogger.d(TAG, "【启动计时】ShowerEnvironment.logSink 已配置 - ${System.currentTimeMillis() - startTime}ms")

        // 初始化PDFBox资源加载器
        PDFBoxResourceLoader.init(getApplicationContext());
        AppLogger.d(TAG, "【启动计时】PDFBox资源加载器初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // 初始化语言支持
        LanguageFactory.init()
        AppLogger.d(TAG, "【启动计时】语言工厂初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // Initialize WaifuMessageProcessor
        WaifuMessageProcessor.initialize(applicationContext)
        AppLogger.d(TAG, "【启动计时】WaifuMessageProcessor初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // 预加载数据库
        applicationScope.launch {
            val dbStartTime = System.currentTimeMillis()
            // 简单访问数据库以触发初始化
            database.openHelper.writableDatabase
            val reconciledRuns =
                SubagentRunRepository.getInstance(applicationContext)
                    .reconcileIncompleteRuns(createdBeforeOrAt = startTime)
            if (reconciledRuns > 0) {
                AppLogger.w(
                    TAG,
                    "Marked $reconciledRuns unfinished Subagent runs as INTERRUPTED after restart",
                )
            }
            runCatching {
                com.ai.assistance.operit.features.reading.ReadingCompanionStore(
                    applicationContext
                ).reconcileAfterProcessStart(now = startTime)
            }.onFailure { error ->
                AppLogger.w(
                    TAG,
                    "Reading companion reconciliation failed after restart",
                    error,
                )
            }
            AppLogger.d(TAG, "【启动计时】数据库预加载完成（异步） - ${System.currentTimeMillis() - dbStartTime}ms")
        }

        // 启动统计 single-flight 初始化（P1 关键链路）：旧 DataStore 累计统计 → baseline
        // 幂等导入 → 消费备份恢复 pending 标记 → 等待 spool 初始 drain 完成，保证统计页
        // 首次查询看到重放完成后的数据。失败不缓存：统计页首次查询的 readiness 门控会
        // 自动重试（spool drain 另有退避重试）。
        applicationScope.launch {
            val statsStartTime = System.currentTimeMillis()
            val ready = TokenStatsStartupCoordinator.awaitInitialized(applicationContext)
            AppLogger.d(
                TAG,
                "【启动计时】旧累计统计 baseline 导入完成（异步，ready=$ready） - " +
                    "${System.currentTimeMillis() - statsStartTime}ms"
            )
        }

        // 初始化全局图片加载器，设置强大的缓存策略
        // 创建自定义 OkHttp 客户端，增加超时时间以支持慢速图片服务器
        val imageOkHttpClient = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS) // 连接超时：30秒（默认10秒）
                .readTimeout(60, TimeUnit.SECONDS)    // 读取超时：60秒（默认10秒）
                .writeTimeout(30, TimeUnit.SECONDS)   // 写入超时：30秒（默认10秒）
                .retryOnConnectionFailure(true)       // 连接失败时自动重试
                .build()
        
        globalImageLoader =
                ImageLoader.Builder(this)
                        .okHttpClient(imageOkHttpClient) // 使用自定义 OkHttp 客户端
                        .components {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                add(ImageDecoderDecoder.Factory())
                            } else {
                                add(GifDecoder.Factory())
                            }
                        }
                        .crossfade(true)
                        .respectCacheHeaders(true)
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .diskCachePolicy(CachePolicy.ENABLED)
                        .diskCache {
                            DiskCache.Builder()
                                    .directory(filesDir.resolve("image_cache"))
                                    .maxSizeBytes(50 * 1024 * 1024) // 50MB磁盘缓存上限，比百分比更精确
                                    .build()
                        }
                        .memoryCache {
                            // 设置内存缓存最大大小为应用可用内存的15%
                            coil.memory.MemoryCache.Builder(this).maxSizePercent(0.15).build()
                        }
                        .build()
        AppLogger.d(TAG, "【启动计时】全局图片加载器初始化完成（超时配置：连接30s/读取60s） - ${System.currentTimeMillis() - startTime}ms")
        
        // 初始化图片池管理器，支持本地持久化缓存
        ImagePoolManager.initialize(filesDir, preloadNow = false)
        AppLogger.d(TAG, "【启动计时】图片池管理器初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        // 初始化媒体池管理器（音频/视频），支持本地持久化缓存
        MediaPoolManager.initialize(filesDir, preloadNow = false)
        AppLogger.d(TAG, "【启动计时】媒体池管理器初始化完成 - ${System.currentTimeMillis() - startTime}ms")

        SkillRepoZipPoolManager.initialize(filesDir)

        // 启动后重任务统一后台串行执行，避免多个大任务同时跑导致首屏掉帧
        applicationScope.launch(Dispatchers.Default) {
            // 给 UI 一个缓冲时间先完成首屏渲染
            kotlinx.coroutines.delay(800)

            val toolStartTime = System.currentTimeMillis()
            val toolHandler = AIToolHandler.getInstance(this@OperitApplication)
            toolHandler.registerDefaultTools()
            AppLogger.d(TAG, "【启动计时】AIToolHandler初始化并注册工具完成（异步/串行） - ${System.currentTimeMillis() - toolStartTime}ms")
        }
        
        // 初始化工作流调度器（异步）
        applicationScope.launch {
            val schedulerStartTime = System.currentTimeMillis()
            WorkflowSchedulerInitializer.initialize(applicationContext)
            AppLogger.d(TAG, "【启动计时】WorkflowScheduler初始化完成（异步） - ${System.currentTimeMillis() - schedulerStartTime}ms")
        }

        applicationScope.launch {
            runCatching {
                com.ai.assistance.operit.features.orbit.OrbitCompanion.restoreSchedule(applicationContext)
            }.onFailure { AppLogger.e(TAG, "Failed to restore the Orbit check-in schedule", it) }
            runCatching {
                com.ai.assistance.operit.features.orbit.OrbitQuota.restoreResetNotice(applicationContext)
            }.onFailure { AppLogger.e(TAG, "Failed to restore the Orbit allowance reset note", it) }
            runCatching {
                com.ai.assistance.operit.features.orbit.OrbitComponents.restore(applicationContext)
            }.onFailure { AppLogger.e(TAG, "Failed to resume Orbit component installs", it) }
            runCatching {
                com.ai.assistance.operit.features.orbit.OrbitWeixin.restore(applicationContext)
            }.onFailure { AppLogger.e(TAG, "Failed to restore the Orbit WeChat link", it) }
            runCatching {
                com.ai.assistance.operit.features.orbit.OrbitAppUpdate.onAppStart(applicationContext)
            }.onFailure { AppLogger.e(TAG, "Failed to tell Orbit about the app update", it) }
            if (isMainAppProcess()) runCatching {
                com.ai.assistance.operit.features.orbit.OrbitCrashNotice.onAppStart(applicationContext)
            }.onFailure { AppLogger.e(TAG, "Failed to tell Orbit about the last crash", it) }
            runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.ai.assistance.operit.features.orbit.OrbitFiles.dropOldTrash(applicationContext)
                }
            }.onFailure { AppLogger.e(TAG, "Failed to remove Orbit's old trash", it) }
        }

        // Each Orbit's tasks/ copies follow its tasks; one process writes them.
        if (isMainAppProcess()) applicationScope.launch {
            runCatching { com.ai.assistance.operit.features.orbit.OrbitTaskFiles.follow(applicationContext) }
                .onFailure { if (it !is kotlinx.coroutines.CancellationException) AppLogger.e(TAG, "Orbit task copies stopped", it) }
        }

        // Other password managers can take the active Orbit's passwords and passkeys when the user moves.
        if (isMainAppProcess()) applicationScope.launch {
            runCatching { com.ai.assistance.operit.features.orbit.credentials.OrbitCxfExport.follow(applicationContext) }
                .onFailure { if (it !is kotlinx.coroutines.CancellationException) AppLogger.e(TAG, "Credential transfer listing stopped", it) }
        }

        // Recover interrupted work and pending mail from the lightweight collaboration index.
        if (isMainAppProcess()) applicationScope.launch(Dispatchers.IO) {
            runCatching {
                com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator.getInstance(applicationContext)
                    .resumeRootReports()
            }.onFailure { AppLogger.e(TAG, "Failed to load the subagent store early", it) }
        }

        applicationScope.launch {
            try {
                val prefs = RoomDatabaseBackupPreferences.getInstance(applicationContext)
                if (prefs.isDailyBackupEnabled()) {
                    RoomDatabaseBackupScheduler.ensureScheduled(applicationContext)
                } else {
                    RoomDatabaseBackupScheduler.cancelScheduled(applicationContext)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Room DB backup schedule init failed", e)
            }
        }

        // 在应用启动时尝试绑定无障碍服务提供者（解决后台绑定限制问题）
        applicationScope.launch {
            AppLogger.d(TAG, "【启动计时】开始预绑定无障碍服务提供者...")
            val bindStartTime = System.currentTimeMillis()
            try {
                val bound = com.ai.assistance.operit.data.repository.UIHierarchyManager.bindToService(this@OperitApplication)
                AppLogger.d(TAG, "【启动计时】无障碍服务预绑定完成（异步） - 结果: $bound, 耗时: ${System.currentTimeMillis() - bindStartTime}ms")
            } catch (e: Exception) {
                AppLogger.e(TAG, "无障碍服务预绑定失败", e)
            }
        }
        
        val totalTime = System.currentTimeMillis() - startTime
        AppLogger.d(TAG, "【启动计时】应用启动全部完成 - 总耗时: ${totalTime}ms")
        return null
    }

    /**
     * 实现 ImageLoaderFactory 接口
     * 让 Coil 使用我们配置的全局 ImageLoader（带有自定义超时设置）
     */
    override fun newImageLoader(): ImageLoader {
        return globalImageLoader
    }

    /**
     * 实现 WorkConfiguration.Provider 接口
     * 提供 WorkManager 的配置，确保 WorkManager 被正确初始化
     */
    override val workManagerConfiguration: WorkConfiguration
        get() = WorkConfiguration.Builder()
            .setMinimumLoggingLevel(if (BuildConfig.DEBUG) AppLogger.DEBUG else AppLogger.INFO)
            .build()

    private fun ensureWorkManagerInitialized() {
        try {
            WorkManager.getInstance(applicationContext)
        } catch (_: IllegalStateException) {
            try {
                WorkManager.initialize(applicationContext, workManagerConfiguration)
            } catch (_: IllegalStateException) {

            }
        }
    }

    private fun launchCleanOnExitCleanup() {
        applicationScope.launch {
            val cleanupStartTime = System.currentTimeMillis()
            try {
                val deletedFiles =
                    cleanDirectory(File(OperitPaths.cleanOnExitPathSdcard()), preserveRootNoMedia = true) +
                        cleanDirectory(File(cacheDir, "Operit/cleanOnExit"), preserveRootNoMedia = false)
                AppLogger.d(
                    TAG,
                    "cleanOnExit 清理完成，总计删除${deletedFiles}个文件，耗时${System.currentTimeMillis() - cleanupStartTime}ms"
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "清理临时文件失败", e)
            }
        }
    }

    private fun cleanDirectory(tempDir: File, preserveRootNoMedia: Boolean): Int {
        if (!tempDir.exists() || !tempDir.isDirectory) {
            return 0
        }
        if (preserveRootNoMedia) {
            val noMediaFile = File(tempDir, ".nomedia")
            if (!noMediaFile.exists()) {
                noMediaFile.createNewFile()
            }
        }
        AppLogger.d(TAG, "开始清理临时文件目录: ${tempDir.absolutePath}")
        val totalDeleted =
            deleteRecursively(
                rootDir = tempDir,
                file = tempDir,
                preserveRootNoMedia = preserveRootNoMedia,
                isRoot = true
            )
        AppLogger.d(TAG, "已删除${totalDeleted}个临时文件: ${tempDir.absolutePath}")
        return totalDeleted
    }

    private fun deleteRecursively(
        rootDir: File,
        file: File,
        preserveRootNoMedia: Boolean,
        isRoot: Boolean = false
    ): Int {
        var deletedCount = 0
        if (file.isDirectory) {
            val children = file.listFiles()
            children?.forEach { child ->
                deletedCount += deleteRecursively(
                    rootDir = rootDir,
                    file = child,
                    preserveRootNoMedia = preserveRootNoMedia,
                    isRoot = false
                )
            }
            if (!isRoot && file.exists()) {
                file.delete()
            }
        } else if (file.isFile) {
            val isRootNoMedia =
                preserveRootNoMedia &&
                    file.parentFile?.absolutePath == rootDir.absolutePath &&
                    file.name == ".nomedia"
            if (!isRootNoMedia && file.delete()) {
                deletedCount++
            }
        }
        return deletedCount
    }

    private fun startGlobalAIForegroundServiceIfNeeded() {
        try {
            val alwaysListeningEnabled = runBlocking {
                WakeWordPreferences(applicationContext).alwaysListeningEnabledFlow.first()
            }
            val externalHttpEnabled = runBlocking {
                ExternalHttpApiPreferences.getInstance(applicationContext).enabledFlow.first()
            }
            if ((!alwaysListeningEnabled && !externalHttpEnabled) || AIForegroundService.isRunning.get()) {
                return
            }
            val intent = Intent(this, AIForegroundService::class.java).apply {
                putExtra(AIForegroundService.EXTRA_STATE, AIForegroundService.STATE_IDLE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "按持久后台职责状态启动 AIForegroundService 失败: ${e.message}", e)
        }
    }

    /** 初始化应用语言设置 */
    private fun initializeAppLanguage() {
        try {
            // 同步获取已保存的语言设置
            val languageCode = runBlocking {
                try {
                    // 使用更安全的方式检查preferencesManager
                    val manager = runCatching { preferencesManager }.getOrNull()
                    if (manager != null) {
                        manager.getCurrentLanguage()
                    } else {
                        UserPreferencesManager.DEFAULT_LANGUAGE
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "获取语言设置失败", e)
                    UserPreferencesManager.DEFAULT_LANGUAGE
                }
            }

            AppLogger.d(TAG, "获取语言设置: $languageCode")

            // The same path as picking a language in settings. The application context then speaks
            // the saved language from start-up (text made outside an activity, such as Orbit's
            // approval cards and notifications), and keeps it after a system configuration change.
            LocaleUtils.applyAppLanguage(this, languageCode)
        } catch (e: Exception) {
            AppLogger.e(TAG, "初始化语言设置失败", e)
        }
    }

    override fun attachBaseContext(base: Context) {
        if (isEngineChildProcess()) {
            super.attachBaseContext(base)
            return
        }
        // With Orbit Proxy on, the network is guarded before anything else of the app runs (its
        // content providers start before onCreate). The proxy's own process is never guarded.
        if (currentProcessName()?.endsWith(":proxy") != true &&
            com.ai.assistance.operit.features.orbit.proxy.OrbitProxySettings.isEnabled(base)
        ) {
            com.ai.assistance.operit.features.orbit.modules.OrbitModuleText.bind(base)
            com.ai.assistance.operit.features.orbit.proxy.OrbitNet.guard()
        }
        // Records written while attaching (the language below) would otherwise find no log file and
        // mark the whole run's log as incomplete.
        AppLogger.bindContext(base)
        com.ai.assistance.operit.core.tools.defaultTool.websession.browser.configureBrowserEngineStartup()
        configureOpenMpEnvironment()
        // 在基础上下文附加前应用语言设置
        try {
            // The Application is attached before any Activity migration gate. Avoid opening the
            // main DataStore while its directory is being imported or awaiting recovery.
            val code =
                if (MigrationStateStore.isMainDataAccessAllowed(base)) {
                    LocaleUtils.getCurrentLanguage(base)
                } else {
                    LocaleUtils.LanguageCodes.AUTO
                }
            val locale = LocaleUtils.getLocaleForLanguageCode(code, base)
            val config = Configuration(base.resources.configuration)

            // 设置语言配置
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val localeList = LocaleList(locale)
                LocaleList.setDefault(localeList)
                config.setLocales(localeList)
            } else {
                config.locale = locale
                Locale.setDefault(locale)
            }

            // 使用createConfigurationContext创建新的上下文
            val context = base.createConfigurationContext(config)
            super.attachBaseContext(context)
            AppLogger.d(TAG, "成功应用基础上下文语言: $code")
        } catch (e: Exception) {
            AppLogger.e(TAG, "应用基础上下文语言失败", e)
            super.attachBaseContext(base)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // A language picked since start-up is lost when the system updates the configuration.
        LocaleUtils.reapplyInProcess(this)
        com.ai.assistance.operit.widget.OrbitListWidgets.configurationChanged()
    }

    override fun onTerminate() {
        super.onTerminate()
        if (!mainApplicationInitialized) {
            return
        }

        AppLifecycleHookPluginRegistry.dispatchAsync(
            event = AppLifecycleEvent.APPLICATION_TERMINATE,
            params = AppLifecycleHookParams(applicationContext)
        )
        
        try {
            if (AIForegroundService.isRunning.get()) {
                val intent = Intent(applicationContext, AIForegroundService::class.java)
                stopService(intent)
                AppLogger.d(TAG, "应用终止，已停止 AIForegroundService")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "终止时停止 AIForegroundService 失败: ${e.message}", e)
        }

        // 清理终端管理器和SSH连接
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Terminal.getInstance(applicationContext).destroy()
                AppLogger.d(TAG, "应用终止，已清理所有终端会话和SSH连接")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "清理终端管理器失败: ${e.message}", e)
        }
        
        // 在应用终止时关闭LocalWebServer服务器
        try {
            val webServer = LocalWebServer.getInstance(applicationContext, LocalWebServer.ServerType.WORKSPACE)
            if (webServer.isRunning()) {
                webServer.stop()
                AppLogger.d(TAG, "应用终止，已关闭本地Web服务器")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "关闭本地Web服务器失败: ${e.message}", e)
        }

        // 在应用终止时，关闭虚拟屏幕 Overlay 并断开 Shower WebSocket 连接
        try {
            VirtualDisplayOverlay.hideAll()
        } catch (e: Exception) {
            AppLogger.e(TAG, "终止时隐藏 VirtualDisplayOverlay 失败: ${e.message}", e)
        }
        try {
            ShowerController.shutdown()
        } catch (e: Exception) {
            AppLogger.e(TAG, "终止时关闭 ShowerController 失败: ${e.message}", e)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (!mainApplicationInitialized) {
            return
        }
        AppLifecycleHookPluginRegistry.dispatchAsync(
            event = AppLifecycleEvent.APPLICATION_LOW_MEMORY,
            params = AppLifecycleHookParams(applicationContext)
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MemoryDiagnostics.onTrimMemory(level)
        if (!mainApplicationInitialized) {
            return
        }
        // The phone itself is short of memory. TRIM_MEMORY_UI_HIDDEN only says the user left the app.
        @Suppress("DEPRECATION")
        if (level in TRIM_MEMORY_RUNNING_LOW until TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_BACKGROUND) {
            applicationScope.launch { ImagePoolManager.releaseMemory() }
        }
        AppLifecycleHookPluginRegistry.dispatchAsync(
            event = AppLifecycleEvent.APPLICATION_TRIM_MEMORY,
            params =
                AppLifecycleHookParams(
                    context = applicationContext,
                    extras =
                        mapOf(
                            "level" to level
                        )
                )
        )
    }
}

/** Runs the compatibility prerequisite without swallowing failure into normal initialization. */
internal inline fun runRequiredCompatibilityInitialization(
    initialize: () -> Unit,
    onFailure: (Exception) -> Unit,
): Boolean = try {
    initialize()
    true
} catch (error: Exception) {
    onFailure(error)
    false
}
