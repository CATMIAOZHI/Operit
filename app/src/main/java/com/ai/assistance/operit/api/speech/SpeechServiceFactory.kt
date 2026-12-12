package com.ai.assistance.operit.api.speech

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.data.preferences.SpeechServiceProfilesPreferences
import com.ai.assistance.operit.data.preferences.SpeechServicesPreferences.SttHttpConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** 语音识别服务工厂类 用于创建和管理不同类型的语音识别服务 */
object SpeechServiceFactory {
    private const val TAG = "SpeechServiceFactory"

    /** 语音识别服务类型 */
    enum class SpeechServiceType {
        /** 基于Sherpa-ncnn的本地识别实现 */
        SHERPA_NCNN,
        SHERPA_ONNX,
        OPENAI_STT,
        DEEPGRAM_STT,
        MIMO_STT,
    }

    // 唤醒始终用本地 NCNN，无需读取听写配置。
    fun createWakeSpeechService(context: Context): SpeechService =
        acquireLocalSpeechService(context, SpeechServiceType.SHERPA_NCNN)

    fun createSpeechService(
        context: Context,
        type: SpeechServiceType,
        httpConfig: SttHttpConfig,
        localModelId: String = "sensevoice-int8",
    ): SpeechService {
        return when (type) {
            SpeechServiceType.SHERPA_ONNX -> OnnxSpeechProvider(context.applicationContext, localModelId)
            SpeechServiceType.SHERPA_NCNN -> acquireLocalSpeechService(context, type)
            SpeechServiceType.OPENAI_STT -> OpenAISttProvider(
                context = context,
                endpointUrl = httpConfig.endpointUrl,
                apiKey = httpConfig.apiKey,
                model = httpConfig.modelName,
            )
            SpeechServiceType.MIMO_STT -> MimoSttProvider(
                context = context,
                endpointUrl = httpConfig.endpointUrl,
                apiKey = httpConfig.apiKey,
                model = httpConfig.modelName,
            )
            SpeechServiceType.DEEPGRAM_STT -> DeepgramSttProvider(
                context = context,
                endpointUrl = httpConfig.endpointUrl,
                apiKey = httpConfig.apiKey,
                model = httpConfig.modelName,
            )
        }
    }

    private class SpeechServiceLease(
        private val delegate: SpeechService,
        private val onRelease: () -> Unit,
    ) : SpeechService by delegate {
        private val released = AtomicBoolean(false)

        override fun shutdown() {
            if (released.compareAndSet(false, true)) {
                onRelease()
            }
        }
    }

    private data class LocalEntry(
        val type: SpeechServiceType,
        val service: SpeechService,
        var refCount: Int,
    )

    private val localLock = Any()
    private var localEntry: LocalEntry? = null
    private var closingLocalEngines = 0

    /** Serializes file removal with every acquisition, including wake-word recognition. */
    internal fun <T> withUnusedLegacyModel(context: Context, action: () -> T): T =
        synchronized(localLock) {
            check(localEntry == null && closingLocalEngines == 0) {
                context.getString(com.ai.assistance.operit.R.string.voice_legacy_in_use)
            }
            action()
        }

    private fun acquireLocalSpeechService(
        context: Context,
        type: SpeechServiceType,
    ): SpeechService {
        val appContext = context.applicationContext
        synchronized(localLock) {
            val existing = localEntry
            if (existing != null && existing.type != type) {
                throw IllegalStateException(
                    "Local SpeechService already active: ${existing.type}. " +
                        "Cannot create another local SpeechService of type $type before releasing the previous one."
                )
            }

            val entry =
                if (existing != null) {
                    existing.refCount += 1
                    existing
                } else {
                    val service =
                        when (type) {
                            SpeechServiceType.SHERPA_NCNN -> SherpaSpeechProvider(appContext)
                            else -> throw IllegalArgumentException("Not a local SpeechService type: $type")
                        }
                    LocalEntry(type = type, service = service, refCount = 1).also { localEntry = it }
                }

            return SpeechServiceLease(
                delegate = entry.service,
                onRelease = { releaseLocalSpeechService(entry.type) },
            )
        }
    }

    private fun releaseLocalSpeechService(type: SpeechServiceType) {
        val toShutdown: SpeechService?
        synchronized(localLock) {
            val entry = localEntry
            if (entry == null || entry.type != type) {
                return
            }

            entry.refCount -= 1
            if (entry.refCount > 0) {
                return
            }

            localEntry = null
            closingLocalEngines++
            toShutdown = entry.service
        }

        // The last lease may be released by onDispose/onDestroy. Detach it immediately,
        // but wait for the recorder and the model file lock outside the UI and its scope.
        CoroutineScope(Dispatchers.IO).launch {
            try {
                toShutdown?.shutdown()
            } catch (e: Exception) {
                AppLogger.w(TAG, "Failed to shutdown local SpeechService", e)
            } finally {
                synchronized(localLock) { closingLocalEngines-- }
            }
        }
    }

    // 单例实例缓存
    private val instanceMutex = Mutex()
    private var instance: SpeechService? = null
    private var currentProfile: SpeechServiceProfilesPreferences.SttProfile? = null

    /** Warm DataStore without acquiring a recognizer or replacing one in a live session. */
    suspend fun preloadProfile(context: Context) = withContext(Dispatchers.IO) {
        SpeechServiceProfilesPreferences(context.applicationContext).getCurrentSttProfile()
        Unit
    }

    /** 仅在录音会话开始时按最新配置替换引擎。 */
    suspend fun getInstance(context: Context): SpeechService = withContext(Dispatchers.IO) {
        instanceMutex.withLock {
            val app = context.applicationContext
            val profile = SpeechServiceProfilesPreferences(app).getCurrentSttProfile()
            instance?.takeIf { profile == currentProfile }?.let { return@withLock it }
            clearInstance()
            try {
                val created = createSpeechService(app, profile.serviceType, profile.httpConfig, profile.localModelId)
                currentProfile = profile
                instance = created
                created
            } catch (e: IllegalStateException) {
                AppLogger.w(TAG, "Failed to create SpeechService for profile=${profile.id}, using NCNN", e)
                acquireLocalSpeechService(app, SpeechServiceType.SHERPA_NCNN).also { instance = it }
            }
        }
    }

    private fun clearInstance() {
        try {
            instance?.shutdown()
        } catch (_: Exception) {
        }
        instance = null
        currentProfile = null
    }
}
