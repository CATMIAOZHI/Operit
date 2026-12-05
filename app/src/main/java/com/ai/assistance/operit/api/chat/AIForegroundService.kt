package com.ai.assistance.operit.api.chat
import com.ai.assistance.operit.pet.isReady

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.graphics.PixelFormat
import com.ai.assistance.operit.util.AppLogger
import androidx.core.app.NotificationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.graphics.drawable.IconCompat
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.speech.PersonalWakeListener
import com.ai.assistance.operit.api.speech.SpeechPrerollStore
import com.ai.assistance.operit.api.speech.SpeechService
import com.ai.assistance.operit.api.speech.SpeechServiceFactory
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import com.ai.assistance.operit.core.application.ForegroundServiceCompat
import com.ai.assistance.operit.data.preferences.ExternalHttpApiConfig
import com.ai.assistance.operit.data.preferences.ExternalHttpApiPreferences
import com.ai.assistance.operit.integrations.http.ExternalChatHttpServer
import com.ai.assistance.operit.integrations.http.ExternalChatHttpState
import com.ai.assistance.operit.services.FloatingChatService
import com.ai.assistance.operit.services.UIDebuggerService
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.WakeWordPreferences
import com.ai.assistance.operit.data.repository.WorkflowRepository
import com.ai.assistance.operit.ui.main.MainActivity
import com.ai.assistance.operit.util.WaifuMessageProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.system.exitProcess
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

private fun AudioRecordingConfiguration.tryGetClientUid(): Int? {
    return try {
        val method =
            javaClass.methods.firstOrNull { it.name == "getClientUid" && it.parameterTypes.isEmpty() }
        val value = method?.invoke(this)
        value as? Int
    } catch (_: Exception) {
        null
    }
}

private fun AudioRecordingConfiguration.tryGetClientPackageName(): String? {
    return try {
        val method =
            javaClass.methods.firstOrNull { it.name == "getClientPackageName" && it.parameterTypes.isEmpty() }
        val value = method?.invoke(this)
        value as? String
    } catch (_: Exception) {
        null
    }
}

/** 前台服务，用于在AI进行长时间处理时保持应用活跃，防止被系统杀死。 该服务不执行实际工作，仅通过显示一个持久通知来提升应用的进程优先级。 */
class AIForegroundService : Service() {

