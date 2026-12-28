package com.ai.assistance.operit.api.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.SpeechServicesPreferences
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class OpenAIVoiceProvider(
    private val context: Context,
    endpointUrl: String,
    private val apiKey: String,
    private val model: String,
    initialVoiceId: String
) : VoiceService {
    private val endpointUrl = resolveOpenAiSpeechEndpoint(endpointUrl)

    companion object {
        private const val TAG = "OpenAIVoiceProvider"
        private const val DEFAULT_TIMEOUT_SECONDS = 30

        val AVAILABLE_VOICES = listOf(
            VoiceService.Voice("alloy", "alloy", "en-US", "NEUTRAL"),
            VoiceService.Voice("echo", "echo", "en-US", "NEUTRAL"),
            VoiceService.Voice("fable", "fable", "en-US", "NEUTRAL"),
            VoiceService.Voice("onyx", "onyx", "en-US", "NEUTRAL"),
            VoiceService.Voice("nova", "nova", "en-US", "NEUTRAL"),
            VoiceService.Voice("shimmer", "shimmer", "en-US", "NEUTRAL")
        )
    }

    @Serializable
    private data class OpenAiSpeechRequest(
        val model: String,
        val input: String,
        val voice: String,
        val response_format: String? = null,
        val speed: Double? = null
    )

    private val httpClient: OkHttpClient by lazy {
        OrbitNet.builder(OrbitNet.Feature.VOICE)
            .connectTimeout(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .readTimeout(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .writeTimeout(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
            .build()
    }

    private var voiceId: String = initialVoiceId

    private val _isInitialized = MutableStateFlow(false)
    override val isInitialized: Boolean
        get() = _isInitialized.value

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: Boolean
        get() = _isSpeaking.value

    override val speakingStateFlow: Flow<Boolean> = _isSpeaking.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null

    private val playbackMutex = Mutex()
    private val playerLock = Any()
    private var currentPlaybackDone: CompletableDeferred<Boolean>? = null
    private var currentPlaybackFile: File? = null

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        try {
            if (endpointUrl.isBlank()) {
                throw TtsException(context.getString(R.string.openai_tts_error_url_not_set))
            }
            if (!endpointUrl.startsWith("http://") && !endpointUrl.startsWith("https://")) {
                throw TtsException(context.getString(R.string.openai_tts_error_url_invalid_scheme))
            }
            if (!isOpenAiSpeechEndpoint(endpointUrl)) {
                throw TtsException(context.getString(R.string.openai_tts_error_url_invalid_path))
            }
            if (apiKey.isBlank()) {
                throw TtsException(context.getString(R.string.openai_tts_error_api_key_not_set))
            }
            if (model.isBlank()) {
                throw TtsException(context.getString(R.string.openai_tts_error_model_not_set))
            }
            if (voiceId.isBlank()) {
                throw TtsException(context.getString(R.string.openai_tts_error_voice_not_set))
            }

            _isInitialized.value = true
            true
        } catch (e: Exception) {
            _isInitialized.value = false
            AppLogger.e(TAG, "OpenAI TTS initialize failed", e)
            if (e is TtsException) throw e
            throw TtsException(context.getString(R.string.openai_tts_error_init_failed), cause = e)
        }
    }

    private val requestEpoch = com.ai.assistance.operit.api.speech.SpeechRequestEpoch()

    override suspend fun speak(
        text: String,
        interrupt: Boolean,
        rate: Float?,
        pitch: Float?,
        extraParams: Map<String, String>
    ): Boolean = withContext(Dispatchers.IO) {
        if (interrupt) stop()
        val epoch = requestEpoch.current()
        playbackMutex.withLock {
            if (epoch != requestEpoch.current()) return@withLock false
            if (!isInitialized) {
                val initOk = initialize()
                if (!initOk) return@withLock false
            }

            try {

                val profile = com.ai.assistance.operit.data.preferences.SpeechServiceProfilesPreferences(context.applicationContext).getCurrentTtsProfile()
                val effectiveRate = rate ?: profile.speechRate

                val requestModel = extraParams["model"]?.takeIf { it.isNotBlank() } ?: model
                val requestVoice = extraParams["voice"]?.takeIf { it.isNotBlank() } ?: voiceId
                val responseFormat =
                    extraParams["response_format"]?.takeIf { it.isNotBlank() } ?: "mp3"
                val speed = (extraParams["speed"]?.toDoubleOrNull() ?: effectiveRate.toDouble())
                    .coerceIn(0.25, 4.0)

                val payload = OpenAiSpeechRequest(
                    model = requestModel,
                    input = text,
                    voice = requestVoice,
                    response_format = responseFormat,
                    speed = speed
                )

                val bodyJson = Json.encodeToString(payload)

                val requestBody = bodyJson.toRequestBody("application/json".toMediaType())
                val request = Request.Builder()
                    .url(endpointUrl)
                    .post(requestBody)
                    .addHeader("Authorization", "Bearer $apiKey")
                    .addHeader("Content-Type", "application/json")
                    .build()

                val call = httpClient.newCall(request)
                requestEpoch.attach(epoch,call)
                val response = try {
                    call.execute()
                } catch (e: IOException) {
                    throw TtsException(context.getString(R.string.openai_tts_error_request_failed), cause = e)
                }

                val safeExt = when (responseFormat.lowercase()) {
                    "mp3", "opus", "aac", "flac", "wav", "pcm" -> responseFormat.lowercase()
                    else -> "mp3"
                }
                val tempFile = File(context.cacheDir, "openai_tts_${UUID.randomUUID()}.$safeExt")
                try {
                    response.use {
                        if (!it.isSuccessful) throw TtsException(
                            message = "OpenAI TTS request failed with code ${it.code}",
                            httpStatusCode = it.code, errorBody = it.body?.string())
                        val body = it.body ?: throw IOException("Speech response is empty")
                        body.byteStream().use { input ->
                            FileOutputStream(tempFile).use { output -> input.copyTo(output) }
                        }
                    }
                    if (epoch != requestEpoch.current()) return@withLock false
                    return@withLock playAudioFileAndAwait(tempFile, epoch)
                } finally {
                    response.close()
                    requestEpoch.detach(call)
                    tempFile.delete()
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (epoch != requestEpoch.current()) return@withLock false
                AppLogger.e(TAG, "OpenAI TTS speak failed", e)
                if (e is TtsException) throw e
                throw TtsException("OpenAI TTS speak failed", cause = e)
            }
        }
    }

    override suspend fun synthesizeToFile(text: String, out: File): Boolean = synthesizeToFile(text, out, null, null)

    override suspend fun synthesizeToFile(text: String, out: File, rate: Float?, pitch: Float?): Boolean = withContext(Dispatchers.IO) {
        if (!isInitialized && !initialize()) return@withContext false
        val speed = rate ?: com.ai.assistance.operit.data.preferences.SpeechServiceProfilesPreferences(context.applicationContext)
            .getCurrentTtsProfile().speechRate
        val payload = OpenAiSpeechRequest(
            model = model,
            input = text,
            voice = voiceId,
            response_format = "mp3",
            speed = speed.toDouble().coerceIn(0.25, 4.0),
        )
        val request = Request.Builder()
            .url(endpointUrl)
            .post(Json.encodeToString(payload).toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .build()
        val call = httpClient.newCall(request)
        // Stopping the voice message stops the download too, not only after it finishes.
        stopOnCancel(stop = { call.cancel() }) {
            val response = try {
                call.execute()
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                throw TtsException(context.getString(R.string.openai_tts_error_request_failed), cause = e)
            }
            response.use {
                if (!it.isSuccessful) throw TtsException(
                    message = "OpenAI TTS request failed with code ${it.code}",
                    httpStatusCode = it.code, errorBody = it.body?.string())
                val body = it.body ?: throw IOException("Speech response is empty")
                try {
                    body.byteStream().use { input -> FileOutputStream(out).use { output -> input.copyTo(output) } }
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    throw e
                }
            }
        }
        out.length() > 0
    }

     private suspend fun playAudioFileAndAwait(file: File, epoch: Long): Boolean {
         val done = CompletableDeferred<Boolean>()
         synchronized(playerLock) {
             currentPlaybackDone = done
             currentPlaybackFile = file
         }

         try {
             withContext(Dispatchers.Main) {
                 try {
                     synchronized(playerLock) {
                         mediaPlayer?.release()
                         mediaPlayer = null

                     if (epoch != requestEpoch.current()) { finishPlayback(false,done,file); return@withContext }
                     val mp = MediaPlayer()
                     mediaPlayer = mp
                     mp.apply {
                         setAudioAttributes(
                             AudioAttributes.Builder()
                                 .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                 .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                 .build()
                         )
                         setDataSource(file.absolutePath)
                         setOnCompletionListener {
                             finishPlayback(true, done, file)
                         }
                         setOnErrorListener { _, what, extra ->
                             AppLogger.e(TAG, "MediaPlayer error: what=$what, extra=$extra")
                             finishPlayback(false, done, file)
                             true
                         }
                         prepare()
                         start()
                     }

                     _isSpeaking.value = true
                     }
                 } catch (e: Exception) {
                     AppLogger.e(TAG, "Play audio failed", e)
                     finishPlayback(false, done, file)
                 }
             }

             return done.await()
         } finally {
             if (!done.isCompleted) {
                 finishPlayback(false, done, file)
             }
         }
     }

     private fun finishPlayback(success: Boolean, done: CompletableDeferred<Boolean>, file: File) {
         synchronized(playerLock) {
             if (currentPlaybackDone !== done) { file.delete(); done.complete(false); return }
             if (currentPlaybackDone === done) {
                 currentPlaybackDone = null
             }
             if (currentPlaybackFile == file) {
                 currentPlaybackFile = null
             }
             mediaPlayer?.apply {
                 try {
                     if (isPlaying) {
                         stop()
                     }
                 } catch (_: Exception) {
                 }
                 try {
                     release()
                 } catch (_: Exception) {
                 }
             }
             mediaPlayer = null
         }

         _isSpeaking.value = false
         try {
             file.delete()
         } catch (_: Exception) {
         }

         if (!done.isCompleted) {
             done.complete(success)
         }
     }

    override suspend fun stop(): Boolean = withContext(Dispatchers.IO) {
        requestEpoch.begin()
        return@withContext try {
            val done: CompletableDeferred<Boolean>?
            val file: File?
            synchronized(playerLock) {
                done = currentPlaybackDone
                file = currentPlaybackFile
                currentPlaybackDone = null
                currentPlaybackFile = null
                mediaPlayer?.apply {
                    if (isPlaying) {
                        stop()
                    }
                    release()
                }
                mediaPlayer = null
            }
            _isSpeaking.value = false
            file?.delete()
            if (done != null && !done.isCompleted) {
                done.complete(false)
            }
            true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Stop failed", e)
            false
        }
    }

    override suspend fun pause(): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            synchronized(playerLock) {
                mediaPlayer?.pause()
            }
            _isSpeaking.value = false
            true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Pause failed", e)
            false
        }
    }

    override suspend fun resume(): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            synchronized(playerLock) {
                mediaPlayer?.start()
            }
            _isSpeaking.value = true
            true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Resume failed", e)
            false
        }
    }

    override fun shutdown() {
        requestEpoch.begin()
        currentPlaybackDone?.complete(false)
        currentPlaybackFile?.delete()
        synchronized(playerLock) {
            mediaPlayer?.release()
            mediaPlayer = null
            currentPlaybackDone = null
            currentPlaybackFile = null
        }
        _isSpeaking.value = false
        _isInitialized.value = false
    }

    override suspend fun getAvailableVoices(): List<VoiceService.Voice> {
        return AVAILABLE_VOICES
    }

    override suspend fun setVoice(voiceId: String): Boolean = withContext(Dispatchers.IO) {
        this@OpenAIVoiceProvider.voiceId = voiceId
        true
    }
}
