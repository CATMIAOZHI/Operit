package com.ai.assistance.operit.ui.floating.ui.fullscreen.viewmodel

import android.content.Context
import androidx.compose.runtime.*
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.voice.VoiceServiceFactory
import com.ai.assistance.operit.data.model.AttachmentCapture
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.data.preferences.WakeWordPreferences
import com.ai.assistance.operit.ui.floating.FloatContext
import com.ai.assistance.operit.ui.floating.FloatingComposerTarget
import com.ai.assistance.operit.ui.floating.isReadOnlyTranscript
import com.ai.assistance.operit.ui.floating.retainFloatingVoiceDraft
import com.ai.assistance.operit.ui.floating.ui.fullscreen.XmlTextProcessor
import com.ai.assistance.operit.ui.floating.voice.SpeechInteractionManager
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.TtsSegmenter
import com.ai.assistance.operit.util.XmlTagStripper
import com.ai.assistance.operit.util.stream.Stream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "FloatingFullscreenViewModel"
private const val FULLSCREEN_TTS_CAPTURE_SUPPRESS_MS = 1200L

internal fun fullscreenHasSendContent(text: String, hasFiles: Boolean, captureRequested: Boolean): Boolean =
    text.isNotBlank() || hasFiles || captureRequested

class FloatingFullscreenModeViewModel(
    private val context: Context,
    private val floatContext: FloatContext,
    private val target: FloatingComposerTarget,
    private val coroutineScope: CoroutineScope,
    initialWaveActive: Boolean
) {
    // The screen and its recognizer have one lifetime per composer target. A late ASR result,
    // picker or keyboard callback still belongs to the target that started it.
    private val modeGeneration = floatContext.windowState?.modeGeneration
    private fun inOriginalMode() = modeGeneration == floatContext.windowState?.modeGeneration
    private fun canUseComposer() = inOriginalMode() && floatContext.isComposerTargetCurrent(target)
    // ===== 状态定义 =====
    var aiMessage by mutableStateOf(context.getString(R.string.floating_hold_microphone_to_speak))
    
    var voiceStatus by mutableStateOf("")
        private set

    // UI状态
    var isWaveActive by mutableStateOf(initialWaveActive)
    var showBottomControls by mutableStateOf(true)
    var isEditMode by mutableStateOf(false)
    var editableText by mutableStateOf("")
        private set
    private var draftBeforeEdit: String? = null
    private var inputPreparation: Job? = null
    var inputText: String
        get() = floatContext.userMessage
        set(value) { floatContext.updateDraft(target, value) }
    var showDragHints by mutableStateOf(false)

    var attachScreenContent by mutableStateOf(false)
    var attachNotifications by mutableStateOf(false)
    var attachLocation by mutableStateOf(false)

    private fun captureToggle(kind: AttachmentCapture) = when (kind) {
        AttachmentCapture.SCREEN -> attachScreenContent
        AttachmentCapture.NOTIFICATIONS -> attachNotifications
        AttachmentCapture.LOCATION -> attachLocation
    }

    /** Turning a toggle off also takes out what it captured for a send that did not go through. */
    fun setCaptureToggle(kind: AttachmentCapture, on: Boolean) {
        // From the send tap until the send is taken or refused, what was captured is fixed.
        if (captureSendInFlight) return
        when (kind) {
            AttachmentCapture.SCREEN -> attachScreenContent = on
            AttachmentCapture.NOTIFICATIONS -> attachNotifications = on
            AttachmentCapture.LOCATION -> attachLocation = on
        }
        if (!on) discardCaptured(kind)
    }

    private fun discardCaptured(kind: AttachmentCapture) {
        if (canUseComposer()) target.core.getAttachmentDelegate().discardCaptured(target.chatId, kind)
    }

    /**
     * True from a send's tap until it is taken or refused. This screen sends one message at a
     * time: the send button and the capture toggles wait, and only that send unlocks them.
     */
    var captureSendInFlight by mutableStateOf(false)
        private set
    @Volatile private var sendAttempt = 0L

    private fun beginSend(): Long? {
        if (captureSendInFlight) return null
        captureSendInFlight = true
        return ++sendAttempt
    }

    private fun endSend(attempt: Long) {
        if (attempt == sendAttempt) captureSendInFlight = false
    }

    /**
     * What a toggle that is now off captured never goes with a message: a capture left by a send
     * that did not go through stays only while its toggle is on. Every send from this screen
     * checks this first.
     */
    private fun dropUntoggledCaptures() {
        AttachmentCapture.entries.forEach { if (!captureToggle(it)) discardCaptured(it) }
    }

    init {
        // A reopened screen starts with every toggle off.
        dropUntoggledCaptures()
    }
    var isStreamingTtsMuted by mutableStateOf(false)
    
    val isInitialLoad = mutableStateOf(true)

     private var aiStreamJob: Job? = null
     private var activeAiStreamIdentity: Int? = null
     private var activeAiMessageTimestamp: Long? = null
     private var ttsSpeakJob: Job? = null
     private var speechQueue = kotlinx.coroutines.channels.Channel<Pair<String, Boolean>>(8)
     private var playbackSuppressed by mutableStateOf(false)
     private var voiceInterruptionEnabled = false
     private var interruptionCapture = false
     private var interruptionSpeechDetected = false
     var microphoneMuted by mutableStateOf(false)
         private set
     val isPlaybackSuppressed get() = playbackSuppressed
     val canSendEditedMessage get() = canUseComposer() && !isCurrentChatReadOnly() && !isAiBusy() && !captureSendInFlight
     private val captureRequested get() = attachScreenContent || attachNotifications || attachLocation
     val canSendInputMessage get() = canUseComposer() && !isCurrentChatReadOnly() && !captureSendInFlight &&
         fullscreenHasSendContent(inputText, floatContext.attachments.isNotEmpty(), captureRequested)
     val hasSpeechPlayback get() = speechQueueBusy || isSpeaking
     private var isSpeaking by mutableStateOf(false)
     private var speechQueueBusy by mutableStateOf(false)
     private var speechQueueGeneration = 0L
     private var pendingSpeech = 0
     private var stopSpeechJob: Job? = null

    private val wakePrefs by lazy { WakeWordPreferences(context.applicationContext) }
    private var inactivityTimeoutSeconds: Int = WakeWordPreferences.DEFAULT_VOICE_CALL_INACTIVITY_TIMEOUT_SECONDS
    private var prefsJob: Job? = null
    private var inactivityJob: Job? = null
    private var lastVoiceActivityAtMs: Long = 0L

    private var wakeEnterJob: Job? = null
    private var resumeVoiceCaptureJob: Job? = null
    private var shouldResumeVoiceCaptureAfterAiTurn: Boolean = false
    private var suppressRecognitionUntilMs: Long = 0L
    private var waveModeAutoTimeoutEnabled: Boolean = false
    var isVoiceCapturePausedForAi by mutableStateOf(false)
    
    // ===== 语音交互管理器 =====
    val speechManager = SpeechInteractionManager(
        context = context,
        coroutineScope = coroutineScope,
        onSpeechResult = result@{ text, _ ->
            val finalText = text.trim()
            if (!canUseComposer()) {
                if (finalText.isNotEmpty()) {
                    retainFloatingVoiceDraft(target, finalText)
                    if (isWaveActive && !interruptionCapture) floatContext.showSendRejection(null)
                }
                return@result
            }
            if (finalText.isNotEmpty() && !isWaveActive) {
                retainFloatingVoiceDraft(target, finalText)
                showVoiceDraftReady()
            } else if (finalText.isNotEmpty() && interruptionCapture) {
                stopSpeaking()
                beginEditing(finalText)
                interruptionCapture = false
                voiceStatus = context.getString(R.string.voice_interruption_draft)
            } else if (finalText.isNotEmpty()) {
                if (isCurrentChatReadOnly()) {
                    retainFloatingVoiceDraft(target, finalText)
                    aiMessage = context.getString(R.string.floating_chat_subagent_read_only)
                    voiceStatus = aiMessage
                } else {
                    coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        // Taken before anything is captured: while another message from this screen
                        // is on its way, nothing is added to the box it is sending from.
                        val attempt = beginSend() ?: run {
                            retainFloatingVoiceDraft(target, finalText)
                            floatContext.showSendRejection(null)
                            return@launch
                        }
                        var handedOff = false
                        try {
                            try {
                                maybeAutoAttachByKeyword(finalText)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                retainFloatingVoiceDraft(target, finalText)
                                floatContext.showSendRejection(null)
                                throw e
                            }
                            catch (_: Exception) { }
                            if (!inOriginalMode()) {
                                retainFloatingVoiceDraft(target, finalText)
                                floatContext.showSendRejection(null)
                                return@launch
                            }
                            dropUntoggledCaptures()
                            handedOff = floatContext.sendTo(target, finalText, PromptFunctionType.VOICE, consumeDraft = false, onRejected = { owner ->
                                endSend(attempt)
                                retainFloatingVoiceDraft(owner, finalText)
                            }) {
                                endSend(attempt)
                                if (canUseComposer()) {
                                    prepareVoiceCaptureForAiTurn()
                                    awaitAiTurnAndResumeVoiceCapture()
                                }
                            }
                        } finally {
                            if (!handedOff) endSend(attempt)
                        }
                    }
                }
            }
        },
        onStateChange = { msg ->
            // Keep the read-only notice visible; speech status must not overwrite it.
            if (!isCurrentChatReadOnly()) {
                aiMessage = msg
                voiceStatus = msg
            }
        }
    )

    private fun showVoiceDraftReady() {
        voiceStatus = context.getString(R.string.voice_draft_ready)
        aiMessage = voiceStatus
    }

    
    // 代理属性，方便 UI 访问
    val isRecording: Boolean get() = speechManager.isRecording
    val isProcessingSpeech: Boolean get() = speechManager.isProcessingSpeech
    val userMessage: String get() = speechManager.userMessage
    val hasFocus: Boolean get() = speechManager.hasFocus
    // UI 用到 volumeFlow 和 recognitionResultFlow
    val speechService get() = speechManager.speechService
    val volumeLevelFlow get() = speechManager.volumeLevelFlow
    val recognitionResultFlow get() = speechManager.recognitionResultFlow

    // ===== 业务逻辑 =====

    fun toggleStreamingTtsMuted() {
        isStreamingTtsMuted = !isStreamingTtsMuted
        if (isStreamingTtsMuted) {
            stopCurrentTtsPlayback()
        }
    }

    private fun stopCurrentTtsPlayback() {
        ++speechQueueGeneration
        ttsSpeakJob?.cancel()
        ttsSpeakJob = null
        speechQueue.close()
        speechQueue = kotlinx.coroutines.channels.Channel(8)
        speechQueueBusy = false
        pendingSpeech = 0
        val service = VoiceServiceFactory.activeService.value ?: return
        stopSpeechJob = coroutineScope.launch { service.stop() }
    }

    private fun isAiBusyOrSpeaking(): Boolean {
        return isAiBusy() || VoiceServiceFactory.activeService.value?.isSpeaking == true || speechQueueBusy
    }

    private fun canListenDuringPlayback(): Boolean {
        if (!voiceInterruptionEnabled || microphoneMuted || isEditMode) return false
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val connected = audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type in setOf(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
        val voice = VoiceServiceFactory.activeService.value ?: return false
        return connected && (voice.isPlayingThroughHeadphones || (interruptionCapture && !voice.isSpeaking))
    }

    fun toggleMicrophone() {
        microphoneMuted = !microphoneMuted
        if (microphoneMuted) stopVoiceCapture(true)
        else if (!isAiBusyOrSpeaking()) startVoiceCapture()
    }

    /**
     * A subagent chat is another agent's read-only transcript. FloatingChatService refuses such
     * sends as well; stopping here keeps this surface from waiting for a turn that cannot start.
     */
    private fun isCurrentChatReadOnly(): Boolean {
        val chatId = target.chatId ?: return false
        return target.core.chatHistories.value.firstOrNull { it.id == chatId }.isReadOnlyTranscript()
    }

    private fun shouldInterceptCenterAvatarClick(): Boolean {
        return isVoiceCapturePausedForAi || isAiBusyOrSpeaking()
    }

    private fun prepareVoiceCaptureForAiTurn() {
        if (!isWaveActive) return
        shouldResumeVoiceCaptureAfterAiTurn = true
        isVoiceCapturePausedForAi = true
        resumeVoiceCaptureJob?.cancel()
        if (speechManager.isPreparing || speechManager.isRecording || speechManager.isProcessingSpeech) {
            stopVoiceCapture(true)
        }
    }

    private fun awaitAiTurnAndResumeVoiceCapture() {
        if (!isWaveActive || !shouldResumeVoiceCaptureAfterAiTurn) return
        resumeVoiceCaptureJob?.cancel()
        resumeVoiceCaptureJob = coroutineScope.launch {
            delay(120)
            var observedAiBusy = false
            while (isActive && isWaveActive && shouldResumeVoiceCaptureAfterAiTurn) {
                val busy = isAiBusyOrSpeaking()
                if (interruptionCapture && !canListenDuringPlayback()) {
                    stopVoiceCapture(true)
                    interruptionCapture = false
                }
                if (busy) {
                    observedAiBusy = true
                    if (canListenDuringPlayback() && !speechManager.isPreparing &&
                        !speechManager.isRecording && !speechManager.isProcessingSpeech) {
                        startVoiceCapture(interruption = true)
                    } else if (interruptionCapture && !canListenDuringPlayback()) {
                        stopVoiceCapture(true)
                        interruptionCapture = false
                    }
                }
                if (observedAiBusy && !busy) {
                    if (interruptionCapture && !interruptionSpeechDetected) interruptionCapture = false
                    if (interruptionCapture && (speechManager.isPreparing ||
                        speechManager.isRecording || speechManager.isProcessingSpeech)) {
                        delay(120)
                        continue
                    }
                    shouldResumeVoiceCaptureAfterAiTurn = false
                    isVoiceCapturePausedForAi = false
                    // AI 这一轮结束后，总是从此刻重新开始计算空闲超时。
                    lastVoiceActivityAtMs = System.currentTimeMillis()
                    if (!microphoneMuted && !isEditMode && !speechManager.isPreparing &&
                        !speechManager.isRecording && !speechManager.isProcessingSpeech) {
                        startVoiceCapture()
                    }
                    return@launch
                }
                delay(120)
            }
        }
    }

    private fun cancelPendingVoiceCaptureResume() {
        shouldResumeVoiceCaptureAfterAiTurn = false
        isVoiceCapturePausedForAi = false
        resumeVoiceCaptureJob?.cancel()
        resumeVoiceCaptureJob = null
    }

    fun processAndSpeakAiMessage(lastMessage: ChatMessage?, ttsCleanerRegexs: List<String>) {
        val message = lastMessage ?: return

         // If we are switching to a new message, stop any previous stream collector.
         // This avoids duplicate collectors (and duplicated replay) when the upstream SharedStream replays history.
         if (activeAiMessageTimestamp != null && activeAiMessageTimestamp != message.timestamp) {
             aiStreamJob?.cancel()
             aiStreamJob = null
             activeAiStreamIdentity = null
         }
         activeAiMessageTimestamp = message.timestamp
        
        if (isInitialLoad.value) {
            isInitialLoad.value = false
            if (message.sender == "ai") aiMessage = XmlTagStripper.stripXmlLikeTags(message.content)
            return
        }
        
        stopCurrentTtsPlayback()
        
        when (message.sender) {
            "think" -> {
                aiStreamJob?.cancel()
                aiStreamJob = null
                activeAiStreamIdentity = null
                aiMessage = context.getString(R.string.floating_thinking)
            }
            "ai" -> {
                val stream = message.contentStream
                if (stream != null) {
                    val streamIdentity = System.identityHashCode(stream)
                    if (aiStreamJob?.isActive == true && activeAiStreamIdentity == streamIdentity) {
                        return
                    }
                    aiStreamJob?.cancel()
                    aiStreamJob = null
                    activeAiStreamIdentity = streamIdentity

                    // 不要立即清空，等待流内容到达
                    aiStreamJob = coroutineScope.launch {
                        try {
                            handleStreamResponse(stream, ttsCleanerRegexs)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 本轮失败（例如自动审核中断）会通过共享流交给每个订阅者；这里再抛一次
                            // 只会触发进程级未捕获处理，把一次失败的对话变成崩溃上报。
                            AppLogger.d(TAG, "全屏朗读流结束: ${e.message}")
                        }
                    }
                } else {
                    aiStreamJob?.cancel()
                    aiStreamJob = null
                    activeAiStreamIdentity = null
                    handleStaticResponse(message.content)
                }
            }
        }
    }

    private suspend fun handleStreamResponse(stream: Stream<String>, cleaners: List<String>) {
        val sb = StringBuilder()
        var isFirstSentence = true
        var isFirstChar = true
        XmlTextProcessor.processStreamToText(stream).collect { char ->
            if (isFirstChar) {
                aiMessage = "" // 收到第一个字符时才清空等待提示
                isFirstChar = false
            }
            aiMessage += char
            sb.append(char)
            
            val cutIdx = TtsSegmenter.nextSegmentEnd(sb)
            if (cutIdx >= 0) {
                val segment = sb.substring(0, cutIdx)
                if (trySpeak(segment, isFirstSentence, cleaners, armMicSuppression = isFirstSentence)) {
                    isFirstSentence = false
                    sb.delete(0, cutIdx)
                }
            }
        }
        trySpeak(sb.toString(), isFirstSentence, cleaners, armMicSuppression = isFirstSentence)
    }

    private fun handleStaticResponse(content: String) {
        val plainContent = XmlTagStripper.stripXmlLikeTags(content)
        aiMessage = plainContent
    }

    private suspend fun trySpeak(
        text: String,
        interrupt: Boolean,
        cleaners: List<String>,
        armMicSuppression: Boolean = false
    ): Boolean {
        if (playbackSuppressed) return true
        val cleanText = speechManager.cleanTextForTts(text.trim(), cleaners)
        if (cleanText.isNotEmpty()) {
            // 仅在非直接对话模式（底部输入模式）下应用静音
            if (isStreamingTtsMuted && !isWaveActive) {
                return true
            }
            if (armMicSuppression && isWaveActive) {
                suppressRecognitionUntilMs = System.currentTimeMillis() + FULLSCREEN_TTS_CAPTURE_SUPPRESS_MS
            }
            enqueueSpeak(cleanText, interrupt)
            return true
        }
        return false
    }

    private suspend fun enqueueSpeak(text: String, interrupt: Boolean) {
        val queue = speechQueue
        val generation = speechQueueGeneration
        if (ttsSpeakJob?.isActive != true) {
            ttsSpeakJob = coroutineScope.launch {
                stopSpeechJob?.join()
                for ((sentence, replace) in queue) {
                    try {
                        if (!playbackSuppressed) {
                            val played = VoiceServiceFactory.getInstance(context).speak(sentence, replace)
                            if (!played && generation == speechQueueGeneration) {
                                playbackSuppressed = true
                                voiceStatus = context.getString(R.string.voice_playback_failed)
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "TTS playback failed", e)
                        if (generation == speechQueueGeneration) {
                            playbackSuppressed = true
                            voiceStatus = context.getString(R.string.voice_playback_failed)
                        }
                    } finally {
                        if (generation == speechQueueGeneration) {
                            pendingSpeech = (pendingSpeech - 1).coerceAtLeast(0)
                            speechQueueBusy = pendingSpeech > 0
                        }
                    }
                }
            }
        }
        ++pendingSpeech
        speechQueueBusy = true
        try {
            queue.send(text to interrupt)
        } catch (e: kotlinx.coroutines.channels.ClosedSendChannelException) {
            if (generation == speechQueueGeneration) throw e
        }
    }

    fun stopSpeaking() {
        playbackSuppressed = true
        stopCurrentTtsPlayback()
        voiceStatus = context.getString(if (isAiBusy()) R.string.voice_task_continues else R.string.voice_playback_stopped)
    }

    // ===== 语音交互 =====

    fun startVoiceCapture(interruption: Boolean = false) {
        if (microphoneMuted || !canUseComposer()) return
        interruptionCapture = interruption
        interruptionSpeechDetected = false
        if (!interruption) playbackSuppressed = false
        voiceStatus = ""
        speechManager.startListening(onStarted = {
            if (isWaveActive && waveModeAutoTimeoutEnabled) {
                lastVoiceActivityAtMs = System.currentTimeMillis()
                startInactivityMonitor()
            }
        }) { errorMsg ->
            if (interruption) {
                interruptionCapture = false
                voiceInterruptionEnabled = false
                voiceStatus = errorMsg
                return@startListening
            }
            isWaveActive = false
            showBottomControls = true
            voiceStatus = errorMsg
            aiMessage = errorMsg
        }
    }

    fun stopVoiceCapture(isCancel: Boolean) {
        speechManager.stopListening(isCancel)
    }

    fun enterWaveMode(
        wakeLaunched: Boolean = false,
        enableAutoTimeout: Boolean = false
    ) {
        wakeEnterJob?.cancel()
        wakeEnterJob = coroutineScope.launch {
            // 语音态 UI 先切换出来（唤醒场景更符合预期）
            isWaveActive = true
            microphoneMuted = false
            waveModeAutoTimeoutEnabled = enableAutoTimeout
            inactivityJob?.cancel()
            inactivityJob = null

            playWakeGreetingIfNeeded(wakeLaunched)

            startVoiceCapture()

        }
    }
    
    fun exitWaveMode() {
        wakeEnterJob?.cancel()
        wakeEnterJob = null
        cancelPendingVoiceCaptureResume()
        suppressRecognitionUntilMs = 0L
        waveModeAutoTimeoutEnabled = false
        stopVoiceCapture(true)
        stopSpeaking()
        isWaveActive = false
        showBottomControls = true
        inactivityJob?.cancel()
        inactivityJob = null
    }

    private suspend fun playWakeGreetingIfNeeded(wakeLaunched: Boolean) {
        if (!wakeLaunched) return

        val enabled = wakePrefs.wakeGreetingEnabledFlow.first()
        if (!enabled) return

        val text =
            wakePrefs.wakeGreetingTextFlow.first().trim().ifBlank {
                WakeWordPreferences.DEFAULT_WAKE_GREETING_TEXT
            }
        if (text.isBlank()) return

        // 唤醒问候语与录音并行执行（全双工）
        if (isWaveActive) {
            suppressRecognitionUntilMs = System.currentTimeMillis() + FULLSCREEN_TTS_CAPTURE_SUPPRESS_MS
        }
        speechManager.speak(text, interrupt = true)
    }

    fun onCenterAvatarClick() {
        if (isWaveActive && shouldInterceptCenterAvatarClick()) {
            stopSpeaking()
            return
        }

        if (isWaveActive) {
            exitWaveMode()
        } else {
            enterWaveMode(enableAutoTimeout = false)
        }
    }

    fun handleRecognitionResult(resultText: String, isFinal: Boolean) {
        if (!canUseComposer()) return
        if (isWaveActive && !interruptionCapture && System.currentTimeMillis() < suppressRecognitionUntilMs) {
            return
        }
        if (isWaveActive && resultText.isNotBlank()) {
            if (interruptionCapture) interruptionSpeechDetected = true
            lastVoiceActivityAtMs = System.currentTimeMillis()
        }
        // 委托给 Manager 处理，波浪模式下启用自动静默发送
        speechManager.handleRecognitionResult(resultText, isFinal, autoSendSilence = isWaveActive)
    }

    // ===== 初始化与清理 =====

     suspend fun initialize(autoEnterVoiceChat: Boolean = false, wakeLaunched: Boolean = false, enableAutoTimeout: Boolean = true) {
         speechManager.initialize()
         cancelPendingVoiceCaptureResume()
         prefsJob?.cancel()
         prefsJob = coroutineScope.launch {
             launch {
                 VoiceServiceFactory.activeService.collectLatest { service ->
                     isSpeaking = service?.isSpeaking == true
                     service?.speakingStateFlow?.collect { isSpeaking = it }
                 }
             }
             launch {
                 wakePrefs.voiceCallInactivityTimeoutSecondsFlow.collectLatest { seconds ->
                     inactivityTimeoutSeconds = seconds.coerceIn(1, 600)
                 }
             }
             launch {
                 wakePrefs.voiceInterruptionEnabledFlow.collectLatest { voiceInterruptionEnabled = it }
             }
             launch {
                 speechManager.speechActivityFlow.collectLatest { active ->
                     if (active && interruptionCapture && canListenDuringPlayback()) {
                         interruptionSpeechDetected = true
                         delay(150)
                         if (interruptionCapture && speechManager.isRecording && canListenDuringPlayback()) stopSpeaking()
                     }
                 }
             }
         }
         isInitialLoad.value = true
         isWaveActive = autoEnterVoiceChat
         showBottomControls = true
         exitEditMode(resumeListening = false)

        // 获取焦点
        val view = floatContext.chatService?.getComposeView()
         if (!speechManager.requestFocus(view)) {
             aiMessage = context.getString(R.string.floating_cannot_get_input_service)
         } else {
             aiMessage = context.getString(R.string.floating_hold_microphone_to_speak)
         }

         if (autoEnterVoiceChat) {
             enterWaveMode(wakeLaunched = wakeLaunched, enableAutoTimeout = enableAutoTimeout)
         }
     }

     fun cleanup() {
        val view = floatContext.chatService?.getComposeView()
        speechManager.releaseFocus(view)
        speechManager.cleanup()
        ttsSpeakJob?.cancel()
        ttsSpeakJob = null
        speechQueue.close()
        cancelPendingVoiceCaptureResume()

        prefsJob?.cancel()
        prefsJob = null
        inactivityJob?.cancel()
        inactivityJob = null

         aiStreamJob?.cancel()
         aiStreamJob = null
         activeAiStreamIdentity = null

        wakeEnterJob?.cancel()
        wakeEnterJob = null
    }

    private fun startInactivityMonitor() {
        inactivityJob?.cancel()
        inactivityJob = coroutineScope.launch {
            while (isActive && isWaveActive) {
                if (isEditMode || speechManager.isPreparing || speechManager.isProcessingSpeech ||
                    microphoneMuted || speechQueueBusy) {
                    lastVoiceActivityAtMs = System.currentTimeMillis()
                    delay(250)
                    continue
                }
                val timeoutMs = inactivityTimeoutSeconds.toLong() * 1000L
                val elapsed = System.currentTimeMillis() - lastVoiceActivityAtMs
                val remaining = timeoutMs - elapsed
                if (remaining <= 0L) {
                    // 如果 AI 正在朗读，不要在朗读过程中退出/关闭。
                    // 等朗读结束后再重新评估 remaining。
                    val voiceService = VoiceServiceFactory.activeService.value
                    if (voiceService?.isSpeaking == true) {
                        withTimeoutOrNull(20_000L) {
                            voiceService.speakingStateFlow.filter { speaking -> !speaking }.first()
                        }
                        // 朗读结束后重置计时，给用户一个完整的超时窗口
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                        continue
                    }

                    // AI 在工具调用/处理/生成过程中，也不要自动关闭。
                    // 否则会出现“工具调用耗时较长 -> 超时 -> 窗口自动关闭”。
                    if (isAiBusy()) {
                        while (isActive && isWaveActive && isAiBusy()) {
                            delay(250L)
                        }
                        // AI 忙完后重置计时，避免立刻触发关闭
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                        continue
                    }

                    exitWaveMode()
                    if (floatContext.chatService?.isWakeLaunched() == true) {
                        floatContext.onClose()
                    }
                    return@launch
                }
                delay(minOf(remaining, 500L))
            }
        }
    }

    private fun isAiBusy(): Boolean {
        val state = floatContext.inputProcessingState.value
        val stateBusy =
            state !is InputProcessingState.Idle &&
                state !is InputProcessingState.Completed &&
                state !is InputProcessingState.Error

        val lastMessage = floatContext.messages.lastOrNull()
        val streamBusy =
            lastMessage?.sender == "think" ||
                (lastMessage?.sender == "ai" && lastMessage.contentStream != null)

        return stateBusy || streamBusy
    }

    // ===== 编辑模式 =====

    fun enterEditMode(text: String) {
        if (!canUseComposer()) return
        coroutineScope.launch { speechManager.stopListening(isCancel = true) }
        beginEditing(text)
        aiMessage = context.getString(R.string.floating_edit_your_message)
    }

    private fun beginEditing(text: String) {
        draftBeforeEdit = inputText.takeIf { it.isEmpty() || it == text }
        isEditMode = true
        editableText = text
        if (draftBeforeEdit != null) inputText = text
    }

    fun updateEditedText(text: String) {
        if (!canUseComposer()) return
        if (draftBeforeEdit != null && inputText == editableText) inputText = text
        editableText = text
    }
    
    fun exitEditMode(resumeListening: Boolean = true) {
        draftBeforeEdit?.let { previous ->
            if (canUseComposer() && inputText == editableText) inputText = previous
        }
        draftBeforeEdit = null
        isEditMode = false
        editableText = ""
        aiMessage = context.getString(R.string.floating_hold_microphone_to_speak)
        if (resumeListening && isWaveActive && !microphoneMuted && !isAiBusyOrSpeaking()) {
            startVoiceCapture()
        }
    }
    
    fun sendEditedMessage() {
        if (!canUseComposer()) {
            if (editableText.isNotBlank()) {
                retainFloatingVoiceDraft(target, editableText)
                floatContext.showSendRejection(null)
            }
            return
        }
        if (isAiBusy()) {
            voiceStatus = context.getString(R.string.voice_draft_wait)
            return
        }
        if (isCurrentChatReadOnly()) {
            aiMessage = context.getString(R.string.floating_chat_subagent_read_only)
            return
        }
        if (editableText.isNotBlank()) {
            val submitted = editableText
            val attempt = beginSend() ?: run {
                voiceStatus = context.getString(R.string.voice_draft_wait)
                return
            }
            dropUntoggledCaptures()
            val sent = floatContext.sendTo(target, submitted, PromptFunctionType.VOICE, consumeDraft = draftBeforeEdit != null, onRejected = { owner ->
                endSend(attempt)
                retainFloatingVoiceDraft(owner, submitted)
            }) {
                endSend(attempt)
                if (canUseComposer()) {
                    playbackSuppressed = false
                    prepareVoiceCaptureForAiTurn()
                    awaitAiTurnAndResumeVoiceCapture()
                    if (editableText == submitted) {
                        draftBeforeEdit = null
                        isEditMode = false
                        editableText = ""
                    }
                    aiMessage = context.getString(R.string.floating_thinking)
                }
            }
            if (!sent) endSend(attempt)
        }
    }
    
    fun sendInputMessage() {
        if (!canUseComposer()) {
            floatContext.showSendRejection(null)
            return
        }
        if (inputPreparation?.isActive == true) return
        val text = inputText
        val hasFiles = target.core.getAttachmentDelegate().attachmentsFor(target.chatId).isNotEmpty()
        if (!fullscreenHasSendContent(text, hasFiles, captureRequested)) return
        if (isCurrentChatReadOnly()) {
            aiMessage = context.getString(R.string.floating_chat_subagent_read_only)
            return
        }

        val shouldCaptureScreen = attachScreenContent
        val shouldCaptureNotifications = attachNotifications
        val shouldCaptureLocation = attachLocation

        val attempt = beginSend() ?: return
        inputPreparation = coroutineScope.launch {
            var handedOff = false
            try {
                try {
                    maybeAutoAttachByKeyword(text)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { }
                try {
                    val attachments = target.core.getAttachmentDelegate()
                    if (shouldCaptureScreen && canUseComposer()) {
                        // A send that did not go through left its capture; this one takes a fresh one.
                        discardCaptured(AttachmentCapture.SCREEN)
                        attachments.captureScreenContent(target.chatId, AttachmentCapture.SCREEN)
                    }
                    if (shouldCaptureNotifications && canUseComposer()) {
                        discardCaptured(AttachmentCapture.NOTIFICATIONS)
                        attachments.captureNotifications(target = target.chatId, capture = AttachmentCapture.NOTIFICATIONS)
                    }
                    if (shouldCaptureLocation && canUseComposer()) {
                        discardCaptured(AttachmentCapture.LOCATION)
                        attachments.captureLocation(target = target.chatId, capture = AttachmentCapture.LOCATION)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { }
                dropUntoggledCaptures()

                if (!inOriginalMode()) {
                    floatContext.showSendRejection(null)
                    return@launch
                }
                handedOff = floatContext.sendTo(target, text, PromptFunctionType.VOICE,
                    onRejected = { endSend(attempt) }) {
                    endSend(attempt)
                    if (canUseComposer()) {
                        if (shouldCaptureScreen) attachScreenContent = false
                        if (shouldCaptureNotifications) attachNotifications = false
                        if (shouldCaptureLocation) attachLocation = false
                        playbackSuppressed = false
                        aiMessage = context.getString(R.string.floating_thinking)
                        prepareVoiceCaptureForAiTurn()
                        awaitAiTurnAndResumeVoiceCapture()
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Leaving the screen stopped it before it was handed over: say it did not go out.
                if (!handedOff) floatContext.showSendRejection(null)
                throw e
            } finally {
                // Refused on the spot, or never handed over: the toggles can change again.
                if (!handedOff) endSend(attempt)
            }
        }
    }

    private suspend fun maybeAutoAttachByKeyword(text: String) {
        if (text.isBlank() || !canUseComposer()) return

        wakePrefs.migrateVoiceAutoAttachItemsIfNeeded()

        val enabled = wakePrefs.voiceAutoAttachEnabledFlow.first()
        if (!enabled) return

        val attachmentDelegate = target.core.getAttachmentDelegate()

        val items = wakePrefs.voiceAutoAttachItemsFlow.first()
        items
            .asSequence()
            .filter { it.enabled }
            .forEach { item ->
                if (!canUseComposer()) return
                val keywordConfig = item.keywords.trim()
                if (keywordConfig.isBlank()) return@forEach
                if (!matchesAnyKeyword(text, keywordConfig)) return@forEach

                when (item.type) {
                    WakeWordPreferences.VoiceAutoAttachType.SCREEN_OCR -> {
                        attachmentDelegate.captureScreenContent(target.chatId)
                    }
                    WakeWordPreferences.VoiceAutoAttachType.NOTIFICATIONS -> {
                        attachmentDelegate.captureNotifications(target = target.chatId)
                    }
                    WakeWordPreferences.VoiceAutoAttachType.LOCATION -> {
                        attachmentDelegate.captureLocation(target = target.chatId)
                    }
                    WakeWordPreferences.VoiceAutoAttachType.TIME -> {
                        attachmentDelegate.captureCurrentTime(target.chatId)
                    }
                }
            }
    }

    private fun matchesAnyKeyword(text: String, keywordConfig: String): Boolean {
        val keywords =
            keywordConfig
                .split('|', ',', '，', ';', '；', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        if (keywords.isEmpty()) return false
        return keywords.any { k -> text.contains(k, ignoreCase = true) }
    }

}

@Composable
 fun rememberFloatingFullscreenModeViewModel(
     context: Context,
     floatContext: FloatContext,
     target: FloatingComposerTarget,
     coroutineScope: CoroutineScope,
     initialWaveActive: Boolean
 ) = remember(context, floatContext, target, coroutineScope, initialWaveActive) {
     FloatingFullscreenModeViewModel(context, floatContext, target, coroutineScope, initialWaveActive)
 }