    companion object {
        private const val TAG = "AIForegroundService"
        /**
         * The external HTTP server is started and stopped here only, one step at a time: reading its
         * settings and opening or closing its socket can wait, never on the main thread.
         */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val httpLifecycle = Dispatchers.IO.limitedParallelism(1)
        private val httpScope = CoroutineScope(SupervisorJob() + httpLifecycle)
        /**
         * Saved always-listening and external HTTP (on, with a valid port) settings as last read in
         * this process, null until read once; the service's watchers keep them current while it runs.
         */
        @Volatile private var alwaysListeningSaved: Boolean? = null
        @Volatile private var externalHttpSaved: Boolean? = null
        /** Stands for an Orbit reply that is only a card or buttons, with no words. */
        private const val CARD_ONLY = "\u0001"
        private const val NOTIFICATION_ID = 1
        private const val REPLY_NOTIFICATION_ID = 2001
        private const val CHANNEL_ID = "AI_SERVICE_CHANNEL"
        /** Past the system's limit on updates per second, so the repost is not dropped. */
        private const val ORBIT_IDLE_REPOST_MS = 1_000L
        private const val REPLY_CHANNEL_ID_PREFIX = "AI_REPLY_COMPLETE_CHANNEL"
        private val REPLY_VIBRATION_PATTERN = longArrayOf(0L, 250L, 150L, 250L)

        private const val ACTION_CANCEL_CURRENT_OPERATION = "com.ai.assistance.operit.action.CANCEL_CURRENT_OPERATION"
        private const val REQUEST_CODE_CANCEL_CURRENT_OPERATION = 9002

        private const val ACTION_EXIT_APP = "com.ai.assistance.operit.action.EXIT_APP"
        private const val REQUEST_CODE_EXIT_APP = 9003

        private const val ACTION_TOGGLE_WAKE_LISTENING = "com.ai.assistance.operit.action.TOGGLE_WAKE_LISTENING"
        const val ACTION_TOGGLE_PET = "com.ai.assistance.operit.action.TOGGLE_PET"
        private const val REQUEST_CODE_TOGGLE_WAKE_LISTENING = 9006
        private const val REPLY_NOTIFICATION_TAG_PREFIX = "ai_reply:"

        private const val WAKE_RETRY_INITIAL_DELAY_MS = 650L
        private const val WAKE_RETRY_MAX_DELAY_MS = 30_000L

        private const val ACTION_SET_WAKE_LISTENING_SUSPENDED_FOR_IME =
            "com.ai.assistance.operit.action.SET_WAKE_LISTENING_SUSPENDED_FOR_IME"
        private const val EXTRA_IME_VISIBLE = "extra_ime_visible"

        private const val ACTION_SET_WAKE_LISTENING_SUSPENDED_FOR_FLOATING_FULLSCREEN =
            "com.ai.assistance.operit.action.SET_WAKE_LISTENING_SUSPENDED_FOR_FLOATING_FULLSCREEN"
        private const val EXTRA_FLOATING_FULLSCREEN_ACTIVE = "extra_floating_fullscreen_active"

        const val ACTION_PREPARE_WAKE_HANDOFF =
            "com.ai.assistance.operit.action.PREPARE_WAKE_HANDOFF"

        private const val ACTION_ENSURE_MICROPHONE_FOREGROUND =
            "com.ai.assistance.operit.action.ENSURE_MICROPHONE_FOREGROUND"
        private const val ACTION_START_OR_REFRESH_EXTERNAL_HTTP =
            "com.ai.assistance.operit.action.START_OR_REFRESH_EXTERNAL_HTTP"
        private const val ACTION_STOP_EXTERNAL_HTTP =
            "com.ai.assistance.operit.action.STOP_EXTERNAL_HTTP"
        private const val ACTION_ORBIT_TASKS =
            "com.ai.assistance.operit.action.ORBIT_TASKS"
        private const val ACTION_ORBIT_CHANNELS =
            "com.ai.assistance.operit.action.ORBIT_CHANNELS"

        /** True while Orbit runs background tasks in this service; it keeps the service up. */
        private val orbitTasksBusy = java.util.concurrent.atomic.AtomicBoolean(false)
        /** True while an Orbit message channel (WeChat) is linked; separate from [orbitTasksBusy]. */
        private val orbitChannelsBusy = java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        private var lastRequestedImeVisible: Boolean = false

        // 静态标志，用于从外部检查服务是否正在运行
        val isRunning = java.util.concurrent.atomic.AtomicBoolean(false)
        private val activeReplyNotificationTags = ConcurrentHashMap.newKeySet<String>()
        private val externalHttpStateFlow = MutableStateFlow(ExternalChatHttpState())
        val externalHttpState = externalHttpStateFlow.asStateFlow()
        
        // Intent extras keys
        const val EXTRA_CHARACTER_NAME = "extra_character_name"
        const val EXTRA_AVATAR_URI = "extra_avatar_uri"
        const val EXTRA_STATE = "extra_state"
        const val STATE_RUNNING = "running"
        const val STATE_IDLE = "idle"

        private fun buildReplyNotificationTag(chatId: String?): String {
            val suffix = chatId?.ifBlank { "default" } ?: "default"
            return "$REPLY_NOTIFICATION_TAG_PREFIX$suffix"
        }

        /** Takes away [chatId]'s reply notification once the user is looking at that chat. */
        fun cancelReplyNotification(context: Context, chatId: String) {
            val tag = buildReplyNotificationTag(chatId)
            activeReplyNotificationTags.remove(tag)
            context.getSystemService(NotificationManager::class.java)?.cancel(tag, REPLY_NOTIFICATION_ID)
        }

        private fun createMainActivityPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
            )
        }

        private fun buildReplyNotificationChannelId(
            enableSound: Boolean,
            enableVibration: Boolean
        ): String =
            when {
                enableSound && enableVibration -> "${REPLY_CHANNEL_ID_PREFIX}_sound_vibration"
                enableSound -> "${REPLY_CHANNEL_ID_PREFIX}_sound"
                enableVibration -> "${REPLY_CHANNEL_ID_PREFIX}_vibration"
                else -> "${REPLY_CHANNEL_ID_PREFIX}_silent"
            }

        private fun getReplyNotificationChannelNameRes(
            enableSound: Boolean,
            enableVibration: Boolean
        ): Int =
            when {
                enableSound && enableVibration -> R.string.service_chat_complete_reminder_sound_vibration
                enableSound -> R.string.service_chat_complete_reminder_sound
                enableVibration -> R.string.service_chat_complete_reminder_vibration
                else -> R.string.service_chat_complete_reminder
            }

        private fun ensureReplyNotificationChannel(
            context: Context,
            enableSound: Boolean,
            enableVibration: Boolean
        ): String {
            val channelId = buildReplyNotificationChannelId(enableSound, enableVibration)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return channelId
            }
            val replyChannel =
                NotificationChannel(
                    channelId,
                    context.getString(
                        getReplyNotificationChannelNameRes(
                            enableSound = enableSound,
                            enableVibration = enableVibration
                        )
                    ),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.service_notify_when_complete)
                    setSound(
                        if (enableSound) Settings.System.DEFAULT_NOTIFICATION_URI else null,
                        if (enableSound) {
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        } else {
                            null
                        }
                    )
                    enableVibration(enableVibration)
                    vibrationPattern =
                        if (enableVibration) {
                            REPLY_VIBRATION_PATTERN
                        } else {
                            longArrayOf(0L)
                        }
                }
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(replyChannel)
            return channelId
        }

        /**
         * Decodes a picture for a notification. With [maxSide] the picture is read at a reduced
         * size (a power of two at least that large), so a big photo never needs its full pixels.
         */
        internal fun loadBitmapFromUri(context: Context, uriString: String, maxSide: Int? = null): Bitmap? {
            return try {
                val sample = maxSide?.let { side ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    openPictureStream(context, uriString)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    var size = 1
                    while (bounds.outWidth / (size * 2) >= side && bounds.outHeight / (size * 2) >= side) size *= 2
                    size
                } ?: 1
                openPictureStream(context, uriString)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "从URI加载Bitmap失败: ${e.message}", e)
                null
            }
        }

        private fun openPictureStream(context: Context, uriString: String): InputStream? {
                val uri = Uri.parse(uriString)
                return when (uri.scheme) {
                        "file" -> {
                            val path = uri.path
                            if (path != null && path.startsWith("/android_asset/")) {
                                context.assets.open(path.removePrefix("/android_asset/"))
                            } else if (!path.isNullOrEmpty()) {
                                FileInputStream(path)
                            } else {
                                null
                            }
                        }
                        null -> {
                            if (uriString.startsWith("/android_asset/")) {
                                context.assets.open(uriString.removePrefix("/android_asset/"))
                            } else {
                                try {
                                    FileInputStream(uriString)
                                } catch (_: Exception) {
                                    context.contentResolver.openInputStream(uri)
                                }
                            }
                        }
                        else -> context.contentResolver.openInputStream(uri)
                    }
        }

        fun notifyReplyCompleted(
            context: Context,
            chatId: String?,
            characterName: String?,
            rawReplyContent: String?,
            avatarUri: String?,
            notifyReplyOverride: Boolean? = null
        ) {
            try {
                AppLogger.d(TAG, "检查是否需要发送会话完成通知: chatId=$chatId")

                if (ActivityLifecycleManager.getCurrentActivity() != null) {
                    AppLogger.d(TAG, "应用在前台，无需发送会话完成通知")
                    return
                }

                val appContext = context.applicationContext
                val displayPreferences = DisplayPreferencesManager.getInstance(appContext)
                // An Orbit chat follows that Orbit's own message-notification switch, under its
                // name and picture, instead of the app's reply-notification setting.
                val orbit = runCatching {
                    com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(appContext)
                        .loadedSettingsBlocking().orbitForChat(chatId)
                }.getOrNull()
                val shouldNotify = if (orbit != null) {
                    notifyReplyOverride != false && orbit.messageNotifications
                } else {
                    notifyReplyOverride ?: runBlocking { displayPreferences.enableReplyNotification.first() }
                }
                if (!shouldNotify) {
                    AppLogger.d(TAG, "回复通知已禁用，跳过发送")
                    return
                }
                val title = orbit?.name?.ifBlank { null } ?: characterName

                if (rawReplyContent.isNullOrBlank()) {
                    AppLogger.d(TAG, "回复内容为空，跳过发送回复通知: chatId=$chatId")
                    return
                }

                val enableReplyNotificationSound = runBlocking {
                    displayPreferences.enableReplyNotificationSound.first()
                }
                val enableReplyNotificationVibration = runBlocking {
                    displayPreferences.enableReplyNotificationVibration.first()
                }
                val replyChannelId =
                    ensureReplyNotificationChannel(
                        context = appContext,
                        enableSound = enableReplyNotificationSound,
                        enableVibration = enableReplyNotificationVibration
                    )

                // An Orbit reply as its chat shows it: tool steps, cards and option buttons stay out of the
                // text; one with only a card says the default line, one with nothing to say posts nothing.
                val orbitSaid = if (orbit != null) {
                    val speech = com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
                    speech.words(rawReplyContent, CARD_ONLY).ifEmpty {
                        // Only reply buttons that really show in this chat: still worth a notification.
                        val buttons = speech.optionIds(speech.of(rawReplyContent)).any {
                            com.ai.assistance.operit.features.orbit.OrbitOptions.find(appContext, it)?.chatId == chatId
                        }
                        if (buttons) CARD_ONLY else ""
                    }
                } else null
                if (orbitSaid != null && orbitSaid.isEmpty()) {
                    AppLogger.d(TAG, "Orbit 这次没有说话，跳过发送回复通知: chatId=$chatId")
                    return
                }
                val cleanedReplyContent = when (orbitSaid) {
                    null -> WaifuMessageProcessor.cleanContentForWaifu(rawReplyContent)
                    CARD_ONLY -> ""
                    else -> WaifuMessageProcessor.cleanContentForWaifu(orbitSaid)
                }
                var notificationDefaults = NotificationCompat.DEFAULT_LIGHTS
                if (enableReplyNotificationSound) {
                    notificationDefaults = notificationDefaults or NotificationCompat.DEFAULT_SOUND
                }
                if (enableReplyNotificationVibration) {
                    notificationDefaults = notificationDefaults or NotificationCompat.DEFAULT_VIBRATE
                }
                val notificationBuilder =
                    NotificationCompat.Builder(appContext, replyChannelId)
                        .setSmallIcon(if (orbit != null) R.drawable.ic_stat_orbit else com.ai.assistance.operit.core.application.AppLauncherIdentity.notificationIcon(appContext))
                        .setContentTitle(
                            title
                                ?: appContext.getString(R.string.notification_ai_reply_title)
                        )
                        .setContentText(
                            cleanedReplyContent
                                .take(100)
                                .ifEmpty {
                                    appContext.getString(R.string.notification_ai_reply_content)
                                }
                        )
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setDefaults(notificationDefaults)
                        .setCategory(NotificationCompat.CATEGORY_STATUS)
                        .setContentIntent(
                            if (orbit != null && chatId != null)
                                com.ai.assistance.operit.features.orbit.OrbitDelivery.openChatIntent(appContext, chatId, "reply-$chatId")
                            else createMainActivityPendingIntent(appContext)
                        )
                        .setAutoCancel(true)

                if (cleanedReplyContent.isNotEmpty()) {
                    notificationBuilder.setStyle(
                        NotificationCompat.BigTextStyle()
                            .bigText(cleanedReplyContent)
                            .setBigContentTitle(
                                    title
                                    ?: appContext.getString(R.string.notification_ai_reply_title)
                            )
                    )
                }

                if (orbit != null) {
                    com.ai.assistance.operit.features.orbit.OrbitNotificationIcon
                        .of(orbit) { loadBitmapFromUri(appContext, it, com.ai.assistance.operit.features.orbit.OrbitNotificationIcon.SIZE) }
                        ?.let(notificationBuilder::setLargeIcon)
                } else if (!avatarUri.isNullOrEmpty()) {
                    val bitmap = loadBitmapFromUri(appContext, avatarUri)
                    if (bitmap != null) {
                        notificationBuilder.setLargeIcon(bitmap)
                    }
                }

                val manager =
                    appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                        as NotificationManager
                val tag = buildReplyNotificationTag(chatId)
                // Building took a moment; if the app came to the front meanwhile, the chat is being read.
                if (ActivityLifecycleManager.getCurrentActivity() != null) return
                activeReplyNotificationTags.add(tag)
                manager.notify(tag, REPLY_NOTIFICATION_ID, notificationBuilder.build())
                AppLogger.d(TAG, "AI回复通知已发送: chatId=$chatId, tag=$tag")
            } catch (e: Exception) {
                AppLogger.e(TAG, "发送AI回复通知失败: ${e.message}", e)
            }
        }

        fun setWakeListeningSuspendedForIme(context: Context, imeVisible: Boolean) {
            lastRequestedImeVisible = imeVisible
            if (!isRunning.get()) return
            val intent = Intent(context, AIForegroundService::class.java).apply {
                action = ACTION_SET_WAKE_LISTENING_SUSPENDED_FOR_IME
                putExtra(EXTRA_IME_VISIBLE, imeVisible)
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to request IME wake listening suspend: ${e.message}", e)
            }
        }

        fun setWakeListeningSuspendedForFloatingFullscreen(context: Context, active: Boolean) {
            if (!isRunning.get()) return
            val intent = Intent(context, AIForegroundService::class.java).apply {
                action = ACTION_SET_WAKE_LISTENING_SUSPENDED_FOR_FLOATING_FULLSCREEN
                putExtra(EXTRA_FLOATING_FULLSCREEN_ACTIVE, active)
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                AppLogger.e(
                    TAG,
                    "Failed to request floating fullscreen wake listening suspend: ${e.message}",
                    e
                )
            }
        }

        /**
         * [stillWanted] is asked just before the service is started: a call made off the main thread
         * may finish reading settings after the app has left the screen, when it must not start.
         */
        fun ensureMicrophoneForeground(context: Context, forceStart: Boolean = false, stillWanted: () -> Boolean = { true }) {
            val appContext = context.applicationContext
            if (!forceStart && !isRunning.get() && !hasPersistentForegroundResponsibilityConfigured(appContext)) {
                return
            }
            if (!stillWanted()) return

            val intent = Intent(appContext, AIForegroundService::class.java).apply {
                action = ACTION_ENSURE_MICROPHONE_FOREGROUND
            }
            try {
                if (isRunning.get()) {
                    appContext.startService(intent)
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appContext.startForegroundService(intent)
                    } else {
                        appContext.startService(intent)
                    }
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "Failed to request microphone foreground", e)
            }
        }

        fun ensureRunningForExternalHttp(context: Context) {
            startServiceForAction(context, ACTION_START_OR_REFRESH_EXTERNAL_HTTP)
        }

        /**
         * Keeps this service in the foreground while Orbit runs its background tasks, so they are
         * not bound by the background worker limit. False when Android does not let the app start
         * a foreground service now (in the background without keep-alive or a battery exemption).
         */
        /** Why the last [holdForOrbitTasks] was refused, as the system put it; null after a start worked. */
        @Volatile
        var lastOrbitTasksRefusal: String? = null
            private set

        fun holdForOrbitTasks(context: Context): Boolean {
            val appContext = context.applicationContext
            orbitTasksBusy.set(true)
            val intent = Intent(appContext, AIForegroundService::class.java).apply { action = ACTION_ORBIT_TASKS }
            if (isRunning.get()) {
                // A running foreground service makes the app count as foreground here; a service
                // stopped a moment ago falls through to a foreground start.
                try {
                    appContext.startService(intent)
                    lastOrbitTasksRefusal = null
                    return true
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Orbit tasks: running service not reachable, starting it again", e)
                }
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent)
                } else {
                    appContext.startService(intent)
                }
                lastOrbitTasksRefusal = null
                true
            } catch (e: Exception) {
                orbitTasksBusy.set(false)
                lastOrbitTasksRefusal = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                AppLogger.w(TAG, "Orbit tasks: foreground service start refused: ${e.message}")
                false
            }
        }

        /** Orbit's tasks are done; the service stops unless something else still needs it. */
        fun releaseForOrbitTasks(context: Context) {
            if (!orbitTasksBusy.getAndSet(false) || !isRunning.get()) return
            runCatching {
                context.applicationContext.startService(
                    Intent(context.applicationContext, AIForegroundService::class.java).apply { action = ACTION_ORBIT_TASKS }
                )
            }.onFailure { AppLogger.w(TAG, "Orbit tasks: release not delivered", it) }
        }

        /**
         * Keeps this service up while an Orbit message channel is linked, so the channel keeps
         * receiving with the app in the background. False when Android refuses the start now.
         */
        fun holdForOrbitChannels(context: Context): Boolean {
            val appContext = context.applicationContext
            orbitChannelsBusy.set(true)
            val intent = Intent(appContext, AIForegroundService::class.java).apply { action = ACTION_ORBIT_CHANNELS }
            if (isRunning.get()) {
                try {
                    appContext.startService(intent)
                    return true
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Orbit channels: running service not reachable, starting it again", e)
                }
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appContext.startForegroundService(intent)
                else appContext.startService(intent)
                true
            } catch (e: Exception) {
                AppLogger.w(TAG, "Orbit channels: foreground service start refused: ${e.message}")
                false
            }
        }

        fun releaseForOrbitChannels(context: Context) {
            if (!orbitChannelsBusy.getAndSet(false) || !isRunning.get()) return
            runCatching {
                context.applicationContext.startService(
                    Intent(context.applicationContext, AIForegroundService::class.java).apply { action = ACTION_ORBIT_CHANNELS }
                )
            }.onFailure { AppLogger.w(TAG, "Orbit channels: release not delivered", it) }
        }

        fun refreshBackgroundKeepAlive(context: Context) {
            val appContext = context.applicationContext
            val keepAliveEnabled = runCatching {
                runBlocking {
                    DisplayPreferencesManager.getInstance(appContext).enableBackgroundKeepAlive.first()
                }
            }.getOrDefault(false)
            if (!keepAliveEnabled && !isRunning.get()) {
                return
            }
            val intent = Intent(appContext, AIForegroundService::class.java).apply {
                putExtra(EXTRA_STATE, STATE_IDLE)
            }
            try {
                if (isRunning.get()) {
                    appContext.startService(intent)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent)
                } else {
                    appContext.startService(intent)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to refresh background keep alive: ${e.message}", e)
            }
        }

        fun stopExternalHttp(context: Context) {
            externalHttpStateFlow.value =
                externalHttpStateFlow.value.copy(isRunning = false, lastError = null)
            if (!isRunning.get()) {
                return
            }
            startServiceForAction(context, ACTION_STOP_EXTERNAL_HTTP)
        }

        private fun startServiceForAction(context: Context, action: String) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, AIForegroundService::class.java).apply {
                this.action = action
            }
            try {
                if (isRunning.get()) {
                    appContext.startService(intent)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent)
                } else {
                    appContext.startService(intent)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to start action $action: ${e.message}", e)
            }
        }

        private fun hasPersistentForegroundResponsibilityConfigured(context: Context): Boolean {
            val appContext = context.applicationContext
            val alwaysListeningEnabled = runCatching {
                runBlocking {
                    WakeWordPreferences(appContext).alwaysListeningEnabledFlow.first()
                }
            }.getOrDefault(false)
            val backgroundKeepAliveEnabled = runCatching {
                runBlocking {
                    DisplayPreferencesManager.getInstance(appContext).enableBackgroundKeepAlive.first()
                }
            }.getOrDefault(false)
            val externalHttpEnabled = runCatching {
                ExternalHttpApiPreferences.getInstance(appContext).getConfigSync().let { config ->
                    config.enabled && ExternalHttpApiPreferences.isValidPort(config.port)
                }
            }.getOrDefault(false)
            return alwaysListeningEnabled || backgroundKeepAliveEnabled || externalHttpEnabled
        }
    }

    private fun updateWakeListeningSuspendedForIme(imeVisible: Boolean) {
        if (wakeListeningSuspendedForIme == imeVisible) return
        wakeListeningSuspendedForIme = imeVisible
        AppLogger.d(TAG, "Wake listening suspended by IME: $wakeListeningSuspendedForIme")
        applyWakeListeningState()
    }

    private fun updateWakeListeningSuspendedForExternalRecording(externalRecording: Boolean) {
        if (wakeListeningSuspendedForExternalRecording == externalRecording) return
        wakeListeningSuspendedForExternalRecording = externalRecording
        AppLogger.d(TAG, "Wake listening suspended by external recording: $wakeListeningSuspendedForExternalRecording")
        applyWakeListeningState()
    }

    private fun updateWakeListeningSuspendedForFloatingFullscreen(active: Boolean) {
        if (wakeListeningSuspendedForFloatingFullscreen == active) return
        wakeListeningSuspendedForFloatingFullscreen = active
        AppLogger.d(TAG, "Wake listening suspended by floating fullscreen: $wakeListeningSuspendedForFloatingFullscreen")
        applyWakeListeningState()
    }
    
    private fun applyWakeListeningState() {
        wakeStateApplyJob?.cancel()
        wakeStateApplyJob =
            serviceScope.launch {
                wakeStateMutex.withLock {
                    applyWakeListeningStateLocked()
                }
            }
    }

    private suspend fun applyWakeListeningStateLocked() {
        val shouldListen =
            wakeListeningEnabled &&
                !wakeListeningSuspendedForIme &&
                !wakeListeningSuspendedForExternalRecording &&
                !wakeListeningSuspendedForFloatingFullscreen

        if (shouldListen) {
            startWakeListeningLocked()
        } else {
            val shouldRelease = !wakeListeningEnabled || wakeListeningSuspendedForFloatingFullscreen
            stopWakeListeningLocked(releaseProvider = shouldRelease)
        }

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        publishNotification()
    }

    private fun startRecordingStateMonitoring() {
        if (!wakeListeningEnabled) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (audioRecordingCallback != null) return

        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = am

        val callback =
            object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                    val isWakeListeningRunning =
                        wakeListeningMicActiveForRecordingDetection ||
                            wakeListeningJob?.isActive == true ||
                            personalWakeJob?.isActive == true
                    val myUid = Process.myUid()
                    val myPackageName = packageName

                    fun isExternalConfig(cfg: AudioRecordingConfiguration): Boolean {
                        val uid = cfg.tryGetClientUid()
                        if (uid != null && uid > 0) {
                            if (uid == myUid) return false
                            if (uid < Process.FIRST_APPLICATION_UID) {
                                return false
                            }

                            val pkg = cfg.tryGetClientPackageName()?.takeIf { it.isNotBlank() }
                            if (pkg != null) {
                                return pkg != myPackageName
                            }

                            return true
                        }

                        val pkg = cfg.tryGetClientPackageName()?.takeIf { it.isNotBlank() }
                        if (uid == null || uid <= 0) {
                            if (isWakeListeningRunning) return false
                            if (pkg != null) return pkg != myPackageName
                            return true
                        }

                        return false
                    }

                    val hasExternal = configs.any(::isExternalConfig)

                    if (hasExternal != wakeListeningSuspendedForExternalRecording) {
                        val summary =
                            configs.mapIndexed { idx, cfg ->
                                val uid = cfg.tryGetClientUid()
                                val pkg = cfg.tryGetClientPackageName()
                                val hasUidMethod = cfg.javaClass.methods.any { it.name == "getClientUid" && it.parameterTypes.isEmpty() }
                                val hasPkgMethod = cfg.javaClass.methods.any { it.name == "getClientPackageName" && it.parameterTypes.isEmpty() }
                                val raw = try {
                                    cfg.toString().replace('\n', ' ').replace('\r', ' ')
                                } catch (_: Exception) {
                                    ""
                                }
                                val rawShort = if (raw.length > 220) raw.substring(0, 220) else raw
                                "#$idx uid=${uid ?: "?"},pkg=${pkg ?: "?"},mUid=$hasUidMethod,mPkg=$hasPkgMethod cfg=$rawShort"
                            }.joinToString(" | ")
                        AppLogger.d(
                            TAG,
                            "Recording configs changed: wakeRunning=$isWakeListeningRunning micFlag=$wakeListeningMicActiveForRecordingDetection external=$hasExternal count=${configs.size} configs=[$summary]"
                        )
                    }

                    updateWakeListeningSuspendedForExternalRecording(hasExternal)
                }
            }
        audioRecordingCallback = callback

        try {
            am.registerAudioRecordingCallback(callback, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to register recording callback: ${e.message}", e)
            audioRecordingCallback = null
            audioManager = null
            return
        }

        try {
            val configs = am.activeRecordingConfigurations
            val isWakeListeningRunning =
                wakeListeningMicActiveForRecordingDetection ||
                    wakeListeningJob?.isActive == true ||
                    personalWakeJob?.isActive == true
            val myUid = Process.myUid()
            val myPackageName = packageName

            fun isExternalConfig(cfg: AudioRecordingConfiguration): Boolean {
                val uid = cfg.tryGetClientUid()
                if (uid != null && uid > 0) {
                    if (uid == myUid) return false
                    if (uid < Process.FIRST_APPLICATION_UID) {
                        return false
                    }

                    val pkg = cfg.tryGetClientPackageName()?.takeIf { it.isNotBlank() }
                    if (pkg != null) {
                        return pkg != myPackageName
                    }

                    return true
                }

                val pkg = cfg.tryGetClientPackageName()?.takeIf { it.isNotBlank() }
                if (uid == null || uid <= 0) {
                    if (isWakeListeningRunning) return false
                    if (pkg != null) return pkg != myPackageName
                    return true
                }

                return false
            }

            val hasExternal = configs.any(::isExternalConfig)
            updateWakeListeningSuspendedForExternalRecording(hasExternal)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to read active recording configs: ${e.message}", e)
        }
    }

    private fun stopRecordingStateMonitoring() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val am = audioManager
        val callback = audioRecordingCallback

        if (am != null && callback != null) {
            try {
                am.unregisterAudioRecordingCallback(callback)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to unregister recording callback: ${e.message}", e)
            }
        }

        audioRecordingCallback = null
        audioManager = null
        wakeListeningSuspendedForExternalRecording = false
    }
    
    // 存储通知信息
    private var characterName: String? = null
    private var avatarUri: String? = null
    private var isAiBusy: Boolean = false
    /** The running Orbit and what it is doing; while set, the ongoing notification speaks as it. */
    @Volatile private var orbitNotice: Pair<com.ai.assistance.operit.data.preferences.OrbitProfile,
        com.ai.assistance.operit.ui.features.orbit.OrbitLiveActivity>? = null
    /** The running Orbit's picture for that notification, read once per picture. */
    @Volatile private var orbitNoticeIcon: Pair<String, Bitmap?>? = null
    /** Resources in the app's chosen language, read off the main thread when the notice changes. */
    @Volatile private var orbitNoticeText: Context? = null
    /** The extra post of the idle notice after work ends; see observeOrbitNotice. */
    private var orbitIdleRepost: Job? = null
    @Volatile
    private var hideRuntimeTaskViewEnabled: Boolean = false
    @Volatile
    private var backgroundKeepAliveEnabled: Boolean = false
    @Volatile private var backgroundKeepAliveLoaded: Boolean = false
    /** The id of the last start this service was handed; a stop decided earlier must not undo a newer start. */
    @Volatile private var latestStartId = 0
    /** Set first thing in [onDestroy]: a server start still queued then does not open a socket. */
    @Volatile private var destroyed = false
    /** The foreground types this service holds now beyond data sync (Android 14 and up tells them apart). */
    @Volatile private var foregroundSpecialUse = false
    @Volatile private var foregroundMicrophone = false
    @Volatile
    private var lastAppliedRuntimeTaskViewHidden: Boolean? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val chatRuntimeHolder by lazy { ChatRuntimeHolder.getInstance(applicationContext) }
    private val wakePrefs by lazy { WakeWordPreferences(applicationContext) }
    @Volatile
    private var wakeSpeechProvider: SpeechService? = null
    private val workflowRepository by lazy { WorkflowRepository(applicationContext) }
    private val externalHttpPreferences by lazy { ExternalHttpApiPreferences.getInstance(applicationContext) }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var keepAliveOverlayView: View? = null
    private var keepAliveOverlayPermissionLogged = false

    private var wakeMonitorJob: Job? = null
    private var externalHttpMonitorJob: Job? = null
    private var wakeListeningJob: Job? = null
    private var wakeResumeJob: Job? = null

    private val wakeStateMutex = Mutex()
    private var wakeStateApplyJob: Job? = null
    private var wakeStateRetryJob: Job? = null
    /** Backs off so a missing speech model is not re-requested on every wake tick. */
    private var wakeRetryDelayMs = WAKE_RETRY_INITIAL_DELAY_MS

    private var personalWakeJob: Job? = null
    private var personalWakeListener: PersonalWakeListener? = null

    @Volatile
    private var currentWakePhrase: String = WakeWordPreferences.DEFAULT_WAKE_PHRASE

    @Volatile
    private var wakePhraseRegexEnabled: Boolean = WakeWordPreferences.DEFAULT_WAKE_PHRASE_REGEX_ENABLED

    @Volatile
    private var wakeRecognitionMode: WakeWordPreferences.WakeRecognitionMode = WakeWordPreferences.WakeRecognitionMode.STT

    @Volatile
    private var personalWakeTemplates: List<FloatArray> = emptyList()

    @Volatile
    private var wakeListeningEnabled: Boolean = false

    @Volatile
    private var wakeListeningMicActiveForRecordingDetection: Boolean = false

    @Volatile
    private var wakeListeningSuspendedForIme: Boolean = false

    @Volatile
    private var wakeListeningSuspendedForExternalRecording: Boolean = false

    @Volatile
    private var wakeListeningSuspendedForFloatingFullscreen: Boolean = false

    private var audioManager: AudioManager? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var externalHttpServer: ExternalChatHttpServer? = null
    private var externalHttpCurrentPort: Int? = null

    private var lastWakeTriggerAtMs: Long = 0L

    @Volatile
    private var pendingWakeTriggeredAtMs: Long = 0L

    @Volatile
    private var wakeHandoffPending: Boolean = false

    @Volatile
    private var wakeStopInProgress: Boolean = false

    private var lastSpeechWorkflowCheckAtMs: Long = 0L

    private fun ensureWakeSpeechProvider(): SpeechService {
        val existing = wakeSpeechProvider
        if (existing != null) return existing
        return SpeechServiceFactory.createWakeSpeechService(applicationContext).also {
            wakeSpeechProvider = it
        }
    }

    private fun releaseWakeSpeechProvider() {
        val provider = wakeSpeechProvider ?: return
        wakeSpeechProvider = null
        try {
            provider.shutdown()
        } catch (_: Exception) {
        }
    }

    /** On [httpLifecycle] only. */
    private fun startOrRefreshExternalHttpServer(
        config: ExternalHttpApiConfig = externalHttpPreferences.getConfigSync(),
        /** The start this answers, for the stop when the API is off or cannot start. */
        startId: Int = latestStartId,
    ) {
        if (destroyed) return
        if (!config.enabled) {
            AppLogger.i(TAG, "External HTTP API disabled, stopping runtime")
            stopExternalHttpServer(portOverride = config.port, lastError = null)
            stopSelfIfIdle(ignoreAppForeground = true, startId = startId)
            return
        }

        if (!ExternalHttpApiPreferences.isValidPort(config.port)) {
            val message = "Invalid port: ${config.port}"
            AppLogger.w(TAG, message)
            stopExternalHttpServer(portOverride = config.port, lastError = message)
            stopSelfIfIdle(ignoreAppForeground = true, startId = startId)
            return
        }
        // The API keeps the service: its foreground type first (Android 14 and up; done once).
        holdSpecialUseForExternalHttp()

        if (externalHttpServer != null && externalHttpCurrentPort == config.port) {
            updateExternalHttpState(
                ExternalChatHttpState(
                    isRunning = true,
                    port = config.port,
                    lastError = null
                )
            )
            return
        }

        stopExternalHttpServer()

        try {
            val newServer = ExternalChatHttpServer(applicationContext, externalHttpPreferences, serviceScope)
            newServer.startServer()
            externalHttpServer = newServer
            externalHttpCurrentPort = config.port
            updateExternalHttpState(
                ExternalChatHttpState(
                    isRunning = true,
                    port = config.port,
                    lastError = null
                )
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to start external HTTP server", e)
            stopExternalHttpServer(
                portOverride = config.port,
                lastError = e.message ?: "Failed to start server"
            )
            stopSelfIfIdle(ignoreAppForeground = true, startId = startId)
        }
    }

    /** On [httpLifecycle] only (and at the app's exit, when the process ends right after). */
    private fun stopExternalHttpServer(portOverride: Int? = null, lastError: String? = null) {
        runCatching {
            externalHttpServer?.stopServer()
        }.onFailure { error ->
            AppLogger.e(TAG, "Failed to stop external HTTP server", error)
        }

        val stoppedPort = portOverride ?: externalHttpCurrentPort ?: externalHttpStateFlow.value.port
        externalHttpServer = null
        externalHttpCurrentPort = null
        updateExternalHttpState(
            ExternalChatHttpState(
                isRunning = false,
                port = stoppedPort,
                lastError = lastError
            )
        )
    }

    private fun updateExternalHttpState(
        newState: ExternalChatHttpState,
        refreshNotification: Boolean = true
    ) {
        externalHttpStateFlow.value = newState
        if (refreshNotification) {
            refreshServiceNotification()
        }
    }

    private fun refreshServiceNotification() {
        if (!isRunning.get()) {
            return
        }
        publishNotification()
    }

    private val notificationLock = Any()

    /**
     * Draws and posts the ongoing notification in one step, so a notice drawn from older state can
     * never be posted after a newer one (an Orbit paused while another thread was drawing).
     */
    private fun publishNotification() {
        synchronized(notificationLock) {
            com.ai.assistance.operit.core.application.CompanionNotification.update(this@AIForegroundService, createNotification())
        }
    }

    private fun isExternalHttpEnabledNow(): Boolean {
        externalHttpSaved?.let { return it }
        return runCatching {
            externalHttpPreferences.getConfigSync().let { config ->
                config.enabled && ExternalHttpApiPreferences.isValidPort(config.port)
            }
        }.getOrDefault(false).also { externalHttpSaved = it }
    }

    /** Something known in memory keeps the service (work running, a setting already read as on). */
    private fun keptInMemory(ignoreAppForeground: Boolean): Boolean {
        // The persisted keep-alive setting may differ from the field's bootstrap value.
        if (!backgroundKeepAliveLoaded) return true
        if (isAiBusy || orbitTasksBusy.get() || orbitChannelsBusy.get() || wakeListeningEnabled ||
            backgroundKeepAliveEnabled || externalHttpStateFlow.value.isRunning ||
            alwaysListeningSaved == true || externalHttpSaved == true) {
            return true
        }
        return !ignoreAppForeground && ActivityLifecycleManager.getCurrentActivity() != null
    }

    /**
     * Stops the service when nothing needs it. Never waits on saved settings: when one is not read
     * yet it is read in the background and the check is made again then. True only when it stopped
     * the service here and now. [startId] is the start this check answers: the stop is refused once
     * a newer start reached the service, which then decides for itself.
     */
    private fun stopSelfIfIdle(ignoreAppForeground: Boolean = false, startId: Int = latestStartId): Boolean {
        if (keptInMemory(ignoreAppForeground)) return false
        if (alwaysListeningSaved == null || externalHttpSaved == null) {
            serviceScope.launch {
                if (alwaysListeningSaved == null) {
                    alwaysListeningSaved = runCatching { wakePrefs.alwaysListeningEnabledFlow.first() }.getOrNull()
                }
                if (externalHttpSaved == null) {
                    externalHttpSaved = runCatching {
                        val config = externalHttpPreferences.getConfig()
                        config.enabled && ExternalHttpApiPreferences.isValidPort(config.port)
                    }.getOrNull()
                }
                // An unreadable setting keeps the service, as one read as on would.
                if (alwaysListeningSaved == null || externalHttpSaved == null) return@launch
                withContext(Dispatchers.Main) { stopNowIfStillIdle(ignoreAppForeground, startId) }
            }
            return false
        }
        return stopNowIfStillIdle(ignoreAppForeground, startId)
    }

    private fun stopNowIfStillIdle(ignoreAppForeground: Boolean, startId: Int): Boolean {
        if (keptInMemory(ignoreAppForeground)) return false
        if (!stopSelfResult(startId)) return false
        AppLogger.d(TAG, "No active foreground responsibilities, stopping AIForegroundService")
        com.ai.assistance.operit.core.application.CompanionNotification.release(this)
        return true
    }

    override fun onCreate() {
        super.onCreate()
        isRunning.set(true)
        // Global migration gate: if a migration is pending or was interrupted, do NOT initialize
        // the application (WorkManager, DataStore, repositories, background coroutines). Stop the
        // service and exit the process so the next cold start routes through MainActivity, which
        // drives the migration or recovery surface. This prevents a sticky service restored by
        // Android from starting background writers before the migration completes.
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
        wakeListeningSuspendedForIme = lastRequestedImeVisible
        AppLogger.d(TAG, "AI 前台服务创建。")
        createNotificationChannel()
        val notification = createNotification()
        com.ai.assistance.operit.core.application.CompanionNotification.startForeground(
            service = this,
            notificationId = NOTIFICATION_ID,
            notification = notification,
            types = ForegroundServiceCompat.buildTypes(
                dataSync = true,
                // As known in memory, never waited on: the external HTTP watcher adds the type once it
                // reads the setting on (see [holdSpecialUseForExternalHttp]).
                specialUse = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    externalHttpSaved == true).also { foregroundSpecialUse = it }
            )
        )
        observeRuntimeTaskViewPreference()
        serviceScope.launch {
            com.ai.assistance.operit.pet.PetPreferences.get(this@AIForegroundService).enabled.collect {
                publishNotification()
            }
        }
        observeBackgroundKeepAlivePreference()
        observeLauncherIdentity()
        observeChatRuntimeStats()
        observeOrbitNotice()
        startWakeMonitoring()
        startExternalHttpMonitoring()
        AppLogger.d(TAG, "AI 前台服务已启动。")
    }

    /**
     * While an Orbit runs, the ongoing notification shows it like a contact: its name, its picture
     * and what it is doing, instead of the app's session and tool counts.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeOrbitNotice() {
        val app = applicationContext
        serviceScope.launch(Dispatchers.Default) {
            runCatching {
                val orbitNotices = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(app).settingsFlow
                    .map { settings -> settings.active?.takeUnless { it.deleting } }
                    .distinctUntilChanged()
                    .flatMapLatest { orbit ->
                        if (orbit == null) flowOf(null)
                        else com.ai.assistance.operit.ui.features.orbit.orbitActivityFlow(app, orbit.id, orbit.talkChatIds, null)
                            .map { orbit to it }
                    }
                // A new app language redraws the words too.
                val language = com.ai.assistance.operit.data.preferences.UserPreferencesManager.getInstance(app)
                    .appLanguage.distinctUntilChanged()
                combine(orbitNotices, language) { notice, _ -> notice }
                    .collect { notice ->
                        orbitNoticeText = runCatching { com.ai.assistance.operit.util.LocaleUtils.getLocalizedContext(app) }.getOrNull()
                        notice?.first?.let { orbit ->
                            // Any change to the Orbit (picture, colours, name) redraws the icon; that is rare.
                            val key = "${orbit.id}|${orbit.hashCode()}"
                            if (orbitNoticeIcon?.first != key) {
                                orbitNoticeIcon = key to com.ai.assistance.operit.features.orbit.OrbitNotificationIcon.of(orbit) {
                                    loadBitmapFromUri(app, it, com.ai.assistance.operit.features.orbit.OrbitNotificationIcon.SIZE)
                                }
                            }
                        }
                        val wasLive = orbitNotice?.second?.label != null
                        orbitNotice = notice
                        if (isRunning.get()) publishNotification()
                        // Back to idle after work: the system drops updates that come too fast, and a
                        // lost one would leave the island up. Posted once more after a moment; a later
                        // idle update keeps that repost, and only work starting again drops it.
                        val idle = notice?.second?.label == null
                        if (!idle) orbitIdleRepost?.cancel()
                        else if (wasLive && Build.VERSION.SDK_INT >= 36) {
                            orbitIdleRepost?.cancel()
                            orbitIdleRepost = serviceScope.launch {
                                delay(ORBIT_IDLE_REPOST_MS)
                                if (isRunning.get() && orbitNotice?.second?.label == null) publishNotification()
                            }
                        }
                    }
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; AppLogger.w(TAG, "Orbit notice stopped", it) }
        }
    }

    private fun observeRuntimeTaskViewPreference() {
        serviceScope.launch {
            try {
                DisplayPreferencesManager
                    .getInstance(applicationContext)
                    .hideRuntimeTaskView
                    .collectLatest { enabled ->
                        hideRuntimeTaskViewEnabled = enabled
                        updateRuntimeTaskViewVisibility()
                    }
            } catch (e: Exception) {
                AppLogger.e(TAG, "监听运行时任务视图隐藏设置失败: ${e.message}", e)
            }
        }
    }

    /** The home-screen name and icon were switched in settings: the ongoing notification follows. */
    private fun observeLauncherIdentity() {
        serviceScope.launch {
            com.ai.assistance.operit.core.application.AppLauncherIdentity.known
                .filterNotNull()
                .distinctUntilChanged()
                .collect { refreshServiceNotification() }
        }
    }

    private fun observeBackgroundKeepAlivePreference() {
        serviceScope.launch {
            try {
                DisplayPreferencesManager
                    .getInstance(applicationContext)
                    .enableBackgroundKeepAlive
                    .collectLatest { enabled ->
                        backgroundKeepAliveEnabled = enabled
                        backgroundKeepAliveLoaded = true
                        updateKeepAliveOverlayVisibility()
                        if (enabled) {
                            refreshServiceNotification()
                        } else {
                            stopSelfIfIdle(ignoreAppForeground = true)
                        }
                    }
            } catch (e: Exception) {
                AppLogger.e(TAG, "监听后台保活设置失败: ${e.message}", e)
                backgroundKeepAliveLoaded = true
                stopSelfIfIdle()
            }
        }
    }

    private fun updateAiBusyState(isBusy: Boolean) {
        isAiBusy = isBusy
        updateRuntimeTaskViewVisibility()
    }

    private fun updateRuntimeTaskViewVisibility() {
        val shouldHide = hideRuntimeTaskViewEnabled && isAiBusy
        if (lastAppliedRuntimeTaskViewHidden == shouldHide) return

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return

        try {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val appTasks = activityManager?.appTasks.orEmpty()
            if (appTasks.isEmpty()) {
                AppLogger.d(TAG, "更新运行时任务视图隐藏状态时未找到任务: hidden=$shouldHide")
                return
            }
            appTasks.forEach { task ->
                try {
                    task.setExcludeFromRecents(shouldHide)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "设置任务最近任务可见性失败: hidden=$shouldHide", e)
                }
            }
            lastAppliedRuntimeTaskViewHidden = shouldHide
            AppLogger.d(TAG, "运行时任务视图隐藏状态已更新: hidden=$shouldHide, taskCount=${appTasks.size}")
        } catch (e: Exception) {
            AppLogger.e(TAG, "更新运行时任务视图隐藏状态失败: hidden=$shouldHide", e)
        }
    }

    private fun observeChatRuntimeStats() {
        serviceScope.launch {
            combine(
                chatRuntimeHolder.activeConversationCount,
                chatRuntimeHolder.currentSessionToolCount
            ) { _, _ ->
                Unit
            }.collect {
                if (!isRunning.get()) return@collect
                // The Orbit notice shows no counts; it is refreshed by its own observer.
                if (orbitNotice != null) return@collect
                publishNotification()
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun isAlwaysListeningEnabledNow(): Boolean {
        alwaysListeningSaved?.let { return it }
        return try {
            runBlocking { wakePrefs.alwaysListeningEnabledFlow.first() }.also { alwaysListeningSaved = it }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun tryPromoteToMicrophoneForeground(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (!hasRecordAudioPermission()) return false

        var waitedMs = 0L
        while (waitedMs < 3500L && ActivityLifecycleManager.getCurrentActivity() == null) {
            delay(150)
            waitedMs += 150
        }

        if (ActivityLifecycleManager.getCurrentActivity() == null) {
            AppLogger.w(TAG, "promote microphone foreground skipped: app not in foreground")
            return false
        }

        return try {
            setForegroundTypes(microphone = true)
            true
        } catch (e: SecurityException) {
            AppLogger.e(TAG, "promote microphone foreground failed: ${e.message}", e)
            false
        }
    }

    /**
     * Gives the service the foreground types asked for, keeping the others it holds (types given
     * to startForeground replace the ones before). Read, given and recorded in one step, so a
     * microphone promotion and the external HTTP type never undo each other. Throws when refused;
     * the types held then stay as they were.
     */
    private fun setForegroundTypes(microphone: Boolean? = null, specialUse: Boolean? = null) {
        synchronized(notificationLock) {
            // Destroyed meanwhile: its notification is released, and must not be taken up again.
            if (destroyed) return
            val withMicrophone = microphone ?: foregroundMicrophone
            val withSpecialUse = specialUse ?: foregroundSpecialUse
            com.ai.assistance.operit.core.application.CompanionNotification.startForeground(
                service = this,
                notificationId = NOTIFICATION_ID,
                notification = createNotification(),
                types = ForegroundServiceCompat.buildTypes(dataSync = true, microphone = withMicrophone, specialUse = withSpecialUse),
            )
            foregroundMicrophone = withMicrophone
            foregroundSpecialUse = withSpecialUse
        }
    }

    /**
     * Android 14 and up: the external HTTP API keeps the service as a special-use foreground
     * service. The service may have started before its setting was read; the type is added then,
     * off the main thread, keeping the ones it holds.
     */
    private fun holdSpecialUseForExternalHttp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || foregroundSpecialUse || destroyed) return
        try {
            setForegroundTypes(specialUse = true)
        } catch (e: Exception) {
            // Refused (the microphone type it keeps may need the app on screen): the service runs on
            // with the types it has, and the next start of the API tries again.
            AppLogger.w(TAG, "Could not add the external HTTP foreground type", e)
        }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // "Follow the system" keeps the same saved setting while the phone's language changes.
        if (orbitNotice == null) return
        serviceScope.launch {
            orbitNoticeText = runCatching { com.ai.assistance.operit.util.LocaleUtils.getLocalizedContext(applicationContext) }.getOrNull()
            if (isRunning.get()) publishNotification()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_TOGGLE_PET) {
            val preferences = com.ai.assistance.operit.pet.PetPreferences.get(this)
            val enabled = !preferences.enabled.value
            preferences.setEnabled(enabled)
            val settings = preferences.settings.value
            if (enabled && settings.isReady && android.provider.Settings.canDrawOverlays(this) &&
                (settings.overlay || (preferences.usePetEntry.value &&
                    com.ai.assistance.operit.pet.FloatingPetEntry.mode.value == com.ai.assistance.operit.pet.FloatingPetEntryMode.PET_DISABLED))) {
                try {
                    // Run directly in the notification action, while its background-start exemption applies.
                    if (!settings.overlay) {
                        com.ai.assistance.operit.pet.FloatingPetEntry.mode.value = com.ai.assistance.operit.pet.FloatingPetEntryMode.PET
                    }
                    androidx.core.content.ContextCompat.startForegroundService(
                        this, Intent(this, com.ai.assistance.operit.pet.PetCompanionService::class.java),
                    )
                } catch (error: RuntimeException) {
                    AppLogger.e(TAG, "Unable to enable pet from notification", error)
                    preferences.setEnabled(false)
                    android.widget.Toast.makeText(this, R.string.pet_overlay_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
            publishNotification()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_EXIT_APP) {
            isRunning.set(false)
            updateAiBusyState(false)

            try {
                AIMessageManager.cancelCurrentOperation()
            } catch (e: Exception) {
                AppLogger.e(TAG, "退出时取消当前AI任务失败: ${e.message}", e)
            }

            try {
                stopService(Intent(this, FloatingChatService::class.java))
            } catch (e: Exception) {
                AppLogger.e(TAG, "退出时停止 FloatingChatService 失败: ${e.message}", e)
            }

            try {
                stopService(Intent(this, UIDebuggerService::class.java))
            } catch (e: Exception) {
                AppLogger.e(TAG, "退出时停止 UIDebuggerService 失败: ${e.message}", e)
            }

            stopExternalHttpServer(lastError = null)

            try {
                val activity = ActivityLifecycleManager.getCurrentActivity()
                activity?.runOnUiThread {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        activity.finishAndRemoveTask()
                    } else {
                        activity.finish()
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "退出时关闭前台界面失败: ${e.message}", e)
            }

            try {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.cancel(NOTIFICATION_ID)
                activeReplyNotificationTags.forEach { tag ->
                    manager.cancel(tag, REPLY_NOTIFICATION_ID)
                }
                activeReplyNotificationTags.clear()
                manager.cancel(REPLY_NOTIFICATION_ID)
            } catch (e: Exception) {
                AppLogger.e(TAG, "退出时取消通知失败: ${e.message}", e)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                @Suppress("DEPRECATION")
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }

            stopSelf()
            Process.killProcess(Process.myPid())
            exitProcess(0)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_ENSURE_MICROPHONE_FOREGROUND) {
            serviceScope.launch {
                try {
                    tryPromoteToMicrophoneForeground()
                } catch (e: Exception) {
                    AppLogger.w(TAG, "ensure microphone foreground failed", e)
                }
                // Sent each time the app comes back to the screen; the idle check never waits on storage.
                withContext(Dispatchers.Main) { stopSelfIfIdle(ignoreAppForeground = true, startId = startId) }
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_ORBIT_TASKS) {
            if (!orbitTasksBusy.get()) stopSelfIfIdle(ignoreAppForeground = true)
            return if (externalHttpWantedQuick()) START_STICKY else START_NOT_STICKY
        }

        if (intent?.action == ACTION_ORBIT_CHANNELS) {
            if (!orbitChannelsBusy.get()) stopSelfIfIdle(ignoreAppForeground = true)
            // A linked channel wants the service back if the system stops it; the app reconnects on start.
            return if (orbitChannelsBusy.get() || externalHttpWantedQuick()) START_STICKY else START_NOT_STICKY
        }

        if (intent?.action == ACTION_START_OR_REFRESH_EXTERNAL_HTTP || intent == null) {
            httpScope.launch { startOrRefreshExternalHttpServer(startId = startId) }
            // Asked to run the API (or brought back by the system): kept sticky; when it turns out off,
            // the service stops itself once nothing else needs it.
            return START_STICKY
        }

        if (intent?.action == ACTION_STOP_EXTERNAL_HTTP) {
            httpScope.launch {
                val configuredPort = runCatching { externalHttpPreferences.getPort() }.getOrNull()
                stopExternalHttpServer(portOverride = configuredPort, lastError = null)
                stopSelfIfIdle(ignoreAppForeground = true, startId = startId)
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_TOGGLE_WAKE_LISTENING) {
            AppLogger.d(TAG, "收到 ACTION_TOGGLE_WAKE_LISTENING")
            serviceScope.launch {
                try {
                    val current = wakePrefs.alwaysListeningEnabledFlow.first()
                    AppLogger.d(TAG, "切换唤醒监听: $current -> ${!current}")
                    wakePrefs.saveAlwaysListeningEnabled(!current)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "切换唤醒监听失败: ${e.message}", e)
                }

                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                publishNotification()
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SET_WAKE_LISTENING_SUSPENDED_FOR_IME) {
            val imeVisible = intent.getBooleanExtra(EXTRA_IME_VISIBLE, false)
            updateWakeListeningSuspendedForIme(imeVisible)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SET_WAKE_LISTENING_SUSPENDED_FOR_FLOATING_FULLSCREEN) {
            val active = intent.getBooleanExtra(EXTRA_FLOATING_FULLSCREEN_ACTIVE, false)
            updateWakeListeningSuspendedForFloatingFullscreen(active)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_PREPARE_WAKE_HANDOFF) {
            val now = System.currentTimeMillis()
            val triggeredAt = pendingWakeTriggeredAtMs
            if (triggeredAt > 0L && wakeHandoffPending) {
                val elapsedMs = (now - triggeredAt).coerceAtLeast(0L)
                val dynamicMarginMs = (elapsedMs / 4L).coerceIn(150L, 650L)
                val windowMs = (elapsedMs + dynamicMarginMs).coerceIn(200L, 2500L)
                AppLogger.d(
                    TAG,
                    "Wake handoff prepare: elapsedMs=$elapsedMs, marginMs=$dynamicMarginMs, captureWindowMs=$windowMs"
                )
                SpeechPrerollStore.capturePending(windowMs = windowMs.toInt())
                SpeechPrerollStore.armPending()

                if (!wakeStopInProgress) {
                    wakeStopInProgress = true
                    serviceScope.launch {
                        try {
                            stopWakeListening(releaseProvider = true)
                        } finally {
                            wakeStopInProgress = false
                            wakeHandoffPending = false
                            pendingWakeTriggeredAtMs = 0L
                            SpeechPrerollStore.clearPendingWakePhrase()
                        }
                    }
                }
            } else {
                AppLogger.d(TAG, "Wake handoff prepare ignored: pending=$wakeHandoffPending, triggeredAt=$triggeredAt")
            }
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_CANCEL_CURRENT_OPERATION) {
            try {
                AIMessageManager.cancelCurrentOperation()
                // 立即刷新通知状态（真正的状态重置由 EnhancedAIService.cancelConversation/stopAiService 完成）
                updateAiBusyState(false)
            } catch (e: Exception) {
                AppLogger.e(TAG, "取消当前AI任务失败: ${e.message}", e)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            publishNotification()
            return START_NOT_STICKY
        }

        // 从Intent中提取通知信息
        intent?.let {
            characterName = it.getStringExtra(EXTRA_CHARACTER_NAME)
            avatarUri = it.getStringExtra(EXTRA_AVATAR_URI)
            AppLogger.d(TAG, "收到通知数据 - 角色: $characterName, 头像: $avatarUri")

            val state = it.getStringExtra(EXTRA_STATE)
            if (state != null) {
                updateAiBusyState(state == STATE_RUNNING)
                if (!isAiBusy && stopSelfIfIdle(ignoreAppForeground = true)) {
                    AppLogger.d(TAG, "服务进入空闲且无持久后台职责，停止前台服务并移除通知")
                    return START_NOT_STICKY
                }
                publishNotification()
            }
        }
        
        // 当 External HTTP 处于启用状态时，使用 START_STICKY 提高后台保活强度；
        // 其他场景仍由 EnhancedAIService 与前台交互精确控制生命周期。
        return if (externalHttpWantedQuick()) START_STICKY else START_NOT_STICKY
    }

    /**
     * Whether the external HTTP API is wanted, from memory only (no wait on storage on the main
     * thread). Not read yet: yes, so a killed service comes back; one that is not needed then stops.
     */
    private fun externalHttpWantedQuick(): Boolean = externalHttpSaved ?: true

    override fun onDestroy() {
        destroyed = true
        // Settings can change while no service runs to watch them: the next one reads them again.
        alwaysListeningSaved = null
        externalHttpSaved = null
        // Under the lock a type update holds: one waiting on it then sees the service destroyed.
        synchronized(notificationLock) {
            com.ai.assistance.operit.core.application.CompanionNotification.release(this)
        }
        // After any start or stop still queued; closing the socket can wait, not on the main thread.
        httpScope.launch {
            val stoppedPort = externalHttpCurrentPort ?: externalHttpStateFlow.value.port
            runCatching { externalHttpServer?.stopServer() }
                .onFailure { error -> AppLogger.e(TAG, "Failed to stop external HTTP server", error) }
            externalHttpServer = null
            externalHttpCurrentPort = null
            updateExternalHttpState(
                ExternalChatHttpState(isRunning = false, port = stoppedPort, lastError = null),
                refreshNotification = false
            )
        }
        super.onDestroy()
        isRunning.set(false)
        updateAiBusyState(false)
        hideKeepAliveOverlay()
        stopWakeMonitoring()
        AppLogger.d(TAG, "AI 前台服务已销毁。")
    }

    override fun onBind(intent: Intent?): IBinder? {
        // 该服务是启动服务，不提供绑定功能。
        return null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channelName = getString(R.string.service_channel_name)
            val serviceChannel =
                    NotificationChannel(
                            CHANNEL_ID,
                            channelName,
                            NotificationManager.IMPORTANCE_LOW // 低重要性，避免打扰用户
                    )
                    .apply {
                        description = getString(R.string.service_channel_description)
                    }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun startExternalHttpMonitoring() {
        if (externalHttpMonitorJob?.isActive == true) return

        // The first values come at once through the collector below, off the main thread: the
        // server starts, or its state is set to stopped, there.
        externalHttpMonitorJob =
            serviceScope.launch {
                combine(
                    externalHttpPreferences.enabledFlow,
                    externalHttpPreferences.portFlow
                ) { enabled, port ->
                    enabled to port
                }.collectLatest { (enabled, port) ->
                    AppLogger.d(TAG, "External HTTP config updated: enabled=$enabled, port=$port")
                    externalHttpSaved = enabled && ExternalHttpApiPreferences.isValidPort(port)
                    withContext(httpLifecycle) {
                        if (enabled) {
                            startOrRefreshExternalHttpServer(
                                config = externalHttpPreferences.getConfig()
                            )
                        } else {
                            stopExternalHttpServer(portOverride = port, lastError = null)
                            stopSelfIfIdle(ignoreAppForeground = true)
                        }
                    }
                }
            }
    }

    private fun startWakeMonitoring() {
        if (wakeMonitorJob?.isActive == true) return
        AppLogger.d(TAG, "startWakeMonitoring")
        wakeMonitorJob =
            serviceScope.launch {
                launch {
                    wakePrefs.wakePhraseFlow.collectLatest { phrase ->
                        currentWakePhrase = phrase.ifBlank { WakeWordPreferences.DEFAULT_WAKE_PHRASE }
                        AppLogger.d(TAG, "唤醒词更新: '$currentWakePhrase'")
                    }
                }

                launch {
                    wakePrefs.wakePhraseRegexEnabledFlow.collectLatest { enabled ->
                        wakePhraseRegexEnabled = enabled
                        AppLogger.d(TAG, "唤醒词正则开关更新: enabled=$enabled")
                    }
                }

                launch {
                    wakePrefs.wakeRecognitionModeFlow.collectLatest { mode ->
                        wakeRecognitionMode = mode
                        AppLogger.d(TAG, "唤醒识别模式更新: $mode")
                        applyWakeListeningState()
                    }
                }

                launch {
                    wakePrefs.personalWakeTemplatesFlow.collectLatest { templates ->
                        personalWakeTemplates = templates.mapNotNull { t ->
                            val feats = t.features
                            if (feats.isEmpty()) null else feats.toFloatArray()
                        }
                        AppLogger.d(TAG, "个人化唤醒模板更新: count=${personalWakeTemplates.size}")
                        applyWakeListeningState()
                    }
                }

                wakePrefs.alwaysListeningEnabledFlow.collectLatest { enabled ->
                    wakeListeningEnabled = enabled
                    alwaysListeningSaved = enabled
                    AppLogger.d(TAG, "唤醒监听开关更新: enabled=$enabled")

                    updateKeepAliveOverlayVisibility()

                    if (enabled) {
                        startRecordingStateMonitoring()
                    } else {
                        stopRecordingStateMonitoring()
                    }

                    applyWakeListeningState()

                    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    publishNotification()
                }
            }
    }

    private fun updateKeepAliveOverlayVisibility() {
        if (wakeListeningEnabled || backgroundKeepAliveEnabled) {
            showKeepAliveOverlayIfPossible()
        } else {
            hideKeepAliveOverlay()
        }
    }

    private fun stopWakeMonitoring() {
        externalHttpMonitorJob?.cancel()
        externalHttpMonitorJob = null
        wakeMonitorJob?.cancel()
        wakeMonitorJob = null
        wakeResumeJob?.cancel()
        wakeResumeJob = null
        wakeListeningJob?.cancel()
        wakeListeningJob = null
        personalWakeListener?.stop()
        personalWakeListener = null
        personalWakeJob?.cancel()
        personalWakeJob = null
        stopRecordingStateMonitoring()
        hideKeepAliveOverlay()
        try {
            serviceScope.cancel()
        } catch (_: Exception) {
        }
        releaseWakeSpeechProvider()
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post {
                try {
                    action()
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error on main thread", e)
                }
            }
        }
    }

    private fun showKeepAliveOverlayIfPossible() {
        if (keepAliveOverlayView != null) return
        if (!Settings.canDrawOverlays(this)) {
            if (!keepAliveOverlayPermissionLogged) {
                keepAliveOverlayPermissionLogged = true
                AppLogger.w(TAG, "Keep-alive overlay skipped: missing overlay permission")
            }
            return
        }

        runOnMainThread {
            if (keepAliveOverlayView != null) return@runOnMainThread
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val view = View(this)
                ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
                    val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
                    updateWakeListeningSuspendedForIme(imeVisible)
                    insets
                }
                val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }
                val params = WindowManager.LayoutParams(
                    1,
                    1,
                    layoutType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                    alpha = 0f
                }

                wm.addView(view, params)
                keepAliveOverlayView = view
                ViewCompat.requestApplyInsets(view)
                AppLogger.d(TAG, "Keep-alive overlay shown")
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to show keep-alive overlay: ${e.message}", e)
                keepAliveOverlayView = null
            }
        }
    }

    private fun hideKeepAliveOverlay() {
        val view = keepAliveOverlayView ?: return
        runOnMainThread {
            val current = keepAliveOverlayView ?: return@runOnMainThread
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeView(current)
                AppLogger.d(TAG, "Keep-alive overlay hidden")
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to hide keep-alive overlay: ${e.message}", e)
            } finally {
                if (keepAliveOverlayView === view) {
                    keepAliveOverlayView = null
                }
            }
        }
    }

    private suspend fun startWakeListening() {
        wakeStateMutex.withLock {
            startWakeListeningLocked()
        }
    }

    private suspend fun startWakeListeningLocked() {
        if (!wakeListeningEnabled) return
        if (wakeRecognitionMode == WakeWordPreferences.WakeRecognitionMode.STT) {
            if (personalWakeJob?.isActive == true) {
                AppLogger.d(TAG, "Switching wake listener: stopping personal wake before starting STT")
                stopWakeListeningLocked(releaseProvider = true)
            }
            if (wakeListeningJob?.isActive == true) return
        } else {
            if (wakeListeningJob?.isActive == true) {
                AppLogger.d(TAG, "Switching wake listener: stopping STT wake before starting personal")
                stopWakeListeningLocked(releaseProvider = true)
            }
            if (personalWakeJob?.isActive == true) return
        }

        if (wakeRecognitionMode == WakeWordPreferences.WakeRecognitionMode.PERSONAL_TEMPLATE) {
            startPersonalWakeListening()
            return
        }

        AppLogger.d(TAG, "startWakeListening: phrase='$currentWakePhrase'")

        if (wakeHandoffPending && !wakeStopInProgress && FloatingChatService.getInstance() == null) {
            AppLogger.d(TAG, "Clearing stale wake handoff pending state before starting wake listening")
            wakeHandoffPending = false
            wakeStopInProgress = false
            pendingWakeTriggeredAtMs = 0L
            SpeechPrerollStore.clearPendingWakePhrase()
        }

        val micGranted =
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            AppLogger.e(TAG, "启动唤醒监听失败: 未授予 RECORD_AUDIO（请在系统设置中允许麦克风权限）")
            wakeListeningEnabled = false
            alwaysListeningSaved = false
            try {
                wakePrefs.saveAlwaysListeningEnabled(false)
            } catch (_: Exception) {
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            publishNotification()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            tryPromoteToMicrophoneForeground()
        }

        wakeResumeJob?.cancel()
        wakeResumeJob = null

        try {
            val provider = ensureWakeSpeechProvider()
            // Wake listening must never raise a download dialog from the background: it waits for
            // the user to download the offline model instead, then keeps retrying with backoff.
            // Wake listening is always the on-device engine, so this is a plain file check.
            if (!com.ai.assistance.operit.util.OnDemandResources.hasSpeechModel(this)) {
                AppLogger.w(TAG, "唤醒监听暂缓：离线语音模型尚未下载")
                wakeListeningMicActiveForRecordingDetection = false
                wakeRetryDelayMs = (wakeRetryDelayMs * 2).coerceAtMost(WAKE_RETRY_MAX_DELAY_MS)
                wakeStateRetryJob?.cancel()
                wakeStateRetryJob =
                    serviceScope.launch {
                        delay(wakeRetryDelayMs)
                        wakeStateMutex.withLock { applyWakeListeningStateLocked() }
                    }
                return
            }
            val initOk = provider.initialize()
            AppLogger.d(TAG, "唤醒识别器 initialize: ok=$initOk")
            wakeListeningMicActiveForRecordingDetection = true
            val startOk = provider.startRecognition(
                languageCode = "zh-CN",
                continuousMode = true,
                partialResults = true,
                audioSource = MediaRecorder.AudioSource.MIC,
            )
            AppLogger.d(TAG, "唤醒识别器 startRecognition: ok=$startOk")
            if (startOk) {
                wakeRetryDelayMs = WAKE_RETRY_INITIAL_DELAY_MS
            }
            if (!startOk) {
                val alreadyRunning =
                    provider.isRecognizing ||
                        provider.currentState == SpeechService.RecognitionState.PREPARING ||
                        provider.currentState == SpeechService.RecognitionState.PROCESSING ||
                        provider.currentState == SpeechService.RecognitionState.RECOGNIZING
                if (!alreadyRunning) {
                    AppLogger.w(TAG, "唤醒识别器 startRecognition failed (will retry)")
                    wakeListeningMicActiveForRecordingDetection = false
                    wakeRetryDelayMs =
                        (wakeRetryDelayMs * 2).coerceAtMost(WAKE_RETRY_MAX_DELAY_MS)
                    wakeStateRetryJob?.cancel()
                    wakeStateRetryJob =
                        serviceScope.launch {
                            delay(wakeRetryDelayMs)
                            wakeStateMutex.withLock {
                                applyWakeListeningStateLocked()
                            }
                        }
                    return
                }
            }
        } catch (e: Exception) {
            wakeListeningMicActiveForRecordingDetection = false
            AppLogger.e(TAG, "启动唤醒监听失败: ${e.message}", e)
            return
        }

        if (wakeListeningJob?.isActive == true) return

        wakeListeningJob =
            serviceScope.launch {
                var lastText = ""
                var lastIsFinal = false
                val provider = ensureWakeSpeechProvider()
                provider.recognitionResultFlow.collectLatest { result ->
                    val text = result.text
                    if (text.isBlank()) return@collectLatest
                    if (text == lastText && result.isFinal == lastIsFinal) return@collectLatest
                    lastText = text
                    lastIsFinal = result.isFinal

                    AppLogger.d(
                        TAG,
                        "唤醒识别输出(${if (result.isFinal) "final" else "partial"}): '$text'"
                    )

                    if (wakeHandoffPending) {
                        val floatingAlive = FloatingChatService.getInstance() != null
                        if (!wakeStopInProgress && !floatingAlive) {
                            AppLogger.d(TAG, "Clearing stale wake handoff pending state (no floating instance)")
                            wakeHandoffPending = false
                            wakeStopInProgress = false
                            pendingWakeTriggeredAtMs = 0L
                            SpeechPrerollStore.clearPendingWakePhrase()
                        } else {
                            return@collectLatest
                        }
                    }

                    try {
                        val now = System.currentTimeMillis()
                        val shouldCheckWorkflows = result.isFinal || now - lastSpeechWorkflowCheckAtMs >= 350L
                        if (shouldCheckWorkflows) {
                            lastSpeechWorkflowCheckAtMs = now
                            workflowRepository.triggerWorkflowsBySpeechEvent(text = text, isFinal = result.isFinal)
                        }
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Speech trigger processing failed: ${e.message}", e)
                    }

                    if (matchWakePhrase(text, currentWakePhrase, wakePhraseRegexEnabled)) {
                        val now = System.currentTimeMillis()
                        if (now - lastWakeTriggerAtMs < 3000L) return@collectLatest
                        lastWakeTriggerAtMs = now
                        pendingWakeTriggeredAtMs = now
                        wakeHandoffPending = true
                        wakeStopInProgress = false

                        AppLogger.d(TAG, "命中唤醒词: '$currentWakePhrase' in '$text'")
                        SpeechPrerollStore.setPendingWakePhrase(
                            phrase = currentWakePhrase,
                            regexEnabled = wakePhraseRegexEnabled,
                        )
                        triggerWakeLaunch()
                        scheduleWakeResume()
                    }
                }
            }
    }

    private suspend fun startPersonalWakeListening() {
        if (!wakeListeningEnabled) return
        if (personalWakeJob?.isActive == true) return

        AppLogger.d(TAG, "startPersonalWakeListening: templates=${personalWakeTemplates.size}")
        if (personalWakeTemplates.isEmpty()) {
            AppLogger.w(TAG, "Personal wake listening skipped: no templates")
            return
        }

        wakeListeningMicActiveForRecordingDetection = true

        val listener =
            PersonalWakeListener(
                context = applicationContext,
                templatesProvider = { personalWakeTemplates },
                onTriggered = onTriggered@{ similarity ->
                    val now = System.currentTimeMillis()
                    if (now - lastWakeTriggerAtMs < 3000L) return@onTriggered
                    lastWakeTriggerAtMs = now
                    pendingWakeTriggeredAtMs = now
                    wakeHandoffPending = true
                    wakeStopInProgress = false

                    AppLogger.d(TAG, "命中个人化唤醒: similarity=$similarity")
                    SpeechPrerollStore.setPendingWakePhrase(
                        phrase = currentWakePhrase,
                        regexEnabled = wakePhraseRegexEnabled,
                    )
                    triggerWakeLaunch()
                    scheduleWakeResume()
                }
            )
        personalWakeListener = listener

        personalWakeJob =
            serviceScope.launch {
                try {
                    listener.runLoop()
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Personal wake loop failed: ${e.message}", e)
                } finally {
                    wakeListeningMicActiveForRecordingDetection = false
                }
            }
    }

    private suspend fun stopWakeListening(releaseProvider: Boolean = false) {
        wakeStateMutex.withLock {
            stopWakeListeningLocked(releaseProvider = releaseProvider)
        }
    }

    private suspend fun stopWakeListeningLocked(releaseProvider: Boolean = false) {
        AppLogger.d(TAG, "stopWakeListening")
        wakeListeningMicActiveForRecordingDetection = false
        wakeResumeJob?.cancel()
        wakeResumeJob = null

        wakeStateRetryJob?.cancel()
        wakeStateRetryJob = null

        wakeListeningJob?.cancel()
        wakeListeningJob = null

        personalWakeListener?.stop()
        personalWakeListener = null
        personalWakeJob?.cancel()
        personalWakeJob = null

        try {
            wakeSpeechProvider?.cancelRecognition()
        } catch (_: Exception) {
        }

        if (releaseProvider) {
            AppLogger.d(TAG, "Releasing wake speech provider")
            releaseWakeSpeechProvider()
        }
    }

    private fun scheduleWakeResume() {
        AppLogger.d(TAG, "scheduleWakeResume")
        wakeResumeJob?.cancel()
        wakeResumeJob =
            serviceScope.launch {
                var waitedMs = 0L
                while (isActive && waitedMs < 5000L) {
                    if (!wakeListeningEnabled) return@launch
                    if (FloatingChatService.getInstance() != null) break
                    delay(250)
                    waitedMs += 250
                }

                AppLogger.d(TAG, "等待悬浮窗启动: waitedMs=$waitedMs, instance=${FloatingChatService.getInstance() != null}")

                while (isActive) {
                    if (!wakeListeningEnabled) return@launch
                    if (FloatingChatService.getInstance() == null) break
                    delay(500)
                }

                AppLogger.d(TAG, "检测到悬浮窗已关闭，准备恢复唤醒监听")

                if (wakeHandoffPending) {
                    AppLogger.d(TAG, "Wake handoff aborted, clearing pending state")
                    wakeHandoffPending = false
                    wakeStopInProgress = false
                    pendingWakeTriggeredAtMs = 0L
                    SpeechPrerollStore.clearPendingWakePhrase()
                }

                wakeStateMutex.withLock {
                    applyWakeListeningStateLocked()
                }
            }
    }

    private fun triggerWakeLaunch() {
        AppLogger.d(TAG, "triggerWakeLaunch: 打开全屏悬浮窗并进入语音")
        try {
            val floatingIntent = Intent(this, FloatingChatService::class.java).apply {
                putExtra("INITIAL_MODE", com.ai.assistance.operit.ui.floating.FloatingMode.FULLSCREEN.name)
                putExtra(FloatingChatService.EXTRA_AUTO_ENTER_VOICE_CHAT, true)
                putExtra(FloatingChatService.EXTRA_WAKE_LAUNCHED, true)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(floatingIntent)
            } else {
                startService(floatingIntent)
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "唤醒打开悬浮窗失败: ${e.message}", e)
        }
    }

    private fun matchWakePhrase(recognized: String, phrase: String, regexEnabled: Boolean): Boolean {
        if (regexEnabled) {
            if (phrase.isBlank()) return false
            return try {
                Regex(phrase).containsMatchIn(recognized)
            } catch (e: Exception) {
                AppLogger.w(TAG, "Invalid wake phrase regex: '$phrase' (${e.message})")
                false
            }
        }

        val target = normalizeWakeText(phrase)
        if (target.isBlank()) return false
        val text = normalizeWakeText(recognized)
        return text.contains(target)
    }

    private fun normalizeWakeText(text: String): String {
        val cleaned =
            text
                .lowercase()
                .replace(
                    Regex("[\\s\\p{Punct}，。！？；：、“”‘’【】（）()\\[\\]{}<>《》]+"),
                    ""
                )
        return cleaned
    }

    private fun createNotification(): Notification {
        orbitNotice?.let { (orbit, activity) -> return createOrbitNotification(orbit, activity) }
        // 为了简单起见，使用一个安卓内置图标。
        // 在实际项目中，应替换为应用的自定义图标。
        val wakeListeningEnabledSnapshot = wakeListeningEnabled
        val wakeListeningSuspendedSnapshot = wakeListeningSuspendedForIme || wakeListeningSuspendedForExternalRecording || wakeListeningSuspendedForFloatingFullscreen
        val externalHttpSnapshot = externalHttpStateFlow.value
        val appName = com.ai.assistance.operit.core.application.AppLauncherIdentity.displayName(this)
        val title =
            if (isAiBusy) {
                characterName ?: getString(R.string.service_app_running, appName)
            } else {
                if (wakeListeningEnabledSnapshot) {
                    if (wakeListeningSuspendedSnapshot) {
                        getString(R.string.service_app_running_wake_pause, appName)
                    } else {
                        getString(R.string.service_app_running_wake_listening, appName)
                    }
                } else {
                    getString(R.string.service_app_running, appName)
                }
            }
        val activeConversationCount = chatRuntimeHolder.activeConversationCount.value
        val currentSessionToolCount = chatRuntimeHolder.currentSessionToolCount.value
        val contentText =
            if (isAiBusy && activeConversationCount > 0) {
                val statsText = getString(
                    R.string.service_running_stats,
                    activeConversationCount,
                    currentSessionToolCount
                )
                if (externalHttpSnapshot.isRunning && externalHttpSnapshot.port != null) {
                    getString(
                        R.string.service_running_with_http,
                        statsText,
                        externalHttpSnapshot.port
                    )
                } else {
                    statsText
                }
            } else if (externalHttpSnapshot.isRunning && externalHttpSnapshot.port != null) {
                getString(
                    R.string.service_running_http_listening,
                    externalHttpSnapshot.port
                )
            } else {
                // The title already says it is running.
                null
            }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(com.ai.assistance.operit.core.application.AppLauncherIdentity.notificationIcon(this))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true) // 使通知不可被用户清除

        val contentIntent = Intent(this, MainActivity::class.java).apply {
            flags =
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            contentIntent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        )
        builder.setContentIntent(contentPendingIntent)

        builder.addAction(com.ai.assistance.operit.core.application.CompanionNotification.petAction(this))

        val toggleWakeIntent = Intent(this, AIForegroundService::class.java).apply {
            action = ACTION_TOGGLE_WAKE_LISTENING
        }
        val toggleWakePendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_TOGGLE_WAKE_LISTENING,
            toggleWakeIntent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        )
        builder.addAction(
            android.R.drawable.ic_lock_silent_mode_off,
            if (wakeListeningEnabledSnapshot) {
                getString(R.string.service_turn_off_wake)
            } else {
                getString(R.string.service_turn_on_wake)
            },
            toggleWakePendingIntent
        )

        val exitIntent = Intent(this, AIForegroundService::class.java).apply {
            action = ACTION_EXIT_APP
        }
        val exitPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_EXIT_APP,
            exitIntent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        )

        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.service_exit),
            exitPendingIntent
        )

        if (isAiBusy) {
            val cancelIntent = Intent(this, AIForegroundService::class.java).apply {
                action = ACTION_CANCEL_CURRENT_OPERATION
            }
            val pendingIntent = PendingIntent.getService(
                this,
                REQUEST_CODE_CANCEL_CURRENT_OPERATION,
                cancelIntent,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
            )

            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.service_stop),
                pendingIntent
            )
        }

        return builder.build()
    }

    /**
     * A few words for the status bar island while Orbit is at work or waits for the user to take
     * over; null when it is idle, which stays an ordinary notification.
     */
    private fun orbitIslandText(
        text: Context,
        activity: com.ai.assistance.operit.ui.features.orbit.OrbitLiveActivity,
    ): String? {
        val words = when (activity.label) {
            null -> return null
            R.string.orbit_activity_waiting_for_you -> R.string.orbit_island_your_turn
            R.string.orbit_activity_browsing -> R.string.orbit_island_browsing
            R.string.orbit_activity_searching -> R.string.orbit_island_searching
            R.string.orbit_activity_files -> R.string.orbit_island_files
            R.string.orbit_activity_tool -> R.string.orbit_island_working
            R.string.orbit_activity_compacting -> R.string.orbit_island_tidying
            else -> R.string.orbit_island_thinking
        }
        return text.getString(words)
    }

    /** The ongoing notification while an Orbit runs: who it is and what it is up to, nothing technical. */
    private fun createOrbitNotification(
        orbit: com.ai.assistance.operit.data.preferences.OrbitProfile,
        activity: com.ai.assistance.operit.ui.features.orbit.OrbitLiveActivity,
    ): Notification {
        // The service's own resources follow the phone; the words follow the app's chosen language.
        val text = orbitNoticeText ?: applicationContext
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        // Opens the Orbit, even when the main app was on screen last, at the chat the user was on.
        val open = com.ai.assistance.operit.features.orbit.OrbitDelivery.openOrbitIntent(this)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_orbit)
            .setContentTitle(orbit.name.ifBlank { text.getString(R.string.service_app_running, com.ai.assistance.operit.core.application.AppLauncherIdentity.displayName(text)) })
            .setContentText(text.getString(activity.label ?: R.string.orbit_profile_status_online))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
        // A live update while Orbit works: Android 16 (and HyperOS's Super Island) shows these words
        // in the status bar. Idle, it is an ordinary notification, as Google's guidance asks.
        orbitIslandText(text, activity)?.let { builder.setRequestPromotedOngoing(true).setShortCriticalText(it) }
        orbitNoticeIcon?.takeIf { it.first.startsWith("${orbit.id}|") }?.second?.let(builder::setLargeIcon)
        // While a reply is running, stopping it matters more than the pet; three buttons fit.
        if (isAiBusy) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                text.getString(R.string.service_stop),
                PendingIntent.getService(this, REQUEST_CODE_CANCEL_CURRENT_OPERATION,
                    Intent(this, AIForegroundService::class.java).setAction(ACTION_CANCEL_CURRENT_OPERATION), flags),
            )
        } else {
            builder.addAction(com.ai.assistance.operit.core.application.CompanionNotification.petAction(text))
        }
        // Voice wake-up is offered only to someone who turned it on.
        if (wakeListeningEnabled) {
            builder.addAction(
                android.R.drawable.ic_lock_silent_mode_off,
                text.getString(R.string.service_turn_off_wake),
                PendingIntent.getService(this, REQUEST_CODE_TOGGLE_WAKE_LISTENING,
                    Intent(this, AIForegroundService::class.java).setAction(ACTION_TOGGLE_WAKE_LISTENING), flags),
            )
        }
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            text.getString(R.string.service_exit),
            PendingIntent.getService(this, REQUEST_CODE_EXIT_APP,
                Intent(this, AIForegroundService::class.java).setAction(ACTION_EXIT_APP), flags),
        )
        return builder.build()
    }

}
